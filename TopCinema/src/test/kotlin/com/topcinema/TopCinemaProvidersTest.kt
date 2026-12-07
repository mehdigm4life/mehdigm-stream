package com.topcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TopCinemaProvidersTest {
    @Test
    fun routesStreamTapeAndFirestreamLabelVariantsToTheirExtractors() {
        assertEquals(TopCinemaProviderKind.STREAM_TAPE, TopCinemaProviderRouter.kindFor("Streamtape"))
        assertEquals(TopCinemaProviderKind.STREAM_TAPE, TopCinemaProviderRouter.kindFor("Stream Tape HD"))
        assertEquals(TopCinemaProviderKind.FIRESTREAM, TopCinemaProviderRouter.kindFor("FireStream"))
        assertEquals(TopCinemaProviderKind.FIRESTREAM, TopCinemaProviderRouter.kindFor("frstream.life"))
        assertNull(TopCinemaProviderRouter.kindFor("Unknown server"))
    }

    @Test
    fun streamtapeUsesTheHarObservedCcEmbedHost() {
        val extractor = TCStreamTape()
        assertEquals("Streamtape", extractor.name)
        assertEquals("https://streamtape.cc", extractor.mainUrl)
    }

    @Test
    fun readsFirestreamIdsFromTheOriginalAndRedirectedEmbedHosts() {
        assertEquals(
            "DZATplqU",
            TopCinemaFireStreamUrls.videoIdFrom("https://firestream.to/e/DZATplqU?ref=site")
        )
        assertEquals(
            "DZATplqU",
            TopCinemaFireStreamUrls.videoIdFrom("https://frstream.life/e/DZATplqU/")
        )
        assertNull(TopCinemaFireStreamUrls.videoIdFrom("https://unrelated.example/e/DZATplqU"))
        assertNull(TopCinemaFireStreamUrls.videoIdFrom("https://firestream.to/e/invalid%2Fid"))
    }

    @Test
    fun buildsTheResolveApiOnTheFinalRedirectOrigin() {
        assertEquals(
            "https://frstream.life/api/videos/DZATplqU/resolve",
            TopCinemaFireStreamUrls.resolveEndpoint(
                "https://frstream.life/e/DZATplqU?campaign=topcinema",
                "DZATplqU"
            )
        )
        assertNull(
            TopCinemaFireStreamUrls.resolveEndpoint(
                "https://frstream.life/e/DZATplqU",
                "../invalid"
            )
        )
    }

    @Test
    fun acceptsSignedHlsOrMp4UrlsAndResolvesRelativeMediaOnTheEmbedOrigin() {
        assertEquals(
            "https://frstream.life/playback/session/hd/video.m3u8?signature=temporary",
            TopCinemaFireStreamUrls.playableUrl(
                "https://frstream.life/playback/session/hd/video.m3u8?signature=temporary",
                "https://frstream.life/e/DZATplqU"
            )
        )
        assertEquals(
            "https://frstream.life/playback/session/video.mp4",
            TopCinemaFireStreamUrls.playableUrl(
                "/playback/session/video.mp4",
                "https://frstream.life/e/DZATplqU"
            )
        )
        assertNull(
            TopCinemaFireStreamUrls.playableUrl(
                "javascript:alert(1)",
                "https://frstream.life/e/DZATplqU"
            )
        )
        assertNull(
            TopCinemaFireStreamUrls.playableUrl(
                "https://frstream.life/player.js",
                "https://frstream.life/e/DZATplqU"
            )
        )
    }
}
