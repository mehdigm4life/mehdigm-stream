package com.shahiidanime

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** HTML parsing and URL policy for shahiid-anime.net. Kept Android-free for fixture tests. */
internal object ShahiidAnimeParser {
    enum class ContentKind {
        SERIES_SUBBED,
        SERIES_DUBBED,
        SEASON_SUBBED,
        SEASON_DUBBED,
        EPISODE_SUBBED,
        EPISODE_DUBBED,
        MOVIE,
        OTHER,
    }

    data class SearchItem(
        val title: String,
        val displayTitle: String,
        val url: String,
        val poster: String?,
        val kind: ContentKind,
        val score: Double?,
        val episode: Int?,
        val dubbed: Boolean,
    )

    data class EpisodeItem(
        val url: String,
        val name: String,
        val number: Float,
        val season: Int?,
        val dubbed: Boolean,
    )

    data class SeasonItem(
        val url: String,
        val title: String,
        val number: Int?,
        val dubbed: Boolean,
    )

    data class ServerButton(
        val name: String,
        val post: String,
        val frameServer: String,
        val server: String,
    )

    data class ExternalLink(
        val url: String,
        val label: String,
    )

    data class Details(
        val title: String,
        val poster: String?,
        val plot: String?,
        val year: Int?,
        val score: Double?,
        val tags: List<String>,
        val isOva: Boolean,
    )

    private val latinTitle = Regex(
        """[A-Za-z0-9][A-Za-z0-9 :;'’!?.,&()\-–—/]+[A-Za-z0-9!?)]"""
    )
    private val episodeNumber = Regex(
        """(?i)(?:الحلقة|حلقة|episode|ep\.?)[^0-9٠-٩۰-۹]{0,12}([0-9٠-٩۰-۹]+(?:[.,][0-9]+)?)"""
    )
    private val ovaEpisodeNumber = Regex(
        """(?iu)(?:\b(?:ova|oad|special)\b|(?:الأوفات|أوفات|اوفات|الأوفا|أوفا|اوفا|الوفا|الوفات))[^0-9٠-٩۰-۹]{0,16}([0-9٠-٩۰-۹]+(?:[.,][0-9]+)?)"""
    )
    private val episodeSlugNumber = Regex(
        """(?i)(?:^|[-_/])(?:episode|ep)[-_]?([0-9٠-٩۰-۹]+(?:[.-][0-9]+)?)"""
    )
    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val mediaUrlRegex = Regex(
        """(?i)(?:https?:)?//[^\s"'<>\\]+?\.(?:m3u8|m3u|mp4|m4v|webm|mpd)(?:\?[^\s"'<>\\]*)?|(?:https?:)?//[^\s"'<>\\]+?/master\.txt(?:\?[^\s"'<>\\]*)?"""
    )
    private val deadServerNames = setOf("tunepk", "tunepk hd")
    private val SEASON_ARCHIVE_PAGE_PARAMS = setOf("page", "paged", "pg", "pagenum", "archive_page")
    private val EPISODE_TRACKING_PARAMS = setOf("fbclid", "gclid")
    private const val MAX_PAGINATION_PAGE = 1000
    private val arabicSeasonNumbers = mapOf(
        "الأول" to 1, "الاول" to 1, "الأولى" to 1, "الاولى" to 1,
        "الثاني" to 2, "الثانية" to 2,
        "الثالث" to 3, "الثالثة" to 3,
        "الرابع" to 4, "الرابعة" to 4,
        "الخامس" to 5, "الخامسة" to 5,
        "السادس" to 6, "السادسة" to 6,
        "السابع" to 7, "السابعة" to 7,
        "الثامن" to 8, "الثامنة" to 8,
        "التاسع" to 9, "التاسعة" to 9,
        "العاشر" to 10, "العاشرة" to 10,
    )

