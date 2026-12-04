package com.animeblkom

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Opt-in, low-volume live probe. It resolves a public episode page or accepts a direct BKVideo
 * embed URL, then sends only tiny Range GETs to the media host to exercise start/seek/quality
 * switching at the HTTP layer. It never prints signed URLs or downloads a complete video.
 */
class AnimeBlkomLiveE2ETest {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private data class HtmlPage(
        val code: Int,
        val body: String,
        val host: String,
        val cfMitigated: String?,
        val server: String?,
        val cfRay: String?,
    )

    private data class MediaProbe(
        val code: Int,
        val contentType: String,
        val contentRange: String?,
        val contentLength: Long?,
        val server: String?,
        val bytesRead: Int,
        val isHtml: Boolean,
    ) {
        fun diagnostic(stage: String, quality: String, range: String): String =
            "stage=$stage quality=$quality range=$range status=$code " +
                "type=${contentType.ifBlank { "unknown" }} " +
                "contentRange=${contentRange ?: "none"} bytesRead=$bytesRead " +
                "server=${server ?: "unknown"} html=$isHtml"
    }

    @Test
    fun liveVideoSupportsStartSeekAndQualitySwitchRanges() {
        assumeTrue(
            "Set ANIMEBLKOM_LIVE_E2E=1 to make a few small live media requests",
            System.getenv("ANIMEBLKOM_LIVE_E2E") == "1",
        )

        val embedUrl = configuredBkVideoEmbedUrl()
        val suppliedWatchUrl = configuredWatchUrl()
        require(embedUrl == null || suppliedWatchUrl == null) {
            "Supply either ANIMEBLKOM_BKVIDEO_EMBED_URL or ANIMEBLKOM_WATCH_URL, not both"
        }
        val watchUrl = suppliedWatchUrl ?: if (embedUrl == null) discoverLatestWatchUrl() else null
        val episodeNumber = watchUrl?.let { AnimeBlkomParser.episodeNumberFromWatchUrl(it) }
        val candidates: List<AnimeBlkomSourceCandidate>
        val mediaSources: List<Pair<AnimeBlkomMediaSource, String>>
        var directDownload: Pair<String, String>? = null
        var bkVideoEmbedUsed = embedUrl != null

        if (embedUrl != null) {
            val embedPage = fetchHtml(embedUrl, "${AnimeBlkomParser.SITE_URL}/", ::isBkVideoHost)
            requireUsablePage(embedPage, "BKVideo embed")
            println("[AnimeBlkom live] embed: host=${embedPage.host} status=${embedPage.code} bytes=${embedPage.body.length}")
            val referer = AnimeBlkomParser.bkVideoMediaReferer(embedUrl) ?: MEDIA_REFERER
            candidates = emptyList()
            mediaSources = AnimeBlkomParser.parseMediaSources(embedPage.body, embedUrl)
                .filter { host(it.url) == VIDEO_HOST && it.type == AnimeBlkomMediaType.VIDEO }
                .map { it to referer }
        } else {
            val activeWatchUrl = requireNotNull(watchUrl)
            val watchPage = fetchHtml(activeWatchUrl, "${AnimeBlkomParser.SITE_URL}/", ::isBlkomHost)
            requireUsablePage(watchPage, "watch page")
            println("[AnimeBlkom live] watch page: host=${watchPage.host} status=${watchPage.code} bytes=${watchPage.body.length}")

            candidates = AnimeBlkomParser.parseSourceCandidates(watchPage.body, activeWatchUrl, episodeNumber)
            val directPageMedia = AnimeBlkomParser.parseMediaSources(watchPage.body, activeWatchUrl, episodeNumber)
                .filter { host(it.url) == VIDEO_HOST && it.type == AnimeBlkomMediaType.VIDEO }
                .map { it to activeWatchUrl }

            val embedCandidate = candidates.firstOrNull { candidate ->
                !candidate.isDownload && AnimeBlkomParser.bkVideoMediaReferer(candidate.url) != null
            }
            val embedMedia = if (embedCandidate == null) {
                emptyList()
            } else {
                val embedPage = fetchHtml(
                    embedCandidate.url,
                    "${AnimeBlkomParser.SITE_URL}/",
                    ::isBkVideoHost,
                )
                requireUsablePage(embedPage, "BKVideo embed")
                println("[AnimeBlkom live] embed: host=${embedPage.host} status=${embedPage.code} bytes=${embedPage.body.length}")
                bkVideoEmbedUsed = true
                AnimeBlkomParser.parseMediaSources(embedPage.body, embedCandidate.url, episodeNumber)
                    .filter { host(it.url) == VIDEO_HOST && it.type == AnimeBlkomMediaType.VIDEO }
                    .map { it to (AnimeBlkomParser.bkVideoMediaReferer(embedCandidate.url) ?: MEDIA_REFERER) }
            }

            val downloadFallbackMedia = if (
                episodeNumber != null && AnimeBlkomParser.shouldLoadDownloadPageFallback(candidates)
            ) {
                val downloadPageUrl = AnimeBlkomParser.downloadPageUrlForWatch(activeWatchUrl)
                if (downloadPageUrl == null) {
                    emptyList()
                } else {
                    val downloadPage = fetchHtml(downloadPageUrl, activeWatchUrl, ::isBlkomHost)
                    requireUsablePage(downloadPage, "download fallback page")
                    println("[AnimeBlkom live] download fallback: host=${downloadPage.host} status=${downloadPage.code} bytes=${downloadPage.body.length}")
                    AnimeBlkomParser.parseMediaSources(downloadPage.body, downloadPageUrl, episodeNumber)
                        .filter { host(it.url) == VIDEO_HOST && it.type == AnimeBlkomMediaType.VIDEO }
                        .map { it to MEDIA_REFERER }
                }
            } else {
                emptyList()
            }

            mediaSources = directPageMedia + embedMedia + downloadFallbackMedia
            directDownload = candidates.firstOrNull { candidate ->
                candidate.isDownload &&
                    AnimeBlkomParser.mediaType(candidate.url, candidate.mimeType) == AnimeBlkomMediaType.VIDEO &&
                    host(candidate.url) == VIDEO_HOST
            }?.let { it.url to MEDIA_REFERER } ?: downloadFallbackMedia.firstOrNull()?.let { it.first.url to it.second }
        }

        val media = mediaSources.distinctBy { it.first.url }
            .sortedBy { AnimeBlkomParser.qualityValue(it.first.qualityHint, it.first.url) ?: Int.MAX_VALUE }
        val availableQualities = media.joinToString { qualityLabel(it.first) }
        val candidateHosts = (candidates.map { host(it.url) } + media.map { host(it.first.url) })
            .distinct().sorted().joinToString()
        println(
            "[AnimeBlkom live] source=${if (embedUrl != null) "BKVideo embed" else "watch page"} " +
                "candidates=${candidates.size} hosts=${candidateHosts.ifBlank { "none" }} " +
                "bkvideoEmbed=$bkVideoEmbedUsed directVideoQualities=${media.size} " +
                "qualities=${availableQualities.ifBlank { "none" }}",
        )
        assertTrue(
            "The live input did not expose a videos.bkvideo.site MP4 source; " +
                "candidates=${candidates.size}, qualities=${availableQualities.ifBlank { "none" }}",
            media.isNotEmpty(),
        )

        val lowQuality = media.first()
        val lowLabel = qualityLabel(lowQuality.first)
        val lowStart = requestSmallRange(lowQuality.first.url, lowQuality.second, lowLabel, "start", "bytes=0-")
        assertMediaResponse(lowStart, lowLabel, "start", "bytes=0-")

        val lowSeekOffset = seekOffset(lowStart)
        if (lowSeekOffset != null) {
            val range = "bytes=$lowSeekOffset-"
            val seek = requestSmallRange(lowQuality.first.url, lowQuality.second, lowLabel, "seek", range)
            assertMediaResponse(seek, lowLabel, "seek", range)
        } else {
            println("[AnimeBlkom live] seek probe skipped: media size was not available or too small")
        }

        val highQuality = media.lastOrNull()?.takeIf { it.first.url != lowQuality.first.url }
        if (highQuality != null) {
            val highLabel = qualityLabel(highQuality.first)
            val highStart = requestSmallRange(highQuality.first.url, highQuality.second, highLabel, "quality-switch-start", "bytes=0-")
            assertMediaResponse(highStart, highLabel, "quality-switch-start", "bytes=0-")

            val highOffset = seekOffset(highStart) ?: lowSeekOffset
            if (highOffset != null) {
                val range = "bytes=$highOffset-"
                val switched = requestSmallRange(highQuality.first.url, highQuality.second, highLabel, "quality-switch-at-position", range)
                assertMediaResponse(switched, highLabel, "quality-switch-at-position", range)
            }
        } else {
            println("[AnimeBlkom live] quality-switch probe skipped: only one MP4 quality was exposed")
        }

        val downloadTarget = directDownload
        if (downloadTarget != null) {
            val probe = requestSmallRange(downloadTarget.first, downloadTarget.second, "download", "download-start", "bytes=0-")
            assertMediaResponse(probe, "download", "download-start", "bytes=0-")
        } else {
            println("[AnimeBlkom live] no direct BKVideo download MP4 was exposed; download byte probe skipped")
        }
    }

