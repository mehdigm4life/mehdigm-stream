package com.animewitcher

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import java.net.URI
import java.util.Locale

internal data class AnimeWitcherCatalogPage(
    val items: List<AnimeWitcherCatalogItem>,
    val hasNext: Boolean,
)

/** Firestore/Algolia transport. Search credentials are fetched at runtime and kept only in memory. */
internal class AnimeWitcherApi {
    private data class AlgoliaCredentials(val applicationId: String, val searchKey: String)

    companion object {
        const val FIRESTORE_PROJECT_ID = "animewitcher-1c66d"
        const val FIRESTORE_ORIGIN = "https://firestore.googleapis.com"
        const val FIRESTORE_DOCUMENTS_URL =
            "$FIRESTORE_ORIGIN/v1/projects/$FIRESTORE_PROJECT_ID/databases/(default)/documents"

        private const val PAGE_SIZE = 20
        private const val FIRESTORE_PAGE_SIZE = PAGE_SIZE + 1
        private const val MAX_COLLECTION_PAGES = 10
        private const val CONFIG_CACHE_MS = 10 * 60 * 1000L

        private val FIRESTORE_HEADERS = mapOf(
            "Accept" to "application/json",
            "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36",
        )
    }

    @Volatile
    private var cachedCredentials: List<AlgoliaCredentials>? = null
    @Volatile
    private var credentialsCachedAt: Long = 0L

    suspend fun firestoreDocument(documentPath: String): JsonNode? {
        val url = documentUrl(documentPath) ?: return null
        return getJson(url)
    }

    suspend fun catalogPage(indexName: String, query: String, page: Int): AnimeWitcherCatalogPage? {
        val safePage = page.coerceAtLeast(1)
        val credentials = searchCredentials()
        for (credential in credentials) {
            val endpoint = "https://${credential.applicationId}-dsn.algolia.net/1/indexes/" +
                "${AnimeWitcherParser.encodeFirestorePath(indexName)}/query"
            val body = mapOf(
                "query" to query,
                "page" to (safePage - 1),
                "hitsPerPage" to PAGE_SIZE,
                "attributesToRetrieve" to listOf(
                    "objectID", "name", "type", "poster_uri", "poster", "aniList_poster",
                    "cover_uri", "details", "story", "story_en", "tags", "rating", "average_rate", "dubbed",
                ),
            )
            val response = postJson(
                endpoint,
                body,
                mapOf(
                    "Accept" to "application/json",
                    "Content-Type" to "application/json",
                    "X-Algolia-Application-Id" to credential.applicationId,
                    "X-Algolia-API-Key" to credential.searchKey,
                ),
            ) ?: continue
            val hits = response.get("hits")?.takeIf { it.isArray } ?: continue
            val items = hits.mapNotNull(AnimeWitcherParser::parseAlgoliaCatalogItem)
                .distinctBy { it.id }
            val pageCount = response.path("nbPages").asInt(0)
            return AnimeWitcherCatalogPage(items, AnimeWitcherParser.hasNextPage(pageCount, safePage))
        }
        return null
    }

    suspend fun firestoreCatalogPage(category: String, page: Int): AnimeWitcherCatalogPage? {
        val safePage = page.coerceAtLeast(1)
        val orderField = if (category.equals("popular", ignoreCase = true)) "views" else "date_created"
        val query = mapOf(
            "from" to listOf(mapOf("collectionId" to "anime_list")),
            "orderBy" to listOf(
                mapOf(
                    "field" to mapOf("fieldPath" to orderField),
                    "direction" to "DESCENDING",
                ),
            ),
            "limit" to FIRESTORE_PAGE_SIZE,
            "offset" to ((safePage - 1) * PAGE_SIZE),
        )
        val response = runFirestoreQuery(query) ?: return null
        val documents = queryDocuments(response)
        val items = documents.mapNotNull(AnimeWitcherParser::parseFirestoreCatalogItem)
            .distinctBy { it.id }
        return AnimeWitcherCatalogPage(items.take(PAGE_SIZE), items.size > PAGE_SIZE)
    }

