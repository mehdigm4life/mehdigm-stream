package com.faselhd

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.Collections
import java.util.IdentityHashMap

/** Tracks the one manual Cloudflare prompt allowed during each CloudStream foreground session. */
internal class CloudflareSessionState {
    private var currentSessionId = 1L
    private var attemptedSessionId: Long? = null
    private var verifiedSessionId: Long? = null

    @Synchronized
    fun currentSession(): Long = currentSessionId

    @Synchronized
    fun isVerified(sessionId: Long): Boolean =
        currentSessionId == sessionId && verifiedSessionId == sessionId

    /** Claims the session's sole prompt before showing UI, so cancellation cannot cause it to reopen. */
    @Synchronized
    fun beginVerification(sessionId: Long): Boolean {
        if (currentSessionId != sessionId || attemptedSessionId == sessionId || verifiedSessionId == sessionId) {
            return false
        }
        attemptedSessionId = sessionId
        return true
    }

    @Synchronized
    fun markVerified(sessionId: Long): Boolean {
        if (currentSessionId != sessionId || attemptedSessionId != sessionId) return false
        verifiedSessionId = sessionId
        return true
    }

    @Synchronized
    fun startNewSession(): Long {
        currentSessionId = if (currentSessionId == Long.MAX_VALUE) 1L else currentSessionId + 1L
        attemptedSessionId = null
        verifiedSessionId = null
        return currentSessionId
    }
}

/** Detects leaving and re-entering CloudStream without clearing unrelated app cookies. */
internal object CloudflareSessionLifecycle : Application.ActivityLifecycleCallbacks {
    private const val BACKGROUND_SESSION_DELAY_MS = 900L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val startedActivities = Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
    private var application: Application? = null
    private var sessionState: CloudflareSessionState? = null
    private var pendingBackgroundReset: Runnable? = null

    fun register(
        app: Application,
        currentActivity: Activity?,
        state: CloudflareSessionState,
    ) {
        synchronized(this) {
            if (application !== app) {
                application?.unregisterActivityLifecycleCallbacks(this)
                pendingBackgroundReset?.let(mainHandler::removeCallbacks)
                pendingBackgroundReset = null
                startedActivities.clear()
                application = app
                sessionState = state
                app.registerActivityLifecycleCallbacks(this)
            } else {
                sessionState = state
            }

            currentActivity?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { activity ->
                pendingBackgroundReset?.let(mainHandler::removeCallbacks)
                pendingBackgroundReset = null
                startedActivities.add(activity)
            }
        }
    }

    override fun onActivityStarted(activity: Activity) {
        synchronized(this) {
            pendingBackgroundReset?.let(mainHandler::removeCallbacks)
            pendingBackgroundReset = null
            startedActivities.add(activity)
        }
    }

    override fun onActivityStopped(activity: Activity) {
        synchronized(this) {
            startedActivities.remove(activity)
            if (activity.isChangingConfigurations || startedActivities.isNotEmpty() || pendingBackgroundReset != null) {
                return
            }

            val reset = object : Runnable {
                override fun run() {
                    synchronized(CloudflareSessionLifecycle) {
                        if (startedActivities.isEmpty() && pendingBackgroundReset === this) {
                            sessionState?.startNewSession()
                            pendingBackgroundReset = null
                        }
                    }
                }
            }
            pendingBackgroundReset = reset
            mainHandler.postDelayed(reset, BACKGROUND_SESSION_DELAY_MS)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        synchronized(this) { startedActivities.remove(activity) }
    }
}
