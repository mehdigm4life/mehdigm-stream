package com.animeblkom

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

class AnimeBlkom(private val context: Context) : MainAPI() {
    override var mainUrl = AnimeBlkomParser.SITE_URL
    override var name = "أنمي بالكوم (AnimeBlkom)"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val userAgent: String by lazy {
        // Cloudflare clearance is commonly bound to the User-Agent used during verification.
        // Reuse the saved value after process restarts instead of silently changing that identity.
        storedCloudflareSession()?.userAgent ?: runCatching {
            WebSettings.getDefaultUserAgent(context)
                .replace("; wv)", ")")
                .replace("Version/4.0 ", "")
                .replace(" Version/4.0", "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }.getOrNull()?.takeIf(String::isNotBlank) ?: DEFAULT_USER_AGENT
    }

    private data class SiteHtmlResponse(
        val code: Int,
        val body: String,
        val cfMitigated: String?,
        val server: String?,
        val cfRay: String?,
        val requestCookieHeader: String?,
    ) {
        fun isCloudflareChallenge(): Boolean = AnimeBlkomParser.isCloudflareChallenge(
            code = code,
            body = body,
            cfMitigatedHeader = cfMitigated,
            serverHeader = server,
            cfRayHeader = cfRay,
        )

        fun isDefinitiveCloudflareChallenge(): Boolean = AnimeBlkomParser.isDefinitiveCloudflareChallenge(
            code = code,
            body = body,
            cfMitigatedHeader = cfMitigated,
            serverHeader = server,
            cfRayHeader = cfRay,
        )

        fun usableHtml(): String? = body.takeIf {
            code in 200..299 && it.isNotBlank() && !isCloudflareChallenge()
        }
    }

    private data class WebViewChallengeResult(
        val html: String,
        val cookies: String?,
        val sessionSaved: Boolean,
    )

    private val cloudflareMutex = Mutex()
    private val cloudflareRequestTracker = AnimeBlkomCloudflareRequestTracker()
    private val requestGate = globalRequestGate
    private val cloudflareSessionPreferences by lazy {
        context.applicationContext.getSharedPreferences(CF_SESSION_PREFS, Context.MODE_PRIVATE)
    }

    private fun storedCloudflareSession(): AnimeBlkomCloudflareSession? = synchronized(cloudflareSessionLock) {
        val preferences = cloudflareSessionPreferences
        val rawCookies = preferences.getString(KEY_CF_COOKIES, null)
        val rawOrigin = preferences.getString(KEY_CF_ORIGIN, null)
        val rawUserAgent = preferences.getString(KEY_CF_USER_AGENT, null)
        val session = AnimeBlkomCookieSession.createSession(rawCookies, rawOrigin, rawUserAgent)
        if (session == null && (rawCookies != null || rawOrigin != null || rawUserAgent != null)) {
            clearStoredCloudflareSession()
        }
        session
    }

    private fun saveCloudflareSession(cookieHeader: String?): Boolean = synchronized(cloudflareSessionLock) {
        val session = AnimeBlkomCookieSession.createSession(cookieHeader, mainUrl, userAgent)
            ?: return@synchronized false
        runCatching {
            cloudflareSessionPreferences.edit()
                .putString(KEY_CF_COOKIES, session.cookieHeader)
                .putString(KEY_CF_ORIGIN, session.siteOrigin)
                .putString(KEY_CF_USER_AGENT, session.userAgent)
                .commit()
        }.getOrDefault(false)
    }

    private fun clearStoredCloudflareSession() = synchronized(cloudflareSessionLock) {
        runCatching {
            cloudflareSessionPreferences.edit()
                .remove(KEY_CF_COOKIES)
                .remove(KEY_CF_ORIGIN)
                .remove(KEY_CF_USER_AGENT)
                .commit()
        }
    }

    /** Rehydrate missing cookies without overwriting a newer value already present in Chromium. */
    private suspend fun restorePersistedCloudflareSession(targetUrl: String): Boolean {
        if (!AnimeBlkomParser.isSiteUrl(targetUrl)) return false
        val session = storedCloudflareSession()
            ?.takeIf { it.matches(targetUrl, mainUrl, userAgent) }
            ?: return false
        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        val rootUrl = "${mainUrl.trimEnd('/')}/"
        val existingCookies = mergeCookieHeaders(
            runCatching { cookieManager.getCookie(targetUrl) }.getOrNull(),
            runCatching { cookieManager.getCookie(rootUrl) }.getOrNull(),
        )
        val existingPairs = AnimeBlkomCookieSession.parseCookieHeader(existingCookies)
        val existingByName = existingPairs.associateBy { it.name.lowercase() }
        val existingSession = AnimeBlkomCookieSession.createSession(existingCookies, mainUrl, userAgent)
        if (existingSession != null && existingSession.cookieHeader != session.cookieHeader) {
            // Chromium is the live WebView jar; keep a newer browser-issued clearance across a restart.
            saveCloudflareSession(existingSession.cookieHeader)
        }
        val missingCookies = AnimeBlkomCookieSession.parseCookieHeader(session.cookieHeader)
            .filter { it.name.lowercase() !in existingByName }
        if (missingCookies.isEmpty()) return true
        val siteDomain = runCatching { URI(mainUrl).host?.lowercase() }.getOrNull() ?: return false

        return withContext(Dispatchers.Main) {
            withTimeoutOrNull(4_000L) {
                suspendCancellableCoroutine { continuation ->
                    val manager = runCatching { CookieManager.getInstance() }.getOrNull()
                    if (manager == null) {
                        if (continuation.isActive) continuation.resume(false)
                        return@suspendCancellableCoroutine
                    }
                    runCatching { manager.setAcceptCookie(true) }
                    val remaining = AtomicInteger(missingCookies.size)
                    val restored = java.util.concurrent.atomic.AtomicBoolean(true)
                    fun finish(accepted: Boolean) {
                        if (!accepted) restored.set(false)
                        if (remaining.decrementAndGet() == 0) {
                            runCatching { manager.flush() }
                            if (continuation.isActive) continuation.resume(restored.get())
                        }
                    }
                    missingCookies.forEach { cookie ->
                        runCatching {
                            manager.setCookie(targetUrl, cookie.asSetCookieHeader(siteDomain)) { accepted ->
                                finish(accepted)
                            }
                        }.onFailure {
                            finish(false)
                        }
                    }
                }
            } ?: false
        }
    }

    /** Invalidate a rejected HTTP clearance only when the browser no longer holds that token. */
    private suspend fun clearRejectedCloudflareSession(
        targetUrl: String,
        rejectedCookieHeader: String,
        diagnostics: AnimeBlkomDiagnosticSession? = null,
        host: String = "blkom.com",
    ): Boolean {
        val rejectedClearance = AnimeBlkomCookieSession.clearanceValue(rejectedCookieHeader)
        if (rejectedClearance == null) return false

        var storedWasRejected = false
        var storedSessionPresent = false
        var rejectionIgnoredReason = "concurrent_or_changed_session"
        val invalidated = cloudflareRequestTracker.runIfSafeToInvalidate(rejectedClearance) {
            synchronized(cloudflareSessionLock) {
                val preferences = cloudflareSessionPreferences
                val rawCookies = preferences.getString(KEY_CF_COOKIES, null)
                val rawOrigin = preferences.getString(KEY_CF_ORIGIN, null)
                val rawUserAgent = preferences.getString(KEY_CF_USER_AGENT, null)
                val storedSession = AnimeBlkomCookieSession.createSession(rawCookies, rawOrigin, rawUserAgent)
                storedSessionPresent = storedSession != null
                storedWasRejected = storedSession != null &&
                    AnimeBlkomCookieSession.clearanceValue(storedSession.cookieHeader) == rejectedClearance &&
                    storedSession.matches(targetUrl, mainUrl, userAgent)

                val browserCookies = runCatching {
                    val cookieManager = CookieManager.getInstance()
                    mergeCookieHeaders(
                        cookieManager.getCookie(targetUrl),
                        cookieManager.getCookie("${mainUrl.trimEnd('/')}/"),
                    )
                }
                if (browserCookies.isFailure) {
                    rejectionIgnoredReason = "browser_cookie_lookup_failed"
                    return@synchronized false
                }
                if (AnimeBlkomCookieSession.isClearancePresentInBrowser(
                        rejectedCookieHeader,
                        browserCookies.getOrNull(),
                    )
                ) {
                    // A challenge from app.get cannot prove that Chromium rejects its own clearance:
                    // Cloudflare may bind clearance to the browser/TLS client. Let WebView refresh it.
                    rejectionIgnoredReason = "browser_clearance_still_present"
                    return@synchronized false
                }

                val liveClearance = AnimeBlkomCookieSession.clearanceValue(siteCookieHeader(targetUrl))
                val savedClearance = AnimeBlkomCookieSession.clearanceValue(savedSiteCookies)
                val liveWasRejected = liveClearance == rejectedClearance
                val savedWasRejected = savedClearance == rejectedClearance
                if (!storedWasRejected && !liveWasRejected && !savedWasRejected) return@synchronized false

                if (storedWasRejected) {
                    val committed = runCatching {
                        preferences.edit()
                            .remove(KEY_CF_COOKIES)
                            .remove(KEY_CF_ORIGIN)
                            .remove(KEY_CF_USER_AGENT)
                            .commit()
                    }.getOrDefault(false)
                    if (!committed) return@synchronized false
                }
                if (savedWasRejected) {
                    savedSiteCookies = AnimeBlkomCookieSession
                        .removeMatchingCloudflareCookies(savedSiteCookies, rejectedCookieHeader).orEmpty()
                }
                true
            }
        }
        if (!invalidated) {
            diagnostics?.info(
                "challenge.session.rejection_ignored",
                "clearance_sent" to true,
                "stored_cleared" to false,
                "reason" to rejectionIgnoredReason,
                "host" to host,
            )
            cookieSessionLog(
                "rejection_ignored",
                targetUrl,
                "clearance_sent" to true,
                "stored_cleared" to false,
            )
            return false
        }

        removeRejectedCookiesFromWebView(targetUrl, rejectedCookieHeader)
        diagnostics?.info(
            "challenge.session.rejected",
            "clearance_sent" to true,
            "stored_cleared" to storedWasRejected,
            "stored_session_present" to storedSessionPresent,
            "host" to host,
        )
        cookieSessionLog(
            "rejected",
            targetUrl,
            "clearance_sent" to true,
            "stored_cleared" to storedWasRejected,
            "stored_present" to storedSessionPresent,
        )
        return storedWasRejected
    }

    private suspend fun removeRejectedCookiesFromWebView(targetUrl: String, cookieHeader: String?) {
        val rejectedCookies = AnimeBlkomCookieSession.parseCookieHeader(cookieHeader)
            .filter { AnimeBlkomCookieSession.isCloudflareCookieName(it.name) }
        if (rejectedCookies.isEmpty()) return
        val siteDomain = runCatching { URI(mainUrl).host?.lowercase() }.getOrNull() ?: return
        val rootUrl = "${mainUrl.trimEnd('/')}/"

        withContext(Dispatchers.Main) {
            withTimeoutOrNull(4_000L) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    val manager = runCatching { CookieManager.getInstance() }.getOrNull()
                    if (manager == null) {
                        if (continuation.isActive) continuation.resume(Unit)
                        return@suspendCancellableCoroutine
                    }
                    val currentPairs = (listOf(targetUrl, rootUrl).distinct())
                        .flatMap { target ->
                            runCatching { manager.getCookie(target) }.getOrNull()
                                ?.let(AnimeBlkomCookieSession::parseCookieHeader)
                                .orEmpty()
                        }
                    val safeNames = rejectedCookies.filter { rejected ->
                        val currentValues = currentPairs.filter {
                            it.name.equals(rejected.name, ignoreCase = true)
                        }.map { it.value }.distinct()
                        currentValues.isNotEmpty() && currentValues.all { it == rejected.value }
                    }.map { it.name }.distinctBy { it.lowercase() }
                    if (safeNames.isEmpty()) {
                        if (continuation.isActive) continuation.resume(Unit)
                        return@suspendCancellableCoroutine
                    }
                    val targets = listOf(targetUrl, rootUrl).distinct()
                    val deletions = buildList {
                        targets.forEach { target ->
                            safeNames.forEach { name ->
                                add(target to "$name=; Max-Age=0; Path=/; Secure; HttpOnly")
                                add(target to "$name=; Max-Age=0; Domain=.$siteDomain; Path=/; Secure; HttpOnly")
                            }
                        }
                    }
                    val remaining = AtomicInteger(deletions.size)
                    fun finish() {
                        if (remaining.decrementAndGet() == 0) {
                            runCatching { manager.flush() }
                            if (continuation.isActive) continuation.resume(Unit)
                        }
                    }
                    deletions.forEach { (target, value) ->
                        runCatching { manager.setCookie(target, value) { finish() } }
                            .onFailure { finish() }
                    }
                }
            }
        }
    }