    /** Firestore's fallback is deliberately prefix-only; Algolia remains the full-text path. */
    suspend fun firestoreSearchPage(query: String, page: Int): AnimeWitcherCatalogPage? {
        val normalized = query.trim()
        if (normalized.isEmpty()) return AnimeWitcherCatalogPage(emptyList(), false)
        val safePage = page.coerceAtLeast(1)
        val filters = listOf(
            mapOf(
                "fieldFilter" to mapOf(
                    "field" to mapOf("fieldPath" to "name"),
                    "op" to "GREATER_THAN_OR_EQUAL",
                    "value" to mapOf("stringValue" to normalized),
                ),
            ),
            mapOf(
                "fieldFilter" to mapOf(
                    "field" to mapOf("fieldPath" to "name"),
                    "op" to "LESS_THAN",
                    "value" to mapOf("stringValue" to (normalized + "\uf8ff")),
                ),
            ),
        )
        val structuredQuery = mapOf(
            "from" to listOf(mapOf("collectionId" to "anime_list")),
            "where" to mapOf(
                "compositeFilter" to mapOf(
                    "op" to "AND",
                    "filters" to filters,
                ),
            ),
            "orderBy" to listOf(
                mapOf("field" to mapOf("fieldPath" to "name"), "direction" to "ASCENDING"),
            ),
            "limit" to FIRESTORE_PAGE_SIZE,
            "offset" to ((safePage - 1) * PAGE_SIZE),
        )
        val response = runFirestoreQuery(structuredQuery) ?: return null
        val items = queryDocuments(response).mapNotNull(AnimeWitcherParser::parseFirestoreCatalogItem)
            .distinctBy { it.id }
        return AnimeWitcherCatalogPage(items.take(PAGE_SIZE), items.size > PAGE_SIZE)
    }

    suspend fun episodes(animeId: String, seriesPoster: String? = null): List<AnimeWitcherEpisode> {
        val summary = firestoreDocument("anime_list/$animeId/episodes_summery/summery")
        val summaryEpisodes = AnimeWitcherParser.parseEpisodeSummary(summary, seriesPoster)
        if (summaryEpisodes.isNotEmpty()) return summaryEpisodes

        val documents = firestoreCollection("anime_list/$animeId/episodes")
        return documents.mapIndexedNotNull { index, document ->
            AnimeWitcherParser.parseEpisodeDocument(document, index, seriesPoster)
        }.distinctBy { it.id }.sortedWith(
            compareBy<AnimeWitcherEpisode> { it.number ?: Int.MAX_VALUE }.thenBy { it.id },
        )
    }

    suspend fun episode(animeId: String, episodeId: String): AnimeWitcherEpisode? {
        val document = firestoreDocument("anime_list/$animeId/episodes/$episodeId") ?: return null
        return AnimeWitcherParser.parseEpisodeDocument(document, 0)
    }

    suspend fun playbackServers(animeId: String, episodeId: String): List<AnimeWitcherVideoSource> {
        val summary = firestoreDocument("anime_list/$animeId/episodes/$episodeId/servers2/all_servers")
        val summaryServers = AnimeWitcherParser.parseServerSummary(summary)
        if (summaryServers.isNotEmpty()) return summaryServers
        return AnimeWitcherParser.parseServerDocuments(
            firestoreCollection("anime_list/$animeId/episodes/$episodeId/servers"),
        )
    }

    suspend fun resolveServerWords(server: AnimeWitcherVideoSource): List<String> {
        if (server.name.contains('/')) return emptyList()
        val wordsDocument = firestoreDocument("Settings/servers/servers/${server.name}") ?: return emptyList()
        val words = AnimeWitcherParser.parseServerWords(wordsDocument, server.name) ?: return emptyList()
        val firstPage = getText(server.url) ?: return emptyList()
        val firstTarget = AnimeWitcherParser.extractServerTarget(server.name, firstPage, words) ?: return emptyList()

        if (server.name.equals("MF", ignoreCase = true) &&
            !words.word3.isNullOrBlank() && !words.word4.isNullOrBlank()
        ) {
            val secondPage = getText(firstTarget) ?: return emptyList()
            val secondTarget = AnimeWitcherParser.extractSecondServerTarget(secondPage, words)
                ?: return emptyList()
            return listOf(secondTarget)
        }
        return listOf(firstTarget)
    }

