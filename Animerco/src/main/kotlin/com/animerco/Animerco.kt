package com.animerco

import android.content.Context
import android.util.Log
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
        registerExtractorAPI(AnimercoVideaExtractor())
    }
}

/** CloudStream adapter for Animerco's anime, season, episode, and movie pages. */
class Animerco : MainAPI() {
    private data class ResolvedTarget(
        val url: String,
        val quality: Int? = null,
        val qualityLabel: String? = null,
        val referer: String? = null,
        val headers: Map<String, String> = emptyMap(),
    )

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

    private val imageHeaders: Map<String, String>
        get() = mapOf("User-Agent" to BROWSER_UA, "Referer" to "$mainUrl/")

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
                this.posterHeaders = imageHeaders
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
                this.posterHeaders = imageHeaders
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
            collectPagedRecords(
                firstDocument = document,
                firstUrl = pageUrl,
                parsePage = { page, pageUrl -> AnimercoParser.parseSeasonRefs(page, pageUrl) },
                key = { it.url },
            )
        }

        val episodeRefs = if (seasonRefs.isEmpty()) {
            collectPagedRecords(
                firstDocument = document,
                firstUrl = pageUrl,
                parsePage = { page, pageUrl -> AnimercoParser.parseEpisodes(page, pageUrl, 1) },
                key = { it.url },
            )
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
                            collectPagedRecords(
                                firstDocument = seasonDocument,
                                firstUrl = season.url,
                                parsePage = { page, pageUrl ->
                                    AnimercoParser.parseEpisodes(page, pageUrl, season.number)
                                },
                                key = { it.url },
                            )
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
                    this.posterUrl = item.poster ?: metadata.poster
                }
            }

        return newTvSeriesLoadResponse(metadata.title, pageUrl, TvType.Anime, uniqueEpisodes) {
            this.posterUrl = metadata.poster
            this.posterHeaders = imageHeaders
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

    private suspend fun <T> collectPagedRecords(
        firstDocument: Document,
        firstUrl: String,
        parsePage: (Document, String) -> List<T>,
        key: (T) -> String,
    ): List<T> {
        val collected = LinkedHashMap<String, T>()
        val visited = HashSet<String>()
        var currentDocument = firstDocument
        var currentUrl = firstDocument.baseUri().ifBlank { firstUrl }
        var pagesRead = 0

        while (pagesRead < MAX_SERIES_PAGES) {
            val currentKey = currentUrl.substringBefore('#')
            if (!visited.add(currentKey)) break
            pagesRead++

            for (record in parsePage(currentDocument, currentUrl)) {
                val recordKey = key(record)
                if (recordKey !in collected) collected[recordKey] = record
            }

            val nextUrl = AnimercoParser.nextPageUrl(currentDocument, currentUrl) ?: break
            if (nextUrl.substringBefore('#') in visited) break
            val nextDocument = getDocument(nextUrl, currentUrl) ?: break
            currentUrl = nextDocument.baseUri().ifBlank { nextUrl }
            currentDocument = nextDocument
        }
        return collected.values.toList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = AnimercoParser.absoluteUrl(data, "$mainUrl/")?.substringBefore('#') ?: return false
        if (isInternalBridgeUrl(pageUrl)) return false
        val document = getDocument(pageUrl, pageUrl) ?: return false
        val pageKind = AnimercoParser.pageKind(pageUrl)
        // DooPlay routes TV episodes through player_ajax with type=tv, not type=episode.
        val defaultType = if (pageKind == AnimercoParser.PageKind.MOVIE) "movie" else "tv"
        val playerOptions = AnimercoParser.parsePlayerOptions(document, defaultType)
        Log.i(
            LOG_TAG,
            "Parsed player options: total=${playerOptions.size}, ajax=${playerOptions.count { it.postId.isNotBlank() && it.number.isNotBlank() }}",
        )
        val emittedKeys = HashSet<String>()
        var found = false

        suspend fun resolveAndEmitOptionTarget(
            option: AnimercoParser.PlayerOption,
            rawTarget: String,
        ): Boolean {
            val targetHost = runCatching { URI(rawTarget).host.orEmpty() }.getOrDefault("unknown")
            Log.i(LOG_TAG, "Server '${option.name}' target host=$targetHost")
            val targets = when {
                isInternalPlayerPage(rawTarget) -> resolvePlayerPage(rawTarget, pageUrl)
                isInternalDownloadPage(rawTarget) -> resolveDownloadUrl(rawTarget, pageUrl)
                isInternalAnimercoUrl(rawTarget) && !looksLikeDirectMedia(rawTarget) -> emptyList()
                else -> listOf(ResolvedTarget(rawTarget))
            }
            var emittedAny = false
            for (target in targets) {
                val emitted = emitTarget(
                    target = target.url,
                    referer = target.referer ?: pageUrl,
                    label = playerTargetLabel(option.name, target.qualityLabel),
                    quality = target.quality ?: option.quality,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                    emittedKeys = emittedKeys,
                    extraHeaders = target.headers,
                )
                if (emitted) {
                    found = true
                    emittedAny = true
                }
            }
            return emittedAny
        }

        for (option in playerOptions) {
            val directTarget = option.directUrl
            if (directTarget != null && resolveAndEmitOptionTarget(option, directTarget)) continue

            // Current Animerco episode tabs expose both a time-limited signed /player URL and
            // DooPlay's AJAX metadata. If the signed URL has expired or cannot be resolved,
            // retry through player_ajax before reporting that this episode has no links.
            if (option.postId.isBlank() || option.number.isBlank()) {
                if (directTarget == null) Log.i(LOG_TAG, "No target for server '${option.name}'")
                continue
            }
            val ajaxTarget = getPlayerAjaxUrl(option, pageUrl)
            if (ajaxTarget == null) {
                if (directTarget == null) Log.i(LOG_TAG, "No target for server '${option.name}'")
                continue
            }
            if (ajaxTarget == directTarget) continue
            Log.i(LOG_TAG, "Retrying server '${option.name}' through player_ajax after direct target did not resolve")
            resolveAndEmitOptionTarget(option, ajaxTarget)
        }

        // Some episode templates expose the active iframe/player only in the page container,
        // without the older DooPlay server-tab classes or AJAX attributes.
        for (inlineTarget in AnimercoParser.parseInlinePlayerTargets(document, pageUrl)) {
            val targets = when {
                isInternalPlayerPage(inlineTarget.url) -> resolvePlayerPage(inlineTarget.url, pageUrl)
                isInternalDownloadPage(inlineTarget.url) -> resolveDownloadUrl(inlineTarget.url, pageUrl)
                isInternalAnimercoUrl(inlineTarget.url) && !looksLikeDirectMedia(inlineTarget.url) -> emptyList()
                else -> listOf(ResolvedTarget(inlineTarget.url, inlineTarget.quality, inlineTarget.qualityLabel))
            }
            for (target in targets) {
                val emitted = emitTarget(
                    target = target.url,
                    referer = target.referer ?: pageUrl,
                    label = playerTargetLabel("مشغل الصفحة", target.qualityLabel),
                    quality = target.quality ?: inlineTarget.quality,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                    emittedKeys = emittedKeys,
                    extraHeaders = target.headers,
                )
                if (emitted) found = true
            }
        }

        // The site publishes quality-specific download rows behind a countdown/redirect page.
        // Never pass those Animerco HTML endpoints to ExoPlayer as if they were media files.
        for (download in AnimercoParser.parseDownloadOptions(document, pageUrl).take(MAX_DOWNLOAD_OPTIONS)) {
            val targets = resolveDownloadUrl(download.url, pageUrl)
            for (target in targets) {
                val emitted = emitTarget(
                    target = target.url,
                    referer = target.referer ?: pageUrl,
                    label = playerTargetLabel(
                        if (download.label.equals("تحميل", ignoreCase = true)) "تحميل" else "تحميل · ${download.label}",
                        target.qualityLabel,
                    ),
                    quality = target.quality ?: download.quality,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                    emittedKeys = emittedKeys,
                    extraHeaders = target.headers,
                )
                if (emitted) found = true
            }
        }
        return found
    }

    private suspend fun getPlayerAjaxUrl(option: AnimercoParser.PlayerOption, pageUrl: String): String? {
        if (option.postId.isBlank() || option.number.isBlank()) {
            Log.i(LOG_TAG, "Skip AJAX for '${option.name}': missing post/number metadata")
            return null
        }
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
            val target = if (response.isSuccessful) {
                AnimercoParser.parseEmbedUrl(response.text, pageUrl)
            } else {
                null
            }
            Log.i(LOG_TAG, "AJAX '${option.name}': success=${response.isSuccessful}, target=${target != null}")
            target
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.i(LOG_TAG, "AJAX '${option.name}' failed: ${error::class.simpleName}")
            null
        }
    }

    /** Resolve the site's signed player wrapper before handing anything to CloudStream's extractors. */
    private suspend fun resolvePlayerPage(startUrl: String, pageUrl: String): List<ResolvedTarget> =
        resolvePlayerPage(startUrl, pageUrl, 0)

    private suspend fun resolvePlayerPage(startUrl: String, pageUrl: String, depth: Int): List<ResolvedTarget> {
        if (depth >= MAX_BRIDGE_CHAIN_STEPS) return emptyList()
        var currentUrl = AnimercoParser.absoluteUrl(startUrl, pageUrl) ?: return emptyList()
        var requestReferer = pageUrl
        val visited = HashSet<String>()

        for (step in 0 until MAX_PLAYER_UNWRAP_STEPS) {
            if (!visited.add(currentUrl)) return emptyList()
            val response = try {
                app.get(
                    currentUrl,
                    headers = pageHeaders,
                    referer = requestReferer,
                    allowRedirects = false,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return emptyList()
            }

            val responseUrl = response.url.ifBlank { currentUrl }
            val location = (response.headers["Location"] ?: response.headers["location"])
                ?.takeIf(String::isNotBlank)
                ?.let { AnimercoParser.absoluteUrl(it, responseUrl) }
            if (location != null) {
                if (AnimercoProviderParser.isIgnoredTarget(location)) return emptyList()
                if (isExternalUrl(location)) return listOf(ResolvedTarget(location, referer = playerOriginReferer()))
                if (isInternalDownloadPage(location)) return resolveDownloadUrl(location, responseUrl, depth + 1)
                if (looksLikeDirectMedia(location) && !isInternalBridgeUrl(location)) {
                    return listOf(ResolvedTarget(location, referer = playerOriginReferer()))
                }
                if (!isInternalBridgeUrl(location) || sameResource(location, currentUrl)) return emptyList()
                requestReferer = currentUrl
                currentUrl = location
                continue
            }

            if (!AnimercoProviderParser.isIgnoredTarget(responseUrl) &&
                (isExternalUrl(responseUrl) || (looksLikeDirectMedia(responseUrl) && !isInternalBridgeUrl(responseUrl)))
            ) {
                return listOf(ResolvedTarget(responseUrl, referer = playerOriginReferer()))
            }
            if (!sameResource(responseUrl, currentUrl)) {
                if (!isInternalBridgeUrl(responseUrl)) return emptyList()
                requestReferer = currentUrl
                currentUrl = responseUrl
                continue
            }

            val targets = AnimercoParser.parsePlayerTargetDetails(response.text, responseUrl)
            val playableTargets = targets.filter {
                !AnimercoProviderParser.isIgnoredTarget(it.url) &&
                    (isExternalUrl(it.url) || (looksLikeDirectMedia(it.url) && !isInternalBridgeUrl(it.url)))
            }
            if (playableTargets.isNotEmpty()) {
                return playableTargets.distinctBy { "${it.url}|${it.quality ?: it.qualityLabel.orEmpty()}" }
                    .map { target ->
                        ResolvedTarget(
                            url = target.url,
                            quality = target.quality,
                            qualityLabel = target.qualityLabel,
                            referer = playerOriginReferer(),
                        )
                    }
            }

            val nextBridge = targets.firstOrNull { isInternalBridgeUrl(it.url) }?.url ?: return emptyList()
            if (sameResource(nextBridge, currentUrl)) return emptyList()
            if (isInternalDownloadPage(nextBridge)) {
                return resolveDownloadUrl(nextBridge, responseUrl, depth + 1)
            }
            requestReferer = responseUrl
            currentUrl = nextBridge
        }
        return emptyList()
    }

    /** Resolve /download/start and its signed countdown page; unresolved HTML is never a media link. */
    private suspend fun resolveDownloadUrl(startUrl: String, pageUrl: String): List<ResolvedTarget> =
        resolveDownloadUrl(startUrl, pageUrl, 0)

    private suspend fun resolveDownloadUrl(startUrl: String, pageUrl: String, depth: Int): List<ResolvedTarget> {
        if (depth >= MAX_BRIDGE_CHAIN_STEPS) return emptyList()
        var currentUrl = AnimercoParser.absoluteUrl(startUrl, pageUrl) ?: return emptyList()
        if (isInternalPlayerPage(currentUrl)) return resolvePlayerPage(currentUrl, pageUrl, depth + 1)
        var requestReferer = pageUrl
        val visited = HashSet<String>()

        for (step in 0 until MAX_DOWNLOAD_REDIRECT_STEPS) {
            if (!visited.add(currentUrl)) return emptyList()
            val response = try {
                app.get(
                    currentUrl,
                    headers = pageHeaders,
                    referer = requestReferer,
                    allowRedirects = false,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return emptyList()
            }

            val responseUrl = response.url.ifBlank { currentUrl }
            val location = (response.headers["Location"] ?: response.headers["location"])
                ?.takeIf(String::isNotBlank)
                ?.let { AnimercoParser.absoluteUrl(it, responseUrl) }
            if (location != null) {
                if (AnimercoProviderParser.isIgnoredTarget(location)) return emptyList()
                if (isExternalUrl(location) || (looksLikeDirectMedia(location) && !isInternalBridgeUrl(location))) {
                    return listOf(ResolvedTarget(location))
                }
                if (!isInternalBridgeUrl(location) || sameResource(location, currentUrl)) return emptyList()
                if (isInternalPlayerPage(location)) return resolvePlayerPage(location, responseUrl, depth + 1)
                requestReferer = currentUrl
                currentUrl = location
                continue
            }

            if (!AnimercoProviderParser.isIgnoredTarget(responseUrl) &&
                (isExternalUrl(responseUrl) || (looksLikeDirectMedia(responseUrl) && !isInternalBridgeUrl(responseUrl)))
            ) {
                return listOf(ResolvedTarget(responseUrl))
            }
            if (!sameResource(responseUrl, currentUrl)) {
                if (!isInternalBridgeUrl(responseUrl)) return emptyList()
                requestReferer = currentUrl
                currentUrl = responseUrl
                continue
            }

            val targets = AnimercoParser.parseDownloadTargets(response.text, responseUrl)
            val playableTargets = targets.filter {
                !AnimercoProviderParser.isIgnoredTarget(it) &&
                    (isExternalUrl(it) || (looksLikeDirectMedia(it) && !isInternalBridgeUrl(it)))
            }.distinct()
            if (playableTargets.isNotEmpty()) return playableTargets.map { ResolvedTarget(it) }

            val nextBridge = targets.firstOrNull(::isInternalBridgeUrl) ?: return emptyList()
            if (sameResource(nextBridge, currentUrl)) return emptyList()
            if (isInternalPlayerPage(nextBridge)) return resolvePlayerPage(nextBridge, responseUrl, depth + 1)
            requestReferer = responseUrl
            currentUrl = nextBridge
        }
        return emptyList()
    }

    private suspend fun emitTarget(
        target: String,
        referer: String,
        label: String,
        quality: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        emittedKeys: MutableSet<String>,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Boolean {
        val url = AnimercoParser.absoluteUrl(target, referer) ?: return false
        if (AnimercoProviderParser.isIgnoredTarget(url)) return false
        if (isInternalBridgeUrl(url) || (isInternalAnimercoUrl(url) && !looksLikeDirectMedia(url))) return false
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
                    this.headers = pageHeaders + extraHeaders
                },
            )
            return true
        }

        val strictProviderTargets = resolveStrictProviderMedia(url, referer)
        if (strictProviderTargets != null) {
            var emittedFromProvider = false
            for (media in strictProviderTargets) {
                val emitted = emitTarget(
                    target = media.url,
                    referer = media.referer ?: referer,
                    label = playerTargetLabel(label, media.qualityLabel),
                    quality = media.quality ?: quality,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                    emittedKeys = emittedKeys,
                    extraHeaders = media.headers,
                )
                if (emitted) emittedFromProvider = true
            }
            return emittedFromProvider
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
                    this.headers = link.headers + extraHeaders
                    this.extractorData = link.extractorData
                },
            )
            extracted = true
        }
        if (extracted) return true

        // A few servers captured in the HAR expose their stream URL in the embed page's player
        // config. Try that lightweight path when the installed CloudStream extractor has no handler.
        var resolvedFromProvider = false
        for (media in resolveConfiguredProviderMedia(url, referer)) {
            val emittedFromProvider = emitTarget(
                target = media.url,
                referer = media.referer ?: referer,
                label = playerTargetLabel(label, media.qualityLabel),
                quality = media.quality ?: quality,
                subtitleCallback = subtitleCallback,
                callback = callback,
                emittedKeys = emittedKeys,
                extraHeaders = media.headers,
            )
            if (emittedFromProvider) resolvedFromProvider = true
        }
        if (resolvedFromProvider) return true

        // An unresolved embed page is HTML, not a playable stream. Never emit it as a VIDEO link:
        // ExoPlayer reports ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED for those false positives.
        return false
    }

    /**
     * Resolve provider-specific gaps before generic extractors. Mega needs file-key decryption,
     * Vidmoly's `sources` is not valid JSON, Uqload.vc is not covered by legacy extractors, and
     * SibNet's old source regex is too strict. A recognized but unresolved HTML page is never
     * offered to ExoPlayer as a video.
     */
    private suspend fun resolveStrictProviderMedia(embedUrl: String, referer: String): List<ResolvedTarget>? {
        val host = runCatching { URI(embedUrl).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }
            .getOrNull() ?: return null
        return when {
            AnimercoMegaServer.isMegaEmbedUrl(embedUrl) -> {
                val localStreamUrl = AnimercoMegaServer.registerMegaStream(embedUrl) ?: return emptyList()
                listOf(ResolvedTarget(localStreamUrl, referer = referer))
            }
            isUqloadHost(host) -> resolveUqloadMedia(embedUrl, referer)
            isVidmolyHost(host) -> resolveVidmolyMedia(embedUrl, referer)
            host == "video.sibnet.ru" -> resolveSibnetMedia(embedUrl)
            (host == "drive.google.com" || host == "drive.usercontent.google.com") &&
                AnimercoProviderParser.googleDriveFileId(embedUrl) != null -> resolveGoogleDriveMedia(embedUrl)
            else -> null
        }
    }

    private suspend fun resolveUqloadMedia(embedUrl: String, referer: String): List<ResolvedTarget> {
        val response = try {
            app.get(
                embedUrl,
                headers = pageHeaders + mapOf("Sec-Fetch-Dest" to "iframe"),
                referer = referer.ifBlank { originReferer(embedUrl) },
                allowRedirects = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return emptyList()
        }
        if (!response.isSuccessful) return emptyList()

        val responseUrl = response.url.ifBlank { embedUrl }
        val providerOrigin = originReferer(embedUrl)
        val headers = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "*/*",
            "Referer" to responseUrl,
            "Origin" to providerOrigin.trimEnd('/'),
        )
        val pageSources = AnimercoProviderParser.parseUqloadMedia(response.text, responseUrl)
        if (pageSources.isNotEmpty()) {
            return pageSources.map { mediaUrl -> ResolvedTarget(mediaUrl, referer = responseUrl, headers = headers) }
        }

        // Newer XFS mirrors expose their packed player config only through POST /dl.
        val fileCode = runCatching {
            URI(embedUrl).path.orEmpty().trim('/').substringAfterLast('/')
                .removePrefix("embed-").removeSuffix(".html")
        }.getOrDefault("")
        if (fileCode.isBlank()) return emptyList()
        val formResponse = try {
            app.post(
                "${providerOrigin.trimEnd('/')}/dl",
                data = mapOf(
                    "op" to "embed",
                    "file_code" to fileCode,
                    "auto" to "1",
                    "referer" to referer,
                ),
                headers = pageHeaders + mapOf("Origin" to providerOrigin.trimEnd('/')),
                referer = "$providerOrigin/e/$fileCode.html",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return emptyList()
        }
        if (!formResponse.isSuccessful) return emptyList()
        val formUrl = formResponse.url.ifBlank { "${providerOrigin.trimEnd('/')}/dl" }
        return AnimercoProviderParser.parseUqloadMedia(formResponse.text, formUrl).map { mediaUrl ->
            ResolvedTarget(mediaUrl, referer = "$providerOrigin/e/$fileCode.html", headers = headers)
        }
    }

    private suspend fun resolveVidmolyMedia(embedUrl: String, referer: String): List<ResolvedTarget> {
        val requestUrl = vidmolyEmbedUrl(embedUrl)
        val response = try {
            app.get(
                requestUrl,
                headers = pageHeaders + mapOf("Sec-Fetch-Dest" to "iframe"),
                referer = referer.ifBlank { originReferer(requestUrl) },
                allowRedirects = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return emptyList()
        }
        if (!response.isSuccessful) return emptyList()

        val responseUrl = response.url.ifBlank { requestUrl }
        val providerOrigin = originReferer(requestUrl)
        val headers = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "*/*",
            "Referer" to responseUrl,
            "Origin" to providerOrigin.trimEnd('/'),
        )
        return AnimercoProviderParser.parseVidmolyMedia(response.text, responseUrl).map { mediaUrl ->
            ResolvedTarget(mediaUrl, referer = responseUrl, headers = headers)
        }
    }

    private suspend fun resolveSibnetMedia(embedUrl: String): List<ResolvedTarget> {
        val providerOrigin = originReferer(embedUrl)
        val response = try {
            app.get(
                embedUrl,
                headers = pageHeaders,
                referer = providerOrigin,
                allowRedirects = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return emptyList()
        }
        if (!response.isSuccessful) return emptyList()

        val responseUrl = response.url.ifBlank { embedUrl }
        val mediaUrl = AnimercoProviderParser.parseSibnetMedia(response.text, responseUrl) ?: return emptyList()
        return listOf(
            ResolvedTarget(
                url = mediaUrl,
                referer = responseUrl,
                headers = mapOf(
                    "User-Agent" to BROWSER_UA,
                    "Accept" to "*/*",
                    "Referer" to responseUrl,
                    "Origin" to providerOrigin.trimEnd('/'),
                ),
            ),
        )
    }

    private suspend fun resolveGoogleDriveMedia(embedUrl: String): List<ResolvedTarget> {
        val fileId = AnimercoProviderParser.googleDriveFileId(embedUrl) ?: return emptyList()
        var downloadUrl = AnimercoProviderParser.googleDriveDownloadUrl(embedUrl) ?: return emptyList()
        val driveReferer = "https://drive.google.com/"

        // Probe only two bytes, following Drive's redirect/confirmation dance without downloading the file.
        repeat(2) {
            val response = try {
                app.get(
                    downloadUrl,
                    headers = mapOf("User-Agent" to BROWSER_UA, "Range" to "bytes=0-1"),
                    referer = driveReferer,
                    allowRedirects = true,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return emptyList()
            }
            if (!response.isSuccessful) return emptyList()

            val responseUrl = response.url.ifBlank { downloadUrl }
            val contentType = (response.headers["Content-Type"] ?: response.headers["content-type"])
                .orEmpty()
                .lowercase(Locale.ROOT)
            val sample = response.text.trimStart()
            val looksLikeHtml = contentType.contains("text/html") ||
                sample.startsWith("<!doctype html", ignoreCase = true) ||
                sample.startsWith("<html", ignoreCase = true)
            if (looksLikeHtml) {
                val confirmationUrl = AnimercoProviderParser.googleDriveConfirmationUrl(
                    html = response.text,
                    pageUrl = responseUrl,
                    fileId = fileId,
                ) ?: return emptyList()
                if (confirmationUrl == downloadUrl) return emptyList()
                downloadUrl = confirmationUrl
                return@repeat
            }

            val mediaHost = runCatching { URI(responseUrl).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
            val textError = contentType.startsWith("text/") || contentType.contains("json") ||
                contentType.contains("xml") || sample.startsWith("{") ||
                sample.startsWith("Access denied", ignoreCase = true) ||
                sample.startsWith("File not found", ignoreCase = true)
            if (textError || (mediaHost != "drive.google.com" && mediaHost != "drive.usercontent.google.com" &&
                    !mediaHost.endsWith(".googleusercontent.com")
                )
            ) {
                return emptyList()
            }
            return listOf(
                ResolvedTarget(
                    url = responseUrl,
                    referer = driveReferer,
                    headers = mapOf("User-Agent" to BROWSER_UA, "Accept" to "*/*"),
                ),
            )
        }
        return emptyList()
    }

    private fun vidmolyEmbedUrl(url: String): String = runCatching {
        val uri = URI(url)
        if (!uri.rawPath.orEmpty().contains("/w/")) return@runCatching url
        val embedPath = uri.rawPath.replaceFirst("/w/", "/embed-") + ".html"
        url.replace(uri.rawPath, embedPath)
    }.getOrDefault(url)

    private fun isUqloadHost(host: String): Boolean =
        listOf("uqload.vc", "uqload.is", "uqload.to", "uqload.net", "uqload.com", "uqload.co", "uqload.cx", "uqload.bz")
            .any { host == it || host.endsWith(".$it") }

    private fun isVidmolyHost(host: String): Boolean =
        listOf("vidmoly.net", "vidmoly.biz", "vidmoly.to", "vidmoly.me")
            .any { host == it || host.endsWith(".$it") }

    private suspend fun resolveConfiguredProviderMedia(embedUrl: String, referer: String): List<ResolvedTarget> {
        val embedHost = runCatching { URI(embedUrl).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }
            .getOrNull()
            ?: return emptyList()
        val isMediafire = embedHost == "mediafire.com" || embedHost.endsWith(".mediafire.com")
        val supportedProvider = isMediafire || setOf("mp4upload.com", "yourupload.com")
            .any { embedHost == it || embedHost.endsWith(".$it") }
        if (!supportedProvider) return emptyList()

        val response = try {
            app.get(embedUrl, headers = pageHeaders, referer = referer, allowRedirects = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return emptyList()
        }
        val responseUrl = response.url.ifBlank { embedUrl }
        if (!response.isSuccessful) return emptyList()
        if (isExternalUrl(responseUrl) && directMediaType(responseUrl) != null) {
            return listOf(
                ResolvedTarget(
                    responseUrl,
                    referer = if (isMediafire) embedUrl else originReferer(embedUrl),
                    headers = if (isMediafire) emptyMap() else mapOf("Origin" to originReferer(embedUrl).trimEnd('/')),
                ),
            )
        }
        if (isMediafire) {
            val mediaUrl = AnimercoProviderParser.parseMediafireDownloadUrl(response.text, responseUrl)
                ?: return emptyList()
            return listOf(ResolvedTarget(mediaUrl, referer = responseUrl))
        }

        val providerReferer = originReferer(embedUrl)
        val providerHeaders = mapOf("Origin" to providerReferer.trimEnd('/'))
        return AnimercoParser.parsePlayerTargetDetails(response.text, responseUrl)
            .filter { isExternalUrl(it.url) && directMediaType(it.url) != null }
            .map { target ->
                ResolvedTarget(
                    url = target.url,
                    quality = target.quality,
                    qualityLabel = target.qualityLabel,
                    referer = providerReferer,
                    headers = providerHeaders,
                )
            }
    }

    private fun playerTargetLabel(server: String, qualityLabel: String?): String {
        val detail = qualityLabel?.trim()?.takeIf(String::isNotBlank) ?: return server
        if (detail.equals(server, ignoreCase = true) || detail in server) return server
        val serverQuality = AnimercoParser.qualityFromText(server)
        val targetQuality = AnimercoParser.qualityFromText(detail)
        if (serverQuality != null && serverQuality == targetQuality) return server
        return listOf(server, detail).filter(String::isNotBlank).distinct().joinToString(" · ")
    }

    private fun playerOriginReferer(): String = originReferer(mainUrl)

    private fun originReferer(url: String): String = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.takeIf(String::isNotBlank) ?: "https"
        val host = uri.host?.takeIf(String::isNotBlank) ?: return@runCatching "$mainUrl/"
        val port = if (uri.port >= 0) ":${uri.port}" else ""
        "$scheme://$host$port/"
    }.getOrDefault("$mainUrl/")

    private fun toSearchResponse(card: AnimercoParser.CatalogCard): SearchResponse {
        return if (card.kind == AnimercoParser.PageKind.MOVIE) {
            newMovieSearchResponse(card.title, card.url, TvType.AnimeMovie) {
                this.posterUrl = card.poster
                this.posterHeaders = imageHeaders
                this.year = card.year
            }
        } else {
            newAnimeSearchResponse(card.title, card.url, TvType.Anime) {
                this.posterUrl = card.poster
                this.posterHeaders = imageHeaders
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
        val uri = runCatching { URI(url) }.getOrNull()
        val path = uri?.path.orEmpty().lowercase(Locale.ROOT)
        val host = uri?.host?.lowercase(Locale.ROOT)?.removePrefix("www.").orEmpty()
        return when {
            // Vidrco's signed media endpoint deliberately has no file extension.
            host == "video.vidrco.com" && path.startsWith("/video/") -> ExtractorLinkType.VIDEO
            // Drive preview pages are HTML; only the resolved download endpoints are media.
            host == "drive.google.com" && (path == "/uc" || path == "/download") -> ExtractorLinkType.VIDEO
            host == "drive.usercontent.google.com" && path == "/download" -> ExtractorLinkType.VIDEO
            // Highload's captured URL ends in .mp4, but /e/ is an HTML embed, not the file itself.
            host == "highload.to" && path.startsWith("/e/") -> null
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> ExtractorLinkType.M3U8
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") ||
                path.endsWith(".mov") || path.endsWith(".avi") || path.endsWith(".flv") ||
                path.endsWith(".ts") || path.endsWith(".mpg") || path.endsWith(".mpeg") -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private fun looksLikeDirectMedia(url: String): Boolean = directMediaType(url) != null

    private fun isInternalAnimercoUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }.getOrNull()
            ?: return false
        val siteHost = runCatching { URI(mainUrl).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }.getOrNull()
            ?: return false
        return host == siteHost || host.endsWith(".$siteHost")
    }

    private fun isInternalPlayerPage(url: String): Boolean {
        if (!isInternalAnimercoUrl(url)) return false
        val path = runCatching { URI(url).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        return path.startsWith("/player/") || path == "/player" ||
            path.startsWith("/jwplayer/") || path == "/jwplayer"
    }

    private fun isInternalDownloadPage(url: String): Boolean {
        if (!isInternalAnimercoUrl(url)) return false
        val path = runCatching { URI(url).path.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
        val isStartPage = path == "/download/start" || path.startsWith("/download/start/")
        val isDownloadPath = path.startsWith("/download/") || path.startsWith("/links/")
        val isMediaApi = path.startsWith("/wp-json/animerco/v1/media/") &&
            (path.endsWith("/play") || path.endsWith("/download"))
        return isStartPage || (isDownloadPath && !looksLikeDirectMedia(url)) || isMediaApi
    }

    private fun isInternalBridgeUrl(url: String): Boolean =
        isInternalPlayerPage(url) || isInternalDownloadPage(url)

    private fun isExternalUrl(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull() ?: return false
        return !isInternalAnimercoUrl(url) && host.isNotBlank()
    }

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
        private const val LOG_TAG = "Animerco"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/150.0.7871.63 Mobile Safari/537.36"
        private const val PAGE_SIZE_HINT = 20
        private const val MAX_LISTING_PAGES = 40
        private const val MAX_SERIES_PAGES = 100
        private const val MAX_PARALLEL_SEASONS = 3
        private const val MAX_DOWNLOAD_OPTIONS = 24
        private const val MAX_DOWNLOAD_REDIRECT_STEPS = 4
        private const val MAX_PLAYER_UNWRAP_STEPS = 4
        private const val MAX_BRIDGE_CHAIN_STEPS = 4
    }
}
