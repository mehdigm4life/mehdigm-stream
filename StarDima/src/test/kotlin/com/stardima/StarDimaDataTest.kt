package com.stardima

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StarDimaDataTest {
    @Test
    fun episodeApiPayloadKeepsWatchDownloadAndAllAlternateServers() {
        val payload = JSONObject(
            """
            {
              "watch_url":"https://v2.hyperwatching.com/watch/demo123",
              "download_url":"https://v2.hyperwatching.com/download/demo123",
              "servers":[
                {"label":"Uqload","type":"mp4","url":"https://iimag.top/embed2/?id=https%3A%2F%2Fuqload.vc%2Fembed-demo.html"},
                {"label":"Lulustream","type":"mp4","url":"https://iimag.top/embed2/?id=https%3A%2F%2Flulustream.com%2Fe%2Flulu-demo"},
                {"label":"Savefiles","type":"mp4","url":"https://savefiles.com/e/save-demo"},
                {"label":"Mixdrop","type":"mp4","url":"https://iimag.top/embed2/?id=https%3A%2F%2Fmixdrop.top%2Fe%2Fmix-demo"},
                {"label":"Streamhg","type":"mp4","url":"https://hgcloud.to/e/hg-demo"},
                {"label":"Backup","type":"backup","url":"https://stardima.worldnow.top/movie/sample.mkv?token=x"}
              ]
            }
            """.trimIndent(),
        )

        val sources = StarDimaData.collectSources(payload)

        assertEquals(8, sources.size)
        assertTrue(sources.any { it.label == "HyperWatching" && it.url.endsWith("/watch/demo123") })
        assertTrue(sources.any { it.label == "HyperWatching Download" && it.url.endsWith("/download/demo123") })
        assertTrue(sources.any { it.label == "Uqload" && it.url == "https://uqload.vc/embed-demo.html" })
        assertTrue(sources.map { it.label }.containsAll(listOf("Lulustream", "Savefiles", "Mixdrop", "Streamhg")))
        val backup = sources.first { it.label == "Backup" }
        assertEquals(StarDimaMediaKind.VIDEO, StarDimaData.mediaKind(backup.url))
        assertTrue(StarDimaData.isDirectServer(backup))
        assertFalse(StarDimaData.isDirectServer(sources.first { it.label == "Uqload" }))
    }

    @Test
    fun sourceParserAcceptsWrappedDataAndDeduplicatesMirrors() {
        val payload = JSONObject(
            """
            {
              "data": {
                "servers": [
                  {"name":"Mirror A","url":"https://cdn.example/video/master.m3u8?sig=one"},
                  {"name":"Mirror B","url":"https://cdn.example/video/master.m3u8?sig=one"}
                ]
              }
            }
            """.trimIndent(),
        )

        val sources = StarDimaData.collectSources(payload)
        assertEquals(1, sources.size)
        assertEquals("Mirror A", sources.single().label)
    }

    @Test
    fun unwrapsIimagAndLegacyStremaProviderWrappers() {
        val uqload = "https://uqload.vc/embed-demo.html"

        assertEquals(
            uqload,
            StarDimaData.unwrapSourceWrapper(
                "https://iimag.top/embed2/?id=https%3A%2F%2Fuqload.vc%2Fembed-demo.html",
            ),
        )
        assertEquals(
            uqload,
            StarDimaData.unwrapSourceWrapper(
                "https://strema.top/embed2/?id=https%3A%2F%2Fuqload.vc%2Fembed-demo.html",
            ),
        )
    }

    @Test
    fun episodeDataUrlCarriesCapturedWatchAndDownloadValues() {
        val watch = "https://v2.hyperwatching.com/watch/a1b2"
        val download = "https://v2.hyperwatching.com/download/a1b2"
        val url = "https://stardima.app/api/episodes/55?" + listOf(
            "sd_watch_url" to watch,
            "sd_download_url" to download,
        ).joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8.name())}"
        }

        val sources = StarDimaData.episodeSources(url)
        assertEquals(listOf(watch, download), sources.map { it.url })
        assertEquals("HyperWatching Download", sources.last().label)
    }

    @Test
    fun dedupeNormalizesOnlySchemeAndHost() {
        val normalized = StarDimaData.dedupeKey("HTTPS://User:Pass@CDN.Example/Video/Part?Signature=ABC")

        assertEquals("https://User:Pass@cdn.example/Video/Part?Signature=ABC", normalized)
        assertFalse(normalized == StarDimaData.dedupeKey("https://User:Pass@cdn.example/video/Part?Signature=ABC"))
        assertFalse(normalized == StarDimaData.dedupeKey("https://User:Pass@cdn.example/Video/Part?signature=ABC"))
        assertFalse(normalized == StarDimaData.dedupeKey("https://user:pass@cdn.example/Video/Part?Signature=ABC"))
    }

    @Test
    fun mediaKindHandlesSignedUrlsDashAndWorldNowBackups() {
        assertEquals(
            StarDimaMediaKind.HLS,
            StarDimaData.mediaKind("https://cdn.example/master.m3u8?token=abc"),
        )
        assertEquals(StarDimaMediaKind.DASH, StarDimaData.mediaKind("https://cdn.example/movie.mpd"))
        assertEquals(StarDimaMediaKind.VIDEO, StarDimaData.mediaKind("https://cdn.example/movie%2Emkv?download=1"))
        assertEquals(StarDimaMediaKind.VIDEO, StarDimaData.mediaKind("https://edge.worldnow.top/watch/opaque-id"))
        assertNull(StarDimaData.mediaKind("https://uqload.vc/embed-demo.html"))
    }

    @Test
    fun paginationIsReadFromHarShapedResponse() {
        assertTrue(StarDimaData.hasNextPage(JSONObject("{\"pagination\":{\"current_page\":2,\"last_page\":4}}"), 2))
        assertFalse(StarDimaData.hasNextPage(JSONObject("{\"pagination\":{\"current_page\":4,\"last_page\":4}}"), 4))
        assertFalse(StarDimaData.hasNextPage(JSONObject("{}"), 1))
    }

    @Test
    fun hyperWatchingInertiaPagePayloadParsesHtmlEncodedDataPage() {
        val html = """
            <div id="app" data-page="{&quot;props&quot;:{&quot;video&quot;:{&quot;hashid&quot;:&quot;demo123&quot;,&quot;servers&quot;:[]}}}"></div>
        """.trimIndent()

        val parsed = StarDimaData.parseHyperWatchingPage(html)
        assertEquals("demo123", parsed?.optJSONObject("props")?.optJSONObject("video")?.optString("hashid"))
    }
}
