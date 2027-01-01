package com.epod.reader.backends.model

import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import kotlinx.serialization.Serializable

@Serializable
enum class TabSlot(val label: String) {
    FEED("Feed"),
    LATER("Saved"),
    BOOKS("Books"),
}

@Serializable
enum class ProviderType(
    val id: String,
    val displayName: String,
    val supportedTabs: Set<TabSlot>,
) {
    READWISE("readwise", "Readwise", setOf(TabSlot.FEED, TabSlot.LATER, TabSlot.BOOKS)),
    FEEDBIN("feedbin", "Feedbin", setOf(TabSlot.FEED, TabSlot.LATER)),
    GREADER("greader", "Google Reader", setOf(TabSlot.FEED)),
    MINIFLUX("miniflux", "Miniflux", setOf(TabSlot.FEED)),
}

@JvmInline
@Serializable
value class AccountId(val value: String) {
    init {
        require(value.isNotBlank()) { "AccountId must not be blank" }
    }
}

@Serializable
enum class GReaderPreset(
    val id: String,
    val label: String,
    val defaultBaseUrl: String?,
) {
    FRESHRSS("freshrss", "FreshRSS", null),
    BAZQUX("bazqux", "BazQux", "https://bazqux.com"),
    MINIFLUX("miniflux", "Miniflux", null),
    THE_OLD_READER("theoldreader", "The Old Reader", "https://theoldreader.com"),
    CUSTOM("custom", "Custom Server", null),
}

@Serializable
sealed interface AuthCredentials {
    fun matchesAccountIdentity(other: AuthCredentials): Boolean

    fun hasTokenIdentityMismatch(other: AuthCredentials): Boolean = false

    @Serializable
    data class ReadwiseToken(
        val token: String,
        val tokenSha256: String = "",
    ) : AuthCredentials {
        fun resolvedTokenSha256(): String =
            tokenSha256.takeIf { it.isNotBlank() }
                ?: sanitizeToken(token).takeIf { it.isNotEmpty() }?.let(::sha256Hex).orEmpty()

        override fun matchesAccountIdentity(other: AuthCredentials): Boolean {
            if (other !is ReadwiseToken) return false
            val a = resolvedTokenSha256()
            val b = other.resolvedTokenSha256()
            return a.isNotEmpty() && a.equals(b, ignoreCase = true)
        }

        override fun hasTokenIdentityMismatch(other: AuthCredentials): Boolean {
            if (other !is ReadwiseToken) return false
            val a = resolvedTokenSha256()
            val b = other.resolvedTokenSha256()
            return a.isNotEmpty() && b.isNotEmpty() && !a.equals(b, ignoreCase = true)
        }
    }

    @Serializable
    data class FeedbinBasic(
        val email: String,
        val password: String,
    ) : AuthCredentials {
        override fun matchesAccountIdentity(other: AuthCredentials): Boolean =
            other is FeedbinBasic && email.trim().equals(other.email.trim(), ignoreCase = true)
    }

    @Serializable
    data class GReaderAuth(
        val preset: GReaderPreset,
        val serverBaseUrl: String,
        val username: String,
        val password: String,
        val authToken: String,
    ) : AuthCredentials {
        override fun matchesAccountIdentity(other: AuthCredentials): Boolean =
            other is GReaderAuth &&
                serverBaseUrl.trim().trimEnd('/').equals(other.serverBaseUrl.trim().trimEnd('/'), ignoreCase = true) &&
                username.trim() == other.username.trim()
    }

    @Serializable
    data class MinifluxAuth(
        val serverBaseUrl: String,
        val username: String,
        val apiToken: String,
    ) : AuthCredentials {
        override fun matchesAccountIdentity(other: AuthCredentials): Boolean =
            other is MinifluxAuth &&
                serverBaseUrl.trim().trimEnd('/').equals(other.serverBaseUrl.trim().trimEnd('/'), ignoreCase = true) &&
                username.trim() == other.username.trim()
    }
}

@Serializable
data class AccountRecord(
    val id: AccountId,
    val provider: ProviderType,
    val displayLabel: String,
    val serverHost: String? = null,
    val credentials: AuthCredentials,
    val needsReauth: Boolean = false,
    val useBareLocalIds: Boolean = false,
    val createdAtMs: Long = 0L,
)

sealed interface AuthSpec {
    data class TokenAuth(
        val tokenLabel: String = "ACCESS TOKEN",
        val helperText: String,
        val allowPasteButton: Boolean = true,
    ) : AuthSpec

    data class BasicAuth(
        val usernameLabel: String = "EMAIL",
        val passwordLabel: String = "PASSWORD",
        val helperText: String,
    ) : AuthSpec

    data class GReaderLogin(
        val presets: List<GReaderPreset> = GReaderPreset.entries,
        val helperText: String,
    ) : AuthSpec

    data class ServerTokenAuth(
        val defaultServerUrl: String,
        val serverLabel: String = "SERVER URL",
        val tokenLabel: String = "API KEY",
        val helperText: String,
        val allowPasteButton: Boolean = true,
    ) : AuthSpec
}

data class BackendCapabilities(
    val supportsRemoteProgressSync: Boolean = false,
    val canMoveFromFeedInPlace: Boolean = false,
    val supportsManualFullTextFetch: Boolean = false,
    val supportsPerFeedAutoFullText: Boolean = false,
    val supportsReadingSessions: Boolean = false,
    val supportsLoadMoreHistory: Boolean = false,
    val supportsArchive: Boolean = false,
    val supportsFavorites: Boolean = false,
    val supportsFavicons: Boolean = false,
    val supportsSaveUrl: Boolean = false,
    val supportsPublicShareLink: Boolean = false,
    val supportsFeedDirectory: Boolean = false,
    val supportsFeedFolders: Boolean = false,
    val supportsMultipleFoldersPerFeed: Boolean = false,
    val supportsStandaloneFolderCreation: Boolean = false,
    val supportsFeedManagement: Boolean = false,
)

data class BackendDescriptor(
    val provider: ProviderType,
    val displayName: String,
    val supportedTabs: Set<TabSlot>,
    val authSpec: AuthSpec,
    val capabilitiesByTab: Map<TabSlot, BackendCapabilities>,
)

const val LEGACY_READWISE_ACCOUNT_ID = "readwise_legacy"

fun buildLocalDocId(account: AccountRecord, remoteId: String): String {
    require(remoteId.isNotBlank()) { "remoteId must not be blank" }
    return if (account.useBareLocalIds) remoteId else "${account.id.value}:$remoteId"
}

fun buildSaveUrlOutboxDocId(accountId: AccountId, normalizedUrl: String): String {
    val hash = sha256Hex(normalizedUrl)
    return if (accountId.value == LEGACY_READWISE_ACCOUNT_ID) {
        "save_url:$hash"
    } else {
        "save_url:${accountId.value}:$hash"
    }
}
