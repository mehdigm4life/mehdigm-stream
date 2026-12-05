package com.faselhd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudflareChallengeDetectionTest {
    @Test
    fun detectsCloudflareManagedChallengeMarkup() {
        val html = """
            <html><head><title>Just a moment...</title></head>
            <body><div id="cf-chl-widget">Checking your browser</div></body></html>
        """.trimIndent()

        assertTrue(CloudflareSolver.isCloudflareChallengePage("Just a moment...", html))
    }

    @Test
    fun detectsTurnstileHumanVerification() {
        val html = """
            <html><body><div class="cf-turnstile"></div>
            <p>Verify you are human</p></body></html>
        """.trimIndent()

        assertTrue(CloudflareSolver.isCloudflareChallengePage("", html))
    }

    @Test
    fun doesNotRejectNormalSiteContentThatMentionsCloudflare() {
        val html = "<html><body>Our CDN uses Cloudflare.</body></html>"

        assertFalse(CloudflareSolver.isCloudflareChallengePage("FaselHD", html))
    }

    @Test
    fun allowsConfirmationOnTheCurrentPageWithoutRequiringTheStartingUrl() {
        val faselPlusOverlay = """
            <html><body><div class="plus-modal">
            <h1>+FASEL</h1><p>استمتع بالمشاهدة بدون إعلانات</p>
            </div></body></html>
        """.trimIndent()

        assertTrue(
            CloudflareSolver.isReadyForManualConfirmation(
                readyState = "complete",
                title = "فاصل إعلاني",
                html = faselPlusOverlay,
            ),
        )
    }

    @Test
    fun doesNotAllowConfirmationWhileCloudflareChallengeIsStillVisible() {
        val challenge = "<html><title>Just a moment...</title><body>Checking your browser</body></html>"

        assertFalse(
            CloudflareSolver.isReadyForManualConfirmation(
                readyState = "complete",
                title = "Just a moment...",
                html = challenge,
            ),
        )
    }

    @Test
    fun waitsForTheCurrentPageToFinishLoading() {
        assertFalse(
            CloudflareSolver.isReadyForManualConfirmation(
                readyState = "loading",
                title = "FaselHD",
                html = "<html><body>Content</body></html>",
            ),
        )
    }

    @Test
    fun treatsVerificationBlockStatusesAsAnActiveChallenge() {
        assertTrue(CloudflareSolver.isVerificationBlockedStatus(403))
        assertTrue(CloudflareSolver.isVerificationBlockedStatus(429))
        assertTrue(CloudflareSolver.isVerificationBlockedStatus(503))
        assertFalse(CloudflareSolver.isVerificationBlockedStatus(404))
        assertFalse(CloudflareSolver.isVerificationBlockedStatus(null))
    }

    @Test
    fun requestsRecheckAfterAnotherOrRecentVerificationBeforeOpeningAnotherWebView() {
        var nowMs = 1_000L
        val state = CloudflareVerificationState(clockMs = { nowMs })
        val firstRequestVersion = state.snapshot()
        val queuedRequestVersion = state.snapshot()

        assertFalse(state.needsRecheckAfterWaiting(firstRequestVersion))
        state.recordVerifiedSession()
        assertTrue(state.needsRecheckAfterWaiting(firstRequestVersion))
        assertTrue(state.needsRecheckAfterWaiting(queuedRequestVersion))
        assertTrue(state.needsRecheckAfterWaiting(state.snapshot()))

        nowMs += 10_001L
        assertFalse(state.needsRecheckAfterWaiting(state.snapshot()))
    }

    @Test
    fun recognizesWhenWebViewIsAlreadyAtTheOriginalChallengePage() {
        assertTrue(
            CloudflareSolver.isSamePageUrl(
                "https://FaselHD.example:443/episode/123/#player",
                "https://faselhd.example/episode/123",
            ),
        )
        assertFalse(
            CloudflareSolver.isSamePageUrl(
                "https://faselhd.example/episode/123",
                "https://faselhd.example/episode/124",
            ),
        )
        assertFalse(
            CloudflareSolver.isSamePageUrl(
                "https://faselhd.example/episode/123?source=one",
                "https://faselhd.example/episode/123?source=two",
            ),
        )
        assertTrue(
            CloudflareSolver.isSameOriginUrl(
                "https://faselhd.example/episode/123",
                "https://faselhd.example/",
            ),
        )
        assertFalse(
            CloudflareSolver.isSameOriginUrl(
                "https://faselhd.example/episode/123",
                "https://other.example/",
            ),
        )
        assertTrue(
            CloudflareSolver.shouldAutoContinueInitialPage(
                pageUrl = "https://faselhd.example/",
                targetUrl = "https://faselhd.example/watch/123",
                finishedUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
            ),
        )
        assertFalse(
            CloudflareSolver.shouldAutoContinueInitialPage(
                pageUrl = "https://faselhd.example/",
                targetUrl = "https://faselhd.example/watch/123",
                finishedUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = true,
            ),
        )
    }

    @Test
    fun oneConfirmationReturnsToOriginalChallengeUrlAndCompletesAutomatically() {
        val challengeUrl = "https://faselhd.example/episode/123"
        val progress = ManualVerificationProgress(challengeUrl)

        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
        assertEquals(challengeUrl, progress.requestConfirmation())
        assertNull(progress.requestConfirmation())
        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
        assertTrue(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
    }

    @Test
    fun keepsMonitoringUntilCloudflareChallengeDisappears() {
        val challengeUrl = "https://faselhd.example/"
        val progress = ManualVerificationProgress(challengeUrl)
        assertEquals(challengeUrl, progress.requestConfirmation())

        assertFalse(progress.observePage(challengeUrl, isReady = false, challengeActive = true))
        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = true))
        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
        assertTrue(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
    }

    @Test
    fun requiresTheSameReadyPageToRemainStableBeforeCompleting() {
        val progress = ManualVerificationProgress("https://faselhd.example/")
        progress.requestConfirmation()

        assertFalse(progress.observePage("https://faselhd.example/", isReady = true, challengeActive = false))
        assertFalse(progress.observePage("https://faselhd.example/login", isReady = true, challengeActive = false))
        assertFalse(progress.observePage("https://faselhd.example/login", isReady = false, challengeActive = false))
        assertFalse(progress.observePage("https://faselhd.example/login", isReady = true, challengeActive = false))
        assertTrue(progress.observePage("https://faselhd.example/login", isReady = true, challengeActive = false))
    }
}
