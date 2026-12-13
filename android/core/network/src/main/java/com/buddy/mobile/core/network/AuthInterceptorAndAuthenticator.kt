package com.buddy.mobile.core.network

import com.buddy.mobile.core.security.AuthTokens
import com.buddy.mobile.core.security.TokenVault
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * Attaches the short-lived Bearer access token to authenticated Buddy Cloud requests.
 */
class BuddyAuthInterceptor(
    private val tokenVault: TokenVault
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val path = original.url.encodedPath
        if (isPublicAuthEndpoint(path)) {
            return chain.proceed(original)
        }
        val token = tokenVault.getAccessToken()
        if (token.isNullOrBlank() || original.header("Authorization") != null) {
            return chain.proceed(original)
        }
        val authed = original.newBuilder()
            .header("Authorization", "Bearer $token")
            .build()
        return chain.proceed(authed)
    }

    private fun isPublicAuthEndpoint(path: String): Boolean =
        path.endsWith("/api/v1/auth/login") ||
            path.endsWith("/api/v1/auth/register") ||
            path.endsWith("/api/v1/auth/refresh")
}

/**
 * Single-flight OkHttp [Authenticator] that rotates the refresh token on HTTP 401
 * and retries the failed request once with the newly issued access token.
 */
class BuddyTokenAuthenticator(
    private val tokenVault: TokenVault,
    private val refreshTokenCall: (String) -> AuthTokens?
) : Authenticator {

    private val lock = Any()

    override fun authenticate(route: Route?, response: Response): Request? {
        if (responseCount(response) >= MAX_AUTH_RETRIES) {
            return null
        }
        val failedAuthHeader = response.request.header("Authorization")
        val failedBearer = failedAuthHeader?.removePrefix("Bearer ")?.trim()

        synchronized(lock) {
            // Check if another concurrent request already rotated the tokens.
            val currentAccess = tokenVault.getAccessToken()
            if (!currentAccess.isNullOrBlank() && currentAccess != failedBearer) {
                return response.request.newBuilder()
                    .header("Authorization", "Bearer $currentAccess")
                    .build()
            }

            val refreshToken = tokenVault.getRefreshToken()
            if (refreshToken.isNullOrBlank()) {
                return null
            }

            val newTokens = refreshTokenCall(refreshToken)
            if (newTokens == null) {
                tokenVault.clearAuthSession()
                return null
            }

            tokenVault.saveAuthTokens(newTokens)
            return response.request.newBuilder()
                .header("Authorization", "Bearer ${newTokens.accessToken}")
                .build()
        }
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
