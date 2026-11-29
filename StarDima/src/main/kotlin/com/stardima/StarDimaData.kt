package com.stardima

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/** A playable source returned by StarDima or one of its source aggregators. */
internal data class StarDimaSource(
    val label: String,
    val url: String,
    val serverType: String = "",
    val referer: String? = null,
    val quality: Int? = null,
    val headers: Map<String, String> = emptyMap(),
)

internal enum class StarDimaMediaKind {
    HLS,
    DASH,
    VIDEO,
}

/** Pure parsing helpers shared by the provider, the HyperWatching resolver and unit tests. */
internal object StarDimaData {
    private val sourceArrays = setOf("servers", "sources", "links", "streams", "qualities", "attachments", "data")
    private val nestedObjects = setOf(
        "data", "video", "episode", "source", "payload", "result", "props",
        "servers", "sources", "links", "streams", "qualities", "attachments",
    )
    private val sourceWrapperHosts = setOf("strema.top", "iimag.top")
    private val urlFields = listOf(
        "watch_url",
        "url_watch",
        "download_url",
        "url_download",
        "url",
        "embed_url",
        "link",
        "src",
        "file",
        "stream_url",
        "video_url",
        "source_url",
        "direct_url",
        "m3u8_url",
        "hls_url",
        "mp4_url",
        "dash_url",
        "backup_url",
    )
    private val qualityRegex = Regex("(?i)(2160|1440|1080|720|576|540|480|360|240)\\s*p?")

    /**
     * Extracts API source arrays as well as episode-level `watch_url` and
     * `download_url` values. Nested `data`/`video` wrappers are supported, but
     * unrelated recommendation metadata is deliberately not traversed.
     */
    fun collectSources(root: JSONObject?): List<StarDimaSource> {
        if (root == null) return emptyList()
        val result = LinkedHashMap<String, StarDimaSource>()

        fun add(
            rawUrl: String?,
            label: String,
            serverType: String,
            referer: String?,
            qualityText: String?,
            headers: Map<String, String>,
        ) {
            val url = unwrapSourceWrapper(normalizeUrl(rawUrl.orEmpty())) ?: return
            if (!isHttpUrl(url)) return
            val key = dedupeKey(url)
            if (key !in result) {
                result[key] = StarDimaSource(
                    label = label.ifBlank { hostLabel(url) },
                    url = url,
                    serverType = serverType,
                    referer = referer?.takeIf { it.isNotBlank() },
                    quality = parseQuality(qualityText.orEmpty(), url),
                    headers = headers,
                )
            }
        }

        fun readHeaders(item: JSONObject): Map<String, String> {
            val values = item.optJSONObject("headers") ?: return emptyMap()
            val headers = LinkedHashMap<String, String>()
            val keys = values.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = values.optString(key).trim()
                if (key.isNotBlank() && value.isNotBlank() && value != "null") {
                    headers[key] = value
                }
            }
            return headers
        }

        fun walk(item: JSONObject, depth: Int, inheritedLabel: String = "") {
            if (depth > 4) return
            val label = firstText(item, "label", "name", "server_name", "server", "title")
                .ifBlank { inheritedLabel }
            val type = firstText(item, "type", "server_type", "format")
            val referer = firstText(item, "referer", "referrer")
            val quality = firstText(item, "quality", "video_quality", "resolution", "label")
            val headers = readHeaders(item)

            for (field in urlFields) {
                val raw = item.optString(field).trim()
                if (raw.isBlank() || raw == "null") continue
                val fieldLabel = when (field) {
                    "watch_url", "url_watch" -> label.ifBlank { "HyperWatching" }
                    "download_url", "url_download" -> if (label.isBlank()) "HyperWatching Download" else "$label Download"
                    else -> label.ifBlank {
                        if (type.equals("backup", true)) "Backup" else type.ifBlank { "Server" }
                    }
                }
                add(raw, fieldLabel, type, referer, quality, headers)
            }

            for (key in sourceArrays) {
                val array = item.optJSONArray(key) ?: continue
                for (index in 0 until array.length()) {
                    val child = array.optJSONObject(index)
                    if (child != null) {
                        walk(child, depth + 1, label)
                    } else {
                        val raw = array.optString(index).trim()
                        if (isHttpUrl(normalizeUrl(raw))) {
                            add(raw, label.ifBlank { type.ifBlank { "Server" } }, type, referer, quality, headers)
                        }
                    }
                }
            }

            for (key in nestedObjects) {
                item.optJSONObject(key)?.let { walk(it, depth + 1, label) }
            }
        }