    private fun configuredWatchUrl(): String? {
        val raw = System.getenv("ANIMEBLKOM_WATCH_URL")?.trim().orEmpty()
        if (raw.isBlank()) return null
        val uri = runCatching { URI(raw) }.getOrNull()
            ?: throw AssertionError("ANIMEBLKOM_WATCH_URL is not a valid public URL")
        require(uri.scheme.equals("https", ignoreCase = true) && isBlkomHost(uri.host.orEmpty())) {
            "ANIMEBLKOM_WATCH_URL must use an HTTPS blkom.com watch page"
        }
        require(uri.rawQuery.isNullOrBlank() && uri.rawFragment.isNullOrBlank()) {
            "Pass only the public watch-page URL; do not include signed query values or fragments"
        }
        val normalized = AnimeBlkomParser.absoluteUrl(raw, AnimeBlkomParser.SITE_URL)
            ?: throw AssertionError("ANIMEBLKOM_WATCH_URL is not a safe HTTP URL")
        require(AnimeBlkomParser.episodeNumberFromWatchUrl(normalized) != null) {
            "ANIMEBLKOM_WATCH_URL must point to a /watch/ episode"
        }
        return normalized
    }

    private fun configuredBkVideoEmbedUrl(): String? {
        val raw = System.getenv("ANIMEBLKOM_BKVIDEO_EMBED_URL")?.trim().orEmpty()
        if (raw.isBlank()) return null
        val uri = runCatching { URI(raw) }.getOrNull()
            ?: throw AssertionError("ANIMEBLKOM_BKVIDEO_EMBED_URL is not a valid HTTPS URL")
        require(
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host?.equals("bkvideo.site", ignoreCase = true) == true &&
                (uri.port == -1 || uri.port == 443) && uri.rawUserInfo == null,
        ) { "ANIMEBLKOM_BKVIDEO_EMBED_URL must use the BKVideo HTTPS host" }
        require(uri.rawFragment.isNullOrBlank()) {
            "ANIMEBLKOM_BKVIDEO_EMBED_URL must not include a fragment"
        }
        val path = uri.path.orEmpty().split('/').filter(String::isNotBlank)
        require(
            path.size == 2 && path[0].equals("embedvideo", ignoreCase = true) &&
                path[1].matches(Regex("[A-Za-z0-9_-]{6,64}")),
        ) { "ANIMEBLKOM_BKVIDEO_EMBED_URL must point to a BKVideo embed page" }

        // HAR captures show a changing signed `s` parameter. Preserve it for this request,
        // but never log or persist its value in the repository.
        val query = uri.rawQuery.orEmpty()
        val signature = query.removePrefix("s=")
        require(query.startsWith("s=") && '&' !in query && signature.matches(Regex("[A-Za-z0-9_-]{32,512}"))) {
            "ANIMEBLKOM_BKVIDEO_EMBED_URL must contain only its signed s query value"
        }
        return uri.toASCIIString()
    }

