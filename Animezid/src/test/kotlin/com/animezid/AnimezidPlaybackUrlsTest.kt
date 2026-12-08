package com.animezid

import org.junit.Assert.assertEquals
import org.junit.Test

class AnimezidPlaybackUrlsTest {
    private val siteRoot = "https://animezid.org/"
    private val watchUrl = "https://animezid.org/watch.php?vid=c36b8d21c"
    private val playUrl = "https://animezid.org/play.php?vid=c36b8d21c"

    @Test
    fun convertsTheFetchedWatchRouteToTheLinkedPlayRoute() {
        assertEquals(playUrl, AnimezidPlaybackUrls.toPlayUrl(watchUrl, siteRoot))
    }

    @Test
    fun keepsTheVideoIdAndOtherQueryParametersWhenChangingRoutes() {
        assertEquals(
            "https://animezid.org/play.php?vid=c36b8d21c&from=watch#player",
            AnimezidPlaybackUrls.toPlayUrl(
                "https://animezid.org/watch.php?vid=c36b8d21c&from=watch#player",
                siteRoot
            )
        )
        assertEquals(
            "https://animezid.org/watch.php?vid=c36b8d21c&from=watch#player",
            AnimezidPlaybackUrls.toWatchUrl(
                "https://animezid.org/play.php?vid=c36b8d21c&from=watch#player",
                siteRoot
            )
        )
    }

    @Test
    fun reconstructsCanonicalRoutesWhenOnlyTheVideoIdIsPassed() {
        assertEquals(
            playUrl,
            AnimezidPlaybackUrls.toPlayUrl("vid=c36b8d21c", siteRoot)
        )
        assertEquals(
            watchUrl,
            AnimezidPlaybackUrls.toWatchUrl("vid=c36b8d21c", siteRoot)
        )
    }

    @Test
    fun leavesUnrelatedUrlsAlone() {
        val url = "https://animezid.org/series/example/"
        assertEquals(url, AnimezidPlaybackUrls.toPlayUrl(url, siteRoot))
        assertEquals(url, AnimezidPlaybackUrls.toWatchUrl(url, siteRoot))
    }
}
