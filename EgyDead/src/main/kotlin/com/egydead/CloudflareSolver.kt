package com.egydead

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** A page obtained in the same WebView session that completed Cloudflare's check. */
data class SolverResult(
    val finalUrl: String,
    val cookies: String?,
    val html: String? = null
)

/**
 * Cloudflare challenge hand-off for EgyDead.
 *
 * Turnstile/managed challenges are deliberately shown in a visible WebView so the user can
 * complete any interaction Cloudflare requires. A HAR's cf_clearance value is session-bound and
 * is never replayed or persisted here.
 */
object CloudflareSolver {
    private const val MAX_WAIT_MS = 180_000L
    private const val POLL_INTERVAL_MS = 1_000L

    private class SolverJsBridge(
        private val report: (url: String, title: String, html: String) -> Unit
    ) {
        @JavascriptInterface
        fun reportPage(url: String, title: String, html: String) = report(url, title, html)
    }

    suspend fun solve(activity: Activity?, initialUrl: String, userAgent: String): SolverResult? =
        suspendCancellableCoroutine { continuation ->
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }

            val mainHandler = Handler(Looper.getMainLooper())
            val finished = AtomicBoolean(false)
            val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull()
            var dialog: Dialog? = null
            var webView: WebView? = null
            var statusView: TextView? = null
            var pollRunnable: Runnable? = null
            var timeoutRunnable: Runnable? = null
            var reloadedAfterClearance = false
            var inspectCurrentPage: () -> Unit = {}

            fun cleanupOnMainThread() {
                pollRunnable?.let(mainHandler::removeCallbacks)
                timeoutRunnable?.let(mainHandler::removeCallbacks)
                runCatching { dialog?.setOnCancelListener(null) }
                runCatching { dialog?.setOnDismissListener(null) }
                runCatching {
                    webView?.let { view ->
                        view.stopLoading()
                        view.removeJavascriptInterface("EgyDeadCfBridge")
                        (view.parent as? ViewGroup)?.removeView(view)
                        view.destroy()
                    }
                }
                webView = null
                runCatching { dialog?.dismiss() }
                dialog = null
            }

            fun complete(result: SolverResult?) {
                if (!finished.compareAndSet(false, true)) return
                val withLatestCookies = result?.let {
                    val latest = runCatching {
                        cookieManager?.getCookie(it.finalUrl)?.takeIf { value -> value.isNotBlank() }
                            ?: cookieManager?.getCookie(initialUrl)
                    }.getOrNull()
                    it.copy(cookies = latest ?: it.cookies)
                }
                runCatching { cookieManager?.flush() }
                cleanupOnMainThread()
                if (continuation.isActive) continuation.resume(withLatestCookies)
            }

            continuation.invokeOnCancellation {
                mainHandler.post {
                    if (finished.compareAndSet(false, true)) cleanupOnMainThread()
                }
            }

