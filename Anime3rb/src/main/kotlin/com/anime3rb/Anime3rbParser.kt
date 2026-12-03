package com.anime3rb

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

internal data class Anime3rbEpisodeInfo(
    val url: String,
    val name: String,
    val number: Int?,
    val posterUrl: String?,
)

internal data class Anime3rbSearchResultInfo(
    val title: String,
    val url: String,
    val posterUrl: String?,
    val typeText: String,
)

internal data class Anime3rbMediaSource(
    val url: String,
    val label: String,
    val mimeType: String? = null,
    val premium: Boolean = false,
)

internal enum class Anime3rbMediaKind { M3U8, DASH, VIDEO }

/** Pure HTML/URL parsers for Anime3rb's episode, player, and download pages. */
internal object Anime3rbParser {
    const val SITE_URL = "https://anime3rb.com"

    private val mapper = ObjectMapper()
    private val sourceArrayAssignment = Regex(
        """(?i)(?:window\.)?\b(?:video_sources|videoSources|videos|sources)\b\s*[:=]""",
    )
    private val sourceUrlField = Regex(
        """(?i)["']?(?:video_url|videoUrl|player_url|playerUrl|embed_url|embedUrl)["']?\s*[:=]\s*["']((?:https?:)?//[^"'\s<>]+|/[^"'\s<>]+)["']""",
    )
    private val vid3rbPlayerUrl = Regex(
        """(?i)https?://(?:[a-z0-9-]+\.)*vid3rb\.com/(?:player|embed)/[^"'\s<>]+""",
    )
    private val vid3rbMediaUrl = Regex(
        """(?i)https?://(?:[a-z0-9-]+\.)*vid3rb\.com/[^"'\s<>]*?\.(?:mp4|m4v|mkv|webm|mov|avi|ts|m3u8|mpd)(?:\?[^"'\s<>]*)?""",
    )
    private val downloadUrl = Regex(
        """(?i)(?:https?:)?//[^"'\s<>]*?/download/[^"'\s<>]+|/download/[^"'\s<>]+""",
    )
    private val qualityToken = Regex(
        """(?i)\b(4k|2160p?|1440p?|1080p?|720p?|576p?|540p?|480p?|360p?|240p?|fhd|hd|sd)\b""",
    )
    private val episodeLabel = Regex(
        """(?i)(?:الحلقة|الحلقه|episode|ep\.?|#)\s*[-:#_/]?\s*([0-9]{1,4})""",
    )

    fun cookieHeaderFromSetCookie(rawHeader: String?): String? {
        if (rawHeader.isNullOrBlank()) return null
        val cookies = LinkedHashMap<String, String>()
        val separator = Regex(",\\s*(?=[!#$%&'*+.^`|~0-9A-Za-z_-]+=)")
        rawHeader.replace('\r', '\n').split('\n').forEach { line ->
            line.split(separator).forEach { cookie ->
                val pair = cookie.substringBefore(';').trim()
                val equals = pair.indexOf('=')
                if (equals > 0) {
                    val name = pair.substring(0, equals).trim()
                    val value = pair.substring(equals + 1).trim()
                    val isCookieAttribute = name.lowercase(Locale.ROOT) in setOf(
                        "expires", "max-age", "domain", "path", "samesite", "secure", "httponly",
                        "priority", "partitioned",
                    )
                    if (!isCookieAttribute && name.matches(Regex("[!#$%&'*+.^`|~0-9A-Za-z_-]+")) && value.isNotBlank()) {
                        cookies[name] = value
                    }
                }
            }
        }
        return cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
            .takeIf(String::isNotBlank)
    }

    fun mergeCookieHeader(existing: String?, setCookieHeader: String?): String? =
        mergeRequestCookieHeader(existing, cookieHeaderFromSetCookie(setCookieHeader))

    /** Merge a Cookie request-header value, such as the one returned by Android's CookieManager. */
    fun mergeRequestCookieHeader(existing: String?, requestCookieHeader: String?): String? {
        val cookies = LinkedHashMap<String, String>()
        (existing.orEmpty() + ";" + requestCookieHeader.orEmpty()).split(';').forEach { pair ->
            val equals = pair.indexOf('=')
            if (equals > 0) {
                val name = pair.substring(0, equals).trim()
                val value = pair.substring(equals + 1).trim()
                if (name.isNotBlank() && value.isNotBlank()) cookies[name] = value
            }
        }
        return cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
            .takeIf(String::isNotBlank)
    }

