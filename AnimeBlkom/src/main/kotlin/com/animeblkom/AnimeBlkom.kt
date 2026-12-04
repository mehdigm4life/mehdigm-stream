package com.animeblkom

import android.content.Context
import android.webkit.WebSettings
import com.lagradost.cloudstream3.DubStatus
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
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

class AnimeBlkom(private val context: Context) : MainAPI() {
    override var mainUrl = AnimeBlkomParser.SITE_URL
    override var name = "أنمي بالكوم (AnimeBlkom)"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val userAgent: String by lazy {
        runCatching {
            WebSettings.getDefaultUserAgent(context)
                .replace("; wv)", ")")
                .replace("Version/4.0 ", "")
                .replace(" Version/4.0", "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }.getOrNull()?.takeIf(String::isNotBlank) ?: DEFAULT_USER_AGENT
    }

    override val mainPage = mainPageOf(
        "home" to "آخر الحلقات",
        "animes-list" to "كل الأنمي",
        "animes-list?genres=action" to "أنمي أكشن",
        "anime-list" to "المسلسلات",
        "anime-list?sort_by=released_at&sort_dir=desc" to "أحدث الإضافات",
        "movie-list" to "الأفلام",
        "ova-list" to "الأوفا",
        "ona-list" to "الأونا",
        "special-list" to "الحلقات الخاصة",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val currentPage = page.coerceAtLeast(1)
        if (request.data == "home") {
            if (currentPage > 1) {
                return newHomePageResponse(
                    listOf(HomePageList(request.name, emptyList())),
                    hasNext = false,
                )
            }
            val html = fetchText(mainUrl, "$mainUrl/")
                ?: return newHomePageResponse(listOf(HomePageList(request.name, emptyList())), hasNext = false)
            val items = AnimeBlkomParser.parseHomeEpisodes(html, mainUrl).map(::toHomeSearchResponse)
            return newHomePageResponse(listOf(HomePageList(request.name, items)), hasNext = false)
        }

        val catalogRequest = request.data.trim().trim('/')
        val catalogPath = catalogRequest.substringBefore('?')
        if (catalogPath !in CATALOG_PATHS) {
            return newHomePageResponse(listOf(HomePageList(request.name, emptyList())), hasNext = false)
        }
        val catalogUrl = AnimeBlkomParser.catalogUrl(catalogRequest, currentPage, mainUrl)
        val html = fetchText(catalogUrl, "$mainUrl/")
            ?: return newHomePageResponse(listOf(HomePageList(request.name, emptyList())), hasNext = false)
        val results = AnimeBlkomParser.parseCatalogItems(html, catalogUrl).map(::toSearchResponse)
        val hasNext = AnimeBlkomParser.hasNextPage(html, currentPage, results.size)
        return newHomePageResponse(listOf(HomePageList(request.name, results)), hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val term = query.trim()
        if (term.isBlank()) return newSearchResponseList(emptyList(), hasNext = false)

        val currentPage = page.coerceAtLeast(1)
        val searchUrl = AnimeBlkomParser.searchUrl(term, currentPage, mainUrl)
        val html = fetchText(searchUrl, "$mainUrl/")
            ?: return newSearchResponseList(emptyList(), hasNext = false)
        val results = AnimeBlkomParser.parseCatalogItems(html, searchUrl).map(::toSearchResponse)
        val hasNext = AnimeBlkomParser.hasNextPage(html, currentPage, results.size)
        return newSearchResponseList(results, hasNext = hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        var pageUrl = AnimeBlkomParser.absoluteUrl(url, mainUrl) ?: return null
        var html = fetchText(pageUrl, "$mainUrl/") ?: return null

        val detailUrl = AnimeBlkomParser.findDetailUrlFromWatch(html, pageUrl)
            ?: AnimeBlkomParser.fallbackAnimeUrlForWatch(pageUrl, mainUrl)
        if (detailUrl != null && detailUrl != pageUrl) {
            val detailHtml = fetchText(detailUrl, pageUrl)
            if (!detailHtml.isNullOrBlank()) {
                pageUrl = detailUrl
                html = detailHtml
            }
        }

        val details = AnimeBlkomParser.parseTitlePage(html, pageUrl) ?: return null
        val score = details.score?.let { runCatching { Score.from10(it) }.getOrNull() }

        if (details.kind == AnimeBlkomKind.MOVIE) {
            val watchUrl = details.episodes.firstOrNull()?.url ?: return null
            return newMovieLoadResponse(details.title, details.url, TvType.AnimeMovie, watchUrl) {
                this.posterUrl = details.posterUrl
                this.plot = details.plot
                this.year = details.year
                this.tags = details.tags
                if (score != null) this.score = score
            }
        }

        val episodes = details.episodes.map { item ->
            newEpisode(item.url) {
                this.name = item.name
                this.episode = item.number
                this.posterUrl = details.posterUrl
            }
        }
        val type = when (details.kind) {
            AnimeBlkomKind.ANIME -> TvType.Anime
            AnimeBlkomKind.MOVIE -> TvType.AnimeMovie
            AnimeBlkomKind.OVA -> TvType.OVA
        }
        return newAnimeLoadResponse(details.title, details.url, type) {
            this.posterUrl = details.posterUrl
            this.plot = details.plot
            this.year = details.year
            this.tags = details.tags
            if (score != null) this.score = score
            this.showStatus = when (details.status) {
                "ongoing" -> ShowStatus.Ongoing
                "completed" -> ShowStatus.Completed
                else -> null
            }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val watchUrl = AnimeBlkomParser.absoluteUrl(data, mainUrl) ?: return false
        val watchHtml = fetchText(watchUrl, "$mainUrl/") ?: return false
        val watchCandidates = AnimeBlkomParser.parseSourceCandidates(watchHtml, watchUrl)
        val episodeNumber = AnimeBlkomParser.episodeNumberFromWatchUrl(watchUrl, mainUrl)
        val titlePageUrl = AnimeBlkomParser.findDetailUrlFromWatch(watchHtml, watchUrl)
            ?: AnimeBlkomParser.fallbackAnimeUrlForWatch(watchUrl, mainUrl)
        val downloadPageUrl = titlePageUrl?.let { "${it.trimEnd('/')}/download" }
        val downloadPageHtml = if (episodeNumber != null && downloadPageUrl != null &&
            watchCandidates.none { it.isDownload }
        ) fetchText(downloadPageUrl, watchUrl) else null
        val downloadCandidates = if (episodeNumber != null && downloadPageHtml != null && downloadPageUrl != null) {
            AnimeBlkomParser.parseSourceCandidates(downloadPageHtml, downloadPageUrl, episodeNumber)
        } else {
            emptyList()
        }
        val candidates = LinkedHashMap<String, AnimeBlkomSourceCandidate>().apply {
            (watchCandidates + downloadCandidates).forEach { candidate ->
                val key = candidate.url.substringBefore('#')
                val previous = get(key)
                put(
                    key,
                    if (previous == null) candidate else previous.copy(
                        label = previous.label.takeIf(String::isNotBlank) ?: candidate.label,
                        qualityHint = previous.qualityHint ?: candidate.qualityHint,
                        isDownload = previous.isDownload || candidate.isDownload,
                        mimeType = previous.mimeType ?: candidate.mimeType,
                        episodeNumber = previous.episodeNumber ?: candidate.episodeNumber,
                        referer = if (candidate.isDownload) candidate.referer else previous.referer,
                    ),
                )
            }
        }.values.toList()
        val downloadSources = if (episodeNumber != null && downloadPageHtml != null && downloadPageUrl != null) {
            AnimeBlkomParser.parseMediaSources(downloadPageHtml, downloadPageUrl, episodeNumber)
        } else {
            emptyList()
        }

        val emittedLinks = ConcurrentHashMap.newKeySet<String>()
        val emittedSubtitles = ConcurrentHashMap.newKeySet<String>()
        val linkLock = Any()
        val subtitleLock = Any()
        val safeCallback: (ExtractorLink) -> Unit = { link ->
            if (link.url.isNotBlank() && emittedLinks.add(link.url)) {
                synchronized(linkLock) { callback(link) }
            }
        }
        val safeSubtitleCallback: (SubtitleFile) -> Unit = { subtitle ->
            if (subtitle.url.isNotBlank() && emittedSubtitles.add(subtitle.url)) {
                synchronized(subtitleLock) { subtitleCallback(subtitle) }
            }
        }

        val directCandidates = candidates.filter {
            AnimeBlkomParser.mediaType(it.url, it.mimeType) != null
        }
        directCandidates.forEach { candidate ->
            val type = AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType) ?: return@forEach
            emitDirectMedia(
                candidate.url,
                candidate.label,
                candidate.qualityHint,
                type,
                candidate.referer,
                safeCallback,
                isDownload = candidate.isDownload,
            )
        }

        // Also handle streams embedded directly in the watch document before trying host extractors.
        AnimeBlkomParser.parseMediaSources(watchHtml, watchUrl).forEach { source ->
            emitDirectMedia(source.url, source.label, source.qualityHint, source.type, watchUrl, safeCallback)
        }
        downloadSources.forEach { source ->
            emitDirectMedia(
                source.url,
                source.label,
                source.qualityHint,
                source.type,
                downloadPageUrl ?: watchUrl,
                safeCallback,
                isDownload = true,
            )
        }
        val resolverCandidates = candidates.filter {
            AnimeBlkomParser.mediaType(it.url, it.mimeType) == null
        }
        if (resolverCandidates.isEmpty()) return emittedLinks.isNotEmpty()

        val semaphore = Semaphore(4)
        supervisorScope {
            resolverCandidates.map { candidate ->
                async {
                    try {
                        semaphore.withPermit {
                            resolveCandidate(candidate, candidate.referer, safeSubtitleCallback, safeCallback)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A failing or offline host must not cancel extraction for other servers.
                    }
                }
            }.awaitAll()
        }
        return emittedLinks.isNotEmpty()
    }

    private suspend fun resolveCandidate(
        candidate: AnimeBlkomSourceCandidate,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val directType = AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType)
        if (directType != null) {
            emitDirectMedia(
                candidate.url,
                candidate.label,
                candidate.qualityHint,
                directType,
                refererUrl,
                callback,
                isDownload = candidate.isDownload,
            )
            return
        }

        if (isBlkomPlayer(candidate.url)) {
            val playerHtml = fetchText(candidate.url, refererUrl)
            if (!playerHtml.isNullOrBlank()) {
                AnimeBlkomParser.parseMediaSources(playerHtml, candidate.url).forEach { source ->
                    emitDirectMedia(
                        source.url,
                        source.label.ifBlank { candidate.label },
                        source.qualityHint ?: candidate.qualityHint,
                        source.type,
                        candidate.url,
                        callback,
                        isDownload = candidate.isDownload,
                    )
                }
            }
        }

        try {
            loadExtractor(candidate.url, refererUrl, subtitleCallback, callback)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep resolving the remaining providers when a single host is offline or unsupported.
        }
    }

    private suspend fun emitDirectMedia(
        url: String,
        serverName: String,
        qualityHint: String?,
        type: AnimeBlkomMediaType,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        isDownload: Boolean = false,
    ) {
        val extractorType = when (type) {
            AnimeBlkomMediaType.M3U8 -> ExtractorLinkType.M3U8
            AnimeBlkomMediaType.DASH -> ExtractorLinkType.DASH
            AnimeBlkomMediaType.VIDEO -> ExtractorLinkType.VIDEO
        }
        val quality = when (AnimeBlkomParser.qualityValue(qualityHint, url)) {
            2160 -> Qualities.P2160.value
            1440 -> Qualities.P1440.value
            1080 -> Qualities.P1080.value
            720 -> Qualities.P720.value
            480 -> Qualities.P480.value
            360 -> Qualities.P360.value
            240 -> Qualities.P240.value
            else -> Qualities.Unknown.value
        }
        val displayName = if (isDownload) "تحميل $serverName" else serverName
        callback(
            newExtractorLink(
                source = "AnimeBlkom - $serverName",
                name = displayName + qualityHint?.let { " - $it" }.orEmpty(),
                url = url,
                type = extractorType,
            ) {
                this.referer = referer
                this.headers = buildMap {
                    put("User-Agent", userAgent)
                    put("Referer", referer)
                }
                this.quality = quality
            },
        )
    }

    private suspend fun fetchText(url: String, referer: String?): String? {
        return try {
            val response = app.get(url, headers = requestHeaders(referer))
            if (!response.isSuccessful) null else response.text.takeIf(String::isNotBlank)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun requestHeaders(referer: String?): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        put("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
        referer?.takeIf(String::isNotBlank)?.let { put("Referer", it) }
    }

    private fun isBlkomPlayer(url: String): Boolean {
        val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrDefault("")
        return AnimeBlkomParser.isSiteUrl(url) &&
            listOf("/embed", "/player", "/video").any { path == it || path.startsWith("$it/") }
    }

    private fun toSearchResponse(item: AnimeBlkomCatalogItem): SearchResponse {
        val type = when (item.kind) {
            AnimeBlkomKind.ANIME -> TvType.Anime
            AnimeBlkomKind.MOVIE -> TvType.AnimeMovie
            AnimeBlkomKind.OVA -> TvType.OVA
        }
        return newAnimeSearchResponse(item.title, item.url, type) {
            this.posterUrl = item.posterUrl
            item.score?.let { rating -> this.score = runCatching { Score.from10(rating) }.getOrNull() }
        }
    }

    private fun toHomeSearchResponse(item: AnimeBlkomHomeItem): SearchResponse =
        newAnimeSearchResponse(item.title, item.watchUrl, TvType.Anime) {
            this.posterUrl = item.posterUrl
        }

    private companion object {
        const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        val CATALOG_PATHS = setOf("animes-list", "anime-list", "movie-list", "ova-list", "ona-list", "special-list")
    }
}
