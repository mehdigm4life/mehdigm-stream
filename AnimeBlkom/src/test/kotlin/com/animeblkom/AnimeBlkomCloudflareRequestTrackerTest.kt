package com.animeblkom

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeBlkomCloudflareRequestTrackerTest {
    @Test
    fun refusesToInvalidateWhileAnotherRequestUsingTheClearanceIsInFlight() {
        var now = 1_000L
        val tracker = AnimeBlkomCloudflareRequestTracker(clockMillis = { now })
        tracker.requestStarted("clearance-token")

        var invalidated = false
        assertFalse(tracker.runIfSafeToInvalidate("clearance-token") {
            invalidated = true
            true
        })
        assertFalse(invalidated)

        tracker.requestFinished("clearance-token", usableResponse = false)
        assertTrue(tracker.runIfSafeToInvalidate("clearance-token") {
            invalidated = true
            true
        })
        assertTrue(invalidated)
    }

    @Test
    fun keepsClearanceAfterARecentSuccessfulConcurrentRequest() {
        var now = 10_000L
        val tracker = AnimeBlkomCloudflareRequestTracker(clockMillis = { now })
        tracker.requestStarted("clearance-token")
        tracker.requestFinished("clearance-token", usableResponse = true)

        assertFalse(tracker.runIfSafeToInvalidate("clearance-token") { true })

        now += 10_001L
        assertTrue(tracker.runIfSafeToInvalidate("clearance-token") { true })
    }

    @Test
    fun allowsInvalidationAfterRepeatedFailuresWhenNoRequestsAreActive() {
        var now = 1_000L
        val tracker = AnimeBlkomCloudflareRequestTracker(clockMillis = { now })
        repeat(2) {
            tracker.requestStarted("clearance-token")
            tracker.requestFinished("clearance-token", usableResponse = false)
        }

        assertTrue(tracker.runIfSafeToInvalidate("clearance-token") { true })
    }
}
