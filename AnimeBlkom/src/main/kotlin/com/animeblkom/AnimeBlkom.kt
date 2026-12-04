package com.animeblkom

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONTokener
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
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
        runCatching {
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
    ) {
        fun isCloudflareChallenge(): Boolean = AnimeBlkomParser.isCloudflareChallenge(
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

    private data class WebViewChallengeResult(val html: String, val cookies: String?)

    private val cloudflareMutex = Mutex()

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
        val watchUrl = AnimeBlkomParser.absoluteUrl(data, mainUrl) ?: return false
        val watchHtml = fetchText(watchUrl, "$mainUrl/") ?: return false
        val watchCandidates = AnimeBlkomParser.parseSourceCandidates(watchHtml, watchUrl)
        val episodeNumber = AnimeBlkomParser.episodeNumberFromWatchUrl(watchUrl, mainUrl)
        val titlePageUrl = AnimeBlkomParser.findDetailUrlFromWatch(watchHtml, watchUrl)
            ?: AnimeBlkomParser.fallbackAnimeUrlForWatch(watchUrl, mainUrl)
        val downloadPageUrl = titlePageUrl?.let { "${it.trimEnd('/')}/download" }
        val downloadPageHtml = if (episodeNumber != null && downloadPageUrl != null &&
            AnimeBlkomParser.shouldLoadDownloadPageFallback(watchCandidates)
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

        // Many watch pages advertise several servers, sometimes more than one URL for the same
        // host. Resolve conservatively: never fan out more than two requests at once, and do not
        // hit the same provider concurrently when it rate-limits embeds.
        val semaphore = Semaphore(MAX_CONCURRENT_RESOLVERS)
        val hostLocks = ConcurrentHashMap<String, Mutex>()
        supervisorScope {
            resolverCandidates.map { candidate ->
                async {
                    try {
                        val host = runCatching { URI(candidate.url).host.orEmpty().lowercase() }
                            .getOrDefault(candidate.url)
                        val hostLock = synchronized(hostLocks) { hostLocks.getOrPut(host) { Mutex() } }
                        hostLock.withLock {
                            semaphore.withPermit {
                                resolveCandidate(candidate, candidate.referer, safeSubtitleCallback, safeCallback)
                            }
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

        val bkVideoMediaReferer = AnimeBlkomParser.bkVideoMediaReferer(candidate.url)
        if (bkVideoMediaReferer != null) {
            // Fetch BKVideo's embed once with AnimeBlkom as Referer, then use the site's origin
            // for its signed media URLs. Do not also invoke the generic extractor: that repeats
            // the embed request and can amplify provider-side rate limits on playback retries.
            val playerHtml = fetchText(candidate.url, "${mainUrl.trimEnd('/')}/")
            if (!playerHtml.isNullOrBlank()) {
                AnimeBlkomParser.parseMediaSources(playerHtml, candidate.url).forEach { source ->
                    emitDirectMedia(
                        source.url,
                        source.label.ifBlank { candidate.label },
                        source.qualityHint ?: candidate.qualityHint,
                        source.type,
                        bkVideoMediaReferer,
                        callback,
                        isDownload = candidate.isDownload,
                    )
                }
            }
            return
        }

        if (isBlkomPlayer(candidate.url)) {
            val playerHtml = fetchText(candidate.url, refererUrl)
            if (!playerHtml.isNullOrBlank()) {
                val sources = AnimeBlkomParser.parseMediaSources(playerHtml, candidate.url)
                sources.forEach { source ->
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
                if (sources.isNotEmpty()) return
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
        val response = fetchHtmlResponse(url, referer) ?: return null
        response.usableHtml()?.let { return it }
        if (!response.isCloudflareChallenge() || !AnimeBlkomParser.isSiteUrl(url)) return null

        val cookiesBeforeWait = siteCookieHeader(url).orEmpty()
        return cloudflareMutex.withLock {
            // Another request may have opened the WebView and solved the challenge while this
            // request waited for the shared gate. Reuse those cookies before prompting again.
            val currentCookies = siteCookieHeader(url).orEmpty()
            if (currentCookies.isNotBlank() && currentCookies != cookiesBeforeWait) {
                fetchHtmlResponse(url, referer)?.usableHtml()?.let { return@withLock it }
            }

            val browserResult = showCloudflareWebView(url) ?: return@withLock null
            savedSiteCookies = mergeCookieHeaders(savedSiteCookies, browserResult.cookies).orEmpty()

            // Prefer the normal HTTP client when the clearance cookie is reusable. If Cloudflare
            // binds clearance to WebView TLS, the verified page HTML is still usable immediately.
            fetchHtmlResponse(url, referer)?.usableHtml()?.let { return@withLock it }
            browserResult.html.takeIf {
                it.isNotBlank() && !AnimeBlkomParser.isCloudflareChallenge(200, it)
            }
        }
    }

    private suspend fun fetchHtmlResponse(url: String, referer: String?): SiteHtmlResponse? {
        return try {
            val response = app.get(url, headers = requestHeaders(url, referer))
            SiteHtmlResponse(
                code = response.code,
                body = response.text,
                cfMitigated = response.headers["cf-mitigated"],
                server = response.headers["server"],
                cfRay = response.headers["cf-ray"],
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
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
        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull()
        val pageCookies = runCatching { cookieManager?.getCookie(url) }.getOrNull()
        val rootCookies = runCatching { cookieManager?.getCookie("${mainUrl.trimEnd('/')}/") }.getOrNull()
        return mergeCookieHeaders(savedSiteCookies, pageCookies, rootCookies)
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

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun showCloudflareWebView(url: String): WebViewChallengeResult? =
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
                var cloudflareChallengeObserved = false

                fun complete(result: WebViewChallengeResult?) {
                    if (finished) return
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    runCatching { webView.stopLoading() }
                    runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                    runCatching { webView.destroy() }
                    runCatching { dialog.dismiss() }
                    if (continuation.isActive) continuation.resume(result)
                }
                cancelCurrent = { complete(null) }

                fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

                val instruction = TextView(activity).apply {
                    text = "أكمل اختبار Cloudflare داخل الصفحة؛ سيتابع التطبيق تلقائيًا بعد نجاحه، ويمكنك أيضًا الضغط على «تم التحقق والمتابعة»."
                    textSize = 14f
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val cookieManager = CookieManager.getInstance()

                fun showVerificationMessage(message: String, showFeedback: Boolean) {
                    if (!showFeedback) return
                    instruction.text = message
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
                }

                fun verifyAndCapturePage(isManualAttempt: Boolean = true) {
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
                                var challengeTitle = title.indexOf('checking your browser') >= 0 ||
                                    title.indexOf('just a moment') >= 0 ||
                                    title.indexOf('attention required') >= 0 ||
                                    title.indexOf('verify you are human') >= 0;
                                var challengeText = visibleText.indexOf('checking your browser') >= 0 ||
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
                                // Text, title, and live challenge widgets remain authoritative even
                                // when Cloudflare serves them inside a page with AnimeBlkom branding.
                                // Ignore only soft script markers on a recognized site page.
                                var challenge = challengeTitle || challengeText || challengeNode ||
                                    (!sitePage && challengeMarkup);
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
                        if (ready && stillChallenged) cloudflareChallengeObserved = true
                        if (!ready || stillChallenged) {
                            verificationInProgress = false
                            showVerificationMessage(
                                if (stillChallenged) {
                                    "لم يكتمل التحقق بعد. أكمل الاختبار داخل WebView؛ سيستمر التحقق تلقائيًا."
                                } else {
                                    "انتظر اكتمال تحميل الموقع ثم حاول المتابعة مجددًا."
                                },
                                isManualAttempt,
                            )
                            return@inspectPage
                        }

                        val currentUrl = webView.url.orEmpty()
                        if (!AnimeBlkomParser.isSiteUrl(currentUrl)) {
                            verificationInProgress = false
                            showVerificationMessage("ارجع إلى صفحة blkom.com ثم حاول المتابعة.", isManualAttempt)
                            return@inspectPage
                        }

                        webView.evaluateJavascript(
                            "document.documentElement ? document.documentElement.outerHTML : ''",
                        ) capturePage@{ rawHtml ->
                            if (finished) return@capturePage
                            val html = runCatching {
                                JSONTokener(rawHtml ?: "null").nextValue() as? String
                            }.getOrNull().orEmpty()
                            if (!AnimeBlkomParser.isVerifiedWebViewPage(currentUrl, html)) {
                                verificationInProgress = false
                                showVerificationMessage(
                                    "ما زالت صفحة التحقق ظاهرة. أكملها داخل WebView؛ سيستمر التحقق تلقائيًا.",
                                    isManualAttempt,
                                )
                                return@capturePage
                            }

                            runCatching { cookieManager.flush() }
                            val cookies = mergeCookieHeaders(
                                runCatching { cookieManager.getCookie(currentUrl) }.getOrNull(),
                                runCatching { cookieManager.getCookie("${mainUrl.trimEnd('/')}/") }.getOrNull(),
                            )
                            if (!isManualAttempt && !AnimeBlkomParser.canAutomaticallyAcceptWebViewPage(
                                    currentUrl,
                                    html,
                                    cloudflareChallengeObserved,
                                    cookies,
                                )
                            ) {
                                // Do not close the dialog just because the page looks like the site;
                                // wait for an observed challenge-to-clear transition or cf_clearance.
                                verificationInProgress = false
                                return@capturePage
                            }

                            savedSiteCookies = mergeCookieHeaders(savedSiteCookies, cookies).orEmpty()
                            complete(WebViewChallengeResult(html, cookies))
                        }
                    }
                }

                val autoVerificationRunnable = object : Runnable {
                    override fun run() {
                        if (finished) return
                        verifyAndCapturePage(isManualAttempt = false)
                        handler.postDelayed(this, CLOUDFLARE_AUTO_VERIFY_INTERVAL_MS)
                    }
                }

                val verifyButton = Button(activity).apply {
                    text = "تم التحقق والمتابعة"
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
                        super.onPageStarted(view, pageUrl, favicon)
                        instruction.text = "جارٍ تحميل صفحة الموقع والتحقق تلقائيًا…"
                        handler.removeCallbacks(autoVerificationRunnable)
                        handler.postDelayed(autoVerificationRunnable, CLOUDFLARE_AUTO_VERIFY_INTERVAL_MS)
                    }

                    override fun onPageFinished(view: WebView?, pageUrl: String?) {
                        super.onPageFinished(view, pageUrl)
                        instruction.text = "أكمل الاختبار إن ظهر؛ سيتابع التطبيق تلقائيًا عند نجاحه، والزر متاح للمتابعة اليدوية."
                        handler.removeCallbacks(autoVerificationRunnable)
                        handler.postDelayed(autoVerificationRunnable, CLOUDFLARE_AUTO_VERIFY_INTERVAL_MS)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): Boolean {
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

                runCatching {
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(webView, true)
                    siteCookieHeader(url).orEmpty().split(';').map(String::trim)
                        .filter { it.contains('=') }
                        .forEach { cookie -> cookieManager.setCookie(url, "$cookie; Path=/; Secure") }
                    cookieManager.flush()
                }

                handler.postDelayed({ complete(null) }, CLOUDFLARE_TIMEOUT_MS)
                try {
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
        const val CLOUDFLARE_AUTO_VERIFY_INTERVAL_MS = 1_000L
        const val MAX_CONCURRENT_RESOLVERS = 2
        @Volatile private var savedSiteCookies = ""
        val CATALOG_PATHS = setOf("animes-list", "anime-list", "movie-list", "ova-list", "ona-list", "special-list")
    }
}
