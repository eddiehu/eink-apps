package com.epod.reader.backends.feedbin

import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.LaterBackend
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
import okhttp3.HttpUrl.Companion.toHttpUrl

fun createFeedbinProvider(
    callFactory: Call.Factory,
    accountExtrasStore: AccountExtrasReader,
    baseUrl: String = FeedbinApiClient.DEFAULT_BASE_URL,
): ReaderBackendProvider = createFeedbinProviderInternal(
    callFactory = callFactory,
    accountExtrasStore = accountExtrasStore,
    rateLimitExecutor = RateLimitExecutor(),
    baseUrl = baseUrl,
)

internal fun createFeedbinProviderInternal(
    callFactory: Call.Factory,
    accountExtrasStore: AccountExtrasReader,
    rateLimitExecutor: RateLimitExecutor,
    baseUrl: String = FeedbinApiClient.DEFAULT_BASE_URL,
    nowMs: () -> Long = System::currentTimeMillis,
): ReaderBackendProvider {
    val cleanBaseUrl = baseUrl.trimEnd('/')
    val host = cleanBaseUrl.toHttpUrl().host
    val apiClient = FeedbinApiClient(
        callFactory = callFactory,
        baseUrl = cleanBaseUrl,
        rateLimitExecutor = rateLimitExecutor,
    )
    val backend = FeedbinBackend(
        apiClient = apiClient,
        accountExtrasStore = accountExtrasStore,
        nowMs = nowMs,
    )

    val descriptor = BackendDescriptor(
        provider = ProviderType.FEEDBIN,
        displayName = ProviderType.FEEDBIN.displayName,
        supportedTabs = ProviderType.FEEDBIN.supportedTabs,
        authSpec = AuthSpec.BasicAuth(
            usernameLabel = "EMAIL",
            passwordLabel = "PASSWORD",
            helperText = "Authenticates via HTTPS with api.feedbin.com",
        ),
        capabilitiesByTab = mapOf(
            TabSlot.FEED to backend.feedCapabilities(),
            TabSlot.LATER to backend.laterCapabilities(),
        ),
    )

    val feedAdapter = backend.asFeedBackend()
    val laterAdapter = backend.asLaterBackend()

    return object : ReaderBackendProvider {
        override val descriptor: BackendDescriptor = descriptor

        override suspend fun authenticate(input: AuthSubmission): AuthVerificationResult {
            val basic = when (val normalized = normalizeSubmission(input)) {
                is AuthSubmission.Basic -> normalized
                else -> return AuthVerificationResult.Failure("Feedbin requires an email and password")
            }
            if (basic.email.isBlank() || basic.password.isEmpty()) {
                return AuthVerificationResult.Failure("Enter your Feedbin email and password.")
            }
            return try {
                val valid = apiClient.verifyCredentials(basic.email, basic.password)
                if (valid) {
                    AuthVerificationResult.Success(
                        displayLabel = basic.email,
                        serverHost = host,
                        credentials = AuthCredentials.FeedbinBasic(
                            email = basic.email,
                            password = basic.password,
                        ),
                    )
                } else {
                    AuthVerificationResult.Failure(
                        message = "Invalid Feedbin email or password",
                        isUnauthorized = true,
                    )
                }
            } catch (err: BackendException.Unauthorized) {
                AuthVerificationResult.Failure(err.message, isUnauthorized = true)
            } catch (err: BackendException) {
                AuthVerificationResult.Failure(err.message, isUnauthorized = false)
            }
        }

        override fun feedBackend(): FeedBackend = feedAdapter

        override fun laterBackend(): LaterBackend = laterAdapter
    }
}
