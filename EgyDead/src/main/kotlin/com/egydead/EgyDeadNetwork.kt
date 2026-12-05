package com.egydead

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.dnsoverhttps.DnsOverHttps
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume

/**
 * Network and Cloudflare session transport for EgyDead (v27).
 *
 * Cloudflare clearance is acquired only in the user's visible WebView session. Its Cloudflare
 * cookies are snapshotted with the exact site origin and WebView User-Agent so a later app launch
 * can restore the session; a rejected challenge clears the snapshot and opens the existing
 * interactive verification window for renewal.
 */
object EgyDeadNetwork {
    private const val TAG = "EgyDeadNet"
    private const val BRIDGE_PATH = "/__egydead_bridge__"
    private const val BRIDGE_HTML =
        "<!doctype html><html><head><meta charset=\"utf-8\"><link rel=\"icon\" href=\"data:,\"></head><body>ok</body></html>"

    const val DEFAULT_BASE_URL = "https://tv11.egydead.live"
    private const val LEGACY_DEFAULT_DOMAIN_HOST = "tv10.egydead.live"
    const val HOME_LANDING_PATH = "/h3/"

    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    private const val HOME_DOC_TTL_MS = 90_000L
    private const val FAILED_SOLVE_COOLDOWN_MS = 15_000L
    private const val WEBVIEW_FETCH_TIMEOUT_MS = 22_000L
    private const val WEBVIEW_NAV_TIMEOUT_MS = 18_000L

    @Volatile
    private var activeBaseUrl: String? = null

    @Volatile
    private var savedCookies: String? = null

    @Volatile
    private var cachedWebViewUa: String? = null

    @Volatile
    private var lastFailedSolveAtMs: Long = 0L

    @Volatile
    private var lastDirectSolvedPage: Pair<String, String>? = null

    private val cfSolveEpoch = AtomicLong(0L)
    private val cfMutex = Mutex()
    private val homeDocMutex = Mutex()
    private val webViewInitMutex = Mutex()
    private val webViewNavMutex = Mutex()

    @Volatile
    private var cachedHomeDoc: Document? = null

    @Volatile
    private var cachedHomeDocAtMs: Long = 0L

    // Persistent hidden Chromium bridge WebView state
    @Volatile
    private var fetchWebView: WebView? = null

    @Volatile
    private var fetchAnchorOrigin: String? = null

    @Volatile
    private var webViewOwnerActivityRef: WeakReference<Activity>? = null

    @Volatile
    private var bridgeReadyDeferred: CompletableDeferred<Boolean>? = null

    private val lifecycleRegistered = AtomicBoolean(false)
    private val jsFetchBridge = JsFetchBridge()

    val currentUserAgent: String
        get() = resolveWebViewUserAgent()

