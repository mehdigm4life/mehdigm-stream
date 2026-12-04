package com.animeblkom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AnimeBlkomDiagnosticsTest {
    @Test
    fun sourceDescriptorOmitsSignedMediaPathAndQuery() {
        val descriptor = AnimeBlkomDiagnosticSession.describeSource(
            "https://videos.bkvideo.site/videos/160/private-file/720p.mp4?expires=12345&sig=secret-token",
        )

        assertEquals("videos.bkvideo.site", descriptor.host)
        assertEquals("direct_media", descriptor.kind)
        assertFalse(descriptor.toString().contains("private-file"))
        assertFalse(descriptor.toString().contains("expires"))
        assertFalse(descriptor.toString().contains("secret-token"))
    }

    @Test
    fun siteDescriptorKeepsOnlyHostAndCoarseRouteKind() {
        val descriptor = AnimeBlkomDiagnosticSession.describeSource(
            "https://www.blkom.com/watch/private-title/42?token=secret-token",
        )

        assertEquals("www.blkom.com", descriptor.host)
        assertEquals("site_watch", descriptor.kind)
        assertFalse(descriptor.toString().contains("private-title"))
        assertFalse(descriptor.toString().contains("secret-token"))
    }

    @Test
    fun providerDescriptorDoesNotExposeUserInfoOrEmbedIdentifier() {
        val descriptor = AnimeBlkomDiagnosticSession.describeSource(
            "https://account:password@bkvideo.site/embedvideo/private-id?sig=secret-token",
        )

        assertEquals("bkvideo.site", descriptor.host)
        assertEquals("bkvideo_embed", descriptor.kind)
        assertFalse(descriptor.toString().contains("account"))
        assertFalse(descriptor.toString().contains("password"))
        assertFalse(descriptor.toString().contains("private-id"))
        assertFalse(descriptor.toString().contains("secret-token"))
    }

    @Test
    fun malformedAndNonHostInputsAreReducedToUnknown() {
        val descriptor = AnimeBlkomDiagnosticSession.describeSource("not a URL?sig=secret-token")

        assertEquals(AnimeBlkomDiagnosticSource("unknown", "unclassified"), descriptor)
        assertFalse(descriptor.toString().contains("secret-token"))
    }
}
