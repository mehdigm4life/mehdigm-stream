package com.animewitcher

import com.lagradost.cloudstream3.ShowStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeWitcherParserTest {
    @Test
    fun parsesFirestoreDocumentWithNestedMetadata() {
        val document = AnimeWitcherParser.parseJson(
            """
            {
              "name": "projects/animewitcher-1c66d/databases/(default)/documents/anime_list/Kyoufu%20Collector",
              "fields": {
                "name": {"stringValue": "Kyoufu Collector"},
                "type": {"stringValue": "مسلسل"},
                "poster_uri": {"stringValue": "https://images.example/poster.jpg"},
                "tags": {"arrayValue": {"values": [{"stringValue": "رعب"}, {"stringValue": "غموض"}]}},
                "story": {"stringValue": "وصف تجريبي."},
                "details": {"mapValue": {"fields": {
                  "year": {"stringValue": "2026"},
                  "state": {"stringValue": "مكتمل"}
                }}},
                "rating": {"mapValue": {"fields": {"rate": {"stringValue": "8.5"}}}}
              }
            }
            """.trimIndent(),
        )!!

        val item = AnimeWitcherParser.parseFirestoreCatalogItem(document)

        assertNotNull(item)
        assertEquals("Kyoufu Collector", item?.id)
        assertEquals("Kyoufu Collector", item?.title)
        assertEquals("مسلسل", item?.rawType)
        assertEquals("https://images.example/poster.jpg", item?.posterUrl)
        assertEquals(2026, item?.year)
        assertEquals(ShowStatus.Completed, item?.showStatus)
        assertEquals(8.5, item?.score!!, 0.001)
        assertEquals(listOf("رعب", "غموض"), item.tags)
    }

    @Test
    fun parsesAlgoliaHitsAndUsesNestedPosterFallbacks() {
        val hit = AnimeWitcherParser.parseJson(
            """
            {
              "objectID": "Kashita Magic",
              "name": "أنمي تجريبي",
              "type": "فيلم",
              "poster": {"medium": "https://images.example/medium.jpg"},
              "details": {"year": "2025"},
              "dubbed": true
            }
            """.trimIndent(),
        )!!

        val item = AnimeWitcherParser.parseAlgoliaCatalogItem(hit)

        assertNotNull(item)
        assertEquals("Kashita Magic", item?.id)
        assertEquals("أنمي تجريبي", item?.title)
        assertEquals("https://images.example/medium.jpg", item?.posterUrl)
        assertEquals(2025, item?.year)
        assertEquals(true, item?.dubbed)
        assertTrue(AnimeWitcherParser.isAnimeMovie(item?.rawType.orEmpty()))
    }

    @Test
    fun mapsAlgoliaDetailsStateToCloudStreamShowStatus() {
        val ongoing = AnimeWitcherParser.parseAlgoliaCatalogItem(
            AnimeWitcherParser.parseJson(
                """
                {
                  "objectID": "ongoing-anime",
                  "name": "أنمي مستمر",
                  "details": {"state": "مستمر"}
                }
                """.trimIndent(),
            ),
        )
        val completed = AnimeWitcherParser.parseAlgoliaCatalogItem(
            AnimeWitcherParser.parseJson(
                """
                {
                  "objectID": "completed-anime",
                  "name": "أنمي مكتمل",
                  "details": {"state": "لم يتم بثه بعد", "status": "مكتمل"}
                }
                """.trimIndent(),
            ),
        )
        val unknown = AnimeWitcherParser.parseAlgoliaCatalogItem(
            AnimeWitcherParser.parseJson(
                """
                {
                  "objectID": "unknown-anime",
                  "name": "أنمي لم يُعرض",
                  "details": {"state": "لم يتم بثه بعد"}
                }
                """.trimIndent(),
            ),
        )

        assertEquals(ShowStatus.Ongoing, ongoing?.showStatus)
        assertEquals(ShowStatus.Completed, completed?.showStatus)
        assertNull(unknown?.showStatus)
    }

    @Test
    fun parsesAndSortsEpisodeSummaryEntries() {
        val summary = AnimeWitcherParser.parseJson(
            """
            {
              "name": "projects/animewitcher-1c66d/databases/(default)/documents/anime_list/demo/episodes_summery/summery",
              "fields": {
                "episodes": {"arrayValue": {"values": [
                  {"mapValue": {"fields": {
                    "doc_id": {"stringValue": "episode-2"},
                    "name": {"stringValue": "الحلقة 2"},
                    "order": {"integerValue": "2"},
                    "thumb_uri": {"stringValue": "https://images.example/ep2.jpg"}
                  }}},
                  {"mapValue": {"fields": {
                    "doc_id": {"stringValue": "episode-1"},
                    "name": {"stringValue": "الحلقة 1"},
                    "order": {"integerValue": "1"},
                    "qualities": {"arrayValue": {"values": [
                      {"mapValue": {"fields": {
                        "name": {"stringValue": "720p"},
                        "video_uri": {"stringValue": "https://media.example/episode.m3u8"}
                      }}}
                    ]}}
                  }}}
                ]}}
              }
            }
            """.trimIndent(),
        )!!

        val episodes = AnimeWitcherParser.parseEpisodeSummary(summary, "https://images.example/series.jpg")

        assertEquals(listOf("episode-1", "episode-2"), episodes.map { it.id })
        assertEquals(1, episodes.first().number)
        assertEquals("https://images.example/series.jpg", episodes.first().posterUrl)
        assertEquals("720p", episodes.first().sources.single().quality)
        assertEquals("https://media.example/episode.m3u8", episodes.first().sources.single().url)
        assertEquals("https://images.example/ep2.jpg", episodes.last().posterUrl)
    }

    @Test
    fun parsesOnlySafeServerLinksFromSummaryDocument() {
        val summary = AnimeWitcherParser.parseJson(
            """
            {
              "fields": {
                "servers": {"arrayValue": {"values": [
                  {"mapValue": {"fields": {
                    "name": {"stringValue": "Server A"},
                    "quality": {"stringValue": "1080p"},
                    "link": {"stringValue": "https://player.example/embed/abc"},
                    "direct_link": {"booleanValue": false},
                    "open_browser": {"booleanValue": true}
                  }}},
                  {"mapValue": {"fields": {
                    "name": {"stringValue": "Unsafe"},
                    "link": {"stringValue": "javascript:alert(1)"},
                    "direct_link": {"booleanValue": true}
                  }}},
                  {"mapValue": {"fields": {
                    "name": {"stringValue": ""},
                    "link": {"stringValue": "https://player.example/blank"}
                  }}}
                ]}}
              }
            }
            """.trimIndent(),
        )!!

        val servers = AnimeWitcherParser.parseServerSummary(summary)

        assertEquals(1, servers.size)
        assertEquals("Server A", servers.single().name)
        assertEquals("1080p", servers.single().quality)
        assertEquals("https://player.example/embed/abc", servers.single().url)
        assertFalse(servers.single().direct)
        assertTrue(servers.single().openInBrowser)
    }

    @Test
    fun routeEncodingRoundTripsArabicAndReservedCharacters() {
        val animeId = "Kyoufu Collector - خوف"
        val episodeId = "ep #1"
        val route = AnimeWitcherParser.parseRoute(AnimeWitcherParser.episodeUrl(animeId, episodeId))

        assertEquals("episode", route?.kind)
        assertEquals(animeId, route?.animeId)
        assertEquals(episodeId, route?.episodeId)
        assertEquals("anime", AnimeWitcherParser.parseRoute(AnimeWitcherParser.catalogUrl(animeId))?.kind)
        val legacyCatalogUrl = "https://firestore.googleapis.com/${AnimeWitcherParser.catalogUrl(animeId)}"
        assertEquals(animeId, AnimeWitcherParser.parseRoute(legacyCatalogUrl)?.animeId)
        val legacyEpisodeUrl = "https://firestore.googleapis.com/${AnimeWitcherParser.episodeUrl(animeId, episodeId)}"
        val legacyEpisodeRoute = AnimeWitcherParser.parseRoute(legacyEpisodeUrl)
        assertEquals("episode", legacyEpisodeRoute?.kind)
        assertEquals(animeId, legacyEpisodeRoute?.animeId)
        assertEquals(episodeId, legacyEpisodeRoute?.episodeId)
        assertNull(AnimeWitcherParser.parseRoute("https://example.com/${AnimeWitcherParser.catalogUrl(animeId)}"))
        assertNull(AnimeWitcherParser.parseRoute("animewitcher://anime/a%2Fb"))
        assertNull(AnimeWitcherParser.parseRoute("animewitcher://anime/.."))
    }

    @Test
    fun rejectsNonHttpMediaUrlsAndIdentifiesDirectFormats() {
        assertNull(AnimeWitcherParser.safeHttpUrl("file:///tmp/video.mp4"))
        assertNull(AnimeWitcherParser.safeHttpUrl("javascript:alert(1)"))
        assertEquals(AnimeWitcherMediaKind.M3U8, AnimeWitcherParser.mediaKind("https://cdn.example/master.m3u8?token=x"))
        assertEquals(AnimeWitcherMediaKind.DASH, AnimeWitcherParser.mediaKind("https://cdn.example/manifest.mpd"))
        assertEquals(AnimeWitcherMediaKind.VIDEO, AnimeWitcherParser.mediaKind("https://cdn.example/watch?id=1", knownDirect = true))
        assertNull(AnimeWitcherParser.mediaKind("https://player.example/embed/1"))
    }

    @Test
    fun extractsConfiguredServerTargetFromHtmlMarkers() {
        val words = AnimeWitcherServerWords(
            name = "PD",
            word1 = "data-video=\"",
            word2 = "\";",
            word3 = null,
            word4 = null,
        )
        val result = AnimeWitcherParser.extractServerTarget(
            "PD",
            """<div data-video="https:\/\/cdn.example\/file.mp4?x=1&amp;y=2";></div>""",
            words,
        )

        assertEquals("https://cdn.example/file.mp4?x=1&y=2", result)

        val streamTapeWords = words.copy(name = "ST", word1 = "data-id=\"", word2 = "\"")
        assertEquals(
            "https://streamtape.com/get_video?id=abc123&dl=1",
            AnimeWitcherParser.extractServerTarget("ST", "<div data-id=\"abc123\"></div>", streamTapeWords),
        )
        assertNull(AnimeWitcherParser.extractBetweenMarkers("nothing here", "missing", "end"))
    }

    @Test
    fun normalizesStreamTapeGetVideoLinksToPlayerPages() {
        val signedUrl =
            "https://streamtape.com/get_video?id=abc123&expires=1795974129&ip=test-ip&token=test-token&dl=1"

        assertEquals(
            "https://streamtape.com/v/abc123",
            AnimeWitcherParser.streamTapePlayerPageUrl(signedUrl),
        )
        assertEquals(
            "https://streamtape.com/v/xyz789",
            AnimeWitcherParser.streamTapePlayerPageUrl(
                "https://www.streamtape.com/get_video?dl=1&amp;id=xyz789",
            ),
        )
        assertNull(AnimeWitcherParser.streamTapePlayerPageUrl("https://example.com/get_video?id=abc123"))
        assertNull(AnimeWitcherParser.streamTapePlayerPageUrl("https://streamtape.com/get_video?id=bad%2Fid"))
    }

    @Test
    fun streamTapePlayerPagesAreNotClassifiedAsDirectMedia() {
        val playerPage = "https://streamtape.com/v/abc123/Kyoufu_Collector_008_1080p.mp4"

        assertEquals(playerPage, AnimeWitcherParser.streamTapePlayerPageUrl(playerPage))
        assertTrue(AnimeWitcherParser.isStreamTapePlayerPage(playerPage))
        assertNull(AnimeWitcherParser.mediaKind(playerPage, knownDirect = true))
        assertEquals(
            "https://streamtape.com/v/xyz789",
            AnimeWitcherParser.streamTapePlayerPageUrl("https://streamtape.com/e/xyz789"),
        )
        assertFalse(AnimeWitcherParser.isStreamTapePlayerPage("https://streamtape.com/get_video?id=abc123"))
    }

    @Test
    fun streamTapeQualityPlayerPagesAreNotMarkedDirect() {
        val document = AnimeWitcherParser.parseJson(
            """
            {
              "name": "projects/demo/databases/(default)/documents/anime_list/demo/episodes/episode-1",
              "fields": {
                "name": {"stringValue": "الحلقة 1"},
                "qualities": {"arrayValue": {"values": [
                  {"mapValue": {"fields": {
                    "name": {"stringValue": "1080p"},
                    "video_uri": {"stringValue": "https://streamtape.com/v/abc123/Kyoufu_Collector_008_1080p.mp4"}
                  }}}
                ]}}
              }
            }
            """.trimIndent(),
        )!!

        val source = AnimeWitcherParser.parseEpisodeDocument(document, 0)?.sources?.single()

        assertNotNull(source)
        assertFalse(source!!.direct)
        assertNull(AnimeWitcherParser.mediaKind(source.url, source.direct))
    }

    @Test
    fun normalizesArabicSearchTextAndQualityLabels() {
        assertEquals("افلام انمي", AnimeWitcherParser.normalizeSearchText("أَفْلام أنمي"))
        assertEquals(2160, AnimeWitcherParser.qualityHeight("4K UHD"))
        assertEquals(1080, AnimeWitcherParser.qualityHeight("FHD 1080p"))
        assertNull(AnimeWitcherParser.qualityHeight("unknown"))
        assertEquals("anime_list/Kyoufu%20Collector", AnimeWitcherParser.encodeFirestorePath("anime_list/Kyoufu Collector"))
    }

    @Test
    fun hasNextPageUsesCloudStreamsOneBasedPageNumbers() {
        assertTrue(AnimeWitcherParser.hasNextPage(pageCount = 2, oneBasedPage = 1))
        assertFalse(AnimeWitcherParser.hasNextPage(pageCount = 2, oneBasedPage = 2))
        assertFalse(AnimeWitcherParser.hasNextPage(pageCount = 1, oneBasedPage = 1))
    }
}
