package com.shahiidanime

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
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

    @Test
    fun narutoShippuudenPagesTwoAndThreeLoadAllFiveHundredUniqueEpisodes(): Unit = runBlocking {
        assumeTrue("Set SHAHIID_LIVE_E2E=1 to contact the real site", System.getenv("SHAHIID_LIVE_E2E") == "1")

        val seasonPath = "seasons/%D8%AC%D9%85%D9%8A%D8%B9-%D8%AD%D9%84%D9%82%D8%A7%D8%AA-%D9%86%D8%A7%D8%B1%D9%88%D8%AA%D9%88-%D8%B4%D9%8A%D8%A8%D9%88%D8%AF%D9%86-%D9%85%D8%AA%D8%B1%D8%AC%D9%85-%D9%85%D8%B4%D8%A7%D9%87%D8%AF%D8%A9/"
        val urls = listOf("$seasonPath?epp=2", "$seasonPath?epp=3")
            .map { "https://shahiid-anime.net/$it" }
        val api = ShahiidAnime()
        val episodeSets = urls.map { url ->
            val anime = api.load(url) as? AnimeLoadResponse
                ?: throw AssertionError("Expected AnimeLoadResponse for $url")
            val episodes = anime.episodes.values.flatten()
            assertTrue("$url should expose all 500 Naruto Shippuuden episodes; got ${episodes.size}", episodes.size >= 500)

            val identities = episodes.map { ShahiidAnimeParser.episodeIdentity(it.data) }
            assertEquals("$url should not repeat episode URLs", identities.size, identities.toSet().size)
            assertTrue("$url should include episode 500", episodes.any { it.episode == 500 })
            identities.toSet()
        }
        assertEquals("Starting from epp=2 or epp=3 should yield the same complete episode list", episodeSets[0], episodeSets[1])
    }

    @Test
    fun attackOnTitanOvaSeasonPagesLoadEpisodesInsteadOfComingSoon(): Unit = runBlocking {
        assumeTrue("Set SHAHIID_LIVE_E2E=1 to contact the real site", System.getenv("SHAHIID_LIVE_E2E") == "1")

        val ovaSeasons = listOf(
            "https://shahiid-anime.net/seasons/shingeki-no-kyojin-lost-girls/" to 3,
            "https://shahiid-anime.net/seasons/%D8%AC%D9%85%D9%8A%D8%B9-%D8%A7%D9%84%D8%A3%D9%88%D9%81%D8%A7%D8%AA-shingeki-no-kyojin-ova-%D9%85%D8%AA%D8%B1%D8%AC%D9%85%D8%A9/" to 3,
        )
        val api = ShahiidAnime()
        for ((url, expectedMinimum) in ovaSeasons) {
            val anime = api.load(url) as? AnimeLoadResponse
                ?: throw AssertionError("Expected AnimeLoadResponse for OVA season $url")
            assertEquals("$url should be classified as an OVA", TvType.OVA, anime.type)
            val episodes = anime.episodes.values.flatten()
            assertTrue(
                "$url should expose at least $expectedMinimum OVA episodes instead of Coming Soon; got ${episodes.size}",
                episodes.size >= expectedMinimum,
            )
            val identities = episodes.map { ShahiidAnimeParser.episodeIdentity(it.data) }
            assertEquals("$url should not repeat OVA episode URLs", identities.size, identities.toSet().size)
        }
    }

    @Test
    fun attackOnTitanArchiveLoadsSeasonCardsAndTheFinalSeasonPage(): Unit = runBlocking {
        assumeTrue("Set SHAHIID_LIVE_E2E=1 to contact the real site", System.getenv("SHAHIID_LIVE_E2E") == "1")

        val archiveUrl = "https://shahiid-anime.net/seasons/?serie=37481"
        val archiveHtml = fetchLivePage(archiveUrl)
        val seasons = ShahiidAnimeParser.parseSeasonLinks(archiveHtml, archiveUrl)
        assertTrue("Attack on Titan archive should expose all nine season cards; got ${seasons.size}", seasons.size >= 9)
        val finalSeason = seasons.firstOrNull { it.url.contains("the-final-season-part-3", true) }
        assertNotNull("Attack on Titan archive should include The Final Season Part 3", finalSeason)

        val api = ShahiidAnime()
        val series = api.load(archiveUrl) as? AnimeLoadResponse
            ?: throw AssertionError("Expected AnimeLoadResponse for the Attack on Titan season archive")
        val episodes = series.episodes.values.flatten()
        assertTrue("Attack on Titan archive should load episode links from its season cards", episodes.isNotEmpty())
        val identities = episodes.map { ShahiidAnimeParser.episodeIdentity(it.data) }
        assertEquals("Attack on Titan series should not repeat episode URLs", identities.size, identities.toSet().size)

        val finalUrl = requireNotNull(finalSeason).url
        val finalLoad = api.load(finalUrl) as? AnimeLoadResponse
            ?: throw AssertionError("Expected AnimeLoadResponse for Attack on Titan's final season: $finalUrl")
        val finalEpisodes = finalLoad.episodes.values.flatten()
        val finalIdentities = finalEpisodes.map { ShahiidAnimeParser.episodeIdentity(it.data) }
        assertEquals("The final-season page should not repeat episodes", finalIdentities.size, finalIdentities.toSet().size)
    }

    private fun fetchLivePage(url: String): String {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36")
            .header("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            .build()
        return client.newCall(request).execute().use { response ->
            assertTrue("Live page request failed for $url: HTTP ${response.code}", response.isSuccessful)
            response.body?.string() ?: throw AssertionError("Empty response body for $url")
        }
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
