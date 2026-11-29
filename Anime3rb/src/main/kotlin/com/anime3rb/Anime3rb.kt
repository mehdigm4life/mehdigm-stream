package com.anime3rb

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class Anime3rb(private val context: android.content.Context) : MainAPI() {
    override var mainUrl = "https://anime3rb.com"
    override var name = "أنمي عرب (Anime3rb)"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    companion object {
        const val TAG = "Anime3rb"
        private var savedCookies: String = ""
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        val TITLE_EP_REGEX = Regex("الحلق(?:ة|ه)\\s*[0-9٠-٩۰-۹]+")
    }

    override val mainPage = mainPageOf(
        "$mainUrl/" to "الرئيسية"
    )

    private fun cleanTitleText(text: String): String = Anime3rbParser.cleanTitleText(text)

    private fun siteHeaders(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        referer?.takeIf(String::isNotBlank)?.let { put("Referer", it) }
        savedCookies.takeIf(String::isNotBlank)?.let { put("Cookie", it) }
    }

    private suspend fun getDocumentSmart(url: String): Document? {
        return try {
            val response = app.get(url, headers = siteHeaders("$mainUrl/"))
            if (response.code in 200..399) {
                savedCookies = Anime3rbParser.mergeCookieHeader(
                    savedCookies,
                    response.headers["set-cookie"],
                ).orEmpty()
                response.document
            } else {
                null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val doc = getDocumentSmart(request.data) ?: return null
        val homeSets = mutableListOf<HomePageList>()

        val pinnedHeader = doc.selectFirst("h2:contains(الأنميات المثبتة)")
        val pinnedList = pinnedHeader?.parent()?.parent()?.parent()?.select(".glide__slide:not(.glide__slide--clone) a.video-card")?.mapNotNull {
            toSearchResult(it)
        }
        if (!pinnedList.isNullOrEmpty()) {
            homeSets.add(HomePageList("الأنميات المثبتة", pinnedList))
        }

        val latestList = doc.select("#videos a.video-card").mapNotNull {
            toSearchResult(it)
        }
        if (latestList.isNotEmpty()) {
            homeSets.add(HomePageList("أحدث الحلقات", latestList))
        }

        val addedHeader = doc.selectFirst("h3:contains(آخر الأنميات المضافة)")
        val addedList = addedHeader?.parent()?.parent()?.parent()?.select(".glide__slide:not(.glide__slide--clone) a.video-card")?.mapNotNull {
            toSearchResult(it)
        }
        if (!addedList.isNullOrEmpty()) {
            homeSets.add(HomePageList("آخر الأنميات المضافة", addedList))
        }

        return newHomePageResponse(homeSets, false)
    }

    private fun toSearchResult(element: Element): SearchResponse? {
        return try {
            val title = cleanTitleText(element.select("h3.title-name").text())
            if (title.isBlank()) return null
            val href = Anime3rbParser.absoluteUrl(element.attr("href"), mainUrl) ?: return null
            val posterUrl = Anime3rbParser.imageUrl(element, mainUrl)
            val episodeNum = Anime3rbParser.episodeNumber(
                element.selectFirst("p.number, .episode-number")?.text(),
                element.attr("data-episode-number"),
            )
            val typeText = element.select(".badge, .type, [data-type]").text()
            val type = if (Anime3rbParser.isMovie(title, typeText, href)) TvType.AnimeMovie else TvType.Anime

            newAnimeSearchResponse(title, href, type) {
                this.posterUrl = posterUrl
                if (type != TvType.AnimeMovie) addDubStatus(false, episodeNum)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
    override suspend fun search(query: String): List<SearchResponse> {
        val mainDoc = getDocumentSmart(mainUrl) ?: return emptyList()

        val scriptTag = mainDoc.selectFirst("script[src*=livewire.min.js]")
        val csrfToken = scriptTag?.attr("data-csrf") ?: return emptyList()

        val form = mainDoc.selectFirst("form[wire:id]")
        val snapshotRaw = form?.attr("wire:snapshot") ?: return emptyList()
        val snapshotStr = org.jsoup.parser.Parser.unescapeEntities(snapshotRaw, true)

        val headers = siteHeaders("$mainUrl/").toMutableMap().apply {
            put("Accept", "*/*")
            put("Content-Type", "application/json")
            put("Origin", mainUrl)
        }

        val updateUrl = "$mainUrl/livewire/update"
        val payload = mapOf(
            "_token" to csrfToken,
            "components" to listOf(
                mapOf(
                    "snapshot" to snapshotStr,
                    "updates" to mapOf("query" to query),
                    "calls" to emptyList<Any>()
                )
            )
        )

        val postRes = try {
            app.post(updateUrl, headers = headers, json = payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return emptyList()
        }
        if (postRes.code != 200) return emptyList()
        savedCookies = Anime3rbParser.mergeCookieHeader(
            savedCookies,
            postRes.headers["set-cookie"],
        ).orEmpty()

        val responseJson = AppUtils.parseJson<Map<String, Any>>(postRes.text)
        val components = responseJson["components"] as? List<Map<String, Any>> ?: return emptyList()
        val effects = components.firstOrNull()?.get("effects") as? Map<String, Any> ?: return emptyList()
        val htmlContent = effects["html"] as? String ?: return emptyList()

        val soupResults = Jsoup.parse(htmlContent)

        return soupResults.select("a.simple-title-card").mapNotNull { item ->
            val rawTitle = item.selectFirst("h4")?.text()?.trim() ?: return@mapNotNull null
            val title = cleanTitleText(rawTitle)
            if (title.isBlank()) return@mapNotNull null
            val absoluteLink = Anime3rbParser.absoluteUrl(item.attr("href"), mainUrl)
                ?: return@mapNotNull null
            val image = Anime3rbParser.imageUrl(item, mainUrl)
            val typeText = item.select(".badge, .type, [data-type]").text()
            val type = if (Anime3rbParser.isMovie(title, typeText, absoluteLink)) {
                TvType.AnimeMovie
            } else {
                TvType.Anime
            }

            newAnimeSearchResponse(title, absoluteLink, type) {
                this.posterUrl = image
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = getDocumentSmart(url) ?: return null
        val title = cleanTitleText(TITLE_EP_REGEX.replace(doc.selectFirst("h1")?.text().orEmpty(), ""))
            .ifBlank { return null }
        val posterElement = doc.selectFirst("img[alt*='بوستر'], .anime-poster img, .poster img, .cover img")
        val poster = Anime3rbParser.imageUrl(posterElement, url)
            ?: Anime3rbParser.absoluteUrl(
                doc.selectFirst("meta[property=og:image]")?.attr("content"),
                url,
            )
        val desc = doc.selectFirst("p.synopsis")?.text()
            ?: doc.selectFirst("meta[name=description]")?.attr("content")
            ?: ""
        val episodeInfo = Anime3rbParser.parseEpisodes(doc, url)
        val typeText = doc.select(".badge, .type, [data-type], .anime-type").text()

        if (Anime3rbParser.isMovie(title, typeText, url)) {
            val movieData = episodeInfo.firstOrNull()?.url ?: url
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.plot = desc
            }
        }

        val episodes = episodeInfo.map { info ->
            newEpisode(info.url) {
                this.name = info.name
                this.episode = info.number
                this.posterUrl = info.posterUrl ?: poster
            }
        }
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = poster
            this.plot = desc
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeUrl = Anime3rbParser.absoluteUrl(data.trim(), mainUrl) ?: return false
        val response = try {
            app.get(episodeUrl, headers = siteHeaders(episodeUrl))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        savedCookies = Anime3rbParser.mergeCookieHeader(
            savedCookies,
            response.headers["set-cookie"],
        ).orEmpty()
        val html = response.text

        val emittedUrls = HashSet<String>()
        var found = false
        val candidates = Anime3rbParser.extractPlayerCandidates(html, episodeUrl)
        android.util.Log.i(TAG, "loadLinks $episodeUrl candidates=${candidates.size}")

        // Only expose actual player streams as playback servers. The site's
        // /download/<id> links are attachment endpoints; ExoPlayer gets HTTP 403
        // when it tries to open them as media, so they must not be mixed into
        // the player's server list.
        for (candidate in candidates) {
            if (Anime3rbParser.isDownloadUrl(candidate)) continue

            if (Anime3rbParser.isDirectMediaUrl(candidate)) {
                if (emittedUrls.add(candidate)) {
                    emitStream(
                        candidate,
                        Anime3rbParser.qualityLabel(null, candidate),
                        null,
                        episodeUrl,
                        callback,
                    )
                    found = true
                }
                continue
            }

            if (!Anime3rbParser.isPlayerPageCandidate(candidate, mainUrl)) continue
            if (emitFromPlayer(candidate, episodeUrl, emittedUrls, callback)) {
                found = true
            }
        }

        android.util.Log.i(TAG, "loadLinks found=$found emitted=${emittedUrls.size}")
        return found
    }

    private suspend fun emitFromPlayer(
        playerUrl: String,
        referer: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val host = runCatching { java.net.URI(playerUrl).host.orEmpty() }.getOrDefault("")
        val isVid3rbPlayer = host.equals("vid3rb.com", ignoreCase = true) ||
            host.endsWith(".vid3rb.com", ignoreCase = true)
        val isAnime3rbPlayer = host.equals("anime3rb.com", ignoreCase = true) ||
            host.endsWith(".anime3rb.com", ignoreCase = true)
        val referers = if (isVid3rbPlayer) listOf("$mainUrl/", referer) else listOf(referer, "$mainUrl/")

        for (pageReferer in referers) {
            val headers = Anime3rbParser.mediaRequestHeaders(
                playerUrl,
                pageReferer,
                USER_AGENT,
                savedCookies,
            ).toMutableMap().apply {
                if (isVid3rbPlayer) {
                    put("Sec-Fetch-Dest", "iframe")
                    put("Sec-Fetch-Site", "cross-site")
                }
            }
            val response = try {
                app.get(playerUrl, headers = headers)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                continue
            }
            if (isAnime3rbPlayer) {
                savedCookies = Anime3rbParser.mergeCookieHeader(
                    savedCookies,
                    response.headers["set-cookie"],
                ).orEmpty()
            }
            val playerHtml = response.text
            val safePlayerUrl = Anime3rbParser.safeReferer(playerUrl) ?: "<invalid-player-url>"
            android.util.Log.i(TAG, "emitFromPlayer $safePlayerUrl len=${playerHtml.length}")

            var emittedAny = false
            for (source in Anime3rbParser.extractPlayerSources(playerHtml, playerUrl)) {
                if (source.premium || !emittedUrls.add(source.url)) continue
                emitStream(source.url, source.label, source.mimeType, playerUrl, callback)
                emittedAny = true
            }
            if (emittedAny) return true
        }
        return false
    }

    private suspend fun emitStream(
        url: String,
        label: String,
        mimeType: String?,
        referer: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        val type = when (Anime3rbParser.mediaKind(url, mimeType)) {
            Anime3rbMediaKind.M3U8 -> ExtractorLinkType.M3U8
            Anime3rbMediaKind.DASH -> ExtractorLinkType.DASH
            Anime3rbMediaKind.VIDEO -> ExtractorLinkType.VIDEO
        }
        val safeReferer = Anime3rbParser.safeReferer(referer).orEmpty()
        callback(
            newExtractorLink(
                source = name,
                name = "$name - $label",
                url = url,
                type = type,
            ) {
                this.referer = safeReferer
                this.headers = Anime3rbParser.mediaRequestHeaders(
                    url,
                    safeReferer,
                    USER_AGENT,
                    savedCookies,
                )
                this.quality = qualityValue(label, url)
            },
        )
    }

    private fun qualityValue(label: String, url: String): Int = when (Anime3rbParser.qualityHeight(label, url)) {
        2160 -> Qualities.P2160.value
        1440 -> Qualities.P1440.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        576, 540, 480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        240 -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }
}
