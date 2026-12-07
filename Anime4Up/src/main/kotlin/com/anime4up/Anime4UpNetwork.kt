package com.anime4up

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Resilient networking layer for Anime4Up:
 *  1. Direct HTTP with realistic Chrome Mobile headers & persisted `cf_clearance` cookies.
 *  2. Silent Android WebView Turnstile/JS solver when running inside CloudStream on Android.
 *  3. Bounded HTTP/SOCKS5 proxy fallback across public feeds when direct access is blocked.
 *     Discovery is capped and negatively cached briefly so a failed page load stays responsive.
 */
internal object Anime4UpProxyPolicy {
    const val MAX_DISCOVERY_CANDIDATES = 72
    const val MAX_CACHED_PROXY_ATTEMPTS = 3
    const val DISCOVERY_FAILURE_COOLDOWN_MS = 60_000L
    const val CLOUDFLARE_SOLVER_COOLDOWN_MS = 60_000L

    fun selectCandidates(
        sourceLists: List<List<String>>,
        excluded: Set<String> = emptySet(),
        limit: Int = MAX_DISCOVERY_CANDIDATES,
    ): List<String> {
        if (limit <= 0) return emptyList()

        val selected = LinkedHashSet<String>()
        var index = 0
        while (selected.size < limit) {
            var foundCandidate = false
            for (source in sourceLists) {
                if (index >= source.size) continue
                foundCandidate = true
                val candidate = source[index].trim()
                if (candidate.isNotEmpty() && candidate !in excluded) {
                    selected.add(candidate)
                    if (selected.size >= limit) break
                }
            }
            if (!foundCandidate) break
            index++
        }
        return selected.toList()
    }

    fun isCooldownElapsed(nowMs: Long, lastFailureAtMs: Long?, cooldownMs: Long): Boolean =
        lastFailureAtMs == null || nowMs < lastFailureAtMs || cooldownMs <= 0L ||
            nowMs - lastFailureAtMs >= cooldownMs
}

object Anime4UpNetwork {
    private const val TAG = "Anime4UpNet"
    private const val PREFS_NAME = "anime4up_net_prefs_v3"
    private const val KEY_CF_COOKIES = "cf_cookies"
    private const val KEY_CF_UA = "cf_ua"
    private const val KEY_WORKING_PROXIES = "working_proxies_pool"

    private data class PostFormResponse(
        val code: Int,
        val body: String,
        val finalUrl: String,
        val contentType: String = "unknown",
    )

    private data class HtmlFetchResponse(
        val code: Int,
        val body: String,
        val finalUrl: String,
        val contentType: String = "unknown",
    )

    private fun safeHostForLog(url: String): String =
        runCatching { URI(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: "<unknown-host>"

    private fun safeMimeForLog(value: String?): String =
        value.orEmpty()
            .substringBefore(';')
            .filter { it.isLetterOrDigit() || it in "/.-+_" }
            .take(80)
            .ifBlank { "unknown" }

    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val PROXY_SOURCES = listOf(
        "http" to "https://raw.githubusercontent.com/vakhov/fresh-proxy-list/master/https.txt",
        "http" to "https://raw.githubusercontent.com/vakhov/fresh-proxy-list/master/http.txt",
        "http" to "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
        "socks5" to "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt",
        "http" to "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/protocols/http/data.txt",
        "socks5" to "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/protocols/socks5/data.txt",
        "http" to "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=http&timeout=6500&country=all&ssl=yes&anonymity=all",
        "http" to "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
        "socks5" to "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt",
        "socks5" to "https://raw.githubusercontent.com/hookzof/socks5_list/master/proxy.txt"
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedCookies: String? = null

    @Volatile
    private var cachedUa: String = DEFAULT_UA

    private val workingProxies = CopyOnWriteArrayList<String>()
    private val proxyFailCounts = ConcurrentHashMap<String, Int>()
    private val proxyMutex = Mutex()
    private val cfMutex = Mutex()
    private val deadProxies = ConcurrentHashMap.newKeySet<String>()
    private val proxyDiscoveryFailures = ConcurrentHashMap<String, Long>()
    private val cloudflareSolverAttempts = ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        appContext = context.applicationContext
        Anime4UpSiteUrls.init(context.applicationContext)
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            cachedCookies = prefs.getString(KEY_CF_COOKIES, null)
            cachedUa = prefs.getString(KEY_CF_UA, DEFAULT_UA) ?: DEFAULT_UA
            val savedPool = prefs.getString(KEY_WORKING_PROXIES, null).orEmpty()
                .split("|")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            workingProxies.clear()
            workingProxies.addAll(savedPool)
        }
    }

    private fun savePrefs() {
        val ctx = appContext ?: return
        runCatching {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_CF_COOKIES, cachedCookies)
                .putString(KEY_CF_UA, cachedUa)
                .putString(KEY_WORKING_PROXIES, workingProxies.take(6).joinToString("|"))
                .apply()
        }
    }

