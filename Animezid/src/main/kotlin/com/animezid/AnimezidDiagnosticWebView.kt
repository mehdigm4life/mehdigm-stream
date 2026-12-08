package com.animezid

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.CompletableDeferred
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal data class AnimezidDiagnosticWebViewHandle(
    val id: Long,
    val streamRubyMedia: CompletableDeferred<AnimezidBrowserMediaLink?>,
)

/**
 * Temporary, visible episode diagnostic browser. It is deliberately non-blocking: Cloudstream's
 * normal API resolver continues in parallel, and this dialog remains until the user closes it.
 */
internal object AnimezidDiagnosticWebView {
    private const val TAG = "Animezid"
    private const val MAX_STATUS_LINES = 200

    private val mainHandler = Handler(Looper.getMainLooper())
    private val requestIds = AtomicLong(0)
    private val statusLines = mutableListOf<String>()

    @Volatile
    private var latestRequestId: Long = 0

    @Volatile
    private var activeDialogId: Long = 0

    private var activeDialog: Dialog? = null
    private var activeWebView: WebView? = null
    private var activePopupWebViews: List<WebView> = emptyList()
    private var activeMediaResult: CompletableDeferred<AnimezidBrowserMediaLink?>? = null
    private var activeStatus: TextView? = null
    private var activeStatusScroll: ScrollView? = null

