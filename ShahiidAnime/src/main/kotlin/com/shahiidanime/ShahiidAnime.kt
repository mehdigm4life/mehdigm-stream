package com.shahiidanime

import android.util.Log
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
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
import java.net.URLEncoder
import java.util.ArrayDeque

class ShahiidAnime : MainAPI() {
    override var mainUrl = "https://shahiid-anime.net"
    override var name = "شاهد أنمي (Shahiid Anime)"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "الرئيسية",
        "$mainUrl/series/" to "الأنمي المترجم",
        "$mainUrl/seriesDubbed/" to "الأنمي المدبلج",
        "$mainUrl/anime/" to "أفلام الأنمي",
        "$mainUrl/episodes/" to "أحدث الحلقات المترجمة",
        "$mainUrl/episodesDubbed/" to "أحدث الحلقات المدبلجة",
    )

    private val requestHeaders = mapOf(
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
    )

    private enum class LinkPurpose(val arabic: String) {
        WATCH("مشاهدة"),
        DOWNLOAD("تحميل"),
    }

    private data class LinkCandidate(
        val url: String,
        val label: String,
        val referer: String,
        val purpose: LinkPurpose,
    )

    private data class ParsedPage(
        val document: Document,
        val finalUrl: String,
    )

    private suspend fun fetchPage(url: String, referer: String? = null): ParsedPage? {
        return try {
            val response = app.get(
                url,
                referer = referer ?: "$mainUrl/",
                headers = requestHeaders,
                cacheTime = 0,
            )
            val finalUrl = response.url.takeIf { it.startsWith("http", true) } ?: url
            ParsedPage(Jsoup.parse(response.text, finalUrl), finalUrl)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(name, "Page request failed: $url (${e.message})")
            null
        }
    }

    private fun absolute(rawUrl: String, baseUrl: String = mainUrl): String? =
        ShahiidAnimeParser.absoluteUrl(baseUrl, rawUrl)

    private fun archivePageUrl(rawUrl: String, page: Int): String {
        val base = rawUrl.trimEnd('/')
        return if (page <= 1) "$base/" else "$base/page/$page/"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val requestUrl = archivePageUrl(request.data, page)
        val parsed = fetchPage(requestUrl) ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val results = ShahiidAnimeParser.searchItems(parsed.document.html(), parsed.finalUrl)
            .mapNotNull { it.toSearchResponse() }
        val hasNext = ShahiidAnimeParser.hasNextPage(parsed.document.html())
        return newHomePageResponse(
            listOf(HomePageList(request.name, results)),
            hasNext = hasNext,
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val parsed = fetchPage("$mainUrl/?s=$encoded") ?: return emptyList()
        return ShahiidAnimeParser.searchItems(parsed.document.html(), parsed.finalUrl)
            .mapNotNull { it.toSearchResponse() }
    }

    private fun ShahiidAnimeParser.SearchItem.toSearchResponse(): SearchResponse {
        val rating = score
        val tvType = if (kind == ShahiidAnimeParser.ContentKind.MOVIE) TvType.AnimeMovie else TvType.Anime
        return if (tvType == TvType.AnimeMovie) {
            val title = if (dubbed) "$displayTitle — مدبلج" else displayTitle
            newMovieSearchResponse(title, url, tvType) {
                posterUrl = poster
                rating?.let { this.score = Score.from10(it) }
            }
        } else {
            newAnimeSearchResponse(displayTitle, url, tvType) {
                posterUrl = poster
                rating?.let { this.score = Score.from10(it) }
                addDubStatus(dubbed, episode)
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val pageUrl = absolute(url) ?: url
        val parsed = fetchPage(pageUrl) ?: return fallbackLoad(pageUrl)
        val kind = ShahiidAnimeParser.contentKind(parsed.finalUrl).let {
            if (it == ShahiidAnimeParser.ContentKind.OTHER) ShahiidAnimeParser.contentKind(pageUrl) else it
        }
        val details = ShahiidAnimeParser.parseDetails(parsed.document.html(), parsed.finalUrl)
        val dubbed = kind == ShahiidAnimeParser.ContentKind.SERIES_DUBBED ||
            kind == ShahiidAnimeParser.ContentKind.SEASON_DUBBED ||
            kind == ShahiidAnimeParser.ContentKind.EPISODE_DUBBED ||
            details.title.contains("مدبلج", true)

        return when (kind) {
            ShahiidAnimeParser.ContentKind.MOVIE -> buildMovie(parsed, details, dubbed)
            ShahiidAnimeParser.ContentKind.EPISODE_SUBBED,
            ShahiidAnimeParser.ContentKind.EPISODE_DUBBED -> {
                val linkedEpisodes = ShahiidAnimeParser.parseEpisodes(parsed.document.html(), parsed.finalUrl)
                val episodes = if (linkedEpisodes.isNotEmpty()) linkedEpisodes else listOfNotNull(
                    ShahiidAnimeParser.parseEpisodeNumber(details.title, parsed.finalUrl)?.let { number ->
                        ShahiidAnimeParser.EpisodeItem(
                            url = parsed.finalUrl,
                            name = "الحلقة ${formatEpisode(number)}",
                            number = number,
                            season = ShahiidAnimeParser.parseSeasonNumber(details.title),
                            dubbed = dubbed,
                        )
                    }
                )
                buildAnime(details, parsed.finalUrl, episodes)
            }
            ShahiidAnimeParser.ContentKind.SEASON_SUBBED,
            ShahiidAnimeParser.ContentKind.SEASON_DUBBED -> {
                val seasonNumber = ShahiidAnimeParser.parseSeasonNumber("${details.title} ${parsed.finalUrl}") ?: 1
                val episodes = collectSeasonEpisodes(parsed, seasonNumber, Semaphore(PAGE_FETCH_CONCURRENCY))
                buildAnime(details, parsed.finalUrl, episodes)
            }
            ShahiidAnimeParser.ContentKind.SERIES_SUBBED,
            ShahiidAnimeParser.ContentKind.SERIES_DUBBED -> buildSeries(parsed, details)
            ShahiidAnimeParser.ContentKind.OTHER -> {
                when {
                    ShahiidAnimeParser.hasPlaybackServers(parsed.document.html()) -> {
                        val episodes = ShahiidAnimeParser.parseEpisodes(parsed.document.html(), parsed.finalUrl)
                            .ifEmpty {
                                listOf(ShahiidAnimeParser.EpisodeItem(
                                    parsed.finalUrl, "الفيديو", 1f, null, dubbed
                                ))
                            }
                        buildAnime(details, parsed.finalUrl, episodes)
                    }
                    parsed.document.selectFirst("h1")?.text()?.contains("فيلم", true) == true ->
                        buildMovie(parsed, details, dubbed)
                    else -> fallbackLoad(parsed.finalUrl, details.title, details.poster, details.plot)
                }
            }
        }
    }

    private suspend fun buildSeries(
        parsed: ParsedPage,
        details: ShahiidAnimeParser.Details,
    ): LoadResponse {
        val seasonPages = collectSeasonLinks(parsed)
        val allEpisodes = LinkedHashMap<String, ShahiidAnimeParser.EpisodeItem>()
        val requestSemaphore = Semaphore(PAGE_FETCH_CONCURRENCY)

        if (seasonPages.isNotEmpty()) {
            val seasonSemaphore = Semaphore(PAGE_FETCH_CONCURRENCY)
            val seasonEpisodes = coroutineScope {
                seasonPages.mapIndexed { index, season ->
                    async {
                        seasonSemaphore.withPermit {
                            val seasonPage = requestSemaphore.withPermit {
                                fetchPage(season.url, parsed.finalUrl)
                            }
                            if (seasonPage == null) emptyList()
                            else collectSeasonEpisodes(
                                seasonPage,
                                season.number ?: (index + 1),
                                requestSemaphore,
                            )
                        }
                    }
                }.awaitAll()
            }
            seasonEpisodes.flatten().forEach { item ->
                allEpisodes.putIfAbsent(ShahiidAnimeParser.episodeIdentity(item.url), item)
            }
        }

        if (allEpisodes.isEmpty()) {
            collectSeasonEpisodes(parsed, null, requestSemaphore).forEach { item ->
                allEpisodes.putIfAbsent(ShahiidAnimeParser.episodeIdentity(item.url), item)
            }
        }

        return buildAnime(details, parsed.finalUrl, allEpisodes.values.toList())
    }

    /** Walk every linked season-card archive page, not only the first `?serie=` response. */
    private suspend fun collectSeasonLinks(initialPage: ParsedPage): List<ShahiidAnimeParser.SeasonItem> {
        val pending = ArrayDeque<Pair<String, ParsedPage?>>()
        val visited = LinkedHashSet<String>()
        val seasons = LinkedHashMap<String, ShahiidAnimeParser.SeasonItem>()
        pending.addLast(initialPage.finalUrl to initialPage)
        visited.add(ShahiidAnimeParser.seasonArchivePageKey(initialPage.finalUrl))
        val requestSemaphore = Semaphore(PAGE_FETCH_CONCURRENCY)

        while (pending.isNotEmpty()) {
            val batch = buildList {
                repeat(minOf(PAGE_FETCH_CONCURRENCY, pending.size)) {
                    add(pending.removeFirst())
                }
            }
            val loadedPages = loadPageBatch(batch, initialPage.finalUrl, requestSemaphore)
            for ((_, page) in loadedPages) {
                if (page == null) continue
                val html = page.document.html()

                ShahiidAnimeParser.parseSeasonLinks(html, page.finalUrl).forEach { season ->
                    seasons.putIfAbsent(ShahiidAnimeParser.seasonIdentity(season.url), season)
                }

                for (nextUrl in ShahiidAnimeParser.parseSeasonArchivePageLinks(html, page.finalUrl)) {
                    val key = ShahiidAnimeParser.seasonArchivePageKey(nextUrl)
                    if (key in visited || visited.size >= MAX_SEASON_ARCHIVE_PAGES) continue
                    visited.add(key)
                    pending.addLast(nextUrl to null)
                }
            }
        }
        return seasons.values.toList()
    }

    /** Walks `?epp=` pages from the starting page while keeping each episode URL only once. */
    private suspend fun collectSeasonEpisodes(
        initialPage: ParsedPage,
        seasonNumber: Int?,
        requestSemaphore: Semaphore,
    ): List<ShahiidAnimeParser.EpisodeItem> {
        val pending = ArrayDeque<Pair<String, ParsedPage?>>()
        val visited = LinkedHashSet<String>()
        val episodes = LinkedHashMap<String, ShahiidAnimeParser.EpisodeItem>()
        pending.addLast(initialPage.finalUrl to initialPage)
        visited.add(ShahiidAnimeParser.episodePageKey(initialPage.finalUrl))

        while (pending.isNotEmpty()) {
            val batch = buildList {
                repeat(minOf(PAGE_FETCH_CONCURRENCY, pending.size)) {
                    add(pending.removeFirst())
                }
            }
            val loadedPages = loadPageBatch(batch, initialPage.finalUrl, requestSemaphore)
            for ((_, page) in loadedPages) {
                if (page == null) continue
                val html = page.document.html()

                ShahiidAnimeParser.parseEpisodes(html, page.finalUrl, seasonNumber).forEach { episode ->
                    episodes.putIfAbsent(ShahiidAnimeParser.episodeIdentity(episode.url), episode)
                }

                for (nextUrl in ShahiidAnimeParser.parseEpisodePageLinks(html, page.finalUrl)) {
                    val key = ShahiidAnimeParser.episodePageKey(nextUrl)
                    if (key in visited || visited.size >= MAX_EPISODE_PAGES) continue
                    visited.add(key)
                    pending.addLast(nextUrl to null)
                }
            }
        }
        return episodes.values.toList()
    }

    private suspend fun loadPageBatch(
        batch: List<Pair<String, ParsedPage?>>,
        referer: String,
        requestSemaphore: Semaphore,
    ): List<Pair<String, ParsedPage?>> = coroutineScope {
        batch.map { (url, cachedPage) ->
            async {
                val page = cachedPage ?: requestSemaphore.withPermit { fetchPage(url, referer) }
                url to page
            }
        }.awaitAll()
    }

    private suspend fun buildMovie(
        parsed: ParsedPage,
        details: ShahiidAnimeParser.Details,
        dubbed: Boolean,
    ): LoadResponse = newMovieLoadResponse(
        details.title.ifBlank { "Shahiid Anime" },
        parsed.finalUrl,
        TvType.AnimeMovie,
        parsed.finalUrl,
    ) {
        posterUrl = details.poster
        plot = details.plot
        year = details.year
        tags = if (dubbed && details.tags.none { it.equals("مدبلج", true) }) details.tags + "مدبلج" else details.tags
    }

    private suspend fun buildAnime(
        details: ShahiidAnimeParser.Details,
        url: String,
        rawEpisodes: List<ShahiidAnimeParser.EpisodeItem>,
    ): LoadResponse = newAnimeLoadResponse(
        details.title.ifBlank { "Shahiid Anime" },
        url,
        if (details.isOva) TvType.OVA else TvType.Anime,
    ) {
        posterUrl = details.poster
        plot = details.plot
        year = details.year
        tags = details.tags
        val episodes = rawEpisodes.distinctBy { ShahiidAnimeParser.episodeIdentity(it.url) }
            .sortedWith(compareBy<ShahiidAnimeParser.EpisodeItem> { it.season ?: 0 }.thenBy { it.number })
            .map { item ->
                newEpisode(item.url) {
                    name = item.name
                    episode = item.number.toInt()
                    season = item.season
                    posterUrl = details.poster
                }
            }
        val dubbedUrls = rawEpisodes.filter { it.dubbed }
            .map { ShahiidAnimeParser.episodeIdentity(it.url) }
            .toSet()
        addEpisodes(DubStatus.Subbed, episodes.filterNot { ShahiidAnimeParser.episodeIdentity(it.data) in dubbedUrls })
        addEpisodes(DubStatus.Dubbed, episodes.filter { ShahiidAnimeParser.episodeIdentity(it.data) in dubbedUrls })
    }

    private suspend fun fallbackLoad(
        url: String,
        title: String = "Shahiid Anime",
        poster: String? = null,
        plot: String? = null,
    ): LoadResponse = newAnimeLoadResponse(title, url, TvType.Anime) {
        posterUrl = poster
        this.plot = plot
    }

    private fun formatEpisode(number: Float): String =
        if (number % 1f == 0f) number.toInt().toString() else number.toString()

    // ---------------------------------------------------------------------
    // Watch servers and download table
    // ---------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = absolute(data) ?: return false
        val initial = fetchPage(pageUrl, "$mainUrl/") ?: return false
        val candidates = LinkedHashMap<String, LinkCandidate>()

        fun addCandidate(urlRaw: String, label: String, referer: String, purpose: LinkPurpose) {
            val url = absolute(urlRaw, referer) ?: return
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
            if (ShahiidAnimeParser.isShahiidUrl(url) &&
                ShahiidAnimeParser.downloadIdFromUrl(url) == null &&
                !ShahiidAnimeParser.isMediaUrl(url)
            ) return
            if (label.contains("TunePk", true) || url.contains("tunepk", true)) return
            val identity = "${purpose.name}|${url.lowercase()}"
            candidates.putIfAbsent(identity, LinkCandidate(url, label.ifBlank { "Shahiid Anime" }, referer, purpose))
        }

        val requestedDownloadId = ShahiidAnimeParser.downloadIdFromUrl(initial.finalUrl)
            ?: ShahiidAnimeParser.downloadIdFromUrl(pageUrl)
        if (requestedDownloadId != null) {
            ShahiidAnimeParser.parseDownloadLinks(initial.document.html(), initial.finalUrl).forEach {
                addCandidate(it.url, it.label, initial.finalUrl, LinkPurpose.DOWNLOAD)
            }
        } else {
            ShahiidAnimeParser.parsePageCandidates(initial.document.html(), initial.finalUrl).forEach {
                addCandidate(it.url, it.label, initial.finalUrl, LinkPurpose.WATCH)
            }

            val serverButtons = ShahiidAnimeParser.parseServerButtons(initial.document.html())
            for (server in serverButtons) {
                val ajaxUrl = buildServerAjaxUrl(server)
                val response = fetchPage(ajaxUrl, initial.finalUrl) ?: continue
                val iframeUrl = ShahiidAnimeParser.extractIframeUrl(response.document.html(), response.finalUrl)
                    ?: ShahiidAnimeParser.extractIframeUrl(response.document.body().html(), response.finalUrl)
                    ?: continue
                addCandidate(iframeUrl, server.name, initial.finalUrl, LinkPurpose.WATCH)
            }

            // Some movie pages expose download mirrors inline; episode pages usually point to
            // a dedicated ?download=<post-id> page, so support both forms.
            ShahiidAnimeParser.parseDownloadLinks(initial.document.html(), initial.finalUrl)
                .filter { isDownloadLabel(it.label) }
                .forEach { addCandidate(it.url, it.label, initial.finalUrl, LinkPurpose.DOWNLOAD) }

            val downloadIds = ShahiidAnimeParser.downloadIds(initial.document.html(), initial.finalUrl)
                .distinct().take(MAX_DOWNLOAD_PAGES)
            for (id in downloadIds) {
                val downloadUrl = "$mainUrl/?download=${URLEncoder.encode(id, "UTF-8")}"
                if (downloadUrl.trimEnd('/') == initial.finalUrl.trimEnd('/')) continue
                val downloadPage = fetchPage(downloadUrl, initial.finalUrl) ?: continue
                ShahiidAnimeParser.parseDownloadLinks(downloadPage.document.html(), downloadPage.finalUrl)
                    .forEach { addCandidate(it.url, it.label, downloadPage.finalUrl, LinkPurpose.DOWNLOAD) }
            }
        }

        if (candidates.isEmpty()) {
            Log.w(name, "No player or download candidates on $pageUrl")
            return false
        }

        val emitted = HashSet<String>()
        var found = false
        for (candidate in candidates.values) {
            val emittedBefore = emitted.size
            val pendingLinks = java.util.Collections.synchronizedList(ArrayList<ExtractorLink>())
            val collectLink: (ExtractorLink) -> Unit = { pendingLinks.add(it) }

            suspend fun flushPendingLinks() {
                val queued = synchronized(pendingLinks) {
                    pendingLinks.toList().also { pendingLinks.clear() }
                }
                for (extracted in queued) {
                    val identity = "${candidate.purpose.name}|${extracted.url.lowercase()}"
                    if (!emitted.add(identity)) continue
                    val finalName = displayLinkName(candidate, extracted.name, extracted.quality)
                    val wrapped = newExtractorLink(
                        source = name,
                        name = finalName,
                        url = extracted.url,
                        type = extracted.type,
                    ) {
                        referer = extracted.referer.ifBlank { candidate.referer }
                        quality = extracted.quality
                        headers = extracted.headers
                        extractorData = extracted.extractorData
                    }
                    callback(wrapped)
                    found = true
                }
            }

            try {
                when {
                    ShahiidAnimeParser.isMediaUrl(candidate.url) -> emitDirect(candidate, collectLink)
                    ShahiidAnimeParser.isMegaMaxUrl(candidate.url, candidate.label) ->
                        ShahiidMegaMaxExtractor().getUrl(candidate.url, candidate.referer, subtitleCallback, collectLink)
                    else -> loadExtractor(candidate.url, candidate.referer, subtitleCallback, collectLink)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w(name, "Extractor failed (${candidate.label}): ${candidate.url}", e)
            }
            flushPendingLinks()

            // A few providers put the real source in a lightweight iframe page that has no
            // CloudStream extractor registered. Inspect it once for direct HLS/MP4 fallbacks.
            if (candidate.url == pageUrl || ShahiidAnimeParser.isMediaUrl(candidate.url)) continue
            if (emitted.size == emittedBefore) {
                val embedPage = fetchPage(candidate.url, candidate.referer) ?: continue
                ShahiidAnimeParser.parsePageCandidates(embedPage.document.html(), embedPage.finalUrl)
                    .filter { ShahiidAnimeParser.isMediaUrl(it.url) }
                    .forEach { media ->
                        val direct = candidate.copy(url = media.url, label = "${candidate.label} ${media.label}")
                        emitDirect(direct, collectLink)
                    }
                flushPendingLinks()
            }
        }
        return found
    }

    private fun buildServerAjaxUrl(server: ShahiidAnimeParser.ServerButton): String {
        val params = linkedMapOf(
            "action" to "codecanal_ajax_request",
            "post" to server.post,
            "frameserver" to server.frameServer,
            "serv" to server.server,
        )
        return "$mainUrl/wp-admin/admin-ajax.php?" + params.entries.joinToString("&") {
            "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
    }

    private suspend fun emitDirect(candidate: LinkCandidate, callback: (ExtractorLink) -> Unit) {
        val type = when {
            candidate.url.contains(".m3u8", true) || candidate.url.contains(".m3u?", true) ||
                candidate.url.contains("/master.txt", true) -> ExtractorLinkType.M3U8
            candidate.url.substringBefore('?').endsWith(".mpd", true) -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }
        val quality = ShahiidAnimeParser.qualityHint(candidate.label)
            .takeIf { it > 0 } ?: Qualities.Unknown.value
        callback(
            newExtractorLink(
                source = name,
                name = "${candidate.purpose.arabic} — ${candidate.label}",
                url = candidate.url,
                type = type,
            ) {
                referer = candidate.referer
                this.quality = quality
            }
        )
    }

    private fun displayLinkName(candidate: LinkCandidate, extractedName: String, extractedQuality: Int): String {
        val quality = when {
            extractedQuality > 0 && extractedQuality != Qualities.Unknown.value -> " ${extractedQuality}p"
            ShahiidAnimeParser.qualityHint(candidate.label) > 0 -> " ${ShahiidAnimeParser.qualityHint(candidate.label)}p"
            else -> ""
        }
        val details = extractedName.takeIf { it.isNotBlank() && !it.equals(candidate.label, true) }
            ?.let { " — $it" }.orEmpty()
        return "${candidate.purpose.arabic} — ${candidate.label}$details$quality"
    }

    private fun isDownloadLabel(label: String): Boolean = listOf(
        "تحميل", "download", "megamax", "share4max", "gofile", "up-4ever", "up4ever", "leech"
    ).any { label.contains(it, ignoreCase = true) }

    companion object {
        private const val TAG = "ShahiidAnime"
        private const val PAGE_FETCH_CONCURRENCY = 4
        private const val MAX_SEASON_ARCHIVE_PAGES = 1000
        private const val MAX_EPISODE_PAGES = 1000
        private const val MAX_DOWNLOAD_PAGES = 3
    }
}
