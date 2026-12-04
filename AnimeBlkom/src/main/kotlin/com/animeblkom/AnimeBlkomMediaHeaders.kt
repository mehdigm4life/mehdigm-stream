package com.animeblkom

import java.net.URI

/**
 * Browser-shaped headers observed on successful Reqable 200/206 requests for BKVideo MP4s.
 * Range and conditional validators are intentionally not fixed here: the player must choose
 * the byte range for the current seek position, and If-Match/If-Unmodified-Since depend on
 * the exact representation cached by that player.
 */
internal object AnimeBlkomMediaHeaders {
    private const val BKVIDEO_MEDIA_HOST = "videos.bkvideo.site"
    private val chromiumMajorVersion = Regex("(?:Chrome|Chromium)/(\\d+)", RegexOption.IGNORE_CASE)

    fun forDirectMedia(url: String, userAgent: String, referer: String): Map<String, String> {
        val headers = linkedMapOf(
            "User-Agent" to userAgent,
            "Referer" to referer,
        )
        if (!isBkVideoMp4(url)) return headers

        headers.putAll(
            mapOf(
                "Accept" to "*/*",
                "Accept-Encoding" to "identity",
                "Accept-Language" to "en-US,en;q=0.8",
                "Sec-Fetch-Dest" to "video",
                "Sec-Fetch-Mode" to "no-cors",
                "Sec-Fetch-Site" to "same-site",
                "Sec-Fetch-Storage-Access" to "none",
                "Sec-GPC" to "1",
            ),
        )

        if (userAgent.contains("Android", ignoreCase = true)) {
            headers["Sec-CH-UA-Mobile"] = if (userAgent.contains("Mobile", ignoreCase = true)) "?1" else "?0"
            headers["Sec-CH-UA-Platform"] = "\"Android\""

            chromiumMajorVersion.find(userAgent)?.groupValues?.getOrNull(1)?.let { major ->
                // Reqable's successful Android browser capture identified Brave. Use the runtime
                // Chromium major version so this hint does not become pinned to the HAR's version.
                headers["Sec-CH-UA"] =
                    "\"Chromium\";v=\"$major\", \"Not.A/Brand\";v=\"24\", \"Brave\";v=\"$major\""
            }
        }

        return headers
    }

    private fun isBkVideoMp4(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        val scheme = uri.scheme ?: return false
        val host = uri.host ?: return false
        return (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
            host.equals(BKVIDEO_MEDIA_HOST, ignoreCase = true) &&
            uri.path.orEmpty().endsWith(".mp4", ignoreCase = true)
    }
}