    private fun discoverLatestWatchUrl(): String {
        val home = fetchHtml("${AnimeBlkomParser.SITE_URL}/", "${AnimeBlkomParser.SITE_URL}/", ::isBlkomHost)
        requireUsablePage(home, "homepage")
        println("[AnimeBlkom live] homepage: host=${home.host} status=${home.code} bytes=${home.body.length}")
        val episode = AnimeBlkomParser.parseHomeEpisodes(home.body, AnimeBlkomParser.SITE_URL)
            .firstOrNull { isBlkomHost(host(it.watchUrl)) }
            ?: throw AssertionError("The live homepage did not expose a parseable episode")
        val watchUrl = AnimeBlkomParser.absoluteUrl(episode.watchUrl, AnimeBlkomParser.SITE_URL)
            ?: throw AssertionError("The live homepage episode URL was not safe")
        require(AnimeBlkomParser.episodeNumberFromWatchUrl(watchUrl) != null) {
            "The live homepage item was not a /watch/ episode"
        }
        return watchUrl
    }

    private fun fetchHtml(initialUrl: String, referer: String, allowedHost: (String) -> Boolean): HtmlPage {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) {
            val uri = runCatching { URI(currentUrl) }.getOrNull()
                ?: throw AssertionError("A live page URL could not be parsed")
            val requestHost = uri.host.orEmpty().lowercase(Locale.ROOT)
            require(uri.scheme.equals("https", ignoreCase = true) && allowedHost(requestHost)) {
                "Refusing to fetch a live page outside the expected provider hosts"
            }

            val request = try {
                Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", LIVE_USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
                    .header("Referer", referer)
                    .build()
            } catch (error: Exception) {
                throw AssertionError("Could not construct live page request for host=$requestHost (${error.javaClass.simpleName})")
            }

            val response = try {
                client.newCall(request).execute()
            } catch (error: Exception) {
                throw AssertionError("Live page request failed for host=$requestHost (${error.javaClass.simpleName})")
            }
            response.use {
                if (response.code in 300..399) {
                    val location = response.header("Location")
                        ?: throw AssertionError("A live page returned HTTP ${response.code} without a redirect target")
                    val nextUrl = runCatching { uri.resolve(location).toString() }.getOrNull()
                        ?: throw AssertionError("A live page returned an invalid redirect target")
                    val nextHost = runCatching { URI(nextUrl).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
                    require(isHttps(nextUrl) && allowedHost(nextHost)) {
                        "Refusing a live-page redirect outside the expected provider hosts (host=$nextHost)"
                    }
                    currentUrl = nextUrl
                    return@use
                }

                val body = try {
                    response.body?.string().orEmpty()
                } catch (error: Exception) {
                    throw AssertionError("Could not read live page body from host=$requestHost (${error.javaClass.simpleName})")
                }
                return HtmlPage(
                    code = response.code,
                    body = body,
                    host = requestHost,
                    cfMitigated = response.header("cf-mitigated"),
                    server = response.header("server"),
                    cfRay = response.header("cf-ray"),
                )
            }
        }
        throw AssertionError("A live page exceeded the redirect limit")
    }