    fun buildHeaders(referer: String? = null, extraHeaders: Map<String, String> = emptyMap()): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = cachedUa
        headers["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        headers["Accept-Language"] = "ar,en-US;q=0.9,en;q=0.8"
        headers["Sec-Ch-Ua"] = "\"Chromium\";v=\"137\", \"Google Chrome\";v=\"137\", \"Not-A.Brand\";v=\"24\""
        headers["Sec-Ch-Ua-Mobile"] = "?1"
        headers["Sec-Ch-Ua-Platform"] = "\"Android\""
        headers["Sec-Fetch-Dest"] = "document"
        headers["Sec-Fetch-Mode"] = "navigate"
        headers["Sec-Fetch-Site"] = if (referer != null) "same-origin" else "none"
        headers["Upgrade-Insecure-Requests"] = "1"
        if (!referer.isNullOrBlank()) headers["Referer"] = referer
        if (!cachedCookies.isNullOrBlank()) headers["Cookie"] = cachedCookies!!
        headers.putAll(extraHeaders)
        return headers
    }

    fun isCloudflareChallenge(code: Int, body: String): Boolean {
        if (code == 403 || code == 503 || code == 429) {
            val low = body.lowercase()
            if (low.contains("just a moment") ||
                low.contains("cf-browser-verification") ||
                low.contains("attention required") ||
                low.contains("_cf_chl_opt") ||
                body.length < 1500
            ) {
                return true
            }
        }
        val low = body.lowercase()
        return low.contains("<title>just a moment") ||
            low.contains("cf-browser-verification") ||
            (low.contains("_cf_chl_opt") && !low.contains("anime-card-container") && !low.contains("episode-servers") && !low.contains("anime-details"))
    }

    fun isValidAnime4UpHtml(body: String): Boolean = hasVerifiedAnime4UpPageSignature(body)

    suspend fun fetchDocument(url: String, referer: String? = null): Document? = withContext(Dispatchers.IO) {
        val response = fetchHtmlResponse(url, referer) ?: return@withContext null
        val finalUrl = Anime4UpSiteUrls.rememberVerifiedPage(url, response.finalUrl, response.body)
            ?: return@withContext null
        Jsoup.parse(response.body, finalUrl)
    }

    internal fun hasVerifiedAnime4UpPageSignature(body: String): Boolean {
        if (body.length < 800) return false
        val low = body.lowercase(Locale.ROOT)
        if (low.contains("<title>just a moment") || low.contains("<title>attention required")) return false
        return low.contains("anime4up") || low.contains("anime-card-container") ||
            low.contains("anime-details") || low.contains("episode-servers") || body.contains("الحلقة")
    }

