package com.anime4up

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun extractsA4slWatchAndDownloadRequestsFromHashedControls() {
        val watchId = "a".repeat(64)
        val secondWatchId = "b".repeat(64)
        val downloadId = "c".repeat(64)
        val html = """
            <div id="ep-comments" data-ep="157733"></div>
            <ul id="episode-servers">
              <li data-watch="$watchId"><span class="server-name">anime4up1</span><span class="quality">متعدد الجودات</span></li>
              <li data-watch="$secondWatchId">Mp4Upload FHD</li>
              <li data-watch="not-an-a4sl-id">ignore invalid values</li>
            </ul>
            <div class="episode-download-container">
              <div id="download"><table><tbody>
                <tr>
                  <td class="td-link"><a data-a4sl-download="$downloadId">تحميل</a></td>
                  <td class="td-server"><span class="server-name">workupload.com</span></td>
                  <td class="td-quality">FHD 1080p</td>
                </tr>
              </tbody></table></div>
            </div>
        """.trimIndent()

        val document = Jsoup.parse(html, episodeUrl)
        val requests = Anime4UpWatchParser.extractMediaRequests(document)

        assertEquals(3, requests.size)
        val firstWatch = requests.single { it.kind == "watch" && it.serverName == "anime4up1" }
        assertEquals("157733", firstWatch.episodeId)
        assertEquals("متعدد الجودات", firstWatch.qualityHint)
        assertEquals(watchId, firstWatch.mediaId)

        val mp4Upload = requests.single { it.kind == "watch" && it.serverName == "Mp4Upload" }
        assertEquals("FHD", mp4Upload.qualityHint)
        assertEquals(secondWatchId, mp4Upload.mediaId)

        val download = requests.single { it.kind == "download" }
        assertEquals("workupload.com", download.serverName)
        assertEquals("FHD 1080p", download.qualityHint)
        assertEquals(downloadId, download.mediaId)
    }

    @Test
    fun findsEpisodeIdInInlineA4slConfigWhenMarkupDoesNotExposeIt() {
        val html = """
            <script>const episodeId = 157733;</script>
            <li data-watch="${"d".repeat(64)}">uqload FHD</li>
        """.trimIndent()

        val requests = Anime4UpWatchParser.extractMediaRequests(Jsoup.parse(html, episodeUrl))

        assertEquals("157733", requests.single().episodeId)
        assertEquals("uqload", requests.single().serverName)
    }

    @Test
    fun buildsSameOriginA4slEndpointWithTheExactValueOneFlag() {
        assertEquals(
            "https://4j.qmeh2db.shop/episode/example/?foo=bar&a4sl_media=1",
            Anime4UpWatchParser.mediaEndpoint(
                "https://4j.qmeh2db.shop/episode/example/?foo=bar&a4sl_media=0#autoplay"
            )
        )
        assertNull(Anime4UpWatchParser.mediaEndpoint("https://attacker.example/episode/example/"))
    }

    @Test
    fun normalizesA4slAbsoluteHostRelativeAndPathRelativeTargets() {
        assertEquals(
            "https://4j.qmeh2db.shop/Anime4up-S4/mal/64459/12/sub/",
            Anime4UpWatchParser.normalizeMediaTarget(
                "4j.qmeh2db.shop/Anime4up-S4/mal/64459/12/sub/",
                "https://4j.qmeh2db.shop/episode/example/"
            )
        )
        assertEquals(
            "https://4k.qqv2tio.shop/Anime4up-S1/mal/64459/12/sub/",
            Anime4UpWatchParser.normalizeMediaTarget(
                "https://4k.qqv2tio.shop/Anime4up-S1/mal/64459/12/sub/",
                "https://4k.qqv2tio.shop/episode/example/"
            )
        )
        assertEquals(
            "https://uqload.vc/e/AbCd12345678",
            Anime4UpWatchParser.normalizeMediaTarget("//uqload.vc/e/AbCd12345678", episodeUrl)
        )
        assertEquals(
            "https://animee4up.com/Anime4up-S1/example",
            Anime4UpWatchParser.normalizeMediaTarget("/Anime4up-S1/example", episodeUrl)
        )
        assertNull(Anime4UpWatchParser.normalizeMediaTarget("javascript:alert(1)", episodeUrl))
        assertNull(Anime4UpWatchParser.normalizeMediaTarget("https://user:pass@uqload.vc/e/123", episodeUrl))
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
    fun recognizesCurrentAndLegacyAnime4UpOrigins() {
        assertEquals("https://animee4up.com", Anime4UpSiteUrls.originOf(episodeUrl))
        assertEquals("https://4j.qmeh2db.shop", Anime4UpSiteUrls.originOf("https://4j.qmeh2db.shop/episode/example/"))
        assertEquals("https://w1.anime4up.rest", Anime4UpSiteUrls.originOf("https://w1.anime4up.rest/episode/example/"))
        assertEquals("https://4k.qqv2tio.shop", Anime4UpSiteUrls.originOf("https://4k.qqv2tio.shop/episode/example/"))
        assertEquals(
            "https://4k.qqv2tio.shop/episode/example/?watch=1",
            Anime4UpSiteUrls.rebaseToCurrent("https://animee4up.com/episode/example/?watch=1")
        )
        assertEquals(
            "https://4k.qqv2tio.shop/episode/example/",
            Anime4UpSiteUrls.rebaseToCurrent("http://animee4up.com/episode/example/")
        )
        assertEquals(
            "https://4k.qqv2tio.shop/episode/example/",
            Anime4UpSiteUrls.rebaseToCurrent("https://4j.qmeh2db.shop/episode/example/")
        )
        assertEquals(
            "https://4k.qqv2tio.shop/episode/example/",
            Anime4UpSiteUrls.rebaseToCurrent("https://anime4up.bond/episode/example/")
        )
        assertEquals("https://anime4up.bond", Anime4UpSiteUrls.originOf("https://anime4up.bond/"))
        assertNull(Anime4UpSiteUrls.rebaseToCurrent("https://4d.olu6ivg.shop/wp-content/uploads/image.png"))
        assertNull(Anime4UpSiteUrls.originOf("https://4d.olu6ivg.shop/wp-content/uploads/image.png"))
        assertNull(Anime4UpSiteUrls.originOf("http://4k.qqv2tio.shop/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://unrelated.example/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://4j.qmeh2db.shop.attacker.example/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://4j.qmeh2db.shop:8443/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://user@4j.qmeh2db.shop/episode/example/"))
    }

    @Test
    fun acceptsAFutureHostOnlyWhenItIsReachedFromAVerifiedAnime4UpOrigin() {
        val siteHtml = "<html><title>Anime4Up</title><body>${"x".repeat(900)}</body></html>"

        // The HAR's second asset redirect hop is animee4up.com -> 4k; a page response
        // may enroll the same final origin only when its HTTPS HTML is valid Anime4Up markup.
        assertTrue(
            Anime4UpSiteUrls.canTrustVerifiedPage(
                "https://animee4up.com/episode/example/",
                "https://4k.qqv2tio.shop/episode/example/",
                siteHtml,
            )
        )
        assertTrue(
            Anime4UpSiteUrls.canTrustVerifiedPage(
                "https://4k.qqv2tio.shop/episode/example/",
                "https://4x.future-anime-domain.shop/episode/example/",
                siteHtml,
            )
        )
        assertFalse(
            Anime4UpSiteUrls.canTrustVerifiedPage(
                "https://attacker.example/episode/example/",
                "https://unrelated.example/episode/example/",
                siteHtml,
            )
        )
        assertFalse(
            Anime4UpSiteUrls.canTrustVerifiedPage(
                "https://attacker.example/episode/example/",
                "https://4k.qqv2tio.shop/episode/example/",
                siteHtml,
            )
        )
        assertFalse(
            Anime4UpSiteUrls.canTrustVerifiedPage(
                "https://4k.qqv2tio.shop/episode/example/",
                "http://4x.future-anime-domain.shop/episode/example/",
                siteHtml,
            )
        )
        assertFalse(
            Anime4UpSiteUrls.canTrustVerifiedPage(
                "https://4k.qqv2tio.shop/episode/example/",
                "https://4x.future-anime-domain.shop/episode/example/",
                "<html><title>unrelated</title>${"x".repeat(900)}</html>",
            )
        )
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