    private fun requireUsablePage(page: HtmlPage, label: String) {
        val challenged = AnimeBlkomParser.isCloudflareChallenge(
            page.code,
            page.body,
            page.cfMitigated,
            page.server,
            page.cfRay,
        )
        if (challenged) {
            println("[AnimeBlkom live] $label was challenged before extraction; response is inconclusive")
            assumeTrue("GitHub Actions was challenged before the live video could be tested", false)
        }
        assertTrue(
            "$label returned HTTP ${page.code} from ${page.host}; no usable page was captured",
            page.code in 200..299 && page.body.isNotBlank(),
        )
    }

    private fun requestSmallRange(
        url: String,
        referer: String,
        quality: String,
        stage: String,
        range: String,
    ): MediaProbe {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw AssertionError("A media source URL could not be parsed")
        require(uri.scheme.equals("https", ignoreCase = true) && uri.host?.equals(VIDEO_HOST, ignoreCase = true) == true) {
            "Refusing to probe a media host outside $VIDEO_HOST"
        }

        val request = try {
            Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", LIVE_USER_AGENT)
                .header("Accept", "*/*")
                .header("Referer", referer)
                .header("Range", range)
                .build()
        } catch (error: Exception) {
            throw AssertionError("Could not construct live media request at $stage for $quality (${error.javaClass.simpleName})")
        }

        val response = try {
            client.newCall(request).execute()
        } catch (error: Exception) {
            throw AssertionError("Live media request failed at $stage for $quality (${error.javaClass.simpleName})")
        }
        return response.use {
            val body = response.body
            val prefix = try {
                body?.byteStream()?.use { it.readNBytes(RANGE_BYTES.toInt()) } ?: ByteArray(0)
            } catch (error: Exception) {
                throw AssertionError("Could not read live media bytes at $stage for $quality (${error.javaClass.simpleName})")
            }
            val contentType = response.header("Content-Type").orEmpty()
            val prefixText = prefix.toString(Charsets.ISO_8859_1).trimStart().lowercase()
            val isHtml = contentType.contains("text/html", ignoreCase = true) ||
                prefixText.startsWith("<!doctype html") || prefixText.startsWith("<html")
            MediaProbe(
                code = response.code,
                contentType = safeHeader(contentType).orEmpty(),
                contentRange = safeHeader(response.header("Content-Range")),
                contentLength = response.header("Content-Length")?.toLongOrNull(),
                server = safeHeader(response.header("Server")),
                bytesRead = prefix.size,
                isHtml = isHtml,
            ).also { println("[AnimeBlkom live] ${it.diagnostic(stage, quality, range)}") }
        }
    }

