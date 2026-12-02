package com.animerco

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertNotNull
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
    fun shingekiEpisodeResolvesMp4UploadAndReturnsReachableMedia() = runBlocking {
        assumeTrue(
            "Set ANIMERCO_LIVE_E2E=1 to contact Animerco and its live media providers",
            System.getenv("ANIMERCO_LIVE_E2E") == "1",
        )

        val episodeUrl =
            "https://jet.animerco.org/episodes/shingeki-no-kyojin-%D8%A7%D9%84%D8%AD%D9%84%D9%82%D8%A9-1/"
        val links = ArrayList<ExtractorLink>()
        val linksFound = Animerco().loadLinks(
            data = episodeUrl,
            isCasting = false,
            subtitleCallback = { _: SubtitleFile -> },
            callback = { links.add(it) },
        )
        val summary = links.distinctBy { it.name to host(it.url) }
            .joinToString { "${it.name} (${host(it.url)})" }

        assertTrue("The live episode must yield at least one CloudStream link. Resolved: $summary", linksFound)
        assertTrue("The callback must receive at least one link. Resolved: $summary", links.isNotEmpty())

        val mp4Upload = links.firstOrNull { it.name.contains("mp4upload", ignoreCase = true) }
        assertNotNull("The live MP4Upload server should resolve from the episode page. Resolved: $summary", mp4Upload)
        assertTrue(
            "The live MP4Upload result must return media bytes, not an HTML/error page",
            isReachableMedia(requireNotNull(mp4Upload)),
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
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36",
            )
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
                link.type.equals("M3U8", ignoreCase = true) || mime.contains("mpegurl") || path.endsWith(".m3u8") ->
                    prefix.startsWith("#extm3u")
                else -> mime.startsWith("video/") || mime.contains("application/mp4") ||
                    mime.contains("octet-stream") || path.endsWith(".mp4") || path.endsWith(".mkv")
            }
        }
    }.getOrDefault(false)

    private fun host(url: String): String =
        runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("unknown host")
}
