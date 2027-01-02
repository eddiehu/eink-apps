package com.epod.reader.testutil

import com.epod.reader.backends.api.AuthSubmission
import com.epod.reader.backends.api.AuthVerificationResult
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.BooksBackend
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.LaterBackend
import com.epod.reader.backends.api.ReaderBackendProvider
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.sanitizeToken
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.readwise.maskReadwiseToken
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.BookSessionRecord
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.FeedDirectorySnapshot
import com.epod.reader.backends.model.NormalizedArticleLocation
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
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun paginateFakeNormalized(
    items: List<NormalizedDocument>,
    pageSize: Int,
    cursor: String?,
    invalidCursors: Map<String, Int> = emptyMap(),
): RemotePageBatch<NormalizedDocument> {
    if (cursor != null) {
        invalidCursors[cursor]?.let { status ->
            throw BackendException.PermanentProtocol(status, "Invalid cursor: $cursor")
        }
    }
    val effectivePageSize = pageSize.coerceAtLeast(1)
    val startIndex = if (cursor.isNullOrBlank()) {
        0
    } else if (cursor.startsWith("cursor_after_")) {
        val anchorId = cursor.removePrefix("cursor_after_")
        val idx = items.indexOfFirst { it.remoteId == anchorId }
        if (idx < 0) {
            throw BackendException.PermanentProtocol(400, "Stale cursor: $cursor")
        }
        idx + 1
    } else {
        throw BackendException.PermanentProtocol(400, "Malformed cursor: $cursor")
    }
    val slice = if (startIndex >= items.size) {
        emptyList()
    } else {
        items.subList(startIndex, minOf(items.size, startIndex + effectivePageSize))
    }
    val nextCursor = if (startIndex + slice.size < items.size && slice.isNotEmpty()) {
        "cursor_after_${slice.last().remoteId}"
    } else {
        null
    }
    return RemotePageBatch(
        items = slice,
        nextCursor = nextCursor,
        reportedTotal = items.size,
    )
}

val TEST_READWISE_FEED_CAPS = BackendCapabilities(
    supportsRemoteProgressSync = true,
    canMoveFromFeedInPlace = true,
    supportsManualFullTextFetch = false,
    supportsReadingSessions = false,
    supportsLoadMoreHistory = true,
    supportsArchive = true,
    supportsFavorites = true,
    supportsFavicons = false,
    supportsSaveUrl = false,
)

val TEST_READWISE_LATER_CAPS = BackendCapabilities(
    supportsRemoteProgressSync = true,
    canMoveFromFeedInPlace = true,
    supportsManualFullTextFetch = false,
    supportsReadingSessions = false,
    supportsLoadMoreHistory = true,
    supportsArchive = true,
    supportsFavorites = true,
    supportsFavicons = false,
    supportsSaveUrl = true,
)

val TEST_READWISE_BOOKS_CAPS = BackendCapabilities(
    supportsRemoteProgressSync = true,
    canMoveFromFeedInPlace = false,
    supportsManualFullTextFetch = false,
    supportsReadingSessions = true,
    supportsLoadMoreHistory = false,
    supportsArchive = true,
    supportsFavorites = true,
    supportsFavicons = false,
    supportsSaveUrl = false,
)

