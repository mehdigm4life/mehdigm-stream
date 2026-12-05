package com.cartoonanime

import android.util.Log
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Prevents repeated session bootstrap attempts during a short failure cooldown. */
internal class SessionFailureCooldown(private val durationMs: Long) {
    init {
        require(durationMs >= 0L)
    }

    private var retryAtElapsedMs = 0L

    fun recordFailure(nowElapsedMs: Long) {
        retryAtElapsedMs = nowElapsedMs + durationMs
    }

    fun remainingMs(nowElapsedMs: Long): Long =
        (retryAtElapsedMs - nowElapsedMs).coerceAtLeast(0L)

    fun clear() {
        retryAtElapsedMs = 0L
    }
}

/** Correlated, privacy-conscious diagnostics for one CartoonAnime operation. */
internal class CartoonAnimeDiagnosticSession(operationName: String) {
    val id: String = UUID.randomUUID().toString().replace("-", "").take(8)
    private val operation = safeToken(operationName)
    private val sequence = AtomicInteger()

    init {
        info("trace_started", "operation" to operation)
    }

    fun info(event: String, vararg fields: Pair<String, Any?>) = write(Log.INFO, event, fields)

    fun warn(event: String, vararg fields: Pair<String, Any?>) = write(Log.WARN, event, fields)

    fun error(event: String, vararg fields: Pair<String, Any?>) = write(Log.ERROR, event, fields)

    fun exception(event: String, throwable: Throwable, vararg fields: Pair<String, Any?>) {
        val safeFields = fields.toMutableList()
        safeFields += "exception" to exceptionSummary(throwable)
        write(Log.ERROR, event, safeFields.toTypedArray())
    }

    fun response(
        method: String,
        route: String,
        status: Int,
        elapsedMs: Long,
        body: String,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
    ) {
        val classification = classifyResponse(status, body)
        val expected = classification == "ok" || classification == "redirect"
        val fields = arrayOf(
            "method" to method,
            "route" to safeRoute(route),
            "status" to status,
            "classification" to classification,
            "elapsed_ms" to elapsedMs,
            "body_chars" to body.length,
            "content_type" to (contentType ?: "unknown"),
            "response_headers" to headers.entries.joinToString(",") { "${it.key}=${it.value}" },
            "body_preview" to safePreview(body),
        )
        if (expected) info("http_response", *fields) else warn("http_response", *fields)
    }

    private fun write(level: Int, eventName: String, fields: Array<out Pair<String, Any?>>) {
        val line = buildString {
            append("trace=").append(id)
            append(" seq=").append(sequence.incrementAndGet())
            append(" op=").append(operation)
            append(" event=").append(safeToken(eventName))
            fields.forEach { (key, value) ->
                append(' ').append(safeKey(key)).append('=').append(safeValue(key, value))
            }
        }
        // A diagnostics backend failure must never change provider behavior.
        runCatching { Log.println(level, TAG, line) }
    }

