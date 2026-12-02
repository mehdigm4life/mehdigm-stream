package com.animerco

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Streams public Mega video links to CloudStream as decrypted, seekable video byte ranges.
 * Mega's CDN stores encrypted chunks; passing its temporary CDN URL straight to ExoPlayer
 * would not produce a playable video. Only a live, decryptable video header is registered.
 */
internal object AnimercoMegaServer {
    internal data class MegaKeySpec(
        val fileId: String,
        val aesKey16: ByteArray,
        val nonce8: ByteArray,
    )

    internal data class VideoFormat(val extension: String, val contentType: String)

    private data class MegaNode(
        val downloadBaseUrl: String,
        val fileSize: Long,
        val expiresAtMs: Long,
    )

    private data class RegisteredStream(
        val keySpec: MegaKeySpec,
        val format: VideoFormat,
        val expiresAtMs: Long,
    )

    private data class ByteRange(val start: Long, val end: Long)

    private val nodeCache = ConcurrentHashMap<String, MegaNode>()
    private val streamRegistry = ConcurrentHashMap<String, RegisteredStream>()
    private val secureRandom = SecureRandom()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val processToken: String by lazy { randomHex(24) }

    @Volatile
    private var serverSocket: ServerSocket? = null

    private val workers = Executors.newFixedThreadPool(8) { runnable ->
        Thread(runnable, "Animerco-MegaStream").apply { isDaemon = true }
    }

    /** True only for Mega file/embed URLs that carry a usable public key in the fragment. */
    internal fun isMegaEmbedUrl(url: String): Boolean = parseMegaEmbedUrl(url) != null

    /** Parses modern /embed and /file links plus Mega's legacy #!file!key format. */
    internal fun parseMegaEmbedUrl(url: String): MegaKeySpec? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return null
        if (host != "mega.nz" && host != "mega.co.nz") return null

        val segments = uri.rawPath.orEmpty().split('/').filter(String::isNotBlank)
        val fragment = uri.rawFragment.orEmpty()
        val (fileId, keyToken) = when {
            segments.size >= 2 && segments[0].equals("embed", ignoreCase = true) ->
                segments[1] to fragment
            segments.size >= 2 && segments[0].equals("file", ignoreCase = true) ->
                segments[1] to fragment
            else -> {
                val legacy = LEGACY_FRAGMENT.matchEntire(fragment) ?: return null
                legacy.groupValues[1] to legacy.groupValues[2]
            }
        }

        if (!FILE_ID.matches(fileId) || !KEY_TOKEN.matches(keyToken)) return null
        val rawKey = decodeBase64Url(keyToken) ?: return null
        if (rawKey.size < 16) return null