    private fun cookieSessionLog(event: String, url: String, vararg fields: Pair<String, Any?>) {
        val host = runCatching { URI(url).host.orEmpty().lowercase() }
            .getOrDefault("")
            .takeIf { it == "blkom.com" || it.endsWith(".blkom.com") }
            ?: "unknown"
        val details = fields.joinToString(" ") { (key, value) ->
            val safeValue = when (value) {
                is Boolean, is Byte, is Short, is Int, is Long -> value.toString()
                else -> "redacted"
            }
            "$key=$safeValue"
        }
        runCatching { android.util.Log.i("AnimeBlkomCookie", "event=$event host=$host $details") }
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
            val homeReferer = "${mainUrl.trimEnd('/')}/"
            val items = AnimeBlkomParser.parseHomeEpisodes(html, mainUrl)
                .map { toHomeSearchResponse(it, homeReferer) }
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
        val results = AnimeBlkomParser.parseCatalogItems(html, catalogUrl)
            .map { toSearchResponse(it, catalogUrl) }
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
        val results = AnimeBlkomParser.parseCatalogItems(html, searchUrl)
            .map { toSearchResponse(it, searchUrl) }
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
        val posterHeaders = posterHeadersFor(details.posterUrl, pageUrl)

        if (details.kind == AnimeBlkomKind.MOVIE) {
            val watchUrl = details.episodes.firstOrNull()?.url ?: return null
            return newMovieLoadResponse(details.title, details.url, TvType.AnimeMovie, watchUrl) {
                this.posterUrl = details.posterUrl
                this.posterHeaders = posterHeaders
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
            this.posterHeaders = posterHeaders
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
        val diagnostics = AnimeBlkomDiagnosticSession()
        val startedAt = SystemClock.elapsedRealtime()
        diagnostics.info(
            "session.start",
            "operation" to "load_links",
            "scope" to "extension",
            "casting" to isCasting,
        )
        return try {
            val result = loadLinksWithDiagnostics(
                data = data,
                subtitleCallback = subtitleCallback,
                callback = callback,
                diagnostics = diagnostics,
            )
            diagnostics.info(
                "session.finish",
                "result" to result,
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
                "links_issued" to diagnostics.linksIssued,
                "links_duplicated" to diagnostics.linksDuplicated,
                "subtitles_issued" to diagnostics.subtitlesIssued,
                "subtitles_duplicated" to diagnostics.subtitlesDuplicated,
            )
            diagnostics.info(
                "handoff.boundary",
                "stage" to "load_links_returned",
                "player_result_observed" to false,
                "player_http_status_observed" to false,
                "cloudstream_download_result_observed" to false,
            )
            result
        } catch (cancelled: CancellationException) {
            diagnostics.warn(
                "session.cancelled",
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            throw cancelled
        } catch (exception: Exception) {
            diagnostics.warn(
                "session.exception",
                "exception" to exception.javaClass.simpleName,
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            throw exception
        }
    }

    private suspend fun loadLinksWithDiagnostics(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        diagnostics: AnimeBlkomDiagnosticSession,
    ): Boolean {
        val watchUrl = AnimeBlkomParser.absoluteUrl(data, mainUrl) ?: run {
            diagnostics.warn("flow.stop", "stage" to "watch_url", "reason" to "invalid_or_unsupported_url")
            return false
        }
        val watchHtml = fetchText(watchUrl, "$mainUrl/", diagnostics, "watch_page") ?: run {
            diagnostics.warn("flow.stop", "stage" to "watch_page", "reason" to "page_unavailable")
            return false
        }
        val watchSource = AnimeBlkomDiagnosticSession.describeSource(watchUrl)
        diagnostics.info(
            "page.parse.start",
            "page" to "watch_page",
            "host" to watchSource.host,
            "html_chars" to watchHtml.length,
        )
        val watchCandidates = AnimeBlkomParser.parseSourceCandidates(watchHtml, watchUrl)
        diagnostics.info("candidate.parse.complete", "page" to "watch_page", "count" to watchCandidates.size)
        watchCandidates.forEachIndexed { index, candidate ->
            val source = AnimeBlkomDiagnosticSession.describeSource(
                candidate.url,
                AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType),
            )
            diagnostics.info(
                "source.discovered",
                "page" to "watch_page",
                "index" to (index + 1),
                "host" to source.host,
                "kind" to source.kind,
                "download" to candidate.isDownload,
                "media_type" to (
                    AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType)?.name?.lowercase() ?: "resolver"
                ),
                "quality" to (AnimeBlkomParser.qualityValue(candidate.qualityHint, candidate.url) ?: -1),
            )
        }

        val episodeNumber = AnimeBlkomParser.episodeNumberFromWatchUrl(watchUrl, mainUrl)
        val titlePageUrl = AnimeBlkomParser.findDetailUrlFromWatch(watchHtml, watchUrl)
            ?: AnimeBlkomParser.fallbackAnimeUrlForWatch(watchUrl, mainUrl)
        val downloadPageUrl = titlePageUrl?.let { "${it.trimEnd('/')}/download" }
        val needsDownloadFallback = AnimeBlkomParser.shouldLoadDownloadPageFallback(watchCandidates)
        val shouldLoadDownloadPage = episodeNumber != null && downloadPageUrl != null && needsDownloadFallback
        val downloadFallbackKey = if (shouldLoadDownloadPage) {
            AnimeBlkomDownloadFallbackKey(downloadPageUrl!!, episodeNumber!!)
        } else {
            null
        }
        val cachedEmptyDownloadFallback = downloadFallbackKey?.let(
            downloadFallbackEmptyCache::hasSuccessfulEmptyResult,
        ) == true
        val shouldFetchDownloadPage = shouldLoadDownloadPage && !cachedEmptyDownloadFallback
        val downloadFallbackReason = when {
            !needsDownloadFallback -> "independent_watch_source_present"
            episodeNumber == null -> "episode_number_unavailable"
            downloadPageUrl == null -> "title_page_unavailable"
            cachedEmptyDownloadFallback -> "cached_empty_result"
            watchCandidates.any { !it.isDownload } -> "only_bkvideo_watch_sources"
            else -> "no_watch_source"
        }
        diagnostics.info(
            "download.fallback.decision",
            "needed" to needsDownloadFallback,
            "requested" to shouldFetchDownloadPage,
            "cache_hit" to cachedEmptyDownloadFallback,
            "episode_known" to (episodeNumber != null),
            "title_page_available" to (downloadPageUrl != null),
            "reason" to downloadFallbackReason,
        )
        if (cachedEmptyDownloadFallback) {
            diagnostics.info(
                "download.fallback.cache",
                "result" to "empty_hit",
                "episode" to episodeNumber,
            )
        }
        val downloadPageHtml = if (shouldFetchDownloadPage) {
            fetchText(downloadPageUrl!!, watchUrl, diagnostics, "download_fallback_page")
        } else {
            null
        }
        val downloadCandidates = if (episodeNumber != null && downloadPageHtml != null && downloadPageUrl != null) {
            AnimeBlkomParser.parseSourceCandidates(downloadPageHtml, downloadPageUrl, episodeNumber)
        } else {
            emptyList()
        }
        diagnostics.info(
            "candidate.parse.complete",
            "page" to "download_page",
            "status" to when {
                downloadPageHtml != null -> "parsed"
                cachedEmptyDownloadFallback -> "cached_empty"
                shouldLoadDownloadPage -> "fetch_failed"
                else -> "not_requested"
            },
            "count" to downloadCandidates.size,
        )
        downloadCandidates.forEachIndexed { index, candidate ->
            val source = AnimeBlkomDiagnosticSession.describeSource(
                candidate.url,
                AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType),
            )
            diagnostics.info(
                "source.discovered",
                "page" to "download_page",
                "index" to (index + 1),
                "host" to source.host,
                "kind" to source.kind,
                "download" to candidate.isDownload,
                "media_type" to (
                    AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType)?.name?.lowercase() ?: "resolver"
                ),
                "quality" to (AnimeBlkomParser.qualityValue(candidate.qualityHint, candidate.url) ?: -1),
            )
        }

        val candidateMap = LinkedHashMap<String, AnimeBlkomSourceCandidate>()
        var duplicateCandidateCount = 0
        (watchCandidates.map { "watch_page" to it } + downloadCandidates.map { "download_page" to it })
            .forEach { (page, candidate) ->
                val key = candidate.url.substringBefore('#')
                val previous = candidateMap[key]
                if (previous == null) {
                    candidateMap[key] = candidate
                } else {
                    duplicateCandidateCount++
                    val source = AnimeBlkomDiagnosticSession.describeSource(
                        candidate.url,
                        AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType),
                    )
                    diagnostics.info(
                        "source.duplicate",
                        "stage" to "candidate_merge",
                        "page" to page,
                        "host" to source.host,
                        "kind" to source.kind,
                    )
                    candidateMap[key] = previous.copy(
                        label = previous.label.takeIf(String::isNotBlank) ?: candidate.label,
                        qualityHint = previous.qualityHint ?: candidate.qualityHint,
                        isDownload = previous.isDownload || candidate.isDownload,
                        mimeType = previous.mimeType ?: candidate.mimeType,
                        episodeNumber = previous.episodeNumber ?: candidate.episodeNumber,
                        referer = if (candidate.isDownload) candidate.referer else previous.referer,
                    )
                }
            }
        val candidates = candidateMap.values.toList()
        diagnostics.info(
            "candidate.merge.complete",
            "watch_count" to watchCandidates.size,
            "download_count" to downloadCandidates.size,
            "unique_count" to candidates.size,
            "duplicates" to duplicateCandidateCount,
        )
        val downloadSources = if (episodeNumber != null && downloadPageHtml != null && downloadPageUrl != null) {
            AnimeBlkomParser.parseMediaSources(downloadPageHtml, downloadPageUrl, episodeNumber)
        } else {
            emptyList()
        }
        diagnostics.info(
            "media.parse.complete",
            "page" to "download_page",
            "count" to downloadSources.size,
            "status" to when {
                downloadPageHtml != null -> "parsed"
                cachedEmptyDownloadFallback -> "cached_empty"
                shouldLoadDownloadPage -> "fetch_failed"
                else -> "not_requested"
            },
        )
        if (downloadPageHtml != null && downloadCandidates.isEmpty() && downloadSources.isEmpty()) {
            downloadFallbackKey?.let { key ->
                downloadFallbackEmptyCache.recordSuccessfulEmptyResult(key)
                diagnostics.info(
                    "download.fallback.cache",
                    "result" to "empty_stored",
                    "episode" to episodeNumber,
                    "ttl_ms" to AnimeBlkomDownloadFallbackCache.DEFAULT_TTL_MILLIS,
                )
            }
        }

