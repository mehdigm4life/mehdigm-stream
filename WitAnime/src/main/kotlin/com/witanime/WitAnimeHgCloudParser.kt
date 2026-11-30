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
    private val packedEvalStart = Regex(
        """(?is)\beval\s*\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*[dr]\s*\)"""
    )

    /**
     * Finds complete Dean Edwards packed `eval(function(p,a,c,k,e,d) {...}(...)` calls.
     *
     * A regex ending at the first `))` is not sufficient: the standard decoder itself contains
     * `if (!''.replace(/^/, String))`, before the packed payload begins. Scan balanced parentheses
     * while respecting strings and comments so the unpacker receives the whole expression.
     */
    fun extractPackedScripts(source: String): List<String> {
        val scripts = mutableListOf<String>()
        var searchFrom = 0
        while (searchFrom < source.length) {
            val match = packedEvalStart.find(source, searchFrom) ?: break
            val start = match.range.first
            val openParen = source.indexOf('(', start)
            if (openParen < 0) break
            val end = findMatchingParenthesis(source, openParen)
            if (end == null) {
                searchFrom = match.range.last + 1
            } else {
                scripts.add(source.substring(start, end + 1))
                searchFrom = end + 1
            }
        }
        return scripts
    }

    private fun findMatchingParenthesis(source: String, openParen: Int): Int? {
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var lineComment = false
        var blockComment = false
        var index = openParen

        while (index < source.length) {
            val current = source[index]
            val next = source.getOrNull(index + 1)

            when {
                lineComment -> {
                    if (current == '\n') lineComment = false
                }

                blockComment -> {
                    if (current == '*' && next == '/') {
                        blockComment = false
                        index++
                    }
                }

                quote != null -> {
                    if (escaped) {
                        escaped = false
                    } else if (current == '\\') {
                        escaped = true
                    } else if (current == quote) {
                        quote = null
                    }
                }

                current == '/' && next == '/' -> {
                    lineComment = true
                    index++
                }

                current == '/' && next == '*' -> {
                    blockComment = true
                    index++
                }

                current == '\'' || current == '"' || current == '`' -> quote = current
                current == '(' -> depth++
                current == ')' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
            index++
        }
        return null
    }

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
