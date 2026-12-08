package com.topcinema

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TopCinemaRedirectDiscoveryPolicyTest {
    @Test
    fun schedulesTheFirstRedirectDiscoveryWithoutPriorState() {
        assertTrue(
            TopCinemaRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = 10_000L,
                lastAttemptElapsedMs = 0L,
                lastSuccessfulElapsedMs = 0L,
                inFlight = false
            )
        )
    }

    @Test
    fun suppressesConcurrentAndRecentlySuccessfulChecks() {
        val now = 2_000_000L
        assertFalse(
            TopCinemaRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = now,
                lastAttemptElapsedMs = now,
                lastSuccessfulElapsedMs = now,
                inFlight = true
            )
        )
        assertFalse(
            TopCinemaRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = now + 1,
                lastAttemptElapsedMs = now,
                lastSuccessfulElapsedMs = now,
                inFlight = false
            )
        )
    }

    @Test
    fun retriesFailedDiscoveryAfterShortBackoffInsteadOfEveryPageRequest() {
        val failedAt = 50_000L
        assertFalse(
            TopCinemaRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = failedAt + TopCinemaRedirectDiscoveryPolicy.FAILED_RETRY_INTERVAL_MS - 1,
                lastAttemptElapsedMs = failedAt,
                lastSuccessfulElapsedMs = 0L,
                inFlight = false
            )
        )
        assertTrue(
            TopCinemaRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = failedAt + TopCinemaRedirectDiscoveryPolicy.FAILED_RETRY_INTERVAL_MS,
                lastAttemptElapsedMs = failedAt,
                lastSuccessfulElapsedMs = 0L,
                inFlight = false
            )
        )
    }

    @Test
    fun refreshesAWorkingDomainAfterItsCacheTtlExpires() {
        val lastSuccess = 100_000L
        assertFalse(
            TopCinemaRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = lastSuccess + TopCinemaRedirectDiscoveryPolicy.SUCCESS_REFRESH_INTERVAL_MS - 1,
                lastAttemptElapsedMs = lastSuccess,
                lastSuccessfulElapsedMs = lastSuccess,
                inFlight = false
            )
        )
        assertTrue(
            TopCinemaRedirectDiscoveryPolicy.shouldStart(
                nowElapsedMs = lastSuccess + TopCinemaRedirectDiscoveryPolicy.SUCCESS_REFRESH_INTERVAL_MS,
                lastAttemptElapsedMs = lastSuccess,
                lastSuccessfulElapsedMs = lastSuccess,
                inFlight = false
            )
        )
    }
}
