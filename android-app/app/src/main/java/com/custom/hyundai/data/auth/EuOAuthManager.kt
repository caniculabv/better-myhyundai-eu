package com.custom.hyundai.data.auth

import com.custom.hyundai.data.remote.RedactingLoggingInterceptor

import com.custom.hyundai.domain.AuthenticationException
import com.custom.hyundai.domain.ConsentRequiredException
import com.custom.hyundai.domain.WafOrCaptchaRequiredException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.math.BigInteger
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.RSAPublicKeySpec
import java.time.Clock
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

/**
 * Direct European Hyundai OAuth2 & OneApp/CCI authentication lifecycle manager:
 * - Flow 2A: Headless RSA sign-in against `idpconnect-eu.hyundai.com`
 * - Flow 2B: Interactive WebView OAuth fallback when WAF/reCAPTCHA/consent triggers
 * - Flow 2C: Device registration & mutex-guarded silent `refresh_token` rotation
 */
class EuOAuthManager(
    private val credentialStore: CredentialStore,
    baseHttpClient: OkHttpClient = defaultHttpClient(),
    private val idpBaseUrl: String = DEFAULT_IDP_HOST,
    private val cciBaseUrl: String = DEFAULT_CCI_HOST,
    private val spaBaseUrl: String = DEFAULT_SPA_HOST,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val refreshMutex = Mutex()
    private val httpClient: OkHttpClient = baseHttpClient
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val secureRandom = SecureRandom()

    suspend fun signInWithPassword(email: String, password: String): StoredTokens =
        loginWithPassword(email, password)

    suspend fun loginWithPassword(email: String, password: String): StoredTokens =
        withContext(Dispatchers.IO) {
            val trimmedEmail = email.trim()
            if (trimmedEmail.isEmpty() || password.isEmpty()) {
                throw AuthenticationException("Hyundai email and password are required.")
            }

            val deviceId = registerDeviceIfNeeded(force = false)
            val cookieJar = InMemoryCookieJar()
            val authClient = httpClient.newBuilder()
                .cookieJar(cookieJar)
                .followRedirects(true)
                .build()
            val noRedirectClient = httpClient.newBuilder()
                .cookieJar(cookieJar)
                .followRedirects(false)
                .build()

            val mobileUserAgent = "$MOZILLA_MOBILE_UA _CCS_APP_AOS".replace(" _", "_")
            val authorizeUrl = buildAuthorizeUrl(useLegacyClient = false)

            // Step 1: Establish session cookies & detect WAF / CAPTCHA block
            val authReq = Request.Builder()
                .url(authorizeUrl)
                .header("User-Agent", mobileUserAgent)
                .get()
                .build()
            authClient.newCall(authReq).execute().use { resp ->
                val bodyText = resp.body?.string().orEmpty()
                val finalUrl = resp.request.url.toString()
                if (resp.code == 403 || isWafOrCaptcha(bodyText, finalUrl)) {
                    throw WafOrCaptchaRequiredException(
                        "IDPConnect authorize blocked by WAF/CAPTCHA (HTTP ${resp.code}). Use WebView sign-in."
                    )
                }
                if (!resp.isSuccessful) {
                    throw AuthenticationException("Authorize endpoint returned HTTP ${resp.code}.")
                }
            }

            // Step 2: Fetch RSA JWK public key
            val certsReq = Request.Builder()
                .url("$idpBaseUrl/auth/api/v1/accounts/certs")
                .header("User-Agent", mobileUserAgent)
                .get()
                .build()
            val (kid, modulus, exponent) = authClient.newCall(certsReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw AuthenticationException("Failed to fetch RSA certs: HTTP ${resp.code}.")
                }
                parseRsaJwk(raw)
            }

            // Step 3: Encrypt password with RSA/ECB/PKCS1Padding and hex-encode
            val encryptedHex = encryptPasswordHex(password, modulus, exponent)

            val formBody = FormBody.Builder()
                .add("client_id", StampGenerator.ONEAPP_CLIENT_ID)
                .add("encryptedPassword", "true")
                .add("password", encryptedHex)
                .add("redirect_uri", ONEAPP_REDIRECT_URI)
                .add("scope", "")
                .add("nonce", "")
                .add("state", "ccsp")
                .add("username", trimmedEmail)
                .add("connector_session_key", "")
                .add("kid", kid)
                .add("_csrf", "")
                .build()

            val signInReq = Request.Builder()
                .url("$idpBaseUrl/auth/account/signin")
                .header("User-Agent", mobileUserAgent)
                .post(formBody)
                .build()

            val authCode = noRedirectClient.newCall(signInReq).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.code == 403 || isWafOrCaptcha(rawBody, resp.request.url.toString())) {
                    throw WafOrCaptchaRequiredException()
                }
                val location = resp.header("Location") ?: extractJsonRedirect(rawBody)
                if (resp.code !in 300..399 && location.isNullOrBlank()) {
                    throw AuthenticationException("Sign-in failed with HTTP ${resp.code}.")
                }
                extractAuthCodeFromRedirect(location.orEmpty())
            }

            // Step 4 & 5: Exchange code for CCI + CCS tokens & save atomically
            val tokens = exchangeOneAppAuthCode(deviceId, authCode)
            credentialStore.setAccountEmail(trimmedEmail)
            credentialStore.saveTokensAtomically(tokens)
            tokens
        }

    fun buildAuthorizeUrl(useLegacyClient: Boolean = false): String {
        val clientId = if (useLegacyClient) LEGACY_CLIENT_ID else StampGenerator.ONEAPP_CLIENT_ID
        val redirectUri = if (useLegacyClient) LEGACY_REDIRECT_URI else ONEAPP_REDIRECT_URI
        val encodedRedirect = URLEncoder.encode(redirectUri, StandardCharsets.UTF_8.name())
        return "$idpBaseUrl/auth/api/v2/user/oauth2/authorize" +
            "?response_type=code&client_id=$clientId&redirect_uri=$encodedRedirect" +
            "&lang=en&state=ccsp&country=de"
    }

    suspend fun completeWebViewLogin(
        authCode: String,
        isLegacyOAuth: Boolean,
    ): StoredTokens = withContext(Dispatchers.IO) {
        val deviceId = registerDeviceIfNeeded(force = false)
        val tokens = if (isLegacyOAuth) {
            exchangeLegacyAuthCode(authCode)
        } else {
            exchangeOneAppAuthCode(deviceId, authCode)
        }
        credentialStore.saveTokensAtomically(tokens)
        tokens
    }

    /**
     * Path C (Settings Escape Hatch): imports an external `refresh_token` and immediately
     * performs a mutex-guarded `grant_type=refresh_token` exchange to obtain fresh tokens.
     */
    suspend fun importRefreshToken(refreshToken: String): StoredTokens {
        val trimmed = refreshToken.trim()
        if (trimmed.isEmpty()) {
            throw AuthenticationException("Refresh token must not be blank.")
        }
        refreshMutex.withLock {
            val imported = StoredTokens(
                accessToken = null,
                refreshToken = trimmed,
                tokenExpiryEpochMs = 0L,
                authFlow = AuthFlow.LEGACY_OAUTH,
            )
            credentialStore.saveTokensAtomically(imported)
            registerDeviceIfNeeded(force = false)
            val refreshed = withContext(Dispatchers.IO) {
                refreshLegacyOAuthTokens(imported)
            }
            credentialStore.saveTokensAtomically(refreshed)
            return refreshed
        }
    }

    /**
     * Returns a valid access token, refreshing silently under [refreshMutex] if expired
     * or expiring within 120 seconds. Ensures concurrent callers never double-spend
     * a single-use rotated `refresh_token`.
     */
    suspend fun getValidAccessToken(
        forceRefresh: Boolean = false,
        failedToken: String? = null,
    ): String {
        val initial = credentialStore.getTokens()
        val nowMs = clock.instant().toEpochMilli()
        if (!forceRefresh &&
            !initial.accessToken.isNullOrBlank() &&
            nowMs < initial.tokenExpiryEpochMs - REFRESH_MARGIN_MS
        ) {
            return initial.accessToken
        }

        return refreshMutex.withLock {
            val current = credentialStore.getTokens()
            val lockNowMs = clock.instant().toEpochMilli()

            // Another coroutine already rotated the token while we waited for the lock.
            if (failedToken != null &&
                !current.accessToken.isNullOrBlank() &&
                current.accessToken != failedToken &&
                lockNowMs < current.tokenExpiryEpochMs - REFRESH_MARGIN_MS
            ) {
                return@withLock current.accessToken
            }

            if (!forceRefresh &&
                !current.accessToken.isNullOrBlank() &&
                lockNowMs < current.tokenExpiryEpochMs - REFRESH_MARGIN_MS
            ) {
                return@withLock current.accessToken
            }

            if (current.refreshToken.isNullOrBlank()) {
                throw AuthenticationException("Not signed in; no refresh token available.")
            }

            val deviceId = registerDeviceIfNeeded(force = false)
            val refreshed = withContext(Dispatchers.IO) {
                when (current.authFlow) {
                    AuthFlow.ONEAPP_CCI -> {
                        if (!current.cciAccessToken.isNullOrBlank() || !current.nonCcsToken.isNullOrBlank()) {
                            refreshOneAppTokens(deviceId, current)
                        } else {
                            refreshLegacyOAuthTokens(current)
                        }
                    }

                    AuthFlow.LEGACY_OAUTH -> refreshLegacyOAuthTokens(current)
                }
            }

            // Atomically overwrite both access_token and rotated refresh_token BEFORE unlocking.
            credentialStore.saveTokensAtomically(refreshed)
            refreshed.accessToken
                ?: throw AuthenticationException("Token refresh produced an empty access token.")
        }
    }

    /**
     * Registers this Android device with `prd.eu-ccapi.hyundai.com:8080/api/v1/spa/notifications/register`
     * once per install (or when `4002 Invalid Device ID` occurs) and persists `ccsp_device_id`.
     */
    suspend fun registerDeviceIfNeeded(force: Boolean = false): String =
        withContext(Dispatchers.IO) {
            if (force) {
                credentialStore.setDeviceId(null)
            } else {
                val existing = credentialStore.getDeviceId()
                if (!existing.isNullOrBlank()) {
                    return@withContext existing
                }
            }

            val pushRegId = ByteArray(32).also { secureRandom.nextBytes(it) }
                .joinToString(separator = "") { "%02x".format(it) }
            val payload = JSONObject()
                .put("pushRegId", pushRegId)
                .put("pushType", "GCM")
                .put("uuid", UUID.randomUUID().toString())
                .toString()

            val token = credentialStore.getTokens().accessToken
                ?.removePrefix("Bearer ")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val reqBuilder = Request.Builder()
                .url("$spaBaseUrl/api/v1/spa/notifications/register")
                .header("ccsp-service-id", StampGenerator.HYUNDAI_CCSP_SERVICE_ID)
                .header("ccsp-application-id", StampGenerator.HYUNDAI_APP_ID)
                .header(
                    "Stamp",
                    StampGenerator.generateSpaStamp(
                        epochSeconds = clock.instant().epochSecond,
                        stampSeedBase64 = credentialStore.getStampSeed(),
                    ),
                )
                .header("Content-Type", "application/json;charset=UTF-8")
                .header("User-Agent", SPA_OKHTTP_UA)
            if (token != null) {
                reqBuilder.header("Authorization", "Bearer $token")
            }
            val request = reqBuilder
                .post(payload.toRequestBody(jsonMediaType))
                .build()

            var failureDetail = "unknown error"
            val serverDeviceId = runCatching {
                httpClient.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        failureDetail = "HTTP ${resp.code}${formatOAuthErrorDetail(body)}"
                        return@runCatching null
                    }
                    val root = JSONObject(body)
                    val resMsg = root.optJSONObject("resMsg")
                    val id = resMsg?.optString("deviceId")?.takeIf { it.isNotBlank() }
                        ?: root.optString("deviceId").takeIf { it.isNotBlank() }
                    if (id == null) {
                        failureDetail = "missing resMsg.deviceId"
                    }
                    id
                }
            }.onFailure { err ->
                failureDetail = err.message ?: err::class.java.simpleName
            }.getOrNull()

            if (!serverDeviceId.isNullOrBlank()) {
                credentialStore.setDeviceId(serverDeviceId)
                return@withContext serverDeviceId
            }

            if (token == null && !force) {
                // Pre-login CCI bootstrap before an SPA access token exists: return transient ID
                // without persisting it so post-login SPA calls perform real server registration.
                return@withContext UUID.randomUUID().toString()
            }
            throw IllegalStateException("SPA device registration failed ($failureDetail).")
        }

    private fun exchangeOneAppAuthCode(deviceId: String, authCode: String): StoredTokens {
        val cciPayload = postCciToken(deviceId, authCode)
        val cciAccessToken = cciPayload.optString("accessToken")
        val cciRefreshToken = cciPayload.optString("refreshToken")
        val nonCcsToken = cciPayload.optString("nonCcsToken")
        val exchangeableToken = cciPayload.optString("exchangeableAccessToken")
        val exchangeableRefreshToken = cciPayload.optString("exchangeableRefreshToken")
        val nonCcsRefreshToken = cciPayload.optString("nonCcsRefreshToken")
        val idToken = cciPayload.optString("idToken")

        val (ccsToken, expiryMs) = exchangeForCcsToken(
            deviceId = deviceId,
            cciAccessToken = cciAccessToken,
            nonCcsToken = nonCcsToken,
            exchangeableToken = exchangeableToken,
        )

        return StoredTokens(
            accessToken = ccsToken,
            refreshToken = cciRefreshToken.ifBlank { nonCcsRefreshToken },
            tokenExpiryEpochMs = expiryMs,
            authFlow = AuthFlow.ONEAPP_CCI,
            cciAccessToken = cciAccessToken,
            exchangeableToken = exchangeableToken,
            exchangeableRefreshToken = exchangeableRefreshToken,
            nonCcsToken = nonCcsToken,
            nonCcsRefreshToken = nonCcsRefreshToken,
            idToken = idToken,
        )
    }

    private fun postCciToken(deviceId: String, authCode: String): JSONObject {
        val encodedCode = URLEncoder.encode(authCode, StandardCharsets.UTF_8.name())
        val signedHeaders = StampGenerator.buildCciSignedHeaders(
            deviceId = deviceId,
            timestampMs = clock.instant().toEpochMilli(),
        )
        val reqBuilder = Request.Builder()
            .url("$cciBaseUrl/auth/v1/token?code=$encodedCode")
            .post(ByteArray(0).toRequestBody(null))
        signedHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.isSuccessful) {
                return JSONObject(raw)
            }
            if (!isFingerprintGateRejection(resp.code, raw)) {
                throw AuthenticationException("CCI token exchange failed: HTTP ${resp.code}.")
            }
        }

        // Legacy transitional fallback if signed gate is rolled back server-side
        val legacyReq = Request.Builder()
            .url("$cciBaseUrl/domain/api/v1/auth/token?code=$encodedCode")
            .header("client-id", StampGenerator.ONEAPP_PACKAGE_ID)
            .header("client-name", "hyundai")
            .header("client-device-id", deviceId)
            .header("Accept", "application/json")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        httpClient.newCall(legacyReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw AuthenticationException("CCI legacy token exchange failed: HTTP ${resp.code}.")
            }
            return JSONObject(raw)
        }
    }

    private fun exchangeForCcsToken(
        deviceId: String,
        cciAccessToken: String,
        nonCcsToken: String,
        exchangeableToken: String,
    ): Pair<String, Long> {
        val signedHeaders = StampGenerator.buildCciSignedHeaders(
            deviceId = deviceId,
            timestampMs = clock.instant().toEpochMilli(),
        ).toMutableMap()
        val cleanCci = cciAccessToken.removePrefix("Bearer ").trim()
        signedHeaders["authorization"] = "Bearer $cleanCci"
        signedHeaders["Authentication"] = nonCcsToken
        if (exchangeableToken.isNotBlank()) {
            signedHeaders["exchangeable-token"] = exchangeableToken
            signedHeaders["non-ccs-token"] = nonCcsToken
        }

        val reqBuilder = Request.Builder()
            .url("$cciBaseUrl/auth/v1/token-exchange?serviceType=CCS")
            .post(ByteArray(0).toRequestBody(null))
        signedHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val json = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw AuthenticationException("CCS token exchange failed: HTTP ${resp.code}.")
            }
            JSONObject(raw)
        }

        val ccsToken = json.optString("accessToken")
            .ifBlank { json.optString("ccsAccessToken") }
        if (ccsToken.isBlank()) {
            throw AuthenticationException("CCS token exchange returned no accessToken.")
        }

        val expiresSec = json.optLong("expiresTime", 3600L).coerceAtLeast(300L)
        val effectiveTtlSec = (expiresSec - 360L).coerceAtLeast(300L)
        val expiryMs = clock.instant().toEpochMilli() + effectiveTtlSec * 1000L
        return ccsToken to expiryMs
    }

    private fun refreshOneAppTokens(deviceId: String, current: StoredTokens): StoredTokens {
        val bodyJson = JSONObject()
            .put("accessToken", current.cciAccessToken.orEmpty().removePrefix("Bearer "))
            .put("refreshToken", current.refreshToken.orEmpty())
            .put("exchangeableAccessToken", current.exchangeableToken.orEmpty())
            .put("exchangeableRefreshToken", current.exchangeableRefreshToken.orEmpty())
            .put("nonCcsToken", current.nonCcsToken.orEmpty())
            .put("nonCcsRefreshToken", current.nonCcsRefreshToken.orEmpty())
            .put("idToken", current.idToken.orEmpty())
            .toString()

        val signedHeaders = StampGenerator.buildCciSignedHeaders(
            deviceId = deviceId,
            body = bodyJson,
            timestampMs = clock.instant().toEpochMilli(),
        )
        val reqBuilder = Request.Builder()
            .url("$cciBaseUrl/auth/v2/token-refresh")
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(jsonMediaType))
        signedHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val (respJson, setCookie) = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = formatOAuthErrorDetail(raw)
                throw AuthenticationException("CCI token refresh failed: HTTP ${resp.code}$detail.")
            }
            JSONObject(raw) to resp.headers("Set-Cookie").joinToString(";")
        }

        val newCciAccess = respJson.optString("accessToken").ifBlank { current.cciAccessToken.orEmpty() }
        val newCciRefresh = respJson.optString("refreshToken").ifBlank { current.refreshToken.orEmpty() }
        val newNonCcs = respJson.optString("nonCcsToken").ifBlank { current.nonCcsToken.orEmpty() }
        val newNonCcsRefresh = respJson.optString("nonCcsRefreshToken")
            .ifBlank { current.nonCcsRefreshToken.orEmpty() }
        var newExchangeable = respJson.optString("exchangeableAccessToken")
            .ifBlank { current.exchangeableToken.orEmpty() }
        val newExchangeableRefresh = respJson.optString("exchangeableRefreshToken")
            .ifBlank { current.exchangeableRefreshToken.orEmpty() }
        val newIdToken = respJson.optString("idToken").ifBlank { current.idToken.orEmpty() }

        Regex("t=([^;]+)").find(setCookie)?.groupValues?.getOrNull(1)?.let { cookieToken ->
            if (cookieToken.isNotBlank()) {
                newExchangeable = cookieToken
            }
        }

        // Persist the rotated single-use refreshToken immediately on HTTP 200 before CCS exchange
        // so a transient CCS exchange failure never causes the old refreshToken to be re-sent.
        credentialStore.saveTokensAtomically(
            current.copy(
                refreshToken = newCciRefresh,
                authFlow = AuthFlow.ONEAPP_CCI,
                cciAccessToken = newCciAccess,
                exchangeableToken = newExchangeable,
                exchangeableRefreshToken = newExchangeableRefresh,
                nonCcsToken = newNonCcs,
                nonCcsRefreshToken = newNonCcsRefresh,
                idToken = newIdToken,
            ),
        )

        val (ccsToken, expiryMs) = exchangeForCcsToken(
            deviceId = deviceId,
            cciAccessToken = newCciAccess,
            nonCcsToken = newNonCcs,
            exchangeableToken = newExchangeable,
        )

        return StoredTokens(
            accessToken = ccsToken,
            refreshToken = newCciRefresh,
            tokenExpiryEpochMs = expiryMs,
            authFlow = AuthFlow.ONEAPP_CCI,
            cciAccessToken = newCciAccess,
            exchangeableToken = newExchangeable,
            exchangeableRefreshToken = newExchangeableRefresh,
            nonCcsToken = newNonCcs,
            nonCcsRefreshToken = newNonCcsRefresh,
            idToken = newIdToken,
        )
    }

    private fun exchangeLegacyAuthCode(authCode: String): StoredTokens {
        val basic = Base64.getEncoder().encodeToString(
            "$LEGACY_CLIENT_ID:$LEGACY_CLIENT_SECRET".toByteArray(StandardCharsets.UTF_8)
        )
        val body = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("redirect_uri", LEGACY_REDIRECT_URI)
            .add("code", authCode)
            .build()
        val request = Request.Builder()
            .url("$idpBaseUrl/auth/api/v2/user/oauth2/token")
            .header("Authorization", "Basic $basic")
            .post(body)
            .build()

        return executeLegacyTokenRequest(request, fallbackRefreshToken = null)
    }

    private fun refreshLegacyOAuthTokens(current: StoredTokens): StoredTokens {
        val basic = Base64.getEncoder().encodeToString(
            "$LEGACY_CLIENT_ID:$LEGACY_CLIENT_SECRET".toByteArray(StandardCharsets.UTF_8)
        )
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", current.refreshToken.orEmpty())
            .build()
        val request = Request.Builder()
            .url("$idpBaseUrl/auth/api/v2/user/oauth2/token")
            .header("Authorization", "Basic $basic")
            .post(body)
            .build()

        return executeLegacyTokenRequest(request, fallbackRefreshToken = current.refreshToken)
    }

    private fun executeLegacyTokenRequest(
        request: Request,
        fallbackRefreshToken: String?,
    ): StoredTokens {
        val json = httpClient.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = formatOAuthErrorDetail(raw)
                throw AuthenticationException("OAuth2 token request failed: HTTP ${resp.code}$detail.")
            }
            JSONObject(raw)
        }
        val accessToken = json.optString("access_token")
        val refreshToken = json.optString("refresh_token").ifBlank { fallbackRefreshToken.orEmpty() }
        if (accessToken.isBlank() || refreshToken.isBlank()) {
            throw AuthenticationException("OAuth2 token response missing access_token or refresh_token.")
        }
        val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(300L)
        val expiryMs = clock.instant().toEpochMilli() + expiresIn * 1000L
        return StoredTokens(
            accessToken = accessToken,
            refreshToken = refreshToken,
            tokenExpiryEpochMs = expiryMs,
            authFlow = AuthFlow.LEGACY_OAUTH,
        )
    }

    private fun formatOAuthErrorDetail(rawBody: String): String {
        val json = runCatching { JSONObject(rawBody) }.getOrNull()
        if (json == null) {
            val snippet = rawBody.trim().take(120)
            return if (snippet.isNotEmpty()) " ($snippet)" else ""
        }
        val err = json.optString("error")
            .ifBlank { json.optString("errCode") }
            .ifBlank { json.optString("resCode") }
            .trim()
        val desc = json.optString("error_description")
            .ifBlank { json.optString("errMsg") }
            .ifBlank { json.optString("resMsg") }
            .ifBlank { json.optString("message") }
            .trim()
        val combined = listOf(err, desc).filter { it.isNotEmpty() }.joinToString(": ")
        return if (combined.isNotEmpty()) " ($combined)" else ""
    }

    private fun parseRsaJwk(rawJson: String): Triple<String, BigInteger, BigInteger> {
        val root = JSONObject(rawJson)
        val jwk = root.optJSONObject("retValue") ?: root
        val kid = jwk.optString("kid")
        val nStr = jwk.getString("n")
        val eStr = jwk.getString("e")
        val decoder = Base64.getUrlDecoder()
        val modulus = BigInteger(1, decoder.decode(nStr))
        val exponent = BigInteger(1, decoder.decode(eStr))
        return Triple(kid, modulus, exponent)
    }

    private fun encryptPasswordHex(
        password: String,
        modulus: BigInteger,
        exponent: BigInteger,
    ): String {
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        val encrypted = cipher.doFinal(password.toByteArray(StandardCharsets.UTF_8))
        return encrypted.joinToString(separator = "") { "%02x".format(it) }
    }

    private fun extractJsonRedirect(rawBody: String): String? {
        if (!rawBody.trimStart().startsWith("{")) return null
        return runCatching {
            val obj = JSONObject(rawBody)
            obj.optString("redirectUrl")
                .ifBlank { obj.optString("redirect_uri") }
                .ifBlank { obj.optString("location") }
                .ifBlank { null }
        }.getOrNull()
    }

    private fun extractAuthCodeFromRedirect(location: String): String {
        val parsed = location.toHttpUrlOrNull()
        val code = parsed?.queryParameter("code")
        if (!code.isNullOrBlank()) {
            return code
        }
        val error = parsed?.queryParameter("error")
        if (!error.isNullOrBlank()) {
            val desc = parsed.queryParameter("error_description") ?: error
            throw AuthenticationException("Hyundai rejected sign-in: $desc")
        }
        if (location.contains("/web/v1/user/authorization")) {
            throw ConsentRequiredException()
        }
        if (location.contains("captcha", ignoreCase = true) || location.contains("abusing", ignoreCase = true)) {
            throw WafOrCaptchaRequiredException()
        }
        throw AuthenticationException("Sign-in redirect did not contain an authorization code.")
    }

    private fun isWafOrCaptcha(body: String, url: String): Boolean {
        val lower = body.lowercase()
        return lower.contains("abusing") ||
            lower.contains("g-recaptcha") ||
            lower.contains("hcaptcha") ||
            url.contains("/error?status=400")
    }

    private fun isFingerprintGateRejection(statusCode: Int, body: String): Boolean {
        if (statusCode !in 400..499) return false
        return runCatching {
            JSONObject(body).optInt("code", -1) in setOf(9035, 9036, 9037)
        }.getOrDefault(false)
    }

    private class InMemoryCookieJar : CookieJar {
        private val store = mutableMapOf<String, List<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val existing = store[url.host].orEmpty().associateBy { it.name }.toMutableMap()
            cookies.forEach { existing[it.name] = it }
            store[url.host] = existing.values.toList()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            store[url.host].orEmpty().filter { it.expiresAt >= System.currentTimeMillis() }
    }

    companion object {
        const val DEFAULT_IDP_HOST = "https://idpconnect-eu.hyundai.com"
        const val DEFAULT_CCI_HOST = "https://cci-api-eu.hyundai.com"
        const val DEFAULT_SPA_HOST = "https://prd.eu-ccapi.hyundai.com:8080"

        const val ONEAPP_REDIRECT_URI = "https://oneapp.hyundai.com/redirect"
        const val LEGACY_CLIENT_ID = StampGenerator.HYUNDAI_CCSP_SERVICE_ID
        val LEGACY_CLIENT_SECRET: String get() = com.custom.hyundai.BuildConfig.HYUNDAI_LEGACY_CLIENT_SECRET
        const val LEGACY_REDIRECT_URI = "$DEFAULT_SPA_HOST/api/v1/user/oauth2/token"

        const val MOZILLA_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Mobile Safari/537.36"
        const val SPA_OKHTTP_UA = "okhttp/3.14.9"

        const val REFRESH_MARGIN_MS = 120_000L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(RedactingLoggingInterceptor())
            .build()
    }
}
