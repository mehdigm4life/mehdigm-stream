package com.animeblkom

import java.net.URI

internal data class AnimeBlkomCookiePair(
    val name: String,
    val value: String,
) {
    fun asSetCookieHeader(domain: String): String =
        "$name=$value; Domain=.$domain; Path=/; Secure; HttpOnly"
}

internal data class AnimeBlkomCloudflareSession(
    val cookieHeader: String,
    val siteOrigin: String,
    val userAgent: String,
) {
    fun matches(targetUrl: String?, canonicalSiteUrl: String?, activeUserAgent: String?): Boolean {
        if (userAgent != activeUserAgent || activeUserAgent.isNullOrBlank()) return false
        val savedOrigin = AnimeBlkomCookieSession.normalizeOrigin(siteOrigin) ?: return false
        val expectedOrigin = AnimeBlkomCookieSession.normalizeOrigin(canonicalSiteUrl) ?: return false
        val targetOrigin = AnimeBlkomCookieSession.normalizeOrigin(targetUrl) ?: return false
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

/** Pure cookie parsing and scoping rules for persisted AnimeBlkom Cloudflare sessions. */
internal object AnimeBlkomCookieSession {
    fun parseCookieHeader(header: String?): List<AnimeBlkomCookiePair> {
        if (header.isNullOrBlank()) return emptyList()
        val cookies = LinkedHashMap<String, AnimeBlkomCookiePair>()
        header.split(';').forEach { rawPair ->
            val separator = rawPair.indexOf('=')
            if (separator <= 0) return@forEach
            val name = rawPair.substring(0, separator).trim()
            val value = rawPair.substring(separator + 1).trim()
            if (name.isBlank() || value.isBlank() || name.any { it.isWhitespace() || it == ';' }) {
                return@forEach
            }
            cookies[name.lowercase()] = AnimeBlkomCookiePair(name, value)
        }
        return cookies.values.toList()
    }

    /** Extracts only name/value pairs; Set-Cookie attributes are never sent as request cookies. */
    fun cookieHeaderFromSetCookieHeaders(headers: Iterable<String>): String? {
        val cookies = LinkedHashMap<String, AnimeBlkomCookiePair>()
        headers.forEach { rawHeader ->
            val pair = rawHeader.substringBefore(';').trim()
            val separator = pair.indexOf('=')
            if (separator <= 0) return@forEach
            val name = pair.substring(0, separator).trim()
            val value = pair.substring(separator + 1).trim()
            if (name.isBlank() || value.isBlank() || name.any { it.isWhitespace() || it == ';' }) {
                return@forEach
            }
            cookies[name.lowercase()] = AnimeBlkomCookiePair(name, value)
        }
        return cookies.values.joinToString("; ") { "${it.name}=${it.value}" }
            .takeIf(String::isNotBlank)
    }

    fun cloudflareCookieNames(header: String?): List<String> = parseCookieHeader(header)
        .filter { isCloudflareCookie(it.name) }
        .map { it.name }

    fun isCloudflareCookieName(name: String): Boolean = isCloudflareCookie(name)

    fun removeCloudflareCookies(header: String?): String? = parseCookieHeader(header)
        .filterNot { isCloudflareCookie(it.name) }
        .joinToString("; ") { "${it.name}=${it.value}" }
        .takeIf(String::isNotBlank)

    /** Removes only the exact Cloudflare cookie values observed in a confirmed rejected request. */
    fun removeMatchingCloudflareCookies(header: String?, rejectedHeader: String?): String? {
        val rejectedByName = parseCookieHeader(rejectedHeader)
            .filter { isCloudflareCookie(it.name) }
            .associateBy { it.name.lowercase() }
        return parseCookieHeader(header)
            .filterNot { current ->
                isCloudflareCookie(current.name) &&
                    rejectedByName[current.name.lowercase()]?.value == current.value
            }
            .joinToString("; ") { "${it.name}=${it.value}" }
            .takeIf(String::isNotBlank)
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
    ): AnimeBlkomCloudflareSession? {
        val cloudflareCookies = cloudflareCookieHeader(cookieHeader) ?: return null
        val normalizedOrigin = normalizeOrigin(siteOrigin) ?: return null
        val normalizedUserAgent = userAgent?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return AnimeBlkomCloudflareSession(cloudflareCookies, normalizedOrigin, normalizedUserAgent)
    }

    fun clearanceValue(header: String?): String? = parseCookieHeader(header)
        .firstOrNull { it.name.equals("cf_clearance", ignoreCase = true) }
        ?.value

    /** A rejected HTTP request must not invalidate the same clearance still held by Chromium. */
    fun isClearancePresentInBrowser(rejectedCookieHeader: String?, browserCookieHeader: String?): Boolean {
        val rejectedClearance = clearanceValue(rejectedCookieHeader) ?: return false
        return rejectedClearance == clearanceValue(browserCookieHeader)
    }

    fun isConfirmedClearanceRejection(
        firstRequestCookies: String?,
        confirmedRequestCookies: String?,
        firstWasDefinitiveChallenge: Boolean,
        confirmationWasDefinitiveChallenge: Boolean,
    ): Boolean {
        if (!firstWasDefinitiveChallenge || !confirmationWasDefinitiveChallenge) return false
        val firstClearance = clearanceValue(firstRequestCookies) ?: return false
        return firstClearance == clearanceValue(confirmedRequestCookies)
    }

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
