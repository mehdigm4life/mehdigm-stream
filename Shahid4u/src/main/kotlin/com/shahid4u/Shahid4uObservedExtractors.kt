package com.shahid4u

import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import java.security.MessageDigest

/**
 * Extractors confirmed by the Shahid4u provider HAR. LuluStream/LPlayGo uses a packed JWPlayer
 * page; Upbolt exposes its signed HLS source through the normal XFS `/dl` form. Content.st keeps
 * its stream URL behind `/x/k/<id>`, whose plan proof is the SHA-256 of the exact JSON player plan.
 */
internal object Shahid4uObservedExtractors {
    private data class HtmlPage(val finalUrl: String, val html: String)

    private val quotedMediaUrl = Regex(
        """(?i)['"]([^'"\r\n<>]{1,2048}\.(?:m3u8|mp4)(?:\?[^'"\r\n<>]*)?)['"]"""
    )
    private val unquotedMediaUrl = Regex(
        """(?i)(?:(?:https?:)?//|/|[a-z0-9.-]+\.[a-z]{2,}(?::\d+)?/)[^\s'"<>\\]{0,2048}\.(?:m3u8|mp4)(?:\?[^\s'"<>\\]*)?"""
    )
    private val bareHostUrl = Regex("""(?i)^[a-z0-9][a-z0-9.-]*\.[a-z]{2,}(?::\d+)?/""")
    private val packedPlayerCode = Regex(
        """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('.*?',\s*\d+,\s*\d+,\s*'.*?'\.split\('\|'\).*?\)\)""",
        RegexOption.DOT_MATCHES_ALL
    )

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val proofJsonMapper = ObjectMapper()

    /**
     * Convert provider-player URL literals (absolute, protocol-relative, root-relative, or bare
     * host/path strings such as `s012.upbolt.to/hls/...`) to safe HTTP media URLs.
     */
    internal fun normalizeMediaUrl(rawUrl: String, baseUrl: String): String? {
        val raw = rawUrl.trim()
            .trim('"', '\'', ',', ';', ')', '}', ']')
            .replace("\\/", "/")
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\x26", "&", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
        if (raw.isBlank() || raw.length > 8192 || raw.startsWith("javascript:", ignoreCase = true)) return null

        val base = baseUrl.toHttpUrlOrNull()
        val absolute = when {
            raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true) -> raw
            raw.startsWith("//") -> "${base?.scheme ?: "https"}:$raw"
            raw.startsWith("/") -> base?.resolve(raw)?.toString()
            bareHostUrl.containsMatchIn(raw) -> "https://$raw"
            else -> base?.resolve(raw)?.toString()
        } ?: return null

