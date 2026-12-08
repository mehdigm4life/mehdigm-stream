package com.animezid

import java.net.URI
import java.util.Locale

/** Provider-specific extractors and safe classifiers used by Animezid's protected playback flow. */
internal object AnimezidPlaybackSupport {
    enum class ProviderExtractor {
        MegaMax,
        StreamRuby,
        Uqload,
        Abyss,
        VidTube,
    }

    enum class MediaKind {
        HLS,
        DASH,
        VIDEO,
    }

    /**
     * These providers move playback onto rotating host aliases. Route by the source label from
     * Animezid's own session rather than relying solely on the final redirect host being static.
     */
    fun providerExtractor(provider: String, sourceType: String): ProviderExtractor? {
        if (!sourceType.contains("embed", ignoreCase = true)) return null
        val normalized = provider.lowercase(Locale.ROOT)
        return when {
            "megamax" in normalized -> ProviderExtractor.MegaMax
            "streamruby" in normalized || "stream ruby" in normalized -> ProviderExtractor.StreamRuby
            "uqload" in normalized -> ProviderExtractor.Uqload
            "abyss" in normalized -> ProviderExtractor.Abyss
            "vidtube" in normalized -> ProviderExtractor.VidTube
            else -> null
        }
    }

    /**
     * Challenge classification intentionally requires an explicit Cloudflare marker. A normal
     * page may load Cloudflare CDN scripts, so their presence alone must not open a WebView.
     */
    fun isCloudflareChallenge(
        statusCode: Int,
        body: String,
        cfMitigated: String? = null,
        server: String? = null,
    ): Boolean {
        if (cfMitigated.equals("challenge", ignoreCase = true)) return true

        val html = body.take(MAX_CHALLENGE_SCAN_CHARS).lowercase(Locale.ROOT)
        if (STRONG_CHALLENGE_MARKERS.any(html::contains)) return true

        val hasHtmlMarkup = "<html" in html || "<iframe" in html || "<body" in html
        val hasTurnstileIntegration = hasHtmlMarkup && "challenges.cloudflare.com/turnstile" in html
        val hasTurnstileWidget = "cf-turnstile" in html &&
            ("challenges.cloudflare.com/turnstile" in html || "data-sitekey" in html)
        if (hasTurnstileIntegration || hasTurnstileWidget) return true

        return statusCode in CLOUDFLARE_BLOCK_STATUSES &&
            server.orEmpty().contains("cloudflare", ignoreCase = true) &&
            "cloudflare" in html
    }

    /** Keep response diagnostics to fixed labels; never log arbitrary server header values. */
    fun responseServerLabel(server: String?): String = when {
        server.isNullOrBlank() -> "absent"
        server.contains("cloudflare", ignoreCase = true) -> "cloudflare"
        else -> "other"
    }

    fun responseMitigationLabel(value: String?): String = when {
        value.isNullOrBlank() -> "absent"
        value.equals("challenge", ignoreCase = true) -> "challenge"
        else -> "other"
    }

    fun responseContentTypeLabel(value: String?): String {
        val mime = value.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        return mime.takeIf { MIME_TYPE_PATTERN.matches(it) && it.length <= 80 } ?: "unknown"
    }

    /** Map response text to a small allow-list; response bodies themselves are never logged. */
    fun safePlaybackErrorLabel(body: String): String {
        if (body.isBlank()) return "empty"
        val text = body.take(MAX_ERROR_SCAN_CHARS).lowercase(Locale.ROOT)
        return when {
            STRONG_CHALLENGE_MARKERS.any(text::contains) -> "challenge"
            "invalid_playback_proof" in text || "invalid proof" in text || "proof rejected" in text -> "proof_rejected"
            "invalid_csrf" in text || "csrf token mismatch" in text || "csrf token invalid" in text -> "csrf_rejected"
            "rate_limited" in text || "rate limit" in text -> "rate_limited"
            "unauthorized" in text -> "unauthorized"
            "forbidden" in text -> "forbidden"
            else -> "unclassified"
        }
    }

