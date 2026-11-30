package com.witanime

import com.lagradost.cloudstream3.utils.JsUnpacker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WitAnimeHgCloudParserTest {
    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/com/witanime/$name")?.bufferedReader()?.use { it.readText() }
            ?: error("Missing test fixture: $name")

    @Test
    fun extractsStreamHgCodesFromEmbedAndQueryUrls() {
        assertEquals("047w36ds4rqp", WitAnimeHgCloudParser.extractCode("https://hgcloud.to/e/047w36ds4rqp"))
        assertEquals("video_abc-123", WitAnimeHgCloudParser.extractCode("https://mirror.example/d/video_abc-123"))
        assertEquals("047w36ds4rqp", WitAnimeHgCloudParser.extractCode("https://mirror.example/player?id=047w36ds4rqp"))
        assertNull(WitAnimeHgCloudParser.extractCode("https://mirror.example/player"))
    }

    @Test
    fun extractsMirrorLinksInPlayerPreferenceOrderAndResolvesUrls() {
        val candidates = WitAnimeHgCloudParser.extractCandidates(
            fixture("hgcloud-player.html"),
            "https://vibuxer.example",
        )

        assertEquals(listOf("hls4", "hls3", "hls2", "file"), candidates.map { it.key })
        assertEquals(
            "https://vibuxer.example/stream/episode/master.m3u8?token=four&expires=1800000000",
            candidates[0].url,
        )
        assertEquals("https://vibuxer.example/master.txt?token=three", candidates[1].url)
        assertEquals("https://cdn.example/hls/720/master.m3u8?token=two", candidates[2].url)
        assertEquals("https://vibuxer.example/episode.mp4?token=direct", candidates[3].url)
        assertEquals(WitAnimeHgCloudParser.MediaKind.VIDEO, candidates[3].kind)
        assertTrue(candidates.take(3).all { it.kind == WitAnimeHgCloudParser.MediaKind.HLS })
    }

    @Test
    fun fallbackFindsDirectHlsUrlsButRejectsUnrelatedAssets() {
        val candidates = WitAnimeHgCloudParser.extractCandidates(
            """<script>const stream = 'https://cdn.example/live/master.m3u8?sig=abc'; const logo = 'https://cdn.example/logo.png';</script>""",
            "https://player.example/e/episode",
        )

        assertEquals(1, candidates.size)
        assertEquals("fallback", candidates.single().key)
        assertEquals("https://cdn.example/live/master.m3u8?sig=abc", candidates.single().url)
    }

    @Test
    fun parsesHlsVariantQualitiesAndDetectsSeparateAudio() {
        val playlist = WitAnimeHgCloudParser.parseHlsPlaylist(
            fixture("hgcloud-master.m3u8"),
            "https://cdn.example/video/master.m3u8?token=master",
            fallbackQuality = 1080,
        )

        assertTrue(playlist.hasDemuxedAudio)
        assertEquals(1080, playlist.highestQuality)
        assertEquals(listOf(1080, 720, 480), playlist.variants.map { it.quality })
        assertEquals(
            listOf(
                "https://cdn.example/video/video/1080/index.m3u8",
                "https://cdn.example/video/video/720/index.m3u8",
                "https://cdn.example/video/video/480/index.m3u8",
            ),
            playlist.variants.map { it.url },
        )
    }

    @Test
    fun parsesMuxedMasterWithoutAudioRenditions() {
        val playlist = WitAnimeHgCloudParser.parseHlsPlaylist(
            """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=960x540
            540/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=900000,NAME="360p"
            360/index.m3u8
            """.trimIndent(),
            "https://cdn.example/media/master.m3u8",
            fallbackQuality = 1080,
        )

        assertFalse(playlist.hasDemuxedAudio)
        assertEquals(540, playlist.highestQuality)
        assertEquals(listOf(540, 360), playlist.variants.map { it.quality })
        assertEquals(
            listOf("https://cdn.example/media/540/index.m3u8", "https://cdn.example/media/360/index.m3u8"),
            playlist.variants.map { it.url },
        )
    }

    @Test
    fun unpacksVibuxerPlayerLinksWithBalancedEvalParsing() {
        val html = fixture("hgcloud-vibuxer-player-packed.html")
        val packedScripts = WitAnimeHgCloudParser.extractPackedScripts(html)

        assertEquals(1, packedScripts.size)
        assertTrue(packedScripts.single().contains("if(!''.replace(/^/,String))"))

        val unpacked = JsUnpacker(packedScripts.single()).unpack()
        val candidates = WitAnimeHgCloudParser.extractCandidates("$html\n$unpacked", "https://vibuxer.example")

        assertEquals(listOf("hls4", "hls3", "hls2"), candidates.map { it.key })
        assertEquals(
            "https://vibuxer.example/stream/session/episode/1700000000/123456/master.m3u8",
            candidates[0].url,
        )
        assertEquals("https://cdn.example/hls3/episode/master.txt", candidates[1].url)
        assertEquals(
            "https://fallback.example/hls2/episode/master.m3u8?token=fixture",
            candidates[2].url,
        )
    }

    @Test
    fun parsesVibuxerSingle1080pMasterAndRelativeMediaPlaylist() {
        val masterUrl = "https://vibuxer.example/stream/session/episode/1700000000/123456/master.m3u8"
        val master = WitAnimeHgCloudParser.parseHlsPlaylist(
            fixture("hgcloud-vibuxer-master.m3u8"),
            masterUrl,
            fallbackQuality = 720,
        )

        assertFalse(master.hasDemuxedAudio)
        assertEquals(1080, master.highestQuality)
        assertEquals(
            listOf("https://vibuxer.example/stream/session/episode/1700000000/123456/index-v1-a1.m3u8"),
            master.variants.map { it.url },
        )

        val media = WitAnimeHgCloudParser.parseHlsPlaylist(
            fixture("hgcloud-vibuxer-variant.m3u8"),
            master.variants.single().url,
            fallbackQuality = master.variants.single().quality,
        )
        assertTrue(media.variants.isEmpty())
        assertEquals(0, media.highestQuality)
    }
}
