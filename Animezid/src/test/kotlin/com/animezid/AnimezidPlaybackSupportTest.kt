package com.animezid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimezidPlaybackSupportTest {
    @Test
    fun routesStreamRubyEmbeddedSourceToItsDedicatedExtractor() {
        assertEquals(
            AnimezidPlaybackSupport.ProviderExtractor.StreamRuby,
            AnimezidPlaybackSupport.providerExtractor("StreamRuby", "embedded_web"),
        )
        assertEquals(
            AnimezidPlaybackSupport.ProviderExtractor.StreamRuby,
            AnimezidPlaybackSupport.providerExtractor("stream ruby", "embedded_web"),
        )
    }

    @Test
    fun doesNotRouteDownloadProvidersThroughEmbedExtractors() {
        assertNull(AnimezidPlaybackSupport.providerExtractor("Uqload", "download"))
        assertNull(AnimezidPlaybackSupport.providerExtractor("MegaMax", "download"))
        assertNull(AnimezidPlaybackSupport.providerExtractor("unknown", "embedded_web"))
    }

    @Test
    fun recognizesTurnstileWidgetButNotCloudflareCdnAssetsAlone() {
        assertTrue(
            AnimezidPlaybackSupport.isCloudflareChallenge(
                statusCode = 200,
                body = "<div class='cf-turnstile' data-sitekey='public-key'></div>" +
                    "<script src='https://challenges.cloudflare.com/turnstile/v0/api.js'></script>",
            ),
        )
        assertTrue(
            AnimezidPlaybackSupport.isCloudflareChallenge(
                statusCode = 200,
                body = "<html><iframe src='https://challenges.cloudflare.com/turnstile/v0/challenge'></iframe></html>",
            ),
        )
        assertFalse(
            AnimezidPlaybackSupport.isCloudflareChallenge(
                statusCode = 200,
                body = "<script src='https://challenges.cloudflare.com/turnstile/v0/api.js'></script>",
            ),
        )
        assertTrue(
            AnimezidPlaybackSupport.isCloudflareChallenge(
                statusCode = 200,
                body = "ordinary HTML",
                cfMitigated = "challenge",
            ),
        )
    }

    @Test
    fun recognizesStrongCloudflareChallengeMarkup() {
        assertTrue(
            AnimezidPlaybackSupport.isCloudflareChallenge(
                statusCode = 403,
                body = "<title>Just a moment...</title><div id='cf-chl-widget'>Checking your browser</div>",
                server = "cloudflare",
            ),
        )
        assertTrue(AnimezidPlaybackSupport.isUnfinishedChallengePage("Verify you are human"))
        assertFalse(AnimezidPlaybackSupport.isUnfinishedChallengePage("Stream is ready"))
    }

    @Test
    fun classifiesMediaCandidatesWithoutTreatingSegmentsOrBlobUrlsAsLinks() {
        assertEquals(
            AnimezidPlaybackSupport.MediaKind.HLS,
            AnimezidPlaybackSupport.mediaKind("https://cdn.example/master.m3u8?token=private"),
        )
        assertEquals(
            AnimezidPlaybackSupport.MediaKind.HLS,
            AnimezidPlaybackSupport.mediaKind("https://cdn.example/dynamic", "application/vnd.apple.mpegurl"),
        )
        assertEquals(
            AnimezidPlaybackSupport.MediaKind.DASH,
            AnimezidPlaybackSupport.mediaKind("https://cdn.example/video", "application/dash+xml"),
        )
        assertEquals(
            AnimezidPlaybackSupport.MediaKind.VIDEO,
            AnimezidPlaybackSupport.mediaKind("https://cdn.example/movie.mp4?sig=private"),
        )
        assertNull(AnimezidPlaybackSupport.mediaKind("https://cdn.example/segment.ts"))
        assertNull(AnimezidPlaybackSupport.mediaKind("https://cdn.example/segment", "video/mp2t"))
        assertNull(AnimezidPlaybackSupport.mediaKind("https://cdn.example/captions.txt", "text/vtt"))
        assertNull(AnimezidPlaybackSupport.mediaKind("blob:https://player.example/id"))
    }

    @Test
    fun diagnosticHelpersReturnOnlySafeHostAndKnownProviderLabels() {
        assertEquals("nuvorel.top", AnimezidPlaybackSupport.safeHost("https://nuvorel.top/e/signed-id?token=secret"))
        assertEquals("streamruby", AnimezidPlaybackSupport.providerLogLabel("StreamRuby"))
        assertEquals("other", AnimezidPlaybackSupport.providerLogLabel("provider-with-token-secret"))
        assertEquals("embedded_web", AnimezidPlaybackSupport.sourceTypeLogLabel("embedded_web"))
    }

    @Test
    fun diagnosticWebViewAcceptsOnlySupportedAnimezidHttpHosts() {
        assertTrue(AnimezidPlaybackSupport.isAnimezidHttpUrl("https://animezid.org/watch.php?vid=abc"))
        assertTrue(AnimezidPlaybackSupport.isAnimezidHttpUrl("https://www.animezid.net/play.php"))
        assertFalse(AnimezidPlaybackSupport.isAnimezidHttpUrl("https://animezid.org.attacker.example/watch.php"))
        assertFalse(AnimezidPlaybackSupport.isAnimezidHttpUrl("javascript:alert(1)"))
        assertFalse(AnimezidPlaybackSupport.isAnimezidHttpUrl("file:///etc/passwd"))
    }

    @Test
    fun diagnosticBackButtonFindsNearestPriorAnimezidPage() {
        val history = listOf(
            "https://animezid.org/watch.php?vid=abc",
            "https://z.cdn.xbeat.space/player",
            "about:blank",
        )
        assertEquals(0, AnimezidPlaybackSupport.previousAnimezidHistoryIndex(history, 2))
        assertNull(AnimezidPlaybackSupport.previousAnimezidHistoryIndex(history, 0))
        assertNull(
            AnimezidPlaybackSupport.previousAnimezidHistoryIndex(
                listOf("https://external.example/player", "about:blank"),
                1,
            ),
        )
    }

    @Test
    fun responseDiagnosticsUseAllowlistedLabelsAndNeverReturnBodyText() {
        assertEquals("application/json", AnimezidPlaybackSupport.responseContentTypeLabel("Application/JSON; charset=utf-8"))
        assertEquals("unknown", AnimezidPlaybackSupport.responseContentTypeLabel("text/html\nCookie=secret"))
        assertEquals("cloudflare", AnimezidPlaybackSupport.responseServerLabel("cloudflare"))
        assertEquals("other", AnimezidPlaybackSupport.responseServerLabel("Apache/private-id"))
        assertEquals("challenge", AnimezidPlaybackSupport.responseMitigationLabel("challenge"))
        assertEquals("other", AnimezidPlaybackSupport.responseMitigationLabel("private-token"))
        assertEquals("proof_rejected", AnimezidPlaybackSupport.safePlaybackErrorLabel("""{"error":"invalid_playback_proof"}"""))
        assertEquals("challenge", AnimezidPlaybackSupport.safePlaybackErrorLabel("Just a moment, verify you are human"))
        assertEquals("unclassified", AnimezidPlaybackSupport.safePlaybackErrorLabel("private-response-token"))
    }
}
