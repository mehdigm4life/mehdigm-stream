package com.anime4up

import org.junit.Assert.assertEquals
import org.junit.Test

class Anime4UpVnxRoutingTest {
    @Test
    fun prefersExplicitTrustedPlayerOriginOverTheEpisodeAlias() {
        assertEquals(
            "https://4j.qmeh2db.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://4j.qmeh2db.shop/Anime4up-S1/mal/64459/12/sub/",
                "https://animee4up.com/episode/fool-night-12/",
            ),
        )
    }

    @Test
    fun movesSameOriginVnxPathOffTheEpisodeLandingAlias() {
        assertEquals(
            "https://4j.qmeh2db.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://animee4up.com/Anime4up-S1/mal/64459/12/sub/",
                "https://animee4up.com/episode/fool-night-12/",
            ),
        )
    }

    @Test
    fun mapsLegacyVnxMirrorToTheCurrentHarObservedPlayerOrigin() {
        assertEquals(
            "https://4j.qmeh2db.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://4x.c1oiijc.shop/Anime4up-S1/mal/64459/12/sub/",
                "https://4k.qqv2tio.shop/episode/fool-night-12/",
            ),
        )
    }

    @Test
    fun preservesAnExplicitDifferentTrustedPlayerOrigin() {
        assertEquals(
            "https://4k.qqv2tio.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://4k.qqv2tio.shop/Anime4up-S1/mal/64459/12/sub/",
                "https://animee4up.com/episode/fool-night-12/",
            ),
        )
    }
}
