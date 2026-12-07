package com.anime4up

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Resolves the site's current and legacy canonical hosts without trusting arbitrary referers. */
internal object Anime4UpSiteUrls {
    private val siteHosts = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(
            setOf(
                "4k.qqv2tio.shop",
                "4j.qmeh2db.shop",
                "anime4up.com",
                "animee4up.com",
                // Older plugin releases stored episode URLs on these Anime4Up mirrors.
                "w1.anime4up.rest",
                "ww.anime4up.rest",
                "www.anime4up.rest",
                "anime4up.rest",
            )
        )
    }
    private val discoveredMainHosts = ConcurrentHashMap.newKeySet<String>()
    private val mainHosts = ConcurrentHashMap.newKeySet<String>().apply { add("4k.qqv2tio.shop") }

    /** A strict HTTPS origin parser for the active-site link supplied by the redirect portal. */
    fun mainOriginOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase(Locale.ROOT) != "https" || uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null

        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host.length > 253 || !host.contains('.')) return null
        val labels = host.split('.')
        val labelPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        if (labels.any { it.isEmpty() || !labelPattern.matches(it) }) return null
        if (labels.all { label -> label.all { it in '0'..'9' } }) return null
        return "https://$host"
    }

    /** Adds an origin only after the redirect portal has supplied it and its page was verified. */
    fun rememberDiscoveredMainOrigin(url: String?): String? {
        val origin = mainOriginOf(url) ?: return null
        val host = runCatching { URI(origin).host?.lowercase(Locale.ROOT) }.getOrNull() ?: return null
        siteHosts.add(host)
        discoveredMainHosts.add(host)
        mainHosts.add(host)
        return origin
    }

    /** Rewrites URLs from current or previously discovered main hosts to the active origin. */
    fun rewriteToMainOrigin(url: String?, targetOrigin: String?): String? =
        rewriteApprovedSiteUrl(url, targetOrigin, mainHostOnly = true)

    /** Fallback for an old episode URL, used only after its original Anime4Up host has failed. */
    fun rewriteKnownSiteUrl(url: String?, targetOrigin: String?): String? =
        rewriteApprovedSiteUrl(url, targetOrigin, mainHostOnly = false)

    private fun rewriteApprovedSiteUrl(url: String?, targetOrigin: String?, mainHostOnly: Boolean): String? {
        if (url.isNullOrBlank()) return null
        val sourceOrigin = originOf(url) ?: return null
        val normalizedTarget = mainOriginOf(targetOrigin) ?: return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val sourceHost = runCatching { URI(sourceOrigin).host?.lowercase(Locale.ROOT) }.getOrNull() ?: return null
        if (mainHostOnly && sourceHost !in mainHosts) return null
        if (uri.host?.equals(sourceHost, ignoreCase = true) != true) return null

        val schemeSeparator = url.indexOf("://")
        if (schemeSeparator < 0) return null
        val authorityStart = schemeSeparator + 3
        val suffixStart = url.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
            .takeIf { it >= 0 } ?: url.length
        return normalizedTarget + url.substring(suffixStart)
    }

    fun originOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host !in siteHosts || uri.rawUserInfo != null) return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it == "http" || it == "https" } ?: return null
        if (host in discoveredMainHosts && scheme != "https") return null
        val expectedPort = if (scheme == "https") 443 else 80
        if (uri.port != -1 && uri.port != expectedPort) return null
        return "$scheme://$host"
    }
}

/** Extracts only the official home link exposed by the Anime4Up redirect/landing page. */
internal object Anime4UpRedirectResolver {
    const val MAIN_LINK_SCRIPT = """
        (function() {
            var selectors = [
                ".home-site-btn-container a[href]",
                ".main-categories-list a[title='الصفحة الرئيسية'][href]",
                "a[title='انمي فور اب'][href]",
                "a[title='Anime4up'][href]"
            ];
            for (var i = 0; i < selectors.length; i++) {
                var link = document.querySelector(selectors[i]);
                if (link && link.href) return link.href;
            }
            return "";
        })();
    """

    private val homeLinkSelectors = listOf(
        ".home-site-btn-container a[href]",
        ".main-categories-list a[title='الصفحة الرئيسية'][href]",
        "a[title='انمي فور اب'][href]",
        "a[title='Anime4up'][href]",
    )

    fun mainOriginFrom(document: Document): String? {
        for (selector in homeLinkSelectors) {
            val link = document.selectFirst(selector) ?: continue
            val origin = Anime4UpSiteUrls.mainOriginOf(link.absUrl("href")) ?: continue
            return origin
        }
        return null
    }
}