    fun searchPageUrl(query: String, baseUrl: String = SITE_URL): String =
        "${baseUrl.trimEnd('/')}/search?q=${URLEncoder.encode(query, "UTF-8")}"

    fun isCloudflareChallenge(code: Int, body: String, cfMitigatedHeader: String? = null): Boolean {
        if (cfMitigatedHeader.equals("challenge", ignoreCase = true)) return true

        val lower = body.take(64_000).lowercase(Locale.ROOT)
        val challengeMarkers = listOf(
            "cf-chl-",
            "__cf_chl",
            "cf-browser-verification",
            "challenge-platform",
            "/cdn-cgi/challenge-platform/",
            "checking your browser",
            "checking if the site connection is secure",
            "just a moment",
            "verify you are human",
            "attention required",
        )
        if (challengeMarkers.any(lower::contains)) return true

        val blockedStatus = code == 403 || code == 429 || code == 503 || code in 520..526 || code == 530
        return blockedStatus && lower.contains("cloudflare") &&
            (lower.contains("ray id") || lower.contains("cf-ray") || lower.contains("error 1020"))
    }

    fun extractLivewireHtml(responseBody: String): String? {
        val root = runCatching { mapper.readTree(responseBody) }.getOrNull() ?: return null
        val components = root.path("components")
        if (!components.isArray || components.size() == 0) return null
        return components.get(0)
            .path("effects")
            .path("html")
            .asText()
            .takeIf(String::isNotBlank)
    }

    fun parseSearchResults(html: String, baseUrl: String = SITE_URL): List<Anime3rbSearchResultInfo> {
        if (html.isBlank()) return emptyList()
        val document = Jsoup.parse(decode(html), baseUrl)
        val cards = LinkedHashSet<Element>()
        document.select(".titles-list .title-card, .search-results .title-card, a.simple-title-card")
            .forEach { cards.add(it) }

        // Some search-result fragments contain only linked cards, without the outer card wrapper.
        if (cards.isEmpty()) {
            document.select(".search-results a[href], .titles-list a[href]").forEach { anchor ->
                if (!isTitlePageUrl(anchor.attr("href"), baseUrl)) return@forEach
                cards.add(anchor.closest(".title-card") ?: anchor)
            }
        }

        val results = LinkedHashMap<String, Anime3rbSearchResultInfo>()
        for (card in cards) {
            val titleElement = card.selectFirst(".title-name, h2, h3, h4")
            val title = sequenceOf(
                titleElement?.text(),
                card.attr("data-title"),
                card.attr("title"),
                card.text(),
            ).firstOrNull { !it.isNullOrBlank() }
                ?.let(::cleanTitleText)
                .orEmpty()
            if (title.isBlank()) continue

            val rawHref = card.attr("href").takeIf { card.tagName().equals("a", ignoreCase = true) }
                ?.takeIf { isTitlePageUrl(it, baseUrl) }
                ?: card.select("a[href]").firstOrNull { isTitlePageUrl(it.attr("href"), baseUrl) }
                    ?.attr("href")
                ?: continue
            val url = absoluteUrl(rawHref, baseUrl) ?: continue
            if (!isTitlePageUrl(url, baseUrl)) continue

            val result = Anime3rbSearchResultInfo(
                title = title,
                url = url,
                posterUrl = imageUrl(card, baseUrl),
                typeText = card.select(".badge, .type, [data-type], .anime-type").text(),
            )
            val existing = results[url]
            results[url] = if (existing == null) result else existing.copy(
                posterUrl = existing.posterUrl ?: result.posterUrl,
                typeText = existing.typeText.ifBlank { result.typeText },
            )
        }
        return results.values.toList()
    }

