package com.shahiidanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShahiidAnimeParserTest {
    private val base = "https://shahiid-anime.net/"

    @Test
    fun `titles preserve English names and remove episode or translation suffixes`() {
        assertEquals(
            "Dragon Ball Super: Beerus",
            ShahiidAnimeParser.cleanTitle("أنمي Dragon Ball Super: Beerus الحلقة 8 مترجمة"),
        )
        assertEquals(
            "Chainsaw Man Movie – Reze-hen",
            ShahiidAnimeParser.cleanTitle("فيلم Chainsaw Man Movie – Reze-hen مترجم"),
        )
        assertEquals("ون بيس", ShahiidAnimeParser.cleanTitle("أنمي ون بيس مترجم"))
    }

    @Test
    fun `wordpress series season archive query is classified as a series details page`() {
        assertEquals(
            ShahiidAnimeParser.ContentKind.SERIES_SUBBED,
            ShahiidAnimeParser.contentKind("https://shahiid-anime.net/seasons/?serie=37415"),
        )
        assertEquals(
            ShahiidAnimeParser.ContentKind.SERIES_DUBBED,
            ShahiidAnimeParser.contentKind("https://shahiid-anime.net/seasonsDubbed/?serie=37415"),
        )
        assertEquals(
            ShahiidAnimeParser.ContentKind.SEASON_SUBBED,
            ShahiidAnimeParser.contentKind("https://shahiid-anime.net/seasons/dragon-ball-super-beerus/"),
        )
    }

    @Test
    fun `search cards recognize series seasons movies and dubbed labels`() {
        val html = """
            <div class="one-poster"><div class="wrap-poster">
              <a href="/seasons/dragon-ball-super-beerus/"><img src="/wp-content/uploads/beerus.jpg" alt="Dragon Ball Super: Beerus"></a>
              <h2><a href="/seasons/dragon-ball-super-beerus/">أنمي Dragon Ball Super: Beerus مترجم</a></h2>
              <span class="rating">8.31</span>
            </div></div>
            <div class="one-poster"><div class="wrap-poster">
              <a href="/seriesDubbed/kaijuu-8-gou/"><img data-src="/wp-content/uploads/kaiju.jpg"></a>
              <h2><a href="/seriesDubbed/kaijuu-8-gou/">أنمي Kaijuu 8-gou مدبلج</a></h2>
            </div></div>
            <div class="one-poster"><div class="wrap-poster">
              <a href="/anime/chainsaw-man-movie-reze-hen/"><img src="/wp-content/uploads/reze.jpg"></a>
              <h2><a href="/anime/chainsaw-man-movie-reze-hen/">فيلم Chainsaw Man Movie – Reze-hen مترجم</a></h2>
            </div></div>
        """.trimIndent()

        val items = ShahiidAnimeParser.searchItems(html, base)
        assertEquals(3, items.size)
        assertEquals("Dragon Ball Super: Beerus", items[0].title)
        assertEquals("https://shahiid-anime.net/wp-content/uploads/beerus.jpg", items[0].poster)
        assertEquals(8.31, items[0].score!!, 0.001)
        assertEquals(ShahiidAnimeParser.ContentKind.SEASON_SUBBED, items[0].kind)
        assertTrue(items[1].dubbed)
        assertEquals(ShahiidAnimeParser.ContentKind.MOVIE, items[2].kind)
    }

    @Test
    fun `seasons skip archives and episode links preserve numbering and dub status`() {
        val seasonHtml = """
            <a href="/seasons/">كل المواسم</a>
            <a href="/seasons/page/2/">2</a>
            <a href="/seasons/dragon-ball-super-beerus/">Dragon Ball Super: Beerus</a>
            <a href="/seasonsDubbed/kaijuu-8-gou/">Kaijuu 8-gou الموسم الثاني</a>
        """.trimIndent()
        val seasons = ShahiidAnimeParser.parseSeasonLinks(seasonHtml, base)
        assertEquals(2, seasons.size)
        assertEquals("https://shahiid-anime.net/seasons/dragon-ball-super-beerus/", seasons[0].url)
        assertEquals("https://shahiid-anime.net/seasonsDubbed/kaijuu-8-gou/", seasons[1].url)

        val episodeHtml = """
            <a href="/episodes/dragon-ball-super-beerus-ep-8/">أنمي Dragon Ball Super: Beerus الحلقة 8 مترجمة</a>
            <a href="/episodes/dragon-ball-super-beerus-ep-7/">أنمي Dragon Ball Super: Beerus الحلقة 7 مترجمة</a>
            <a href="/episodesDubbed/kaijuu-8-gou-ep-2/">Kaijuu 8-gou الحلقة 2 مدبلجة</a>
        """.trimIndent()
        val episodes = ShahiidAnimeParser.parseEpisodes(episodeHtml, base, seasonNumber = 1)
        assertEquals(listOf(2f, 7f, 8f), episodes.map { it.number })
        assertEquals("الحلقة 8", episodes[2].name)
        assertTrue(episodes[0].dubbed)
        assertEquals(1, episodes[1].season)
    }

    @Test
    fun `OVA episode links parse Arabic and English OVA numbering`() {
        val episodeHtml = """
            <a href="/episodes/%D8%A7%D9%84%D9%87%D8%AC%D9%88%D9%85-%D8%A7%D9%84%D8%B9%D9%85%D8%A7%D9%84%D9%82%D8%A9-%D8%A7%D9%84%D8%A3%D9%88%D9%81%D8%A7-1-shingeki-no-kyojin-lost-girls-ova/">
              الهجوم العمالقة الأوفا 1 Shingeki no Kyojin: Lost Girls Ova مترجمة اون لاين
            </a>
            <a href="/episodes/%D8%A7%D9%84%D9%87%D8%AC%D9%88%D9%85-%D8%A7%D9%84%D8%B9%D9%85%D8%A7%D9%84%D9%82%D8%A9-%D8%A7%D9%84%D8%A3%D9%88%D9%81%D8%A7-2-%D8%A7%D9%84%D8%AB%D8%A7%D9%86%D9%8A%D8%A9-shingeki-no-kyojin-lost-girls-ova/">
              الهجوم العمالقة الأوفا 2 الثانية Shingeki no Kyojin: Lost Girls Ova مترجمة اون لاين
            </a>
            <a href="/episodes/%D8%A7%D9%84%D9%87%D8%AC%D9%88%D9%85-%D8%A7%D9%84%D8%B9%D9%85%D8%A7%D9%84%D9%82%D8%A9-%D8%A7%D9%84%D8%A3%D9%88%D9%81%D8%A7-3-shingeki-no-kyojin-lost-girls-ova/">
              الهجوم العمالقة الأوفا 3 الثالثة Shingeki no Kyojin: Lost Girls Ova مترجمة اون لاين
            </a>
            <a href="/episodes/kenichi-ova-6/">Kenichi OVA 6 مترجمة اون لاين</a>
        """.trimIndent()

        val episodes = ShahiidAnimeParser.parseEpisodes(episodeHtml, base, seasonNumber = 1)
        assertEquals(listOf(1f, 2f, 3f, 6f), episodes.map { it.number })
        assertEquals("الحلقة 2", episodes[1].name)
        assertEquals(1, episodes[1].season)
        assertEquals(2f, ShahiidAnimeParser.parseEpisodeNumber(
            "الهجوم العمالقة الأوفا 2 الثانية Shingeki no Kyojin: Lost Girls Ova",
            "https://shahiid-anime.net/episodes/lost-girls-ova-2/",
        ))
        assertNull(ShahiidAnimeParser.parseEpisodeNumber(
            "اوفات Shingeki no Kyojin OVA مترجم",
            "https://shahiid-anime.net/seasons/shingeki-no-kyojin-ova/",
        ))
    }

    @Test
    fun `season episode pagination follows epp links through page 1000 without loops`() {
        val pageUrl = "${base}seasons/naruto-shippuuden/?epp=2"
        val html = """
            <nav class="pagination">
              <a href="?epp=1">1</a>
              <a href="?epp=3">3</a>
              <a href="?epp=3&amp;utm_source=duplicate">3 again</a>
              <a href="?epp=1000">1000</a>
              <a href="?epp=1001">outside supported range</a>
              <a href="?epp=0">invalid page</a>
              <a href="/seasons/another-anime/?epp=4">different season</a>
              <a href="/episodes/naruto-shippuuden-ep-8/">episode link</a>
              <a href="https://example.com/seasons/naruto-shippuuden/?epp=5">external</a>
            </nav>
        """.trimIndent()

        val links = ShahiidAnimeParser.parseEpisodePageLinks(html, pageUrl)
        assertEquals(
            listOf(
                "${base}seasons/naruto-shippuuden/?epp=1",
                "${base}seasons/naruto-shippuuden/?epp=3",
                "${base}seasons/naruto-shippuuden/?epp=1000",
            ),
            links,
        )
        assertEquals(
            ShahiidAnimeParser.episodePageKey("${base}seasons/naruto-shippuuden/"),
            ShahiidAnimeParser.episodePageKey("${base}seasons/naruto-shippuuden/?epp=1"),
        )
        assertEquals(
            ShahiidAnimeParser.episodeIdentity("${base}episodes/naruto-ep-8/"),
            ShahiidAnimeParser.episodeIdentity("https://www.shahiid-anime.net/episodes/naruto-ep-8"),
        )
    }

    @Test
    fun `season archive pagination collects same anime pages and canonicalizes page one`() {
        val archiveUrl = "${base}seasons/?serie=37481"
        val html = """
            <nav class="pagination">
              <a href="?serie=37481&amp;paged=2">2</a>
              <a href="/seasons/page/3/?serie=37481">3</a>
              <a href="?serie=37481&amp;paged=3">3 again</a>
              <a href="/seasons/page/4/">4, preserve the anime filter</a>
              <a href="/seasons/page/1000/?serie=37481">1000</a>
              <a href="/seasons/page/1001/?serie=37481">outside supported range</a>
              <a href="?serie=99999&amp;paged=2">different anime archive</a>
              <a href="/seasons/shingeki-no-kyojin-the-final-season-part-3/">season card</a>
            </nav>
        """.trimIndent()

        assertEquals(
            listOf(
                "${base}seasons/?serie=37481&paged=2",
                "${base}seasons/page/3/?serie=37481",
                "${base}seasons/page/4/?serie=37481",
                "${base}seasons/page/1000/?serie=37481",
            ),
            ShahiidAnimeParser.parseSeasonArchivePageLinks(html, archiveUrl),
        )
        assertEquals(
            ShahiidAnimeParser.seasonArchivePageKey(archiveUrl),
            ShahiidAnimeParser.seasonArchivePageKey("${archiveUrl}&paged=1"),
        )
    }

    @Test
    fun `episode and season numbers parse Arabic and English forms`() {
        assertEquals(8f, ShahiidAnimeParser.parseEpisodeNumber("الحلقة ٨ مترجمة", ""))
        assertEquals(8f, ShahiidAnimeParser.parseEpisodeNumber("", "https://shahiid-anime.net/episodes/dragon-ball-ep-8/"))
        assertEquals(2, ShahiidAnimeParser.parseSeasonNumber("الموسم الثاني"))
        assertEquals(3, ShahiidAnimeParser.parseSeasonNumber("Season 3"))
        assertEquals(2, ShahiidAnimeParser.parseSeasonNumber("Black Clover 2nd Season"))
    }

    @Test
    fun `player buttons supply AJAX parameters and closed TunePk is skipped`() {
        val html = """
            <ul class="tabs-ul">
              <li><a class="buttosn" data-serv="_server_movie_99781" data-frameserver="WaSEAwfEFgDXs" data-post="99781">Megamax متعدد</a></li>
              <li><a class="buttosn" data-serv="_server_movie_99781" data-frameserver="1821494348494" data-post="99781">Okru</a></li>
              <li><a class="buttosn" data-serv="_server_movie_99781" data-frameserver="closed" data-post="99781">TunePk</a></li>
            </ul>
        """.trimIndent()

        val servers = ShahiidAnimeParser.parseServerButtons(html)
        assertEquals(listOf("Megamax متعدد", "Okru"), servers.map { it.name })
        assertEquals("WaSEAwfEFgDXs", servers.first().frameServer)
        assertEquals("_server_movie_99781", servers.first().server)
        assertTrue(ShahiidAnimeParser.hasPlaybackServers(html))
        assertEquals("https://ok.ru/videoembed/1821494348494", ShahiidAnimeParser.extractIframeUrl(
            "<iframe src=\"//ok.ru/videoembed/1821494348494\"></iframe>", base
        ))
        assertNull(ShahiidAnimeParser.extractIframeUrl("<div>no iframe</div>", base))
    }

    @Test
    fun `download endpoints and external server links are extracted`() {
        val episodeHtml = """
            <a href="/?download=99781">تحميل الحلقة</a>
            <div>رقم الحلقة : #99781</div>
        """.trimIndent()
        assertEquals("99781", ShahiidAnimeParser.downloadIdFromUrl("https://shahiid-anime.net/?download=99781"))
        assertTrue(ShahiidAnimeParser.downloadIds(episodeHtml, base).contains("99781"))

        val downloadHtml = """
            <h2>إختر سيرفر التحميل</h2>
            <a href="https://megamax.me/mirror/35bItPdNSqZWS">Megamax متعدد</a>
            <a href="https://gofile.io/d/6HU4eusP">Gofile - FHD</a>
            <a href="https://www.up-4ever.net/ksglhlrg72te">Up4ever FHD</a>
            <a href="https://facebook.com/share">share</a>
        """.trimIndent()
        val links = ShahiidAnimeParser.parseDownloadLinks(downloadHtml, "https://shahiid-anime.net/?download=99781")
        assertEquals(3, links.size)
        assertTrue(links.first().url.contains("megamax.me/mirror/"))
        assertTrue(links.any { it.label.contains("Gofile") })
        assertFalse(links.any { it.url.contains("facebook") })
    }

    @Test
    fun `direct media URLs detect HLS quality and MegaMax mirror IDs`() {
        val html = """{"hls":"https:\/\/cdn.example/master.m3u8?token=abc\u0026x=1","mp4":"https://cdn.example/movie.mp4"}"""
        val media = ShahiidAnimeParser.mediaUrls(base, html)
        assertTrue(media.contains("https://cdn.example/master.m3u8?token=abc&x=1"))
        assertTrue(media.contains("https://cdn.example/movie.mp4"))
        assertTrue(ShahiidAnimeParser.isMediaUrl("https://cdn.example/master.m3u8?token=1"))
        assertTrue(ShahiidAnimeParser.isMediaUrl("https://cdn.example/video.mp4"))
        assertFalse(ShahiidAnimeParser.isMediaUrl("https://cdn.example/player/abc"))
        assertEquals(1080, ShahiidAnimeParser.qualityHint("Megamax HD 1080p"))
        assertTrue(ShahiidAnimeParser.isMegaMaxUrl("https://megamax.me/mirror/35bItPdNSqZWS"))
    }

    @Test
    fun `movie metadata reads poster summary and year`() {
        val html = """
            <html><head>
              <meta property="og:title" content="فيلم Chainsaw Man Movie – Reze-hen مترجم">
              <meta property="og:image" content="/wp-content/uploads/150638l.jpg">
              <meta property="og:description" content="Chainsaw Man Movie: Reze-hen 2025 مترجم">
            </head><body><h1>فيلم Chainsaw Man Movie – Reze-hen مترجم</h1>
            <p>سنة الإنتاج : 2025</p></body></html>
        """.trimIndent()
        val details = ShahiidAnimeParser.parseDetails(html, "https://shahiid-anime.net/anime/chainsaw-man-movie-reze-hen/")
        assertEquals("Chainsaw Man Movie – Reze-hen", details.title)
        assertEquals("https://shahiid-anime.net/wp-content/uploads/150638l.jpg", details.poster)
        assertEquals(2025, details.year)
        assertNotNull(details.plot)
        assertFalse(details.isOva)
    }

    @Test
    fun `season metadata recognizes the site's OVA content-type link`() {
        val html = """
            <html><head>
              <meta property="og:title" content="اوفات Shingeki no Kyojin: Lost Girls مترجم">
              <meta property="og:image" content="/wp-content/uploads/lost-girls.jpg">
            </head><body>
              <h1>اوفات Shingeki no Kyojin: Lost Girls مترجم</h1>
              <a href="/content-type/ova/">OVA</a>
            </body></html>
        """.trimIndent()
        val details = ShahiidAnimeParser.parseDetails(
            html,
            "https://shahiid-anime.net/seasons/shingeki-no-kyojin-lost-girls/",
        )
        assertEquals("Shingeki no Kyojin: Lost Girls", details.title)
        assertTrue(details.isOva)
    }
}
