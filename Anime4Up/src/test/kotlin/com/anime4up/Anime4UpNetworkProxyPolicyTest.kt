package com.anime4up

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Anime4UpNetworkProxyPolicyTest {
    @Test
    fun discoveryCandidatesAreInterleavedDeduplicatedAndCapped() {
        val sourceA = (1..200).map { "http://a$it.example:8080" }
        val sourceB = (1..200).map { "http://b$it.example:8080" }

        val candidates = Anime4UpProxyPolicy.selectCandidates(
            sourceLists = listOf(sourceA, sourceB),
            limit = 5,
        )

        assertEquals(
            listOf(
                "http://a1.example:8080",
                "http://b1.example:8080",
                "http://a2.example:8080",
                "http://b2.example:8080",
                "http://a3.example:8080",
            ),
            candidates,
        )
    }

    @Test
    fun productionDiscoveryNeverTestsHundredsOfScrapedProxies() {
        val sourceLists = (1..10).map { source ->
            (1..150).map { index -> "http://proxy$source-$index.example:8080" }
        }

        val candidates = Anime4UpProxyPolicy.selectCandidates(sourceLists)

        assertEquals(Anime4UpProxyPolicy.MAX_DISCOVERY_CANDIDATES, candidates.size)
        assertEquals(candidates.size, candidates.distinct().size)
    }

    @Test
    fun candidateSelectionSkipsDeadAndDuplicateEntries() {
        val candidates = Anime4UpProxyPolicy.selectCandidates(
            sourceLists = listOf(
                listOf("proxy-a:80", "proxy-b:80"),
                listOf("proxy-a:80", "proxy-c:80"),
            ),
            excluded = setOf("proxy-b:80"),
        )

        assertEquals(listOf("proxy-a:80", "proxy-c:80"), candidates)
    }

    @Test
    fun discoveryCooldownAllowsFirstTryAndRetriesOnlyAfterExpiry() {
        val cooldownMs = Anime4UpProxyPolicy.DISCOVERY_FAILURE_COOLDOWN_MS

        assertTrue(Anime4UpProxyPolicy.isCooldownElapsed(10_000L, null, cooldownMs))
        assertFalse(Anime4UpProxyPolicy.isCooldownElapsed(59_999L, 0L, cooldownMs))
        assertTrue(Anime4UpProxyPolicy.isCooldownElapsed(60_000L, 0L, cooldownMs))
        assertTrue(Anime4UpProxyPolicy.isCooldownElapsed(5L, 10L, cooldownMs))
    }
}
