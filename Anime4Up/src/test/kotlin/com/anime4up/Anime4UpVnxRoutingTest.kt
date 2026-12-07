package com.anime4up

import org.junit.Assert.assertEquals
import org.junit.Test

class Anime4UpVnxRoutingTest {
    @Test
    fun preservesSameOriginVnxPlayerOnFourKAsCapturedInAnime4upServersHar() {
        assertEquals(
            "https://4k.qqv2tio.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://4k.qqv2tio.shop/Anime4up-S1/mal/64459/12/sub/",
                "https://4k.qqv2tio.shop/episode/fool-night-12/",
            ),
        )
    }

    @Test
    fun preservesExplicitFourJPlayerOriginWhenEpisodeUsesAnotherAlias() {
        assertEquals(
            "https://4j.qmeh2db.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://4j.qmeh2db.shop/Anime4up-S1/mal/64459/12/sub/",
                "https://animee4up.com/episode/fool-night-12/",
            ),
        )
    }

    @Test
    fun preservesExplicitFourKPlayerOriginWhenEpisodeUsesAnotherAlias() {
        assertEquals(
            "https://4k.qqv2tio.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://4k.qqv2tio.shop/Anime4up-S4/mal/64459/12/sub/",
                "https://animee4up.com/episode/fool-night-12/",
            ),
        )
    }

    @Test
    fun mapsRetiredFourXPlayerMirrorToTheObservedFourJOrigin() {
        assertEquals(
            "https://4j.qmeh2db.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://4x.c1oiijc.shop/Anime4up-S1/mal/64459/12/sub/",
                "https://4k.qqv2tio.shop/episode/fool-night-12/",
            ),
        )
    }

    @Test
    fun resolvesRelativeVnxPathAgainstTrustedEpisodeOrigin() {
        assertEquals(
            "https://4k.qqv2tio.shop",
            Anime4UpVnxRouting.playerOrigin(
                "/Anime4up-S1/mal/64459/12/sub/",
                "https://4k.qqv2tio.shop/episode/fool-night-12/",
            ),
        )
    }

    @Test
    fun ignoresUntrustedPlayerHostAndFallsBackToTrustedEpisodeOrigin() {
        assertEquals(
            "https://4k.qqv2tio.shop",
            Anime4UpVnxRouting.playerOrigin(
                "https://untrusted.example/Anime4up-S1/mal/64459/12/sub/",
                "https://4k.qqv2tio.shop/episode/fool-night-12/",
            ),
        )
    }
}
