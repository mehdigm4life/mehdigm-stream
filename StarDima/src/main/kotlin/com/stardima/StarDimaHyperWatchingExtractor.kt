package com.stardima

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** Resolves StarDima's captured HyperWatching watch and download endpoints. */
class StarDimaHyperWatchingExtractor : ExtractorApi() {
    override var name = "HyperWatching"
    override var mainUrl = "https://v2.hyperwatching.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val pageReferer = referer ?: "${originOf(url)}/"
        val kind = StarDimaData.mediaKind(url)
        if (kind != null) {
            emitDirect(url, "HyperWatching", pageReferer, kind, callback)
            return
        }

        if (pathOf(url).contains("/download/", ignoreCase = true)) {
            resolveDownload(url, pageReferer, subtitleCallback, callback)
            return
        }

        val response = try {
            app.get(url, headers = PAGE_HEADERS, referer = pageReferer, allowRedirects = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        val html = response.text
        if (html.isBlank()) return
        resolvePage(response.url.ifBlank { url }, html, subtitleCallback, callback)
    }

    /** The /download route can redirect to a file; disable auto-follow to avoid buffering that file. */
    private suspend fun resolveDownload(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val response = try {
            app.get(url, headers = PAGE_HEADERS, referer = referer, allowRedirects = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }

        val location = response.headers["Location"] ?: response.headers["location"]
        if (!location.isNullOrBlank()) {
            val target = resolveUrl(url, location) ?: location
            if (StarDimaData.mediaKind(target) != null) {
                emitDirect(target, "HyperWatching Download", referer, StarDimaData.mediaKind(target)!!, callback)
            } else {
                dispatch(target, "HyperWatching Download", referer, subtitleCallback, callback)
            }
            return
        }

        val contentType = (response.headers["Content-Type"] ?: response.headers["content-type"])
            .orEmpty().lowercase()
        if (contentType.startsWith("video/") || contentType.contains("application/octet-stream") ||
            contentType.contains("mpegurl") || contentType.contains("dash+xml")
        ) {
            val target = response.url.ifBlank { url }
            val kind = StarDimaData.mediaKind(target) ?: when {
                contentType.contains("mpegurl") -> StarDimaMediaKind.HLS
                contentType.contains("dash+xml") -> StarDimaMediaKind.DASH
                else -> StarDimaMediaKind.VIDEO
            }
            emitDirect(target, "HyperWatching Download", referer, kind, callback)
            return
        }
        if (response.code !in 200..299) return

        val body = response.text
        if (body.isBlank()) return
        resolvePage(response.url.ifBlank { url }, body, subtitleCallback, callback)
    }

    private suspend fun resolvePage(
        pageUrl: String,
        html: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val seen = HashSet<String>()
        val pageData = StarDimaData.parseHyperWatchingPage(html)
        if (pageData != null) {
            for (source in StarDimaData.collectSources(pageData)) {
                dispatch(source.url, source.label, source.referer ?: pageUrl, subtitleCallback, callback, seen)
            }
            resolveServerList(pageData, pageUrl, subtitleCallback, callback, seen)
        }

        for (candidate in mediaLinks(html, pageUrl)) {
            dispatch(candidate.first, candidate.second, pageUrl, subtitleCallback, callback, seen)
        }
    }

    /** HyperWatching exposes the actual embed URL from this per-server JSON route. */
    private suspend fun resolveServerList(
        pageData: JSONObject,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
    ) {
        val props = pageData.optJSONObject("props") ?: pageData
        val video = props.optJSONObject("video") ?: JSONObject()
        val hashId = video.optString("hashid").trim()
            .ifBlank { props.optString("hashid").trim() }
            .ifBlank { pathOf(pageUrl).trimEnd('/').substringAfterLast('/') }
            .takeIf { it.isNotBlank() && it != "download" && it != "watch" }
            ?: return
        val servers = video.optJSONArray("servers") ?: props.optJSONArray("servers") ?: JSONArray()
        val origin = originOf(pageUrl)

        for (index in 0 until minOf(servers.length(), MAX_SERVERS)) {
            val server = servers.optJSONObject(index) ?: continue
            val label = listOf("label", "name", "server_name", "title")
                .asSequence()
                .map { server.optString(it).trim() }
                .firstOrNull { it.isNotBlank() && it != "null" }
                ?: "HyperWatching Server ${index + 1}"
            val directUrl = listOf("url", "embed_url", "link", "src", "file")
                .asSequence()
                .map { server.optString(it).trim() }
                .firstOrNull { it.startsWith("http", true) }
            if (directUrl != null) {
                dispatch(directUrl, label, pageUrl, subtitleCallback, callback, seen)
                continue
            }

            val serverId = server.optString("id").toLongOrNull()
                ?: server.optString("server_id").toLongOrNull()
                ?: continue
            val endpoint = "$origin/embed/${encodePath(hashId)}/server/$serverId/url"
            val resolved = try {
                app.get(
                    endpoint,
                    headers = API_HEADERS,
                    referer = pageUrl,
                ).text.trim()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            val json = parseJson(resolved)
            val resolvedUrls = StarDimaData.collectSources(json)
            val picked = resolvedUrls.firstOrNull()?.url
                ?: extractUrlFromText(resolved)
                ?: continue
            dispatch(picked, label, pageUrl, subtitleCallback, callback, seen)
        }
    }

    private suspend fun dispatch(
        rawUrl: String,
        label: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String> = HashSet(),
    ) {
        val url = StarDimaData.unwrapSourceWrapper(rawUrl) ?: rawUrl.trim()
        if (!url.startsWith("http", true) || !seen.add(StarDimaData.dedupeKey(url))) return
        val parsed = runCatching { URI(url) }.getOrNull()
        val host = parsed?.host?.lowercase().orEmpty()
        if ((host == "hyperwatching.com" || host.endsWith(".hyperwatching.com")) &&
            parsed?.path.orEmpty().let { it.startsWith("/watch/") || it.startsWith("/download/") }
        ) return
        val kind = StarDimaData.mediaKind(url)
        if (kind != null) {
            emitDirect(url, label, referer, kind, callback)
            return
        }
        try {
            loadExtractor(url, referer, subtitleCallback, callback)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A failed mirror does not stop the remaining HyperWatching sources.
        }
    }

    private suspend fun emitDirect(
        url: String,
        label: String,
        referer: String,
        mediaKind: StarDimaMediaKind,
        callback: (ExtractorLink) -> Unit,
    ) {
        val type = when (mediaKind) {
            StarDimaMediaKind.HLS -> ExtractorLinkType.M3U8
            StarDimaMediaKind.DASH -> ExtractorLinkType.DASH
            StarDimaMediaKind.VIDEO -> ExtractorLinkType.VIDEO
        }
        callback(
            newExtractorLink("HyperWatching", label, url, type) {
                this.referer = referer
                this.quality = StarDimaData.parseQuality(label, url)
                    ?: com.lagradost.cloudstream3.utils.Qualities.Unknown.value
                this.headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to referer)
            },
        )
    }

    private fun mediaLinks(html: String, baseUrl: String): List<Pair<String, String>> {
        val document = Jsoup.parse(html, baseUrl)
        val links = LinkedHashMap<String, Pair<String, String>>()
        for (element in document.select("a[href],video[src],source[src],[data-url],[data-file]")) {
            val raw = listOf("href", "src", "data-url", "data-file")
                .asSequence()
                .map { element.attr(it).trim() }
                .firstOrNull { it.isNotBlank() }
                ?: continue
            val resolved = resolveUrl(baseUrl, raw) ?: continue
            if (StarDimaData.mediaKind(resolved) == null) continue
            val label = element.attr("label").ifBlank { element.text().trim() }
                .ifBlank { "HyperWatching" }
            links.putIfAbsent(StarDimaData.dedupeKey(resolved), resolved to label)
        }
        return links.values.toList()
    }

    companion object {
        private const val MAX_SERVERS = 12
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private val PAGE_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        )
        private val API_HEADERS = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "application/json, text/plain, */*",
            "X-Requested-With" to "XMLHttpRequest",
        )

        private fun parseJson(text: String): JSONObject? = try {
            val trimmed = text.trim()
            if (trimmed.startsWith("{")) JSONObject(trimmed) else null
        } catch (_: Exception) {
            null
        }

        private fun extractUrlFromText(text: String): String? {
            val trimmed = text.trim().trim('"', '\'')
            if (trimmed.startsWith("http", true)) return trimmed
            return Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
                .find(trimmed)?.value
                ?.replace("\\/", "/")
        }

        private fun originOf(url: String): String = try {
            val uri = URI(url)
            "${uri.scheme}://${uri.authority}"
        } catch (_: Exception) {
            "https://v2.hyperwatching.com"
        }

        private fun pathOf(url: String): String = try {
            URI(url).path.orEmpty()
        } catch (_: Exception) {
            ""
        }

        private fun resolveUrl(base: String, raw: String): String? = try {
            URI(base).resolve(raw.trim()).toString().takeIf { it.startsWith("http", true) }
        } catch (_: Exception) {
            raw.trim().takeIf { it.startsWith("http", true) }
        }

        private fun encodePath(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
    }
}
