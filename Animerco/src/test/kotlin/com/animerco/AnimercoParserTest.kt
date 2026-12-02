package com.animerco

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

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
    fun catalogCardsIgnoreSectionAndPaginationLinks() {
        val document = Jsoup.parse(
            """
            <main>
              <section class="latest-episodes">
                <a href="/episodes/fool-night-episode-12/" title="Fool Night Episode 12">
                  <img data-src="/covers/fool-night-12.jpg"><h3>Fool Night Episode 12</h3>
                </a>
                <nav class="pagination">
                  <a class="page-numbers" href="/episodes/page/2/">2</a>
                  <a class="page-numbers" href="/episodes/page/3/">3</a>
                  <a href="/episodes/4/" title="4">4</a>
                </nav>
                <a href="/episodes/5/" title="5">5</a>
              </section>
              <section class="anime-catalog">
                <a href="/animes/fool-night/" title="Fool Night">
                  <img data-src="/covers/fool-night.jpg"><h3>Fool Night</h3>
                </a>
                <a href="/animes/page/4/" title="4"><h3>4</h3></a>
                <a href="/animes/category/action/" title="Action category"><h3>Action category</h3></a>
                <a href="/animes/" title="All anime"><h3>All anime</h3></a>
              </section>
              <section class="movie-catalog">
                <a href="/movies/example-film/" title="Example Film">
                  <img data-src="/covers/example-film.jpg"><h3>Example Film</h3>
                </a>
                <a class="page-numbers" href="/movies/page/2/">2</a>
                <a href="/movies/genre/animation/" title="Animation category"><h3>Animation category</h3></a>
              </section>
            </main>
            """.trimIndent(),
            baseUrl,
        )

        val cards = AnimercoParser.parseCatalogCards(document, baseUrl)

        assertEquals(
            listOf("Fool Night Episode 12", "Fool Night", "Example Film"),
            cards.map { it.title },
        )
        assertEquals(
            listOf(
                AnimercoParser.PageKind.EPISODE,
                AnimercoParser.PageKind.ANIME,
                AnimercoParser.PageKind.MOVIE,
            ),
            cards.map { it.kind },
        )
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
    fun seasonEpisodeListExcludesOtherSeriesAndSeasonsAndUsesTheCardThumbnail() {
        val seasonUrl = "${baseUrl}seasons/shingeki-no-kyojin-season-1/"
        val document = Jsoup.parse(
            """
            <main>
              <ul class="episodes-lists">
                <li class="episode">
                  <a href="/episodes/shingeki-no-kyojin-episode-5/"
                     data-url="/covers/wrong-linked-image.jpg"><h3>الحلقة 5</h3></a>
                  <div class="poster"><img data-src="/covers/shingeki-episode-5.jpg"></div>
                </li>
                <li class="episode">
                  <a href="/episodes/shingeki-no-kyojin-episode-6/"><h3>الحلقة 6</h3></a>
                  <div class="poster"><img data-original="/covers/shingeki-episode-6.jpg"></div>
                </li>
                <li class="episode">
                  <a href="/episodes/shingeki-no-kyojin-episode-8/"><h3>الحلقة 8</h3></a>
                  <div class="poster" style="background-image: url('/covers/shingeki-episode-8.jpg')"></div>
                </li>
                <li class="episode">
                  <a href="/episodes/shingeki-no-kyojin-season-2-episode-1/">
                    <h3>الموسم 2 الحلقة 1</h3>
                  </a>
                  <img src="/covers/other-season.jpg">
                </li>
                <li class="episode">
                  <a href="/episodes/another-anime-episode-3/"><h3>الحلقة 3</h3></a>
                  <img src="/covers/other-series.jpg">
                </li>
                <li class="episode">
                  <a href="/episodes/shingeki-no-kyojin-special/"><h3>Special</h3></a>
                  <img src="/covers/not-numbered.jpg">
                </li>
              </ul>
              <aside class="related">
                <a href="/episodes/shingeki-no-kyojin-episode-99/"><h3>الحلقة 99</h3></a>
              </aside>
            </main>
            """.trimIndent(),
            seasonUrl,
        )

        val episodes = AnimercoParser.parseEpisodes(document, seasonUrl, 1)

        assertEquals(listOf(5, 6, 8), episodes.map { it.number })
        assertEquals(listOf("الحلقة 5", "الحلقة 6", "الحلقة 8"), episodes.map { it.title })
        assertEquals(
            listOf(
                "https://jet.animerco.org/covers/shingeki-episode-5.jpg",
                "https://jet.animerco.org/covers/shingeki-episode-6.jpg",
                "https://jet.animerco.org/covers/shingeki-episode-8.jpg",
            ),
            episodes.map { it.poster },
        )
    }

    @Test
    fun parsesAnimercoSeasonListAndLazyPosterOnEpisodeAnchor() {
        val seasonUrl = "${baseUrl}seasons/shingeki-no-kyojin-season-1/"
        val posterNames = listOf(
            "4Ucsb3p1dedDCjcFtnY25txxRpA",
            "3l0CkbEdnBeYvpEm9nSVIQXs237",
            "6oanyZQ4OdHIeuQuJuSkq2pkIaB",
            "jsrRlhhfWbpMgqCHjgGUNamPbnC",
            "o1HKzfQjNqJHKuGuTwA3nbX1leU",
            "m7Yzfqhvv3SAwiLwI0iWtj8px9v",
            "z2QHfSCLIO7PuVnI8hcVUAGgaJl",
            "w7URwYFNTSqQhqtgoTZk3wUu1TA",
            "wnZ2XNmROpeYIdNVnQ7zz1Gsx5M",
            "iM0ZnpWE0pzZdNh2dDF5f0O6jK1",
            "4Y8Xl6JQBUyYWd5hNWbgxlvB2yL",
            "cBtdJdd921et4kxndc3neeCjKja",
            "29704CwCHFPQvbjFJJmhMM6m0uG",
            "i5LwCRuHRuQxPVJPbOAIIkRKiQo",
            "zoXVaoSqxlXpUoq5g5opNCTGUSB",
            "imyHAoRf7yeVMal0UCvmSQulovr",
            "biJWsiI2CzKxWlLJqyPPGj9Krbq",
            "qytiWM8NAn3EzdLaoigJTJgLuD5",
            "1Uxxm7lpMdHOQ8ebTdfCGQYBL5d",
            "c7QdL0rYuiRmINbxK6UksUP8mGB",
            "eN3cAd2hKITV7ZswnTjqHFMkVnV",
            "zvgLwsXPh2WMAfIQOyFhNUAhyx0",
            "sbCqrEPFm6n012E3NZcgODsHy9",
            "36TL36zTiN4GnYuBgqCPfHjsrWE",
            "2euk86Y2huYGUHuuAAczyLydNWE",
        )
        val document = Jsoup.parse(
            buildString {
                append("<ul class=\"episodes-lists\" id=\"filter\">")
                for (number in 1..25) {
                    val episodeSuffix = if (number == 25) "-والاخيرة" else ""
                    val episodeTitle = if (number == 25) "الحلقة 25 والاخيرة" else "الحلقة $number"
                    val episodeUrl = "/episodes/shingeki-no-kyojin-الحلقة-$number$episodeSuffix/"
                    val posterUrl = "/wp-content/uploads/2023/10/${posterNames[number - 1]}-300x170.jpg"
                    append(
                        """
                        <li data-number="$number">
                          <a class="image lazyactive" href="$episodeUrl" title="$episodeTitle" data-src="$posterUrl"></a>
                          <a class="title" href="$episodeUrl"><h3><span>$episodeTitle</span> Shingeki no Kyojin</h3></a>
                          <a class="read-btn tooltip-start" href="$episodeUrl" title="$episodeTitle"></a>
                        </li>
                        """.trimIndent(),
                    )
                }
                append("</ul>")
            },
            seasonUrl,
        )

        val episodes = AnimercoParser.parseEpisodes(document, seasonUrl, 1)

        assertEquals((1..25).toList(), episodes.map { it.number })
        assertEquals(
            (1..25).map { if (it == 25) "الحلقة 25 والاخيرة" else "الحلقة $it" },
            episodes.map { it.title },
        )
        assertEquals(
            posterNames.map { "${baseUrl}wp-content/uploads/2023/10/$it-300x170.jpg" },
            episodes.map { it.poster },
        )
    }

    @Test
    fun episodeFallbackStaysInsideMainCardMarkupAndSkipsUnnumberedLinks() {
        val seasonUrl = "${baseUrl}seasons/shingeki-no-kyojin-season-1/"
        val document = Jsoup.parse(
            """
            <main>
              <article class="episode-card">
                <a href="/episodes/shingeki-no-kyojin-episode-7/"><h3>Episode 7</h3></a>
              </article>
              <article class="episode-card">
                <a href="/episodes/shingeki-no-kyojin-special/"><h3>Special</h3></a>
              </article>
            </main>
            <aside class="related">
              <a href="/episodes/shingeki-no-kyojin-episode-99/"><h3>Episode 99</h3></a>
            </aside>
            """.trimIndent(),
            seasonUrl,
        )

        val episodes = AnimercoParser.parseEpisodes(document, seasonUrl, 1)

        assertEquals(listOf(7), episodes.map { it.number })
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
    fun findsDynamicServerTabsOutsideLegacySelectors() {
        val document = Jsoup.parse(
            """
            <html><body class="single-episode">
              <script>var playerSettings = {post_id: 73125, security: 'nonce-live'};</script>
              <div id="player"><iframe src="https://sfastwish.com/e/default"></iframe></div>
              <div class="custom-player-switcher">
                <button data-nume="1">Google FHD</button>
                <button data-nume="2">Mega FHD</button>
                <button data-nume="3">Sfastwish FHD</button>
                <button data-nume="4">Mp4upload FHD</button>
              </div>
            </body></html>
            """.trimIndent(),
            baseUrl,
        )

        val tabs = AnimercoParser.parsePlayerOptions(document, "tv")
            .filter { it.number.isNotBlank() }

        assertEquals(listOf("Google FHD", "Mega FHD", "Sfastwish FHD", "Mp4upload FHD"), tabs.map { it.name })
        assertEquals(listOf("1", "2", "3", "4"), tabs.map { it.number })
        assertTrue(tabs.all { it.postId == "73125" })
        assertTrue(tabs.all { it.nonce == "nonce-live" })
        assertTrue(tabs.all { it.directUrl == null })
    }

    @Test
    fun readsServerNumberFromInlinePlayerHandler() {
        val document = Jsoup.parse(
            """
            <html><body class="single-episode">
              <script>var playerSettings = {post_id: 73125, security: 'nonce-live'};</script>
              <div class="server-tabs">
                <button onclick="loadPlayer({nume: 2})">Mega FHD</button>
              </div>
            </body></html>
            """.trimIndent(),
            baseUrl,
        )

        val option = AnimercoParser.parsePlayerOptions(document, "tv").single()

        assertEquals("73125", option.postId)
        assertEquals("2", option.number)
        assertEquals("nonce-live", option.nonce)
        assertEquals("Mega FHD", option.name)
    }

    @Test
    fun inheritsDooPlayAjaxMetadataFromPlayerContainerAndReadsDataLink() {
        val document = Jsoup.parse(
            """
            <div id="playeroptions" data-post="73125" data-type="episode" data-nonce="nonce-from-container">
              <ul class="server-list">
                <li data-nume="3">
                  <a href="#" data-link="/player/?server=mega">
                    <span class="server">Mega</span><span class="quality">FHD</span>
                  </a>
                </li>
              </ul>
            </div>
            """.trimIndent(),
            baseUrl,
        )

        val option = AnimercoParser.parsePlayerOptions(document, "tv").single()

        assertEquals("73125", option.postId)
        assertEquals("3", option.number)
        assertEquals("tv", option.type)
        assertEquals("nonce-from-container", option.nonce)
        assertEquals("https://jet.animerco.org/player/?server=mega", option.directUrl)
        assertEquals("Mega", option.name)
        assertEquals(1080, option.quality)
    }

    @Test
    fun readsSignedEmbedUrlDirectlyFromPlayerTabs() {
        val document = Jsoup.parse(
            """
            <ul class="server-list">
              <li><a class="option" data-post="353623" data-nume="1" data-type="tv"
                     data-embed-url="https://jet.animerco.org/player/26534793?e=1796162400&amp;t=signed-token">
                <span class="server">Vidrco</span>
              </a></li>
            </ul>
            """.trimIndent(),
            baseUrl,
        )

        val option = AnimercoParser.parsePlayerOptions(document, "episode").single()

        assertEquals(
            "https://jet.animerco.org/player/26534793?e=1796162400&t=signed-token",
            option.directUrl,
        )
        assertEquals("1", option.number)
    }

    @Test
    fun parsesAnimercoEpisodeServerTabsWithSignedPlayerAndAjaxFallbackMetadata() {
        val serverNames = listOf("google FHD", "mega FHD", "sfastwish FHD", "mp4upload FHD")
        val document = Jsoup.parse(
            buildString {
                append("<div class=\"player-options servers\"><ul class=\"server-list\">")
                serverNames.forEachIndexed { index, name ->
                    val number = index + 1
                    append(
                        """
                        <li><a class="btn small option"
                          data-embed-exp="fixture-expiry"
                          data-embed-url="/player/server-$number?exp=1&amp;pnonce=fixture&amp;sig=fixture"
                          data-nonce="fixture-nonce" data-post="12345" data-nume="$number" data-type="tv">
                          <span class="server">$name</span>
                        </a></li>
                        """.trimIndent(),
                    )
                }
                append("</ul></div>")
            },
            "${baseUrl}episodes/shingeki-no-kyojin-الحلقة-1/",
        )

        val players = AnimercoParser.parsePlayerOptions(document, "tv")

        assertEquals(serverNames, players.map { it.name })
        assertEquals((1..4).map { it.toString() }, players.map { it.number })
        assertTrue(players.all { it.postId == "12345" && it.type == "tv" && it.nonce == "fixture-nonce" })
        assertTrue(players.all { it.directUrl?.startsWith("${baseUrl}player/server-") == true })
        assertTrue(players.all { it.directUrl?.contains("pnonce=fixture&sig=fixture") == true })
    }

    @Test
    fun findsNestedEmbedUrlsOnDooPlayListItemsWithoutPostAttributes() {
        val document = Jsoup.parse(
            """
            <div id="playeroptions">
              <li class="dooplay_player_option">
                <a data-embed-url="https://vidmoly.biz/embed-example.html">
                  <span class="server">VidMoly</span><span class="quality">FHD</span>
                </a>
              </li>
            </div>
            """.trimIndent(),
            baseUrl,
        )

        val option = AnimercoParser.parsePlayerOptions(document, "tv").single()

        assertEquals("https://vidmoly.biz/embed-example.html", option.directUrl)
        assertEquals("tv", option.type)
        assertEquals("VidMoly", option.name)
        assertEquals(1080, option.quality)
    }

    @Test
    fun discoversInlineIframeInsideKnownPlayerContainer() {
        val document = Jsoup.parse(
            """
            <div id="player"><iframe data-src="https://uqload.vc/e/inline-server"></iframe></div>
            <iframe src="https://ads.example/not-a-player"></iframe>
            """.trimIndent(),
            baseUrl,
        )

        val targets = AnimercoParser.parseInlinePlayerTargets(document, baseUrl)

        assertEquals(listOf("https://uqload.vc/e/inline-server"), targets.map { it.url })
    }

    @Test
    fun parsesAllMiraiQualityVariantsFromTheVidrcoPlayer() {
        val html = """
            <video id="mirai-video" src="https://video.vidrco.com/video/720?token=middle&amp;expires=123"></video>
            <mirai-quality-group data-variants='[
              {&quot;file&quot;:&quot;https://video.vidrco.com/video/1080?token=high&amp;expires=123&quot;,&quot;label&quot;:&quot;1080p&quot;},
              {&quot;file&quot;:&quot;https://video.vidrco.com/video/720?token=middle&amp;expires=123&quot;,&quot;label&quot;:&quot;720p&quot;},
              {&quot;file&quot;:&quot;https://video.vidrco.com/video/480?token=low&amp;expires=123&quot;,&quot;label&quot;:&quot;480p&quot;}
            ]'></mirai-quality-group>
        """.trimIndent()

        val targets = AnimercoParser.parsePlayerTargetDetails(html, "https://jet.animerco.org/player/uuid")

        assertEquals(3, targets.size)
        assertEquals(listOf(1080, 720, 480), targets.map { it.quality })
        assertEquals(listOf("1080p", "720p", "480p"), targets.map { it.qualityLabel })
        assertTrue(targets.all { it.url.startsWith("https://video.vidrco.com/video/") })
    }

    @Test
    fun keepsMegaEmbedKeyWhenUnwrappingAnimercoPlayerPage() {
        val targets = AnimercoParser.parsePlayerTargetDetails(
            """<iframe src="https://mega.nz/embed/test-file#test-key-fixture"></iframe>""",
            "https://jet.animerco.org/player/",
        )

        assertEquals(listOf("https://mega.nz/embed/test-file#test-key-fixture"), targets.map { it.url })
    }

    @Test
    fun extractsJavaScriptStreamUrlsFromCapturedEmbedProviders() {
        val targets = AnimercoParser.parsePlayerTargets(
            """
            <script>
              player.src({ type: "video/mp4", src: "https://a3.mp4upload.com:183/d/signed/video.mp4" });
              jwplayer("player").setup({ file: "https://prx.vmpx.online/hls/master.m3u8?token=stream" });
              jwplayer("upload").setup({ file: "https://vidcache.net:8161/signed/video.mp4" });
            </script>
            """.trimIndent(),
            "https://www.mp4upload.com/embed-file.html",
        )

        assertTrue(targets.contains("https://a3.mp4upload.com:183/d/signed/video.mp4"))
        assertTrue(targets.contains("https://prx.vmpx.online/hls/master.m3u8?token=stream"))
        assertTrue(targets.contains("https://vidcache.net:8161/signed/video.mp4"))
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
              <tr><td>3</td><td>Mp4Upload</td><td>1080p</td><td>مترجم</td>
                <td><a data-link="/links/three/">تحميل</a></td></tr>
            </table>
            """.trimIndent(),
            baseUrl,
        )

        val downloads = AnimercoParser.parseDownloadOptions(document, baseUrl)

        assertEquals(3, downloads.size)
        assertEquals("Google Drive · 1080p · مترجم", downloads[0].label)
        assertEquals(1080, downloads[0].quality)
        assertEquals("https://jet.animerco.org/links/two/?_token=2", downloads[1].url)
        assertEquals("Mp4Upload · 1080p · مترجم", downloads[2].label)
        assertEquals("https://jet.animerco.org/links/three/", downloads[2].url)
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
    fun decodesAnimercoCountdownDataSafeTarget() {
        val target = "https://www.mediafire.com/file/example123/episode.mp4/file"
        val dataSafe = Base64.getEncoder().encodeToString(target.reversed().toByteArray(Charsets.UTF_8))
        val html = """
            <span id="counter">3</span>
            <a id="link" href="#" data-safe="$dataSafe">المتابعة</a>
        """.trimIndent()

        val targets = AnimercoParser.parseDownloadTargets(html, "https://jet.animerco.org/links/example/")

        assertEquals(listOf(target), targets)
    }

    @Test
    fun decodesCountdownDataSafeMegaFileTargetForTheMegaResolver() {
        val keyToken = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32) { index -> (index + 1).toByte() })
        val target = "https://mega.nz/file/fixtureMega2#$keyToken"
        val dataSafe = Base64.getEncoder().encodeToString(target.reversed().toByteArray(Charsets.UTF_8))
        val html = """
            <span id="counter">3</span>
            <a id="link" href="#" data-safe="$dataSafe">المتابعة</a>
        """.trimIndent()

        val targets = AnimercoParser.parseDownloadTargets(html, "https://jet.animerco.org/links/example/")

        assertEquals(listOf(target), targets)
        assertTrue(AnimercoMegaServer.isMegaEmbedUrl(targets.single()))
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
