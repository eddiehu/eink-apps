package com.epod.reader.backends.greader

import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.ReaderBackendProvider
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun createGReaderProvider(
    callFactory: Call.Factory,
    credentialsUpdater: AccountCredentialsUpdater,
): ReaderBackendProvider = createGReaderProviderInternal(
    callFactory = callFactory,
    credentialsUpdater = credentialsUpdater,
    rateLimitExecutor = RateLimitExecutor(),
)

internal fun createGReaderProviderInternal(
    callFactory: Call.Factory,
    credentialsUpdater: AccountCredentialsUpdater,
    rateLimitExecutor: RateLimitExecutor,
    nowMs: () -> Long = System::currentTimeMillis,
): ReaderBackendProvider {
    val apiClient = GReaderApiClient(
        callFactory = callFactory,
        credentialsUpdater = credentialsUpdater,
        rateLimitExecutor = rateLimitExecutor,
        nowMs = nowMs,
    )
    val backend = GReaderBackend(
        apiClient = apiClient,
        nowMs = nowMs,
    )

    val descriptor = BackendDescriptor(
        provider = ProviderType.GREADER,
        displayName = ProviderType.GREADER.displayName,
        supportedTabs = ProviderType.GREADER.supportedTabs,
        authSpec = AuthSpec.GReaderLogin(
            presets = GReaderPreset.entries,
            helperText = "Enter server URL, username, and API password",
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
            if (baseNormalized !is AuthSubmission.GReader) return baseNormalized
            val normalizedUrl = GReaderUrlNormalizer.normalizeUrlOrNull(
                preset = baseNormalized.preset,
                rawServerUrl = baseNormalized.serverUrl,
            ) ?: baseNormalized.serverUrl
            return baseNormalized.copy(serverUrl = normalizedUrl)
        }

        override suspend fun authenticate(input: AuthSubmission): AuthVerificationResult {
            val greader = when (val normalized = normalizeSubmission(input)) {
                is AuthSubmission.GReader -> normalized
                else -> return AuthVerificationResult.Failure("Google Reader requires server URL and credentials")
            }
            val urlValidation = GReaderUrlNormalizer.validateAndNormalize(
                preset = greader.preset,
                rawServerUrl = greader.serverUrl,
            )
            val baseUrl = when (urlValidation) {
                is GReaderUrlNormalizer.Result.Valid -> urlValidation.normalizedUrl
                is GReaderUrlNormalizer.Result.Invalid -> {
                    return AuthVerificationResult.Failure(urlValidation.message, isUnauthorized = false)
                }
            }
            val cleanUser = greader.username.trim()
            if (cleanUser.isEmpty() || greader.password.isEmpty()) {
                return AuthVerificationResult.Failure("Enter server URL, username, and password.", isUnauthorized = false)
            }

            return try {
                val authToken = apiClient.clientLogin(
                    baseUrl = baseUrl,
                    username = cleanUser,
                    password = greader.password,
                    attachLocalProbeTag = true,
                )
                val host = baseUrl.toHttpUrlOrNull()?.host
                AuthVerificationResult.Success(
                    displayLabel = cleanUser,
                    serverHost = host,
                    credentials = AuthCredentials.GReaderAuth(
                        preset = greader.preset,
                        serverBaseUrl = baseUrl,
                        username = cleanUser,
                        password = greader.password,
                        authToken = authToken,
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
