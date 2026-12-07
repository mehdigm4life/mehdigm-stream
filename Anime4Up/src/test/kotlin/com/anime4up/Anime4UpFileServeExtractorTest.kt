package com.anime4up

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Anime4UpFileServeExtractorTest {
    private val embedUrl = "https://fileserve.com/embed-fixture.html"

    @Test
    fun capturedDisabledPlayerPageProducesNoFalseVideoLink() {
        val media = Anime4UpFileServeParser.extractMedia("Video mod is disabled", embedUrl)

        assertTrue(media.isEmpty())
    }

    @Test
    fun parsesHtml5HlsAndDirectVideoSources() {
        val html = """
            <video controls>
              <source src="/media/episode-720p.m3u8" type="application/vnd.apple.mpegurl">
              <source data-src="//cdn.example.invalid/episode-1080p.mp4" type="video/mp4">
            </video>
        """.trimIndent()

        val media = Anime4UpFileServeParser.extractMedia(html, embedUrl)

        assertEquals(2, media.size)
        assertTrue(media.any {
            it.url == "https://fileserve.com/media/episode-720p.m3u8" && it.isHls
        })
        assertTrue(media.any {
            it.url == "https://cdn.example.invalid/episode-1080p.mp4" && !it.isHls
        })
    }

    @Test
    fun readsEscapedPlayerConfigAndDeduplicatesSources() {
        val html = """
            <script>
              player.setup({file: "https:\/\/cdn.example.invalid\/master.m3u8"});
              player.setup({file: "https://cdn.example.invalid/master.m3u8"});
            </script>
        """.trimIndent()

        val media = Anime4UpFileServeParser.extractMedia(html, embedUrl)

        assertEquals(1, media.size)
        assertEquals("https://cdn.example.invalid/master.m3u8", media.single().url)
        assertTrue(media.single().isHls)
    }

    @Test
    fun rejectsNonHttpAndCredentialBearingMediaTargets() {
        val html = """
            <script>
              player.setup({file: "javascript:alert(1)"});
              player.setup({file: "https://user:pass@cdn.example.invalid/video.mp4"});
              player.setup({file: "https://cdn.example.invalid/landing-page"});
            </script>
        """.trimIndent()

        val media = Anime4UpFileServeParser.extractMedia(html, embedUrl)

        assertFalse(media.any { it.url.startsWith("javascript:") })
        assertTrue(media.isEmpty())
    }
}
