package com.animewitcher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.DoubleNode
import com.fasterxml.jackson.databind.node.LongNode
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

internal enum class AnimeWitcherShowStatus { ONGOING, COMPLETED }

internal data class AnimeWitcherCatalogItem(
    val id: String,
    val title: String,
    val rawType: String,
    val posterUrl: String?,
    val plot: String?,
    val year: Int?,
    val tags: List<String>,
    val score: Double?,
    val dubbed: Boolean?,
    val showStatus: AnimeWitcherShowStatus?,
)

internal data class AnimeWitcherVideoSource(
    val name: String,
    val quality: String?,
    val url: String,
    val direct: Boolean,
    val openInBrowser: Boolean = false,
)

internal data class AnimeWitcherEpisode(
    val id: String,
    val name: String,
    val number: Int?,
    val posterUrl: String?,
    val sources: List<AnimeWitcherVideoSource>,
    val tempVideoUrl: String?,
)

internal data class AnimeWitcherServerWords(
    val name: String,
    val word1: String,
    val word2: String,
    val word3: String?,
    val word4: String?,
)

internal enum class AnimeWitcherMediaKind { M3U8, DASH, VIDEO }

internal data class AnimeWitcherRoute(
    val kind: String,
    val animeId: String,
    val episodeId: String? = null,
)

/** Pure data/URL helpers; kept separate from network calls so the wire formats can be tested. */
internal object AnimeWitcherParser {
    private val mapper = ObjectMapper()
    private val streamTapeHosts = setOf(
        "streamtape.com",
        "streamtape.net",
        "streamtape.xyz",
        "watchadsontape.com",
        "shavetape.cash",
    )

    fun parseJson(text: String): JsonNode? = runCatching { mapper.readTree(text) }.getOrNull()

