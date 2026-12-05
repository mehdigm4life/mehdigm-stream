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
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Shows a normal, interactive WebView when FaselHD requires a Cloudflare check.
 * The user completes any challenge themselves; an already-cleared initial page continues automatically,
 * while one explicit confirmation returns a navigated WebView to the original URL. No challenge is simulated.
 */
internal class CloudflareVerificationState(
    private val recheckGracePeriodMs: Long = 10_000L,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val generation = AtomicLong(0L)
    private val lastVerifiedAtMs = AtomicLong(Long.MIN_VALUE)

    fun snapshot(): Long = generation.get()

    fun recordVerifiedSession() {
        lastVerifiedAtMs.set(clockMs())
        generation.incrementAndGet()
    }

    fun needsRecheckAfterWaiting(snapshot: Long): Boolean {
        if (generation.get() != snapshot) return true
        val verifiedAt = lastVerifiedAtMs.get()
        if (verifiedAt == Long.MIN_VALUE) return false
        val ageMs = clockMs() - verifiedAt
        return ageMs >= 0L && ageMs <= recheckGracePeriodMs
    }
}

internal class ManualVerificationProgress(private val challengeUrl: String) {
    private var confirmationRequested = false
    private var stableReadyPageCount = 0
    private var lastReadyPageUrl: String? = null

    val isConfirmationRequested: Boolean
        get() = confirmationRequested

    /** Returns the original challenge URL once, then null to make confirmation a one-shot action. */
    fun requestConfirmation(): String? {
        if (confirmationRequested) return null
        confirmationRequested = true
        resetStablePage()
        return challengeUrl
    }

    fun observePage(pageUrl: String, isReady: Boolean, challengeActive: Boolean): Boolean {
        if (!confirmationRequested) return false
        if (!isReady || challengeActive || pageUrl.isBlank()) {
            resetStablePage()
            return false
        }
        if (lastReadyPageUrl != pageUrl) {
            lastReadyPageUrl = pageUrl
            stableReadyPageCount = 1
            return false
        }
        stableReadyPageCount++
        return stableReadyPageCount >= 2
    }

    private fun resetStablePage() {
        stableReadyPageCount = 0
        lastReadyPageUrl = null
    }
}

object CloudflareSolver {
    private const val MAX_WAIT_MS = 180_000L
    private const val VERIFICATION_POLL_INTERVAL_MS = 750L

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
            var verificationRunnable: Runnable? = null
            var waitingForTargetPageStart = false
            var inspectionInProgress = false
            var initialPageFinished = false
            var mainFrameHttpStatus: Int? = null
            val verificationProgress = ManualVerificationProgress(url)

