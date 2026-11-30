package com.witanime

import org.jsoup.parser.Parser
import java.net.URI

/** Pure parsing helpers for StreamHG/HGCloud pages; kept separate for fixture-based tests. */
internal object WitAnimeHgCloudParser {
    enum class MediaKind {
        HLS,
        VIDEO,
    }

    data class MediaCandidate(
        val key: String,
        val url: String,
        val kind: MediaKind,
    )

    data class HlsVariant(
        val quality: Int,
        val url: String,
    )

    data class HlsPlaylist(
        val hasDemuxedAudio: Boolean,
        val highestQuality: Int,
        val variants: List<HlsVariant>,
    )

    private val hlsKeys = listOf("hls4", "hls3", "hls2", "file")
    private val reservedPathNames = setOf("e", "d", "v", "embed", "player", "watch", "video", "redirect")

    /** Extracts a StreamHG video ID from `/e/<id>`, `/d/<id>`, `/v/<id>`, or a bare ID path. */
    fun extractCode(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val path = uri.path.orEmpty()
        Regex("""(?i)/(?:e|d|v|embed|watch)/([A-Za-z0-9_-]+)(?:/|$)""")
            .find(path)?.groupValues?.getOrNull(1)?.takeIf(String::isNotBlank)?.let { return it }

        val queryId = uri.rawQuery.orEmpty().split('&').mapNotNull { entry ->
            val key = entry.substringBefore('=').lowercase()
            val value = entry.substringAfter('=', "")
            value.takeIf { key in setOf("id", "v", "video", "file", "code") && it.isNotBlank() }
        }.firstOrNull()
        if (!queryId.isNullOrBlank()) return queryId

        val lastSegment = path.trimEnd('/').substringAfterLast('/').substringBeforeLast('.')
        return lastSegment.takeIf {
            it.length >= 6 && it.lowercase() !in reservedPathNames &&
                Regex("""[A-Za-z0-9_-]+""").matches(it)
        }
    }

    /**
     * Reads the packed-player `links` fields in the same order the player prefers them: hls4,
     * then hls3/master.txt, then hls2, and finally `file`. Relative paths resolve against the
     * player mirror, not the originating HGCloud redirect page.
     */
    fun extractCandidates(source: String, baseUrl: String): List<MediaCandidate> {
        val decodedSource = decodeJsEscapes(Parser.unescapeEntities(source, false))
        val found = LinkedHashMap<String, MediaCandidate>()

        for (key in hlsKeys) {
            val keyPattern = Regex(
                """(?i)(?:["']${Regex.escape(key)}["']|\b${Regex.escape(key)}\b)\s*[:=]\s*["']([^"']+)["']"""
            )
            for (match in keyPattern.findAll(decodedSource)) {
                val candidate = resolveCandidate(key, match.groupValues[1], baseUrl) ?: continue
                found.putIfAbsent(candidate.url, candidate)
            }
        }

        // Some mirrors expose only the resolved URL after JavaScript has run. Keep a conservative
        // URL fallback for that case; resolveCandidate filters out scripts, images, and page links.
        if (found.isEmpty()) {
            val fallbackPattern = Regex(
                """(?i)(?:https?:)?//[^\s"'<>\\]+|/(?:stream/)?[^\s"'<>\\]+"""
            )
            for (match in fallbackPattern.findAll(decodedSource)) {
                val candidate = resolveCandidate("fallback", match.value, baseUrl) ?: continue
                found.putIfAbsent(candidate.url, candidate)
            }
        }
        return found.values.toList()
    }

    /** Parses HLS master variants, including relative URLs and demuxed-audio manifests. */
    fun parseHlsPlaylist(text: String, masterUrl: String, fallbackQuality: Int): HlsPlaylist {
        val audioLinePattern = Regex(
            """(?i)#EXT-X-MEDIA:(?=[^\r\n]*\bTYPE=AUDIO\b)(?=[^\r\n]*\bURI=)[^\r\n]*"""
        )
        val hasDemuxedAudio = text.lineSequence().any(audioLinePattern::containsMatchIn)
        val variants = LinkedHashMap<String, HlsVariant>()
        var highestQuality = 0
        val lines = text.lines()
        var index = 0
        while (index < lines.size) {
            val line = lines[index].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                index++
                continue
            }

            val quality = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""NAME=["']?(\d+)p?["']?""", RegexOption.IGNORE_CASE)
                    .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: fallbackQuality
            highestQuality = maxOf(highestQuality, quality)

            var next = index + 1
            while (next < lines.size && (lines[next].isBlank() || lines[next].trim().startsWith('#'))) {
                next++
            }
            if (next < lines.size) {
                resolveHttpUrl(lines[next].trim(), masterUrl)?.let { url ->
                    variants.putIfAbsent(url, HlsVariant(quality, url))
                }
            }
            index = next + 1
        }
        return HlsPlaylist(hasDemuxedAudio, highestQuality, variants.values.toList())
    }

    private fun resolveCandidate(key: String, rawValue: String, baseUrl: String): MediaCandidate? {
        val raw = decodeJsEscapes(Parser.unescapeEntities(rawValue.trim(), false)).trim()
        if (raw.isBlank()) return null
        val url = resolveHttpUrl(raw, baseUrl) ?: return null
        val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrDefault("")
        val isVideo = path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".webm")
        val isHls = path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".txt") ||
            path.contains("/stream/")
        if (isVideo) return MediaCandidate(key, url, MediaKind.VIDEO)
        if (isHls) return MediaCandidate(key, url, MediaKind.HLS)
        return null
    }

    private fun resolveHttpUrl(rawValue: String, baseUrl: String): String? {
        val raw = decodeJsEscapes(Parser.unescapeEntities(rawValue.trim(), false)).replace(" ", "%20")
        if (raw.isBlank() || raw.startsWith("javascript:", ignoreCase = true) || raw.startsWith("data:", ignoreCase = true)) {
            return null
        }
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return null
        val resolved = runCatching { base.resolve(raw) }.getOrNull() ?: return null
        return resolved.toString().takeIf {
            (resolved.scheme.equals("http", true) || resolved.scheme.equals("https", true)) &&
                !resolved.host.isNullOrBlank()
        }
    }

    private fun decodeJsEscapes(value: String): String = value
        .replace("\\/", "/")
        .replace(Regex("""\\u0026""", RegexOption.IGNORE_CASE), "&")
        .replace(Regex("""\\x26""", RegexOption.IGNORE_CASE), "&")
        .replace(Regex("""\\u003d""", RegexOption.IGNORE_CASE), "=")
        .replace("\\\\", "\\")
}