    private fun assertMediaResponse(probe: MediaProbe, quality: String, stage: String, range: String) {
        assertTrue(
            "Live MP4 probe failed: ${probe.diagnostic(stage, quality, range)}",
            probe.code in 200..299 && probe.bytesRead > 0 && !probe.isHtml,
        )
    }

    private fun seekOffset(probe: MediaProbe): Long? {
        val totalFromContentRange = probe.contentRange
            ?.let { Regex("(?i)^bytes\\s+\\d+-\\d+/(\\d+)$").find(it)?.groupValues?.getOrNull(1) }
            ?.toLongOrNull()
        val total = totalFromContentRange ?: probe.contentLength ?: return DEFAULT_SEEK_OFFSET
        if (total <= RANGE_BYTES) return null
        return minOf(DEFAULT_SEEK_OFFSET, total - RANGE_BYTES)
            .takeIf { it > 0L }
    }

    private fun qualityLabel(source: AnimeBlkomMediaSource): String =
        AnimeBlkomParser.qualityValue(source.qualityHint, source.url)?.let { "${it}p" } ?: "unknown"

    private fun safeHeader(value: String?): String? = value
        ?.replace(Regex("[^A-Za-z0-9_.+*/;=,: -]"), "?")
        ?.take(120)
        ?.takeIf(String::isNotBlank)

    private fun host(rawUrl: String): String =
        runCatching { URI(rawUrl).host.orEmpty().lowercase() }.getOrDefault("")

    private fun isHttps(url: String): Boolean =
        runCatching { URI(url).scheme.equals("https", ignoreCase = true) }.getOrDefault(false)

    private fun isBlkomHost(host: String): Boolean =
        host.equals("blkom.com", ignoreCase = true) || host.endsWith(".blkom.com", ignoreCase = true)

    private fun isBkVideoHost(host: String): Boolean =
        host.equals("bkvideo.site", ignoreCase = true) || host.endsWith(".bkvideo.site", ignoreCase = true)

    private companion object {
        const val VIDEO_HOST = "videos.bkvideo.site"
        const val MEDIA_REFERER = "https://bkvideo.site/"
        const val LIVE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        const val MAX_REDIRECTS = 4
        const val RANGE_BYTES = 64L
        const val DEFAULT_SEEK_OFFSET = 1_638_400L
    }
}
