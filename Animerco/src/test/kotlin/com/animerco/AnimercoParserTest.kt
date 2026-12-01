package com.animerco

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimercoParserTest {
    private val baseUrl = "https://jet.animerco.org/"

    @Test
    fun classifiesSupportedPageKinds() {
        assertEquals(AnimercoParser.PageKind.ANIME, AnimercoParser.pageKind("$baseUrl/animes/fool-night/"))
        assertEquals(AnimercoParser.PageKind.SEASON, AnimercoParser.pageKind("$baseUrl/seasons/fool-night-season-1/"))
        assertEquals(AnimercoParser.PageKind.EPISODE, AnimercoParser.pageKind("$baseUrl/episodes/fool-night-episode-12/"))
        assertEquals(AnimercoParser.PageKind.MOVIE, AnimercoParser.pageKind("$baseUrl/movies/bleach/"))
        assertEquals(AnimercoParser.PageKind.UNKNOWN, AnimercoParser.pageKind("$baseUrl/category/action/"))
    }

    @Test
    fun catalogCardsResolvePostersAndIgnoreArchiveLinks() {
        val document = Jsoup.parse(
            """
            <main>
              <a href="/animes/fool-night/" title="Fool Night">
                <img data-src="/images/fool-night.jpg"><h3>Fool Night</h3>
              </a>
              <a href="/movies/bleach-sennen-kessen-hen/">Bleach: Thousand-Year Blood War</a>
              <a href="/animes/">كل الأنميات</a>
            </main>
            """.trimIndent(),
            baseUrl,
        )

        val cards = AnimercoParser.parseCatalogCards(document, baseUrl)

        assertEquals(2, cards.size)
        assertEquals("Fool Night", cards[0].title)
        assertEquals("https://jet.animerco.org/images/fool-night.jpg", cards[0].poster)
        assertEquals(AnimercoParser.PageKind.ANIME, cards[0].kind)
        assertEquals(AnimercoParser.PageKind.MOVIE, cards[1].kind)
    }

    @Test
    fun catalogCardsResolveLazySrcsetAndCssBackgroundPosters() {
        val document = Jsoup.parse(
            """
            <div class="item">
              <a href="/animes/fool-night/">
                <div class="poster" style="background-image: url('/covers/fool-night.jpg')"></div>
                <h3>Fool Night</h3>
              </a>
            </div>
            <div class="item">
              <a href="/animes/dreamland/">
                <img src="/images/placeholder.svg"
                     data-srcset="/covers/dreamland-small.jpg 320w, /covers/dreamland.webp 960w">
                <h3>Dreamland</h3>
              </a>
            </div>
            <div class="item">
              <a href="/animes/placeholder-only/">
                <img src="/images/placeholder.svg">
                <h3>Placeholder Only</h3>
              </a>
            </div>
            """.trimIndent(),
            baseUrl,
        )

        val cards = AnimercoParser.parseCatalogCards(document, baseUrl)

        assertEquals(3, cards.size)
        assertEquals("https://jet.animerco.org/covers/fool-night.jpg", cards[0].poster)
        assertEquals("https://jet.animerco.org/covers/dreamland.webp", cards[1].poster)
        assertNull(cards[2].poster)
    }

    @Test
    fun parsesSeasonAndArabicEpisodeNumbers() {
        val seasonDocument = Jsoup.parse(
            """<a href="/seasons/fool-night-season-1/">Fool Night Season 1</a>""",
            baseUrl,
        )
        val seasons = AnimercoParser.parseSeasonRefs(seasonDocument, baseUrl)
        assertEquals(1, seasons.size)
        assertEquals(1, seasons.single().number)

        val episodeDocument = Jsoup.parse(
            """
            <ul class="episodes-lists">
              <li><a href="/episodes/fool-night-%D8%A7%D9%84%D8%AD%D9%84%D9%82%D8%A9-12/">
                <h3>Fool Night الحلقة ١٢ والأخيرة</h3>
              </a></li>
              <li><a href="/episodes/fool-night-episode-11/"><h3>Episode 11</h3></a></li>
            </ul>
            """.trimIndent(),
            baseUrl,
        )
        val episodes = AnimercoParser.parseEpisodes(episodeDocument, baseUrl, seasons.single().number)
        assertEquals(listOf(11, 12), episodes.map { it.number })
        assertEquals(1, episodes.last().season)
        assertTrue(episodes.last().title.contains("١٢"))
    }

    @Test
    fun removesEpisodeListNavigationAndKeepsEpisodeOneAndTheFullSeason() {
        val firstEpisodeUrl = "/episodes/%d8%a7%d9%86%d9%85%d9%8a-%d8%a8%d9%88%d8%b1%d9%88%d8%aa%d9%88-%d8%a7%d9%84%d8%ad%d9%84%d9%82%d8%a9-1-boruto-naruto-next-generations/"
        val html = buildString {
            append("<a href=\"/episodes/\">قائمة الحلقات</a>")
            append("<ul class=\"episodes-lists\">")
            append("<li><a href=\"/episodes/\">قائمة الحلقات</a></li>")
            append("<li><a href=\"$firstEpisodeUrl\" title=\"قائمة الحلقات\"><img src=\"/covers/boruto.jpg\"></a></li>")
            for (number in 1..293) {
                val episodeUrl = if (number == 1) firstEpisodeUrl else "/episodes/boruto-episode-$number/"
                val title = if (number == 1) "الحلقة 1: بوروتو اوزوماكي!" else "الحلقة $number: بوروتو"
                append("<li><a href=\"$episodeUrl\" title=\"$title\">")
                append("<h3>$title</h3><img data-src=\"/covers/boruto-$number.jpg\"></a></li>")
            }
            append("</ul>")
        }
        val document = Jsoup.parse(html, baseUrl)

        val episodes = AnimercoParser.parseEpisodes(document, baseUrl, 1)

        assertEquals((1..293).toList(), episodes.map { it.number })
        assertEquals("الحلقة 1: بوروتو اوزوماكي!", episodes.first().title)
        assertEquals(1, episodes.first().season)
        assertFalse(episodes.any { it.title.contains("قائمة الحلقات") })
    }

    @Test
    fun followsOnlyNextPagesForTheCurrentSeries() {
        val seasonUrl = "${baseUrl}seasons/fool-night-season-1/"
        val pageOne = Jsoup.parse(
            """<nav class="pagination"><a class="next" href="/seasons/fool-night-season-1/page/2/">التالي</a></nav>""",
            seasonUrl,
        )
        val unrelatedPage = Jsoup.parse(
            """<nav class="pagination"><a class="next" href="/seasons/another-show-season-1/page/2/">التالي</a></nav>""",
            seasonUrl,
        )

        assertEquals(
            "https://jet.animerco.org/seasons/fool-night-season-1/page/2/",
            AnimercoParser.nextPageUrl(pageOne, seasonUrl),
        )
        assertNull(AnimercoParser.nextPageUrl(unrelatedPage, seasonUrl))
    }

    @Test
    fun parsesAllPlayerTabsAndFindsPageNonce() {
        val document = Jsoup.parse(
            """
            <div data-nonce="nonce-123">
              <ul class="server-list">
                <li data-post="357075" data-nume="1" data-type="episode">
                  <a><span class="server">Vidrco</span><span class="quality">1080p</span></a>
                </li>
                <li data-post="357075" data-nume="2" data-type="episode">
                  <a><span class="server">Dood</span></a>
                </li>
              </ul>
            </div>
            """.trimIndent(),
            baseUrl,
        )

        val players = AnimercoParser.parsePlayerOptions(document, "episode")

        assertEquals(2, players.size)
        assertEquals(listOf("1", "2"), players.map { it.number })
        assertEquals(listOf("nonce-123", "nonce-123"), players.map { it.nonce })
        assertEquals(1080, players.first().quality)
    }

    @Test
    fun resolvesSignedPlayerWrappersAndScriptRedirects() {
        val targets = AnimercoParser.parsePlayerTargets(
            """
            <iframe data-src="/jwplayer/outer/"></iframe>
            <script>
              const player = {"file":"https://cdn.example/video/1080.m3u8"};
              setTimeout(() => { window.location.href = 'https://dood.to/e/episode-3'; }, 2000);
            </script>
            """.trimIndent(),
            "https://jet.animerco.org/player/?pnonce=nonce&exp=1&sig=signed",
        )

        assertTrue(targets.contains("https://jet.animerco.org/jwplayer/outer/"))
        assertTrue(targets.contains("https://cdn.example/video/1080.m3u8"))
        assertTrue(targets.contains("https://dood.to/e/episode-3"))
    }

    @Test
    fun parsesDownloadRowsWithoutCollapsingMirrors() {
        val document = Jsoup.parse(
            """
            <table>
              <tr><td>1</td><td>Google Drive</td><td>1080p</td><td>مترجم</td>
                <td><a href="/links/one/?_token=1">تحميل</a></td></tr>
              <tr><td>2</td><td>Mega</td><td>1080p</td><td>مترجم</td>
                <td><a href="/links/two/?_token=2">تحميل</a></td></tr>
            </table>
            """.trimIndent(),
            baseUrl,
        )

        val downloads = AnimercoParser.parseDownloadOptions(document, baseUrl)

        assertEquals(2, downloads.size)
        assertEquals("Google Drive · 1080p · مترجم", downloads[0].label)
        assertEquals(1080, downloads[0].quality)
        assertEquals("https://jet.animerco.org/links/two/?_token=2", downloads[1].url)
    }

    @Test
    fun extractsEmbedAndRedirectTargetsFromResponses() {
        val embed = AnimercoParser.parseEmbedUrl(
            """{"embed":"<iframe src=\"https://player.example/embed/7\"></iframe>"}""",
            baseUrl,
        )
        assertEquals("https://player.example/embed/7", embed)

        val targets = AnimercoParser.parseDownloadTargets(
            """
            <meta http-equiv="refresh" content="0;url=https://files.example/video.mp4">
            <a href="https://drive.google.com/file/d/abc/view">متابعة</a>
            <a href="https://ads.example/tracker">Sponsored</a>
            <a href="/download/signed-id?expires=100&amp;signature=abc">المتابعة</a>
            <script>setTimeout(() => { window.location.href = 'https://cdn.example/final.mp4'; }, 2000);</script>
            """.trimIndent(),
            "https://jet.animerco.org/download/uuid",
        )
        assertTrue(targets.contains("https://files.example/video.mp4"))
        assertTrue(targets.contains("https://drive.google.com/file/d/abc/view"))
        assertFalse(targets.contains("https://ads.example/tracker"))
        assertTrue(targets.contains("https://jet.animerco.org/download/signed-id?expires=100&signature=abc"))
        assertTrue(targets.contains("https://cdn.example/final.mp4"))
        assertNull(AnimercoParser.parseEmbedUrl("", baseUrl))
    }

    @Test
    fun parsesMetadataAndQualityLabels() {
        val document = Jsoup.parse(
            """
            <html><head>
              <meta property="og:title" content="Fool Night - Animerco">
              <meta property="og:image" content="/poster.jpg">
              <meta property="og:description" content="A suspenseful story.">
            </head><body><h1>Fool Night</h1><span itemprop="ratingValue" content="8.4"></span>
              <span class="genre">Mystery</span>
            </body></html>
            """.trimIndent(),
            baseUrl,
        )

        val metadata = AnimercoParser.parseMetadata(document, "fallback")

        assertEquals("Fool Night", metadata.title)
        assertEquals("https://jet.animerco.org/poster.jpg", metadata.poster)
        assertEquals("A suspenseful story.", metadata.plot)
        assertEquals(8.4, metadata.score!!, 0.0)
        assertNotNull(metadata)
        assertEquals(2160, AnimercoParser.qualityFromText("4K UHD"))
        assertEquals(1080, AnimercoParser.qualityFromText("FHD"))
        assertEquals(720, AnimercoParser.qualityFromText("HD"))
    }
}
