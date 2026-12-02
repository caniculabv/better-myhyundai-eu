package com.custom.hyundai

import com.custom.hyundai.data.remote.RedactingLoggingInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RedactingLoggingInterceptorTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `debug logs mask Authorization, Ccsp-Control-Token, Stamp, pin, and vin`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "SESSION=super-secret-cookie")
                .setBody("""{"retCode":"S"}""")
        )

        val logs = mutableListOf<String>()
        val interceptor = RedactingLoggingInterceptor(
            isDebugEnabled = true,
            logger = { line -> logs += line },
        )
        val client = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()

        val jsonBody = """{"pin":"9876","vin":"TMAJ3812345678901","action":"open"}"""
            .toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url(server.url("/api/v2/spa/vehicles/v1/control/door?code=secret-auth-code"))
            .header("Authorization", "Bearer top-secret-jwt")
            .header("Ccsp-Control-Token", "Bearer secret-control-token")
            .header("Stamp", "secret-stamp-sig")
            .header("X-Custom-Safe", "visible-header")
            .post(jsonBody)
            .build()

        client.newCall(req).execute().close()

        val joined = logs.joinToString("\n")
        assertFalse(joined.contains("top-secret-jwt"))
        assertFalse(joined.contains("secret-control-token"))
        assertFalse(joined.contains("secret-stamp-sig"))
        assertFalse(joined.contains("super-secret-cookie"))
        assertFalse(joined.contains("9876"))
        assertFalse(joined.contains("TMAJ3812345678901"))
        assertFalse(joined.contains("secret-auth-code"))

        assertTrue(joined.contains("Authorization: [REDACTED]"))
        assertTrue(joined.contains("Ccsp-Control-Token: [REDACTED]"))
        assertTrue(joined.contains("Stamp: [REDACTED]"))
        assertTrue(joined.contains("X-Custom-Safe: visible-header"))
        assertTrue(joined.contains("\"pin\":\"[REDACTED]\""))
        assertTrue(joined.contains("\"vin\":\"[REDACTED]\""))
        assertTrue(joined.contains("code=[REDACTED]"))
    }

    @Test
    fun `release mode emits zero HTTP logs`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val logs = mutableListOf<String>()
        val interceptor = RedactingLoggingInterceptor(
            isDebugEnabled = false,
            logger = { line -> logs += line },
        )
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val req = Request.Builder()
            .url(server.url("/api/v1/spa/vehicles"))
            .header("Authorization", "Bearer top-secret-jwt")
            .get()
            .build()

        client.newCall(req).execute().close()
        assertTrue(logs.isEmpty())
    }
}
