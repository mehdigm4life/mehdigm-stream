package com.cartoonanime

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import okhttp3.FormBody
import okhttp3.Response as OkHttpResponse
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private class SessionRetrySuppressedException(retryAfterMs: Long) :
    IllegalStateException("Session bootstrap is cooling down after a recent failure; retry in ${retryAfterMs}ms")

/**
 * CartoonAnime provider for CloudStream.
 *
 * مبني على فحص DEX وواجهات الشبكة في تطبيق V27.0.1.
 *   - API: base-v16.apps-anime.com، وإصدار التطبيق في الترويسات 27.
 *   - تهيئة الجلسة تستخدم HMAC ثم session/challenge وsession/attest.
 *   - طلبات API والجسر الجديد gp/resolve موقّعة بمفتاح ECDSA مربوط
 *     بتحدّي Android Keystore عند توفره (X-S-Ts / X-S-Sig).
 *   - بيانات البحث والحلقات ما زالت عبر المسارات ذاتها؛ POST الحلقات
 *     وبيانات العمل يظل form-encoded.
 */
class CartoonAnime(private val appContext: Context) : MainAPI() {
    override var lang = "ar"
    override var mainUrl = "https://apps-anime.com"
    override var name = "مسلسلات كرتون وأنمي (CartoonAnime)"

    override val usesWebView = false
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Cartoon, TvType.AnimeMovie
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val apiBase = "https://base-v16.apps-anime.com/"
    private val gatewayHost = "anime-cartoon-vp-extract-gw.developer-pro.workers.dev"
    private val gatewayBase = "https://$gatewayHost/"
    private val gatewayResolverRoutes = mapOf(
        "3966ee18c5d16597" to "ts",
        "afe13ed19e753c2d" to "cdn",
        "c5b447516ca73a19" to "link"
    )

    // Static signing key and app protocol constants confirmed in the V27 APK.
    private val hmacSecret = "Eb6bi_DNiNd70i1qiJJ1bZSQHtFBYtqZxEijjJd2FzikYrpUplEu9n9vQyfhB9VN"
    // Upstream app's wire-protocol version, separate from this plugin's catalog version.
    private val appVersion = "27"
    private val sessionKeyAlias = "cartoonanime_v27_session_key"
    private val strongBoxProbeAlias = "cartoonanime_v27_strongbox_probe"

    private val rng = SecureRandom()
    private val sessionMutex = Mutex()
    // A rejected session challenge is not retried by every concurrent home-page row.
    private val sessionFailureCooldown = SessionFailureCooldown(30_000L)

    @Volatile private var sessionToken: String? = null
    @Volatile private var sessionExpiresAt: Long = 0L
    @Volatile private var sessionClockSkewSeconds: Long = 0L
    @Volatile private var sessionPrivateKey: PrivateKey? = null
    @Volatile private var sessionIid: String? = null

    init {
        CartoonAnimeDiagnosticSession("provider_init").info(
            "provider_initialized",
            "api_route" to CartoonAnimeDiagnosticSession.safeRoute(apiBase),
            "app_protocol_version" to appVersion,
            "plugin_version" to "6",
            "android_sdk" to Build.VERSION.SDK_INT,
            "android_release" to Build.VERSION.RELEASE,
            "security_patch" to if (Build.VERSION.SDK_INT >= 23) Build.VERSION.SECURITY_PATCH else "unsupported",
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "abi" to Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            "application_package" to appContext.packageName,
        )
    }

