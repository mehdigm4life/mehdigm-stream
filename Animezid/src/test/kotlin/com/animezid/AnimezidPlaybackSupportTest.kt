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
    fun hiddenPlayerWebViewAllowsOnlyProviderCloudflareAndKnownDoodMirrors() {
        assertTrue(
            AnimezidPlaybackSupport.isAllowedChallengeWebViewNavigation(
                "https://edge.playmogo.com/e/media",
                "playmogo.com",
                "DoodStream",
            ),
        )
        assertTrue(
            AnimezidPlaybackSupport.isAllowedChallengeWebViewNavigation(
                "https://dsvplay.com/e/media",
                "playmogo.com",
                "Playmogo",
            ),
        )
        assertTrue(AnimezidPlaybackSupport.isDoodStreamPlayer("unknown source", "https://playmogo.com/e/media"))
        assertTrue(
            AnimezidPlaybackSupport.isAllowedChallengeWebViewNavigation(
                "https://dsvplay.com/e/media",
                "playmogo.com",
                "unknown source",
            ),
        )
        assertFalse(AnimezidPlaybackSupport.isDoodStreamPlayer("unknown source", "https://player.example/e/media"))
        assertTrue(
            AnimezidPlaybackSupport.isAllowedChallengeWebViewNavigation(
                "https://challenges.cloudflare.com/turnstile",
                "playmogo.com",
                "DoodStream",
            ),
        )
        assertFalse(
            AnimezidPlaybackSupport.isAllowedChallengeWebViewNavigation(
                "https://playmogo.com.attacker.example/e/media",
                "playmogo.com",
                "DoodStream",
            ),
        )
        assertFalse(
            AnimezidPlaybackSupport.isAllowedChallengeWebViewNavigation(
                "https://dsvplay.com/e/media",
                "uqload.vc",
                "Uqload",
            ),
        )
        assertFalse(
            AnimezidPlaybackSupport.isAllowedChallengeWebViewNavigation(
                "javascript:alert(1)",
                "playmogo.com",
                "DoodStream",
            ),
        )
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
    fun browserFallbackAcceptsOnlyStreamRubyHlsPlaylists() {
        assertTrue(
            AnimezidPlaybackSupport.isStreamRubyHlsUrl(
                "https://rap7c5roebejl0.streamruby.net/master.m3u8?token=private",
            ),
        )
        assertTrue(
            AnimezidPlaybackSupport.isStreamRubyHlsUrl(
                "https://streamruby.com/private/playlist.m3u8",
            ),
        )
        assertFalse(AnimezidPlaybackSupport.isStreamRubyHlsUrl("https://n2j9y0x0.bxcdn.net/master.m3u8"))
        assertFalse(AnimezidPlaybackSupport.isStreamRubyHlsUrl("https://streamruby.net.attacker.example/master.m3u8"))
        assertFalse(AnimezidPlaybackSupport.isStreamRubyHlsUrl("https://rap7c5roebejl0.streamruby.net/movie.mp4"))
    }

    @Test
    fun browserPageScanChoosesOnlyTheFirstAllowedStreamRubyPlaylist() {
        val allowed = "https://rap7c5roebejl0.streamruby.net/master.m3u8?sig=private"
        assertEquals(
            allowed,
            AnimezidPlaybackSupport.firstStreamRubyHlsUrl(
                listOf(
                    "https://n2j9y0x0.bxcdn.net/master.m3u8",
                    "https://streamruby.net.attacker.example/master.m3u8",
                    allowed,
                    "https://streamruby.com/other.m3u8",
                ),
            ),
        )
        assertNull(
            AnimezidPlaybackSupport.firstStreamRubyHlsUrl(
                listOf("https://cdn.example/master.m3u8", "https://streamruby.net/movie.mp4"),
            ),
        )
    }

    @Test
    fun browserMediaHeadersForwardFetchContextButNotCredentialsOrHopByHopHeaders() {
        assertEquals(
            mapOf(
                "Sec-Fetch-Site" to "cross-site",
                "Sec-Fetch-Mode" to "cors",
                "Accept-Language" to "ar,en-US;q=0.9",
                "Sec-CH-UA-Mobile" to "?1",
            ),
            AnimezidPlaybackSupport.safeBrowserMediaHeaders(
                linkedMapOf(
                    "sec-fetch-site" to "cross-site",
                    "Sec-Fetch-Mode" to "cors",
                    "Accept-Language" to "ar,en-US;q=0.9",
                    "sec-ch-ua-mobile" to "?1",
                    "Cookie" to "private-cookie",
                    "Authorization" to "Bearer private-token",
                    "Host" to "untrusted.example",
                    "Connection" to "keep-alive",
                ),
            ),
        )
        assertTrue(
            AnimezidPlaybackSupport.safeBrowserMediaHeaders(
                mapOf(
                    "Sec-Fetch-Site" to "cross-site\r\nCookie: injected",
                    "Sec-Fetch-Mode" to " ",
                    "Sec-CH-UA" to "x".repeat(513),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun diagnosticHelpersReturnOnlySafeHostAndKnownProviderLabels() {
        assertEquals("nuvorel.top", AnimezidPlaybackSupport.safeHost("https://nuvorel.top/e/signed-id?token=secret"))
        assertEquals("player.example", AnimezidPlaybackSupport.safeHost("blob:https://player.example/opaque-id"))
        assertEquals("streamruby", AnimezidPlaybackSupport.providerLogLabel("StreamRuby"))
        assertEquals("doodstream", AnimezidPlaybackSupport.providerLogLabel("Playmogo"))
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
    fun webViewDiagnosticsLabelOnlySafeRoutesSchemesAndRelevantResources() {
        assertEquals("play.php", AnimezidPlaybackSupport.safeWebViewPageLabel("https://animezid.org/play.php?vid=private"))
        assertEquals("watch.php", AnimezidPlaybackSupport.safeWebViewPageLabel("https://animezid.org/watch.php?vid=private"))
        assertEquals("other", AnimezidPlaybackSupport.safeWebViewPageLabel("https://player.example/signed/path?token=private"))
        assertEquals("blank", AnimezidPlaybackSupport.safeWebViewPageLabel("about:blank"))
        assertEquals("other", AnimezidPlaybackSupport.safeWebViewPageLabel("about:srcdoc"))
        assertEquals("about", AnimezidPlaybackSupport.safeWebViewSchemeLabel("about:blank"))
        assertEquals("intent", AnimezidPlaybackSupport.safeWebViewSchemeLabel("intent://player.example/open#Intent;end"))
        assertEquals("other", AnimezidPlaybackSupport.safeWebViewSchemeLabel("custom-scheme:value"))
        assertEquals("hls", AnimezidPlaybackSupport.webViewResourceLabel("https://cdn.example/master.m3u8?token=private"))
        assertEquals("html", AnimezidPlaybackSupport.webViewResourceLabel("https://player.example/frame.php", "text/html"))
        assertEquals("javascript", AnimezidPlaybackSupport.webViewResourceLabel("https://cdn.example/player.js"))
        assertTrue(AnimezidPlaybackSupport.shouldLogWebViewFailure(403, "GET", false, "javascript"))
        assertTrue(AnimezidPlaybackSupport.shouldLogWebViewFailure(404, "GET", false, "html"))
        assertTrue(AnimezidPlaybackSupport.shouldLogWebViewFailure(404, "POST", false, "other"))
        assertTrue(AnimezidPlaybackSupport.shouldLogWebViewFailure(503, "GET", false, "other"))
        assertFalse(AnimezidPlaybackSupport.shouldLogWebViewFailure(404, "GET", false, "other"))
    }

    @Test
    fun webViewDiagnosticMessagesRedactUrlsSecretsAndControlCharacters() {
        val message = AnimezidPlaybackSupport.safeWebViewDiagnosticMessage(
            "Uncaught TypeError: token=private-token at https://media.example/player.js?sig=secret\nnext line",
        )
        assertTrue(message.startsWith("Uncaught TypeError"))
        assertTrue("[url]" in message)
        assertTrue("token=[redacted]" in message)
        assertFalse("private-token" in message)
        assertFalse("media.example" in message)
        assertFalse('\n' in message)
        assertTrue(AnimezidPlaybackSupport.safeWebViewDiagnosticMessage("Bearer super-secret") == "Bearer [redacted]")
    }

    @Test
    fun webViewPageSnapshotAcceptsOnlyBoundedNumericMetrics() {
        assertEquals(
            "ready=complete body_children=3 body_text_chars=52 iframes=1 videos=1 " +
                "video_ready=4 video_network=1 video_error=0",
            AnimezidPlaybackSupport.safeWebViewDocumentSummary("\"complete,3,52,1,1,4,1,0\""),
        )
        assertNull(AnimezidPlaybackSupport.safeWebViewDocumentSummary("\"complete,3,private,1,1,4,1,0\""))
        assertNull(AnimezidPlaybackSupport.safeWebViewDocumentSummary(null))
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
    fun parsesOnlyBoundedNumericRetryAfterValues() {
        assertEquals(114L, AnimezidPlaybackSupport.retryAfterSeconds("114"))
        assertEquals(0L, AnimezidPlaybackSupport.retryAfterSeconds("0"))
        assertEquals(86_400L, AnimezidPlaybackSupport.retryAfterSeconds("86400"))
        assertNull(AnimezidPlaybackSupport.retryAfterSeconds("-1"))
        assertNull(AnimezidPlaybackSupport.retryAfterSeconds("86401"))
        assertNull(AnimezidPlaybackSupport.retryAfterSeconds("Wed, 21 Oct 2015 07:28:00 GMT"))
        assertNull(AnimezidPlaybackSupport.retryAfterSeconds("private-value"))
    }

    @Test
    fun identifiesHttpAndApiRateLimitsAsStopSignals() {
        assertTrue(AnimezidPlaybackSupport.isRateLimited(429, "unclassified"))
        assertTrue(AnimezidPlaybackSupport.isRateLimited(201, "rate_limited"))
        assertTrue(AnimezidPlaybackSupport.isRateLimited(200, "RATE_LIMITED"))
        assertFalse(AnimezidPlaybackSupport.isRateLimited(403, "forbidden"))
        assertFalse(AnimezidPlaybackSupport.isRateLimited(200, null))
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
        assertEquals("rate_limited", AnimezidPlaybackSupport.safePlaybackErrorLabel("""{"error":"rate_limited"}"""))
        assertEquals("forbidden", AnimezidPlaybackSupport.safePlaybackErrorLabel("""{"error":"forbidden"}"""))
        assertFalse(
            AnimezidPlaybackSupport.isCloudflareChallenge(
                statusCode = 403,
                body = """{"error":"forbidden"}""",
                server = "cloudflare",
            ),
        )
        assertEquals("challenge", AnimezidPlaybackSupport.safePlaybackErrorLabel("Just a moment, verify you are human"))
        assertEquals("unclassified", AnimezidPlaybackSupport.safePlaybackErrorLabel("private-response-token"))
    }
}
