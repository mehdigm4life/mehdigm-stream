package com.anime3rb

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Anime3rbParserTest {
    @Test
    fun convertsSetCookieAttributesIntoARequestCookieHeader() {
        val header = "session=abc; Expires=Wed, 21 Oct 2030 07:28:00 GMT; Path=/; HttpOnly, " +
            "cf_clearance=token; Path=/; Secure; SameSite=Lax"

        assertEquals("session=abc; cf_clearance=token", Anime3rbParser.cookieHeaderFromSetCookie(header))
        assertNull(Anime3rbParser.cookieHeaderFromSetCookie("Path=/; HttpOnly"))
    }

    @Test
    fun mergesSetCookieUpdatesWithoutDroppingUnchangedCookies() {
        assertEquals(
            "cf_clearance=keep; anmy_aarb_session=new; XSRF-TOKEN=token",
            Anime3rbParser.mergeCookieHeader(
                "cf_clearance=keep; anmy_aarb_session=old",
                "anmy_aarb_session=new; Path=/; HttpOnly, XSRF-TOKEN=token; Path=/",
            ),
        )
        assertEquals("cf_clearance=keep", Anime3rbParser.mergeCookieHeader("cf_clearance=keep", null))
    }

    @Test
    fun mergesWebViewCookiePairsWithoutDroppingExistingSiteCookies() {
        assertEquals(
            "anmy_aarb_session=existing; cf_clearance=fresh; XSRF-TOKEN=token",
            Anime3rbParser.mergeRequestCookieHeader(
                "anmy_aarb_session=existing; cf_clearance=old",
                "cf_clearance=fresh; XSRF-TOKEN=token",
            ),
        )
    }

    @Test
    fun detectsCloudflareChallengeResponsesButNotOrdinarySiteHtml() {
        assertTrue(Anime3rbParser.isCloudflareChallenge(403, "<html>blocked</html>", "challenge"))
        assertTrue(
            Anime3rbParser.isCloudflareChallenge(
                200,
                "<html><title>Checking your Browser</title><div id='challenge-platform'></div></html>",
            ),
        )
        assertTrue(
            Anime3rbParser.isCloudflareChallenge(
                403,
                "<html><body>Cloudflare error 1020. Ray ID: hidden</body></html>",
            ),
        )
        assertFalse(
            Anime3rbParser.isCloudflareChallenge(
                200,
                "<html><title>Anime3rb</title><footer>Protected by Cloudflare</footer></html>",
            ),
        )
        assertFalse(Anime3rbParser.isCloudflareChallenge(404, "<html>Not found</html>"))
    }

    @Test
    fun buildsSearchPageUrlWithEncodedQuery() {
        assertEquals(
            "https://anime3rb.com/search?q=one+piece",
            Anime3rbParser.searchPageUrl("one piece"),
        )
    }

    @Test
    fun parsesCurrentTitleCardsAndLegacySearchCardsWithoutDuplicates() {
        val html = """
            <section class="titles-list">
              <div class="title-card" data-title="Movie Example">
                <a class="w-full" href="/titles/movie-example">
                  <img data-src="/posters/movie.jpg" alt="Movie Example">
                  <h2 class="title-name">Movie Example</h2>
                  <span class="badge">فيلم</span>
                </a>
                <a class="details" href="/titles/movie-example">التفاصيل</a>
              </div>
              <a class="simple-title-card" href="/titles/legacy-example">
                <img src="/posters/legacy.jpg" alt="Legacy Example">
                <h4>Legacy Example</h4>
              </a>
            </section>
        """.trimIndent()

        val results = Anime3rbParser.parseSearchResults(html)

        assertEquals(2, results.size)
        assertEquals("Movie Example", results[0].title)
        assertEquals("https://anime3rb.com/titles/movie-example", results[0].url)
        assertEquals("https://anime3rb.com/posters/movie.jpg", results[0].posterUrl)
        assertEquals("فيلم", results[0].typeText)
        assertEquals("Legacy Example", results[1].title)
        assertEquals("https://anime3rb.com/titles/legacy-example", results[1].url)
    }

    @Test
    fun extractsSearchResultsHtmlFromLivewireResponse() {
        val html = "<div class='titles-list'>result</div>"
        val json = """
            {"components":[{"effects":{"html":"$html"}}]}
        """.trimIndent()

        assertEquals(html, Anime3rbParser.extractLivewireHtml(json))
        assertNull(Anime3rbParser.extractLivewireHtml("not-json"))
    }

    @Test
    fun playbackRequestsUseAQueryFreeRefererAndDoNotLeakAnime3rbCookiesToVid3rb() {
        val playerUrl = "https://video.vid3rb.com/player/episode-9?token=secret&expires=100"
        assertEquals("https://video.vid3rb.com/player/episode-9", Anime3rbParser.safeReferer(playerUrl))

        val videoHeaders = Anime3rbParser.mediaRequestHeaders(
            "https://video.vid3rb.com/video/episode-9?token=secret&expires=100",
            playerUrl,
            "Test Agent",
            "anmy_aarb_session=private",
        )
        assertEquals("Test Agent", videoHeaders["User-Agent"])
        assertEquals("https://video.vid3rb.com/player/episode-9", videoHeaders["Referer"])
        assertEquals("https://video.vid3rb.com", videoHeaders["Origin"])
        assertFalse(videoHeaders.containsKey("Cookie"))

        val siteHeaders = Anime3rbParser.mediaRequestHeaders(
            "https://anime3rb.com/video/episode-9.mp4",
            "https://anime3rb.com/episode/demo/9",
            "Test Agent",
            "anmy_aarb_session=private",
        )
        assertEquals("anmy_aarb_session=private", siteHeaders["Cookie"])
    }

    @Test
    fun rejectsDownloadAndContentPagesAsPlayerPagesButKeepsVid3rbPlayer() {
        assertTrue(Anime3rbParser.isPlayerPageCandidate("https://video.vid3rb.com/player/episode-9?token=x"))
        assertTrue(Anime3rbParser.isPlayerPageCandidate("https://anime3rb.com/embed/episode-9?signature=x"))
        assertFalse(Anime3rbParser.isPlayerPageCandidate("https://anime3rb.com/download/file?signature=x"))
        assertFalse(Anime3rbParser.isPlayerPageCandidate("https://anime3rb.com/episode/demo/9"))
        assertFalse(Anime3rbParser.isPlayerPageCandidate("https://video.vid3rb.com/video/episode-9?token=x"))
        assertTrue(Anime3rbParser.isDirectMediaUrl("https://video.vid3rb.com/video/episode-9?token=x&expires=100"))
        assertFalse(Anime3rbParser.isDirectMediaUrl("https://video.vid3rb.com/video/episode-9"))
        assertTrue(Anime3rbParser.isDownloadUrl("https://anime3rb.com/download/file?signature=x"))
    }

    @Test
    fun parsesCurrentAnime3rbSeriesAndMovieRouteShapes() {
        val seriesUrl = "https://anime3rb.com/titles/tensei-kizoku-kantei-skill-de-nariagaru-3rd-season"
        val seriesDoc = Jsoup.parse(
            """
            <h1>Tensei Kizoku, Kantei Skill de Nariagaru 3rd Season (مسلسل)</h1>
            <a class="video-card" href="/episode/tensei-kizoku-kantei-skill-de-nariagaru-3rd-season/10">الحلقة 10</a>
            <a class="video-card" href="/episode/tensei-kizoku-kantei-skill-de-nariagaru-3rd-season/9">الحلقة 9</a>
            """.trimIndent(),
            seriesUrl,
        )
        val seriesEpisodes = Anime3rbParser.parseEpisodes(seriesDoc, seriesUrl)
        assertEquals(listOf(9, 10), seriesEpisodes.map { it.number })
        assertFalse(Anime3rbParser.isMovie("Tensei Kizoku, Kantei Skill de Nariagaru 3rd Season", "مسلسل", seriesUrl))

        val movieUrl = "https://anime3rb.com/titles/mononoke-movie-3-hebigami"
        val movieDoc = Jsoup.parse(
            """
            <h1>Mononoke Movie 3: Hebigami (فيلم)</h1>
            <a class="video-card" href="/episode/mononoke-movie-3-hebigami/1">الحلقة 1</a>
            """.trimIndent(),
            movieUrl,
        )
        assertEquals(1, Anime3rbParser.parseEpisodes(movieDoc, movieUrl).single().number)
        assertTrue(Anime3rbParser.isMovie("Mononoke Movie 3: Hebigami", "فيلم", movieUrl))
    }

    @Test
    fun normalizesAndValidatesAbsoluteUrls() {
        assertEquals(
            "https://anime3rb.com/episode/one?x=1&y=2",
            Anime3rbParser.absoluteUrl("/episode/one?x=1&amp;y=2", "https://anime3rb.com/anime/demo"),
        )
        assertEquals(
            "https://cdn.example/player/one",
            Anime3rbParser.absoluteUrl("//cdn.example/player/one"),
        )
        assertNull(Anime3rbParser.absoluteUrl("javascript:alert(1)"))
        assertNull(Anime3rbParser.absoluteUrl("data:text/plain,unsafe"))
    }

    @Test
    fun parsesAndSortsEpisodeLinksAcrossRenamedContainers() {
        val document = Jsoup.parse(
            """
            <div class="videos-container">
              <a class="video-card" href="/episode/12">
                <img data-src="/posters/episode-12.jpg">
                <div class="video-data"><span>الحلقة ١٢</span><span>عنوان الحلقة 12</span></div>
              </a>
              <a class="video-card" href="/episode/1">
                <img src="/posters/episode-1.jpg">
                <div class="video-metadata"><span>الحلقة 1</span><span>عنوان الحلقة 1</span></div>
              </a>
            </div>
            <div class="videos-list">
              <a class="video-card" href="/episode/12">
                <div class="video-metadata"><span>الحلقة 12</span><span>نسخة مكررة</span></div>
              </a>
            </div>
            <a href="/about">رابط ليس حلقة</a>
            """.trimIndent(),
            "https://anime3rb.com/anime/demo",
        )

        val episodes = Anime3rbParser.parseEpisodes(document, "https://anime3rb.com/anime/demo")

        assertEquals(listOf(1, 12), episodes.map { it.number })
        assertEquals(listOf("عنوان الحلقة 1", "عنوان الحلقة 12"), episodes.map { it.name })
        assertEquals("https://anime3rb.com/posters/episode-12.jpg", episodes.last().posterUrl)
        assertEquals(
            listOf("https://anime3rb.com/episode/1", "https://anime3rb.com/episode/12"),
            episodes.map { it.url },
        )
    }

    @Test
    fun extractsEveryPlayerUrlAndDeduplicatesEncodedAliases() {
        val html = """
            <script>
              window.state = {
                "video_url": "https:\/\/video.vid3rb.com\/player\/episode-1?x=1&amp;y=2",
                "embedUrl": "https://cdn.example/embed/alternate"
              };
            </script>
            <iframe src="//video.vid3rb.com/player/episode-1?x=1&amp;y=2"></iframe>
            <div data-source="https://mirror.example/player/episode-1"></div>
        """.trimIndent()

        val candidates = Anime3rbParser.extractPlayerCandidates(html, "https://anime3rb.com/watch/one")

        assertEquals(
            listOf(
                "https://video.vid3rb.com/player/episode-1?x=1&y=2",
                "https://cdn.example/embed/alternate",
                "https://mirror.example/player/episode-1",
            ),
            candidates,
        )
    }

    @Test
    fun extractsEveryQualityAndFlagsPremiumSources() {
        val player = """
            <script>
              var video_sources = [
                {"src":"https://files-4.vid3rb.com/v/720p.mp4?token=a&amp;expires=b","label":"720p","type":"video/mp4"},
                {"src":"https://cdn.example/master.m3u8","label":"1080p","type":"application/x-mpegURL"},
                {"src":"https://cdn.example/premium.mp4","label":"1080p Premium","premium":true}
              ];
            </script>
        """.trimIndent()

        val sources = Anime3rbParser.extractPlayerSources(player, "https://video.vid3rb.com/player/one")

        assertEquals(3, sources.size)
        assertEquals("https://files-4.vid3rb.com/v/720p.mp4?token=a&expires=b", sources[0].url)
        assertEquals("720p", sources[0].label)
        assertEquals(Anime3rbMediaKind.VIDEO, Anime3rbParser.mediaKind(sources[0].url, sources[0].mimeType))
        assertEquals(Anime3rbMediaKind.M3U8, Anime3rbParser.mediaKind(sources[1].url, sources[1].mimeType))
        assertTrue(sources[2].premium)
    }

    @Test
    fun parsesLegacySingleQuotedVideoArrays() {
        val player = """
            <script>
              var videos = [
                { src: 'https://files-4.vid3rb.com/v/480p.mp4?token=one', type: 'video/mp4', label: '480p' },
                { src: 'https://files-5.vid3rb.com/v/360p.mp4?token=two', type: 'video/mp4', label: '360p' }
              ];
            </script>
        """.trimIndent()

        val sources = Anime3rbParser.extractPlayerSources(player, "https://video.vid3rb.com/player/one")

        assertEquals(2, sources.size)
        assertEquals(listOf("480p", "360p"), sources.map { it.label })
        assertEquals(
            listOf(
                "https://files-4.vid3rb.com/v/480p.mp4?token=one",
                "https://files-5.vid3rb.com/v/360p.mp4?token=two",
            ),
            sources.map { it.url },
        )
    }

    @Test
    fun returnsSignedDownloadsForEachQualityAndRejectsExternalLookalikes() {
        val html = """
            <a href="/download/episode-a?expires=1&amp;signature=abc">تحميل [1080p]</a>
            <a href="https://www.anime3rb.com/download/episode-b?expires=2&amp;signature=def"><span>720p</span></a>
            <a href="https://evil.example/download/episode-c?signature=bad">تحميل 4K</a>
        """.trimIndent()

        val downloads = Anime3rbParser.extractDownloads(html, "https://anime3rb.com/watch/episode-1")

        assertEquals(2, downloads.size)
        assertEquals(
            listOf(
                "https://anime3rb.com/download/episode-a?expires=1&signature=abc",
                "https://www.anime3rb.com/download/episode-b?expires=2&signature=def",
            ),
            downloads.map { it.url },
        )
        assertEquals(listOf("1080p", "720p"), downloads.map { it.label })
    }

    @Test
    fun detectsMoviePagesAndRecognizesAdaptiveMediaTypesAndQualities() {
        assertTrue(Anime3rbParser.isMovie("اسم العمل", "فيلم", "https://anime3rb.com/film/demo"))
        assertFalse(Anime3rbParser.isMovie("مسلسل حديث", "أنمي", "https://anime3rb.com/anime/demo"))
        assertEquals(Anime3rbMediaKind.DASH, Anime3rbParser.mediaKind("https://cdn.example/stream.mpd"))
        assertEquals(Anime3rbMediaKind.M3U8, Anime3rbParser.mediaKind("https://cdn.example/stream", "application/vnd.apple.mpegurl"))
        assertEquals(2160, Anime3rbParser.qualityHeight("4K", "https://cdn.example/video"))
        assertEquals(1080, Anime3rbParser.qualityHeight("FHD", "https://cdn.example/video"))
        assertEquals(720, Anime3rbParser.qualityHeight("HD", "https://cdn.example/video"))
        assertEquals(480, Anime3rbParser.qualityHeight("480p", "https://cdn.example/video"))
        assertNull(Anime3rbParser.qualityHeight("unknown", "https://cdn.example/video"))
    }
}