open class FakeFeedBackend(
    override val capabilities: BackendCapabilities = TEST_READWISE_FEED_CAPS,
    var feedDocs: List<NormalizedDocument> = emptyList(),
    val docById: MutableMap<String, NormalizedDocument> = mutableMapOf(),
    val fullArticleById: MutableMap<String, ExtractedArticleContent> = mutableMapOf(),
    val failFetchIds: MutableSet<String> = mutableSetOf(),
    val deletedRemoteIds: MutableSet<String> = mutableSetOf(),
    val invalidCursors: MutableMap<String, Int> = mutableMapOf(),
    var feedPageSize: Int = 100,
    var authoritativeFeedInResult: Boolean? = null,
    var deletedOrMovedOutIds: Set<String> = emptySet(),
    var nextSyncWatermark: String? = null,
    var failSyncException: Exception? = null,
    var failBulkException: Exception? = null,
    var bulkSetSeenHandler: (suspend (List<String>, Boolean) -> BulkMutationOutcome)? = null,
    var onSyncFeedHook: (suspend (AccountRecord, TabSyncState?, Boolean, Long) -> Unit)? = null,
    var onLoadMoreFeedHook: (suspend (TabSyncState, Int) -> Unit)? = null,
    var onFetchDocumentHook: (suspend (String) -> Unit)? = null,
    var feedDirectorySnapshot: FeedDirectorySnapshot? = null,
    var subscribeFeedHandler: (suspend (String, List<String>, List<String>) -> SubscribeFeedResult)? = null,
    var unsubscribeFeedHandler: (suspend (String, String?) -> FeedDirectorySnapshot?)? = null,
    var updateFeedHandler: (suspend (String, String?, String?, List<String>?, List<String>) -> FeedDirectorySnapshot?)? = null,
    var createFolderHandler: (suspend (String) -> NormalizedFeedFolder)? = null,
    var renameFolderHandler: (suspend (String, String) -> FeedDirectorySnapshot?)? = null,
    var deleteFolderHandler: (suspend (String, String?) -> FeedDirectorySnapshot?)? = null,
) : FeedBackend {
    data class FeedSyncCall(
        val accountId: AccountId,
        val watermark: String?,
        val forceFullSync: Boolean,
        val feedWindowCutoffMs: Long,
        val syncCycleId: String?,
        val sharedMinWatermark: String?,
        val knownLocalFeedRemoteIds: Set<String> = emptySet(),
    )

    val syncCalls = ArrayList<FeedSyncCall>()
    val bulkSetSeenCalls = ArrayList<Pair<List<String>, Boolean>>()
    val favoriteCalls = ArrayList<Triple<String, Boolean, String>>()
    val progressUpdates = ArrayList<Pair<String, Float>>()
    val fetchFullArticleCalls = ArrayList<Pair<String, String?>>()
    val fetchArticlesByIdsCalls = ArrayList<List<String>>()
    var chunkSizeForOnHtmlChunk: Int = 100
    var filterKnownLocalUnread: Boolean = false

    override suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        syncCycleId: String?,
        sharedMinWatermark: String?,
        includeRawBookUrlsInDelta: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
        knownLocalFeedRemoteIds: Set<String>,
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        syncCalls.add(
            FeedSyncCall(
                accountId = account.id,
                watermark = syncState?.lastSyncWatermark,
                forceFullSync = forceFullSync,
                feedWindowCutoffMs = feedWindowCutoffMs,
                syncCycleId = syncCycleId,
                sharedMinWatermark = sharedMinWatermark,
                knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
            ),
        )
        onSyncFeedHook?.invoke(account, syncState, forceFullSync, feedWindowCutoffMs)
        failSyncException?.let { throw it }

        val updatedAfterMs = syncState?.lastSyncWatermark
            ?.takeIf { !forceFullSync }
            ?.let(IsoTimestamps::parseEpochMs) ?: 0L
        val baseFiltered = if (updatedAfterMs <= 0L) {
            feedDocs
        } else {
            feedDocs.filter { it.remoteUpdatedAtMs <= 0L || it.remoteUpdatedAtMs >= updatedAfterMs }
        }
        val filtered = if (filterKnownLocalUnread && knownLocalFeedRemoteIds.isNotEmpty()) {
            baseFiltered.filterNot { !it.isSeen && it.remoteId in knownLocalFeedRemoteIds }
        } else {
            baseFiltered
        }
        val batch = if (updatedAfterMs <= 0L) {
            paginateFakeNormalized(filtered, feedPageSize, cursor = null, invalidCursors = invalidCursors)
        } else {
            RemotePageBatch(items = filtered, nextCursor = null, reportedTotal = filtered.size)
        }
        val returnedItems = if (onHtmlChunk != null) {
            for (chunk in batch.items.chunked(chunkSizeForOnHtmlChunk.coerceAtLeast(1))) {
                onHtmlChunk(chunk)
            }
            batch.items.map { if (it.htmlContent != null) it.copy(htmlContent = null) else it }
        } else {
            batch.items
        }
        onProgress?.invoke(batch.items.size, batch.reportedTotal)
        val isAuthoritative = authoritativeFeedInResult ?: forceFullSync
        return BackendSyncResult(
            items = returnedItems,
            deletedOrMovedOutRemoteIds = deletedOrMovedOutIds,
            authoritativeLocations = if (isAuthoritative) setOf(NormalizedArticleLocation.FEED) else emptySet(),
            nextHistoryCursor = batch.nextCursor,
            historyInitialized = (updatedAfterMs <= 0L),
            historyExhausted = (updatedAfterMs <= 0L && batch.nextCursor == null),
            syncWatermarkIsoOrMs = nextSyncWatermark,
            feedDirectory = feedDirectorySnapshot,
        )
    }

    override suspend fun fetchFeedDirectory(account: AccountRecord): FeedDirectorySnapshot? {
        failSyncException?.let { throw it }
        return feedDirectorySnapshot
    }

    override suspend fun subscribeFeed(
        account: AccountRecord,
        feedUrl: String,
        folderIds: List<String>,
        newFolderTitles: List<String>,
    ): SubscribeFeedResult {
        subscribeFeedHandler?.let { return it(feedUrl, folderIds, newFolderTitles) }
        return super.subscribeFeed(account, feedUrl, folderIds, newFolderTitles)
    }

    override suspend fun unsubscribeFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String?,
    ): FeedDirectorySnapshot? {
        unsubscribeFeedHandler?.let { return it(feedId, subscriptionId) }
        return super.unsubscribeFeed(account, feedId, subscriptionId)
    }

    override suspend fun updateFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String?,
        newTitle: String?,
        targetFolderIds: List<String>?,
        newFolderTitles: List<String>,
    ): FeedDirectorySnapshot? {
        updateFeedHandler?.let { return it(feedId, subscriptionId, newTitle, targetFolderIds, newFolderTitles) }
        return super.updateFeed(account, feedId, subscriptionId, newTitle, targetFolderIds, newFolderTitles)
    }

    override suspend fun createFolder(
        account: AccountRecord,
        title: String,
    ): NormalizedFeedFolder {
        createFolderHandler?.let { return it(title) }
        return super.createFolder(account, title)
    }

    override suspend fun renameFolder(
        account: AccountRecord,
        folderId: String,
        newTitle: String,
    ): FeedDirectorySnapshot? {
        renameFolderHandler?.let { return it(folderId, newTitle) }
        return super.renameFolder(account, folderId, newTitle)
    }

    override suspend fun deleteFolder(
        account: AccountRecord,
        folderId: String,
        moveFeedsToFolderId: String?,
    ): FeedDirectorySnapshot? {
        deleteFolderHandler?.let { return it(folderId, moveFeedsToFolderId) }
        return super.deleteFolder(account, folderId, moveFeedsToFolderId)
    }

    override suspend fun loadMoreFeedHistory(
        account: AccountRecord,
        syncState: TabSyncState,
        knownRemoteIds: Set<String>,
        localFeedCount: Int,
    ): RemotePageBatch<NormalizedDocument> {
        onLoadMoreFeedHook?.invoke(syncState, localFeedCount)
        failSyncException?.let { throw it }
        val batch = paginateFakeNormalized(
            items = feedDocs,
            pageSize = feedPageSize,
            cursor = syncState.historyCursor,
            invalidCursors = invalidCursors,
        )
        return batch.copy(
            items = batch.items.filter { it.remoteId !in knownRemoteIds },
        )
    }

    override suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome {
        failBulkException?.let { throw it }
        bulkSetSeenCalls.add(remoteIds.toList() to seen)
        bulkSetSeenHandler?.let { return it(remoteIds, seen) }
        return BulkMutationOutcome(succeededRemoteIds = remoteIds.toSet())
    }

    override suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String,
    ): String? {
        failBulkException?.let { throw it }
        favoriteCalls.add(Triple(remoteId, isFavorite, knownOpaqueTagsJson))
        return knownOpaqueTagsJson
    }

    var updateProgressHandler: ((remoteId: String, progress: Float, localUpdatedAtMs: Long) -> RemoteProgressState?)? = null

    override suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
        localUpdatedAtMs: Long,
    ): RemoteProgressState? {
        progressUpdates.add(remoteId to progress)
        return updateProgressHandler?.invoke(remoteId, progress, localUpdatedAtMs)
    }

    override suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument? {
        onFetchDocumentHook?.invoke(remoteId)
        if (remoteId in deletedRemoteIds) {
            throw BackendException.Deleted(remoteId, "Deleted: $remoteId")
        }
        if (remoteId in failFetchIds) {
            throw BackendException.TransientServer(503, "Offline")
        }
        return docById[remoteId] ?: feedDocs.firstOrNull { it.remoteId == remoteId }
    }

    override suspend fun fetchArticlesHtmlByIds(
        account: AccountRecord,
        remoteIds: List<String>,
    ): List<NormalizedDocument> {
        fetchArticlesByIdsCalls.add(remoteIds.toList())
        return remoteIds.mapNotNull { remoteId ->
            if (remoteId in deletedRemoteIds || remoteId in failFetchIds) {
                null
            } else {
                docById[remoteId] ?: feedDocs.firstOrNull { it.remoteId == remoteId }
            }
        }
    }

    override suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? {
        fetchFullArticleCalls.add(remoteId to cachedExtractedUrl)
        onFetchDocumentHook?.invoke(remoteId)
        if (remoteId in failFetchIds) {
            throw BackendException.TransientServer(503, "Failed full text fetch")
        }
        return fullArticleById[remoteId]
    }

    val autoFullTextByFeedId: MutableMap<String, Boolean> = mutableMapOf()
    val setAutoFullTextCalls = ArrayList<Pair<String, Boolean>>()
    var setAutoFullTextHandler: (suspend (AccountRecord, String, Boolean) -> Boolean)? = null

    override fun isFeedAutoFullTextEnabled(
        account: AccountRecord,
        feedId: String,
    ): Boolean? = autoFullTextByFeedId[feedId]

    override suspend fun setFeedAutoFullText(
        account: AccountRecord,
        feedId: String,
        enabled: Boolean,
    ): Boolean {
        setAutoFullTextCalls.add(feedId to enabled)
        setAutoFullTextHandler?.let { return it(account, feedId, enabled) }
        autoFullTextByFeedId[feedId] = enabled
        return enabled
    }

    val publicShareLinkByRemoteId: MutableMap<String, String> = mutableMapOf()
    val createPublicShareCalls = ArrayList<String>()
    val revokePublicShareCalls = ArrayList<String>()
    var createPublicShareHandler: (suspend (AccountRecord, String) -> String?)? = null
    var revokePublicShareHandler: (suspend (AccountRecord, String) -> Boolean)? = null

    override fun cachedPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String? = publicShareLinkByRemoteId[remoteId]

    override suspend fun createPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String? {
        createPublicShareCalls.add(remoteId)
        createPublicShareHandler?.let { return it(account, remoteId) }
        val url = "https://reader.miniflux.app/share/code_$remoteId"
        publicShareLinkByRemoteId[remoteId] = url
        return url
    }

    override suspend fun revokePublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): Boolean {
        revokePublicShareCalls.add(remoteId)
        revokePublicShareHandler?.let { return it(account, remoteId) }
        publicShareLinkByRemoteId.remove(remoteId)
        return true
    }
}

