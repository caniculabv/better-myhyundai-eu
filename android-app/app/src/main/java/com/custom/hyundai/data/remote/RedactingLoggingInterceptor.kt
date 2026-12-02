package com.custom.hyundai.data.remote

import android.util.Log
import com.custom.hyundai.BuildConfig
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.RequestBody
import okhttp3.Response
import okio.Buffer

/**
 * OkHttp interceptor that masks sensitive headers (`Authorization`, `Ccsp-Control-Token`,
 * `Stamp`, `X-Fingerprint`, cookies) and body/query secrets (`pin`, `vin`, `password`,
 * `access_token`, `refresh_token`) in debug logs and suppresses all HTTP logging in release builds.
 */
class RedactingLoggingInterceptor(
    private val isDebugEnabled: Boolean = BuildConfig.DEBUG,
    private val logger: (String) -> Unit = { msg -> Log.d("EuHttp", msg) },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!isDebugEnabled) {
            return chain.proceed(request)
        }

        val startMs = System.currentTimeMillis()
        val safeUrl = redactUrl(request.url.toString())
        logger("--> ${request.method} $safeUrl")
        logHeaders("-->", request.headers)
        request.body?.let { body ->
            readSafeBody(body)?.let { raw ->
                logger("--> body: ${redactBody(raw)}")
            }
        }

        val response = chain.proceed(request)
        val elapsedMs = System.currentTimeMillis() - startMs
        logger("<-- ${response.code} ${request.method} $safeUrl (${elapsedMs}ms)")
        logHeaders("<--", response.headers)
        return response
    }

    private fun logHeaders(prefix: String, headers: Headers) {
        for (i in 0 until headers.size) {
            val name = headers.name(i)
            val value = if (name.lowercase() in SENSITIVE_HEADERS) {
                REDACTED
            } else {
                headers.value(i)
            }
            logger("$prefix $name: $value")
        }
    }

    private fun readSafeBody(body: RequestBody): String? {
        if (body.isDuplex() || body.isOneShot()) return null
        return runCatching {
            val buffer = Buffer()
            body.writeTo(buffer)
            buffer.readUtf8()
        }.getOrNull()
    }

    internal fun redactUrl(url: String): String =
        url.replace(QUERY_SECRET_REGEX, "$1=$REDACTED")

    internal fun redactBody(raw: String): String =
        raw
            .replace(JSON_SECRET_REGEX, "\"$1\":\"$REDACTED\"")
            .replace(FORM_SECRET_REGEX) { match ->
                val prefix = if (match.value.startsWith("&")) "&" else ""
                "$prefix${match.groupValues[1]}=$REDACTED"
            }

    companion object {
        const val REDACTED = "[REDACTED]"

        val SENSITIVE_HEADERS = setOf(
            "authorization",
            "authorizationccsp",
            "ccsp-control-token",
            "authentication",
            "exchangeable-token",
            "non-ccs-token",
            "stamp",
            "x-stamp",
            "x-fingerprint",
            "cookie",
            "set-cookie",
        )

        private val QUERY_SECRET_REGEX = Regex(
            "(?i)\\b(code|access_token|refresh_token|pin|password|vin)=[^&\\s]+"
        )

        private val JSON_SECRET_REGEX = Regex(
            "(?i)\"(pin|password|vin|access_token|refresh_token|accessToken|refreshToken|controlToken)\"\\s*:\\s*\"[^\"]*\""
        )

        private val FORM_SECRET_REGEX = Regex(
            "(?i)(?:^|&)(pin|password|vin|access_token|refresh_token|code)=([^&\\s]+)"
        )
    }
}
