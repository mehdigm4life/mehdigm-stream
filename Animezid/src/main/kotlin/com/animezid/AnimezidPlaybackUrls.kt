package com.animezid

/** Keeps Animezid's watch/play route conversion in one place so playback keeps its video ID. */
internal object AnimezidPlaybackUrls {
    private val videoIdPattern = Regex("(?:^|[?&])vid=([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
    private val watchRoutePattern = Regex("/watch\\.php(?=[?#]|$)", RegexOption.IGNORE_CASE)
    private val playRoutePattern = Regex("/play\\.php(?=[?#]|$)", RegexOption.IGNORE_CASE)

    fun toPlayUrl(data: String, siteRoot: String): String = when {
        playRoutePattern.containsMatchIn(data) -> data
        watchRoutePattern.containsMatchIn(data) -> watchRoutePattern.replaceFirst(data, "/play.php")
        else -> videoIdPattern.find(data)?.groupValues?.get(1)?.let { videoId ->
            "${siteRoot.trimEnd('/')}/play.php?vid=$videoId"
        } ?: data
    }

    fun toWatchUrl(data: String, siteRoot: String): String = when {
        watchRoutePattern.containsMatchIn(data) -> data
        playRoutePattern.containsMatchIn(data) -> playRoutePattern.replaceFirst(data, "/watch.php")
        else -> videoIdPattern.find(data)?.groupValues?.get(1)?.let { videoId ->
            "${siteRoot.trimEnd('/')}/watch.php?vid=$videoId"
        } ?: data
    }
}
