package com.epod.reader.backends.api

import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.BookSessionRecord
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.FeedDirectorySnapshot
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.NormalizedFeedFolder
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.RemotePageBatch
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.SavedRemoteDoc
import com.epod.reader.backends.model.SubscribeFeedResult
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.BackendException

fun interface AccountCredentialsUpdater {
    suspend fun updateRefreshedCredentials(
        accountId: AccountId,
        expectedPreviousCredentials: AuthCredentials,
        newCredentials: AuthCredentials,
    ): Boolean
}

interface FeedBackend {
    val capabilities: BackendCapabilities

    suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = false,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
        knownLocalFeedRemoteIds: Set<String> = emptySet(),
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument>

    suspend fun loadMoreFeedHistory(
        account: AccountRecord,
        syncState: TabSyncState,
        knownRemoteIds: Set<String>,
        localFeedCount: Int,
    ): RemotePageBatch<NormalizedDocument>

    suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome

    suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String = "[]",
    ): String? = null

    suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
        localUpdatedAtMs: Long = 0L,
    ): RemoteProgressState? = null

    suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument?

    suspend fun fetchArticlesHtmlByIds(
        account: AccountRecord,
        remoteIds: List<String>,
    ): List<NormalizedDocument> = emptyList()

    suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? = null

    fun isFeedAutoFullTextEnabled(
        account: AccountRecord,
        feedId: String,
    ): Boolean? = null

    suspend fun setFeedAutoFullText(
        account: AccountRecord,
        feedId: String,
        enabled: Boolean,
    ): Boolean = false

    fun cachedPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String? = null

    suspend fun createPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String? = null

    suspend fun revokePublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): Boolean = false

    suspend fun fetchFeedDirectory(
        account: AccountRecord,
    ): FeedDirectorySnapshot? = null

    suspend fun subscribeFeed(
        account: AccountRecord,
        feedUrl: String,
        folderIds: List<String> = emptyList(),
        newFolderTitles: List<String> = emptyList(),
    ): SubscribeFeedResult =
        throw BackendException.PermanentProtocol(501, "Feed management is not supported")

    suspend fun unsubscribeFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String? = null,
    ): FeedDirectorySnapshot? =
        throw BackendException.PermanentProtocol(501, "Feed management is not supported")

    suspend fun updateFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String? = null,
        newTitle: String? = null,
        targetFolderIds: List<String>? = null,
        newFolderTitles: List<String> = emptyList(),
    ): FeedDirectorySnapshot? =
        throw BackendException.PermanentProtocol(501, "Feed management is not supported")

    suspend fun createFolder(
        account: AccountRecord,
        title: String,
    ): NormalizedFeedFolder =
        throw BackendException.PermanentProtocol(501, "Folder creation is not supported")

    suspend fun renameFolder(
        account: AccountRecord,
        folderId: String,
        newTitle: String,
    ): FeedDirectorySnapshot? =
        throw BackendException.PermanentProtocol(501, "Folder management is not supported")

    suspend fun deleteFolder(
        account: AccountRecord,
        folderId: String,
        moveFeedsToFolderId: String? = null,
    ): FeedDirectorySnapshot? =
        throw BackendException.PermanentProtocol(501, "Folder management is not supported")
}

interface LaterBackend {
    val capabilities: BackendCapabilities

    suspend fun syncLaterAndArchive(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        includeHtmlContent: Boolean,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = false,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument>

    suspend fun loadMoreArchive(
        account: AccountRecord,
        syncState: TabSyncState,
    ): RemotePageBatch<NormalizedDocument>

    suspend fun saveUrl(
        account: AccountRecord,
        url: String,
        syncState: TabSyncState?,
        metadata: SaveUrlMetadata? = null,
    ): SavedRemoteDoc

    suspend fun moveToLater(
        account: AccountRecord,
        remoteId: String,
        fromFeedInPlace: Boolean,
    )

    suspend fun archiveArticle(
        account: AccountRecord,
        remoteId: String,
    )

    suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome = BulkMutationOutcome(succeededRemoteIds = remoteIds.toSet())

    suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String = "[]",
    ): String? = null

    suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
        localUpdatedAtMs: Long = 0L,
    ): RemoteProgressState? = null

    suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument?

    suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? = null
}

interface BooksBackend {
    val capabilities: BackendCapabilities