            fun cleanupOnMainThread() {
                timeoutRunnable?.let(mainHandler::removeCallbacks)
                verificationRunnable?.let(mainHandler::removeCallbacks)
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
                        text = "أكمل تحقق Cloudflare يدويًا عند ظهوره. إذا كانت الصفحة الأصلية مفتوحة بالفعل فسيُتابع الطلب تلقائيًا؛ وإلا اضغط «تحقق والمتابعة» مرة واحدة."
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

                    fun scheduleVerificationPoll(delayMs: Long = 0L) {
                        val poll = verificationRunnable ?: return
                        mainHandler.removeCallbacks(poll)
                        mainHandler.postDelayed(poll, delayMs)
                    }

                    val readinessScript = """
                        (function() {
                          try {
                            var d = document.documentElement;
                            var html = d ? (d.outerHTML || "") : "";
                            return {
                              url: location.href || "",
                              title: document.title || "",
                              html: html.slice(0, 32000),
                              readyState: document.readyState || ""
                            };
                          } catch (e) {
                            return { url: location.href || "", title: "", html: "", readyState: "" };
                          }
                        })();
                    """.trimIndent()
                    val fullPageScript = """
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

                    fun captureVerifiedPage(view: WebView) {
                        if (finished.get() || !verificationProgress.isConfirmationRequested) return
                        inspectionInProgress = true
                        view.evaluateJavascript(fullPageScript) { rawSnapshot ->
                            inspectionInProgress = false
                            if (finished.get() || !verificationProgress.isConfirmationRequested) return@evaluateJavascript
                            val snapshot = parseSnapshot(rawSnapshot)
                            val challengeActive = isVerificationBlockedStatus(mainFrameHttpStatus) ||
                                (snapshot?.let { isCloudflareChallengePage(it.title, it.html) } ?: false)
                            val ready = snapshot != null &&
                                isHttpPage(snapshot.url) &&
                                isReadyForManualConfirmation(snapshot.readyState, snapshot.title, snapshot.html)
                            val verificationComplete = verificationProgress.observePage(
                                pageUrl = snapshot?.url.orEmpty(),
                                isReady = ready,
                                challengeActive = challengeActive,
                            )
                            if (snapshot != null && verificationComplete) {
                                runCatching { cookieManager.flush() }
                                complete(Jsoup.parse(snapshot.html, snapshot.url))
                                return@evaluateJavascript
                            }

                            statusView?.text = when {
                                snapshot == null -> "تعذّر فحص الصفحة بعد التحميل؛ سأعيد الفحص تلقائيًا."
                                !isHttpPage(snapshot.url) -> "جارٍ انتظار صفحة الموقع الأصلية…"
                                challengeActive -> "أكمل تحقق Cloudflare يدويًا؛ سيتم الإغلاق تلقائيًا بعد زوال التحدي."
                                else -> "الصفحة تتغير أو ما زالت تُحمّل؛ سأعيد الفحص تلقائيًا."
                            }
                            scheduleVerificationPoll(VERIFICATION_POLL_INTERVAL_MS)
                        }
                    }

                    val verificationMonitor = object : Runnable {
                        override fun run() {
                            if (finished.get() || !verificationProgress.isConfirmationRequested) return
                            if (waitingForTargetPageStart) return
                            val currentView = webView ?: return
                            if (inspectionInProgress) {
                                scheduleVerificationPoll(VERIFICATION_POLL_INTERVAL_MS)
                                return
                            }

                            inspectionInProgress = true
                            currentView.evaluateJavascript(readinessScript) { rawSnapshot ->
                                inspectionInProgress = false
                                if (finished.get() || !verificationProgress.isConfirmationRequested) return@evaluateJavascript
                                val snapshot = parseSnapshot(rawSnapshot)
                                val challengeActive = isVerificationBlockedStatus(mainFrameHttpStatus) ||
                                    (snapshot?.let { isCloudflareChallengePage(it.title, it.html) } ?: false)
                                val ready = snapshot != null &&
                                    isHttpPage(snapshot.url) &&
                                    isReadyForManualConfirmation(snapshot.readyState, snapshot.title, snapshot.html)
                                val verificationComplete = verificationProgress.observePage(
                                    pageUrl = snapshot?.url.orEmpty(),
                                    isReady = ready,
                                    challengeActive = challengeActive,
                                )
                                if (snapshot != null && verificationComplete) {
                                    statusView?.text = "تم تحميل الصفحة؛ جارٍ إنهاء التحقق تلقائيًا…"
                                    captureVerifiedPage(currentView)
                                    return@evaluateJavascript
                                }

                                statusView?.text = when {
                                    snapshot == null -> "جارٍ انتظار صفحة التحقق…"
                                    !isHttpPage(snapshot.url) -> "جارٍ الرجوع إلى الصفحة التي ظهر فيها التحدي…"
                                    !snapshot.readyState.equals("complete", ignoreCase = true) || snapshot.html.isBlank() ->
                                        "جارٍ تحميل الصفحة الأصلية؛ سيتم فحصها تلقائيًا."
                                    challengeActive ->
                                        "أكمل تحقق Cloudflare يدويًا؛ سيتم الإغلاق تلقائيًا بعد زوال التحدي."
                                    else -> "جارٍ التأكد من استقرار الصفحة…"
                                }
                                scheduleVerificationPoll(VERIFICATION_POLL_INTERVAL_MS)
                            }
                        }
                    }
                    verificationRunnable = verificationMonitor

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
                            mainFrameHttpStatus = null
                            if (finished.get()) return
                            if (verificationProgress.isConfirmationRequested) {
                                waitingForTargetPageStart = false
                                statusView?.text = "جارٍ الرجوع إلى صفحة التحدي وفحصها تلقائيًا…"
                                continueButton?.isEnabled = false
                                scheduleVerificationPoll(250L)
                            } else {
                                statusView?.text = "جارٍ تحميل الصفحة… أكمل التحقق إذا ظهر."
                                continueButton?.isEnabled = false
                            }
                        }

                        override fun onPageFinished(view: WebView?, pageUrl: String?) {
                            super.onPageFinished(view, pageUrl)
                            if (finished.get()) return
                            if (verificationProgress.isConfirmationRequested) {
                                waitingForTargetPageStart = false
                                statusView?.text = "تم تحميل الصفحة؛ جارٍ فحصها تلقائيًا."
                                continueButton?.isEnabled = false
                                scheduleVerificationPoll(0L)
                            } else {
                                statusView?.text = "إذا كان التحقق منتهيًا فسيُتابع الطلب تلقائيًا؛ وإلا أكمله يدويًا واضغط «تحقق والمتابعة» مرة واحدة."
                                continueButton?.isEnabled = true
                                if (!initialPageFinished) {
                                    initialPageFinished = true
                                    val initialView = view
                                    if (initialView != null) {
                                        val finishedUrl = pageUrl.orEmpty()
                                        initialView.evaluateJavascript(readinessScript) { rawSnapshot ->
                                            if (finished.get() || verificationProgress.isConfirmationRequested) {
                                                return@evaluateJavascript
                                            }
                                            val snapshot = parseSnapshot(rawSnapshot)
                                            val challengeActive = isVerificationBlockedStatus(mainFrameHttpStatus) ||
                                                (snapshot?.let { isCloudflareChallengePage(it.title, it.html) } ?: false)
                                            val ready = snapshot != null &&
                                                isHttpPage(snapshot.url) &&
                                                isReadyForManualConfirmation(snapshot.readyState, snapshot.title, snapshot.html) &&
                                                !challengeActive
                                            val isAlreadyVerifiedInitialPage = snapshot != null && shouldAutoContinueInitialPage(
                                                pageUrl = snapshot.url,
                                                targetUrl = url,
                                                finishedUrl = finishedUrl,
                                                isReady = ready,
                                                challengeActive = challengeActive,
                                            )
                                            if (isAlreadyVerifiedInitialPage && verificationProgress.requestConfirmation() != null) {
                                                continueButton?.isEnabled = false
                                                statusView?.text = "تم تجاوز التحقق مسبقًا؛ جارٍ متابعة الطلب تلقائيًا…"
                                                scheduleVerificationPoll(0L)
                                            }
                                        }
                                    }
                                }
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
                                mainFrameHttpStatus = code
                                statusView?.text = if (isVerificationBlockedStatus(code)) {
                                    if (verificationProgress.isConfirmationRequested) {
                                        "أكمل تحقق Cloudflare؛ سيتم فحص الصفحة تلقائيًا بعد انتهائه."
                                    } else {
                                        "يبدو أن التحقق ما زال مطلوبًا. أكمله في الصفحة ثم اضغط مرة واحدة للمتابعة."
                                    }
                                } else {
                                    "تعذّر تحميل الصفحة بالكامل. يمكنك إعادة المحاولة داخل الصفحة أو الإلغاء."
                                }
                                if (verificationProgress.isConfirmationRequested) {
                                    continueButton?.isEnabled = false
                                    scheduleVerificationPoll(VERIFICATION_POLL_INTERVAL_MS)
                                } else {
                                    continueButton?.isEnabled = true
                                }
                            }
                        }
                    }

                    checkButton.setOnClickListener {
                        val currentView = webView
                        if (currentView == null || finished.get()) return@setOnClickListener
                        val challengeUrl = verificationProgress.requestConfirmation() ?: return@setOnClickListener

                        checkButton.isEnabled = false
                        continueButton?.isEnabled = false
                        if (isSamePageUrl(currentView.url.orEmpty(), challengeUrl)) {
                            waitingForTargetPageStart = false
                            statusView?.text = "الصفحة الأصلية مفتوحة؛ جارٍ التأكد تلقائيًا من انتهاء التحقق…"
                            scheduleVerificationPoll(0L)
                        } else {
                            waitingForTargetPageStart = true
                            statusView?.text = "جارٍ الرجوع إلى الصفحة التي ظهر فيها التحدي؛ سيتم الفحص والإغلاق تلقائيًا بعد نجاح التحقق."
                            runCatching { currentView.loadUrl(challengeUrl) }.onFailure {
                                waitingForTargetPageStart = false
                                statusView?.text = "تعذّر فتح صفحة التحقق الأصلية."
                                complete(null)
                            }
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

    internal fun isVerificationBlockedStatus(statusCode: Int?): Boolean =
        statusCode == 403 || statusCode == 429 || statusCode == 503

    /** Ignores fragments, default ports, and a trailing slash when deciding whether WebView is already at the target. */
    internal fun isSamePageUrl(firstUrl: String, secondUrl: String): Boolean {
        fun normalized(url: String): String? = runCatching {
            val parsed = java.net.URI(url)
            val scheme = parsed.scheme?.lowercase() ?: return@runCatching null
            val host = parsed.host?.lowercase() ?: return@runCatching null
            if (scheme != "http" && scheme != "https") return@runCatching null
            val port = when {
                parsed.port == 80 && scheme == "http" -> -1
                parsed.port == 443 && scheme == "https" -> -1
                else -> parsed.port
            }
            val path = parsed.rawPath.orEmpty().ifBlank { "/" }.let {
                if (it.length > 1) it.trimEnd('/') else it
            }
            buildString {
                append(scheme).append("://").append(host)
                if (port >= 0) append(':').append(port)
                append(path)
                parsed.rawQuery?.let { append('?').append(it) }
            }
        }.getOrNull()
        return normalized(firstUrl) != null && normalized(firstUrl) == normalized(secondUrl)
    }

    internal fun isSameOriginUrl(firstUrl: String, secondUrl: String): Boolean {
        fun origin(url: String): Triple<String, String, Int>? = runCatching {
            val parsed = java.net.URI(url)
            val scheme = parsed.scheme?.lowercase() ?: return@runCatching null
            val host = parsed.host?.lowercase() ?: return@runCatching null
            if (scheme != "http" && scheme != "https") return@runCatching null
            val port = when {
                parsed.port >= 0 -> parsed.port
                scheme == "https" -> 443
                else -> 80
            }
            Triple(scheme, host, port)
        }.getOrNull()
        return origin(firstUrl) != null && origin(firstUrl) == origin(secondUrl)
    }

    internal fun shouldAutoContinueInitialPage(
        pageUrl: String,
        targetUrl: String,
        finishedUrl: String,
        isReady: Boolean,
        challengeActive: Boolean,
    ): Boolean = isReady &&
        !challengeActive &&
        isSameOriginUrl(pageUrl, targetUrl) &&
        (finishedUrl.isBlank() || isSamePageUrl(pageUrl, finishedUrl))

    /** Do not bind the confirmation to the request's starting URL or host. */
    private fun isHttpPage(url: String): Boolean = runCatching {
        val current = Uri.parse(url)
        !current.host.isNullOrBlank() &&
            (current.scheme.equals("http", ignoreCase = true) || current.scheme.equals("https", ignoreCase = true))
    }.getOrDefault(false)

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density + 0.5f).toInt()
}
