package com.animerco

import com.lagradost.cloudstream3.utils.JsUnpacker
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Small, tolerant parsers for provider pages whose built-in extractor is unavailable or brittle. */
internal object AnimercoProviderParser {
    private val sourceField = Regex(
        """(?is)["']?(?:file|src|source|url)["']?\s*[:=]\s*(["'])([^"']+)\1""",
    )
    private val playlistUrl = Regex(
        """(?i)(?:https?:)?//[^\s"'<>\\]+?\.(?:m3u8|m3u)(?:[?#][^\s"'<>\\]*)?""",
    )
    private val sibnetPlayerSource = Regex(
        """(?is)\bplayer\s*\.\s*src\s*\(\s*\[\s*\{\s*src\s*:\s*(["'])([^"']+)\1""",
    )
    private val fileIdPath = Regex("""^/file/d/([A-Za-z0-9_-]+)(?:/|$)""")
    private val mediafireDirectUrl = Regex(
        """(?i)(?:https?:)?//download\d+\.mediafire\.com/[^\s"'<>\\]+""",
    )
    private val confirmationToken = Regex(
        """(?i)(?:[?&]confirm=|["']confirm["']\s*:\s*["'])([A-Za-z0-9_-]+)""",
    )

    fun parseUqloadMedia(html: String, baseUrl: String): List<String> =
        parseMediaFields(html, baseUrl, includePlaylistUrls = true)

    fun parseVidmolyMedia(html: String, baseUrl: String): List<String> =
        parseMediaFields(html, baseUrl, includePlaylistUrls = true)

    fun parseSibnetMedia(html: String, baseUrl: String): String? {
        val normalized = normalize(html)
        val unpacked = normalize(unpack(normalized))
        val content = "$normalized\n$unpacked"
        val candidates = ArrayList<String>()
        sibnetPlayerSource.find(content)?.groupValues?.getOrNull(2)?.let(candidates::add)
        sourceField.findAll(content).map { it.groupValues[2] }.forEach(candidates::add)
        return candidates.firstNotNullOfOrNull { candidate -> absoluteMediaUrl(candidate, baseUrl) }
    }

    fun parseMediafireDownloadUrl(html: String, baseUrl: String): String? =
        mediafireDirectUrl.findAll(normalize(html))
            .mapNotNull { match -> absoluteMediaUrl(match.value, baseUrl) }
            .firstOrNull()

    fun googleDriveFileId(url: String): String? = runCatching {
        val uri = URI(url)
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return null
        if (host != "drive.google.com" && host != "drive.usercontent.google.com") return null
        fileIdPath.find(uri.path.orEmpty())?.groupValues?.getOrNull(1)
            ?: uri.rawQuery.orEmpty().split('&')
                .firstOrNull { it.substringBefore('=') == "id" }
                ?.substringAfter('=')
                ?.takeIf(String::isNotBlank)
    }.getOrNull()

    fun googleDriveDownloadUrl(url: String): String? {
        val id = googleDriveFileId(url) ?: return null
        val encodedId = URLEncoder.encode(id, StandardCharsets.UTF_8.name())
        return "https://drive.google.com/uc?export=download&id=$encodedId"
    }

