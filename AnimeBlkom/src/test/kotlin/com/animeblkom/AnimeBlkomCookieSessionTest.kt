package com.animeblkom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeBlkomCookieSessionTest {
    @Test
    fun storesOnlyCloudflareCookiesAndPreservesCookieValues() {
        val rawHeader = "site_pref=dark; cf_clearance=clearance==; __cf_bm=bot-cookie; cf_chl_rc_i=challenge-cookie"
        val session = AnimeBlkomCookieSession.createSession(
            rawHeader,
            "https://BLKOM.com:443/anime/one-piece",
            "Mobile Chrome/124",
        )

        assertEquals(
            "cf_clearance=clearance==; __cf_bm=bot-cookie; cf_chl_rc_i=challenge-cookie",
            session?.cookieHeader,
        )
        assertEquals("https://blkom.com", session?.siteOrigin)
        assertEquals("clearance==", AnimeBlkomCookieSession.clearanceValue(session?.cookieHeader))
        assertEquals("value=with=equals", AnimeBlkomCookieSession.parseCookieHeader("token=value=with=equals").single().value)
        assertEquals(
            "cf_clearance=clearance; Domain=.blkom.com; Path=/; Secure; HttpOnly",
            AnimeBlkomCookiePair("cf_clearance", "clearance").asSetCookieHeader("blkom.com"),
        )
    }

    @Test
    fun extractsSetCookiePairsWithoutAttributesAndRemovesRejectedCloudflareCookies() {
        val setCookies = listOf(
            "cf_clearance=fresh=token; Path=/; Secure; HttpOnly; SameSite=None",
            "__cf_bm=bot-cookie; Expires=Wed, 21 Oct 2030 07:28:00 GMT; Path=/",
            "site_pref=dark; Path=/; SameSite=Lax",
        )

        assertEquals(
            "cf_clearance=fresh=token; __cf_bm=bot-cookie; site_pref=dark",
            AnimeBlkomCookieSession.cookieHeaderFromSetCookieHeaders(setCookies),
        )
        assertEquals(
            listOf("cf_clearance", "__cf_bm"),
            AnimeBlkomCookieSession.cloudflareCookieNames("cf_clearance=old; __cf_bm=bot-cookie; session=site"),
        )
        assertEquals(
            "session=site",
            AnimeBlkomCookieSession.removeCloudflareCookies("cf_clearance=old; __cf_bm=bot-cookie; session=site"),
        )
        assertEquals(
            "cf_clearance=newer; __cf_bm=rotated; session=site",
            AnimeBlkomCookieSession.removeMatchingCloudflareCookies(
                "cf_clearance=newer; __cf_bm=rotated; session=site",
                "cf_clearance=old; __cf_bm=bot-cookie; session=site",
            ),
        )
        assertEquals(
            "session=site",
            AnimeBlkomCookieSession.removeMatchingCloudflareCookies(
                "cf_clearance=old; __cf_bm=bot-cookie; session=site",
                "cf_clearance=old; __cf_bm=bot-cookie",
            ),
        )
    }

    @Test
    fun requiresTwoExplicitRejectionsOfTheSameClearanceBeforeInvalidatingIt() {
        val first = "cf_clearance=token-a; __cf_bm=bot-a"
        val sameClearance = "cf_clearance=token-a; __cf_bm=bot-b"
        val rotatedClearance = "cf_clearance=token-b; __cf_bm=bot-b"

        assertFalse(
            AnimeBlkomCookieSession.isConfirmedClearanceRejection(
                first,
                sameClearance,
                firstWasDefinitiveChallenge = true,
                confirmationWasDefinitiveChallenge = false,
            ),
        )
        assertTrue(
            AnimeBlkomCookieSession.isConfirmedClearanceRejection(
                first,
                sameClearance,
                firstWasDefinitiveChallenge = true,
                confirmationWasDefinitiveChallenge = true,
            ),
        )
        assertFalse(
            AnimeBlkomCookieSession.isConfirmedClearanceRejection(
                first,
                rotatedClearance,
                firstWasDefinitiveChallenge = true,
                confirmationWasDefinitiveChallenge = true,
            ),
        )
        assertFalse(
            AnimeBlkomCookieSession.isConfirmedClearanceRejection(
                null,
                sameClearance,
                firstWasDefinitiveChallenge = true,
                confirmationWasDefinitiveChallenge = true,
            ),
        )
    }

    @Test
    fun preservesAWebViewClearanceWhenOnlyTheHttpClientReportsAChallenge() {
        val rejectedRequest = "cf_clearance=browser-token; __cf_bm=old-bot-cookie"

        assertTrue(
            AnimeBlkomCookieSession.isClearancePresentInBrowser(
                rejectedRequest,
                "cf_clearance=browser-token; __cf_bm=new-bot-cookie",
            ),
        )
        assertFalse(
            AnimeBlkomCookieSession.isClearancePresentInBrowser(
                rejectedRequest,
                "cf_clearance=rotated-token; __cf_bm=new-bot-cookie",
            ),
        )
        assertFalse(AnimeBlkomCookieSession.isClearancePresentInBrowser(rejectedRequest, "__cf_bm=bot-cookie"))
        assertFalse(AnimeBlkomCookieSession.isClearancePresentInBrowser(null, "cf_clearance=browser-token"))
    }

    @Test
    fun sessionMatchesOnlyBlkomHostsAndTheOriginalUserAgent() {
        val userAgent = "Mobile Chrome/124"
        val session = AnimeBlkomCookieSession.createSession(
            "cf_clearance=verified-token; __cf_bm=bot-cookie",
            "https://blkom.com/",
            userAgent,
        )

        assertNotNull(session)
        val verifiedSession = session!!
        assertTrue(verifiedSession.matches("https://www.blkom.com/anime/demo", "https://blkom.com", userAgent))
        assertFalse(verifiedSession.matches("https://blkom.com.evil.example/anime/demo", "https://blkom.com", userAgent))
        assertFalse(verifiedSession.matches("https://blkom.com/anime/demo", "https://other.example", userAgent))
        assertFalse(verifiedSession.matches("https://blkom.com/anime/demo", "https://blkom.com", "$userAgent changed"))
        assertFalse(verifiedSession.matches("https://www.blkom.com:8443/anime/demo", "https://blkom.com", userAgent))
        assertFalse(verifiedSession.matches("http://blkom.com/anime/demo", "https://blkom.com", userAgent))
    }

    @Test
    fun doesNotCreateAReusableSessionWithoutClearanceOrValidOrigin() {
        val userAgent = "Mobile Chrome/124"
        assertNull(AnimeBlkomCookieSession.createSession("__cf_bm=bot-cookie", "https://blkom.com", userAgent))
        assertNull(AnimeBlkomCookieSession.createSession("cf_clearance=token", "not-a-url", userAgent))
        assertNull(AnimeBlkomCookieSession.createSession("cf_clearance=token", "https://blkom.com", " "))
    }

}