open class FakeLaterBackend(
    override val capabilities: BackendCapabilities = TEST_READWISE_LATER_CAPS,
    var laterDocs: List<NormalizedDocument> = emptyList(),
    var archiveDocs: List<NormalizedDocument> = emptyList(),
    val docById: MutableMap<String, NormalizedDocument> = mutableMapOf(),
    val fullArticleById: MutableMap<String, ExtractedArticleContent> = mutableMapOf(),
    val failFetchIds: MutableSet<String> = mutableSetOf(),
    val deletedRemoteIds: MutableSet<String> = mutableSetOf(),
    val invalidCursors: MutableMap<String, Int> = mutableMapOf(),
    var archivePageSize: Int = 100,
    var authoritativeLocationsOverride: Set<NormalizedArticleLocation>? = null,
    var nextSyncWatermark: String? = null,
    var failSyncException: Exception? = null,
    var failMoveOrArchiveException: Exception? = null,
    var failSaveUrlException: Exception? = null,
    var failBulkException: Exception? = null,
    var saveUrlHandler: (suspend (String) -> SavedRemoteDoc)? = null,
    var bulkSetSeenHandler: (suspend (List<String>, Boolean) -> BulkMutationOutcome)? = null,
    var onSyncLaterHook: (suspend (AccountRecord, TabSyncState?, Boolean, Boolean) -> Unit)? = null,
    var onLoadMoreArchiveHook: (suspend (TabSyncState) -> Unit)? = null,
    var onFetchDocumentHook: (suspend (String) -> Unit)? = null,
) : LaterBackend {
    data class LaterSyncCall(
        val accountId: AccountId,
        val watermark: String?,
        val forceFullSync: Boolean,
        val includeHtmlContent: Boolean,
        val syncCycleId: String?,
        val sharedMinWatermark: String?,
    )

    data class SaveUrlCall(
        val url: String,
        val metadata: SaveUrlMetadata?,
    )

    val syncCalls = ArrayList<LaterSyncCall>()
    val savedUrls = ArrayList<String>()
    val saveUrlCalls = ArrayList<SaveUrlCall>()
    val movedToLaterCalls = ArrayList<Pair<String, Boolean>>()
    val archivedCalls = ArrayList<String>()
    val bulkSetSeenCalls = ArrayList<Pair<List<String>, Boolean>>()
    val favoriteCalls = ArrayList<Triple<String, Boolean, String>>()
    val progressUpdates = ArrayList<Pair<String, Float>>()
    val fetchFullArticleCalls = ArrayList<Pair<String, String?>>()

    override suspend fun syncLaterAndArchive(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        includeHtmlContent: Boolean,
        syncCycleId: String?,
        sharedMinWatermark: String?,
        includeRawBookUrlsInDelta: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        syncCalls.add(
            LaterSyncCall(
                accountId = account.id,
                watermark = syncState?.lastSyncWatermark,
                forceFullSync = forceFullSync,
                includeHtmlContent = includeHtmlContent,
                syncCycleId = syncCycleId,
                sharedMinWatermark = sharedMinWatermark,
            ),
        )
        onSyncLaterHook?.invoke(account, syncState, forceFullSync, includeHtmlContent)
        failSyncException?.let { throw it }

        val updatedAfterMs = syncState?.lastSyncWatermark
            ?.takeIf { !forceFullSync }
            ?.let(IsoTimestamps::parseEpochMs) ?: 0L
        val combined = if (updatedAfterMs <= 0L) {
            val archBatch = paginateFakeNormalized(
                items = archiveDocs,
                pageSize = archivePageSize,
                cursor = null,
                invalidCursors = invalidCursors,
            )
            val all = (laterDocs + archBatch.items).distinctBy { it.remoteId }
            onProgress?.invoke(all.size, laterDocs.size + archBatch.reportedTotal)
            return BackendSyncResult(
                items = all,
                authoritativeLocations = authoritativeLocationsOverride ?: setOf(
                    NormalizedArticleLocation.LATER,
                    NormalizedArticleLocation.ARCHIVE,
                ),
                nextHistoryCursor = archBatch.nextCursor,
                historyInitialized = true,
                historyExhausted = (archBatch.nextCursor == null),
                syncWatermarkIsoOrMs = nextSyncWatermark,
            )
        } else {
            (laterDocs + archiveDocs)
                .distinctBy { it.remoteId }
                .filter { it.remoteUpdatedAtMs <= 0L || it.remoteUpdatedAtMs >= updatedAfterMs }
        }
        onProgress?.invoke(combined.size, combined.size)
        return BackendSyncResult(
            items = combined,
            authoritativeLocations = authoritativeLocationsOverride ?: emptySet(),
            historyInitialized = false,
            syncWatermarkIsoOrMs = nextSyncWatermark,
        )
    }

    override suspend fun loadMoreArchive(
        account: AccountRecord,
        syncState: TabSyncState,
    ): RemotePageBatch<NormalizedDocument> {
        onLoadMoreArchiveHook?.invoke(syncState)
        failSyncException?.let { throw it }
        return paginateFakeNormalized(
            items = archiveDocs,
            pageSize = archivePageSize,
            cursor = syncState.historyCursor,
            invalidCursors = invalidCursors,
        )
    }

    override suspend fun saveUrl(
        account: AccountRecord,
        url: String,
        syncState: TabSyncState?,
        metadata: SaveUrlMetadata?,
    ): SavedRemoteDoc {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(url)
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
            ?: throw IllegalArgumentException("Invalid http(s) URL")
        failSaveUrlException?.let { throw it }
        savedUrls.add(cleanUrl)
        saveUrlCalls.add(SaveUrlCall(cleanUrl, metadata))
        saveUrlHandler?.let { return it(cleanUrl) }
        val existing = (laterDocs + archiveDocs + docById.values)
            .firstOrNull { it.sourceUrl == cleanUrl }
        val resolvedId = existing?.remoteId ?: "saved_doc_${savedUrls.size}"
        return SavedRemoteDoc(
            remoteId = resolvedId,
            canonicalUrl = "https://read.readwise.io/read/$resolvedId",
            document = existing,
        )
    }

    override suspend fun moveToLater(
        account: AccountRecord,
        remoteId: String,
        fromFeedInPlace: Boolean,
    ) {
        failMoveOrArchiveException?.let { throw it }
        movedToLaterCalls.add(remoteId to fromFeedInPlace)
    }

    override suspend fun archiveArticle(
        account: AccountRecord,
        remoteId: String,
    ) {
        failMoveOrArchiveException?.let { throw it }
        archivedCalls.add(remoteId)
    }

    override suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome {
        failBulkException?.let { throw it }
        bulkSetSeenCalls.add(remoteIds.toList() to seen)
        bulkSetSeenHandler?.let { return it(remoteIds, seen) }
        return BulkMutationOutcome(succeededRemoteIds = remoteIds.toSet())
    }

    override suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String,
    ): String? {
        failBulkException?.let { throw it }
        favoriteCalls.add(Triple(remoteId, isFavorite, knownOpaqueTagsJson))
        return knownOpaqueTagsJson
    }

    var updateProgressHandler: ((remoteId: String, progress: Float, localUpdatedAtMs: Long) -> RemoteProgressState?)? = null

    override suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
        localUpdatedAtMs: Long,
    ): RemoteProgressState? {
        failMoveOrArchiveException?.let { throw it }
        progressUpdates.add(remoteId to progress)
        return updateProgressHandler?.invoke(remoteId, progress, localUpdatedAtMs)
    }

    override suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument? {
        onFetchDocumentHook?.invoke(remoteId)
        if (remoteId in deletedRemoteIds) {
            throw BackendException.Deleted(remoteId, "Deleted: $remoteId")
        }
        if (remoteId in failFetchIds) {
            throw BackendException.TransientServer(503, "Offline")
        }
        return docById[remoteId] ?: (laterDocs + archiveDocs).firstOrNull { it.remoteId == remoteId }
    }

    override suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? {
        fetchFullArticleCalls.add(remoteId to cachedExtractedUrl)
        onFetchDocumentHook?.invoke(remoteId)
        if (remoteId in failFetchIds) {
            throw BackendException.TransientServer(503, "Failed full text fetch")
        }
        return fullArticleById[remoteId]
    }
}

