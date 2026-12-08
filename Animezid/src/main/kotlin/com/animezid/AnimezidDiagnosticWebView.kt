package com.animezid

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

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
    private var activeStatus: TextView? = null
    private var activeStatusScroll: ScrollView? = null

    /** Open the real watch page immediately; the play-page button is available for comparison. */
    fun show(watchUrl: String, playUrl: String): Long {
        val id = requestIds.incrementAndGet()
        latestRequestId = id
        mainHandler.post {
            if (id != latestRequestId) return@post
            dismissActiveDialog()
            if (id != latestRequestId) return@post

            val activity = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
            if (
                activity == null ||
                !AnimezidPlaybackSupport.isAnimezidHttpUrl(watchUrl) ||
                !AnimezidPlaybackSupport.isAnimezidHttpUrl(playUrl)
            ) {
                val validUrls = AnimezidPlaybackSupport.isAnimezidHttpUrl(watchUrl) &&
                    AnimezidPlaybackSupport.isAnimezidHttpUrl(playUrl)
                Log.w(TAG, "playback.diagnostic.webview.unavailable activity=${activity != null} url_valid=$validUrls")
                return@post
            }

            try {
                val webView = WebView(activity)
                val dialog = Dialog(activity)
                var lastAnimezidUrl = watchUrl
                activeDialogId = id
                activeDialog = dialog
                activeWebView = webView
                statusLines.clear()

                fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

                val heading = TextView(activity).apply {
                    text = "معاينة مباشرة؛ يستمر فحص Cloudstream بالتوازي وتبقى النافذة مفتوحة حتى تغلقها. عند ظهور شاشة بيضاء اضغط «فحص الصفحة الحالية» ثم انسخ السجل."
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
                    setOnClickListener { capturePageState(id, webView) }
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
                    addView(webView, LinearLayout.LayoutParams(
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

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(false)
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    allowFileAccess = false
                    allowContentAccess = false
                }
                webView.isFocusable = true
                webView.isFocusableInTouchMode = true
                val observedMediaRequests = mutableSetOf<String>()
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                        if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            val sourceHost = AnimezidPlaybackSupport.safeHost(consoleMessage.sourceId())
                            val line = consoleMessage.lineNumber()
                            val message = AnimezidPlaybackSupport.safeWebViewDiagnosticMessage(consoleMessage.message())
                            updateStatus(
                                id,
                                "WebView JavaScript error: host=$sourceHost line=$line message=$message",
                            )
                            Log.i(
                                TAG,
                                "playback.diagnostic.webview.js_error host=$sourceHost line=$line message=$message",
                            )
                        }
                        return true
                    }
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        val pageUrl = url.orEmpty()
                        if (AnimezidPlaybackSupport.isAnimezidHttpUrl(pageUrl)) {
                            lastAnimezidUrl = pageUrl
                        }
                        val host = AnimezidPlaybackSupport.safeHost(pageUrl)
                        val scheme = AnimezidPlaybackSupport.safeWebViewSchemeLabel(pageUrl)
                        val page = AnimezidPlaybackSupport.safeWebViewPageLabel(pageUrl)
                        updateStatus(id, "WebView جاري تحميل الصفحة: host=$host scheme=$scheme page=$page")
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val pageUrl = url.orEmpty()
                        val host = AnimezidPlaybackSupport.safeHost(pageUrl)
                        val scheme = AnimezidPlaybackSupport.safeWebViewSchemeLabel(pageUrl)
                        val page = AnimezidPlaybackSupport.safeWebViewPageLabel(pageUrl)
                        updateStatus(id, "WebView اكتمل تحميل الصفحة: host=$host scheme=$scheme page=$page")
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): Boolean {
                        val url = request.url.toString()
                        val scheme = request.url.scheme.orEmpty().lowercase(Locale.ROOT)
                        val blocked = scheme !in setOf("http", "https", "about")
                        if (blocked && request.isForMainFrame) {
                            val safeScheme = AnimezidPlaybackSupport.safeWebViewSchemeLabel(url)
                            val host = AnimezidPlaybackSupport.safeHost(url)
                            updateStatus(id, "WebView تنقل مرفوض: scheme=$safeScheme host=$host")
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
                            val key = "$resource|$host"
                            val firstForHost = synchronized(observedMediaRequests) {
                                observedMediaRequests.add(key)
                            }
                            if (firstForHost) {
                                val mainFrame = request.isForMainFrame
                                updateStatus(
                                    id,
                                    "WebView طلب وسيط: kind=$resource host=$host main_frame=$mainFrame",
                                )
                                Log.i(
                                    TAG,
                                    "playback.diagnostic.webview.media_request kind=$resource host=$host main_frame=$mainFrame",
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
                            "WebView HTTP $statusCode method=$method host=$host resource=$resource mime=$mime main_frame=$mainFrame",
                        )
                        Log.i(
                            TAG,
                            "playback.diagnostic.webview.http status=$statusCode method=$method host=$host resource=$resource mime=$mime main_frame=$mainFrame",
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
                            "WebView network error: host=$host resource=$resource code=$code main_frame=$mainFrame detail=$detail",
                        )
                        Log.i(
                            TAG,
                            "playback.diagnostic.webview.network_error host=$host resource=$resource code=$code main_frame=$mainFrame detail=$detail",
                        )
                    }
                }

                runCatching {
                    CookieManager.getInstance().apply {
                        setAcceptCookie(true)
                        setAcceptThirdPartyCookies(webView, true)
                    }
                }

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
                release(id)
            }
        }
        return id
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

    private fun capturePageState(id: Long, webView: WebView) {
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
                    "WebView فحص الصفحة: تعذر قراءة الحالة host=$host scheme=$scheme page=$page"
                } else {
                    "WebView حالة الصفحة: host=$host scheme=$scheme page=$page $summary"
                }
                updateStatus(id, message)
                Log.i(TAG, "playback.diagnostic.webview.document_state host=$host scheme=$scheme page=$page metrics=${summary ?: "unavailable"}")
            }
        }.onFailure { exception ->
            val detail = exception.javaClass.simpleName
            updateStatus(id, "WebView فحص الصفحة تعذر: host=$host page=$page error=$detail")
            Log.i(TAG, "playback.diagnostic.webview.document_state.failure host=$host page=$page error=$detail")
        }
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
        activeDialogId = 0L
        activeDialog = null
        activeWebView = null
        activeStatus = null
        activeStatusScroll = null
        statusLines.clear()
        runCatching { if (dialog?.isShowing == true) dialog.dismiss() }
        runCatching { webView?.stopLoading() }
        runCatching { (webView?.parent as? ViewGroup)?.removeView(webView) }
        runCatching { webView?.destroy() }
    }

    private val SAFE_METHODS = setOf("GET", "POST", "HEAD", "OPTIONS", "PUT", "DELETE", "PATCH")
    private val MEDIA_RESOURCE_LABELS = setOf("hls", "dash", "video")
}
