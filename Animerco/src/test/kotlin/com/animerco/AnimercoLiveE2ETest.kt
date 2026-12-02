package com.animerco

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.URI
import java.util.concurrent.TimeUnit

/** Opt-in checks that exercise the current episode page and verify a real media response. */
class AnimercoLiveE2ETest {
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    @Test
    fun shingekiEpisodeResolvesWatchAndDownloadMedia() = runBlocking {
        assumeTrue(
            "Set ANIMERCO_LIVE_E2E=1 to contact Animerco and its live media providers",
            System.getenv("ANIMERCO_LIVE_E2E") == "1",
        )

        val episodeUrl =
            "https://jet.animerco.org/episodes/shingeki-no-kyojin-%D8%A7%D9%84%D8%AD%D9%84%D9%82%D8%A9-1/"
        val page = fetchEpisodePage(episodeUrl)
        val document = Jsoup.parse(page, episodeUrl)
        val pageServers = AnimercoParser.parsePlayerOptions(document, "tv")
        val pageDownloads = AnimercoParser.parseDownloadOptions(document, episodeUrl)
        val pageSummary = "servers=${pageServers.joinToString { "${it.name}[direct=${it.directUrl != null}, ajax=${it.postId.isNotBlank() && it.number.isNotBlank()}]" }}; downloads=${pageDownloads.map { it.label }}"
        println("[Animerco E2E] pageBytes=${page.length}; $pageSummary")
        assertTrue("The live episode HTML should expose player server data. $pageSummary", pageServers.isNotEmpty())
        assertTrue("The live episode HTML should expose download rows. $pageSummary", pageDownloads.isNotEmpty())

        val links = ArrayList<ExtractorLink>()
        val linksFound = Animerco().loadLinks(
            data = episodeUrl,
            isCasting = false,
            subtitleCallback = { _: SubtitleFile -> },
            callback = { links.add(it) },
        )
        val summary = links.distinctBy { it.name to host(it.url) }
            .joinToString { "${it.name} (${host(it.url)})" }

        assertTrue("The live episode must yield at least one CloudStream link. Resolved: $summary; $pageSummary", linksFound)
        assertTrue("The callback must receive at least one link. Resolved: $summary; $pageSummary", links.isNotEmpty())

        val watch = links.filterNot { it.name.contains("تحميل") }
        assertTrue("The live page should resolve at least one watch server. Resolved: $summary", watch.isNotEmpty())
        assertTrue(
            "At least one live watch server must return media bytes, not an HTML/error page",
            watch.any(::isReachableMedia),
        )

        val megaFhd = watch.filter {
            it.name.contains("mega", ignoreCase = true) && it.name.contains("fhd", ignoreCase = true)
        }
        assertTrue("The live Mega FHD tab must resolve to a CloudStream link. Resolved: $summary", megaFhd.isNotEmpty())
        assertTrue(
            "Mega FHD must return decrypted video bytes, not just an embed or HTML page",
            megaFhd.any(::isReachableMedia),
        )

        val downloads = links.filter { it.name.contains("تحميل") }
        assertTrue("The live page should resolve at least one download row. Resolved: $summary", downloads.isNotEmpty())
        assertTrue(
            "At least one live download link must return media bytes, not an HTML/error page",
            downloads.any(::isReachableMedia),
        )
    }

    private fun isReachableMedia(link: ExtractorLink): Boolean = runCatching {
        val builder = Request.Builder()
            .url(link.url)
            .get()
            .header("Range", "bytes=0-63")
            .header("User-Agent", LIVE_BROWSER_UA)
        if (link.referer.isNotBlank()) builder.header("Referer", link.referer)
        link.headers.forEach { (key, value) -> builder.header(key, value) }

        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use false
            val body = response.body ?: return@use false
            val buffer = Buffer()
            val read = body.source().read(buffer, 64L)
            if (read <= 0) return@use false

            val mime = response.header("Content-Type").orEmpty().lowercase()
            val prefix = buffer.clone().readUtf8().trimStart().lowercase()
            val isHtml = mime.contains("text/html") || prefix.startsWith("<!doctype html") || prefix.startsWith("<html")
            if (isHtml) return@use false

            val path = runCatching { URI(link.url).path.orEmpty().lowercase() }.getOrDefault("")
            when {
                link.type == ExtractorLinkType.M3U8 || mime.contains("mpegurl") || path.endsWith(".m3u8") ->
                    prefix.startsWith("#extm3u")
                else -> mime.startsWith("video/") || mime.contains("application/mp4") ||
                    mime.contains("octet-stream") || path.endsWith(".mp4") || path.endsWith(".mkv")
            }
        }
    }.getOrDefault(false)

    private fun fetchEpisodePage(url: String): String {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", LIVE_BROWSER_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            .header("Referer", "https://jet.animerco.org/")
            .build()
        return client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            val cloudflareChallenge = response.header("cf-mitigated").equals("challenge", ignoreCase = true) ||
                body.contains("Just a moment...", ignoreCase = true)
            if (cloudflareChallenge) {
                val message =
                    "Live Animerco verification is inconclusive: Cloudflare challenged the GitHub Actions runner before the episode page could be tested"
                println("[Animerco E2E] $message")
                throw AssertionError(message)
            }
            assertTrue("Direct live episode request failed: HTTP ${response.code}; bytes=${body.length}", response.isSuccessful)
            body
        }
    }

    private fun host(url: String): String =
        runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("unknown host")

    private companion object {
        const val LIVE_BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/150.0.7871.63 Mobile Safari/537.36"
    }
}
