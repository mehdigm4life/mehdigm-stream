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
 * Shows an interactive WebView for a manually completed Cloudflare check.
 * A fresh CloudStream session can require an explicit confirmation even when the server reuses a clear page;
 * no challenge interaction is automated or simulated.
 */
internal class ManualVerificationProgress(
    private val challengeUrl: String,
    private val minimumSettleMs: Long = 7_000L,
    private val stablePageMs: Long = 2_500L,
    private val networkIdleMs: Long = 2_000L,
    private val domQuietMsRequired: Long = 2_000L,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var confirmationRequested = false
    private var confirmationStartedAtMs: Long? = null
    private var lastReadyPageUrl: String? = null
    private var lastContentSignature: String? = null
    private var stableSinceMs: Long? = null
    private var networkIdleSinceMs: Long? = null
    private var lastNetworkActivityToken: Long? = null

    val isConfirmationRequested: Boolean
        get() = confirmationRequested

    /** Returns the original challenge URL once, then null to make confirmation a one-shot action. */
    fun requestConfirmation(): String? {
        if (confirmationRequested) return null
        confirmationRequested = true
        confirmationStartedAtMs = clockMs()
        resetPageStability()
        return challengeUrl
    }

    /** Waits for a full load, an idle network, and an unchanged DOM before allowing the WebView to close. */
    fun observePage(
        pageUrl: String,
        isReady: Boolean,
        challengeActive: Boolean,
        contentSignature: String = pageUrl,
        pendingRequests: Int = 0,
        unfinishedImages: Int = 0,
        domQuietForMs: Long = REQUIRED_DOM_QUIET_MS,
        webViewProgress: Int = 100,
        networkActivityToken: Long = 0L,
        nowMs: Long = clockMs(),
    ): Boolean {
        val confirmedAt = confirmationStartedAtMs ?: return false
        val resourcesStillLoading = pendingRequests > 0 || unfinishedImages > 0 || webViewProgress < 100
        if (!confirmationRequested || pageUrl.isBlank() || !isReady || challengeActive || resourcesStillLoading ||
            domQuietForMs < domQuietMsRequired
        ) {
            resetPageStability()
            if (networkActivityToken != 0L) lastNetworkActivityToken = networkActivityToken
            return false
        }

        val networkActivityChanged = networkActivityToken != 0L &&
            lastNetworkActivityToken != null &&
            lastNetworkActivityToken != networkActivityToken
        if (networkActivityToken != 0L) lastNetworkActivityToken = networkActivityToken
        if (networkActivityChanged) {
            resetPageStability()
            networkIdleSinceMs = nowMs
            return false
        }

        val signature = contentSignature.ifBlank { pageUrl }
        if (lastReadyPageUrl != pageUrl || lastContentSignature != signature) {
            lastReadyPageUrl = pageUrl
            lastContentSignature = signature
            stableSinceMs = nowMs
            networkIdleSinceMs = nowMs
        } else if (stableSinceMs == null) {
            stableSinceMs = nowMs
        }
        if (networkIdleSinceMs == null) networkIdleSinceMs = nowMs

        val confirmedDurationMs = nowMs - confirmedAt
        val stableDurationMs = nowMs - (stableSinceMs ?: nowMs)
        val networkIdleDurationMs = nowMs - (networkIdleSinceMs ?: nowMs)
        return confirmedDurationMs >= minimumSettleMs &&
            stableDurationMs >= stablePageMs &&
            networkIdleDurationMs >= networkIdleMs
    }

    private fun resetPageStability() {
        lastReadyPageUrl = null
        lastContentSignature = null
        stableSinceMs = null
        networkIdleSinceMs = null
    }

    internal companion object {
        const val REQUIRED_DOM_QUIET_MS = 2_000L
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
        val contentSignature: String,
        val pendingRequests: Int,
        val unfinishedImages: Int,
        val domQuietForMs: Long,
        val networkActivityToken: Long,
    )

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun solve(
        activity: Activity?,
        url: String,
        userAgent: String,
        requireManualConfirmation: Boolean = false,
    ): Document? =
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
                        text = if (requireManualConfirmation) {
                            "أكمل تحدي Cloudflare يدويًا ثم اضغط «تحقق والمتابعة» مرة واحدة؛ سأنتظر اكتمال الأقسام والصور قبل الإغلاق."
                        } else {
                            "أكمل تحقق Cloudflare يدويًا عند ظهوره. إذا كانت الصفحة الأصلية مفتوحة بالفعل فسيُتابع الطلب تلقائيًا؛ وإلا اضغط «تحقق والمتابعة» مرة واحدة."
                        }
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

                    val networkTrackingScript = """
                        (function() {
                          try {
                            var tracker = window.__faselhdLoadTracker;
                            if (!tracker) {
                              tracker = { pending: 0, lastNetworkActivity: Date.now(), lastDomMutation: Date.now() };
                              window.__faselhdLoadTracker = tracker;
                            }
                            function beginRequest() {
                              tracker.pending = (tracker.pending || 0) + 1;
                              tracker.lastNetworkActivity = Date.now();
                            }
                            function finishRequest() {
                              tracker.pending = Math.max(0, (tracker.pending || 0) - 1);
                              tracker.lastNetworkActivity = Date.now();
                            }
                            function isSameOriginRequest(input) {
                              try {
                                var raw = typeof input === "string" ? input : (input && input.url) || "";
                                return !raw || new URL(raw, location.href).origin === location.origin;
                              } catch (e) { return true; }
                            }
                            if (!tracker.fetchWrapped && typeof window.fetch === "function") {
                              var originalFetch = window.fetch;
                              window.fetch = function() {
                                var track = isSameOriginRequest(arguments[0]);
                                if (track) beginRequest();
                                var result;
                                try {
                                  result = originalFetch.apply(this, arguments);
                                } catch (e) {
                                  if (track) finishRequest();
                                  throw e;
                                }
                                return Promise.resolve(result).then(function(value) {
                                  if (track) finishRequest();
                                  return value;
                                }, function(error) {
                                  if (track) finishRequest();
                                  throw error;
                                });
                              };
                              tracker.fetchWrapped = true;
                            }
                            if (!tracker.xhrOpenWrapped && window.XMLHttpRequest) {
                              var originalOpen = XMLHttpRequest.prototype.open;
                              XMLHttpRequest.prototype.open = function(method, url) {
                                this.__faselhdTrackRequest = isSameOriginRequest(url);
                                return originalOpen.apply(this, arguments);
                              };
                              tracker.xhrOpenWrapped = true;
                            }
                            if (!tracker.xhrWrapped && window.XMLHttpRequest) {
                              var originalSend = XMLHttpRequest.prototype.send;
                              XMLHttpRequest.prototype.send = function() {
                                var xhr = this;
                                var track = xhr.__faselhdTrackRequest !== false;
                                var done = false;
                                function finishOnce() {
                                  if (done) return;
                                  done = true;
                                  if (track) finishRequest();
                                }
                                if (track) beginRequest();
                                xhr.addEventListener("loadend", finishOnce);
                                try {
                                  return originalSend.apply(xhr, arguments);
                                } catch (e) {
                                  finishOnce();
                                  throw e;
                                }
                              };
                              tracker.xhrWrapped = true;
                            }
                            if (!tracker.observer && window.MutationObserver && document.documentElement) {
                              tracker.observer = new MutationObserver(function(records) {
                                if (records && records.length) tracker.lastDomMutation = Date.now();
                              });
                              tracker.observer.observe(document.documentElement, {
                                childList: true,
                                characterData: true,
                                subtree: true,
                                attributes: true,
                                attributeFilter: ["src", "srcset", "data-src", "data-lazy-src", "data-original"]
                              });
                            }
                          } catch (e) {}
                        })();
                    """.trimIndent()

                    fun pageSnapshotScript(includeFullHtml: Boolean): String {
                        val serializedHtml = if (includeFullHtml) "html" else "html.slice(0, 32000)"
                        return """
                            (function() {
                              try {
                                var d = document.documentElement;
                                var html = d ? (d.outerHTML || "") : "";
                                var text = d ? (d.innerText || d.textContent || "") : "";
                                var images = Array.prototype.slice.call(document.images || []);
                                var imageSignature = [];
                                var unfinishedImages = 0;
                                function isNearViewport(img) {
                                  try {
                                    var rect = img.getBoundingClientRect();
                                    var height = window.innerHeight || document.documentElement.clientHeight || 0;
                                    return rect.width > 0 && rect.height > 0 && rect.bottom >= -100 && rect.top <= height + 100;
                                  } catch (e) { return false; }
                                }
                                images.forEach(function(img) {
                                  var src = img.currentSrc || img.getAttribute("src") || img.getAttribute("data-src") ||
                                    img.getAttribute("data-lazy-src") || img.getAttribute("data-original") || "";
                                  imageSignature.push(src + ":" + (img.complete ? "1" : "0"));
                                  if (!src || src.indexOf("data:") === 0 || src === "about:blank" || img.complete) return;
                                  var lazy = (img.getAttribute("loading") || "").toLowerCase() === "lazy";
                                  var highPriority = (img.getAttribute("fetchpriority") || "").toLowerCase() === "high";
                                  if (!lazy || highPriority || isNearViewport(img)) unfinishedImages++;
                                });
                                var cards = document.querySelectorAll(".blockMovie, .postDiv, .epDivHome, .swiper-slide").length;
                                var signatureSource = html + "|" + text.length + "|" + cards + "|" + imageSignature.join("|");
                                var hash = 0;
                                for (var i = 0; i < signatureSource.length; i++) {
                                  hash = ((hash * 31) + signatureSource.charCodeAt(i)) | 0;
                                }
                                var tracker = window.__faselhdLoadTracker || null;
                                return {
                                  url: location.href || "",
                                  title: document.title || "",
                                  html: $serializedHtml,
                                  readyState: document.readyState || "",
                                  contentSignature: signatureSource.length + ":" + hash + ":" + cards + ":" + images.length,
                                  pendingRequests: tracker ? (tracker.pending || 0) : 0,
                                  unfinishedImages: unfinishedImages,
                                  domQuietForMs: tracker ? Math.max(0, Date.now() - (tracker.lastDomMutation || Date.now())) : 2147483647,
                                  networkActivityToken: tracker ? (tracker.lastNetworkActivity || 0) : 0
                                };
                              } catch (e) {
                                return {
                                  url: location.href || "", title: "", html: "", readyState: "",
                                  contentSignature: "", pendingRequests: 0, unfinishedImages: 0,
                                  domQuietForMs: 0, networkActivityToken: 0
                                };
                              }
                            })();
                        """.trimIndent()
                    }
                    val readinessScript = pageSnapshotScript(includeFullHtml = false)
                    val fullPageScript = pageSnapshotScript(includeFullHtml = true)

                    fun isCurrentChallenge(snapshot: PageSnapshot?): Boolean = if (snapshot != null) {
                        isCloudflareChallengePage(snapshot.title, snapshot.html)
                    } else {
                        isVerificationBlockedStatus(mainFrameHttpStatus)
                    }

                    fun observeLoadedPage(snapshot: PageSnapshot?, view: WebView): Boolean {
                        val challengeActive = isCurrentChallenge(snapshot)
                        val ready = snapshot != null &&
                            isHttpPage(snapshot.url) &&
                            isReadyForManualConfirmation(snapshot.readyState, snapshot.title, snapshot.html)
                        return verificationProgress.observePage(
                            pageUrl = snapshot?.url.orEmpty(),
                            isReady = ready,
                            challengeActive = challengeActive,
                            contentSignature = snapshot?.contentSignature.orEmpty(),
                            pendingRequests = snapshot?.pendingRequests ?: 0,
                            unfinishedImages = snapshot?.unfinishedImages ?: 0,
                            domQuietForMs = snapshot?.domQuietForMs ?: 0L,
                            webViewProgress = view.progress,
                            networkActivityToken = snapshot?.networkActivityToken ?: 0L,
                        )
                    }

                    fun loadingStatus(snapshot: PageSnapshot?, progress: Int): String = when {
                        snapshot == null -> "جارٍ فحص تحميل الصفحة…"
                        !isHttpPage(snapshot.url) -> "جارٍ انتظار صفحة الموقع الأصلية…"
                        isCurrentChallenge(snapshot) -> "أكمل تحقق Cloudflare ثم انتظر اكتمال تحميل الموقع."
                        !snapshot.readyState.equals("complete", ignoreCase = true) || progress < 100 ->
                            "جارٍ تحميل الصفحة بالكامل…"
                        snapshot.pendingRequests > 0 -> "جارٍ تحميل الأقسام والبيانات؛ لن تُغلق الصفحة قبل انتهاء الطلبات."
                        snapshot.unfinishedImages > 0 -> "جارٍ تحميل الصور الظاهرة…"
                        snapshot.domQuietForMs < ManualVerificationProgress.REQUIRED_DOM_QUIET_MS ->
                            "المحتوى ما زال يتغير؛ جارٍ انتظار اكتمال القوائم والصور."
                        else -> "تم تحميل الموارد؛ جارٍ التأكد من استقرار كل المحتوى قبل الإغلاق…"
                    }

                    fun captureVerifiedPage(view: WebView) {
                        if (finished.get() || !verificationProgress.isConfirmationRequested) return
                        inspectionInProgress = true
                        view.evaluateJavascript(fullPageScript) { rawSnapshot ->
                            inspectionInProgress = false
                            if (finished.get() || !verificationProgress.isConfirmationRequested) return@evaluateJavascript
                            val snapshot = parseSnapshot(rawSnapshot)
                            if (snapshot != null && observeLoadedPage(snapshot, view)) {
                                runCatching { cookieManager.flush() }
                                complete(Jsoup.parse(snapshot.html, snapshot.url))
                                return@evaluateJavascript
                            }

                            statusView?.text = loadingStatus(snapshot, view.progress)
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
                                if (snapshot != null && observeLoadedPage(snapshot, currentView)) {
                                    statusView?.text = "اكتمل التحميل؛ جارٍ حفظ الصفحة الآن…"
                                    captureVerifiedPage(currentView)
                                    return@evaluateJavascript
                                }

                                statusView?.text = loadingStatus(snapshot, currentView.progress)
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
                            view?.evaluateJavascript(networkTrackingScript, null)
                            if (verificationProgress.isConfirmationRequested) {
                                waitingForTargetPageStart = false
                                statusView?.text = "جارٍ تحميل الصفحة وجميع الأقسام والصور…"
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
                            view?.evaluateJavascript(networkTrackingScript, null)
                            if (verificationProgress.isConfirmationRequested) {
                                waitingForTargetPageStart = false
                                statusView?.text = "جارٍ تحميل جميع الأقسام والصور والتحقق من استقرار الصفحة…"
                                continueButton?.isEnabled = false
                                scheduleVerificationPoll(0L)
                            } else {
                                statusView?.text = if (requireManualConfirmation) {
                                    "حتى إذا لم يظهر التحدي بسبب ملفات الارتباط، اضغط «تحقق والمتابعة» وسأنتظر اكتمال الأقسام والصور قبل الإغلاق."
                                } else {
                                    "إذا كان التحقق منتهيًا فسيُتابع الطلب تلقائيًا؛ وإلا أكمله يدويًا واضغط «تحقق والمتابعة» مرة واحدة."
                                }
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
                                            val challengeActive = isCurrentChallenge(snapshot)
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
                                                requireManualConfirmation = requireManualConfirmation,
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
                        mainFrameHttpStatus = null

                        checkButton.isEnabled = false
                        continueButton?.isEnabled = false
                        if (isSamePageUrl(currentView.url.orEmpty(), challengeUrl)) {
                            waitingForTargetPageStart = false
                            statusView?.text = "جارٍ انتظار اكتمال جميع الأقسام والصور واستقرار الصفحة…"
                            scheduleVerificationPoll(0L)
                        } else {
                            waitingForTargetPageStart = true
                            statusView?.text = "جارٍ إعادة تحميل الصفحة؛ سأنتظر اكتمال الأقسام والصور والطلبات قبل الإغلاق…"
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
                contentSignature = objectValue.optString("contentSignature"),
                pendingRequests = objectValue.optInt("pendingRequests", 0),
                unfinishedImages = objectValue.optInt("unfinishedImages", 0),
                domQuietForMs = objectValue.optLong("domQuietForMs", 0L),
                networkActivityToken = objectValue.optLong("networkActivityToken", 0L),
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
        requireManualConfirmation: Boolean = false,
    ): Boolean = !requireManualConfirmation &&
        isReady &&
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
