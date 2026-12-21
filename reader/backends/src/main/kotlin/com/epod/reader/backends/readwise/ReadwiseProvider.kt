package com.epod.reader.backends.readwise

import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.BooksBackend
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.LaterBackend
import com.epod.reader.backends.api.ReaderBackendProvider
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.RateLimitExecutor
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl

fun createReadwiseProvider(
    callFactory: Call.Factory,
    deviceModel: String? = null,
    deviceVendor: String? = null,
    baseUrl: String = ReadwiseReaderApiClient.DEFAULT_BASE_URL,
    mcpUrl: String = ReadwiseMcpClient.DEFAULT_MCP_ENDPOINT,
    accountExtrasStore: AccountExtrasReader? = null,
): ReaderBackendProvider = createReadwiseProviderInternal(
    callFactory = callFactory,
    rateLimitExecutor = RateLimitExecutor(),
    deviceModel = deviceModel,
    deviceVendor = deviceVendor,
    baseUrl = baseUrl,
    mcpUrl = mcpUrl,
    accountExtrasStore = accountExtrasStore,
)

internal fun createReadwiseProviderInternal(
    callFactory: Call.Factory,
    rateLimitExecutor: RateLimitExecutor,
    deviceModel: String? = null,
    deviceVendor: String? = null,
    baseUrl: String = ReadwiseReaderApiClient.DEFAULT_BASE_URL,
    mcpUrl: String = ReadwiseMcpClient.DEFAULT_MCP_ENDPOINT,
    accountExtrasStore: AccountExtrasReader? = null,
    nowMs: () -> Long = System::currentTimeMillis,
): ReaderBackendProvider {
    val cleanBaseUrl = baseUrl.trimEnd('/')
    val cleanMcpUrl = mcpUrl.trimEnd('/')
    val apiClient = ReadwiseReaderApiClient(
        callFactory = callFactory,
        baseUrl = cleanBaseUrl,
        rateLimitExecutor = rateLimitExecutor,
    )
    val mcpClient = ReadwiseMcpClient(
        callFactory = callFactory,
        endpointUrl = cleanMcpUrl,
        rateLimitExecutor = rateLimitExecutor,
        deviceModel = deviceModel,
        deviceVendor = deviceVendor,
    )
    val backend = ReadwiseBackend(
        apiClient = apiClient,
        mcpClient = mcpClient,
        accountExtrasStore = accountExtrasStore,
        nowMs = nowMs,
    )
    val host = cleanBaseUrl.toHttpUrl().host

    val descriptor = BackendDescriptor(
        provider = ProviderType.READWISE,
        displayName = ProviderType.READWISE.displayName,
        supportedTabs = ProviderType.READWISE.supportedTabs,
        authSpec = AuthSpec.TokenAuth(
            tokenLabel = "ACCESS TOKEN",
            helperText = "Get your token at readwise.io/access_token",
            allowPasteButton = true,
        ),
        capabilitiesByTab = mapOf(
            TabSlot.FEED to backend.feedCapabilities(),
            TabSlot.LATER to backend.laterCapabilities(),
            TabSlot.BOOKS to backend.booksCapabilities(),
        ),
    )

    val feedAdapter = backend.asFeedBackend()
    val laterAdapter = backend.asLaterBackend()
    val booksAdapter = backend.asBooksBackend()

    return object : ReaderBackendProvider {
        override val descriptor: BackendDescriptor = descriptor

        override suspend fun authenticate(input: AuthSubmission): AuthVerificationResult {
            val sanitized = when (val normalized = normalizeSubmission(input)) {
                is AuthSubmission.Token -> normalized.rawToken
                else -> return AuthVerificationResult.Failure("Readwise requires an access token")
            }
            if (sanitized.isBlank()) {
                return AuthVerificationResult.Failure("Access token cannot be empty")
            }
            return try {
                val valid = apiClient.verifyToken(sanitized)
                if (valid) {
                    AuthVerificationResult.Success(
                        displayLabel = maskReadwiseToken(sanitized),
                        serverHost = host,
                        credentials = AuthCredentials.ReadwiseToken(
                            token = sanitized,
                            tokenSha256 = sha256Hex(sanitized),
                        ),
                    )
                } else {
                    AuthVerificationResult.Failure(
                        message = "Invalid Readwise access token",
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
        override fun booksBackend(): BooksBackend = booksAdapter
    }
}

internal fun formatReadwiseAuthHeader(token: String): String =
    "Token ${sanitizeToken(token)}"

internal fun requireReadwiseToken(account: AccountRecord): String {
    val raw = (account.credentials as? AuthCredentials.ReadwiseToken)?.token
        ?.let(::sanitizeToken)
        ?.takeIf { it.isNotBlank() }
    return raw ?: throw BackendException.Unauthorized(401, "Missing Readwise access token")
}

fun maskReadwiseToken(token: String): String {
    val clean = sanitizeToken(token)
    return if (clean.length >= 4) {
        "Token \u2022\u2022\u2022\u2022${clean.takeLast(4)}"
    } else {
        "Token \u2022\u2022\u2022\u2022"
    }
}