    // ---------------------------------------------------------------
    // HMAC / session
    // ---------------------------------------------------------------

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(digits[v ushr 4]).append(digits[v and 0x0f])
        }
        return sb.toString()
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        rng.nextBytes(b)
        return hex(b)
    }

    private fun hmacSha256(input: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacSecret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return hex(mac.doFinal(input.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun b64(input: String): String =
        Base64.encodeToString(input.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)

    /** Headers used by V27 for the unauthenticated challenge/attest endpoints. */
    private fun bootstrapHeaders(): Map<String, String> {
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val nonce = randomHex(8)
        return mapOf(
            "X-AUTH-TS" to ts,
            "X-AUTH-NON" to nonce,
            "X-AUTH-SIG" to hmacSha256("$ts:$nonce"),
            "X-App-Version" to appVersion,
            "Accept" to "application/json",
            "User-Agent" to ua
        )
    }

    private fun payloadKeys(body: Any): String = when (body) {
        is Map<*, *> -> body.keys.mapNotNull { it?.toString() }.sorted().joinToString(",")
        else -> body.javaClass.simpleName.ifBlank { "unknown" }
    }

    private fun safeResponseHeaders(response: OkHttpResponse): Map<String, String> = buildMap {
        response.header("Server")?.takeIf { it.isNotBlank() }?.let { put("server", it) }
        response.header("Retry-After")?.takeIf { it.isNotBlank() }?.let { put("retry_after", it) }
        response.header("Content-Type")?.takeIf { it.isNotBlank() }?.let { put("content_type", it) }
        response.header("CF-Ray")?.takeIf { it.isNotBlank() }?.let { put("cf_ray", it) }
        response.header("CF-Mitigated")?.takeIf { it.isNotBlank() }?.let { put("cf_mitigated", it) }
        response.headers.names().takeIf { it.isNotEmpty() }
            ?.let { put("header_names", it.sorted().joinToString(",")) }
    }

    private suspend fun postJsonRaw(
        path: String,
        body: Any,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): String {
        val url = apiBase + path
        var last: Exception? = null
        for (attempt in 1..3) {
            val startedAt = SystemClock.elapsedRealtime()
            diagnostics.info(
                "http_request_started",
                "method" to "POST",
                "route" to url,
                "query_keys" to CartoonAnimeDiagnosticSession.queryKeys(url),
                "attempt" to attempt,
                "timeout_seconds" to 45,
                "payload_keys" to payloadKeys(body),
            )
            try {
                val resp = app.post(
                    url,
                    json = body,
                    headers = bootstrapHeaders(),
                    timeout = 45
                )
                val responseBody = resp.text
                diagnostics.response(
                    method = "POST",
                    route = url,
                    status = resp.code,
                    elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                    body = responseBody,
                    contentType = resp.okhttpResponse.header("Content-Type"),
                    headers = safeResponseHeaders(resp.okhttpResponse),
                )
                if (resp.code in 200..299) return responseBody
                last = IllegalStateException(
                    "HTTP ${resp.code} from ${CartoonAnimeDiagnosticSession.safeRoute(url)}"
                )
                if (resp.code !in 500..599) {
                    diagnostics.warn(
                        "http_retry_stopped_non_server_status",
                        "method" to "POST",
                        "route" to url,
                        "status" to resp.code,
                        "attempt" to attempt,
                        "classification" to CartoonAnimeDiagnosticSession.classifyResponse(resp.code, responseBody),
                    )
                    break
                }
                if (attempt < 3) {
                    val backoffMs = 500L * (1L shl (attempt - 1))
                    diagnostics.info(
                        "http_retry_backoff",
                        "method" to "POST",
                        "route" to url,
                        "attempt" to attempt,
                        "delay_ms" to backoffMs,
                    )
                    delay(backoffMs)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                diagnostics.exception(
                    "http_request_exception",
                    error,
                    "method" to "POST",
                    "route" to url,
                    "attempt" to attempt,
                    "elapsed_ms" to (SystemClock.elapsedRealtime() - startedAt),
                )
                last = error
                if (attempt < 3) {
                    val backoffMs = 500L * (1L shl (attempt - 1))
                    diagnostics.info(
                        "http_retry_backoff",
                        "method" to "POST",
                        "route" to url,
                        "attempt" to attempt,
                        "delay_ms" to backoffMs,
                    )
                    delay(backoffMs)
                }
            }
        }
        throw last ?: IllegalStateException("request failed: ${CartoonAnimeDiagnosticSession.safeRoute(url)}")
    }

    private data class AttestationMaterial(
        val chain: List<String>,
        val ids: Int,
        val unsupported: String?,
        val strongBoxCertificate: String? = null
    )

    private fun deleteSessionSigningKey(diagnostics: CartoonAnimeDiagnosticSession) {
        sessionPrivateKey = null
        try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existed = keyStore.containsAlias(sessionKeyAlias)
            if (existed) keyStore.deleteEntry(sessionKeyAlias)
            diagnostics.info("session_key_cleared", "alias_existed" to existed)
        } catch (error: Exception) {
            diagnostics.exception("session_key_clear_failed", error, "sdk" to Build.VERSION.SDK_INT)
        }
    }

    /** Create the same challenge-bound EC key and X.509 chain used by V27. */
    private fun generateAttestationChain(
        challenge: ByteArray,
        includeDeviceProperties: Boolean,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): List<String> {
        if (Build.VERSION.SDK_INT < 24) {
            throw UnsupportedOperationException("Android Key Attestation requires API 24+")
        }

        deleteSessionSigningKey(diagnostics)
        val spec = KeyGenParameterSpec.Builder(sessionKeyAlias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challenge)
        if (includeDeviceProperties && Build.VERSION.SDK_INT >= 31) {
            spec.setDevicePropertiesAttestationIncluded(true)
        }

        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(spec.build())
        }.generateKeyPair()

        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val certificates = keyStore.getCertificateChain(sessionKeyAlias)
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("AndroidKeyStore returned an empty attestation chain")
        sessionPrivateKey = keyStore.getKey(sessionKeyAlias, null) as? PrivateKey
            ?: throw IllegalStateException("AndroidKeyStore did not return the session private key")
        val chain = certificates.map { Base64.encodeToString(it.encoded, Base64.NO_WRAP) }
        diagnostics.info(
            "attestation_key_created",
            "device_properties_included" to includeDeviceProperties,
            "certificate_count" to chain.size,
            "certificate_bytes" to certificates.sumOf { it.encoded.size },
            "private_key_available" to (sessionPrivateKey != null),
            "sdk" to Build.VERSION.SDK_INT,
        )
        return chain
    }

    /** V27 optionally includes the second certificate from a StrongBox-backed probe key. */
    private fun makeStrongBoxCertificate(
        challenge: ByteArray,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): String? {
        if (Build.VERSION.SDK_INT < 28) {
            diagnostics.info("strongbox_probe_skipped", "reason" to "sdk_below_28")
            return null
        }
        val supported = try {
            appContext.packageManager.hasSystemFeature("android.hardware.strongbox_keystore")
        } catch (error: Exception) {
            diagnostics.exception("strongbox_feature_check_failed", error)
            false
        }
        if (!supported) {
            diagnostics.info("strongbox_probe_skipped", "reason" to "feature_not_available")
            return null
        }

        val keyStore = try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        } catch (error: Exception) {
            diagnostics.exception("strongbox_keystore_unavailable", error)
            return null
        }
        return try {
            if (keyStore.containsAlias(strongBoxProbeAlias)) keyStore.deleteEntry(strongBoxProbeAlias)
            val spec = KeyGenParameterSpec.Builder(strongBoxProbeAlias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAttestationChallenge(challenge)
                .setIsStrongBoxBacked(true)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(spec)
            }.generateKeyPair()
            val certificate = keyStore.getCertificateChain(strongBoxProbeAlias)
                ?.getOrNull(1)
                ?.encoded
                ?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
            diagnostics.info(
                "strongbox_probe_completed",
                "certificate_present" to !certificate.isNullOrBlank(),
            )
            certificate
        } catch (error: Exception) {
            diagnostics.exception("strongbox_probe_failed", error, "sdk" to Build.VERSION.SDK_INT)
            null
        } finally {
            try {
                if (keyStore.containsAlias(strongBoxProbeAlias)) keyStore.deleteEntry(strongBoxProbeAlias)
            } catch (error: Exception) {
                diagnostics.exception("strongbox_probe_cleanup_failed", error)
            }
        }
    }

    private fun makeAttestationMaterial(
        challenge: String,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): AttestationMaterial {
        if (Build.VERSION.SDK_INT < 24) {
            diagnostics.warn("attestation_unsupported", "sdk" to Build.VERSION.SDK_INT)
            deleteSessionSigningKey(diagnostics)
            return AttestationMaterial(emptyList(), 0, "UnsupportedOperationException")
        }

        val challengeBytes = try {
            Base64.decode(challenge, Base64.DEFAULT)
        } catch (error: Exception) {
            diagnostics.exception("attestation_challenge_decode_failed", error, "challenge_length" to challenge.length)
            throw error
        }
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                val chain = generateAttestationChain(
                    challengeBytes,
                    includeDeviceProperties = true,
                    diagnostics = diagnostics,
                )
                return AttestationMaterial(
                    chain,
                    ids = 1,
                    unsupported = null,
                    strongBoxCertificate = makeStrongBoxCertificate(challengeBytes, diagnostics)
                )
            } catch (error: Exception) {
                diagnostics.exception("attestation_retry_without_device_properties", error)
                // V27 retries without device-properties attestation when the device rejects it.
            }
            try {
                val chain = generateAttestationChain(
                    challengeBytes,
                    includeDeviceProperties = false,
                    diagnostics = diagnostics,
                )
                return AttestationMaterial(
                    chain,
                    ids = 2,
                    unsupported = null,
                    strongBoxCertificate = makeStrongBoxCertificate(challengeBytes, diagnostics)
                )
            } catch (error: Exception) {
                diagnostics.exception("attestation_key_generation_failed", error, "attempt" to "without_device_properties")
                deleteSessionSigningKey(diagnostics)
                return AttestationMaterial(emptyList(), 2, error.javaClass.simpleName.ifBlank { "Exception" })
            }
        }

        return try {
            val chain = generateAttestationChain(
                challengeBytes,
                includeDeviceProperties = false,
                diagnostics = diagnostics,
            )
            AttestationMaterial(
                chain,
                ids = 0,
                unsupported = null,
                strongBoxCertificate = makeStrongBoxCertificate(challengeBytes, diagnostics)
            )
        } catch (error: Exception) {
            diagnostics.exception("attestation_key_generation_failed", error, "attempt" to "baseline")
            deleteSessionSigningKey(diagnostics)
            AttestationMaterial(emptyList(), 0, error.javaClass.simpleName.ifBlank { "Exception" })
        }
    }

    private fun deviceDescription(): String {
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        return listOf(
            Build.BRAND,
            Build.MANUFACTURER,
            Build.MODEL,
            Build.DEVICE,
            Build.HARDWARE,
            abi,
            Build.VERSION.SDK_INT.toString()
        ).joinToString("/").take(120)
    }

    /** Keep V27's diagnostic field shape, using real package-manager/build values when available. */
    private fun deviceDiagnostics(): String {
        val features = try {
            appContext.packageManager.systemAvailableFeatures.filterNotNull()
        } catch (_: Exception) {
            null
        }
        fun featureVersion(name: String): String =
            features?.firstOrNull { it.name == name }?.version?.toString()
                ?: if (features == null) "?" else "0"
        fun featureFlag(name: String): String =
            features?.let { list -> if (list.any { it.name == name }) "1" else "0" } ?: "?"

        val securityPatch = if (Build.VERSION.SDK_INT >= 23) Build.VERSION.SECURITY_PATCH else "?"
        val initialSdk = try {
            Build.VERSION::class.java.getField("DEVICE_INITIAL_SDK_INT").getInt(null).toString()
        } catch (_: Exception) {
            "?"
        }
        val fingerprint = Build.FINGERPRINT.orEmpty().take(70)
        return listOf(
            "hk=${featureVersion("android.hardware.hardware_keystore")}",
            "sbx=${featureVersion("android.hardware.strongbox_keystore")}",
            "aak=${featureFlag("android.hardware.keystore.app_attest_key")}",
            "ida=${featureFlag("android.software.device_id_attestation")}",
            "sp=$securityPatch",
            "fsdk=$initialSdk",
            "gps=?",
            "emu=?",
            "thr=?",
            "tp=?",
            "usr=?",
            "bp=?",
            "bpr=?",
            "rt=?",
            "wv=?",
            "fp=$fingerprint"
        ).joinToString(" ").replace(Regex("[^ -~]"), "").take(420)
    }

    private fun updateSessionClockSkew(token: String, now: Long) {
        sessionClockSkewSeconds = try {
            val payload = token.substringBefore('.').let {
                String(
                    Base64.decode(it, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                    StandardCharsets.UTF_8
                )
            }
            val issuedAt = JSONObject(payload).optLong("iat", 0L)
            if (issuedAt > 0L) issuedAt - now else 0L
        } catch (_: Exception) {
            0L
        }
    }

    /** Renew a still-valid V27 session with the challenge-bound private key. */
    private suspend fun renewSession(
        token: String,
        now: Long,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): String? {
        val key = sessionPrivateKey
        if (key == null) {
            diagnostics.warn("session_renew_skipped", "reason" to "session_private_key_missing")
            return null
        }
        diagnostics.info("session_renew_started", "session_token_length" to token.length)
        val timestamp = now.toString()
        val message = "renew|$timestamp|$token"
        val signature = try {
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(message.toByteArray(StandardCharsets.UTF_8))
                sign()
            }
        } catch (error: Exception) {
            diagnostics.exception("session_renew_signature_failed", error)
            return null
        }
        val body = mapOf(
            "session" to token,
            "ts" to now,
            "sig" to Base64.encodeToString(signature, Base64.NO_WRAP)
        )
        val response = try {
            JSONObject(postJsonRaw("session/renew", body, diagnostics))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnostics.exception("session_renew_response_failed", error)
            return null
        }
        val renewed = response.optString("session")
        if (renewed.isBlank()) {
            diagnostics.warn(
                "session_renew_missing_token",
                "response_keys" to response.keys().asSequence().toList().sorted().joinToString(","),
                "response_preview" to CartoonAnimeDiagnosticSession.safePreview(response.toString()),
            )
            return null
        }
        sessionToken = renewed
        sessionExpiresAt = response.optLong("exp", now + 3600L)
        updateSessionClockSkew(renewed, now)
        diagnostics.info(
            "session_renewed",
            "token_length" to renewed.length,
            "expires_in_seconds" to (sessionExpiresAt - now),
            "private_key_available" to (sessionPrivateKey != null),
        )
        return renewed
    }

    private suspend fun ensureSession(
        diagnostics: CartoonAnimeDiagnosticSession,
        force: Boolean = false,
        rejectedToken: String? = null
    ): String {
        diagnostics.info("session_lock_waiting", "force_refresh" to force, "rejected_token_present" to !rejectedToken.isNullOrBlank())
        sessionMutex.lock()
        try {
            val now = System.currentTimeMillis() / 1000L
            val cached = sessionToken
            if (
                !rejectedToken.isNullOrBlank() && !cached.isNullOrBlank() && cached != rejectedToken &&
                sessionExpiresAt > now + 120L
            ) {
                diagnostics.info("session_cached_after_concurrent_refresh", "expires_in_seconds" to (sessionExpiresAt - now))
                return cached
            }
            if (!force && !cached.isNullOrBlank()) {
                if (sessionExpiresAt > now + 3600L) {
                    diagnostics.info("session_cache_reused", "expires_in_seconds" to (sessionExpiresAt - now))
                    return cached
                }
                val renewed = renewSession(cached, now, diagnostics)
                if (!renewed.isNullOrBlank() && sessionExpiresAt > now + 120L) return renewed
                diagnostics.warn("session_renew_unavailable_starting_new_session")
            }

            val retryAfterMs = sessionFailureCooldown.remainingMs(SystemClock.elapsedRealtime())
            if (retryAfterMs > 0L) {
                diagnostics.warn(
                    "session_initialization_suppressed_after_recent_failure",
                    "retry_after_ms" to retryAfterMs,
                )
                throw SessionRetrySuppressedException(retryAfterMs)
            }

            diagnostics.info(
                "session_initialization_started",
                "force_refresh" to force,
                "sdk" to Build.VERSION.SDK_INT,
                "application_package" to appContext.packageName,
            )
            sessionToken = null
            sessionExpiresAt = 0L
            val iid = sessionIid ?: randomHex(16).also { sessionIid = it }
            diagnostics.info("session_challenge_started", "iid_length" to iid.length)
            val challengeJson = postJsonRaw("session/challenge", mapOf("iid" to iid), diagnostics)
            val challengeObject = JSONObject(challengeJson)
            val challenge = challengeObject.optString("challenge")
            diagnostics.info(
                "session_challenge_received",
                "response_keys" to challengeObject.keys().asSequence().toList().sorted().joinToString(","),
                "challenge_present" to challenge.isNotBlank(),
                "challenge_length" to challenge.length,
                "response_preview" to CartoonAnimeDiagnosticSession.safePreview(challengeJson),
            )
            if (challenge.isBlank()) {
                throw IllegalStateException("session/challenge returned no challenge")
            }

            val material = makeAttestationMaterial(challenge, diagnostics)
            diagnostics.info(
                "attestation_material_ready",
                "ids_mode" to material.ids,
                "chain_count" to material.chain.size,
                "chain_bytes" to material.chain.sumOf { it.length },
                "unsupported_reason" to (material.unsupported ?: "none"),
                "strongbox_certificate_present" to !material.strongBoxCertificate.isNullOrBlank(),
                "private_key_available" to (sessionPrivateKey != null),
            )
            val attestBody = linkedMapOf<String, Any>(
                "iid" to iid,
                "challenge" to challenge,
                "chain" to material.chain,
                "dev" to deviceDescription(),
                "ids" to material.ids,
                "kd" to deviceDiagnostics()
            )
            material.unsupported?.let { attestBody["unsupported"] = it }
            material.strongBoxCertificate?.let { attestBody["sb1"] = it }

            diagnostics.info("session_attestation_started", "payload_keys" to payloadKeys(attestBody))
            val attestJson = postJsonRaw("session/attest", attestBody, diagnostics)
            val obj = JSONObject(attestJson)
            val integrityWait = obj.optBoolean("pi_wait", false)
            diagnostics.info(
                "session_attestation_received",
                "response_keys" to obj.keys().asSequence().toList().sorted().joinToString(","),
                "play_integrity_required" to integrityWait,
                "session_present" to obj.optString("session").isNotBlank(),
                "session_length" to obj.optString("session").length,
                "response_preview" to CartoonAnimeDiagnosticSession.safePreview(attestJson),
            )
            if (integrityWait) {
                diagnostics.error("play_integrity_required_but_unsupported")
                throw IllegalStateException("session/attest requires a Play Integrity step")
            }
            val token = obj.optString("session")
            if (token.isBlank()) {
                throw IllegalStateException("session/attest returned no session")
            }
            sessionToken = token
            sessionExpiresAt = obj.optLong("exp", now + 3600L)
            updateSessionClockSkew(token, now)
            sessionFailureCooldown.clear()
            diagnostics.info(
                "session_initialized",
                "token_length" to token.length,
                "expires_in_seconds" to (sessionExpiresAt - now),
                "clock_skew_seconds" to sessionClockSkewSeconds,
                "private_key_available" to (sessionPrivateKey != null),
            )
            return token
        } catch (error: CancellationException) {
            throw error
        } catch (error: SessionRetrySuppressedException) {
            throw error
        } catch (error: Exception) {
            sessionFailureCooldown.recordFailure(SystemClock.elapsedRealtime())
            diagnostics.exception("session_initialization_failed", error)
            throw error
        } finally {
            sessionMutex.unlock()
        }
    }

    /** Android's signed-request target canonicalization used by the APK. */
    private fun canonicalRequestTarget(url: String): String {
        val uri = URI(url)
        val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val target = rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
        val out = StringBuilder(target.length)
        var i = 0
        while (i < target.length) {
            if (target[i] == '%' && i + 2 < target.length) {
                val hi = Character.digit(target[i + 1], 16)
                val lo = Character.digit(target[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    val decoded = ((hi shl 4) + lo).toChar()
                    val unreserved = decoded in 'A'..'Z' || decoded in 'a'..'z' ||
                        decoded in '0'..'9' || decoded in "-._~"
                    if (unreserved) {
                        out.append(decoded)
                    } else {
                        out.append('%')
                            .append(target[i + 1].uppercaseChar())
                            .append(target[i + 2].uppercaseChar())
                    }
                    i += 3
                    continue
                }
            }
            out.append(target[i])
            i++
        }
        return out.toString()
    }

    private fun signedRequestHeaders(
        method: String,
        url: String,
        body: ByteArray,
        token: String,
        includeAppVersion: Boolean = true
    ): Map<String, String> {
        val headers = linkedMapOf(
            "Authorization" to "Basic ${b64("s1:$token")}",
            "Accept" to "application/json",
            "User-Agent" to ua
        )
        if (includeAppVersion) headers["X-App-Version"] = appVersion

        val key = sessionPrivateKey ?: return headers
        val timestamp = ((System.currentTimeMillis() / 1000L) + sessionClockSkewSeconds).toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(body)
        val digestB64 = Base64.encodeToString(
            digest,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        val message = "req1|$timestamp|${method.uppercase(Locale.ROOT)}|${canonicalRequestTarget(url)}|$digestB64"
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(message.toByteArray(StandardCharsets.UTF_8))
            sign()
        }
        headers["X-S-Ts"] = timestamp
        headers["X-S-Sig"] = Base64.encodeToString(signature, Base64.NO_WRAP)
        return headers
    }

    /** Serialize form fields exactly as NiceHttp's FormBody.addEncoded implementation does. */
    private fun formBodyBytes(data: Map<String, String>): ByteArray {
        val body = FormBody.Builder().apply {
            data.forEach { (key, value) -> addEncoded(key, value) }
        }.build()
        val buffer = Buffer()
        body.writeTo(buffer)
        return buffer.readByteArray()
    }

    // ---------------------------------------------------------------
    // Network helpers
    // ---------------------------------------------------------------

    private suspend fun getOnce(
        url: String,
        token: String,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): Pair<Int, String> {
        var last: Exception? = null
        for (attempt in 1..3) {
            val startedAt = SystemClock.elapsedRealtime()
            diagnostics.info(
                "http_request_started",
                "method" to "GET",
                "route" to url,
                "query_keys" to CartoonAnimeDiagnosticSession.queryKeys(url),
                "attempt" to attempt,
                "timeout_seconds" to 45,
            )
            try {
                val headers = signedRequestHeaders("GET", url, byteArrayOf(), token)
                diagnostics.info(
                    "request_auth_state",
                    "route" to url,
                    "authorization_present" to headers.containsKey("Authorization"),
                    "ecdsa_signature_present" to headers.containsKey("X-S-Sig"),
                    "app_version_header_present" to headers.containsKey("X-App-Version"),
                )
                val resp = app.get(url, headers = headers, timeout = 45)
                val responseBody = resp.text
                diagnostics.response(
                    method = "GET",
                    route = url,
                    status = resp.code,
                    elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                    body = responseBody,
                    contentType = resp.okhttpResponse.header("Content-Type"),
                    headers = safeResponseHeaders(resp.okhttpResponse),
                )
                return resp.code to responseBody
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                diagnostics.exception(
                    "http_request_exception",
                    error,
                    "method" to "GET",
                    "route" to url,
                    "attempt" to attempt,
                    "elapsed_ms" to (SystemClock.elapsedRealtime() - startedAt),
                )
                last = error
            }
        }
        throw last ?: IllegalStateException("GET failed: ${CartoonAnimeDiagnosticSession.safeRoute(url)}")
    }

    private suspend fun postFormOnce(
        path: String,
        data: Map<String, String>,
        token: String,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): Pair<Int, String> {
        val url = apiBase + path
        val body = formBodyBytes(data)
        var last: Exception? = null
        for (attempt in 1..3) {
            val startedAt = SystemClock.elapsedRealtime()
            diagnostics.info(
                "http_request_started",
                "method" to "POST",
                "route" to url,
                "query_keys" to CartoonAnimeDiagnosticSession.queryKeys(url),
                "attempt" to attempt,
                "timeout_seconds" to 45,
                "request_bytes" to body.size,
                "form_field_names" to data.keys.sorted().joinToString(","),
            )
            try {
                val headers = signedRequestHeaders("POST", url, body, token)
                diagnostics.info(
                    "request_auth_state",
                    "route" to url,
                    "authorization_present" to headers.containsKey("Authorization"),
                    "ecdsa_signature_present" to headers.containsKey("X-S-Sig"),
                    "app_version_header_present" to headers.containsKey("X-App-Version"),
                )
                val resp = app.post(
                    url,
                    data = data,
                    headers = headers,
                    timeout = 45
                )
                val responseBody = resp.text
                diagnostics.response(
                    method = "POST",
                    route = url,
                    status = resp.code,
                    elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                    body = responseBody,
                    contentType = resp.okhttpResponse.header("Content-Type"),
                    headers = safeResponseHeaders(resp.okhttpResponse),
                )
                return resp.code to responseBody
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                diagnostics.exception(
                    "http_request_exception",
                    error,
                    "method" to "POST",
                    "route" to url,
                    "attempt" to attempt,
                    "elapsed_ms" to (SystemClock.elapsedRealtime() - startedAt),
                )
                last = error
            }
        }
        throw last ?: IllegalStateException("POST failed: ${CartoonAnimeDiagnosticSession.safeRoute(url)}")
    }

    private suspend fun getText(path: String, diagnostics: CartoonAnimeDiagnosticSession): String {
        val url = apiBase + path
        var token = ensureSession(diagnostics)
        var (code, text) = getOnce(url, token, diagnostics)
        if (code == 401) {
            diagnostics.warn("api_auth_rejected_refreshing_session", "method" to "GET", "route" to url)
            token = ensureSession(diagnostics, force = true, rejectedToken = token)
            val retry = getOnce(url, token, diagnostics)
            code = retry.first
            text = retry.second
        }
        if (code !in 200..299) {
            diagnostics.error(
                "api_request_failed",
                "method" to "GET",
                "route" to url,
                "status" to code,
                "classification" to CartoonAnimeDiagnosticSession.classifyResponse(code, text),
                "body_preview" to CartoonAnimeDiagnosticSession.safePreview(text, 1200),
            )
            throw IllegalStateException("HTTP $code from ${CartoonAnimeDiagnosticSession.safeRoute(url)}")
        }
        return text
    }

    private suspend fun postForm(
        path: String,
        data: Map<String, String>,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): String {
        val url = apiBase + path
        var token = ensureSession(diagnostics)
        var (code, text) = postFormOnce(path, data, token, diagnostics)
        if (code == 401) {
            diagnostics.warn("api_auth_rejected_refreshing_session", "method" to "POST", "route" to url)
            token = ensureSession(diagnostics, force = true, rejectedToken = token)
            val retry = postFormOnce(path, data, token, diagnostics)
            code = retry.first
            text = retry.second
        }
        if (code !in 200..299) {
            diagnostics.error(
                "api_request_failed",
                "method" to "POST",
                "route" to url,
                "status" to code,
                "classification" to CartoonAnimeDiagnosticSession.classifyResponse(code, text),
                "body_preview" to CartoonAnimeDiagnosticSession.safePreview(text, 1200),
            )
            throw IllegalStateException("HTTP $code from ${CartoonAnimeDiagnosticSession.safeRoute(url)}")
        }
        return text
    }

    private suspend fun getArray(path: String, diagnostics: CartoonAnimeDiagnosticSession): JSONArray {
        val url = apiBase + path
        return try {
            val text = getText(path, diagnostics)
            val result = parseArray(text)
            if (result.length() == 0) {
                diagnostics.warn(
                    "api_array_empty_or_unrecognized",
                    "route" to url,
                    "body_chars" to text.length,
                    "body_preview" to CartoonAnimeDiagnosticSession.safePreview(text, 1200),
                )
            } else {
                diagnostics.info("api_array_parsed", "route" to url, "item_count" to result.length())
            }
            result
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnostics.exception("api_array_request_failed_returning_empty", error, "route" to url)
            JSONArray()
        }
    }

    private suspend fun postArray(
        path: String,
        data: Map<String, String>,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): JSONArray {
        val url = apiBase + path
        return try {
            val text = postForm(path, data, diagnostics)
            val result = parseArray(text)
            if (result.length() == 0) {
                diagnostics.warn(
                    "api_array_empty_or_unrecognized",
                    "route" to url,
                    "body_chars" to text.length,
                    "body_preview" to CartoonAnimeDiagnosticSession.safePreview(text, 1200),
                )
            } else {
                diagnostics.info("api_array_parsed", "route" to url, "item_count" to result.length())
            }
            result
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnostics.exception("api_array_request_failed_returning_empty", error, "route" to url)
            JSONArray()
        }
    }

    private suspend fun postObject(
        path: String,
        data: Map<String, String>,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): JSONObject? {
        val url = apiBase + path
        return try {
            val text = postForm(path, data, diagnostics)
            val result = JSONObject(text)
            diagnostics.info(
                "api_object_parsed",
                "route" to url,
                "response_keys" to result.keys().asSequence().toList().sorted().joinToString(","),
            )
            result
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnostics.exception(
                "api_object_request_or_parse_failed_returning_null",
                error,
                "route" to url,
            )
            null
        }
    }

    private fun parseArray(text: String): JSONArray {
        val t = text.trim()
        if (t.isEmpty()) return JSONArray()
        if (t.startsWith("[")) {
            return try {
                JSONArray(t)
            } catch (_: Exception) {
                JSONArray()
            }
        }
        if (t.startsWith("{")) {
            return try {
                val obj = JSONObject(t)
                obj.optJSONArray("data")
                    ?: obj.optJSONArray("result")
                    ?: obj.optJSONArray("items")
                    ?: JSONArray()
            } catch (_: Exception) {
                JSONArray()
            }
        }
        return JSONArray()
    }

    private fun JSONObject.str(key: String): String =
        optString(key, "").trim().let { if (it == "null") "" else it }

    private fun JSONObject.intOf(key: String, def: Int = 0): Int {
        val v = opt(key)
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toDoubleOrNull()?.toInt() ?: def
            else -> def
        }
    }

    // ---------------------------------------------------------------
    // Main page
    // ---------------------------------------------------------------

    private data class Row(val title: String, val path: String, val paged: Boolean)

    private val rows = listOf(
        Row("الأكثر مشاهدة", "cartoon_with_info/getMostViewedCartoons.php", false),
        Row("أحدث الحلقات", "episodeWithInfo/latest.php", false),
        Row("تابع المشاهدة", "cartoon_with_info/readPagingContinueAnime.php", true),
        Row("أنمي مترجم", "cartoon_with_info/readPagingTranslatedSeriesAnime.php", true),
        Row("أنمي مدبلج", "cartoon_with_info/readPagingDUBBEDSeriesAnime.php", true),
        Row("أفلام مترجمة", "cartoon_with_info/readPagingTranslatedFilms.php", true),
        Row("أفلام مدبلجة", "cartoon_with_info/readPagingDUBBEDFilms.php", true),
        Row("مواعيد الحلقات", "episode_dates_with_info/read.php", false)
    )

    override val mainPage: List<MainPageData> =
        rows.map { MainPageData(it.title, it.path, false) }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val diagnostics = CartoonAnimeDiagnosticSession("main_page")
        val row = rows.firstOrNull { it.title == request.name }
        val paged = row?.paged ?: false
        val path = row?.path ?: request.data
        val url = if (paged) "$path?page=$page" else path
        diagnostics.info(
            "main_page_request_started",
            "row" to request.name,
            "page" to page,
            "paged" to paged,
            "route" to (apiBase + url),
        )
        val arr = getArray(url, diagnostics)
        var skipped = 0
        val list = (0 until arr.length()).mapNotNull { index ->
            val item = toSearch(arr.optJSONObject(index))
            if (item == null) skipped++
            item
        }
        diagnostics.info(
            "main_page_request_completed",
            "row" to request.name,
            "page" to page,
            "response_items" to arr.length(),
            "parsed_items" to list.size,
            "skipped_items" to skipped,
            "has_next" to (paged && list.isNotEmpty()),
        )
        if (list.isEmpty()) {
            diagnostics.warn(
                "main_page_empty",
                "row" to request.name,
                "page" to page,
                "response_items" to arr.length(),
                "possible_causes" to "empty_api_response_or_auth_or_block_or_schema_change",
            )
        }
        return newHomePageResponse(request.name, list, hasNext = paged && list.isNotEmpty())
    }

    // ---------------------------------------------------------------
    // Search / item parsing
    // ---------------------------------------------------------------

    private fun toSearch(obj: JSONObject?): SearchResponse? {
        if (obj == null) return null
        val cartoon = obj.optJSONObject("cartoon") ?: obj

        // EpisodeDate يستخدم cartoon_id (ورقم الصف في id) لذلك نقدّم cartoon_id
        // على id عندما لا يكون هناك كائن cartoon متداخل.
        val nestedId = obj.optJSONObject("cartoon")?.str("id").orEmpty()
        val id = nestedId
            .ifBlank { obj.str("cartoon_id") }
            .ifBlank { obj.str("id") }
        if (id.isBlank() || id == "0") return null

        // EpisodeDate لديه title و name، نفضّل title (اسم العمل)
        val title = cartoon.str("title")
            .ifBlank { obj.str("title") }
            .ifBlank { obj.str("name") }
        if (title.isBlank()) return null

        val thumb = cartoon.str("thumb").ifBlank { obj.str("thumb") }
        val type = cartoon.intOf("type", obj.intOf("type", 1))
        val cls = cartoon.intOf("classification", obj.intOf("classification", 0))
        val tvType = if (type == 2) TvType.Movie else TvType.Anime
        val url = buildUrl(id, title, thumb, type, cls)

        return if (tvType == TvType.Movie) {
            newMovieSearchResponse(title, url, tvType) {
                this.posterUrl = thumb.ifBlank { null }
            }
        } else {
            newTvSeriesSearchResponse(title, url, tvType) {
                this.posterUrl = thumb.ifBlank { null }
            }
        }
    }

    private fun buildUrl(id: String, title: String, thumb: String, type: Int, cls: Int): String =
        "$mainUrl/anime/$id?t=${enc(title)}&p=${enc(thumb)}&ty=$type&cls=$cls"

    override suspend fun search(query: String): List<SearchResponse> {
        val diagnostics = CartoonAnimeDiagnosticSession("search")
        val out = LinkedHashMap<String, SearchResponse>()
        val q = enc(query)
        diagnostics.info("search_started", "query_length" to query.length)

        val unified = try {
            val response = getText("cartoon_with_info/searchCartoonUnified.php?search=$q", diagnostics)
            JSONObject(response).also { obj ->
                diagnostics.info(
                    "search_unified_response_parsed",
                    "response_keys" to obj.keys().asSequence().toList().sorted().joinToString(","),
                    "response_chars" to response.length,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnostics.exception("search_unified_endpoint_failed", error)
            null
        }

        if (unified != null) {
            for (key in listOf("dubbed_series", "dubbed_films", "translated_series", "translated_films")) {
                val arr = unified.optJSONArray(key) ?: continue
                var skipped = 0
                for (i in 0 until arr.length()) {
                    val result = toSearch(arr.optJSONObject(i))
                    if (result == null) {
                        skipped++
                        continue
                    }
                    out[result.url] = result
                }
                diagnostics.info(
                    "search_category_parsed",
                    "category" to key,
                    "response_items" to arr.length(),
                    "skipped_items" to skipped,
                )
            }
        }

        // Keep the legacy endpoint fallback, but log which route failed and how many results it returned.
        if (out.isEmpty()) {
            diagnostics.warn("search_using_legacy_fallback")
            for (type in listOf(1, 2)) {
                for (classification in listOf(1, 2)) {
                    val path = "cartoon_with_info/searchCartoon.php?search=$q&type=$type&classification=$classification"
                    val arr = getArray(path, diagnostics)
                    for (i in 0 until arr.length()) {
                        val result = toSearch(arr.optJSONObject(i)) ?: continue
                        out[result.url] = result
                    }
                }
            }
        }
        diagnostics.info("search_completed", "result_count" to out.size)
        if (out.isEmpty()) diagnostics.warn("search_returning_empty_results")
        return out.values.toList()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ---------------------------------------------------------------
    // Load (details + episodes)
    // ---------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse {
        val diagnostics = CartoonAnimeDiagnosticSession("load")
        val id = url.substringAfter("/anime/").substringBefore("?").substringBefore("/").trim()
        val query = url.substringAfter("?", "")
        val title = param(query, "t")?.let { dec(it) }?.takeIf { it.isNotBlank() } ?: "بدون عنوان"
        val poster = param(query, "p")?.let { dec(it) }?.takeIf { it.isNotBlank() }
        val type = param(query, "ty")?.toIntOrNull() ?: 1
        val cls = param(query, "cls")?.toIntOrNull() ?: 0
        diagnostics.info(
            "load_started",
            "route" to CartoonAnimeDiagnosticSession.safeRoute(url),
            "resource_id_length" to id.length,
            "type" to type,
            "classification" to cls,
            "poster_present" to !poster.isNullOrBlank(),
        )

        try {
            val info = postObject("information/readOne.php", mapOf("cartoon_id" to id), diagnostics)
            diagnostics.info("load_information_result", "object_present" to (info != null))
            val plot = info?.str("story")?.ifBlank { null }
            val year = info?.str("view_date")?.let { Regex("\\d{4}").find(it)?.value?.toIntOrNull() }
            val tags = (info?.str("category") ?: "")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }
                .toMutableList()
            when (cls) {
                1 -> tags.add("مدبلج")
                2 -> tags.add("مترجم")
            }

            val playlists = postArray("playlist/read.php", mapOf("cartoon_id" to id), diagnostics)
            diagnostics.info("load_playlists_received", "playlist_count" to playlists.length())

            val episodes = ArrayList<Episode>()
            val seenEpisodes = HashSet<String>()
            var pageRequests = 0
            var emptySourceEpisodes = 0
            for (p in 0 until playlists.length()) {
                val pl = playlists.optJSONObject(p)
                if (pl == null) {
                    diagnostics.warn("load_playlist_entry_invalid", "playlist_index" to p)
                    continue
                }
                val plId = pl.str("id")
                if (plId.isBlank()) {
                    diagnostics.warn("load_playlist_id_missing", "playlist_index" to p)
                    continue
                }
                val season = p + 1
                var page = 1
                while (page <= 200) {
                    pageRequests++
                    val route = "episode/readPaging.php?page=$page"
                    val arr = postArray(route, mapOf("playlist_id" to plId), diagnostics)
                    if (arr.length() == 0) {
                        diagnostics.info(
                            "load_episode_page_empty",
                            "season" to season,
                            "page" to page,
                        )
                        break
                    }

                    var added = 0
                    for (e in 0 until arr.length()) {
                        val ep = arr.optJSONObject(e)
                        if (ep == null) {
                            emptySourceEpisodes++
                            continue
                        }
                        val built = makeEpisode(ep, season, poster)
                        if (built.data.isBlank()) emptySourceEpisodes++
                        if (built.data.isNotBlank() && seenEpisodes.add(built.data)) {
                            episodes.add(built)
                            added++
                        }
                    }
                    diagnostics.info(
                        "load_episode_page_parsed",
                        "season" to season,
                        "page" to page,
                        "response_items" to arr.length(),
                        "new_episodes" to added,
                    )
                    // Some endpoints repeat the last episode after the end of paging.
                    if (added == 0) {
                        diagnostics.warn("load_episode_paging_stopped_no_new_items", "season" to season, "page" to page)
                        break
                    }
                    page++
                }
                if (page > 200) diagnostics.warn("load_episode_page_limit_reached", "season" to season)
            }

            val uniq = episodes.distinctBy { it.data }
            val tvType = if (type == 2) TvType.Movie else TvType.Anime
            diagnostics.info(
                "load_completed",
                "playlist_count" to playlists.length(),
                "page_requests" to pageRequests,
                "episode_count" to uniq.size,
                "episodes_without_sources" to emptySourceEpisodes,
                "type" to type,
            )
            if (uniq.isEmpty()) diagnostics.warn("load_returning_no_episodes_or_movie_source")

            return if (type == 2) {
                val first = uniq.firstOrNull()
                newMovieLoadResponse(title, url, TvType.Movie, first?.data ?: "") {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    this.tags = tags
                }
            } else {
                newTvSeriesLoadResponse(title, url, tvType, uniq) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    this.tags = tags
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnostics.exception("load_failed", error, "route" to url)
            throw error
        }
    }

    private fun makeEpisode(ep: JSONObject, season: Int, poster: String?): Episode {
        val epTitle = ep.str("title").ifBlank { "الحلقة" }
        val num = Regex("\\d+").find(epTitle)?.value?.toIntOrNull()
        val links = ArrayList<String>()
        val episodeId = ep.str("id").toIntOrNull()?.takeIf { it > 0 }
        for (k in listOf("video", "video1", "video2", "video3", "video4", "video5", "video_url")) {
            val v = ep.str(k)
            if (v.isNotEmpty()) links.add(v)
        }
        if (links.isNotEmpty() && episodeId != null) links.add(0, "episode-id:$episodeId")
        return newEpisode(links.joinToString("\n")) {
            this.name = epTitle
            this.season = season
            this.episode = num
            this.posterUrl = poster
        }
    }

    // ---------------------------------------------------------------
    // Link resolution
    // ---------------------------------------------------------------

    private fun workerHeaders(): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Accept" to "*/*",
        "Accept-Language" to "ar,en;q=0.9"
    )

    private fun isVideoUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains(".mp4") || u.contains(".m3u8") || u.contains(".mkv") ||
            u.contains("okcdn.ru") || u.contains("vkuser.net") || u.contains("vk.com/video")
    }

    /**
     * يستخرج الروابط من ردود الـ workers:
     *  - {"availableQualities":[{"quality":"1080p","url":"..."}]}
     *  - [{"url":"...","quality":"..."}]
     *  - نص يحتوي رابطاً مباشراً
     */
    private fun parseWorkerPayload(
        text: String,
        diagnostics: CartoonAnimeDiagnosticSession,
        route: String,
    ): List<Pair<String, String?>> {
        val result = ArrayList<Pair<String, String?>>()
        val t = text.trim()
        if (t.isEmpty()) {
            diagnostics.warn("worker_payload_empty", "route" to route)
            return result
        }

        if (t.startsWith("{")) {
            try {
                val obj = JSONObject(t)
                val arr = obj.optJSONArray("availableQualities")
                    ?: obj.optJSONArray("qualities")
                    ?: obj.optJSONArray("data")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val url = item.str("url").ifBlank { item.str("file") }.ifBlank { item.str("link") }
                        if (url.isBlank() || !url.startsWith("http")) continue
                        val quality = item.str("quality").ifBlank { item.str("name") }.ifBlank { null }
                        result.add(url to quality)
                    }
                } else {
                    val url = obj.str("url").ifBlank { obj.str("file") }.ifBlank { obj.str("link") }
                    if (url.startsWith("http")) {
                        val quality = obj.str("quality").ifBlank { obj.str("name") }.ifBlank { null }
                        result.add(url to quality)
                    } else {
                        diagnostics.warn(
                            "worker_json_missing_link_fields",
                            "route" to route,
                            "response_keys" to obj.keys().asSequence().toList().sorted().joinToString(","),
                            "body_preview" to CartoonAnimeDiagnosticSession.safePreview(t),
                        )
                    }
                }
            } catch (error: Exception) {
                diagnostics.exception(
                    "worker_json_parse_failed",
                    error,
                    "route" to route,
                    "body_chars" to t.length,
                    "body_preview" to CartoonAnimeDiagnosticSession.safePreview(t),
                )
            }
        } else if (t.startsWith("[")) {
            try {
                val arr = JSONArray(t)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val url = item.str("url").ifBlank { item.str("file") }.ifBlank { item.str("link") }
                    if (url.isBlank() || !url.startsWith("http")) continue
                    val quality = item.str("quality").ifBlank { item.str("name") }.ifBlank { null }
                    result.add(url to quality)
                }
            } catch (error: Exception) {
                diagnostics.exception(
                    "worker_array_parse_failed",
                    error,
                    "route" to route,
                    "body_chars" to t.length,
                    "body_preview" to CartoonAnimeDiagnosticSession.safePreview(t),
                )
            }
        } else if (t.startsWith("http")) {
            result.add(t to null)
        }

        if (result.isEmpty()) {
            diagnostics.warn(
                "worker_payload_no_links_parsed",
                "route" to route,
                "body_chars" to t.length,
                "body_preview" to CartoonAnimeDiagnosticSession.safePreview(t),
            )
        } else {
            diagnostics.info(
                "worker_payload_parsed",
                "route" to route,
                "link_count" to result.size,
                "qualities" to result.mapNotNull { it.second }.distinct().joinToString(","),
            )
        }
        return result
    }

    private fun encodeQueryValue(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("%7E", "~")

    private fun gatewayResolveUrl(token: String, action: String): String =
        gatewayBase + "gp/resolve?t=${encodeQueryValue(token)}&a=$action"

    private fun gatewayOriginalUrl(episodeId: String): String =
        gatewayBase + "gp/original?ep=${encodeQueryValue(episodeId)}"

    /** The APK proxies eligible host URLs as /{resolver}/{original-path}, preserving the query. */
    private fun gatewayProxyUrl(sourceUrl: String, route: String): String {
        require(route in gatewayResolverRoutes.values) { "Unknown gateway resolver route" }
        val uri = URI(sourceUrl)
        val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return gatewayBase + route + path + query
    }

    private fun isHttpUrl(url: String): Boolean = try {
        val uri = URI(url)
        (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
            !uri.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }

    private fun isGatewayUrl(url: String): Boolean = try {
        val uri = URI(url)
        uri.scheme.equals("https", ignoreCase = true) &&
            uri.host?.equals(gatewayHost, ignoreCase = true) == true
    } catch (_: Exception) {
        false
    }

    private fun resolverType(url: String): String? {
        val host = try {
            URI(url).host?.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            null
        } ?: return null
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(host.toByteArray(StandardCharsets.UTF_8))
            gatewayResolverRoutes[hex(digest.copyOfRange(0, 8))]
        } catch (_: Exception) {
            null
        }
    }

    private data class TrackedResponse<T>(val response: T, val bodyText: String?)

    private suspend fun getTrackedResponse(
        url: String,
        headers: Map<String, String>,
        diagnostics: CartoonAnimeDiagnosticSession,
        allowRedirects: Boolean = false,
        readBody: Boolean = false,
    ) = run {
        val startedAt = SystemClock.elapsedRealtime()
        diagnostics.info(
            "http_request_started",
            "method" to "GET",
            "route" to url,
            "query_keys" to CartoonAnimeDiagnosticSession.queryKeys(url),
            "timeout_seconds" to 45,
            "allow_redirects" to allowRedirects,
            "authorization_present" to headers.containsKey("Authorization"),
            "ecdsa_signature_present" to headers.containsKey("X-S-Sig"),
            "app_version_header_present" to headers.containsKey("X-App-Version"),
        )
        try {
            val response = app.get(url, headers = headers, allowRedirects = allowRedirects, timeout = 45)
            val contentType = response.okhttpResponse.header("Content-Type")
            val contentLength = response.okhttpResponse.body?.contentLength() ?: -1L
            val binary = contentType.orEmpty().contains("video/", ignoreCase = true) ||
                contentType.orEmpty().contains("audio/", ignoreCase = true) ||
                contentType.orEmpty().contains("application/octet-stream", ignoreCase = true)
            val tooLargeToPreview = contentLength > 1_000_000L
            val shouldReadBody = !binary && !tooLargeToPreview && (readBody || response.code >= 400)
            val bodyText = if (shouldReadBody) {
                try {
                    response.text
                } catch (error: Exception) {
                    diagnostics.exception("response_body_read_failed", error, "route" to url)
                    "<body read failed: ${error.javaClass.simpleName}>"
                }
            } else {
                null
            }
            if (!shouldReadBody) {
                diagnostics.info(
                    "response_body_omitted",
                    "route" to url,
                    "reason" to when {
                        binary -> "binary_content"
                        tooLargeToPreview -> "body_over_1mb"
                        else -> "caller_does_not_need_body"
                    },
                    "content_type" to (contentType ?: "unknown"),
                    "content_length" to contentLength,
                )
            }
            diagnostics.response(
                method = "GET",
                route = url,
                status = response.code,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                body = bodyText ?: "<body omitted>",
                contentType = contentType,
                headers = safeResponseHeaders(response.okhttpResponse),
            )
            TrackedResponse(response, bodyText)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            diagnostics.exception(
                "http_request_exception",
                error,
                "method" to "GET",
                "route" to url,
                "elapsed_ms" to (SystemClock.elapsedRealtime() - startedAt),
            )
            throw error
        }
    }

    /** V27's gateway routes require the same Basic session and per-request ECDSA signature as its app. */
    private suspend fun getGatewayResponse(
        url: String,
        diagnostics: CartoonAnimeDiagnosticSession,
        allowRedirects: Boolean = false,
        readBody: Boolean = false,
    ) = run {
        var token = ensureSession(diagnostics)
        var tracked = getTrackedResponse(
            url,
            signedRequestHeaders("GET", url, byteArrayOf(), token, includeAppVersion = false),
            diagnostics,
            allowRedirects,
            readBody,
        )
        if (tracked.response.code == 401) {
            diagnostics.warn("gateway_auth_rejected_refreshing_session", "route" to url)
            try {
                tracked.response.okhttpResponse.close()
            } catch (error: Exception) {
                diagnostics.exception("gateway_response_close_failed", error, "route" to url)
            }
            token = ensureSession(diagnostics, force = true, rejectedToken = token)
            tracked = getTrackedResponse(
                url,
                signedRequestHeaders("GET", url, byteArrayOf(), token, includeAppVersion = false),
                diagnostics,
                allowRedirects,
                readBody,
            )
        }
        tracked
    }

    private suspend fun getGatewayText(url: String, diagnostics: CartoonAnimeDiagnosticSession): String {
        val tracked = getGatewayResponse(url, diagnostics, readBody = true)
        val response = tracked.response
        val body = tracked.bodyText.orEmpty()
        if (response.code !in 200..299) {
            diagnostics.error(
                "gateway_text_request_failed",
                "route" to url,
                "status" to response.code,
                "classification" to CartoonAnimeDiagnosticSession.classifyResponse(response.code, body),
                "body_preview" to CartoonAnimeDiagnosticSession.safePreview(body, 1200),
            )
            throw IllegalStateException(
                "Gateway HTTP ${response.code} from ${CartoonAnimeDiagnosticSession.safeRoute(url)}"
            )
        }
        return body
    }

    /** Resolve the APK's cdn/link host rewrite without buffering the returned media body. */
    private suspend fun resolveGatewayRedirect(
        sourceUrl: String,
        route: String,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): String? {
        val proxyUrl = gatewayProxyUrl(sourceUrl, route)
        val tracked = getGatewayResponse(proxyUrl, diagnostics)
        val response = tracked.response
        try {
            if (response.code !in 200..299 && response.code !in 300..399) {
                diagnostics.warn("gateway_redirect_unexpected_status", "route" to proxyUrl, "status" to response.code)
                return null
            }
            val location = response.okhttpResponse.header("Location")
            val target = when {
                !location.isNullOrBlank() -> try {
                    URI(sourceUrl).resolve(location).toString()
                } catch (error: Exception) {
                    diagnostics.exception("gateway_location_parse_failed", error, "route" to proxyUrl)
                    null
                }
                response.url.isNotBlank() && response.url != proxyUrl -> response.url
                else -> null
            }
            val accepted = target?.takeIf { it != sourceUrl && isHttpUrl(it) }
            diagnostics.info(
                "gateway_redirect_resolved",
                "proxy_route" to proxyUrl,
                "status" to response.code,
                "target_route" to (accepted?.let { CartoonAnimeDiagnosticSession.safeRoute(it) } ?: "none"),
                "location_present" to !location.isNullOrBlank(),
            )
            if (target != null && accepted == null) diagnostics.warn("gateway_redirect_target_rejected")
            return accepted
        } finally {
            try {
                response.okhttpResponse.close()
            } catch (error: Exception) {
                diagnostics.exception("gateway_response_close_failed", error, "route" to proxyUrl)
            }
        }
    }

    private suspend fun resolveGatewayToken(
        token: String,
        action: String,
        diagnostics: CartoonAnimeDiagnosticSession,
    ): List<Pair<String, String?>> {
        val url = gatewayResolveUrl(token, action)
        diagnostics.info("gateway_token_resolve_started", "action" to action, "token_length" to token.length)
        val payload = getGatewayText(url, diagnostics)
        val parsed = parseWorkerPayload(payload, diagnostics, url).map { (resolvedUrl, quality) ->
            resolvedUrl to (quality ?: "Original")
        }
        diagnostics.info("gateway_token_resolve_completed", "action" to action, "resolved_count" to parsed.size)
        return parsed
    }

    private fun sourceKind(link: String, resolverRoute: String? = resolverType(link)): String = when {
        link.startsWith("gp:", ignoreCase = true) -> "gateway_token"
        isGatewayUrl(link) -> "gateway_url"
        resolverRoute != null -> "resolver_$resolverRoute"
        link.contains("photos.google.com") && !link.contains(".workers.dev") -> "google_photos_page"
        link.contains(".workers.dev/video?url=") || link.contains("multiplecdnqualities") ||
            link.contains(".workers.dev/?string=") -> "legacy_json_worker"
        link.contains(".workers.dev/") -> "legacy_redirect_worker"
        isVideoUrl(link) -> "direct_video"
        isHttpUrl(link) -> "external_page"
        else -> "unknown"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val diagnostics = CartoonAnimeDiagnosticSession("load_links")
        var found = false
        val emitted = HashSet<String>()
        val lines = data.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val episodeId = lines.firstOrNull { it.startsWith("episode-id:") }
            ?.substringAfter("episode-id:")
            ?.takeIf { it.isNotBlank() }
        val sources = lines.filterNot { it.startsWith("episode-id:") }.distinct()
        var originalDownloadAttempted = false
        val sourceKinds = sources.groupingBy { sourceKind(it) }.eachCount()
        diagnostics.info(
            "load_links_started",
            "input_chars" to data.length,
            "input_lines" to lines.size,
            "source_count" to sources.size,
            "source_kinds" to sourceKinds.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" },
            "episode_id_present" to !episodeId.isNullOrBlank(),
            "casting" to isCasting,
            "subtitle_callback_present" to true,
        )
        if (sources.isEmpty()) diagnostics.warn("load_links_received_no_sources")

        for ((sourceIndex, link) in sources.withIndex()) {
            val route = resolverType(link)
            val kind = sourceKind(link, route)
            val safeRoute = if (kind == "gateway_token") "$gatewayHost/gp/resolve" else
                CartoonAnimeDiagnosticSession.safeRoute(link)
            diagnostics.info(
                "source_resolution_started",
                "source_index" to sourceIndex,
                "source_kind" to kind,
                "route" to safeRoute,
                "source_chars" to link.length,
            )
            try {
                if (!originalDownloadAttempted && episodeId != null && route == "ts") {
                    originalDownloadAttempted = true
                    val originalUrl = gatewayOriginalUrl(episodeId)
                    diagnostics.info("original_download_resolution_started", "source_index" to sourceIndex)
                    val original = try {
                        parseWorkerPayload(getGatewayText(originalUrl, diagnostics), diagnostics, originalUrl).firstOrNull()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        diagnostics.exception("original_download_resolution_failed", error, "source_index" to sourceIndex)
                        null
                    }
                    if (original != null && emitted.add(original.first)) {
                        emit("", original.first, original.second ?: "Original", callback, diagnostics, "تحميل")
                        found = true
                    } else {
                        diagnostics.warn("original_download_link_not_found", "source_index" to sourceIndex)
                    }
                }

                when {
                    // V27 added gp:<opaque-token>; the gateway exposes separate watch/download actions.
                    link.startsWith("gp:", ignoreCase = true) -> {
                        val token = link.substring(3).trim()
                        if (token.isBlank()) {
                            diagnostics.warn("gateway_token_source_empty", "source_index" to sourceIndex)
                            continue
                        }
                        for (action in listOf("w", "d")) {
                            val resolved = try {
                                resolveGatewayToken(token, action, diagnostics)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                diagnostics.exception(
                                    "gateway_token_action_failed",
                                    error,
                                    "source_index" to sourceIndex,
                                    "action" to action,
                                    "token_length" to token.length,
                                )
                                emptyList()
                            }
                            for ((videoUrl, quality) in resolved) {
                                if (!emitted.add(videoUrl)) continue
                                val label = if (action == "d") "تحميل" else null
                                emit("", videoUrl, quality, callback, diagnostics, label)
                                found = true
                            }
                            diagnostics.info(
                                "gateway_action_completed",
                                "source_index" to sourceIndex,
                                "action" to action,
                                "resolved_count" to resolved.size,
                            )
                        }
                    }

                    // Direct URLs on the V27 gateway also need a session-bound signature.
                    isGatewayUrl(link) -> {
                        val tracked = getGatewayResponse(link, diagnostics, readBody = !isVideoUrl(link))
                        val response = tracked.response
                        try {
                            val location = response.okhttpResponse.header("Location")
                            val finalUrl = when {
                                !location.isNullOrBlank() -> try {
                                    URI(link).resolve(location).toString()
                                } catch (error: Exception) {
                                    diagnostics.exception("gateway_location_parse_failed", error, "source_index" to sourceIndex)
                                    null
                                }
                                response.url.isNotBlank() && response.url != link -> response.url
                                else -> null
                            }
                            val contentType = response.okhttpResponse.header("Content-Type").orEmpty()
                            diagnostics.info(
                                "gateway_direct_response",
                                "source_index" to sourceIndex,
                                "status" to response.code,
                                "content_type" to contentType,
                                "redirect_present" to !location.isNullOrBlank(),
                                "final_route" to (finalUrl?.let { CartoonAnimeDiagnosticSession.safeRoute(it) } ?: "none"),
                            )
                            if (finalUrl != null && isHttpUrl(finalUrl)) {
                                if (emitted.add(finalUrl)) emit("", finalUrl, null, callback, diagnostics)
                                found = true
                            } else if (
                                isVideoUrl(link) || contentType.contains("video/", ignoreCase = true) ||
                                contentType.contains("mpegurl", ignoreCase = true) ||
                                contentType.contains("application/octet-stream", ignoreCase = true)
                            ) {
                                if (emitted.add(link)) emit("", link, null, callback, diagnostics)
                                found = true
                            } else if (response.code in 200..299) {
                                for ((videoUrl, quality) in parseWorkerPayload(tracked.bodyText.orEmpty(), diagnostics, link)) {
                                    if (!emitted.add(videoUrl)) continue
                                    emit("", videoUrl, quality, callback, diagnostics)
                                    found = true
                                }
                            }
                        } finally {
                            try {
                                response.okhttpResponse.close()
                            } catch (error: Exception) {
                                diagnostics.exception("gateway_response_close_failed", error, "route" to link)
                            }
                        }
                    }

                    // V27 proxies cdn/link hosts through the signed worker and follows its Location.
                    route == "cdn" || route == "link" -> {
                        val proxyRoute = route ?: continue
                        val resolvedUrl = try {
                            resolveGatewayRedirect(link, proxyRoute, diagnostics)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            diagnostics.exception("gateway_redirect_resolution_failed", error, "source_index" to sourceIndex)
                            null
                        }
                        if (resolvedUrl != null && emitted.add(resolvedUrl)) {
                            emit("", resolvedUrl, null, callback, diagnostics)
                            found = true
                        } else if (isVideoUrl(link) && emitted.add(link)) {
                            diagnostics.warn("gateway_proxy_unavailable_using_direct_video_fallback", "source_index" to sourceIndex)
                            emit("", link, null, callback, diagnostics)
                            found = true
                        } else if (resolvedUrl == null) {
                            diagnostics.warn("gateway_source_not_resolved", "source_index" to sourceIndex, "resolver_route" to proxyRoute)
                        }
                    }

                    // ts links are streamed through V27's route proxy; gp/original above is the download path.
                    route == "ts" -> {
                        val tsRoute = route ?: continue
                        val proxyUrl = try {
                            gatewayProxyUrl(link, tsRoute)
                        } catch (error: Exception) {
                            diagnostics.exception("gateway_proxy_url_creation_failed", error, "source_index" to sourceIndex)
                            null
                        }
                        if (proxyUrl != null && emitted.add(proxyUrl)) {
                            try {
                                emit("", proxyUrl, null, callback, diagnostics, "بوابة V27")
                                found = true
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                diagnostics.exception("gateway_proxy_link_emit_failed", error, "source_index" to sourceIndex)
                                emitted.remove(proxyUrl)
                            }
                        }
                        if (isHttpUrl(link) && emitted.add(link)) {
                            emit("", link, null, callback, diagnostics)
                            found = true
                        }
                    }

                    // Google Photos pages alone are not playable; app-provided worker links are handled above.
                    link.contains("photos.google.com") && !link.contains(".workers.dev") ->
                        diagnostics.warn("google_photos_page_skipped_as_non_playable", "source_index" to sourceIndex)

                    // Direct media: do not fetch it here (which would download the whole file).
                    isVideoUrl(link) && !link.contains(".workers.dev") -> {
                        if (emitted.add(link)) emit(link, link, null, callback, diagnostics)
                        found = true
                    }

                    // Existing JSON workers used by earlier app releases.
                    link.contains(".workers.dev/video?url=") ||
                        link.contains("multiplecdnqualities") ||
                        link.contains(".workers.dev/?string=") -> {
                        val tracked = getTrackedResponse(link, workerHeaders(), diagnostics, readBody = true)
                        val response = tracked.response
                        val parsed = parseWorkerPayload(tracked.bodyText.orEmpty(), diagnostics, link)
                        if (parsed.isNotEmpty()) {
                            for ((videoUrl, quality) in parsed) {
                                if (!emitted.add(videoUrl)) continue
                                emit(link, videoUrl, quality, callback, diagnostics)
                                found = true
                            }
                        } else if (response.url != link && isVideoUrl(response.url)) {
                            if (emitted.add(response.url)) emit(link, response.url, null, callback, diagnostics)
                            found = true
                        }
                    }

                    // Legacy workers that redirect to a direct media URL.
                    link.contains(".workers.dev/") -> {
                        val tracked = getTrackedResponse(link, workerHeaders(), diagnostics, readBody = true)
                        val response = tracked.response
                        val finalUrl = response.url
                        if (finalUrl.isNotBlank() && finalUrl != link) {
                            try {
                                if (emitted.add(finalUrl)) emit(link, finalUrl, null, callback, diagnostics)
                                found = true
                            } finally {
                                try {
                                    response.okhttpResponse.close()
                                } catch (error: Exception) {
                                    diagnostics.exception("worker_response_close_failed", error, "source_index" to sourceIndex)
                                }
                            }
                        } else {
                            for ((videoUrl, quality) in parseWorkerPayload(tracked.bodyText.orEmpty(), diagnostics, link)) {
                                if (!emitted.add(videoUrl)) continue
                                emit(link, videoUrl, quality, callback, diagnostics)
                                found = true
                            }
                        }
                    }

                    // Any remaining direct video URL.
                    isVideoUrl(link) -> {
                        if (emitted.add(link)) emit(link, link, null, callback, diagnostics)
                        found = true
                    }

                    else -> diagnostics.warn("source_kind_unhandled", "source_index" to sourceIndex, "route" to safeRoute)
                }
                diagnostics.info(
                    "source_resolution_completed",
                    "source_index" to sourceIndex,
                    "source_kind" to kind,
                    "found_any_link" to found,
                    "unique_links_so_far" to emitted.size,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                diagnostics.exception(
                    "source_resolution_failed_continuing",
                    error,
                    "source_index" to sourceIndex,
                    "source_kind" to kind,
                    "route" to safeRoute,
                )
            }
        }
        diagnostics.info("load_links_completed", "found" to found, "unique_links" to emitted.size)
        if (!found) diagnostics.warn("load_links_returned_no_links", "source_count" to sources.size)
        return found
    }

    private suspend fun emit(
        referer: String,
        url: String,
        quality: String?,
        callback: (ExtractorLink) -> Unit,
        diagnostics: CartoonAnimeDiagnosticSession,
        label: String? = null
    ) {
        val q = quality?.trim()?.takeIf { it.isNotBlank() }
        val ref = when {
            url.contains("okcdn.ru") || url.contains("vkuser.net") || referer.contains("ok.ru") ->
                "https://ok.ru/"
            referer.contains(".workers.dev/") -> referer
            else -> ""
        }
        val headers = linkedMapOf(
            "User-Agent" to ua,
            "Accept" to "*/*"
        )
        if (isGatewayUrl(url)) {
            val token = ensureSession(diagnostics)
            headers.putAll(
                signedRequestHeaders("GET", url, byteArrayOf(), token, includeAppVersion = false)
            )
            headers["Accept"] = "*/*"
            diagnostics.info(
                "stream_link_auth_configured",
                "route" to url,
                "session_token_length" to token.length,
                "ecdsa_signature_present" to headers.containsKey("X-S-Sig"),
            )
        }
        val parts = listOfNotNull(label?.takeIf { it.isNotBlank() }, q)
        val suffix = if (parts.isEmpty()) "" else " - ${parts.joinToString(" - ")}"

        try {
            callback(
                newExtractorLink(
                    source = this.name,
                    name = this.name + suffix,
                    url = url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = parseQuality(q)
                    this.referer = ref
                    this.headers = headers
                }
            )
            diagnostics.info(
                "stream_link_emitted",
                "route" to url,
                "quality" to (q ?: "unknown"),
                "label_present" to !label.isNullOrBlank(),
                "referer_route" to (referer.takeIf { it.isNotBlank() }?.let { CartoonAnimeDiagnosticSession.safeRoute(it) } ?: "none"),
            )
        } catch (error: Exception) {
            diagnostics.exception("stream_link_emit_failed", error, "route" to url)
            throw error
        }
    }

    private fun parseQuality(q: String?): Int {
        val n = Regex("\\d{3,4}").find(q ?: "")?.value?.toIntOrNull()
            ?: return Qualities.Unknown.value
        return when {
            n >= 2160 -> Qualities.P2160.value
            n >= 1080 -> Qualities.P1080.value
            n >= 720 -> Qualities.P720.value
            n >= 480 -> Qualities.P480.value
            n >= 360 -> Qualities.P360.value
            n >= 240 -> Qualities.P240.value
            else -> Qualities.P144.value
        }
    }

    // ---------------------------------------------------------------
    // Misc
    // ---------------------------------------------------------------

    private fun enc(s: String): String =
        try {
            URLEncoder.encode(s, "UTF-8")
        } catch (_: Exception) {
            s
        }

    private fun dec(s: String): String =
        try {
            URLDecoder.decode(s, "UTF-8")
        } catch (_: Exception) {
            s
        }

    private fun param(query: String, key: String): String? {
        for (pair in query.split("&")) {
            val i = pair.indexOf('=')
            if (i > 0 && pair.substring(0, i) == key) return pair.substring(i + 1)
        }
        return null
    }
}