    /** Converts Firestore REST Value objects into regular JSON values. */
    fun firestoreFields(document: JsonNode?): ObjectNode? {
        val rawFields = document?.get("fields")?.takeIf { it.isObject } ?: return null
        val result = mapper.createObjectNode()
        val iterator = rawFields.fields()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            result.set<JsonNode>(entry.key, decodeFirestoreValue(entry.value) ?: NullNode.instance)
        }
        return result
    }

    fun decodeFirestoreValue(value: JsonNode?): JsonNode? {
        if (value == null || value.isNull) return NullNode.instance
        if (!value.isObject) return value

        return when {
            value.has("stringValue") -> TextNode.valueOf(value.path("stringValue").asText())
            value.has("integerValue") -> value.path("integerValue").asText().toLongOrNull()?.let { LongNode.valueOf(it) }
                ?: TextNode.valueOf(value.path("integerValue").asText())
            value.has("doubleValue") -> DoubleNode.valueOf(value.path("doubleValue").asDouble())
            value.has("numberValue") -> DoubleNode.valueOf(value.path("numberValue").asDouble())
            value.has("booleanValue") -> BooleanNode.valueOf(value.path("booleanValue").asBoolean())
            value.has("timestampValue") -> TextNode.valueOf(value.path("timestampValue").asText())
            value.has("referenceValue") -> TextNode.valueOf(value.path("referenceValue").asText())
            value.has("bytesValue") -> TextNode.valueOf(value.path("bytesValue").asText())
            value.has("nullValue") -> NullNode.instance
            value.has("arrayValue") -> {
                val values = value.path("arrayValue").path("values")
                val array = mapper.createArrayNode()
                if (values.isArray) {
                    values.forEach { array.add(decodeFirestoreValue(it) ?: NullNode.instance) }
                }
                array
            }
            value.has("mapValue") -> {
                val fields = value.path("mapValue").path("fields")
                val result = mapper.createObjectNode()
                if (fields.isObject) {
                    val iterator = fields.fields()
                    while (iterator.hasNext()) {
                        val entry = iterator.next()
                        result.set<JsonNode>(entry.key, decodeFirestoreValue(entry.value) ?: NullNode.instance)
                    }
                }
                result
            }
            value.has("geoPointValue") -> {
                val point = value.path("geoPointValue")
                mapper.createObjectNode().apply {
                    set<JsonNode>("latitude", point.path("latitude"))
                    set<JsonNode>("longitude", point.path("longitude"))
                }
            }
            else -> value
        }
    }

    fun parseFirestoreCatalogItem(document: JsonNode?): AnimeWitcherCatalogItem? {
        val fields = firestoreFields(document) ?: return null
        val id = firstNonBlank(
            documentId(document?.path("name")?.asText().orEmpty()),
            text(fields.get("doc_id")),
            text(fields.get("docId")),
        ) ?: return null
        return parseCatalogFields(fields, id)
    }

    fun parseAlgoliaCatalogItem(hit: JsonNode?): AnimeWitcherCatalogItem? {
        if (hit == null || !hit.isObject) return null
        val id = firstNonBlank(
            text(hit.get("objectID")),
            text(hit.get("objectId")),
            text(hit.get("doc_id")),
            text(hit.get("docId")),
            documentId(text(hit.get("doc_ref")).orEmpty()),
        ) ?: return null
        return parseCatalogFields(hit, id)
    }

    private fun parseCatalogFields(fields: JsonNode, id: String): AnimeWitcherCatalogItem? {
        val alternatives = fields.path("alternative_titles")
        val title = firstNonBlank(
            text(fields.get("name")),
            text(fields.get("title")),
            text(alternatives.get("ar")),
            text(alternatives.get("en")),
            text(fields.get("english_title")),
        ) ?: return null

        val poster = firstNonBlank(
            text(fields.get("poster_uri")),
            text(fields.path("poster").get("medium")),
            text(fields.path("aniList_poster").get("medium")),
            text(fields.get("cover_uri")),
            text(fields.path("poster").get("large")),
            text(fields.path("aniList_poster").get("large")),
        )?.let(::safeHttpUrl)

        val details = fields.path("details")
        val year = firstNonBlank(text(details.get("year")), text(fields.get("year")))
            ?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2200 }
        val plot = firstNonBlank(
            text(fields.get("story")),
            text(fields.get("story_ar")),
            text(fields.get("synopsis")),
            text(fields.get("story_en")),
        )
        val tags = parseTags(fields.get("tags"), fields.get("tag"))
        val rating = fields.path("rating")
        val score = firstNonBlank(
            text(rating.get("rate")),
            text(fields.get("average_rate")),
            text(fields.get("score")),
        )?.toDoubleOrNull()?.takeIf { it in 0.0..10.0 }
        val dubbedNode = fields.get("dubbed")
        val dubbed = when {
            dubbedNode == null || dubbedNode.isNull -> null
            dubbedNode.isBoolean -> dubbedNode.asBoolean()
            else -> dubbedNode.asText().toBooleanStrictOrNull()
        }
        val showStatus = parseShowStatus(details.get("state"))
            ?: parseShowStatus(details.get("status"))
            ?: parseShowStatus(fields.get("state"))
            ?: parseShowStatus(fields.get("status"))

        return AnimeWitcherCatalogItem(
            id = id,
            title = title,
            rawType = text(fields.get("type")).orEmpty(),
            posterUrl = poster,
            plot = plot,
            year = year,
            tags = tags,
            score = score,
            dubbed = dubbed,
            showStatus = showStatus,
        )
    }

    private fun parseShowStatus(node: JsonNode?): AnimeWitcherShowStatus? {
        val status = text(node)?.lowercase(Locale.ROOT) ?: return null
        return when {
            status.contains("مستمر") || status.contains("يعرض") ||
                status.contains("ongoing") || status.contains("airing") || status.contains("returning") ->
                AnimeWitcherShowStatus.ONGOING
            status.contains("مكتمل") || status.contains("منتهي") || status.contains("انتهى") ||
                status.contains("completed") || status.contains("finished") || status.contains("ended") ->
                AnimeWitcherShowStatus.COMPLETED
            else -> null
        }
    }

    fun parseEpisodeDocument(document: JsonNode?, index: Int, seriesPoster: String? = null): AnimeWitcherEpisode? {
        val fields = firestoreFields(document) ?: return null
        val id = firstNonBlank(
            documentId(document?.path("name")?.asText().orEmpty()),
            text(fields.get("doc_id")),
            text(fields.get("episode_id")),
            text(fields.get("id")),
        ) ?: return null
        return parseEpisodeFields(fields, id, index, seriesPoster)
    }

    fun parseEpisodeSummary(document: JsonNode?, seriesPoster: String? = null): List<AnimeWitcherEpisode> {
        val fields = firestoreFields(document) ?: return emptyList()
        val rawEpisodes = fields.get("episodes")?.takeIf { it.isArray } ?: return emptyList()
        return rawEpisodes.mapIndexedNotNull { index, value ->
            val id = firstNonBlank(
                text(value.get("doc_id")),
                text(value.get("episode_id")),
                text(value.get("id")),
            ) ?: return@mapIndexedNotNull null
            parseEpisodeFields(value, id, index, seriesPoster)
        }.sortedWith(episodeComparator())
    }

    private fun parseEpisodeFields(
        fields: JsonNode,
        id: String,
        index: Int,
        seriesPoster: String?,
    ): AnimeWitcherEpisode {
        val translated = fields.path("title_translated")
        val order = firstInt(
            fields.get("order"),
            fields.get("episode_number"),
            fields.get("ep_num"),
            fields.get("episode"),
        )
        val number = order?.takeIf { it > 0 }
            ?: firstIntFromText(
                text(fields.get("name")),
                text(translated.get("ar")),
                id,
            )
            ?: (index + 1)
        val name = firstNonBlank(
            text(fields.get("name")),
            text(translated.get("ar")),
            text(translated.get("en")),
        ) ?: "الحلقة $number"
        val poster = firstNonBlank(text(fields.get("thumb_uri")), text(fields.get("poster_uri")))
            ?.let(::safeHttpUrl) ?: seriesPoster
        val sources = parseQualitySources(fields.get("qualities"))
        val tempVideo = text(fields.get("temp_video_uri"))?.let(::safeHttpUrl)
        return AnimeWitcherEpisode(
            id = id,
            name = name,
            number = number,
            posterUrl = poster,
            sources = sources,
            tempVideoUrl = tempVideo,
        )
    }

    fun parseServerSummary(document: JsonNode?): List<AnimeWitcherVideoSource> {
        val fields = firestoreFields(document) ?: return emptyList()
        return parseServerArray(fields.get("servers"))
    }

    fun parseServerDocuments(documents: List<JsonNode>): List<AnimeWitcherVideoSource> =
        documents.mapNotNull { document ->
            val fields = firestoreFields(document) ?: return@mapNotNull null
            val visible = fields.get("visible")
            if (visible != null && !visible.isNull && !visible.asBoolean(true)) return@mapNotNull null
            val id = documentId(document.path("name").asText()).orEmpty()
            parseServer(fields, id)
        }.distinctBy { it.url }

    private fun parseServerArray(array: JsonNode?): List<AnimeWitcherVideoSource> {
        if (array == null || !array.isArray) return emptyList()
        return array.mapNotNull { parseServer(it) }.distinctBy { it.url }
    }

    private fun parseServer(fields: JsonNode, fallbackName: String = ""): AnimeWitcherVideoSource? {
        val name = firstNonBlank(text(fields.get("name")), fallbackName) ?: return null
        val url = text(fields.get("link"))?.let(::safeHttpUrl) ?: return null
        return AnimeWitcherVideoSource(
            name = name,
            quality = text(fields.get("quality")),
            url = url,
            direct = fields.get("direct_link")?.asBoolean(false) == true,
            openInBrowser = fields.get("open_browser")?.asBoolean(false) == true,
        )
    }

    fun parseServerWords(document: JsonNode?, fallbackName: String): AnimeWitcherServerWords? {
        val fields = firestoreFields(document) ?: return null
        val name = firstNonBlank(text(fields.get("name")), fallbackName) ?: return null
        val word1 = text(fields.get("word1"))?.takeIf(String::isNotBlank) ?: return null
        val word2 = text(fields.get("word2"))?.takeIf(String::isNotBlank) ?: return null
        return AnimeWitcherServerWords(
            name = name,
            word1 = word1,
            word2 = word2,
            word3 = text(fields.get("word3")),
            word4 = text(fields.get("word4")),
        )
    }

    fun extractBetweenMarkers(text: String, startMarker: String, endMarker: String): String? {
        if (startMarker.isBlank() || endMarker.isBlank()) return null
        val normalized = text
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
        val start = normalized.indexOf(startMarker)
        if (start < 0) return null
        val contentStart = start + startMarker.length
        val end = normalized.indexOf(endMarker, contentStart)
        if (end < contentStart) return null
        return normalized.substring(contentStart, end).trim().takeIf(String::isNotBlank)
    }

    fun extractServerTarget(serverName: String, pageText: String, words: AnimeWitcherServerWords): String? {
        val extracted = extractBetweenMarkers(pageText, words.word1, words.word2) ?: return null
        if (serverName.equals("ST", ignoreCase = true)) {
            val id = extracted.substringAfterLast('=')
                .substringBefore('&')
                .trim()
                .trim('"', '\'', ')')
            if (id.matches(Regex("[A-Za-z0-9_-]{4,}"))) {
                return "https://streamtape.com/get_video?id=$id&dl=1"
            }
        }
        return cleanExtractedTarget(extracted)
    }

    fun extractSecondServerTarget(pageText: String, words: AnimeWitcherServerWords): String? {
        val word3 = words.word3?.takeIf(String::isNotBlank) ?: return null
        val word4 = words.word4?.takeIf(String::isNotBlank) ?: return null
        val extracted = extractBetweenMarkers(pageText, word3, word4) ?: return null
        return cleanExtractedTarget(extracted)
    }

    /**
     * StreamTape `/v/{id}` URLs are HTML player pages even when their title ends in `.mp4`.
     * `/get_video` is a short-lived signed redirect. Route both forms through `/v/{id}` so
     * CloudStream's StreamTape extractor can obtain the actual media URL before playback.
     */
    fun streamTapePlayerPageUrl(rawUrl: String): String? {
        val safeUrl = safeHttpUrl(rawUrl) ?: return null
        val uri = runCatching { URI(safeUrl) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (streamTapeHosts.none { host == it || host.endsWith(".$it") }) return null

        val pathSegments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
        val route = pathSegments.firstOrNull()?.lowercase(Locale.ROOT) ?: return null
        val id = when (route) {
            "get_video" -> uri.rawQuery.orEmpty().split('&').firstNotNullOfOrNull { parameter ->
                val key = decodeSegment(parameter.substringBefore('='))
                if (key?.equals("id", ignoreCase = true) == true) {
                    decodeSegment(parameter.substringAfter('=', ""))
                } else {
                    null
                }
            }
            "v", "e" -> pathSegments.getOrNull(1)
            else -> null
        }?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{4,80}")) } ?: return null

        val title = if (route == "v") {
            pathSegments.drop(2).takeIf { it.isNotEmpty() }?.joinToString("/") { encodeSegment(it) }
        } else {
            null
        }
        return buildString {
            append("https://streamtape.com/v/")
            append(id)
            title?.let { append('/'); append(it) }
        }
    }

    fun isStreamTapePlayerPage(rawUrl: String): Boolean {
        val safeUrl = safeHttpUrl(rawUrl) ?: return false
        val uri = runCatching { URI(safeUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (streamTapeHosts.none { host == it || host.endsWith(".$it") }) return false
        val segments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
        val route = segments.firstOrNull()?.lowercase(Locale.ROOT)
        return (route == "v" || route == "e") &&
            segments.getOrNull(1)?.matches(Regex("[A-Za-z0-9_-]{4,80}")) == true
    }

    private fun cleanExtractedTarget(raw: String): String? {
        var value = raw
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .trim()
            .trim('"', '\'', '`', ' ', ';')
        if (value.startsWith("//")) value = "https:$value"
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true)
        ) {
            value = "https://${value.trimStart('/')}"
        }
        return safeHttpUrl(value)
    }

    fun catalogUrl(animeId: String): String = "animewitcher://anime/${encodeSegment(animeId)}"

    fun episodeUrl(animeId: String, episodeId: String): String =
        "animewitcher://episode/${encodeSegment(animeId)}/${encodeSegment(episodeId)}"

    fun parseRoute(rawUrl: String): AnimeWitcherRoute? {
        val input = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
        val uri = when {
            input.scheme.equals("animewitcher", ignoreCase = true) -> input
            // Older builds let CloudStream's fixUrl prepend mainUrl to the custom route.
            // Keep those already-cached detail links working after the plugin is updated.
            (input.scheme.equals("http", ignoreCase = true) || input.scheme.equals("https", ignoreCase = true)) &&
                input.host?.equals("firestore.googleapis.com", ignoreCase = true) == true &&
                input.rawPath.orEmpty().startsWith("/animewitcher://") ->
                runCatching { URI(input.rawPath.orEmpty().removePrefix("/")) }.getOrNull() ?: return null
            else -> return null
        }
        if (!uri.scheme.equals("animewitcher", ignoreCase = true)) return null
        val kind = uri.host?.lowercase(Locale.ROOT) ?: return null
        val segments = uri.rawPath.orEmpty().split('/').filter(String::isNotBlank).mapNotNull(::decodeSegment)
        val animeId = segments.firstOrNull()?.takeIf(String::isNotBlank) ?: return null
        if (animeId.contains('/') || animeId == "." || animeId == "..") return null
        return when (kind) {
            "anime" -> AnimeWitcherRoute(kind = kind, animeId = animeId)
            "episode" -> segments.getOrNull(1)?.takeIf { it.isNotBlank() && !it.contains('/') && it != "." && it != ".." }?.let {
                AnimeWitcherRoute(kind = kind, animeId = animeId, episodeId = it)
            }
            else -> null
        }
    }

    fun documentId(resourceName: String): String? {
        if (resourceName.isBlank()) return null
        val documentPath = resourceName.substringAfter("/documents/", resourceName)
        return documentPath.substringAfterLast('/').takeIf(String::isNotBlank)?.let(::decodeSegment)
    }

    fun encodeFirestorePath(documentPath: String): String = documentPath
        .split('/')
        .filter(String::isNotEmpty)
        .joinToString("/") { encodeSegment(it) }

    fun encodeQueryValue(value: String): String = encodeSegment(value)

    fun safeHttpUrl(raw: String): String? {
        val value = raw.trim().replace("&amp;", "&").replace("\\/", "/")
        if (value.isBlank()) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) && !uri.scheme.equals("http", ignoreCase = true)) {
            return null
        }
        if (uri.host.isNullOrBlank()) return null
        return uri.toString()
    }

    fun mediaKind(rawUrl: String, knownDirect: Boolean = false): AnimeWitcherMediaKind? {
        // StreamTape player URLs can have an .mp4-looking title but return HTML, not media bytes.
        if (streamTapePlayerPageUrl(rawUrl) != null) return null
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") -> AnimeWitcherMediaKind.M3U8
            path.endsWith(".mpd") -> AnimeWitcherMediaKind.DASH
            Regex("\\.(?:mp4|m4v|mkv|webm|mov|avi|ts)$").containsMatchIn(path) -> AnimeWitcherMediaKind.VIDEO
            knownDirect -> AnimeWitcherMediaKind.VIDEO
            else -> null
        }
    }

    fun hasNextPage(pageCount: Int, oneBasedPage: Int): Boolean = pageCount > oneBasedPage.coerceAtLeast(1)

    fun qualityHeight(label: String?): Int? {
        val value = label.orEmpty().lowercase(Locale.ROOT)
        if (value.contains("4k") || value.contains("2160")) return 2160
        if (value.contains("1440")) return 1440
        return Regex("(?<!\\d)(\\d{3,4})\\s*p?")
            .find(value)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in setOf(240, 360, 480, 540, 720, 1080, 1440, 2160) }
    }

    fun normalizeSearchText(raw: String): String {
        val decomposed = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return decomposed
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[أإآٱ]"), "ا")
            .replace("ى", "ي")
            .replace("ة", "ه")
            .replace("ؤ", "و")
            .replace("ئ", "ي")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
    }

    fun isAnimeMovie(rawType: String): Boolean {
        val type = normalizeSearchText(rawType)
        return type.contains("فيلم") || type.contains("movie")
    }

    fun isOva(rawType: String): Boolean = normalizeSearchText(rawType).contains("ova")

    private fun parseQualitySources(node: JsonNode?): List<AnimeWitcherVideoSource> {
        if (node == null || !node.isArray) return emptyList()
        return node.mapNotNull { source ->
            val url = firstNonBlank(text(source.get("video_uri")), text(source.get("url")))
                ?.let(::safeHttpUrl) ?: return@mapNotNull null
            AnimeWitcherVideoSource(
                name = firstNonBlank(text(source.get("name")), text(source.get("quality"))) ?: "جودة مباشرة",
                quality = firstNonBlank(text(source.get("name")), text(source.get("quality"))),
                url = url,
                direct = streamTapePlayerPageUrl(url) == null,
            )
        }.distinctBy { it.url }
    }

    private fun parseTags(tags: JsonNode?, singleTag: JsonNode?): List<String> {
        val result = LinkedHashSet<String>()
        if (tags != null && tags.isArray) {
            tags.forEach { tag -> text(tag)?.takeIf(String::isNotBlank)?.let(result::add) }
        } else {
            text(tags)?.split(',', '،', '|')?.map(String::trim)?.filter(String::isNotBlank)?.let(result::addAll)
        }
        text(singleTag)?.split(',', '،', '|')?.map(String::trim)?.filter(String::isNotBlank)?.let(result::addAll)
        return result.toList()
    }

    private fun episodeComparator(): Comparator<AnimeWitcherEpisode> =
        compareBy<AnimeWitcherEpisode> { it.number ?: Int.MAX_VALUE }.thenBy { it.id }

    private fun firstInt(vararg nodes: JsonNode?): Int? = nodes.firstNotNullOfOrNull { node ->
        if (node == null || node.isNull) null
        else node.asInt().takeIf { node.isNumber || it != 0 || node.asText() == "0" }
    }

    private fun firstIntFromText(vararg values: String?): Int? {
        val patterns = listOf(
            Regex("(?i)(?:episode|ep|الحلقة)\\s*[-#:]?\\s*(\\d+)"),
            Regex("(?:^|\\D)(\\d+)(?:\\D*$)"),
        )
        for (value in values) {
            if (value.isNullOrBlank()) continue
            for (pattern in patterns) {
                val number = pattern.find(value)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (number != null && number > 0) return number
            }
        }
        return null
    }

    private fun firstNonBlank(vararg values: String?): String? = values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun text(node: JsonNode?): String? {
        if (node == null || node.isNull || node.isMissingNode) return null
        val value = if (node.isValueNode) node.asText() else null
        return value?.trim()?.takeIf(String::isNotBlank)
    }

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    private fun decodeSegment(value: String): String? = runCatching {
        URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8.name())
    }.getOrNull()
}
