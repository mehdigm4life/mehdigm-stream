package com.animeblkom

import java.util.LinkedHashMap

/**
 * Short-lived negative cache for successfully fetched download pages with no sources for an episode.
 * It stores only the page/episode key and expiry, never HTML or signed media URLs.
 */
internal class AnimeBlkomDownloadFallbackCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val monotonicClockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val emptyResults = LinkedHashMap<AnimeBlkomDownloadFallbackKey, Long>(16, 0.75f, true)

    @Synchronized
    fun hasSuccessfulEmptyResult(key: AnimeBlkomDownloadFallbackKey): Boolean {
        val now = monotonicClockMillis()
        removeExpired(now)
        val expiresAt = emptyResults[key] ?: return false
        if (expiresAt <= now) {
            emptyResults.remove(key)
            return false
        }
        return true
    }

    @Synchronized
    fun recordSuccessfulEmptyResult(key: AnimeBlkomDownloadFallbackKey) {
        if (ttlMillis <= 0L || maxEntries <= 0) return

        val now = monotonicClockMillis()
        removeExpired(now)
        emptyResults[key] = now + ttlMillis
        while (emptyResults.size > maxEntries) {
            val oldestKey = emptyResults.entries.iterator().let { entries ->
                if (entries.hasNext()) entries.next().key else null
            } ?: break
            emptyResults.remove(oldestKey)
        }
    }

    private fun removeExpired(now: Long) {
        val iterator = emptyResults.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value <= now) iterator.remove()
        }
    }

    companion object {
        const val DEFAULT_TTL_MILLIS = 60_000L
        const val DEFAULT_MAX_ENTRIES = 128
    }
}

internal data class AnimeBlkomDownloadFallbackKey(
    val pageUrl: String,
    val episodeNumber: Int,
)
