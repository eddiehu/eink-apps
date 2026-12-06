package com.epod.podcasts.api

import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

fun interface TokenRefresher {
    fun refreshTokensBlocking(refreshToken: String): LoginTokenResponse
}

internal data class AuthRequestSessionTag(
    val userUuid: String,
    val sessionEpoch: Long,
)

class BearerAuthInterceptor(
    private val authStore: AuthStore,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (original.header(HEADER_SKIP_AUTH) != null) {
            val cleaned = original.newBuilder().removeHeader(HEADER_SKIP_AUTH).build()
            return chain.proceed(cleaned)
        }

        if (original.header(HEADER_AUTHORIZATION) != null) {
            return chain.proceed(original)
        }

        val (session, epoch) = authStore.currentSessionWithEpoch()
        val token = session?.accessToken
        val request = if (session != null && !token.isNullOrBlank()) {
            original.newBuilder()
                .header(HEADER_AUTHORIZATION, "Bearer $token")
                .tag(AuthRequestSessionTag::class.java, AuthRequestSessionTag(session.uuid, epoch))
                .build()
        } else {
            original
        }
        return chain.proceed(request)
    }

    companion object {
        const val HEADER_AUTHORIZATION = "Authorization"
        const val HEADER_SKIP_AUTH = "X-Skip-Auth"
    }
}

class TokenRefreshAuthenticator(
    private val authStore: AuthStore,
    private val tokenRefresher: TokenRefresher,
) : Authenticator {
    private val refreshLock = Any()

    override fun authenticate(route: Route?, response: Response): Request? {
        if (response.request.header(BearerAuthInterceptor.HEADER_SKIP_AUTH) != null) {
            return null
        }
        if (responseCount(response) >= 2) {
            return null
        }

        val failedRequestToken = response.request
            .header(BearerAuthInterceptor.HEADER_AUTHORIZATION)
            ?.removePrefix("Bearer ")
            ?.trim()
        val requestSessionTag = response.request.tag(AuthRequestSessionTag::class.java)

        synchronized(refreshLock) {
            val (currentSession, currentEpoch) = authStore.currentSessionWithEpoch()
            if (currentSession == null) return null

            if (requestSessionTag != null) {
                val epochMismatch = requestSessionTag.sessionEpoch != currentEpoch
                val userMismatch = requestSessionTag.userUuid.isNotBlank() &&
                    currentSession.uuid.isNotBlank() &&
                    requestSessionTag.userUuid != currentSession.uuid
                if (epochMismatch || userMismatch) {
                    return null
                }
            }

            // Another concurrent request in the same session already refreshed the access token; reuse it.
            if (!failedRequestToken.isNullOrBlank() && currentSession.accessToken != failedRequestToken) {
                return response.request.newBuilder()
                    .header(BearerAuthInterceptor.HEADER_AUTHORIZATION, "Bearer ${currentSession.accessToken}")
                    .build()
            }

            val refreshSnapshot = currentSession
            val refreshEpoch = currentEpoch
            return try {
                val refreshed = tokenRefresher.refreshTokensBlocking(refreshSnapshot.refreshToken)
                val updated = authStore.updateRefreshedSession(
                    expectedEpoch = refreshEpoch,
                    session = AuthSession(
                        accessToken = refreshed.accessToken,
                        refreshToken = refreshed.refreshToken.ifBlank { refreshSnapshot.refreshToken },
                        email = refreshed.email.ifBlank { refreshSnapshot.email },
                        uuid = refreshed.uuid.ifBlank { refreshSnapshot.uuid },
                    ),
                )
                if (!updated) {
                    return null
                }
                response.request.newBuilder()
                    .header(BearerAuthInterceptor.HEADER_AUTHORIZATION, "Bearer ${refreshed.accessToken}")
                    .build()
            } catch (e: PocketCastsApiException) {
                if (e.statusCode in PERMANENT_AUTH_FAILURE_CODES &&
                    authStore.currentSession?.refreshToken == refreshSnapshot.refreshToken
                ) {
                    // Refresh token expired/revoked -> sign out cleanly only if still on same session epoch
                    authStore.clearIfEpochMatches(refreshEpoch)
                }
                null
            } catch (_: Exception) {
                // Transient network error (e.g. Mudita Offline+ toggle) -> keep stored refresh token intact
                null
            }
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
        private val PERMANENT_AUTH_FAILURE_CODES = setOf(400, 401, 403)
    }
}
