package com.epod.reader.backends.miniflux

import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.ReaderBackendProvider
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun createMinifluxProvider(
    callFactory: Call.Factory,
    accountExtrasStore: AccountExtrasReader,
): ReaderBackendProvider = createMinifluxProviderInternal(
    callFactory = callFactory,
    accountExtrasStore = accountExtrasStore,
    rateLimitExecutor = RateLimitExecutor(),
)

internal fun createMinifluxProviderInternal(
    callFactory: Call.Factory,
    accountExtrasStore: AccountExtrasReader,
    rateLimitExecutor: RateLimitExecutor,
    nowMs: () -> Long = System::currentTimeMillis,
): ReaderBackendProvider {
    val apiClient = MinifluxApiClient(
        callFactory = callFactory,
        rateLimitExecutor = rateLimitExecutor,
    )
    val backend = MinifluxBackend(
        apiClient = apiClient,
        accountExtrasStore = accountExtrasStore,
        nowMs = nowMs,
    )

    val descriptor = BackendDescriptor(
        provider = ProviderType.MINIFLUX,
        displayName = ProviderType.MINIFLUX.displayName,
        supportedTabs = ProviderType.MINIFLUX.supportedTabs,
        authSpec = AuthSpec.ServerTokenAuth(
            defaultServerUrl = MinifluxUrlNormalizer.DEFAULT_HOSTED_URL,
            serverLabel = "SERVER URL",
            tokenLabel = "API KEY",
            helperText = "Create an API key in Miniflux: Settings \u2192 API Keys",
            allowPasteButton = true,
        ),
        capabilitiesByTab = mapOf(
            TabSlot.FEED to backend.feedCapabilities(),
        ),
    )

    val feedAdapter = backend.asFeedBackend()

    return object : ReaderBackendProvider {
        override val descriptor: BackendDescriptor = descriptor

        override fun normalizeSubmission(input: AuthSubmission): AuthSubmission {
            val baseNormalized = input.normalized()
            if (baseNormalized !is AuthSubmission.ServerToken) return baseNormalized
            val normalizedUrl = MinifluxUrlNormalizer.normalizeUrlOrNull(baseNormalized.serverUrl)
                ?: baseNormalized.serverUrl
            return baseNormalized.copy(serverUrl = normalizedUrl)
        }

        override suspend fun authenticate(input: AuthSubmission): AuthVerificationResult {
            val serverToken = when (val normalized = normalizeSubmission(input)) {
                is AuthSubmission.ServerToken -> normalized
                else -> return AuthVerificationResult.Failure("Miniflux requires a server URL and API key.")
            }
            val urlValidation = MinifluxUrlNormalizer.validateAndNormalize(serverToken.serverUrl)
            val baseUrl = when (urlValidation) {
                is MinifluxUrlNormalizer.Result.Valid -> urlValidation.normalizedUrl
                is MinifluxUrlNormalizer.Result.Invalid -> {
                    return AuthVerificationResult.Failure(urlValidation.message, isUnauthorized = false)
                }
            }
            val cleanToken = serverToken.rawToken
            if (cleanToken.isBlank()) {
                return AuthVerificationResult.Failure("Enter a server URL and API key.", isUnauthorized = false)
            }

            return try {
                val user = apiClient.verifyCredentials(
                    baseUrl = baseUrl,
                    apiToken = cleanToken,
                    attachLocalProbeTag = true,
                )
                val host = baseUrl.toHttpUrlOrNull()?.host
                val cleanUsername = user.username.trim()
                val displayLabel = cleanUsername.ifBlank { host ?: ProviderType.MINIFLUX.displayName }
                AuthVerificationResult.Success(
                    displayLabel = displayLabel,
                    serverHost = host,
                    credentials = AuthCredentials.MinifluxAuth(
                        serverBaseUrl = baseUrl,
                        username = cleanUsername,
                        apiToken = cleanToken,
                    ),
                )
            } catch (err: BackendException.Unauthorized) {
                AuthVerificationResult.Failure(err.message, isUnauthorized = true)
            } catch (err: BackendException) {
                AuthVerificationResult.Failure(err.message, isUnauthorized = false)
            }
        }

        override fun feedBackend(): FeedBackend = feedAdapter
    }
}
