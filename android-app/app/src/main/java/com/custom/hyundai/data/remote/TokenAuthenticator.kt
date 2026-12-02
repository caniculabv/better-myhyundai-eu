package com.custom.hyundai.data.remote

import com.custom.hyundai.data.auth.EuOAuthManager
import kotlinx.coroutines.runBlocking
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * OkHttp [Interceptor] + [Authenticator] that:
 * 1. Ensures outgoing telematics requests carry a valid `Authorization: Bearer <token>` header.
 * 2. On HTTP 401, executes a single-flight Mutex-guarded refresh via [EuOAuthManager.getValidAccessToken]
 *    and retries the request once (preventing concurrent refresh race conditions and infinite loops).
 *
 * Note: Do NOT attach this to [EuOAuthManager]'s own auth HTTP client so OAuth/refresh
 * endpoints never recursively invoke this authenticator.
 */
class TokenAuthenticator(
    private val oAuthManager: EuOAuthManager,
) : Interceptor, Authenticator {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (original.header("Authorization") != null) {
            return chain.proceed(original)
        }
        val token = runCatching {
            runBlocking { oAuthManager.getValidAccessToken() }
        }.getOrNull() ?: return chain.proceed(original)

        val cleanToken = token.removePrefix("Bearer ").trim()
        val authorized = original.newBuilder()
            .header("Authorization", "Bearer $cleanToken")
            .build()
        return chain.proceed(authorized)
    }

    override fun authenticate(route: Route?, response: Response): Request? {
        // Guard against infinite 401 retry loops
        if (responseCount(response) >= MAX_AUTH_RETRIES) {
            return null
        }

        val failedToken = response.request.header("Authorization")
            ?.removePrefix("Bearer ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val freshToken = runCatching {
            runBlocking {
                oAuthManager.getValidAccessToken(
                    forceRefresh = true,
                    failedToken = failedToken,
                )
            }
        }.getOrNull() ?: return null

        val cleanFresh = freshToken.removePrefix("Bearer ").trim()
        if (cleanFresh == failedToken) {
            return null
        }

        return response.request.newBuilder()
            .header("Authorization", "Bearer $cleanFresh")
            .build()
    }

    private fun responseCount(response: Response): Int {
        var count = 1
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }

    companion object {
        private const val MAX_AUTH_RETRIES = 2
    }
}
