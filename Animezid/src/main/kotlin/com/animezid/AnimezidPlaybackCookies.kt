package com.animezid

/** Keeps cookies from the watch page and later playback responses in one session header. */
internal object AnimezidPlaybackCookies {
    fun merge(existingHeader: String?, updates: Map<String, String>): String? {
        val merged = linkedMapOf<String, String>()
        existingHeader?.split(';')?.forEach { cookie ->
            val separator = cookie.indexOf('=')
            if (separator > 0) {
                val key = cookie.substring(0, separator).trim()
                val value = cookie.substring(separator + 1).trim()
                if (key.isNotBlank() && value.isNotBlank()) merged[key] = value
            }
        }
        updates.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) merged[key] = value
        }
        return merged.takeIf { it.isNotEmpty() }
            ?.entries
            ?.joinToString("; ") { (key, value) -> "$key=$value" }
    }
}
