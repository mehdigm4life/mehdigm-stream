package com.animerco

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URI
import kotlin.random.Random

/** Extracts Videa.hu's signed XML streams used by Animerco's "Michi" mirror. */
class AnimercoVideaExtractor : ExtractorApi() {
    override val name = "Videa"
    override val mainUrl = "https://videa.hu"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val videoId = Regex("""[?&]v=([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: url.substringAfterLast('-').substringBefore('?').takeIf { it.length in 8..24 }
            ?: return
        val playerUrl = "$mainUrl/player?v=$videoId"
        val playerResponse = try {
            app.get(playerUrl, headers = browserHeaders, referer = referer ?: "$mainUrl/")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        if (!playerResponse.isSuccessful) return
        val playerHtml = playerResponse.text
        val nonce = Regex("""_xt\s*=\s*["']([^"']+)["']""")
            .find(playerHtml)?.groupValues?.get(1)
            ?: return

        val paramL = if (nonce.length >= 32) nonce.substring(0, 32) else nonce.padEnd(32, 'a')
        val paramSPart = nonce.drop(32)
        val unscrambled = buildString(32) {
            for (index in 0 until 32) {
                val secretIndex = VIDEA_SECRET.indexOf(paramL[index]).takeIf { it >= 0 } ?: 0
                val sourceIndex = index - (secretIndex - 31)
                val safeIndex = when {
                    paramSPart.isEmpty() || sourceIndex < 0 -> 0
                    sourceIndex >= paramSPart.length -> paramSPart.length - 1
                    else -> sourceIndex
                }
                append(if (paramSPart.isNotEmpty()) paramSPart[safeIndex] else 'a')
            }
        }

        val seedAlphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
        val seed = (1..8).map { seedAlphabet[Random.nextInt(seedAlphabet.length)] }.joinToString("")
        val paramT = unscrambled.take(16).padEnd(16, '0')
        val rc4KeyPart = unscrambled.drop(16)
        val xmlUrl = "$mainUrl/player/xml?platform=desktop&v=$videoId&_s=$seed&_t=$paramT"
        val xmlResponse = try {
            app.get(
                xmlUrl,
                headers = browserHeaders + mapOf("Accept" to "*/*", "Origin" to mainUrl),
                referer = playerUrl,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        if (!xmlResponse.isSuccessful) return

        val rawXml = xmlResponse.text.trim()
        if (rawXml.isEmpty()) return
        val xs = xmlResponse.headers["x-videa-xs"]
            ?: xmlResponse.headers["X-Videa-Xs"]
            ?: ""
        val xml = if (rawXml.startsWith("<")) {
            rawXml
        } else {
            val encoded = runCatching { Base64.decode(rawXml, Base64.DEFAULT) }.getOrNull() ?: return
            rc4Decrypt(encoded, "$rc4KeyPart$seed$xs")
        }
        if (xml.isBlank()) return

        val document = Jsoup.parse(xml, "", Parser.xmlParser())
        if (document.selectFirst("error") != null) return
        for (source in document.select("video_source").sortedByDescending { quality(it.attr("name")) }) {
            val qualityName = source.attr("name").trim()
            val rawVideoUrl = source.text().trim()
            if (rawVideoUrl.isEmpty()) continue
            val expiry = source.attr("exp").trim()
            val md5 = document.getElementsByTag("hash_value_$qualityName")
                .firstOrNull()?.text()?.trim().orEmpty()
            val mediaUrl = rawVideoUrl.let { if (it.startsWith("//")) "https:$it" else it }
            val signedUrl = if (md5.isNotEmpty() && expiry.isNotEmpty()) {
                val separator = if ('?' in mediaUrl) '&' else '?'
                "$mediaUrl${separator}md5=$md5&expires=$expiry"
            } else {
                mediaUrl
            }
            val label = if (qualityName.isBlank()) "Videa" else "Videa [$qualityName]"
            val type = if (URI(signedUrl).path.orEmpty().endsWith(".m3u8", ignoreCase = true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = label,
                    url = signedUrl,
                    type = type,
                ) {
                    this.referer = playerUrl
                    this.quality = quality(qualityName)
                    this.headers = mapOf(
                        "Origin" to mainUrl,
                        "User-Agent" to BROWSER_UA,
                    )
                },
            )
        }
    }

    private fun quality(name: String): Int = when (AnimercoParser.qualityFromText(name)) {
        2160 -> Qualities.P2160.value
        1440 -> Qualities.P1440.value
        1080 -> Qualities.P1080.value
        720 -> Qualities.P720.value
        480 -> Qualities.P480.value
        360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun rc4Decrypt(data: ByteArray, key: String): String {
        if (key.isEmpty()) return ""
        val state = IntArray(256) { it }
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        var j = 0
        for (i in 0 until 256) {
            j = (j + state[i] + (keyBytes[i % keyBytes.size].toInt() and 0xFF)) and 0xFF
            val value = state[i]
            state[i] = state[j]
            state[j] = value
        }

        val output = ByteArray(data.size)
        var i = 0
        j = 0
        for (index in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + state[i]) and 0xFF
            val value = state[i]
            state[i] = state[j]
            state[j] = value
            val keyByte = state[(state[i] + state[j]) and 0xFF]
            output[index] = ((data[index].toInt() and 0xFF) xor keyByte).toByte()
        }
        return String(output, Charsets.UTF_8)
    }

    private companion object {
        const val VIDEA_SECRET = "xHb0ZvME5q8CBcoQi6AngerDu3FGO9fkUlwPmLVY_RTzj2hJIS4NasXWKy1td7p"
        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val browserHeaders = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        )
    }
}
