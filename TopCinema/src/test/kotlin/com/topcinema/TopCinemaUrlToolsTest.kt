package com.topcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TopCinemaUrlToolsTest {
    private val primaryHost = "topcinema.io"
    private val activeOrigin = "https://topcinema-new.example"
    private val knownHosts = setOf("topcinema.io", "topcinema-old.example")

    @Test
    fun extractsAnyHttpOrHttpsRedirectOriginAndDropsItsPath() {
        assertEquals(
            "https://unlisted-mirror.example",
            TopCinemaUrlTools.originOf("https://unlisted-mirror.example/catalog/movie/?page=2")
        )
        assertEquals(
            "http://new-host.example:8080",
            TopCinemaUrlTools.originOf("http://new-host.example:8080/watch")
        )
        assertNull(TopCinemaUrlTools.originOf("javascript:alert(1)"))
        assertNull(TopCinemaUrlTools.originOf("https://user:password@mirror.example/"))
    }

    @Test
    fun rebasesPrimaryAndPreviouslyDiscoveredSiteUrlsToTheCurrentOrigin() {
        assertEquals(
            "$activeOrigin/series/example/?season=2#episodes",
            TopCinemaUrlTools.resolveSiteUrl(
                "https://topcinema-old.example/series/example/?season=2#episodes",
                activeOrigin,
                primaryHost,
                knownHosts
            )
        )
        assertEquals(
            "$activeOrigin/movie/example/",
            TopCinemaUrlTools.resolveSiteUrl(
                "/movie/example/",
                activeOrigin,
                primaryHost,
                knownHosts
            )
        )
    }

    @Test
    fun leavesUnrelatedExternalHostsUntouchedAndDoesNotTrustLookalikes() {
        val external = "https://video-host.example/embed/123"
        assertEquals(
            external,
            TopCinemaUrlTools.resolveSiteUrl(external, activeOrigin, primaryHost, knownHosts)
        )
        assertFalse(TopCinemaUrlTools.isSiteUrl(external, activeOrigin, primaryHost, knownHosts))
        assertFalse(
            TopCinemaUrlTools.isSiteUrl(
                "https://topcinema.io.attacker.example/movie/",
                activeOrigin,
                primaryHost,
                knownHosts
            )
        )
    }

    @Test
    fun checksExactKnownHostsAndAppendsPlaybackRoutesWithoutLosingQueries() {
        assertTrue(
            TopCinemaUrlTools.isSiteUrl(
                "https://topcinema-old.example/movie/example/",
                activeOrigin,
                primaryHost,
                knownHosts
            )
        )
        assertEquals(
            "$activeOrigin/movie/example/watch/?token=1",
            TopCinemaUrlTools.appendPathSegment(
                "$activeOrigin/movie/example/?token=1",
                "watch"
            )
        )
    }
}
