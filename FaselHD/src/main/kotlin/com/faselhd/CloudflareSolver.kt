package com.faselhd

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONTokener
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Shows a normal, interactive WebView when FaselHD requires a Cloudflare check.
 * The user completes any challenge themselves and explicitly confirms the resulting site page;
 * no challenge interaction is simulated by the extension.
 */
object CloudflareSolver {
    private const val MAX_WAIT_MS = 180_000L

    private data class PageSnapshot(
        val url: String,
        val title: String,
        val html: String,
        val readyState: String,
    )

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun solve(activity: Activity?, url: String, userAgent: String): Document? =
        suspendCancellableCoroutine { continuation ->
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }

            val mainHandler = Handler(Looper.getMainLooper())
            val finished = AtomicBoolean(false)
            var dialog: Dialog? = null
            var webView: WebView? = null
            var statusView: TextView? = null
            var continueButton: Button? = null
            var timeoutRunnable: Runnable? = null

            fun cleanupOnMainThread() {
                timeoutRunnable?.let(mainHandler::removeCallbacks)
                runCatching { dialog?.setOnCancelListener(null) }
                runCatching { dialog?.setOnDismissListener(null) }
                runCatching {
                    webView?.let { view ->
                        view.stopLoading()
                        (view.parent as? ViewGroup)?.removeView(view)
                        view.destroy()
                    }
                }
                webView = null
                runCatching { dialog?.dismiss() }
                dialog = null
            }

