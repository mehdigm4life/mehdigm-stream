package com.animezid

import android.app.Dialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal data class AnimezidBrowserMediaLink(
    val url: String,
    val kind: AnimezidPlaybackSupport.MediaKind,
    val referer: String,
    val headers: Map<String, String>,
)

/** Visible, user-operated fallback when an external player response contains challenge markers. */
internal object AnimezidChallengeWebView {
    private const val TAG = "Animezid"
    private const val TIMEOUT_MS = 180_000L
    private const val SCAN_INTERVAL_MS = 1_500L

    suspend fun open(url: String, provider: String): List<AnimezidBrowserMediaLink> =
        suspendCancellableCoroutine { continuation ->
            val activity = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
            val target = try {
                URI(url)
            } catch (_: Exception) {
                null
            }
            val targetHost = target?.host?.lowercase().orEmpty()
            val targetScheme = target?.scheme?.lowercase().orEmpty()
            if (activity == null || targetHost.isBlank() || targetScheme !in setOf("http", "https")) {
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
            var popup: Dialog? = null
            var browser: WebView? = null
            var finished = false
            var scanTask: Runnable? = null
            var timeoutTask: Runnable? = null

            fun complete(result: List<AnimezidBrowserMediaLink>) {
                if (finished) return
                finished = true
                scanTask?.let(mainHandler::removeCallbacks)
                timeoutTask?.let(mainHandler::removeCallbacks)
                runCatching { browser?.stopLoading() }
                runCatching { (browser?.parent as? ViewGroup)?.removeView(browser) }
                runCatching { browser?.destroy() }
                runCatching { popup?.dismiss() }
                if (continuation.isActive) continuation.resume(result)
            }

            continuation.invokeOnCancellation {
                mainHandler.post { complete(emptyList()) }
            }

            activity.runOnUiThread {
                if (!continuation.isActive) return@runOnUiThread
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
                val dialog = Dialog(activity)
                popup = dialog

                fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

                val instruction = TextView(activity).apply {
                    text = "أكمل اختبار Cloudflare داخل الصفحة. بعد ظهور المشغّل، اضغط تشغيل إن لزم ثم اختر «استخدام رابط التشغيل»؛ لن تُسجّل ملفات تعريف الارتباط أو روابط التشغيل في السجل."
                    textSize = 14f
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val useLinkButton = Button(activity).apply {
                    text = "تم التحقق / فحص الرابط"
                    isEnabled = true
                }

                fun updateCapturedState() {
                    val count = captured.size
                    if (finished || count == 0) return
                    instruction.text = "تم رصد $count رابط تشغيل. أكمل التحقق أو اضغط تشغيل، ثم اختر استخدام الرابط."
                    useLinkButton.text = "استخدام الرابط ($count)"
                    useLinkButton.isEnabled = true
                }

                fun updatePageState(pageHasChallenge: Boolean) {
                    if (finished) return
                    updateCapturedState()
                    if (captured.isEmpty() && pageHasChallenge) {
                        instruction.text = "أكمل اختبار Cloudflare داخل الصفحة. بعد ذلك اضغط تشغيل إن لزم."
                    }
                }

                useLinkButton.setOnClickListener {
                    inspectPage(webView, currentPage.get(), captured) { pageHasChallenge ->
                        val links = captured.values.toList()
                        when {
                            links.isNotEmpty() -> complete(links)
                            pageHasChallenge -> instruction.text =
                                "ما زالت صفحة التحقق ظاهرة. أكملها داخل WebView ثم اضغط «استخدام رابط التشغيل» مجددًا."
                            else -> instruction.text =
                                "لم يظهر طلب فيديو بعد. اضغط تشغيل داخل المشغّل، ثم حاول مرة أخرى."
                        }
                    }
                }

                val cancelButton = Button(activity).apply {
                    text = "إلغاء"
                    setOnClickListener { complete(emptyList()) }
                }
                val controls = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    addView(
                        cancelButton,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    addView(
                        useLinkButton,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f),
                    )
                }

                val content = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    addView(
                        instruction,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                    addView(
                        webView,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            0,
                            1f,
                        ),
                    )
                    addView(
                        controls,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                }

                dialog.setTitle("إكمال تحقق Cloudflare")
                dialog.setCancelable(true)
                dialog.setCanceledOnTouchOutside(false)
                dialog.setContentView(content)
                dialog.setOnDismissListener {
                    if (!finished) complete(emptyList())
                }

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(false)
                    userAgentString = USER_AGENT
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }
                webView.isFocusable = true
                webView.isFocusableInTouchMode = true
                webView.webChromeClient = WebChromeClient()
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, pageUrl, favicon)
                        if (!pageUrl.isNullOrBlank()) currentPage.set(pageUrl)
                        instruction.text = "جارٍ تحميل صفحة المشغّل… أكمل التحقق إن ظهر."
                    }

