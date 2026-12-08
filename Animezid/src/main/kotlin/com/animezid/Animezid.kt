package com.animezid

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.webkit.WebSettings
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.security.MessageDigest

class Animezid(private val context: Context) : MainAPI() {
    override var mainUrl = "https://animezid.org/"
    // Keep the canonical trailing slash without creating double slashes in generated paths.
    private val siteRoot: String get() = mainUrl.trimEnd('/')

    override var name = "انمي زد (Animezid)"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Anime, TvType.AnimeMovie, TvType.Cartoon,
        TvType.TvSeries, TvType.Movie, TvType.OVA
    )

    companion object {
        private const val TAG = "Animezid"
        // The protected API and captured stream servers are directly reachable; only launch a
        // browser when an actual provider challenge is detected.
        private const val OPEN_DIAGNOSTIC_WEBVIEW_ON_EPISODE_CLICK = false
        private const val FALLBACK_BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        private const val PB_ROTATION_SOURCE_ROUTE = 1
        private const val PB_ROTATION_ENCRYPTED_RESPONSE = 2
        private const val PB_ROTATION_SALTED_PROOF = 4
        private const val PB_ROTATION_WARMUP = 8
        private const val PB_ROTATION_SCRIPT_COOKIE = 16
        private const val PB_DEFAULT_PROOF_SALT = "a7c3e91f5d20b846"
        private const val MAX_PLAYER_REDIRECTS = 8
        private const val DIAGNOSTIC_MEDIA_CAPTURE_TIMEOUT_MS = 180_000L
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private const val HEX = "0123456789abcdef"
    }

    private val browserUserAgent: String by lazy {
        runCatching {
            WebSettings.getDefaultUserAgent(context)
                .replace("; wv)", ")")
                .replace("Version/4.0 ", "")
                .replace(" Version/4.0", "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }.getOrNull()?.takeIf(String::isNotBlank) ?: FALLBACK_BROWSER_UA
    }

    private val browserClientHintHeaders: Map<String, String> by lazy {
        val chromeVersion = Regex("(?:Chrome|Chromium)/([0-9]+)")
            .find(browserUserAgent)?.groupValues?.getOrNull(1)
        buildMap {
            put("Sec-CH-UA-Mobile", "?1")
            put("Sec-CH-UA-Platform", "\"Android\"")
            if (chromeVersion != null) {
                put(
                    "Sec-CH-UA",
                    "\"Chromium\";v=\"$chromeVersion\", \"Not.A/Brand\";v=\"24\", \"Google Chrome\";v=\"$chromeVersion\"",
                )
            }
        }
    }

    private val pageHeaders: Map<String, String> by lazy {
        mapOf(
            "User-Agent" to browserUserAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
            "Upgrade-Insecure-Requests" to "1",
        )
    }

    // =========================================================================
    // Main page sections
    // =========================================================================

    override val mainPage = mainPageOf(
        "$siteRoot/newvideos.php?page=" to "أحدث الإضافات",
        "$siteRoot/category.php?cat=anime&series_sort=newest&series_page=" to "الأنمي",
        "$siteRoot/category.php?cat=cartoon&series_sort=newest&series_page=" to "مسلسلات كرتون",
        "$siteRoot/category.php?cat=dubbed-anime&series_sort=newest&series_page=" to "أنمي مدبلج",
        "$siteRoot/category.php?cat=series&series_sort=newest&series_page=" to "المسلسلات",
        "$siteRoot/category.php?cat=movies&page=" to "الأفلام",
        "$siteRoot/category.php?cat=new-movies&page=" to "أحدث الأفلام",
        "$siteRoot/category.php?cat=dubbed-animation&page=" to "انيميشن مدبلج",
        "$siteRoot/category.php?cat=subbed-animation&page=" to "انيميشن مترجم",
        "$siteRoot/category.php?cat=disney-masr&page=" to "ديزني بالمصري",
        "$siteRoot/category.php?cat=spacetoon&series_sort=newest&series_page=" to "سبيستون",
        "$siteRoot/topvideos.php?page=" to "الأكثر مشاهدة"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = getPage(request.data + page)
        val items = collectCards(doc)
        return newHomePageResponse(
            list = HomePageList(request.name, items, isHorizontalImages = false),
            hasNext = items.size >= 40
        )
    }

    // =========================================================================
    // Search
    // =========================================================================

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = getPage("$siteRoot/search.php?keywords=${query.encode()}")
        return collectCards(doc)
    }

    /** Collect all title cards from a listing page, dropping season sub-pages. */
    private fun collectCards(doc: Document): List<SearchResponse> =
        doc.select("a.az-card__link, a.az-showcase-card__link")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = attr("href").ifBlank { return null }
        val absHref = fixUrl(href)
        if (absHref.contains("/season/")) return null

        val title = selectFirst(".az-card__title")?.text()?.trim()
            ?: selectFirst(".az-showcase-card__copy strong")?.text()?.trim()
            ?: attr("aria-label").trim()
        if (title.isBlank()) return null

        val poster = (selectFirst("img")?.let { img ->
            img.attr("src").ifBlank { img.attr("data-fallback") }
        })?.ifBlank { null }?.let { fixUrl(it) }

        val cardText = this.outerHtml() + " " + title

        val qualityText = Regex("""az-badge--quality">([^<]+)""")
            .find(cardText)?.groupValues?.get(1)?.trim()
        val ratingStr = Regex("""az-badge--rating[^>]*>.*?([0-9]+(?:\.[0-9]+)?)""")
            .find(cardText)?.groupValues?.get(1)
        val ribbon = Regex("""az-badge--ribbon[^>]*>\s*<span[^>]*>([^<]+)</span>""")
            .find(cardText)?.groupValues?.get(1)

        val isSeries = absHref.contains("/series/")
        val type = typeFromText(title, default = if (isSeries) TvType.Anime else TvType.Anime)

        val dubStatusSet = when {
            ribbon?.contains("مدبلج") == true -> setOf(DubStatus.Dubbed)
            ribbon?.contains("مترجم") == true -> setOf(DubStatus.Subbed)
            title.contains("مدبلج") || title.contains("مدبلجة") -> setOf(DubStatus.Dubbed)
            title.contains("مترجم") || title.contains("مترجمة") -> setOf(DubStatus.Subbed)
            else -> null
        }

        val searchQuality = when (qualityText) {
            "4K", "UHD" -> SearchQuality.UHD
            "FHD", "HD", "1080p" -> SearchQuality.HD
            "WEB-DL", "WEBRip", "WEB" -> SearchQuality.WebRip
            "BluRay", "BD" -> SearchQuality.BlueRay
            "HDRip", "HDTV" -> SearchQuality.HDR
            "DVDRip", "DVD" -> SearchQuality.DVD
            "CAM", "TS" -> SearchQuality.Cam
            else -> null
        }

        val score = ratingStr?.toDoubleOrNull()?.let { Score.from10(it) }

        return if (type == TvType.Movie || type == TvType.AnimeMovie) {
            newMovieSearchResponse(title, absHref, type) {
                this.posterUrl = poster
                searchQuality?.let { this.quality = it }
                score?.let { this.score = it }
            }
        } else {
            newAnimeSearchResponse(title, absHref, type) {
                this.posterUrl = poster
                searchQuality?.let { this.quality = it }
                score?.let { this.score = it }
                dubStatusSet?.let { this.dubStatus = it.toMutableSet() }
            }
        }
    }

    // =========================================================================
    // Load
    // =========================================================================

    override suspend fun load(url: String): LoadResponse {
        return when {
            url.contains("/series/") -> buildSeries(url)
            url.contains("watch.php") -> {
                val doc = getPage(url)
                val seriesLink = doc.selectFirst("a[href*='/series/']")?.attr("href")?.let { fixUrl(it) }
                val isEpisode =
                    doc.selectFirst("section.az-series-episodes a[href*='watch.php']") != null
                if (seriesLink != null && isEpisode) buildSeries(seriesLink)
                else buildMovie(url, doc)
            }
            else -> buildMovie(url, getPage(url))
        }
    }

    // -----------------------------------------------------------------
    // Series: enumerate every season page and its episodes
    // -----------------------------------------------------------------

    private suspend fun buildSeries(seriesUrl: String): LoadResponse {
        val doc = getPage(seriesUrl)

        val rawTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: "Animezid"
        val title = cleanupSeriesTitle(rawTitle)

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.ifBlank { null }?.let { fixUrl(it) }

        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?.ifBlank { null }
            ?: doc.selectFirst("section.az-series-detail-hero p")?.text()?.trim()

        val year = Regex("""(19|20)\d{2}""").find(doc.text())?.value?.toIntOrNull()

        val seasonLinks = doc.select("article.az-season-poster-card a[href*=/season/]")
            .mapNotNull { a ->
                val href = fixUrl(a.attr("href"))
                val num = Regex("/season/(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull()
                if (num != null) num to href else null
            }
            .sortedBy { it.first }
            .distinctBy { it.first }

        val episodes = mutableListOf<Episode>()
        val seen = mutableSetOf<String>()

        for ((seasonNum, seasonUrl2) in seasonLinks) {
            var page = 1
            while (page <= 60) {
                val pageUrl = if (page == 1) seasonUrl2 else "$seasonUrl2?page=$page"
                val pageDoc = try {
                    getPage(pageUrl, referer = seriesUrl)
                } catch (_: Exception) {
                    break
                }

                val cards = pageDoc.select("section.az-series-episodes a.az-card__link[href*='watch.php']")
                if (cards.isEmpty()) break

                var added = 0
                for (card in cards) {
                    val href = card.attr("href").ifBlank { continue }
                    val absHref = fixUrl(href)
                    if (!seen.add(absHref)) continue

                    val label = card.attr("aria-label") + " " + card.text()
                    val number = Regex("""الحلقة\s*(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull()
                        ?: 0

                    episodes.add(newEpisode(absHref) {
                        this.name = if (number > 0) "الحلقة $number" else null
                        this.episode = number
                        this.season = seasonNum
                    })
                    added++
                }

                if (added == 0) break
                page++
            }
        }

        val sorted = episodes.sortedWith(
            compareBy({ it.season ?: 0 }, { it.episode ?: Int.MAX_VALUE })
        )

        val type = typeFromText(title, default = TvType.Anime)

        return newAnimeLoadResponse(title, seriesUrl, type) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            addEpisodes(DubStatus.Subbed, sorted)
        }
    }

    // -----------------------------------------------------------------
    // Movie (single watch.php title)
    // -----------------------------------------------------------------

    private suspend fun buildMovie(watchUrl: String, doc: Document): LoadResponse {
        val rawTitle = doc.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?: "Animezid"
        val title = cleanupMovieTitle(rawTitle)

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.ifBlank { null }?.let { fixUrl(it) }

        val plot = doc.selectFirst("p.az-cinema-summary")?.text()?.trim()
            ?: doc.selectFirst(".az-watch-page .az-rich-text")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val year = Regex("""(19|20)\d{2}""").find(doc.text())?.value?.toIntOrNull()
        val tags = doc.select(".az-watch-tags__list a").mapNotNull { it.text().trim().ifBlank { null } }
        val type = typeFromText(title, tags, default = TvType.AnimeMovie)

        return newMovieLoadResponse(title, watchUrl, type, watchUrl) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
        }
    }

    // =========================================================================
    // Load links (protected playback API)
    // =========================================================================

    private data class PlaybackProof(
        val csrf: String,
        val token: String,
        val rotation: Int,
        val salt: String
    ) {
        val sessionToken: String get() = csrf.ifBlank { token }
    }

    private data class PlaybackSession(
        val create: String,
        val id: String,
        val headers: MutableMap<String, String>,
        val sources: List<JSONObject>,
        val proof: PlaybackProof
    )

    private class RateLimited(val retryAfterSeconds: Long?) : Exception()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        val playUrl = toPlayUrl(data)
        val watchUrl = toWatchUrl(data)
        var emittedLinks = 0
        var sourceCount = 0
        val countedCallback: (ExtractorLink) -> Unit = { link ->
            emittedLinks++
            callback(link)
        }
        logPlayback("load.start", "casting=$isCasting")
        val diagnosticWebView = if (OPEN_DIAGNOSTIC_WEBVIEW_ON_EPISODE_CLICK) {
            AnimezidDiagnosticWebView.show(watchUrl, playUrl)
        } else {
            null
        }
        val diagnosticWebViewId = diagnosticWebView?.id ?: 0L

        suspend fun emitDiagnosticStreamRubyLink(): Boolean {
            if (emittedLinks > 0) return true
            val handle = diagnosticWebView ?: return false
            AnimezidDiagnosticWebView.updateStatus(
                diagnosticWebViewId,
                "Cloudstream لم يجد رابطًا بعد؛ اترك نافذة التشخيص مفتوحة حتى يلتقط HLS، وستغلق تلقائيًا عند الالتقاط.",
            )
            val media = withTimeoutOrNull(DIAGNOSTIC_MEDIA_CAPTURE_TIMEOUT_MS) {
                handle.streamRubyMedia.await()
            }
            if (media == null) {
                logPlayback("webview.streamruby_hls.unavailable", "timeout_or_closed=true")
                AnimezidDiagnosticWebView.updateStatus(
                    diagnosticWebViewId,
                    "Cloudstream: لم يُلتقط رابط StreamRuby HLS قبل انتهاء الانتظار أو إغلاق النافذة.",
                )
                return false
            }
            emitBrowserMedia(media, "StreamRuby", countedCallback)
            logPlayback(
                "webview.streamruby_hls.emitted",
                "host=${AnimezidPlaybackSupport.safeHost(media.url)} referer_host=${AnimezidPlaybackSupport.safeHost(media.referer)}",
            )
            return emittedLinks > 0
        }

        val first = try {
            createPlaybackSession(playUrl, watchUrl, diagnosticWebViewId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rateLimit: RateLimited) {
            logPlayback(
                "session.rate_limited",
                "retry_after_s=${rateLimit.retryAfterSeconds ?: -1} retry=deferred",
            )
            logLoadFinish(startedAt, false, sourceCount, emittedLinks)
            updateDiagnosticLoadResult(diagnosticWebViewId, false, sourceCount, emittedLinks)
            return false
        } catch (exception: Exception) {
            logPlayback("session.failure", "exception=${exception.javaClass.simpleName}")
            null
        }
        if (first == null) {
            logPlayback("legacy.fallback", "reason=session_unavailable")
            val found = try {
                loadLegacyEmbeds(getPage(playUrl, referer = watchUrl), playUrl, subtitleCallback, countedCallback)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                logPlayback("legacy.failure", "exception=${exception.javaClass.simpleName}")
                false
            }
            var result = found || emittedLinks > 0
            if (!result) result = emitDiagnosticStreamRubyLink()
            logLoadFinish(startedAt, result, 0, emittedLinks)
            updateDiagnosticLoadResult(diagnosticWebViewId, result, 0, emittedLinks)
            return result
        }
        sourceCount = first.sources.size
        if (first.sources.isEmpty()) {
            logPlayback("legacy.fallback", "reason=session_has_no_sources")
            val found = try {
                loadLegacyEmbeds(getPage(playUrl, referer = watchUrl), playUrl, subtitleCallback, countedCallback)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                logPlayback("legacy.failure", "exception=${exception.javaClass.simpleName}")
                false
            }
            var result = found || emittedLinks > 0
            if (!result) result = emitDiagnosticStreamRubyLink()
            logLoadFinish(startedAt, result, sourceCount, emittedLinks)
            updateDiagnosticLoadResult(diagnosticWebViewId, result, sourceCount, emittedLinks)
            return result
        }

        // The capture shows a short Retry-After throttle after several source resolves.
        // Keep each playback session to five sources, and stop immediately if the API
        // returns 429 instead of retrying or opening sessions to work around the limit.
        val batchSize = 5
        var session = first ?: return false
        var sources = first.sources
        var found = false
        var stoppedByRateLimit = false
        var index = 0

        while (index < first.sources.size) {
            if (index > 0 && index % batchSize == 0) {
                var rotationRateLimited = false
                val rotatedSession = try {
                    createPlaybackSession(playUrl, watchUrl, diagnosticWebViewId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (rateLimit: RateLimited) {
                    rotationRateLimited = true
                    logPlayback(
                        "session.rotate.rate_limited",
                        "after_source=$index retry_after_s=${rateLimit.retryAfterSeconds ?: -1} retry=deferred",
                    )
                    null
                }
                if (rotatedSession == null) {
                    logPlayback("session.rotate.failure", "after_source=$index")
                    var result = found || emittedLinks > 0
                    if (!result && !rotationRateLimited) result = emitDiagnosticStreamRubyLink()
                    logLoadFinish(startedAt, result, sourceCount, emittedLinks)
                    updateDiagnosticLoadResult(diagnosticWebViewId, result, sourceCount, emittedLinks)
                    return result
                }
                session = rotatedSession
                sources = session.sources
                logPlayback("session.rotate.success", "after_source=$index sources=${sources.size}")
            }
            val end = minOf(index + batchSize, first.sources.size)
            for (i in index until end) {
                val src = sources.getOrNull(i)
                if (src == null) {
                    logPlayback("source.missing", "index=${i + 1} batch_sources=${sources.size}")
                    continue
                }
                val before = emittedLinks
                val ok = try {
                    resolveAndEmit(src, session, playUrl, i + 1, subtitleCallback, countedCallback)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (rateLimit: RateLimited) {
                    logPlayback(
                        "source.rate_limited",
                        "index=${i + 1} retry_after_s=${rateLimit.retryAfterSeconds ?: -1} retry=deferred",
                    )
                    stoppedByRateLimit = true
                    false
                } catch (exception: Exception) {
                    logPlayback("source.failure", "index=${i + 1} exception=${exception.javaClass.simpleName}")
                    false
                }
                if (ok || emittedLinks > before) found = true
                logPlayback(
                    "source.finish",
                    "index=${i + 1} result=${ok || emittedLinks > before} links=${emittedLinks - before}",
                )
                if (stoppedByRateLimit) break
                delay(600L)
            }
            if (stoppedByRateLimit) break
            index = end
            if (index < first.sources.size) delay(1200L)
        }
        var result = found || emittedLinks > 0
        if (!result && !stoppedByRateLimit) result = emitDiagnosticStreamRubyLink()
        logLoadFinish(startedAt, result, sourceCount, emittedLinks)
        updateDiagnosticLoadResult(diagnosticWebViewId, result, sourceCount, emittedLinks)
        return result
    }

    private fun updateDiagnosticLoadResult(
        diagnosticWebViewId: Long,
        result: Boolean,
        sources: Int,
        emittedLinks: Int,
    ) {
        val status = if (result) {
            "Cloudstream انتهى: links=$emittedLinks sources=$sources"
        } else {
            "Cloudstream لم يجد روابط: sources=$sources. ستبقى نافذة التشخيص مفتوحة."
        }
        AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, status)
        if (result) AnimezidDiagnosticWebView.closeAfterLinks(diagnosticWebViewId)
    }

    private fun logLoadFinish(startedAt: Long, found: Boolean, sources: Int, emittedLinks: Int) {
        logPlayback(
            "load.finish",
            "result=$found sources=$sources links=$emittedLinks duration_ms=${SystemClock.elapsedRealtime() - startedAt}",
        )
    }

    private fun logPlayback(event: String, fields: String = "") {
        val suffix = fields.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
        Log.i(TAG, "playback.$event$suffix")
    }

    /**
     * Replay the browser's watch.php -> play.php navigation and retain cookies issued by
     * either page. The playback API is bound to that PHP session, so do not replace it with
     * a synthetic player cookie before creating or resolving the session.
     */
    private fun hasPlaybackBootstrap(doc: Document): Boolean {
        val csrf = doc.selectFirst("[data-playback-csrf]")?.attr("data-playback-csrf").orEmpty()
        val sealedA = doc.selectFirst("[data-pb-a]")?.attr("data-pb-a").orEmpty()
        val sealedB = doc.selectFirst("[data-pb-b]")?.attr("data-pb-b").orEmpty()
        val token = unsealPlaybackToken(sealedA, sealedB).orEmpty()
        val createUrl = doc.selectFirst("[data-playback-create-url]")
            ?.attr("data-playback-create-url").orEmpty()
        return createUrl.isNotBlank() && (csrf.isNotBlank() || token.isNotBlank())
    }

    private fun playbackSources(session: JSONObject): List<JSONObject> {
        val containers = listOfNotNull(
            session,
            session.optJSONObject("data"),
            session.optJSONObject("result")
        )
        val arrayKeys = listOf("sources", "servers", "providers", "embeds", "items")
        val targetKeys = listOf(
            "id", "source_id", "sourceId", "r", "route", "resolve_url", "resolveUrl",
            "url", "file", "src", "launch_url", "launchUrl", "embed_url", "embedUrl", "link"
        )
        for (container in containers) {
            for (key in arrayKeys) {
                val array = container.optJSONArray(key) ?: continue
                val sources = (0 until array.length())
                    .mapNotNull { array.optJSONObject(it) }
                    .filter { source ->
                        targetKeys.any { field -> source.optString(field).let { it.isNotBlank() && it != "null" } }
                    }
                if (sources.isNotEmpty()) return sources
            }
        }
        return emptyList()
    }

    private fun JSONObject.firstNonBlank(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            optString(key).takeIf { it.isNotBlank() && it != "null" }
        }

    private suspend fun createPlaybackSession(
        playUrl: String,
        watchUrl: String,
        diagnosticWebViewId: Long,
    ): PlaybackSession? {
        logPlayback("session.create.start")
        AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, "Cloudstream: جاري إنشاء جلسة التشغيل")
        // Fetch watch.php explicitly: loadLinks can run with a fresh HTTP client after load(),
        // so relying on cookies from the metadata request is not safe.
        val carriedCookies = mutableMapOf<String, String>()
        val watchPage = try {
            app.get(watchUrl, headers = pageHeaders)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            logPlayback("watch.fetch.failure", "exception=${exception.javaClass.simpleName}")
            null
        }
        watchPage?.let {
            mergeRequestCookies(carriedCookies, it.okhttpResponse.request.header("Cookie"))
            mergeResponseCookies(carriedCookies, it.cookies)
        }
        watchPage?.takeIf { it.code == 429 }?.let { rateLimitedPage ->
            val retryAfter = AnimezidPlaybackSupport.retryAfterSeconds(
                rateLimitedPage.headers["Retry-After"] ?: rateLimitedPage.headers["retry-after"],
            )
            logPlayback("watch.rate_limited", "retry_after_s=${retryAfter ?: -1}")
            throw RateLimited(retryAfter)
        }
        logPlayback("watch.fetch.finish", "http=${watchPage?.code ?: -1}")
        AnimezidDiagnosticWebView.updateStatus(
            diagnosticWebViewId,
            "Cloudstream watch.php: HTTP ${watchPage?.code ?: -1}",
        )

        var response = try {
            // Let the HTTP client's cookie jar send the complete session to play.php; a
            // manually reconstructed header may omit cookies issued before this method ran.
            app.get(playUrl, headers = pageHeaders, referer = watchUrl)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            logPlayback("play.fetch.failure", "exception=${exception.javaClass.simpleName}")
            null
        }
        response?.let {
            mergeRequestCookies(carriedCookies, it.okhttpResponse.request.header("Cookie"))
            mergeResponseCookies(carriedCookies, it.cookies)
        }
        response?.takeIf { it.code == 429 }?.let { rateLimitedPage ->
            val retryAfter = AnimezidPlaybackSupport.retryAfterSeconds(
                rateLimitedPage.headers["Retry-After"] ?: rateLimitedPage.headers["retry-after"],
            )
            logPlayback("play.rate_limited", "retry_after_s=${retryAfter ?: -1}")
            throw RateLimited(retryAfter)
        }
        var bootstrapAvailable = response?.let { it.isSuccessful && hasPlaybackBootstrap(it.document) } == true
        logPlayback("play.fetch.finish", "http=${response?.code ?: -1} bootstrap=$bootstrapAvailable")
        AnimezidDiagnosticWebView.updateStatus(
            diagnosticWebViewId,
            "Cloudstream play.php: HTTP ${response?.code ?: -1}; bootstrap=$bootstrapAvailable",
        )

        if (!bootstrapAvailable) {
            // Retry without an explicit Cookie header in case the HTTP client has its own
            // cookie jar or the server rotated a stale session while serving play.php.
            val ordinaryPage = try {
                app.get(playUrl, headers = pageHeaders, referer = watchUrl)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                logPlayback("play.retry.failure", "exception=${exception.javaClass.simpleName}")
                null
            }
            ordinaryPage?.takeIf { it.code == 429 }?.let { rateLimitedPage ->
                val retryAfter = AnimezidPlaybackSupport.retryAfterSeconds(
                    rateLimitedPage.headers["Retry-After"] ?: rateLimitedPage.headers["retry-after"],
                )
                logPlayback("play.retry.rate_limited", "retry_after_s=${retryAfter ?: -1}")
                throw RateLimited(retryAfter)
            }
            if (ordinaryPage?.isSuccessful == true && hasPlaybackBootstrap(ordinaryPage.document)) {
                response = ordinaryPage
                mergeRequestCookies(carriedCookies, ordinaryPage.okhttpResponse.request.header("Cookie"))
                mergeResponseCookies(carriedCookies, ordinaryPage.cookies)
                bootstrapAvailable = true
            }
            logPlayback("play.retry.finish", "http=${ordinaryPage?.code ?: -1} bootstrap=$bootstrapAvailable")
            AnimezidDiagnosticWebView.updateStatus(
                diagnosticWebViewId,
                "Cloudstream play.php retry: HTTP ${ordinaryPage?.code ?: -1}; bootstrap=$bootstrapAvailable",
            )
        }
        val resp = response?.takeIf { it.isSuccessful && hasPlaybackBootstrap(it.document) } ?: run {
            logPlayback("session.create.failure", "reason=playback_bootstrap_missing")
            AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, "Cloudstream: playback bootstrap missing")
            return null
        }
        val doc = resp.document
        val csrf = doc.selectFirst("[data-playback-csrf]")?.attr("data-playback-csrf").orEmpty()
        val sealedA = doc.selectFirst("[data-pb-a]")?.attr("data-pb-a").orEmpty()
        val sealedB = doc.selectFirst("[data-pb-b]")?.attr("data-pb-b").orEmpty()
        val token = unsealPlaybackToken(sealedA, sealedB).orEmpty()
        val rotation = doc.selectFirst("[data-pb-v]")?.attr("data-pb-v")?.toIntOrNull() ?: 0
        if (csrf.isBlank() && token.isBlank()) {
            logPlayback("session.create.failure", "reason=playback_proof_missing")
            AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, "Cloudstream: CSRF/proof missing")
            return null
        }

        val rawCreate = doc.selectFirst("[data-playback-create-url]")?.attr("data-playback-create-url")
            ?: run {
                logPlayback("session.create.failure", "reason=create_route_missing")
                AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, "Cloudstream: create route missing")
                return null
            }
        val create = fixUrl(rawCreate).ifBlank {
            logPlayback("session.create.failure", "reason=create_route_invalid")
            AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, "Cloudstream: create route invalid")
            return null
        }
        val vid = doc.selectFirst("[data-video-uniq]")?.attr("data-video-uniq")
            ?.ifBlank { null }
            ?: Regex("vid=([A-Za-z0-9]+)").find(playUrl)?.groupValues?.get(1)
            ?: run {
                logPlayback("session.create.failure", "reason=content_id_missing")
                AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, "Cloudstream: content ID missing")
                return null
            }

        var proof = PlaybackProof(csrf, token, rotation, PB_DEFAULT_PROOF_SALT)
        if (csrf.isBlank() && (rotation and PB_ROTATION_SALTED_PROOF) != 0) {
            proof = proof.copy(salt = readPlaybackProofSalt(doc, playUrl) ?: PB_DEFAULT_PROOF_SALT)
        }
        val headers = playbackHeaders(carriedCookies["Cookie"])

        var extraHeaders: Map<String, String> = emptyMap()
        if ((rotation and PB_ROTATION_WARMUP) != 0) {
            val warmup = retryPost(
                create,
                headers,
                proof,
                mapOf<String, Any?>("content_id" to vid, "warm" to 1),
                maxRetries = 1,
                diagnosticStage = "session.warmup",
                diagnosticWebViewId = diagnosticWebViewId,
            ) ?: return null
            val warmToken = warmup.optString("w").ifBlank {
                logPlayback("session.warmup.failure", "reason=warm_token_missing")
                AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, "Cloudstream: warm-up token missing")
                return null
            }
            delay(1200L)
            extraHeaders = mapOf("X-Playback-Warm" to warmToken)
        }

        val session = retryPost(
            create,
            headers,
            proof,
            mapOf("content_id" to vid),
            extraHeaders = extraHeaders,
            diagnosticWebViewId = diagnosticWebViewId,
        ) ?: return null
        val sessionPayload = session.optJSONObject("data")
            ?: session.optJSONObject("result")
            ?: session
        val sid = sessionPayload.firstNonBlank("session_id", "sessionId", "sid", "id") ?: run {
            logPlayback("session.create.failure", "reason=session_id_missing")
            AnimezidDiagnosticWebView.updateStatus(diagnosticWebViewId, "Cloudstream: session ID missing")
            return null
        }
        val sources = playbackSources(session)
        val sourceTypes = sources.groupingBy { AnimezidPlaybackSupport.sourceTypeLogLabel(it.optString("type")) }
            .eachCount()
        logPlayback("session.create.finish", "sources=${sources.size} types=$sourceTypes")
        return PlaybackSession(create, sid, headers, sources, proof)
    }

    private suspend fun resolveAndEmit(
        src: JSONObject,
        session: PlaybackSession,
        playUrl: String,
        sourceIndex: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val provider = src.firstNonBlank("provider", "name", "server") ?: "Animezid"
        val providerLabel = AnimezidPlaybackSupport.providerLogLabel(provider)
        val sourceType = src.optString("type")
        val providerExtractor = AnimezidPlaybackSupport.providerExtractor(provider, sourceType)
        logPlayback(
            "source.start",
            "index=$sourceIndex provider=$providerLabel type=${AnimezidPlaybackSupport.sourceTypeLogLabel(sourceType)} extractor=${providerExtractor?.name ?: "generic"}",
        )

        val rotationUsesSourceRoute = (session.proof.rotation and PB_ROTATION_SOURCE_ROUTE) != 0
        val urlRoute = src.firstNonBlank("url")
            ?.takeIf { it.contains("/resolve") || it.contains("/web-playback/sessions/") }
        val sourceRoute = src.firstNonBlank("r", "route", "resolve_url", "resolveUrl") ?: urlRoute
        val normalizedRoute = sourceRoute?.let(::fixUrl)?.takeIf(::isSelfHost)
        val sourceId = src.firstNonBlank("id", "source_id", "sourceId")
        val directTarget = src.firstNonBlank(
            "launch_url", "launchUrl", "embed_url", "embedUrl", "url", "file", "src", "link"
        )
        val resolved = when {
            normalizedRoute != null -> resolveSource(
                normalizedRoute, session.headers, session.proof, providerLabel, sourceIndex,
            )
            rotationUsesSourceRoute -> {
                logPlayback("source.stop", "index=$sourceIndex reason=required_source_route_missing")
                return false
            }
            sourceId != null -> {
                val resolveUrl = "${session.create.trimEnd('/')}/${session.id}/sources/$sourceId/resolve"
                resolveSource(resolveUrl, session.headers, session.proof, providerLabel, sourceIndex)
            }
            directTarget != null -> JSONObject().put("launch_url", directTarget)
            else -> {
                logPlayback("source.stop", "index=$sourceIndex reason=no_source_target")
                return false
            }
        }
        val launchPayload = resolved.optJSONObject("data")
            ?: resolved.optJSONObject("result")
            ?: resolved
        val launchRaw = launchPayload.firstNonBlank(
            "launch_url", "launchUrl", "url", "file", "src", "embed_url", "embedUrl", "link"
        ) ?: run {
            logPlayback("source.resolve.empty", "index=$sourceIndex provider=$providerLabel")
            return false
        }
        val launchUrl = fixUrl(launchRaw)
        if (looksLikeMedia(launchUrl)) {
            emitMedia(launchUrl, provider, playUrl, callback)
            logPlayback("source.media.direct", "index=$sourceIndex provider=$providerLabel")
            return true
        }

        // Follow the launch chain one hop at a time so the Animezid PHP cookie is never
        // attached to a cross-site provider redirect.
        val landing = try {
            fetchPlayerLanding(launchUrl, session, playUrl, sourceIndex, providerLabel)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            logPlayback(
                "player.fetch.failure",
                "index=$sourceIndex provider=$providerLabel exception=${exception.javaClass.simpleName}",
            )
            AnimezidPlayerLanding(launchUrl, null, "", null, null)
        }
        val finalUrl = landing.url
        val finalHost = AnimezidPlaybackSupport.safeHost(finalUrl)
        if (finalUrl.isBlank() || isSelfHost(finalUrl)) {
            logPlayback("player.fetch.rejected", "index=$sourceIndex provider=$providerLabel host=$finalHost")
            return false
        }
        val challenge = landing.statusCode?.let {
            AnimezidPlaybackSupport.isCloudflareChallenge(it, landing.body, landing.cfMitigated, landing.server)
        } ?: false
        logPlayback(
            "player.fetch.finish",
            "index=$sourceIndex provider=$providerLabel host=$finalHost http=${landing.statusCode ?: -1} cloudflare_gate_marker=$challenge",
        )

        if (challenge) {
            logPlayback("webview.challenge.detected", "index=$sourceIndex provider=$providerLabel host=$finalHost")
            return captureBrowserMedia(finalUrl, provider, sourceIndex, callback)
        }

        val referer = "https://$finalHost/"
        val emittedUrls = HashSet<String>()
        var emittedCount = 0
        val countedExtractorCallback: (ExtractorLink) -> Unit = { link ->
            if (emittedUrls.add(link.url)) {
                emittedCount++
                callback(link)
            }
        }
        val customExtractor = providerExtractor?.let { extractorFor(it, finalUrl) }
        var extractorResult = false
        if (customExtractor != null) {
            extractorResult = try {
                customExtractor.getUrl(finalUrl, referer, subtitleCallback, countedExtractorCallback)
                emittedCount > 0
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                logPlayback(
                    "extractor.custom.failure",
                    "index=$sourceIndex provider=$providerLabel exception=${exception.javaClass.simpleName}",
                )
                false
            }
            logPlayback(
                "extractor.custom.finish",
                "index=$sourceIndex provider=$providerLabel links=$emittedCount",
            )
        } else {
            extractorResult = try {
                loadExtractor(finalUrl, referer, subtitleCallback, countedExtractorCallback)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                logPlayback(
                    "extractor.generic.failure",
                    "index=$sourceIndex provider=$providerLabel exception=${exception.javaClass.simpleName}",
                )
                false
            }
            logPlayback(
                "extractor.generic.finish",
                "index=$sourceIndex provider=$providerLabel result=$extractorResult links=$emittedCount",
            )
        }
        if (emittedCount > 0) return true
        if (extractorResult) {
            logPlayback("extractor.reported_success_without_links", "index=$sourceIndex provider=$providerLabel")
        }

        // A redirect can land directly on a media file even when the resolver omitted its type.
        AnimezidPlaybackSupport.mediaKind(finalUrl)?.let {
            emitMedia(finalUrl, provider, playUrl, callback)
            logPlayback("source.media.redirect", "index=$sourceIndex provider=$providerLabel")
            return true
        }
        if (AnimezidPlaybackSupport.isDoodStreamPlayer(provider, finalUrl)) {
            logPlayback("webview.doodstream.fallback", "index=$sourceIndex provider=$providerLabel host=$finalHost")
            if (captureBrowserMedia(finalUrl, provider, sourceIndex, callback)) return true
        }
        logPlayback("extractor.no_links", "index=$sourceIndex provider=$providerLabel host=$finalHost")
        return false
    }

    private suspend fun fetchPlayerLanding(
        launchUrl: String,
        session: PlaybackSession,
        playUrl: String,
        sourceIndex: Int,
        provider: String,
    ): AnimezidPlayerLanding {
        var currentUrl = launchUrl
        var currentReferer = playUrl
        val providerCookies = mutableMapOf<String, String>()

        for (hop in 0 until MAX_PLAYER_REDIRECTS) {
            val currentHost = AnimezidPlaybackSupport.safeHost(currentUrl)
            val requestHeaders = pageHeaders.toMutableMap().apply {
                this["Referer"] = currentReferer
                this["Sec-Fetch-Dest"] = "iframe"
                this["Sec-Fetch-Mode"] = "navigate"
                this["Sec-Fetch-Site"] = if (isSelfHost(currentUrl)) "same-origin" else "cross-site"
                val cookie = if (isSelfHost(currentUrl)) {
                    session.headers["Cookie"]
                } else {
                    providerCookies[currentHost]
                }
                cookie?.takeIf { it.isNotBlank() }?.let { this["Cookie"] = it }
            }

            val response = app.get(
                currentUrl,
                headers = requestHeaders,
                referer = currentReferer,
                allowRedirects = false,
            )
            val responseUrl = response.url.ifBlank { currentUrl }
            val responseHost = AnimezidPlaybackSupport.safeHost(responseUrl)
            if (isSelfHost(responseUrl)) {
                mergeResponseCookies(session.headers, response.cookies)
            } else if (response.cookies.isNotEmpty()) {
                AnimezidPlaybackCookies.merge(providerCookies[responseHost], response.cookies)
                    ?.let { providerCookies[responseHost] = it }
            }

            val location = (response.headers["Location"] ?: response.headers["location"])
                ?.trim().orEmpty()
            val nextUrl = if (response.code in REDIRECT_CODES && location.isNotBlank()) {
                resolveRedirectUrl(currentUrl, location)
            } else {
                null
            }
            if (nextUrl != null) {
                logPlayback(
                    "player.redirect",
                    "index=$sourceIndex provider=$provider from=$currentHost to=${AnimezidPlaybackSupport.safeHost(nextUrl)} http=${response.code} hop=${hop + 1}",
                )
                currentReferer = currentUrl
                currentUrl = nextUrl
                continue
            }

            val finalUrl = response.url.takeIf { it.isNotBlank() } ?: currentUrl
            return AnimezidPlayerLanding(
                url = finalUrl,
                statusCode = response.code,
                body = response.text,
                cfMitigated = response.headers["cf-mitigated"] ?: response.headers["CF-Mitigated"],
                server = response.headers["server"] ?: response.headers["Server"],
            )
        }

        logPlayback("player.redirect.failure", "index=$sourceIndex provider=$provider reason=redirect_limit")
        throw IllegalStateException("player redirect limit")
    }

    private fun resolveRedirectUrl(baseUrl: String, location: String): String? = try {
        val target = java.net.URI(baseUrl).resolve(location)
        if (target.scheme.orEmpty().lowercase() !in setOf("http", "https") || target.host.isNullOrBlank()) {
            null
        } else {
            target.toString()
        }
    } catch (_: Exception) {
        null
    }

    private data class AnimezidPlayerLanding(
        val url: String,
        val statusCode: Int?,
        val body: String,
        val cfMitigated: String?,
        val server: String?,
    )

    private fun extractorFor(
        provider: AnimezidPlaybackSupport.ProviderExtractor,
        playerUrl: String,
    ): ExtractorApi = when (provider) {
        AnimezidPlaybackSupport.ProviderExtractor.MegaMax -> AnimezidMegaMaxExtractor()
        // StreamRuby rotates embed traffic from rubyvidhub.com to hosts such as nuvorel.top.
        // Invoke its Animezid adapter by the authenticated source label, not redirect hostname.
        AnimezidPlaybackSupport.ProviderExtractor.StreamRuby -> AnimezidStreamRubyExtractor(browserUserAgent)
        AnimezidPlaybackSupport.ProviderExtractor.Uqload -> {
            val host = AnimezidPlaybackSupport.safeHost(playerUrl)
            if (host == "uqload.to" || host.endsWith(".uqload.to")) {
                AnimezidUqloadToExtractor(browserUserAgent)
            } else {
                AnimezidUqloadExtractor(browserUserAgent)
            }
        }
        AnimezidPlaybackSupport.ProviderExtractor.Abyss -> AnimezidAbyssExtractor()
        AnimezidPlaybackSupport.ProviderExtractor.VidTube -> AnimezidVidTubeExtractor()
    }

    private suspend fun captureBrowserMedia(
        url: String,
        provider: String,
        sourceIndex: Int,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val browserLinks = AnimezidChallengeWebView.open(url, provider, browserUserAgent)
        if (browserLinks.isEmpty()) {
            logPlayback(
                "webview.no_media",
                "index=$sourceIndex provider=${AnimezidPlaybackSupport.providerLogLabel(provider)}",
            )
            return false
        }
        browserLinks.forEach { media -> emitBrowserMedia(media, provider, callback) }
        logPlayback(
            "webview.media.captured",
            "index=$sourceIndex provider=${AnimezidPlaybackSupport.providerLogLabel(provider)} links=${browserLinks.size}",
        )
        return true
    }

    private suspend fun emitBrowserMedia(
        media: AnimezidBrowserMediaLink,
        provider: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        val kind = when (media.kind) {
            AnimezidPlaybackSupport.MediaKind.HLS -> ExtractorLinkType.M3U8
            AnimezidPlaybackSupport.MediaKind.DASH -> ExtractorLinkType.DASH
            AnimezidPlaybackSupport.MediaKind.VIDEO -> ExtractorLinkType.VIDEO
        }
        callback(
            newExtractorLink(
                source = name,
                name = "$name ${AnimezidPlaybackSupport.providerLogLabel(provider)}",
                url = media.url,
                type = kind,
            ) {
                this.referer = media.referer
                this.headers = media.headers
                this.quality = Qualities.Unknown.value
            },
        )
    }

    private suspend fun emitMedia(
        url: String,
        provider: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        callback(
            newExtractorLink(
                source = name,
                name = "$name $provider",
                url = url,
                type = when (AnimezidPlaybackSupport.mediaKind(url)) {
                    AnimezidPlaybackSupport.MediaKind.HLS -> ExtractorLinkType.M3U8
                    AnimezidPlaybackSupport.MediaKind.DASH -> ExtractorLinkType.DASH
                    AnimezidPlaybackSupport.MediaKind.VIDEO, null -> ExtractorLinkType.VIDEO
                }
            ) {
                this.referer = referer
                this.quality = Qualities.Unknown.value
                this.headers = mapOf("User-Agent" to browserUserAgent)
            }
        )
    }

    private suspend fun loadLegacyEmbeds(
        doc: Document,
        playUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val links = (doc.select("a[data-embed]").map { it.attr("data-embed") } +
            doc.select("iframe[src]").map { it.attr("src") })
            .filter { it.isNotBlank() }
            .map { fixUrl(it) }
            .distinct()
        logPlayback("legacy.start", "candidates=${links.size}")
        var found = false
        for ((index, link) in links.withIndex()) {
            var emittedForLink = 0
            try {
                val result = loadExtractor(link, playUrl, subtitleCallback) { extractorLink ->
                    emittedForLink++
                    callback(extractorLink)
                }
                if (emittedForLink > 0) found = true
                logPlayback(
                    "legacy.extractor.finish",
                    "index=${index + 1} host=${AnimezidPlaybackSupport.safeHost(link)} result=$result links=$emittedForLink",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                logPlayback("legacy.extractor.failure", "index=${index + 1} host=${AnimezidPlaybackSupport.safeHost(link)} exception=${exception.javaClass.simpleName}")
            }
        }
        return found
    }

    private suspend fun retryPost(
        url: String,
        headers: MutableMap<String, String>,
        proof: PlaybackProof,
        jsonBody: Map<String, Any?>,
        extraHeaders: Map<String, String> = emptyMap(),
        maxRetries: Int = 3,
        diagnosticStage: String = "session.create",
        diagnosticWebViewId: Long = 0L,
    ): JSONObject? {
        repeat(maxRetries) { attempt ->
            try {
                val requestHeaders = playbackRequestHeaders(proof, headers, url, extraHeaders)
                if (attempt == 0) {
                    val authMode = when {
                        requestHeaders["X-Playback-CSRF"].isNullOrBlank().not() -> "csrf"
                        requestHeaders["X-Playback-Proof"].isNullOrBlank().not() -> "proof"
                        else -> "missing"
                    }
                    val cookie = requestHeaders["Cookie"].orEmpty()
                    val cookieNames = AnimezidPlaybackCookies.parseCookieHeader(cookie).keys
                    val cookieCount = cookieNames.size
                    val phpSessionCookiePresent = cookieNames.any { it.equals("PHPSESSID", ignoreCase = true) }
                    val originOk = isSelfHost(requestHeaders["Origin"].orEmpty())
                    val refererPresent = !requestHeaders["Referer"].isNullOrBlank()
                    val warmPresent = requestHeaders["X-Playback-Warm"].isNullOrBlank().not()
                    logPlayback(
                        "$diagnosticStage.request",
                        "host=${AnimezidPlaybackSupport.safeHost(url)} auth=$authMode cookie_header_present=${cookie.isNotBlank()} cookie_header_count=$cookieCount php_session_cookie_present=$phpSessionCookiePresent origin_animezid=$originOk referer_present=$refererPresent warm_present=$warmPresent rotation=${proof.rotation}",
                    )
                    AnimezidDiagnosticWebView.updateStatus(
                        diagnosticWebViewId,
                        "$diagnosticStage request: host=${AnimezidPlaybackSupport.safeHost(url)} auth=$authMode cookie_header=${cookie.isNotBlank()} count=$cookieCount php_session=$phpSessionCookiePresent origin_ok=$originOk referer_present=$refererPresent warm=$warmPresent rotation=${proof.rotation}",
                    )
                }
                val resp = app.post(url, headers = requestHeaders, json = jsonBody)
                mergeRequestCookies(headers, resp.okhttpResponse.request.header("Cookie"))
                mergeResponseCookies(headers, resp.cookies)
                val body = resp.text
                val cfMitigated = resp.headers["cf-mitigated"] ?: resp.headers["CF-Mitigated"]
                val server = resp.headers["server"] ?: resp.headers["Server"]
                val contentType = resp.headers["content-type"] ?: resp.headers["Content-Type"]
                val isSuccessStatus = resp.code == 200 || resp.code == 201
                val payload = if (isSuccessStatus) decodePlaybackResponse(body, proof) else null
                val challengeMarker = AnimezidPlaybackSupport.isCloudflareChallenge(
                    resp.code,
                    body,
                    cfMitigated,
                    server,
                )
                val safeError = AnimezidPlaybackSupport.safePlaybackErrorLabel(body)
                val isRateLimited = AnimezidPlaybackSupport.isRateLimited(
                    resp.code,
                    payload?.optString("error")?.takeIf { it.isNotBlank() } ?: safeError,
                )
                val retryAfter = if (isRateLimited) {
                    AnimezidPlaybackSupport.retryAfterSeconds(
                        resp.headers["Retry-After"] ?: resp.headers["retry-after"],
                    )
                } else {
                    null
                }
                val apiError = when {
                    isRateLimited -> "rate_limited"
                    resp.code >= 400 || payload == null || payload.has("error") -> safeError
                    else -> "not_checked"
                }
                val mimeLabel = AnimezidPlaybackSupport.responseContentTypeLabel(contentType)
                val serverLabel = AnimezidPlaybackSupport.responseServerLabel(server)
                val mitigationLabel = AnimezidPlaybackSupport.responseMitigationLabel(cfMitigated)
                logPlayback(
                    "$diagnosticStage.response",
                    "attempt=${attempt + 1} http=${resp.code} decoded=${payload != null} mime=$mimeLabel server=$serverLabel cf_mitigated=$mitigationLabel cf_gate_signal=$challengeMarker api_error=$apiError retry_after_s=${retryAfter ?: -1} body_chars=${body.length}",
                )
                AnimezidDiagnosticWebView.updateStatus(
                    diagnosticWebViewId,
                    "$diagnosticStage #${attempt + 1}: HTTP ${resp.code}; mime=$mimeLabel server=$serverLabel cf_mitigated=$mitigationLabel gate_signal=$challengeMarker error=$apiError retry_after_s=${retryAfter ?: -1}",
                )
                if (isRateLimited) throw RateLimited(retryAfter)
                if (resp.code in 400..499) return null
                if (isSuccessStatus && payload?.has("error") == true) return null
                if (isSuccessStatus && payload != null) return payload
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rateLimit: RateLimited) {
                throw rateLimit
            } catch (exception: Exception) {
                logPlayback(
                    "$diagnosticStage.exception",
                    "attempt=${attempt + 1} exception=${exception.javaClass.simpleName}",
                )
                AnimezidDiagnosticWebView.updateStatus(
                    diagnosticWebViewId,
                    "$diagnosticStage request exception: ${exception.javaClass.simpleName}",
                )
            }
            delay(600L * (attempt + 1))
        }
        logPlayback("$diagnosticStage.failure", "attempts=$maxRetries")
        AnimezidDiagnosticWebView.updateStatus(
            diagnosticWebViewId,
            "$diagnosticStage failed after $maxRetries attempt(s)",
        )
        return null
    }

    /**
     * Resolve one source. Retry transient server/transport errors, but honor an explicit
     * Retry-After response without retrying or rotating the request.
     */
    private suspend fun resolveSource(
        url: String,
        headers: MutableMap<String, String>,
        proof: PlaybackProof,
        provider: String,
        sourceIndex: Int,
    ): JSONObject {
        repeat(3) { attempt ->
            val resp = try {
                val requestHeaders = playbackRequestHeaders(proof, headers, url)
                app.post(url, headers = requestHeaders, json = emptyMap<String, Any?>())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                logPlayback(
                    "resolve.exception",
                    "index=$sourceIndex provider=$provider attempt=${attempt + 1} exception=${exception.javaClass.simpleName}",
                )
                null
            }
            if (resp != null) {
                mergeRequestCookies(headers, resp.okhttpResponse.request.header("Cookie"))
                mergeResponseCookies(headers, resp.cookies)
                val body = resp.text
                val isSuccessStatus = resp.code == 200 || resp.code == 201
                val payload = if (isSuccessStatus) decodePlaybackResponse(body, proof) else null
                val apiError = AnimezidPlaybackSupport.safePlaybackErrorLabel(body)
                val rateLimitError = payload?.optString("error")?.takeIf { it.isNotBlank() } ?: apiError
                if (AnimezidPlaybackSupport.isRateLimited(resp.code, rateLimitError)) {
                    val retryAfter = AnimezidPlaybackSupport.retryAfterSeconds(
                        resp.headers["Retry-After"] ?: resp.headers["retry-after"],
                    )
                    logPlayback(
                        "resolve.response",
                        "index=$sourceIndex provider=$provider attempt=${attempt + 1} http=${resp.code} rate_limited=true retry_after_s=${retryAfter ?: -1}",
                    )
                    throw RateLimited(retryAfter)
                }
                if (isSuccessStatus && payload != null && !payload.has("error")) {
                    logPlayback(
                        "resolve.response",
                        "index=$sourceIndex provider=$provider attempt=${attempt + 1} http=${resp.code} decoded=true",
                    )
                    return payload
                }
                logPlayback(
                    "resolve.response",
                    "index=$sourceIndex provider=$provider attempt=${attempt + 1} http=${resp.code} decoded=${payload != null} api_error=$apiError",
                )
                if (resp.code in 400..499 || (isSuccessStatus && payload?.has("error") == true)) {
                    return JSONObject()
                }
            }
            delay(1200L * (attempt + 1))
        }
        logPlayback("resolve.failure", "index=$sourceIndex provider=$provider reason=no_valid_response")
        return JSONObject()
    }

    // Browser headers observed on the protected API; the route-bound proof and complete
    // PHP cookie context are added below.
    private fun playbackHeaders(cookieHeader: String?): MutableMap<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to browserUserAgent,
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Content-Type" to "application/json",
            "Origin" to siteRoot,
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin",
            "Sec-GPC" to "1",
        )
        headers.putAll(browserClientHintHeaders)
        cookieHeader?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        return headers
    }

    /** Build the same route-bound authentication headers that visitor.js sends. */
    private fun playbackRequestHeaders(
        proof: PlaybackProof,
        baseHeaders: MutableMap<String, String>,
        url: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): MutableMap<String, String> {
        val headers = baseHeaders.toMutableMap()
        headers.remove("X-Playback-CSRF")
        headers.remove("X-Playback-Proof")
        if (proof.csrf.isNotBlank()) {
            headers["X-Playback-CSRF"] = proof.csrf
        } else {
            val saltPrefix = if ((proof.rotation and PB_ROTATION_SALTED_PROOF) != 0) {
                "${proof.salt}|"
            } else {
                ""
            }
            headers["X-Playback-Proof"] = sha256Hex("$saltPrefix${proof.token}|${playbackPath(url)}")
        }

        if ((proof.rotation and PB_ROTATION_SCRIPT_COOKIE) != 0) {
            val playerCookie = sha256Hex("pc|${proof.sessionToken}").take(32)
            mergeResponseCookies(headers, mapOf("az_pc" to playerCookie))
        }
        extraHeaders.forEach { (key, value) -> headers[key] = value }
        return headers
    }

    private fun playbackPath(url: String): String {
        return try {
            java.net.URI(url).rawPath?.takeIf { it.isNotBlank() } ?: "/"
        } catch (_: Exception) {
            url.substringAfter("://", url).substringAfter('/', "/").substringBefore('?')
                .ifBlank { "/" }
        }
    }

    /** Decode the optional block-XOR response wrapper used by rotation card 2. */
    private fun decodePlaybackResponse(text: String, proof: PlaybackProof): JSONObject? {
        val payload = try {
            JSONObject(text)
        } catch (_: Exception) {
            return null
        }
        if ((proof.rotation and PB_ROTATION_ENCRYPTED_RESPONSE) == 0) return payload

        val encoded = payload.optString("d")
        val nonce = payload.optString("n")
        if (encoded.isBlank() || nonce.isBlank()) return payload

        return try {
            val cipher = Base64.decode(encoded, Base64.DEFAULT)
            val plain = ByteArray(cipher.size)
            var block = 0
            while (block * 32 < cipher.size) {
                val stream = sha256Bytes("${proof.sessionToken}|enc|$nonce|$block")
                val start = block * 32
                val end = minOf(start + 32, cipher.size)
                for (index in start until end) {
                    plain[index] = (cipher[index].toInt() xor stream[index - start].toInt()).toByte()
                }
                block++
            }
            JSONObject(String(plain, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256Bytes(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    private fun sha256Hex(value: String): String = sha256Bytes(value).toHex()

    private fun ByteArray.toHex(): String {
        val chars = CharArray(size * 2)
        for (index in indices) {
            val value = this[index].toInt() and 0xff
            chars[index * 2] = HEX[value ushr 4]
            chars[index * 2 + 1] = HEX[value and 0x0f]
        }
        return String(chars)
    }

    private fun unsealPlaybackToken(sealed: String, mask: String): String? {
        val sealedBytes = hexToBytes(sealed) ?: return null
        val maskBytes = hexToBytes(mask) ?: return null
        if (sealedBytes.size != 32 || maskBytes.size != 32) return null
        return ByteArray(sealedBytes.size) { index ->
            (sealedBytes[index].toInt() xor maskBytes[index].toInt()).toByte()
        }.toHex()
    }

    private fun hexToBytes(value: String): ByteArray? {
        val text = value.trim()
        if (text.isEmpty() || text.length % 2 != 0) return null
        val result = ByteArray(text.length / 2)
        for (index in result.indices) {
            val high = Character.digit(text[index * 2], 16)
            val low = Character.digit(text[index * 2 + 1], 16)
            if (high < 0 || low < 0) return null
            result[index] = ((high shl 4) or low).toByte()
        }
        return result
    }

    private suspend fun readPlaybackProofSalt(doc: Document, playUrl: String): String? {
        val scriptUrl = doc.select("script[src]")
            .map { it.attr("src") }
            .firstOrNull { it.contains("visitor.js", ignoreCase = true) }
            ?.let { fixUrl(it) }
            ?: return null
        return try {
            val response = app.get(scriptUrl, headers = pageHeaders, referer = playUrl)
            if (response.code == 429) {
                val retryAfter = AnimezidPlaybackSupport.retryAfterSeconds(
                    response.headers["Retry-After"] ?: response.headers["retry-after"],
                )
                logPlayback("proof_salt.rate_limited", "retry_after_s=${retryAfter ?: -1}")
                throw RateLimited(retryAfter)
            }
            if (!response.isSuccessful) return null
            Regex("""playbackProofSalt\s*=\s*['"]([^'"]+)['"]""")
                .find(response.text)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rateLimit: RateLimited) {
            throw rateLimit
        } catch (_: Exception) {
            null
        }
    }

    private fun mergeRequestCookies(headers: MutableMap<String, String>, requestCookieHeader: String?) {
        val requestCookies = AnimezidPlaybackCookies.parseCookieHeader(requestCookieHeader)
        if (requestCookies.isEmpty()) return
        AnimezidPlaybackCookies.merge(headers["Cookie"], requestCookies)?.let { headers["Cookie"] = it }
    }

    private fun mergeResponseCookies(headers: MutableMap<String, String>, cookies: Map<String, String>) {
        if (cookies.isEmpty()) return
        AnimezidPlaybackCookies.merge(headers["Cookie"], cookies)?.let { headers["Cookie"] = it }
    }

    private fun toPlayUrl(data: String): String =
        AnimezidPlaybackUrls.toPlayUrl(data, siteRoot)

    private fun toWatchUrl(data: String): String =
        AnimezidPlaybackUrls.toWatchUrl(data, siteRoot)

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun isSelfHost(url: String): Boolean =
        AnimezidPlaybackSupport.isAnimezidHttpUrl(url)

    private fun looksLikeMedia(url: String): Boolean =
        AnimezidPlaybackSupport.mediaKind(url) != null

    private suspend fun getPage(url: String, referer: String? = null): Document =
        app.get(url, headers = pageHeaders, referer = referer ?: mainUrl).document

    private fun typeFromText(
        text: String,
        tags: List<String>? = null,
        default: TvType
    ): TvType {
        val combined = text.lowercase() + " " + (tags?.joinToString(" ")?.lowercase() ?: "")
        return when {
            combined.contains("كرتون") && combined.contains("فيلم") -> TvType.AnimeMovie
            combined.contains("كرتون") || combined.contains("cartoon") -> TvType.Cartoon
            combined.contains("انيميشن") && combined.contains("فيلم") -> TvType.AnimeMovie
            combined.contains("انيميشن") -> TvType.Cartoon
            combined.contains("فيلم") &&
                (combined.contains("انمي") || combined.contains("انيميشن")) -> TvType.AnimeMovie
            combined.contains("فيلم") -> TvType.Movie
            combined.contains("مسلسل") -> TvType.TvSeries
            combined.contains("مانغا") || combined.contains("اوفا") -> TvType.OVA
            else -> default
        }
    }

    private fun cleanupSeriesTitle(raw: String): String {
        var t = raw.trim()
        t = t.removePrefix("انمي").trim()
        t = t.removePrefix("أنمي").trim()
        t = t.removePrefix("مسلسل كرتون").trim()
        t = t.removePrefix("مسلسل").trim()
        t = t.removePrefix("كرتون").trim()
        t = t.replace(Regex("""\s*\|\s*.*$"""), "").trim()
        t = t.replace(Regex("""\s*(الموسم|المواسم)\s+\S+.*$"""), "").trim()
        t = t.replace(Regex("""\s*الحلقة\s+\S+.*$"""), "").trim()
        t = t.replace(Regex("""\s*(مترجم(?:ة)?|مدبلج(?:ة)?)\s*$"""), "").trim()
        return t.ifBlank { raw.trim() }
    }

    private fun cleanupMovieTitle(raw: String): String {
        var t = raw.trim()
        t = t.removePrefix("مشاهدة وتحميل").trim()
        t = t.removePrefix("مشاهدة").trim()
        t = t.replace(Regex("""\s*اونلاين.*$"""), "").trim()
        t = t.replace(Regex("""\s*مترجم(?:ة)?\s*$"""), "").trim()
        t = t.replace(Regex("""\s*مدبلج(?:ة)?\s*$"""), "").trim()
        return t
    }

    private fun String.encode(): String = URLEncoder.encode(this, "UTF-8")

    private fun fixUrl(url: String): String {
        if (url.isBlank()) return url
        return when {
            url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> siteRoot + url
            else -> "$siteRoot/$url"
        }
    }
}
