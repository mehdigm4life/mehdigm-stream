package com.animeblkom

/**
 * Prevents one failed HTTP response from invalidating a clearance that other concurrent requests
 * are still using successfully. The lock also keeps the decision atomic with the session removal.
 */
internal class AnimeBlkomCloudflareRequestTracker(
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val successFreshnessMillis: Long = 10_000L,
) {
    private data class State(
        var inFlight: Int = 0,
        var lastSuccessfulAt: Long? = null,
    )

    private val states = HashMap<String, State>()

    @Synchronized
    fun requestStarted(clearance: String?) {
        val key = clearance?.takeIf(String::isNotBlank) ?: return
        prune(clockMillis())
        states.getOrPut(key) { State() }.inFlight++
    }

    @Synchronized
    fun requestFinished(clearance: String?, usableResponse: Boolean) {
        val key = clearance?.takeIf(String::isNotBlank) ?: return
        val state = states[key] ?: return
        if (usableResponse) state.lastSuccessfulAt = clockMillis()
        if (state.inFlight > 0) state.inFlight--
    }

    /** Runs [invalidate] while request completions are excluded, only when no active or recent
     * successful request demonstrates that this clearance is still usable. */
    @Synchronized
    fun runIfSafeToInvalidate(clearance: String?, invalidate: () -> Boolean): Boolean {
        val key = clearance?.takeIf(String::isNotBlank) ?: return false
        val now = clockMillis()
        prune(now)
        val state = states[key]
        if (state != null) {
            if (state.inFlight > 0) return false
            val lastSuccess = state.lastSuccessfulAt
            if (lastSuccess != null && now >= lastSuccess && now - lastSuccess <= successFreshnessMillis) {
                return false
            }
        }
        return invalidate()
    }

    private fun prune(now: Long) {
        val retention = (successFreshnessMillis * 6).coerceAtLeast(60_000L)
        val iterator = states.entries.iterator()
        while (iterator.hasNext()) {
            val state = iterator.next().value
            val lastSuccess = state.lastSuccessfulAt
            val expired = lastSuccess == null || now < lastSuccess || now - lastSuccess > retention
            if (state.inFlight == 0 && expired) iterator.remove()
        }
    }
}