                    override fun onPageFinished(view: WebView?, pageUrl: String?) {
                        super.onPageFinished(view, pageUrl)
                        if (!pageUrl.isNullOrBlank()) currentPage.set(pageUrl)
                        instruction.text = "أكمل التحقق يدويًا إن طُلب، ثم شغّل الفيديو واضغط «استخدام رابط التشغيل»."
                        mainHandler.post { inspectPage(webView, currentPage.get(), captured, ::updatePageState) }
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): Boolean {
                        if (!request.isForMainFrame) return false
                        val scheme = request.url.scheme.orEmpty().lowercase()
                        val host = request.url.host.orEmpty().lowercase()
                        val startHost = targetHost
                        val allowed = scheme in setOf("http", "https") && (
                            host == startHost || host.endsWith(".$startHost") ||
                                host == "cloudflare.com" || host.endsWith(".cloudflare.com")
                            )
                        if (!allowed) {
                            Toast.makeText(activity, "تم حظر الانتقال إلى صفحة خارجية غير مرتبطة بالمشغّل.", Toast.LENGTH_SHORT).show()
                        }
                        return !allowed
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): android.webkit.WebResourceResponse? {
                        if (request.method.equals("GET", ignoreCase = true)) {
                            val requestUrl = request.url.toString()
                            addCandidate(requestUrl, null, request.requestHeaders.orEmpty(), currentPage.get(), captured)
                            if (captured.isNotEmpty()) mainHandler.post { updateCapturedState() }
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
                        if (finished) return
                        inspectPage(webView, currentPage.get(), captured, ::updatePageState)
                        mainHandler.postDelayed(this, SCAN_INTERVAL_MS)
                    }
                }.also(mainHandler::post)

                timeoutTask = Runnable { complete(emptyList()) }.also {
                    mainHandler.postDelayed(it, TIMEOUT_MS)
                }
                try {
                    dialog.show()
                    dialog.window?.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (activity.resources.displayMetrics.heightPixels * 0.82f).toInt(),
                    )
                    dialog.window?.setGravity(Gravity.CENTER)
                    webView.loadUrl(url)
                } catch (_: Exception) {
                    complete(emptyList())
                }
            }
        }

    private fun inspectPage(
        webView: WebView,
        pageUrl: String,
        captured: MutableMap<String, AnimezidBrowserMediaLink>,
        onFinished: (pageHasChallenge: Boolean) -> Unit,
    ) {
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
                onFinished(false)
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
                    addCandidate(url, type, emptyMap(), pageUrl, captured)
                }
            }
            onFinished(hasChallenge)
        }
    }

    private fun addCandidate(
        rawUrl: String,
        mimeType: String?,
        requestHeaders: Map<String, String>,
        pageUrl: String,
        captured: MutableMap<String, AnimezidBrowserMediaLink>,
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
        header(requestHeaders, "User-Agent")?.takeIf(String::isNotBlank)?.let { headers["User-Agent"] = it }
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
