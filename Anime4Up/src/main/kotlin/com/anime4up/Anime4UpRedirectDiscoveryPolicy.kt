package com.anime4up

/** Prevents the hidden redirect WebView from delaying or repeating normal Anime4Up page requests. */
internal object Anime4UpRedirectDiscoveryPolicy {
    const val SUCCESS_REFRESH_INTERVAL_MS = 30 * 60 * 1000L
    const val FAILED_RETRY_INTERVAL_MS = 60 * 1000L

    fun shouldStart(
        nowElapsedMs: Long,
        lastAttemptElapsedMs: Long,
        lastSuccessfulElapsedMs: Long,
        inFlight: Boolean
    ): Boolean {
        if (inFlight) return false
        if (lastSuccessfulElapsedMs > 0 && nowElapsedMs - lastSuccessfulElapsedMs < SUCCESS_REFRESH_INTERVAL_MS) {
            return false
        }
        if (lastAttemptElapsedMs > 0 && nowElapsedMs - lastAttemptElapsedMs < FAILED_RETRY_INTERVAL_MS) {
            return false
        }
        return true
    }
}
