package com.animezid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnimezidPlaybackCookiesTest {
    @Test
    fun parsesCookiesActuallySentOnThePageRequest() {
        assertEquals(
            linkedMapOf("PHPSESSID" to "session", "watched_video_list" to "video=a=b"),
            AnimezidPlaybackCookies.parseCookieHeader(
                "PHPSESSID=session; watched_video_list=video=a=b; empty=; malformed",
            ),
        )
        assertEquals(emptyMap<String, String>(), AnimezidPlaybackCookies.parseCookieHeader(null))
    }

    @Test
    fun keepsWatchPageCookiesAndAppliesRotatedSessionCookies() {
        assertEquals(
            "PHPSESSID=new-session; watched_video_list=watched; other=value",
            AnimezidPlaybackCookies.merge(
                "PHPSESSID=old-session; watched_video_list=watched",
                linkedMapOf("PHPSESSID" to "new-session", "other" to "value")
            )
        )
    }

    @Test
    fun ignoresMalformedAndBlankCookiesWithoutDroppingExistingOnes() {
        assertEquals(
            "PHPSESSID=session",
            AnimezidPlaybackCookies.merge(
                "PHPSESSID=session; malformed; empty=",
                mapOf("watched_video_list" to " ", "" to "ignored")
            )
        )
    }

    @Test
    fun returnsNullWhenThereAreNoUsableCookies() {
        assertNull(AnimezidPlaybackCookies.merge(null, emptyMap()))
        assertNull(AnimezidPlaybackCookies.merge("not-a-cookie", emptyMap()))
    }
}
