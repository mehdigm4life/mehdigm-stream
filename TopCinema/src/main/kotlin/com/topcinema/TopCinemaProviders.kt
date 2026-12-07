package com.topcinema

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal enum class TopCinemaProviderKind {
    STREAM_WISH,
    DOODSTREAM,
    STREAM_TAPE,
    FIRESTREAM,
    UQLOAD,
    VIDTUBE,
    OKSTREAM,
    UPDOWN,
    FILELIONS,
    BYSE,
    LULUSTREAM
}

/** Matches the provider labels returned by TopCinema, including common spacing/redirect aliases. */
internal object TopCinemaProviderRouter {
    fun kindFor(label: String): TopCinemaProviderKind? {
        val provider = label.lowercase()
        return when {
            "streamwish" in provider -> TopCinemaProviderKind.STREAM_WISH
            "dood" in provider -> TopCinemaProviderKind.DOODSTREAM
            "streamtape" in provider || "stream tape" in provider -> TopCinemaProviderKind.STREAM_TAPE
            "firestream" in provider || "fire stream" in provider || "frstream" in provider ->
                TopCinemaProviderKind.FIRESTREAM
            "uqload" in provider -> TopCinemaProviderKind.UQLOAD
            "vidtube" in provider -> TopCinemaProviderKind.VIDTUBE
            "okstream" in provider -> TopCinemaProviderKind.OKSTREAM
            "updown" in provider -> TopCinemaProviderKind.UPDOWN
            "filelions" in provider || "vidhide" in provider -> TopCinemaProviderKind.FILELIONS
            "byse" in provider -> TopCinemaProviderKind.BYSE
            "lulu" in provider -> TopCinemaProviderKind.LULUSTREAM
            else -> null
        }
    }
}

/** URL parsing for Firestream embeds, whose /e/<id> landing page currently redirects to frstream.life. */
internal object TopCinemaFireStreamUrls {
    private val idPattern = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val providerDomains = setOf("firestream.to", "firestream.site", "frstream.life")

    fun videoIdFrom(embedUrl: String?): String? {
        val parsed = embedUrl?.toHttpUrlOrNull() ?: return null
        if (!isProviderHost(parsed.host)) return null
        val id = parsed.encodedPath.trimEnd('/').substringAfterLast('/')
        return id.takeIf { idPattern.matches(it) }
    }

    fun originOfPage(pageUrl: String?): String? {
        val parsed = pageUrl?.toHttpUrlOrNull() ?: return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        return parsed.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
    }

    fun resolveEndpoint(pageUrl: String?, videoId: String): String? {
        if (!idPattern.matches(videoId)) return null
        val origin = originOfPage(pageUrl) ?: return null
        return "$origin/api/videos/$videoId/resolve"
    }

    fun playableUrl(rawUrl: String?, pageUrl: String): String? {
        val base = pageUrl.toHttpUrlOrNull() ?: return null
        val parsed = rawUrl?.trim()?.let(base::resolve) ?: return null
        val path = parsed.encodedPath.lowercase()
        if (!path.endsWith(".m3u8") && !path.endsWith(".mp4")) return null
        return parsed.toString()
    }

    private fun isProviderHost(host: String): Boolean {
        val normalized = host.lowercase().trimEnd('.')
        return providerDomains.any { normalized == it || normalized.endsWith(".$it") }
    }
}

/** Resolves Firestream's per-embed signed HLS URL using the token embedded in its redirected player page. */
class TCFireStream : ExtractorApi() {
    override var name = "FireStream"
    override var mainUrl = "https://firestream.to"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val videoId = TopCinemaFireStreamUrls.videoIdFrom(url) ?: return
        val pageResponse = try {
            app.get(url, referer = referer)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return
        }
        if (!pageResponse.isSuccessful) return

        val pageUrl = pageResponse.url.takeIf { it.isNotBlank() }
            ?: pageResponse.document.baseUri().ifBlank { url }
        val origin = TopCinemaFireStreamUrls.originOfPage(pageUrl) ?: return
        val token = pageResponse.document.selectFirst("script#token-blob")
            ?.data()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return
        val endpoint = TopCinemaFireStreamUrls.resolveEndpoint(pageUrl, videoId) ?: return

        val resolveResponse = try {
            app.post(
                endpoint,
                json = mapOf("blob" to token),
                headers = mapOf(
                    "Accept" to "application/json",
                    "Origin" to origin,
                    "Accept-Encoding" to "identity"
                ),
                referer = pageUrl
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return
        }
        if (!resolveResponse.isSuccessful) return

        val signedUrl = runCatching {
            JSONObject(resolveResponse.text).optString("signedVideoUrl").takeIf { it.isNotBlank() }
        }.getOrNull() ?: return
        val mediaUrl = TopCinemaFireStreamUrls.playableUrl(signedUrl, pageUrl) ?: return
        val type = if (mediaUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }

        callback(
            newExtractorLink(
                source = name,
                name = name,
                url = mediaUrl,
                type = type
            ) {
                this.referer = pageUrl
                this.quality = Qualities.Unknown.value
                this.headers = mapOf(
                    "Referer" to pageUrl,
                    "Origin" to origin,
                    "Accept-Encoding" to "identity"
                )
            }
        )
    }
}