    companion object {
        const val TAG = "CartoonAnimeDiag"

        private val hostPattern = Regex("[a-z0-9.-]{1,253}")
        private val tokenPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")
        private val keyPattern = Regex("[A-Za-z][A-Za-z0-9_]{0,39}")
        private val sensitiveAssignment = Regex(
            """(?i)(?<![A-Za-z0-9_])(["']?(?:authorization|cookie|set-cookie|session|token|access[_-]?token|refresh[_-]?token|signature|sig|challenge|attestation|chain|certificate|nonce|iid|android[_-]?id|device[_-]?id|imei|imsi|serial|phone|email|user[_-]?id|account[_-]?id|password|secret|private[_-]?key|api[_-]?key|url|src|href|file|link|cartoon[_-]?id|episode[_-]?id)["']?\s*[:=]\s*)(?:"(?:\\.|[^"])*"|'(?:\\.|[^'])*'|[^,\s}&]+)""",
        )
        private val urlPattern = Regex("""(?i)https?://[^\s"'<>]+""")
        private val authPattern = Regex("""(?i)\b(Basic|Bearer)\s+[A-Za-z0-9_+/=-]+""")
        private val jwtPattern = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""")
        private val opaquePattern = Regex("""(?<![A-Za-z0-9])[A-Za-z0-9_+/=-]{96,}(?![A-Za-z0-9])""")
        private val emailPattern = Regex("""(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b""")
        private val phonePattern = Regex("""(?<!\w)\+?\d[\d(). -]{7,}\d(?!\w)""")
        private val ipv4Pattern = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
        private val deviceBlockPattern = Regex(
            """(?i)(?:(?:device|phone|android|fingerprint|attestation|integrity|hardware|ip)[\s_-]{0,30}(?:(?:is|has[\s_-]+been)[\s_-]+)?(?:ban(?:ned)?|block(?:ed)?|blacklist(?:ed)?|den(?:y|ied)|reject(?:ed)?|restrict(?:ed)?)|(?:ban(?:ned)?|block(?:ed)?|blacklist(?:ed)?|den(?:y|ied)|reject(?:ed)?|restrict(?:ed)?)[\s_-]{0,30}(?:by[\s_-]+)?(?:device|phone|android|fingerprint|attestation|integrity|hardware|ip))""",
        )
        private val cloudflareBlockPattern = Regex(
            """(?i)(?:attention required!?|cf-mitigated\s*[:=]\s*challenge|cloudflare ray id|error\s*1020)""",
        )
        private val generalBlockPattern = Regex(
            """(?i)\b(?:banned|blocked|blacklisted|access denied|not allowed|temporarily restricted)\b""",
        )

        /** Host and route only. Query values, credentials, and long IDs are never included. */
        internal fun safeRoute(rawUrl: String): String {
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return "unparseable_route"
            val host = uri.host.orEmpty().lowercase(Locale.ROOT)
                .takeIf(hostPattern::matches)
                .orEmpty()
            val segments = uri.rawPath.orEmpty().split('/').filter(String::isNotBlank).map { segment ->
                when {
                    segment.length > 64 -> "<segment>"
                    segment.matches(Regex("\\d+")) -> "<id>"
                    segment.matches(Regex("(?i)[a-f0-9]{8,}")) -> "<id>"
                    segment.length > 32 -> "<segment>"
                    segment.matches(Regex("(?i)[a-z0-9_-]{8,}")) && segment.any(Char::isDigit) -> "<id>"
                    segment.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in "._-" } -> "<segment>"
                    else -> segment
                }
            }
            val path = if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
            return if (host.isBlank()) path else host + path
        }

        /** Query parameter names can help debug routing; their values are deliberately omitted. */
        internal fun queryKeys(rawUrl: String): String {
            val query = runCatching { URI(rawUrl).rawQuery }.getOrNull().orEmpty()
            if (query.isBlank()) return "none"
            return query.split('&').mapNotNull { part ->
                part.substringBefore('=', "").takeIf { it.matches(keyPattern) }
            }.distinct().take(20).joinToString(",").ifBlank { "unknown" }
        }

        /** Redacts credentials and identifiers while preserving error codes/messages for diagnosis. */
        internal fun safePreview(raw: String, maxChars: Int = 900): String {
            var value = raw
                .filter { it.code >= 0x20 || it == '\n' || it == '\r' || it == '\t' }
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\t', ' ')
                .trim()
            value = sensitiveAssignment.replace(value) { match -> match.groupValues[1] + "\"<redacted>\"" }
            value = authPattern.replace(value) { "${it.groupValues[1]} <redacted>" }
            value = jwtPattern.replace(value, "<redacted-jwt>")
            value = urlPattern.replace(value) { safeRoute(it.value) }
            value = emailPattern.replace(value, "<redacted-email>")
            value = phonePattern.replace(value, "<redacted-phone>")
            value = ipv4Pattern.replace(value, "<redacted-ip>")
            value = opaquePattern.replace(value, "<redacted-opaque-value>")
            return value.take(maxChars.coerceIn(0, 1600))
        }

        internal fun classifyResponse(status: Int, body: String): String {
            if (deviceBlockPattern.containsMatchIn(body)) return "possible_device_or_integrity_block"
            if (status == 403 && cloudflareBlockPattern.containsMatchIn(body)) {
                return "cloudflare_edge_block_or_challenge"
            }
            if (generalBlockPattern.containsMatchIn(body)) return "possible_access_block"
            return when {
                status in 200..299 -> "ok"
                status in 300..399 -> "redirect"
                status == 401 -> "session_or_auth_rejected"
                status == 403 -> "forbidden_or_policy_block"
                status == 429 -> "rate_limited"
                status == 451 -> "restricted_by_server"
                status >= 500 -> "remote_server_error"
                else -> "http_error"
            }
        }

        internal fun exceptionSummary(throwable: Throwable): String {
            val causes = generateSequence(throwable) { it.cause }
                .take(4)
                .joinToString(" <- ") { cause ->
                    val type = cause.javaClass.simpleName.ifBlank { "Throwable" }
                    val message = cause.message?.let { safePreview(it, 220) }.orEmpty()
                    if (message.isBlank()) type else "$type: $message"
                }
            val frames = throwable.stackTrace.take(5).joinToString("|") {
                "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
            }
            return if (frames.isBlank()) causes else "$causes stack=$frames"
        }

        private fun safeKey(raw: String): String = raw.takeIf(keyPattern::matches) ?: "field"

        private fun safeToken(raw: String): String = raw.takeIf(tokenPattern::matches) ?: "redacted"

        private fun safeValue(key: String, value: Any?): String {
            if (key.lowercase(Locale.ROOT).replace('-', '_') in SENSITIVE_KEYS) return "<redacted>"
            return when (value) {
                null -> "none"
                is Boolean, is Byte, is Short, is Int, is Long, is Float, is Double -> value.toString()
                is String -> "\"" + safePreview(value, 900).replace("\"", "'") + "\""
                is Collection<*> -> "count_${value.size}"
                is Map<*, *> -> "keys_${value.keys.size}"
                else -> value.javaClass.simpleName.ifBlank { "value" }
            }
        }

        private val SENSITIVE_KEYS = setOf(
            "authorization", "cookie", "set_cookie", "session", "token", "access_token", "refresh_token",
            "signature", "sig", "challenge", "attestation", "chain", "certificate", "nonce", "iid",
            "android_id", "device_id", "imei", "imsi", "serial", "phone", "email", "user_id",
            "account_id", "password", "secret", "private_key", "api_key", "url", "src", "href", "file",
            "link", "cartoon_id", "episode_id",
        )
    }
}
