package com.shahiidanime

import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SubtitleFile
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Opt-in live checks; the dedicated GitHub Actions workflow enables them explicitly. */
class ShahiidAnimeLiveE2ETest {
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    @Test
    fun currentAnimeEpisodeAndRecentMovieHaveReachableWatchAndDownloadMedia(): Unit = runBlocking {
        assumeTrue("Set SHAHIID_LIVE_E2E=1 to contact the real site and media hosts", System.getenv("SHAHIID_LIVE_E2E") == "1")

        val api = ShahiidAnime()
        val episodeUrl = "https://shahiid-anime.net/episodes/dragon-ball-super-beerus-ep-8/"
        val episodeLoad = api.load(episodeUrl)
        assertTrue("Dragon Ball Super: Beerus should load as an anime episode page", episodeLoad !is MovieLoadResponse)
        verifyWatchAndDownload(api, episodeUrl, "Dragon Ball Super: Beerus episode 8")

        val movieUrl = "https://shahiid-anime.net/anime/chainsaw-man-movie-reze-hen/"
        val movieLoad = api.load(movieUrl)
        assertTrue("Chainsaw Man Movie: Reze-hen should load as a movie", movieLoad is MovieLoadResponse)
        verifyWatchAndDownload(api, movieUrl, "Chainsaw Man Movie: Reze-hen")
    }

    private suspend fun verifyWatchAndDownload(api: ShahiidAnime, url: String, label: String) {
        val resolved = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        val loaded = api.loadLinks(
            url,
            isCasting = false,
            subtitleCallback = { _: SubtitleFile -> },
            callback = { resolved.add(it) },
        )
        assertTrue("$label should resolve at least one playback or download source", loaded)

        val watch = resolved.filter { it.name.startsWith("مشاهدة") }
        val downloads = resolved.filter { it.name.startsWith("تحميل") }
        assertTrue("$label should expose at least one watch source; got ${resolved.map { it.name }}", watch.isNotEmpty())
        assertTrue("$label should expose at least one download source; got ${resolved.map { it.name }}", downloads.isNotEmpty())
        assertTrue("$label watch links must return media, not just a server page", watch.take(6).any(::isReachableMedia))
        assertTrue("$label download links must return media, not just a server page", downloads.take(6).any(::isReachableMedia))
    }

    private fun isReachableMedia(link: com.lagradost.cloudstream3.utils.ExtractorLink): Boolean = runCatching {
        val builder = Request.Builder()
            .url(link.url)
            .get()
            .header("Range", "bytes=0-63")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36")
        link.headers.forEach { (key, value) -> builder.header(key, value) }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use false
            val body = response.body ?: return@use false
            val buffer = Buffer()
            val read = body.source().read(buffer, 64L)
            val prefix = if (read > 0) buffer.readUtf8(read).trimStart().lowercase() else ""
            val mime = body.contentType()?.toString()?.lowercase().orEmpty()
            val isHtml = prefix.startsWith("<!doctype html") || prefix.startsWith("<html") || mime.contains("text/html")
            if (isHtml) return@use false
            val isPlaylist = link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8 ||
                mime.contains("mpegurl") || prefix.startsWith("#extm3u")
            val isVideo = mime.startsWith("video/") || mime.contains("octet-stream") ||
                mime.contains("application/mp4") || prefix.startsWith("ftyp")
            isPlaylist || isVideo
        }
    }.getOrDefault(false)
}