    internal fun cleanWebViewUserAgent(rawUa: String): String {
        return rawUa
            .replace("; wv)", ")")
            .replace("Version/4.0 ", "")
            .replace(" Version/4.0", "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun resolveWebViewUserAgent(context: Context? = null): String {
        cachedWebViewUa?.let { return it }
        val ctx = context ?: EgyDeadPrefs.appContext ?: resolveActivity()
        if (ctx != null) {
            val rawUa = runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrNull()
            if (!rawUa.isNullOrBlank()) {
                val cleaned = cleanWebViewUserAgent(rawUa)
                if (cleaned.isNotBlank()) {
                    cachedWebViewUa = cleaned
                    return cleaned
                }
            }
        }
        return DEFAULT_USER_AGENT
    }

    data class RawResponse(
        val code: Int,
        val body: String,
        val finalUrl: String,
        val headers: Headers
    )

    private data class SiteWebResult(
        val code: Int,
        val body: String,
        val finalUrl: String,
        val error: String = ""
    )

    private class JsFetchBridge {
        val pending = ConcurrentHashMap<String, CompletableDeferred<SiteWebResult>>()

        @JavascriptInterface
        fun onComplete(reqId: String, status: Int, finalUrl: String, body: String, error: String) {
            pending.remove(reqId)?.complete(
                SiteWebResult(
                    code = status,
                    body = body,
                    finalUrl = finalUrl,
                    error = error
                )
            )
        }
    }

    private class NavDomBridge(
        private val onResult: (url: String, title: String, html: String) -> Unit
    ) {
        @JavascriptInterface
        fun onDom(url: String, title: String, html: String) {
            onResult(url, title, html)
        }
    }

    // =========================================================================
    // Sticky Cookie Jar (for OkHttp extractor client)
    // =========================================================================

    object StickyCookieJar : CookieJar {
        private val store = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val hostMap = store.getOrPut(url.host.lowercase()) { ConcurrentHashMap() }
            for (c in cookies) {
                hostMap[c.name] = c.value
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val hostMap = store[url.host.lowercase()] ?: return emptyList()
            return hostMap.mapNotNull { (name, value) ->
                runCatching {
                    Cookie.Builder()
                        .name(name)
                        .value(value)
                        .domain(url.host)
                        .path("/")
                        .build()
                }.getOrNull()
            }
        }

        fun clear() {
            store.clear()
        }
    }

    // =========================================================================
    // DNS-over-HTTPS + OkHttp Client (used by external video host extractors)
    // =========================================================================

    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val cloudflareDoh: DnsOverHttps by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://1.1.1.1/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1")
            )
            .build()
    }

    private val googleDoh: DnsOverHttps by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://8.8.8.8/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("8.8.4.4")
            )
            .build()
    }

    private object SmartDohDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull()
                ?.filter { !it.isLoopbackAddress && !it.isAnyLocalAddress }
                ?.takeIf { it.isNotEmpty() }
                ?.let { return it }

            runCatching { cloudflareDoh.lookup(hostname) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return it }

            runCatching { googleDoh.lookup(hostname) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?.let { return it }

            throw UnknownHostException("Unable to resolve $hostname via System DNS or DoH")
        }
    }

    private val permissiveTrustManager: X509TrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val permissiveSslSocketFactory = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(permissiveTrustManager), SecureRandom())
    }.socketFactory

    @Volatile
    private var cachedClientKey: String? = null

    @Volatile
    private var cachedClient: OkHttpClient? = null

    private fun parseCustomProxy(spec: String?): Proxy? {
        if (spec.isNullOrBlank()) return null
        return runCatching {
            val trimmed = spec.trim()
            val isSocks = trimmed.startsWith("socks", ignoreCase = true)
            val withoutScheme = trimmed
                .replace(Regex("^[a-zA-Z0-9]+://"), "")
                .substringAfterLast('@')
            val host = withoutScheme.substringBeforeLast(':').trim()
            val port = withoutScheme.substringAfterLast(':').trim().toIntOrNull() ?: return null
            if (host.isBlank() || port !in 1..65535) return null
            val addr = if (isSocks) {
                InetSocketAddress(InetAddress.getByName(host), port)
            } else {
                InetSocketAddress(host, port)
            }
            Proxy(if (isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP, addr)
        }.getOrNull()
    }

    val httpClient: OkHttpClient
        get() {
            val useProxy = EgyDeadPrefs.useProxy
            val proxySpec = if (useProxy) EgyDeadPrefs.customProxy.orEmpty() else ""
            val key = "$useProxy|$proxySpec"
            cachedClient?.let { if (cachedClientKey == key) return it }

            synchronized(this) {
                cachedClient?.let { if (cachedClientKey == key) return it }
                val builder = OkHttpClient.Builder()
                    .cookieJar(StickyCookieJar)
                    .dns(SmartDohDns)
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .writeTimeout(15, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .sslSocketFactory(permissiveSslSocketFactory, permissiveTrustManager)
                    .hostnameVerifier { _, _ -> true }

                if (useProxy) {
                    parseCustomProxy(proxySpec)?.let { builder.proxy(it) }
                }

                val built = builder.build()
                cachedClient = built
                cachedClientKey = key
                return built
            }
        }

    // =========================================================================
    // URL Normalization & Domain Helpers
    // =========================================================================

    fun invalidateDomainCache() {
        activeBaseUrl = null
        savedCookies = null
        lastFailedSolveAtMs = 0L
        lastDirectSolvedPage = null
        cachedHomeDoc = null
        cachedHomeDocAtMs = 0L
        cachedClientKey = null
        cachedClient = null
        fetchAnchorOrigin = null
        StickyCookieJar.clear()
        runCatching {
            Handler(Looper.getMainLooper()).post {
                destroyFetchWebViewMainThread()
            }
        }
    }

    fun getImageHeaders(): Map<String, String> {
        val base = getBaseUrl()
        val map = LinkedHashMap<String, String>()
        map["User-Agent"] = currentUserAgent
        map["Referer"] = "$base/"
        resolveStoredCookieHeader()?.let { map["Cookie"] = it }
        return map
    }

    fun encodeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return trimmed
        return try {
            val fixed = StringBuilder(trimmed.length + 16)
            var i = 0
            while (i < trimmed.length) {
                val ch = trimmed[i]
                when {
                    ch == '%' && i + 2 < trimmed.length &&
                        trimmed[i + 1].isHexDigit() && trimmed[i + 2].isHexDigit() -> {
                        fixed.append(trimmed, i, i + 3)
                        i += 3
                    }
                    ch == ' ' -> {
                        fixed.append("%20")
                        i++
                    }
                    ch.code > 127 || ch in "\"<>\\^`{|}" -> {
                        val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                        for (b in bytes) {
                            fixed.append(String.format("%%%02X", b.toInt() and 0xFF))
                        }
                        i++
                    }
                    else -> {
                        fixed.append(ch)
                        i++
                    }
                }
            }
            fixed.toString()
        } catch (_: Throwable) {
            trimmed
        }
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    fun originOf(url: String): String? = runCatching {
        val parsed = URI(encodeUrl(url))
        val scheme = parsed.scheme ?: return null
        val host = parsed.host ?: return null
        val port = if (parsed.port != -1 && parsed.port != 80 && parsed.port != 443) ":${parsed.port}" else ""
        "$scheme://$host$port"
    }.getOrNull()

    fun upgradeLegacyPath(url: String): String {
        return url
            .replace(Regex("(?i)(https?://[^/]+)/episode/"), "$1/episodes/")
            .replace(Regex("(?i)(https?://[^/]+)/season/"), "$1/seasons/")
            .replace(Regex("(?i)(https?://[^/]+)/serie/"), "$1/Series/")
            .replace(Regex("(?i)(https?://[^/]+)/assembly/"), "$1/film-series/")
    }

    private fun isCurrentEpisodeOrSeasonPath(url: String): Boolean {
        val parsed = runCatching { URI(encodeUrl(url)) }.getOrNull() ?: return false
        val host = parsed.host?.lowercase().orEmpty()
        val path = parsed.rawPath.orEmpty()
        return host.contains("egydead.") &&
            Regex("(?i)^/(?:episode|season)/").containsMatchIn(path)
    }

    fun rewriteToActiveBase(url: String): String {
        val base = getBaseUrl().trimEnd('/')
        val trimmed = url.trim()
        val absolute = if (trimmed.startsWith("/")) "$base$trimmed" else encodeUrl(trimmed)

        // Keep the live site's singular episode/season routes intact. The provider scrapes these
        // paths directly, and rewriting `/episode/...` to `/episodes/...` can turn a valid episode
        // URL into a page with no watch servers (including its MegaMax entry).
        val routed = if (isCurrentEpisodeOrSeasonPath(absolute)) absolute else upgradeLegacyPath(absolute)
        val parsed = runCatching { URI(routed) }.getOrNull() ?: return routed
        val host = parsed.host?.lowercase() ?: return routed
        return if (host.contains("egydead.")) {
            val rawPath = parsed.rawPath?.ifEmpty { "/" } ?: "/"
            val rawQuery = parsed.rawQuery?.let { "?$it" }.orEmpty()
            "$base$rawPath$rawQuery"
        } else {
            routed
        }
    }

    internal fun migrateDiscoveredDomain(domain: String?): String? {
        val normalized = EgyDeadPrefs.normalizeDomainOrigin(domain) ?: return null
        val host = runCatching { URI(normalized).host }.getOrNull()
        return if (host?.equals(LEGACY_DEFAULT_DOMAIN_HOST, ignoreCase = true) == true) {
            DEFAULT_BASE_URL
        } else {
            normalized
        }
    }

    fun getBaseUrl(): String {
        EgyDeadPrefs.customDomain?.let { return it }
        activeBaseUrl?.let { return it }
        val discovered = EgyDeadPrefs.discoveredDomain
        val initial = migrateDiscoveredDomain(discovered) ?: DEFAULT_BASE_URL
        if (discovered != null && initial != discovered) {
            EgyDeadPrefs.discoveredDomain = initial
        }
        activeBaseUrl = initial
        return initial
    }

    private fun updateActiveDomainFromUrl(landedUrl: String) {
        if (!EgyDeadPrefs.customDomain.isNullOrBlank()) return
        try {
            val nh = URL(landedUrl).host
            if (nh.isNotBlank() && nh.contains("egydead.", ignoreCase = true) &&
                !nh.equals("egydead.live", ignoreCase = true) &&
                !nh.equals("www.egydead.live", ignoreCase = true)
            ) {
                val newOrigin = "https://$nh"
                activeBaseUrl = newOrigin
                EgyDeadPrefs.discoveredDomain = newOrigin
            }
        } catch (_: Throwable) {
        }
    }

    internal fun encodeFormBody(formParams: Map<String, String>): String {
        return formParams.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
    }

    internal fun buildFetchConfigJson(
        reqId: String,
        url: String,
        method: String,
        referer: String?,
        body: String?,
        headers: Map<String, String>
    ): String {
        val hdrObj = JSONObject()
        for ((k, v) in headers) {
            val low = k.lowercase()
            if (low == "cookie" || low == "user-agent" || low == "host" || low == "origin" || low == "referer") {
                continue
            }
            hdrObj.put(k, v)
        }
        return JSONObject()
            .put("id", reqId)
            .put("url", url)
            .put("method", method)
            .put("referer", referer.orEmpty())
            .put("body", body.orEmpty())
            .put("headers", hdrObj)
            .toString()
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
    }

    // =========================================================================
    // Cloudflare Detection & HTML Validation
    // =========================================================================

    fun isCloudflareBlock(code: Int, body: String): Boolean {
        val hasPositiveDom = body.contains("movieItem") ||
            body.contains("singleTitle") ||
            body.contains("serversList") ||
            body.contains("ServersList") ||
            body.contains("EpsList")
        if (code in 200..299 && hasPositiveDom) return false
        if (code in listOf(403, 503, 429)) return true
        return !hasPositiveDom && (
            body.contains("Just a moment", ignoreCase = true) ||
                body.contains("Attention Required", ignoreCase = true) ||
                body.contains("<title>لحظة") ||
                (body.contains("cf-turnstile", ignoreCase = true) && body.contains("_cf_chl_", ignoreCase = true))
            )
    }

    fun isValidEgyDeadHtml(code: Int, body: String): Boolean {
        if (code !in 200..299 && code != 404) return false
        if (body.isBlank() || isCloudflareBlock(code, body)) return false
        val hasBrand = body.contains("ايجي ديد") || body.contains("egydead", ignoreCase = true)
        val hasDom = body.contains("movieItem") ||
            body.contains("BottomTitle") ||
            body.contains("serversList") ||
            body.contains("ServersList") ||
            body.contains("singleTitle") ||
            body.contains("EpsList") ||
            body.contains("posts-list") ||
            body.contains("MasterSingleMeta")
        return hasDom || (hasBrand && body.length > 4_000)
    }

    // =========================================================================
    // WebView Session Cookies & Targeted Clearance Refresh
    // =========================================================================

    private fun resolveStoredCookieHeader(): String? {
        val baseUrl = getBaseUrl()
        val persistedSession = EgyDeadPrefs.savedCloudflareSession()
            ?.takeIf { it.matches(baseUrl, currentUserAgent) }
            ?.cookieHeader
        val liveCookieHeader = runCatching {
            CookieManager.getInstance().getCookie(baseUrl)
        }.getOrNull()?.takeIf { it.isNotBlank() }
        val merged = EgyDeadCookieSession.mergeCookieHeaders(
            persistedSession,
            savedCookies,
            liveCookieHeader
        )
        if (merged != null) savedCookies = merged
        return merged
    }

    private fun syncCookiesFromCookieManager(targetUrl: String) {
        runCatching {
            val cookieStr = CookieManager.getInstance().getCookie(targetUrl) ?: return
            if (cookieStr.isNotBlank()) {
                savedCookies = cookieStr
                EgyDeadPrefs.saveCloudflareSession(cookieStr, targetUrl, currentUserAgent)
            }
        }
    }

    /** Rehydrates a verified, origin- and UA-matched snapshot into Chromium before the first fetch. */
    private suspend fun restorePersistedCloudflareSession(
        targetUrl: String,
        userAgent: String
    ): Boolean {
        val session = EgyDeadPrefs.savedCloudflareSession() ?: return false
        if (!session.matches(targetUrl, userAgent)) return false

        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        val existing = runCatching { manager.getCookie(targetUrl) }.getOrNull()
        val currentByName = EgyDeadCookieSession.parseCookieHeader(existing)
            .associateBy { it.name.lowercase() }
        val cookiesToRestore = EgyDeadCookieSession.parseCookieHeader(session.cookieHeader)
            .filter { currentByName[it.name.lowercase()]?.value != it.value }
        if (cookiesToRestore.isEmpty()) {
            if (!existing.isNullOrBlank()) savedCookies = existing
            return true
        }
        val secureOrigin = EgyDeadCookieSession.normalizeOrigin(targetUrl)
            ?.startsWith("https://", ignoreCase = true) == true

        val restored = withContext(Dispatchers.Main) {
            withTimeoutOrNull(4_000L) {
                suspendCancellableCoroutine<Boolean> { continuation ->
                    val cm = runCatching { CookieManager.getInstance() }.getOrNull()
                    if (cm == null) {
                        if (continuation.isActive) continuation.resume(false)
                        return@suspendCancellableCoroutine
                    }
                    cm.setAcceptCookie(true)
                    val remaining = java.util.concurrent.atomic.AtomicInteger(cookiesToRestore.size)
                    val allAccepted = AtomicBoolean(true)
                    fun finish(accepted: Boolean) {
                        if (!accepted) allAccepted.set(false)
                        if (remaining.decrementAndGet() == 0) {
                            runCatching { cm.flush() }
                            if (continuation.isActive) continuation.resume(allAccepted.get())
                        }
                    }
                    cookiesToRestore.forEach { cookie ->
                        runCatching {
                            cm.setCookie(targetUrl, cookie.asSetCookieHeader(secureOrigin)) {
                                finish(it)
                            }
                        }.onFailure {
                            finish(false)
                        }
                    }
                }
            } ?: false
        }
        if (restored) {
            runCatching { manager.getCookie(targetUrl) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { savedCookies = it }
        }
        return restored
    }

    /**
     * Removes only EgyDead's old clearance cookie. Clearing the global WebView cookie jar would
     * sign the user out of unrelated sites in the host app, and persisted copies can be stale or
     * bound to a different WebView User-Agent.
     */
    private suspend fun purgeSiteClearanceCookie(targetUrl: String) {
        savedCookies = savedCookies
            ?.split(';')
            ?.filterNot { it.trim().startsWith("cf_clearance=", ignoreCase = true) }
            ?.joinToString("; ")
            ?.takeIf { it.isNotBlank() }
        EgyDeadPrefs.clearStoredCookieCredentials()

        withContext(Dispatchers.Main) {
            withTimeoutOrNull(4_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val cm = runCatching { CookieManager.getInstance() }.getOrNull()
                    if (cm == null) {
                        if (cont.isActive) cont.resume(Unit)
                        return@suspendCancellableCoroutine
                    }
                    val host = runCatching { URI(targetUrl).host?.lowercase() }.getOrNull()
                    if (host.isNullOrBlank()) {
                        if (cont.isActive) cont.resume(Unit)
                        return@suspendCancellableCoroutine
                    }
                    val rootDomain = host.split('.').takeLast(2).joinToString(".")
                    val deletions = listOf(
                        "cf_clearance=; Max-Age=0; Path=/; Secure; HttpOnly; SameSite=None",
                        "cf_clearance=; Max-Age=0; Domain=$rootDomain; Path=/; Secure; HttpOnly; SameSite=None",
                        "cf_clearance=; Max-Age=0; Domain=.$rootDomain; Path=/; Secure; HttpOnly; SameSite=None"
                    ).distinct()
                    val remaining = java.util.concurrent.atomic.AtomicInteger(deletions.size)
                    for (cookie in deletions) {
                        runCatching {
                            cm.setCookie(targetUrl, cookie) {
                                if (remaining.decrementAndGet() == 0 && cont.isActive) {
                                    runCatching { cm.flush() }
                                    cont.resume(Unit)
                                }
                            }
                        }.onFailure {
                            if (remaining.decrementAndGet() == 0 && cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
        }
    }

    // =========================================================================
    // Raw OkHttp Helpers (used by external video extractors & headless tests)
    // =========================================================================

    private fun buildSiteHeaders(
        referer: String?,
        extraHeaders: Map<String, String> = emptyMap()
    ): MutableMap<String, String> {
        val base = getBaseUrl()
        val headers = mutableMapOf(
            "User-Agent" to currentUserAgent,
            "Referer" to encodeUrl(referer ?: base),
            "Accept-Language" to "ar,en-US;q=0.9"
        )
        resolveStoredCookieHeader()?.let { headers["Cookie"] = it }
        headers.putAll(extraHeaders)
        return headers
    }

    fun executeRawGet(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        client: OkHttpClient = httpClient
    ): RawResponse? {
        val safeUrl = encodeUrl(url)
        val reqBuilder = Request.Builder()
            .url(safeUrl)
            .get()
            .header("User-Agent", extraHeaders["User-Agent"] ?: currentUserAgent)
            .header(
                "Accept",
                extraHeaders["Accept"]
                    ?: "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
            )
            .header("Accept-Language", extraHeaders["Accept-Language"] ?: "ar,en-US;q=0.9,en;q=0.8")

        if (!referer.isNullOrBlank()) {
            reqBuilder.header("Referer", encodeUrl(referer))
        }
        if (!extraHeaders.containsKey("Cookie") && safeUrl.contains("egydead", ignoreCase = true)) {
            resolveStoredCookieHeader()?.let { reqBuilder.header("Cookie", it) }
        }
        for ((k, v) in extraHeaders) {
            reqBuilder.header(k, v)
        }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                RawResponse(
                    code = resp.code,
                    body = resp.body?.string().orEmpty(),
                    finalUrl = resp.request.url.toString(),
                    headers = resp.headers
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "GET failed for $safeUrl: ${t.message}")
            null
        }
    }

    fun executeRawPostForm(
        url: String,
        formFields: Map<String, String>,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        client: OkHttpClient = httpClient
    ): RawResponse? {
        val safeUrl = encodeUrl(url)
        val formBuilder = FormBody.Builder()
        for ((k, v) in formFields) {
            formBuilder.add(k, v)
        }

        val reqBuilder = Request.Builder()
            .url(safeUrl)
            .post(formBuilder.build())
            .header("User-Agent", extraHeaders["User-Agent"] ?: currentUserAgent)
            .header(
                "Accept",
                extraHeaders["Accept"]
                    ?: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            )
            .header("Accept-Language", extraHeaders["Accept-Language"] ?: "ar,en-US;q=0.9,en;q=0.8")

        if (!referer.isNullOrBlank()) {
            val safeRef = encodeUrl(referer)
            reqBuilder.header("Referer", safeRef)
            originOf(safeRef)?.let { reqBuilder.header("Origin", it) }
        }
        if (!extraHeaders.containsKey("Cookie") && safeUrl.contains("egydead", ignoreCase = true)) {
            resolveStoredCookieHeader()?.let { reqBuilder.header("Cookie", it) }
        }
        for ((k, v) in extraHeaders) {
            reqBuilder.header(k, v)
        }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                RawResponse(
                    code = resp.code,
                    body = resp.body?.string().orEmpty(),
                    finalUrl = resp.request.url.toString(),
                    headers = resp.headers
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "POST failed for $safeUrl: ${t.message}")
            null
        }
    }

    // =========================================================================
    // Persistent Hidden Chromium WebView Transport (`window.fetch` + Serialized Nav)
    // =========================================================================

    private fun resolveActivity(): Activity? {
        return try {
            CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
        } catch (_: Throwable) {
            null
        }
    }

    private fun registerLifecycleCleanupIfNeeded(activity: Activity) {
        if (!lifecycleRegistered.compareAndSet(false, true)) return
        runCatching {
            activity.application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityStarted(a: Activity) = Unit
                override fun onActivityResumed(a: Activity) = Unit
                override fun onActivityPaused(a: Activity) = Unit
                override fun onActivityStopped(a: Activity) = Unit
                override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(a: Activity) {
                    if (webViewOwnerActivityRef?.get() === a) {
                        destroyFetchWebViewMainThread()
                    }
                }
            })
        }
    }

    private fun destroyFetchWebViewMainThread() {
        val wv = fetchWebView
        fetchWebView = null
        fetchAnchorOrigin = null
        webViewOwnerActivityRef = null
        runCatching {
            (wv?.parent as? ViewGroup)?.removeView(wv)
            wv?.stopLoading()
            wv?.destroy()
        }
    }

    private suspend fun ensureFetchWebView(activity: Activity, targetOrigin: String): WebView? =
        webViewInitMutex.withLock {
            val cleanOrigin = targetOrigin.trimEnd('/')

            val existing = fetchWebView
            val existingOwner = webViewOwnerActivityRef?.get()
            if (existing != null &&
                existingOwner === activity &&
                !activity.isFinishing &&
                !activity.isDestroyed &&
                fetchAnchorOrigin == cleanOrigin
            ) {
                return@withLock existing
            }

            val activeUa = resolveWebViewUserAgent(activity)
            val readyDef = CompletableDeferred<Boolean>()
            bridgeReadyDeferred = readyDef

            val created = withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext null
                registerLifecycleCleanupIfNeeded(activity)

                var wv = fetchWebView
                if (wv == null || webViewOwnerActivityRef?.get() !== activity) {
                    destroyFetchWebViewMainThread()
                    val rootView = activity.findViewById<ViewGroup>(android.R.id.content)
                        ?: return@withContext null

                    wv = WebView(activity).apply {
                        layoutParams = ViewGroup.LayoutParams(1, 1)
                        alpha = 0f
                        translationX = 0f
                        translationY = 0f
                        isFocusable = false
                        isFocusableInTouchMode = false
                        isClickable = false

                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            userAgentString = activeUa
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(false)
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            loadsImagesAutomatically = false
                            blockNetworkImage = true
                            cacheMode = WebSettings.LOAD_DEFAULT
                        }

                        addJavascriptInterface(jsFetchBridge, "EgyBridge")

                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val path = request?.url?.path ?: return null
                                if (path == BRIDGE_PATH) {
                                    return WebResourceResponse(
                                        "text/html",
                                        "utf-8",
                                        200,
                                        "OK",
                                        mapOf("Cache-Control" to "no-store"),
                                        ByteArrayInputStream(BRIDGE_HTML.toByteArray(Charsets.UTF_8))
                                    )
                                }
                                if (path == "/favicon.ico") {
                                    return WebResourceResponse(
                                        "image/x-icon",
                                        "utf-8",
                                        204,
                                        "No Content",
                                        mapOf("Cache-Control" to "max-age=86400"),
                                        ByteArrayInputStream(ByteArray(0))
                                    )
                                }
                                return null
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (url != null && url.contains(BRIDGE_PATH)) {
                                    bridgeReadyDeferred?.complete(true)
                                }
                            }
                        }
                    }

                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(wv, true)

                    if (rootView.childCount > 0) {
                        rootView.addView(wv, 0)
                    } else {
                        rootView.addView(wv)
                    }
                    fetchWebView = wv
                    webViewOwnerActivityRef = WeakReference(activity)
                }

                wv.loadUrl("$cleanOrigin$BRIDGE_PATH")
                wv
            } ?: return@withLock null

            val anchored = withTimeoutOrNull(6_000L) { readyDef.await() } == true
            if (anchored) {
                fetchAnchorOrigin = cleanOrigin
                Log.d(TAG, "🌐 WebView bridge anchored at $cleanOrigin")
            }
            created
        }

    private suspend fun executeWebViewFetch(
        activity: Activity,
        method: String,
        targetUrl: String,
        formParams: Map<String, String>?,
        referer: String?,
        extraHeaders: Map<String, String>
    ): SiteWebResult? {
        val targetOrigin = originOf(targetUrl) ?: getBaseUrl()
        val wv = ensureFetchWebView(activity, targetOrigin) ?: return null

        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<SiteWebResult>()
        jsFetchBridge.pending[reqId] = deferred

        val fetchHeaders = LinkedHashMap<String, String>().apply {
            put(
                "Accept",
                extraHeaders["Accept"]
                    ?: "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
            )
            put("Accept-Language", extraHeaders["Accept-Language"] ?: "ar,en-US;q=0.9,en;q=0.8")
            if (method.equals("POST", ignoreCase = true)) {
                put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                put("X-Requested-With", "XMLHttpRequest")
            }
            putAll(extraHeaders)
        }

        val formBody = if (method.equals("POST", ignoreCase = true) && !formParams.isNullOrEmpty()) {
            encodeFormBody(formParams)
        } else {
            null
        }

        val cfgJson = buildFetchConfigJson(
            reqId = reqId,
            url = targetUrl,
            method = method.uppercase(),
            referer = referer?.let { encodeUrl(it) },
            body = formBody,
            headers = fetchHeaders
        )

        val jsCode = """
            (function(cfg) {
              try {
                var opts = {
                  method: cfg.method || "GET",
                  credentials: "include",
                  redirect: "follow",
                  headers: cfg.headers || {}
                };
                if (cfg.referer) {
                  try {
                    var refU = new URL(cfg.referer, location.href);
                    if (refU.origin === location.origin) {
                      opts.referrer = refU.href;
                    }
                  } catch (_e) {}
                }
                if (opts.method === "POST" && typeof cfg.body === "string") {
                  opts.body = cfg.body;
                }
                window.fetch(cfg.url, opts).then(function(resp) {
                  return resp.text().then(function(txt) {
                    EgyBridge.onComplete(cfg.id, resp.status || 0, resp.url || cfg.url, txt || "", "");
                  });
                }).catch(function(err) {
                  EgyBridge.onComplete(cfg.id, 0, cfg.url, "", String(err || "fetch_error"));
                });
              } catch (outerErr) {
                EgyBridge.onComplete(cfg.id, 0, cfg.url, "", String(outerErr || "outer_error"));
              }
            })($cfgJson);
        """.trimIndent()

        return try {
            withContext(Dispatchers.Main) {
                wv.evaluateJavascript(jsCode, null)
            }
            val res = withTimeoutOrNull(WEBVIEW_FETCH_TIMEOUT_MS) { deferred.await() }
            if (res != null && res.code in 200..299 && !isCloudflareBlock(res.code, res.body)) {
                syncCookiesFromCookieManager(res.finalUrl.ifBlank { targetUrl })
                updateActiveDomainFromUrl(res.finalUrl.ifBlank { targetUrl })
            }
            res
        } catch (t: Throwable) {
            Log.w(TAG, "executeWebViewFetch error for $targetUrl: ${t.message}")
            null
        } finally {
            jsFetchBridge.pending.remove(reqId)
        }
    }

    /**
     * Serialized 1-shot document navigation fallback (`Sec-Fetch-Mode: navigate`) guarded by
     * [webViewNavMutex] so multiple WebViews are never allocated concurrently.
     */
    private suspend fun loadHtmlViaWebViewNavigation(
        activity: Activity,
        targetUrl: String
    ): SiteWebResult? = webViewNavMutex.withLock {
        val activeUa = resolveWebViewUserAgent(activity)
        val resultDef = CompletableDeferred<SiteWebResult>()
        var tempWebView: WebView? = null
        var rootGroup: ViewGroup? = null
        val finished = AtomicBoolean(false)

        fun cleanupAndComplete(res: SiteWebResult) {
            if (!finished.compareAndSet(false, true)) return
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    tempWebView?.let { wv ->
                        rootGroup?.removeView(wv)
                        wv.stopLoading()
                        wv.destroy()
                    }
                }
            }
            resultDef.complete(res)
        }

        val started = withContext(Dispatchers.Main) {
            if (activity.isFinishing || activity.isDestroyed) return@withContext false
            val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return@withContext false
            rootGroup = root

            val wv = WebView(activity).apply {
                layoutParams = ViewGroup.LayoutParams(1, 1)
                alpha = 0f
                translationX = 0f
                translationY = 0f
                isFocusable = false
                isFocusableInTouchMode = false
                isClickable = false

                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    userAgentString = activeUa
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    loadsImagesAutomatically = false
                    blockNetworkImage = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                }

                addJavascriptInterface(
                    NavDomBridge { landedUrl, title, html ->
                        val finalU = landedUrl.ifBlank { targetUrl }
                        val blocked = isCloudflareBlock(200, html) ||
                            title.contains("Just a moment", ignoreCase = true) ||
                            title.contains("لحظة")
                        val status = if (blocked) 403 else if (html.isNotBlank()) 200 else 0
                        if (status == 200) {
                            syncCookiesFromCookieManager(finalU)
                            updateActiveDomainFromUrl(finalU)
                        }
                        cleanupAndComplete(SiteWebResult(status, html, finalU))
                    },
                    "EgyNavBridge"
                )

                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (finished.get() || view == null) return
                        view.evaluateJavascript(
                            "(function(){try{EgyNavBridge.onDom(location.href||'',document.title||'',document.documentElement?document.documentElement.outerHTML:'');}catch(e){EgyNavBridge.onDom('','','');}})();",
                            null
                        )
                    }
                }
            }

            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)

            tempWebView = wv
            if (root.childCount > 0) root.addView(wv, 0) else root.addView(wv)
            wv.loadUrl(targetUrl)
            true
        }

        if (!started) return@withLock null

        withTimeoutOrNull(WEBVIEW_NAV_TIMEOUT_MS) {
            resultDef.await()
        } ?: run {
            cleanupAndComplete(SiteWebResult(0, "", targetUrl, "nav_timeout"))
            null
        }
    }

    // =========================================================================
    // Single-Flight Interactive Cloudflare Verification Coordination
    // =========================================================================

    private suspend fun runSingleFlightSolverIfNeeded(
        activity: Activity,
        initialUrl: String,
        epochBefore: Long
    ): Pair<String, String?> {
        var updatedUrl = initialUrl
        var directHtml: String? = null

        cfMutex.withLock {
            if (cfSolveEpoch.get() != epochBefore) {
                updatedUrl = rewriteToActiveBase(updatedUrl)
                val cachedPair = lastDirectSolvedPage
                if (cachedPair != null && cachedPair.first.trimEnd('/').equals(updatedUrl.trimEnd('/'), ignoreCase = true)) {
                    directHtml = cachedPair.second
                }
                return@withLock
            }

            val now = System.currentTimeMillis()
            if (lastFailedSolveAtMs > 0L && now - lastFailedSolveAtMs < FAILED_SOLVE_COOLDOWN_MS) {
                return@withLock
            }
            if (activity.isFinishing || activity.isDestroyed) {
                return@withLock
            }

            // Tear down bridge WebView first so CloudflareSolver is the ONLY WebView on the GPU
            webViewInitMutex.withLock {
                withContext(Dispatchers.Main) {
                    destroyFetchWebViewMainThread()
                }
            }

            // Keep the host app's other WebView cookies intact; remove only stale EgyDead clearance.
            purgeSiteClearanceCookie(updatedUrl)

            val activeUa = resolveWebViewUserAgent(activity)
            Log.w(TAG, "Opening interactive Cloudflare verification for $updatedUrl")
            val solver = CloudflareSolver.solve(activity, updatedUrl, activeUa)
            val cookieValid = EgyDeadCookieSession.clearanceValue(solver?.cookies) != null
            val htmlValid = !solver?.html.isNullOrBlank() &&
                isValidEgyDeadHtml(200, solver?.html.orEmpty())

            if (solver != null && (cookieValid || htmlValid)) {
                val sessionUrl = solver.finalUrl.ifBlank { updatedUrl }
                if (solver.finalUrl.isNotBlank() && solver.finalUrl != updatedUrl) {
                    updateActiveDomainFromUrl(solver.finalUrl)
                    updatedUrl = rewriteToActiveBase(updatedUrl)
                }
                savedCookies = solver.cookies?.takeIf { it.isNotBlank() }
                if (cookieValid && !solver.cookies.isNullOrBlank() &&
                    !EgyDeadPrefs.saveCloudflareSession(solver.cookies, sessionUrl, activeUa)
                ) {
                    Log.w(TAG, "Cloudflare verification succeeded, but its session snapshot could not be saved")
                }
                if (htmlValid) {
                    directHtml = solver.html
                    lastDirectSolvedPage = solver.finalUrl.ifBlank { updatedUrl } to solver.html!!
                }
                lastFailedSolveAtMs = 0L
                cfSolveEpoch.incrementAndGet()
            } else {
                lastFailedSolveAtMs = System.currentTimeMillis()
            }
        }

        return updatedUrl to directHtml
    }

    private suspend fun executeSiteRequestOnAndroid(
        activity: Activity,
        method: String,
        initialUrl: String,
        formParams: Map<String, String>?,
        referer: String?,
        headers: Map<String, String>
    ): Document? {
        var currentUrl = initialUrl
        val isGet = method.equals("GET", ignoreCase = true)
        val epochBefore = cfSolveEpoch.get()
        restorePersistedCloudflareSession(currentUrl, resolveWebViewUserAgent(activity))

        // 1. Primary fast path: persistent Chromium WebView `window.fetch` (BoringSSL + HTTP/2)
        var res = executeWebViewFetch(activity, method, currentUrl, formParams, referer, headers)

        // 2. Cross-subdomain redirect (`code == 0`) fallback via serialized WebView navigation
        if (isGet && (res == null || res.code == 0)) {
            val navRes = loadHtmlViaWebViewNavigation(activity, currentUrl)
            if (navRes != null && navRes.code != 0) {
                res = navRes
                currentUrl = rewriteToActiveBase(currentUrl)
            }
        }

        // 3. A confirmed Cloudflare rejection clears the old session and opens visible verification.
        // Transport failures alone do not trigger the interactive WebView.
        if (res != null && isCloudflareBlock(res.code, res.body)) {
            val (postSolveUrl, directHtml) = runSingleFlightSolverIfNeeded(
                activity = activity,
                initialUrl = currentUrl,
                epochBefore = epochBefore
            )
            currentUrl = postSolveUrl

            if (isGet && !directHtml.isNullOrBlank() && !isCloudflareBlock(200, directHtml)) {
                return Jsoup.parse(directHtml, currentUrl)
            }

            res = executeWebViewFetch(activity, method, currentUrl, formParams, referer, headers)
            if (isGet && (res == null || res.code == 0 || isCloudflareBlock(res.code, res.body))) {
                val navRetry = loadHtmlViaWebViewNavigation(activity, currentUrl)
                if (navRetry != null && navRetry.code != 0) {
                    res = navRetry
                }
            }
        }

        val finalRes = res ?: return null
        return if (finalRes.code in 200..299 && finalRes.body.isNotBlank() && !isCloudflareBlock(finalRes.code, finalRes.body)) {
            val resolvedUrl = finalRes.finalUrl.ifBlank { currentUrl }
            updateActiveDomainFromUrl(resolvedUrl)
            Jsoup.parse(finalRes.body, resolvedUrl)
        } else {
            Log.w(TAG, "Site $method returned non-usable status=${finalRes.code} len=${finalRes.body.length} for $currentUrl")
            null
        }
    }

    // =========================================================================
    // Public Document Entry Points (`getHomeLandingDocument`, `fetchDocument`, `postDocument`)
    // =========================================================================

    suspend fun getHomeLandingDocument(forceRefresh: Boolean = false): Document? = homeDocMutex.withLock {
        val now = System.currentTimeMillis()
        val existing = cachedHomeDoc
        if (!forceRefresh && existing != null && now - cachedHomeDocAtMs < HOME_DOC_TTL_MS) {
            return@withLock existing
        }
        val base = getBaseUrl()
        val homeUrl = "${base.trimEnd('/')}$HOME_LANDING_PATH"
        val doc = fetchDocument(homeUrl, referer = "$base/")
        if (doc != null && doc.select("li.movieItem").isNotEmpty()) {
            cachedHomeDoc = doc
            cachedHomeDocAtMs = System.currentTimeMillis()
        }
        doc
    }

    suspend fun fetchDocument(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap()
    ): Document? = withContext(Dispatchers.IO) {
        val isSiteUrl = url.contains("egydead.", ignoreCase = true) || url.startsWith("/")
        val currentUrl = if (isSiteUrl) rewriteToActiveBase(url) else encodeUrl(url)

        if (!isSiteUrl) {
            val ext = executeRawGet(currentUrl, referer = referer, extraHeaders = headers)
            return@withContext if (ext != null && ext.body.isNotBlank() && !isCloudflareBlock(ext.code, ext.body)) {
                Jsoup.parse(ext.body, ext.finalUrl)
            } else {
                null
            }
        }

        val activity = resolveActivity()
        if (activity != null && !EgyDeadPrefs.useProxy) {
            return@withContext executeSiteRequestOnAndroid(
                activity = activity,
                method = "GET",
                initialUrl = currentUrl,
                formParams = null,
                referer = referer,
                headers = headers
            )
        }

        // Headless / custom-proxy fallback
        try {
            val reqHeaders = buildSiteHeaders(referer, headers)
            val res = app.get(currentUrl, headers = reqHeaders, timeout = 30)
            if (res.code in 200..299 && res.text.isNotBlank() && !isCloudflareBlock(res.code, res.text)) {
                updateActiveDomainFromUrl(res.url)
                res.document
            } else {
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Headless cfGet failed for $currentUrl: ${t.message}")
            null
        }
    }

    suspend fun postDocument(
        url: String,
        formParams: Map<String, String>,
        referer: String? = null,
        headers: Map<String, String> = emptyMap()
    ): Document? = withContext(Dispatchers.IO) {
        val isSiteUrl = url.contains("egydead.", ignoreCase = true) || url.startsWith("/")
        val currentUrl = if (isSiteUrl) rewriteToActiveBase(url) else encodeUrl(url)

        if (!isSiteUrl) {
            val ext = executeRawPostForm(currentUrl, formParams, referer = referer, extraHeaders = headers)
            return@withContext if (ext != null && ext.body.isNotBlank() && !isCloudflareBlock(ext.code, ext.body)) {
                Jsoup.parse(ext.body, ext.finalUrl)
            } else {
                null
            }
        }

        val postExtra = LinkedHashMap<String, String>().apply {
            put("X-Requested-With", "XMLHttpRequest")
            putAll(headers)
        }

        val activity = resolveActivity()
        if (activity != null && !EgyDeadPrefs.useProxy) {
            return@withContext executeSiteRequestOnAndroid(
                activity = activity,
                method = "POST",
                initialUrl = currentUrl,
                formParams = formParams,
                referer = referer ?: currentUrl,
                headers = postExtra
            )
        }

        // Headless / custom-proxy fallback
        try {
            val reqHeaders = buildSiteHeaders(referer ?: currentUrl, postExtra)
            val res = app.post(currentUrl, data = formParams, headers = reqHeaders, timeout = 30)
            if (res.code in 200..299 && res.text.isNotBlank() && !isCloudflareBlock(res.code, res.text)) {
                updateActiveDomainFromUrl(res.url)
                res.document
            } else {
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Headless cfPost failed for $currentUrl: ${t.message}")
            null
        }
    }
}
