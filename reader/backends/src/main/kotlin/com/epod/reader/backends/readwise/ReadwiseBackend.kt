package com.epod.reader.backends.readwise

import com.epod.reader.backends.api.BooksBackend
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.LaterBackend
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.SyncCycleCache
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.BookSessionRecord
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.RemotePageBatch
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.SavedRemoteDoc
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

internal class ReadwiseBackend(
    private val apiClient: ReadwiseReaderApiClient,
    private val mcpClient: ReadwiseMcpClient,
    private val accountExtrasStore: AccountExtrasReader? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxPreloadedHtmlChars: Int = MAX_PRELOADED_HTML_CHARS,
) {
    private val feedCapabilitiesImpl = FEED_CAPABILITIES
    private val laterCapabilitiesImpl = LATER_CAPABILITIES
    private val booksCapabilitiesImpl = BOOKS_CAPABILITIES

    fun feedCapabilities(): BackendCapabilities = feedCapabilitiesImpl
    fun laterCapabilities(): BackendCapabilities = laterCapabilitiesImpl
    fun booksCapabilities(): BackendCapabilities = booksCapabilitiesImpl

    fun asFeedBackend(): FeedBackend = object : FeedBackend {
        override val capabilities: BackendCapabilities = feedCapabilitiesImpl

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
        ) = this@ReadwiseBackend.syncFeed(
            account = account,
            syncState = syncState,
            forceFullSync = forceFullSync,
            feedWindowCutoffMs = feedWindowCutoffMs,
            syncCycleId = syncCycleId,
            sharedMinWatermark = sharedMinWatermark,
            includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
            onProgress = onProgress,
        )

        override suspend fun loadMoreFeedHistory(
            account: AccountRecord,
            syncState: TabSyncState,
            knownRemoteIds: Set<String>,
            localFeedCount: Int,
        ) = this@ReadwiseBackend.loadMoreFeedHistory(account, syncState, knownRemoteIds, localFeedCount)

        override suspend fun bulkSetSeen(
            account: AccountRecord,
            remoteIds: List<String>,
            seen: Boolean,
        ) = this@ReadwiseBackend.bulkSetSeen(account, remoteIds, seen)

        override suspend fun setFavorite(
            account: AccountRecord,
            remoteId: String,
            isFavorite: Boolean,
            knownOpaqueTagsJson: String,
        ) = this@ReadwiseBackend.setFavorite(account, remoteId, isFavorite, knownOpaqueTagsJson)

        override suspend fun updateProgress(
            account: AccountRecord,
            remoteId: String,
            progress: Float,
            localUpdatedAtMs: Long,
        ): RemoteProgressState? = this@ReadwiseBackend.updateProgress(account, remoteId, progress, localUpdatedAtMs)

        override suspend fun fetchArticleHtml(
            account: AccountRecord,
            remoteId: String,
        ) = this@ReadwiseBackend.fetchArticleHtml(account, remoteId)
    }

    fun asLaterBackend(): LaterBackend = object : LaterBackend {
        override val capabilities: BackendCapabilities = laterCapabilitiesImpl

        override suspend fun syncLaterAndArchive(
            account: AccountRecord,
            syncState: TabSyncState?,
            forceFullSync: Boolean,
            includeHtmlContent: Boolean,
            syncCycleId: String?,
            sharedMinWatermark: String?,
            includeRawBookUrlsInDelta: Boolean,
            onProgress: ((loaded: Int, total: Int) -> Unit)?,
        ) = this@ReadwiseBackend.syncLaterAndArchive(
            account = account,
            syncState = syncState,
            forceFullSync = forceFullSync,
            includeHtmlContent = includeHtmlContent,
            syncCycleId = syncCycleId,
            sharedMinWatermark = sharedMinWatermark,
            includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
            onProgress = onProgress,
        )

        override suspend fun loadMoreArchive(
            account: AccountRecord,
            syncState: TabSyncState,
        ) = this@ReadwiseBackend.loadMoreArchive(account, syncState)

        override suspend fun saveUrl(
            account: AccountRecord,
            url: String,
            syncState: TabSyncState?,
            metadata: SaveUrlMetadata?,
        ) = this@ReadwiseBackend.saveUrl(account, url, syncState, metadata)

        override suspend fun moveToLater(
            account: AccountRecord,
            remoteId: String,
            fromFeedInPlace: Boolean,
        ) = this@ReadwiseBackend.moveToLater(account, remoteId, fromFeedInPlace)

        override suspend fun archiveArticle(
            account: AccountRecord,
            remoteId: String,
        ) = this@ReadwiseBackend.archiveArticle(account, remoteId)

        override suspend fun bulkSetSeen(
            account: AccountRecord,
            remoteIds: List<String>,
            seen: Boolean,
        ) = this@ReadwiseBackend.bulkSetSeen(account, remoteIds, seen)

        override suspend fun setFavorite(
            account: AccountRecord,
            remoteId: String,
            isFavorite: Boolean,
            knownOpaqueTagsJson: String,
        ) = this@ReadwiseBackend.setFavorite(account, remoteId, isFavorite, knownOpaqueTagsJson)

        override suspend fun updateProgress(
            account: AccountRecord,
            remoteId: String,
            progress: Float,
            localUpdatedAtMs: Long,
        ): RemoteProgressState? = this@ReadwiseBackend.updateProgress(account, remoteId, progress, localUpdatedAtMs)

        override suspend fun fetchArticleHtml(
            account: AccountRecord,
            remoteId: String,
        ) = this@ReadwiseBackend.fetchArticleHtml(account, remoteId)
    }

    fun asBooksBackend(): BooksBackend = object : BooksBackend {
        override val capabilities: BackendCapabilities = booksCapabilitiesImpl

        override suspend fun syncBooks(
            account: AccountRecord,
            syncState: TabSyncState?,
            forceFullSync: Boolean,
            syncCycleId: String?,
            sharedMinWatermark: String?,
            includeRawBookUrlsInDelta: Boolean,
            onProgress: ((loaded: Int, total: Int) -> Unit)?,
        ) = this@ReadwiseBackend.syncBooks(
            account = account,
            syncState = syncState,
            forceFullSync = forceFullSync,
            syncCycleId = syncCycleId,
            sharedMinWatermark = sharedMinWatermark,
            includeRawBookUrlsInDelta = includeRawBookUrlsInDelta,
            onProgress = onProgress,
        )

        override suspend fun fetchBookMetadata(
            account: AccountRecord,
            remoteDocId: String,
        ) = this@ReadwiseBackend.fetchBookMetadata(account, remoteDocId)

        override suspend fun refreshBookDownloadUrl(
            account: AccountRecord,
            remoteDocId: String,
        ) = this@ReadwiseBackend.refreshBookDownloadUrl(account, remoteDocId)

        override suspend fun preloadRawBookUrls(
            account: AccountRecord,
        ) = this@ReadwiseBackend.preloadRawBookUrls(account)

        override suspend fun setBookStatus(
            account: AccountRecord,
            remoteDocId: String,
            remoteBookId: String?,
            title: String,
            author: String?,
            shelf: NormalizedBookShelf,
            targetProgress: Float?,
            finishedAtIso: String?,
        ) = this@ReadwiseBackend.setBookStatus(
            account = account,
            remoteDocId = remoteDocId,
            remoteBookId = remoteBookId,
            title = title,
            author = author,
            shelf = shelf,
            targetProgress = targetProgress,
            finishedAtIso = finishedAtIso,
        )

        override suspend fun updateBookProgress(
            account: AccountRecord,
            remoteDocId: String,
            progress: Float,
            localUpdatedAtMs: Long,
        ): RemoteProgressState? =
            this@ReadwiseBackend.updateBookProgress(account, remoteDocId, progress, localUpdatedAtMs)

        override suspend fun setFavorite(
            account: AccountRecord,
            remoteDocId: String,
            isFavorite: Boolean,
            knownOpaqueTagsJson: String,
        ) = this@ReadwiseBackend.setFavorite(account, remoteDocId, isFavorite, knownOpaqueTagsJson)

        override suspend fun recordReadingSession(
            account: AccountRecord,
            session: BookSessionRecord,
        ) = this@ReadwiseBackend.recordReadingSession(account, session)

        override fun clearSessionCache(accountId: AccountId) =
            this@ReadwiseBackend.clearSessionCache(accountId)
    }

    private data class DeltaCacheKey(
        val accountId: AccountId,
        val syncCycleId: String,
    )

    private data class CachedDeltaSnapshot(
        val withRawSourceUrl: Boolean,
        val docs: List<ReaderApiDocument>,
        val truncated: Boolean,
    )

    @Serializable
    private data class ReadwiseAccountExtras(
        val favoriteTagBackfillV1Done: Boolean = false,
    )

    private val deltaCycleCache = SyncCycleCache<DeltaCacheKey, CachedDeltaSnapshot>(
        maxEntries = MAX_DELTA_CACHE_ENTRIES,
        sameScope = { existing, incoming -> existing.accountId == incoming.accountId },
    )
    private val mcpBooksCacheByAccount = ConcurrentHashMap<AccountId, List<ReadwiseBook>>()
    private val completedFavoriteBackfillAccounts = ConcurrentHashMap.newKeySet<AccountId>()
    private val favoriteBackfillMutexByAccount = ConcurrentHashMap<AccountId, Mutex>()

    internal suspend fun ensureFavoriteTagBackfill(account: AccountRecord) {
        val store = accountExtrasStore ?: return
        if (account.id in completedFavoriteBackfillAccounts) return
        if (readAccountExtras(store, account.id).favoriteTagBackfillV1Done) {
            completedFavoriteBackfillAccounts.add(account.id)
            return
        }
        val mutex = favoriteBackfillMutexByAccount.computeIfAbsent(account.id) { Mutex() }
        mutex.withLock {
            if (account.id in completedFavoriteBackfillAccounts) return@withLock
            if (readAccountExtras(store, account.id).favoriteTagBackfillV1Done) {
                completedFavoriteBackfillAccounts.add(account.id)
                return@withLock
            }
            try {
                val batch = apiClient.listDocumentsBatch(
                    account = account,
                    tag = ReadwiseTags.LEGACY_FAVORITES_TAG,
                    withHtmlContent = false,
                    maxPages = FAVORITE_BACKFILL_MAX_PAGES,
                )
                for (doc in batch.documents) {
                    if (doc.id.isBlank()) continue
                    val currentTags = doc.parsedTagNames()
                    if (!ReadwiseTags.hasLegacyFavoriteTag(currentTags)) continue
                    val targetTags = ReadwiseTags.replaceLegacyFavoriteTag(currentTags)
                    try {
                        apiClient.updateDocument(
                            account = account,
                            docId = doc.id,
                            tags = targetTags,
                        )
                    } catch (_: BackendException.Deleted) {
                        // Document was deleted remotely; skip cleanly and continue.
                    } catch (err: BackendException.PermanentProtocol) {
                        if (err.statusCode != 404 && err.statusCode != 410) throw err
                    }
                }
                if (!batch.truncated) {
                    val encoded = SharedJson.json.encodeToString(
                        ReadwiseAccountExtras.serializer(),
                        ReadwiseAccountExtras(favoriteTagBackfillV1Done = true),
                    )
                    store.setAccountExtrasJson(account.id, encoded)
                    completedFavoriteBackfillAccounts.add(account.id)
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                throw err
            } catch (_: BackendException) {
                // Best-effort backfill: allow normal sync to proceed and retry next sync.
            } catch (_: IOException) {
                // Best-effort backfill: allow normal sync to proceed and retry next sync.
            }
        }
    }

    private fun readAccountExtras(
        store: AccountExtrasReader,
        accountId: AccountId,
    ): ReadwiseAccountExtras {
        val raw = store.getAccountExtrasJson(accountId)
        if (raw.isBlank()) return ReadwiseAccountExtras()
        return runCatching {
            SharedJson.json.decodeFromString(ReadwiseAccountExtras.serializer(), raw)
        }.getOrDefault(ReadwiseAccountExtras())
    }

    suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = false,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument> {
        ensureFavoriteTagBackfill(account)
        val syncStartedMs = nowMs()
        val isInitialFullSweep = isInitialOrForcedArticleFullSweep(syncState, forceFullSync)
        val watermarkIso = IsoTimestamps.formatEpochMs(syncStartedMs)

        if (isInitialFullSweep) {
            val feedBatch = apiClient.listDocumentsBatch(
                account = account,
                location = LOC_FEED,
                updatedAfter = IsoTimestamps.formatEpochMs(feedWindowCutoffMs),
                withHtmlContent = false,
                onProgress = onProgress,
            )
            val normalized = feedBatch.documents
                .asSequence()
                .filter(::isArticleCandidate)
                .map { it.toNormalizedArticle(TabSlot.FEED, NormalizedArticleLocation.FEED) }
                .toList()
            return BackendSyncResult(
                items = normalized,
                authoritativeLocations = setOf(NormalizedArticleLocation.FEED),
                truncatedLocations = if (feedBatch.truncated) {
                    setOf(NormalizedArticleLocation.FEED)
                } else {
                    emptySet()
                },
                syncWatermarkIsoOrMs = if (feedBatch.truncated) syncState?.lastSyncWatermark else watermarkIso,
            )
        }

        val updatedAfter = computeDeltaUpdatedAfter(sharedMinWatermark ?: syncState?.lastSyncWatermark)
        val delta = getOrFetchDeltaDocs(
            account = account,
            syncCycleId = syncCycleId,
            updatedAfter = updatedAfter,
            withRawSourceUrl = includeRawBookUrlsInDelta,
            onProgress = onProgress,
        )

        val items = ArrayList<NormalizedDocument>()
        val movedOutIds = HashSet<String>()
        for (doc in delta.docs) {
            if (!isArticleCandidate(doc)) continue
            when (doc.location?.trim()?.lowercase()) {
                LOC_FEED -> items.add(doc.toNormalizedArticle(TabSlot.FEED, NormalizedArticleLocation.FEED))
                else -> movedOutIds.add(doc.id)
            }
        }
        return BackendSyncResult(
            items = items,
            deletedOrMovedOutRemoteIds = movedOutIds,
            authoritativeLocations = emptySet(),
            truncatedLocations = if (delta.truncated) {
                setOf(NormalizedArticleLocation.FEED)
            } else {
                emptySet()
            },
            syncWatermarkIsoOrMs = if (delta.truncated) syncState?.lastSyncWatermark else watermarkIso,
        )
    }

    suspend fun syncLaterAndArchive(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        includeHtmlContent: Boolean,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = false,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument> {
        ensureFavoriteTagBackfill(account)
        val syncStartedMs = nowMs()
        val watermarkIso = IsoTimestamps.formatEpochMs(syncStartedMs)
        val isBootstrapOrForced = isInitialOrForcedArticleFullSweep(syncState, forceFullSync)
        val isRoutine24hFull = !isBootstrapOrForced && isFullIntervalDue(syncState, syncStartedMs)

        if (isBootstrapOrForced || isRoutine24hFull) {
            val laterBatch = apiClient.listDocumentsBatch(
                account = account,
                location = LOC_LATER,
                withHtmlContent = false,
                onProgress = onProgress,
            )
            val laterTruncated = laterBatch.truncated
            val laterArticleDocs = ArrayList<ReaderApiDocument>()
            val merged = LinkedHashMap<String, NormalizedDocument>()
            for (doc in laterBatch.documents) {
                if (isArticleCandidate(doc)) {
                    laterArticleDocs.add(doc)
                    merged[doc.id] = doc.toNormalizedArticle(TabSlot.LATER, NormalizedArticleLocation.LATER)
                }
            }

            var archiveBatch: ReaderPageBatch? = null
            var deltaTruncated = false
            val movedOutIds = HashSet<String>()
            if (isBootstrapOrForced) {
                val batch = apiClient.listDocumentsBatch(
                    account = account,
                    location = LOC_ARCHIVE,
                    withHtmlContent = false,
                    maxPages = INITIAL_ARCHIVE_SYNC_PAGES,
                    onProgress = onProgress,
                )
                archiveBatch = batch
                for (doc in batch.documents) {
                    if (isArticleCandidate(doc) && doc.id !in merged) {
                        merged[doc.id] = doc.toNormalizedArticle(TabSlot.LATER, NormalizedArticleLocation.ARCHIVE)
                    }
                }
            } else {
                // Routine 24h sync: Later was swept authoritatively above; keep Archive incremental via delta.
                val updatedAfter = computeDeltaUpdatedAfter(sharedMinWatermark ?: syncState?.lastSyncWatermark)
                val delta = getOrFetchDeltaDocs(
                    account = account,
                    syncCycleId = syncCycleId,
                    updatedAfter = updatedAfter,
                    withRawSourceUrl = includeRawBookUrlsInDelta,
                    onProgress = onProgress,
                )
                deltaTruncated = delta.truncated
                for (doc in delta.docs) {
                    if (!isArticleCandidate(doc)) continue
                    when (doc.location?.trim()?.lowercase()) {
                        LOC_LATER -> Unit // Authoritative Later sweep already captured latest state
                        LOC_ARCHIVE -> {
                            if (doc.id !in merged) {
                                merged[doc.id] = doc.toNormalizedArticle(
                                    TabSlot.LATER,
                                    NormalizedArticleLocation.ARCHIVE,
                                )
                            }
                        }
                        else -> movedOutIds.add(doc.id)
                    }
                }
            }

            if (includeHtmlContent && laterArticleDocs.isNotEmpty()) {
                preloadLaterArticleHtmlBestEffort(
                    account = account,
                    laterArticleDocs = laterArticleDocs,
                    merged = merged,
                )
            }

            val completedArchiveBatch = archiveBatch
            if (completedArchiveBatch != null) {
                val archiveTruncated = completedArchiveBatch.truncated
                val truncatedLocations = buildSet {
                    if (laterTruncated) add(NormalizedArticleLocation.LATER)
                    if (archiveTruncated) add(NormalizedArticleLocation.ARCHIVE)
                }
                return BackendSyncResult(
                    items = merged.values.toList(),
                    authoritativeLocations = setOf(
                        NormalizedArticleLocation.LATER,
                        NormalizedArticleLocation.ARCHIVE,
                    ),
                    truncatedLocations = truncatedLocations,
                    nextHistoryCursor = completedArchiveBatch.nextPageCursor,
                    historyInitialized = true,
                    historyExhausted = !archiveTruncated,
                    syncWatermarkIsoOrMs = if (laterTruncated) syncState?.lastSyncWatermark else watermarkIso,
                )
            }

            val truncatedLocations = buildSet {
                if (laterTruncated) add(NormalizedArticleLocation.LATER)
                if (deltaTruncated) add(NormalizedArticleLocation.ARCHIVE)
            }
            return BackendSyncResult(
                items = merged.values.toList(),
                deletedOrMovedOutRemoteIds = movedOutIds,
                authoritativeLocations = setOf(NormalizedArticleLocation.LATER),
                truncatedLocations = truncatedLocations,
                syncWatermarkIsoOrMs = if (laterTruncated || deltaTruncated) {
                    syncState?.lastSyncWatermark
                } else {
                    watermarkIso
                },
            )
        }

        // Incremental delta sync
        val updatedAfter = computeDeltaUpdatedAfter(sharedMinWatermark ?: syncState?.lastSyncWatermark)
        val delta = getOrFetchDeltaDocs(
            account = account,
            syncCycleId = syncCycleId,
            updatedAfter = updatedAfter,
            withRawSourceUrl = includeRawBookUrlsInDelta,
            onProgress = onProgress,
        )
        val merged = LinkedHashMap<String, NormalizedDocument>()
        val movedOutIds = HashSet<String>()
        for (doc in delta.docs) {
            if (!isArticleCandidate(doc)) continue
            when (doc.location?.trim()?.lowercase()) {
                LOC_LATER -> merged[doc.id] = doc.toNormalizedArticle(TabSlot.LATER, NormalizedArticleLocation.LATER)
                LOC_ARCHIVE -> merged[doc.id] = doc.toNormalizedArticle(TabSlot.LATER, NormalizedArticleLocation.ARCHIVE)
                else -> movedOutIds.add(doc.id)
            }
        }
        return BackendSyncResult(
            items = merged.values.toList(),
            deletedOrMovedOutRemoteIds = movedOutIds,
            authoritativeLocations = emptySet(),
            truncatedLocations = if (delta.truncated) {
                setOf(NormalizedArticleLocation.LATER, NormalizedArticleLocation.ARCHIVE)
            } else {
                emptySet()
            },
            syncWatermarkIsoOrMs = if (delta.truncated) syncState?.lastSyncWatermark else watermarkIso,
        )
    }

    suspend fun syncBooks(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        syncCycleId: String? = null,
        sharedMinWatermark: String? = null,
        includeRawBookUrlsInDelta: Boolean = true,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedBook> {
        ensureFavoriteTagBackfill(account)
        val syncStartedMs = nowMs()
        val watermarkIso = IsoTimestamps.formatEpochMs(syncStartedMs)
        val isFullSweep = isInitialOrForcedArticleFullSweep(syncState, forceFullSync) ||
            isFullIntervalDue(syncState, syncStartedMs)

        if (isFullSweep) {
            return performAuthoritativeBooksSweep(
                account = account,
                watermarkIso = watermarkIso,
                previousWatermark = syncState?.lastSyncWatermark,
                onProgress = onProgress,
            )
        }

        val updatedAfter = computeDeltaUpdatedAfter(sharedMinWatermark ?: syncState?.lastSyncWatermark)
        val delta = getOrFetchDeltaDocs(
            account = account,
            syncCycleId = syncCycleId,
            updatedAfter = updatedAfter,
            withRawSourceUrl = includeRawBookUrlsInDelta,
            onProgress = onProgress,
        )
        val epubs = delta.docs.filter(::isEpubCandidate)
        if (epubs.isNotEmpty()) {
            return performAuthoritativeBooksSweep(
                account = account,
                watermarkIso = watermarkIso,
                previousWatermark = syncState?.lastSyncWatermark,
                onProgress = onProgress,
            )
        }
        return BackendSyncResult(
            items = emptyList(),
            isAuthoritativeBookSnapshot = false,
            isTruncatedBookSnapshot = delta.truncated,
            syncWatermarkIsoOrMs = if (delta.truncated) syncState?.lastSyncWatermark else watermarkIso,
        )
    }

    private suspend fun performAuthoritativeBooksSweep(
        account: AccountRecord,
        watermarkIso: String,
        previousWatermark: String?,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): BackendSyncResult<NormalizedBook> {
        val epubBatch = apiClient.listDocumentsBatch(
            account = account,
            category = CATEGORY_EPUB,
            withRawSourceUrl = true,
            maxPages = ReadwiseReaderApiClient.DEFAULT_MAX_LIST_PAGES,
            onProgress = onProgress,
        )
        val mcpBooks = fetchMcpBooksBestEffort(account = account, updatedAfter = null)
        if (mcpBooks != null) {
            mcpBooksCacheByAccount[account.id] = mcpBooks
        }
        val merged = reconcileEpubsWithMcpBooks(epubBatch.documents, mcpBooks)
        return BackendSyncResult(
            items = merged,
            isAuthoritativeBookSnapshot = true,
            isTruncatedBookSnapshot = epubBatch.truncated,
            includesAllRawBookUrls = true,
            syncWatermarkIsoOrMs = if (epubBatch.truncated) previousWatermark else watermarkIso,
        )
    }

    suspend fun loadMoreFeedHistory(
        account: AccountRecord,
        syncState: TabSyncState,
        knownRemoteIds: Set<String>,
        localFeedCount: Int,
    ): RemotePageBatch<NormalizedDocument> {
        val (rawDocs, nextCursor) = if (!syncState.historyPaginationInitialized) {
            val catchupPageCap = maxOf(
                MAX_FEED_CATCHUP_PAGES,
                ((localFeedCount / ReadwiseReaderApiClient.READWISE_PAGE_SIZE) + 2)
                    .coerceAtMost(MAX_CURSOR_REWALK_PAGES),
            )
            val collected = ArrayList<ReaderApiDocument>()
            val seenCursors = HashSet<String>()
            var cursor: String? = null
            var pagesFetched = 0
            while (pagesFetched < catchupPageCap) {
                val pageBatch = apiClient.listDocumentsBatch(
                    account = account,
                    location = LOC_FEED,
                    updatedAfter = null,
                    withHtmlContent = false,
                    startCursor = cursor,
                    maxPages = 1,
                )
                pagesFetched++
                collected.addAll(pageBatch.documents)
                cursor = pageBatch.nextPageCursor
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.takeIf { seenCursors.add(it) }
                val yieldedNewCandidate = pageBatch.documents.any { doc ->
                    isArticleCandidate(doc) && doc.id !in knownRemoteIds
                }
                if (yieldedNewCandidate || cursor == null) {
                    break
                }
            }
            collected to cursor
        } else {
            val batch = try {
                apiClient.listDocumentsBatch(
                    account = account,
                    location = LOC_FEED,
                    updatedAfter = null,
                    withHtmlContent = false,
                    startCursor = syncState.historyCursor,
                    maxPages = LOAD_MORE_PAGES,
                )
            } catch (err: BackendException.PermanentProtocol) {
                if (err.statusCode != 400 && err.statusCode != 404) throw err
                rewalkStaleCursorBatch(
                    account = account,
                    location = LOC_FEED,
                    localTargetCount = localFeedCount,
                    minInitialPages = 1,
                    knownRemoteIds = knownRemoteIds,
                )
            }
            batch.documents to batch.nextPageCursor
        }

        val normalized = LinkedHashMap<String, NormalizedDocument>()
        for (doc in rawDocs) {
            if (isArticleCandidate(doc)) {
                normalized[doc.id] = doc.toNormalizedArticle(TabSlot.FEED, NormalizedArticleLocation.FEED)
            }
        }
        return RemotePageBatch(
            items = normalized.values.toList(),
            nextCursor = nextCursor,
        )
    }

    suspend fun loadMoreArchive(
        account: AccountRecord,
        syncState: TabSyncState,
    ): RemotePageBatch<NormalizedDocument> {
        val batch = if (!syncState.historyPaginationInitialized) {
            rewalkStaleCursorBatch(
                account = account,
                location = LOC_ARCHIVE,
                localTargetCount = 0,
                minInitialPages = INITIAL_ARCHIVE_SYNC_PAGES,
                knownRemoteIds = emptySet(),
            )
        } else {
            try {
                apiClient.listDocumentsBatch(
                    account = account,
                    location = LOC_ARCHIVE,
                    withHtmlContent = false,
                    startCursor = syncState.historyCursor,
                    maxPages = LOAD_MORE_PAGES,
                )
            } catch (err: BackendException.PermanentProtocol) {
                if (err.statusCode != 400 && err.statusCode != 404) throw err
                rewalkStaleCursorBatch(
                    account = account,
                    location = LOC_ARCHIVE,
                    localTargetCount = 0,
                    minInitialPages = 1,
                    knownRemoteIds = emptySet(),
                )
            }
        }

        val normalized = LinkedHashMap<String, NormalizedDocument>()
        for (doc in batch.documents) {
            if (isArticleCandidate(doc)) {
                normalized[doc.id] = doc.toNormalizedArticle(TabSlot.LATER, NormalizedArticleLocation.ARCHIVE)
            }
        }
        return RemotePageBatch(
            items = normalized.values.toList(),
            nextCursor = batch.nextPageCursor,
            reportedTotal = batch.reportedTotal,
        )
    }

    suspend fun saveUrl(
        account: AccountRecord,
        url: String,
        syncState: TabSyncState?,
        metadata: SaveUrlMetadata? = null,
    ): SavedRemoteDoc {
        val saved = apiClient.saveDocumentUrl(
            account = account,
            url = url,
            location = LOC_LATER,
            metadata = metadata,
        )
        return SavedRemoteDoc(
            remoteId = saved.id,
            canonicalUrl = saved.url.takeIf { it.isNotBlank() },
        )
    }

    suspend fun moveToLater(
        account: AccountRecord,
        remoteId: String,
        fromFeedInPlace: Boolean,
    ) {
        apiClient.updateDocument(account = account, docId = remoteId, location = LOC_LATER)
    }

    suspend fun archiveArticle(
        account: AccountRecord,
        remoteId: String,
    ) {
        apiClient.updateDocument(
            account = account,
            docId = remoteId,
            readingProgress = 1f,
            location = LOC_ARCHIVE,
        )
    }

    suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome {
        val items = remoteIds.map { id -> ReaderBulkUpdateItem(id = id, seen = seen) }
        return apiClient.bulkUpdateDocuments(account = account, updates = items)
    }

    suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String = "[]",
    ): String? {
        val remoteDoc = apiClient.fetchDocumentById(
            account = account,
            docId = remoteId,
            withHtmlContent = false,
            withRawSourceUrl = false,
        )
        val baseTags = if (remoteDoc?.tags != null) {
            remoteDoc.parsedTagNames()
        } else {
            ReadwiseTags.decodeTagsJson(knownOpaqueTagsJson)
        }
        val targetTags = ReadwiseTags.withFavoriteTag(baseTags, isFavorite)
        apiClient.updateDocument(
            account = account,
            docId = remoteId,
            tags = targetTags,
        )
        return ReadwiseTags.encodeTagsJson(targetTags)
    }

    suspend fun updateProgress(
        account: AccountRecord,
        remoteId: String,
        progress: Float,
        localUpdatedAtMs: Long = 0L,
    ): RemoteProgressState? {
        val clampedProgress = progress.coerceIn(0f, 1f)
        if (localUpdatedAtMs > 0L) {
            val remoteDoc = apiClient.fetchDocumentById(
                account = account,
                docId = remoteId,
                withHtmlContent = false,
                withRawSourceUrl = false,
            ) ?: return null
            val remoteUpdatedMs = IsoTimestamps.parseEpochMs(remoteDoc.updatedAt)
            val remoteProgress = remoteDoc.readingProgress
                .takeIf { it.isFinite() }
                ?.coerceIn(0f, 1f)
                ?: 0f
            if (remoteUpdatedMs > 0L && remoteUpdatedMs > localUpdatedAtMs) {
                return RemoteProgressState(
                    readingProgress = remoteProgress,
                    remoteUpdatedAtMs = remoteUpdatedMs,
                )
            }
            if (kotlin.math.abs(remoteProgress - clampedProgress) < PROGRESS_EQUALITY_EPSILON) {
                return null
            }
        }
        apiClient.updateDocument(
            account = account,
            docId = remoteId,
            readingProgress = clampedProgress,
        )
        return null
    }

    suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument? {
        val doc = apiClient.fetchDocumentById(
            account = account,
            docId = remoteId,
            withHtmlContent = true,
            withRawSourceUrl = false,
        ) ?: return null
        if (!isArticleCandidate(doc)) return null
        val loc = when (doc.location?.trim()?.lowercase()) {
            LOC_FEED -> NormalizedArticleLocation.FEED
            LOC_ARCHIVE -> NormalizedArticleLocation.ARCHIVE
            else -> NormalizedArticleLocation.LATER
        }
        val slot = if (loc == NormalizedArticleLocation.FEED) TabSlot.FEED else TabSlot.LATER
        return doc.toNormalizedArticle(tabSlot = slot, location = loc)
    }

    suspend fun fetchBookMetadata(
        account: AccountRecord,
        remoteDocId: String,
    ): NormalizedBook? {
        val doc = apiClient.fetchDocumentById(
            account = account,
            docId = remoteDocId,
            withHtmlContent = false,
            withRawSourceUrl = true,
        ) ?: return null
        return doc.toNormalizedBook(matchedBook = null)
    }

    suspend fun refreshBookDownloadUrl(
        account: AccountRecord,
        remoteDocId: String,
    ): String? {
        val doc = apiClient.fetchDocumentById(
            account = account,
            docId = remoteDocId,
            withHtmlContent = false,
            withRawSourceUrl = true,
        ) ?: throw BackendException.Deleted(
            remoteId = remoteDocId,
            message = "Book $remoteDocId no longer exists on Readwise",
        )
        return PlainTextSanitizer.sanitizeHttpUrl(doc.rawSourceUrl)
    }

    suspend fun preloadRawBookUrls(
        account: AccountRecord,
    ): Map<String, String> {
        val docs = apiClient.listAllDocuments(
            account = account,
            category = CATEGORY_EPUB,
            withRawSourceUrl = true,
            maxPages = ReadwiseReaderApiClient.DEFAULT_MAX_LIST_PAGES,
        )
        val map = LinkedHashMap<String, String>(docs.size)
        for (doc in docs) {
            val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(doc.rawSourceUrl)
            if (doc.id.isNotBlank() && cleanUrl != null) {
                map[doc.id] = cleanUrl
            }
        }
        return map
    }

    suspend fun setBookStatus(
        account: AccountRecord,
        remoteDocId: String,
        remoteBookId: String?,
        title: String,
        author: String?,
        shelf: NormalizedBookShelf,
        targetProgress: Float?,
        finishedAtIso: String?,
    ): String? {
        val targetLocation = when (shelf) {
            NormalizedBookShelf.FINISHED -> LOC_ARCHIVE
            NormalizedBookShelf.WANT_TO_READ,
            NormalizedBookShelf.CURRENTLY_READING,
            NormalizedBookShelf.DID_NOT_FINISH,
            -> LOC_LATER
        }
        val resolvedProgress = when {
            shelf == NormalizedBookShelf.FINISHED -> 1f
            targetProgress != null && targetProgress.isFinite() -> targetProgress.coerceIn(0f, 1f)
            else -> null
        }
        apiClient.updateDocument(
            account = account,
            docId = remoteDocId,
            readingProgress = resolvedProgress,
            location = targetLocation,
        )
        val resolvedBookId = resolveOrCreateBookId(
            account = account,
            remoteDocId = remoteDocId,
            explicitBookId = remoteBookId,
            title = title,
            author = author,
        )
        val mcpShelf = shelf.toReadwiseShelf()
        mcpClient.updateBook(
            account = account,
            bookId = resolvedBookId,
            shelf = mcpShelf,
            pageCount = null,
            finishedReadingAt = if (shelf == NormalizedBookShelf.FINISHED) finishedAtIso else null,
        )
        return resolvedBookId
    }

    suspend fun updateBookProgress(
        account: AccountRecord,
        remoteDocId: String,
        progress: Float,
        localUpdatedAtMs: Long = 0L,
    ): RemoteProgressState? = updateProgress(account, remoteDocId, progress, localUpdatedAtMs)

    suspend fun recordReadingSession(
        account: AccountRecord,
        session: BookSessionRecord,
    ): String? {
        val resolvedBookId = resolveOrCreateBookId(
            account = account,
            remoteDocId = session.remoteDocId,
            explicitBookId = session.remoteBookId,
            title = session.title,
            author = session.author,
        )
        mcpClient.createSession(
            account = account,
            bookId = resolvedBookId,
            session = session,
        )
        return resolvedBookId
    }

    fun clearSessionCache(accountId: AccountId) {
        mcpClient.clearSession(accountId)
        mcpBooksCacheByAccount.remove(accountId)
        completedFavoriteBackfillAccounts.remove(accountId)
    }

    private suspend fun preloadLaterArticleHtmlBestEffort(
        account: AccountRecord,
        laterArticleDocs: List<ReaderApiDocument>,
        merged: LinkedHashMap<String, NormalizedDocument>,
    ) {
        val targetIdsByCategory = LinkedHashMap<String, MutableSet<String>>()
        for (doc in laterArticleDocs) {
            val category = doc.category?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: continue
            if (category == CATEGORY_PDF) continue
            targetIdsByCategory.getOrPut(category) { HashSet() }.add(doc.id)
        }
        val eligibleCategories = targetIdsByCategory.entries
            .filter { it.value.size >= MIN_BULK_HTML_CATEGORY_COUNT }
            .sortedWith(
                compareByDescending<Map.Entry<String, Set<String>>> { it.value.size }
                    .thenBy { it.key },
            )
        if (eligibleCategories.isEmpty()) return

        var totalPreloadedChars = 0
        fun hasPageFetchHeadroom(): Boolean {
            if (totalPreloadedChars >= maxPreloadedHtmlChars) return false
            if (maxPreloadedHtmlChars > MIN_REMAINING_PRELOAD_BUDGET_CHARS &&
                (maxPreloadedHtmlChars - totalPreloadedChars) < MIN_REMAINING_PRELOAD_BUDGET_CHARS
            ) {
                return false
            }
            return true
        }

        for ((category, targetIds) in eligibleCategories) {
            if (!hasPageFetchHeadroom()) break
            val seenCursors = HashSet<String>()
            var cursor: String? = null
            var pageCount = 0
            var remainingTargetCount = targetIds.size
            while (pageCount < MAX_PRELOAD_HTML_PAGES_PER_CATEGORY && remainingTargetCount > 0) {
                if (!hasPageFetchHeadroom()) break
                val page = try {
                    apiClient.listDocuments(
                        account = account,
                        location = LOC_LATER,
                        category = category,
                        withHtmlContent = true,
                        pageCursor = cursor,
                    )
                } catch (err: CancellationException) {
                    throw err
                } catch (err: BackendException.Unauthorized) {
                    throw err
                } catch (_: BackendException.RateLimited) {
                    return
                } catch (_: BackendException.Network) {
                    return
                } catch (_: BackendException) {
                    break
                }
                pageCount++
                for (doc in page.results) {
                    if (doc.id !in targetIds) continue
                    val existing = merged[doc.id] ?: continue
                    if (existing.location != NormalizedArticleLocation.LATER || existing.htmlContent != null) {
                        continue
                    }
                    val inlineHtml = doc.htmlContent?.takeIf { it.isNotBlank() } ?: continue
                    if (inlineHtml.length > MAX_SINGLE_PRELOADED_HTML_CHARS) continue
                    if (totalPreloadedChars.toLong() + inlineHtml.length.toLong() > maxPreloadedHtmlChars.toLong()) {
                        continue
                    }
                    merged[doc.id] = existing.copy(
                        htmlContent = inlineHtml,
                        isFullTextContent = true,
                    )
                    totalPreloadedChars += inlineHtml.length
                    remainingTargetCount--
                }
                cursor = page.nextPageCursor
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.takeIf { seenCursors.add(it) }
                if (cursor == null || remainingTargetCount <= 0) break
            }
        }
    }

    private suspend fun getOrFetchDeltaDocs(
        account: AccountRecord,
        syncCycleId: String?,
        updatedAfter: String,
        withRawSourceUrl: Boolean,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): CachedDeltaSnapshot {
        val cycleId = syncCycleId?.takeIf { it.isNotBlank() }
            ?: run {
                val batch = apiClient.listDocumentsBatch(
                    account = account,
                    updatedAfter = updatedAfter,
                    withHtmlContent = false,
                    withRawSourceUrl = withRawSourceUrl,
                    onProgress = onProgress,
                )
                return CachedDeltaSnapshot(
                    withRawSourceUrl = withRawSourceUrl,
                    docs = batch.documents,
                    truncated = batch.truncated,
                )
            }

        return deltaCycleCache.getOrFetch(
            key = DeltaCacheKey(account.id, cycleId),
            isValueCompatible = { cached -> !withRawSourceUrl || cached.withRawSourceUrl },
            inFlightMetadata = withRawSourceUrl,
            isInFlightCompatible = { inFlightWithRaw ->
                !withRawSourceUrl || (inFlightWithRaw as? Boolean == true)
            },
        ) {
            val batch = apiClient.listDocumentsBatch(
                account = account,
                updatedAfter = updatedAfter,
                withHtmlContent = false,
                withRawSourceUrl = withRawSourceUrl,
                onProgress = onProgress,
            )
            CachedDeltaSnapshot(
                withRawSourceUrl = withRawSourceUrl,
                docs = batch.documents,
                truncated = batch.truncated,
            )
        }
    }

    private suspend fun rewalkStaleCursorBatch(
        account: AccountRecord,
        location: String,
        localTargetCount: Int,
        minInitialPages: Int,
        knownRemoteIds: Set<String>,
    ): ReaderPageBatch {
        val initialPages = maxOf(
            minInitialPages,
            (localTargetCount / ReadwiseReaderApiClient.READWISE_PAGE_SIZE) + 1,
        ).coerceIn(1, MAX_CURSOR_REWALK_PAGES)

        val firstPass = apiClient.listDocumentsBatch(
            account = account,
            location = location,
            updatedAfter = null,
            withHtmlContent = false,
            startCursor = null,
            maxPages = initialPages,
        )
        val combined = ArrayList<ReaderApiDocument>(firstPass.documents)
        var nextCursor = firstPass.nextPageCursor
        var totalPagesFetched = initialPages
        val seenCursors = HashSet<String>()
        if (nextCursor != null) {
            seenCursors.add(nextCursor)
        }

        var extraPages = 0
        while (nextCursor != null &&
            totalPagesFetched < MAX_CURSOR_REWALK_PAGES &&
            extraPages < MAX_STALE_CURSOR_EXTRA_PAGES &&
            combined.none { isArticleCandidate(it) && it.id !in knownRemoteIds }
        ) {
            val extra = apiClient.listDocumentsBatch(
                account = account,
                location = location,
                updatedAfter = null,
                withHtmlContent = false,
                startCursor = nextCursor,
                maxPages = 1,
            )
            combined.addAll(extra.documents)
            nextCursor = extra.nextPageCursor
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.takeIf { seenCursors.add(it) }
            totalPagesFetched++
            extraPages++
        }

        return ReaderPageBatch(
            documents = combined,
            nextPageCursor = nextCursor,
            reportedTotal = firstPass.reportedTotal,
        )
    }

    private suspend fun fetchMcpBooksBestEffort(
        account: AccountRecord,
        updatedAfter: String?,
    ): List<ReadwiseBook>? =
        try {
            mcpClient.listBooks(account = account, updatedAfter = updatedAfter)
        } catch (err: CancellationException) {
            throw err
        } catch (err: BackendException.Unauthorized) {
            throw err
        } catch (_: Exception) {
            null
        }

    private suspend fun resolveOrCreateBookId(
        account: AccountRecord,
        remoteDocId: String,
        explicitBookId: String?,
        title: String,
        author: String?,
    ): String {
        if (!explicitBookId.isNullOrBlank()) return explicitBookId
        val books = mcpBooksCacheByAccount[account.id]
            ?: mcpClient.listBooks(account = account).also { mcpBooksCacheByAccount[account.id] = it }
        val matched = books.firstOrNull { it.readerDocId == remoteDocId }
            ?: books.firstOrNull { book ->
                titlesMatch(book.title, title) && authorsCompatible(book.author, author)
            }
        if (matched != null) return matched.id

        val created = mcpClient.createBook(
            account = account,
            title = title.trim().ifEmpty { "Untitled Book" },
            author = author?.trim()?.takeIf { it.isNotEmpty() },
        )
        mcpBooksCacheByAccount[account.id] = (mcpBooksCacheByAccount[account.id].orEmpty() + created)
        return created.id
    }

    private fun reconcileEpubsWithMcpBooks(
        epubs: List<ReaderApiDocument>,
        mcpBooks: List<ReadwiseBook>?,
    ): List<NormalizedBook> {
        val usedBookIds = HashSet<String>()
        val result = ArrayList<NormalizedBook>(epubs.size)
        for (epub in epubs) {
            if (!isEpubCandidate(epub)) continue
            val matched = mcpBooks?.let { matchReadwiseBook(epub, it, usedBookIds) }
            if (matched != null) {
                usedBookIds.add(matched.id)
            }
            result.add(epub.toNormalizedBook(matched))
        }
        return result
    }

    private fun matchReadwiseBook(
        epub: ReaderApiDocument,
        books: List<ReadwiseBook>,
        usedBookIds: Set<String>,
    ): ReadwiseBook? {
        val available = books.filter { it.id !in usedBookIds }
        if (available.isEmpty()) return null
        available.firstOrNull { it.readerDocId == epub.id }?.let { return it }
        val epubTitle = epub.title.orEmpty()
        val epubAuthor = epub.author.orEmpty()
        if (epubTitle.isNotBlank()) {
            available.firstOrNull { b ->
                titlesMatch(b.title, epubTitle) && authorsCompatible(b.author, epubAuthor)
            }?.let { return it }
        }
        return null
    }

    private fun ReaderApiDocument.toNormalizedArticle(
        tabSlot: TabSlot,
        location: NormalizedArticleLocation,
    ): NormalizedDocument {
        val tagsList = parsedTagNames()
        val sanitizedTitle = PlainTextSanitizer.sanitizeTitle(title).ifEmpty { "Untitled Article" }
        val sanitizedAuthor = PlainTextSanitizer.sanitizeAuthor(author)
        val sanitizedSourceName = extractSourceName(this, sanitizedAuthor)
        val sanitizedCoverUrl = PlainTextSanitizer.sanitizeHttpUrl(imageUrl)
        val sanitizedSourceUrl = PlainTextSanitizer.sanitizeHttpUrl(sourceUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(url)
        val addedMs = IsoTimestamps.parseEpochMs(savedAt ?: createdAt)
        val publishedMs = resolvedPublishedAtMs().takeIf { it > 0L } ?: addedMs
        val updatedMs = IsoTimestamps.parseEpochMs(updatedAt)
        val lastMovedMs = IsoTimestamps.parseEpochMs(lastMovedAt)
        val inlineHtml = htmlContent?.takeIf { it.isNotBlank() }

        return NormalizedDocument(
            remoteId = id,
            tabSlot = tabSlot,
            location = location,
            title = sanitizedTitle,
            author = sanitizedAuthor,
            sourceName = sanitizedSourceName,
            summary = normalizedSummary(),
            wordCount = wordCount ?: 0,
            readingMinutes = estimatedReadingMinutes(),
            coverUrl = sanitizedCoverUrl,
            sourceUrl = sanitizedSourceUrl,
            htmlContent = inlineHtml,
            isFullTextContent = inlineHtml != null,
            isSeen = !firstOpenedAt.isNullOrBlank(),
            seenAtMs = IsoTimestamps.parseEpochMs(firstOpenedAt),
            readingProgress = readingProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f,
            isFavorite = ReadwiseTags.hasFavoriteTag(tagsList),
            remoteUpdatedAtMs = updatedMs,
            addedAtMs = addedMs,
            publishedAtMs = publishedMs,
            lastMovedAtMs = lastMovedMs,
            opaqueTagsJson = ReadwiseTags.encodeTagsJson(tagsList),
        )
    }

    private fun ReaderApiDocument.toNormalizedBook(
        matchedBook: ReadwiseBook?,
    ): NormalizedBook {
        val tagsList = parsedTagNames()
        val shelf = matchedBook?.toNormalizedShelf()
        val epubUpdatedMs = IsoTimestamps.parseEpochMs(updatedAt)
        val bookUpdatedMs = IsoTimestamps.parseEpochMs(matchedBook?.updatedAt)
        val resolvedLocation = when {
            shelf != null && bookUpdatedMs > 0L && bookUpdatedMs > epubUpdatedMs -> {
                if (shelf == NormalizedBookShelf.FINISHED) {
                    NormalizedArticleLocation.ARCHIVE
                } else {
                    NormalizedArticleLocation.LATER
                }
            }
            location?.trim()?.lowercase() == LOC_ARCHIVE -> NormalizedArticleLocation.ARCHIVE
            else -> NormalizedArticleLocation.LATER
        }
        val isDoneBook = shelf == NormalizedBookShelf.FINISHED ||
            shelf == NormalizedBookShelf.DID_NOT_FINISH ||
            resolvedLocation == NormalizedArticleLocation.ARCHIVE
        val epubProgress = readingProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val mcpProgress = matchedBook?.progress
            ?.takeIf { it.isFinite() }
            ?.coerceIn(0f, 1f)
            ?.takeUnless {
                shelf != NormalizedBookShelf.FINISHED &&
                    resolvedLocation != NormalizedArticleLocation.ARCHIVE &&
                    it >= 1f &&
                    epubProgress < 1f
            }
        val resolvedProgress = when {
            mcpProgress == null -> epubProgress
            bookUpdatedMs > 0L && bookUpdatedMs >= epubUpdatedMs -> mcpProgress
            epubUpdatedMs > bookUpdatedMs -> epubProgress
            else -> maxOf(epubProgress, mcpProgress)
        }
        val addedMs = IsoTimestamps.parseEpochMs(savedAt ?: createdAt)
        val activityMs = if (isDoneBook ||
            resolvedProgress > 0f ||
            shelf == NormalizedBookShelf.CURRENTLY_READING
        ) {
            maxOf(
                IsoTimestamps.parseEpochMs(lastMovedAt),
                IsoTimestamps.parseEpochMs(lastOpenedAt),
                bookUpdatedMs,
                epubUpdatedMs,
            )
        } else {
            0L
        }
        val cover = PlainTextSanitizer.sanitizeHttpUrl(matchedBook?.coverUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(imageUrl)
        val rawTitle = PlainTextSanitizer.sanitizeTitle(title)
            .ifEmpty { PlainTextSanitizer.sanitizeTitle(matchedBook?.title) }
            .ifEmpty { "Untitled Book" }
        val rawAuthor = PlainTextSanitizer.sanitizeAuthor(author)
            .ifEmpty { PlainTextSanitizer.sanitizeAuthor(matchedBook?.author) }

        return NormalizedBook(
            remoteDocId = id,
            remoteBookId = matchedBook?.id,
            shelf = shelf,
            location = resolvedLocation,
            title = rawTitle,
            author = rawAuthor,
            wordCount = wordCount ?: 0,
            readingMinutes = estimatedReadingMinutes(),
            pageCount = matchedBook?.pageCount?.takeIf { it > 0 } ?: 0,
            coverUrl = cover,
            rawDownloadUrl = PlainTextSanitizer.sanitizeHttpUrl(rawSourceUrl),
            readingProgress = resolvedProgress,
            isFavorite = ReadwiseTags.hasFavoriteTag(tagsList),
            remoteUpdatedAtMs = maxOf(epubUpdatedMs, bookUpdatedMs),
            addedAtMs = addedMs,
            lastActivityAtMs = activityMs,
            opaqueTagsJson = ReadwiseTags.encodeTagsJson(tagsList),
        )
    }

    private fun extractSourceName(doc: ReaderApiDocument, sanitizedAuthor: String): String {
        PlainTextSanitizer.sanitizeSourceName(doc.siteName).takeIf { it.isNotEmpty() }?.let { return it }
        val candidateUrl = doc.sourceUrl?.takeIf { it.isNotBlank() } ?: doc.url
        val host = runCatching { URI(candidateUrl).host }.getOrNull()
            ?.removePrefix("www.")
            ?.let(PlainTextSanitizer::sanitizeSourceName)
        if (!host.isNullOrEmpty() && !host.contains("readwise.io")) {
            return host
        }
        PlainTextSanitizer.sanitizeSourceName(sanitizedAuthor).takeIf { it.isNotEmpty() }?.let { return it }
        return "Article"
    }

    private fun isInitialOrForcedArticleFullSweep(
        syncState: TabSyncState?,
        forceFullSync: Boolean,
    ): Boolean {
        if (forceFullSync || syncState == null) return true
        return !syncState.backfillCompleted ||
            syncState.lastSyncWatermark.isNullOrBlank() ||
            syncState.lastSyncEpochMs <= 0L
    }

    private fun isFullIntervalDue(syncState: TabSyncState?, nowEpochMs: Long): Boolean {
        val lastFull = syncState?.lastFullSyncEpochMs ?: 0L
        return lastFull <= 0L || (nowEpochMs - lastFull >= FULL_SYNC_INTERVAL_MS)
    }

    private fun computeDeltaUpdatedAfter(rawWatermark: String?): String {
        val parsedMs = IsoTimestamps.parseEpochMs(rawWatermark)
        if (parsedMs > 0L) {
            return IsoTimestamps.formatEpochMs((parsedMs - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L))
        }
        return IsoTimestamps.formatEpochMs((nowMs() - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L))
    }

    private fun isEpubCandidate(doc: ReaderApiDocument): Boolean =
        doc.id.isNotBlank() && doc.category?.equals(CATEGORY_EPUB, ignoreCase = true) == true

    private fun isArticleCandidate(doc: ReaderApiDocument): Boolean {
        if (doc.id.isBlank()) return false
        val cat = doc.category?.trim()?.lowercase()
        return cat != CATEGORY_EPUB && cat != "highlight" && cat != "note"
    }

    private fun ReadwiseBook.toNormalizedShelf(): NormalizedBookShelf? = when {
        isFinished -> NormalizedBookShelf.FINISHED
        isDidNotFinish -> NormalizedBookShelf.DID_NOT_FINISH
        isCurrentlyReading -> NormalizedBookShelf.CURRENTLY_READING
        normalizedShelf == "want_to_read" || normalizedShelf == "to_read" -> NormalizedBookShelf.WANT_TO_READ
        else -> null
    }

    private fun NormalizedBookShelf.toReadwiseShelf(): String = when (this) {
        NormalizedBookShelf.WANT_TO_READ -> "want_to_read"
        NormalizedBookShelf.CURRENTLY_READING -> "currently_reading"
        NormalizedBookShelf.FINISHED -> "finished"
        NormalizedBookShelf.DID_NOT_FINISH -> "did_not_finish"
    }

    companion object {
        const val LOC_FEED = "feed"
        const val LOC_LATER = "later"
        const val LOC_ARCHIVE = "archive"
        const val CATEGORY_EPUB = "epub"
        const val CATEGORY_PDF = "pdf"

        private const val MIN_BULK_HTML_CATEGORY_COUNT = 2
        private const val MAX_PRELOAD_HTML_PAGES_PER_CATEGORY = 10
        private const val MAX_PRELOADED_HTML_CHARS = 12 * 1024 * 1024
        private const val MAX_SINGLE_PRELOADED_HTML_CHARS = 8 * 1024 * 1024
        private const val MIN_REMAINING_PRELOAD_BUDGET_CHARS = 512 * 1024

        private const val INITIAL_ARCHIVE_SYNC_PAGES = 2
        private const val LOAD_MORE_PAGES = 1
        private const val MAX_FEED_CATCHUP_PAGES = 5
        private const val MAX_CURSOR_REWALK_PAGES = 50
        private const val MAX_STALE_CURSOR_EXTRA_PAGES = 3
        private const val FULL_SYNC_INTERVAL_MS = 24L * 3_600_000L
        private const val INCREMENTAL_OVERLAP_MS = 120_000L
        private const val MAX_DELTA_CACHE_ENTRIES = 8
        private const val FAVORITE_BACKFILL_MAX_PAGES = 20

        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        private fun normalizeCompareKey(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return raw.lowercase()
                .substringBefore(':')
                .substringBefore(" - ")
                .replace(NON_ALNUM_REGEX, " ")
                .trim()
                .replace(MULTI_SPACE_REGEX, " ")
        }

        fun titlesMatch(a: String?, b: String?): Boolean {
            val na = normalizeCompareKey(a)
            val nb = normalizeCompareKey(b)
            if (na.isEmpty() || nb.isEmpty()) return false
            return na == nb
        }

        fun authorsCompatible(a: String?, b: String?): Boolean {
            val na = normalizeCompareKey(a)
            val nb = normalizeCompareKey(b)
            if (na.isEmpty() || nb.isEmpty()) return true
            return na == nb || na.contains(nb) || nb.contains(na)
        }

        private const val PROGRESS_EQUALITY_EPSILON = 1e-4f

        val FEED_CAPABILITIES = BackendCapabilities(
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

        val LATER_CAPABILITIES = BackendCapabilities(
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

        val BOOKS_CAPABILITIES = BackendCapabilities(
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
    }
}
