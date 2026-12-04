package com.animeblkom

import android.util.Log
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** One redacted, correlated log stream for a single AnimeBlkom loadLinks invocation. */
internal class AnimeBlkomDiagnosticSession {
    val id: String = UUID.randomUUID().toString().replace("-", "").take(8)

    private val issuedLinkCount = AtomicInteger()
    private val duplicateLinkCount = AtomicInteger()
    private val issuedSubtitleCount = AtomicInteger()
    private val duplicateSubtitleCount = AtomicInteger()

    val linksIssued: Int get() = issuedLinkCount.get()
    val linksDuplicated: Int get() = duplicateLinkCount.get()
    val subtitlesIssued: Int get() = issuedSubtitleCount.get()
    val subtitlesDuplicated: Int get() = duplicateSubtitleCount.get()

    fun recordLinkIssued() {
        issuedLinkCount.incrementAndGet()
    }

    fun recordLinkDuplicate() {
        duplicateLinkCount.incrementAndGet()
    }

    fun recordSubtitleIssued() {
        issuedSubtitleCount.incrementAndGet()
    }

    fun recordSubtitleDuplicate() {
        duplicateSubtitleCount.incrementAndGet()
    }

    fun info(event: String, vararg fields: Pair<String, Any?>) = log(Log.INFO, event, fields)

    fun warn(event: String, vararg fields: Pair<String, Any?>) = log(Log.WARN, event, fields)

    private fun log(level: Int, event: String, fields: Array<out Pair<String, Any?>>) {
        val safeEvent = safeToken(event)
        val safeFields = fields.joinToString(separator = " ") { (key, value) ->
            "${safeKey(key)}=${safeValue(value)}"
        }
        val message = buildString {
            append("session=")
            append(id)
            append(" event=")
            append(safeEvent)
            if (safeFields.isNotEmpty()) {
                append(' ')
                append(safeFields)
            }
        }
        // Diagnostics must never change extractor behavior if Android's logging backend fails.
        runCatching { Log.println(level, TAG, message) }
    }

    companion object {
        const val TAG = "AnimeBlkomDiag"

        private val hostPattern = Regex("[a-z0-9.-]{1,253}")
        private val safeTokenPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")
        private val safeKeyPattern = Regex("[a-z][a-z0-9_]{0,39}")
        private val siteDetailRoutes = setOf("anime", "movie", "ova", "ona", "special")

        /** Exposes only a checked host and a coarse route category, never URL path or query data. */
        internal fun describeSource(
            rawUrl: String,
            mediaTypeHint: AnimeBlkomMediaType? = null,
        ): AnimeBlkomDiagnosticSource {
            val uri = runCatching { URI(rawUrl) }.getOrNull()
                ?: return AnimeBlkomDiagnosticSource("unknown", "unclassified")
            val host = uri.host.orEmpty().lowercase(Locale.ROOT)
                .takeIf { hostPattern.matches(it) }
                ?: "unknown"
            val pathSegments = uri.rawPath.orEmpty().split('/').filter(String::isNotBlank)
            val firstPathSegment = pathSegments.firstOrNull()?.lowercase(Locale.ROOT)
            val kind = when {
                host == "blkom.com" || host.endsWith(".blkom.com") -> when {
                    firstPathSegment == "watch" -> "site_watch"
                    pathSegments.lastOrNull()?.equals("download", ignoreCase = true) == true -> "site_download"
                    firstPathSegment?.let(siteDetailRoutes::contains) == true -> "site_detail"
                    else -> "site_page"
                }
                host == "bkvideo.site" && firstPathSegment == "embedvideo" -> "bkvideo_embed"
                mediaTypeHint != null || AnimeBlkomParser.mediaType(rawUrl) != null -> "direct_media"
                host == "unknown" -> "unclassified"
                else -> "provider_page"
            }
            return AnimeBlkomDiagnosticSource(host, kind)
        }

        private fun safeKey(raw: String): String = raw.takeIf(safeKeyPattern::matches) ?: "field"

        private fun safeToken(raw: String): String = raw.takeIf(safeTokenPattern::matches) ?: "redacted"

        private fun safeValue(value: Any?): String = when (value) {
            null -> "none"
            is Boolean -> value.toString()
            is Byte, is Short, is Int, is Long -> value.toString()
            is Enum<*> -> safeToken(value.name)
            is String -> safeToken(value)
            else -> "redacted"
        }
    }
}

internal data class AnimeBlkomDiagnosticSource(
    val host: String,
    val kind: String,
)
