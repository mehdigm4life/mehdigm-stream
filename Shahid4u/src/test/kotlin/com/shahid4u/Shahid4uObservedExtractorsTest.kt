package com.shahid4u

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Shahid4uObservedExtractorsTest {
    @Test
    fun recognizesHarVideoProvidersForDownloadPrioritization() {
        assertTrue(Shahid4uExtractors.isSupportedHostName("LuluStream"))
        assertTrue(Shahid4uExtractors.isSupportedHostName("lplaygo.com"))
        assertTrue(Shahid4uExtractors.isSupportedHostName("Upbolt"))
        assertTrue(Shahid4uExtractors.isSupportedHostName("upbolt.to"))
        assertTrue(Shahid4uExtractors.isSupportedHostName("Content.st"))
        assertTrue(Shahid4uExtractors.isSupportedHostName("OK"))
        assertTrue(Shahid4uExtractors.isSupportedHostName("ok.ru"))
    }

    @Test
    fun canonicalizesCapturedPlayerAliasesByProviderAndFileCode() {
        assertEquals(
            "lulustream:sample-code",
            Shahid4uExtractors.canonicalVideoKey("https://lplaygo.com/e/sample-code")
        )
        assertEquals(
            "lulustream:sample-code",
            Shahid4uExtractors.canonicalVideoKey("https://lulustream.com/embed-sample-code.html")
        )
        assertEquals(
            "upbolt:sample-code",
            Shahid4uExtractors.canonicalVideoKey("https://upbolt.to/e/sample-code")
        )
        assertEquals(
            "upbolt:sample-code",
            Shahid4uExtractors.canonicalVideoKey("https://s012.upbolt.to/sample-code")
        )
        assertEquals(
            "contentst:sample-code",
            Shahid4uExtractors.canonicalVideoKey("https://content.st/e/sample-code")
        )
        assertEquals(
            "okru:16738519419542",
            Shahid4uExtractors.canonicalVideoKey("https://ok.ru/videoembed/16738519419542")
        )
    }

    @Test
    fun normalizesProviderPlayerMediaUrlFormsAndRejectsNonMedia() {
        assertEquals(
            "https://s012.upbolt.to/hls2/01/sample/master.m3u8?token=fixture",
            Shahid4uObservedExtractors.normalizeMediaUrl(
                "s012.upbolt.to/hls2/01/sample/master.m3u8?token=fixture",
                "https://upbolt.to/e/sample"
            )
        )
        assertEquals(
            "https://cdn.content.st/media/master.m3u8",
            Shahid4uObservedExtractors.normalizeMediaUrl(
                "//cdn.content.st/media/master.m3u8",
                "https://content.st/e/sample"
            )
        )
        assertEquals(
            "https://lplaygo.com/media/video.mp4",
            Shahid4uObservedExtractors.normalizeMediaUrl(
                "/media/video.mp4",
                "https://lplaygo.com/e/sample"
            )
        )
        assertNull(
            Shahid4uObservedExtractors.normalizeMediaUrl(
                "https://lplaygo.com/poster.jpg",
                "https://lplaygo.com/e/sample"
            )
        )
        assertNull(
            Shahid4uObservedExtractors.normalizeMediaUrl(
                "javascript:alert(1)",
                "https://lplaygo.com/e/sample"
            )
        )
    }

    @Test
    fun extractsHlsAndMp4SourcesFromPlayerConfiguration() {
        val html = """
            <html><body>
              <script>jwplayer("vplayer").setup({sources:[{file:"s012.upbolt.to/hls2/master.m3u8?token=one"}]});</script>
              <script>var fallback = "//cdn.content.st/media/fallback.mp4";</script>
            </body></html>
        """.trimIndent()

        assertEquals(
            listOf(
                "https://s012.upbolt.to/hls2/master.m3u8?token=one",
                "https://cdn.content.st/media/fallback.mp4"
            ),
            Shahid4uObservedExtractors.extractPlayerMediaUrls(html, "https://upbolt.to/e/sample")
        )
    }

    @Test
    fun unpacksPackedPlayerScriptBeforeExtractingMediaUrls() {
        val html = """
            <html><body><script>
              eval(function(p,a,c,k,e,d){}('0://1/2.3',36,4,'https|cdn.content.st|master|m3u8'.split('|'),0,{}))
            </script></body></html>
        """.trimIndent()

        assertEquals(
            listOf("https://cdn.content.st/master.m3u8"),
            Shahid4uObservedExtractors.extractPlayerMediaUrls(html, "https://lplaygo.com/e/sample")
        )
    }

    @Test
    fun recreatesContentStPlayerPlanProofPayload() {
        val config = """{"id":"sample","plan":{"mode":"custom","gate":{"clicks":2,"urls":[]}},"pk":"fixture-key","pe":123} """
        val payload = Shahid4uObservedExtractors.buildContentStUnlockBody(config)

        assertNotNull(payload)
        val json = JSONObject(payload!!)
        assertEquals("", json.getString("bc"))
        assertEquals("b5c5878e9ad58b3d87e883f0a7ce67e0924f9320e31f60ec082cbac250e2c4c6", json.getString("pd"))
        assertEquals("fixture-key", json.getString("pk"))
        assertEquals(123L, json.getLong("pe"))
        assertEquals(4, json.length())
    }
}