        walk(root, 0)
        return result.values.toList()
    }

    /** Parses the HTML-escaped Inertia page state used by HyperWatching. */
    fun parseHyperWatchingPage(html: String): JSONObject? {
        return try {
            val raw = Jsoup.parse(html).selectFirst("[data-page]")?.attr("data-page")
                ?.takeIf { it.isNotBlank() }
                ?: return null
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    /** Reads source URLs serialized into an episode's absolute data URL. */
    fun episodeSources(dataUrl: String): List<StarDimaSource> = buildList {
        queryParameter(dataUrl, "sd_watch_url")?.takeIf { isHttpUrl(it) }?.let {
            add(StarDimaSource("HyperWatching", it))
        }
        queryParameter(dataUrl, "sd_download_url")?.takeIf { isHttpUrl(it) }?.let {
            add(StarDimaSource("HyperWatching Download", it, serverType = "download"))
        }
        queryParameter(dataUrl, "sd_servers")?.let { raw ->
            val nested = runCatching { collectSources(JSONObject().put("servers", JSONArray(raw))) }
                .getOrDefault(emptyList())
            addAll(nested)
        }
    }

    /** Returns a query parameter without requiring Android's Uri implementation. */
    fun queryParameter(url: String, name: String): String? {
        return try {
            val query = URI(url).rawQuery ?: return null
            query.split('&').firstNotNullOfOrNull { pair ->
                val key = pair.substringBefore('=', "")
                if (decode(key) == name) decode(pair.substringAfter('=', "")) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Unwraps StarDima's `iimag.top` and legacy `strema.top` embed2 source links. */
    fun unwrapSourceWrapper(rawUrl: String): String? {
        var current = normalizeUrl(rawUrl)
        repeat(3) {
            val uri = try {
                URI(current)
            } catch (_: Throwable) {
                return current.takeIf { isHttpUrl(it) }
            }
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val isSourceWrapper = sourceWrapperHosts.any { wrapperHost ->
                host == wrapperHost || host.endsWith(".$wrapperHost")
            }
            if (!isSourceWrapper || !uri.path.orEmpty().startsWith("/embed", ignoreCase = true)) {
                return current.takeIf { isHttpUrl(it) }
            }
            val next = listOf("id", "url", "src")
                .firstNotNullOfOrNull { queryParameter(current, it)?.takeIf(String::isNotBlank) }
                ?: return current.takeIf { isHttpUrl(it) }
            current = normalizeUrl(next)
        }
        return current.takeIf { isHttpUrl(it) }
    }

    /** Normalize only the scheme/host for deduplication; signed paths and queries stay case-sensitive. */
    fun dedupeKey(rawUrl: String): String = try {
        val uri = URI(normalizeUrl(rawUrl))
        buildString {
            append(uri.scheme?.lowercase(Locale.ROOT)).append("://")
            uri.rawUserInfo?.let { append(it).append('@') }
            val host = uri.host
            if (host != null) {
                val normalizedHost = host.lowercase(Locale.ROOT)
                if (normalizedHost.contains(':') && !normalizedHost.startsWith('[')) {
                    append('[').append(normalizedHost).append(']')
                } else {
                    append(normalizedHost)
                }
                if (uri.port >= 0) append(':').append(uri.port)
            } else {
                append(uri.rawAuthority.orEmpty())
            }
            append(uri.rawPath.orEmpty())
            uri.rawQuery?.let { append('?').append(it) }
        }
    } catch (_: Throwable) {
        rawUrl
    }

    fun mediaKind(rawUrl: String): StarDimaMediaKind? {
        val url = normalizeUrl(rawUrl)
        val uri = try {
            URI(url)
        } catch (_: Throwable) {
            return null
        }
        val path = decode(uri.rawPath.orEmpty()).lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> StarDimaMediaKind.HLS
            path.endsWith(".mpd") -> StarDimaMediaKind.DASH
            path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".m4v") ||
                path.endsWith(".webm") || path.endsWith(".mov") ||
                uri.host?.lowercase(Locale.ROOT)?.let { isWorldNowHost(it) } == true -> StarDimaMediaKind.VIDEO
            else -> null
        }
    }

    fun isDirectServer(source: StarDimaSource): Boolean {
        val type = source.serverType.trim().lowercase(Locale.ROOT)
        if (type in setOf("backup", "direct", "download")) return mediaKind(source.url) != null || type == "backup"
        return mediaKind(source.url) != null
    }

    fun hasNextPage(json: JSONObject?, requestedPage: Int): Boolean {
        val pagination = json?.optJSONObject("pagination") ?: return false
        val current = pagination.optInt("current_page", requestedPage).coerceAtLeast(1)
        val last = pagination.optInt("last_page", current).coerceAtLeast(current)
        return current < last
    }

    fun parseQuality(text: String, url: String = ""): Int? {
        val combined = "$text $url"
        return qualityRegex.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun firstText(item: JSONObject, vararg keys: String): String =
        keys.asSequence().map { item.optString(it).trim() }
            .firstOrNull { it.isNotEmpty() && it != "null" }
            .orEmpty()

    private fun normalizeUrl(raw: String): String {
        val value = raw.trim()
            .replace("\\/", "/")
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&#x2F;", "/", ignoreCase = true)
            .replace("&#47;", "/", ignoreCase = true)
        return when {
            value.startsWith("//") -> "https:$value"
            else -> value
        }
    }

    private fun isHttpUrl(value: String): Boolean =
        value.startsWith("https://", true) || value.startsWith("http://", true)

    private fun hostLabel(url: String): String = try {
        URI(url).host?.removePrefix("www.")?.substringBefore('.')?.replaceFirstChar { it.uppercase() }
            ?: "StarDima"
    } catch (_: Throwable) {
        "StarDima"
    }

    private fun isWorldNowHost(host: String): Boolean =
        host == "worldnow.top" || host.endsWith(".worldnow.top")

    private fun decode(value: String): String = try {
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    } catch (_: Throwable) {
        value
    }
}
