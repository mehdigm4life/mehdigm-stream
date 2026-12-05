package com.anime3rb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Anime3rbCookieSessionTest {
    @Test
    fun persistsOnlyCloudflareCookiesAndPreservesCookieValues() {
        val session = Anime3rbCookieSession.createSession(
            "site_pref=dark; cf_clearance=clearance==; __cf_bm=bot-cookie; cf_chl_rc_i=challenge-cookie; token=value=with=equals",
            "https://ANIME3RB.com:443/episode/demo/1",
            "Mobile Chrome/124",
        )

        assertEquals(
            "cf_clearance=clearance==; __cf_bm=bot-cookie; cf_chl_rc_i=challenge-cookie",
            session?.cookieHeader,
        )
        assertEquals("https://anime3rb.com", session?.siteOrigin)
        assertEquals("clearance==", Anime3rbCookieSession.clearanceValue(session?.cookieHeader))
        assertEquals("value=with=equals", Anime3rbCookieSession.parseCookieHeader("token=value=with=equals").single().value)
        assertEquals(
            "site_pref=dark; token=value=with=equals",
            Anime3rbCookieSession.removeCloudflareCookies(
                "site_pref=dark; cf_clearance=clearance==; __cf_bm=bot-cookie; token=value=with=equals",
            ),
        )
    }

    @Test
    fun reusesTheSnapshotOnlyForAnime3rbAndTheOriginalUserAgent() {
        val userAgent = "Mobile Chrome/124"
        val session = Anime3rbCookieSession.createSession(
            "site_pref=dark; cf_clearance=verified-token; __cf_bm=bot-cookie",
            "https://anime3rb.com/",
            userAgent,
        )

        assertNotNull(session)
        val verifiedSession = session!!
        assertTrue(verifiedSession.matches("https://www.anime3rb.com/anime/demo", "https://anime3rb.com", userAgent))
        assertFalse(verifiedSession.matches("https://anime3rb.com.evil.example/anime/demo", "https://anime3rb.com", userAgent))
        assertFalse(verifiedSession.matches("https://anime3rb.com/anime/demo", "https://other.example", userAgent))
        assertFalse(verifiedSession.matches("https://anime3rb.com/anime/demo", "https://anime3rb.com", "$userAgent changed"))
        assertFalse(verifiedSession.matches("https://www.anime3rb.com:8443/anime/demo", "https://anime3rb.com", userAgent))
        assertFalse(verifiedSession.matches("http://anime3rb.com/anime/demo", "https://anime3rb.com", userAgent))
    }

    @Test
    fun requiresClearanceAndValidSessionMetadata() {
        val userAgent = "Mobile Chrome/124"
        assertNull(Anime3rbCookieSession.createSession("__cf_bm=bot-cookie", "https://anime3rb.com", userAgent))
        assertNull(Anime3rbCookieSession.createSession("cf_clearance=token", "not-a-url", userAgent))
        assertNull(Anime3rbCookieSession.createSession("cf_clearance=token", "https://anime3rb.com", " "))
    }
}
