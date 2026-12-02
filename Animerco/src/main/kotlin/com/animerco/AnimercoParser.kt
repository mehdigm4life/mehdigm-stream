package com.animerco

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URL
import java.net.URI
import java.util.Locale

/** Pure parsing helpers for the public DooPlay-style pages used by Animerco. */
internal object AnimercoParser {
    private const val SITE_HOST = "jet.animerco.org"

    enum class PageKind { ANIME, SEASON, EPISODE, MOVIE, UNKNOWN }

    data class CatalogCard(
        val title: String,
        val url: String,
        val poster: String?,
        val kind: PageKind,
        val year: Int?,
    )

    data class SeasonRef(val title: String, val url: String, val number: Int)

    data class EpisodeRef(
        val title: String,
        val url: String,
        val number: Int,
        val season: Int,
        val poster: String?,
    )

    data class PlayerOption(
        val postId: String,
        val number: String,
        val type: String,
        val nonce: String,
        val name: String,
        val quality: Int?,
        val directUrl: String?,
    )

    data class PlayerTarget(
        val url: String,
        val quality: Int? = null,
        val qualityLabel: String? = null,
    )

    data class DownloadOption(
        val url: String,
        val server: String,
        val qualityLabel: String,
        val language: String,
    ) {
        val label: String
            get() = listOf(server, qualityLabel, language)
                .filter(String::isNotBlank)
                .distinct()
                .joinToString(" · ")
                .ifBlank { "تحميل" }

        val quality: Int? get() = qualityFromText(qualityLabel)
    }

    data class Metadata(
        val title: String,
        val poster: String?,
        val plot: String?,
        val year: Int?,
        val tags: List<String>,
        val status: String?,
        val score: Double?,
    )

    fun pageKind(url: String): PageKind {
        val uri = runCatching { URI(url) }.getOrNull() ?: return PageKind.UNKNOWN
        val host = uri.host?.lowercase(Locale.ROOT)
        if (host != SITE_HOST && host != "www.$SITE_HOST") return PageKind.UNKNOWN
        val path = uri.path.orEmpty()
        return when (path.trim('/').substringBefore('/').lowercase(Locale.ROOT)) {
            "animes" -> PageKind.ANIME
            "seasons" -> PageKind.SEASON
            "episodes" -> PageKind.EPISODE
            "movies" -> PageKind.MOVIE
            else -> PageKind.UNKNOWN
        }
    }

