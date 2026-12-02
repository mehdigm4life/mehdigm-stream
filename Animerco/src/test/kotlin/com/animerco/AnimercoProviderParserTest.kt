package com.animerco

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimercoProviderParserTest {
    @Test
    fun vidmolyParserAcceptsMixedQuoteJwPlayerSources() {
        val mediaUrl = "https://prx-1546-ant.vmpx.online/hls2/01/episode/master.m3u8?token=signed"
        val html = """
            <script>
              jwplayer("player").setup({
                sources: [{ "file": '$mediaUrl', type: "application/x-mpegURL" }]
              });
            </script>
        """.trimIndent()

        assertEquals(
            listOf(mediaUrl),
            AnimercoProviderParser.parseVidmolyMedia(html, "https://vidmoly.biz/embed-episode.html"),
        )
    }

    @Test
    fun uqloadParserReadsHlsSourceFromPlayerConfig() {
        val mediaUrl = "https://strm12.uqload.vc/hls2/01/episode/master.m3u8?token=temporary"
        val html = """
            <script>
              player = { sources: [{ file: "$mediaUrl" }] };
            </script>
        """.trimIndent()

        assertEquals(
            listOf(mediaUrl),
            AnimercoProviderParser.parseUqloadMedia(html, "https://uqload.vc/e/episode"),
        )
    }

    @Test
    fun uqloadParserUnpacksPackedPlayerSetup() {
        val mediaUrl = "https://strm12.uqload.vc/hls2/01/episode/master.m3u8?token=temporary"
        val packed = """
            <script>
              eval(function(p,a,c,k,e,d){return p}('0:[{1:"2"}]',36,3,'sources|file|$mediaUrl'.split('|'),0,{}))
            </script>
        """.trimIndent()

        assertEquals(
            listOf(mediaUrl),
            AnimercoProviderParser.parseUqloadMedia(packed, "https://uqload.vc/e/episode"),
        )
    }

    @Test
    fun sibnetParserHandlesWhitespaceAndRelativePlaylistPaths() {
        val html = """
            <script>
              player.src( [ { src : '/v/episode/master.m3u8?token=temporary', type: 'application/x-mpegURL' } ] );
            </script>
        """.trimIndent()

        assertEquals(
            "https://video.sibnet.ru/v/episode/master.m3u8?token=temporary",
            AnimercoProviderParser.parseSibnetMedia(html, "https://video.sibnet.ru/shell.php?id=episode"),
        )
    }

    @Test
    fun mediafirePageExposesOnlyItsDirectMediaUrl() {
        val mediaUrl = "https://download123.mediafire.com/test/episode.mp4"
        val html = """
            <a id="downloadButton" href="#">Download</a>
            <script>window.downloadUrl = "$mediaUrl";</script>
            <a href="https://ads.example/promo.mp4">Ad</a>
        """.trimIndent()

        assertEquals(
            mediaUrl,
            AnimercoProviderParser.parseMediafireDownloadUrl(html, "https://www.mediafire.com/file/example/episode/file"),
        )
        assertNull(
            AnimercoProviderParser.parseMediafireDownloadUrl(
                "<a href=\"#\">Download</a>",
                "https://www.mediafire.com/",
            ),
        )
    }

    @Test
    fun googleDrivePreviewIsConvertedToDownloadUrl() {
        val preview = "https://drive.google.com/file/d/AbCd_123-token/preview"

        assertEquals("AbCd_123-token", AnimercoProviderParser.googleDriveFileId(preview))
        assertEquals(
            "https://drive.google.com/uc?export=download&id=AbCd_123-token",
            AnimercoProviderParser.googleDriveDownloadUrl(preview),
        )
        assertNull(AnimercoProviderParser.googleDriveDownloadUrl("https://example.org/file/d/not-drive/preview"))
    }

    @Test
    fun googleDriveConfirmationLinkIsResolvedFromHtml() {
        val html = """
            <a href="/uc?export=download&amp;confirm=confirm-token&amp;id=file-id">Download anyway</a>
        """.trimIndent()

        assertEquals(
            "https://drive.google.com/uc?export=download&confirm=confirm-token&id=file-id",
            AnimercoProviderParser.googleDriveConfirmationUrl(
                html,
                "https://drive.google.com/uc?export=download&id=file-id",
                "file-id",
            ),
        )
    }

    @Test
    fun adRedirectTargetsAreRejectedWithoutBlockingVideoHosts() {
        assertTrue(AnimercoProviderParser.isIgnoredTarget("https://acceptable.a-ads.com/2429603/?click=1"))
        assertTrue(AnimercoProviderParser.isIgnoredTarget("https://ads.doubleclick.net/path"))
        assertFalse(AnimercoProviderParser.isIgnoredTarget("https://prx.vmpx.online/hls/master.m3u8"))
        assertFalse(AnimercoProviderParser.isIgnoredTarget("https://uqload.vc/e/episode"))
    }
}
