package com.topcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TopCinemaStreamTapeSupportTest {
    @Test
    fun sendsOnlyTheTopCinemaOriginAsTheEmbedReferer() {
        assertEquals(
            "https://topcinemaa.here/",
            TopCinemaStreamTapeSupport.pageReferer(
                "https://topcinemaa.here/series/example/watch/?season=1#player"
            )
        )
        assertEquals(
            "http://topcinemaa.here/",
            TopCinemaStreamTapeSupport.pageReferer("http://topcinemaa.here/watch")
        )
    }

    @Test
    fun usesTheObservedTopCinemaOriginWhenNoRefererIsAvailable() {
        assertEquals(
            "https://topcinemaa.here/",
            TopCinemaStreamTapeSupport.pageReferer(null)
        )
        assertEquals(
            "https://topcinemaa.here/",
            TopCinemaStreamTapeSupport.pageReferer("not a valid URL")
        )
    }

    @Test
    fun findsAndRewritesTheBotlinkJavascriptAssignment() {
        val script = """
            const unrelated = true;
            document.getElementById('botlink').innerHTML = '//streamtape.cc/get_video?id=example&token=temporary';
        """.trimIndent()

        assertEquals(
            " var url = '//streamtape.cc/get_video?id=example&token=temporary';",
            TopCinemaStreamTapeSupport.evaluationScript(
                listOf("window.other = 1;", script)
            )
        )
    }

    @Test
    fun returnsNullWhenThePageHasNoBotlinkAssignment() {
        assertNull(TopCinemaStreamTapeSupport.evaluationScript(listOf("window.other = 1;")))
        assertNull(
            TopCinemaStreamTapeSupport.evaluationScript(
                listOf("document.getElementById('botlink').innerHTML;")
            )
        )
    }

    @Test
    fun requestsIdentityEncodingForMediaRangesAndKeepsTheEmbedReferer() {
        val embedUrl = "https://streamtape.cc/e/example"
        assertEquals(
            mapOf(
                "Referer" to embedUrl,
                "Accept-Encoding" to "identity"
            ),
            TopCinemaStreamTapeSupport.playbackHeaders(embedUrl)
        )
    }

    @Test
    fun convertsEvaluatedEmbedUrlToHttpsAndAddsStreamMode() {
        assertEquals(
            "https://streamtape.cc/get_video?id=example&token=temporary&stream=1",
            TopCinemaStreamTapeSupport.playbackUrl(
                "  //streamtape.cc/get_video?id=example&token=temporary  "
            )
        )
        assertEquals(
            "https://streamtape.cc/get_video?id=example&stream=1",
            TopCinemaStreamTapeSupport.playbackUrl("http://streamtape.cc/get_video?id=example")
        )
        assertEquals(
            "https://streamtape.cc/get_video?stream=1",
            TopCinemaStreamTapeSupport.playbackUrl("https://streamtape.cc/get_video")
        )
    }

    @Test
    fun rejectsMissingOrNonHttpPlaybackUrls() {
        assertNull(TopCinemaStreamTapeSupport.playbackUrl(null))
        assertNull(TopCinemaStreamTapeSupport.playbackUrl("  "))
        assertNull(TopCinemaStreamTapeSupport.playbackUrl("javascript:alert(1)"))
    }
}
