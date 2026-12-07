package com.anime4up

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Anime4UpWatchParserTest {
    private val episodeUrl = "https://4k.qqv2tio.shop/episode/fool-night-12/"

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
        assertTrue(candidates.any { it.url == "https://4k.qqv2tio.shop/Anime4up-S2/episode-12" })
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
    fun buildsSameOriginA4slEndpointWithTheExactBareFlag() {
        assertEquals(
            "https://4k.qqv2tio.shop/episode/example/?foo=bar&a4sl_media",
            Anime4UpWatchParser.mediaEndpoint(
                "https://4k.qqv2tio.shop/episode/example/?foo=bar&a4sl_media=0#autoplay"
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
            "https://uqload.vc/e/AbCd12345678",
            Anime4UpWatchParser.normalizeMediaTarget("//uqload.vc/e/AbCd12345678", episodeUrl)
        )
        assertEquals(
            "https://4k.qqv2tio.shop/Anime4up-S1/example",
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
    fun recognizesOnlyKnownAnime4UpOrigins() {
        assertEquals("https://4k.qqv2tio.shop", Anime4UpSiteUrls.originOf(episodeUrl))
        assertEquals("https://animee4up.com", Anime4UpSiteUrls.originOf("https://animee4up.com/episode/example/"))
        assertEquals("https://4j.qmeh2db.shop", Anime4UpSiteUrls.originOf("https://4j.qmeh2db.shop/episode/example/"))
        assertEquals("https://w1.anime4up.rest", Anime4UpSiteUrls.originOf("https://w1.anime4up.rest/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://unrelated.example/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://4j.qmeh2db.shop.attacker.example/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://4j.qmeh2db.shop:8443/episode/example/"))
        assertNull(Anime4UpSiteUrls.originOf("https://user@4j.qmeh2db.shop/episode/example/"))
    }

    @Test
    fun extractsTheOfficialCurrentHostFromTheRedirectPortalHomeLink() {
        val html = """
            <div class="home-site-btn-container">
              <a href="https://4k.qqv2tio.shop/" title="انمي فور اب"><img src="/assets/img/EYT.png"></a>
            </div>
            <div class="main-categories-list">
              <a href="https://w1.anime4up.rest/" class="home">الرئيسية</a>
              <a href="https://4k.qqv2tio.shop/" title="الصفحة الرئيسية">الصفحة الرئيسية</a>
            </div>
        """.trimIndent()

        val currentOrigin = Anime4UpRedirectResolver.mainOriginFrom(
            Jsoup.parse(html, "https://anime4up.bond/")
        )

        assertEquals("https://4k.qqv2tio.shop", currentOrigin)
    }

    @Test
    fun acceptsAndRewritesOnlyAValidatedDiscoveredHttpsOrigin() {
        val newOrigin = Anime4UpSiteUrls.rememberDiscoveredMainOrigin("https://fresh-anime-host.example/")

        assertEquals("https://fresh-anime-host.example", newOrigin)
        assertEquals(
            "https://fresh-anime-host.example/episode/example/?q=one#part",
            Anime4UpSiteUrls.rewriteToMainOrigin(
                "https://4k.qqv2tio.shop/episode/example/?q=one#part",
                newOrigin
            )
        )
        assertNull(
            Anime4UpSiteUrls.rewriteToMainOrigin(
                "https://w1.anime4up.rest/episode/example/",
                newOrigin
            )
        )
        assertEquals(
            "https://fresh-anime-host.example/episode/example/",
            Anime4UpSiteUrls.rewriteKnownSiteUrl(
                "https://w1.anime4up.rest/episode/example/",
                newOrigin
            )
        )
        assertEquals(
            "https://fresh-anime-host.example",
            Anime4UpSiteUrls.originOf("https://fresh-anime-host.example/episode/example/")
        )
        assertNull(Anime4UpSiteUrls.originOf("http://fresh-anime-host.example/episode/example/"))
        assertNull(Anime4UpSiteUrls.rememberDiscoveredMainOrigin("https://user@untrusted.example/"))
        assertNull(Anime4UpSiteUrls.rememberDiscoveredMainOrigin("https://fresh-anime-host.example:8443/"))
        assertNull(Anime4UpSiteUrls.rememberDiscoveredMainOrigin("http://fresh-anime-host.example/"))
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
