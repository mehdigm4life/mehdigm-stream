package com.anime3rb

import java.net.URI

internal data class Anime3rbCookiePair(
    val name: String,
    val value: String,
)

internal data class Anime3rbCloudflareSession(
    val cookieHeader: String,
    val siteOrigin: String,
    val userAgent: String,
) {
    fun matches(targetUrl: String?, canonicalSiteUrl: String?, activeUserAgent: String?): Boolean {
        if (userAgent != activeUserAgent || activeUserAgent.isNullOrBlank()) return false
        val savedOrigin = Anime3rbCookieSession.normalizeOrigin(siteOrigin) ?: return false
        val expectedOrigin = Anime3rbCookieSession.normalizeOrigin(canonicalSiteUrl) ?: return false
        val targetOrigin = Anime3rbCookieSession.normalizeOrigin(targetUrl) ?: return false
        if (!savedOrigin.equals(expectedOrigin, ignoreCase = true)) return false

        val savedUri = runCatching { URI(savedOrigin) }.getOrNull() ?: return false
        val targetUri = runCatching { URI(targetOrigin) }.getOrNull() ?: return false
        val siteHost = savedUri.host?.lowercase() ?: return false
        val targetHost = targetUri.host?.lowercase() ?: return false
        return savedUri.scheme.equals(targetUri.scheme, ignoreCase = true) &&
            savedUri.port == targetUri.port &&
            (targetHost == siteHost || targetHost.endsWith(".$siteHost"))
    }
}

/** Pure cookie parsing and scope validation for Anime3rb's persisted first-party Cloudflare session. */
internal object Anime3rbCookieSession {
    fun parseCookieHeader(header: String?): List<Anime3rbCookiePair> {
        if (header.isNullOrBlank()) return emptyList()
        val cookies = LinkedHashMap<String, Anime3rbCookiePair>()
        header.split(';').forEach { rawPair ->
            val separator = rawPair.indexOf('=')
            if (separator <= 0) return@forEach
            val name = rawPair.substring(0, separator).trim()
            val value = rawPair.substring(separator + 1).trim()
            if (name.isBlank() || value.isBlank() || name.any { it.isWhitespace() || it == ';' }) {
                return@forEach
            }
            cookies[name.lowercase()] = Anime3rbCookiePair(name, value)
        }
        return cookies.values.toList()
    }

    fun cloudflareCookieHeader(header: String?): String? {
        val cloudflareCookies = parseCookieHeader(header).filter { isCloudflareCookie(it.name) }
        if (cloudflareCookies.none { it.name.equals("cf_clearance", ignoreCase = true) }) return null
        return cloudflareCookies.joinToString("; ") { "${it.name}=${it.value}" }
    }

    fun createSession(
        cookieHeader: String?,
        siteOrigin: String?,
        userAgent: String?,
    ): Anime3rbCloudflareSession? {
        val cloudflareCookies = cloudflareCookieHeader(cookieHeader) ?: return null
        val origin = normalizeOrigin(siteOrigin) ?: return null
        val ua = userAgent?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return Anime3rbCloudflareSession(cloudflareCookies, origin, ua)
    }

    fun clearanceValue(cookieHeader: String?): String? = parseCookieHeader(cookieHeader)
        .firstOrNull { it.name.equals("cf_clearance", ignoreCase = true) }
        ?.value

    fun removeCloudflareCookies(cookieHeader: String?): String? = parseCookieHeader(cookieHeader)
        .filterNot { isCloudflareCookie(it.name) }
        .joinToString("; ") { "${it.name}=${it.value}" }
        .takeIf(String::isNotBlank)

    fun normalizeOrigin(rawUrl: String?): String? {
        val value = rawUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val parsed = runCatching { URI(value) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        val host = parsed.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val port = parsed.port.takeIf {
            it != -1 && !((scheme == "https" && it == 443) || (scheme == "http" && it == 80))
        }?.let { ":$it" }.orEmpty()
        return "$scheme://$host$port"
    }

    private fun isCloudflareCookie(name: String): Boolean {
        val normalized = name.lowercase()
        return normalized == "cf_clearance" || normalized.startsWith("__cf") || normalized.startsWith("cf_")
    }
}