        val emittedLinks = ConcurrentHashMap.newKeySet<String>()
        val emittedSubtitles = ConcurrentHashMap.newKeySet<String>()
        val linkLock = Any()
        val subtitleLock = Any()

        fun deliverLink(link: ExtractorLink, origin: String, isDownload: Boolean) {
            if (link.url.isBlank()) {
                diagnostics.info("link.skipped", "kind" to "video", "origin" to origin, "reason" to "blank_url")
                return
            }
            val source = AnimeBlkomDiagnosticSession.describeSource(link.url)
            val mediaType = AnimeBlkomParser.mediaType(link.url)?.name?.lowercase() ?: "unknown"
            if (!emittedLinks.add(link.url)) {
                diagnostics.recordLinkDuplicate()
                diagnostics.info(
                    "link.duplicate",
                    "kind" to "video",
                    "origin" to origin,
                    "host" to source.host,
                    "source_kind" to source.kind,
                    "media_type" to mediaType,
                    "quality" to link.quality,
                    "download" to isDownload,
                )
                return
            }
            try {
                synchronized(linkLock) { callback(link) }
                diagnostics.recordLinkIssued()
                diagnostics.info(
                    "link.issued",
                    "kind" to "video",
                    "origin" to origin,
                    "host" to source.host,
                    "source_kind" to source.kind,
                    "media_type" to mediaType,
                    "quality" to link.quality,
                    "download" to isDownload,
                )
            } catch (cancelled: CancellationException) {
                diagnostics.warn("link.callback_cancelled", "kind" to "video", "origin" to origin)
                throw cancelled
            } catch (exception: Exception) {
                diagnostics.warn(
                    "link.callback_failed",
                    "kind" to "video",
                    "origin" to origin,
                    "exception" to exception.javaClass.simpleName,
                )
                throw exception
            }
        }

        fun linkCallbackFor(origin: String, isDownload: Boolean): (ExtractorLink) -> Unit = { link ->
            deliverLink(link, origin, isDownload)
        }

        fun deliverSubtitle(subtitle: SubtitleFile, origin: String, isDownload: Boolean) {
            if (subtitle.url.isBlank()) {
                diagnostics.info(
                    "link.skipped",
                    "kind" to "subtitle",
                    "origin" to origin,
                    "download" to isDownload,
                    "reason" to "blank_url",
                )
                return
            }
            val source = AnimeBlkomDiagnosticSession.describeSource(subtitle.url)
            if (!emittedSubtitles.add(subtitle.url)) {
                diagnostics.recordSubtitleDuplicate()
                diagnostics.info(
                    "link.duplicate",
                    "kind" to "subtitle",
                    "origin" to origin,
                    "host" to source.host,
                    "source_kind" to source.kind,
                    "download" to isDownload,
                )
                return
            }
            try {
                synchronized(subtitleLock) { subtitleCallback(subtitle) }
                diagnostics.recordSubtitleIssued()
                diagnostics.info(
                    "link.issued",
                    "kind" to "subtitle",
                    "origin" to origin,
                    "host" to source.host,
                    "source_kind" to source.kind,
                    "download" to isDownload,
                )
            } catch (cancelled: CancellationException) {
                diagnostics.warn("link.callback_cancelled", "kind" to "subtitle", "origin" to origin)
                throw cancelled
            } catch (exception: Exception) {
                diagnostics.warn(
                    "link.callback_failed",
                    "kind" to "subtitle",
                    "origin" to origin,
                    "exception" to exception.javaClass.simpleName,
                )
                throw exception
            }
        }