    private fun isTitlePageUrl(rawUrl: String, baseUrl: String): Boolean {
        val absolute = absoluteUrl(rawUrl, baseUrl) ?: return false
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return false
        val baseHost = runCatching { URI(baseUrl).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        val sameSite = baseHost.isNotBlank() && (host == baseHost || host.endsWith(".$baseHost"))
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        return sameSite && listOf("/titles/", "/title/", "/anime/").any(path::startsWith)
    }

    fun safeReferer(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        return runCatching {
            URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toASCIIString()
        }.getOrNull()
    }

    fun mediaRequestHeaders(
        mediaUrl: String,
        referer: String?,
        userAgent: String,
        cookieHeader: String? = null,
    ): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        put("Accept", "*/*")

        val safeReferrer = safeReferer(referer)
        if (!safeReferrer.isNullOrBlank()) {
            put("Referer", safeReferrer)
            val referrerUri = runCatching { URI(safeReferrer) }.getOrNull()
            val scheme = referrerUri?.scheme
            val host = referrerUri?.host
            if (referrerUri != null && !scheme.isNullOrBlank() && !host.isNullOrBlank()) {
                val port = referrerUri.port.takeIf { it >= 0 }?.let { ":$it" }.orEmpty()
                put("Origin", "$scheme://$host$port")
            }
        }

        val mediaHost = runCatching { URI(mediaUrl).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        if ((mediaHost == "anime3rb.com" || mediaHost.endsWith(".anime3rb.com")) && !cookieHeader.isNullOrBlank()) {
            put("Cookie", cookieHeader)
        }
    }

    fun isDownloadUrl(rawUrl: String): Boolean {
        val path = runCatching { URI(rawUrl).path.orEmpty() }.getOrDefault("")
        return path.startsWith("/download/", ignoreCase = true)
    }

    fun isPlayerPageCandidate(rawUrl: String, siteUrl: String = SITE_URL): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        val path = uri.path.orEmpty()
        if (isDownloadUrl(rawUrl)) return false

        val siteHost = runCatching { URI(siteUrl).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        val isSiteHost = host == siteHost || host == "www.$siteHost" || host.endsWith(".$siteHost")
        val isVid3rbHost = host == "vid3rb.com" || host.endsWith(".vid3rb.com")
        if (isSiteHost && (path.startsWith("/episode/", ignoreCase = true) || path.startsWith("/titles/", ignoreCase = true))) {
            return false
        }
        if (isVid3rbHost && path.startsWith("/video/", ignoreCase = true)) return false
        return uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") && host.isNotBlank()
    }

    fun cleanTitleText(text: String): String = text
        .replace("\\n", " ")
        .replace('\n', ' ')
        .replace(Regex("بترجمة.*"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun absoluteUrl(raw: String?, baseUrl: String = SITE_URL): String? {
        if (raw.isNullOrBlank()) return null
        val decoded = decode(raw)
            .trim()
            .trim('"', '\'', '`', ' ', ';', ',', ')', ']', '}')
        if (decoded.isBlank()) return null

        val normalized = decoded.replace(
            Regex("""(?i)^(https?):/+"""),
            "$1://",
        )
        val candidate = when {
            normalized.startsWith("//") -> "https:$normalized"
            else -> normalized
        }.replace(" ", "%20")

        val resolved = runCatching {
            val reference = URI(candidate)
            if (reference.isAbsolute) reference else URI(baseUrl).resolve(reference)
        }.getOrNull() ?: return null
        val scheme = resolved.scheme?.lowercase(Locale.ROOT)
        if (scheme !in setOf("http", "https") || resolved.host.isNullOrBlank()) return null
        return resolved.toASCIIString()
    }

    fun imageUrl(element: Element?, baseUrl: String = SITE_URL): String? {
        val image = element?.let { if (it.tagName().equals("img", ignoreCase = true)) it else it.selectFirst("img") }
            ?: return null
        val candidates = listOf(
            image.attr("data-src"),
            image.attr("data-lazy-src"),
            image.attr("data-original"),
            image.attr("data-original-src"),
            image.attr("src"),
            image.attr("srcset").substringBefore(',').substringBefore(' '),
        )
        return candidates.firstNotNullOfOrNull { absoluteUrl(it, baseUrl) }
    }

    fun episodeNumber(vararg values: String?): Int? {
        val normalized = values.filterNotNull().map(::asciiDigits)
        for (value in normalized) {
            val match = episodeLabel.find(value) ?: continue
            val number = match.groupValues.getOrNull(1)?.toIntOrNull()
            if (number != null && number > 0) return number
        }

        for (value in normalized) {
            val trimmed = value.trim()
            if (trimmed.matches(Regex("[0-9]{1,4}"))) {
                return trimmed.toIntOrNull()?.takeIf { it > 0 }
            }
            val path = runCatching { URI(trimmed).path }.getOrNull() ?: continue
            val tail = path.trimEnd('/').substringAfterLast('/')
            if (tail.matches(Regex("[0-9]{1,4}"))) {
                return tail.toIntOrNull()?.takeIf { it > 0 }
            }
        }
        return null
    }

    fun parseEpisodes(document: Document, baseUrl: String): List<Anime3rbEpisodeInfo> {
        val anchors = document.select(
            ".video-list a[href], .videos-list a[href], .videos-container a[href], a[href*=/episode/]",
        )
        val episodes = LinkedHashMap<String, Anime3rbEpisodeInfo>()

        for (anchor in anchors) {
            val url = absoluteUrl(anchor.attr("href"), baseUrl) ?: continue
            val inEpisodeList = anchor.parents().any { parent ->
                parent.hasClass("video-list") || parent.hasClass("videos-list") || parent.hasClass("videos-container")
            }
            val urlPath = runCatching { URI(url).path.orEmpty() }.getOrDefault("")
            if (!inEpisodeList && !urlPath.contains("/episode/", ignoreCase = true)) continue

            val metadata = anchor.selectFirst(".video-data, .video-metadata, .episode-data, .episode-info")
            val parts = metadata?.children()?.map { cleanTitleText(it.text()) }.orEmpty()
            val numberText = anchor.selectFirst(".number, .episode-number, [data-episode-number]")?.text()
            val number = episodeNumber(
                anchor.attr("data-episode-number"),
                metadata?.attr("data-episode-number"),
                numberText,
                parts.firstOrNull(),
                url,
            )
            val titleElement = anchor.selectFirst(".episode-name, .title, h3, h4")
            val name = sequenceOf(
                parts.drop(1).firstOrNull(String::isNotBlank),
                titleElement?.text(),
                anchor.attr("title"),
                parts.firstOrNull(),
                anchor.text(),
            ).firstOrNull { !it.isNullOrBlank() }
                ?.let(::cleanTitleText)
                .orEmpty()
                .ifBlank { number?.let { "الحلقة $it" } ?: "حلقة" }
            val episode = Anime3rbEpisodeInfo(
                url = url,
                name = name,
                number = number,
                posterUrl = imageUrl(anchor, baseUrl),
            )

            val existing = episodes[url]
            episodes[url] = if (existing == null) {
                episode
            } else {
                existing.copy(
                    name = existing.name.ifBlank { episode.name },
                    number = existing.number ?: episode.number,
                    posterUrl = existing.posterUrl ?: episode.posterUrl,
                )
            }
        }

        // Stable sort preserves the site's original order for specials with no number.
        return episodes.values.sortedBy { it.number ?: Int.MAX_VALUE }
    }

    fun isMovie(title: String, typeText: String = "", pageUrl: String = ""): Boolean {
        val text = "$title $typeText"
        val path = runCatching { URI(pageUrl).path.orEmpty() }.getOrDefault("")
        return text.contains("فيلم") ||
            Regex("(?i)\\b(movie|film)\\b").containsMatchIn(text) ||
            path.contains("/movie/", ignoreCase = true) ||
            path.contains("/film/", ignoreCase = true)
    }

    fun extractPlayerCandidates(html: String, baseUrl: String): List<String> {
        val decoded = decode(html)
        val candidates = LinkedHashSet<String>()

        fun add(raw: String?) {
            absoluteUrl(raw, baseUrl)?.let(candidates::add)
        }

        sourceUrlField.findAll(decoded).forEach { add(it.groupValues.getOrNull(1)) }
        vid3rbPlayerUrl.findAll(decoded).forEach { add(it.value) }

        val document = Jsoup.parse(decoded, baseUrl)
        document.select(
            "iframe[src], frame[src], video[src], source[src], [data-video-source], [data-source], " +
                "[data-embed-url], [data-video-url], [data-player-url]",
        ).forEach { element ->
            listOf("src", "data-video-source", "data-source", "data-embed-url", "data-video-url", "data-player-url")
                .forEach { attribute -> element.attr(attribute).takeIf(String::isNotBlank)?.let(::add) }
        }
        return candidates.toList()
    }

    fun extractPlayerSources(playerHtml: String, baseUrl: String): List<Anime3rbMediaSource> {
        val decoded = decode(playerHtml)
        val sources = LinkedHashMap<String, Anime3rbMediaSource>()

        fun add(source: Anime3rbMediaSource?) {
            if (source != null) sources.putIfAbsent(source.url, source)
        }

        for (match in sourceArrayAssignment.findAll(decoded)) {
            val start = decoded.indexOf('[', match.range.last + 1)
            if (start < 0 || start - match.range.last > 96) continue
            val arrayText = balancedBlock(decoded, start, '[', ']') ?: continue
            val json = runCatching { mapper.readTree(arrayText) }.getOrNull()
            if (json?.isArray == true) {
                json.forEach { item -> add(sourceFromJson(item, baseUrl)) }
            } else {
                balancedObjects(arrayText).forEach { item -> add(sourceFromLegacyObject(item, baseUrl)) }
            }
        }

        // Older vid3rb players expose direct files without a video_sources array.
        vid3rbMediaUrl.findAll(decoded).forEach { match ->
            val url = absoluteUrl(match.value, baseUrl) ?: return@forEach
            add(Anime3rbMediaSource(url, qualityLabel(null, url)))
        }
        return sources.values.toList()
    }

    fun extractDownloads(html: String, baseUrl: String): List<Anime3rbMediaSource> {
        val decoded = decode(html)
        val downloads = LinkedHashMap<String, Anime3rbMediaSource>()
        val document = Jsoup.parse(decoded, baseUrl)
        val baseHost = runCatching { URI(baseUrl).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")

        fun add(rawUrl: String?, labelText: String?) {
            val url = absoluteUrl(rawUrl, baseUrl) ?: return
            val uri = runCatching { URI(url) }.getOrNull() ?: return
            if (!uri.path.orEmpty().contains("/download/", ignoreCase = true)) return
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            if (baseHost.isNotBlank() && host != baseHost && !host.endsWith(".$baseHost")) return
            downloads.putIfAbsent(
                url,
                Anime3rbMediaSource(url, qualityLabel(labelText, url)),
            )
        }

        document.select("a[href]").forEach { anchor ->
            val label = listOf(anchor.text(), anchor.attr("aria-label"), anchor.attr("title"))
                .firstOrNull(String::isNotBlank)
            add(anchor.attr("href"), label)
        }
        downloadUrl.findAll(decoded).forEach { add(it.value, it.value) }
        return downloads.values.toList()
    }

    fun isDirectMediaUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        if (path.endsWithAny(".m3u8", ".mpd", ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".ts")) {
            return true
        }

        // Anime3rb's current player serves signed MP4s from this extensionless route.
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        val isVid3rbVideo = (host == "vid3rb.com" || host.endsWith(".vid3rb.com")) &&
            path.startsWith("/video/", ignoreCase = true)
        val isSigned = Regex("(?i)(?:^|&)(?:token|signature|expires)=").containsMatchIn(uri.rawQuery.orEmpty())
        return isVid3rbVideo && isSigned
    }

    fun mediaKind(rawUrl: String, mimeType: String? = null): Anime3rbMediaKind {
        val path = runCatching { URI(rawUrl).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        val mime = mimeType.orEmpty().lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") || mime.contains("mpegurl") || mime.contains("m3u8") -> Anime3rbMediaKind.M3U8
            path.endsWith(".mpd") || mime.contains("dash+xml") || mime.contains("mpd") -> Anime3rbMediaKind.DASH
            else -> Anime3rbMediaKind.VIDEO
        }
    }

    fun qualityHeight(label: String?, url: String): Int? {
        val value = "${label.orEmpty()} $url".lowercase(Locale.ROOT)
        if (value.contains("4k") || value.contains("2160")) return 2160
        if (value.contains("1440") || value.contains("2k")) return 1440
        if (value.contains("1080") || Regex("\\bfhd\\b").containsMatchIn(value)) return 1080
        if (value.contains("720") || Regex("\\bhd\\b").containsMatchIn(value)) return 720
        return Regex("(?<!\\d)(576|540|480|360|240)\\s*p?")
            .find(value)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    fun qualityLabel(rawLabel: String?, url: String): String {
        val label = decode(rawLabel.orEmpty()).trim()
        val match = qualityToken.find(label) ?: qualityToken.find(url)
        return match?.value?.lowercase(Locale.ROOT)
            ?: label.takeIf(String::isNotBlank)
            ?: "auto"
    }

    private fun sourceFromJson(node: JsonNode, baseUrl: String): Anime3rbMediaSource? {
        if (!node.isObject) return null
        val rawUrl = firstText(node, "src", "file", "url", "video_url", "videoUrl", "source") ?: return null
        val url = absoluteUrl(rawUrl, baseUrl) ?: return null
        val label = firstText(node, "label", "quality", "resolution", "name")
        val mimeType = firstText(node, "type", "mime", "mime_type", "mimeType")
        val premium = firstBoolean(node, "premium", "is_premium", "isPremium", "vip")
        return Anime3rbMediaSource(url, qualityLabel(label, url), mimeType, premium)
    }

    private fun sourceFromLegacyObject(rawObject: String, baseUrl: String): Anime3rbMediaSource? {
        val rawUrl = firstLegacyText(rawObject, "src", "file", "url", "video_url", "videoUrl") ?: return null
        val url = absoluteUrl(rawUrl, baseUrl) ?: return null
        val label = firstLegacyText(rawObject, "label", "quality", "resolution", "name")
        val mimeType = firstLegacyText(rawObject, "type", "mime", "mime_type", "mimeType")
        val premium = firstLegacyText(rawObject, "premium", "is_premium", "isPremium", "vip")
            ?.let(::isTruthy)
            ?: false
        return Anime3rbMediaSource(url, qualityLabel(label, url), mimeType, premium)
    }

    private fun firstText(node: JsonNode, vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        val value = node.get(key) ?: return@firstNotNullOfOrNull null
        if (value.isNull || !value.isValueNode) return@firstNotNullOfOrNull null
        value.asText().trim().takeIf(String::isNotBlank)
    }

    private fun firstBoolean(node: JsonNode, vararg keys: String): Boolean = keys.any { key ->
        val value = node.get(key) ?: return@any false
        when {
            value.isBoolean -> value.asBoolean()
            else -> isTruthy(value.asText())
        }
    }

    private fun firstLegacyText(rawObject: String, vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        val field = Regex(
            """(?is)["']?${Regex.escape(key)}["']?\s*[:=]\s*(["'])(.*?)\1""",
        ).find(rawObject)?.groupValues?.getOrNull(2)
        field?.let(::decode)?.trim()?.takeIf(String::isNotBlank)
    }

    private fun isTruthy(value: String): Boolean = value.trim().lowercase(Locale.ROOT) in setOf("true", "1", "yes", "premium", "vip")

    private fun balancedBlock(text: String, start: Int, opening: Char, closing: Char): String? {
        if (text.getOrNull(start) != opening) return null
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var lineComment = false
        var blockComment = false
        var index = start
        while (index < text.length) {
            val char = text[index]
            val next = text.getOrNull(index + 1)
            if (lineComment) {
                if (char == '\n') lineComment = false
                index++
                continue
            }
            if (blockComment) {
                if (char == '*' && next == '/') {
                    blockComment = false
                    index += 2
                } else {
                    index++
                }
                continue
            }
            if (quote != null) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == quote -> quote = null
                }
                index++
                continue
            }
            if (char == '/' && next == '/') {
                lineComment = true
                index += 2
                continue
            }
            if (char == '/' && next == '*') {
                blockComment = true
                index += 2
                continue
            }
            if (char == '"' || char == '\'' || char == '`') {
                quote = char
            } else if (char == opening) {
                depth++
            } else if (char == closing) {
                depth--
                if (depth == 0) return text.substring(start, index + 1)
            }
            index++
        }
        return null
    }

    private fun balancedObjects(text: String): List<String> {
        val objects = ArrayList<String>()
        var start = -1
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var lineComment = false
        var blockComment = false
        var index = 0
        while (index < text.length) {
            val char = text[index]
            val next = text.getOrNull(index + 1)
            if (lineComment) {
                if (char == '\n') lineComment = false
                index++
                continue
            }
            if (blockComment) {
                if (char == '*' && next == '/') {
                    blockComment = false
                    index += 2
                } else {
                    index++
                }
                continue
            }
            if (quote != null) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == quote -> quote = null
                }
                index++
                continue
            }
            if (char == '/' && next == '/') {
                lineComment = true
                index += 2
                continue
            }
            if (char == '/' && next == '*') {
                blockComment = true
                index += 2
                continue
            }
            if (char == '"' || char == '\'' || char == '`') {
                quote = char
            } else if (char == '{') {
                if (depth == 0) start = index
                depth++
            } else if (char == '}' && depth > 0) {
                depth--
                if (depth == 0 && start >= 0) {
                    objects += text.substring(start, index + 1)
                    start = -1
                }
            }
            index++
        }
        return objects
    }

    private fun decode(value: String): String = Parser.unescapeEntities(
        value
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("&amp;", "&")
            .replace("&quot;", "\""),
        true,
    )

    private fun asciiDigits(value: String): String = buildString(value.length) {
        value.forEach { char ->
            when (char) {
                in '٠'..'٩' -> append(('0'.code + char.code - '٠'.code).toChar())
                in '۰'..'۹' -> append(('0'.code + char.code - '۰'.code).toChar())
                else -> append(char)
            }
        }
    }

    private fun String.endsWithAny(vararg suffixes: String): Boolean = suffixes.any { endsWith(it) }
}