open class FakeBooksBackend(
    override val capabilities: BackendCapabilities = TEST_READWISE_BOOKS_CAPS,
    var books: List<NormalizedBook> = emptyList(),
    val docById: MutableMap<String, NormalizedDocument> = mutableMapOf(),
    val rawDownloadUrlByDocId: MutableMap<String, String?> = mutableMapOf(),
    val preloadedRawBookUrls: MutableMap<String, String> = mutableMapOf(),
    val failFetchIds: MutableSet<String> = mutableSetOf(),
    val deletedRemoteIds: MutableSet<String> = mutableSetOf(),
    var isAuthoritativeOverride: Boolean? = null,
    var includesAllRawBookUrlsOverride: Boolean? = null,
    var isTruncatedOverride: Boolean = false,
    var deletedOrMovedOutIds: Set<String> = emptySet(),
    var nextSyncWatermark: String? = null,
    var failSyncException: Exception? = null,
    var failSetStatusException: Exception? = null,
    var failUpdateProgressException: Exception? = null,
    var failCreateSessionException: Exception? = null,
    var failSetFavoriteException: Exception? = null,
    var onSyncBooksHook: (suspend (AccountRecord, TabSyncState?, Boolean) -> Unit)? = null,
    var onFetchDocumentHook: (suspend (String) -> Unit)? = null,
    var refreshUrlHandler: (suspend (String) -> String?)? = null,
) : BooksBackend {
    data class BookStatusCall(
        val remoteDocId: String,
        val remoteBookId: String?,
        val title: String,
        val author: String?,
        val shelf: NormalizedBookShelf,
        val targetProgress: Float?,
        val finishedAtIso: String?,
    )

    val syncCalls = ArrayList<Triple<AccountId, String?, Boolean>>()
    val setBookStatusCalls = ArrayList<BookStatusCall>()
    val progressUpdates = ArrayList<Pair<String, Float>>()
    val favoriteCalls = ArrayList<Triple<String, Boolean, String>>()
    val recordedSessions = ArrayList<BookSessionRecord>()
    val refreshedUrlDocIds = ArrayList<String>()
    val preloadCalls = ArrayList<AccountId>()
    val clearedSessionCacheAccounts = ArrayList<AccountId>()
    private var nextBookId = 500

    override suspend fun syncBooks(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        syncCycleId: String?,
        sharedMinWatermark: String?,
        includeRawBookUrlsInDelta: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): BackendSyncResult<NormalizedBook> {
        syncCalls.add(Triple(account.id, syncState?.lastSyncWatermark, forceFullSync))
        onSyncBooksHook?.invoke(account, syncState, forceFullSync)
        failSyncException?.let { throw it }

        val updatedAfterMs = syncState?.lastSyncWatermark
            ?.takeIf { !forceFullSync }
            ?.let(IsoTimestamps::parseEpochMs) ?: 0L
        val filtered = if (updatedAfterMs <= 0L) {
            books
        } else {
            books.filter { it.remoteUpdatedAtMs <= 0L || it.remoteUpdatedAtMs >= updatedAfterMs }
        }
        onProgress?.invoke(filtered.size, filtered.size)
        return BackendSyncResult(
            items = filtered,
            deletedOrMovedOutRemoteIds = deletedOrMovedOutIds,
            isAuthoritativeBookSnapshot = isAuthoritativeOverride ?: forceFullSync,
            isTruncatedBookSnapshot = isTruncatedOverride,
            includesAllRawBookUrls = includesAllRawBookUrlsOverride ?: false,
            syncWatermarkIsoOrMs = nextSyncWatermark,
        )
    }

    override suspend fun fetchBookMetadata(
        account: AccountRecord,
        remoteDocId: String,
    ): NormalizedBook? {
        onFetchDocumentHook?.invoke(remoteDocId)
        if (remoteDocId in deletedRemoteIds) {
            throw BackendException.Deleted(remoteDocId, "Deleted: $remoteDocId")
        }
        if (remoteDocId in failFetchIds) {
            throw BackendException.TransientServer(503, "Offline")
        }
        books.firstOrNull { it.remoteDocId == remoteDocId }?.let { return it }
        val doc = docById[remoteDocId] ?: return null
        return NormalizedBook(
            remoteDocId = doc.remoteId,
            remoteBookId = doc.remoteId,
            shelf = if (doc.location == NormalizedArticleLocation.ARCHIVE) {
                NormalizedBookShelf.FINISHED
            } else {
                NormalizedBookShelf.WANT_TO_READ
            },
            location = doc.location,
            title = doc.title,
            author = doc.author,
            wordCount = doc.wordCount,
            readingMinutes = doc.readingMinutes,
            coverUrl = doc.coverUrl,
            rawDownloadUrl = rawDownloadUrlByDocId[remoteDocId] ?: doc.sourceUrl,
            readingProgress = doc.readingProgress,
            isFavorite = doc.isFavorite,
            remoteUpdatedAtMs = doc.remoteUpdatedAtMs,
            addedAtMs = doc.addedAtMs,
            lastActivityAtMs = doc.lastMovedAtMs,
            opaqueTagsJson = doc.opaqueTagsJson,
        )
    }

    override suspend fun refreshBookDownloadUrl(
        account: AccountRecord,
        remoteDocId: String,
    ): String? {
        refreshedUrlDocIds.add(remoteDocId)
        onFetchDocumentHook?.invoke(remoteDocId)
        refreshUrlHandler?.let { return it(remoteDocId) }
        if (remoteDocId in deletedRemoteIds) {
            throw BackendException.Deleted(remoteDocId, "Deleted: $remoteDocId")
        }
        if (remoteDocId in failFetchIds) {
            throw BackendException.TransientServer(503, "Offline")
        }
        if (remoteDocId in rawDownloadUrlByDocId) {
            return rawDownloadUrlByDocId[remoteDocId]?.takeIf { it.isNotBlank() }
        }
        return (books.firstOrNull { it.remoteDocId == remoteDocId }?.rawDownloadUrl
            ?: docById[remoteDocId]?.sourceUrl)?.takeIf { it.isNotBlank() }
    }

    override suspend fun preloadRawBookUrls(account: AccountRecord): Map<String, String> {
        preloadCalls.add(account.id)
        return preloadedRawBookUrls.toMap()
    }

    override suspend fun setBookStatus(
        account: AccountRecord,
        remoteDocId: String,
        remoteBookId: String?,
        title: String,
        author: String?,
        shelf: NormalizedBookShelf,
        targetProgress: Float?,
        finishedAtIso: String?,
    ): String? {
        failSetStatusException?.let { throw it }
        setBookStatusCalls.add(
            BookStatusCall(
                remoteDocId = remoteDocId,
                remoteBookId = remoteBookId,
                title = title,
                author = author,
                shelf = shelf,
                targetProgress = targetProgress,
                finishedAtIso = finishedAtIso,
            ),
        )
        return remoteBookId ?: "${nextBookId++}"
    }

    var updateProgressHandler: ((remoteDocId: String, progress: Float, localUpdatedAtMs: Long) -> RemoteProgressState?)? = null

    override suspend fun updateBookProgress(
        account: AccountRecord,
        remoteDocId: String,
        progress: Float,
        localUpdatedAtMs: Long,
    ): RemoteProgressState? {
        failUpdateProgressException?.let { throw it }
        progressUpdates.add(remoteDocId to progress)
        return updateProgressHandler?.invoke(remoteDocId, progress, localUpdatedAtMs)
    }

    override suspend fun setFavorite(
        account: AccountRecord,
        remoteDocId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String,
    ): String? {
        failSetFavoriteException?.let { throw it }
        favoriteCalls.add(Triple(remoteDocId, isFavorite, knownOpaqueTagsJson))
        return knownOpaqueTagsJson
    }

    override suspend fun recordReadingSession(
        account: AccountRecord,
        session: BookSessionRecord,
    ): String? {
        failCreateSessionException?.let { throw it }
        recordedSessions.add(session)
        return session.remoteBookId ?: "${nextBookId++}"
    }

    override fun clearSessionCache(accountId: AccountId) {
        clearedSessionCacheAccounts.add(accountId)
    }
}

