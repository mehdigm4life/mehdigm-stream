package com.stardima

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * StarDima (ستارديما) provider.
 *
 * Backend: the Laravel API observed in `stardima.har`, with a rotating app-info
 * host, paginated catalog/season feeds, and an AES-wrapped VIP source endpoint.
 * Episode rows may have no `servers` at all: keep their HyperWatching watch and
 * download URLs, merge regular and VIP mirrors, and send each source through a
 * direct-media handler or CloudStream's extractor registry.
 */
class StarDima : MainAPI() {
    companion object {
        private const val TAG = "StarDima"

        private const val API_KEY = "vGIu8q9aap55zyANSD3jvmbttClhuRmykbQjzsIQxoWloFmp29W2qqdTSrwR"
        private const val APP_UA = "jcartoonApp/1.0.8 (Android)"
        private const val APP_VERSION = "1.0.8"
        private const val SECURE_TOKEN = "HACKER_DETECTED_TAMPERED_APK"
        private const val DEVICE = "Xiaomi M2006C3MG"

        private const val AES_KEY = "ANASS_ELKADI_SECURE_KEY_2026!!XZ"
        private const val AES_IV = "ANASS_ELKADI_IV1"

        // The first host is the API origin captured in stardima.har. The app-info
        // endpoint may redirect us to a newer backend, so keep the rotating host
        // and the older public aliases as fallbacks as well.
        private val BASE_CANDIDATES = listOf(
            "https://stardima.wiib.top",
            "https://f5f-efgeg59852-zfz2d-mmltizwwcvb5567r2r63e-zd46.stardima.app",
            "https://app.stardima.com",
            "https://jcartoonapp.wiib.top"
        )
        private const val DEFAULT_TAB_OPTIONS =
            "{\"query\":\"\",\"language\":\"\",\"media\":\"\",\"status\":\"\",\"premium\":\"\",\"tag\":\"\"}"

        private const val DETAIL_SCHEME = "https://stardima.app/video/"
        private const val EPISODE_DATA = "stardima:episode:"
        private const val MOVIE_DATA = "stardima:movie:"
        // Retained to read episode data saved by earlier plugin builds.
    }

