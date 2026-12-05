package com.animeblkom

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeBlkomDownloadFallbackCacheTest {
    @Test
    fun reusesSuccessfulEmptyLookupOnlyUntilTheShortTtlExpires() {
        var now = 10_000L
        val cache = AnimeBlkomDownloadFallbackCache(
            ttlMillis = 60_000L,
            monotonicClockMillis = { now },
        )
        val key = AnimeBlkomDownloadFallbackKey("https://blkom.com/anime/demo/download", 7)

        assertFalse(cache.hasSuccessfulEmptyResult(key))
        cache.recordSuccessfulEmptyResult(key)
        now += 59_999L
        assertTrue(cache.hasSuccessfulEmptyResult(key))
        now += 1L
        assertFalse(cache.hasSuccessfulEmptyResult(key))
    }

    @Test
    fun keepsDifferentEpisodesAndTitlesIndependent() {
        var now = 1_000L
        val cache = AnimeBlkomDownloadFallbackCache(
            ttlMillis = 60_000L,
            monotonicClockMillis = { now },
        )
        val firstEpisode = AnimeBlkomDownloadFallbackKey("https://blkom.com/anime/one/download", 1)
        val secondEpisode = firstEpisode.copy(episodeNumber = 2)
        val otherTitle = firstEpisode.copy(pageUrl = "https://blkom.com/anime/two/download")

        cache.recordSuccessfulEmptyResult(firstEpisode)
        assertTrue(cache.hasSuccessfulEmptyResult(firstEpisode))
        assertFalse(cache.hasSuccessfulEmptyResult(secondEpisode))
        assertFalse(cache.hasSuccessfulEmptyResult(otherTitle))

        now += 60_000L
        assertFalse(cache.hasSuccessfulEmptyResult(firstEpisode))
    }

    @Test
    fun boundsTheNumberOfRememberedEmptyLookups() {
        val cache = AnimeBlkomDownloadFallbackCache(
            ttlMillis = 60_000L,
            maxEntries = 2,
            monotonicClockMillis = { 1_000L },
        )
        val first = AnimeBlkomDownloadFallbackKey("https://blkom.com/anime/one/download", 1)
        val second = AnimeBlkomDownloadFallbackKey("https://blkom.com/anime/two/download", 1)
        val third = AnimeBlkomDownloadFallbackKey("https://blkom.com/anime/three/download", 1)

        cache.recordSuccessfulEmptyResult(first)
        cache.recordSuccessfulEmptyResult(second)
        cache.recordSuccessfulEmptyResult(third)

        assertFalse(cache.hasSuccessfulEmptyResult(first))
        assertTrue(cache.hasSuccessfulEmptyResult(second))
        assertTrue(cache.hasSuccessfulEmptyResult(third))
    }
}