    /** Finds Drive's one-time confirmation URL without mistaking its HTML page for a video. */
    fun googleDriveConfirmationUrl(html: String, pageUrl: String, fileId: String): String? {
        val document = Jsoup.parse(html, pageUrl)
        val href = document.select("a[href]")
            .asSequence()
            .mapNotNull { element -> AnimercoParser.absoluteUrl(element.attr("href"), pageUrl) }
            .firstOrNull { candidate ->
                val host = runCatching { URI(candidate).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
                (host == "drive.google.com" || host.endsWith(".googleusercontent.com")) &&
                    (candidate.contains("/download", true) || candidate.contains("/uc?", true)) &&
                    candidate.contains("id=", true)
            }
        if (href != null) return href

        val formUrl = document.select("form[action]")
            .asSequence()
            .mapNotNull { form ->
                val action = AnimercoParser.absoluteUrl(form.attr("action"), pageUrl) ?: return@mapNotNull null
                val host = runCatching { URI(action).host.orEmpty().lowercase(Locale.ROOT) }.getOrDefault("")
                if (host != "drive.google.com" && !host.endsWith(".googleusercontent.com")) return@mapNotNull null
                val fields = LinkedHashMap<String, String>()
                form.select("input[name]").forEach { input ->
                    fields[input.attr("name")] = input.attr("value")
                }
                if (fields.keys.none { it.equals("id", true) }) fields["id"] = fileId
                if (fields.keys.none { it.equals("export", true) }) fields["export"] = "download"
                val query = fields.entries.joinToString("&") { (key, value) ->
                    "${URLEncoder.encode(key, StandardCharsets.UTF_8.name())}=" +
                        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
                }
                val separator = if ('?' in action) '&' else '?'
                "$action$separator$query"
            }
            .firstOrNull()
        if (formUrl != null) return formUrl

        val token = confirmationToken.find(html)?.groupValues?.getOrNull(1) ?: return null
        val encodedId = URLEncoder.encode(fileId, StandardCharsets.UTF_8.name())
        val encodedToken = URLEncoder.encode(token, StandardCharsets.UTF_8.name())
        return "https://drive.google.com/uc?export=download&id=$encodedId&confirm=$encodedToken"
    }

    fun isIgnoredTarget(url: String): Boolean = runCatching {
        val host = URI(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return false
        IGNORED_AD_HOSTS.any { host == it || host.endsWith(".$it") }
    }.getOrDefault(false)

    private fun parseMediaFields(html: String, baseUrl: String, includePlaylistUrls: Boolean): List<String> {
        val normalized = normalize(html)
        val unpacked = normalize(unpack(normalized))
        val content = "$normalized\n$unpacked"
        val results = LinkedHashSet<String>()

        sourceField.findAll(content).forEach { match ->
            val candidate = absoluteMediaUrl(match.groupValues[2], baseUrl) ?: return@forEach
            if (!isIgnoredTarget(candidate)) results.add(candidate)
        }
        if (includePlaylistUrls) {
            playlistUrl.findAll(content).forEach { match ->
                val candidate = absoluteMediaUrl(match.value, baseUrl) ?: return@forEach
                if (!isIgnoredTarget(candidate)) results.add(candidate)
            }
        }
        return results.toList()
    }

    private fun unpack(html: String): String {
        unpackWithPackerPort(html)?.let { return it }
        return try {
            JsUnpacker(html).unpack().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    /** P.A.C.K.E.R. substitution pass used by Uqload, with CloudStream's helper as fallback. */
    private fun unpackWithPackerPort(html: String): String? {
        val match = packedEval.find(html) ?: return null
        val payload = match.groupValues[1].replace("\\'", "'")
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        val symbols = match.groupValues[4].split("|")
        if (symbols.size != count) return null

        val decoded = StringBuilder(payload)
        var offset = 0
        for (word in packedWord.findAll(payload)) {
            val index = word.value.toIntOrNull(radix) ?: continue
            val replacement = symbols.getOrNull(index)?.takeIf(String::isNotEmpty) ?: continue
            decoded.replace(word.range.first + offset, word.range.last + 1 + offset, replacement)
            offset += replacement.length - word.value.length
        }
        return decoded.toString()
    }

    private fun absoluteMediaUrl(candidate: String, baseUrl: String): String? {
        val cleaned = normalize(candidate.trim().trimEnd(';', ',', ')', '}', ']'))
        val absolute = AnimercoParser.absoluteUrl(cleaned, baseUrl) ?: return null
        return absolute.takeIf(::isMediaPath)
    }

    private fun isMediaPath(url: String): Boolean = runCatching {
        val path = URI(url).path.orEmpty().lowercase(Locale.ROOT)
        listOf(".m3u8", ".m3u", ".mpd", ".mp4", ".mkv", ".webm", ".mov", ".flv")
            .any(path::endsWith)
    }.getOrDefault(false)

    private fun normalize(value: String): String = value
        .replace("\\/", "/")
        .replace("\\u0026", "&", ignoreCase = true)
        .replace("\\\\", "\\")
        .replace("&amp;", "&")

    private val packedEval = Regex(
        """(?s)\}\s*\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""",
    )
    private val packedWord = Regex("""\b[a-zA-Z0-9_]+\b""")

    private val IGNORED_AD_HOSTS = setOf(
        "a-ads.com",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adnxs.com",
        "taboola.com",
        "outbrain.com",
    )
}
