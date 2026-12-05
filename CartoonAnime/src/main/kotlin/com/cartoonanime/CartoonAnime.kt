package com.cartoonanime

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import okhttp3.FormBody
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

    @Volatile private var sessionToken: String? = null
    @Volatile private var sessionExpiresAt: Long = 0L
    @Volatile private var sessionClockSkewSeconds: Long = 0L
    @Volatile private var sessionPrivateKey: PrivateKey? = null
    @Volatile private var sessionIid: String? = null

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

    private suspend fun postJsonRaw(path: String, body: Any): String {
        var last: Exception? = null
        repeat(3) {
            try {
                val resp = app.post(
                    apiBase + path,
                    json = body,
                    headers = bootstrapHeaders(),
                    timeout = 45
                )
                if (resp.code in 200..299) return resp.text
                last = IllegalStateException("HTTP ${resp.code}: ${resp.text.take(240)}")
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("request failed: $path")
    }

    private data class AttestationMaterial(
        val chain: List<String>,
        val ids: Int,
        val unsupported: String?,
        val strongBoxCertificate: String? = null
    )

    private fun deleteSessionSigningKey() {
        sessionPrivateKey = null
        try {
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (containsAlias(sessionKeyAlias)) deleteEntry(sessionKeyAlias)
            }
        } catch (_: Exception) {
            // KeyStore may be unavailable on older or non-standard Android runtimes.
        }
    }

    /** Create the same challenge-bound EC key and X.509 chain used by V27. */
    private fun generateAttestationChain(challenge: ByteArray, includeDeviceProperties: Boolean): List<String> {
        if (Build.VERSION.SDK_INT < 24) {
            throw UnsupportedOperationException("Android Key Attestation requires API 24+")
        }

        deleteSessionSigningKey()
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
        return certificates.map { Base64.encodeToString(it.encoded, Base64.NO_WRAP) }
    }

    /** V27 optionally includes the second certificate from a StrongBox-backed probe key. */
    private fun makeStrongBoxCertificate(challenge: ByteArray): String? {
        if (Build.VERSION.SDK_INT < 28) return null
        val supported = try {
            appContext.packageManager.hasSystemFeature("android.hardware.strongbox_keystore")
        } catch (_: Exception) {
            false
        }
        if (!supported) return null

        val keyStore = try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        } catch (_: Exception) {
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
            keyStore.getCertificateChain(strongBoxProbeAlias)
                ?.getOrNull(1)
                ?.encoded
                ?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
        } catch (_: Exception) {
            null
        } finally {
            try {
                if (keyStore.containsAlias(strongBoxProbeAlias)) keyStore.deleteEntry(strongBoxProbeAlias)
            } catch (_: Exception) {
            }
        }
    }

    private fun makeAttestationMaterial(challenge: String): AttestationMaterial {
        if (Build.VERSION.SDK_INT < 24) {
            deleteSessionSigningKey()
            return AttestationMaterial(emptyList(), 0, "UnsupportedOperationException")
        }

        val challengeBytes = Base64.decode(challenge, Base64.DEFAULT)
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                return AttestationMaterial(
                    generateAttestationChain(challengeBytes, includeDeviceProperties = true),
                    ids = 1,
                    unsupported = null,
                    strongBoxCertificate = makeStrongBoxCertificate(challengeBytes)
                )
            } catch (_: Exception) {
                // V27 retries without device-properties attestation when the device rejects it.
            }
            try {
                return AttestationMaterial(
                    generateAttestationChain(challengeBytes, includeDeviceProperties = false),
                    ids = 2,
                    unsupported = null,
                    strongBoxCertificate = makeStrongBoxCertificate(challengeBytes)
                )
            } catch (e: Exception) {
                deleteSessionSigningKey()
                return AttestationMaterial(emptyList(), 2, e.javaClass.simpleName.ifBlank { "Exception" })
            }
        }

        return try {
            AttestationMaterial(
                generateAttestationChain(challengeBytes, includeDeviceProperties = false),
                ids = 0,
                unsupported = null,
                strongBoxCertificate = makeStrongBoxCertificate(challengeBytes)
            )
        } catch (e: Exception) {
            deleteSessionSigningKey()
            AttestationMaterial(emptyList(), 0, e.javaClass.simpleName.ifBlank { "Exception" })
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
    private suspend fun renewSession(token: String, now: Long): String? {
        val key = sessionPrivateKey ?: return null
        val timestamp = now.toString()
        val message = "renew|$timestamp|$token"
        val signature = try {
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(message.toByteArray(StandardCharsets.UTF_8))
                sign()
            }
        } catch (_: Exception) {
            return null
        }
        val body = mapOf(
            "session" to token,
            "ts" to now,
            "sig" to Base64.encodeToString(signature, Base64.NO_WRAP)
        )
        val response = try {
            JSONObject(postJsonRaw("session/renew", body))
        } catch (_: Exception) {
            return null
        }
        val renewed = response.optString("session")
        if (renewed.isBlank()) return null
        sessionToken = renewed
        sessionExpiresAt = response.optLong("exp", now + 3600L)
        updateSessionClockSkew(renewed, now)
        return renewed
    }

    private suspend fun ensureSession(
        force: Boolean = false,
        rejectedToken: String? = null
    ): String {
        sessionMutex.lock()
        try {
            val now = System.currentTimeMillis() / 1000L
            val cached = sessionToken
            if (
                !rejectedToken.isNullOrBlank() && !cached.isNullOrBlank() && cached != rejectedToken &&
                sessionExpiresAt > now + 120L
            ) {
                return cached
            }
            if (!force && !cached.isNullOrBlank()) {
                if (sessionExpiresAt > now + 3600L) return cached
                val renewed = renewSession(cached, now)
                if (!renewed.isNullOrBlank() && sessionExpiresAt > now + 120L) return renewed
            }

            sessionToken = null
            sessionExpiresAt = 0L
            val iid = sessionIid ?: randomHex(16).also { sessionIid = it }
            val challengeJson = postJsonRaw("session/challenge", mapOf("iid" to iid))
            val challenge = JSONObject(challengeJson).optString("challenge")
            if (challenge.isBlank()) {
                throw IllegalStateException("session/challenge returned no challenge")
            }

            val material = makeAttestationMaterial(challenge)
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

            val attestJson = postJsonRaw("session/attest", attestBody)
            val obj = JSONObject(attestJson)
            if (obj.optBoolean("pi_wait", false)) {
                throw IllegalStateException("session/attest requires a Play Integrity step")
            }
            val token = obj.optString("session")
            if (token.isBlank()) {
                throw IllegalStateException("session/attest returned no session: ${attestJson.take(240)}")
            }
            sessionToken = token
            sessionExpiresAt = obj.optLong("exp", now + 3600L)
            updateSessionClockSkew(token, now)
            return token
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

    private suspend fun getOnce(url: String, token: String): Pair<Int, String> {
        var last: Exception? = null
        repeat(3) {
            try {
                val headers = signedRequestHeaders("GET", url, byteArrayOf(), token)
                val resp = app.get(url, headers = headers, timeout = 45)
                return resp.code to resp.text
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("GET failed: $url")
    }

    private suspend fun postFormOnce(
        path: String,
        data: Map<String, String>,
        token: String
    ): Pair<Int, String> {
        val url = apiBase + path
        val body = formBodyBytes(data)
        var last: Exception? = null
        repeat(3) {
            try {
                val headers = signedRequestHeaders("POST", url, body, token)
                val resp = app.post(
                    url,
                    data = data,
                    headers = headers,
                    timeout = 45
                )
                return resp.code to resp.text
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("POST failed: $path")
    }

    private suspend fun getText(path: String): String {
        var token = ensureSession()
        var (code, text) = getOnce(apiBase + path, token)
        if (code == 401) {
            token = ensureSession(force = true, rejectedToken = token)
            val retry = getOnce(apiBase + path, token)
            code = retry.first
            text = retry.second
        }
        if (code !in 200..299) throw IllegalStateException("HTTP $code: ${text.take(240)}")
        return text
    }

    private suspend fun postForm(path: String, data: Map<String, String>): String {
        var token = ensureSession()
        var (code, text) = postFormOnce(path, data, token)
        if (code == 401) {
            token = ensureSession(force = true, rejectedToken = token)
            val retry = postFormOnce(path, data, token)
            code = retry.first
            text = retry.second
        }
        if (code !in 200..299) throw IllegalStateException("HTTP $code: ${text.take(240)}")
        return text
    }

    private suspend fun getArray(path: String): JSONArray =
        try {
            parseArray(getText(path))
        } catch (_: Exception) {
            JSONArray()
        }

    private suspend fun postArray(path: String, data: Map<String, String>): JSONArray =
        try {
            parseArray(postForm(path, data))
        } catch (_: Exception) {
            JSONArray()
        }

    private suspend fun postObject(path: String, data: Map<String, String>): JSONObject? =
        try {
            JSONObject(postForm(path, data))
        } catch (_: Exception) {
            null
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
        val row = rows.firstOrNull { it.title == request.name }
        val paged = row?.paged ?: false
        val path = row?.path ?: request.data
        val url = if (paged) "$path?page=$page" else path
        val arr = getArray(url)
        val list = (0 until arr.length()).mapNotNull { toSearch(arr.optJSONObject(it)) }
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
        val out = LinkedHashMap<String, SearchResponse>()
        val q = enc(query)

        val unified = try {
            JSONObject(getText("cartoon_with_info/searchCartoonUnified.php?search=$q"))
        } catch (_: Exception) {
            null
        }

        if (unified != null) {
            for (key in listOf("dubbed_series", "dubbed_films", "translated_series", "translated_films")) {
                val arr = unified.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val r = toSearch(arr.optJSONObject(i)) ?: continue
                    out[r.url] = r
                }
            }
        }

        // احتياطي في حال تغيّر الـ endpoint الموحّد مستقبلاً
        if (out.isEmpty()) {
            for (t in listOf(1, 2)) {
                for (c in listOf(1, 2)) {
                    val arr = getArray("cartoon_with_info/searchCartoon.php?search=$q&type=$t&classification=$c")
                    for (i in 0 until arr.length()) {
                        val r = toSearch(arr.optJSONObject(i)) ?: continue
                        out[r.url] = r
                    }
                }
            }
        }
        return out.values.toList()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ---------------------------------------------------------------
    // Load (details + episodes)
    // ---------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfter("/anime/").substringBefore("?").substringBefore("/").trim()
        val query = url.substringAfter("?", "")
        val title = param(query, "t")?.let { dec(it) }?.takeIf { it.isNotBlank() } ?: "بدون عنوان"
        val poster = param(query, "p")?.let { dec(it) }?.takeIf { it.isNotBlank() }
        val type = param(query, "ty")?.toIntOrNull() ?: 1
        val cls = param(query, "cls")?.toIntOrNull() ?: 0

        val info = postObject("information/readOne.php", mapOf("cartoon_id" to id))
        val plot = info?.str("story")?.ifBlank { null }
        val year = info?.str("view_date")?.let { Regex("\\d{4}").find(it)?.value?.toIntOrNull() }
        val tags = (info?.str("category") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .toMutableList()
        when (cls) {
            1 -> tags.add("مدبلج")
            2 -> tags.add("مترجم")
        }

        val playlists = postArray("playlist/read.php", mapOf("cartoon_id" to id))

        val episodes = ArrayList<Episode>()
        val seenEpisodes = HashSet<String>()
        for (p in 0 until playlists.length()) {
            val pl = playlists.optJSONObject(p) ?: continue
            val plId = pl.str("id")
            if (plId.isBlank()) continue
            val season = p + 1
            var page = 1
            while (page <= 200) {
                val arr = postArray(
                    "episode/readPaging.php?page=$page",
                    mapOf("playlist_id" to plId)
                )
                if (arr.length() == 0) break

                var added = 0
                for (e in 0 until arr.length()) {
                    val ep = arr.optJSONObject(e) ?: continue
                    val built = makeEpisode(ep, season, poster)
                    if (built.data.isNotBlank() && seenEpisodes.add(built.data)) {
                        episodes.add(built)
                        added++
                    }
                }
                // بعض الـ endpoints تعيد آخر حلقة فقط في كل صفحة بعد النهاية
                if (added == 0) break
                page++
            }
        }

        val uniq = episodes.distinctBy { it.data }
        val tvType = if (type == 2) TvType.Movie else TvType.Anime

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
    private fun parseWorkerPayload(text: String): List<Pair<String, String?>> {
        val result = ArrayList<Pair<String, String?>>()
        val t = text.trim()
        if (t.isEmpty()) return result

        if (t.startsWith("{")) {
            try {
                val obj = JSONObject(t)
                val arr = obj.optJSONArray("availableQualities")
                    ?: obj.optJSONArray("qualities")
                    ?: obj.optJSONArray("data")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val v = o.str("url").ifBlank { o.str("file") }.ifBlank { o.str("link") }
                        if (v.isBlank() || !v.startsWith("http")) continue
                        val q = o.str("quality").ifBlank { o.str("name") }.ifBlank { null }
                        result.add(v to q)
                    }
                } else {
                    val v = obj.str("url").ifBlank { obj.str("file") }.ifBlank { obj.str("link") }
                    if (v.startsWith("http")) {
                        val q = obj.str("quality").ifBlank { obj.str("name") }.ifBlank { null }
                        result.add(v to q)
                    }
                }
            } catch (_: Exception) {
                // تجاهل
            }
            return result
        }

        if (t.startsWith("[")) {
            try {
                val arr = JSONArray(t)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val v = o.str("url").ifBlank { o.str("file") }.ifBlank { o.str("link") }
                    if (v.isBlank() || !v.startsWith("http")) continue
                    val q = o.str("quality").ifBlank { o.str("name") }.ifBlank { null }
                    result.add(v to q)
                }
            } catch (_: Exception) {
                // تجاهل
            }
            return result
        }

        if (t.startsWith("http")) result.add(t to null)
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

    /** V27's gateway routes require the same Basic session and per-request ECDSA signature as its app. */
    private suspend fun getGatewayResponse(url: String, allowRedirects: Boolean = false) = run {
        var token = ensureSession()
        var response = app.get(
            url,
            headers = signedRequestHeaders("GET", url, byteArrayOf(), token, includeAppVersion = false),
            allowRedirects = allowRedirects,
            timeout = 45
        )
        if (response.code == 401) {
            try {
                response.okhttpResponse.close()
            } catch (_: Exception) {
            }
            token = ensureSession(force = true, rejectedToken = token)
            response = app.get(
                url,
                headers = signedRequestHeaders("GET", url, byteArrayOf(), token, includeAppVersion = false),
                allowRedirects = allowRedirects,
                timeout = 45
            )
        }
        response
    }

    private suspend fun getGatewayText(url: String): String {
        val response = getGatewayResponse(url)
        if (response.code !in 200..299) {
            throw IllegalStateException("Gateway HTTP ${response.code}: ${response.text.take(240)}")
        }
        return response.text
    }

    /** Resolve the APK's cdn/link host rewrite without buffering the returned media body. */
    private suspend fun resolveGatewayRedirect(sourceUrl: String, route: String): String? {
        val proxyUrl = gatewayProxyUrl(sourceUrl, route)
        val response = getGatewayResponse(proxyUrl)
        try {
            if (response.code !in 200..299 && response.code !in 300..399) return null
            val location = response.okhttpResponse.header("Location")
            val target = when {
                !location.isNullOrBlank() -> try {
                    URI(sourceUrl).resolve(location).toString()
                } catch (_: Exception) {
                    null
                }
                response.url.isNotBlank() && response.url != proxyUrl -> response.url
                else -> null
            }
            return target?.takeIf { it != sourceUrl && isHttpUrl(it) }
        } finally {
            try {
                response.okhttpResponse.close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun resolveGatewayToken(token: String, action: String): List<Pair<String, String?>> {
        val url = gatewayResolveUrl(token, action)
        return parseWorkerPayload(getGatewayText(url)).map { (resolvedUrl, quality) ->
            resolvedUrl to (quality ?: "Original")
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val emitted = HashSet<String>()
        val lines = data.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val episodeId = lines.firstOrNull { it.startsWith("episode-id:") }
            ?.substringAfter("episode-id:")
            ?.takeIf { it.isNotBlank() }
        val sources = lines.filterNot { it.startsWith("episode-id:") }.distinct()
        var originalDownloadAttempted = false

        for (link in sources) {
            try {
                val route = resolverType(link)
                if (!originalDownloadAttempted && episodeId != null && route == "ts") {
                    originalDownloadAttempted = true
                    val originalUrl = gatewayOriginalUrl(episodeId)
                    val original = try {
                        parseWorkerPayload(getGatewayText(originalUrl)).firstOrNull()
                    } catch (_: Exception) {
                        null
                    }
                    if (original != null && emitted.add(original.first)) {
                        emit("", original.first, original.second ?: "Original", callback, "تحميل")
                        found = true
                    }
                }

                when {
                    // V27 added gp:<opaque-token>; the gateway exposes separate watch/download actions.
                    link.startsWith("gp:", ignoreCase = true) -> {
                        val token = link.substring(3).trim()
                        if (token.isBlank()) continue
                        for (action in listOf("w", "d")) {
                            val resolved = try {
                                resolveGatewayToken(token, action)
                            } catch (_: Exception) {
                                emptyList()
                            }
                            for ((vurl, quality) in resolved) {
                                if (!emitted.add(vurl)) continue
                                val label = if (action == "d") "تحميل" else null
                                emit("", vurl, quality, callback, label)
                                found = true
                            }
                        }
                    }

                    // Direct URLs on the V27 gateway also need a session-bound signature.
                    isGatewayUrl(link) -> {
                        val response = getGatewayResponse(link)
                        try {
                            val location = response.okhttpResponse.header("Location")
                            val finalUrl = when {
                                !location.isNullOrBlank() -> try {
                                    URI(link).resolve(location).toString()
                                } catch (_: Exception) {
                                    null
                                }
                                response.url.isNotBlank() && response.url != link -> response.url
                                else -> null
                            }
                            val contentType = response.okhttpResponse.header("Content-Type").orEmpty()
                            if (finalUrl != null && isHttpUrl(finalUrl)) {
                                if (emitted.add(finalUrl)) emit("", finalUrl, null, callback)
                                found = true
                            } else if (
                                isVideoUrl(link) || contentType.contains("video/", ignoreCase = true) ||
                                contentType.contains("mpegurl", ignoreCase = true) ||
                                contentType.contains("application/octet-stream", ignoreCase = true)
                            ) {
                                if (emitted.add(link)) emit("", link, null, callback)
                                found = true
                            } else {
                                for ((vurl, quality) in parseWorkerPayload(response.text)) {
                                    if (!emitted.add(vurl)) continue
                                    emit("", vurl, quality, callback)
                                    found = true
                                }
                            }
                        } finally {
                            try {
                                response.okhttpResponse.close()
                            } catch (_: Exception) {
                            }
                        }
                    }

                    // V27 proxies cdn/link hosts through the signed worker and follows its Location.
                    route == "cdn" || route == "link" -> {
                        val proxyRoute = route ?: continue
                        val resolvedUrl = try {
                            resolveGatewayRedirect(link, proxyRoute)
                        } catch (_: Exception) {
                            null
                        }
                        if (resolvedUrl != null && emitted.add(resolvedUrl)) {
                            emit("", resolvedUrl, null, callback)
                            found = true
                        } else if (isVideoUrl(link) && emitted.add(link)) {
                            // Keep a direct fallback if the proxy does not have a route for this URL.
                            emit("", link, null, callback)
                            found = true
                        }
                    }

                    // ts links are streamed through V27's route proxy; gp/original above is the download path.
                    route == "ts" -> {
                        val proxyUrl = try {
                            gatewayProxyUrl(link, route)
                        } catch (_: Exception) {
                            null
                        }
                        if (proxyUrl != null && emitted.add(proxyUrl)) {
                            try {
                                emit("", proxyUrl, null, callback, "بوابة V27")
                                found = true
                            } catch (_: Exception) {
                                emitted.remove(proxyUrl)
                            }
                        }
                        if (isHttpUrl(link) && emitted.add(link)) {
                            emit("", link, null, callback)
                            found = true
                        }
                    }

                    // Google Photos pages alone are not playable; app-provided worker links are handled above.
                    link.contains("photos.google.com") && !link.contains(".workers.dev") -> continue

                    // Direct media: do not fetch it here (which would download the whole file).
                    isVideoUrl(link) && !link.contains(".workers.dev") -> {
                        if (emitted.add(link)) emit(link, link, null, callback)
                        found = true
                    }

                    // Existing JSON workers used by earlier app releases.
                    link.contains(".workers.dev/video?url=") ||
                        link.contains("multiplecdnqualities") ||
                        link.contains(".workers.dev/?string=") -> {
                        val resp = app.get(link, headers = workerHeaders(), timeout = 45)
                        val parsed = parseWorkerPayload(resp.text)
                        if (parsed.isNotEmpty()) {
                            for ((vurl, quality) in parsed) {
                                if (!emitted.add(vurl)) continue
                                emit(link, vurl, quality, callback)
                                found = true
                            }
                        } else if (resp.url != link && isVideoUrl(resp.url)) {
                            if (emitted.add(resp.url)) emit(link, resp.url, null, callback)
                            found = true
                        }
                    }

                    // Legacy workers that redirect to a direct media URL.
                    link.contains(".workers.dev/") -> {
                        val resp = app.get(link, headers = workerHeaders(), timeout = 45)
                        val finalUrl = resp.url
                        if (finalUrl.isNotBlank() && finalUrl != link) {
                            try {
                                if (emitted.add(finalUrl)) emit(link, finalUrl, null, callback)
                                found = true
                            } finally {
                                try {
                                    resp.okhttpResponse.close()
                                } catch (_: Exception) {
                                }
                            }
                        } else {
                            for ((vurl, quality) in parseWorkerPayload(resp.text)) {
                                if (!emitted.add(vurl)) continue
                                emit(link, vurl, quality, callback)
                                found = true
                            }
                        }
                    }

                    // Any remaining direct video URL.
                    isVideoUrl(link) -> {
                        if (emitted.add(link)) emit(link, link, null, callback)
                        found = true
                    }
                }
            } catch (_: Exception) {
                // Continue with other servers if one endpoint has expired or is unavailable.
            }
        }
        return found
    }

    private suspend fun emit(
        referer: String,
        url: String,
        quality: String?,
        callback: (ExtractorLink) -> Unit,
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
            val token = ensureSession()
            headers.putAll(
                signedRequestHeaders("GET", url, byteArrayOf(), token, includeAppVersion = false)
            )
            headers["Accept"] = "*/*"
        }
        val parts = listOfNotNull(label?.takeIf { it.isNotBlank() }, q)
        val suffix = if (parts.isEmpty()) "" else " - ${parts.joinToString(" - ")}"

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