    /**
     * Submits the site's same-origin A4SL form requests (watch and download server resolution).
     * The endpoint is restricted to an approved Anime4Up origin, and request fields are never
     * included in logs because the per-episode media IDs are opaque access handles.
     */
    suspend fun postForm(url: String, referer: String, fields: Map<String, String>): String? =
        withContext(Dispatchers.IO) {
            val targetOrigin = Anime4UpSiteUrls.originOf(url)
            if (targetOrigin == null) {
                Log.w(TAG, "A4SL POST rejected locally: untrusted endpoint host=${safeHostForLog(url)}")
                return@withContext null
            }
            if (Anime4UpSiteUrls.originOf(referer) != targetOrigin || fields.isEmpty() || fields.size > 8) {
                Log.w(TAG, "A4SL POST rejected locally: referer/origin or form shape invalid for host=${safeHostForLog(url)}")
                return@withContext null
            }

            val requestHeaders = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                "Origin" to targetOrigin,
                "X-Requested-With" to "XMLHttpRequest",
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin",
                "Cache-Control" to "no-store",
            )
            val encodedBody = fields.entries.joinToString("&") { (name, value) ->
                "${URLEncoder.encode(name, StandardCharsets.UTF_8.name())}=" +
                    URLEncoder.encode(value, StandardCharsets.UTF_8.name())
            }
            val body = encodedBody.toRequestBody(
                "application/x-www-form-urlencoded;charset=UTF-8".toMediaType()
            )

            fun failureCategory(response: PostFormResponse?): String {
                if (response == null) return "transport"
                if (isCloudflareChallenge(response.code, response.body)) return "cloudflare-${response.code}"
                if (response.code !in 200..299) return "http-${response.code}"
                if (response.body.isBlank()) return "empty-body"
                return "unclassified"
            }

            fun accepted(response: PostFormResponse?): String? {
                if (response == null || response.code !in 200..299) return null
                if (isCloudflareChallenge(response.code, response.body)) return null
                if (response.body.isBlank()) return null

                // Some A4SL download IDs redirect straight to the provider (for example Mega)
                // instead of returning JSON. Preserve that final URL as the same `play` result
                // consumed by loadLinks; never log it because providers may include signed tokens.
                val finalUri = runCatching { URI(response.finalUrl) }.getOrNull()
                val finalIsAnime4Up = Anime4UpSiteUrls.originOf(response.finalUrl) != null
                val finalIsHttp = finalUri?.scheme?.let { it in setOf("http", "https") } == true
                if (!finalIsAnime4Up && finalIsHttp && !finalUri?.host.isNullOrBlank() &&
                    finalUri?.rawUserInfo == null
                ) {
                    val hasPlayField = runCatching {
                        JSONObject(response.body).optString("play")
                            .let { it.isNotBlank() && it != "null" }
                    }.getOrDefault(false)
                    if (!hasPlayField) {
                        return runCatching { JSONObject().put("play", response.finalUrl).toString() }.getOrNull()
                    }
                }
                return response.body
            }

            val direct = directPost(url, body, referer, requestHeaders)
            accepted(direct)?.let { return@withContext it }

            // Reuse already-verified proxies if the episode page had to be loaded through one.
            val proxyFailures = LinkedHashMap<String, Int>()
            var cachedProxyAttempts = 0
            for (proxySpec in workingProxies.toList().take(12)) {
                cachedProxyAttempts++
                val response = proxyPost(url, body, proxySpec, referer, requestHeaders, timeoutSec = 14)
                accepted(response)?.let {
                    proxyFailCounts.remove(proxySpec)
                    return@withContext it
                }
                val category = failureCategory(response)
                proxyFailures[category] = (proxyFailures[category] ?: 0) + 1
            }

            // If the direct POST hit a Cloudflare challenge, let the existing WebView flow refresh
            // the site's clearance cookie, then repeat the same same-origin request once.
            var clearanceRetry = "not-needed"
            if (direct?.code?.let { it in setOf(401, 403, 429, 503) } == true) {
                cfMutex.withLock {
                    val activity = findActiveActivity()
                    if (activity == null) {
                        clearanceRetry = "no-active-activity"
                        return@withLock
                    }
                    val solved = solveCloudflareWithWebView(activity, referer, cachedUa)
                    if (solved?.cookies.isNullOrBlank()) {
                        clearanceRetry = "no-clearance-cookie"
                        return@withLock
                    }
                    cachedCookies = solved!!.cookies
                    if (!solved.userAgent.isNullOrBlank()) cachedUa = solved.userAgent
                    savePrefs()
                    val retry = directPost(url, body, referer, requestHeaders)
                    accepted(retry)?.let {
                        clearanceRetry = "accepted"
                        return@withContext it
                    }
                    clearanceRetry = failureCategory(retry)
                }
            }