internal data class Anime4UpWatchCandidate(
    val url: String,
    val serverName: String?,
    val qualityHint: String?,
    val priority: Int,
)

/**
 * A4SL does not expose server URLs in the episode HTML. It exposes opaque, per-episode IDs
 * which the page submits to `?a4sl_media`; the endpoint returns the actual provider URL.
 */
internal data class Anime4UpMediaRequest(
    val episodeId: String,
    val kind: String,
    val mediaId: String,
    val serverName: String?,
    val qualityHint: String?,
    val priority: Int,
)

/**
 * Collects both legacy URL-based watch markup and the current A4SL watch/download controls.
 * All A4SL IDs are kept in memory only and are never written to logs.
 */
internal object Anime4UpWatchParser {
    private const val SERVER_ROOTS =
        "#episode-servers, #watch-servers, #episode-watch-content, #servers, #serversList, #watchServers, " +
            ".episode-servers, .watch-servers, .episode-servers-list, .watch-server-list, .server-list, " +
            ".servers-list, .player-servers, .episode-player, .player-iframe"

    private const val SERVER_ATTRIBUTES =
        "[data-watch], [data-watch-url], [data-url], [data-link], [data-src], [data-embed], " +
            "[data-embed-url], [data-video], [data-video-url], [data-player], [data-player-url], " +
            "[data-server], [data-server-url], [data-source], [data-source-url], [data-stream], [data-stream-url], " +
            "[data-file], [data-file-url], [data-iframe], [data-iframe-url], [data-hls], [data-mpd]"

    private val urlPattern = Regex(
        """(?i)(?:https?:)?//[^\s"'<>\\]+|/(?:Anime4up-S\d+|player|embed|watch)/[^\s"'<>\\,)}\]]+"""
    )
    private val playerContextPattern = Regex("(?i)(server|player|embed|iframe|video|source|watch|stream)")
    private val episodeIdPattern = Regex(
        """(?i)(?:\bepisodeId\b|["']episodeId["'])\s*[:=]\s*["']?(\d{1,12})"""
    )
    private val mediaIdPattern = Regex("""^[a-f0-9]{64}$""", RegexOption.IGNORE_CASE)
    private val qualityPattern = Regex(
        """(?i)(?:متعدد\s+الجودات|(?:2160|1440|1080|720|480|360|240)\s*p|4k|uhd|fhd|hd|sd)"""
    )
    private val hostLikeTargetPattern = Regex("""(?i)^[a-z0-9.-]+(?::\d+)?(?:/|$)""")

    /** Adds the exact A4SL switch used by the page while retaining any harmless existing query. */
    fun mediaEndpoint(pageUrl: String): String? {
        if (Anime4UpSiteUrls.originOf(pageUrl) == null) return null
        val withoutFragment = pageUrl.trim().substringBefore('#')
        val base = withoutFragment.substringBefore('?')
        if (base.isBlank()) return null
        val existingQuery = withoutFragment.substringAfter('?', missingDelimiterValue = "")
            .split('&')
            .filter { it.isNotBlank() && !it.substringBefore('=').equals("a4sl_media", ignoreCase = true) }
        return "$base?${(existingQuery + "a4sl_media").joinToString("&")}"
    }

    /** Reads the WordPress episode ID and hash-backed watch/download buttons from page HTML. */
    fun isOpaqueMediaId(value: String): Boolean = mediaIdPattern.matches(value.trim())

    fun extractMediaRequests(document: Document): List<Anime4UpMediaRequest> {
        val episodeId = extractEpisodeId(document) ?: return emptyList()
        val requests = LinkedHashMap<String, Anime4UpMediaRequest>()

        document.select("li[data-watch]").forEach { server ->
            val mediaId = server.attr("data-watch").trim()
            if (!mediaIdPattern.matches(mediaId)) return@forEach

            val quality = qualityHint(server)
            val serverName = serverLabel(server, quality)
            val requestKey = "watch:$mediaId"
            if (!requests.containsKey(requestKey)) {
                requests[requestKey] = Anime4UpMediaRequest(
                    episodeId = episodeId,
                    kind = "watch",
                    mediaId = mediaId,
                    serverName = serverName,
                    qualityHint = quality,
                    priority = priorityFor(serverName),
                )
            }
        }

        // Current download buttons have no href; their `data-a4sl-download` IDs must be resolved
        // through the same POST endpoint with kind=download.
        document.select("[data-a4sl-download]").forEach { button ->
            val mediaId = button.attr("data-a4sl-download").trim()
            if (!mediaIdPattern.matches(mediaId)) return@forEach
            val row = button.closest("tr") ?: button
            val quality = qualityHint(row)
            val serverName = row.selectFirst(".td-server .server-name, .td-server [data-server-name], .td-server")
                ?.let { it.attr("data-server-name").ifBlank { it.text() } }
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: serverLabel(row, quality)
            val requestKey = "download:$mediaId"
            if (!requests.containsKey(requestKey)) {
                requests[requestKey] = Anime4UpMediaRequest(
                    episodeId = episodeId,
                    kind = "download",
                    mediaId = mediaId,
                    serverName = cleanServerName(serverName, quality),
                    qualityHint = quality,
                    priority = priorityFor(serverName),
                )
            }
        }

        // A malformed or replaced page must not trigger an unbounded burst of POST requests.
        return requests.values.take(64)
    }

