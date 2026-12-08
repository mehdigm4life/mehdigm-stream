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
                    text = "معاينة مباشرة لصفحة الحلقة. يستمر فحص Cloudstream بالتوازي، وستبقى النافذة مفتوحة حتى تغلقها."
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
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                        if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                            val sourceHost = AnimezidPlaybackSupport.safeHost(consoleMessage.sourceId())
                            val line = consoleMessage.lineNumber()
                            appendStatus(id, "WebView JavaScript error: host=$sourceHost line=$line")
                            Log.i(TAG, "playback.diagnostic.webview.js_error host=$sourceHost line=$line")
                        }
                        return true
                    }
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        if (AnimezidPlaybackSupport.isAnimezidHttpUrl(url.orEmpty())) {
                            lastAnimezidUrl = url.orEmpty()
                        }
                        val host = AnimezidPlaybackSupport.safeHost(url.orEmpty())
                        appendStatus(id, "WebView جاري تحميل الصفحة: host=$host")
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val host = AnimezidPlaybackSupport.safeHost(url.orEmpty())
                        appendStatus(id, "WebView اكتمل تحميل الصفحة: host=$host")
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): Boolean {
                        val scheme = request.url.scheme.orEmpty().lowercase(Locale.ROOT)
                        return scheme !in setOf("http", "https", "about")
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
                        if (!request.isForMainFrame && method != "POST" && mime != "application/json") return
                        val host = AnimezidPlaybackSupport.safeHost(request.url.toString())
                        val mainFrame = request.isForMainFrame
                        appendStatus(id, "WebView HTTP $statusCode method=$method host=$host mime=$mime main_frame=$mainFrame")
                        Log.i(TAG, "playback.diagnostic.webview.http status=$statusCode method=$method host=$host mime=$mime main_frame=$mainFrame")
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest,
                        error: WebResourceError,
                    ) {
                        super.onReceivedError(view, request, error)
                        if (!request.isForMainFrame) return
                        val host = AnimezidPlaybackSupport.safeHost(request.url.toString())
                        val code = error.errorCode
                        appendStatus(id, "WebView navigation error: host=$host code=$code")
                        Log.i(TAG, "playback.diagnostic.webview.navigation_error host=$host code=$code")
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

    /** Add only caller-supplied, fixed diagnostic text; never pass URLs, cookies, or page text. */
    fun updateStatus(id: Long, message: String) {
        if (id == 0L) return
        mainHandler.post { appendStatus(id, message) }
    }

    private fun appendStatus(id: Long, message: String) {
        if (activeDialogId != id || latestRequestId != id) return
        val safeMessage = message
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .take(180)
        statusLines += safeMessage
        if (statusLines.size > MAX_STATUS_LINES) statusLines.removeAt(0)
        activeStatus?.text = statusLines.joinToString("\n")
        activeStatusScroll?.post { activeStatusScroll?.fullScroll(View.FOCUS_DOWN) }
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
}
