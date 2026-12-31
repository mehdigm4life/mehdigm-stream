package com.topcinema

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Small, deterministic pieces of Streamtape embed handling, separated for unit testing. */
internal object TopCinemaStreamTapeSupport {
    private val FALLBACK_REFERER = "${TopCinemaRedirectResolver.DEFAULT_MAIN_URL}/"
    private const val BOTLINK_MARKER = "botlink').innerHTML"

    /** Match the browser's cross-site referrer policy: send the TopCinema origin, not its page path. */
    fun pageReferer(referer: String?): String {
        val parsed = referer?.toHttpUrlOrNull()
            ?.takeIf { it.scheme == "https" || it.scheme == "http" }
            ?: return FALLBACK_REFERER

        return parsed.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }

    /** Return the one-line JavaScript assignment used by Streamtape's `botlink` player element. */
    fun evaluationScript(scripts: Iterable<String>): String? {
        val line = scripts.asSequence()
            .filter { BOTLINK_MARKER in it }
            .flatMap { it.lineSequence() }
            .firstOrNull { BOTLINK_MARKER in it }
            ?: return null

        val assignment = line.substringAfter(").innerHTML", missingDelimiterValue = "")
        if ('=' !in assignment) return null
        return assignment.replaceFirst("=", "var url =")
    }

    /**
     * The working browser capture requests the media with `Accept-Encoding: identity`; keep
     * byte-range offsets untransformed when CloudStream's native player follows the CDN redirect.
     */
    fun playbackHeaders(embedUrl: String): Map<String, String> = mapOf(
        "Referer" to embedUrl,
        "Accept-Encoding" to "identity"
    )

    /** Streamtape returns a protocol-relative URL; the player endpoint needs `stream=1`. */
    fun playbackUrl(evaluatedUrl: String?): String? {
        val value = evaluatedUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val secureUrl = when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("https://", ignoreCase = true) -> value
            value.startsWith("http://", ignoreCase = true) -> "https://${value.substringAfter("://")}"
            else -> return null
        }
        val separator = if ('?' in secureUrl) "&" else "?"
        return "$secureUrl${separator}stream=1"
    }
}