    /** Normalizes the API's absolute, protocol-relative, host-relative, and path-relative targets. */
    fun normalizeMediaTarget(rawUrl: String?, pageUrl: String): String? {
        val raw = rawUrl
            ?.trim()
            ?.replace("\\/", "/")
            ?.replace("&amp;", "&")
            ?.takeIf { it.isNotBlank() }
            ?: return null
        if (raw.startsWith("javascript:", ignoreCase = true) ||
            raw.startsWith("data:", ignoreCase = true) ||
            raw.startsWith("file:", ignoreCase = true) ||
            raw.any { it.isWhitespace() || it.isISOControl() }
        ) {
            return null
        }

        val pageUri = runCatching { URI(pageUrl) }.getOrNull() ?: return null
        val candidate = when {
            raw.startsWith("//") -> "${pageUri.scheme?.takeIf { it == "http" || it == "https" } ?: "https"}:$raw"
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> raw
            hostLikeTargetPattern.containsMatchIn(raw) && raw.substringBefore('/').contains('.') -> "https://$raw"
            else -> runCatching { pageUri.resolve(raw).toString() }.getOrNull() ?: return null
        }
        val target = runCatching { URI(candidate).normalize() }.getOrNull() ?: return null
        val scheme = target.scheme?.lowercase(Locale.ROOT)
        if (scheme !in setOf("http", "https") || target.host.isNullOrBlank() || target.rawUserInfo != null) return null
        return target.toASCIIString()
    }

    /**
     * Collects targets from old `data-watch` markup and server/player containers. The current
     * A4SL `data-watch` value is only an opaque ID, so it is deliberately not emitted as a URL.
     */
    fun extract(document: Document, pageUrl: String): List<Anime4UpWatchCandidate> {
        val candidates = LinkedHashMap<String, Anime4UpWatchCandidate>()
        val relevantElements = LinkedHashSet<Element>()

        // Include the known containers plus containers introduced by theme updates.
        document.select(
            "$SERVER_ROOTS, [id*=server], [class*=server], [id*=player], [class*=player], $SERVER_ATTRIBUTES"
        ).forEach { root ->
            relevantElements.add(root)
            root.select("*").forEach(relevantElements::add)
        }

        fun add(rawValue: String, element: Element, fromScript: Boolean = false) {
            val normalized = rawValue
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("&amp;", "&")
                .trim()
            val urls = if (looksLikeUrl(normalized)) {
                listOf(normalized)
            } else {
                urlPattern.findAll(normalized).map { it.value }.toList()
            }

            val label = serverLabel(element, qualityHint(element))
            val quality = qualityHint(element)
            for (rawUrl in urls) {
                val absoluteUrl = normalizeMediaTarget(rawUrl, pageUrl) ?: continue
                if (fromScript && !looksLikePlayerPath(absoluteUrl)) continue
                val key = absoluteUrl.substringBefore('#').trimEnd('/').lowercase(Locale.ROOT)
                val priority = if (isPreferredServer(absoluteUrl)) 1 else 3
                val next = Anime4UpWatchCandidate(absoluteUrl, label, quality, priority)
                val previous = candidates[key]
                candidates[key] = if (previous == null) {
                    next
                } else {
                    previous.copy(
                        serverName = previous.serverName?.takeIf(String::isNotBlank) ?: next.serverName,
                        qualityHint = previous.qualityHint?.takeIf(String::isNotBlank) ?: next.qualityHint,
                        priority = minOf(previous.priority, next.priority),
                    )
                }
            }
        }

        for (element in relevantElements) {
            for (attribute in element.attributes()) {
                val key = attribute.key.lowercase(Locale.ROOT)
                val tag = element.normalName()
                val isLinkAttribute =
                    (key == "href" && tag == "a") ||
                        (key == "src" && tag in setOf("iframe", "video", "source", "embed")) ||
                        (key == "data" && tag == "object") ||
                        key == "onclick"
                val isServerData = key.startsWith("data-") &&
                    Regex("(watch|url|link|src|embed|video|player|server|source|stream|file|hls|mpd)")
                        .containsMatchIn(key) && tag != "img"
                if (!isLinkAttribute && !isServerData) continue
                if (attribute.value.isNotBlank()) add(attribute.value, element)
            }
        }

        // Some versions keep server URLs in inline config instead of button attributes.
        for (script in document.select("script:not([src])")) {
            val text = script.data().ifBlank { script.html() }
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("&amp;", "&")
            if (!playerContextPattern.containsMatchIn(text)) continue
            for (match in urlPattern.findAll(text)) {
                val start = (match.range.first - 100).coerceAtLeast(0)
                val end = (match.range.last + 101).coerceAtMost(text.length)
                val context = text.substring(start, end)
                if (playerContextPattern.containsMatchIn(context)) add(match.value, script, fromScript = true)
            }
        }

        return candidates.values.toList()
    }

