package com.topcinema

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** Resolves and remembers TopCinema's live origin by following its landing page in a hidden WebView. */
internal object TopCinemaRedirectResolver {
    const val DEFAULT_MAIN_URL = "https://topcineema.cc"
    const val PRIMARY_HOST = "topcineema.cc"

    private val BASE_SITE_HOSTS = setOf(
        PRIMARY_HOST,
        "www.$PRIMARY_HOST",
        "topcinema.io",
        "www.topcinema.io",
    )

    // Bump the preference namespace so an origin discovered for the retired default is not reused.
    private const val PREFS_NAME = "topcinema_site_urls_v2"
    private const val KEY_MAIN_ORIGIN = "main_origin"
    private const val KEY_KNOWN_HOSTS = "known_hosts"
    private const val DISCOVERY_TIMEOUT_MS = 18_000L
    private const val SETTLE_DELAY_MS = 900L
    private const val DISCOVERY_START_DELAY_MS = 350L

    @Volatile
    private var applicationContext: Context? = null

    @Volatile
    private var activeMainOrigin: String = DEFAULT_MAIN_URL

    private val knownHosts = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(BASE_SITE_HOSTS)
    }
    private val discoveryMutex = Mutex()
    private val discoveryScheduleLock = Any()
    private val discoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastDiscoveryAttemptElapsedMs = 0L

    @Volatile
    private var lastSuccessfulDiscoveryElapsedMs = 0L

    @Volatile
    private var discoveryInFlight = false

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        applicationContext = appContext
        runCatching {
            val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            preferences.getStringSet(KEY_KNOWN_HOSTS, emptySet()).orEmpty()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .forEach { knownHosts.add(it.lowercase()) }

            val storedOrigin = TopCinemaUrlTools.originOf(preferences.getString(KEY_MAIN_ORIGIN, null))
            if (storedOrigin != null) rememberOrigin(storedOrigin, persist = false)
        }
    }

    fun currentMainOrigin(): String = activeMainOrigin

    fun knownSiteHosts(): Set<String> = knownHosts.toSet()

    /**
     * Starts redirect discovery in the background when its cache is stale. The current origin is
     * returned immediately by [currentMainOrigin], so homepage requests never wait for WebView.
     * Discovery follows the configured topcineema.cc entry point in a hidden WebView, which catches
     * browser-side as well as HTTP redirects without pinning a final domain.
     */
    fun discoverCurrentMainOriginIfNeeded() {
        val now = SystemClock.elapsedRealtime()
        if (!shouldStartDiscovery(now)) return

        synchronized(discoveryScheduleLock) {
            val scheduledAt = SystemClock.elapsedRealtime()
            if (!shouldStartDiscovery(scheduledAt)) return
            lastDiscoveryAttemptElapsedMs = scheduledAt
            discoveryInFlight = true

            discoveryScope.launch {
                var succeeded = false
                try {
                    delay(DISCOVERY_START_DELAY_MS)
                    succeeded = discoverCurrentMainOriginNow()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // Keep using the last known origin and retry after a short backoff.
                } finally {
                    synchronized(discoveryScheduleLock) {
                        if (succeeded) {
                            lastSuccessfulDiscoveryElapsedMs = SystemClock.elapsedRealtime()
                        }
                        discoveryInFlight = false
                    }
                }
            }
        }
    }

    private fun shouldStartDiscovery(nowElapsedMs: Long): Boolean =
        TopCinemaRedirectDiscoveryPolicy.shouldStart(
            nowElapsedMs = nowElapsedMs,
            lastAttemptElapsedMs = lastDiscoveryAttemptElapsedMs,
            lastSuccessfulElapsedMs = lastSuccessfulDiscoveryElapsedMs,
            inFlight = discoveryInFlight
        )

    private suspend fun discoverCurrentMainOriginNow(): Boolean = discoveryMutex.withLock {
        val activity = findActiveActivity() ?: return@withLock false
        val observedUrl = try {
            discoverWithHiddenWebView(activity)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        val origin = TopCinemaUrlTools.originOf(observedUrl) ?: return@withLock false
        rememberOrigin(origin, persist = true)
        true
    }

    private fun rememberOrigin(origin: String, persist: Boolean) {
        val normalized = TopCinemaUrlTools.originOf(origin) ?: return
        val host = normalized.toHttpUrlOrNull()?.host?.lowercase() ?: return
        knownHosts.add(host)
        activeMainOrigin = normalized
        if (persist) {
            runCatching {
                applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()
                    ?.putString(KEY_MAIN_ORIGIN, normalized)
                    ?.putStringSet(KEY_KNOWN_HOSTS, knownHosts.toSet())
                    ?.apply()
            }
        }
    }

    private fun findActiveActivity(): Activity? {
        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            val activitiesField = activityThreadClass.getDeclaredField("mActivities").apply { isAccessible = true }
            val activities = activitiesField.get(activityThread) as? Map<*, *> ?: return null
            activities.values.firstNotNullOfOrNull { record ->
                if (record == null) return@firstNotNullOfOrNull null
                val activityField = record.javaClass.getDeclaredField("activity").apply { isAccessible = true }
                (activityField.get(record) as? Activity)
                    ?.takeIf { !it.isFinishing && !it.isDestroyed }
            }
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun discoverWithHiddenWebView(activity: Activity): String? =
        suspendCancellableCoroutine { continuation ->
            val mainHandler = Handler(Looper.getMainLooper())
            mainHandler.post {
                if (!continuation.isActive) return@post
                val rootView = runCatching {
                    activity.findViewById<ViewGroup>(android.R.id.content)
                }.getOrNull()
                if (rootView == null || activity.isFinishing || activity.isDestroyed) {
                    continuation.resume(null)
                    return@post
                }

                val handler = Handler(Looper.getMainLooper())
                var finished = false
                var latestUrl: String? = null
                var successfulPageUrl: String? = null
                var webView: WebView? = null
                var settleTask: Runnable? = null

                fun capture(url: String?) {
                    if (TopCinemaUrlTools.originOf(url) != null) latestUrl = url
                }

                fun finish(candidate: String?) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    webView?.let { view ->
                        runCatching { view.stopLoading() }
                        runCatching { rootView.removeView(view) }
                        runCatching { view.destroy() }
                    }
                    webView = null
                    val candidateOrigin = TopCinemaUrlTools.originOf(candidate)
                        ?: TopCinemaUrlTools.originOf(latestUrl)
                    val initialOrigin = TopCinemaUrlTools.originOf(DEFAULT_MAIN_URL)
                    val failedInitialLoad = successfulPageUrl == null && candidateOrigin == initialOrigin
                    val result = if (failedInitialLoad) null else candidateOrigin
                    if (continuation.isActive) continuation.resume(result)
                }

                continuation.invokeOnCancellation {
                    mainHandler.post { finish(null) }
                }

                val view = try {
                    WebView(activity)
                } catch (_: Throwable) {
                    finish(null)
                    return@post
                }
                webView = view
                view.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                view.alpha = 0f
                view.translationX = 10_000f
                view.translationY = 10_000f
                view.isFocusable = false
                view.isFocusableInTouchMode = false
                view.isClickable = false
                view.isLongClickable = false
                view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

                val ready = runCatching {
                    view.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        blockNetworkImage = true
                        loadsImagesAutomatically = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        allowFileAccess = false
                        allowContentAccess = false
                    }
                    val cookies = CookieManager.getInstance()
                    cookies.setAcceptCookie(true)
                    cookies.setAcceptThirdPartyCookies(view, true)
                }.isSuccess
                if (!ready) {
                    finish(null)
                    return@post
                }

                fun scheduleSettle(page: WebView) {
                    settleTask?.let(handler::removeCallbacks)
                    val task = Runnable {
                        capture(page.url)
                        finish(latestUrl)
                    }
                    settleTask = task
                    handler.postDelayed(task, SETTLE_DELAY_MS)
                }

                view.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        if (request?.isForMainFrame == true) capture(request.url.toString())
                        return false
                    }

                    @Suppress("DEPRECATION")
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                        capture(url)
                        return false
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        capture(url)
                        settleTask?.let(handler::removeCallbacks)
                        settleTask = null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val page = view ?: return
                        val finishedUrl = page.url ?: url
                        capture(finishedUrl)
                        if (TopCinemaUrlTools.originOf(finishedUrl) != null) successfulPageUrl = finishedUrl
                        scheduleSettle(page)
                    }

                    @Suppress("DEPRECATION")
                    override fun onReceivedError(
                        view: WebView?,
                        errorCode: Int,
                        description: String?,
                        failingUrl: String?
                    ) {
                        super.onReceivedError(view, errorCode, description, failingUrl)
                        val page = view ?: return
                        if (failingUrl != null && page.url?.substringBefore('#') == failingUrl.substringBefore('#')) {
                            capture(failingUrl)
                            scheduleSettle(page)
                        }
                    }
                }

                handler.postDelayed({ finish(latestUrl) }, DISCOVERY_TIMEOUT_MS)
                runCatching {
                    rootView.addView(view)
                    view.loadUrl("$DEFAULT_MAIN_URL/")
                }.onFailure {
                    finish(null)
                }
            }
        }
}