        val aesKey = if (rawKey.size >= 32) {
            val words = ByteBuffer.wrap(rawKey, 0, 32).order(ByteOrder.BIG_ENDIAN)
            val keyWords = IntArray(8) { words.int }
            ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                .putInt(keyWords[0] xor keyWords[4])
                .putInt(keyWords[1] xor keyWords[5])
                .putInt(keyWords[2] xor keyWords[6])
                .putInt(keyWords[3] xor keyWords[7])
                .array()
        } else {
            rawKey.copyOfRange(0, 16)
        }
        val nonce = if (rawKey.size >= 32) {
            val words = ByteBuffer.wrap(rawKey, 16, 8).order(ByteOrder.BIG_ENDIAN)
            ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                .putInt(words.int)
                .putInt(words.int)
                .array()
        } else {
            ByteArray(8)
        }
        return MegaKeySpec(fileId, aesKey, nonce)
    }

    /**
     * Registers a short-lived local stream URL after asking Mega for the current file metadata.
     * The signed CDN URL and public file key are never persisted to disk or written to logs.
     */
    internal suspend fun registerMegaStream(embedUrl: String): String? = withContext(Dispatchers.IO) {
        val keySpec = parseMegaEmbedUrl(embedUrl) ?: return@withContext null
        val node = resolveNodeBlocking(keySpec.fileId) ?: return@withContext null
        if (node.fileSize <= MIN_VIDEO_BYTES) return@withContext null
        val format = probePlayableBytes(keySpec, node) ?: return@withContext null

        val now = System.currentTimeMillis()
        streamRegistry.entries.forEach { (slot, registered) ->
            if (registered.expiresAtMs <= now) streamRegistry.remove(slot, registered)
        }
        val slotId = randomHex(16)
        streamRegistry[slotId] = RegisteredStream(keySpec, format, now + STREAM_REGISTRATION_TTL_MS)

        val port = runCatching { ensureServerPort() }.getOrNull() ?: run {
            streamRegistry.remove(slotId)
            return@withContext null
        }
        "http://127.0.0.1:$port/stream/$processToken/$slotId/video.${format.extension}"
    }

    private fun resolveNodeBlocking(fileId: String, forceRefresh: Boolean = false): MegaNode? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            nodeCache[fileId]?.takeIf { it.expiresAtMs > now }?.let { return it }
        }

        return synchronized(nodeCache) {
            val secondLook = System.currentTimeMillis()
            if (!forceRefresh) {
                nodeCache[fileId]?.takeIf { it.expiresAtMs > secondLook }?.let { return@synchronized it }
            }

            try {
                val payload = JSONArray()
                    .put(
                        JSONObject()
                            .put("a", "g")
                            .put("g", 1)
                            .put("ssl", 2)
                            .put("p", fileId),
                    )
                    .toString()
                val request = Request.Builder()
                    .url(MEGA_API_URL)
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .header("User-Agent", MEGA_USER_AGENT)
                    .header("Origin", MEGA_ORIGIN)
                    .header("Referer", MEGA_REFERER)
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val responseText = response.body?.string()?.trim().orEmpty()
                    val result = runCatching { JSONArray(responseText) }.getOrNull() ?: return@use null
                    val item = result.optJSONObject(0) ?: return@use null
                    val rawDownloadUrl = item.optString("g").trim()
                    val fileSize = item.optLong("s", -1L)
                    val downloadBaseUrl = validatedMegaDownloadUrl(rawDownloadUrl) ?: return@use null
                    if (fileSize <= MIN_VIDEO_BYTES) return@use null

                    MegaNode(
                        downloadBaseUrl = downloadBaseUrl,
                        fileSize = fileSize,
                        expiresAtMs = System.currentTimeMillis() + NODE_CACHE_TTL_MS,
                    ).also { nodeCache[fileId] = it }
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun validatedMegaDownloadUrl(rawUrl: String): String? {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (!host.endsWith(".userstorage.mega.co.nz")) return null
        if (!uri.scheme.equals("https", ignoreCase = true) && !uri.scheme.equals("http", ignoreCase = true)) return null
        val base = rawUrl.substringBefore('#').trimEnd('/')
        return if (base.startsWith("http://", ignoreCase = true)) {
            "https://${base.substringAfter("://")}"
        } else {
            base
        }
    }

    @Synchronized
    private fun ensureServerPort(): Int {
        val existing = serverSocket
        if (existing != null && !existing.isClosed) return existing.localPort

        val created = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = created
        Thread({
            while (!created.isClosed) {
                try {
                    val client = created.accept()
                    workers.execute { handleClientSocket(client) }
                } catch (_: Exception) {
                    if (created.isClosed) break
                }
            }
        }, "Animerco-MegaAccept").apply {
            isDaemon = true
            start()
        }
        return created.localPort
    }

    private fun handleClientSocket(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = SOCKET_READ_TIMEOUT_MS
                client.tcpNoDelay = true
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.trim().split(WHITESPACE)
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.ROOT)
                val rawPath = parts[1].substringBefore('?')

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                val output = BufferedOutputStream(client.getOutputStream(), SOCKET_BUFFER_SIZE)
                if (method != "GET" && method != "HEAD") {
                    writeSimpleError(output, 405, "Method Not Allowed")
                    return
                }

                val pathParts = rawPath.trim('/').split('/')
                if (pathParts.size != 4 || pathParts[0] != "stream" || pathParts[1] != processToken) {
                    writeSimpleError(output, 403, "Forbidden")
                    return
                }
                val registered = streamRegistry[pathParts[2]]
                if (registered == null || registered.expiresAtMs <= System.currentTimeMillis() ||
                    pathParts[3] != "video.${registered.format.extension}"
                ) {
                    writeSimpleError(output, 404, "Not Found")
                    return
                }

                var node = resolveNodeBlocking(registered.keySpec.fileId)
                if (node == null) {
                    writeSimpleError(output, 502, "Bad Gateway")
                    return
                }

                val totalSize = node.fileSize
                val hasRange = !rangeHeader.isNullOrBlank()
                val requestedRange = if (hasRange) {
                    parseByteRange(rangeHeader.orEmpty(), totalSize)
                } else {
                    ByteRange(0L, totalSize - 1L)
                }
                if (requestedRange == null) {
                    writeRangeNotSatisfiable(output, totalSize)
                    return
                }

                val contentLength = requestedRange.end - requestedRange.start + 1L
                val status = if (hasRange) "206 Partial Content" else "200 OK"
                val headers = buildString {
                    append("HTTP/1.1 ").append(status).append("\r\n")
                    append("Content-Type: ").append(registered.format.contentType).append("\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: ").append(contentLength).append("\r\n")
                    if (hasRange) {
                        append("Content-Range: bytes ").append(requestedRange.start).append('-')
                            .append(requestedRange.end).append('/').append(totalSize).append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }

                if (method == "HEAD") {
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    output.flush()
                    return
                }

                val alignedStart = requestedRange.start / AES_BLOCK_SIZE * AES_BLOCK_SIZE
                val skipBytes = (requestedRange.start - alignedStart).toInt()
                val cipher = createCtrCipher(registered.keySpec, alignedStart, Cipher.DECRYPT_MODE)
                var response = openUpstream(node, alignedStart, requestedRange.end)
                if (!response.isSuccessful) {
                    response.close()
                    node = resolveNodeBlocking(registered.keySpec.fileId, forceRefresh = true) ?: run {
                        writeSimpleError(output, 502, "Upstream Expired")
                        return
                    }
                    response = openUpstream(node, alignedStart, requestedRange.end)
                }

                response.use { upstream ->
                    if (!upstream.isSuccessful) {
                        writeSimpleError(output, 502, "Upstream Error")
                        return
                    }
                    val input = upstream.body?.byteStream() ?: run {
                        writeSimpleError(output, 502, "Empty Upstream")
                        return
                    }

                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    var remaining = contentLength
                    var bytesToSkip = skipBytes
                    val inputBuffer = ByteArray(STREAM_BUFFER_SIZE)
                    while (remaining > 0L) {
                        val count = input.read(inputBuffer)
                        if (count <= 0) break
                        val decrypted = cipher.update(inputBuffer, 0, count) ?: continue
                        var offset = 0
                        var available = decrypted.size
                        if (bytesToSkip > 0) {
                            if (available <= bytesToSkip) {
                                bytesToSkip -= available
                                continue
                            }
                            offset = bytesToSkip
                            available -= bytesToSkip
                            bytesToSkip = 0
                        }
                        val writeCount = minOf(available.toLong(), remaining).toInt()
                        if (writeCount > 0) {
                            output.write(decrypted, offset, writeCount)
                            remaining -= writeCount.toLong()
                        }
                    }
                    output.flush()
                }
            } catch (_: Exception) {
                // ExoPlayer routinely closes the current range socket while seeking.
            }
        }
    }

    private fun probePlayableBytes(keySpec: MegaKeySpec, node: MegaNode): VideoFormat? = try {
        val end = minOf(PROBE_BYTES - 1L, node.fileSize - 1L)
        val expectedBytes = (end + 1L).toInt()
        openUpstream(node, 0L, end).use { response ->
            if (!response.isSuccessful) return@use null
            val input = response.body?.byteStream() ?: return@use null
            val encrypted = ByteArray(expectedBytes)
            var bytesRead = 0
            while (bytesRead < encrypted.size) {
                val count = input.read(encrypted, bytesRead, encrypted.size - bytesRead)
                if (count <= 0) break
                bytesRead += count
            }
            if (bytesRead < MIN_HEADER_BYTES) return@use null
            val decrypted = decryptRange(
                encryptedBytes = encrypted.copyOf(bytesRead),
                keySpec = keySpec,
                requestedStart = 0L,
                requestedEnd = bytesRead.toLong() - 1L,
            ) ?: return@use null
            detectVideoFormat(decrypted)
        }
    } catch (_: Exception) {
        null
    }

    internal fun detectVideoFormat(bytes: ByteArray): VideoFormat? {
        if (bytes.size < MIN_HEADER_BYTES) return null
        if ((4..minOf(32, bytes.size - 4)).any { offset -> matchesAscii(bytes, offset, "ftyp") }) {
            return VideoFormat("mp4", "video/mp4")
        }
        if (bytes[0] == 0x1a.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xdf.toByte() && bytes[3] == 0xa3.toByte()
        ) {
            return if (containsAscii(bytes, "webm")) {
                VideoFormat("webm", "video/webm")
            } else {
                VideoFormat("mkv", "video/x-matroska")
            }
        }
        if (matchesAscii(bytes, 0, "RIFF") && matchesAscii(bytes, 8, "AVI ")) {
            return VideoFormat("avi", "video/x-msvideo")
        }
        if (matchesAscii(bytes, 0, "FLV")) return VideoFormat("flv", "video/x-flv")
        if (bytes.size >= 377 && bytes[0] == 0x47.toByte() &&
            bytes[188] == 0x47.toByte() && bytes[376] == 0x47.toByte()
        ) return VideoFormat("ts", "video/mp2t")
        if (bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
            bytes[2] == 1.toByte() && bytes[3] == 0xba.toByte()
        ) return VideoFormat("mpg", "video/mpeg")
        return null
    }

    private fun containsAscii(bytes: ByteArray, value: String): Boolean =
        bytes.size >= value.length && (0..bytes.size - value.length).any { offset ->
            matchesAscii(bytes, offset, value)
        }

    private fun matchesAscii(bytes: ByteArray, offset: Int, value: String): Boolean =
        offset >= 0 && offset + value.length <= bytes.size &&
            value.indices.all { index -> bytes[offset + index] == value[index].code.toByte() }

    private fun openUpstream(node: MegaNode, start: Long, end: Long) = httpClient.newCall(
        Request.Builder()
            .url(appendRange(node.downloadBaseUrl, start, end))
            .get()
            .header("User-Agent", MEGA_USER_AGENT)
            .header("Accept", "*/*")
            .header("Referer", MEGA_REFERER)
            .build(),
    ).execute()

    private fun appendRange(baseUrl: String, start: Long, end: Long): String {
        val withoutFragment = baseUrl.substringBefore('#')
        val queryStart = withoutFragment.indexOf('?')
        val path = if (queryStart < 0) withoutFragment else withoutFragment.substring(0, queryStart)
        val query = if (queryStart < 0) "" else withoutFragment.substring(queryStart)
        return "${path.trimEnd('/')}/$start-$end$query"
    }

    private fun parseByteRange(header: String, totalSize: Long): ByteRange? {
        if (totalSize <= 0L || !header.startsWith("bytes=", ignoreCase = true)) return null
        val requested = header.substringAfter('=').trim()
        if (requested.isBlank() || ',' in requested) return null
        val dash = requested.indexOf('-')
        if (dash < 0) return null
        val left = requested.substring(0, dash).trim()
        val right = requested.substring(dash + 1).trim()

        if (left.isEmpty()) {
            val suffixLength = right.toLongOrNull()?.takeIf { it > 0L } ?: return null
            val start = (totalSize - suffixLength).coerceAtLeast(0L)
            return ByteRange(start, totalSize - 1L)
        }

        val start = left.toLongOrNull()?.takeIf { it in 0 until totalSize } ?: return null
        val end = right.toLongOrNull()?.coerceAtMost(totalSize - 1L) ?: (totalSize - 1L)
        if (end < start) return null
        return ByteRange(start, end)
    }

    /** Builds a Mega AES-CTR cipher at the 16-byte block containing [firstByteOffset]. */
    internal fun createCtrCipher(keySpec: MegaKeySpec, firstByteOffset: Long, mode: Int): Cipher {
        require(firstByteOffset >= 0L)
        val blockIndex = firstByteOffset / AES_BLOCK_SIZE
        val iv = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .put(keySpec.nonce8)
            .putLong(blockIndex)
            .array()
        return Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(mode, SecretKeySpec(keySpec.aesKey16, "AES"), IvParameterSpec(iv))
        }
    }

    /** Pure helper used by tests to verify the same offset/key math used by the range proxy. */
    internal fun decryptRange(
        encryptedBytes: ByteArray,
        keySpec: MegaKeySpec,
        requestedStart: Long,
        requestedEnd: Long,
    ): ByteArray? {
        if (requestedStart < 0L || requestedEnd < requestedStart) return null
        val alignedStart = requestedStart / AES_BLOCK_SIZE * AES_BLOCK_SIZE
        val skip = (requestedStart - alignedStart).toInt()
        val requestedLength = requestedEnd - requestedStart + 1L
        if (requestedLength > Int.MAX_VALUE) return null
        val decrypted = runCatching {
            createCtrCipher(keySpec, alignedStart, Cipher.DECRYPT_MODE).doFinal(encryptedBytes)
        }.getOrNull() ?: return null
        val from = skip
        val to = from + requestedLength.toInt()
        if (decrypted.size < to) return null
        return decrypted.copyOfRange(from, to)
    }

    private fun decodeBase64Url(token: String): ByteArray? {
        val normalized = token.replace('-', '+').replace('_', '/')
        if (normalized.isEmpty() || normalized.any { it !in BASE64_ALPHABET && it != '=' }) return null
        val firstPadding = normalized.indexOf('=')
        val unpadded = if (firstPadding >= 0) {
            if (normalized.substring(firstPadding).any { it != '=' } || normalized.length - firstPadding > 2) return null
            normalized.substring(0, firstPadding)
        } else {
            normalized
        }
        if (unpadded.isEmpty() || unpadded.length % 4 == 1) return null

        val output = ByteArray(unpadded.length * 3 / 4 + 2)
        var outputSize = 0
        var buffer = 0
        var bits = 0
        for (character in unpadded) {
            val value = BASE64_ALPHABET.indexOf(character)
            if (value < 0) return null
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                output[outputSize++] = (buffer ushr bits).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (bits > 0 && buffer != 0) return null
        return output.copyOf(outputSize)
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return buildString(byteCount * 2) {
            bytes.forEach { byte ->
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4]).append(HEX[value and 0x0f])
            }
        }
    }

    private fun writeRangeNotSatisfiable(output: BufferedOutputStream, totalSize: Long) {
        val response = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
            "Content-Range: bytes */$totalSize\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n\r\n"
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun writeSimpleError(output: BufferedOutputStream, code: Int, message: String) {
        runCatching {
            val response = "HTTP/1.1 $code $message\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private val FILE_ID = Regex("""[A-Za-z0-9_-]{6,64}""")
    private val KEY_TOKEN = Regex("""[A-Za-z0-9_-]{20,128}={0,2}""")
    private val LEGACY_FRAGMENT = Regex("""!?([A-Za-z0-9_-]{6,64})!([A-Za-z0-9_-]{20,128}={0,2})""")
    private val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val HEX = "0123456789abcdef"
    private val WHITESPACE = Regex("\\s+")

    private const val MEGA_API_URL = "https://g.api.mega.co.nz/cs?id=1"
    private const val MEGA_ORIGIN = "https://mega.nz"
    private const val MEGA_REFERER = "$MEGA_ORIGIN/"
    private const val MEGA_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/150.0.7871.63 Mobile Safari/537.36"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private const val AES_BLOCK_SIZE = 16L
    private const val MIN_VIDEO_BYTES = 1_024L
    private const val MIN_HEADER_BYTES = 8
    private const val PROBE_BYTES = 512L
    private const val NODE_CACHE_TTL_MS = 15 * 60_000L
    private const val STREAM_REGISTRATION_TTL_MS = 6 * 60 * 60_000L
    private const val SOCKET_READ_TIMEOUT_MS = 30_000
    private const val SOCKET_BUFFER_SIZE = 32 * 1024
    private const val STREAM_BUFFER_SIZE = 32 * 1024
}
