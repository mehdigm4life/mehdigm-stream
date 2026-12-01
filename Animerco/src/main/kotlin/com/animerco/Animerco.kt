package com.animerco

import android.content.Context
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

@CloudstreamPlugin
class AnimercoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(Animerco())
    }
}

/** CloudStream adapter for Animerco's anime, season, episode, and movie pages. */
class Animerco : MainAPI() {
    override var mainUrl = "https://jet.animerco.org"
    override var name = "أنيمركو (Animerco)"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.Movie,
        TvType.TvSeries,
        TvType.OVA,
    )

    private val pageHeaders = mapOf(
        "User-Agent" to BROWSER_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Upgrade-Insecure-Requests" to "1",
    )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "الرئيسية",
        "$mainUrl/animes/" to "الأنمي",
        "$mainUrl/movies/" to "الأفلام",
        "$mainUrl/episodes/" to "أحدث الحلقات",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val requestedUrl = AnimercoParser.absoluteUrl(request.data, "$mainUrl/") ?: "$mainUrl/"
        val pageUrl = pagedUrl(requestedUrl, page)
        val document = getDocument(pageUrl, "$mainUrl/")
            ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val cards = AnimercoParser.parseCatalogCards(document, pageUrl)

        if (isHomePage(pageUrl)) {
            val anime = cards.filter { it.kind in setOf(AnimercoParser.PageKind.ANIME, AnimercoParser.PageKind.SEASON) }
                .mapNotNull(::toSearchResponse)
            val movies = cards.filter { it.kind == AnimercoParser.PageKind.MOVIE }
                .mapNotNull(::toSearchResponse)
            val episodes = cards.filter { it.kind == AnimercoParser.PageKind.EPISODE }
                .mapNotNull(::toSearchResponse)
            val lists = listOfNotNull(
                anime.takeIf { it.isNotEmpty() }?.let { HomePageList("أنميات", it) },
                movies.takeIf { it.isNotEmpty() }?.let { HomePageList("أفلام", it) },
                episodes.takeIf { it.isNotEmpty() }?.let { HomePageList("أحدث الحلقات", it) },
            )
            return newHomePageResponse(lists, hasNext = false)
        }

        val responses = cards.mapNotNull(::toSearchResponse)
        val hasNext = document.selectFirst(
            "a.next, a[rel=next], .pagination .next a, .nav-links .next, .pagination a.next",
        ) != null || (responses.size >= PAGE_SIZE_HINT && page < MAX_LISTING_PAGES)
        return newHomePageResponse(request.name, responses, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> =
        searchPage(query, 1)?.items.orEmpty()

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String, page: Int): SearchResponseList? = searchPage(query, page)

    private suspend fun searchPage(query: String, page: Int): SearchResponseList? {
        val term = query.trim()
        if (term.isEmpty()) return newSearchResponseList(emptyList(), hasNext = false)
        val encoded = URLEncoder.encode(term, Charsets.UTF_8.name())
        val searchUrl = if (page <= 1) {
            "$mainUrl/?s=$encoded"
        } else {
            "$mainUrl/page/$page/?s=$encoded"
        }
        val document = getDocument(searchUrl, "$mainUrl/")
            ?: return newSearchResponseList(emptyList(), hasNext = false)
        val cards = AnimercoParser.parseCatalogCards(document, searchUrl)
        val results = cards.mapNotNull(::toSearchResponse)
        val hasNext = document.selectFirst("a.next, a[rel=next], .pagination .next a, .nav-links .next") != null
        return newSearchResponseList(results, hasNext = hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        val pageUrl = AnimercoParser.absoluteUrl(url, "$mainUrl/")?.substringBefore('#') ?: return null
        val kind = AnimercoParser.pageKind(pageUrl)
        if (kind == AnimercoParser.PageKind.UNKNOWN) return null
        val document = getDocument(pageUrl, "$mainUrl/") ?: return null
        val metadata = AnimercoParser.parseMetadata(document, titleFromUrl(pageUrl))

        return when (kind) {
            AnimercoParser.PageKind.ANIME -> buildSeries(pageUrl, document, metadata, seasonPage = false)
            AnimercoParser.PageKind.SEASON -> buildSeries(pageUrl, document, metadata, seasonPage = true)
            AnimercoParser.PageKind.EPISODE -> newMovieLoadResponse(
                metadata.title,
                pageUrl,
                TvType.Anime,
                pageUrl,
            ) {
                this.posterUrl = metadata.poster
                this.plot = metadata.plot
                this.year = metadata.year
                this.tags = metadata.tags
                metadata.score?.let { this.score = Score.from10(it) }
            }
            AnimercoParser.PageKind.MOVIE -> newMovieLoadResponse(
                metadata.title,
                pageUrl,
                TvType.AnimeMovie,
                pageUrl,
            ) {
                this.posterUrl = metadata.poster
                this.plot = metadata.plot
                this.year = metadata.year
                this.tags = metadata.tags
                metadata.score?.let { this.score = Score.from10(it) }
            }
            AnimercoParser.PageKind.UNKNOWN -> null
        }
    }

    private suspend fun buildSeries(
        pageUrl: String,
        document: Document,
        metadata: AnimercoParser.Metadata,
        seasonPage: Boolean,
    ): LoadResponse {
        val seasonRefs = if (seasonPage) {
            listOf(
                AnimercoParser.SeasonRef(
                    title = metadata.title,
                    url = pageUrl,
                    number = AnimercoParser.seasonNumber(metadata.title) ?: 1,
                ),
            )
        } else {
            AnimercoParser.parseSeasonRefs(document, pageUrl)
        }

        val episodeRefs = if (seasonRefs.isEmpty()) {
            AnimercoParser.parseEpisodes(document, pageUrl, 1)
        } else {
            val semaphore = Semaphore(MAX_PARALLEL_SEASONS)
            coroutineScope {
                seasonRefs.map { season ->
                    async {
                        semaphore.withPermit {
                            val seasonDocument = if (season.url.trimEnd('/') == pageUrl.trimEnd('/')) {
                                document
                            } else {
                                getDocument(season.url, pageUrl)
                            } ?: return@withPermit emptyList()
                            AnimercoParser.parseEpisodes(seasonDocument, season.url, season.number)
                        }
                    }
                }.awaitAll().flatten()
            }
        }

        val uniqueEpisodes = episodeRefs
            .distinctBy { it.url }
            .sortedWith(compareBy<AnimercoParser.EpisodeRef> { it.season }.thenBy { it.number })
            .map { item ->
                newEpisode(item.url) {
                    this.name = item.title
                    this.episode = item.number
                    this.season = item.season
                    this.posterUrl = item.poster
                }
            }

        return newTvSeriesLoadResponse(metadata.title, pageUrl, TvType.Anime, uniqueEpisodes) {
            this.posterUrl = metadata.poster
            this.plot = metadata.plot
            this.year = metadata.year
            this.tags = metadata.tags
            this.showStatus = when {
                metadata.status?.contains("مكتمل") == true -> ShowStatus.Completed
                metadata.status?.contains("يعرض الأن") == true || metadata.status?.contains("يعرض الآن") == true -> ShowStatus.Ongoing
                else -> null
            }
            metadata.score?.let { this.score = Score.from10(it) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = AnimercoParser.absoluteUrl(data, "$mainUrl/")?.substringBefore('#') ?: return false
        val document = getDocument(pageUrl, pageUrl) ?: return false
        val pageKind = AnimercoParser.pageKind(pageUrl)
        val defaultType = if (pageKind == AnimercoParser.PageKind.MOVIE) "movie" else "episode"
        val playerOptions = AnimercoParser.parsePlayerOptions(document, defaultType)
        val emittedKeys = HashSet<String>()
        var found = false

        for (option in playerOptions) {
            val rawTarget = option.directUrl ?: getPlayerAjaxUrl(option, pageUrl) ?: continue
            val target = unwrapPlayerPage(rawTarget, pageUrl) ?: rawTarget
            val emitted = emitTarget(
                target = target,
                referer = pageUrl,
                label = option.name,
                quality = option.quality,
                subtitleCallback = subtitleCallback,
                callback = callback,
                emittedKeys = emittedKeys,
            )
            if (emitted) found = true
        }

        // The site publishes additional quality-specific download rows outside its player tabs.
        // Keep each row (including repeated 1080p/720p/480p entries) rather than picking one server.
        for (download in AnimercoParser.parseDownloadOptions(document, pageUrl).take(MAX_DOWNLOAD_OPTIONS)) {
            val targets = resolveDownloadTargets(download, pageUrl).ifEmpty { listOf(download.url) }
            for (target in targets) {
                val emitted = emitTarget(
                    target = target,
                    referer = pageUrl,
                    label = download.label,
                    quality = download.quality,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                    emittedKeys = emittedKeys,
                )
                if (emitted) found = true
            }
        }
        return found
    }

    private suspend fun getPlayerAjaxUrl(option: AnimercoParser.PlayerOption, pageUrl: String): String? {
        if (option.postId.isBlank() || option.number.isBlank()) return null
        val form = mapOf(
            "action" to "player_ajax",
            "security" to option.nonce,
            "post" to option.postId,
            "nume" to option.number,
            "type" to option.type,
        )
        return try {
            val response = app.post(
                "$mainUrl/wp-admin/admin-ajax.php",
                data = form,
                headers = pageHeaders + mapOf(
                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                    "Origin" to mainUrl,
                    "X-Requested-With" to "XMLHttpRequest",
                ),
                referer = pageUrl,
            )
            if (!response.isSuccessful) return null
            AnimercoParser.parseEmbedUrl(response.text, pageUrl)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /** The current site sometimes wraps an external player in its own /jwplayer/ page. */
    private suspend fun unwrapPlayerPage(rawUrl: String, pageUrl: String): String? {
        if (!rawUrl.contains("/jwplayer/", ignoreCase = true)) return rawUrl
        return try {
            val response = app.get(rawUrl, headers = pageHeaders, referer = pageUrl, allowRedirects = true)
            val finalUrl = response.url.ifBlank { rawUrl }
            val frame = Jsoup.parse(response.text, finalUrl)
                .selectFirst("iframe[src], video[src], source[src]")
                ?.let { element -> element.absUrl("src").ifBlank { element.attr("src") } }
            AnimercoParser.absoluteUrl(frame, finalUrl)
                ?: finalUrl.takeIf { !it.contains("/jwplayer/", ignoreCase = true) }
                ?: rawUrl
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            rawUrl
        }
    }

    private suspend fun resolveDownloadTargets(
        option: AnimercoParser.DownloadOption,
        pageUrl: String,
    ): List<String> {
        val visited = HashSet<String>()
        var currentUrl = option.url
        var lastInternalTarget: String? = null

        for (step in 0 until MAX_DOWNLOAD_REDIRECT_STEPS) {
            if (!visited.add(currentUrl)) break
            val response = try {
                app.get(
                    currentUrl,
                    headers = pageHeaders,
                    referer = pageUrl,
                    allowRedirects = false,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                break
            }

            val responseUrl = response.url.ifBlank { currentUrl }
            val location = (response.headers["Location"] ?: response.headers["location"])
                ?.takeIf(String::isNotBlank)
                ?.let { AnimercoParser.absoluteUrl(it, responseUrl) }
            if (location != null) {
                if (isExternalUrl(location) || looksLikeDirectMedia(location)) return listOf(location)
                lastInternalTarget = location
                if (sameResource(location, currentUrl)) break
                currentUrl = location
                continue
            }

            val targets = AnimercoParser.parseDownloadTargets(response.text, responseUrl)
            val externalTargets = targets.filter(::isExternalUrl)
            if (externalTargets.isNotEmpty()) return externalTargets

            val internalTarget = targets.firstOrNull { target ->
                val path = runCatching { URI(target).path.orEmpty() }.getOrDefault(target)
                path.contains("/download/") || path.contains("/links/")
            } ?: break
            lastInternalTarget = internalTarget
            if (sameResource(internalTarget, currentUrl)) break
            currentUrl = internalTarget
        }

        return listOfNotNull(lastInternalTarget)
    }

    private suspend fun emitTarget(
        target: String,
        referer: String,
        label: String,
        quality: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emittedKeys: MutableSet<String>,
    ): Boolean {
        val url = AnimercoParser.absoluteUrl(target, referer) ?: return false
        val qualityValue = quality ?: AnimercoParser.qualityFromText(label)?.toQualityValue()
        val directType = directMediaType(url)
        if (directType != null) {
            if (!emittedKeys.add("$url|${qualityValue ?: 0}")) return false
            callback(
                newExtractorLink(
                    source = name,
                    name = label.ifBlank { "Animerco" },
                    url = url,
                    type = directType,
                ) {
                    this.referer = referer
                    this.quality = qualityValue ?: Qualities.Unknown.value
                    this.headers = pageHeaders
                },
            )
            return true
        }

        val extractedLinks = ArrayList<ExtractorLink>()
        try {
            loadExtractor(url, referer, subtitleCallback) { link ->
                extractedLinks.add(link)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep trying the remaining mirrors when one host is offline or unsupported.
        }

        var extracted = false
        for (link in extractedLinks) {
            val linkQuality = qualityValue ?: link.quality.takeIf { it > 0 } ?: Qualities.Unknown.value
            val key = "${link.url}|$linkQuality"
            if (!emittedKeys.add(key)) continue
            callback(
                newExtractorLink(
                    source = link.source.ifBlank { name },
                    name = decoratedName(label, link.name),
                    url = link.url,
                    type = link.type,
                ) {
                    this.referer = link.referer.ifBlank { referer }
                    this.quality = linkQuality
                    this.headers = link.headers
                    this.extractorData = link.extractorData
                },
            )
            extracted = true
        }
        if (extracted) return true

        // Preserve unsupported provider pages too; the player can hand these to a WebView/browser.
        val fallbackKey = "$url|${qualityValue ?: 0}"
        if (!emittedKeys.add(fallbackKey)) return false
        callback(
            newExtractorLink(
                source = name,
                name = listOf(label, "فتح خارجي").filter(String::isNotBlank).joinToString(" · "),
                url = url,
                type = ExtractorLinkType.VIDEO,
            ) {
                this.referer = referer
                this.quality = qualityValue ?: Qualities.Unknown.value
                this.headers = pageHeaders
            },
        )
        return true
    }

    private fun toSearchResponse(card: AnimercoParser.CatalogCard): SearchResponse {
        return if (card.kind == AnimercoParser.PageKind.MOVIE) {
            newMovieSearchResponse(card.title, card.url, TvType.AnimeMovie) {
                this.posterUrl = card.poster
                this.year = card.year
            }
        } else {
            newAnimeSearchResponse(card.title, card.url, TvType.Anime) {
                this.posterUrl = card.poster
                this.year = card.year
            }
        }
    }

    private suspend fun getDocument(url: String, referer: String): Document? = try {
        val response = app.get(url, headers = pageHeaders, referer = referer, allowRedirects = true)
        if (!response.isSuccessful) null else Jsoup.parse(response.text, response.url.ifBlank { url })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun pagedUrl(base: String, page: Int): String {
        val clean = base.substringBefore('#').substringBefore('?').trimEnd('/')
        return if (page <= 1) "$clean/" else "$clean/page/$page/"
    }

    private fun isHomePage(url: String): Boolean =
        runCatching { URI(url).path.orEmpty().trim('/') }.getOrNull().isNullOrBlank()

    private fun titleFromUrl(url: String): String = runCatching {
        URI(url).path.trim('/').substringAfterLast('/').replace('-', ' ').replace('_', ' ')
    }.getOrDefault("Animerco")

    private fun directMediaType(url: String): ExtractorLinkType? {
        val path = runCatching { URI(url).path.lowercase(Locale.ROOT) }.getOrDefault(url.lowercase(Locale.ROOT))
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> ExtractorLinkType.M3U8
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") || path.endsWith(".mov") -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private fun looksLikeDirectMedia(url: String): Boolean = directMediaType(url) != null

    private fun isExternalUrl(url: String): Boolean = runCatching {
        URI(url).host?.lowercase(Locale.ROOT)?.let { host -> host != "jet.animerco.org" && !host.endsWith(".jet.animerco.org") } == true
    }.getOrDefault(false)

    private fun sameResource(first: String, second: String): Boolean {
        fun key(value: String): String = runCatching {
            val uri = URI(value)
            "${uri.scheme}://${uri.host}${uri.path}?${uri.query.orEmpty()}"
        }.getOrDefault(value.substringBefore('#'))
        return key(first) == key(second)
    }

    private fun decoratedName(server: String, extractor: String): String = when {
        server.isBlank() -> extractor.ifBlank { "Animerco" }
        extractor.isBlank() || extractor.equals(server, ignoreCase = true) -> server
        else -> "$server · $extractor"
    }

    private fun Int.toQualityValue(): Int = when (this) {
        2160 -> Qualities.P2160.value
        1440 -> Qualities.P1440.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    companion object {
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val PAGE_SIZE_HINT = 20
        private const val MAX_LISTING_PAGES = 40
        private const val MAX_PARALLEL_SEASONS = 3
        private const val MAX_DOWNLOAD_OPTIONS = 24
        private const val MAX_DOWNLOAD_REDIRECT_STEPS = 2
    }
}
