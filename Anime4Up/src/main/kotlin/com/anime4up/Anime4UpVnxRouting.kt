package com.anime4up

import java.net.URI
import java.util.Locale

/** Selects the Anime4Up VNX player host independently from the site's episode-page alias. */
internal object Anime4UpVnxRouting {
    const val CANONICAL_PLAYER_ORIGIN = "https://4j.qmeh2db.shop"
    private const val LEGACY_PLAYER_HOST = "4x.c1oiijc.shop"

    fun playerOrigin(playerUrl: String, episodeUrl: String?): String {
        val playerHost = runCatching { URI(playerUrl).host?.lowercase(Locale.ROOT) }.getOrNull()
        if (playerHost == LEGACY_PLAYER_HOST) return CANONICAL_PLAYER_ORIGIN

        val playerOrigin = Anime4UpSiteUrls.originOf(playerUrl)
        val episodeOrigin = Anime4UpSiteUrls.originOf(episodeUrl)

        // A4SL can return the actual VNX host (4j) even when the episode is served through
        // another rotating site alias. Preserve that explicit trusted player origin.
        if (playerOrigin == CANONICAL_PLAYER_ORIGIN) return playerOrigin
        if (playerOrigin != null && playerOrigin != episodeOrigin) return playerOrigin

        // Same-origin / legacy VNX paths were served from 4j in the Dec 7 HAR. Do not rewrite
        // them onto a different landing alias such as animee4up.com, where the player route
        // returns no playable page.
        return CANONICAL_PLAYER_ORIGIN
    }
}
