package com.anime4up

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Anime4UpWatchParserTest {
    private val episodeUrl = "https://animee4up.com/episode/fool-night-12/"

    @Test
    fun parsesWatchDataAndPlayerLinksFromServerContainers() {
        val html = """
            <ul class="episode-servers">
              <li class="server" data-video-url="//4x.c1oiijc.shop/Anime4up-S1/episode-12">
                <span class="server-name">anime4up1</span>
                <span class="quality">متعدد الجودات</span>
              </li>
              <li class="server"><a href="/Anime4up-S2/episode-12">anime4up2</a></li>
              <li class="server"><a href="https://megamax.me/iframe/AbCd1234">megamax</a></li>
              <li data-watch="https://uqload.com/embed-AbCd12345678">uqload</li>
            </ul>
        """.trimIndent()

        val candidates = Anime4UpWatchParser.extract(Jsoup.parse(html, episodeUrl), episodeUrl)

        assertEquals(4, candidates.size)
        assertTrue(candidates.any { it.url == "https://4x.c1oiijc.shop/Anime4up-S1/episode-12" })
        assertTrue(candidates.any { it.url == "https://animee4up.com/Anime4up-S2/episode-12" })
        assertTrue(candidates.any { it.url == "https://megamax.me/iframe/AbCd1234" })
        assertTrue(candidates.any { it.url == "https://uqload.com/embed-AbCd12345678" })
        assertTrue(candidates.any { it.serverName?.contains("anime4up1") == true })
        assertTrue(candidates.any { it.qualityHint == "متعدد الجودات" })
    }

    @Test
    fun extractsEscapedVnxUrlFromInlinePlayerConfigOnly() {
        val html = """
            <script>
              const playerConfig = { serverUrl: "https:\/\/4x.c1oiijc.shop\/Anime4up-S1\/episode-12" };
              const themeAsset = "https://static.example.invalid/player.js";
            </script>
        """.trimIndent()

        val candidates = Anime4UpWatchParser.extract(Jsoup.parse(html, episodeUrl), episodeUrl)

        assertEquals(1, candidates.size)
        assertEquals("https://4x.c1oiijc.shop/Anime4up-S1/episode-12", candidates.single().url)
    }

    @Test
    fun recognizesCurrentCanonicalHostAfterMirrorRedirect() {
        assertEquals("https://animee4up.com", Anime4UpSiteUrls.originOf(episodeUrl))
        assertEquals("https://4j.qmeh2db.shop", Anime4UpSiteUrls.originOf("https://4j.qmeh2db.shop/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://unrelated.example/episode/example/"))
    }

    @Test
    fun ignoresUnrelatedLinksOutsidePlayerContainers() {
        val html = """
            <a href="https://example.invalid/social">share</a>
            <img src="https://example.invalid/poster.jpg" />
        """.trimIndent()

        val candidates = Anime4UpWatchParser.extract(Jsoup.parse(html, episodeUrl), episodeUrl)

        assertTrue(candidates.isEmpty())
    }
}