    /** Open the real watch page immediately; the play-page button is available for comparison. */
    fun show(watchUrl: String, playUrl: String): AnimezidDiagnosticWebViewHandle {
        val id = requestIds.incrementAndGet()
        val streamRubyMedia = CompletableDeferred<AnimezidBrowserMediaLink?>()
        latestRequestId = id
        mainHandler.post {
            if (id != latestRequestId) {
                streamRubyMedia.complete(null)
                return@post
            }
            dismissActiveDialog()
            if (id != latestRequestId) {
                streamRubyMedia.complete(null)
                return@post
            }

            val activity = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
            if (
                activity == null ||
                !AnimezidPlaybackSupport.isAnimezidHttpUrl(watchUrl) ||
                !AnimezidPlaybackSupport.isAnimezidHttpUrl(playUrl)
            ) {
                val validUrls = AnimezidPlaybackSupport.isAnimezidHttpUrl(watchUrl) &&
                    AnimezidPlaybackSupport.isAnimezidHttpUrl(playUrl)
                Log.w(TAG, "playback.diagnostic.webview.unavailable activity=${activity != null} url_valid=$validUrls")
                streamRubyMedia.complete(null)
                return@post
            }

            try {
                val webView = WebView(activity)
                val dialog = Dialog(activity)
                val webViewContainer = FrameLayout(activity).apply {
                    addView(
                        webView,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                }
                val popupWebViews = mutableListOf<WebView>()
                val observedMediaRequests = mutableSetOf<String>()
                val capturedMediaUrls = mutableSetOf<String>()
                val lastKnownPageByWindow = ConcurrentHashMap<String, String>().apply {
                    put("main", watchUrl)
                }
                var visibleWebView = webView
                var lastAnimezidUrl = watchUrl
                activeDialogId = id
                activeDialog = dialog
                activeWebView = webView
                activePopupWebViews = emptyList()
                activeMediaResult = streamRubyMedia
                statusLines.clear()

                fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

                fun showWebView(target: WebView) {
                    webViewContainer.removeAllViews()
                    (target.parent as? ViewGroup)?.removeView(target)
                    webViewContainer.addView(
                        target,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    visibleWebView = target
                }

                fun closePopup(popup: WebView) {
                    val index = popupWebViews.indexOf(popup)
                    if (index < 0) return
                    val host = AnimezidPlaybackSupport.safeHost(popup.url.orEmpty())
                    val closingWindows = popupWebViews.drop(index).asReversed()
                    for (window in closingWindows) {
                        popupWebViews.remove(window)
                        runCatching { (window.parent as? ViewGroup)?.removeView(window) }
                        runCatching { window.stopLoading() }
                        runCatching { window.destroy() }
                    }
                    activePopupWebViews = popupWebViews.toList()
                    showWebView(popupWebViews.lastOrNull() ?: webView)
                    updateStatus(id, "WebView أغلقت نافذة منبثقة: host=$host depth=${popupWebViews.size}")
                    Log.i(TAG, "playback.diagnostic.webview.popup_close host=$host depth=${popupWebViews.size}")
                }

                fun closeAllPopups() {
                    while (popupWebViews.isNotEmpty()) {
                        closePopup(popupWebViews.last())
                    }
                }

                var configureWebView: ((WebView, String) -> Unit)? = null

                fun openPopup(
                    parentWindow: String,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMessage: Message,
                ): Boolean {
                    if (activeDialogId != id || latestRequestId != id) return false
                    val transport = resultMessage.obj as? WebView.WebViewTransport
                    if (transport == null) {
                        updateStatus(id, "WebView تعذر فتح نافذة منبثقة: transport=unavailable")
                        return false
                    }
                    val popup = try {
                        WebView(activity)
                    } catch (exception: Exception) {
                        updateStatus(
                            id,
                            "WebView تعذر إنشاء نافذة منبثقة: error=${exception.javaClass.simpleName}",
                        )
                        return false
                    }
                    val configurePopup = configureWebView
                    if (configurePopup == null) {
                        runCatching { popup.destroy() }
                        updateStatus(id, "WebView تعذر إعداد نافذة منبثقة")
                        return false
                    }
                    val previousWindow = visibleWebView
                    val popupWindow = "popup${popupWebViews.size + 1}"
                    return try {
                        lastKnownPageByWindow[popupWindow] = "about:blank"
                        configurePopup(popup, popupWindow)
                        popupWebViews += popup
                        activePopupWebViews = popupWebViews.toList()
                        showWebView(popup)
                        transport.webView = popup
                        resultMessage.sendToTarget()
                        updateStatus(
                            id,
                            "WebView فتحت نافذة منبثقة: parent=$parentWindow window=$popupWindow dialog=$isDialog user_gesture=$isUserGesture",
                        )
                        Log.i(
                            TAG,
                            "playback.diagnostic.webview.popup_open parent=$parentWindow window=$popupWindow dialog=$isDialog user_gesture=$isUserGesture",
                        )
                        true
                    } catch (exception: Exception) {
                        popupWebViews.remove(popup)
                        activePopupWebViews = popupWebViews.toList()
                        runCatching { (popup.parent as? ViewGroup)?.removeView(popup) }
                        runCatching { popup.stopLoading() }
                        runCatching { popup.destroy() }
                        showWebView(previousWindow)
                        updateStatus(
                            id,
                            "WebView فشل فتح نافذة منبثقة: error=${exception.javaClass.simpleName}",
                        )
                        false
                    }
                }

                val heading = TextView(activity).apply {
                    text = "معاينة مباشرة؛ يستمر فحص Cloudstream بالتوازي وتبقى النافذة مفتوحة حتى تغلقها. تُعرض النوافذ المنبثقة هنا. عند ظهور شاشة بيضاء اضغط «فحص الصفحة الحالية» ثم انسخ السجل."
                    textSize = 14f
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val status = TextView(activity).apply {
                    textSize = 12f
                    setTextIsSelectable(true)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                }
                activeStatus = status
                val statusScroll = ScrollView(activity).apply {
                    addView(
                        status,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                }
                activeStatusScroll = statusScroll

                val controls = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val navigationControls = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val actionControls = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val backToSiteButton = Button(activity).apply {
                    text = "رجوع للموقع"
                    setOnClickListener {
                        if (popupWebViews.isNotEmpty()) {
                            appendStatus(id, "رجوع للموقع: إغلاق النافذة المنبثقة")
                            closeAllPopups()
                            return@setOnClickListener
                        }
                        val history = webView.copyBackForwardList()
                        val currentIndex = history.currentIndex
                        val historyUrls = if (currentIndex >= 0) {
                            (0..currentIndex).map { history.getItemAtIndex(it)?.url.orEmpty() }
                        } else {
                            emptyList()
                        }
                        val siteIndex = AnimezidPlaybackSupport.previousAnimezidHistoryIndex(
                            historyUrls,
                            historyUrls.lastIndex,
                        )
                        when {
                            siteIndex != null -> {
                                val siteHost = AnimezidPlaybackSupport.safeHost(
                                    history.getItemAtIndex(siteIndex)?.url.orEmpty(),
                                )
                                appendStatus(id, "رجوع للموقع الأصلي: host=$siteHost")
                                webView.goBackOrForward(siteIndex - currentIndex)
                            }
                            AnimezidPlaybackSupport.isAnimezidHttpUrl(history.currentItem?.url.orEmpty()) -> {
                                appendStatus(id, "WebView على صفحة Animezid بالفعل")
                            }
                            else -> {
                                val siteHost = AnimezidPlaybackSupport.safeHost(lastAnimezidUrl)
                                appendStatus(id, "لا توجد صفحة موقع في سجل الرجوع؛ إعادة فتح host=$siteHost")
                                webView.loadUrl(lastAnimezidUrl)
                            }
                        }
                    }
                }
                val playPageButton = Button(activity).apply {
                    text = "فتح صفحة التشغيل"
                    setOnClickListener {
                        closeAllPopups()
                        appendStatus(id, "فتح صفحة play.php داخل WebView")
                        webView.loadUrl(playUrl, mapOf("Referer" to watchUrl))
                    }
                }
                val pageStateControls = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val pageStateButton = Button(activity).apply {
                    text = "فحص الصفحة الحالية"
                    setOnClickListener {
                        val window = if (popupWebViews.isEmpty()) "main" else "popup${popupWebViews.size}"
                        capturePageState(id, visibleWebView, window)
                    }
                }
                pageStateControls.addView(
                    pageStateButton,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                val copyLogButton = Button(activity).apply {
                    text = "نسخ السجل"
                    setOnClickListener {
                        appendStatus(id, "طلب نسخ سجل التشخيص")
                        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        if (clipboard == null) {
                            Toast.makeText(activity, "تعذر الوصول إلى الحافظة", Toast.LENGTH_SHORT).show()
                        } else {
                            clipboard.setPrimaryClip(
                                ClipData.newPlainText("Animezid diagnostic log", statusLines.joinToString("\n")),
                            )
                            Toast.makeText(activity, "تم نسخ سجل التشخيص", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                val closeButton = Button(activity).apply {
                    text = "إغلاق"
                    setOnClickListener { dialog.dismiss() }
                }
                navigationControls.addView(
                    backToSiteButton,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                navigationControls.addView(
                    playPageButton,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                actionControls.addView(
                    copyLogButton,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                actionControls.addView(
                    closeButton,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                controls.addView(navigationControls)
                controls.addView(pageStateControls)
                controls.addView(actionControls)

                val content = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    addView(heading)
                    addView(statusScroll, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(104),
                    ))
                    addView(webViewContainer, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f,
                    ))
                    addView(controls)
                }

                dialog.setTitle("Animezid — تشخيص تشغيل الحلقة")
                dialog.setCancelable(true)
                dialog.setCanceledOnTouchOutside(false)
                dialog.setContentView(content)
                dialog.setOnDismissListener { release(id) }

                configureWebView = { target, windowLabel ->
                    target.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        javaScriptCanOpenWindowsAutomatically = true
                        setSupportMultipleWindows(true)
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        mediaPlaybackRequiresUserGesture = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        allowFileAccess = false
                        allowContentAccess = false
                    }
                    target.isFocusable = true
                    target.isFocusableInTouchMode = true
                    target.webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                            if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                val sourceHost = AnimezidPlaybackSupport.safeHost(consoleMessage.sourceId())
                                val line = consoleMessage.lineNumber()
                                val message = AnimezidPlaybackSupport.safeWebViewDiagnosticMessage(consoleMessage.message())
                                updateStatus(
                                    id,
                                    "WebView JavaScript error: window=$windowLabel host=$sourceHost line=$line message=$message",
                                )
                                Log.i(
                                    TAG,
                                    "playback.diagnostic.webview.js_error window=$windowLabel host=$sourceHost line=$line message=$message",
                                )
                            }
                            return true
                        }

                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: Message,
                        ): Boolean = openPopup(windowLabel, isDialog, isUserGesture, resultMsg)

                        override fun onCloseWindow(window: WebView?) {
                            val popup = window?.takeIf { it in popupWebViews } ?: return
                            closePopup(popup)
                        }
                    }
                    target.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            val pageUrl = url.orEmpty()
                            if (pageUrl.isNotBlank()) lastKnownPageByWindow[windowLabel] = pageUrl
                            if (AnimezidPlaybackSupport.isAnimezidHttpUrl(pageUrl)) {
                                lastAnimezidUrl = pageUrl
                            }
                            val host = AnimezidPlaybackSupport.safeHost(pageUrl)
                            val scheme = AnimezidPlaybackSupport.safeWebViewSchemeLabel(pageUrl)
                            val page = AnimezidPlaybackSupport.safeWebViewPageLabel(pageUrl)
                            updateStatus(
                                id,
                                "WebView جاري تحميل الصفحة: window=$windowLabel host=$host scheme=$scheme page=$page",
                            )
                            Log.i(
                                TAG,
                                "playback.diagnostic.webview.navigation_start window=$windowLabel host=$host scheme=$scheme page=$page",
                            )
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            val pageUrl = url.orEmpty()
                            if (pageUrl.isNotBlank()) lastKnownPageByWindow[windowLabel] = pageUrl
                            val host = AnimezidPlaybackSupport.safeHost(pageUrl)
                            val scheme = AnimezidPlaybackSupport.safeWebViewSchemeLabel(pageUrl)
                            val page = AnimezidPlaybackSupport.safeWebViewPageLabel(pageUrl)
                            updateStatus(
                                id,
                                "WebView اكتمل تحميل الصفحة: window=$windowLabel host=$host scheme=$scheme page=$page",
                            )
                            Log.i(
                                TAG,
                                "playback.diagnostic.webview.navigation_finished window=$windowLabel host=$host scheme=$scheme page=$page",
                            )
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest,
                        ): Boolean {
                            val url = request.url.toString()
                            val scheme = request.url.scheme.orEmpty().lowercase(Locale.ROOT)
                            val blocked = scheme !in setOf("http", "https", "about")
                            if (request.isForMainFrame) {
                                val fromUrl = view?.url.orEmpty()
                                val fromHost = AnimezidPlaybackSupport.safeHost(fromUrl)
                                val fromScheme = AnimezidPlaybackSupport.safeWebViewSchemeLabel(fromUrl)
                                val fromPage = AnimezidPlaybackSupport.safeWebViewPageLabel(fromUrl)
                                val toHost = AnimezidPlaybackSupport.safeHost(url)
                                val toScheme = AnimezidPlaybackSupport.safeWebViewSchemeLabel(url)
                                val toPage = AnimezidPlaybackSupport.safeWebViewPageLabel(url)
                                val decision = if (blocked) "blocked" else "allowed"
                                val gesture = request.hasGesture()
                                val redirect = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && request.isRedirect
                                val message =
                                    "WebView تنقل: window=$windowLabel from_host=$fromHost from_scheme=$fromScheme from_page=$fromPage " +
                                        "to_host=$toHost to_scheme=$toScheme to_page=$toPage gesture=$gesture redirect=$redirect decision=$decision"
                                updateStatus(id, message)
                                Log.i(
                                    TAG,
                                    "playback.diagnostic.webview.navigation window=$windowLabel from_host=$fromHost from_scheme=$fromScheme from_page=$fromPage " +
                                        "to_host=$toHost to_scheme=$toScheme to_page=$toPage gesture=$gesture redirect=$redirect decision=$decision",
                                )
                            }
                            return blocked
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            val url = request.url.toString()
                            val resource = AnimezidPlaybackSupport.webViewResourceLabel(url)
                            if (resource in MEDIA_RESOURCE_LABELS) {
                                val host = AnimezidPlaybackSupport.safeHost(url)
                                val key = "$windowLabel|$resource|$host"
                                val firstForHost = synchronized(observedMediaRequests) {
                                    observedMediaRequests.add(key)
                                }
                                if (firstForHost) {
                                    val mainFrame = request.isForMainFrame
                                    updateStatus(
                                        id,
                                        "WebView طلب وسيط: window=$windowLabel kind=$resource host=$host main_frame=$mainFrame",
                                    )
                                    Log.i(
                                        TAG,
                                        "playback.diagnostic.webview.media_request window=$windowLabel kind=$resource host=$host main_frame=$mainFrame",
                                    )
                                }
                            }
                            val browserMedia = browserMediaLinkFromRequest(
                                url,
                                request.requestHeaders.orEmpty(),
                                lastKnownPageByWindow[windowLabel].orEmpty(),
                            )
                            if (browserMedia != null) {
                                val firstForUrl = synchronized(capturedMediaUrls) {
                                    capturedMediaUrls.add(browserMedia.url)
                                }
                                if (
                                    firstForUrl && activeDialogId == id && latestRequestId == id &&
                                    streamRubyMedia.complete(browserMedia)
                                ) {
                                    val host = AnimezidPlaybackSupport.safeHost(browserMedia.url)
                                    val refererHost = AnimezidPlaybackSupport.safeHost(browserMedia.referer)
                                    updateStatus(
                                        id,
                                        "Cloudstream رصد رابط StreamRuby HLS: window=$windowLabel host=$host referer_host=$refererHost",
                                    )
                                    Log.i(
                                        TAG,
                                        "playback.diagnostic.webview.streamruby_hls captured window=$windowLabel host=$host referer_host=$refererHost",
                                    )
                                }
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest,
                            errorResponse: WebResourceResponse,
                        ) {
                            super.onReceivedHttpError(view, request, errorResponse)
                            val statusCode = errorResponse.statusCode
                            if (statusCode < 400) return
                            val method = request.method.uppercase(Locale.ROOT)
                                .takeIf { it in SAFE_METHODS }
                                ?: "OTHER"
                            val mime = AnimezidPlaybackSupport.responseContentTypeLabel(errorResponse.mimeType)
                            val resource = AnimezidPlaybackSupport.webViewResourceLabel(request.url.toString(), mime)
                            val mainFrame = request.isForMainFrame
                            if (!AnimezidPlaybackSupport.shouldLogWebViewFailure(statusCode, method, mainFrame, resource)) return
                            val host = AnimezidPlaybackSupport.safeHost(request.url.toString())
                            updateStatus(
                                id,
                                "WebView HTTP $statusCode method=$method window=$windowLabel host=$host resource=$resource mime=$mime main_frame=$mainFrame",
                            )
                            Log.i(
                                TAG,
                                "playback.diagnostic.webview.http status=$statusCode method=$method window=$windowLabel host=$host resource=$resource mime=$mime main_frame=$mainFrame",
                            )
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest,
                            error: WebResourceError,
                        ) {
                            super.onReceivedError(view, request, error)
                            val url = request.url.toString()
                            val method = request.method.uppercase(Locale.ROOT)
                                .takeIf { it in SAFE_METHODS }
                                ?: "OTHER"
                            val resource = AnimezidPlaybackSupport.webViewResourceLabel(url)
                            val mainFrame = request.isForMainFrame
                            if (!AnimezidPlaybackSupport.shouldLogWebViewFailure(0, method, mainFrame, resource)) return
                            val host = AnimezidPlaybackSupport.safeHost(url)
                            val code = error.errorCode
                            val detail = AnimezidPlaybackSupport.safeWebViewDiagnosticMessage(error.description?.toString().orEmpty())
                            updateStatus(
                                id,
                                "WebView network error: window=$windowLabel host=$host resource=$resource code=$code main_frame=$mainFrame detail=$detail",
                            )
                            Log.i(
                                TAG,
                                "playback.diagnostic.webview.network_error window=$windowLabel host=$host resource=$resource code=$code main_frame=$mainFrame detail=$detail",
                            )
                        }
                    }
                    runCatching {
                        CookieManager.getInstance().apply {
                            setAcceptCookie(true)
                            setAcceptThirdPartyCookies(target, true)
                        }
                    }
                }
                configureWebView?.invoke(webView, "main") ?: error("WebView configuration is unavailable")

                dialog.show()
                dialog.window?.setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                dialog.window?.setGravity(Gravity.CENTER)
                appendStatus(id, "بدء فحص Cloudstream وصفحة الحلقة في الوقت نفسه")
                webView.loadUrl(watchUrl)
            } catch (exception: Exception) {
                Log.w(TAG, "playback.diagnostic.webview.failed exception=${exception.javaClass.simpleName}")
                streamRubyMedia.complete(null)
                release(id)
            }
        }
        return AnimezidDiagnosticWebViewHandle(id, streamRubyMedia)
    }

    /** Add fixed or pre-redacted diagnostics; callers must not pass raw URLs, cookies, or page text. */
    fun updateStatus(id: Long, message: String) {
        if (id == 0L) return
        mainHandler.post { appendStatus(id, message) }
    }

    private fun appendStatus(id: Long, message: String) {
        if (activeDialogId != id || latestRequestId != id) return
        val safeMessage = message
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .take(280)
        statusLines += safeMessage
        if (statusLines.size > MAX_STATUS_LINES) statusLines.removeAt(0)
        activeStatus?.text = statusLines.joinToString("\n")
        activeStatusScroll?.post { activeStatusScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun capturePageState(id: Long, webView: WebView, windowLabel: String) {
        val pageUrl = webView.url.orEmpty()
        val host = AnimezidPlaybackSupport.safeHost(pageUrl)
        val scheme = AnimezidPlaybackSupport.safeWebViewSchemeLabel(pageUrl)
        val page = AnimezidPlaybackSupport.safeWebViewPageLabel(pageUrl)
        val script = """
            (function() {
                var body = document.body;
                var videos = document.querySelectorAll('video');
                var video = videos.length ? videos[0] : null;
                var ready = document.readyState;
                if (ready !== 'loading' && ready !== 'interactive' && ready !== 'complete') ready = 'unknown';
                return [
                    ready,
                    body ? body.children.length : -1,
                    body ? (body.innerText || '').length : -1,
                    document.querySelectorAll('iframe').length,
                    videos.length,
                    video ? video.readyState : -1,
                    video ? video.networkState : -1,
                    video && video.error ? video.error.code : 0
                ].join(',');
            })()
        """.trimIndent()
        runCatching {
            webView.evaluateJavascript(script) { result ->
                val summary = AnimezidPlaybackSupport.safeWebViewDocumentSummary(result)
                val message = if (summary == null) {
                    "WebView فحص الصفحة: تعذر قراءة الحالة window=$windowLabel host=$host scheme=$scheme page=$page"
                } else {
                    "WebView حالة الصفحة: window=$windowLabel host=$host scheme=$scheme page=$page $summary"
                }
                updateStatus(id, message)
                Log.i(
                    TAG,
                    "playback.diagnostic.webview.document_state window=$windowLabel host=$host scheme=$scheme page=$page metrics=${summary ?: "unavailable"}",
                )
            }
        }.onFailure { exception ->
            val detail = exception.javaClass.simpleName
            updateStatus(id, "WebView فحص الصفحة تعذر: window=$windowLabel host=$host page=$page error=$detail")
            Log.i(
                TAG,
                "playback.diagnostic.webview.document_state.failure window=$windowLabel host=$host page=$page error=$detail",
            )
        }
    }

    private fun browserMediaLinkFromRequest(
        url: String,
        requestHeaders: Map<String, String>,
        fallbackPageUrl: String,
    ): AnimezidBrowserMediaLink? {
        if (!AnimezidPlaybackSupport.isStreamRubyHlsUrl(url)) return null
        val referer = requestHeader(requestHeaders, "Referer")?.takeIf(::isHttpUrl)
            ?: fallbackPageUrl.takeIf(::isHttpUrl)
            ?: return null
        val headers = linkedMapOf<String, String>()
        requestHeader(requestHeaders, "User-Agent")?.takeIf(String::isNotBlank)
            ?.let { headers["User-Agent"] = it }
        requestHeader(requestHeaders, "Origin")?.takeIf(::isHttpUrl)
            ?.let { headers["Origin"] = it }
        requestHeader(requestHeaders, "Accept")?.takeIf(String::isNotBlank)
            ?.let { headers["Accept"] = it }
        headers["Referer"] = referer
        val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            ?.takeIf(String::isNotBlank)
            ?: requestHeader(requestHeaders, "Cookie")?.takeIf(String::isNotBlank)
        cookies?.let { headers["Cookie"] = it }
        return AnimezidBrowserMediaLink(
            url = url,
            kind = AnimezidPlaybackSupport.MediaKind.HLS,
            referer = referer,
            headers = headers,
        )
    }

    private fun requestHeader(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun isHttpUrl(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }

    private fun dismissActiveDialog() {
        val id = activeDialogId
        if (id == 0L) return
        val dialog = activeDialog
        if (dialog?.isShowing == true) {
            dialog.dismiss()
        } else {
            release(id)
        }
    }

    private fun release(id: Long) {
        if (activeDialogId != id) return
        val dialog = activeDialog
        val webView = activeWebView
        val popupWebViews = activePopupWebViews
        val mediaResult = activeMediaResult
        activeDialogId = 0L
        activeDialog = null
        activeWebView = null
        activePopupWebViews = emptyList()
        activeMediaResult = null
        activeStatus = null
        activeStatusScroll = null
        statusLines.clear()
        mediaResult?.complete(null)
        runCatching { if (dialog?.isShowing == true) dialog.dismiss() }
        popupWebViews.asReversed().forEach { popup ->
            runCatching { popup.stopLoading() }
            runCatching { (popup.parent as? ViewGroup)?.removeView(popup) }
            runCatching { popup.destroy() }
        }
        runCatching { webView?.stopLoading() }
        runCatching { (webView?.parent as? ViewGroup)?.removeView(webView) }
        runCatching { webView?.destroy() }
    }

    private val SAFE_METHODS = setOf("GET", "POST", "HEAD", "OPTIONS", "PUT", "DELETE", "PATCH")
    private val MEDIA_RESOURCE_LABELS = setOf("hls", "dash", "video")
}
