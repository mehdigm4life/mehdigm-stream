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

    /** Parse only numeric Retry-After values; HTTP-date values remain unparsed and are never logged. */
    fun retryAfterSeconds(value: String?): Long? =
        value?.trim()?.toLongOrNull()?.takeIf { it in 0L..MAX_RETRY_AFTER_SECONDS }

    /** Treat an HTTP 429 or an API rate_limited response as a stop signal, never a retry cue. */
    fun isRateLimited(statusCode: Int, errorLabel: String?): Boolean =
        statusCode == 429 || errorLabel?.equals("rate_limited", ignoreCase = true) == true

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

    /** Strong page-level markers used by WebView challenge detection. */
    fun isUnfinishedChallengePage(body: String): Boolean {
        val html = body.take(MAX_CHALLENGE_SCAN_CHARS).lowercase(Locale.ROOT)
        return STRONG_CHALLENGE_MARKERS.any(html::contains)
    }

    /** Limit hidden player WebView navigations to the original provider, Cloudflare, and Dood mirrors. */
    fun isAllowedChallengeWebViewNavigation(url: String, initialHost: String, provider: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme.orEmpty().lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (scheme !in setOf("http", "https")) return false

        val normalizedInitialHost = initialHost.lowercase(Locale.ROOT).trim().trimEnd('.')
        if (normalizedInitialHost.isNotBlank() &&
            (host == normalizedInitialHost || host.endsWith(".$normalizedInitialHost"))
        ) return true
        if (host == "cloudflare.com" || host.endsWith(".cloudflare.com")) return true
        val doodPlayer = providerLogLabel(provider) == "doodstream" ||
            isDoodStreamPlayerHost(normalizedInitialHost)
        return doodPlayer && isDoodStreamPlayerHost(host)
    }

    /** Recognize DoodStream by its source label or the actual known player URL, including Playmogo. */
    fun isDoodStreamPlayer(provider: String, url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme.orEmpty().lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (scheme !in setOf("http", "https")) return false
        return providerLogLabel(provider) == "doodstream" || isDoodStreamPlayerHost(host)
    }

    private fun isDoodStreamPlayerHost(host: String): Boolean =
        host.isNotBlank() && DOODSTREAM_PLAYER_DOMAINS.any { domain -> host == domain || host.endsWith(".$domain") }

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

    /** Accept only the StreamRuby playlist host observed from the working in-app WebView. */
    fun isStreamRubyHlsUrl(url: String): Boolean {
        if (mediaKind(url) != MediaKind.HLS) return false
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull() ?: return false
        return STREAMRUBY_MEDIA_DOMAINS.any { domain -> host == domain || host.endsWith(".$domain") }
    }

    fun firstStreamRubyHlsUrl(candidates: Iterable<String>): String? =
        candidates.firstOrNull(::isStreamRubyHlsUrl)

    fun safeBrowserMediaHeaders(requestHeaders: Map<String, String>): Map<String, String> {
        val forwarded = linkedMapOf<String, String>()
        requestHeaders.forEach { (name, value) ->
            val canonicalName = FORWARDED_BROWSER_MEDIA_HEADERS[name.lowercase(Locale.ROOT)] ?: return@forEach
            val safeValue = value.trim().takeIf { candidate ->
                candidate.isNotEmpty() &&
                    candidate.length <= MAX_BROWSER_MEDIA_HEADER_VALUE_CHARS &&
                    candidate.none { it.isISOControl() }
            } ?: return@forEach
            forwarded[canonicalName] = safeValue
        }
        return forwarded
    }

    /** Return a compact, allow-listed resource type for WebView failure diagnostics. */
    fun webViewResourceLabel(url: String, mimeType: String? = null): String {
        when (mediaKind(url, mimeType)) {
            MediaKind.HLS -> return "hls"
            MediaKind.DASH -> return "dash"
            MediaKind.VIDEO -> return "video"
            null -> Unit
        }
        val mime = mimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        val path = runCatching { URI(url).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        return when {
            mime == "application/json" || mime.endsWith("+json") || path.endsWith(".json") -> "json"
            mime == "text/html" || mime == "application/xhtml+xml" || path.endsWith(".php") -> "html"
            "javascript" in mime || path.endsWith(".js") || path.endsWith(".mjs") -> "javascript"
            mime == "text/css" || path.endsWith(".css") -> "stylesheet"
            else -> "other"
        }
    }

    /** Include failures likely to explain a blank player, but avoid logging ordinary image/ad noise. */
    fun shouldLogWebViewFailure(
        statusCode: Int,
        method: String,
        isMainFrame: Boolean,
        resourceLabel: String,
    ): Boolean {
        if (isMainFrame || method.equals("POST", ignoreCase = true) || statusCode >= 500) return true
        return resourceLabel in WEBVIEW_DIAGNOSTIC_RESOURCE_LABELS
    }

    /** Report only a safe scheme label; never expose a URL's path, query, or fragment. */
    fun safeWebViewSchemeLabel(url: String): String {
        val scheme = runCatching { URI(url).scheme?.lowercase(Locale.ROOT) }.getOrNull()
            ?: return "unknown"
        return scheme.takeIf { it in SAFE_WEBVIEW_SCHEMES } ?: "other"
    }

    /** Report only familiar Animezid routes or the about:blank state, not IDs or arbitrary paths. */
    fun safeWebViewPageLabel(url: String): String {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return "other"
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        if (scheme == "about" && parsed.rawSchemeSpecificPart.equals("blank", ignoreCase = true)) {
            return "blank"
        }
        if (scheme != "http" && scheme != "https") return "other"
        val path = parsed.path.orEmpty().trimEnd('/')
        return when (path.substringAfterLast('/').lowercase(Locale.ROOT)) {
            "watch.php" -> "watch.php"
            "play.php" -> "play.php"
            "" -> "root"
            else -> "other"
        }
    }

    /** Redact URLs and common secret assignments before showing a WebView console/error message. */
    fun safeWebViewDiagnosticMessage(message: String): String {
        if (message.isBlank()) return "empty"
        val sanitized = message
            .take(MAX_WEBVIEW_DIAGNOSTIC_INPUT_CHARS)
            .replace(WEBVIEW_URL_PATTERN, "[url]")
            .replace(WEBVIEW_BEARER_PATTERN, "Bearer [redacted]")
            .replace(WEBVIEW_SECRET_ASSIGNMENT_PATTERN) { match ->
                "${match.groupValues[1]}=[redacted]"
            }
            .replace(WEBVIEW_LONG_TOKEN_PATTERN, "[redacted]")
            .map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
            .replace(WHITESPACE_PATTERN, " ")
            .trim()
            .take(MAX_WEBVIEW_DIAGNOSTIC_MESSAGE_CHARS)
        return sanitized.ifBlank { "empty" }
    }

    /** Accept only the fixed numeric/enum tuple produced by the diagnostic page-state script. */
    fun safeWebViewDocumentSummary(evaluationResult: String?): String? {
        if (evaluationResult.isNullOrBlank() || evaluationResult.length > 256) return null
        val fields = evaluationResult.trim().removeSurrounding("\"").split(',')
        if (fields.size != WEBVIEW_DOCUMENT_FIELD_COUNT) return null
        val ready = fields[0].takeIf { it in WEBVIEW_READY_STATES } ?: return null
        fun number(index: Int, range: IntRange): Int? =
            fields[index].toIntOrNull()?.takeIf { it in range }

        val bodyChildren = number(1, -1..100_000) ?: return null
        val bodyTextChars = number(2, -1..1_000_000) ?: return null
        val iframeCount = number(3, 0..1_000) ?: return null
        val videoCount = number(4, 0..1_000) ?: return null
        val videoReady = number(5, -1..4) ?: return null
        val videoNetwork = number(6, -1..3) ?: return null
        val videoError = number(7, -1..4) ?: return null
        return "ready=$ready body_children=$bodyChildren body_text_chars=$bodyTextChars " +
            "iframes=$iframeCount videos=$videoCount video_ready=$videoReady " +
            "video_network=$videoNetwork video_error=$videoError"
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
        val parsed = try {
            URI(url)
        } catch (_: Exception) {
            null
        } ?: return "unknown"
        val host = parsed.host ?: if (parsed.scheme.equals("blob", ignoreCase = true)) {
            runCatching { URI(parsed.schemeSpecificPart).host }.getOrNull()
        } else {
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
            "dood" in normalized || "playmogo" in normalized -> "doodstream"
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
    private const val MAX_RETRY_AFTER_SECONDS = 24 * 60 * 60L
    private const val MAX_BROWSER_MEDIA_HEADER_VALUE_CHARS = 512
    private const val MAX_WEBVIEW_DIAGNOSTIC_MESSAGE_CHARS = 120
    private const val MAX_WEBVIEW_DIAGNOSTIC_INPUT_CHARS = 4_096
    private const val WEBVIEW_DOCUMENT_FIELD_COUNT = 8
    private val MIME_TYPE_PATTERN = Regex("[a-z0-9.+_-]+/[a-z0-9.+_-]+")
    private val STREAMRUBY_MEDIA_DOMAINS = setOf("streamruby.net", "streamruby.com", "rubyvidhub.com")
    private val DOODSTREAM_PLAYER_DOMAINS = setOf(
        "playmogo.com", "dsvplay.com", "myvidplay.com", "d000d.com", "d0000d.com",
        "vide0.net", "do7go.com", "ds2play.com", "ds2video.com", "doodstream.com",
        "dood.li", "dood.wf", "dood.yt", "dood.pm", "dood.re", "dood.watch", "dood.to", "dood.so",
    )
    private val FORWARDED_BROWSER_MEDIA_HEADERS = mapOf(
        "accept-language" to "Accept-Language",
        "sec-fetch-dest" to "Sec-Fetch-Dest",
        "sec-fetch-mode" to "Sec-Fetch-Mode",
        "sec-fetch-site" to "Sec-Fetch-Site",
        "sec-fetch-user" to "Sec-Fetch-User",
        "sec-ch-ua" to "Sec-CH-UA",
        "sec-ch-ua-mobile" to "Sec-CH-UA-Mobile",
        "sec-ch-ua-platform" to "Sec-CH-UA-Platform",
    )
    private val WEBVIEW_DIAGNOSTIC_RESOURCE_LABELS = setOf("hls", "dash", "video", "json", "html", "javascript")
    private val SAFE_WEBVIEW_SCHEMES = setOf("http", "https", "about", "data", "blob", "file", "javascript", "intent", "content")
    private val WEBVIEW_READY_STATES = setOf("loading", "interactive", "complete", "unknown")
    private val WEBVIEW_URL_PATTERN = Regex("""(?i)\b(?:https?|wss?)://[^\s\"'<>]+""")
    private val WEBVIEW_BEARER_PATTERN = Regex("""(?i)\bBearer\s+[^\s,;]+""")
    private val WEBVIEW_SECRET_ASSIGNMENT_PATTERN = Regex(
        """(?i)\b(authorization|proxy-authorization|cookie|set-cookie|token|csrf|proof|session[_-]?id|secret|password|signature|sig|api[_-]?key)\b\s*[:=]\s*("[^"]*"|'[^']*'|[^,\s;}]+)""",
    )
    private val WEBVIEW_LONG_TOKEN_PATTERN = Regex("""\b[A-Za-z0-9_-]{48,}\b""")
    private val WHITESPACE_PATTERN = Regex("\\s+")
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