            fun complete(result: Document?) {
                if (!finished.compareAndSet(false, true)) return
                cleanupOnMainThread()
                if (continuation.isActive) continuation.resume(result)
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

                val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull()
                if (cookieManager == null) {
                    complete(null)
                    return@post
                }

                try {
                    cookieManager.setAcceptCookie(true)

                    val root = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutDirection = View.LAYOUT_DIRECTION_RTL
                        setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                        setBackgroundColor(Color.rgb(20, 22, 28))
                    }

                    val titleView = TextView(activity).apply {
                        text = "التحقق من الموقع"
                        textSize = 18f
                        setTextColor(Color.WHITE)
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                        setPadding(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 4))
                    }
                    val messageView = TextView(activity).apply {
                        text = "أكمل تحقق Cloudflare يدويًا. بعد اجتيازه وظهور صفحة ويب، اضغط «تحقق والمتابعة» لإغلاق النافذة ومتابعة الطلب."
                        textSize = 14f
                        setTextColor(Color.rgb(220, 222, 228))
                        gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                        setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 10))
                    }
                    statusView = messageView

                    val web = WebView(activity).apply {
                        isFocusable = true
                        isFocusableInTouchMode = true
                        isClickable = true
                        setBackgroundColor(Color.WHITE)
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            allowContentAccess = true
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(false)
                            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            userAgentString = userAgent
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            loadsImagesAutomatically = true
                            blockNetworkImage = false
                            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                        }
                    }
                    webView = web
                    cookieManager.setAcceptThirdPartyCookies(web, true)
                    web.webChromeClient = WebChromeClient()

                    val controls = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutDirection = View.LAYOUT_DIRECTION_RTL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(activity, 6), 0, dp(activity, 4))
                    }
                    val checkButton = Button(activity).apply {
                        text = "تحقق والمتابعة"
                        isAllCaps = false
                        isEnabled = false
                    }
                    val cancelButton = Button(activity).apply {
                        text = "إلغاء"
                        isAllCaps = false
                        setOnClickListener { complete(null) }
                    }
                    continueButton = checkButton
                    controls.addView(checkButton, LinearLayout.LayoutParams(0, dp(activity, 52), 1f))
                    controls.addView(cancelButton, LinearLayout.LayoutParams(0, dp(activity, 52), 1f))

                    root.addView(
                        titleView,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 44)),
                    )
                    root.addView(
                        messageView,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    )
                    root.addView(
                        web,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
                    )
                    root.addView(
                        controls,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 60)),
                    )

                    val verificationDialog = Dialog(activity)
                    dialog = verificationDialog
                    verificationDialog.setContentView(root)
                    verificationDialog.setCancelable(true)
                    verificationDialog.setCanceledOnTouchOutside(false)
                    verificationDialog.setOnCancelListener { complete(null) }
                    verificationDialog.setOnDismissListener {
                        if (!finished.get()) complete(null)
                    }
                    verificationDialog.show()
                    verificationDialog.window?.apply {
                        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                    }

                    web.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: android.graphics.Bitmap?) {
                            super.onPageStarted(view, pageUrl, favicon)
                            if (!finished.get()) {
                                statusView?.text = "جارٍ تحميل الصفحة… أكمل التحقق إذا ظهر، ثم اضغط «تحقق والمتابعة»."
                                continueButton?.isEnabled = false
                            }
                        }

                        override fun onPageFinished(view: WebView?, pageUrl: String?) {
                            super.onPageFinished(view, pageUrl)
                            if (!finished.get()) {
                                statusView?.text = "إذا انتهى التحقق وظهرت صفحة الموقع، اضغط «تحقق والمتابعة»."
                                continueButton?.isEnabled = true
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: android.webkit.WebResourceResponse?,
                        ) {
                            super.onReceivedHttpError(view, request, errorResponse)
                            if (request?.isForMainFrame == true && !finished.get()) {
                                val code = errorResponse?.statusCode
                                statusView?.text = if (code == 403 || code == 429 || code == 503) {
                                    "يبدو أن التحقق ما زال مطلوبًا. أكمله في الصفحة ثم أعد الفحص."
                                } else {
                                    "تعذّر تحميل الصفحة بالكامل. يمكنك إعادة المحاولة داخل الصفحة أو الإلغاء."
                                }
                                continueButton?.isEnabled = true
                            }
                        }
                    }

                    checkButton.setOnClickListener {
                        val currentView = webView
                        if (currentView == null || finished.get()) return@setOnClickListener
                        checkButton.isEnabled = false
                        statusView?.text = "جارٍ فحص الصفحة الحالية…"

                        val snapshotScript = """
                            (function() {
                              try {
                                var d = document.documentElement;
                                return {
                                  url: location.href || "",
                                  title: document.title || "",
                                  html: d ? (d.outerHTML || "") : "",
                                  readyState: document.readyState || ""
                                };
                              } catch (e) {
                                return { url: location.href || "", title: "", html: "", readyState: "" };
                              }
                            })();
                        """.trimIndent()

                        currentView.evaluateJavascript(snapshotScript) { rawSnapshot ->
                            if (finished.get()) return@evaluateJavascript
                            val snapshot = parseSnapshot(rawSnapshot)
                            if (snapshot == null) {
                                statusView?.text = "لم أتمكن من قراءة الصفحة. انتظر قليلًا ثم أعد الفحص."
                                checkButton.isEnabled = true
                                return@evaluateJavascript
                            }
                            if (!isHttpPage(snapshot.url)) {
                                statusView?.text = "انتظر حتى تُحمّل صفحة ويب باستخدام HTTP أو HTTPS، ثم أعد الفحص."
                                checkButton.isEnabled = true
                                return@evaluateJavascript
                            }
                            if (!isReadyForManualConfirmation(snapshot.readyState, snapshot.title, snapshot.html)) {
                                statusView?.text = if (!snapshot.readyState.equals("complete", ignoreCase = true) || snapshot.html.isBlank()) {
                                    "الصفحة ما زالت تُحمّل. انتظر اكتمالها ثم أعد الفحص."
                                } else {
                                    "ما زالت صفحة تحقق Cloudflare ظاهرة. أكملها يدويًا ثم اضغط «تحقق والمتابعة» مجددًا."
                                }
                                checkButton.isEnabled = true
                                return@evaluateJavascript
                            }
                            runCatching { cookieManager.flush() }
                            complete(Jsoup.parse(snapshot.html, snapshot.url))
                        }
                    }

                    val timeout = Runnable {
                        if (!finished.get()) {
                            statusView?.text = "انتهت مهلة التحقق. أعد المحاولة عند الحاجة."
                            continueButton?.isEnabled = false
                            val closeAfterNotice = Runnable { complete(null) }
                            timeoutRunnable = closeAfterNotice
                            mainHandler.postDelayed(closeAfterNotice, 1_200L)
                        }
                    }
                    timeoutRunnable = timeout
                    mainHandler.postDelayed(timeout, MAX_WAIT_MS)

                    web.requestFocus()
                    web.loadUrl(url)
                } catch (_: Exception) {
                    complete(null)
                }
            }
        }

    /** Confirmation depends on the current page and challenge state, not the request's original URL. */
    internal fun isReadyForManualConfirmation(readyState: String, title: String, html: String): Boolean =
        readyState.equals("complete", ignoreCase = true) &&
            html.isNotBlank() &&
            !isCloudflareChallengePage(title, html)

    /** Shared detector for HTTP responses and the user-confirmed WebView page. */
    internal fun isCloudflareChallengePage(title: String, html: String): Boolean {
        val lowerTitle = title.lowercase()
        val lowerHtml = html.take(32_000).lowercase()
        val explicitMarkers = listOf(
            "<title>just a moment",
            "cf-browser-verification",
            "cf-chl-widget",
            "__cf_chl_opt",
            "challenge-running",
            "checking your browser",
            "checking if the site connection is secure",
            "attention required",
            "verify you are human",
            "/cdn-cgi/challenge-platform/",
        )
        val turnstileChallenge = lowerHtml.contains("cf-turnstile") &&
            (lowerHtml.contains("_cf_chl_") ||
                lowerHtml.contains("verify you are human") ||
                lowerTitle.contains("just a moment"))
        return lowerTitle.contains("just a moment") ||
            explicitMarkers.any { marker -> lowerHtml.contains(marker) } ||
            turnstileChallenge
    }

    private fun parseSnapshot(raw: String?): PageSnapshot? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val decoded = JSONTokener(raw).nextValue()
            val objectValue = when (decoded) {
                is JSONObject -> decoded
                is String -> JSONObject(decoded)
                else -> return@runCatching null
            }
            PageSnapshot(
                url = objectValue.optString("url"),
                title = objectValue.optString("title"),
                html = objectValue.optString("html"),
                readyState = objectValue.optString("readyState"),
            )
        }.getOrNull()
    }

    /** Do not bind the confirmation to the request's starting URL or host. */
    private fun isHttpPage(url: String): Boolean = runCatching {
        val current = Uri.parse(url)
        !current.host.isNullOrBlank() &&
            (current.scheme.equals("http", ignoreCase = true) || current.scheme.equals("https", ignoreCase = true))
    }.getOrDefault(false)

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density + 0.5f).toInt()
}