    private fun extractEpisodeId(document: Document): String? {
        val fromMarkup = document.select(
            "#ep-comments[data-ep], [data-episode-id], [data-post-id], input[name=ep], input[name=episode]"
        ).firstNotNullOfOrNull { element ->
            listOf("data-ep", "data-episode-id", "data-post-id", "value").firstNotNullOfOrNull { key ->
                element.attr(key).takeIf(::isNumericEpisodeId)
            }
        }
        if (fromMarkup != null) return fromMarkup

        for (script in document.select("script")) {
            val text = script.data().ifBlank { script.html() }
            episodeIdPattern.find(text)?.groupValues?.getOrNull(1)
                ?.takeIf(::isNumericEpisodeId)
                ?.let { return it }
        }
        return null
    }

    private fun isNumericEpisodeId(value: String): Boolean =
        value.matches(Regex("""\d{1,12}""")) && value.toLongOrNull()?.let { it > 0L } == true

    private fun qualityHint(element: Element): String? {
        val explicit = element.selectFirst(
            "[data-quality], .quality, .resolution, [class*=quality], [class*=resolution], td.td-quality"
        )?.let { child -> child.attr("data-quality").ifBlank { child.text() } }
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        if (explicit != null) return explicit
        return qualityPattern.find(element.text())?.value?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun serverLabel(element: Element, quality: String?): String? {
        val label = element.selectFirst(
            ".watch-server-name, .server-name, .server, [data-server-name], [aria-label]"
        )?.let { it.attr("data-server-name").ifBlank { it.attr("aria-label").ifBlank { it.text() } } }
            ?: element.attr("data-server-name").takeIf { it.isNotBlank() }
            ?: element.attr("aria-label").takeIf { it.isNotBlank() }
            ?: element.text()
        return cleanServerName(label, quality)
    }

    private fun cleanServerName(raw: String?, quality: String?): String? {
        val label = raw.orEmpty()
        val withoutQuality = quality?.takeIf { it.isNotBlank() }
            ?.let { label.replace(it, "", ignoreCase = true) }
            ?: label
        val clean = withoutQuality
            .replace(Regex("[\\s|•·,:;–—-]+$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return clean.takeIf { it.isNotBlank() && it.length <= 100 }
    }

    private fun priorityFor(serverName: String?): Int {
        val lower = serverName.orEmpty().lowercase(Locale.ROOT)
        return if (lower.contains("anime4up") || lower.contains("megamax") || lower.contains("mediafire")) 1 else 3
    }

    private fun looksLikeUrl(value: String): Boolean =
        value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true) ||
            value.startsWith("//") ||
            value.startsWith("/Anime4up-S", ignoreCase = true) ||
            value.startsWith("/player/", ignoreCase = true) ||
            value.startsWith("/embed/", ignoreCase = true) ||
            value.startsWith("/watch/", ignoreCase = true)

    private fun isPreferredServer(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("c1oiijc.shop") ||
            lower.contains("/anime4up-s") ||
            lower.contains("megamax") ||
            lower.contains("share4max") ||
            lower.contains("vkvideo")
    }

    private fun looksLikePlayerPath(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        val path = runCatching { URI(url).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        return lower.contains("/anime4up-s") ||
            lower.contains("megamax") ||
            lower.contains("share4max") ||
            lower.contains("mp4upload") ||
            lower.contains("uqload") ||
            lower.contains("dood") ||
            lower.contains("vkvideo") ||
            lower.contains("gofile") ||
            lower.contains("moshahda") ||
            lower.contains("4shared") ||
            path.contains("/embed/") ||
            path.contains("/player/") ||
            path.contains("/watch/")
    }
}
