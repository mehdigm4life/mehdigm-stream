package com.animeblkom

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

internal enum class AnimeBlkomKind { ANIME, MOVIE, OVA }

internal enum class AnimeBlkomMediaType { M3U8, DASH, VIDEO }

internal data class AnimeBlkomCatalogItem(
    val title: String,
    val url: String,
    val posterUrl: String?,
    val kind: AnimeBlkomKind,
    val score: Double? = null,
)

internal data class AnimeBlkomHomeItem(
    val title: String,
    val watchUrl: String,
    val posterUrl: String?,
    val episode: Int?,
)

internal data class AnimeBlkomEpisode(
    val url: String,
    val name: String,
    val number: Int?,
)

internal data class AnimeBlkomDetails(
    val title: String,
    val url: String,
    val kind: AnimeBlkomKind,
    val posterUrl: String?,
    val plot: String?,
    val year: Int?,
    val score: Double?,
    val tags: List<String>,
    val status: String?,
    val episodes: List<AnimeBlkomEpisode>,
)

internal data class AnimeBlkomSourceCandidate(
    val url: String,
    val label: String,
    val qualityHint: String?,
    val isDownload: Boolean,
    val mimeType: String? = null,
    val episodeNumber: Int? = null,
    val referer: String,
)

internal data class AnimeBlkomMediaSource(
    val url: String,
    val label: String,
    val qualityHint: String?,
    val type: AnimeBlkomMediaType,
)

/** Pure HTML and URL parsing for AnimeBlkom's catalog, title, episode, and player pages. */
internal object AnimeBlkomParser {
    const val SITE_URL = "https://blkom.com"

    private val titleTypeByPath = mapOf(
        "anime" to AnimeBlkomKind.ANIME,
        "movie" to AnimeBlkomKind.MOVIE,
        "ova" to AnimeBlkomKind.OVA,
        "ona" to AnimeBlkomKind.OVA,
        "special" to AnimeBlkomKind.OVA,
    )
    private val episodeNumberRegex = Regex("^[0-9]{1,5}$")
    private val yearRegex = Regex("\\b((?:19|20)[0-9]{2})\\b")
    private val qualityRegex = Regex("(?i)\\b(2160|1440|1080|720|576|540|480|360|240)\\s*p\\b")
    private val mediaUrlRegex = Regex(
        """(?i)(?:https?:)?//[^\s\"'<>\\]+|/(?!/)[^\s\"'<>\\]+""",
    )

    fun searchUrl(query: String, page: Int = 1, baseUrl: String = SITE_URL): String {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return "${baseUrl.trimEnd('/')}/search?query=$encoded&page=${page.coerceAtLeast(1)}"
    }

    fun catalogUrl(path: String, page: Int = 1, baseUrl: String = SITE_URL): String {
        val request = path.trim().trim('/')
        val cleanPath = request.substringBefore('?')
        val existingQuery = request.substringAfter('?', "")
            .split('&')
            .filter { it.isNotBlank() && it.substringBefore('=') != "page" }
        val query = (existingQuery + "page=${page.coerceAtLeast(1)}").joinToString("&")
        return "${baseUrl.trimEnd('/')}/${cleanPath}?$query"
    }

    fun absoluteUrl(rawUrl: String?, baseUrl: String = SITE_URL): String? {
        if (rawUrl.isNullOrBlank()) return null
        val decoded = decodeUrlText(rawUrl)
            .trim()
            .trim('"', '\'', '`', '<', '>', '(', ')', '[', ']', '{', '}', ',', ';')
        if (decoded.isBlank() || decoded.startsWith('#') || decoded.startsWith("javascript:", true) ||
            decoded.startsWith("data:", true) || decoded.startsWith("blob:", true)
        ) return null

        val parsed = runCatching { URI(decoded) }
            .recoverCatching { URI(decoded.replace(" ", "%20")) }
            .getOrNull() ?: return null
        val resolved = if (parsed.isAbsolute) parsed else {
            val base = runCatching { URI(baseUrl) }.getOrNull() ?: return null
            runCatching { base.resolve(parsed) }.getOrNull() ?: return null
        }
        if (resolved.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") || resolved.host.isNullOrBlank()) {
            return null
        }
        return resolved.toASCIIString().substringBefore('#')
    }

