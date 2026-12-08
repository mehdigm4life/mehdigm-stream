package com.anime4up

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONTokener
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
 *  3. Multi-source HTTP/SOCKS5 proxy harvester, pool & concurrent tester across 9 feeds
 *     when Cloudflare challenges the client's IP/VPN.
 */
object Anime4UpNetwork {
    private const val TAG = "Anime4UpNet"
    private const val PREFS_NAME = "anime4up_net_prefs_v3"
    private const val KEY_CF_COOKIES = "cf_cookies"
    private const val KEY_CF_UA = "cf_ua"
    private const val KEY_WORKING_PROXIES = "working_proxies_pool"
    private const val KEY_MAIN_ORIGIN = "main_origin"
    private const val REDIRECT_PORTAL_URL = "https://anime4up.bond/"
    private const val REDIRECT_PORTAL_ORIGIN = "https://anime4up.bond"
    private const val REDIRECT_START_DELAY_MS = 350L
    private const val REDIRECT_TIMEOUT_MS = 20_000L

    private data class PostFormResponse(
        val code: Int,
        val body: String,
        val finalUrl: String,
    )

    private fun safeHostForLog(url: String): String =
        runCatching { URI(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: "<unknown-host>"

    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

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

    @Volatile
    private var cachedMainOrigin: String? = null

    @Volatile
    private var lastRedirectAttemptAt = 0L

    @Volatile
    private var lastSuccessfulRedirectAt = 0L

    @Volatile
    private var redirectAttemptSequence = 0L

    @Volatile
    private var lastCompletedRedirectAttemptSequence = 0L

    @Volatile
    private var redirectDiscoveryInFlight = false

    private val redirectScheduleLock = Any()
    private val redirectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workingProxies = CopyOnWriteArrayList<String>()
    private val proxyFailCounts = ConcurrentHashMap<String, Int>()
    private val proxyMutex = Mutex()
    private val cfMutex = Mutex()
    private val redirectMutex = Mutex()
    private val deadProxies = ConcurrentHashMap.newKeySet<String>()

    fun init(context: Context) {
        appContext = context.applicationContext
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            cachedCookies = prefs.getString(KEY_CF_COOKIES, null)
            cachedUa = prefs.getString(KEY_CF_UA, DEFAULT_UA) ?: DEFAULT_UA
            cachedMainOrigin = Anime4UpSiteUrls.rememberDiscoveredMainOrigin(
                prefs.getString(KEY_MAIN_ORIGIN, null)
            )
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
                .putString(KEY_MAIN_ORIGIN, cachedMainOrigin)
                .apply()
        }
    }

    /**
     * Schedules redirect discovery without holding up a page request. The current origin is returned
     * immediately; successful discoveries update the shared cache for subsequent provider calls.
     */
    fun refreshCurrentMainOriginInBackground(): String? {
        if (!shouldStartRedirectDiscovery(SystemClock.elapsedRealtime()) || redirectMutex.isLocked) {
            return cachedMainOrigin
        }

        synchronized(redirectScheduleLock) {
            val scheduledAt = SystemClock.elapsedRealtime()
            if (!shouldStartRedirectDiscovery(scheduledAt) || redirectMutex.isLocked) {
                return cachedMainOrigin
            }
            val attemptSequenceAtSchedule = redirectAttemptSequence
            lastRedirectAttemptAt = scheduledAt
            redirectDiscoveryInFlight = true

            redirectScope.launch {
                try {
                    delay(REDIRECT_START_DELAY_MS)
                    // A forced refresh triggered by a failed page fetch may have taken over while
                    // this check was waiting; don't run a duplicate hidden WebView navigation.
                    if (redirectAttemptSequence == attemptSequenceAtSchedule) {
                        discoverCurrentMainOriginNow(expectedAttemptSequence = attemptSequenceAtSchedule)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // Keep using the last known domain; the retry policy will schedule another check.
                } finally {
                    synchronized(redirectScheduleLock) {
                        redirectDiscoveryInFlight = false
                    }
                }
            }
        }
        return cachedMainOrigin
    }

    private fun shouldStartRedirectDiscovery(nowElapsedMs: Long): Boolean =
        Anime4UpRedirectDiscoveryPolicy.shouldStart(
            nowElapsedMs = nowElapsedMs,
            lastAttemptElapsedMs = lastRedirectAttemptAt,
            lastSuccessfulElapsedMs = lastSuccessfulRedirectAt,
            inFlight = redirectDiscoveryInFlight
        )

    /**
     * Non-forced callers only schedule discovery. Forced calls are reserved for recovery paths
     * such as a failed page fetch or an episode URL on a host not yet validated by the portal.
     */
    suspend fun resolveCurrentMainOrigin(force: Boolean = false): String? {
        if (!force) return refreshCurrentMainOriginInBackground()
        return discoverCurrentMainOriginNow()
    }

    /** Resolves the site's current host through its official landing-page link in a hidden WebView. */
    private suspend fun discoverCurrentMainOriginNow(expectedAttemptSequence: Long? = null): String? {
        val completedSequenceAtCall = lastCompletedRedirectAttemptSequence
        val resolverWasInFlight = redirectMutex.isLocked
        return redirectMutex.withLock {
            if (expectedAttemptSequence != null && redirectAttemptSequence != expectedAttemptSequence) {
                return@withLock cachedMainOrigin
            }
            if (resolverWasInFlight &&
                lastCompletedRedirectAttemptSequence > completedSequenceAtCall
            ) {
                return@withLock cachedMainOrigin
            }

            val attemptSequence = redirectAttemptSequence + 1
            redirectAttemptSequence = attemptSequence
            lastRedirectAttemptAt = SystemClock.elapsedRealtime()
            try {
                val activity = findActiveActivity() ?: return@withLock cachedMainOrigin
                val discovered = try {
                    discoverMainOriginWithWebView(activity, cachedUa)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
                val verifiedOrigin = Anime4UpSiteUrls.rememberDiscoveredMainOrigin(discovered)
                if (verifiedOrigin != null) {
                    cachedMainOrigin = verifiedOrigin
                    lastSuccessfulRedirectAt = SystemClock.elapsedRealtime()
                    savePrefs()
                    Log.i(TAG, "Resolved current Anime4Up host: ${safeHostForLog(verifiedOrigin)}")
                }
                cachedMainOrigin
            } finally {
                lastCompletedRedirectAttemptSequence = attemptSequence
            }
        }
    }

    fun buildHeaders(referer: String? = null, extraHeaders: Map<String, String> = emptyMap()): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = cachedUa
        headers["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        headers["Accept-Language"] = "ar,en-US;q=0.9,en;q=0.8"
        headers["Sec-Ch-Ua"] = "\"Chromium\";v=\"124\", \"Google Chrome\";v=\"124\", \"Not-A.Brand\";v=\"99\""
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

    fun isValidAnime4UpHtml(body: String): Boolean {
        if (body.length < 800) return false
        val low = body.lowercase()
        if (low.contains("<title>just a moment") || low.contains("<title>attention required")) return false
        return low.contains("anime4up") ||
            low.contains("anime-card-container") ||
            low.contains("anime-details") ||
            low.contains("episode-servers") ||
            body.contains("الحلقة")
    }

    suspend fun fetchDocument(url: String, referer: String? = null): Document? = withContext(Dispatchers.IO) {
        val html = fetchHtml(url, referer) ?: return@withContext null
        Jsoup.parse(html, url)
    }

    /**
     * Submits the site's same-origin A4SL form requests (watch and download server resolution).
     * The endpoint is restricted to an approved Anime4Up origin, and request fields are never
     * included in logs because the per-episode media IDs are opaque access handles.
     */
    suspend fun postForm(url: String, referer: String, fields: Map<String, String>): String? =
        withContext(Dispatchers.IO) {
            val targetOrigin = Anime4UpSiteUrls.originOf(url) ?: return@withContext null
            if (Anime4UpSiteUrls.originOf(referer) != targetOrigin || fields.isEmpty() || fields.size > 8) {
                return@withContext null
            }

            val requestHeaders = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                "Origin" to targetOrigin,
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
            for (proxySpec in workingProxies.toList().take(12)) {
                val response = proxyPost(url, body, proxySpec, referer, requestHeaders, timeoutSec = 14)
                accepted(response)?.let {
                    proxyFailCounts.remove(proxySpec)
                    return@withContext it
                }
            }

            // If the direct POST hit a Cloudflare challenge, let the existing WebView flow refresh
            // the site's clearance cookie, then repeat the same same-origin request once.
            if (direct?.code?.let { it in setOf(401, 403, 429, 503) } == true) {
                cfMutex.withLock {
                    val activity = findActiveActivity()
                    if (activity != null) {
                        val solved = solveCloudflareWithWebView(activity, referer, cachedUa)
                        if (!solved?.cookies.isNullOrBlank()) {
                            cachedCookies = solved!!.cookies
                            if (!solved.userAgent.isNullOrBlank()) cachedUa = solved.userAgent
                            savePrefs()
                            accepted(directPost(url, body, referer, requestHeaders))
                                ?.let { return@withContext it }
                        }
                    }
                }
            }
            null
        }

    suspend fun fetchHtml(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        requireSiteSignature: Boolean = true,
        validator: ((String) -> Boolean)? = null
    ): String? = withContext(Dispatchers.IO) {
        fun isAcceptable(code: Int, body: String): Boolean {
            if (code !in 200..399) return false
            if (isCloudflareChallenge(code, body)) return false
            if (requireSiteSignature && !isValidAnime4UpHtml(body)) return false
            if (validator != null && !validator(body)) return false
            return true
        }

        // 1. Try direct connection first (fastest path for residential/mobile connections)
        directGet(url, referer, extraHeaders)?.let { (code, body) ->
            if (isAcceptable(code, body)) {
                return@withContext body
            }
        }

        // 2. Try verified working proxies from pool (tolerate transient hiccups up to 3 strikes)
        for (proxySpec in workingProxies.toList()) {
            if (deadProxies.contains(proxySpec)) {
                workingProxies.remove(proxySpec)
                continue
            }
            val attempt = proxyGet(url, proxySpec, referer, extraHeaders, timeoutSec = 14)
                ?: proxyGet(url, proxySpec, referer, extraHeaders, timeoutSec = 14)
            if (attempt != null) {
                val (code, body) = attempt
                if (isAcceptable(code, body)) {
                    proxyFailCounts.remove(proxySpec)
                    return@withContext body
                }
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

        // 3. Try silent Android WebView Cloudflare Cookie Solver if an Activity is available
        cfMutex.withLock {
            directGet(url, referer, extraHeaders)?.let { (code, body) ->
                if (isAcceptable(code, body)) {
                    return@withContext body
                }
            }

            val activity = findActiveActivity()
            if (activity != null) {
                val solved = solveCloudflareWithWebView(activity, url, cachedUa)
                if (!solved?.cookies.isNullOrBlank()) {
                    cachedCookies = solved!!.cookies
                    if (!solved.userAgent.isNullOrBlank()) cachedUa = solved.userAgent
                    savePrefs()

                    directGet(url, referer, extraHeaders)?.let { (code, body) ->
                        if (isAcceptable(code, body)) {
                            return@withContext body
                        }
                    }
                }
            }
        }

        // 4. Multi-source Proxy Harvester & Concurrent Failover
        proxyMutex.withLock {
            for (proxySpec in workingProxies.toList()) {
                if (deadProxies.contains(proxySpec)) continue
                proxyGet(url, proxySpec, referer, extraHeaders, timeoutSec = 14)?.let { (code, body) ->
                    if (isAcceptable(code, body)) {
                        proxyFailCounts.remove(proxySpec)
                        return@withContext body
                    }
                }
            }

            if (deadProxies.size > 600) {
                deadProxies.clear()
            }

            discoverWorkingProxyAndFetch(url, referer, extraHeaders, requireSiteSignature, validator)
        }
    }

    private fun directGet(
        url: String,
        referer: String?,
        extraHeaders: Map<String, String>
    ): Pair<Int, String>? {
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
                val body = res.body?.string().orEmpty()
                res.code to body
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.d(TAG, "directGet failed for ${safeHostForLog(url)} (${e.javaClass.simpleName})")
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
                )
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.d(TAG, "directPost failed (${e.javaClass.simpleName})")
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
    ): Pair<Int, String>? {
        val javaProxy = parseProxySpec(proxySpec) ?: return null
        return try {
            val client: OkHttpClient = app.baseClient.newBuilder()
                .proxy(javaProxy)
                .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .callTimeout(timeoutSec + 4, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()

            val reqBuilder = Request.Builder().url(url)
            buildHeaders(referer, extraHeaders).forEach { (k, v) -> reqBuilder.header(k, v) }
            client.newCall(reqBuilder.build()).execute().use { res ->
                val body = res.body?.string().orEmpty()
                res.code to body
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
                        .connectTimeout(7, TimeUnit.SECONDS)
                        .readTimeout(8, TimeUnit.SECONDS)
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
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }.map { it.await() }

        // Round-robin interleave across all feeds so every source gets tested immediately
        val interleaved = LinkedHashSet<String>()
        val maxLen = perSourceLists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (list in perSourceLists) {
                if (i < list.size) {
                    val spec = list[i]
                    if (!deadProxies.contains(spec)) {
                        interleaved.add(spec)
                    }
                }
            }
            if (interleaved.size >= 400) break
        }
        interleaved.toList()
    }

    private suspend fun discoverWorkingProxyAndFetch(
        url: String,
        referer: String?,
        extraHeaders: Map<String, String>,
        requireSiteSignature: Boolean,
        validator: ((String) -> Boolean)? = null
    ): String? {
        val candidates = harvestCandidateProxies()
        if (candidates.isEmpty()) return null

        Log.i(TAG, "Testing ${candidates.size} multi-source proxies for ${safeHostForLog(url)}")
        val firstWinner = CompletableDeferred<Pair<String, String>?>()
        val sem = Semaphore(36)
        var resolvedHtml: String? = null

        try {
            coroutineScope {
                val tasks = candidates.map { spec ->
                    async(Dispatchers.IO) {
                        if (firstWinner.isCompleted && workingProxies.size >= 4) return@async
                        sem.withPermit {
                            if (firstWinner.isCompleted && workingProxies.size >= 4) return@withPermit
                            val res = proxyGet(url, spec, referer, extraHeaders, timeoutSec = 9)
                            if (res != null) {
                                val (code, body) = res
                                val valid = code in 200..399 &&
                                    !isCloudflareChallenge(code, body) &&
                                    (!requireSiteSignature || isValidAnime4UpHtml(body)) &&
                                    (validator == null || validator(body))
                                if (valid) {
                                    if (!workingProxies.contains(spec)) {
                                        workingProxies.add(0, spec)
                                    }
                                    firstWinner.complete(spec to body)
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
        } catch (_: Throwable) {
            // Return resolvedHtml if captured before cancellation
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

    private fun javascriptString(value: String?): String? {
        if (value.isNullOrBlank()) return null
        return runCatching { JSONTokener(value).nextValue() as? String }.getOrNull()
    }

    private suspend fun discoverMainOriginWithWebView(
        activity: Activity,
        initialUa: String
    ): String? = suspendCancellableCoroutine { continuation ->
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            if (!continuation.isActive) return@post
            val rootView = runCatching {
                activity.findViewById<ViewGroup>(android.R.id.content)
            }.getOrNull()
            if (rootView == null || activity.isFinishing || activity.isDestroyed) {
                continuation.resume(null)
                return@post
            }

            var finished = false
            var targetRequested = false
            var lookupInProgress = false
            var webView: WebView? = null
            val handler = Handler(Looper.getMainLooper())
            val startedAt = SystemClock.elapsedRealtime()

            fun finish(origin: String?) {
                if (finished) return
                finished = true
                handler.removeCallbacksAndMessages(null)
                webView?.let { view ->
                    runCatching { view.stopLoading() }
                    runCatching { rootView.removeView(view) }
                    runCatching { view.destroy() }
                }
                webView = null
                if (continuation.isActive) continuation.resume(origin)
            }

            continuation.invokeOnCancellation {
                mainHandler.post { finish(null) }
            }

            val view = try {
                WebView(activity)
            } catch (_: Throwable) {
                finish(null)
                return@post
            }
            webView = view
            view.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            view.alpha = 0f
            view.translationX = 10_000f
            view.translationY = 10_000f
            view.isFocusable = false
            view.isFocusableInTouchMode = false
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

            val webViewReady = runCatching {
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    blockNetworkImage = true
                    loadsImagesAutomatically = false
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    allowFileAccess = false
                    allowContentAccess = false
                    userAgentString = initialUa
                }
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(view, true)
            }.isSuccess
            if (!webViewReady) {
                finish(null)
                return@post
            }

            var inspectPortal: ((WebView) -> Unit)? = null

            fun inspectSiteTitle(page: WebView, origin: String) {
                if (finished) return
                runCatching {
                    page.evaluateJavascript("document.title || ''") { result ->
                        if (finished) return@evaluateJavascript
                        val title = javascriptString(result).orEmpty().lowercase(Locale.ROOT)
                        if (title.contains("anime4up") || title.contains("انمي فور اب")) {
                            finish(origin)
                        } else if (SystemClock.elapsedRealtime() - startedAt >= REDIRECT_TIMEOUT_MS) {
                            finish(null)
                        } else {
                            handler.postDelayed({ inspectSiteTitle(page, origin) }, 500L)
                        }
                    }
                }.onFailure {
                    finish(null)
                }
            }

            inspectPortal = portal@{ page ->
                if (finished || targetRequested || lookupInProgress) return@portal
                lookupInProgress = true
                runCatching {
                    page.evaluateJavascript(Anime4UpRedirectResolver.MAIN_LINK_SCRIPT) { result ->
                        lookupInProgress = false
                        if (finished) return@evaluateJavascript
                        val candidate = Anime4UpSiteUrls.mainOriginOf(javascriptString(result))
                        if (candidate == null || candidate == REDIRECT_PORTAL_ORIGIN) {
                            if (SystemClock.elapsedRealtime() - startedAt >= REDIRECT_TIMEOUT_MS) {
                                finish(null)
                            } else {
                                handler.postDelayed({ inspectPortal?.invoke(page) }, 500L)
                            }
                            return@evaluateJavascript
                        }

                        targetRequested = true
                        runCatching { page.loadUrl("$candidate/") }.onFailure { finish(null) }
                    }
                }.onFailure {
                    lookupInProgress = false
                    finish(null)
                }
            }

            val inspectPage: (WebView, String?) -> Unit = pageCheck@{ page, reportedUrl ->
                if (finished) return@pageCheck
                val activeUrl = page.url?.takeIf { it.isNotBlank() } ?: reportedUrl
                val origin = Anime4UpSiteUrls.mainOriginOf(activeUrl)
                if (origin == null) {
                    finish(null)
                } else if (origin == REDIRECT_PORTAL_ORIGIN) {
                    inspectPortal?.invoke(page)
                } else {
                    inspectSiteTitle(page, origin)
                }
            }

            view.webViewClient = object : WebViewClient() {
                override fun onPageStarted(page: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(page, url, favicon)
                }

                override fun onPageFinished(page: WebView?, url: String?) {
                    super.onPageFinished(page, url)
                    if (page != null) inspectPage(page, url)
                }
            }

            handler.postDelayed({ finish(null) }, REDIRECT_TIMEOUT_MS)
            runCatching {
                rootView.addView(view)
                view.loadUrl(REDIRECT_PORTAL_URL)
            }.onFailure {
                finish(null)
            }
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
