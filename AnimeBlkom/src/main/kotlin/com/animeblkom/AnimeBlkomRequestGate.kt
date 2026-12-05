package com.animeblkom

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Coordinates AnimeBlkom's own page and extractor requests across overlapping loadLinks calls.
 * One host is resolved at a time, while a small global limit still allows independent hosts to
 * make progress. Cooldowns are applied only after explicit rate-limit or server-error responses;
 * requests are never retried blindly.
 */
internal class AnimeBlkomRequestGate(
    maxConcurrentRequests: Int = DEFAULT_MAX_CONCURRENT_REQUESTS,
    private val minHostIntervalMillis: Long = DEFAULT_MIN_HOST_INTERVAL_MILLIS,
    private val monotonicClockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClockMillis: () -> Long = { System.currentTimeMillis() },
    private val waitMillis: suspend (Long) -> Unit = { delay(it) },
) {
    private class HostState {
        val mutex = Mutex()
        var nextRequestAtMillis: Long = 0L
        var cooldownUntilMillis: Long = 0L
        var consecutiveServerErrors: Int = 0
    }

    private val globalRequests = Semaphore(maxConcurrentRequests.coerceAtLeast(1))
    private val hosts = HashMap<String, HostState>()

    suspend fun <T> withHost(
        host: String,
        onWait: (waitMillis: Long, reason: String) -> Unit = { _, _ -> },
        block: suspend () -> T,
    ): T {
        val state = stateFor(host)
        return state.mutex.withLock {
            val now = monotonicClockMillis()
            val (waitFor, reason) = synchronized(state) {
                val cooldownWait = (state.cooldownUntilMillis - now).coerceAtLeast(0L)
                val spacingWait = (state.nextRequestAtMillis - now).coerceAtLeast(0L)
                val waitFor = maxOf(cooldownWait, spacingWait)
                val reason = when {
                    waitFor == 0L -> "none"
                    cooldownWait >= spacingWait && cooldownWait > 0L -> "cooldown"
                    else -> "host_spacing"
                }
                waitFor to reason
            }
            if (waitFor > 0L) {
                onWait(waitFor, reason)
                waitMillis(waitFor)
            }

            globalRequests.withPermit {
                synchronized(state) {
                    state.nextRequestAtMillis = monotonicClockMillis() + minHostIntervalMillis.coerceAtLeast(0L)
                }
                block()
            }
        }
    }

    /** Records an observed HTTP status and, when appropriate, delays later requests to this host. */
    fun recordResponse(host: String, statusCode: Int, retryAfter: String? = null): AnimeBlkomRequestCooldown? {
        val state = stateFor(host)
        val now = monotonicClockMillis()
        val retryAfterMillis = parseRetryAfterMillis(retryAfter)
        synchronized(state) {
            val proposedCooldown = when {
                statusCode == HTTP_TOO_MANY_REQUESTS -> {
                    state.consecutiveServerErrors = 0
                    retryAfterMillis ?: DEFAULT_RATE_LIMIT_COOLDOWN_MILLIS
                }
                statusCode in 500..599 -> {
                    state.consecutiveServerErrors = (state.consecutiveServerErrors + 1).coerceAtMost(16)
                    retryAfterMillis ?: serverErrorCooldown(state.consecutiveServerErrors)
                }
                else -> {
                    if (statusCode in 200..499) state.consecutiveServerErrors = 0
                    if (statusCode in 200..299) state.cooldownUntilMillis = 0L
                    return null
                }
            }.coerceIn(0L, MAX_COOLDOWN_MILLIS)

            val cooldownUntil = now + proposedCooldown
            state.cooldownUntilMillis = maxOf(state.cooldownUntilMillis, cooldownUntil)
            val effectiveCooldown = (state.cooldownUntilMillis - now).coerceAtLeast(0L)
            if (effectiveCooldown == 0L) return null
            return AnimeBlkomRequestCooldown(
                reason = if (statusCode == HTTP_TOO_MANY_REQUESTS) "rate_limit_429" else "server_error_5xx",
                cooldownMillis = effectiveCooldown,
                retryAfterMillis = retryAfterMillis,
            )
        }
    }

    private fun parseRetryAfterMillis(value: String?): Long? {
        val raw = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
        raw.toLongOrNull()?.let { seconds ->
            if (seconds < 0L) return null
            return (seconds.coerceAtMost(MAX_COOLDOWN_MILLIS / 1_000L) * 1_000L)
        }

        // Retry-After is commonly a number of seconds, but HTTP-date is also valid.
        val retryAt = runCatching {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("GMT")
            }.parse(raw)?.time
        }.getOrNull() ?: return null
        return (retryAt - wallClockMillis()).coerceAtLeast(0L).coerceAtMost(MAX_COOLDOWN_MILLIS)
    }

    private fun serverErrorCooldown(failureCount: Int): Long {
        val exponent = (failureCount - 1).coerceIn(0, 5)
        return (BASE_SERVER_ERROR_COOLDOWN_MILLIS * (1L shl exponent))
            .coerceAtMost(MAX_SERVER_ERROR_COOLDOWN_MILLIS)
    }

    private fun stateFor(host: String): HostState = synchronized(hosts) {
        hosts.getOrPut(normalizeHost(host)) { HostState() }
    }

    private fun normalizeHost(host: String): String =
        host.trim().trimEnd('.').lowercase(Locale.ROOT).ifBlank { "unknown" }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_REQUESTS = 2
        const val DEFAULT_MIN_HOST_INTERVAL_MILLIS = 500L
        const val DEFAULT_RATE_LIMIT_COOLDOWN_MILLIS = 15_000L
        const val BASE_SERVER_ERROR_COOLDOWN_MILLIS = 1_000L
        const val MAX_SERVER_ERROR_COOLDOWN_MILLIS = 30_000L
        const val MAX_COOLDOWN_MILLIS = 120_000L
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}

internal data class AnimeBlkomRequestCooldown(
    val reason: String,
    val cooldownMillis: Long,
    val retryAfterMillis: Long?,
)
