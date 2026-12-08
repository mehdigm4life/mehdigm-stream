package com.animezid

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*

class AnimezidStreamRubyComExtractor(userAgent: String = USER_AGENT) : AnimezidStreamRubyExtractor(userAgent) {
    override var mainUrl = "https://streamruby.com"
}

/**
 * StreamRuby (rubyvidhub.com / streamruby.com) embed host used by Animezid.
 *
 * Flow:
 *   POST /dl   op=embed&file_code={code}&auto=1&referer=...
 *   decode packed jwplayer config -> sources[0].file = master .m3u8
 *
 * The master playlist is expanded through M3u8Helper so every advertised quality is emitted.
 */
open class AnimezidStreamRubyExtractor(private val playerUserAgent: String = USER_AGENT) : ExtractorApi() {
    override var name = "StreamRuby"
    override var mainUrl = "https://rubyvidhub.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = url.trim().trimEnd('/')
        if (embedUrl.isBlank()) return

        var fileCode = embedUrl.substringAfterLast("/").substringBefore('?').substringBefore('#')
        // Some links look like /e/prefix-code.html ; keep the trailing 12-char code.
        if (fileCode.contains("-")) fileCode = fileCode.substringAfterLast('-')
        fileCode = fileCode.substringBefore('.').trim()
        if (fileCode.isBlank()) return

        val host = if (embedUrl.contains("://")) {
            embedUrl.substringAfter("://").substringBefore("/")
        } else {
            mainUrl.substringAfter("://").substringBefore("/")
        }
        val origin = "https://$host"

        val dlText = try {
            app.post(
                "$origin/dl",
                data = mapOf(
                    "op" to "embed",
                    "file_code" to fileCode,
                    "auto" to "1",
                    // The captured player submits an empty form referer; its HTTP Referer header
                    // independently identifies the current embed page.
                    "referer" to "",
                ),
                headers = mapOf(
                    "User-Agent" to playerUserAgent,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/jxl,image/avif,image/webp,image/apng,*/*;q=0.8",
                    "Accept-Language" to "en-US,en;q=0.9",
                    "Origin" to origin,
                    "Referer" to embedUrl,
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "same-origin",
                    "Sec-Fetch-User" to "?1",
                    "Sec-GPC" to "1",
                ),
                referer = embedUrl
            ).text
        } catch (_: Exception) {
            return
        }
        if (dlText.isBlank()) return

        val unpacked = try {
            JsUnpacker(dlText).unpack() ?: dlText
        } catch (_: Exception) {
            dlText
        }

        val streamUrl = Regex("""file:\s*["']([^"']+\.m3u8[^"']*)["']""")
            .find(unpacked)?.groupValues?.get(1)
            ?: Regex("""file:\s*["']([^"']+\.mp4[^"']*)["']""")
                .find(unpacked)?.groupValues?.get(1)
        if (streamUrl.isNullOrBlank()) return

        val linkHeaders = mapOf(
            "User-Agent" to playerUserAgent,
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Origin" to origin,
            "Referer" to "$origin/",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
            "Sec-GPC" to "1",
        )

        val generated = try {
            M3u8Helper.generateM3u8(name, streamUrl, "$origin/", headers = linkHeaders)
        } catch (_: Throwable) {
            emptyList()
        }
        if (generated.isNotEmpty()) {
            generated.forEach(callback)
            return
        }

        callback.invoke(
            newExtractorLink(
                source = name,
                name = name,
                url = streamUrl,
                type = if (streamUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "$origin/"
                this.quality = Qualities.Unknown.value
                this.headers = linkHeaders
            }
        )
    }
}