    suspend fun syncBooks(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = true,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedBook>

    suspend fun fetchBookMetadata(
        account: AccountRecord,
        remoteDocId: String,
    ): NormalizedBook?

    /**
     * Fetches a fresh download URL for [remoteDocId].
     * MUST throw `BackendException.Deleted` when the book no longer exists remotely;
     * returns `null` ONLY when the book exists remotely without a downloadable URL.
     */
    suspend fun refreshBookDownloadUrl(
        account: AccountRecord,
        remoteDocId: String,
    ): String?

    suspend fun preloadRawBookUrls(
        account: AccountRecord,
    ): Map<String, String> = emptyMap()

    suspend fun setBookStatus(
        account: AccountRecord,
        remoteDocId: String,
        remoteBookId: String?,
        title: String,
        author: String?,
        shelf: NormalizedBookShelf,
        targetProgress: Float?,
        finishedAtIso: String?,
    ): String?

    suspend fun updateBookProgress(
        account: AccountRecord,
        remoteDocId: String,
        progress: Float,
        localUpdatedAtMs: Long = 0L,
    ): RemoteProgressState?

    suspend fun setFavorite(
        account: AccountRecord,
        remoteDocId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String = "[]",
    ): String? = null

    suspend fun recordReadingSession(
        account: AccountRecord,
        session: BookSessionRecord,
    ): String?

    fun clearSessionCache(accountId: AccountId) = Unit
}

interface ReaderBackendProvider {
    val descriptor: BackendDescriptor

    fun normalizeSubmission(input: AuthSubmission): AuthSubmission = input.normalized()
    fun matchesCredentialsForTabReuse(existing: AuthCredentials, verified: AuthCredentials): Boolean =
        existing.matchesAccountIdentity(verified)

    suspend fun authenticate(input: AuthSubmission): AuthVerificationResult
    fun feedBackend(): FeedBackend? = null
    fun laterBackend(): LaterBackend? = null
    fun booksBackend(): BooksBackend? = null
}

sealed interface AuthSubmission {
    fun normalized(): AuthSubmission

    fun validationErrorOrNull(): String?

    data class Token(val rawToken: String) : AuthSubmission {
        override fun normalized(): Token = Token(sanitizeToken(rawToken))

        override fun validationErrorOrNull(): String? =
            if (normalized().rawToken.isBlank()) "Enter an access token." else null
    }

    data class Basic(val email: String, val password: String) : AuthSubmission {
        override fun normalized(): Basic = Basic(email = email.trim(), password = password)

        override fun validationErrorOrNull(): String? =
            if (email.trim().isBlank() || password.isEmpty()) {
                "Enter your email and password."
            } else {
                null
            }
    }

    data class GReader(
        val preset: GReaderPreset,
        val serverUrl: String,
        val username: String,
        val password: String,
    ) : AuthSubmission {
        override fun normalized(): GReader = GReader(
            preset = preset,
            serverUrl = (preset.defaultBaseUrl ?: serverUrl).trim(),
            username = username.trim(),
            password = password,
        )

        override fun validationErrorOrNull(): String? {
            val norm = normalized()
            return if (norm.serverUrl.isBlank() || norm.username.isBlank() || norm.password.isEmpty()) {
                "Enter server URL, username, and password."
            } else {
                null
            }
        }
    }

    data class ServerToken(
        val serverUrl: String,
        val rawToken: String,
    ) : AuthSubmission {
        override fun normalized(): ServerToken = ServerToken(
            serverUrl = serverUrl.trim(),
            rawToken = sanitizeToken(rawToken),
        )

        override fun validationErrorOrNull(): String? {
            val norm = normalized()
            return if (norm.serverUrl.isBlank() || norm.rawToken.isBlank()) {
                "Enter a server URL and API key."
            } else {
                null
            }
        }
    }
}

sealed interface AuthVerificationResult {
    data class Success(
        val displayLabel: String,
        val serverHost: String?,
        val credentials: AuthCredentials,
    ) : AuthVerificationResult

    data class Failure(
        val message: String,
        val isUnauthorized: Boolean = false,
    ) : AuthVerificationResult
}

interface BackendRegistry {
    fun allDescriptors(): List<BackendDescriptor>
    fun descriptorsForTab(tab: TabSlot): List<BackendDescriptor>
    fun providerFor(type: ProviderType): ReaderBackendProvider
}

fun BackendRegistry.capabilitiesFor(account: AccountRecord?, tab: TabSlot): BackendCapabilities {
    if (account == null) return BackendCapabilities()
    return runCatching { providerFor(account.provider).descriptor.capabilitiesByTab[tab] }
        .getOrNull()
        ?: BackendCapabilities()
}