        fun subtitleCallbackFor(origin: String, isDownload: Boolean): (SubtitleFile) -> Unit = { subtitle ->
            deliverSubtitle(subtitle, origin, isDownload)
        }

        val candidateRefs = candidates.mapIndexed { index, candidate ->
            "server_${index + 1}" to candidate
        }
        val directCandidates = candidateRefs.filter { (_, candidate) ->
            AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType) != null
        }
        diagnostics.info(
            "candidate.classification",
            "direct" to directCandidates.size,
            "resolver" to (candidateRefs.size - directCandidates.size),
        )
        directCandidates.forEach { (serverId, candidate) ->
            val type = AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType) ?: return@forEach
            val source = AnimeBlkomDiagnosticSession.describeSource(candidate.url, type)
            diagnostics.info(
                "media.direct_candidate",
                "server" to serverId,
                "host" to source.host,
                "source_kind" to source.kind,
                "media_type" to type.name.lowercase(),
                "download" to candidate.isDownload,
                "quality" to (AnimeBlkomParser.qualityValue(candidate.qualityHint, candidate.url) ?: -1),
            )
            emitDirectMedia(
                candidate.url,
                candidate.label,
                candidate.qualityHint,
                type,
                candidate.referer,
                linkCallbackFor(serverId, candidate.isDownload),
                isDownload = candidate.isDownload,
                diagnostics = diagnostics,
                diagnosticOrigin = serverId,
            )
        }

        // Also handle streams embedded directly in the watch document before trying host extractors.
        val watchMediaSources = AnimeBlkomParser.parseMediaSources(watchHtml, watchUrl)
        diagnostics.info("media.parse.complete", "page" to "watch_page", "count" to watchMediaSources.size)
        watchMediaSources.forEachIndexed { index, source ->
            val origin = "watch_media_${index + 1}"
            emitDirectMedia(
                source.url,
                source.label,
                source.qualityHint,
                source.type,
                watchUrl,
                linkCallbackFor(origin, isDownload = false),
                diagnostics = diagnostics,
                diagnosticOrigin = origin,
            )
        }
        downloadSources.forEachIndexed { index, source ->
            val origin = "download_media_${index + 1}"
            emitDirectMedia(
                source.url,
                source.label,
                source.qualityHint,
                source.type,
                downloadPageUrl ?: watchUrl,
                linkCallbackFor(origin, isDownload = true),
                isDownload = true,
                diagnostics = diagnostics,
                diagnosticOrigin = origin,
            )
        }

        val resolverCandidates = candidateRefs.filter { (_, candidate) ->
            AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType) == null
        }
        if (resolverCandidates.isEmpty()) {
            val result = emittedLinks.isNotEmpty()
            diagnostics.info(
                "resolver.summary",
                "attempted" to 0,
                "status" to if (result) "direct_sources_present" else "no_sources",
            )
            return result
        }

        // Many watch pages advertise several servers, sometimes more than one URL for the same
        // host. Resolve conservatively: never fan out more than two requests at once, and do not
        // hit the same provider concurrently when it rate-limits embeds.
        val semaphore = Semaphore(MAX_CONCURRENT_RESOLVERS)
        val hostLocks = ConcurrentHashMap<String, Mutex>()
        val bkVideoEmbedQualities = ConcurrentHashMap.newKeySet<Int>()

        suspend fun resolveOneCandidate(serverId: String, candidate: AnimeBlkomSourceCandidate): Int {
            val startedAt = SystemClock.elapsedRealtime()
            val source = AnimeBlkomDiagnosticSession.describeSource(
                candidate.url,
                AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType),
            )
            val linkOffers = AtomicInteger()
            val subtitleOffers = AtomicInteger()
            val isBkVideoEmbed = AnimeBlkomParser.bkVideoMediaReferer(candidate.url) != null
            val candidateLinkCallback: (ExtractorLink) -> Unit = { link ->
                linkOffers.incrementAndGet()
                if (isBkVideoEmbed) {
                    AnimeBlkomParser.qualityValue(link.name, link.url)?.let(bkVideoEmbedQualities::add)
                }
                deliverLink(link, serverId, candidate.isDownload)
            }
            val observedSubtitleCallback = subtitleCallbackFor(serverId, candidate.isDownload)
            val candidateSubtitleCallback: (SubtitleFile) -> Unit = { subtitle ->
                subtitleOffers.incrementAndGet()
                observedSubtitleCallback(subtitle)
            }
            diagnostics.info(
                "server.attempt.queued",
                "server" to serverId,
                "host" to source.host,
                "source_kind" to source.kind,
                "download" to candidate.isDownload,
            )
            try {
                val host = runCatching { URI(candidate.url).host.orEmpty().lowercase() }
                    .getOrDefault(candidate.url)
                val hostLock = synchronized(hostLocks) { hostLocks.getOrPut(host) { Mutex() } }
                hostLock.withLock {
                    semaphore.withPermit {
                        diagnostics.info(
                            "server.attempt.start",
                            "server" to serverId,
                            "host" to source.host,
                            "queue_wait_ms" to (SystemClock.elapsedRealtime() - startedAt),
                            "parallel_limit" to MAX_CONCURRENT_RESOLVERS,
                        )
                        resolveCandidate(
                            candidate,
                            candidate.referer,
                            candidateSubtitleCallback,
                            candidateLinkCallback,
                            diagnostics,
                            serverId,
                        )
                        diagnostics.info(
                            "server.attempt.finish",
                            "server" to serverId,
                            "status" to if (linkOffers.get() + subtitleOffers.get() > 0) {
                                "callback_observed"
                            } else {
                                "returned_without_callback"
                            },
                            "link_offers" to linkOffers.get(),
                            "subtitle_offers" to subtitleOffers.get(),
                            "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                diagnostics.warn(
                    "server.attempt.cancelled",
                    "server" to serverId,
                    "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
                )
                throw cancelled
            } catch (exception: Exception) {
                diagnostics.warn(
                    "server.attempt.failed",
                    "server" to serverId,
                    "exception" to exception.javaClass.simpleName,
                    "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
                )
            }
            return linkOffers.get()
        }

        val (bkVideoEmbedCandidates, otherResolverCandidates) = resolverCandidates.partition { (_, candidate) ->
            AnimeBlkomParser.bkVideoMediaReferer(candidate.url) != null
        }
        // Parse the primary embed first so we can compare its direct qualities with the
        // quality-specific fallback pages before deciding whether those extra requests are useful.
        bkVideoEmbedCandidates.forEach { (serverId, candidate) ->
            resolveOneCandidate(serverId, candidate)
        }
        val bkVideoProviderPageCandidates = otherResolverCandidates.filter { (_, candidate) ->
            AnimeBlkomParser.isBkVideoProviderPageCandidate(candidate.url)
        }
        val bkVideoEmbedCoversFallbackQualities = bkVideoProviderPageCandidates.isNotEmpty() &&
            bkVideoProviderPageCandidates.all { (_, candidate) ->
                AnimeBlkomParser.qualityValue(candidate.qualityHint, candidate.url)
                    ?.let(bkVideoEmbedQualities::contains) == true
            }
        val remainingResolverCandidates = if (bkVideoEmbedCoversFallbackQualities) {
            otherResolverCandidates.filterNot { (serverId, candidate) ->
                val skip = AnimeBlkomParser.isBkVideoProviderPageCandidate(candidate.url)
                if (skip) {
                    diagnostics.info(
                        "server.attempt.skipped",
                        "server" to serverId,
                        "host" to "bkvideo.site",
                        "source_kind" to "provider_page",
                        "reason" to "bkvideo_embed_media_found",
                    )
                }
                skip
            }
        } else {
            otherResolverCandidates
        }
        supervisorScope {
            remainingResolverCandidates.map { (serverId, candidate) ->
                async { resolveOneCandidate(serverId, candidate) }
            }.awaitAll()
        }
        return emittedLinks.isNotEmpty()
    }

    private suspend fun resolveCandidate(
        candidate: AnimeBlkomSourceCandidate,
        refererUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        diagnostics: AnimeBlkomDiagnosticSession,
        serverId: String,
    ) {
        val directType = AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType)
        val source = AnimeBlkomDiagnosticSession.describeSource(candidate.url, directType)
        if (directType != null) {
            diagnostics.info("server.route", "server" to serverId, "route" to "direct_media")
            emitDirectMedia(
                candidate.url,
                candidate.label,
                candidate.qualityHint,
                directType,
                refererUrl,
                callback,
                isDownload = candidate.isDownload,
                diagnostics = diagnostics,
                diagnosticOrigin = serverId,
            )
            return
        }

        val bkVideoMediaReferer = AnimeBlkomParser.bkVideoMediaReferer(candidate.url)
        if (bkVideoMediaReferer != null) {
            diagnostics.info("server.route", "server" to serverId, "route" to "bkvideo_embed")
            // Fetch BKVideo's embed once with AnimeBlkom as Referer, then use the site's origin
            // for its signed media URLs. Do not also invoke the generic extractor: that repeats
            // the embed request and can amplify provider-side rate limits on playback retries.
            val playerHtml = fetchText(
                candidate.url,
                "${mainUrl.trimEnd('/')}/",
                diagnostics,
                "bkvideo_embed_page",
            )
            if (playerHtml.isNullOrBlank()) {
                diagnostics.info(
                    "server.route.finish",
                    "server" to serverId,
                    "route" to "bkvideo_embed",
                    "status" to "page_unavailable",
                )
                return
            }
            val sources = AnimeBlkomParser.parseMediaSources(playerHtml, candidate.url)
            diagnostics.info(
                "media.parse.complete",
                "page" to "bkvideo_embed",
                "server" to serverId,
                "count" to sources.size,
            )
            sources.forEachIndexed { index, source ->
                val origin = "${serverId}_media_${index + 1}"
                emitDirectMedia(
                    source.url,
                    source.label.ifBlank { candidate.label },
                    source.qualityHint ?: candidate.qualityHint,
                    source.type,
                    bkVideoMediaReferer,
                    callback,
                    isDownload = candidate.isDownload,
                    diagnostics = diagnostics,
                    diagnosticOrigin = origin,
                )
            }
            diagnostics.info(
                "server.route.finish",
                "server" to serverId,
                "route" to "bkvideo_embed",
                "status" to if (sources.isEmpty()) "no_media_sources" else "media_sources_found",
                "source_count" to sources.size,
            )
            return
        }

        if (isBlkomPlayer(candidate.url)) {
            diagnostics.info("server.route", "server" to serverId, "route" to "site_player_embed")
            val playerHtml = fetchText(candidate.url, refererUrl, diagnostics, "site_player_embed")
            if (!playerHtml.isNullOrBlank()) {
                val sources = AnimeBlkomParser.parseMediaSources(playerHtml, candidate.url)
                diagnostics.info(
                    "media.parse.complete",
                    "page" to "site_player_embed",
                    "server" to serverId,
                    "count" to sources.size,
                )
                sources.forEachIndexed { index, source ->
                    val origin = "${serverId}_media_${index + 1}"
                    emitDirectMedia(
                        source.url,
                        source.label.ifBlank { candidate.label },
                        source.qualityHint ?: candidate.qualityHint,
                        source.type,
                        candidate.url,
                        callback,
                        isDownload = candidate.isDownload,
                        diagnostics = diagnostics,
                        diagnosticOrigin = origin,
                    )
                }
                if (sources.isNotEmpty()) {
                    diagnostics.info(
                        "server.route.finish",
                        "server" to serverId,
                        "route" to "site_player_embed",
                        "status" to "media_sources_found",
                        "source_count" to sources.size,
                    )
                    return
                }
            }
            diagnostics.info(
                "server.route.fallback",
                "server" to serverId,
                "from" to "site_player_embed",
                "to" to "generic_extractor",
                "reason" to if (playerHtml.isNullOrBlank()) "page_unavailable" else "no_media_sources",
            )
        }

        diagnostics.info(
            "extractor.start",
            "server" to serverId,
            "host" to source.host,
            "source_kind" to source.kind,
        )
        val extractorStartedAt = SystemClock.elapsedRealtime()
        try {
            requestGate.withHost(
                host = source.host,
                onWait = { waitMillis, reason ->
                    diagnostics.info(
                        "extractor.request.gate_wait",
                        "server" to serverId,
                        "host" to source.host,
                        "wait_ms" to waitMillis,
                        "reason" to reason,
                    )
                },
            ) {
                loadExtractor(candidate.url, refererUrl, subtitleCallback, callback)
            }
            diagnostics.info(
                "extractor.finish",
                "server" to serverId,
                "status" to "returned",
                "duration_ms" to (SystemClock.elapsedRealtime() - extractorStartedAt),
            )
        } catch (cancelled: CancellationException) {
            diagnostics.warn("extractor.cancelled", "server" to serverId)
            throw cancelled
        } catch (exception: Exception) {
            diagnostics.warn(
                "extractor.exception",
                "server" to serverId,
                "exception" to exception.javaClass.simpleName,
                "duration_ms" to (SystemClock.elapsedRealtime() - extractorStartedAt),
            )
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
        diagnostics: AnimeBlkomDiagnosticSession? = null,
        diagnosticOrigin: String? = null,
    ) {
        val source = AnimeBlkomDiagnosticSession.describeSource(url, type)
        diagnostics?.info(
            "media.emit.start",
            "origin" to (diagnosticOrigin ?: "unknown_origin"),
            "host" to source.host,
            "source_kind" to source.kind,
            "media_type" to type.name.lowercase(),
            "quality" to (AnimeBlkomParser.qualityValue(qualityHint, url) ?: -1),
            "download" to isDownload,
        )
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
                this.headers = AnimeBlkomMediaHeaders.forDirectMedia(
                    url = url,
                    userAgent = userAgent,
                    referer = referer,
                )
                this.quality = quality
            },
        )
    }

    private suspend fun fetchText(
        url: String,
        referer: String?,
        diagnostics: AnimeBlkomDiagnosticSession? = null,
        requestRole: String = "page",
    ): String? {
        val startedAt = SystemClock.elapsedRealtime()
        val source = diagnostics?.let { AnimeBlkomDiagnosticSession.describeSource(url) }
        var attempt = 0
        var lastHttpCode = -1
        var outcome = "unresolved"
        diagnostics?.info(
            "page.fetch.start",
            "role" to requestRole,
            "host" to (source?.host ?: "unknown"),
            "source_kind" to (source?.kind ?: "unclassified"),
        )

        suspend fun requestHtml(): SiteHtmlResponse? {
            attempt++
            return fetchHtmlResponse(url, referer, diagnostics, requestRole, attempt).also { response ->
                if (response != null) lastHttpCode = response.code
            }
        }

        try {
            val response = requestHtml()
            if (response == null) {
                outcome = "no_http_response"
                return null
            }
            response.usableHtml()?.let {
                outcome = "html_loaded"
                return it
            }
            val isChallenge = response.isCloudflareChallenge()
            if (!isChallenge || !AnimeBlkomParser.isSiteUrl(url)) {
                outcome = when {
                    isChallenge -> "challenge_not_handled_for_host"
                    response.code !in 200..299 -> "http_status_rejected"
                    else -> "html_unusable"
                }
                return null
            }

            val recoveredHtml = cloudflareMutex.withLock {
                // Revalidate after waiting on the shared gate. Another parallel request may already
                // have refreshed the browser jar or proven that this clearance still works.
                val confirmation = requestHtml()
                confirmation?.usableHtml()?.let {
                    outcome = "html_loaded_after_challenge_revalidation"
                    return@withLock it
                }
                if (confirmation != null && !confirmation.isCloudflareChallenge()) {
                    outcome = "challenge_not_reproduced"
                    return@withLock null
                }

                val confirmedRejection = AnimeBlkomCookieSession.isConfirmedClearanceRejection(
                    firstRequestCookies = response.requestCookieHeader,
                    confirmedRequestCookies = confirmation?.requestCookieHeader,
                    firstWasDefinitiveChallenge = response.isDefinitiveCloudflareChallenge(),
                    confirmationWasDefinitiveChallenge = confirmation?.isDefinitiveCloudflareChallenge() == true,
                )
                if (confirmedRejection) {
                    // Require two explicit, same-cookie challenge responses; a lone 503/header
                    // or a stale response racing with successful requests cannot erase the snapshot.
                    clearRejectedCloudflareSession(
                        url,
                        confirmation?.requestCookieHeader.orEmpty(),
                        diagnostics,
                        source?.host ?: "unknown",
                    )
                } else if (AnimeBlkomCookieSession.clearanceValue(response.requestCookieHeader) != null) {
                    diagnostics?.info(
                        "challenge.session.rejection_unconfirmed",
                        "clearance_sent" to true,
                        "stored_cleared" to false,
                        "host" to (source?.host ?: "unknown"),
                    )
                    cookieSessionLog(
                        "rejection_unconfirmed",
                        url,
                        "clearance_sent" to true,
                        "stored_cleared" to false,
                    )
                }

                val browserResult = showCloudflareWebView(url, diagnostics, requestRole)
                if (browserResult == null) {
                    outcome = "challenge_unresolved"
                    return@withLock null
                }
                synchronized(cloudflareSessionLock) {
                    savedSiteCookies = mergeCookieHeaders(savedSiteCookies, browserResult.cookies).orEmpty()
                }
                val hasClearance = AnimeBlkomCookieSession.clearanceValue(browserResult.cookies) != null
                val sessionSaved = browserResult.sessionSaved ||
                    (hasClearance && saveCloudflareSession(browserResult.cookies))
                diagnostics?.info(
                    "challenge.session.persist",
                    "clearance_present" to hasClearance,
                    "saved" to sessionSaved,
                    "host" to (source?.host ?: "unknown"),
                )
                cookieSessionLog(
                    "persist",
                    url,
                    "clearance_present" to hasClearance,
                    "saved" to sessionSaved,
                )
                if (hasClearance && !sessionSaved) {
                    diagnostics?.warn(
                        "challenge.session.persist_failed",
                        "host" to (source?.host ?: "unknown"),
                    )
                }

                // Prefer the normal HTTP client when the clearance cookie is reusable. If Cloudflare
                // binds clearance to WebView TLS, the verified page HTML is still usable immediately.
                requestHtml()?.usableHtml()?.let {
                    outcome = "html_loaded_after_webview_http"
                    return@withLock it
                }
                browserResult.html.takeIf {
                    it.isNotBlank() && !AnimeBlkomParser.isCloudflareChallenge(200, it)
                }?.also {
                    outcome = "html_loaded_from_webview"
                } ?: run {
                    outcome = "challenge_unresolved"
                    null
                }
            }
            if (recoveredHtml == null && outcome == "unresolved") outcome = "challenge_unresolved"
            return recoveredHtml
        } catch (cancelled: CancellationException) {
            outcome = "cancelled"
            throw cancelled
        } catch (exception: Exception) {
            outcome = "exception"
            diagnostics?.warn(
                "page.fetch.exception",
                "role" to requestRole,
                "exception" to exception.javaClass.simpleName,
            )
            throw exception
        } finally {
            diagnostics?.info(
                "page.fetch.finish",
                "role" to requestRole,
                "host" to (source?.host ?: "unknown"),
                "status" to outcome,
                "http_code" to lastHttpCode,
                "attempts" to attempt,
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
        }
    }

    private suspend fun fetchHtmlResponse(
        url: String,
        referer: String?,
        diagnostics: AnimeBlkomDiagnosticSession? = null,
        requestRole: String = "page",
        attempt: Int = 1,
    ): SiteHtmlResponse? {
        val startedAt = SystemClock.elapsedRealtime()
        val source = diagnostics?.let { AnimeBlkomDiagnosticSession.describeSource(url) }
        diagnostics?.info(
            "http.request.start",
            "role" to requestRole,
            "attempt" to attempt,
            "host" to (source?.host ?: "unknown"),
            "source_kind" to (source?.kind ?: "unclassified"),
        )
        var trackedClearance: String? = null
        var requestTracked = false
        var usableResponse = false
        return try {
            val restored = restorePersistedCloudflareSession(url)
            val headers = requestHeaders(url, referer)
            trackedClearance = AnimeBlkomCookieSession.clearanceValue(headers["Cookie"])
            if (trackedClearance != null) {
                cloudflareRequestTracker.requestStarted(trackedClearance)
                requestTracked = true
            }
            val storedSession = storedCloudflareSession()
            val storedSessionMatches = storedSession?.matches(url, mainUrl, userAgent) == true
            val clearanceSent = trackedClearance != null
            if (AnimeBlkomParser.isSiteUrl(url)) {
                diagnostics?.info(
                    "cookie.session.request",
                    "stored" to (storedSession != null),
                    "scope_match" to storedSessionMatches,
                    "ua_match" to (storedSession?.userAgent == userAgent),
                    "restored" to restored,
                    "clearance_sent" to clearanceSent,
                    "host" to (source?.host ?: "unknown"),
                )
                cookieSessionLog(
                    "request",
                    url,
                    "stored" to (storedSession != null),
                    "scope_match" to storedSessionMatches,
                    "ua_match" to (storedSession?.userAgent == userAgent),
                    "restored" to restored,
                    "clearance_sent" to clearanceSent,
                )
            }
            val requestHost = source?.host ?: AnimeBlkomDiagnosticSession.describeSource(url).host
            val response = requestGate.withHost(
                host = requestHost,
                onWait = { waitMillis, reason ->
                    diagnostics?.info(
                        "http.request.gate_wait",
                        "role" to requestRole,
                        "attempt" to attempt,
                        "host" to requestHost,
                        "wait_ms" to waitMillis,
                        "reason" to reason,
                    )
                },
            ) {
                app.get(url, headers = headers).also { httpResponse ->
                    requestGate.recordResponse(
                        host = requestHost,
                        statusCode = httpResponse.code,
                        retryAfter = httpResponse.headers["retry-after"],
                    )?.let { cooldown ->
                        diagnostics?.warn(
                            "http.host.cooldown",
                            "role" to requestRole,
                            "host" to requestHost,
                            "http_code" to httpResponse.code,
                            "reason" to cooldown.reason,
                            "cooldown_ms" to cooldown.cooldownMillis,
                            "retry_after_ms" to (cooldown.retryAfterMillis ?: -1L),
                        )
                    }
                }
            }
            val htmlResponse = SiteHtmlResponse(
                code = response.code,
                body = response.text,
                cfMitigated = response.headers["cf-mitigated"],
                server = response.headers["server"],
                cfRay = response.headers["cf-ray"],
                requestCookieHeader = headers["Cookie"],
            )
            usableResponse = htmlResponse.usableHtml() != null
            val setCookieHeaders = response.headers.values("set-cookie")
            if (AnimeBlkomParser.isSiteUrl(url) && htmlResponse.usableHtml() != null && setCookieHeaders.isNotEmpty()) {
                val sessionUpdated = rememberSuccessfulResponseCookies(url, setCookieHeaders)
                diagnostics?.info(
                    "cookie.session.response_refresh",
                    "set_cookie_count" to setCookieHeaders.size,
                    "session_updated" to sessionUpdated,
                    "host" to (source?.host ?: "unknown"),
                )
                cookieSessionLog(
                    "response_refresh",
                    url,
                    "set_cookie_count" to setCookieHeaders.size,
                    "session_updated" to sessionUpdated,
                )
            }
            if (AnimeBlkomParser.isSiteUrl(url)) {
                cookieSessionLog(
                    "response",
                    url,
                    "http_code" to htmlResponse.code,
                    "challenge" to htmlResponse.isCloudflareChallenge(),
                    "clearance_sent" to clearanceSent,
                )
            }
            diagnostics?.info(
                "http.request.finish",
                "role" to requestRole,
                "attempt" to attempt,
                "host" to (source?.host ?: "unknown"),
                "http_code" to htmlResponse.code,
                "classification" to when {
                    htmlResponse.usableHtml() != null -> "usable_html"
                    htmlResponse.isCloudflareChallenge() -> "challenge_page"
                    else -> "rejected_html"
                },
                "clearance_sent" to clearanceSent,
                "body_chars" to htmlResponse.body.length,
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            htmlResponse
        } catch (cancelled: CancellationException) {
            diagnostics?.warn(
                "http.request.cancelled",
                "role" to requestRole,
                "attempt" to attempt,
                "host" to (source?.host ?: "unknown"),
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            throw cancelled
        } catch (exception: Exception) {
            diagnostics?.warn(
                "http.request.exception",
                "role" to requestRole,
                "attempt" to attempt,
                "host" to (source?.host ?: "unknown"),
                "exception" to exception.javaClass.simpleName,
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            null
        } finally {
            if (requestTracked) {
                cloudflareRequestTracker.requestFinished(trackedClearance, usableResponse)
            }
        }
    }

    private fun rememberSuccessfulResponseCookies(url: String, setCookieHeaders: List<String>): Boolean {
        if (!AnimeBlkomParser.isSiteUrl(url)) return false
        val responseCookies = AnimeBlkomCookieSession.cookieHeaderFromSetCookieHeaders(setCookieHeaders)
            ?: return false
        synchronized(cloudflareSessionLock) {
            savedSiteCookies = mergeCookieHeaders(savedSiteCookies, responseCookies).orEmpty()
        }
        if (AnimeBlkomCookieSession.cloudflareCookieNames(responseCookies).isEmpty()) return false

        val updatedCookies = mergeCookieHeaders(siteCookieHeader(url), responseCookies) ?: return false
        return saveCloudflareSession(updatedCookies)
    }

    private fun requestHeaders(url: String, referer: String?): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        put("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
        referer?.takeIf(String::isNotBlank)?.let { put("Referer", it) }
        if (AnimeBlkomParser.isSiteUrl(url)) {
            siteCookieHeader(url)?.takeIf(String::isNotBlank)?.let { put("Cookie", it) }
        }
    }

    private fun siteCookieHeader(url: String): String? {
        if (!AnimeBlkomParser.isSiteUrl(url)) return null
        return synchronized(cloudflareSessionLock) {
            val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull()
            val pageCookies = runCatching { cookieManager?.getCookie(url) }.getOrNull()
            val rootCookies = runCatching { cookieManager?.getCookie("${mainUrl.trimEnd('/')}/") }.getOrNull()
            val persistedSession = storedCloudflareSession()
                ?.takeIf { it.matches(url, mainUrl, userAgent) }
                ?.cookieHeader
            // Persisted cookies fill gaps after restart; newer in-memory/browser values override them.
            mergeCookieHeaders(persistedSession, savedSiteCookies, pageCookies, rootCookies)
        }
    }

    private fun mergeCookieHeaders(vararg headers: String?): String? {
        val cookies = linkedMapOf<String, String>()
        headers.forEach { header ->
            header.orEmpty().split(';').forEach partLoop@{ part ->
                val equals = part.indexOf('=')
                if (equals <= 0) return@partLoop
                val name = part.substring(0, equals).trim()
                val value = part.substring(equals + 1).trim()
                if (name.isNotBlank() && value.isNotBlank()) cookies[name] = value
            }
        }
        return cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
            .takeIf(String::isNotBlank)
    }

    private suspend fun showCloudflareWebView(
        url: String,
        diagnostics: AnimeBlkomDiagnosticSession?,
        requestRole: String,
    ): WebViewChallengeResult? {
        val startedAt = SystemClock.elapsedRealtime()
        val source = diagnostics?.let { AnimeBlkomDiagnosticSession.describeSource(url) }
        diagnostics?.info(
            "challenge.webview.start",
            "role" to requestRole,
            "host" to (source?.host ?: "unknown"),
        )
        return try {
            val result = showCloudflareWebViewInternal(url)
            diagnostics?.info(
                "challenge.webview.finish",
                "role" to requestRole,
                "status" to if (result == null) "unresolved" else "page_captured",
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            result
        } catch (cancelled: CancellationException) {
            diagnostics?.warn(
                "challenge.webview.cancelled",
                "role" to requestRole,
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            throw cancelled
        } catch (exception: Exception) {
            diagnostics?.warn(
                "challenge.webview.exception",
                "role" to requestRole,
                "exception" to exception.javaClass.simpleName,
                "duration_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            throw exception
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun showCloudflareWebViewInternal(url: String): WebViewChallengeResult? =
        suspendCancellableCoroutine { continuation ->
            val activity = (context as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
                ?: CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
            if (activity == null || !AnimeBlkomParser.isSiteUrl(url)) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }

            val handler = Handler(Looper.getMainLooper())
            var cancelCurrent: (() -> Unit)? = null
            continuation.invokeOnCancellation {
                handler.post { cancelCurrent?.invoke() }
            }

            activity.runOnUiThread {
                if (!continuation.isActive) return@runOnUiThread
                if (activity.isFinishing || activity.isDestroyed) {
                    continuation.resume(null)
                    return@runOnUiThread
                }

                val dialog = Dialog(activity)
                val webView = try {
                    WebView(activity)
                } catch (_: Exception) {
                    if (continuation.isActive) continuation.resume(null)
                    return@runOnUiThread
                }
                var finished = false
                var verificationInProgress = false

                fun complete(result: WebViewChallengeResult?) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    runCatching { webView.stopLoading() }
                    runCatching { webView.webViewClient = WebViewClient() }
                    runCatching { webView.webChromeClient = WebChromeClient() }
                    runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                    runCatching { dialog.dismiss() }
                    runCatching { webView.destroy() }
                    if (continuation.isActive) continuation.resume(result)
                }
                cancelCurrent = { complete(null) }

                fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

                val instruction = TextView(activity).apply {
                    text = "أكمل اختبار Cloudflare داخل الصفحة؛ سيُحفظ التحقق تلقائيًا عند ظهور صفحة الموقع."
                    textSize = 14f
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val cookieManager = CookieManager.getInstance()

                fun verifyAndCapturePage(automatic: Boolean = false) {
                    if (finished || verificationInProgress) return
                    verificationInProgress = true
                    val inspectScript = """
                        (function() {
                            try {
                                var d = document;
                                var html = (d.documentElement && d.documentElement.outerHTML || '').toLowerCase();
                                var title = (d.title || '').toLowerCase();
                                var visibleText = (d.body && d.body.innerText || '').toLowerCase();
                                var siteLinks = d.querySelectorAll(
                                    'a[href*="/watch/"], a[href*="/anime/"], a[href*="/movie/"], ' +
                                    'a[href*="/ova/"], a[href*="/ona/"], a[href*="/special/"]'
                                ).length > 0;
                                var sitePage = title.indexOf('animeblkom') >= 0 ||
                                    title.indexOf('أنمي بالكوم') >= 0 || siteLinks;
                                var challengeTitle = title.indexOf('performing security verification') >= 0 ||
                                    title.indexOf('checking your browser') >= 0 ||
                                    title.indexOf('just a moment') >= 0 ||
                                    title.indexOf('attention required') >= 0 ||
                                    title.indexOf('verify you are human') >= 0;
                                var challengeText = visibleText.indexOf('performing security verification') >= 0 ||
                                    visibleText.indexOf('checking your browser') >= 0 ||
                                    visibleText.indexOf('checking if the site connection is secure') >= 0 ||
                                    visibleText.indexOf('just a moment') >= 0 ||
                                    visibleText.indexOf('verify you are human') >= 0 ||
                                    visibleText.indexOf('attention required') >= 0 ||
                                    visibleText.indexOf('error 1020') >= 0 ||
                                    visibleText.indexOf('you have been blocked') >= 0;
                                var challengeNode = !!d.querySelector(
                                    '#challenge-form, #challenge-stage, #cf-challenge-running, ' +
                                    '.cf-browser-verification, .cf-turnstile'
                                );
                                var challengeMarkup = html.indexOf('cf-browser-verification') >= 0 ||
                                    html.indexOf('cf-chl-') >= 0 ||
                                    html.indexOf('__cf_chl') >= 0 ||
                                    html.indexOf('challenge-platform') >= 0 ||
                                    html.indexOf('/cdn-cgi/challenge-platform/') >= 0 ||
                                    (html.indexOf('cf-turnstile') >= 0 && html.indexOf('challenges.cloudflare.com') >= 0);
                                var challenge = challengeTitle || (!sitePage &&
                                    (challengeText || challengeNode || challengeMarkup));
                                return (d.readyState === 'complete' ? 'ready' : 'loading') + '|' +
                                    (challenge ? 'challenge' : 'clear');
                            } catch (e) { return 'loading|challenge'; }
                        })();
                    """.trimIndent()

                    webView.evaluateJavascript(inspectScript) inspectPage@{ rawState ->
                        if (finished) return@inspectPage
                        val state = runCatching {
                            JSONTokener(rawState ?: "null").nextValue() as? String
                        }.getOrNull().orEmpty().split('|')
                        val ready = state.getOrNull(0) == "ready"
                        val stillChallenged = state.getOrNull(1) != "clear"
                        if (!ready || stillChallenged) {
                            verificationInProgress = false
                            instruction.text = if (stillChallenged) {
                                "يجري Cloudflare التحقق الآن. انتظر؛ سيُعاد الفحص تلقائيًا. إذا ظهر اختبار تفاعلي، أكمله داخل الصفحة."
                            } else {
                                "جارٍ تحميل صفحة الموقع. سيُعاد فحصها تلقائيًا."
                            }
                            if (!automatic) Toast.makeText(activity, instruction.text, Toast.LENGTH_SHORT).show()
                            // Cloudflare can keep its challenge running after onPageFinished; poll the
                            // live document until it clears instead of requiring the user to tap again.
                            handler.postDelayed({
                                if (!finished && !verificationInProgress) {
                                    verifyAndCapturePage(automatic = true)
                                }
                            }, WEBVIEW_CHALLENGE_POLL_INTERVAL_MS)
                            return@inspectPage
                        }

                        val currentUrl = webView.url.orEmpty()
                        if (!AnimeBlkomParser.isSiteUrl(currentUrl)) {
                            verificationInProgress = false
                            instruction.text = "ارجع إلى صفحة blkom.com ثم اضغط تحقق وحفظ الجلسة."
                            if (!automatic) Toast.makeText(activity, instruction.text, Toast.LENGTH_SHORT).show()
                            return@inspectPage
                        }

                        webView.evaluateJavascript(
                            "document.documentElement ? document.documentElement.outerHTML : ''",
                        ) capturePage@{ rawHtml ->
                            if (finished) return@capturePage
                            val html = runCatching {
                                JSONTokener(rawHtml ?: "null").nextValue() as? String
                            }.getOrNull().orEmpty()
                            if (html.isBlank() || AnimeBlkomParser.isCloudflareChallenge(200, html)) {
                                verificationInProgress = false
                                instruction.text = "ما زالت صفحة التحقق ظاهرة. سيُعاد فحصها تلقائيًا؛ أكمل أي اختبار تفاعلي إن ظهر."
                                if (!automatic) Toast.makeText(activity, instruction.text, Toast.LENGTH_SHORT).show()
                                handler.postDelayed({
                                    if (!finished && !verificationInProgress) {
                                        verifyAndCapturePage(automatic = true)
                                    }
                                }, WEBVIEW_CHALLENGE_POLL_INTERVAL_MS)
                                return@capturePage
                            }
                            val capturedUrl = webView.url.orEmpty()
                            if (!AnimeBlkomParser.isSiteUrl(capturedUrl)) {
                                verificationInProgress = false
                                instruction.text = "ارجع إلى صفحة blkom.com ثم اضغط تحقق وحفظ الجلسة."
                                if (!automatic) Toast.makeText(activity, instruction.text, Toast.LENGTH_SHORT).show()
                                return@capturePage
                            }

                            runCatching { cookieManager.flush() }
                            val cookies = mergeCookieHeaders(
                                runCatching { cookieManager.getCookie(capturedUrl) }.getOrNull(),
                                runCatching { cookieManager.getCookie("${mainUrl.trimEnd('/')}/") }.getOrNull(),
                            )
                            synchronized(cloudflareSessionLock) {
                                savedSiteCookies = mergeCookieHeaders(savedSiteCookies, cookies).orEmpty()
                            }
                            val hasClearance = AnimeBlkomCookieSession.clearanceValue(cookies) != null
                            val sessionSaved = hasClearance && saveCloudflareSession(cookies)
                            complete(WebViewChallengeResult(html, cookies, sessionSaved))
                        }
                    }
                }

                val verifyButton = Button(activity).apply {
                    text = "تحقق وحفظ الجلسة الآن"
                    setOnClickListener { verifyAndCapturePage() }
                }
                val cancelButton = Button(activity).apply {
                    text = "إلغاء"
                    setOnClickListener { complete(null) }
                }
                val controls = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    addView(cancelButton)
                    addView(verifyButton)
                }
                val content = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    addView(
                        instruction,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                    addView(
                        webView,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            0,
                            1f,
                        ),
                    )
                    addView(
                        controls,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                }

                dialog.setTitle("التحقق من Cloudflare")
                dialog.setCancelable(true)
                dialog.setCanceledOnTouchOutside(false)
                dialog.setContentView(content)
                dialog.setOnDismissListener {
                    if (!finished) complete(null)
                }

                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    javaScriptCanOpenWindowsAutomatically = true
                    setSupportMultipleWindows(false)
                    userAgentString = userAgent
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }
                webView.isFocusable = true
                webView.isFocusableInTouchMode = true
                webView.webChromeClient = WebChromeClient()
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                        if (finished || view !== webView) return
                        verificationInProgress = false
                        super.onPageStarted(view, pageUrl, favicon)
                        instruction.text = "جارٍ تحميل صفحة الموقع والتحقق…"
                    }

                    override fun onPageFinished(view: WebView?, pageUrl: String?) {
                        if (finished || view !== webView) return
                        super.onPageFinished(view, pageUrl)
                        instruction.text = "أكمل الاختبار؛ سيُحفظ التحقق تلقائيًا بعد اكتماله."
                        webView.postDelayed({
                            if (!finished && !verificationInProgress) verifyAndCapturePage(automatic = true)
                        }, WEBVIEW_AUTO_CAPTURE_DELAY_MS)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): Boolean {
                        if (finished || view !== webView) return true
                        if (!request.isForMainFrame || request.url.scheme.equals("about", ignoreCase = true)) {
                            return false
                        }
                        val host = request.url.host.orEmpty().lowercase()
                        val isAllowedHost = AnimeBlkomParser.isSiteUrl(request.url.toString()) ||
                            host == "cloudflare.com" || host.endsWith(".cloudflare.com")
                        if (!isAllowedHost) {
                            Toast.makeText(activity, "صفحات التحقق الخارجية غير مسموحة هنا.", Toast.LENGTH_SHORT).show()
                        }
                        return !isAllowedHost
                    }
                }

                val navigationStarted = AtomicBoolean(false)
                fun showDialogAndLoadPage() {
                    if (finished || !navigationStarted.compareAndSet(false, true)) return
                    if (activity.isFinishing || activity.isDestroyed) {
                        complete(null)
                        return
                    }
                    try {
                        cookieManager.flush()
                        dialog.show()
                        dialog.window?.setLayout(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                        webView.loadUrl(url)
                    } catch (_: Exception) {
                        complete(null)
                    }
                }

                handler.postDelayed({ complete(null) }, CLOUDFLARE_TIMEOUT_MS)
                runCatching {
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(webView, true)
                }
                val cookiesToSeed = AnimeBlkomCookieSession.parseCookieHeader(siteCookieHeader(url))
                if (cookiesToSeed.isEmpty()) {
                    showDialogAndLoadPage()
                } else {
                    val siteDomain = runCatching { URI(mainUrl).host.orEmpty().lowercase() }
                        .getOrDefault("blkom.com")
                    val cloudflareNames = cookiesToSeed
                        .filter { AnimeBlkomCookieSession.isCloudflareCookieName(it.name) }
                        .map { it.name.lowercase() }
                        .toSet()
                    val remaining = AtomicInteger(cookiesToSeed.size)
                    cookiesToSeed.forEach { cookie ->
                        val callbackHandled = AtomicBoolean(false)
                        fun cookieWriteFinished() {
                            if (!callbackHandled.compareAndSet(false, true)) return
                            if (remaining.decrementAndGet() == 0) {
                                handler.post {
                                    if (!finished) showDialogAndLoadPage()
                                }
                            }
                        }
                        val domainAttribute = if (cookie.name.lowercase() in cloudflareNames) {
                            "; Domain=.$siteDomain"
                        } else {
                            ""
                        }
                        val setCookie = "${cookie.name}=${cookie.value}$domainAttribute; Path=/; Secure"
                        runCatching {
                            cookieManager.setCookie(url, setCookie) { cookieWriteFinished() }
                        }.onFailure { cookieWriteFinished() }
                    }
                }
            }
        }

    private fun isBlkomPlayer(url: String): Boolean {
        val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrDefault("")
        return AnimeBlkomParser.isSiteUrl(url) &&
            listOf("/embed", "/player", "/video").any { path == it || path.startsWith("$it/") }
    }

    private fun posterHeadersFor(posterUrl: String?, pageUrl: String?): Map<String, String> {
        // Mirror the successful first-party upload request recorded in the HAR: same-site
        // Referer and available cookies let image requests reuse the user's Cloudflare clearance.
        val imageUrl = AnimeBlkomParser.absoluteUrl(posterUrl, mainUrl) ?: return emptyMap()
        if (!AnimeBlkomParser.isSiteUrl(imageUrl)) return emptyMap()

        val referer = AnimeBlkomParser.absoluteUrl(pageUrl, mainUrl)
            ?.takeIf(AnimeBlkomParser::isSiteUrl)
            ?: "${mainUrl.trimEnd('/')}/"
        return buildMap {
            put("User-Agent", userAgent)
            put("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
            put("Referer", referer)
            siteCookieHeader(imageUrl)?.takeIf(String::isNotBlank)?.let { put("Cookie", it) }
        }
    }

    private fun toSearchResponse(item: AnimeBlkomCatalogItem, pageUrl: String): SearchResponse {
        val type = when (item.kind) {
            AnimeBlkomKind.ANIME -> TvType.Anime
            AnimeBlkomKind.MOVIE -> TvType.AnimeMovie
            AnimeBlkomKind.OVA -> TvType.OVA
        }
        return newAnimeSearchResponse(item.title, item.url, type) {
            this.posterUrl = item.posterUrl
            this.posterHeaders = posterHeadersFor(item.posterUrl, pageUrl)
            item.score?.let { rating -> this.score = runCatching { Score.from10(rating) }.getOrNull() }
        }
    }

    private fun toHomeSearchResponse(item: AnimeBlkomHomeItem, pageUrl: String): SearchResponse =
        newAnimeSearchResponse(item.title, item.watchUrl, TvType.Anime) {
            this.posterUrl = item.posterUrl
            this.posterHeaders = posterHeadersFor(item.posterUrl, pageUrl)
        }

    private companion object {
        const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        const val CLOUDFLARE_TIMEOUT_MS = 180_000L
        const val WEBVIEW_AUTO_CAPTURE_DELAY_MS = 750L
        const val WEBVIEW_CHALLENGE_POLL_INTERVAL_MS = 1_000L
        const val MAX_CONCURRENT_RESOLVERS = 2
        private val globalRequestGate = AnimeBlkomRequestGate()
        private val downloadFallbackEmptyCache = AnimeBlkomDownloadFallbackCache()
        private const val CF_SESSION_PREFS = "animeblkom_cf_session_v1"
        private const val KEY_CF_COOKIES = "cf_cookies"
        private const val KEY_CF_ORIGIN = "cf_origin"
        private const val KEY_CF_USER_AGENT = "cf_user_agent"
        private val cloudflareSessionLock = Any()
        @Volatile private var savedSiteCookies = ""
        val CATALOG_PATHS = setOf("animes-list", "anime-list", "movie-list", "ova-list", "ona-list", "special-list")
    }
}