    private suspend fun searchCredentials(): List<AlgoliaCredentials> {
        val now = System.currentTimeMillis()
        val cached = cachedCredentials
        if (cached != null && now - credentialsCachedAt < CONFIG_CACHE_MS) return cached

        val settingsUrl = documentUrl("Settings/constants")?.let { base ->
            "$base?mask.fieldPaths=search_settings.api_key" +
                "&mask.fieldPaths=search_settings.app_id_v4" +
                "&mask.fieldPaths=search_settings2.api_key" +
                "&mask.fieldPaths=search_settings2.app_id"
        } ?: return emptyList()
        val settingsDocument = getJson(settingsUrl) ?: return emptyList()
        val fields = AnimeWitcherParser.firestoreFields(settingsDocument) ?: return emptyList()
        val search = fields.path("search_settings")
        val search2 = fields.path("search_settings2")
        val options = listOf(
            AlgoliaCredentials(
                applicationId = search.path("app_id_v4").asText().trim(),
                searchKey = search.path("api_key").asText().trim(),
            ),
            AlgoliaCredentials(
                applicationId = search2.path("app_id").asText().trim(),
                searchKey = search2.path("api_key").asText().trim(),
            ),
        ).filter(::isUsableCredentials).distinctBy { it.applicationId }

        if (options.isNotEmpty()) {
            // Do not persist, log, or serialize these values; the cache is process-memory only.
            cachedCredentials = options
            credentialsCachedAt = now
        }
        return options
    }

    private fun isUsableCredentials(credentials: AlgoliaCredentials): Boolean =
        credentials.applicationId.matches(Regex("[A-Za-z0-9-]{3,40}")) &&
            credentials.searchKey.length in 8..512 &&
            credentials.searchKey.none { it == '\r' || it == '\n' }

    private suspend fun firestoreCollection(collectionPath: String): List<JsonNode> {
        val base = documentUrl(collectionPath) ?: return emptyList()
        val documents = ArrayList<JsonNode>()
        var token: String? = null
        var page = 0
        do {
            val query = buildString {
                append("pageSize=100")
                token?.takeIf(String::isNotBlank)?.let {
                    append("&pageToken=")
                    append(AnimeWitcherParser.encodeQueryValue(it))
                }
            }
            val response = getJson("$base?$query") ?: break
            val pageDocuments = response.get("documents")?.takeIf { it.isArray } ?: break
            pageDocuments.forEach { documents.add(it) }
            token = response.path("nextPageToken").asText().takeIf(String::isNotBlank)
            page++
        } while (!token.isNullOrBlank() && page < MAX_COLLECTION_PAGES)
        return documents
    }

    private suspend fun runFirestoreQuery(structuredQuery: Map<String, Any>): JsonNode? =
        postJson(
            "$FIRESTORE_DOCUMENTS_URL:runQuery",
            mapOf("structuredQuery" to structuredQuery),
            FIRESTORE_HEADERS + ("Content-Type" to "application/json"),
        )

    private suspend fun getJson(url: String): JsonNode? = try {
        val response = app.get(url, headers = FIRESTORE_HEADERS, cacheTime = 0)
        if (!response.isSuccessful) null else AnimeWitcherParser.parseJson(response.text)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun postJson(url: String, body: Any, headers: Map<String, String>): JsonNode? = try {
        val response = app.post(url, headers = headers, json = body)
        if (!response.isSuccessful) null else AnimeWitcherParser.parseJson(response.text)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun getText(url: String): String? {
        val safe = AnimeWitcherParser.safeHttpUrl(url) ?: return null
        val host = runCatching { URI(safe).host }.getOrNull()?.lowercase(Locale.ROOT) ?: return null
        val headers = mapOf(
            "Accept" to "text/html,application/xhtml+xml,application/json,*/*;q=0.8",
            "User-Agent" to FIRESTORE_HEADERS.getValue("User-Agent"),
            "Referer" to "https://$host/",
        )
        return try {
            val response = app.get(safe, headers = headers, referer = "https://$host/", cacheTime = 0)
            if (response.isSuccessful) response.text else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun documentUrl(documentPath: String): String? {
        val segments = documentPath.split('/').filter(String::isNotEmpty)
        if (segments.isEmpty() || segments.any { it == "." || it == ".." }) return null
        return "$FIRESTORE_DOCUMENTS_URL/${AnimeWitcherParser.encodeFirestorePath(documentPath)}"
    }

    private fun queryDocuments(response: JsonNode): List<JsonNode> {
        if (!response.isArray) return emptyList()
        return response.mapNotNull { result ->
            result.get("document")?.takeIf { it.isObject }
        }
    }
}
