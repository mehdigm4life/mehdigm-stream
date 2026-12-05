package com.animeblkom

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeBlkomRequestGateTest {
    @Test
    fun spacesRequestsToTheSameHostAcrossSeparateLoadLinksCalls() = runBlocking {
        var now = 1_000L
        val waits = mutableListOf<Pair<Long, String>>()
        val gate = AnimeBlkomRequestGate(
            minHostIntervalMillis = 500L,
            monotonicClockMillis = { now },
            waitMillis = { duration -> now += duration },
        )

        gate.withHost("CDN.Example") {}
        gate.withHost("cdn.example.", onWait = { duration, reason -> waits += duration to reason }) {}

        assertEquals(listOf(500L to "host_spacing"), waits)
        assertEquals(1_500L, now)
    }

    @Test
    fun capsConcurrentRequestsAcrossDifferentHosts() = runBlocking {
        val gate = AnimeBlkomRequestGate(
            maxConcurrentRequests = 1,
            minHostIntervalMillis = 0L,
            monotonicClockMillis = { 1_000L },
            waitMillis = {},
        )
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var secondEntered = false

        val first = launch {
            gate.withHost("first.example") {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val second = launch {
            gate.withHost("second.example") { secondEntered = true }
        }
        yield()

        assertFalse(secondEntered)
        releaseFirst.complete(Unit)
        first.join()
        second.join()
        assertTrue(secondEntered)
    }

    @Test
    fun cancelledQueuedRequestNeverStartsLater() = runBlocking {
        val gate = AnimeBlkomRequestGate(minHostIntervalMillis = 0L, monotonicClockMillis = { 1_000L })
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var queuedRequestStarted = false

        val first = launch {
            gate.withHost("same.example") {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val queued = launch {
            gate.withHost("same.example") { queuedRequestStarted = true }
        }
        yield()
        queued.cancelAndJoin()
        releaseFirst.complete(Unit)
        first.join()

        assertFalse(queuedRequestStarted)
    }

    @Test
    fun appliesRetryAfterCooldownToOnlyTheRejectedHost() = runBlocking {
        var now = 1_000L
        val waits = mutableListOf<Pair<String, Long>>()
        val gate = AnimeBlkomRequestGate(
            monotonicClockMillis = { now },
            waitMillis = { duration -> now += duration },
        )

        val cooldown = gate.recordResponse("media.example", statusCode = 429, retryAfter = "7")
        assertNotNull(cooldown)
        assertEquals("rate_limit_429", cooldown?.reason)
        assertEquals(7_000L, cooldown?.cooldownMillis ?: -1L)

        gate.withHost("other.example", onWait = { duration, _ -> waits += "other.example" to duration }) {}
        gate.withHost("media.example", onWait = { duration, reason ->
            assertEquals("cooldown", reason)
            waits += "media.example" to duration
        }) {}

        assertEquals(listOf("media.example" to 7_000L), waits)
        assertEquals(8_000L, now)
    }

    @Test
    fun parsesHttpDateRetryAfterHeaders() {
        val gate = AnimeBlkomRequestGate(
            monotonicClockMillis = { 1_000L },
            wallClockMillis = { 1_000L },
        )

        val cooldown = gate.recordResponse(
            "media.example",
            statusCode = 429,
            retryAfter = "Thu, 01 Jan 1970 00:00:12 GMT",
        )

        assertEquals(11_000L, cooldown?.cooldownMillis ?: -1L)
    }

    @Test
    fun backsOffRepeatedServerErrorsAndResetsAfterSuccess() {
        val gate = AnimeBlkomRequestGate(monotonicClockMillis = { 10_000L })

        assertEquals(1_000L, gate.recordResponse("media.example", 503)?.cooldownMillis ?: -1L)
        assertEquals(2_000L, gate.recordResponse("media.example", 503)?.cooldownMillis ?: -1L)
        assertNull(gate.recordResponse("media.example", 200))
        assertEquals(1_000L, gate.recordResponse("media.example", 502)?.cooldownMillis ?: -1L)
    }

    @Test
    fun capsUntrustedRetryAfterAndUsesSafeFallbackWhenMalformed() {
        val gate = AnimeBlkomRequestGate(monotonicClockMillis = { 5_000L })

        val capped = gate.recordResponse("media.example", 429, "999999")
        assertEquals(AnimeBlkomRequestGate.MAX_COOLDOWN_MILLIS, capped?.cooldownMillis ?: -1L)

        val fallback = gate.recordResponse("other.example", 429, "not-a-delay")
        assertEquals(AnimeBlkomRequestGate.DEFAULT_RATE_LIMIT_COOLDOWN_MILLIS, fallback?.cooldownMillis ?: -1L)
    }

    @Test
    fun doesNotCooldownForOrdinaryClientErrorsOrTreatThemAsServerOutages() {
        val gate = AnimeBlkomRequestGate(monotonicClockMillis = { 3_000L })

        assertNull(gate.recordResponse("media.example", 403))
        assertNull(gate.recordResponse("media.example", 404))
        val serverError = gate.recordResponse("media.example", 503)

        assertTrue(serverError?.cooldownMillis == AnimeBlkomRequestGate.BASE_SERVER_ERROR_COOLDOWN_MILLIS)
        assertFalse(serverError?.reason == "rate_limit_429")
    }
}
