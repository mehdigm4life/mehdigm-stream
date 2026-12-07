package com.anime4up

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Locale

/** Resolves the site's current and legacy canonical hosts without trusting arbitrary referers. */
internal object Anime4UpSiteUrls {
    private val siteHosts = setOf(
        "4j.qmeh2db.shop",
        "anime4up.com",
        // The live site currently redirects to this spelling (with a second "e").
        "animee4up.com",
    )

    fun originOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (siteHosts.none { host == it || host.endsWith(".$it") }) return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it == "http" || it == "https" } ?: return null
        return "$scheme://$host"
    }
}

internal data class Anime4UpWatchCandidate(
    val url: String,
    val serverName: String?,
    val qualityHint: String?,
    val priority: Int,
)

/**
 * Collects watch targets from both the old `data-watch` markup and the site's newer
 * server/player containers, where links may be stored in other data attributes or inline JS.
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

            val label = serverLabel(element)
            val quality = element.selectFirst(".quality, [data-quality], [class*=resolution]")
                ?.let { it.attr("data-quality").ifBlank { it.text() } }
                ?.trim()?.takeIf { it.isNotBlank() }
            for (rawUrl in urls) {
                val absoluteUrl = toAbsoluteUrl(rawUrl, pageUrl) ?: continue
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
                    Regex("(watch|url|link|src|embed|video|player|server|source|stream|file|hls|mpd|iframe)")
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

    private fun looksLikeUrl(value: String): Boolean =
        value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true) ||
            value.startsWith("//") ||
            value.startsWith("/Anime4up-S", ignoreCase = true) ||
            value.startsWith("/player/", ignoreCase = true) ||
            value.startsWith("/embed/", ignoreCase = true) ||
            value.startsWith("/watch/", ignoreCase = true)

    private fun toAbsoluteUrl(rawUrl: String, pageUrl: String): String? {
        val clean = rawUrl.trim().trim('"', '\'', '`', ',', ';', ')', ']', '}')
        if (clean.isBlank() || clean.startsWith("javascript:", ignoreCase = true) || clean.startsWith('#')) return null
        val normalized = when {
            clean.startsWith("//") -> "https:$clean"
            clean.startsWith("Anime4up-S", ignoreCase = true) -> "/$clean"
            else -> clean
        }
        val resolved = runCatching { URI(pageUrl).resolve(normalized) }.getOrNull() ?: return null
        if (resolved.scheme != "http" && resolved.scheme != "https") return null
        return resolved.toString()
    }

    private fun serverLabel(element: Element): String? {
        val label = element.selectFirst(
            ".watch-server-name, .server-name, .server, [data-server-name], [aria-label]"
        )?.let { it.attr("data-server-name").ifBlank { it.attr("aria-label").ifBlank { it.text() } } }
            ?: element.attr("data-server-name").takeIf { it.isNotBlank() }
            ?: element.attr("aria-label").takeIf { it.isNotBlank() }
            ?: element.text()
        return label.trim().replace(Regex("\\s+"), " ").takeIf { it.isNotBlank() && it.length <= 100 }
    }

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