    fun absoluteUrl(raw: String?, baseUrl: String): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.startsWith("#") || value.startsWith("javascript:", ignoreCase = true)) return null
        val unescaped = Parser.unescapeEntities(value, true).trim()
        if (unescaped.startsWith("//")) {
            val scheme = runCatching { URI(baseUrl).scheme }.getOrNull() ?: "https"
            return "$scheme:$unescaped"
        }
        if (unescaped.startsWith("http://", true) || unescaped.startsWith("https://", true)) return unescaped
        return runCatching { URL(URL(baseUrl), unescaped).toExternalForm() }.getOrNull()
    }

    /** Resolve the real cover from common lazy-image, srcset, and CSS-background conventions. */
    fun imageUrl(root: Element?, baseUrl: String): String? {
        if (root == null) return null
        val candidates = LinkedHashSet<Element>()
        candidates.addAll(
            root.select(
                "img, picture source, [style*=background], [data-srcset], [data-lazy-srcset], " +
                    "[data-original-srcset], [data-src], [data-lazy-src], [data-original], [data-original-src], " +
                    "[data-image], [data-image-url], [data-poster], [data-thumb], [data-bg], [data-background], " +
                    "[data-background-image], [data-thumb-url], " +
                    "[data-cover], [data-poster-url], [data-flickity-lazyload]",
            ),
        )
        candidates.add(root)

        for (element in candidates) {
            val alt = element.attr("alt").trim()
            if (alt.equals("logo", ignoreCase = true) || alt == "لوجو") continue

            sequenceOf("data-srcset", "data-lazy-srcset", "data-original-srcset", "srcset")
                .mapNotNull { bestSrcsetUrl(element.attr(it)) }
                .mapNotNull { usableImageUrl(it, baseUrl) }
                .firstOrNull()
                ?.let { return it }

            for (attribute in IMAGE_URL_ATTRIBUTES) {
                val raw = element.attr(attribute)
                val imageValue = BACKGROUND_URL.find(raw)?.groupValues?.get(1) ?: raw
                val url = usableImageUrl(imageValue, baseUrl)
                if (url != null) return url
            }

            BACKGROUND_URL.findAll(element.attr("style")).forEach { match ->
                usableImageUrl(match.groupValues[1], baseUrl)?.let { return it }
            }
        }
        return null
    }

    private fun usableImageUrl(raw: String?, baseUrl: String): String? {
        val url = absoluteUrl(raw, baseUrl) ?: return null
        if (url.startsWith("data:", ignoreCase = true) || url.startsWith("blob:", ignoreCase = true) ||
            url.startsWith("about:", ignoreCase = true)
        ) return null
        val path = runCatching { URI(url).path.orEmpty() }.getOrDefault(url).lowercase(Locale.ROOT)
        val decodedPath = runCatching { URI(url).rawPath.orEmpty() }.getOrDefault(path)
        if (PLACEHOLDER_IMAGE.containsMatchIn(path) || PLACEHOLDER_IMAGE.containsMatchIn(decodedPath)) return null
        return url
    }

    private fun bestSrcsetUrl(srcset: String): String? = srcset.split(',')
        .mapNotNull { candidate ->
            val tokens = candidate.trim().split(Regex("\\s+"))
            val url = tokens.firstOrNull()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val size = tokens.getOrNull(1)?.removeSuffix("w")?.toDoubleOrNull()
                ?: tokens.getOrNull(1)?.removeSuffix("x")?.toDoubleOrNull()
                ?: 0.0
            url to size
        }
        .maxByOrNull { it.second }
        ?.first

    fun parseCatalogCards(document: Document, baseUrl: String): List<CatalogCard> {
        val selected = LinkedHashMap<String, Pair<Int, CatalogCard>>()
        for (anchor in document.select("a[href]")) {
            val href = anchor.attr("href")
            val url = absoluteUrl(href, baseUrl) ?: continue
            val kind = pageKind(url)
            if (kind == PageKind.UNKNOWN || !isContentDetailUrl(url) || isPaginationAnchor(anchor)) continue

            val cardRoot = anchor.closest(
                "article, .item, .media-block, .poster, .episode, .video, .card, .film-poster, .movie-poster, .anime-card",
            )
            val heading = anchor.selectFirst("h1, h2, h3, h4, .title, .name")
                ?: cardRoot?.selectFirst("h1, h2, h3, h4, .title, .name")
            val title = sequenceOf(
                anchor.attr("title"),
                heading?.text().orEmpty(),
                anchor.text(),
                cardRoot?.text().orEmpty(),
            ).map(::cleanText).firstOrNull { it.isNotBlank() }
                ?.takeUnless(::isNavigationLabel)
                ?: continue

            val poster = imageUrl(anchor, baseUrl) ?: imageUrl(cardRoot, baseUrl)

            val textForYear = listOf(title, anchor.text(), cardRoot?.text().orEmpty()).joinToString(" ")
            val year = YEAR.find(textForYear)?.value?.toIntOrNull()
            val rank = (if (anchor.attr("title").isNotBlank()) 2 else 0) +
                (if (poster != null) 4 else 0) +
                (if (heading != null) 2 else 0) +
                (if (anchor.text().isNotBlank()) 1 else 0)
            val card = CatalogCard(title, url, poster, kind, year)
            val old = selected[url]
            if (old == null || rank > old.first) selected[url] = rank to card
        }
        return selected.values.map { it.second }
    }

    fun parseMetadata(document: Document, fallbackTitle: String): Metadata {
        val pageTitle = document.selectFirst("h1")?.text()?.let(::cleanText)
            .orEmpty()
            .ifBlank {
                cleanText(document.selectFirst("meta[property=og:title]")?.attr("content")
                    .orEmpty().substringBefore(" - Animerco"))
            }
            .ifBlank { cleanText(document.title().substringBefore(" - ")) }
            .ifBlank { fallbackTitle }

        val baseUrl = document.baseUri().ifBlank { "https://$SITE_HOST/" }
        val poster = sequenceOf(
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("meta[name=twitter:image]")?.attr("content"),
        ).mapNotNull { usableImageUrl(it, baseUrl) }.firstOrNull()
            ?: sequenceOf(
                document.selectFirst("a.poster"),
                document.selectFirst(".poster"),
                document.selectFirst(".film-poster, .movie-poster, .anime-poster"),
                document.selectFirst("img.wp-post-image"),
            ).mapNotNull { imageUrl(it, baseUrl) }.firstOrNull()

        val plot = sequenceOf(
            document.selectFirst("meta[property=og:description]")?.attr("content"),
            document.selectFirst("div.media-story p")?.text(),
            document.selectFirst(".wp-content p")?.text(),
            document.selectFirst(".description, .story, .overview")?.text(),
        ).filterNotNull().map(::cleanText).firstOrNull { it.isNotBlank() }

        val tags = document.select("nav.Nvgnrs a, .genres a, .genre a, ul.media-info li:contains(النوع) a")
            .map { cleanText(it.text()) }
            .filter(String::isNotBlank)
            .distinct()

        val status = document.select("ul.episodes-lists span.badge, .media-info .badge, .status")
            .eachText()
            .map(::cleanText)
            .firstOrNull { it.contains("مكتمل") || it.contains("يعرض الأن") || it.contains("يعرض الآن") }

        val scoreText = sequenceOf(
            document.selectFirst(".media-rating .score")?.text(),
            document.selectFirst("[itemprop=ratingValue]")?.attr("content"),
        ).firstOrNull { !it.isNullOrBlank() }
        val score = scoreText?.let { SCORE.find(it)?.value?.toDoubleOrNull() }
            ?.takeIf { it in 0.0..10.0 }
        val year = YEAR.find(document.text())?.value?.toIntOrNull()

        return Metadata(pageTitle, poster, plot, year, tags, status, score)
    }

    fun parseSeasonRefs(document: Document, baseUrl: String): List<SeasonRef> {
        val seen = HashSet<String>()
        return document.select("a[href*='/seasons/']")
            .mapNotNull { anchor ->
                val url = absoluteUrl(anchor.attr("href"), baseUrl) ?: return@mapNotNull null
                if (pageKind(url) != PageKind.SEASON || !isContentDetailUrl(url) || isPaginationAnchor(anchor)) {
                    return@mapNotNull null
                }
                val title = cleanText(anchor.attr("title").ifBlank { anchor.text() })
                    .ifBlank { url.substringAfterLast('/', "Season") }
                if (isNavigationLabel(title) || !seen.add(url)) return@mapNotNull null
                val number = seasonNumber("$title ${anchor.parent()?.text().orEmpty()}") ?: (seen.size)
                SeasonRef(title, url, number)
            }
            .sortedBy { it.number }
    }

    fun parseEpisodes(document: Document, baseUrl: String, seasonNumber: Int): List<EpisodeRef> {
        val listContainers = document.select(
            ".episodes-lists, .episodes-list, .episode-list, .season-episodes, .episodes-container, " +
                ".episode-container, #episodes-list, [data-episodes-list]",
        )
        val anchors = LinkedHashSet<Element>()
        if (listContainers.isNotEmpty()) {
            listContainers.forEach { container ->
                anchors.addAll(container.select("a[href*='/episodes/']"))
            }
        } else {
            // Fail closed instead of scraping every episode link in a page's recommendations,
            // footer, or neighboring seasons when the dedicated list markup changes.
            document.select(
                "main a[href*='/episodes/'], #content a[href*='/episodes/'], .content a[href*='/episodes/']",
            ).filter { anchor ->
                anchor.closest("li, article, .item, .episode, .episode-item, .episode-card, .card") != null
            }.forEach(anchors::add)
        }

        val expectedSeriesSlug = seriesSlugForPage(baseUrl)
        val expectedSeasonNumber = if (pageKind(baseUrl) == PageKind.SEASON) {
            AnimercoParser.seasonNumber(baseUrl)
        } else {
            null
        }
        val selected = LinkedHashMap<String, Pair<Int, EpisodeRef>>()
        for (anchor in anchors) {
            val url = absoluteUrl(anchor.attr("href"), baseUrl) ?: continue
            if (pageKind(url) != PageKind.EPISODE || !isContentDetailUrl(url) || isPaginationAnchor(anchor)) continue
            if (expectedSeriesSlug != null && !episodeBelongsToSeries(url, expectedSeriesSlug)) continue

            val label = sequenceOf(
                anchor.selectFirst("h3")?.text(),
                anchor.selectFirst(".title, .episode-title, span")?.text(),
                anchor.attr("title"),
                anchor.text(),
            ).filterNotNull().map(::cleanText).firstOrNull { it.isNotBlank() }.orEmpty()
            if (isEpisodeListLabel(label)) continue

            val cardRoot = anchor.closest(
                "li, article, .item, .episode, .episode-item, .episode-card, .card, .poster",
            )
            val parsedNumber = episodeNumber("$label ${anchor.attr("title")} $url")
                ?: episodeNumberFromElement(anchor)
                ?: cardRoot?.let { episodeNumberFromElement(it) }
                ?: continue
            val explicitSeasonNumber = AnimercoParser.seasonNumber("$label ${anchor.attr("title")} $url")
            if (expectedSeasonNumber != null && explicitSeasonNumber != null &&
                explicitSeasonNumber != expectedSeasonNumber
            ) continue

            val title = label.ifBlank { "الحلقة $parsedNumber" }
            val poster = episodePosterUrl(cardRoot, anchor, baseUrl)
            val episode = EpisodeRef(title, url, parsedNumber, seasonNumber, poster)
            val rank = 4 + (if (label.isNotBlank()) 2 else 0) + (if (poster != null) 1 else 0)
            val urlKey = url.substringBefore('#')
            val old = selected[urlKey]
            if (old == null || rank > old.first) selected[urlKey] = rank to episode
        }
        return selected.values.map { it.second }.sortedBy { it.number }
    }

    private fun seriesSlugForPage(pageUrl: String): String? {
        val kind = pageKind(pageUrl)
        if (kind != PageKind.ANIME && kind != PageKind.SEASON) return null
        val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return null
        val segments = uri.path.orEmpty().trim('/').split('/').filter(String::isNotBlank)
        val section = if (kind == PageKind.SEASON) "seasons" else "animes"
        val sectionIndex = segments.indexOfFirst { it.equals(section, ignoreCase = true) }
        val slug = segments.getOrNull(sectionIndex + 1)?.lowercase(Locale.ROOT) ?: return null
        val seriesSlug = if (kind == PageKind.SEASON) {
            slug.replace(Regex("(?i)(?:-|_)(?:season|الموسم)(?:-|_)?[0-9٠-٩۰-۹]+$"), "")
        } else {
            slug
        }
        return seriesSlug.takeIf(String::isNotBlank)
    }

    private fun episodeBelongsToSeries(episodeUrl: String, seriesSlug: String): Boolean {
        val pathSegments = runCatching { URI(episodeUrl).path.orEmpty().trim('/').split('/') }.getOrNull()
            ?: return false
        val episodeSlug = pathSegments.getOrNull(1)?.lowercase(Locale.ROOT) ?: return false
        return episodeSlug == seriesSlug || episodeSlug.startsWith("$seriesSlug-") ||
            episodeSlug.startsWith("${seriesSlug}_")
    }

    /** Only inspect image-bearing elements inside one episode card; a link's data-url is not a poster. */
    private fun episodePosterUrl(cardRoot: Element?, anchor: Element, baseUrl: String): String? {
        val scopes = listOfNotNull(cardRoot, anchor).distinct()
        for (scope in scopes) {
            val candidates = LinkedHashSet<Element>()
            if (isEpisodeImageElement(scope)) candidates.add(scope)
            candidates.addAll(scope.select(EPISODE_IMAGE_SELECTOR))
            for (candidate in candidates) {
                imageUrl(candidate, baseUrl)?.let { return it }
            }
        }
        return null
    }

    private fun isEpisodeImageElement(element: Element): Boolean =
        element.normalName() == "img" || element.normalName() == "source" ||
            (element.hasAttr("style") && BACKGROUND_URL.containsMatchIn(element.attr("style"))) ||
            EPISODE_IMAGE_ATTRIBUTES.any(element::hasAttr)

    /** Returns the next same-resource archive page, never a neighboring title or episode. */
    fun nextPageUrl(document: Document, baseUrl: String): String? {
        val currentKind = pageKind(baseUrl)
        if (currentKind == PageKind.UNKNOWN) return null
        val rawHref = document.selectFirst(
            "a[rel~=next][href], .pagination a.next[href], .nav-links a.next[href], " +
                ".page-numbers.next[href], a.nextpostslink[href]",
        )?.attr("href") ?: return null
        val nextUrl = absoluteUrl(rawHref, baseUrl) ?: return null
        if (pageKind(nextUrl) != currentKind) return null

        fun pageRoot(url: String): String = runCatching {
            URI(url).path.orEmpty().trimEnd('/')
                .replace(Regex("/page/\\d+$"), "")
        }.getOrDefault("")
        if (pageRoot(nextUrl) != pageRoot(baseUrl)) return null
        return nextUrl
    }

    fun parsePlayerOptions(document: Document, defaultType: String): List<PlayerOption> {
        val options = LinkedHashMap<String, PlayerOption>()
        // Do not rely solely on DooPlay's historical classes: Animerco's current server tabs
        // can be plain buttons with data-nume, outside #playeroptions or .server-list.
        val selector = "ul.server-list > li > a, li.dooplay_player_option, a.dooplay_player_option, " +
            ".dooplay_player_option, #playeroptions li, #playeroptions [data-nume], [data-nume], " +
            "[data-server-index], [data-player-index], .player-options li, .server-list li, " +
            ".server-tabs li, .servers li, [data-post][data-nume], " +
            "#playeroptions [onclick], .player-options [onclick], .server-list [onclick], " +
            ".server-tabs [onclick], .servers [onclick], " +
            "#playeroptions [data-embed-url], " +
            "#playeroptions [data-url], #playeroptions [data-src], #playeroptions [data-link], " +
            "#playeroptions [data-player-url], #playeroptions [data-server-url], " +
            ".player-options [data-embed-url], .player-options [data-link], .player-options [data-player-url], " +
            ".server-list [data-embed-url], .server-list [data-url], .server-list [data-src], " +
            ".server-list [data-link], .server-list [data-player-url], .server-tabs [data-link], " +
            ".server-tabs [data-player-url], .servers [data-link], .servers [data-player-url], " +
            "[data-nume][data-link], [data-nume][data-player-url], " +
            "#player iframe[src], #player iframe[data-src], #playeroptions iframe[src], " +
            "#playeroptions iframe[data-src], .player-container iframe[src], .video-player iframe[src], " +
            ".player-embed iframe[src], [data-embed-url][data-server]"
        val inlineScripts = document.select("script:not([src])")
            .joinToString("\n") { it.data().ifBlank { it.html() } }
        val pagePostId = document.select("[data-post], [data-post-id], [data-post_id]")
            .asSequence()
            .mapNotNull { element ->
                sequenceOf("data-post", "data-post-id", "data-post_id")
                    .map { element.attr(it).trim() }
                    .firstOrNull { it.matches(Regex("\\d+")) }
            }
            .firstOrNull()
            ?: POST_ID_FROM_BODY_CLASS.find(document.body()?.className().orEmpty())?.groupValues?.getOrNull(1)
            ?: PLAYER_POST_ID.find(inlineScripts)?.groupValues?.getOrNull(1)
            ?: ""
        val pageNonce = document.select("[data-nonce], [data-security], [data-token]")
            .asSequence()
            .mapNotNull { element ->
                sequenceOf("data-nonce", "data-security", "data-token")
                    .map { element.attr(it).trim() }
                    .firstOrNull(String::isNotBlank)
            }
            .firstOrNull()
            ?: PLAYER_NONCE.find(inlineScripts)?.groupValues?.getOrNull(1)
            ?: ""

        for (element in document.select(selector)) {
            val nestedControl = element.selectFirst(
                "[data-post], [data-nume], [data-nonce], [data-security], [data-embed-url], [data-player-url], " +
                    "[data-server-url], [data-link], [data-url], [data-src], [data-embed], [data-player], " +
                    "iframe[src], iframe[data-src]",
            )
            val directCandidates = listOfNotNull(element, nestedControl, element.closest("li, a, button"), element.parent())
                .distinct()
            val metadataCandidates = (directCandidates + element.parents().toList()).distinct()
            fun attr(name: String): String =
                metadataCandidates.firstNotNullOfOrNull { it.attr(name).takeIf(String::isNotBlank) }.orEmpty()
            fun directAttr(name: String): String =
                directCandidates.firstNotNullOfOrNull { it.attr(name).takeIf(String::isNotBlank) }.orEmpty()

            val postId = attr("data-post").ifBlank { attr("data-post-id") }
                .ifBlank { attr("data-post_id") }.ifBlank { pagePostId }
            val serverHandler = directCandidates.joinToString(" ") { it.attr("onclick") }
            val number = attr("data-nume").ifBlank { attr("data-index") }
                .ifBlank { attr("data-server-index") }.ifBlank { attr("data-player-index") }
                .ifBlank { element.attr("data-id").takeIf { it.matches(Regex("\\d+")) }.orEmpty() }
                .ifBlank { PLAYER_NUMBER_FROM_HANDLER.find(serverHandler)?.groupValues?.getOrNull(1).orEmpty() }
            val rawType = attr("data-type").ifBlank { defaultType }
            // The server controls store their ajax metadata on different ancestors. Older
            // templates may label a TV episode "episode", while DooPlay expects "tv".
            val type = if (defaultType.equals("tv", ignoreCase = true) &&
                rawType.equals("episode", ignoreCase = true)
            ) "tv" else rawType
            // Some Animerco templates expose an expiring /player URL directly on each tab.
            // Read only the control itself (not unrelated player ancestors), never bake a
            // signed URL into the plugin or accidentally copy the active iframe to every tab.
            val directUrl = sequenceOf(
                "data-embed-url", "data-player-url", "data-server-url", "data-url", "data-src", "data-link",
                "data-embed", "data-href", "data-player", "data-file", "data-iframe", "src", "href",
            )
                .mapNotNull { directAttr(it).takeIf(String::isNotBlank) }
                .mapNotNull { absoluteUrl(it, document.baseUri().ifBlank { "https://$SITE_HOST/" }) }
                .firstOrNull()
                ?: sequenceOf(element, nestedControl)
                    .filterNotNull()
                    .mapNotNull { control -> parseEmbedUrl(control.attr("onclick"), document.baseUri()) }
                    .firstOrNull()

            if ((postId.isBlank() || number.isBlank()) && directUrl == null) continue

            val label = sequenceOf(
                element.selectFirst("span.server")?.text(),
                element.selectFirst(".server, .title, .name")?.text(),
                element.attr("title"),
                element.text(),
            ).filterNotNull().map(::cleanText).firstOrNull(String::isNotBlank)
                .orEmpty()
                .ifBlank { "سيرفر ${number.ifBlank { options.size + 1 }}" }
            val qualityText = listOf(
                label,
                element.selectFirst(".quality")?.text().orEmpty(),
                attr("data-quality"),
            ).joinToString(" ")
            val option = PlayerOption(
                postId = postId,
                number = number,
                type = type,
                nonce = attr("data-nonce")
                    .ifBlank { attr("data-security") }
                    .ifBlank { attr("data-token") }
                    .ifBlank { pageNonce },
                name = label,
                quality = qualityFromText(qualityText),
                directUrl = directUrl,
            )
            val key = if (postId.isNotBlank() && number.isNotBlank()) "$postId|$number|$type" else directUrl.orEmpty()
            val old = options[key]
            options[key] = if (old == null) {
                option
            } else {
                old.copy(
                    postId = old.postId.ifBlank { option.postId },
                    number = old.number.ifBlank { option.number },
                    type = old.type.ifBlank { option.type },
                    nonce = old.nonce.ifBlank { option.nonce },
                    name = if (old.name.startsWith("سيرفر ") && !option.name.startsWith("سيرفر ")) option.name else old.name,
                    quality = old.quality ?: option.quality,
                    directUrl = old.directUrl ?: option.directUrl,
                )
            }
        }
        return options.values.toList()
    }

    /** Last-resort page-level player discovery, deliberately scoped to known player containers. */
    fun parseInlinePlayerTargets(document: Document, baseUrl: String): List<PlayerTarget> {
        val containers = document.select(
            "#player, #playeroptions, .player-options, .player-container, .video-player, .player-embed",
        )
        if (containers.isEmpty()) return emptyList()
        val markup = containers.joinToString("\n") { it.outerHtml() }
        return parsePlayerTargetDetails(markup, baseUrl).distinctBy { it.url }
    }

    fun parseDownloadOptions(document: Document, baseUrl: String): List<DownloadOption> {
        val seen = HashSet<String>()
        val anchors = document.select(
            "a[href*='/download/start/'], a[data-href*='/download/start/'], a[data-link*='/download/start/'], " +
                "a[href*='/links/'], a[data-href*='/links/'], a[data-link*='/links/'], " +
                "a.download-link, a[href*='/download/'], a[data-href*='/download/'], a[data-link*='/download/']"
        )
        return anchors.mapNotNull { anchor ->
            val rawUrl = sequenceOf("href", "data-href", "data-link", "data-url", "data-download")
                .mapNotNull { anchor.attr(it).takeIf(String::isNotBlank) }
                .firstOrNull()
            val url = absoluteUrl(rawUrl, baseUrl) ?: return@mapNotNull null
            if (!seen.add(url)) return@mapNotNull null
            val cells = anchor.closest("tr")?.select("td").orEmpty()
            val server = cells.getOrNull(1)?.let { cell ->
                cleanText(cell.text().ifBlank { cell.selectFirst("img")?.attr("alt").orEmpty() })
            }.orEmpty().ifBlank { cleanText(anchor.attr("data-server")) }
            val quality = cells.getOrNull(2)?.let { cleanText(it.text()) }
                .orEmpty().ifBlank { cleanText(anchor.attr("data-quality")) }
            val language = cells.getOrNull(3)?.let { cleanText(it.text()) }
                .orEmpty().ifBlank { cleanText(anchor.attr("data-language")) }
            DownloadOption(
                url = url,
                server = server,
                qualityLabel = quality,
                language = language,
            )
        }
    }

    /** Reads DooPlay's player_ajax response, whether returned as JSON or raw iframe HTML. */
    fun parseEmbedUrl(response: String, baseUrl: String): String? {
        val raw = response.trim()
        if (raw.isBlank()) return null

        val jsonValue = runCatching {
            val objectValue = JSONObject(raw)
            sequenceOf("embed_url", "embedUrl", "url", "src", "embed")
                .mapNotNull { key -> objectValue.optString(key).takeIf { it.isNotBlank() && it != "null" } }
                .firstOrNull()
        }.getOrNull()

        val rawCandidate = jsonValue
            ?: EMBED_VALUE.find(raw)?.groupValues?.getOrNull(1)?.let(::unescapeJsonString)
            ?: raw.removeSurrounding("\"").removeSurrounding("'")
        val normalized = unescapeJsonString(rawCandidate).replace("&amp;", "&")
        val embeddedDocument = Jsoup.parse(normalized, baseUrl)
        val iframeElement = embeddedDocument.selectFirst(
            "iframe[src], iframe[data-src], iframe[data-lazy-src], video[src], video[data-src], source[src], source[data-src]",
        )
        val iframe = iframeElement?.let { element ->
            sequenceOf("src", "data-src", "data-lazy-src")
                .mapNotNull { attribute -> absoluteUrl(element.attr(attribute), baseUrl) }
                .firstOrNull()
        }
        val candidate = iframe?.takeIf(String::isNotBlank)
            ?: normalized.takeIf {
                it.startsWith("http://", true) || it.startsWith("https://", true) ||
                    it.startsWith("//") || it.startsWith('/')
            }
            ?: IFRAME_SRC.find(normalized)?.groupValues?.getOrNull(1)?.let(::unescapeJsonString)
            ?: return null
        return absoluteUrl(candidate, baseUrl)
    }

    /** Extracts the actual provider iframe/media URL from Animerco's signed /player/ pages. */
    fun parsePlayerTargets(html: String, baseUrl: String): List<String> {
        val normalized = html.replace("\\/", "/").replace("&amp;", "&")
        val document = Jsoup.parse(normalized, baseUrl)
        val candidates = LinkedHashSet<String>()

        document.select(
            "iframe[src], iframe[data-src], iframe[data-lazy-src], iframe[data-url], iframe[data-link], " +
                "video[src], video[data-src], video[data-lazy-src], source[src], source[data-src], " +
                "[data-embed-url], [data-player-url], [data-server-url], [data-embed], [data-player], " +
                "[data-link], [data-url], [data-file], [data-iframe]",
        ).forEach { element ->
            for (attribute in listOf(
                "src", "data-src", "data-lazy-src", "data-url", "data-link", "data-embed-url",
                "data-player-url", "data-server-url", "data-embed", "data-player", "data-file", "data-iframe",
            )) {
                absoluteUrl(element.attr(attribute), baseUrl)?.let(candidates::add)
            }
        }

        val scriptText = buildString {
            document.select("script:not([src])").forEach { script ->
                append('\n').append(script.data().ifBlank { script.html() })
            }
            document.select("[onclick], [onload]").forEach { element ->
                append('\n').append(element.attr("onclick")).append(' ').append(element.attr("onload"))
            }
        }
        val configurationText = document.select("[data-config], [data-player-config], [data-settings]")
            .joinToString("\n") { element ->
                listOf("data-config", "data-player-config", "data-settings")
                    .joinToString(" ") { element.attr(it) }
            }
        IFRAME_SRC.findAll(normalized + scriptText + configurationText).forEach { match ->
            absoluteUrl(unescapeJsonString(match.groupValues[1]), baseUrl)?.let(candidates::add)
        }
        PLAYER_URL_VALUE.findAll(scriptText + "\n" + configurationText).forEach { match ->
            absoluteUrl(unescapeJsonString(match.groupValues[1]), baseUrl)?.let(candidates::add)
        }
        REDIRECT_URL.findAll(scriptText).forEach { match ->
            val target = match.groupValues.drop(1).firstOrNull(String::isNotBlank)
            absoluteUrl(target?.let(::unescapeJsonString), baseUrl)?.let(candidates::add)
        }
        parseEmbedUrl(normalized + configurationText, baseUrl)?.let(candidates::add)
        return candidates.toList()
    }

    /**
     * Extract player targets with quality metadata from custom Animerco player pages. The HAR
     * shows the Mirai player publishing signed Vidrco streams in a `data-variants` JSON array;
     * the default `<video src>` is only one quality, so retain every advertised variant.
     */
    fun parsePlayerTargetDetails(html: String, baseUrl: String): List<PlayerTarget> {
        val parsedTargets = parsePlayerTargets(html, baseUrl).map { PlayerTarget(url = it) }
        val document = Jsoup.parse(html.replace("\\/", "/").replace("&amp;", "&"), baseUrl)
        val variants = LinkedHashMap<String, PlayerTarget>()

        for (group in document.select("[data-variants]")) {
            val rawVariants = unescapeJsonString(group.attr("data-variants"))
            val array = runCatching { JSONArray(rawVariants) }.getOrNull() ?: continue
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val rawUrl = sequenceOf("file", "src", "url", "source")
                    .mapNotNull { key -> item.optString(key).takeIf { it.isNotBlank() && it != "null" } }
                    .firstOrNull()
                    ?: continue
                val url = absoluteUrl(unescapeJsonString(rawUrl), baseUrl) ?: continue
                val label = sequenceOf("label", "quality", "name")
                    .mapNotNull { key -> item.optString(key).takeIf { it.isNotBlank() && it != "null" } }
                    .firstOrNull()
                    ?.let(::cleanText)
                val target = PlayerTarget(url, qualityFromText(label.orEmpty()), label)
                val key = "$url|${target.quality ?: label.orEmpty()}"
                if (variants[key] == null) variants[key] = target
            }
        }

        if (variants.isEmpty()) return parsedTargets.distinctBy { it.url }
        val variantUrls = variants.values.mapTo(HashSet<String>()) { it.url }
        return parsedTargets.filterNot { it.url in variantUrls } + variants.values
    }

    /** Finds redirect/embed URLs in the light-weight download interstitial without executing its scripts. */
    fun parseDownloadTargets(html: String, baseUrl: String): List<String> {
        val normalized = html.replace("\\/", "/").replace("&amp;", "&")
        val document = Jsoup.parse(normalized, baseUrl)
        val candidates = LinkedHashSet<String>()

        document.select(
            "iframe[src], iframe[data-src], iframe[data-lazy-src], video[src], video[data-src], " +
                "source[src], source[data-src], meta[http-equiv=refresh], [data-url], [data-href], [data-link], " +
                "[data-player-url], [data-server-url], [data-download], [data-file], form[action], " +
                "a[href*='/download/'], a[href*='/links/'], a[data-href*='/download/'], a[data-href*='/links/']",
        ).forEach { element ->
            if (element.normalName() == "meta") {
                REFRESH_URL.find(element.attr("content"))?.groupValues?.getOrNull(1)
                    ?.let { absoluteUrl(it, baseUrl) }
                    ?.let(candidates::add)
            } else {
                for (attribute in listOf(
                    "src", "data-src", "data-lazy-src", "data-url", "data-href", "data-link", "data-player-url",
                    "data-server-url", "data-download", "data-file", "action",
                )) {
                    absoluteUrl(element.attr(attribute), baseUrl)?.let(candidates::add)
                }
            }
        }

        document.select("a[href]").forEach { anchor ->
            val raw = anchor.attr("href")
            val url = absoluteUrl(raw, baseUrl) ?: return@forEach
            val path = runCatching { URI(url).path.orEmpty() }.getOrDefault(url)
            val label = cleanText(
                listOf(anchor.text(), anchor.attr("title"), anchor.attr("aria-label"), anchor.attr("class"))
                    .joinToString(" "),
            )
            val isContinueLink = listOf("متابعة", "تحميل", "تنزيل", "continue", "download", "get link")
                .any { label.contains(it, ignoreCase = true) }
            if (isContinueLink || path.contains("/download/", ignoreCase = true) ||
                path.contains("/links/", ignoreCase = true) || (isExternalToSite(url) && looksLikeMediaPath(url))
            ) candidates.add(url)
        }

        // Animerco's countdown page stores its destination as Base64(reversed URL) in data-safe.
        document.select("[data-safe]").forEach { element ->
            decodeSafeTarget(element.attr("data-safe"), baseUrl)?.let(candidates::add)
        }

        val scriptText = buildString {
            document.select("script:not([src])").forEach { script ->
                append('\n').append(script.data().ifBlank { script.html() })
            }
            document.select("[onclick], [onload]").forEach { element ->
                append('\n').append(element.attr("onclick")).append(' ').append(element.attr("onload"))
            }
        }
        val configurationText = document.select("[data-config], [data-download-config], [data-settings]")
            .joinToString("\n") { element ->
                listOf("data-config", "data-download-config", "data-settings")
                    .joinToString(" ") { element.attr(it) }
            }
        REDIRECT_URL.findAll(scriptText + configurationText).forEach { match ->
            val target = match.groupValues.drop(1).firstOrNull(String::isNotBlank)
            absoluteUrl(target?.let(::unescapeJsonString), baseUrl)?.let(candidates::add)
        }
        DOWNLOAD_URL_VALUE.findAll(scriptText + configurationText).forEach { match ->
            val target = absoluteUrl(unescapeJsonString(match.groupValues[1]), baseUrl) ?: return@forEach
            if (isExternalToSite(target) || isDownloadPath(target) || looksLikeMediaPath(target)) {
                candidates.add(target)
            }
        }
        return candidates.toList()
    }

    private fun decodeSafeTarget(encodedValue: String, baseUrl: String): String? {
        val encoded = encodedValue.filterNot { it.isWhitespace() }
        if (encoded.isEmpty() || encoded.length > 8192) return null

        val firstPadding = encoded.indexOf('=')
        val payload = if (firstPadding >= 0) encoded.substring(0, firstPadding) else encoded
        val padding = encoded.length - payload.length
        if (firstPadding >= 0 && encoded.substring(firstPadding).any { it != '=' }) return null
        if (padding > 2 || (padding > 0 && encoded.length % 4 != 0)) return null
        if (payload.length % 4 == 1) return null
        if ((padding == 1 && payload.length % 4 != 3) || (padding == 2 && payload.length % 4 != 2)) return null

        val decoded = decodeBase64Payload(payload) ?: return null
        val candidate = String(decoded, Charsets.UTF_8).reversed().trim()
        if (!candidate.startsWith("http://", ignoreCase = true) &&
            !candidate.startsWith("https://", ignoreCase = true)
        ) return null

        val target = absoluteUrl(candidate, baseUrl) ?: return null
        val uri = runCatching { URI(target) }.getOrNull() ?: return null
        if ((!uri.scheme.equals("http", ignoreCase = true) &&
                !uri.scheme.equals("https", ignoreCase = true)) || uri.host.isNullOrBlank()
        ) return null
        return target
    }

    private fun decodeBase64Payload(payload: String): ByteArray? {
        val output = ByteArray(payload.length * 3 / 4 + 3)
        var outputIndex = 0
        var accumulator = 0
        var bitCount = 0

        for (character in payload) {
            val digit = when (character) {
                in 'A'..'Z' -> character.code - 'A'.code
                in 'a'..'z' -> character.code - 'a'.code + 26
                in '0'..'9' -> character.code - '0'.code + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> return null
            }
            accumulator = (accumulator shl 6) or digit
            bitCount += 6
            if (bitCount >= 8) {
                bitCount -= 8
                output[outputIndex++] = (accumulator shr bitCount).toByte()
                accumulator = if (bitCount == 0) 0 else accumulator and ((1 shl bitCount) - 1)
            }
        }

        if (bitCount == 6 || accumulator != 0) return null
        return output.copyOf(outputIndex)
    }

    fun qualityFromText(text: String): Int? {
        val value = text.uppercase(Locale.ROOT)
        return when {
            "2160" in value || "4K" in value || "UHD" in value -> 2160
            "1440" in value -> 1440
            "1080" in value || Regex("""\bFHD\b""").containsMatchIn(value) -> 1080
            "720" in value || Regex("""\bHD\b""").containsMatchIn(value) -> 720
            "480" in value || Regex("""\bSD\b""").containsMatchIn(value) -> 480
            "360" in value -> 360
            else -> null
        }
    }

    fun seasonNumber(value: String): Int? = SEASON_NUMBER.find(asciiDigits(value))?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun episodeNumber(value: String): Int? {
        val ascii = asciiDigits(value)
        return EPISODE_NUMBER.find(ascii)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
            ?: SLUG_EPISODE_NUMBER.find(ascii)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun episodeNumberFromElement(element: Element): Int? =
        sequenceOf("data-episode", "data-episode-number", "data-number")
            .mapNotNull { attribute -> asciiDigits(element.attr(attribute)).toIntOrNull()?.takeIf { it > 0 } }
            .firstOrNull()

    private fun isEpisodeListLabel(value: String): Boolean {
        val label = cleanText(value).lowercase(Locale.ROOT)
        return isNavigationLabel(label) || label.contains("قائمة الحلقات")
    }

    /** A catalog card must point to one content slug, not an archive, taxonomy, or page-number URL. */
    private fun isContentDetailUrl(url: String): Boolean {
        val kind = pageKind(url)
        if (kind == PageKind.UNKNOWN) return false
        val segments = runCatching {
            URI(url).path.orEmpty().trim('/').split('/').filter(String::isNotBlank)
        }.getOrNull() ?: return false
        if (segments.size != 2) return false
        val slug = segments[1].lowercase(Locale.ROOT)
        return slug.toIntOrNull() == null && slug !in setOf(
            "page", "category", "categories", "genre", "genres", "tag", "tags", "archive",
        )
    }

    private fun isPaginationAnchor(anchor: Element): Boolean {
        if (anchor.closest(".pagination, .page-numbers, .nav-links, .wp-pagenavi") != null) return true
        return anchor.attr("rel").split(Regex("\\s+")).any {
            it.equals("next", ignoreCase = true) || it.equals("prev", ignoreCase = true)
        } || anchor.classNames().any {
            it.equals("page-numbers", ignoreCase = true) ||
                it.equals("next", ignoreCase = true) || it.equals("prev", ignoreCase = true)
        }
    }

    private fun isNavigationLabel(value: String): Boolean =
        cleanText(value).lowercase(Locale.ROOT) in setOf(
            "الرئيسية", "أنميات", "الأنمي", "الأفلام", "الحلقات", "قائمة الحلقات", "قائمة المواسم", "عرض الكل",
        )

    private fun isExternalToSite(url: String): Boolean =
        runCatching { URI(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }.getOrNull()
            ?.let { it != SITE_HOST && !it.endsWith(".$SITE_HOST") } == true

    private fun isDownloadPath(url: String): Boolean = runCatching {
        val path = URI(url).path.orEmpty().lowercase(Locale.ROOT)
        path.startsWith("/download/") || path.startsWith("/links/") ||
            path.startsWith("/wp-json/animerco/v1/media/")
    }.getOrDefault(false)

    private fun looksLikeMediaPath(url: String): Boolean = runCatching {
        URI(url).path.orEmpty().lowercase(Locale.ROOT).let { path ->
            listOf(".m3u8", ".m3u", ".mpd", ".mp4", ".mkv", ".webm", ".mov", ".avi").any(path::endsWith)
        }
    }.getOrDefault(false)

    private fun cleanText(value: String): String =
        value.replace(Regex("\\s+"), " ").trim()

    private fun asciiDigits(value: String): String = buildString(value.length) {
        value.forEach { char ->
            append(
                when (char) {
                    in '٠'..'٩' -> ('0'.code + (char.code - '٠'.code)).toChar()
                    in '۰'..'۹' -> ('0'.code + (char.code - '۰'.code)).toChar()
                    else -> char
                }
            )
        }
    }

    private fun unescapeJsonString(value: String): String = value
        .replace("\\/", "/")
        .replace("\\\"", "\"")
        .replace("\\u0026", "&", ignoreCase = true)
        .replace("\\\\", "\\")
        .replace("&amp;", "&")

    private val YEAR = Regex("""(?<!\d)(?:19|20)\d{2}(?!\d)""")
    private val SCORE = Regex("""(?<!\d)(?:10(?:\.0+)?|[0-9](?:\.[0-9]+)?)(?!\d)""")
    private val SEASON_NUMBER = Regex("""(?i)(?:season|الموسم)\s*[-#:]?\s*(\d+)""")
    private val EPISODE_NUMBER = Regex("""(?i)(?:الحلقة|episode|ep)\s*[-#:]?\s*(\d+)""")
    private val SLUG_EPISODE_NUMBER = Regex("""(?i)(?:episode|ep|الحلقة)[^0-9]{0,12}(\d+)""")
    private val IMAGE_URL_ATTRIBUTES = listOf(
        "data-image", "data-image-url", "data-poster", "data-poster-url", "data-cover", "data-thumb",
        "data-thumb-url", "data-flickity-lazyload", "data-src", "data-lazy-src",
        "data-original", "data-original-src", "data-url", "data-bg", "data-background", "data-background-image", "src",
    )
    private const val EPISODE_IMAGE_SELECTOR =
        "img, picture source, [style*=background], [data-srcset], [data-lazy-srcset], [data-original-srcset], " +
            "[data-image], [data-image-url], [data-poster], [data-poster-url], [data-cover], [data-thumb], " +
            "[data-thumb-url], [data-flickity-lazyload], [data-src], [data-lazy-src], [data-original], " +
            "[data-original-src], [data-bg], [data-background], [data-background-image]"
    private val EPISODE_IMAGE_ATTRIBUTES = listOf(
        "data-srcset", "data-lazy-srcset", "data-original-srcset", "srcset", "data-image", "data-image-url",
        "data-poster", "data-poster-url", "data-cover", "data-thumb", "data-thumb-url", "data-flickity-lazyload",
        "data-src", "data-lazy-src", "data-original", "data-original-src", "data-bg", "data-background",
        "data-background-image", "src",
    )
    private val BACKGROUND_URL = Regex("""(?i)url\(\s*['"]?([^'")]+)['"]?\s*\)""")
    private val PLACEHOLDER_IMAGE = Regex("""(?:^|[/_.-])(?:no[-_]?image|no[-_]?poster|placeholder|blank|transparent|pixel|1x1|logo|default[-_]?poster|image[-_]?not[-_]?found|spacer)(?:[/_.-]|$)""")
    private val EMBED_VALUE = Regex("""(?is)["'](?:embed_url|embedUrl|url|src|embed)["']\s*:\s*["']((?:\\.|[^"'])*)["']""")
    private val PLAYER_URL_VALUE = Regex(
        """(?is)["']?(?:file|src|url|embed|embed_url|embedUrl|iframe|player_url|playerUrl|video_url|stream)["']?\s*[:=]\s*["']((?:\\.|[^"'])*)["']""",
    )
    private val DOWNLOAD_URL_VALUE = Regex(
        """(?is)["']?(?:download_url|downloadUrl|url|file|src|href)["']?\s*[:=]\s*["']((?:\\.|[^"'])*)["']""",
    )
    private val IFRAME_SRC = Regex("""(?is)<(?:iframe|video|source)[^>]+(?:src|href|data-src)=["']([^"']+)["']""")
    private val REFRESH_URL = Regex("""(?i)url\s*=\s*['"]?([^'";]+)""")
    private val REDIRECT_URL = Regex(
        """(?is)(?:window\.)?(?:top\.)?location(?:\.href)?\s*=\s*["']([^"']+)["']|(?:window\.)?location\.replace\(\s*["']([^"']+)["']\)|(?:window\.)?open\(\s*["']([^"']+)["']""",
    )
    private val PLAYER_NUMBER_FROM_HANDLER = Regex("""(?i)(?:data[-_]?nume|nume)\s*[:=]\s*['"]?(\d+)""")
    private val POST_ID_FROM_BODY_CLASS = Regex("""(?:^|\s)postid-(\d+)(?:\s|$)""", RegexOption.IGNORE_CASE)
    private val PLAYER_POST_ID = Regex("""(?is)["']?(?:post|post_id|postId)["']?\s*[:=]\s*["']?(\d+)""")
    private val PLAYER_NONCE = Regex("""(?is)["']?(?:security|nonce|player_nonce|playerNonce)["']?\s*[:=]\s*["']([^"']+)["']""")

}
