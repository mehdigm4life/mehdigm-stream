package com.anime4up

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import org.jsoup.Jsoup
import java.net.URI
import java.util.Locale

internal data class Anime4UpFileServeMedia(
    val url: String,
    val isHls: Boolean,
)

/**
 * Finds ordinary HTML5/JWPlayer media references exposed by FileServe's embed page.
 * It intentionally does not solve captchas, timers, or disabled-player responses.
 */
internal object Anime4UpFileServeParser {
    private val mediaExtensions = setOf("m3u8", "mp4", "m4v", "webm", "mkv", "mov", "ogv")
    private val hlsMimeTypes = setOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "audio/mpegurl",
        "audio/x-mpegurl",
    )
    private val scriptMediaPattern = Regex(
        """(?is)\b(?:file|src|source|url|video_url)\b\s*[:=]\s*(['\"])(.*?)\1"""
    )

    fun extractMedia(html: String, pageUrl: String): List<Anime4UpFileServeMedia> {
        val document = Jsoup.parse(html, pageUrl)
        val results = LinkedHashMap<String, Anime4UpFileServeMedia>()

        document.select(
            "video[src], video[data-src], video[data-file], " +
                "video source[src], video source[data-src], video source[data-file], " +
                "source[src], source[data-src], source[data-file]"
        ).forEach { element ->
            val rawUrl = sequenceOf("src", "data-src", "data-file")
                .map { element.attr(it).trim() }
                .firstOrNull { it.isNotBlank() }
                ?: return@forEach
            addMedia(results, rawUrl, pageUrl, element.attr("type"))
        }

        val unpacked = Anime4UpExtractorUtils.unpackAllScripts(html)
        scriptMediaPattern.findAll(unpacked).forEach { match ->
            addMedia(results, match.groupValues[2], pageUrl, null)
        }

        return results.values.toList()
    }

    private fun addMedia(
        output: MutableMap<String, Anime4UpFileServeMedia>,
        rawUrl: String,
        pageUrl: String,
        rawMimeType: String?,
    ) {
        val clean = rawUrl.trim()
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("\\u0026", "&")
        if (clean.isBlank() || clean.any { it.isWhitespace() || it.isISOControl() }) return

        val pageUri = runCatching { URI(pageUrl) }.getOrNull() ?: return
        val candidate = when {
            clean.startsWith("//") -> "${pageUri.scheme?.takeIf { it == "http" || it == "https" } ?: "https"}:$clean"
            clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true) -> clean
            else -> runCatching { pageUri.resolve(clean).toString() }.getOrNull() ?: return
        }
        val mediaUri = runCatching { URI(candidate).normalize() }.getOrNull() ?: return
        val scheme = mediaUri.scheme?.lowercase(Locale.ROOT)
        if (scheme !in setOf("http", "https") || mediaUri.host.isNullOrBlank() || mediaUri.rawUserInfo != null) return

        val mimeType = rawMimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        val path = mediaUri.path.orEmpty().lowercase(Locale.ROOT)
        val extension = path.substringAfterLast('.', "")
        val isHls = extension == "m3u8" || mimeType in hlsMimeTypes
        val isRecognizedVideo = extension in mediaExtensions || isHls || mimeType.startsWith("video/")
        if (!isRecognizedVideo) return

        val normalizedUrl = mediaUri.toASCIIString()
        output.putIfAbsent(normalizedUrl, Anime4UpFileServeMedia(normalizedUrl, isHls))
    }
}

class Anime4UpFileServeExtractor : ExtractorApi() {
    override val name = "FileServe"
    override val mainUrl = "https://fileserve.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        extractWithHint(url, referer, null, callback)
    }

    suspend fun extractWithHint(
        url: String,
        referer: String?,
        qualityHint: String?,
        callback: (ExtractorLink) -> Unit,
    ) {
        val embedUri = runCatching { URI(url) }.getOrNull() ?: return
        val embedHost = embedUri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return
        if (embedUri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") ||
            embedUri.rawUserInfo != null || !Anime4UpExtractorSuite.isFileServeProvider(embedHost, null)
        ) {
            return
        }

        val origin = Anime4UpExtractorUtils.originOf(url) ?: mainUrl
        val response = runCatching {
            app.get(
                url,
                referer = referer ?: "$origin/",
                headers = mapOf("User-Agent" to Anime4UpExtractorUtils.UA),
            )
        }.getOrNull() ?: return
        if (response.code !in 200..299) return

        val finalEmbedUrl = response.url.ifBlank { url }
        val finalOrigin = Anime4UpExtractorUtils.originOf(finalEmbedUrl) ?: origin
        val quality = Anime4UpExtractorUtils.parseQualityValue(
            qualityHint,
            Jsoup.parse(response.text, finalEmbedUrl).title(),
        )
        val headers = mapOf(
            "User-Agent" to Anime4UpExtractorUtils.UA,
            "Referer" to finalEmbedUrl,
            "Origin" to finalOrigin,
        )

        Anime4UpFileServeParser.extractMedia(response.text, finalEmbedUrl).forEach { media ->
            if (media.isHls) {
                Anime4UpExtractorUtils.emitHls(
                    source = name,
                    label = name,
                    m3u8Url = media.url,
                    referer = finalEmbedUrl,
                    headers = headers,
                    fallbackQuality = quality.takeIf { it > 0 } ?: Qualities.Unknown.value,
                    callback = callback,
                )
            } else {
                Anime4UpExtractorUtils.emitVideo(
                    source = name,
                    label = name,
                    videoUrl = media.url,
                    referer = finalEmbedUrl,
                    quality = quality,
                    headers = headers,
                    callback = callback,
                )
            }
        }
    }
}
