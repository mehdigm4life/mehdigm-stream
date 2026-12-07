package com.anime4up

import java.net.URI
import java.util.Locale

/** Chooses the trusted VNX player host independently from the current episode-page alias. */
internal object Anime4UpVnxRouting {
    const val LEGACY_VNX_PLAYER_ORIGIN = "https://4j.qmeh2db.shop"
    private const val LEGACY_PLAYER_HOST = "4x.c1oiijc.shop"

    fun playerOrigin(playerUrl: String, episodeUrl: String?): String {
        val normalizedPlayerUrl = if (playerUrl.startsWith("//")) "https:$playerUrl" else playerUrl
        val playerHost = runCatching { URI(normalizedPlayerUrl).host?.lowercase(Locale.ROOT) }.getOrNull()

        // Older A4SL records use this retired player mirror. The HAR confirms its current VNX
        // replacement, while newer records should keep whichever trusted origin A4SL returned.
        if (playerHost == LEGACY_PLAYER_HOST) return LEGACY_VNX_PLAYER_ORIGIN

        // A4SL has returned working VNX pages on both 4j and 4k. Never overwrite an explicit
        // trusted player origin just because it matches the episode page's rotating host.
        Anime4UpSiteUrls.originOf(normalizedPlayerUrl)?.let { return it }

        // Relative VNX paths have no explicit origin, so use the verified episode origin.
        return Anime4UpSiteUrls.originOf(episodeUrl)
            ?: Anime4UpSiteUrls.currentBaseUrl()
    }
}