            val proxySummary = if (proxyFailures.isEmpty()) "none" else {
                proxyFailures.entries.joinToString(",") { (reason, count) -> "$reason=$count" }
            }
            val directSummary = direct?.let {
                "${failureCategory(it)}-http-${it.code}-mime-${it.contentType}-chars-${it.body.length}"
            } ?: failureCategory(null)
            Log.w(
                TAG,
                "A4SL POST exhausted for host=${safeHostForLog(url)}; direct=$directSummary; " +
                    "cached_proxies=$cachedProxyAttempts($proxySummary); clearance_retry=$clearanceRetry"
            )
            null
        }

    suspend fun fetchHtml(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        requireSiteSignature: Boolean = true,
        validator: ((String) -> Boolean)? = null
    ): String? = fetchHtmlResponse(url, referer, extraHeaders, requireSiteSignature, validator)?.body

    private suspend fun fetchHtmlResponse(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        requireSiteSignature: Boolean = true,
        validator: ((String) -> Boolean)? = null
    ): HtmlFetchResponse? = withContext(Dispatchers.IO) {
        fun rejectionReason(code: Int, body: String): String? {
            if (isCloudflareChallenge(code, body)) return "cloudflare-challenge"
            if (code !in 200..399) return "http-$code"
            if (requireSiteSignature && !isValidAnime4UpHtml(body)) return "site-signature-missing"
            if (validator != null && !validator(body)) return "custom-validator-rejected"
            return null
        }

        fun isAcceptable(code: Int, body: String): Boolean = rejectionReason(code, body) == null

        // 1. Try direct connection first (fastest path for residential/mobile connections).
        val directResponse = directGet(url, referer, extraHeaders)
        val directRejection = directResponse?.let { rejectionReason(it.code, it.body) }
        if (directResponse != null && directRejection == null) {
            return@withContext directResponse
        }
        if (validator != null && directResponse != null) {
            Log.w(
                TAG,
                "Direct HTML rejected host=${safeHostForLog(url)} final_host=${safeHostForLog(directResponse.finalUrl)} " +
                    "http=${directResponse.code} mime=${directResponse.contentType} chars=${directResponse.body.length} " +
                    "reason=${directRejection ?: "unknown"}"
            )
        }
        val directWasCloudflareChallenge = directResponse?.let {
            isCloudflareChallenge(it.code, it.body)
        } == true

        // 2. Try only a few known-good proxies once each. Repeating slow public proxies here
        // made a failed homepage request consume most of CloudStream's two-minute page timeout.
        val attemptedProxies = HashSet<String>()
        for (proxySpec in workingProxies.toList().take(Anime4UpProxyPolicy.MAX_CACHED_PROXY_ATTEMPTS)) {
            attemptedProxies.add(proxySpec)
            if (deadProxies.contains(proxySpec)) {
                workingProxies.remove(proxySpec)
                continue
            }
            val attempt = proxyGet(url, proxySpec, referer, extraHeaders, timeoutSec = 4)
            if (attempt != null && isAcceptable(attempt.code, attempt.body)) {
                proxyFailCounts.remove(proxySpec)
                return@withContext attempt
            }
            val strikes = (proxyFailCounts[proxySpec] ?: 0) + 1
            proxyFailCounts[proxySpec] = strikes
            if (strikes >= 3) {
                deadProxies.add(proxySpec)
                workingProxies.remove(proxySpec)
            } else if (workingProxies.size > 1 && workingProxies.remove(proxySpec)) {
                workingProxies.add(proxySpec)
            }
        }

        // 3. Run the WebView solver only for an actual Cloudflare challenge, and at most once
        // per host per cooldown window. Ordinary HTTP/network failures do not benefit from it.
        if (directWasCloudflareChallenge) {
            cfMutex.withLock {
                val host = safeHostForLog(url)
                val now = SystemClock.elapsedRealtime()
                val previousAttempt = cloudflareSolverAttempts[host]
                val coolingDown = !Anime4UpProxyPolicy.isCooldownElapsed(
                    now,
                    previousAttempt,
                    Anime4UpProxyPolicy.CLOUDFLARE_SOLVER_COOLDOWN_MS,
                )
                val hasClearance = cachedCookies?.contains("cf_clearance", ignoreCase = true) == true
                if (coolingDown && !hasClearance) {
                    if (validator != null) Log.w(TAG, "Cloudflare solver cooling down for host=$host without clearance cookie")
                    return@withLock null
                }

                // Another concurrent page may have refreshed cookies while this request waited.
                val retry = directGet(url, referer, extraHeaders)
                if (retry != null) {
                    if (isAcceptable(retry.code, retry.body)) return@withContext retry
                    if (!isCloudflareChallenge(retry.code, retry.body)) return@withLock null
                }
                if (coolingDown) return@withLock null

                val activity = findActiveActivity()
                if (activity == null) {
                    if (validator != null) Log.w(TAG, "Cloudflare challenge remains for host=$host; no active Activity for WebView solver")
                    return@withLock null
                }
                cloudflareSolverAttempts[host] = now
                val solved = solveCloudflareWithWebView(activity, url, cachedUa)
                if (!solved?.cookies.isNullOrBlank()) {
                    cachedCookies = solved!!.cookies
                    if (!solved.userAgent.isNullOrBlank()) cachedUa = solved.userAgent
                    savePrefs()

                    if (solved.cookies?.contains("cf_clearance", ignoreCase = true) == true) {
                        directGet(url, referer, extraHeaders)?.let { response ->
                            if (isAcceptable(response.code, response.body)) return@withContext response
                            if (validator != null) {
                                Log.w(TAG, "Cloudflare retry rejected for host=$host: http=${response.code} reason=${rejectionReason(response.code, response.body)}")
                            }
                        }
                    } else if (validator != null) {
                        Log.w(TAG, "WebView solver returned no cf_clearance cookie for host=$host")
                    }
                } else if (validator != null) {
                    Log.w(TAG, "WebView solver returned no cookies for host=$host")
                }
            }
        }

        // 4. Bounded proxy discovery. A failed discovery is memoized briefly so concurrent
        // homepage sections do not serially redownload feeds and test hundreds of dead proxies.
        var proxyDiscoveryState = "not-run"
        val discoveredResponse = proxyMutex.withLock {
            val host = safeHostForLog(url)
            val newlyAvailable = workingProxies.toList()
                .filterNot { it in attemptedProxies || deadProxies.contains(it) }
                .take(Anime4UpProxyPolicy.MAX_CACHED_PROXY_ATTEMPTS)
            for (proxySpec in newlyAvailable) {
                attemptedProxies.add(proxySpec)
                val response = proxyGet(url, proxySpec, referer, extraHeaders, timeoutSec = 4) ?: continue
                if (isAcceptable(response.code, response.body)) {
                    proxyFailCounts.remove(proxySpec)
                    return@withContext response
                }
            }

            if (deadProxies.size > 600) deadProxies.clear()
            val now = SystemClock.elapsedRealtime()
            val lastFailure = proxyDiscoveryFailures[host]
            if (!Anime4UpProxyPolicy.isCooldownElapsed(
                    now,
                    lastFailure,
                    Anime4UpProxyPolicy.DISCOVERY_FAILURE_COOLDOWN_MS,
                )
            ) {
                proxyDiscoveryState = "cooldown"
                return@withLock null
            }

            proxyDiscoveryState = "running"
            val discovered = discoverWorkingProxyAndFetch(
                url, referer, extraHeaders, requireSiteSignature, validator
            )
            if (discovered == null) {
                proxyDiscoveryFailures[host] = SystemClock.elapsedRealtime()
                proxyDiscoveryState = "no-working-proxy"
            } else {
                proxyDiscoveryFailures.remove(host)
                proxyDiscoveryState = "recovered"
            }
            discovered
        }
        if (discoveredResponse == null && validator != null) {
            val directSummary = directResponse?.let {
                "http=${it.code},mime=${it.contentType},reason=${directRejection ?: "unknown"}"
            } ?: "transport-unavailable"
            Log.w(
                TAG,
                "HTML fetch exhausted for host=${safeHostForLog(url)}; direct=$directSummary; " +
                    "cached_proxy_attempts=${attemptedProxies.size}; proxy_discovery=$proxyDiscoveryState"
            )
        }
        discoveredResponse
    }

    private fun directGet(
        url: String,
        referer: String?,
        extraHeaders: Map<String, String>
    ): HtmlFetchResponse? {
        return try {
            val reqBuilder = Request.Builder().url(url)
            buildHeaders(referer, extraHeaders).forEach { (k, v) -> reqBuilder.header(k, v) }
            val client = app.baseClient.newBuilder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            client.newCall(reqBuilder.build()).execute().use { res ->
                HtmlFetchResponse(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    finalUrl = res.request.url.toString(),
                    contentType = safeMimeForLog(res.header("Content-Type")),
                )
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "directGet failed for ${safeHostForLog(url)} (${e.javaClass.simpleName})")
            null
        }
    }

    private fun directPost(
        url: String,
        body: okhttp3.RequestBody,
        referer: String,
        extraHeaders: Map<String, String>
    ): PostFormResponse? {
        return try {
            val reqBuilder = Request.Builder().url(url).post(body)
            buildHeaders(referer, extraHeaders).forEach { (k, v) -> reqBuilder.header(k, v) }
            val client = app.baseClient.newBuilder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            client.newCall(reqBuilder.build()).execute().use { res ->
                PostFormResponse(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    finalUrl = res.request.url.toString(),
                    contentType = safeMimeForLog(res.header("Content-Type")),
                )
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "directPost failed for ${safeHostForLog(url)} (${e.javaClass.simpleName})")
            null
        }
    }

    private fun proxyPost(
        url: String,
        body: okhttp3.RequestBody,
        proxySpec: String,
        referer: String,
        extraHeaders: Map<String, String>,
        timeoutSec: Long = 10
    ): PostFormResponse? {
        val javaProxy = parseProxySpec(proxySpec) ?: return null
        return try {
            val client = app.baseClient.newBuilder()
                .proxy(javaProxy)
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .callTimeout(timeoutSec + 4, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            val reqBuilder = Request.Builder().url(url).post(body)
            buildHeaders(referer, extraHeaders).forEach { (k, v) -> reqBuilder.header(k, v) }
            client.newCall(reqBuilder.build()).execute().use { res ->
                PostFormResponse(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    finalUrl = res.request.url.toString(),
                    contentType = safeMimeForLog(res.header("Content-Type")),
                )
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            null
        }
    }

    private fun parseProxySpec(spec: String): Proxy? {
        return try {
            val scheme = spec.substringBefore("://", "http").lowercase()
            val hostPort = spec.substringAfter("://")
            val host = hostPort.substringBeforeLast(":").trim()
            val port = hostPort.substringAfterLast(":").trim().toIntOrNull() ?: return null
            if (host.isBlank() || port !in 1..65535) return null
            val type = if (scheme.startsWith("socks")) Proxy.Type.SOCKS else Proxy.Type.HTTP
            Proxy(type, InetSocketAddress.createUnresolved(host, port))
        } catch (_: Throwable) {
            null
        }
    }

    private fun proxyGet(
        url: String,
        proxySpec: String,
        referer: String?,
        extraHeaders: Map<String, String>,
        timeoutSec: Long = 10
    ): HtmlFetchResponse? {
        val javaProxy = parseProxySpec(proxySpec) ?: return null
        return try {
            val client: OkHttpClient = app.baseClient.newBuilder()
                .proxy(javaProxy)
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .callTimeout(timeoutSec + 2, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()

            val reqBuilder = Request.Builder().url(url)
            buildHeaders(referer, extraHeaders).forEach { (k, v) -> reqBuilder.header(k, v) }
            client.newCall(reqBuilder.build()).execute().use { res ->
                HtmlFetchResponse(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    finalUrl = res.request.url.toString(),
                    contentType = safeMimeForLog(res.header("Content-Type")),
                )
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            null
        }
    }

    private suspend fun harvestCandidateProxies(): List<String> = coroutineScope {
        val perSourceLists = PROXY_SOURCES.map { (proto, feedUrl) ->
            async(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(feedUrl)
                        .header("User-Agent", DESKTOP_UA)
                        .build()
                    val client = app.baseClient.newBuilder()
                        .connectTimeout(4, TimeUnit.SECONDS)
                        .readTimeout(5, TimeUnit.SECONDS)
                        .callTimeout(7, TimeUnit.SECONDS)
                        .build()
                    client.newCall(req).execute().use { res ->
                        if (!res.isSuccessful) return@async emptyList()
                        res.body?.string().orEmpty()
                            .lineSequence()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains(":") }
                            .take(150)
                            .map { line -> if (line.contains("://")) line else "$proto://$line" }
                            .toList()
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    emptyList()
                }
            }
        }.map { it.await() }

        // Round-robin across feeds, but keep the initial probe bounded. Testing every
        // scraped endpoint can outlive CloudStream's 120-second main-page timeout.
        Anime4UpProxyPolicy.selectCandidates(
            sourceLists = perSourceLists,
            excluded = deadProxies,
        )
    }

    private suspend fun discoverWorkingProxyAndFetch(
        url: String,
        referer: String?,
        extraHeaders: Map<String, String>,
        requireSiteSignature: Boolean,
        validator: ((String) -> Boolean)? = null
    ): HtmlFetchResponse? {
        val candidates = harvestCandidateProxies()
        if (candidates.isEmpty()) return null

        Log.i(TAG, "Testing ${candidates.size} multi-source proxies for ${safeHostForLog(url)}")
        val firstWinner = CompletableDeferred<Pair<String, HtmlFetchResponse>?>()
        val sem = Semaphore(36)
        var resolvedHtml: HtmlFetchResponse? = null

        try {
            coroutineScope {
                val tasks = candidates.map { spec ->
                    async(Dispatchers.IO) {
                        if (firstWinner.isCompleted && workingProxies.size >= 4) return@async
                        sem.withPermit {
                            if (firstWinner.isCompleted && workingProxies.size >= 4) return@withPermit
                            val res = proxyGet(url, spec, referer, extraHeaders, timeoutSec = 4)
                            if (res != null) {
                                val valid = res.code in 200..399 &&
                                    !isCloudflareChallenge(res.code, res.body) &&
                                    (!requireSiteSignature || isValidAnime4UpHtml(res.body)) &&
                                    (validator == null || validator(res.body))
                                if (valid) {
                                    if (!workingProxies.contains(spec)) {
                                        workingProxies.add(0, spec)
                                    }
                                    firstWinner.complete(spec to res)
                                } else {
                                    deadProxies.add(spec)
                                }
                            } else {
                                deadProxies.add(spec)
                            }
                        }
                    }
                }

                val watchdog = async {
                    tasks.forEach { runCatching { it.await() } }
                    if (!firstWinner.isCompleted) firstWinner.complete(null)
                }

                val winnerPair = firstWinner.await()
                tasks.forEach { it.cancel() }
                watchdog.cancel()

                if (winnerPair != null) {
                    savePrefs()
                    Log.i(TAG, "Selected working proxy: ${winnerPair.first} (pool=${workingProxies.size})")
                    resolvedHtml = winnerPair.second
                }
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            // Return resolvedHtml if captured before a non-cancellation failure.
        }
        return resolvedHtml
    }

    // =========================================================================
    // Silent Android WebView Cloudflare Cookie Solver
    // =========================================================================

    private data class WebViewSolveResult(val cookies: String?, val userAgent: String?)

    private fun findActiveActivity(): Activity? {
        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            val activitiesField = activityThreadClass.getDeclaredField("mActivities").apply { isAccessible = true }
            val activities = activitiesField.get(activityThread) as? Map<*, *> ?: return null
            for (record in activities.values) {
                if (record == null) continue
                val actField = record.javaClass.getDeclaredField("activity").apply { isAccessible = true }
                val act = actField.get(record) as? Activity
                if (act != null && !act.isFinishing && !act.isDestroyed) return act
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun solveCloudflareWithWebView(
        activity: Activity,
        targetUrl: String,
        initialUa: String
    ): WebViewSolveResult? = suspendCoroutine { continuation ->
        Handler(Looper.getMainLooper()).post {
            val rootView = activity.findViewById<ViewGroup>(android.R.id.content) ?: run {
                continuation.resume(null)
                return@post
            }

            var finished = false
            val handler = Handler(Looper.getMainLooper())
            val webView = try {
                WebView(activity)
            } catch (_: Throwable) {
                continuation.resume(null)
                return@post
            }

            webView.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            webView.alpha = 0.01f
            webView.translationX = 10000f
            webView.translationY = 10000f

            val actualUa = runCatching {
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    userAgentString = initialUa
                }
                webView.settings.userAgentString
            }.getOrDefault(initialUa)

            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)

            fun finish() {
                if (finished) return
                finished = true
                runCatching { cookieManager.flush() }
                val cookies = runCatching { cookieManager.getCookie(targetUrl) }.getOrNull()
                runCatching {
                    handler.removeCallbacksAndMessages(null)
                    rootView.removeView(webView)
                    webView.destroy()
                }
                continuation.resume(WebViewSolveResult(cookies, actualUa))
            }

            handler.postDelayed({ finish() }, 18_000L)

            fun pollClearance() {
                if (finished) return
                val c = runCatching { cookieManager.getCookie(webView.url ?: targetUrl) }.getOrNull()
                if (!c.isNullOrBlank() && c.contains("cf_clearance")) {
                    finish()
                    return
                }
                val clickBoxJs = """
                    (function(){
                        try {
                            var box = document.querySelector("html > body > div:nth-of-type(1) > div > div:nth-of-type(2) > div");
                            if (!box) return "";
                            var r = box.getBoundingClientRect();
                            if (r.width === 0 && r.height === 0) return "";
                            return (r.left + 28) + "," + (r.top + r.height / 2);
                        } catch (e) { return ""; }
                    })();
                """.trimIndent()
                runCatching {
                    webView.evaluateJavascript(clickBoxJs) { res ->
                        val coords = res?.removeSurrounding("\"")?.split(",")
                        val cx = coords?.getOrNull(0)?.toFloatOrNull()
                        val cy = coords?.getOrNull(1)?.toFloatOrNull()
                        if (cx != null && cy != null) {
                            val density = activity.resources.displayMetrics.density
                            val now = SystemClock.uptimeMillis()
                            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cx * density, cy * density, 0)
                            val up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, cx * density, cy * density, 0)
                            webView.dispatchTouchEvent(down)
                            webView.dispatchTouchEvent(up)
                            down.recycle()
                            up.recycle()
                        }
                    }
                }
                handler.postDelayed({ pollClearance() }, 1500L)
            }

            webView.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pollClearance()
                }
            }

            runCatching {
                rootView.addView(webView)
                webView.loadUrl(targetUrl)
            }.onFailure {
                finish()
            }
        }
    }
}
