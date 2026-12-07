package com.shahid4u

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Shahid4uNetworkTest {
    @Test
    fun recognizesConfiguredSiteHostsWithoutAcceptingLookalikes() {
        assertTrue(Shahid4uNetwork.isShahid4uHost("shiid4u.info"))
        assertTrue(Shahid4uNetwork.isShahid4uHost("www.shiid4u.info"))
        assertTrue(Shahid4uNetwork.isShahid4uHost("shaeed4u.net"))
        assertTrue(Shahid4uNetwork.isShahid4uHost("www.shaeed4u.net"))
        assertTrue(Shahid4uNetwork.isShahid4uHost("shahied-4u.net"))
        assertTrue(Shahid4uNetwork.isShahid4uHost("www.shahied-4u.net"))
        assertTrue(Shahid4uNetwork.isShahid4uHost("cdn.shah4u.name"))
        assertFalse(Shahid4uNetwork.isShahid4uHost("notshahied-4u.net"))
        assertFalse(Shahid4uNetwork.isShahid4uHost("shiid4u.info.attacker.example"))
        assertFalse(Shahid4uNetwork.isShahid4uHost("shaeed4u.net.attacker.example"))
        assertFalse(Shahid4uNetwork.isShahid4uHost("shahied-4u.net.attacker.example"))
    }

    @Test
    fun usesCurrentSiteDomainAndBrandFromTheObservedRedirect() {
        assertEquals("https://shiid4u.info", Shahid4uNetwork.DEFAULT_MAIN_URL)
        val html = "<title>Shiid4u</title>" + "x".repeat(1500)
        assertTrue(Shahid4uNetwork.isValidShahid4uHtml(200, html))
    }

    @Test
    fun normalizesOnlyVerifiedShahid4uRedirectTargets() {
        assertEquals(
            "https://www.shaeed4u.net",
            Shahid4uNetwork.normalizeShahid4uDomainUrl("http://www.shaeed4u.net/catalog")
        )
        assertNull(Shahid4uNetwork.normalizeShahid4uDomainUrl("https://shiid4u.info.attacker.example/"))
        assertNull(Shahid4uNetwork.normalizeShahid4uDomainUrl("https://attacker.example/"))
        assertNull(Shahid4uNetwork.normalizeShahid4uDomainUrl("javascript:alert(1)"))
    }

    @Test
    fun rebasesSiteRoutesToTheNewDomainAndPreservesTheirPathAndQuery() {
        assertEquals(
            "https://shahied-4u.net/watch/a-title?season=2",
            Shahid4uNetwork.rebaseShahid4uUrl(
                "https://shiid4u.info/watch/a-title?season=2",
                "https://shahied-4u.net/"
            )
        )
        assertNull(
            Shahid4uNetwork.rebaseShahid4uUrl(
                "https://attacker.example/watch/a-title",
                "https://shahied-4u.net/"
            )
        )
    }

    @Test
    fun extractsVisibleExternalIframeAndResolvesProtocolRelativeUrl() {
        val html = """
            <html><body><iframe src="//voe.sx/e/sample"></iframe></body></html>
        """.trimIndent()

        assertEquals(
            "https://voe.sx/e/sample",
            Shahid4uNetwork.extractExternalFrameUrl(html, "https://shahied-4u.net/m/sample")
        )
    }

    @Test
    fun skipsHiddenAndHoneytokenFrames() {
        val html = """
            <div style="display:none"><iframe src="https://ad.example/e/trap"></iframe></div>
            <div data-honeytoken><iframe src="https://trap.example/e/trap"></iframe></div>
            <iframe src="https://uqload.vc/e/video.html"></iframe>
        """.trimIndent()

        assertEquals(
            "https://uqload.vc/e/video.html",
            Shahid4uNetwork.extractExternalFrameUrl(html, "https://shahied-4u.net/m/sample")
        )
    }

    @Test
    fun recognizesTheCapturedVoeMirrorAsTheSameProviderFamily() {
        assertEquals("voe:sample", Shahid4uExtractors.canonicalVideoKey("https://loritrainingstate.com/e/sample"))
    }

    @Test
    fun doesNotExecuteOrFollowScriptRedirects() {
        val html = """<script>window.location.replace('https://voe.sx/e/sample')</script>"""

        assertNull(
            Shahid4uNetwork.extractExternalFrameUrl(html, "https://shahied-4u.net/m/sample")
        )
    }

    @Test
    fun rejectsInternalAndCanaryTargets() {
        val internalHtml = """<iframe src="https://shahied-4u.net/m/next"></iframe>"""
        val canaryHtml = """<iframe src="https://media.example/media/watch/trap"></iframe>"""

        assertNull(
            Shahid4uNetwork.extractExternalFrameUrl(internalHtml, "https://shahied-4u.net/m/sample")
        )
        assertNull(
            Shahid4uNetwork.extractExternalFrameUrl(canaryHtml, "https://shahied-4u.net/m/sample")
        )
    }
}
