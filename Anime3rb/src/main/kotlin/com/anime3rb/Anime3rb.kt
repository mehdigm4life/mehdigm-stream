package com.anime3rb

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.app.Dialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import kotlin.coroutines.resume

class Anime3rb(private val context: Context) : MainAPI() {
    override var mainUrl = "https://anime3rb.com"
    override var name = "أنمي عرب (Anime3rb)"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    companion object {
        const val TAG = "Anime3rb"
        @Volatile private var savedCookies: String = ""
        @Volatile private var savedCookiesUserAgent: String = ""
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        private const val CLOUDFLARE_TIMEOUT_MS = 180_000L
        private const val CF_SESSION_PREFS = "anime3rb_cf_session_v1"
        private const val KEY_CF_COOKIES = "cf_cookies"
        private const val KEY_CF_ORIGIN = "cf_origin"
        private const val KEY_CF_USER_AGENT = "cf_user_agent"
        val TITLE_EP_REGEX = Regex("الحلق(?:ة|ه)\\s*[0-9٠-٩۰-۹]+")
    }

    private data class WebViewChallengeResult(
        val html: String,
        val cookies: String?,
    )

    private val cloudflareMutex = Mutex()
    private val cloudflareSessionPreferences by lazy {
        context.applicationContext.getSharedPreferences(CF_SESSION_PREFS, Context.MODE_PRIVATE)
    }
    private val userAgent: String by lazy {
        runCatching {
            WebSettings.getDefaultUserAgent(context)
                .replace("; wv)", ")")
                .replace("Version/4.0 ", "")
                .replace(" Version/4.0", "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }.getOrNull()?.takeIf(String::isNotBlank) ?: USER_AGENT
    }

    private fun storedCloudflareSession(): Anime3rbCloudflareSession? {
        val preferences = cloudflareSessionPreferences
        val rawCookies = preferences.getString(KEY_CF_COOKIES, null)
        val rawOrigin = preferences.getString(KEY_CF_ORIGIN, null)
        val rawUserAgent = preferences.getString(KEY_CF_USER_AGENT, null)
        val session = Anime3rbCookieSession.createSession(rawCookies, rawOrigin, rawUserAgent)
        if (session == null && (rawCookies != null || rawOrigin != null || rawUserAgent != null)) {
            clearStoredCloudflareSession()
        }
        return session
    }

    private fun currentSiteCookies(targetUrl: String = "$mainUrl/"): String {
        val activeUserAgent = userAgent
        if (savedCookiesUserAgent.isNotBlank() && savedCookiesUserAgent != activeUserAgent) {
            savedCookies = ""
        }
        savedCookiesUserAgent = activeUserAgent
        if (!isAnime3rbUrl(targetUrl)) return ""

        val persisted = storedCloudflareSession()
            ?.takeIf { it.matches(targetUrl, mainUrl, activeUserAgent) }
            ?.cookieHeader
        // A persisted snapshot was written only after WebView verification, so let it replace
        // any older Cloudflare values retained in the in-memory response-cookie jar.
        savedCookies = Anime3rbParser.mergeRequestCookieHeader(savedCookies, persisted).orEmpty()
        return savedCookies
    }

    private fun saveCloudflareSession(cookieHeader: String?): Boolean {
        val session = Anime3rbCookieSession.createSession(cookieHeader, mainUrl, userAgent) ?: return false
        return runCatching {
            cloudflareSessionPreferences.edit()
                .putString(KEY_CF_COOKIES, session.cookieHeader)
                .putString(KEY_CF_ORIGIN, session.siteOrigin)
                .putString(KEY_CF_USER_AGENT, session.userAgent)
                .commit()
        }.getOrDefault(false)
    }

    private fun clearStoredCloudflareSession() {
        runCatching {
            cloudflareSessionPreferences.edit()
                .remove(KEY_CF_COOKIES)
                .remove(KEY_CF_ORIGIN)
                .remove(KEY_CF_USER_AGENT)
                .apply()
        }
    }

    private fun clearRejectedCloudflareSession(rejectedCookies: String) {
        val rejectedClearance = Anime3rbCookieSession.clearanceValue(rejectedCookies) ?: return
        if (Anime3rbCookieSession.clearanceValue(savedCookies) == rejectedClearance) {
            savedCookies = Anime3rbCookieSession.removeCloudflareCookies(savedCookies).orEmpty()
        }
        val persistedClearance = Anime3rbCookieSession.clearanceValue(storedCloudflareSession()?.cookieHeader)
        if (persistedClearance == rejectedClearance) clearStoredCloudflareSession()
    }

    override val mainPage = mainPageOf(
        "$mainUrl/" to "الرئيسية"
    )

    private fun cleanTitleText(text: String): String = Anime3rbParser.cleanTitleText(text)

    private fun siteHeaders(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        referer?.takeIf(String::isNotBlank)?.let { put("Referer", it) }
        currentSiteCookies(referer?.takeIf(::isAnime3rbUrl) ?: "$mainUrl/")
            .takeIf(String::isNotBlank)
            ?.let { put("Cookie", it) }
    }

    private fun refreshedHeaders(
        headers: Map<String, String>,
        targetUrl: String = "$mainUrl/",
    ): Map<String, String> = headers.toMutableMap().apply {
        remove("Cookie")
        currentSiteCookies(targetUrl).takeIf(String::isNotBlank)?.let { put("Cookie", it) }
    }

    private fun responseHeader(headers: Headers, name: String): String? = headers[name]

    private fun rememberResponseCookies(headers: Headers, targetUrl: String) {
        if (!isAnime3rbUrl(targetUrl)) return
        val currentCookies = currentSiteCookies(targetUrl)
        savedCookies = Anime3rbParser.mergeCookieHeader(
            currentCookies,
            responseHeader(headers, "set-cookie"),
        ).orEmpty()
    }

    private fun rememberWebViewCookies(cookies: String?) {
        val currentCookies = currentSiteCookies()
        savedCookies = Anime3rbParser.mergeRequestCookieHeader(currentCookies, cookies).orEmpty()
    }

    private fun isAnime3rbUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return scheme == "https" && uri.port in listOf(-1, 443) &&
            (host == "anime3rb.com" || host.endsWith(".anime3rb.com"))
    }

    private suspend fun getTextSmart(
        url: String,
        headers: Map<String, String> = siteHeaders("$mainUrl/"),
        challengePageUrl: String = url,
    ): String? {
        val response = try {
            app.get(url, headers = headers)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        val body = response.text
        rememberResponseCookies(response.headers, url)
        val mitigated = responseHeader(response.headers, "cf-mitigated")
        if (Anime3rbParser.isCloudflareChallenge(response.code, body, mitigated)) {
            if (!isAnime3rbUrl(challengePageUrl)) return null
            val cookiesBeforeWait = currentSiteCookies(challengePageUrl)
            return cloudflareMutex.withLock {
                if (!isAnime3rbUrl(challengePageUrl)) return@withLock null

                // A concurrent request may have solved the challenge while this one waited for
                // the WebView gate. Retry once with the newly persisted, verified cookies first.
                val currentCookies = currentSiteCookies(challengePageUrl)
                if (currentCookies != cookiesBeforeWait) {
                    val refreshed = try {
                        app.get(url, headers = refreshedHeaders(headers, url))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        return@withLock null
                    }
                    rememberResponseCookies(refreshed.headers, url)
                    val refreshedMitigated = responseHeader(refreshed.headers, "cf-mitigated")
                    if (refreshed.code in 200..399 && refreshed.text.isNotBlank() &&
                        !Anime3rbParser.isCloudflareChallenge(refreshed.code, refreshed.text, refreshedMitigated)
                    ) {
                        return@withLock refreshed.text
                    }
                    if (!Anime3rbParser.isCloudflareChallenge(
                            refreshed.code,
                            refreshed.text,
                            refreshedMitigated,
                        )
                    ) {
                        return@withLock null
                    }
                }

                clearRejectedCloudflareSession(currentSiteCookies(challengePageUrl))
                val browserResult = solveCloudflareWithWebView(challengePageUrl) ?: return@withLock null
                rememberWebViewCookies(browserResult.cookies)
                if (Anime3rbCookieSession.clearanceValue(browserResult.cookies) != null) {
                    saveCloudflareSession(browserResult.cookies)
                }
                if (browserResult.html.isNotBlank() &&
                    !Anime3rbParser.isCloudflareChallenge(200, browserResult.html)
                ) {
                    return@withLock browserResult.html
                }

                val retry = try {
                    app.get(url, headers = refreshedHeaders(headers, url))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@withLock null
                }
                rememberResponseCookies(retry.headers, url)
                retry.text.takeIf {
                    retry.code in 200..399 && it.isNotBlank() &&
                        !Anime3rbParser.isCloudflareChallenge(
                            retry.code,
                            it,
                            responseHeader(retry.headers, "cf-mitigated"),
                        )
                }
            }
        }

        return body.takeIf {
            response.code in 200..399 && it.isNotBlank() &&
                !Anime3rbParser.isCloudflareChallenge(response.code, it, mitigated)
        }
    }

    private suspend fun postJsonSmart(
        url: String,
        headers: Map<String, String>,
        payload: Any,
        challengePageUrl: String,
    ): String? {
        val response = try {
            app.post(url, headers = headers, json = payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        val body = response.text
        rememberResponseCookies(response.headers, url)
        val mitigated = responseHeader(response.headers, "cf-mitigated")
        if (Anime3rbParser.isCloudflareChallenge(response.code, body, mitigated)) {
            if (!isAnime3rbUrl(challengePageUrl)) return null
            val cookiesBeforeWait = currentSiteCookies(challengePageUrl)
            return cloudflareMutex.withLock {
                if (!isAnime3rbUrl(challengePageUrl)) return@withLock null

                val currentCookies = currentSiteCookies(challengePageUrl)
                if (currentCookies != cookiesBeforeWait) {
                    val refreshed = try {
                        app.post(url, headers = refreshedHeaders(headers, url), json = payload)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        return@withLock null
                    }
                    rememberResponseCookies(refreshed.headers, url)
                    val refreshedMitigated = responseHeader(refreshed.headers, "cf-mitigated")
                    if (refreshed.code == 200 && refreshed.text.isNotBlank() &&
                        !Anime3rbParser.isCloudflareChallenge(refreshed.code, refreshed.text, refreshedMitigated)
                    ) {
                        return@withLock refreshed.text
                    }
                    if (!Anime3rbParser.isCloudflareChallenge(
                            refreshed.code,
                            refreshed.text,
                            refreshedMitigated,
                        )
                    ) {
                        return@withLock null
                    }
                }

                clearRejectedCloudflareSession(currentSiteCookies(challengePageUrl))
                val browserResult = solveCloudflareWithWebView(challengePageUrl) ?: return@withLock null
                rememberWebViewCookies(browserResult.cookies)
                if (Anime3rbCookieSession.clearanceValue(browserResult.cookies) != null) {
                    saveCloudflareSession(browserResult.cookies)
                }
                if (browserResult.html.isNotBlank() &&
                    !Anime3rbParser.isCloudflareChallenge(200, browserResult.html)
                ) {
                    return@withLock browserResult.html
                }

                val retry = try {
                    app.post(url, headers = refreshedHeaders(headers, url), json = payload)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@withLock null
                }
                rememberResponseCookies(retry.headers, url)
                retry.text.takeIf {
                    retry.code == 200 && it.isNotBlank() &&
                        !Anime3rbParser.isCloudflareChallenge(
                            retry.code,
                            it,
                            responseHeader(retry.headers, "cf-mitigated"),
                        )
                }
            }
        }

        return body.takeIf {
            response.code == 200 && it.isNotBlank() &&
                !Anime3rbParser.isCloudflareChallenge(response.code, it, mitigated)
        }
    }

    private suspend fun getDocumentSmart(url: String): Document? {
        val html = getTextSmart(url, siteHeaders("$mainUrl/")) ?: return null
        return Jsoup.parse(html, url)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun solveCloudflareWithWebView(url: String): WebViewChallengeResult? =
        suspendCancellableCoroutine { continuation ->
            val activity = (context as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
                ?: CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
            if (activity == null || !isAnime3rbUrl(url)) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            val initialCookies = currentSiteCookies(url)

            val handler = Handler(Looper.getMainLooper())
            var cancelCurrent: (() -> Unit)? = null
            continuation.invokeOnCancellation {
                handler.post { cancelCurrent?.invoke() }
            }

            activity.runOnUiThread {
                if (!continuation.isActive) return@runOnUiThread
                if (activity.isFinishing || activity.isDestroyed) {
                    continuation.resume(null)
                    return@runOnUiThread
                }

                val dialog = Dialog(activity)
                val webView = try {
                    WebView(activity)
                } catch (_: Exception) {
                    if (continuation.isActive) continuation.resume(null)
                    return@runOnUiThread
                }
                var finished = false
                var pageHasChallenge = true
                var pageIsReady = false
                var pollingStarted = false
                var lastObservedUrl = ""
                var clearSince: Long? = null
                var pollPage: (() -> Unit)? = null

                fun complete(result: WebViewChallengeResult?) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    runCatching { webView.stopLoading() }
                    runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                    runCatching { webView.destroy() }
                    runCatching { dialog.dismiss() }
                    if (continuation.isActive) continuation.resume(result)
                }
                cancelCurrent = { complete(null) }

                fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

                val instruction = TextView(activity).apply {
                    text = "أكمل اختبار Cloudflare يدويًا داخل الصفحة. ستُغلق النافذة بعد نجاح التحقق ويُعاد الطلب تلقائيًا."
                    textSize = 14f
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val controls = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val continueButton = Button(activity).apply {
                    text = "متابعة"
                    setOnClickListener {
                        if (pageHasChallenge || !pageIsReady) {
                            Toast.makeText(activity, "أكمل اختبار Cloudflare أولاً", Toast.LENGTH_SHORT).show()
                        } else {
                            pollPage?.invoke()
                        }
                    }
                }
                val cancelButton = Button(activity).apply {
                    text = "إلغاء"
                    setOnClickListener { complete(null) }
                }
                controls.addView(cancelButton)
                controls.addView(continueButton)

                val content = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    addView(instruction, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ))
                    addView(webView, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f,
                    ))
                    addView(controls, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ))
                }

                dialog.setTitle("التحقق من Cloudflare")
                dialog.setCancelable(false)
                dialog.setCanceledOnTouchOutside(false)
                dialog.setContentView(content)
                dialog.setOnDismissListener {
                    if (!finished) complete(null)
                }

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(false)
                    userAgentString = userAgent
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }
                webView.isFocusable = true
                webView.isFocusableInTouchMode = true
                webView.webChromeClient = WebChromeClient()

                val cookieManager = CookieManager.getInstance()
                runCatching {
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(webView, true)
                    initialCookies.split(';').map(String::trim).filter { it.contains('=') }.forEach { pair ->
                        cookieManager.setCookie(mainUrl, "$pair; Path=/; Secure")
                    }
                    cookieManager.flush()
                }

                fun capturePage() {
                    if (finished) return
                    webView.evaluateJavascript(
                        "document.documentElement ? document.documentElement.outerHTML : ''",
                    ) { rawHtml ->
                        if (finished) return@evaluateJavascript
                        val html = runCatching { JSONTokener(rawHtml ?: "null").nextValue() as? String }
                            .getOrNull()
                            .orEmpty()
                        if (html.isBlank() || Anime3rbParser.isCloudflareChallenge(200, html)) {
                            pageHasChallenge = true
                            instruction.text = "أكمل اختبار Cloudflare يدويًا داخل الصفحة، ثم انتظر إعادة تحميل الموقع."
                            return@evaluateJavascript
                        }

                        runCatching { cookieManager.flush() }
                        val rootCookies = runCatching { cookieManager.getCookie("$mainUrl/") }.getOrNull()
                        val pageCookies = runCatching { cookieManager.getCookie(url) }.getOrNull()
                        val cookies = Anime3rbParser.mergeRequestCookieHeader(rootCookies, pageCookies)
                        complete(WebViewChallengeResult(html, cookies))
                    }
                }

                pollPage = {
                    if (!finished) {
                        val inspectScript = """
                            (function() {
                                try {
                                    var d = document;
                                    var html = (d.documentElement && d.documentElement.outerHTML || '').toLowerCase();
                                    var title = (d.title || '').toLowerCase();
                                    var challenge = html.indexOf('__cf_chl') >= 0 ||
                                        html.indexOf('cf-chl-') >= 0 ||
                                        html.indexOf('challenge-platform') >= 0 ||
                                        html.indexOf('checking your browser') >= 0 ||
                                        html.indexOf('just a moment') >= 0 ||
                                        html.indexOf('verify you are human') >= 0 ||
                                        title.indexOf('checking your browser') >= 0 ||
                                        title.indexOf('just a moment') >= 0 ||
                                        (html.indexOf('cf-turnstile') >= 0 && html.indexOf('challenges.cloudflare.com') >= 0);
                                    var cards = d.querySelectorAll('.titles-list .title-card, a.simple-title-card').length;
                                    return d.readyState + '|' + (challenge ? '1' : '0') + '|' + cards;
                                } catch (e) {
                                    return 'loading|1|0';
                                }
                            })();
                        """.trimIndent()
                        webView.evaluateJavascript(inspectScript) { rawState ->
                            if (finished) return@evaluateJavascript
                            val state = runCatching { JSONTokener(rawState ?: "null").nextValue() as? String }
                                .getOrNull()
                                .orEmpty()
                                .split('|')
                            val currentUrl = webView.url.orEmpty()
                            val ready = state.getOrNull(0) == "complete"
                            val resultCount = state.getOrNull(2)?.toIntOrNull() ?: 0
                            pageHasChallenge = state.getOrNull(1) != "0"
                            pageIsReady = ready && currentUrl.isNotBlank() && currentUrl != "about:blank"
                            val now = SystemClock.elapsedRealtime()

                            if (currentUrl != lastObservedUrl) {
                                lastObservedUrl = currentUrl
                                clearSince = null
                            }
                            if (pageHasChallenge) {
                                clearSince = null
                                instruction.text = "أكمل اختبار Cloudflare يدويًا داخل الصفحة، ثم انتظر إعادة تحميل الموقع."
                            } else if (pageIsReady) {
                                val clearAt = clearSince ?: now.also { clearSince = it }
                                val waitMs = when {
                                    currentUrl.contains("/search", ignoreCase = true) && resultCount > 0 -> 1_000L
                                    currentUrl.contains("/search", ignoreCase = true) -> 2_600L
                                    else -> 1_200L
                                }
                                if (now - clearAt >= waitMs) {
                                    capturePage()
                                    return@evaluateJavascript
                                }
                                instruction.text = "تم تحميل الموقع؛ جارٍ جلب الصفحة ونتائج البحث…"
                            }
                            handler.postDelayed({ pollPage?.invoke() }, 450L)
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, pageUrl, favicon)
                        clearSince = null
                        pageIsReady = false
                    }

                    override fun onPageFinished(view: WebView?, pageUrl: String?) {
                        super.onPageFinished(view, pageUrl)
                        if (!pollingStarted) {
                            pollingStarted = true
                            pollPage?.invoke()
                        }
                    }
                }

                handler.postDelayed({ complete(null) }, CLOUDFLARE_TIMEOUT_MS)
                try {
                    dialog.show()
                    dialog.window?.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                    webView.loadUrl(url)
                } catch (_: Exception) {
                    complete(null)
                }
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val doc = getDocumentSmart(request.data) ?: return null
        val homeSets = mutableListOf<HomePageList>()

        val pinnedHeader = doc.selectFirst("h2:contains(الأنميات المثبتة)")
        val pinnedList = pinnedHeader?.parent()?.parent()?.parent()?.select(".glide__slide:not(.glide__slide--clone) a.video-card")?.mapNotNull {
            toSearchResult(it)
        }
        if (!pinnedList.isNullOrEmpty()) {
            homeSets.add(HomePageList("الأنميات المثبتة", pinnedList))
        }

        val latestList = doc.select("#videos a.video-card").mapNotNull {
            toSearchResult(it)
        }
        if (latestList.isNotEmpty()) {
            homeSets.add(HomePageList("أحدث الحلقات", latestList))
        }

        val addedHeader = doc.selectFirst("h3:contains(آخر الأنميات المضافة)")
        val addedList = addedHeader?.parent()?.parent()?.parent()?.select(".glide__slide:not(.glide__slide--clone) a.video-card")?.mapNotNull {
            toSearchResult(it)
        }
        if (!addedList.isNullOrEmpty()) {
            homeSets.add(HomePageList("آخر الأنميات المضافة", addedList))
        }

        return newHomePageResponse(homeSets, false)
    }

    private fun toSearchResult(element: Element): SearchResponse? {
        return try {
            val title = cleanTitleText(element.select("h3.title-name").text())
            if (title.isBlank()) return null
            val href = Anime3rbParser.absoluteUrl(element.attr("href"), mainUrl) ?: return null
            val posterUrl = Anime3rbParser.imageUrl(element, mainUrl)
            val episodeNum = Anime3rbParser.episodeNumber(
                element.selectFirst("p.number, .episode-number")?.text(),
                element.attr("data-episode-number"),
            )
            val typeText = element.select(".badge, .type, [data-type]").text()
            val type = if (Anime3rbParser.isMovie(title, typeText, href)) TvType.AnimeMovie else TvType.Anime

            newAnimeSearchResponse(title, href, type) {
                this.posterUrl = posterUrl
                if (type != TvType.AnimeMovie) addDubStatus(false, episodeNum)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return emptyList()

        // The HAR shows the current search page is /search?q=… and can itself return a
        // Cloudflare challenge; try that complete page first so the visible WebView can solve it.
        val searchUrl = Anime3rbParser.searchPageUrl(cleanQuery, mainUrl)
        val searchPageHtml = getTextSmart(
            searchUrl,
            headers = siteHeaders("$mainUrl/"),
            challengePageUrl = searchUrl,
        )
        val pageResults = searchPageHtml?.let(::searchResponsesFromHtml).orEmpty()
        if (pageResults.isNotEmpty()) return pageResults

        // Keep Livewire as a compatibility fallback for search fragments that are rendered only
        // after the query is updated on the home page.
        val mainDoc = getDocumentSmart(mainUrl) ?: return emptyList()
        val scriptTag = mainDoc.selectFirst("script[src*=livewire.min.js]")
        val csrfToken = scriptTag?.attr("data-csrf") ?: return emptyList()
        val form = mainDoc.selectFirst("form[wire:id]") ?: return emptyList()
        val snapshotRaw = form.attr("wire:snapshot").takeIf(String::isNotBlank) ?: return emptyList()
        val snapshot = org.jsoup.parser.Parser.unescapeEntities(snapshotRaw, true)

        val headers = siteHeaders("$mainUrl/").toMutableMap().apply {
            put("Accept", "*/*")
            put("Content-Type", "application/json")
            put("Origin", mainUrl)
        }
        val payload = mapOf(
            "_token" to csrfToken,
            "components" to listOf(
                mapOf(
                    "snapshot" to snapshot,
                    "updates" to mapOf("query" to cleanQuery),
                    "calls" to emptyList<Any>(),
                ),
            ),
        )
        val responseBody = postJsonSmart(
            url = "$mainUrl/livewire/update",
            headers = headers,
            payload = payload,
            challengePageUrl = searchUrl,
        ) ?: return emptyList()
        val html = Anime3rbParser.extractLivewireHtml(responseBody) ?: responseBody
        return searchResponsesFromHtml(html)
    }

    private fun searchResponsesFromHtml(html: String): List<SearchResponse> =
        Anime3rbParser.parseSearchResults(html, mainUrl).map { item ->
            val type = if (Anime3rbParser.isMovie(item.title, item.typeText, item.url)) {
                TvType.AnimeMovie
            } else {
                TvType.Anime
            }
            newAnimeSearchResponse(item.title, item.url, type) {
                this.posterUrl = item.posterUrl
            }
        }

    override suspend fun load(url: String): LoadResponse? {
        val doc = getDocumentSmart(url) ?: return null
        val title = cleanTitleText(TITLE_EP_REGEX.replace(doc.selectFirst("h1")?.text().orEmpty(), ""))
            .ifBlank { return null }
        val posterElement = doc.selectFirst("img[alt*='بوستر'], .anime-poster img, .poster img, .cover img")
        val poster = Anime3rbParser.imageUrl(posterElement, url)
            ?: Anime3rbParser.absoluteUrl(
                doc.selectFirst("meta[property=og:image]")?.attr("content"),
                url,
            )
        val desc = doc.selectFirst("p.synopsis")?.text()
            ?: doc.selectFirst("meta[name=description]")?.attr("content")
            ?: ""
        val episodeInfo = Anime3rbParser.parseEpisodes(doc, url)
        val typeText = doc.select(".badge, .type, [data-type], .anime-type").text()

        if (Anime3rbParser.isMovie(title, typeText, url)) {
            val movieData = episodeInfo.firstOrNull()?.url ?: url
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.plot = desc
            }
        }

        val episodes = episodeInfo.map { info ->
            newEpisode(info.url) {
                this.name = info.name
                this.episode = info.number
                this.posterUrl = info.posterUrl ?: poster
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = poster
            this.plot = desc
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeUrl = Anime3rbParser.absoluteUrl(data.trim(), mainUrl) ?: return false
        val html = getTextSmart(
            episodeUrl,
            headers = siteHeaders(episodeUrl),
            challengePageUrl = episodeUrl,
        ) ?: return false

        val emittedUrls = HashSet<String>()
        var found = false
        val candidates = Anime3rbParser.extractPlayerCandidates(html, episodeUrl)
        android.util.Log.i(TAG, "loadLinks $episodeUrl candidates=${candidates.size}")

        // Only expose actual player streams as playback servers. The site's
        // /download/<id> links are attachment endpoints; ExoPlayer gets HTTP 403
        // when it tries to open them as media, so they must not be mixed into
        // the player's server list.
        for (candidate in candidates) {
            if (Anime3rbParser.isDownloadUrl(candidate)) continue

            if (Anime3rbParser.isDirectMediaUrl(candidate)) {
                if (emittedUrls.add(candidate)) {
                    emitStream(
                        candidate,
                        Anime3rbParser.qualityLabel(null, candidate),
                        null,
                        episodeUrl,
                        callback,
                    )
                    found = true
                }
                continue
            }

            if (!Anime3rbParser.isPlayerPageCandidate(candidate, mainUrl)) continue
            if (emitFromPlayer(candidate, episodeUrl, emittedUrls, callback)) {
                found = true
            }
        }

        android.util.Log.i(TAG, "loadLinks found=$found emitted=${emittedUrls.size}")
        return found
    }

    private suspend fun emitFromPlayer(
        playerUrl: String,
        referer: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val host = runCatching { java.net.URI(playerUrl).host.orEmpty() }.getOrDefault("")
        val isVid3rbPlayer = host.equals("vid3rb.com", ignoreCase = true) ||
            host.endsWith(".vid3rb.com", ignoreCase = true)
        val isAnime3rbPlayer = host.equals("anime3rb.com", ignoreCase = true) ||
            host.endsWith(".anime3rb.com", ignoreCase = true)
        val referers = if (isVid3rbPlayer) listOf("$mainUrl/", referer) else listOf(referer, "$mainUrl/")

        for (pageReferer in referers) {
            val headers = Anime3rbParser.mediaRequestHeaders(
                playerUrl,
                pageReferer,
                userAgent,
                savedCookies,
            ).toMutableMap().apply {
                if (isVid3rbPlayer) {
                    put("Sec-Fetch-Dest", "iframe")
                    put("Sec-Fetch-Site", "cross-site")
                }
            }
            val playerHtml = if (isAnime3rbPlayer) {
                getTextSmart(
                    playerUrl,
                    headers = headers,
                    challengePageUrl = playerUrl,
                ) ?: continue
            } else {
                val response = try {
                    app.get(playerUrl, headers = headers)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
                response.text
            }
            val safePlayerUrl = Anime3rbParser.safeReferer(playerUrl) ?: "<invalid-player-url>"
            android.util.Log.i(TAG, "emitFromPlayer $safePlayerUrl len=${playerHtml.length}")

            var emittedAny = false
            for (source in Anime3rbParser.extractPlayerSources(playerHtml, playerUrl)) {
                if (source.premium || !emittedUrls.add(source.url)) continue
                emitStream(source.url, source.label, source.mimeType, playerUrl, callback)
                emittedAny = true
            }
            if (emittedAny) return true
        }
        return false
    }

    private suspend fun emitStream(
        url: String,
        label: String,
        mimeType: String?,
        referer: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        val type = when (Anime3rbParser.mediaKind(url, mimeType)) {
            Anime3rbMediaKind.M3U8 -> ExtractorLinkType.M3U8
            Anime3rbMediaKind.DASH -> ExtractorLinkType.DASH
            Anime3rbMediaKind.VIDEO -> ExtractorLinkType.VIDEO
        }
        val safeReferer = Anime3rbParser.safeReferer(referer).orEmpty()
        callback(
            newExtractorLink(
                source = name,
                name = "$name - $label",
                url = url,
                type = type,
            ) {
                this.referer = safeReferer
                this.headers = Anime3rbParser.mediaRequestHeaders(
                    url,
                    safeReferer,
                    userAgent,
                    savedCookies,
                )
                this.quality = qualityValue(label, url)
            },
        )
    }

    private fun qualityValue(label: String, url: String): Int = when (Anime3rbParser.qualityHeight(label, url)) {
        2160 -> Qualities.P2160.value
        1440 -> Qualities.P1440.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        576, 540, 480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        240 -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }
}