    fun isSiteUrl(url: String): Boolean {
        val host = runCatching { URI(url).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        return host == "blkom.com" || host.endsWith(".blkom.com")
    }

    /** Returns the origin-only Referer observed for BKVideo media requests, or null for other URLs. */
    fun bkVideoMediaReferer(rawUrl: String?): String? {
        val absolute = absoluteUrl(rawUrl, SITE_URL) ?: return null
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val pathSegments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
        if (host != "bkvideo.site" || pathSegments.size != 2 ||
            !pathSegments[0].equals("embedvideo", ignoreCase = true)
        ) return null
        return "${uri.scheme}://$host/"
    }

    /**
     * Identifies BKVideo's secondary provider pages (typically one URL per quality). When the
     * primary embed already yielded direct media, resolving those pages only repeats expensive
     * extractor requests and cannot improve the set of direct qualities.
     */
    fun isBkVideoProviderPageCandidate(rawUrl: String?): Boolean {
        val absolute = absoluteUrl(rawUrl, SITE_URL) ?: return false
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (host != "bkvideo.site") return false
        val firstPathSegment = uri.path.orEmpty()
            .split('/')
            .filter(String::isNotBlank)
            .firstOrNull() ?: return false
        return !firstPathSegment.equals("embedvideo", ignoreCase = true)
    }

    private data class CloudflareChallengeSignals(
        val challenge: Boolean,
        val definitive: Boolean,
    )

    fun isCloudflareChallenge(
        code: Int,
        body: String,
        cfMitigatedHeader: String? = null,
        serverHeader: String? = null,
        cfRayHeader: String? = null,
    ): Boolean = cloudflareChallengeSignals(code, body, cfMitigatedHeader, serverHeader, cfRayHeader).challenge

    /**
     * A Cloudflare-branded 503 may need browser handling, but it is not proof that clearance was
     * rejected. This only returns true for explicit challenge evidence in the response.
     */
    fun isDefinitiveCloudflareChallenge(
        code: Int,
        body: String,
        cfMitigatedHeader: String? = null,
        serverHeader: String? = null,
        cfRayHeader: String? = null,
    ): Boolean = cloudflareChallengeSignals(code, body, cfMitigatedHeader, serverHeader, cfRayHeader).definitive

    private fun cloudflareChallengeSignals(
        code: Int,
        body: String,
        cfMitigatedHeader: String?,
        serverHeader: String?,
        cfRayHeader: String?,
    ): CloudflareChallengeSignals {
        if (cfMitigatedHeader.equals("challenge", ignoreCase = true)) {
            return CloudflareChallengeSignals(challenge = true, definitive = true)
        }

        val boundedBody = body.take(128_000)
        val lower = boundedBody.lowercase(Locale.ROOT)
        val blockedStatus = code == 403 || code == 429 || code == 503 || code in 520..526 || code == 530
        val hasCloudflareSignal = serverHeader?.contains("cloudflare", ignoreCase = true) == true ||
            !cfRayHeader.isNullOrBlank() || lower.contains("cloudflare")
        val cloudflareEdgeFailure = blockedStatus && hasCloudflareSignal

        val document = Jsoup.parse(boundedBody)
        val title = document.title().lowercase(Locale.ROOT)
        val visibleText = document.body()?.text().orEmpty().lowercase(Locale.ROOT)
        val challengeTitles = listOf(
            "performing security verification",
            "just a moment",
            "checking your browser",
            "checking if the site connection is secure",
            "attention required",
            "verify you are human",
        )
        if (challengeTitles.any(title::contains)) {
            return CloudflareChallengeSignals(challenge = true, definitive = true)
        }

        // A post-challenge page can still contain Cloudflare scripts or harmless text such as
        // "Ray ID". Treat a recognizable AnimeBlkom document as success before inspecting those
        // broad source-level markers, otherwise the UI can reject a page the user already passed.
        val hasAnimeBlkomSignature = title.contains("animeblkom") || title.contains("أنمي بالكوم") ||
            document.select("a[href]").any { anchor ->
                val path = runCatching { URI(anchor.attr("href")).path.orEmpty().lowercase(Locale.ROOT) }
                    .getOrDefault("")
                listOf("/watch/", "/anime/", "/movie/", "/ova/", "/ona/", "/special/")
                    .any(path::startsWith)
            }
        if (hasAnimeBlkomSignature) {
            return CloudflareChallengeSignals(challenge = cloudflareEdgeFailure, definitive = false)
        }

        val challengeMarkup = listOf(
            "cf-browser-verification",
            "cf-chl-",
            "__cf_chl",
            "challenge-platform",
            "/cdn-cgi/challenge-platform/",
        ).any(lower::contains)
        val turnstileChallenge = lower.contains("cf-turnstile") && lower.contains("challenges.cloudflare.com")
        val challengeText = listOf(
            "performing security verification",
            "checking your browser",
            "checking if the site connection is secure",
            "just a moment",
            "verify you are human",
            "attention required",
            "error 1020",
            "you have been blocked",
        ).any(visibleText::contains)
        val explicitChallengeEvidence = challengeMarkup || turnstileChallenge || challengeText
        val rayIdPage = visibleText.contains("ray id") && hasCloudflareSignal

        return CloudflareChallengeSignals(
            challenge = cloudflareEdgeFailure || explicitChallengeEvidence || rayIdPage,
            definitive = explicitChallengeEvidence,
        )
    }

    fun kindForDetailUrl(rawUrl: String, baseUrl: String = SITE_URL): AnimeBlkomKind? {
        val absolute = absoluteUrl(rawUrl, baseUrl) ?: return null
        if (!isSiteUrl(absolute)) return null
        val parts = pathSegments(absolute)
        if (parts.size != 2) return null
        return titleTypeByPath[parts[0]]
    }

    fun slugForDetailUrl(rawUrl: String, baseUrl: String = SITE_URL): String? {
        val absolute = absoluteUrl(rawUrl, baseUrl) ?: return null
        if (!isSiteUrl(absolute)) return null
        val parts = pathSegments(absolute)
        return parts.getOrNull(1)?.takeIf { parts.size == 2 && parts[0] in titleTypeByPath }
    }

    fun kindToRoute(kind: AnimeBlkomKind): String = when (kind) {
        AnimeBlkomKind.ANIME -> "anime"
        AnimeBlkomKind.MOVIE -> "movie"
        AnimeBlkomKind.OVA -> "ova"
    }

    fun fallbackAnimeUrlForWatch(rawUrl: String, baseUrl: String = SITE_URL): String? {
        val info = episodeRoute(rawUrl, baseUrl) ?: return null
        return "${baseUrl.trimEnd('/')}/anime/${info.slug}"
    }

    fun episodeNumberFromWatchUrl(rawUrl: String, baseUrl: String = SITE_URL): Int? =
        episodeRoute(rawUrl, baseUrl)?.episode

    fun downloadPageUrlForWatch(rawUrl: String, baseUrl: String = SITE_URL): String? =
        fallbackAnimeUrlForWatch(rawUrl, baseUrl)?.let { "$it/download" }

    fun findDetailUrlFromWatch(html: String, watchUrl: String): String? {
        val watch = episodeRoute(watchUrl, watchUrl) ?: return null
        val document = Jsoup.parse(html, watchUrl)
        return document.select("a[href]")
            .asSequence()
            .mapNotNull { anchor -> absoluteUrl(anchor.attr("href"), watchUrl) }
            .firstOrNull { detailUrl ->
                slugForDetailUrl(detailUrl, watchUrl)?.equals(watch.slug, ignoreCase = true) == true
            }
    }

    fun parseCatalogItems(html: String, baseUrl: String = SITE_URL): List<AnimeBlkomCatalogItem> {
        if (html.isBlank()) return emptyList()
        val document = Jsoup.parse(html, baseUrl)
        val result = LinkedHashMap<String, AnimeBlkomCatalogItem>()

        for (anchor in document.select("a[href]")) {
            val url = absoluteUrl(anchor.attr("href"), baseUrl) ?: continue
            val kind = kindForDetailUrl(url, baseUrl) ?: continue
            val card = anchor.closest(
                "article, li, .anime-card, .movie-card, .anime-item, .movie-item, .media-item, .poster-item, .item-card, .item",
            ) ?: anchor
            val poster = imageUrl(anchor, baseUrl) ?: imageUrl(card, baseUrl)
            val title = catalogTitle(anchor, card).ifBlank {
                fallbackTitleFromSlug(slugForDetailUrl(url, baseUrl).orEmpty())
            }
            if (title.isBlank()) continue

            val score = findScore(card.text())
            val item = AnimeBlkomCatalogItem(title, url, poster, kind, score)
            val existing = result[url]
            if (existing == null || (existing.posterUrl == null && item.posterUrl != null) ||
                (existing.title.length < item.title.length && item.title.length < 120)
            ) {
                result[url] = item.copy(
                    posterUrl = item.posterUrl ?: existing?.posterUrl,
                    score = item.score ?: existing?.score,
                )
            }
        }
        return result.values.toList()
    }

    fun parseHomeEpisodes(html: String, baseUrl: String = SITE_URL): List<AnimeBlkomHomeItem> {
        if (html.isBlank()) return emptyList()
        val document = Jsoup.parse(html, baseUrl)
        val result = LinkedHashMap<String, AnimeBlkomHomeItem>()

        for (anchor in document.select("a[href]")) {
            val watchUrl = absoluteUrl(anchor.attr("href"), baseUrl) ?: continue
            val route = episodeRoute(watchUrl, baseUrl) ?: continue
            val card = anchor.closest(
                "article, li, .episode-card, .episode-item, .anime-card, .anime-item, .media-item, .item-card, .item",
            ) ?: anchor
            val poster = imageUrl(anchor, baseUrl) ?: imageUrl(card, baseUrl)
            val title = homeTitle(anchor, card).ifBlank {
                fallbackTitleFromSlug(route.slug)
            }
            if (title.isBlank()) continue

            val item = AnimeBlkomHomeItem(title, watchUrl, poster, route.episode)
            val existing = result[route.slug]
            if (existing == null || (existing.posterUrl == null && item.posterUrl != null)) {
                result[route.slug] = item
            }
        }
        return result.values.toList()
    }

    fun parseTitlePage(html: String, pageUrl: String): AnimeBlkomDetails? {
        if (html.isBlank()) return null
        val absolutePageUrl = absoluteUrl(pageUrl, SITE_URL) ?: return null
        val document = Jsoup.parse(html, absolutePageUrl)
        val kind = kindForDetailUrl(absolutePageUrl, SITE_URL)
            ?: if (episodeRoute(absolutePageUrl, SITE_URL) != null) AnimeBlkomKind.ANIME else return null
        val slug = slugForDetailUrl(absolutePageUrl, SITE_URL)
            ?: episodeRoute(absolutePageUrl, SITE_URL)?.slug
            ?: return null

        val rawTitle = document.selectFirst("h1")?.text()
            ?.takeIf(String::isNotBlank)
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: document.title()
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { absoluteUrl(it, absolutePageUrl) }
            ?: sequenceOf(
                ".anime-poster img",
                ".poster img",
                ".anime-image img",
                ".anime-info img",
                "img[alt*=poster i]",
            ).mapNotNull { selector -> document.selectFirst(selector)?.let { imageUrl(it, absolutePageUrl) } }
                .firstOrNull()

        val plot = sequenceOf(
            ".synopsis",
            ".anime-description",
            ".anime-story",
            "#description",
            ".description",
            "[itemprop=description]",
        ).mapNotNull { selector -> document.selectFirst(selector)?.text()?.trim()?.takeIf(String::isNotBlank) }
            .firstOrNull()
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf(String::isNotBlank)

        val text = document.text()
        val yearText = Regex("(?i)(?:تاريخ\\s*الإنتاج|تاريخ\\s*الانتاج|سنة\\s*الإنتاج|سنة\\s*الانتاج|year|released)\\s*[:：]?\\s*((?:19|20)[0-9]{2})")
            .find(text)?.groupValues?.getOrNull(1)
        val year = yearText?.toIntOrNull()
            ?: sequenceOf(
                "[itemprop=datePublished]",
                ".release-year",
                ".anime-year",
                ".year",
            ).mapNotNull { selector -> document.selectFirst(selector)?.text()?.let(yearRegex::find)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                .firstOrNull()

        val score = sequenceOf(
            "[itemprop=ratingValue]",
            ".rating-value",
            ".score",
            ".rating",
            ".anime-rating",
        ).mapNotNull { selector ->
            val element = document.selectFirst(selector) ?: return@mapNotNull null
            findScore(element.attr("content").ifBlank { element.text() })
        }.firstOrNull() ?: findScoreNearTitle(document)

        val status = when {
            Regex("(?i)(?:حالة\\s*الأنمي|حالة\\s*الانمي)[^\\n]{0,80}(?:مستمر|يعرض)").containsMatchIn(text) -> "ongoing"
            Regex("(?i)(?:حالة\\s*الأنمي|حالة\\s*الانمي)[^\\n]{0,80}(?:منتهي|مكتمل)").containsMatchIn(text) -> "completed"
            else -> null
        }
        val tags = document.select("a[href*='genres=']")
            .map { it.text().trim() }
            .filter(String::isNotBlank)
            .distinct()

        val episodes = parseEpisodes(document, absolutePageUrl, slug).ifEmpty {
            episodeRoute(absolutePageUrl, absolutePageUrl)?.let { route ->
                listOf(AnimeBlkomEpisode(absolutePageUrl, "الحلقة ${route.episode}", route.episode))
            }.orEmpty()
        }
        return AnimeBlkomDetails(
            title = title,
            url = absolutePageUrl,
            kind = kind,
            posterUrl = poster,
            plot = plot,
            year = year,
            score = score,
            tags = tags,
            status = status,
            episodes = episodes,
        )
    }

    fun hasNextPage(html: String, currentPage: Int, itemCount: Int): Boolean {
        if (html.isBlank() || itemCount == 0) return false
        val document = Jsoup.parse(html)
        val nextAnchor = document.select(
            "a[rel=next], .pagination .next a[href], .pagination a[aria-label*=next i], a[aria-label*=next i]",
        ).firstOrNull { anchor ->
            anchor.attr("href").isNotBlank() &&
                !anchor.attr("aria-disabled").equals("true", ignoreCase = true) &&
                !anchor.hasClass("disabled") && anchor.parent()?.hasClass("disabled") != true
        }
        if (nextAnchor != null) return true

        val pageLinks = document.select(".pagination a[href], ul.pagination a[href]")
            .mapNotNull { anchor ->
                val target = absoluteUrl(anchor.attr("href"), SITE_URL) ?: return@mapNotNull null
                Regex("(?:[?&])page=([0-9]+)").find(target)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
        return pageLinks.any { it > currentPage } || itemCount >= 10
    }

    fun parseSourceCandidates(
        html: String,
        pageUrl: String,
        requestedEpisode: Int? = null,
    ): List<AnimeBlkomSourceCandidate> {
        if (html.isBlank()) return emptyList()
        val document = Jsoup.parse(html, pageUrl)
        val result = LinkedHashMap<String, AnimeBlkomSourceCandidate>()
        val isDownloadPage = isDownloadPage(pageUrl)
        val targetDownloadEpisode = requestedEpisode.takeIf { isDownloadPage }

        fun addCandidate(
            rawUrl: String?,
            element: Element?,
            isDownload: Boolean,
            labelHint: String? = null,
            mimeType: String? = null,
            contextText: String? = null,
        ) {
            val url = absoluteUrl(rawUrl, pageUrl) ?: return
            if (url == pageUrl || isClearlyNonMediaAsset(url) || isNonPlayableYoutubeChannel(url)) return
            val type = mediaType(url, mimeType)
            val host = runCatching { URI(url).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
            val path = runCatching { URI(url).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
            if (isSiteUrl(url) && type == null &&
                (path.startsWith("/watch/") || path.startsWith("/anime/") || path.startsWith("/movie/") ||
                    path.startsWith("/ova/") || path.startsWith("/ona/") || path.startsWith("/special/") ||
                    path.startsWith("/uploads/") || path.startsWith("/img/"))
            ) return
            if (host.isBlank()) return

            val episodeNumber = episodeNumberFromContext(element, url, contextText)
                ?: episodeNumberFromUrl(pageUrl)
            if (targetDownloadEpisode != null && episodeNumber != targetDownloadEpisode) return

            val label = labelHint?.trim()?.takeIf { it.isNotBlank() && it.length <= 80 }
                ?: element?.let(::sourceLabel)?.takeIf(String::isNotBlank)
                ?: host.removePrefix("www.")
            val quality = element?.let(::qualityHint) ?: qualityHintFromText(contextText.orEmpty())
            val candidate = AnimeBlkomSourceCandidate(
                url = url,
                label = label,
                qualityHint = quality,
                isDownload = isDownload || isDownloadPage,
                mimeType = mimeType,
                episodeNumber = episodeNumber,
                referer = pageUrl,
            )
            val key = url.substringBefore('#')
            val previous = result[key]
            result[key] = if (previous == null) {
                candidate
            } else {
                previous.copy(
                    label = previous.label.takeIf(String::isNotBlank) ?: candidate.label,
                    qualityHint = previous.qualityHint ?: candidate.qualityHint,
                    isDownload = previous.isDownload || candidate.isDownload,
                    mimeType = previous.mimeType ?: candidate.mimeType,
                    episodeNumber = previous.episodeNumber ?: candidate.episodeNumber,
                )
            }
        }

        val playerElements = document.select(
            "iframe[src], iframe[data-src], iframe[data-lazy-src], iframe[data-url], iframe[data-embed], " +
                "video[src], video[data-src], source[src], source[data-src], embed[src], object[data]",
        )
        for (element in playerElements) {
            val isDownload = isDownloadPage || isDownloadContext(element)
            for (attribute in listOf("src", "data-src", "data-lazy-src", "data-url", "data-embed", "data", "href")) {
                if (!element.hasAttr(attribute)) continue
                val mime = element.attr("type").takeIf(String::isNotBlank)
                addCandidate(element.attr(attribute), element, isDownload, mimeType = mime)
            }
        }

        val attributeElements = document.select(
            "[data-watch], [data-url], [data-src], [data-lazy-src], [data-link], [data-embed], " +
                "[data-embed-url], [data-video], [data-video-url], [data-player], [data-player-url], " +
                "[data-server], [data-server-url], [data-source], [data-stream], [data-file], " +
                "[data-iframe], [data-hls], [data-mpd], [data-target], [onclick], a[href]",
        )
        for (element in attributeElements) {
            val context = contextKind(element) ?: when {
                element.hasAttr("data-watch") -> ContextKind.WATCH
                isDownloadPage -> ContextKind.DOWNLOAD
                else -> null
            } ?: continue
            val isDownload = context == ContextKind.DOWNLOAD
            for (attribute in element.attributes()) {
                val key = attribute.key.lowercase(Locale.ROOT)
                if (key !in setOf("href", "onclick") &&
                    !key.contains("url") && !key.contains("src") && !key.contains("link") &&
                    !key.contains("watch") && !key.contains("embed") && !key.contains("video") &&
                    !key.contains("player") && !key.contains("server") && !key.contains("source") &&
                    !key.contains("stream") && !key.contains("file") && !key.contains("hls") &&
                    !key.contains("mpd") && !key.contains("iframe") && !key.contains("target")
                ) continue
                for (url in extractUrls(attribute.value)) {
                    addCandidate(url, element, isDownload)
                }
            }
        }

        // Legacy templates may keep player URLs in inline JavaScript instead of iframe attributes.
        for (script in document.select("script:not([src])")) {
            val scriptText = decodeUrlText(script.data().ifBlank { script.html() })
            if (scriptText.isBlank()) continue
            for (url in extractUrls(scriptText)) {
                val start = scriptText.indexOf(url).takeIf { it >= 0 } ?: continue
                val contextStart = (start - 100).coerceAtLeast(0)
                val contextEnd = (start + url.length + 100).coerceAtMost(scriptText.length)
                val context = scriptText.substring(contextStart, contextEnd)
                val looksLikePlayer = Regex("(?i)(video|player|server|source|embed|iframe|download)")
                    .containsMatchIn(context)
                if (mediaType(url) != null || looksLikePlayer) {
                    addCandidate(url, null, isDownloadPage, contextText = context)
                }
            }
        }
        return result.values.toList()
    }

    /** Only returns actual media URLs; download-page links are scoped to the selected episode. */
    fun parseMediaSources(
        html: String,
        baseUrl: String,
        requestedEpisode: Int? = null,
    ): List<AnimeBlkomMediaSource> {
        if (html.isBlank()) return emptyList()
        val document = Jsoup.parse(html, baseUrl)
        val result = LinkedHashMap<String, AnimeBlkomMediaSource>()
        val targetDownloadEpisode = requestedEpisode.takeIf { isDownloadPage(baseUrl) }

        fun add(
            rawUrl: String?,
            label: String?,
            quality: String?,
            mimeType: String?,
            element: Element? = null,
            contextText: String? = null,
        ) {
            val url = absoluteUrl(rawUrl, baseUrl) ?: return
            val type = mediaType(url, mimeType) ?: return
            if (isClearlyNonMediaAsset(url)) return
            val episodeNumber = episodeNumberFromContext(element, url, contextText)
                ?: episodeNumberFromUrl(baseUrl)
            if (targetDownloadEpisode != null && episodeNumber != targetDownloadEpisode) return
            val cleanLabel = label?.trim()?.takeIf { it.isNotBlank() && it.length <= 80 } ?: "Blkom"
            result.putIfAbsent(
                url,
                AnimeBlkomMediaSource(
                    url,
                    cleanLabel,
                    quality?.takeIf(String::isNotBlank)
                        ?: qualityHintFromText(label.orEmpty())
                        ?: qualityHintFromText(contextText.orEmpty())
                        ?: qualityHintFromText(url),
                    type,
                ),
            )
        }

        for (element in document.select("video[src], video[data-src], source[src], source[data-src], source[data-lazy-src]")) {
            val raw = sequenceOf("src", "data-src", "data-lazy-src")
                .map { element.attr(it) }
                .firstOrNull(String::isNotBlank)
            if (raw != null) {
                val parentText = element.parent()?.text().orEmpty()
                add(
                    raw,
                    element.attr("title").ifBlank { element.attr("label") },
                    element.attr("data-quality").ifBlank { qualityHintFromText(parentText) },
                    element.attr("type"),
                    element = element,
                    contextText = parentText,
                )
            }
        }

        // Video.js and similar players may serialize their source array in inline scripts.
        val scripts = document.select("script:not([src])").map { it.data().ifBlank { it.html() } }
        val scriptAndFallback = if (targetDownloadEpisode == null) scripts + html else scripts
        for (script in scriptAndFallback) {
            val decoded = decodeUrlText(script)
            for (raw in extractUrls(decoded)) {
                if (mediaType(raw) != null) {
                    val start = decoded.indexOf(raw).takeIf { it >= 0 } ?: continue
                    val contextStart = (start - 100).coerceAtLeast(0)
                    val contextEnd = (start + raw.length + 100).coerceAtMost(decoded.length)
                    val context = decoded.substring(contextStart, contextEnd)
                    add(raw, null, qualityHintFromText(context), null, contextText = context)
                }
            }
        }
        return result.values.toList()
    }

    fun mediaType(rawUrl: String?, mimeType: String? = null): AnimeBlkomMediaType? {
        val mime = mimeType.orEmpty().lowercase(Locale.ROOT)
        val path = rawUrl?.let { runCatching { URI(decodeUrlText(it)).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("") }.orEmpty()
        return when {
            path.endsWith(".m3u8") || mime.contains("mpegurl") || mime.contains("x-mpegurl") -> AnimeBlkomMediaType.M3U8
            path.endsWith(".mpd") || mime.contains("dash+xml") -> AnimeBlkomMediaType.DASH
            listOf(".mp4", ".m4v", ".webm", ".mkv").any(path::endsWith) || mime.startsWith("video/mp4") || mime.startsWith("video/webm") || mime.startsWith("video/x-matroska") -> AnimeBlkomMediaType.VIDEO
            else -> null
        }
    }

    /**
     * The download page is an independent fallback when there is no watch source, or when every
     * watch source is served by BKVideo. The latter matters because BKVideo can expose every
     * quality while its shared media backend is returning 503; another page may still offer a
     * different provider for the same episode.
     */
    fun shouldLoadDownloadPageFallback(candidates: List<AnimeBlkomSourceCandidate>): Boolean {
        val watchCandidates = candidates.filterNot { it.isDownload }
        return watchCandidates.isEmpty() || watchCandidates.all { isBkVideoHost(it.url) }
    }

    private fun isBkVideoHost(rawUrl: String?): Boolean {
        val absolute = absoluteUrl(rawUrl, SITE_URL) ?: return false
        val host = runCatching { URI(absolute).host.orEmpty().lowercase(Locale.ROOT) }
            .getOrDefault("")
        return host == "bkvideo.site" || host.endsWith(".bkvideo.site")
    }

    fun qualityValue(rawHint: String?, rawUrl: String? = null): Int? {
        val text = (rawHint.orEmpty() + " " + rawUrl.orEmpty()).lowercase(Locale.ROOT)
        val explicit = qualityRegex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (explicit != null) return explicit
        return when {
            Regex("(?i)\\b4k\\b|2160").containsMatchIn(text) -> 2160
            Regex("(?i)\\bfhd\\b").containsMatchIn(text) -> 1080
            Regex("(?i)\\bhd\\b").containsMatchIn(text) -> 720
            else -> null
        }
    }

    private data class EpisodeRoute(val slug: String, val episode: Int)
    private enum class ContextKind { WATCH, DOWNLOAD }

    private fun isDownloadPage(url: String): Boolean =
        isSiteUrl(url) && pathSegments(url).lastOrNull() == "download"

    private fun episodeNumberFromContext(
        element: Element?,
        sourceUrl: String,
        contextText: String? = null,
    ): Int? {
        var current = element
        var depth = 0
        while (current != null && depth < 6) {
            for (attribute in listOf("data-episode", "data-episode-number", "data-ep")) {
                val value = normalizeDigits(current.attr(attribute)).trim()
                value.toIntOrNull()?.takeIf { it in 0..9999 }?.let { return it }
            }
            episodeNumberFromText(current.text())?.let { return it }
            episodeNumberFromText(current.id() + " " + current.className())?.let { return it }
            current = current.parent()
            depth++
        }
        episodeNumberFromText(contextText.orEmpty())?.let { return it }
        return episodeNumberFromUrl(sourceUrl)
    }

    private fun episodeNumberFromText(text: String): Int? {
        val normalized = normalizeDigits(text)
        val match = Regex(
            "(?i)(?:الحلقة|الحلقه|حلقة|حلقه|episode|ep\\.?)\\s*[:：#-]?\\s*([0-9]{1,4})(?![0-9])",
        ).find(normalized)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 0..9999 }
    }

    private fun episodeNumberFromUrl(rawUrl: String): Int? {
        val absolute = absoluteUrl(rawUrl, SITE_URL) ?: return null
        episodeRoute(absolute, absolute)?.episode?.let { return it }
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return null
        val path = normalizeDigits(uri.path.orEmpty())
        val pathPatterns = listOf(
            Regex("(?i)/watch/[^/]+/([0-9]{1,4})(?:/|$)"),
            Regex("(?i)/(?:episode|ep)[-_/]([0-9]{1,4})(?:/|\\.|$)"),
            Regex("(?i)/(?:episode|ep)/[^/]+/([0-9]{1,4})(?:/|$)"),
        )
        for (pattern in pathPatterns) {
            pattern.find(path)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        }
        val query = normalizeDigits(uri.rawQuery.orEmpty())
        return Regex("(?i)(?:^|&)(?:episode|ep)(?:_number)?=([0-9]{1,4})(?:&|$)")
            .find(query)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun normalizeDigits(value: String): String = buildString(value.length) {
        value.forEach { char ->
            when (char) {
                in '٠'..'٩' -> append(('0'.code + char.code - '٠'.code).toChar())
                in '۰'..'۹' -> append(('0'.code + char.code - '۰'.code).toChar())
                else -> append(char)
            }
        }
    }

    private fun episodeRoute(rawUrl: String, baseUrl: String): EpisodeRoute? {
        val absolute = absoluteUrl(rawUrl, baseUrl) ?: return null
        if (!isSiteUrl(absolute)) return null
        val parts = pathSegments(absolute)
        if (parts.size != 3 || parts[0] != "watch" || !episodeNumberRegex.matches(parts[2])) return null
        return EpisodeRoute(parts[1], parts[2].toIntOrNull() ?: return null)
    }

    private fun parseEpisodes(document: org.jsoup.nodes.Document, baseUrl: String, slug: String): List<AnimeBlkomEpisode> {
        val episodes = LinkedHashMap<String, AnimeBlkomEpisode>()
        for (anchor in document.select("a[href]")) {
            val url = absoluteUrl(anchor.attr("href"), baseUrl) ?: continue
            val route = episodeRoute(url, baseUrl) ?: continue
            if (!route.slug.equals(slug, ignoreCase = true)) continue
            val label = cleanEpisodeLabel(anchor.text(), route.episode)
            episodes[url] = AnimeBlkomEpisode(url, label, route.episode)
        }
        return episodes.values.sortedWith(
            compareBy<AnimeBlkomEpisode> { it.number ?: Int.MAX_VALUE }
                .thenBy { it.url },
        )
    }

    private fun catalogTitle(anchor: Element, card: Element): String {
        val heading = sequenceOf(
            anchor.selectFirst("h2, h3, h4, .anime-title, .movie-title, .title, .name"),
            card.selectFirst("h2, h3, h4, .anime-title, .movie-title, .title, .name"),
        ).filterNotNull().map { it.text().trim() }.firstOrNull(String::isNotBlank)
        val imageAlt = card.selectFirst("img[alt]")?.attr("alt")
            ?: anchor.selectFirst("img[alt]")?.attr("alt")
        return sequenceOf(
            heading,
            anchor.attr("title"),
            imageAlt,
            anchor.text(),
        ).filterNotNull()
            .map(::cleanTitle)
            .firstOrNull(::isUsableTitle)
            .orEmpty()
    }

    private fun homeTitle(anchor: Element, card: Element): String {
        val heading = card.selectFirst("h2, h3, h4, .anime-title, .title, .name")?.text()
        val alt = card.selectFirst("img[alt]")?.attr("alt")
            ?: anchor.selectFirst("img[alt]")?.attr("alt")
        return sequenceOf(heading, alt, anchor.attr("title"), anchor.text())
            .filterNotNull()
            .map { value ->
                value.replace(Regex("(?i)\\s*(?:الحلقة|الحلقه|episode|ep\\.?)\\s*[:：#-]?\\s*[0-9٠-٩۰-۹]+.*$"), "")
                    .replace(Regex("(?i)\\s*(?:الجزء|part)\\s*[:：#-]?\\s*[0-9٠-٩۰-۹]+.*$"), "")
                    .let(::cleanTitle)
            }
            .firstOrNull(::isUsableTitle)
            .orEmpty()
    }

    private fun isUsableTitle(title: String): Boolean =
        title.isNotBlank() && !isPlaceholderTitle(title)

    private fun isPlaceholderTitle(raw: String): Boolean {
        val normalized = cleanTitle(raw)
            .lowercase(Locale.ROOT)
            .replace(Regex("[\\u064B-\\u065F\\u0670ـ]"), "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .filter(Char::isLetterOrDigit)
        return placeholderTitleLabels.any(normalized::contains)
    }

    private fun fallbackTitleFromSlug(slug: String): String = slug
        .replace(Regex("[-_]+"), " ")
        .trim()
        .split(Regex("\\s+"))
        .filter(String::isNotBlank)
        .joinToString(" ") { word -> word.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() } }

    private val placeholderTitleLabels = setOf(
        "التفاصيل",
        "تفاصيلالانمي",
        "تفاصيلانمي",
        "animedetails",
        "detailsofanime",
        "detailsanime",
        "details",
        "detail",
        "moredetails",
        "viewdetails",
        "showdetails",
    )

    private fun cleanTitle(raw: String): String = Parser.unescapeEntities(raw, false)
        .replace(Regex("(?i)\\s*\\((?:anime|movie|ova|ona|special)\\)\\s*$"), "")
        .replace(Regex("(?i)\\s*poster\\s*$"), "")
        .replace(Regex("(?i)\\s*[-–|]\\s*(?:أنمي بالكوم|animeblkom|blkom).*$"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun cleanEpisodeLabel(raw: String, episode: Int): String {
        val clean = Parser.unescapeEntities(raw, false).replace(Regex("\\s+"), " ").trim()
        return clean.takeIf { it.isNotBlank() && it.length <= 100 }
            ?: "الحلقة $episode"
    }

    private fun imageUrl(element: Element?, baseUrl: String): String? {
        if (element == null) return null
        val image = if (element.tagName().equals("img", ignoreCase = true)) element else element.selectFirst("img")
        if (image != null) {
            for (attribute in listOf("data-src", "data-original", "data-lazy-src", "src")) {
                absoluteUrl(image.attr(attribute), baseUrl)?.let { url ->
                    if (!isClearlyNonMediaAsset(url) || url.contains("/uploads/")) return url
                }
            }
            val srcset = image.attr("srcset").substringBefore(',').substringBefore(' ').trim()
            absoluteUrl(srcset, baseUrl)?.let { return it }
        }
        return null
    }

    private fun findScore(text: String): Double? {
        val match = Regex("(?<![0-9])(?:10(?:[.,][0-9]{1,2})?|[0-9](?:[.,][0-9]{1,2})?)(?![0-9])")
            .find(text) ?: return null
        return match.value.replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.0..10.0 }
    }

    private fun findScoreNearTitle(document: org.jsoup.nodes.Document): Double? {
        val heading = document.selectFirst("h1") ?: return null
        return heading.parent()?.let { findScore(it.text()) }
            ?: heading.nextElementSibling()?.let { findScore(it.text()) }
    }

    private fun qualityHint(element: Element): String? {
        val text = sequenceOf(
            element.attr("data-quality"),
            element.attr("quality"),
            element.selectFirst(".quality, .resolution, [data-quality]")?.text(),
            element.text().take(100),
        ).filterNotNull().firstOrNull { qualityRegex.containsMatchIn(it) }
        return qualityHintFromText(text.orEmpty())
    }

    private fun qualityHintFromText(text: String): String? =
        qualityRegex.find(text)?.value?.replace(Regex("\\s+"), "")?.lowercase(Locale.ROOT)
            ?: when {
                Regex("(?i)\\b4k\\b|\\b2160\\b").containsMatchIn(text) -> "2160p"
                Regex("(?i)\\bfhd\\b").containsMatchIn(text) -> "1080p"
                Regex("(?i)\\bhd\\b").containsMatchIn(text) -> "720p"
                else -> null
            }

    private fun sourceLabel(element: Element): String {
        val nested = element.selectFirst(".server-name, .server-title, .server, [data-server-name]")
        return sequenceOf(
            element.attr("data-server-name"),
            element.attr("data-name"),
            element.attr("title"),
            nested?.attr("data-server-name"),
            nested?.text(),
            element.text(),
        ).filterNotNull().map { it.replace(Regex("\\s+"), " ").trim() }
            .firstOrNull { it.isNotBlank() && it.length <= 80 }
            .orEmpty()
    }

    private fun contextKind(element: Element): ContextKind? {
        var current: Element? = element
        repeat(6) {
            val node = current ?: return null
            val identity = (node.id() + " " + node.className() + " " + node.attr("data-section"))
                .lowercase(Locale.ROOT)
            when {
                identity.contains("download") || identity.contains("تحميل") -> return ContextKind.DOWNLOAD
                identity.contains("server") || identity.contains("player") || identity.contains("watch") ||
                    identity.contains("video") || identity.contains("مشاهدة") -> return ContextKind.WATCH
            }
            current = node.parent()
        }
        return null
    }

    private fun isDownloadContext(element: Element): Boolean = contextKind(element) == ContextKind.DOWNLOAD

    private fun extractUrls(rawText: String): List<String> {
        val decoded = decodeUrlText(rawText)
        return mediaUrlRegex.findAll(decoded)
            .map { it.value.trimEnd('.', ',', ';', ':', ')', ']', '}', '\\') }
            .filter(String::isNotBlank)
            .distinct()
            .toList()
    }

    private fun decodeUrlText(raw: String): String = Parser.unescapeEntities(raw, false)
        .replace(Regex("""\\+/"""), "/")
        .replace("\\u0026", "&", ignoreCase = true)
        .replace("\\x26", "&", ignoreCase = true)
        .replace("\\u003d", "=", ignoreCase = true)
        .replace("\\u003f", "?", ignoreCase = true)
        .replace("\\u003a", ":", ignoreCase = true)
        .replace("\\u002f", "/", ignoreCase = true)

    private fun isClearlyNonMediaAsset(url: String): Boolean {
        val path = runCatching { URI(url).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        return listOf(
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico", ".css", ".js", ".woff", ".woff2",
        ).any(path::endsWith)
    }

    private fun isNonPlayableYoutubeChannel(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        if (host !in setOf("youtube.com", "www.youtube.com", "m.youtube.com")) return false
        val firstPathSegment = uri.path.orEmpty().trim('/').substringBefore('/').lowercase(Locale.ROOT)
        return firstPathSegment in setOf("c", "channel", "user") || firstPathSegment.startsWith("@")
    }

    private fun pathSegments(url: String): List<String> =
        runCatching { URI(url).path.orEmpty() }
            .getOrDefault("")
            .split('/')
            .filter(String::isNotBlank)
            .map { it.lowercase(Locale.ROOT) }
}
