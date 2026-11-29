package com.animewitcher

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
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
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import android.content.Context

@CloudstreamPlugin
class AnimeWitcherPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimeWitcher())
    }
}

/** Anime Witcher catalog adapter using the Firestore schema and runtime search settings found in the APK. */
class AnimeWitcher : MainAPI() {
    private val api = AnimeWitcherApi()

    override var name = "أنمي ويتشر (Anime Witcher)"
    override var mainUrl = AnimeWitcherApi.FIRESTORE_ORIGIN
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val usesWebView = false
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
        TvType.TvSeries,
    )

    override val mainPage = mainPageOf(
        "series" to "أحدث الأنمي",
        "popular" to "الأكثر مشاهدة",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val category = if (request.data == "popular") "popular" else "series"
        val index = if (category == "popular") "most_watched_animations" else "series"
        val result = api.catalogPage(index, "", page)
            ?: api.firestoreCatalogPage(category, page)
        val items = result?.items.orEmpty().mapNotNull(::toSearchResponse)
        return newHomePageResponse(request.name, items, hasNext = result?.hasNext == true)
    }

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1)?.items.orEmpty()

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        search(query, 1)?.items.orEmpty()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val term = query.trim()
        if (term.isEmpty()) return newSearchResponseList(emptyList(), hasNext = false)

        val result = api.catalogPage("series", term, page)
            ?: api.firestoreSearchPage(term, page)
        val items = result?.items.orEmpty().mapNotNull(::toSearchResponse)
        return newSearchResponseList(items, hasNext = result?.hasNext == true)
    }

    override suspend fun load(url: String): LoadResponse? {
        val route = AnimeWitcherParser.parseRoute(url)
            ?.takeIf { it.kind == "anime" }
            ?: return null
        val document = api.firestoreDocument("anime_list/${route.animeId}") ?: return null
        val item = AnimeWitcherParser.parseFirestoreCatalogItem(document) ?: return null
        val canonicalUrl = AnimeWitcherParser.catalogUrl(item.id)
        val episodes = api.episodes(item.id, item.posterUrl)
        val contentType = contentType(item.rawType)

        if (contentType == TvType.AnimeMovie) {
            val movieData = episodes.firstOrNull()?.let {
                AnimeWitcherParser.episodeUrl(item.id, it.id)
            } ?: canonicalUrl
            return newMovieLoadResponse(item.title, canonicalUrl, contentType, movieData) {
                this.posterUrl = item.posterUrl
                this.plot = item.plot
                this.year = item.year
                this.tags = item.tags
            }
        }

        val cloudstreamEpisodes = episodes.mapIndexed { index, episode ->
            // These are internal provider routes, not URLs relative to FIRESTORE_ORIGIN.
            newEpisode(
                url = AnimeWitcherParser.episodeUrl(item.id, episode.id),
                initializer = {
                    this.name = episode.name
                    this.episode = episode.number ?: (index + 1)
                    this.season = 1
                    this.posterUrl = episode.posterUrl
                },
                fix = false,
            )
        }
        return newTvSeriesLoadResponse(item.title, canonicalUrl, contentType, cloudstreamEpisodes) {
            this.posterUrl = item.posterUrl
            this.plot = item.plot
            this.year = item.year
            this.tags = item.tags
            this.showStatus = item.showStatus.toCloudStreamShowStatus()
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val route = AnimeWitcherParser.parseRoute(data) ?: return false
        val episode = when (route.kind) {
            "episode" -> api.episode(route.animeId, route.episodeId ?: return false)
            "anime" -> api.episodes(route.animeId).firstOrNull()
            else -> null
        } ?: return false

        val seen = HashSet<String>()
        var emittedAny = false

        suspend fun resolve(source: AnimeWitcherVideoSource): Boolean {
            val streamTapePageUrl = AnimeWitcherParser.streamTapePlayerPageUrl(source.url)
            val extractorUrl = streamTapePageUrl ?: source.url
            val mediaKind = if (streamTapePageUrl == null) {
                AnimeWitcherParser.mediaKind(source.url, source.direct)
            } else {
                null
            }
            if (mediaKind != null) {
                if (!seen.add(source.url)) return false
                callback(
                    newExtractorLink(
                        source = "Anime Witcher",
                        name = linkLabel(source),
                        url = source.url,
                        type = mediaKind.toExtractorType(),
                    ) {
                        this.quality = source.quality.toQualityValue()
                    },
                )
                return true
            }

            var extractedAny = false
            try {
                loadExtractor(extractorUrl, source.url, subtitleCallback) { link ->
                    // Never publish a StreamTape HTML player page as if it were a media file.
                    if (!AnimeWitcherParser.isStreamTapePlayerPage(link.url) && seen.add(link.url)) {
                        callback(link)
                        extractedAny = true
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // One provider failure must not prevent trying the episode's other servers.
            }
            if (extractedAny) return true

            // The original app resolves several short server codes with delimiters from a
            // per-server Firestore document. Reuse that data only as a fallback to CloudStream's
            // normal extractor registry; values are fetched on demand and never persisted.
            for (resolvedUrl in api.resolveServerWords(source)) {
                val resolvedPlayerUrl = AnimeWitcherParser.streamTapePlayerPageUrl(resolvedUrl)
                val extractorTarget = resolvedPlayerUrl ?: resolvedUrl
                val resolvedSource = source.copy(url = extractorTarget, direct = false)
                val resolvedKind = AnimeWitcherParser.mediaKind(extractorTarget)
                if (resolvedKind != null) {
                    if (!seen.add(extractorTarget)) continue
                    callback(
                        newExtractorLink(
                            source = "Anime Witcher",
                            name = linkLabel(source),
                            url = extractorTarget,
                            type = resolvedKind.toExtractorType(),
                        ) {
                            this.quality = source.quality.toQualityValue()
                        },
                    )
                    extractedAny = true
                    continue
                }
                try {
                    loadExtractor(resolvedSource.url, source.url, subtitleCallback) { link ->
                        if (!AnimeWitcherParser.isStreamTapePlayerPage(link.url) && seen.add(link.url)) {
                            callback(link)
                            extractedAny = true
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep processing sibling candidates.
                }
            }
            return extractedAny
        }

        val candidates = buildList {
            addAll(episode.sources)
            episode.tempVideoUrl?.let { url ->
                add(
                    AnimeWitcherVideoSource(
                        name = "Anime Witcher",
                        quality = null,
                        url = url,
                        direct = true,
                    ),
                )
            }
            addAll(api.playbackServers(route.animeId, episode.id))
        }.distinctBy { it.url }

        for (candidate in candidates) {
            if (resolve(candidate)) emittedAny = true
        }
        return emittedAny
    }

    private fun toSearchResponse(item: AnimeWitcherCatalogItem): SearchResponse {
        val type = contentType(item.rawType)
        val url = AnimeWitcherParser.catalogUrl(item.id)
        return if (type == TvType.AnimeMovie) {
            newMovieSearchResponse(item.title, url, type, fix = false) {
                this.posterUrl = item.posterUrl
                this.year = item.year
            }
        } else {
            newAnimeSearchResponse(item.title, url, type, fix = false) {
                this.posterUrl = item.posterUrl
                this.year = item.year
                item.dubbed?.let { addDubStatus(it) }
            }
        }
    }

    private fun contentType(rawType: String): TvType = when {
        AnimeWitcherParser.isAnimeMovie(rawType) -> TvType.AnimeMovie
        AnimeWitcherParser.isOva(rawType) -> TvType.OVA
        else -> TvType.Anime
    }

    private fun linkLabel(source: AnimeWitcherVideoSource): String = buildList {
        add(source.name.ifBlank { "Anime Witcher" })
        source.quality?.takeIf(String::isNotBlank)?.let(::add)
        if (source.openInBrowser) add("قد يتطلب فتحًا خارجيًا")
    }.joinToString(" · ")

    private fun AnimeWitcherShowStatus?.toCloudStreamShowStatus(): ShowStatus? = when (this) {
        AnimeWitcherShowStatus.ONGOING -> ShowStatus.Ongoing
        AnimeWitcherShowStatus.COMPLETED -> ShowStatus.Completed
        null -> null
    }

    private fun AnimeWitcherMediaKind.toExtractorType(): ExtractorLinkType = when (this) {
        AnimeWitcherMediaKind.M3U8 -> ExtractorLinkType.M3U8
        AnimeWitcherMediaKind.DASH -> ExtractorLinkType.DASH
        AnimeWitcherMediaKind.VIDEO -> ExtractorLinkType.VIDEO
    }

    private fun String?.toQualityValue(): Int = when (AnimeWitcherParser.qualityHeight(this)) {
        2160 -> Qualities.P2160.value
        1440 -> Qualities.P1440.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        240 -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }
}
