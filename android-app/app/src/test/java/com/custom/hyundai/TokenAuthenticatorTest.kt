package com.custom.hyundai

import com.custom.hyundai.data.auth.AuthFlow
import com.custom.hyundai.data.auth.CredentialStore
import com.custom.hyundai.data.auth.EuOAuthManager
import com.custom.hyundai.data.auth.StoredTokens
import com.custom.hyundai.data.remote.TokenAuthenticator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

class TokenAuthenticatorTest {

    private lateinit var server: MockWebServer
    private lateinit var credentialStore: CredentialStore
    private val fixedClock = Clock.fixed(Instant.parse("2026-12-01T19:00:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        credentialStore = CredentialStore(InMemoryKeyValueStore())
        credentialStore.setDeviceId("device-uuid-1")
        credentialStore.saveTokensAtomically(
            StoredTokens(
                accessToken = "stale-access-token",
                refreshToken = "refresh-token-1",
                tokenExpiryEpochMs = fixedClock.instant().plusSeconds(3600).toEpochMilli(),
                authFlow = AuthFlow.LEGACY_OAUTH,
            )
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `HTTP 401 triggers single token refresh and retries with rotated Bearer token`() {
        val refreshCalls = AtomicInteger(0)
        val statusCalls = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/auth/api/v2/user/oauth2/token" -> {
                        refreshCalls.incrementAndGet()
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"access_token":"fresh-access-token","refresh_token":"refresh-token-2","expires_in":3600}""")
                    }
                    "/api/v1/spa/vehicles" -> {
                        statusCalls.incrementAndGet()
                        val auth = request.getHeader("Authorization")
                        if (auth == "Bearer fresh-access-token") {
                            MockResponse().setResponseCode(200).setBody("""{"retCode":"S","resMsg":{"vehicles":[]}}""")
                        } else {
                            MockResponse().setResponseCode(401).setBody("""{"retCode":"F","resCode":"401"}""")
                        }
                    }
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
        val authenticator = TokenAuthenticator(oauth)
        val client = OkHttpClient.Builder()
            .addInterceptor(authenticator)
            .authenticator(authenticator)
            .build()

        val req = Request.Builder().url("$baseUrl/api/v1/spa/vehicles").get().build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
        }

        assertEquals(1, refreshCalls.get())
        assertEquals(2, statusCalls.get())
        assertEquals("fresh-access-token", credentialStore.getTokens().accessToken)
        assertEquals("refresh-token-2", credentialStore.getTokens().refreshToken)
    }

    @Test
    fun `persistent 401 stops retrying after max attempts`() {
        val refreshCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/auth/api/v2/user/oauth2/token" -> {
                        val n = refreshCalls.incrementAndGet()
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"access_token":"bad-token-$n","refresh_token":"r-$n","expires_in":3600}""")
                    }
                    else -> MockResponse().setResponseCode(401)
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
        val authenticator = TokenAuthenticator(oauth)
        val client = OkHttpClient.Builder()
            .addInterceptor(authenticator)
            .authenticator(authenticator)
            .build()

        val req = Request.Builder().url("$baseUrl/api/v1/spa/vehicles").get().build()
        client.newCall(req).execute().use { resp ->
            assertEquals(401, resp.code)
        }
        assertEquals(1, refreshCalls.get())
    }
}