        val parsed = absolute.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        val path = parsed.encodedPath.lowercase()
        if (!path.endsWith(".m3u8") && !path.endsWith(".mp4")) return null
        return parsed.toString()
    }

    /** Extract direct HLS/MP4 links from inline player configuration, including packed JWPlayer JS. */
    internal fun extractPlayerMediaUrls(html: String, pageUrl: String): List<String> {
        val expanded = StringBuilder(html.replace("\\/", "/"))
        val doc = Jsoup.parse(html, pageUrl)
        for (script in doc.select("script")) {
            val scriptText = script.data().ifBlank { script.html() }
            if (scriptText.isBlank()) continue
            expanded.append('\n').append(scriptText)
            packedPlayerCode.findAll(scriptText).forEach { packed ->
                runCatching { JsUnpacker(packed.value).unpack() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { expanded.append('\n').append(it) }
            }
        }

        val source = expanded.toString()
        val candidates = LinkedHashSet<String>()
        quotedMediaUrl.findAll(source).forEach { candidates.add(it.groupValues[1]) }
        unquotedMediaUrl.findAll(source).forEach { candidates.add(it.value) }
        return candidates.mapNotNull { normalizeMediaUrl(it, pageUrl) }.distinct()
    }

    private fun fileCode(url: String): String? {
        val path = url.toHttpUrlOrNull()?.encodedPath ?: return null
        val code = path.trim('/').substringAfterLast('/')
            .substringBefore('?')
            .removeSuffix(".html")
            .removePrefix("embed-")
            .removePrefix("emb-")
            .trim()
        return code.takeIf { it.matches(Regex("[A-Za-z0-9_-]{4,128}")) }
    }

    private fun originOf(url: String, fallback: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return fallback
        return "${parsed.scheme}://${parsed.host}"
    }

    private fun executeHtml(client: OkHttpClient, request: Request): HtmlPage? {
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                // Request identity encoding below so hosts which negotiate zstd do not return an
                // opaque binary page to OkHttp versions without zstd support.
                if (response.header("Content-Encoding").orEmpty().contains("zstd", ignoreCase = true)) return null
                val html = response.body?.string().orEmpty()
                if (html.isBlank()) return null
                HtmlPage(response.request.url.toString(), html)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun executeJson(client: OkHttpClient, request: Request): JSONObject? {
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                if (response.header("Content-Encoding").orEmpty().contains("zstd", ignoreCase = true)) return null
                JSONObject(response.body?.string().orEmpty())
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getPageRequest(url: String, referer: String): Request = Request.Builder()
        .url(url)
        .get()
        .header("User-Agent", Shahid4uExtractors.DESKTOP_UA)
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .header("Accept-Encoding", "identity")
        .header("Referer", referer)
        .build()

    private fun buildXfsPostRequest(
        page: HtmlPage,
        fileCode: String,
        referer: String?
    ): Request? {
        val pageBase = page.finalUrl.toHttpUrlOrNull() ?: return null
        val doc = Jsoup.parse(page.html, page.finalUrl)
        val form = doc.select("form").firstOrNull {
            it.attr("method").equals("post", ignoreCase = true)
        }
        val action = pageBase.resolve(form?.attr("action")?.ifBlank { "/dl" } ?: "/dl") ?: return null
        if (action.host != pageBase.host || action.scheme != pageBase.scheme || action.encodedPath != "/dl") return null

        val fields = LinkedHashMap<String, String>()
        form?.select("input[name]:not([disabled])")?.forEach { input ->
            val name = input.attr("name").trim()
            if (name.isNotEmpty()) fields[name] = input.attr("value")
        }
        fields["op"] = "embed"
        fields["file_code"] = fileCode
        if (fields["auto"].isNullOrBlank()) fields["auto"] = "1"
        fields["referer"] = referer.orEmpty()

        val body = FormBody.Builder().apply {
            fields.forEach { (name, value) -> add(name, value) }
        }.build()
        val embedOrigin = originOf(page.finalUrl, "${pageBase.scheme}://${pageBase.host}")
        return Request.Builder()
            .url(action)
            .post(body)
            .header("User-Agent", Shahid4uExtractors.DESKTOP_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Encoding", "identity")
            .header("Origin", embedOrigin)
            .header("Referer", page.finalUrl)
            .build()
    }

    private suspend fun extractXfsProvider(
        providerName: String,
        defaultOrigin: String,
        url: String,
        referer: String?,
        qualityHint: Int?,
        callback: (ExtractorLink) -> Unit
    ) = withContext(Dispatchers.IO) {
        val directUrl = normalizeMediaUrl(url, url)
        if (directUrl != null) {
            emitMediaLinks(providerName, listOf(directUrl), defaultOrigin, qualityHint, callback)
            return@withContext
        }

        val code = fileCode(url) ?: return@withContext
        val providerOrigin = originOf(url, defaultOrigin)
        val requestReferer = referer?.takeIf { it.isNotBlank() } ?: "$providerOrigin/"
        val cookieJar = Shahid4uExtractors.EphemeralCookieJar()
        val client = Shahid4uExtractors.newSessionClient(cookieJar = cookieJar)
        val cfClient = Shahid4uExtractors.newSessionClient(withCfKiller = true, cookieJar = cookieJar)
        val getRequest = runCatching { getPageRequest(url, requestReferer) }.getOrNull() ?: return@withContext

        var page = executeHtml(client, getRequest)
        var playerHtml = page?.html
        var sources = page?.let { extractPlayerMediaUrls(it.html, it.finalUrl) }.orEmpty()
        if (sources.isEmpty()) {
            executeHtml(cfClient, getRequest)?.let { cfPage ->
                page = cfPage
                playerHtml = cfPage.html
                sources = extractPlayerMediaUrls(cfPage.html, cfPage.finalUrl)
            }
        }

        if (sources.isEmpty()) {
            val embedPage = page ?: return@withContext
            val postRequest = buildXfsPostRequest(embedPage, code, referer) ?: return@withContext
            var postPage = executeHtml(client, postRequest)
            var postSources = postPage?.let { extractPlayerMediaUrls(it.html, embedPage.finalUrl) }.orEmpty()
            if (postSources.isEmpty()) {
                executeHtml(cfClient, postRequest)?.let { cfPostPage ->
                    postPage = cfPostPage
                    postSources = extractPlayerMediaUrls(cfPostPage.html, embedPage.finalUrl)
                }
            }
            postPage?.let { playerHtml = it.html }
            sources = postSources
        }

        if (sources.isEmpty()) return@withContext
        val quality = qualityHint ?: Shahid4uExtractors.detectQualityFromText(
            playerHtml,
            Qualities.P1080.value
        )
        emitMediaLinks(providerName, sources, providerOrigin, quality, callback)
    }

    suspend fun extractLuluStream(
        url: String,
        referer: String?,
        qualityHint: Int?,
        @Suppress("UNUSED_PARAMETER") subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = extractXfsProvider("LuluStream", "https://lplaygo.com", url, referer, qualityHint, callback)

    suspend fun extractUpbolt(
        url: String,
        referer: String?,
        qualityHint: Int?,
        @Suppress("UNUSED_PARAMETER") subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = extractXfsProvider("Upbolt", "https://upbolt.to", url, referer, qualityHint, callback)

    internal fun buildContentStUnlockBody(configJson: String): String? {
        return runCatching {
            val config = JSONObject(configJson)
            val pk = config.optString("pk").trim().takeIf { it.isNotEmpty() } ?: return null
            if (!config.has("pe")) return null
            val pe = config.optLong("pe", -1L)
            if (pe < 0L) return null

            // org.json may reorder nested object properties; Content.st hashes JSON.stringify(plan),
            // which preserves input insertion order. Jackson's tree keeps that order for the proof.
            val root = proofJsonMapper.readTree(configJson)
            val planNode = root.get("plan")
            val planJson = if (planNode == null) "undefined" else proofJsonMapper.writeValueAsString(planNode)
            val proof = MessageDigest.getInstance("SHA-256")
                .digest(planJson.toByteArray(Charsets.UTF_8))
                .joinToString(separator = "") { byte ->
                    val value = byte.toInt() and 0xff
                    HEX[value ushr 4].toString() + HEX[value and 0x0f]
                }
            JSONObject()
                .put("bc", "")
                .put("pd", proof)
                .put("pk", pk)
                .put("pe", pe)
                .toString()
        }.getOrNull()
    }

    private fun contentStConfig(html: String): String? {
        val doc = Jsoup.parse(html)
        val script = doc.selectFirst("script#pcfg") ?: return null
        return script.data().trim().takeIf { it.startsWith("{") && it.endsWith("}") }
            ?: script.html().trim().takeIf { it.startsWith("{") && it.endsWith("}") }
    }

    private fun isContentStSource(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return host == "content.st" || host.endsWith(".content.st")
    }

    suspend fun extractContentSt(
        url: String,
        referer: String?,
        qualityHint: Int?,
        @Suppress("UNUSED_PARAMETER") subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = withContext(Dispatchers.IO) {
        val directUrl = normalizeMediaUrl(url, url)
        val directHost = url.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        if (directUrl != null && isContentStSource(directUrl) && directHost.endsWith("content.st")) {
            emitMediaLinks("Content.st", listOf(directUrl), "https://content.st", qualityHint, callback)
            return@withContext
        }

        val code = fileCode(url) ?: return@withContext
        val input = url.toHttpUrlOrNull() ?: return@withContext
        val siteOrigin = if (input.host == "cdn.content.st") "https://content.st" else originOf(url, "https://content.st")
        val path = input.encodedPath
        val embedUrl = if (path.contains("/e/") || path.contains("/v/")) {
            url
        } else {
            "$siteOrigin/e/$code"
        }
        val requestReferer = referer?.takeIf { it.isNotBlank() } ?: "$siteOrigin/"
        val cookieJar = Shahid4uExtractors.EphemeralCookieJar()
        val client = Shahid4uExtractors.newSessionClient(cookieJar = cookieJar)
        val cfClient = Shahid4uExtractors.newSessionClient(withCfKiller = true, cookieJar = cookieJar)
        val getRequest = runCatching { getPageRequest(embedUrl, requestReferer) }.getOrNull() ?: return@withContext

        var page = executeHtml(client, getRequest)
        var configJson = page?.let { contentStConfig(it.html) }
        if (configJson == null) {
            executeHtml(cfClient, getRequest)?.let { cfPage ->
                page = cfPage
                configJson = contentStConfig(cfPage.html)
            }
        }
        val rawConfig = configJson ?: return@withContext
        val config = runCatching { JSONObject(rawConfig) }.getOrNull() ?: return@withContext
        val embedPageUrl = page?.finalUrl ?: embedUrl
        val videoId = config.optString("id").trim()
            .takeIf { it.matches(Regex("[A-Za-z0-9_-]{4,128}")) } ?: code

        var streamUrl = normalizeMediaUrl(config.optString("src").trim(), embedPageUrl)
        if (streamUrl == null) {
            val requestBody = buildContentStUnlockBody(rawConfig)?.toRequestBody(jsonMediaType)
                ?: return@withContext
            val apiUrl = embedPageUrl.toHttpUrlOrNull()?.newBuilder()
                ?.encodedPath("/x/k/$videoId")
                ?.query(null)
                ?.fragment(null)
                ?.build()
                ?.toString() ?: return@withContext
            val apiRequest = Request.Builder()
                .url(apiUrl)
                .post(requestBody)
                .header("User-Agent", Shahid4uExtractors.DESKTOP_UA)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("Origin", siteOrigin)
                .header("Referer", embedPageUrl)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Accept-Encoding", "identity")
                .build()
            val response = executeJson(client, apiRequest) ?: executeJson(cfClient, apiRequest)
                ?: return@withContext
            if (!response.optBoolean("ok", false)) return@withContext
            streamUrl = normalizeMediaUrl(response.optString("src").trim(), embedPageUrl)
        }

        val mediaUrl = streamUrl ?: return@withContext
        if (!isContentStSource(mediaUrl)) return@withContext
        val origin = originOf(embedPageUrl, siteOrigin)
        val quality = qualityHint ?: Shahid4uExtractors.detectQualityFromText(
            config.optString("title"),
            Qualities.P1080.value
        )
        emitMediaLinks("Content.st", listOf(mediaUrl), origin, quality, callback)
    }

    private suspend fun emitMediaLinks(
        providerName: String,
        urls: List<String>,
        refererOrigin: String,
        qualityHint: Int?,
        callback: (ExtractorLink) -> Unit
    ) {
        val origin = refererOrigin.trimEnd('/')
        val referer = "$origin/"
        val headers = linkedMapOf(
            "User-Agent" to Shahid4uExtractors.DESKTOP_UA,
            "Referer" to referer,
            "Origin" to origin
        )
        val seen = HashSet<String>()

        for (url in urls) {
            val cleanUrl = normalizeMediaUrl(url, referer) ?: continue
            if (!seen.add(cleanUrl)) continue
            val isHls = cleanUrl.toHttpUrlOrNull()?.encodedPath?.endsWith(".m3u8", ignoreCase = true) == true
            if (isHls) {
                val links = runCatching {
                    M3u8Helper.generateM3u8(
                        providerName,
                        cleanUrl,
                        referer,
                        quality = qualityHint,
                        headers = headers
                    )
                }.getOrDefault(emptyList())
                if (links.isNotEmpty()) {
                    links.forEach(callback)
                } else {
                    callback(newExtractorLink(providerName, providerName, cleanUrl, ExtractorLinkType.M3U8) {
                        this.referer = referer
                        this.quality = qualityHint ?: Qualities.P1080.value
                        this.headers = headers
                    })
                }
            } else {
                callback(newExtractorLink(providerName, providerName, cleanUrl, ExtractorLinkType.VIDEO) {
                    this.referer = referer
                    this.quality = qualityHint ?: Qualities.Unknown.value
                    this.headers = headers
                })
            }
        }
    }

    private const val HEX = "0123456789abcdef"
}

class Shahid4uLplaygoApi : ExtractorApi() {
    override val name = "LuluStream"
    override val mainUrl = "https://lplaygo.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = Shahid4uObservedExtractors.extractLuluStream(url, referer, null, subtitleCallback, callback)
}

class Shahid4uUpboltApi : ExtractorApi() {
    override val name = "Upbolt"
    override val mainUrl = "https://upbolt.to"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = Shahid4uObservedExtractors.extractUpbolt(url, referer, null, subtitleCallback, callback)
}

class Shahid4uContentStApi : ExtractorApi() {
    override val name = "Content.st"
    override val mainUrl = "https://content.st"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) = Shahid4uObservedExtractors.extractContentSt(url, referer, null, subtitleCallback, callback)
}