class FakeBackendProvider(
    override val descriptor: BackendDescriptor,
    private val feed: FeedBackend? = null,
    private val later: LaterBackend? = null,
    private val books: BooksBackend? = null,
    var authHandler: suspend (AuthSubmission) -> AuthVerificationResult = { sub ->
        when (sub) {
            is AuthSubmission.Token -> {
                val clean = sanitizeToken(sub.rawToken)
                AuthVerificationResult.Success(
                    displayLabel = maskReadwiseToken(clean),
                    serverHost = null,
                    credentials = AuthCredentials.ReadwiseToken(clean, sha256Hex(clean)),
                )
            }
            is AuthSubmission.Basic -> AuthVerificationResult.Success(
                displayLabel = sub.email,
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic(sub.email, sub.password),
            )
            is AuthSubmission.GReader -> AuthVerificationResult.Success(
                displayLabel = "${sub.username} (${sub.preset.label})",
                serverHost = sub.serverUrl.toHttpUrlOrNull()?.host,
                credentials = AuthCredentials.GReaderAuth(
                    preset = sub.preset,
                    serverBaseUrl = sub.serverUrl,
                    username = sub.username,
                    password = sub.password,
                    authToken = "auth_tok",
                ),
            )
            is AuthSubmission.ServerToken -> {
                val clean = sanitizeToken(sub.rawToken)
                val host = sub.serverUrl.toHttpUrlOrNull()?.host
                AuthVerificationResult.Success(
                    displayLabel = host ?: "miniflux",
                    serverHost = host,
                    credentials = AuthCredentials.MinifluxAuth(
                        serverBaseUrl = sub.serverUrl.trim().trimEnd('/'),
                        username = "alice",
                        apiToken = clean,
                    ),
                )
            }
        }
    },
) : ReaderBackendProvider {
    override suspend fun authenticate(input: AuthSubmission): AuthVerificationResult = authHandler(input)
    override fun feedBackend(): FeedBackend? = feed
    override fun laterBackend(): LaterBackend? = later
    override fun booksBackend(): BooksBackend? = books
}

