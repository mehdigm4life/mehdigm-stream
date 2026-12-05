package com.faselhd

import org.junit.Assert.assertFalse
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
}
