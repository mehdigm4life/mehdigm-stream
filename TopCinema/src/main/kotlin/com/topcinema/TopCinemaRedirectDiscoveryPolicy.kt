package com.topcinema

/** Throttles background redirect checks so page requests never wait for a WebView navigation. */
internal object TopCinemaRedirectDiscoveryPolicy {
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
