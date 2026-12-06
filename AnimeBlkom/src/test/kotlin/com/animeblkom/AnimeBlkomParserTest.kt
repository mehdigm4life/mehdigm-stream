package com.animeblkom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeBlkomParserTest {
    @Test
    fun buildsSearchAndCatalogUrlsWithPageNumbers() {
        assertEquals(
            "https://blkom.com/search?query=One+Piece&page=2",
            AnimeBlkomParser.searchUrl("  One Piece  ", page = 2),
        )
        assertEquals(
            "https://blkom.com/movie-list?page=3",
            AnimeBlkomParser.catalogUrl("/movie-list/", page = 3),
        )
        assertEquals(
            "https://blkom.com/animes-list?genres=action&page=4",
            AnimeBlkomParser.catalogUrl("animes-list?genres=action&page=1", page = 4),
        )
    }

    @Test
    fun detectsCloudflareChallengesWithoutFlaggingNormalSitePages() {
        assertTrue(
            AnimeBlkomParser.isCloudflareChallenge(
                code = 200,
                body = "",
                cfMitigatedHeader = "challenge",
            ),
        )
        assertTrue(
            AnimeBlkomParser.isCloudflareChallenge(
                code = 403,
                body = "<html><title>Access denied</title>Ray ID: test</html>",
                serverHeader = "cloudflare",
            ),
        )
        assertTrue(
            AnimeBlkomParser.isCloudflareChallenge(
                code = 200,
                body = "<html><title>Just a moment...</title><div id='challenge-platform'></div></html>",
            ),
        )
        assertTrue(
            AnimeBlkomParser.isCloudflareChallenge(
                code = 503,
                body = "Service unavailable",
                cfRayHeader = "test-ray-id",
            ),
        )
        assertFalse(
            AnimeBlkomParser.isCloudflareChallenge(
                code = 200,
                body = "<html><title>AnimeBlkom</title><footer>Protected by Cloudflare</footer></html>",
                serverHeader = "cloudflare",
            ),
        )
        assertFalse(AnimeBlkomParser.isCloudflareChallenge(404, "<html>Not found</html>"))
    }

    @Test
    fun detectsCloudflaresPerformingSecurityVerificationInterstitial() {
        val titleChallenge = """
            <html>
              <head><title>Performing security verification</title></head>
              <body><p>This website uses a security service to verify you are not a bot.</p></body>
            </html>
        """.trimIndent()
        val bodyChallenge = """
            <html>
              <head><title>blkom.com</title></head>
              <body><h1>Performing security verification</h1><p>Verifying...</p></body>
            </html>
        """.trimIndent()

        assertTrue(AnimeBlkomParser.isCloudflareChallenge(200, titleChallenge))
        assertTrue(AnimeBlkomParser.isDefinitiveCloudflareChallenge(200, titleChallenge))
        assertTrue(AnimeBlkomParser.isCloudflareChallenge(200, bodyChallenge))
        assertTrue(AnimeBlkomParser.isDefinitiveCloudflareChallenge(200, bodyChallenge))
    }

    @Test
    fun doesNotTreatAnIsolatedCloudflare503AsProofThatClearanceWasRejected() {
        val statusPage = "Service unavailable"

        assertTrue(
            AnimeBlkomParser.isCloudflareChallenge(
                code = 503,
                body = statusPage,
                serverHeader = "cloudflare",
                cfRayHeader = "test-ray-id",
            ),
        )
        assertFalse(
            AnimeBlkomParser.isDefinitiveCloudflareChallenge(
                code = 503,
                body = statusPage,
                serverHeader = "cloudflare",
                cfRayHeader = "test-ray-id",
            ),
        )
        assertTrue(
            AnimeBlkomParser.isDefinitiveCloudflareChallenge(
                code = 503,
                body = "<html><title>Just a moment...</title><div id='challenge-platform'></div></html>",
                serverHeader = "cloudflare",
                cfRayHeader = "test-ray-id",
            ),
        )
        assertTrue(
            AnimeBlkomParser.isDefinitiveCloudflareChallenge(
                code = 503,
                body = "Service unavailable",
                cfMitigatedHeader = "challenge",
            ),
        )
    }

    @Test
    fun acceptsARealSitePageEvenIfItsHtmlContainsCloudflareScriptMarkers() {
        val html = """
            <html>
              <head><title>آخر الحلقات - AnimeBlkom</title></head>
              <body>
                <script src="/cdn-cgi/challenge-platform/scripts/jsd/main.js"></script>
                <p>Ray ID: retained in a diagnostic footer</p>
                <a href="/watch/one-piece/1180">One Piece الحلقة 1180</a>
              </body>
            </html>
        """.trimIndent()

        assertFalse(AnimeBlkomParser.isCloudflareChallenge(200, html))
    }

    @Test
    fun parsesCurrentBlkomSearchAndHomepageRouteShapes() {
        val searchHtml = """
            <article class="item">
              <a href="/anime/naruto"><img src="/uploads/naruto.jpg" alt="Naruto poster"></a>
              <a href="/anime/naruto">Naruto</a>
            </article>
            <article class="item">
              <a href="/special/naruto-extra">Naruto Extra</a>
            </article>
            <article class="item">
              <a href="/movie/naruto-movie">Naruto Movie</a>
            </article>
        """.trimIndent()
        val homeHtml = """
            <article class="episode-card">
              <a href="/watch/chii-fuyo/9">
                <img src="/uploads/chii-fuyo.jpg" alt="Chii Fuyo poster">
                <span>الحلقة : 9</span>
              </a>
            </article>
        """.trimIndent()

        val search = AnimeBlkomParser.parseCatalogItems(searchHtml)
        val home = AnimeBlkomParser.parseHomeEpisodes(homeHtml)

        assertEquals(3, search.size)
        assertEquals("Naruto", search.first().title)
        assertEquals(listOf(AnimeBlkomKind.ANIME, AnimeBlkomKind.OVA, AnimeBlkomKind.MOVIE), search.map { it.kind })
        assertEquals("Chii Fuyo", home.single().title)
        assertEquals(9, home.single().episode)
    }

    @Test
    fun validatesSiteDetailAndEpisodeRoutes() {
        assertEquals(
            AnimeBlkomKind.ANIME,
            AnimeBlkomParser.kindForDetailUrl("/anime/one-piece", "https://blkom.com/"),
        )
        assertEquals(
            AnimeBlkomKind.MOVIE,
            AnimeBlkomParser.kindForDetailUrl("https://www.blkom.com/movie/film-red"),
        )
        assertEquals(
            AnimeBlkomKind.OVA,
            AnimeBlkomParser.kindForDetailUrl("https://blkom.com/special/extra-episode"),
        )
        assertNull(AnimeBlkomParser.kindForDetailUrl("https://other.example/anime/one-piece"))
        assertNull(AnimeBlkomParser.kindForDetailUrl("https://blkom.com/watch/one-piece/1"))
        assertEquals(
            "https://blkom.com/anime/one-piece",
            AnimeBlkomParser.fallbackAnimeUrlForWatch("/watch/one-piece/12", "https://blkom.com"),
        )
    }

    @Test
    fun normalizesOnlySafeHttpUrls() {
        assertEquals(
            "https://blkom.com/watch/demo/1?x=1&y=2",
            AnimeBlkomParser.absoluteUrl("/watch/demo/1?x=1&amp;y=2", "https://blkom.com/anime/demo"),
        )
        assertEquals(
            "https://cdn.example/player/demo",
            AnimeBlkomParser.absoluteUrl("//cdn.example/player/demo"),
        )
        assertNull(AnimeBlkomParser.absoluteUrl("javascript:alert(1)"))
        assertNull(AnimeBlkomParser.absoluteUrl("data:text/plain,unsafe"))
        assertNull(AnimeBlkomParser.absoluteUrl("file:///tmp/video.mp4"))
    }

    @Test
    fun recognizesBkVideoEmbedsAndUsesTheObservedOriginReferer() {
        assertEquals(
            "https://bkvideo.site/",
            AnimeBlkomParser.bkVideoMediaReferer(
                "https://bkvideo.site/embedvideo/sample-player?sig=synthetic-fixture",
            ),
        )
        assertNull(
            AnimeBlkomParser.bkVideoMediaReferer(
                "https://videos.bkvideo.site/videos/160/sample/480p.mp4?token=synthetic-fixture",
            ),
        )
        assertNull(AnimeBlkomParser.bkVideoMediaReferer("https://bkvideo.site/video/sample/download"))
        assertNull(AnimeBlkomParser.bkVideoMediaReferer("https://bkvideo.site.example/embedvideo/sample"))
        assertNull(AnimeBlkomParser.bkVideoMediaReferer("https://bkvideo.site/embedvideo/sample/extra"))
    }

    @Test
    fun identifiesBkVideoSecondaryPagesWithoutMatchingMediaOrEmbedHosts() {
        assertTrue(
            AnimeBlkomParser.isBkVideoProviderPageCandidate(
                "https://bkvideo.site/player/quality-720",
            ),
        )
        assertFalse(
            AnimeBlkomParser.isBkVideoProviderPageCandidate(
                "https://bkvideo.site/embedvideo/sample-player",
            ),
        )
        assertFalse(AnimeBlkomParser.isBkVideoProviderPageCandidate("https://bkvideo.site/"))
        assertFalse(
            AnimeBlkomParser.isBkVideoProviderPageCandidate(
                "https://videos.bkvideo.site/videos/160/sample/720p.mp4",
            ),
        )
        assertFalse(
            AnimeBlkomParser.isBkVideoProviderPageCandidate(
                "https://bkvideo.site.example/player/quality-720",
            ),
        )
    }

    @Test
    fun parsesBkVideoQualitySourcesFromTheEmbedPage() {
        val html = """
            <video id="video">
              <source src="https://videos.bkvideo.site/videos/160/sample/360p.mp4?expires=123&amp;token=synthetic-fixture" type="video/mp4">
              <source src="https://videos.bkvideo.site/videos/160/sample/480p.mp4?expires=123&amp;token=synthetic-fixture" type="video/mp4">
              <source src="https://videos.bkvideo.site/videos/160/sample/720p.mp4?expires=123&amp;token=synthetic-fixture" type="video/mp4">
              <source src="https://videos.bkvideo.site/videos/160/sample/1080p.mp4?expires=123&amp;token=synthetic-fixture" type="video/mp4">
            </video>
        """.trimIndent()

        val sources = AnimeBlkomParser.parseMediaSources(
            html,
            "https://bkvideo.site/embedvideo/sample-player?sig=synthetic-fixture",
        )

        assertEquals(listOf("360p", "480p", "720p", "1080p"), sources.map { it.qualityHint })
        assertTrue(sources.all { it.type == AnimeBlkomMediaType.VIDEO })
    }

    @Test
    fun parsesBkVideoEmbedCandidateFromInlineServerConfiguration() {
        val html = """
            <script>
              const server = { name: "BKVideo", embed: "https://bkvideo.site/embedvideo/sample-player?sig=synthetic-fixture" };
            </script>
        """.trimIndent()

        val candidate = AnimeBlkomParser.parseSourceCandidates(
            html,
            "https://blkom.com/watch/sample-title/2",
        ).single()

        assertEquals(
            "https://bkvideo.site/embedvideo/sample-player?sig=synthetic-fixture",
            candidate.url,
        )
        assertEquals("https://blkom.com/watch/sample-title/2", candidate.referer)
        assertFalse(candidate.isDownload)
    }

    @Test
    fun loadsDownloadPageWhenWatchSourcesAreMissingOrLimitedToBkVideo() {
        val watchUrl = "https://blkom.com/watch/demo/1"
        fun candidate(url: String, isDownload: Boolean = false) = AnimeBlkomSourceCandidate(
            url = url,
            label = "server",
            qualityHint = null,
            isDownload = isDownload,
            referer = watchUrl,
        )

        val bkVideoSources = listOf(
            candidate("https://bkvideo.site/embedvideo/demo"),
            candidate("https://bkvideo.site/player/demo-360"),
            candidate("https://videos.bkvideo.site/videos/160/demo/720p.mp4"),
        )

        assertTrue(AnimeBlkomParser.shouldLoadDownloadPageFallback(emptyList()))
        assertTrue(
            AnimeBlkomParser.shouldLoadDownloadPageFallback(
                listOf(candidate("https://bkvideo.site/player/download", isDownload = true)),
            ),
        )
        assertTrue(AnimeBlkomParser.shouldLoadDownloadPageFallback(bkVideoSources))
    }

    @Test
    fun doesNotLoadDownloadPageWhenAnIndependentWatchProviderIsPresent() {
        val watchUrl = "https://blkom.com/watch/demo/1"
        val candidates = listOf(
            AnimeBlkomSourceCandidate(
                url = "https://bkvideo.site/embedvideo/demo",
                label = "BKVideo",
                qualityHint = null,
                isDownload = false,
                referer = watchUrl,
            ),
            AnimeBlkomSourceCandidate(
                url = "https://mirror.example/embed/demo",
                label = "Mirror",
                qualityHint = null,
                isDownload = false,
                referer = watchUrl,
            ),
        )

        assertFalse(AnimeBlkomParser.shouldLoadDownloadPageFallback(candidates))
        assertFalse(
            AnimeBlkomParser.shouldLoadDownloadPageFallback(
                listOf(
                    AnimeBlkomSourceCandidate(
                        url = "https://bkvideo.site.example/embed/demo",
                        label = "Not BKVideo",
                        qualityHint = null,
                        isDownload = false,
                        referer = watchUrl,
                    ),
                ),
            ),
        )
    }

    @Test
    fun ignoresYoutubeChannelLinksMisreadAsWatchServers() {
        val candidates = AnimeBlkomParser.parseSourceCandidates(
            "<section class='watch-servers'><a href='https://youtube.com/c/blkom'>Official channel</a></section>",
            "https://blkom.com/watch/demo/1",
        )

        assertTrue(candidates.isEmpty())
    }

    @Test
    fun parsesCatalogCardsAndKeepsOnlyOneEntryPerTitleUrl() {
        val html = """
            <main>
              <article class="anime-card">
                <a href="/anime/blue-lock">
                  <img data-src="/uploads/blue-lock.jpg" alt="Blue Lock poster">
                  <h3 class="anime-title">Blue Lock</h3>
                  <span class="score">8.2</span>
                </a>
                <a href="/anime/blue-lock">التفاصيل</a>
              </article>
              <article class="movie-card">
                <a href="/movie/film-red">
                  <img src="/uploads/film-red.jpg" alt="Film Red">
                  <h2>One Piece Film: Red</h2>
                </a>
              </article>
              <a href="/about">حول الموقع</a>
            </main>
        """.trimIndent()

        val results = AnimeBlkomParser.parseCatalogItems(html)

        assertEquals(2, results.size)
        assertEquals("Blue Lock", results[0].title)
        assertEquals("https://blkom.com/anime/blue-lock", results[0].url)
        assertEquals("https://blkom.com/uploads/blue-lock.jpg", results[0].posterUrl)
        assertEquals(8.2, results[0].score!!, 0.001)
        assertEquals(AnimeBlkomKind.MOVIE, results[1].kind)
    }

    @Test
    fun replacesPlaceholderCatalogTitlesWithoutChangingValidNames() {
        val html = """
            <main>
              <article class="anime-card">
                <a href="/anime/bleach" title="تفاصيل الأنمي">
                  <img src="/uploads/bleach.jpg" alt="Bleach poster">
                  <h3 class="anime-title">تفاصيل الأنمي</h3>
                </a>
              </article>
              <article class="anime-card">
                <a href="/anime/hyakuemu">
                  <img src="/uploads/hyakuemu.jpg">
                  <h3 class="anime-title">تفاصيل الأنمي</h3>
                  <span>366 2004</span>
                </a>
              </article>
              <article class="anime-card">
                <a href="/anime/one-piece">
                  <h3 class="anime-title">One Piece</h3>
                </a>
              </article>
            </main>
        """.trimIndent()

        val results = AnimeBlkomParser.parseCatalogItems(html)

        assertEquals(listOf("Bleach", "Hyakuemu", "One Piece"), results.map { it.title })
    }

    @Test
    fun replacesPlaceholderHomeTitlesAndKeepsExistingNames() {
        val html = """
            <main>
              <article class="episode-card">
                <a href="/watch/hyakuemu/1">
                  <img src="/uploads/hyakuemu.jpg" alt="Hyakuemu poster">
                  <h3 class="anime-title">تفاصيل الأنمي</h3>
                </a>
              </article>
              <article class="episode-card">
                <a href="/watch/bleach/2">
                  <h3 class="anime-title">تفاصيل الأنمي</h3>
                  <span>366 2004</span>
                </a>
              </article>
              <article class="episode-card">
                <a href="/watch/one-piece/3">
                  <h3 class="anime-title">One Piece</h3>
                  <span>الحلقة 3</span>
                </a>
              </article>
            </main>
        """.trimIndent()

        val results = AnimeBlkomParser.parseHomeEpisodes(html)

        assertEquals(listOf("Hyakuemu", "Bleach", "One Piece"), results.map { it.title })
    }

    @Test
    fun parsesTitleMetadataAndNumericallySortedEpisodes() {
        val pageUrl = "https://blkom.com/anime/demo-show"
        val html = """
            <html>
              <head>
                <meta property="og:image" content="/uploads/demo-poster.jpg">
                <meta name="description" content="A short synopsis">
              </head>
              <body>
                <h1>Demo Show - أنمي بالكوم</h1>
                <div class="anime-info">
                  <span itemprop="ratingValue" content="8.4"></span>
                  <span>تاريخ الإنتاج: 2024</span>
                  <span>حالة الأنمي: مكتمل</span>
                  <a href="/anime-list?genres=action">أكشن</a>
                </div>
                <section>
                  <a href="/watch/demo-show/10">الحلقة 10</a>
                  <a href="/watch/demo-show/2">الحلقة 2</a>
                  <a href="/watch/another-show/1">حلقة من عمل آخر</a>
                </section>
              </body>
            </html>
        """.trimIndent()

        val details = AnimeBlkomParser.parseTitlePage(html, pageUrl)!!

        assertEquals("Demo Show", details.title)
        assertEquals(AnimeBlkomKind.ANIME, details.kind)
        assertEquals("https://blkom.com/uploads/demo-poster.jpg", details.posterUrl)
        assertEquals("A short synopsis", details.plot)
        assertEquals(2024, details.year)
        assertEquals(8.4, details.score!!, 0.001)
        assertEquals(listOf("أكشن"), details.tags)
        assertEquals("completed", details.status)
        assertEquals(listOf(2, 10), details.episodes.map { it.number })
        assertEquals("https://blkom.com/watch/demo-show/2", details.episodes.first().url)
    }

    @Test
    fun keepsTheCurrentEpisodeWhenAWatchPageHasNoEpisodeList() {
        val watchUrl = "https://blkom.com/watch/standalone-show/7"
        val details = AnimeBlkomParser.parseTitlePage(
            "<html><head><title>Standalone Show</title></head><body><h1>Standalone Show</h1></body></html>",
            watchUrl,
        )!!

        assertEquals(AnimeBlkomKind.ANIME, details.kind)
        assertEquals(listOf(7), details.episodes.map { it.number })
        assertEquals(watchUrl, details.episodes.single().url)
    }

    @Test
    fun discoversCatalogAndHomeEpisodeCards() {
        val catalogHtml = """
            <div class="media-item">
              <a href="/ova/demo-extra">
                <img src="/uploads/extra.jpg" alt="Demo Extra">
                <span class="title">Demo Extra</span>
              </a>
            </div>
        """.trimIndent()
        val homeHtml = """
            <div class="episode item">
              <a href="/watch/demo-show/12" title="Demo Show الحلقة 12">
                <img data-original="/uploads/demo.jpg" alt="Demo Show الحلقة 12">
                <span>الحلقة 12</span>
              </a>
            </div>
        """.trimIndent()

        val catalog = AnimeBlkomParser.parseCatalogItems(catalogHtml)
        val home = AnimeBlkomParser.parseHomeEpisodes(homeHtml)

        assertEquals(AnimeBlkomKind.OVA, catalog.single().kind)
        assertEquals("Demo Extra", catalog.single().title)
        assertEquals(1, home.size)
        assertEquals("Demo Show", home.single().title)
        assertEquals(12, home.single().episode)
        assertEquals("https://blkom.com/watch/demo-show/12", home.single().watchUrl)
        assertEquals("https://blkom.com/uploads/demo.jpg", home.single().posterUrl)
    }

    @Test
    fun extractsWatchAndDownloadCandidatesWithoutTreatingAssetsAsStreams() {
        val html = """
            <nav><a href="https://social.example/profile">Social</a></nav>
            <section class="watch-servers">
              <a class="server" data-server-name="Mp4upload" href="https://mp4upload.com/embed-example">Mp4upload</a>
              <iframe data-server-name="Google" src="https://drive.google.com/file/d/example/preview"></iframe>
            </section>
            <section class="download-links">
              <a href="https://files.example.org/anime-720p.mp4">تحميل 720p</a>
              <a href="https://cdn.example.org/poster.jpg">صورة</a>
            </section>
            <script>
              const direct = "https:\\/\\/cdn.example.org\\/episode.m3u8";
            </script>
        """.trimIndent()

        val candidates = AnimeBlkomParser.parseSourceCandidates(html, "https://blkom.com/watch/demo/1")

        assertTrue(candidates.any {
            it.url == "https://mp4upload.com/embed-example" && !it.isDownload &&
                it.referer == "https://blkom.com/watch/demo/1"
        })
        assertTrue(candidates.any { it.url == "https://drive.google.com/file/d/example/preview" })
        assertTrue(candidates.any {
            it.url == "https://files.example.org/anime-720p.mp4" && it.isDownload && it.qualityHint == "720p"
        })
        assertTrue(candidates.any { it.url == "https://cdn.example.org/episode.m3u8" })
        assertFalse(candidates.any { it.url.contains("social.example") || it.url.endsWith("poster.jpg") })
    }

    @Test
    fun extractsDirectHlsDashAndVideoFilesWithQualityHints() {
        val html = """
            <video>
              <source src="https://cdn.example.org/master.m3u8" type="application/x-mpegURL" label="1080p">
              <source src="https://cdn.example.org/movie-720p.mp4" type="video/mp4" data-quality="720p">
              <source src="https://cdn.example.org/manifest.mpd" type="application/dash+xml">
            </video>
            <img src="https://cdn.example.org/poster.jpg">
        """.trimIndent()

        val sources = AnimeBlkomParser.parseMediaSources(html, "https://player.example/embed/1")

        assertEquals(3, sources.size)
        assertEquals(AnimeBlkomMediaType.M3U8, sources[0].type)
        assertEquals("1080p", sources[0].qualityHint)
        assertEquals(AnimeBlkomMediaType.VIDEO, sources[1].type)
        assertEquals("720p", sources[1].qualityHint)
        assertEquals(AnimeBlkomMediaType.DASH, sources[2].type)
        assertNull(AnimeBlkomParser.mediaType("https://player.example/embed/1"))
    }

    @Test
    fun detectsPaginationFromNextLinksOrPageNumbers() {
        assertTrue(
            AnimeBlkomParser.hasNextPage(
                "<nav class='pagination'><a href='/anime-list?page=2'>2</a></nav>",
                currentPage = 1,
                itemCount = 4,
            ),
        )
        assertTrue(
            AnimeBlkomParser.hasNextPage(
                "<a rel='next' href='/movie-list?page=3'>Next</a>",
                currentPage = 2,
                itemCount = 1,
            ),
        )
        assertFalse(AnimeBlkomParser.hasNextPage("<p>آخر النتائج</p>", 1, 4))
        assertFalse(AnimeBlkomParser.hasNextPage("<p>لا نتائج</p>", 1, 0))
    }

    @Test
    fun scopesDownloadPageSourcesToTheRequestedEpisode() {
        val watchUrl = "https://blkom.com/watch/demo-show/12"
        val downloadUrl = AnimeBlkomParser.downloadPageUrlForWatch(watchUrl)!!
        assertEquals("https://blkom.com/anime/demo-show/download", downloadUrl)
        assertEquals(12, AnimeBlkomParser.episodeNumberFromWatchUrl(watchUrl)!!)

        val html = """
            <section class="download-list">
              <div class="download-row">
                <span>الحلقة ١</span>
                <a href="https://files.example.org/ep-1-720p.mp4">تحميل 720p</a>
              </div>
              <div class="download-row">
                <span>الحلقة ١٢</span>
                <a href="https://files.example.org/ep-12-1080p.mp4">تحميل 1080p</a>
              </div>
            </section>
            <section class="download-row">
              <span>الحلقة 13</span>
              <video><source src="https://cdn.example.org/episode-13.m3u8" type="application/x-mpegURL"></video>
            </section>
        """.trimIndent()

        val candidates = AnimeBlkomParser.parseSourceCandidates(html, downloadUrl, requestedEpisode = 12)
        val directSources = AnimeBlkomParser.parseMediaSources(html, downloadUrl, requestedEpisode = 12)

        assertEquals(1, candidates.size)
        assertEquals("https://files.example.org/ep-12-1080p.mp4", candidates.single().url)
        assertTrue(candidates.single().isDownload)
        assertEquals(12, candidates.single().episodeNumber)
        assertEquals(downloadUrl, candidates.single().referer)
        assertEquals("1080p", candidates.single().qualityHint)
        assertTrue(directSources.isEmpty())
    }

    @Test
    fun parsesOnlyEpisodeMatchedDirectSourcesFromDownloadPages() {
        val html = """
            <div class="download-row">الحلقة 12
              <video><source src="https://cdn.example.org/episode-12.m3u8" type="application/x-mpegURL"></video>
            </div>
            <div class="download-row">الحلقة 13
              <video><source src="https://cdn.example.org/episode-13.m3u8" type="application/x-mpegURL"></video>
            </div>
        """.trimIndent()

        val sources = AnimeBlkomParser.parseMediaSources(
            html,
            "https://blkom.com/anime/demo-show/download",
            requestedEpisode = 12,
        )

        assertEquals(listOf("https://cdn.example.org/episode-12.m3u8"), sources.map { it.url })
    }

    @Test
    fun mapsQualityLabelsToNumericValues() {
        assertEquals(2160, AnimeBlkomParser.qualityValue("4K")!!)
        assertEquals(1080, AnimeBlkomParser.qualityValue("1080p", "https://cdn.example/video.mp4")!!)
        assertEquals(720, AnimeBlkomParser.qualityValue(null, "https://cdn.example/HD/video.mp4")!!)
        assertNull(AnimeBlkomParser.qualityValue(null, "https://cdn.example/video.mp4"))
    }
}
