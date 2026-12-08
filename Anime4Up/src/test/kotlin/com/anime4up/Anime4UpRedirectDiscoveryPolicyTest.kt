package com.anime4up

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Anime4UpRedirectDiscoveryPolicyTest {
    @Test
    fun startsTheInitialDiscoveryWhenNoCachedAttemptExists() {
        assertTrue(
            Anime4UpRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = 10_000L,
                lastAttemptElapsedMs = 0L,
                lastSuccessfulElapsedMs = 0L,
                inFlight = false
            )
        )
    }

    @Test
    fun avoidsConcurrentOrRecentlySuccessfulWebViewLoads() {
        val now = 2_000_000L
        assertFalse(
            Anime4UpRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = now,
                lastAttemptElapsedMs = now,
                lastSuccessfulElapsedMs = now,
                inFlight = true
            )
        )
        assertFalse(
            Anime4UpRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = now + 1,
                lastAttemptElapsedMs = now,
                lastSuccessfulElapsedMs = now,
                inFlight = false
            )
        )
    }

    @Test
    fun retriesAFailedDiscoveryOnlyAfterTheShortBackoff() {
        val failedAt = 50_000L
        assertFalse(
            Anime4UpRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = failedAt + Anime4UpRedirectDiscoveryPolicy.FAILED_RETRY_INTERVAL_MS - 1,
                lastAttemptElapsedMs = failedAt,
                lastSuccessfulElapsedMs = 0L,
                inFlight = false
            )
        )
        assertTrue(
            Anime4UpRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = failedAt + Anime4UpRedirectDiscoveryPolicy.FAILED_RETRY_INTERVAL_MS,
                lastAttemptElapsedMs = failedAt,
                lastSuccessfulElapsedMs = 0L,
                inFlight = false
            )
        )
    }

    @Test
    fun refreshesTheActiveOriginAfterTheSuccessCacheExpires() {
        val lastSuccess = 100_000L
        assertFalse(
            Anime4UpRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = lastSuccess + Anime4UpRedirectDiscoveryPolicy.SUCCESS_REFRESH_INTERVAL_MS - 1,
                lastAttemptElapsedMs = lastSuccess,
                lastSuccessfulElapsedMs = lastSuccess,
                inFlight = false
            )
        )
        assertTrue(
            Anime4UpRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = lastSuccess + Anime4UpRedirectDiscoveryPolicy.SUCCESS_REFRESH_INTERVAL_MS,
                lastAttemptElapsedMs = lastSuccess,
                lastSuccessfulElapsedMs = lastSuccess,
                inFlight = false
            )
        )
    }
}
