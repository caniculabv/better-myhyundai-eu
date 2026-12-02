package com.custom.hyundai

import com.custom.hyundai.data.auth.AuthFlow
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.auth.EuOAuthManager
import com.custom.hyundai.data.auth.StoredTokens
import com.custom.hyundai.domain.WafOrCaptchaRequiredException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher

class EuOAuthManagerTest {

    private lateinit var server: MockWebServer
    private lateinit var credentialStore: CredentialStore
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-01T19:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        credentialStore = CredentialStore(InMemoryKeyValueStore())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `concurrent refresh_token rotation executes single refresh under mutex`() = runTest {
        val refreshCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/auth/api/v2/user/oauth2/token" -> {
                        val callNum = refreshCount.incrementAndGet()
                        Thread.sleep(60) // Force concurrent waiters onto the Mutex
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """
                                {
                                  "access_token": "rotated-access-$callNum",
                                  "refresh_token": "rotated-refresh-$callNum",
                                  "expires_in": 3600
                                }
                                """.trimIndent()
                            )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        credentialStore.setDeviceId("device-uuid-1")
        credentialStore.saveTokensAtomically(
            StoredTokens(
                accessToken = "expired-access",
                refreshToken = "single-use-refresh-0",
                tokenExpiryEpochMs = fixedClock.instant().toEpochMilli() + 30_000L, // inside 120s margin
                authFlow = AuthFlow.LEGACY_OAUTH,
            )
        )

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(
            credentialStore = credentialStore,
            baseHttpClient = OkHttpClient(),
            idpBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            spaBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val results = (1..12).map {
            async { oauth.getValidAccessToken() }
        }.awaitAll()

        assertEquals(1, refreshCount.get())
        assertTrue(results.all { it == "rotated-access-1" })
        val persisted = credentialStore.getTokens()
        assertEquals("rotated-access-1", persisted.accessToken)
        assertEquals("rotated-refresh-1", persisted.refreshToken)
    }

    @Test
    fun `headless RSA signin encrypts password with JWK and exchanges tokens`() = runTest {
        val keyGen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pair = keyGen.generateKeyPair()
        val pub = pair.public as RSAPublicKey
        val priv = pair.private as RSAPrivateKey
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val nB64 = encoder.encodeToString(pub.modulus.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
        val eB64 = encoder.encodeToString(pub.publicExponent.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())

        var decryptedPassword: String? = null

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v1/spa/notifications/register") ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retCode":"S","resCode":"0000","resMsg":{"deviceId":"reg-device-1"}}""")

                    path.startsWith("/auth/api/v2/user/oauth2/authorize") ->
                        MockResponse().setResponseCode(200)
                            .addHeader("Set-Cookie", "JSESSIONID=abc123; Path=/")
                            .setBody("<html><body>Login</body></html>")

                    path.startsWith("/auth/api/v1/accounts/certs") ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"retValue":{"kid":"k1","n":"$nB64","e":"$eB64"}}""")

                    path.startsWith("/auth/account/signin") -> {
                        val form = request.body.readUtf8()
                        val params = form.split("&").associate { kv ->
                            val idx = kv.indexOf('=')
                            val k = URLDecoder.decode(kv.substring(0, idx), StandardCharsets.UTF_8.name())
                            val v = URLDecoder.decode(kv.substring(idx + 1), StandardCharsets.UTF_8.name())
                            k to v
                        }
                        val hexCipher = params["password"].orEmpty()
                        val cipherBytes = hexCipher.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                        cipher.init(Cipher.DECRYPT_MODE, priv)
                        decryptedPassword = String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)

                        MockResponse().setResponseCode(302)
                            .addHeader("Location", "https://oneapp.hyundai.com/redirect?code=auth-code-99")
                    }

                    path.startsWith("/auth/v1/token-exchange") ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"accessToken":"ccs-jwt-token","expiresTime":3600}""")

                    path.startsWith("/auth/v1/token") ->
                        MockResponse().setResponseCode(200)
                            .setBody(
                                """
                                {
                                  "accessToken": "cci-access",
                                  "refreshToken": "cci-refresh",
                                  "nonCcsToken": "non-ccs",
                                  "nonCcsRefreshToken": "non-ccs-refresh",
                                  "exchangeableAccessToken": "ex-access",
                                  "exchangeableRefreshToken": "ex-refresh",
                                  "idToken": "id-tok"
                                }
                                """.trimIndent()
                            )

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(
            credentialStore = credentialStore,
            baseHttpClient = OkHttpClient(),
            idpBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            spaBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val tokens = oauth.loginWithPassword("driver@example.com", "MySecretPass!1")
        assertEquals("MySecretPass!1", decryptedPassword)
        assertEquals("ccs-jwt-token", tokens.accessToken)
        assertEquals("cci-refresh", tokens.refreshToken)
        assertEquals("reg-device-1", credentialStore.getDeviceId())
        assertEquals(AuthFlow.ONEAPP_CCI, tokens.authFlow)
    }

    @Test(expected = WafOrCaptchaRequiredException::class)
    fun `WAF 403 on authorize triggers WafOrCaptchaRequiredException for WebView fallback`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.path.orEmpty().startsWith("/api/v1/spa/notifications/register") ->
                        MockResponse().setResponseCode(200).setBody("""{"resMsg":{"deviceId":"dev-1"}}""")
                    request.path.orEmpty().startsWith("/auth/api/v2/user/oauth2/authorize") ->
                        MockResponse().setResponseCode(403).setBody("Abusing request blocked")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(
            credentialStore = credentialStore,
            baseHttpClient = OkHttpClient(),
            idpBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            spaBaseUrl = baseUrl,
            clock = fixedClock,
        )
        oauth.loginWithPassword("driver@example.com", "pw")
    }

    @Test
    fun `WebView legacy auth code exchange saves tokens`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.path.orEmpty().startsWith("/api/v1/spa/notifications/register") ->
                        MockResponse().setResponseCode(200).setBody("""{"resMsg":{"deviceId":"dev-wv"}}""")
                    request.path == "/auth/api/v2/user/oauth2/token" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"access_token":"wv-access","refresh_token":"wv-refresh","expires_in":7200}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(
            credentialStore = credentialStore,
            baseHttpClient = OkHttpClient(),
            idpBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            spaBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val tokens = oauth.completeWebViewLogin("webview-code-123", isLegacyOAuth = true)
        assertEquals("wv-access", tokens.accessToken)
        assertEquals("wv-refresh", tokens.refreshToken)
        assertEquals(AuthFlow.LEGACY_OAUTH, tokens.authFlow)
    }

    @Test
    fun `importRefreshToken exchanges external refresh token immediately`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.path.orEmpty().startsWith("/api/v1/spa/notifications/register") ->
                        MockResponse().setResponseCode(200).setBody("""{"resMsg":{"deviceId":"dev-imp"}}""")
                    request.path == "/auth/api/v2/user/oauth2/token" ->
                        MockResponse().setResponseCode(200)
                            .setBody("""{"access_token":"imp-access","refresh_token":"imp-refresh-rotated","expires_in":3600}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val oauth = EuOAuthManager(
            credentialStore = credentialStore,
            baseHttpClient = OkHttpClient(),
            idpBaseUrl = baseUrl,
            cciBaseUrl = baseUrl,
            spaBaseUrl = baseUrl,
            clock = fixedClock,
        )

        val tokens = oauth.importRefreshToken("external-refresh-token-1")
        assertEquals("imp-access", tokens.accessToken)
        assertEquals("imp-refresh-rotated", tokens.refreshToken)
        assertEquals("imp-refresh-rotated", credentialStore.getTokens().refreshToken)
    }
}
