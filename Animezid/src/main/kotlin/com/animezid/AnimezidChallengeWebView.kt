package com.animezid

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal data class AnimezidBrowserMediaLink(
    val url: String,
    val kind: AnimezidPlaybackSupport.MediaKind,
    val referer: String,
    val headers: Map<String, String>,
)

/** Hidden fallback that auto-starts eligible players and captures direct media requests. */
internal object AnimezidChallengeWebView {
    private const val TAG = "Animezid"
    private const val TIMEOUT_MS = 45_000L
    private const val SCAN_INTERVAL_MS = 1_200L
    private const val CAPTURE_QUIET_PERIOD_MS = 3_500L

    suspend fun open(
        url: String,
        provider: String,
        userAgent: String = USER_AGENT,
    ): List<AnimezidBrowserMediaLink> = suspendCancellableCoroutine { continuation ->
        val activity = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
        val target = runCatching { URI(url) }.getOrNull()
        val targetHost = target?.host?.lowercase(Locale.ROOT).orEmpty()
        val targetScheme = target?.scheme?.lowercase(Locale.ROOT).orEmpty()
        val decor = activity?.window?.decorView as? ViewGroup
        if (activity == null || decor == null || targetHost.isBlank() || targetScheme !in setOf("http", "https")) {
            android.util.Log.w(
                TAG,
                "playback.webview.unavailable provider=${AnimezidPlaybackSupport.providerLogLabel(provider)} activity=${activity != null}",
            )
            continuation.resume(emptyList())
            return@suspendCancellableCoroutine
        }

        val mainHandler = Handler(Looper.getMainLooper())
        val currentPage = AtomicReference(url)
        val captured = ConcurrentHashMap<String, AnimezidBrowserMediaLink>()
        val finished = AtomicBoolean(false)
        var browser: WebView? = null
        var scanTask: Runnable? = null
        var timeoutTask: Runnable? = null
        var settleTask: Runnable? = null

        fun complete(result: List<AnimezidBrowserMediaLink>) {
            if (!finished.compareAndSet(false, true)) return
            scanTask?.let(mainHandler::removeCallbacks)
            timeoutTask?.let(mainHandler::removeCallbacks)
            settleTask?.let(mainHandler::removeCallbacks)
            val webView = browser
            runCatching { webView?.stopLoading() }
            runCatching { (webView?.parent as? ViewGroup)?.removeView(webView) }
            runCatching { webView?.destroy() }
            if (continuation.isActive) continuation.resume(result)
        }

        fun scheduleCompletionAfterCaptureQuietPeriod() {
            if (finished.get() || captured.isEmpty()) return
            settleTask?.let(mainHandler::removeCallbacks)
            val observedCount = captured.size
            val task = Runnable {
                if (finished.get() || captured.isEmpty()) return@Runnable
                if (captured.size == observedCount) {
                    complete(captured.values.toList())
                } else {
                    scheduleCompletionAfterCaptureQuietPeriod()
                }
            }
            settleTask = task
            mainHandler.postDelayed(task, CAPTURE_QUIET_PERIOD_MS)
        }

        continuation.invokeOnCancellation {
            mainHandler.post { complete(emptyList()) }
        }

        activity.runOnUiThread {
            if (!continuation.isActive || finished.get()) return@runOnUiThread
            if (activity.isFinishing || activity.isDestroyed) {
                complete(emptyList())
                return@runOnUiThread
            }

            val webView = try {
                WebView(activity)
            } catch (_: Exception) {
                complete(emptyList())
                return@runOnUiThread
            }
            browser = webView
            val screenWidth = activity.resources.displayMetrics.widthPixels.coerceAtLeast(1)
            val screenHeight = activity.resources.displayMetrics.heightPixels.coerceAtLeast(1)
            try {
                decor.addView(webView, ViewGroup.LayoutParams(screenWidth, screenHeight))
            } catch (_: Exception) {
                complete(emptyList())
                return@runOnUiThread
            }
            webView.apply {
                alpha = 0f
                translationX = -screenWidth.toFloat()
                isClickable = false
                isFocusable = false
                isFocusableInTouchMode = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                setBackgroundColor(Color.TRANSPARENT)
                setOnTouchListener { _, _ -> false }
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
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            webView.webChromeClient = WebChromeClient()
            webView.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, pageUrl, favicon)
                    if (finished.get()) return
                    if (!pageUrl.isNullOrBlank()) currentPage.set(pageUrl)
                }

                override fun onPageFinished(view: WebView?, pageUrl: String?) {
                    super.onPageFinished(view, pageUrl)
                    if (finished.get()) return
                    if (!pageUrl.isNullOrBlank()) currentPage.set(pageUrl)
                    startPlayback(webView)
                    inspectPage(webView, currentPage.get(), captured, userAgent) { _, addedMedia ->
                        if (!finished.get() && addedMedia) {
                            scheduleCompletionAfterCaptureQuietPeriod()
                        }
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest,
                ): Boolean {
                    if (!request.isForMainFrame) return false
                    return !AnimezidPlaybackSupport.isAllowedChallengeWebViewNavigation(
                        request.url.toString(),
                        targetHost,
                        provider,
                    )
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest,
                ): android.webkit.WebResourceResponse? {
                    if (finished.get()) return null
                    if (request.method.equals("GET", ignoreCase = true)) {
                        val sizeBefore = captured.size
                        val requestUrl = request.url.toString()
                        addCandidate(requestUrl, null, request.requestHeaders.orEmpty(), currentPage.get(), captured, userAgent)
                        if (captured.size > sizeBefore) {
                            mainHandler.post { scheduleCompletionAfterCaptureQuietPeriod() }
                        }
                    }
                    return null
                }
            }

            runCatching {
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(webView, true)
                cookieManager.flush()
            }

            scanTask = object : Runnable {
                override fun run() {
                    if (finished.get()) return
                    startPlayback(webView)
                    inspectPage(webView, currentPage.get(), captured, userAgent) { _, addedMedia ->
                        if (!finished.get() && addedMedia) {
                            scheduleCompletionAfterCaptureQuietPeriod()
                        }
                    }
                    mainHandler.postDelayed(this, SCAN_INTERVAL_MS)
                }
            }.also(mainHandler::post)

            timeoutTask = Runnable { complete(captured.values.toList()) }.also {
                mainHandler.postDelayed(it, TIMEOUT_MS)
            }
            try {
                webView.loadUrl(url)
            } catch (_: Exception) {
                complete(captured.values.toList())
            }
        }
    }
    private fun startPlayback(webView: WebView) {
        val script = """
            (function() {
                const attempt = (media) => {
                    if (!media || !media.paused || media.ended) return;
                    if (!(media.currentSrc || media.src || media.querySelector('source'))) return;
                    media.muted = true;
                    media.playsInline = true;
                    try {
                        const result = media.play();
                        if (result && typeof result.catch === 'function') result.catch(() => {});
                    } catch (e) {}
                };
                try {
                    if (window.jwplayer) {
                        const player = window.jwplayer();
                        const state = player && player.getState ? player.getState() : '';
                        if (player && player.setMute) player.setMute(true);
                        if (player && player.play && !['playing', 'buffering', 'complete'].includes(state)) {
                            player.play(true);
                        }
                    }
                } catch (e) {}
                try {
                    if (window.videojs && window.videojs.players) {
                        Object.keys(window.videojs.players).forEach((key) => {
                            const player = window.videojs.players[key];
                            if (player && player.muted) player.muted(true);
                            if (player && player.volume) player.volume(0);
                            if (player && player.play && player.paused && player.paused() &&
                                !(player.ended && player.ended())) {
                                const result = player.play();
                                if (result && typeof result.catch === 'function') result.catch(() => {});
                            }
                        });
                    }
                } catch (e) {}
                try {
                    document.querySelectorAll('video, audio').forEach(attempt);
                } catch (e) {}
            })();
        """.trimIndent()
        runCatching { webView.evaluateJavascript(script, null) }
    }

    private fun inspectPage(
        webView: WebView,
        pageUrl: String,
        captured: MutableMap<String, AnimezidBrowserMediaLink>,
        userAgent: String,
        onFinished: (pageHasChallenge: Boolean, addedMedia: Boolean) -> Unit,
    ) {
        val initialMediaCount = captured.size
        val script = """
            (function() {
                const media = [];
                const add = (url, type) => {
                    if (typeof url === 'string' && url && !url.startsWith('blob:')) {
                        media.push({url: url, type: String(type || '')});
                    }
                };
                try {
                    document.querySelectorAll('video, audio, source').forEach((node) => {
                        add(node.currentSrc || node.src || node.getAttribute('src'),
                            node.getAttribute('type') || node.type || '');
                    });
                } catch (e) {}
                try {
                    if (window.jwplayer) {
                        const player = window.jwplayer();
                        const config = player && player.getConfig ? player.getConfig() : null;
                        (config && config.sources || []).forEach((source) => add(source.file || source.src, source.type));
                    }
                } catch (e) {}
                try {
                    if (window.videojs && window.videojs.players) {
                        Object.keys(window.videojs.players).forEach((key) => {
                            const player = window.videojs.players[key];
                            if (player && player.currentSrc) add(player.currentSrc(), player.currentType && player.currentType());
                        });
                    }
                } catch (e) {}
                try {
                    performance.getEntriesByType('resource').forEach((entry) => add(entry.name, ''));
                } catch (e) {}
                const unique = new Map();
                media.forEach((item) => {
                    const key = item.url;
                    if (!unique.has(key) || (!unique.get(key).type && item.type)) unique.set(key, item);
                });
                return JSON.stringify({
                    title: document.title || '',
                    text: document.body ? (document.body.innerText || '').slice(0, 3000) : '',
                    media: Array.from(unique.values())
                });
            })();
        """.trimIndent()

        webView.evaluateJavascript(script) { raw ->
            val payload = runCatching {
                val serialized = JSONTokener(raw ?: "null").nextValue() as? String
                serialized?.let(::JSONObject)
            }.getOrNull() ?: run {
                onFinished(false, false)
                return@evaluateJavascript
            }
            val titleAndText = payload.optString("title") + "\n" + payload.optString("text")
            val hasChallenge = AnimezidPlaybackSupport.isUnfinishedChallengePage(titleAndText)
            val media = payload.optJSONArray("media")
            if (media != null) {
                for (index in 0 until media.length()) {
                    val item = media.optJSONObject(index) ?: continue
                    val url = item.optString("url").takeIf { it.isNotBlank() } ?: continue
                    val type = item.optString("type").takeIf { it.isNotBlank() }
                    addCandidate(url, type, emptyMap(), pageUrl, captured, userAgent)
                }
            }
            onFinished(hasChallenge, captured.size > initialMediaCount)
        }
    }

    private fun addCandidate(
        rawUrl: String,
        mimeType: String?,
        requestHeaders: Map<String, String>,
        pageUrl: String,
        captured: MutableMap<String, AnimezidBrowserMediaLink>,
        userAgent: String,
    ) {
        val resolved = try {
            val parsed = URI(rawUrl)
            if (parsed.isAbsolute) parsed else URI(pageUrl).resolve(parsed)
        } catch (_: Exception) {
            return
        }
        val url = resolved.toString()
        val kind = AnimezidPlaybackSupport.mediaKind(url, mimeType) ?: return
        val referer = header(requestHeaders, "Referer")
            ?.takeIf(::isHttpUrl)
            ?: pageUrl.takeIf(::isHttpUrl)
            ?: return
        val headers = linkedMapOf<String, String>()
        val requestUserAgent = header(requestHeaders, "User-Agent")?.takeIf(String::isNotBlank) ?: userAgent
        headers["User-Agent"] = requestUserAgent
        header(requestHeaders, "Origin")?.takeIf(::isHttpUrl)?.let { headers["Origin"] = it }
        headers["Referer"] = referer
        val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            ?.takeIf(String::isNotBlank)
            ?: header(requestHeaders, "Cookie")?.takeIf(String::isNotBlank)
        cookies?.let { headers["Cookie"] = it }
        captured.putIfAbsent(url, AnimezidBrowserMediaLink(url, kind, referer, headers))
    }

    private fun header(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun isHttpUrl(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
}
