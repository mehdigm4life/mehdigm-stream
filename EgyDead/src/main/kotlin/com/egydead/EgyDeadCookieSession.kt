package com.egydead

import java.net.URI

internal data class EgyDeadCookiePair(
    val name: String,
    val value: String,
) {
    fun asSetCookieHeader(secureOrigin: Boolean): String = buildString {
        append(name).append('=').append(value).append("; Path=/")
        if (secureOrigin) append("; Secure")
        if (EgyDeadCookieSession.isCloudflareCookie(name)) append("; HttpOnly")
    }
}

internal data class CachedEgyDeadSession(
    val cookieHeader: String,
    val domainOrigin: String,
    val userAgent: String,
) {
    fun matches(targetUrl: String?, activeUserAgent: String?): Boolean =
        EgyDeadCookieSession.matchesOrigin(domainOrigin, targetUrl) &&
            !activeUserAgent.isNullOrBlank() && userAgent == activeUserAgent
}

/** Pure helpers for keeping an EgyDead Cloudflare cookie snapshot scoped to its origin and UA. */
internal object EgyDeadCookieSession {
    fun parseCookieHeader(header: String?): List<EgyDeadCookiePair> {
        if (header.isNullOrBlank()) return emptyList()
        val cookies = LinkedHashMap<String, EgyDeadCookiePair>()
        header.split(';').forEach { rawPair ->
            val separator = rawPair.indexOf('=')
            if (separator <= 0) return@forEach
            val name = rawPair.substring(0, separator).trim()
            val value = rawPair.substring(separator + 1).trim()
            if (name.isBlank() || value.isBlank() || name.any { it.isWhitespace() || it == ';' }) {
                return@forEach
            }
            cookies[name.lowercase()] = EgyDeadCookiePair(name, value)
        }
        return cookies.values.toList()
    }

    fun cloudflareCookieHeader(header: String?): String? {
        val cookies = parseCookieHeader(header).filter { isCloudflareCookie(it.name) }
        if (cookies.none { it.name.equals("cf_clearance", ignoreCase = true) }) return null
        return cookies.joinToString("; ") { "${it.name}=${it.value}" }
    }

    fun createSession(
        cookieHeader: String?,
        rawOrigin: String?,
        userAgent: String?,
    ): CachedEgyDeadSession? {
        val cloudflareCookies = cloudflareCookieHeader(cookieHeader) ?: return null
        val origin = normalizeOrigin(rawOrigin) ?: return null
        val ua = userAgent?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return CachedEgyDeadSession(cloudflareCookies, origin, ua)
    }

    fun clearanceValue(header: String?): String? =
        parseCookieHeader(header)
            .firstOrNull { it.name.equals("cf_clearance", ignoreCase = true) }
            ?.value

    fun mergeCookieHeaders(vararg headers: String?): String? {
        val cookies = LinkedHashMap<String, EgyDeadCookiePair>()
        headers.forEach { header ->
            parseCookieHeader(header).forEach { pair ->
                cookies[pair.name.lowercase()] = pair
            }
        }
        return cookies.values
            .takeIf { it.isNotEmpty() }
            ?.joinToString("; ") { "${it.name}=${it.value}" }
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

    fun matchesOrigin(savedOrigin: String?, targetUrl: String?): Boolean {
        val saved = normalizeOrigin(savedOrigin) ?: return false
        val target = normalizeOrigin(targetUrl) ?: return false
        return saved.equals(target, ignoreCase = true)
    }

    internal fun isCloudflareCookie(name: String): Boolean {
        val normalized = name.lowercase()
        return normalized == "cf_clearance" || normalized.startsWith("__cf") ||
            normalized.startsWith("cf_") || normalized == "__cfruid"
    }
}