    /** Strong page-level markers used by the WebView UI after a user finishes a challenge. */
    fun isUnfinishedChallengePage(body: String): Boolean {
        val html = body.take(MAX_CHALLENGE_SCAN_CHARS).lowercase(Locale.ROOT)
        return STRONG_CHALLENGE_MARKERS.any(html::contains)
    }

    fun mediaKind(url: String, mimeType: String? = null): MediaKind? {
        val parsed = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        val path = parsed.path.orEmpty().lowercase(Locale.ROOT)
        val mime = mimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        if ("text/vtt" in mime || "subtitle" in mime) return null
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".m3u8.txt") ||
                path.endsWith(".txt") || "mpegurl" in mime || mime == "hls" || mime == "m3u8" -> MediaKind.HLS
            path.endsWith(".mpd") || "dash+xml" in mime || mime == "dash" -> MediaKind.DASH
            path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".mkv") ||
                path.endsWith(".webm") || path.endsWith(".mov") || mime in VIDEO_MIME_TYPES -> MediaKind.VIDEO
            else -> null
        }
    }

    /** Restrict the initial diagnostic browser target to the supported Animezid site domains. */
    fun isAnimezidHttpUrl(url: String): Boolean {
        val parsed = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        return host == "animezid.org" || host.endsWith(".animezid.org") ||
            listOf("animezid.cam", "animezid.com", "animezid.net").any { domain ->
                host == domain || host.endsWith(".$domain")
            }
    }

    /** Find the nearest prior Animezid page so the diagnostic browser can return from a popup. */
    fun previousAnimezidHistoryIndex(historyUrls: List<String>, currentIndex: Int): Int? {
        if (currentIndex <= 0 || currentIndex >= historyUrls.size) return null
        return (currentIndex - 1 downTo 0).firstOrNull { index ->
            isAnimezidHttpUrl(historyUrls[index])
        }
    }

    /** Return only an origin host for diagnostics; callers must never log a full URL. */
    fun safeHost(url: String): String {
        val host = try {
            URI(url).host
        } catch (_: Exception) {
            null
        } ?: return "unknown"
        return host.lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() || it == '.' || it == '-' }
            .take(120)
            .ifBlank { "unknown" }
    }

    /** A small allow-list for diagnostic labels; arbitrary provider fields are not logged. */
    fun providerLogLabel(provider: String): String {
        val normalized = provider.lowercase(Locale.ROOT)
        return when {
            "megamax" in normalized -> "megamax"
            "streamruby" in normalized || "stream ruby" in normalized -> "streamruby"
            "uqload" in normalized -> "uqload"
            "dood" in normalized -> "doodstream"
            "abyss" in normalized -> "abyss"
            "vidtube" in normalized -> "vidtube"
            else -> "other"
        }
    }

    fun sourceTypeLogLabel(sourceType: String): String = when {
        sourceType.contains("embed", ignoreCase = true) -> "embedded_web"
        sourceType.contains("download", ignoreCase = true) -> "download"
        else -> "other"
    }

    private const val MAX_CHALLENGE_SCAN_CHARS = 256 * 1024
    private const val MAX_ERROR_SCAN_CHARS = 64 * 1024
    private val MIME_TYPE_PATTERN = Regex("[a-z0-9.+_-]+/[a-z0-9.+_-]+")
    private val CLOUDFLARE_BLOCK_STATUSES = setOf(403, 429, 503)
    private val VIDEO_MIME_TYPES = setOf(
        "video/mp4",
        "video/x-m4v",
        "video/webm",
        "video/x-matroska",
        "video/quicktime",
        "video/ogg",
    )
    private val STRONG_CHALLENGE_MARKERS = listOf(
        "cf-browser-verification",
        "checking your browser",
        "just a moment",
        "verify you are human",
        "attention required",
        "error 1020",
    )
}
