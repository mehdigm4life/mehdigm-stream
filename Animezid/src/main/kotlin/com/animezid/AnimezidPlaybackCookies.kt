package com.animezid

/** Keeps cookies from the watch page and later playback responses in one session header. */
internal object AnimezidPlaybackCookies {
    /** Parse a request Cookie header without treating Set-Cookie attributes as cookies. */
    fun parseCookieHeader(header: String?): Map<String, String> {
        if (header.isNullOrBlank()) return emptyMap()
        val parsed = linkedMapOf<String, String>()
        header.split(';').forEach { cookie ->
            val separator = cookie.indexOf('=')
            if (separator <= 0) return@forEach
            val key = cookie.substring(0, separator).trim()
            val value = cookie.substring(separator + 1).trim()
            if (key.isNotBlank() && value.isNotBlank()) parsed[key] = value
        }
        return parsed
    }

    fun merge(existingHeader: String?, updates: Map<String, String>): String? {
        val merged = linkedMapOf<String, String>()
        merged.putAll(parseCookieHeader(existingHeader))
        updates.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) merged[key] = value
        }
        return merged.takeIf { it.isNotEmpty() }
            ?.entries
            ?.joinToString("; ") { (key, value) -> "$key=$value" }
    }
}