            mainHandler.post {
                if (finished.get()) return@post
                if (activity.isFinishing || activity.isDestroyed) {
                    complete(null)
                    return@post
                }

                val cm = cookieManager ?: run {
                    complete(null)
                    return@post
                }
                val targetHost = runCatching { URI(initialUrl).host?.lowercase() }.getOrNull()
                if (targetHost.isNullOrBlank()) {
                    complete(null)
                    return@post
                }
                cm.setAcceptCookie(true)

                fun isAllowedMainFrame(url: String): Boolean {
                    val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
                    if (host == "challenges.cloudflare.com" || host.endsWith(".challenges.cloudflare.com")) {
                        return true
                    }
                    val rootDomain = targetHost.split('.').takeLast(2).joinToString(".")
                    return host == targetHost || host == rootDomain || host.endsWith(".$rootDomain")
                }

                fun reportPage(url: String, title: String, html: String) {
                    if (finished.get()) return
                    val safeUrl = url.ifBlank { webView?.url ?: initialUrl }
                    if (!isAllowedMainFrame(safeUrl)) return
                    val challengePage = EgyDeadNetwork.isCloudflareBlock(200, html) ||
                        title.contains("Just a moment", ignoreCase = true) ||
                        title.contains("لحظة")

                    if (!challengePage && EgyDeadNetwork.isValidEgyDeadHtml(200, html)) {
                        val cookies = runCatching {
                            cm.getCookie(safeUrl)?.takeIf { it.isNotBlank() } ?: cm.getCookie(initialUrl)
                        }.getOrNull()
                        complete(SolverResult(safeUrl, cookies, html))
                        return
                    }

                    statusView?.text = if (challengePage) {
                        "أكمل تحقق Cloudflare داخل الصفحة. سيُعاد تحميل المحتوى بعد نجاح التحقق."
                    } else {
                        "جارٍ انتظار صفحة EgyDead… إذا ظهر تحدٍ، أكمله ثم انتظر قليلًا."
                    }

                    val hasClearance = runCatching { cm.getCookie(initialUrl) }
                        .getOrNull()
                        ?.split(';')
                        ?.any { it.trim().startsWith("cf_clearance=", ignoreCase = true) } == true
                    val currentView = webView
                    if (challengePage && hasClearance && !reloadedAfterClearance && currentView != null) {
                        reloadedAfterClearance = true
                        statusView?.text = "تم استلام حالة التحقق؛ جارٍ إعادة تحميل الصفحة…"
                        mainHandler.postDelayed({
                            if (!finished.get()) currentView.loadUrl(initialUrl)
                        }, 350L)
                    }
                }

                val root = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutDirection = View.LAYOUT_DIRECTION_RTL
                    setBackgroundColor(Color.rgb(18, 20, 27))
                }
                val header = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutDirection = View.LAYOUT_DIRECTION_RTL
                    setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 8))
                    setBackgroundColor(Color.rgb(29, 33, 44))
                }
                val titleView = TextView(activity).apply {
                    text = "التحقق من Cloudflare"
                    textSize = 17f
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                }
                val checkButton = Button(activity).apply {
                    text = "تم، افحص"
                    isAllCaps = false
                    setOnClickListener { inspectCurrentPage() }
                }
                val cancelButton = Button(activity).apply {
                    text = "إلغاء"
                    isAllCaps = false
                    setOnClickListener { complete(null) }
                }
                header.addView(titleView, LinearLayout.LayoutParams(0, dp(activity, 48), 1f))
                header.addView(checkButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 48)))
                header.addView(cancelButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 48)))

                val message = TextView(activity).apply {
                    text = "إذا طُلب منك تحقق، أكمله يدويًا هنا. ستستخدم الإضافة جلسة WebView نفسها لقراءة المحتوى."
                    textSize = 13f
                    setTextColor(Color.rgb(208, 213, 224))
                    gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                    setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 10))
                }
                statusView = message

                val web = WebView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        userAgentString = userAgent
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        loadsImagesAutomatically = true
                        blockNetworkImage = false
                        cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                    }
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                }
                webView = web

                val bridge = SolverJsBridge { pageUrl, pageTitle, html ->
                    mainHandler.post { reportPage(pageUrl, pageTitle, html) }
                }
                web.addJavascriptInterface(bridge, "EgyDeadCfBridge")
                web.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        if (request?.isForMainFrame != true) return false
                        return !isAllowedMainFrame(request.url.toString())
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        inspectCurrentPage()
                    }
                }

                root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 56)))
                root.addView(message, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                root.addView(web)

                val verificationDialog = Dialog(activity).apply {
                    setContentView(root)
                    setCancelable(true)
                    setCanceledOnTouchOutside(false)
                    setOnCancelListener { complete(null) }
                }
                dialog = verificationDialog

                val shown = runCatching {
                    verificationDialog.show()
                    verificationDialog.window?.setBackgroundDrawable(
                        GradientDrawable().apply { setColor(Color.rgb(18, 20, 27)) }
                    )
                    verificationDialog.window?.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    verificationDialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                    web.requestFocus()
                    web.loadUrl(initialUrl)
                }.isSuccess
                if (!shown) {
                    complete(null)
                    return@post
                }

                val inspect = object : Runnable {
                    override fun run() {
                        if (finished.get()) return
                        inspectCurrentPage()
                        mainHandler.postDelayed(this, POLL_INTERVAL_MS)
                    }
                }
                pollRunnable = inspect
                mainHandler.postDelayed(inspect, POLL_INTERVAL_MS)

                val timeout = Runnable {
                    if (!finished.get()) {
                        statusView?.text = "انتهت مهلة التحقق. أعد المحاولة لاحقًا إذا لم يكتمل التحميل."
                        complete(null)
                    }
                }
                timeoutRunnable = timeout
                mainHandler.postDelayed(timeout, MAX_WAIT_MS)
            }

            inspectCurrentPage = {
                val view = webView
                if (view != null && !finished.get()) {
                    val js = """
                        (function(){
                          try {
                            var d=document.documentElement;
                            if(window.EgyDeadCfBridge && d){
                              window.EgyDeadCfBridge.reportPage(location.href||'',document.title||'',d.outerHTML||'');
                            }
                          } catch(e) {}
                        })();
                    """.trimIndent()
                    runCatching { view.evaluateJavascript(js, null) }
                }
            }
        }

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