    override var name = "ستارديما (StarDima)"
    override var lang = "ar"
    override var mainUrl = "https://stardima.app"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val usesWebView = false
    override val mainPage = mainPageOf(
        "home" to "الرئيسية",
        "episodes" to "آخر الحلقات",
        "latest" to "أحدث الإضافات"
    )
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.AnimeMovie
    )

    @Volatile
    private var resolvedBase: String? = null

    // ---------------------------------------------------------------- plumbing

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to APP_UA,
        "Accept" to "application/json",
        "Accept-Language" to "en-US",
        "Accept-Country" to "US",
        "x-api-key" to API_KEY,
        "x-app-version" to APP_VERSION,
        "x-app-name" to "stardima",
        "x-device" to DEVICE,
        "x-platform" to "Android 14",
        "X-Timestamp" to (System.currentTimeMillis() / 1000L).toString(),
        "X-Secure-Token" to SECURE_TOKEN
    )

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun query(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

    private suspend fun getJson(url: String): JSONObject? {
        return try {
            val res = app.get(url, headers = headers())
            val text = res.text.trim()
            if (text.startsWith("{")) {
                JSONObject(text)
            } else if (text.startsWith("[")) {
                JSONObject().put("servers", JSONArray(text))
            } else {
                android.util.Log.i(TAG, "getJson non-JSON (${res.code}) ${safePath(url)}")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.i(TAG, "getJson failed ${safePath(url)}: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Resolves the live API host through `/api/app/info`, falling back to captured and legacy hosts. */
    private suspend fun base(): String {
        resolvedBase?.let { return it }
        for (candidate in BASE_CANDIDATES) {
            val item = getJson("$candidate/api/app/info") ?: continue
            val data = item.optJSONObject("data")
            if (data == null && !item.has("server_url")) continue
            val server = (data ?: item).optString("server_url").trim().trimEnd('/')
            val normalized = server.removeSuffix("/api").removeSuffix("/API")
            val base = normalized.takeIf {
                it.startsWith("https://", true) || it.startsWith("http://", true)
            } ?: candidate
            synchronized(this) { if (resolvedBase == null) resolvedBase = base }
            return base
        }
        return BASE_CANDIDATES.first()
    }

    private fun safePath(url: String): String = try {
        val uri = java.net.URI(url)
        "${uri.host ?: "api"}${uri.path.orEmpty()}"
    } catch (_: Throwable) {
        "api"
    }

    private fun normalizeType(raw: String?): String =
        if (raw.equals("series", true) || raw.equals("tv", true)) "series" else "movie"

    private data class PageItems(
        val items: List<SearchResponse>,
        val hasNext: Boolean,
    )

    // ---------------------------------------------------------------- home

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = base()
        return when (request.data) {
            "episodes" -> {
                val result = searchByOption(base, "last_episodes", defaultTabOptions(), page)
                newHomePageResponse(
                    listOf(HomePageList(request.name, result.items, isHorizontalImages = true)),
                    hasNext = result.hasNext,
                )
            }
            "latest" -> {
                val result = searchCatalog(base, "", page)
                newHomePageResponse(
                    listOf(HomePageList(request.name, result.items, isHorizontalImages = true)),
                    hasNext = result.hasNext,
                )
            }
            else -> homePage(base, page)
        }
    }

    /** Prefer the live tab configuration, but keep a HAR-backed latest-episodes fallback. */
    private suspend fun homePage(base: String, page: Int): HomePageResponse {
        val lists = mutableListOf<HomePageList>()
        var hasNext = false
        val tabs = getJson("$base/api/tabs?all=true")?.optJSONArray("tabs") ?: JSONArray()
        for (i in 0 until tabs.length()) {
            val tab = tabs.optJSONObject(i) ?: continue
            val title = tab.optString("title").trim().ifBlank { "قائمة" }
            val type = tab.optString("type").trim().ifBlank { "last_episodes" }
            val options = tab.opt("options").let(::tabOptions)
            val result = searchByOption(base, type, options, page)
            if (result.items.isNotEmpty()) {
                lists.add(HomePageList(title, result.items, isHorizontalImages = true))
                hasNext = hasNext || result.hasNext
            }
        }

        if (lists.isEmpty()) {
            val fallback = searchByOption(base, "last_episodes", defaultTabOptions(), page)
            if (fallback.items.isNotEmpty()) {
                lists.add(HomePageList("آخر الحلقات المضافة", fallback.items, isHorizontalImages = true))
            }
            hasNext = fallback.hasNext
        }
        return newHomePageResponse(lists, hasNext = hasNext)
    }

    private fun tabOptions(value: Any?): String = when (value) {
        is JSONObject -> JSONObject.quote(value.toString())
        is String -> value.takeIf { it.isNotBlank() } ?: defaultTabOptions()
        else -> defaultTabOptions()
    }

    /** The mobile app passes `options` as a JSON-encoded string, not a JSON object. */
    private fun defaultTabOptions(): String = JSONObject.quote(DEFAULT_TAB_OPTIONS)

    private suspend fun searchByOption(
        base: String,
        type: String,
        options: String,
        page: Int,
    ): PageItems {
        val url = "$base/api/searchByOption?" + query(
            "type" to type,
            "query" to "",
            "options" to options,
            "per_page" to "12",
            "page" to page.toString(),
            "subscription_user" to "false",
        )
        val json = getJson(url) ?: return PageItems(emptyList(), false)
        return PageItems(
            parseVideos(json.optJSONArray("videos"), episodeFeed = type.equals("last_episodes", true)),
            StarDimaData.hasNextPage(json, page),
        )
    }

    // ---------------------------------------------------------------- search

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        search(query, 1)?.items ?: emptyList()

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1)?.items ?: emptyList()

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val result = searchCatalog(base(), query.trim(), page)
        return newSearchResponseList(result.items, result.hasNext)
    }

    private suspend fun searchCatalog(base: String, searchTerm: String, page: Int): PageItems {
        val url = "$base/api/search?" + query(
            "categories[]" to "all",
            "query" to searchTerm,
            "language" to "all",
            "media" to "all",
            "status" to "all",
            "premium" to "all",
            "per_page" to "12",
            "page" to page.toString(),
            "gener" to "all",
            "sort" to "newest",
            "year" to "all",
        )
        val json = getJson(url) ?: return PageItems(emptyList(), false)
        return PageItems(
            parseVideos(json.optJSONArray("videos")),
            StarDimaData.hasNextPage(json, page),
        )
    }

    private fun parseVideos(array: JSONArray?, episodeFeed: Boolean = false): List<SearchResponse> {
        if (array == null) return emptyList()
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id").trim().takeIf { it.isNotEmpty() && it != "0" } ?: continue
            val baseTitle = item.optString("title").trim().ifBlank { "بدون عنوان" }
            val episodeId = item.optInt("episode_id", 0)
            val seasonNumber = item.optInt("season_number", 0)
            val episodeNumber = item.optInt("episode_number", 0)
            val title = if (episodeFeed && episodeId > 0 && episodeNumber > 0) {
                val season = if (seasonNumber > 0) "م$seasonNumber " else ""
                "$baseTitle - ${season}ح$episodeNumber"
            } else {
                baseTitle
            }
            val poster = item.optString("poster_url").trim()
                .ifBlank { item.optString("background_url").trim() }
                .ifBlank { null }
            val isSeries = item.optBoolean("is_series", false) || episodeId > 0 ||
                item.optString("seasons_count").contains(Regex("\\d")) &&
                !item.optString("seasons_count").contains("فيلم")
            out.add(
                newMovieSearchResponse(
                    title,
                    "$DETAIL_SCHEME$id",
                    searchTvType(item, isSeries),
                ) {
                    this.posterUrl = poster
                    this.year = item.optString("year").take(4).toIntOrNull()
                },
            )
        }
        return out
    }

    private fun searchTvType(item: JSONObject, isSeries: Boolean): TvType {
        val raw = item.optString("type").lowercase()
        val categories = buildString {
            append(item.optString("category"))
            val arr = item.optJSONArray("category") ?: item.optJSONArray("categories")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val value = arr.opt(i)
                    append(' ').append(if (value is JSONObject) value.optString("name") else value.toString())
                }
            }
        }.lowercase()
        return when {
            raw.contains("anime_movie") || raw.contains("anime movie") -> TvType.AnimeMovie
            raw.contains("anime") || categories.contains("أنمي") || categories.contains("anime") ->
                if (isSeries) TvType.Anime else TvType.AnimeMovie
            raw.contains("cartoon") || categories.contains("كرتون") || categories.contains("cartoon") -> TvType.Cartoon
            isSeries -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    // ---------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse {
        val base = base()
        val id = url.substringBefore('?').trimEnd('/').substringAfterLast('/').toIntOrNull()
            ?: return error("رابط المحتوى غير صالح.")
        val detail = getJson("$base/api/video/$id")
            ?: return error("تعذّر تحميل تفاصيل المحتوى.")

        val title = detail.optString("title").trim().ifBlank { "بدون عنوان" }
        val poster = detail.optString("poster_url").trim()
            .ifBlank { detail.optString("background_url").trim() }
            .ifBlank { null }
        val plot = detail.optString("description").trim().takeIf { it.isNotEmpty() && it != "null" }
        val year = detail.optString("year").take(4).toIntOrNull()
        val tags = parseTags(detail)
        val seasons = detail.optJSONArray("seasons") ?: JSONArray()
        val isSeries = normalizeType(detail.optString("type")) == "series" || seasons.length() > 0

        return if (isSeries) {
            val episodes = mutableListOf<Episode>()
            val seenEpisodeIds = HashSet<Int>()
            for (s in 0 until seasons.length()) {
                val season = seasons.optJSONObject(s) ?: continue
                val seasonId = season.optInt("id")
                val seasonNumber = season.optInt("season_number", s + 1)
                if (seasonId <= 0) continue
                val seasonEpisodes = getSeasonEpisodes(base, seasonId)
                for ((index, ep) in seasonEpisodes.withIndex()) {
                    val epId = ep.optInt("id")
                    if (epId <= 0 || !seenEpisodeIds.add(epId)) continue
                    val epNumber = ep.optInt("episode_number", index + 1)
                    val epSeason = ep.optInt("season_number", seasonNumber)
                    val episodeTitle = ep.optString("title").trim()
                    val displayName = if (episodeTitle.isBlank() || episodeTitle.contains("www.stardima.com_", true)) {
                        "الحلقة $epNumber"
                    } else {
                        episodeTitle
                    }
                    episodes.add(
                        newEpisode(episodeDataUrl(base, epId, ep)) {
                            this.name = displayName
                            this.season = epSeason
                            this.episode = epNumber
                            this.posterUrl = poster
                            this.description = ep.optString("overview").trim()
                                .takeIf { it.isNotEmpty() && it != "null" }
                        },
                    )
                }
            }
            episodes.sortWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

            newTvSeriesLoadResponse(title, url, searchTvType(detail, true), episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = detail.optString("background_url").trim().ifBlank { null }
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = actorsOf(detail)
                scoreOf(detail)?.let { this.score = it }
            }
        } else {
            newMovieLoadResponse(title, url, searchTvType(detail, false), "$MOVIE_DATA$id") {
                this.posterUrl = poster
                this.backgroundPosterUrl = detail.optString("background_url").trim().ifBlank { null }
                this.plot = plot
                this.year = year
                this.tags = tags
                this.actors = actorsOf(detail)
                scoreOf(detail)?.let { this.score = it }
            }
        }
    }

    private suspend fun getSeasonEpisodes(base: String, seasonId: Int): List<JSONObject> {
        val perPage = 20 // The HAR confirms this API's page size and total-count response.
        val maxPages = 100
        val result = mutableListOf<JSONObject>()
        for (page in 1..maxPages) {
            val url = "$base/api/episodes/$seasonId?" + query(
                "page" to page.toString(),
                "per_page" to perPage.toString(),
                "q" to "",
            )
            val response = getJson(url) ?: break
            val rows = response.optJSONArray("data") ?: break
            if (rows.length() == 0) break
            for (index in 0 until rows.length()) {
                rows.optJSONObject(index)?.let(result::add)
            }
            val total = response.optInt("total", -1)
            val lastPage = if (total > 0) (total + perPage - 1) / perPage else null
            if (lastPage != null && page >= lastPage) break
            if (lastPage == null && rows.length() < perPage) break
        }
        return result
    }

    private fun episodeDataUrl(base: String, id: Int, episode: JSONObject): String {
        val fields = mutableListOf<Pair<String, String>>()
        episode.optString("watch_url").trim().takeIf { it.startsWith("http", true) }
            ?.let { fields.add("sd_watch_url" to it) }
        episode.optString("download_url").trim().takeIf { it.startsWith("http", true) }
            ?.let { fields.add("sd_download_url" to it) }
        episode.optJSONArray("servers")?.takeIf { it.length() > 0 }
            ?.let { fields.add("sd_servers" to it.toString()) }
        val suffix = if (fields.isEmpty()) "" else "?" + query(*fields.toTypedArray())
        return "$base/api/episodes/$id$suffix"
    }

    private fun parseTags(detail: JSONObject): List<String> {
        val tags = detail.opt("tags")
        return when (tags) {
            is JSONArray -> (0 until tags.length()).mapNotNull { index ->
                tags.optString(index).trim().takeIf { it.isNotEmpty() && it != "null" }
            }
            is String -> tags.split(',').map(String::trim).filter(String::isNotEmpty)
            else -> emptyList()
        }
    }

    private fun actorsOf(detail: JSONObject): List<ActorData> {
        val cast = detail.opt("cast")
        val names = when (cast) {
            is JSONArray -> (0 until cast.length()).mapNotNull { index ->
                cast.optJSONObject(index)?.optString("name")?.trim()
                    ?: cast.optString(index).trim()
            }
            is String -> cast.split(',').map(String::trim)
            else -> emptyList()
        }
        return names.filter { it.isNotEmpty() && it != "null" }
            .distinct()
            .map { ActorData(Actor(it, null), roleString = null) }
    }

    private fun scoreOf(detail: JSONObject): Score? {
        val average = detail.optJSONObject("review_stats")?.optDouble("average", 0.0) ?: 0.0
        return average.takeIf { it > 0.0 }?.let { Score.from10(it) }
    }

    private suspend fun error(message: String): LoadResponse =
        newMovieLoadResponse(message, mainUrl, TvType.Movie, "") {
            this.plot = message
        }

    // ---------------------------------------------------------------- links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val base = base()
        val movie = data.contains(MOVIE_DATA)
        val id = when {
            movie -> data.substringAfter(MOVIE_DATA).takeWhile { it.isDigit() }
            data.contains(EPISODE_DATA) -> data.substringAfter(EPISODE_DATA).takeWhile { it.isDigit() }
            else -> Regex("/api/episodes/(\\d+)").find(data)?.groupValues?.getOrNull(1).orEmpty()
        }
        if (id.isBlank()) {
            android.util.Log.i(TAG, "loadLinks: unrecognized source data")
            return false
        }

        val sources = LinkedHashMap<String, StarDimaSource>()
        fun absorb(found: List<StarDimaSource>) {
            for (source in found) {
                sources.putIfAbsent(StarDimaData.dedupeKey(source.url), source)
            }
        }

        if (movie) {
            absorb(StarDimaData.collectSources(getJson("$base/api/video/$id")))
        } else {
            // The episode-list API returns these even when its `servers` array is
            // empty, so preserve them on Episode.data rather than discarding them.
            absorb(StarDimaData.episodeSources(data))
            absorb(StarDimaData.collectSources(getJson("$base/api/episodes/$id/servers")))
            absorb(getVipSources(base, id))
        }

        var foundAny = false
        val emitted = HashSet<String>()
        val emit: (ExtractorLink) -> Unit = { link ->
            if (emitted.add(link.url)) callback(link)
        }

        val orderedSources = sources.values.sortedBy { source ->
            when {
                source.label.equals("HyperWatching Download", true) -> 3
                source.label.equals("HyperWatching", true) -> 2
                StarDimaData.isDirectServer(source) -> 0
                else -> 1
            }
        }
        for (source in orderedSources) {
            val referer = source.referer ?: "$base/"
            if (StarDimaData.isDirectServer(source)) {
                val mediaType = when (StarDimaData.mediaKind(source.url)) {
                    StarDimaMediaKind.HLS -> ExtractorLinkType.M3U8
                    StarDimaMediaKind.DASH -> ExtractorLinkType.DASH
                    StarDimaMediaKind.VIDEO, null -> ExtractorLinkType.VIDEO
                }
                val headers = LinkedHashMap(source.headers).apply {
                    putIfAbsent("Referer", referer)
                }
                val label = source.label.ifBlank { "StarDima Direct" }
                emit(
                    newExtractorLink("StarDima - $label", label, source.url, mediaType) {
                        this.referer = referer
                        this.quality = source.quality ?: StarDimaData.parseQuality(label, source.url)
                            ?: com.lagradost.cloudstream3.utils.Qualities.Unknown.value
                        this.headers = headers
                    },
                )
                foundAny = true
                continue
            }

            try {
                if (loadExtractor(source.url, referer, subtitleCallback, emit)) foundAny = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep resolving sibling servers if one host is down.
            }
        }

        android.util.Log.i(
            TAG,
            "loadLinks path=${if (movie) "movie" else "episode"} id=$id " +
                "sources=${sources.size} emitted=${emitted.size} found=$foundAny",
        )
        return foundAny
    }

    /** `/api/episodes/{id}/serversvip` → AES-256-CBC → a source object. */
    private suspend fun getVipSources(base: String, id: String): List<StarDimaSource> {
        return try {
            val json = getJson("$base/api/episodes/$id/serversvip") ?: return emptyList()
            val payload = json.optString("encrypted_payload").takeIf { it.isNotBlank() } ?: return emptyList()
            val plain = decryptAes(payload) ?: return emptyList()
            StarDimaData.collectSources(JSONObject(plain))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun decryptAes(base64: String): String? {
        return try {
            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
                javax.crypto.spec.IvParameterSpec(AES_IV.toByteArray(Charsets.UTF_8))
            )
            String(cipher.doFinal(android.util.Base64.decode(base64, android.util.Base64.DEFAULT)), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

}
