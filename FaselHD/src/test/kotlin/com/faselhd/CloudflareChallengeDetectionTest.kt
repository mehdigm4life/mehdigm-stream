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
    fun allowsOnlyOneVerificationPerCloudStreamSessionAndResetsOnReentry() {
        val state = CloudflareSessionState()
        val firstSession = state.currentSession()

        assertFalse(state.isVerified(firstSession))
        assertTrue(state.beginVerification(firstSession))
        assertFalse(state.beginVerification(firstSession))
        assertTrue(state.markVerified(firstSession))
        assertTrue(state.isVerified(firstSession))
        assertFalse(state.beginVerification(firstSession))

        val nextSession = state.startNewSession()
        assertTrue(nextSession > firstSession)
        assertFalse(state.isVerified(nextSession))
        assertTrue(state.beginVerification(nextSession))
    }

    @Test
    fun cancelledPromptCannotReopenUntilACompletelyNewSession() {
        val state = CloudflareSessionState()
        val session = state.currentSession()

        assertTrue(state.beginVerification(session))
        // Cancellation leaves the session attempted but unverified.
        assertFalse(state.isVerified(session))
        assertFalse(state.beginVerification(session))

        val nextSession = state.startNewSession()
        assertTrue(state.beginVerification(nextSession))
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
                challengeActive = false,
                requireManualConfirmation = true,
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
    fun oneConfirmationWaitsForMinimumLoadAndStabilityWindows() {
        var nowMs = 0L
        val challengeUrl = "https://faselhd.example/episode/123"
        val progress = ManualVerificationProgress(
            challengeUrl = challengeUrl,
            minimumSettleMs = 3_000L,
            stablePageMs = 1_000L,
            networkIdleMs = 1_000L,
            domQuietMsRequired = 1_000L,
            clockMs = { nowMs },
        )

        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
        assertEquals(challengeUrl, progress.requestConfirmation())
        assertNull(progress.requestConfirmation())
        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
        nowMs = 1_000L
        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
        nowMs = 2_000L
        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
        nowMs = 3_000L
        assertTrue(progress.observePage(challengeUrl, isReady = true, challengeActive = false))
    }

    @Test
    fun waitsForRequestsImagesAndContentChangesBeforeClosing() {
        var nowMs = 0L
        val progress = ManualVerificationProgress(
            challengeUrl = "https://faselhd.example/",
            minimumSettleMs = 5_000L,
            stablePageMs = 1_500L,
            networkIdleMs = 1_000L,
            domQuietMsRequired = 1_000L,
            clockMs = { nowMs },
        )
        progress.requestConfirmation()

        assertFalse(
            progress.observePage(
                pageUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
                pendingRequests = 2,
                networkActivityToken = 10L,
                nowMs = nowMs,
            ),
        )
        nowMs = 2_000L
        assertFalse(
            progress.observePage(
                pageUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
                networkActivityToken = 20L,
                nowMs = nowMs,
            ),
        )
        nowMs = 3_000L
        assertFalse(
            progress.observePage(
                pageUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
                unfinishedImages = 1,
                networkActivityToken = 20L,
                nowMs = nowMs,
            ),
        )
        nowMs = 4_500L
        assertFalse(
            progress.observePage(
                pageUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
                contentSignature = "five-cards-loaded",
                networkActivityToken = 30L,
                nowMs = nowMs,
            ),
        )
        nowMs = 5_500L
        assertFalse(
            progress.observePage(
                pageUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
                contentSignature = "five-cards-loaded",
                networkActivityToken = 30L,
                nowMs = nowMs,
            ),
        )
        nowMs = 7_000L
        assertTrue(
            progress.observePage(
                pageUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
                contentSignature = "five-cards-loaded",
                networkActivityToken = 30L,
                nowMs = nowMs,
            ),
        )
    }

    @Test
    fun waitsForWebViewProgressAndQuietDomBeforeClosing() {
        var nowMs = 0L
        val progress = ManualVerificationProgress(
            challengeUrl = "https://faselhd.example/",
            minimumSettleMs = 3_000L,
            stablePageMs = 1_000L,
            networkIdleMs = 1_000L,
            domQuietMsRequired = 1_000L,
            clockMs = { nowMs },
        )
        progress.requestConfirmation()

        assertFalse(
            progress.observePage(
                pageUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
                webViewProgress = 75,
                nowMs = nowMs,
            ),
        )
        nowMs = 1_000L
        assertFalse(
            progress.observePage(
                pageUrl = "https://faselhd.example/",
                isReady = true,
                challengeActive = false,
                domQuietForMs = 500L,
                nowMs = nowMs,
            ),
        )
        nowMs = 2_000L
        assertFalse(progress.observePage("https://faselhd.example/", isReady = true, challengeActive = false, nowMs = nowMs))
        nowMs = 3_000L
        assertTrue(progress.observePage("https://faselhd.example/", isReady = true, challengeActive = false, nowMs = nowMs))
    }

    @Test
    fun keepsMonitoringUntilCloudflareChallengeDisappears() {
        var nowMs = 0L
        val challengeUrl = "https://faselhd.example/"
        val progress = ManualVerificationProgress(
            challengeUrl = challengeUrl,
            minimumSettleMs = 2_000L,
            stablePageMs = 1_000L,
            networkIdleMs = 1_000L,
            domQuietMsRequired = 1_000L,
            clockMs = { nowMs },
        )
        assertEquals(challengeUrl, progress.requestConfirmation())

        assertFalse(progress.observePage(challengeUrl, isReady = false, challengeActive = true, nowMs = nowMs))
        nowMs = 1_000L
        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = true, nowMs = nowMs))
        nowMs = 2_000L
        assertFalse(progress.observePage(challengeUrl, isReady = true, challengeActive = false, nowMs = nowMs))
        nowMs = 3_000L
        assertTrue(progress.observePage(challengeUrl, isReady = true, challengeActive = false, nowMs = nowMs))
    }

    @Test
    fun requiresTheSameReadyPageAndDomToRemainStableBeforeCompleting() {
        var nowMs = 0L
        val progress = ManualVerificationProgress(
            challengeUrl = "https://faselhd.example/",
            minimumSettleMs = 2_500L,
            stablePageMs = 1_000L,
            networkIdleMs = 1_000L,
            domQuietMsRequired = 1_000L,
            clockMs = { nowMs },
        )
        progress.requestConfirmation()

        assertFalse(progress.observePage("https://faselhd.example/", isReady = true, challengeActive = false, nowMs = nowMs))
        nowMs = 1_000L
        assertFalse(progress.observePage("https://faselhd.example/login", isReady = true, challengeActive = false, nowMs = nowMs))
        nowMs = 1_500L
        assertFalse(progress.observePage("https://faselhd.example/login", isReady = false, challengeActive = false, nowMs = nowMs))
        nowMs = 2_000L
        assertFalse(progress.observePage("https://faselhd.example/login", isReady = true, challengeActive = false, nowMs = nowMs))
        nowMs = 2_500L
        assertFalse(progress.observePage("https://faselhd.example/login", isReady = true, challengeActive = false, nowMs = nowMs))
        nowMs = 3_000L
        assertTrue(progress.observePage("https://faselhd.example/login", isReady = true, challengeActive = false, nowMs = nowMs))
    }
}