class FakeBackendRegistry(
    providers: List<ReaderBackendProvider>,
) : BackendRegistry {
    private val byType = providers.associateBy { it.descriptor.provider }.toMutableMap()

    fun register(provider: ReaderBackendProvider) {
        byType[provider.descriptor.provider] = provider
    }

    override fun allDescriptors(): List<BackendDescriptor> =
        byType.values.map { it.descriptor }

    override fun descriptorsForTab(tab: TabSlot): List<BackendDescriptor> =
        allDescriptors().filter { tab in it.supportedTabs }

    override fun providerFor(type: ProviderType): ReaderBackendProvider =
        byType[type] ?: throw IllegalArgumentException("Unregistered provider: $type")

    companion object {
        fun readwiseOnly(
            feedBackend: FeedBackend,
            laterBackend: LaterBackend,
            booksBackend: BooksBackend,
            authHandler: (suspend (AuthSubmission) -> AuthVerificationResult)? = null,
        ): FakeBackendRegistry {
            val desc = BackendDescriptor(
                provider = ProviderType.READWISE,
                displayName = ProviderType.READWISE.displayName,
                supportedTabs = ProviderType.READWISE.supportedTabs,
                authSpec = AuthSpec.TokenAuth(
                    tokenLabel = "ACCESS TOKEN",
                    helperText = "https://readwise.io/access_token",
                    allowPasteButton = true,
                ),
                capabilitiesByTab = mapOf(
                    TabSlot.FEED to feedBackend.capabilities,
                    TabSlot.LATER to laterBackend.capabilities,
                    TabSlot.BOOKS to booksBackend.capabilities,
                ),
            )
            val provider = if (authHandler != null) {
                FakeBackendProvider(desc, feedBackend, laterBackend, booksBackend, authHandler)
            } else {
                FakeBackendProvider(desc, feedBackend, laterBackend, booksBackend)
            }
            return FakeBackendRegistry(listOf(provider))
        }
    }
}
