package com.topcinema

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object TopCinemaUrlTools {
    fun originOf(rawUrl: String?): String? {
        val parsed = rawUrl?.trim()?.toHttpUrlOrNull() ?: return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        return parsed.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
    }

    fun resolveSiteUrl(
        rawUrl: String?,
        currentBase: String,
        primaryHost: String,
        trustedHosts: Set<String>
    ): String? {
        val raw = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (raw.startsWith("javascript:", ignoreCase = true) || raw.startsWith("data:", ignoreCase = true)) {
            return null
        }
        val base = currentBase.toHttpUrlOrNull() ?: return null
        val parsed = base.resolve(raw) ?: return null
        val currentHost = base.host.lowercase()
        val knownHosts = trustedHosts.mapTo(HashSet()) { it.lowercase() }
        val isInternal = parsed.host.lowercase() == primaryHost.lowercase() ||
            parsed.host.lowercase() == currentHost ||
            parsed.host.lowercase() in knownHosts
        if (!isInternal) return parsed.toString()

        return parsed.newBuilder()
            .scheme(base.scheme)
            .host(base.host)
            .port(base.port)
            .build()
            .toString()
    }

    fun isSiteUrl(url: String?, currentBase: String, primaryHost: String, trustedHosts: Set<String>): Boolean {
        val parsed = url?.toHttpUrlOrNull() ?: return false
        val currentHost = currentBase.toHttpUrlOrNull()?.host?.lowercase()
        val knownHosts = trustedHosts.mapTo(HashSet()) { it.lowercase() }
        val host = parsed.host.lowercase()
        return host == primaryHost.lowercase() || host == currentHost || host in knownHosts
    }

    fun appendPathSegment(rawUrl: String, segment: String): String? {
        val parsed = rawUrl.toHttpUrlOrNull() ?: return null
        val hadTrailingSlash = parsed.encodedPath.endsWith('/')
        val cleanPath = parsed.encodedPath.trimEnd('/').ifBlank { "/" }
        val builder = parsed.newBuilder()
            .encodedPath(cleanPath)
            .addPathSegment(segment)
        if (hadTrailingSlash) builder.addPathSegment("")
        return builder.build().toString()
    }
}