    fun absoluteUrl(baseUrl: String, rawUrl: String): String? {
        val raw = rawUrl.trim()
            .replace("&amp;", "&")
            .replace("\\/", "/")
        if (raw.isBlank() || raw.startsWith("javascript:", true) || raw.startsWith("data:", true)) return null
        val absolute = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://", true) || raw.startsWith("https://", true) -> raw
            else -> runCatching { URI(baseUrl).resolve(raw).toString() }.getOrNull()
        } ?: return null
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return null
        return absolute.takeIf { uri.scheme.equals("http", true) || uri.scheme.equals("https", true) }
    }

    fun isShahiidUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "shahiid-anime.net" || host == "www.shahiid-anime.net" || host.endsWith(".shahiid-anime.net")
    }

    fun contentKind(url: String): ContentKind {
        val uri = runCatching { URI(url) }.getOrNull()
        val path = uri?.path?.lowercase().orEmpty()
        val first = path.trim('/').substringBefore('/').lowercase()
        val seriesArchive = uri?.rawQuery?.contains("serie=", ignoreCase = true) == true
        return when (first) {
            "seriesdubbed" -> ContentKind.SERIES_DUBBED
            "seasonsdubbed" -> if (seriesArchive) ContentKind.SERIES_DUBBED else ContentKind.SEASON_DUBBED
            "episodesdubbed" -> ContentKind.EPISODE_DUBBED
            "series" -> ContentKind.SERIES_SUBBED
            "seasons" -> if (seriesArchive) ContentKind.SERIES_SUBBED else ContentKind.SEASON_SUBBED
            "episodes" -> ContentKind.EPISODE_SUBBED
            "anime" -> ContentKind.MOVIE
            else -> ContentKind.OTHER
        }
    }

    fun cleanTitle(rawTitle: String): String {
        val raw = Jsoup.parse(rawTitle).text().replace(Regex("\\s+"), " ").trim()
        val latin = latinTitle.findAll(raw)
            .map { it.value.trim().trim('-', '–', '—', ':', '.', ' ') }
            .filter { it.any(Char::isLetter) }
            .maxByOrNull { it.length }
        if (!latin.isNullOrBlank()) return stripEpisodeSuffix(latin).trim()

        val withoutEpisode = stripEpisodeSuffix(raw)
        val cleaned = withoutEpisode
            .replace(Regex("(?iu)^\\s*(?:الملصق الرسمي\\s+ل?|مشاهدة\\s+و\\s*تحميل|مشاهدة|تحميل|فيلم|فلم|أنمي|انمي|أونا)\\s*"), "")
            .replace(Regex("(?iu)(?:مترجم(?:ة)?|مدبلج(?:ة)?|اون\\s*لاين|أون\\s*لاين)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '-', '–', '—', ':')
        return cleaned.ifBlank { raw }
    }

    private fun stripEpisodeSuffix(title: String): String = title
        .replace(Regex("(?iu)\\s*(?:الحلقة|حلقة|episode|ep\\.?)\\s*[-:#]?\\s*[0-9٠-٩۰-۹]+.*$"), "")
        .trim(' ', '-', '–', '—', ':')

    fun parseDetails(html: String, pageUrl: String): Details {
        val doc = Jsoup.parse(html, pageUrl)
        val heading = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
        val title = cleanTitle(heading.ifBlank { doc.title() })
        val poster = listOfNotNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content"),
            doc.selectFirst("meta[name=twitter:image]")?.attr("content"),
            doc.selectFirst(".head-s-movie-thumb img")?.let(::imageUrl),
            doc.selectFirst("article img")?.let(::imageUrl),
        ).firstNotNullOfOrNull { absoluteUrl(pageUrl, it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".entry-content p, .single-content p, .story p, article p")?.text()?.trim()
                ?.takeIf { it.length > 35 }
        val text = doc.text()
        val year = yearRegex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val score = parseScore(doc)
        val tags = doc.select("a[href*='series-cats'], a[href*='movies-cats'], a[href*='series_types'], a[href*='movies_types']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val isOva = doc.select("a[href]").any { anchor ->
            val link = absoluteUrl(pageUrl, anchor.attr("href")) ?: return@any false
            val path = runCatching { URI(link).path.lowercase() }.getOrDefault("")
            path.trimEnd('/').endsWith("/content-type/ova")
        }
        return Details(title, poster, plot, year, score, tags, isOva)
    }

    fun searchItems(html: String, pageUrl: String): List<SearchItem> {
        val doc = Jsoup.parse(html, pageUrl)
        val preferred = doc.select(".one-poster .wrap-poster")
        val cards = if (preferred.isNotEmpty()) preferred else doc.select(".one-poster, article, .search-item, .result")
        val out = LinkedHashMap<String, SearchItem>()
        for (card in cards) {
            val link = card.selectFirst("h2 a[href], h3 a[href], a[href]") ?: continue
            val href = absoluteUrl(pageUrl, link.attr("href")) ?: continue
            if (!isShahiidUrl(href)) continue
            val kind = contentKind(href)
            if (kind == ContentKind.OTHER) continue

            val rawTitle = card.selectFirst("h2, h3")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: link.attr("title").trim().takeIf { it.isNotBlank() }
                ?: card.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: link.text().trim()
            if (rawTitle.isBlank()) continue

            val title = cleanTitle(rawTitle)
            val episode = parseEpisodeNumber(rawTitle, href)?.toInt()
            val dubbed = kind == ContentKind.SERIES_DUBBED || kind == ContentKind.SEASON_DUBBED ||
                kind == ContentKind.EPISODE_DUBBED || rawTitle.contains("مدبلج", true) || rawTitle.contains("مدبلجة", true)
            val displayTitle = if (
                (kind == ContentKind.EPISODE_SUBBED || kind == ContentKind.EPISODE_DUBBED) && episode != null
            ) "$title — الحلقة $episode" else title
            val item = SearchItem(
                title = title,
                displayTitle = displayTitle,
                url = href,
                poster = card.selectFirst("img")?.let(::imageUrl)?.let { absoluteUrl(pageUrl, it) },
                kind = kind,
                score = parseScore(card),
                episode = episode,
                dubbed = dubbed,
            )
            out.putIfAbsent(href.trimEnd('/').lowercase(), item)
        }

        // Some search templates omit the .one-poster wrapper; recover supported links without
        // turning menus, tags, or recommendations into duplicate results.
        if (out.isEmpty()) {
            for (link in doc.select("h2 a[href], h3 a[href]")) {
                val href = absoluteUrl(pageUrl, link.attr("href")) ?: continue
                if (!isShahiidUrl(href) || contentKind(href) == ContentKind.OTHER) continue
                val rawTitle = link.text().ifBlank { link.attr("title") }
                val title = cleanTitle(rawTitle)
                if (title.isBlank()) continue
                val kind = contentKind(href)
                val episode = parseEpisodeNumber(rawTitle, href)?.toInt()
                val dubbed = kind == ContentKind.SERIES_DUBBED || kind == ContentKind.SEASON_DUBBED ||
                    kind == ContentKind.EPISODE_DUBBED || rawTitle.contains("مدبلج", true) || rawTitle.contains("مدبلجة", true)
                val displayTitle = if (
                    (kind == ContentKind.EPISODE_SUBBED || kind == ContentKind.EPISODE_DUBBED) && episode != null
                ) "$title — الحلقة $episode" else title
                out.putIfAbsent(href.trimEnd('/').lowercase(), SearchItem(
                    title = title,
                    displayTitle = displayTitle,
                    url = href,
                    poster = link.parent()?.selectFirst("img")?.let(::imageUrl)?.let { absoluteUrl(pageUrl, it) },
                    kind = kind,
                    score = parseScore(link.parent() ?: link),
                    episode = episode,
                    dubbed = dubbed,
                ))
            }
        }
        return out.values.toList()
    }

    fun hasNextPage(html: String): Boolean {
        val doc = Jsoup.parse(html)
        if (doc.selectFirst("a[rel=next], a.next, a.next.page-numbers, .pagination a.next") != null) return true
        return doc.select(".page-numbers a, a.page-numbers").any { anchor ->
            anchor.text().trim().toIntOrNull()?.let { it > 1 } == true
        }
    }

    fun parseSeasonLinks(html: String, pageUrl: String): List<SeasonItem> {
        val doc = Jsoup.parse(html, pageUrl)
        val out = LinkedHashMap<String, SeasonItem>()
        val elements = doc.select("a[href], option[value]")
        for (element in elements) {
            val rawUrl = if (element.tagName().equals("option", true)) element.attr("value") else element.attr("href")
            val url = absoluteUrl(pageUrl, rawUrl) ?: continue
            if (!isShahiidUrl(url)) continue
            val kind = contentKind(url)
            if (kind != ContentKind.SEASON_SUBBED && kind != ContentKind.SEASON_DUBBED) continue
            val segments = runCatching { URI(url).path.trim('/').split('/').filter(String::isNotBlank) }.getOrNull() ?: continue
            // Ignore season archives, /page/N/, feeds, and other non-season paths.
            if (segments.size != 2 || segments[1] in setOf("page", "feed")) continue
            val label = element.text().trim().ifBlank { element.attr("title").trim() }
                .ifBlank { segments[1].replace('-', ' ') }
            val item = SeasonItem(url, label, parseSeasonNumber("$label ${segments[1]}"), kind == ContentKind.SEASON_DUBBED)
            out.putIfAbsent(seasonIdentity(url), item)
        }
        return out.values.toList()
    }

    /**
     * Extracts same-season links such as `?epp=2`. The page number is used as a stable key so
     * `/season/` and `/season/?epp=1` are treated as the same first page.
     */
    fun parseEpisodePageLinks(html: String, pageUrl: String): List<String> {
        val pageUri = runCatching { URI(pageUrl) }.getOrNull() ?: return emptyList()
        val kind = contentKind(pageUrl)
        if (kind != ContentKind.SEASON_SUBBED && kind != ContentKind.SEASON_DUBBED) return emptyList()

        val pageHost = normalizedHost(pageUri)
        val pagePath = normalizedPath(pageUri)
        val out = LinkedHashMap<String, String>()
        for (element in Jsoup.parse(html, pageUrl).select("a[href], option[value]")) {
            val rawUrl = if (element.tagName().equals("option", true)) element.attr("value") else element.attr("href")
            val url = absoluteUrl(pageUrl, rawUrl) ?: continue
            val uri = runCatching { URI(url) }.getOrNull() ?: continue
            if (!isShahiidUrl(url) || normalizedHost(uri) != pageHost || normalizedPath(uri) != pagePath) continue

            val page = queryValue(uri, "epp")?.toIntOrNull() ?: continue
            if (page !in 1..MAX_PAGINATION_PAGE) continue
            out.putIfAbsent(episodePageKey(url), url)
        }
        return out.values.toList()
    }

    /** Extracts pagination links for a `/seasons/?serie=...` season-card archive. */
    fun parseSeasonArchivePageLinks(html: String, pageUrl: String): List<String> {
        val pageUri = runCatching { URI(pageUrl) }.getOrNull() ?: return emptyList()
        val kind = contentKind(pageUrl)
        if (kind != ContentKind.SERIES_SUBBED && kind != ContentKind.SERIES_DUBBED) return emptyList()

        val pageHost = normalizedHost(pageUri)
        val pagePath = seasonArchiveBasePath(pageUri.path)
        val pageSeriesId = queryValue(pageUri, "serie")
        val out = LinkedHashMap<String, String>()
        for (element in Jsoup.parse(html, pageUrl).select("a[href], option[value]")) {
            val rawUrl = if (element.tagName().equals("option", true)) element.attr("value") else element.attr("href")
            val rawPageUrl = absoluteUrl(pageUrl, rawUrl) ?: continue
            val rawPageUri = runCatching { URI(rawPageUrl) }.getOrNull() ?: continue
            if (!isShahiidUrl(rawPageUrl) || normalizedHost(rawPageUri) != pageHost) continue
            if (seasonArchiveBasePath(rawPageUri.path) != pagePath) continue

            val page = archivePageNumber(rawPageUri) ?: continue
            if (page !in 1..MAX_PAGINATION_PAGE) continue
            val linkedSeriesId = queryValue(rawPageUri, "serie")
            if (pageSeriesId == null && linkedSeriesId != null) continue
            if (pageSeriesId != null && linkedSeriesId != null && linkedSeriesId != pageSeriesId) continue

            // Some WordPress themes omit the filter query from pretty /page/N/ links.
            // Carry the current `serie` ID forward so the next page remains this anime's archive.
            val url = if (pageSeriesId != null && linkedSeriesId == null) {
                appendQueryParameter(rawPageUrl, "serie", pageSeriesId)
            } else {
                rawPageUrl
            }
            if (contentKind(url) != kind) continue
            out.putIfAbsent(seasonArchivePageKey(url), url)
        }
        return out.values.toList()
    }

    /** Canonical identity for a season pagination page (`epp` omitted means page 1). */
    fun episodePageKey(url: String): String {
        val uri = URI(url)
        val page = queryValue(uri, "epp")?.toIntOrNull() ?: 1
        return "${uri.scheme.orEmpty().lowercase()}://${normalizedHost(uri)}${normalizedPath(uri)}|epp=$page"
    }

    /** Canonical identity for archive pages, normalizing `/page/1/` and `paged=1`. */
    fun seasonArchivePageKey(url: String): String {
        val uri = URI(url)
        val ignored = SEASON_ARCHIVE_PAGE_PARAMS
        val otherQuery = queryEntries(uri)
            .filterNot { it.first.lowercase() in ignored }
            .map { "${it.first.lowercase()}=${it.second.lowercase()}" }
            .sorted()
        val query = otherQuery.takeIf { it.isNotEmpty() }?.joinToString("&")?.let { "?$it" }.orEmpty()
        val page = archivePageNumber(uri) ?: 1
        return "${uri.scheme.orEmpty().lowercase()}://${normalizedHost(uri)}${seasonArchiveBasePath(uri.path)}$query|page=$page"
    }

    /** Canonical identity used to suppress duplicate episode links across pagination pages. */
    fun episodeIdentity(url: String): String = canonicalUrlKey(url, EPISODE_TRACKING_PARAMS)

    fun seasonIdentity(url: String): String = canonicalUrlKey(url, setOf("epp"))

    fun parseEpisodes(html: String, pageUrl: String, seasonNumber: Int? = null): List<EpisodeItem> {
        val doc = Jsoup.parse(html, pageUrl)
        val out = LinkedHashMap<String, EpisodeItem>()
        for (anchor in doc.select("a[href]")) {
            val url = absoluteUrl(pageUrl, anchor.attr("href")) ?: continue
            if (!isShahiidUrl(url)) continue
            val kind = contentKind(url)
            if (kind != ContentKind.EPISODE_SUBBED && kind != ContentKind.EPISODE_DUBBED) continue
            val rawName = anchor.attr("title").trim().ifBlank { anchor.text().trim() }
            val number = parseEpisodeNumber(rawName, url) ?: continue
            val formatted = formatNumber(number)
            val item = EpisodeItem(
                url = url,
                name = "الحلقة $formatted",
                number = number,
                season = seasonNumber,
                dubbed = kind == ContentKind.EPISODE_DUBBED || rawName.contains("مدبلج", true),
            )
            out.putIfAbsent(episodeIdentity(url), item)
        }
        return out.values.sortedWith(compareBy<EpisodeItem> { it.number }.thenBy { it.url })
    }

    fun parseEpisodeNumber(label: String, url: String = ""): Float? {
        val normalizedLabel = normalizeDigits(Jsoup.parse(label).text())
        episodeNumber.find(normalizedLabel)?.groupValues?.getOrNull(1)?.replace(',', '.')?.toFloatOrNull()?.let { return it }
        val isEpisodeUrl = url.isBlank() || contentKind(url) == ContentKind.EPISODE_SUBBED ||
            contentKind(url) == ContentKind.EPISODE_DUBBED
        if (isEpisodeUrl) {
            ovaEpisodeNumber.find(normalizedLabel)?.groupValues?.getOrNull(1)
                ?.replace(',', '.')?.toFloatOrNull()?.let { return it }
        }
        val decoded = normalizeDigits(runCatching { URLDecoder.decode(url, "UTF-8") }.getOrDefault(url))
        val slug = decoded.substringBefore('?').substringBefore('#')
        val explicitSlug = episodeSlugNumber.find(slug)?.groupValues?.getOrNull(1)
            ?.replace('-', '.')?.toFloatOrNull()
        if (explicitSlug != null) return explicitSlug
        if (isEpisodeUrl) {
            ovaEpisodeNumber.find(slug)?.groupValues?.getOrNull(1)
                ?.replace(',', '.')?.toFloatOrNull()?.let { return it }
        }
        return null
    }

    fun parseSeasonNumber(labelAndSlug: String): Int? {
        val normalized = normalizeDigits(labelAndSlug).lowercase()
        Regex("""(?i)(\d{1,2})(?:st|nd|rd|th)?\s*season""").find(normalized)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        Regex("""(?i)(?:season|saison|الموسم|موسم)[^0-9]{0,8}(\d{1,2})""").find(normalized)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        val seasonWord = Regex("""(?:الموسم|موسم)\s*([ء-ي]+)""").find(normalized)?.groupValues?.getOrNull(1)
        if (seasonWord != null) arabicSeasonNumbers[seasonWord]?.let { return it }
        Regex("""(?:^|[-_])(?:s|season)[-_]?(\d{1,2})(?:[-_/]|$)""", RegexOption.IGNORE_CASE)
            .find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return null
    }

    fun parseServerButtons(html: String): List<ServerButton> {
        val doc = Jsoup.parse(html)
        val out = LinkedHashMap<String, ServerButton>()
        for (element in doc.select("[data-frameserver][data-post]")) {
            val name = element.text().trim().ifBlank { element.attr("title").trim() }.ifBlank { "Shahiid Anime" }
            if (name.lowercase().replace(Regex("\\s+"), " ") in deadServerNames) continue
            val post = element.attr("data-post").trim()
            val frame = element.attr("data-frameserver").trim()
            if (post.isBlank() || frame.isBlank()) continue
            val server = element.attr("data-serv").trim()
            val item = ServerButton(name, post, frame, server)
            out.putIfAbsent("$post|$frame|$server", item)
        }
        return out.values.toList()
    }

    fun extractIframeUrl(html: String, baseUrl: String): String? {
        val doc = Jsoup.parse(html, baseUrl)
        for (frame in doc.select("iframe[src], iframe[data-src], iframe[data-lazy-src]")) {
            val raw = listOf(frame.attr("src"), frame.attr("data-src"), frame.attr("data-lazy-src"))
                .firstOrNull { it.isNotBlank() && !it.equals("about:blank", true) }
                ?: continue
            absoluteUrl(baseUrl, raw)?.let { return it }
        }

        val raw = html.replace("\\/", "/").replace("&amp;", "&")
        val match = Regex("""(?is)<iframe[^>]+(?:src|data-src)=["']([^"']+)["']""").find(raw)
            ?.groupValues?.getOrNull(1)
        if (match != null) absoluteUrl(baseUrl, match)?.let { return it }
        val plainUrl = Regex("""(?i)https?://[^\s"'<>]+""").find(raw.trim())?.value
        return plainUrl?.let { absoluteUrl(baseUrl, it) }
    }

    fun downloadIdFromUrl(url: String): String? =
        Regex("""(?:[?&])download=(\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)

    fun downloadIds(html: String, pageUrl: String): List<String> {
        val doc = Jsoup.parse(html, pageUrl)
        val out = LinkedHashSet<String>()
        for (anchor in doc.select("a[href*='download='], [data-download]")) {
            val raw = if (anchor.hasAttr("data-download")) anchor.attr("data-download") else anchor.attr("href")
            downloadIdFromUrl(raw)?.let(out::add)
        }
        val normalizedHtml = html.replace("&amp;", "&").replace("\\/", "/")
        Regex("""(?:[?&])download=(\d+)""", RegexOption.IGNORE_CASE).findAll(normalizedHtml)
            .forEach { out.add(it.groupValues[1]) }
        val text = doc.text()
        Regex("""(?iu)(?:كود\s+المقالة|رقم\s+(?:الحلقة|المقالة|المحتوى)|post\s*id)\s*[:：]?\s*#?\s*(\d{3,})""")
            .find(text)?.groupValues?.getOrNull(1)?.let(out::add)
        return out.toList()
    }

    fun parseDownloadLinks(html: String, pageUrl: String): List<ExternalLink> {
        val doc = Jsoup.parse(html, pageUrl)
        val out = LinkedHashMap<String, ExternalLink>()
        val elements = doc.select("a[href], iframe[src], video[src], source[src], [data-url], [data-href], [data-link], [data-src]")
        for (element in elements) {
            val raw = when {
                element.hasAttr("href") -> element.attr("href")
                element.hasAttr("src") -> element.attr("src")
                element.hasAttr("data-url") -> element.attr("data-url")
                element.hasAttr("data-href") -> element.attr("data-href")
                element.hasAttr("data-link") -> element.attr("data-link")
                else -> element.attr("data-src")
            }
            val url = absoluteUrl(pageUrl, raw) ?: continue
            val directMedia = isMediaUrl(url)
            if (!directMedia && (isShahiidUrl(url) || isExcludedShareHost(url))) continue
            val label = element.text().trim()
                .ifBlank { element.attr("title").trim() }
                .ifBlank { element.parent()?.text()?.trim()?.take(90).orEmpty() }
                .ifBlank { hostLabel(url) }
            out.putIfAbsent(url.lowercase(), ExternalLink(url, label))
        }
        return out.values.toList()
    }

    fun parsePageCandidates(html: String, pageUrl: String): List<ExternalLink> {
        val doc = Jsoup.parse(html, pageUrl)
        val out = LinkedHashMap<String, ExternalLink>()
        for (element in doc.select("iframe[src], video[src], source[src], [data-src], [data-url], [data-href], [data-link]")) {
            val raw = listOf(
                element.attr("src"), element.attr("data-src"), element.attr("data-url"),
                element.attr("data-href"), element.attr("data-link")
            ).firstOrNull { it.isNotBlank() } ?: continue
            val url = absoluteUrl(pageUrl, raw) ?: continue
            if (isShahiidUrl(url) || url.startsWith("about:", true)) continue
            val label = element.attr("title").ifBlank { hostLabel(url) }.trim()
            out.putIfAbsent(url.lowercase(), ExternalLink(url, label))
        }
        for (raw in mediaUrls(pageUrl, html)) {
            out.putIfAbsent(raw.lowercase(), ExternalLink(raw, hostLabel(raw)))
        }
        return out.values.toList()
    }

    fun mediaUrls(pageUrl: String, html: String): List<String> {
        val normalized = html.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        return mediaUrlRegex.findAll(normalized).mapNotNull { match ->
            val candidate = match.value.trim().trimEnd(',', ';', ')', ']', '}')
            absoluteUrl(pageUrl, candidate)
        }.distinct().toList()
    }

    fun isMediaUrl(url: String): Boolean = Regex(
        """(?i)(?:\.(?:m3u8|m3u|mp4|m4v|webm|mpd)(?:$|[?#])|/master\.txt(?:$|[?#]))"""
    ).containsMatchIn(url)

    fun isMegaMaxUrl(url: String, serverHint: String = ""): Boolean {
        val host = runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
        return host.contains("megamax") || host.contains("share4max") || host.contains("q7v3k8m2p1") ||
            serverHint.contains("megamax", ignoreCase = true) || serverHint.contains("share4max", ignoreCase = true)
    }

    fun qualityHint(value: String): Int {
        val label = value.lowercase()
        return when {
            "4k" in label || "2160" in label -> 2160
            "2k" in label || "1440" in label -> 1440
            "fhd" in label || "1080" in label -> 1080
            "hd" in label || "720" in label -> 720
            "sd" in label || "480" in label -> 480
            else -> -1
        }
    }

    private fun archivePageNumber(uri: URI): Int? {
        Regex("""(?i)/page/(\d+)/?$""").find(uri.path.orEmpty())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return queryEntries(uri).firstOrNull { it.first.lowercase() in SEASON_ARCHIVE_PAGE_PARAMS }
            ?.second?.toIntOrNull()
    }

    private fun seasonArchiveBasePath(path: String?): String {
        val withoutPage = path.orEmpty().replace(Regex("""(?i)/page/\d+/?$"""), "/")
        return withoutPage.trimEnd('/').lowercase().ifBlank { "/" }
    }

    private fun normalizedHost(uri: URI): String = uri.host.orEmpty().lowercase().removePrefix("www.")

    private fun normalizedPath(uri: URI): String = uri.normalize().path.orEmpty()
        .trimEnd('/').lowercase().ifBlank { "/" }

    private fun queryEntries(uri: URI): List<Pair<String, String>> = uri.rawQuery.orEmpty()
        .split('&')
        .mapNotNull { part ->
            if (part.isBlank()) return@mapNotNull null
            val key = decodeQueryComponent(part.substringBefore('='))
            if (key.isBlank()) return@mapNotNull null
            key to decodeQueryComponent(part.substringAfter('=', ""))
        }

    private fun queryValue(uri: URI, key: String): String? = queryEntries(uri)
        .firstOrNull { it.first.equals(key, ignoreCase = true) }
        ?.second

    private fun decodeQueryComponent(value: String): String = runCatching {
        URLDecoder.decode(value, "UTF-8")
    }.getOrDefault(value)

    private fun appendQueryParameter(url: String, key: String, value: String): String {
        val fragmentIndex = url.indexOf('#')
        val target = if (fragmentIndex >= 0) url.substring(0, fragmentIndex) else url
        val fragment = if (fragmentIndex >= 0) url.substring(fragmentIndex) else ""
        val separator = if ('?' in target) "&" else "?"
        return "$target$separator${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}$fragment"
    }

    private fun canonicalUrlKey(url: String, ignoredQueryParams: Set<String> = emptySet()): String = runCatching {
        val uri = URI(url).normalize()
        val query = queryEntries(uri)
            .filterNot { (key, _) ->
                val normalizedKey = key.lowercase()
                normalizedKey in ignoredQueryParams || normalizedKey.startsWith("utm_")
            }
            .map { "${it.first.lowercase()}=${it.second.lowercase()}" }
            .sorted()
            .takeIf { it.isNotEmpty() }
            ?.joinToString("&")
            ?.let { "?$it" }
            .orEmpty()
        "${uri.scheme.orEmpty().lowercase()}://${normalizedHost(uri)}${normalizedPath(uri)}$query"
    }.getOrDefault(url.trimEnd('/').lowercase())

    fun hasPlaybackServers(html: String): Boolean = parseServerButtons(html).isNotEmpty()

    private fun parseScore(element: Element): Double? {
        val explicit = element.selectFirst(".rating, .rated, .score, .poster-rating, .rate, [itemprop=ratingValue]")
            ?.let { it.attr("content").ifBlank { it.text() } }
        val source = explicit?.takeIf { it.isNotBlank() } ?: element.text()
        return Regex("""(?<!\d)(10(?:[.,]0+)?|[0-9](?:[.,][0-9]{1,2})?)(?!\d)""")
            .findAll(source)
            .mapNotNull { it.value.replace(',', '.').toDoubleOrNull() }
            .firstOrNull { it in 0.0..10.0 }
    }

    private fun imageUrl(img: Element): String {
        val values = listOf(
            img.attr("data-image"), img.attr("data-src"), img.attr("data-lazy-src"),
            img.attr("data-original"), img.attr("src")
        )
        return values.firstOrNull { it.isNotBlank() && !it.startsWith("data:", true) }
            ?: img.attr("srcset").substringBefore(',').substringBefore(' ').trim()
    }

    private fun normalizeDigits(value: String): String = buildString(value.length) {
        value.forEach { ch ->
            when (ch) {
                in '٠'..'٩' -> append(('0'.code + ch.code - '٠'.code).toChar())
                in '۰'..'۹' -> append(('0'.code + ch.code - '۰'.code).toChar())
                else -> append(ch)
            }
        }
    }

    private fun formatNumber(number: Float): String =
        if (number % 1f == 0f) number.toInt().toString() else number.toString()

    private fun isExcludedShareHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
        return host.contains("facebook.com") || host.contains("twitter.com") || host.contains("x.com") ||
            host.contains("whatsapp.com") || host.contains("t.me") || host.contains("youtube.com") ||
            host.contains("youtu.be") || host.contains("myanimelist.net") || host.contains("instagram.com")
    }

    private fun hostLabel(url: String): String = runCatching { URI(url).host.orEmpty() }
        .getOrDefault("").removePrefix("www.")
}
