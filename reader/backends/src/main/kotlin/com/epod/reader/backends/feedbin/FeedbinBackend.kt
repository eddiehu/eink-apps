package com.epod.reader.backends.feedbin

import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.api.LaterBackend
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.common.HtmlEntities
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.SyncCycleCache
import com.epod.reader.backends.common.validateFeedSubscribeUrl
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.DiscoveredFeed
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.FeedDirectorySnapshot
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.NormalizedFeed
import com.epod.reader.backends.model.NormalizedFeedFolder
import com.epod.reader.backends.model.RemotePageBatch
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.SavedRemoteDoc
import com.epod.reader.backends.model.SubscribeFeedResult
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class FeedbinBackend(
    private val apiClient: FeedbinApiClient,
    private val accountExtrasStore: AccountExtrasReader,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxFeedUnreadIds: Int = MAX_FEED_UNREAD_IDS,
    private val maxMissingUnreadIds: Int = MAX_MISSING_UNREAD_IDS,
    private val maxStoredExtraIds: Int = MAX_STORED_EXTRA_IDS,
) {
    private data class CycleCacheKey(
        val accountId: AccountId,
        val syncCycleId: String,
    )

    private data class SharedAccountSnapshot(
        val subscriptions: List<FeedbinSubscriptionDto>,
        val subscribedFeedIds: Set<Long>,
        val subscribedByFeedId: Map<Long, FeedbinSubscriptionDto>,
        val iconIndex: IconIndex,
        val unreadIds: Set<Long>,
        val starredIds: Set<Long>,
    )

    private val cycleCache = SyncCycleCache<CycleCacheKey, SharedAccountSnapshot>(
        maxEntries = MAX_CYCLE_CACHE_ENTRIES,
        sameScope = { existing, incoming -> existing.accountId == incoming.accountId },
    )

    fun feedCapabilities(): BackendCapabilities = FEED_CAPABILITIES
    fun laterCapabilities(): BackendCapabilities = LATER_CAPABILITIES

    fun asFeedBackend(): FeedBackend = object : FeedBackend {
        override val capabilities: BackendCapabilities = FEED_CAPABILITIES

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
        ): BackendSyncResult<NormalizedDocument> =
            this@FeedbinBackend.syncFeed(
                account = account,
                syncState = syncState,
                forceFullSync = forceFullSync,
                feedWindowCutoffMs = feedWindowCutoffMs,
                syncCycleId = syncCycleId,
                onProgress = onProgress,
                knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
                onHtmlChunk = onHtmlChunk,
            )

        override suspend fun loadMoreFeedHistory(
            account: AccountRecord,
            syncState: TabSyncState,
            knownRemoteIds: Set<String>,
            localFeedCount: Int,
        ): RemotePageBatch<NormalizedDocument> =
            RemotePageBatch(items = emptyList(), nextCursor = null)

        override suspend fun bulkSetSeen(
            account: AccountRecord,
            remoteIds: List<String>,
            seen: Boolean,
        ): BulkMutationOutcome =
            this@FeedbinBackend.bulkSetSeen(account = account, remoteIds = remoteIds, seen = seen)

        override suspend fun setFavorite(
            account: AccountRecord,
            remoteId: String,
            isFavorite: Boolean,
            knownOpaqueTagsJson: String,
        ): String? =
            this@FeedbinBackend.setFavorite(
                account = account,
                remoteId = remoteId,
                isFavorite = isFavorite,
                knownOpaqueTagsJson = knownOpaqueTagsJson,
            )

        override suspend fun fetchArticleHtml(
            account: AccountRecord,
            remoteId: String,
        ): NormalizedDocument? =
            this@FeedbinBackend.fetchArticleHtml(
                account = account,
                remoteId = remoteId,
                tabSlot = TabSlot.FEED,
            )

        override suspend fun fetchArticlesHtmlByIds(
            account: AccountRecord,
            remoteIds: List<String>,
        ): List<NormalizedDocument> =
            this@FeedbinBackend.fetchArticlesHtmlByIds(
                account = account,
                remoteIds = remoteIds,
            )

        override suspend fun fetchFullArticleHtml(
            account: AccountRecord,
            remoteId: String,
            cachedExtractedUrl: String?,
        ): ExtractedArticleContent? =
            this@FeedbinBackend.fetchFullArticleHtml(
                account = account,
                remoteId = remoteId,
                cachedExtractedUrl = cachedExtractedUrl,
            )

        override suspend fun fetchFeedDirectory(
            account: AccountRecord,
        ): FeedDirectorySnapshot =
            this@FeedbinBackend.fetchFeedDirectory(account = account)

        override suspend fun subscribeFeed(
            account: AccountRecord,
            feedUrl: String,
            folderIds: List<String>,
            newFolderTitles: List<String>,
        ): SubscribeFeedResult =
            this@FeedbinBackend.subscribeFeed(
                account = account,
                feedUrl = feedUrl,
                folderIds = folderIds,
                newFolderTitles = newFolderTitles,
            )

        override suspend fun unsubscribeFeed(
            account: AccountRecord,
            feedId: String,
            subscriptionId: String?,
        ): FeedDirectorySnapshot =
            this@FeedbinBackend.unsubscribeFeed(
                account = account,
                feedId = feedId,
                subscriptionId = subscriptionId,
            )

        override suspend fun updateFeed(
            account: AccountRecord,
            feedId: String,
            subscriptionId: String?,
            newTitle: String?,
            targetFolderIds: List<String>?,
            newFolderTitles: List<String>,
        ): FeedDirectorySnapshot =
            this@FeedbinBackend.updateFeed(
                account = account,
                feedId = feedId,
                subscriptionId = subscriptionId,
                newTitle = newTitle,
                targetFolderIds = targetFolderIds,
                newFolderTitles = newFolderTitles,
            )

        override suspend fun renameFolder(
            account: AccountRecord,
            folderId: String,
            newTitle: String,
        ): FeedDirectorySnapshot =
            this@FeedbinBackend.renameFolder(account = account, folderId = folderId, newTitle = newTitle)

        override suspend fun deleteFolder(
            account: AccountRecord,
            folderId: String,
            moveFeedsToFolderId: String?,
        ): FeedDirectorySnapshot =
            this@FeedbinBackend.deleteFolder(account = account, folderId = folderId)
    }

    fun asLaterBackend(): LaterBackend = object : LaterBackend {
        override val capabilities: BackendCapabilities = LATER_CAPABILITIES

        override suspend fun syncLaterAndArchive(
            account: AccountRecord,
            syncState: TabSyncState?,
            forceFullSync: Boolean,
            includeHtmlContent: Boolean,
            syncCycleId: String?,
            sharedMinWatermark: String?,
            includeRawBookUrlsInDelta: Boolean,
            onProgress: ((loaded: Int, total: Int) -> Unit)?,
        ): BackendSyncResult<NormalizedDocument> =
            this@FeedbinBackend.syncLaterAndArchive(
                account = account,
                syncState = syncState,
                forceFullSync = forceFullSync,
                includeHtmlContent = includeHtmlContent,
                syncCycleId = syncCycleId,
                onProgress = onProgress,
            )

        override suspend fun loadMoreArchive(
            account: AccountRecord,
            syncState: TabSyncState,
        ): RemotePageBatch<NormalizedDocument> =
            this@FeedbinBackend.loadMoreArchive(account = account, syncState = syncState)

        override suspend fun saveUrl(
            account: AccountRecord,
            url: String,
            syncState: TabSyncState?,
            metadata: SaveUrlMetadata?,
        ): SavedRemoteDoc =
            this@FeedbinBackend.saveUrl(account = account, url = url)

        override suspend fun moveToLater(
            account: AccountRecord,
            remoteId: String,
            fromFeedInPlace: Boolean,
        ) = this@FeedbinBackend.moveToLater(account = account, remoteId = remoteId)

        override suspend fun archiveArticle(
            account: AccountRecord,
            remoteId: String,
        ) = this@FeedbinBackend.archiveArticle(account = account, remoteId = remoteId)

        override suspend fun bulkSetSeen(
            account: AccountRecord,
            remoteIds: List<String>,
            seen: Boolean,
        ): BulkMutationOutcome =
            // Strict no-op for Later (Pages): unread == LATER, read == ARCHIVE
            BulkMutationOutcome(succeededRemoteIds = remoteIds.toSet())

        override suspend fun setFavorite(
            account: AccountRecord,
            remoteId: String,
            isFavorite: Boolean,
            knownOpaqueTagsJson: String,
        ): String? =
            this@FeedbinBackend.setFavorite(
                account = account,
                remoteId = remoteId,
                isFavorite = isFavorite,
                knownOpaqueTagsJson = knownOpaqueTagsJson,
            )

        override suspend fun fetchArticleHtml(
            account: AccountRecord,
            remoteId: String,
        ): NormalizedDocument? =
            this@FeedbinBackend.fetchArticleHtml(
                account = account,
                remoteId = remoteId,
                tabSlot = TabSlot.LATER,
            )

        override suspend fun fetchFullArticleHtml(
            account: AccountRecord,
            remoteId: String,
            cachedExtractedUrl: String?,
        ): ExtractedArticleContent? =
            this@FeedbinBackend.fetchFullArticleHtml(
                account = account,
                remoteId = remoteId,
                cachedExtractedUrl = cachedExtractedUrl,
            )
    }

    suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        syncCycleId: String? = null,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
        knownLocalFeedRemoteIds: Set<String> = emptySet(),
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument> {
        val syncStartedMs = nowMs()
        val watermarkIso = IsoTimestamps.formatEpochMs(syncStartedMs)
        val knownPagesFeedId = readAccountExtras(account.id).pagesFeedId

        val shared = getOrFetchSharedAccountSnapshot(account, syncCycleId)
        val subscribedByFeedId = shared.subscribedByFeedId
        val iconIndex = shared.iconIndex
        val unreadIds = shared.unreadIds
        val starredIds = shared.starredIds
        val knownLocalIdsLong = knownLocalFeedRemoteIds.mapNotNullTo(HashSet(knownLocalFeedRemoteIds.size)) {
            it.trim().toLongOrNull()
        }

        val isBootstrapOrFull = forceFullSync ||
            syncState == null ||
            !syncState.backfillCompleted ||
            syncState.lastSyncWatermark.isNullOrBlank()

        val fetchedEntryIds = HashSet<Long>()
        val normalized = ArrayList<NormalizedDocument>()
        suspend fun mapAndEmitEntries(entries: List<FeedbinEntryDto>) {
            if (entries.isEmpty()) return
            val mapped = ArrayList<NormalizedDocument>(entries.size)
            for (entry in entries) {
                if (!fetchedEntryIds.add(entry.id)) continue
                if (entry.feedId !in subscribedByFeedId || entry.feedId == knownPagesFeedId) continue
                mapped.add(
                    mapFeedEntry(
                        entry = entry,
                        subscription = subscribedByFeedId[entry.feedId],
                        iconIndex = iconIndex,
                        unreadIds = unreadIds,
                        starredIds = starredIds,
                    ),
                )
            }
            if (mapped.isEmpty()) return
            if (onHtmlChunk != null) {
                for (chunk in mapped.chunked(FeedbinApiClient.ENTRIES_BY_IDS_CHUNK_SIZE)) {
                    onHtmlChunk(chunk)
                    for (doc in chunk) {
                        normalized.add(if (doc.htmlContent != null) doc.copy(htmlContent = null) else doc)
                    }
                }
            } else {
                normalized.addAll(mapped)
            }
        }

        var feedBatchTruncated = false
        val pageConsumer: (suspend (List<FeedbinEntryDto>) -> Unit)? = if (onHtmlChunk != null) {
            { page -> mapAndEmitEntries(page) }
        } else {
            null
        }
        if (isBootstrapOrFull) {
            val cutoffMs = feedWindowCutoffMs.takeIf { it > 0L }
                ?: (syncStartedMs - THIRTY_DAYS_MS).coerceAtLeast(0L)
            val batch = apiClient.listEntriesSince(
                account = account,
                sinceIso = IsoTimestamps.formatEpochMs(cutoffMs),
                maxPages = MAX_FEED_ENTRY_PAGES,
                onProgress = onProgress,
                onPage = pageConsumer,
            )
            feedBatchTruncated = batch.truncated
            if (pageConsumer == null) {
                mapAndEmitEntries(batch.entries)
            }
        } else {
            val prevWatermarkMs = IsoTimestamps.parseEpochMs(syncState.lastSyncWatermark)
            val sinceMs = if (prevWatermarkMs > 0L) {
                (prevWatermarkMs - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L)
            } else {
                (syncStartedMs - THIRTY_DAYS_MS).coerceAtLeast(0L)
            }
            val batch = apiClient.listEntriesSince(
                account = account,
                sinceIso = IsoTimestamps.formatEpochMs(sinceMs),
                maxPages = MAX_FEED_ENTRY_PAGES,
                onProgress = onProgress,
                onPage = pageConsumer,
            )
            feedBatchTruncated = batch.truncated
            if (pageConsumer == null) {
                mapAndEmitEntries(batch.entries)
            }
        }

        val prevExtras = if (!isBootstrapOrFull) decodeTabSyncExtras(syncState.providerExtrasJson) else null
        val allMissingUnread = unreadIds.filter { id ->
            id !in fetchedEntryIds &&
                id !in knownLocalIdsLong &&
                (
                    prevExtras == null ||
                        !prevExtras.initialized ||
                        (
                            id !in prevExtras.lastUnreadIds &&
                                (prevExtras.unreadFloorId == null || id >= prevExtras.unreadFloorId)
                            )
                    )
        }
        val missingUnreadTruncated = isBootstrapOrFull && allMissingUnread.size > maxFeedUnreadIds
        val missingUnread = allMissingUnread
            .sorted()
            .take(maxFeedUnreadIds)

        val missingStarred = if (!isBootstrapOrFull) {
            if (prevExtras == null || !prevExtras.initialized) {
                starredIds.asSequence()
                    .filter { it !in fetchedEntryIds && it !in unreadIds && it !in knownLocalIdsLong }
                    .sortedDescending()
                    .take(maxMissingUnreadIds)
                    .toList()
            } else {
                starredIds.asSequence()
                    .filter {
                        it !in fetchedEntryIds &&
                            it !in unreadIds &&
                            it !in knownLocalIdsLong &&
                            it !in prevExtras.lastStarredIds &&
                            (prevExtras.starredFloorId == null || it >= prevExtras.starredFloorId)
                    }
                    .sortedDescending()
                    .take(maxMissingUnreadIds)
                    .toList()
            }
        } else {
            emptyList()
        }

        val idsToFetchById = missingUnread + missingStarred
        if (idsToFetchById.isNotEmpty()) {
            val totalMissing = idsToFetchById.size
            var fetchedMissing = 0
            for (chunkIds in idsToFetchById.chunked(FeedbinApiClient.ENTRIES_BY_IDS_CHUNK_SIZE)) {
                val chunkEntries = apiClient.fetchEntriesByIds(account, chunkIds)
                mapAndEmitEntries(chunkEntries)
                fetchedMissing += chunkIds.size
                onProgress?.invoke(fetchedMissing, totalMissing)
            }
        }

        val processedUnreadIds = unreadIds.filterTo(HashSet(unreadIds.size)) { id ->
            id in fetchedEntryIds ||
                id in knownLocalIdsLong ||
                (
                    prevExtras?.initialized == true &&
                        (
                            id in prevExtras.lastUnreadIds ||
                                (prevExtras.unreadFloorId != null && id < prevExtras.unreadFloorId)
                            )
                    )
        }
        val feedTruncated = feedBatchTruncated || missingUnreadTruncated
        val taggings = try {
            apiClient.listTaggings(account)
        } catch (err: CancellationException) {
            throw err
        } catch (err: BackendException.Unauthorized) {
            throw err
        } catch (err: BackendException.RateLimited) {
            throw err
        } catch (_: Throwable) {
            null
        }
        val directorySnapshot = taggings?.let { resolvedTaggings ->
            buildFeedDirectorySnapshot(
                subscriptions = shared.subscriptions,
                taggings = resolvedTaggings,
                iconIndex = iconIndex,
                pagesFeedId = knownPagesFeedId,
            )
        }
        return BackendSyncResult(
            items = normalized,
            authoritativeLocations = if (isBootstrapOrFull) {
                setOf(NormalizedArticleLocation.FEED)
            } else {
                emptySet()
            },
            truncatedLocations = if (feedTruncated) {
                setOf(NormalizedArticleLocation.FEED)
            } else {
                emptySet()
            },
            updatedExtrasJson = encodeTabSyncExtras(processedUnreadIds, starredIds),
            syncWatermarkIsoOrMs = if (feedTruncated) syncState?.lastSyncWatermark else watermarkIso,
            authoritativeUnreadRemoteIds = unreadIds.mapTo(HashSet(unreadIds.size)) { it.toString() },
            authoritativeStarredRemoteIds = starredIds.mapTo(HashSet(starredIds.size)) { it.toString() },
            feedDirectory = directorySnapshot,
        )
    }

    suspend fun syncLaterAndArchive(
        account: AccountRecord,
        syncState: TabSyncState? = null,
        forceFullSync: Boolean = true,
        includeHtmlContent: Boolean = true,
        syncCycleId: String? = null,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument> {
        val syncStartedMs = nowMs()
        val watermarkIso = IsoTimestamps.formatEpochMs(syncStartedMs)

        // Fetch subscriptions so Pages discovery can exclude subscribed feeds.
        val shared = getOrFetchSharedAccountSnapshot(account, syncCycleId)
        val subscribedFeedIds = shared.subscribedFeedIds
        val iconIndex = shared.iconIndex
        val unreadIds = shared.unreadIds
        val starredIds = shared.starredIds

        var pagesFeedId = readAccountExtras(account.id).pagesFeedId
        if (pagesFeedId == null) {
            pagesFeedId = discoverPagesFeedId(
                account = account,
                syncStartedMs = syncStartedMs,
                subscribedFeedIds = subscribedFeedIds,
                unreadIds = unreadIds,
                onProgress = onProgress,
            )
            if (pagesFeedId == null) {
                return BackendSyncResult(
                    items = emptyList(),
                    authoritativeLocations = emptySet(),
                    historyInitialized = true,
                    historyExhausted = true,
                    syncWatermarkIsoOrMs = null,
                )
            }
        }

        val prevWatermarkMs = IsoTimestamps.parseEpochMs(syncState?.lastSyncWatermark)
        val isIncremental = !forceFullSync &&
            syncState != null &&
            syncState.historyPaginationInitialized &&
            prevWatermarkMs > 0L

        if (isIncremental) {
            val sinceMs = (prevWatermarkMs - INCREMENTAL_OVERLAP_MS).coerceAtLeast(0L)
            val deltaBatch = apiClient.listEntriesSince(
                account = account,
                sinceIso = IsoTimestamps.formatEpochMs(sinceMs),
                feedId = pagesFeedId,
                maxPages = MAX_PAGES_INITIAL_ARCHIVE_PAGES,
                onProgress = onProgress,
            )
            val entriesById = LinkedHashMap<Long, FeedbinEntryDto>(deltaBatch.entries.size)
            for (entry in deltaBatch.entries) {
                if (entry.feedId == pagesFeedId) {
                    entriesById[entry.id] = entry
                }
            }
            val prevExtras = decodeTabSyncExtras(syncState?.providerExtrasJson)
            val missingCandidates = computeMissingIncrementalIds(
                unreadIds = unreadIds,
                starredIds = starredIds,
                prevExtras = prevExtras,
                alreadyFetchedIds = entriesById.keys,
            )
            if (missingCandidates.isNotEmpty()) {
                for (entry in apiClient.fetchEntriesByIds(account, missingCandidates)) {
                    if (entry.feedId == pagesFeedId) {
                        entriesById[entry.id] = entry
                    }
                }
            }
            val normalized = entriesById.values.map { entry ->
                mapPagesEntry(
                    entry = entry,
                    iconIndex = iconIndex,
                    unreadIds = unreadIds,
                    starredIds = starredIds,
                    includeHtmlContent = includeHtmlContent,
                )
            }
            val deltaTruncated = deltaBatch.truncated
            return BackendSyncResult(
                items = normalized,
                authoritativeLocations = emptySet(),
                truncatedLocations = if (deltaTruncated) {
                    setOf(NormalizedArticleLocation.LATER, NormalizedArticleLocation.ARCHIVE)
                } else {
                    emptySet()
                },
                historyInitialized = false,
                updatedExtrasJson = encodeTabSyncExtras(unreadIds, starredIds),
                syncWatermarkIsoOrMs = if (deltaTruncated) syncState?.lastSyncWatermark else watermarkIso,
                authoritativeUnreadRemoteIds = unreadIds.mapTo(HashSet(unreadIds.size)) { it.toString() },
                authoritativeStarredRemoteIds = starredIds.mapTo(HashSet(starredIds.size)) { it.toString() },
            )
        }

        val feedBatch = apiClient.listEntriesSince(
            account = account,
            sinceIso = null,
            feedId = pagesFeedId,
            maxPages = MAX_PAGES_INITIAL_ARCHIVE_PAGES,
            onProgress = onProgress,
        )
        val entriesById = LinkedHashMap<Long, FeedbinEntryDto>(feedBatch.entries.size)
        for (entry in feedBatch.entries) {
            if (entry.feedId == pagesFeedId) {
                entriesById[entry.id] = entry
            }
        }

        val hasMoreArchive = feedBatch.truncated
        var missingUnreadTruncated = false
        if (hasMoreArchive) {
            val allMissingUnread = unreadIds
                .filter { it !in entriesById }
            missingUnreadTruncated = allMissingUnread.size > maxMissingUnreadIds
            val missingUnread = allMissingUnread
                .sortedDescending()
                .take(maxMissingUnreadIds)
            if (missingUnread.isNotEmpty()) {
                for (entry in apiClient.fetchEntriesByIds(account, missingUnread)) {
                    if (entry.feedId == pagesFeedId) {
                        entriesById[entry.id] = entry
                    }
                }
            }
        }

        val normalized = entriesById.values.map { entry ->
            mapPagesEntry(
                entry = entry,
                iconIndex = iconIndex,
                unreadIds = unreadIds,
                starredIds = starredIds,
                includeHtmlContent = includeHtmlContent,
            )
        }

        val authLocations = if (hasMoreArchive) {
            setOf(NormalizedArticleLocation.LATER)
        } else {
            setOf(NormalizedArticleLocation.LATER, NormalizedArticleLocation.ARCHIVE)
        }
        val truncatedLocations = buildSet {
            if (hasMoreArchive) add(NormalizedArticleLocation.ARCHIVE)
            if (hasMoreArchive && missingUnreadTruncated) add(NormalizedArticleLocation.LATER)
        }

        return BackendSyncResult(
            items = normalized,
            authoritativeLocations = authLocations,
            truncatedLocations = truncatedLocations,
            nextHistoryCursor = feedBatch.nextPageUrl,
            historyInitialized = true,
            historyExhausted = !hasMoreArchive,
            updatedExtrasJson = encodeTabSyncExtras(unreadIds, starredIds),
            syncWatermarkIsoOrMs = watermarkIso,
            authoritativeUnreadRemoteIds = unreadIds.mapTo(HashSet(unreadIds.size)) { it.toString() },
            authoritativeStarredRemoteIds = starredIds.mapTo(HashSet(starredIds.size)) { it.toString() },
        )
    }

    private suspend fun discoverPagesFeedId(
        account: AccountRecord,
        syncStartedMs: Long,
        subscribedFeedIds: Set<Long>,
        unreadIds: Set<Long>,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
    ): Long? {
        val recentCutoffIso = IsoTimestamps.formatEpochMs((syncStartedMs - THIRTY_DAYS_MS).coerceAtLeast(0L))
        val recentBatch = apiClient.listEntriesSince(
            account = account,
            sinceIso = recentCutoffIso,
            maxPages = MAX_PAGES_DISCOVERY_PAGES,
            onProgress = onProgress,
        )
        val entriesById = LinkedHashMap<Long, FeedbinEntryDto>(recentBatch.entries.size)
        for (entry in recentBatch.entries) {
            entriesById[entry.id] = entry
        }
        val missingUnread = unreadIds
            .filter { it !in entriesById }
            .sortedDescending()
            .take(maxMissingUnreadIds)
        if (missingUnread.isNotEmpty()) {
            for (entry in apiClient.fetchEntriesByIds(account, missingUnread)) {
                entriesById[entry.id] = entry
            }
        }
        val candidateFeedIds = entriesById.values
            .asSequence()
            .map { it.feedId }
            .filter { it !in subscribedFeedIds }
            .distinct()
            .take(MAX_PAGES_DISCOVERY_FEED_PROBES)
            .toList()

        for (candidateId in candidateFeedIds) {
            val feed = apiClient.getFeed(account, candidateId) ?: continue
            if (isFeedbinPagesFeed(feed)) {
                persistPagesFeedId(account.id, candidateId, isAuthoritative = true)
                return candidateId
            }
        }
        return null
    }

    suspend fun loadMoreArchive(
        account: AccountRecord,
        syncState: TabSyncState,
    ): RemotePageBatch<NormalizedDocument> {
        val cursor = syncState.historyCursor?.trim()?.takeIf { it.isNotEmpty() }
            ?: return RemotePageBatch(items = emptyList(), nextCursor = null)
        val pagesFeedId = readAccountExtras(account.id).pagesFeedId
        val unreadIds = apiClient.listUnreadEntryIds(account).toHashSet()
        val starredIds = apiClient.listStarredEntryIds(account).toHashSet()
        val iconIndex = buildIconIndex(apiClient.listIcons(account))

        val page = apiClient.fetchEntriesPage(account, cursor)
        val items = page.entries
            .asSequence()
            .filter { entry -> pagesFeedId == null || entry.feedId == pagesFeedId }
            .map { entry ->
                mapPagesEntry(
                    entry = entry,
                    iconIndex = iconIndex,
                    unreadIds = unreadIds,
                    starredIds = starredIds,
                    includeHtmlContent = true,
                )
            }
            .toList()
        return RemotePageBatch(
            items = items,
            nextCursor = page.nextPageUrl,
        )
    }

    suspend fun saveUrl(
        account: AccountRecord,
        url: String,
    ): SavedRemoteDoc {
        val created = apiClient.createPage(account, url)
        persistPagesFeedId(account.id, created.feedId, isAuthoritative = true)
        val mapped = mapPagesEntry(
            entry = created,
            iconIndex = IconIndex.EMPTY,
            unreadIds = setOf(created.id),
            starredIds = emptySet(),
            includeHtmlContent = true,
        )
        return SavedRemoteDoc(
            remoteId = created.id.toString(),
            canonicalUrl = PlainTextSanitizer.sanitizeHttpUrl(created.url),
            document = mapped,
        )
    }

    suspend fun moveToLater(
        account: AccountRecord,
        remoteId: String,
    ) {
        val id = remoteId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Feedbin entry id: $remoteId")
        apiClient.markUnread(account, listOf(id))
    }

    suspend fun archiveArticle(
        account: AccountRecord,
        remoteId: String,
    ) {
        val id = remoteId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Feedbin entry id: $remoteId")
        apiClient.markRead(account, listOf(id))
    }

    suspend fun bulkSetSeen(
        account: AccountRecord,
        remoteIds: List<String>,
        seen: Boolean,
    ): BulkMutationOutcome {
        val succeededIds = LinkedHashSet<String>()
        val permanentFailedIds = LinkedHashSet<String>()
        val transientFailedIds = LinkedHashSet<String>()

        val originalsByNumericId = LinkedHashMap<Long, MutableList<String>>()
        for (raw in remoteIds) {
            val trimmed = raw.trim()
            val num = trimmed.toLongOrNull()
            if (num == null) {
                permanentFailedIds.add(raw)
            } else {
                originalsByNumericId.getOrPut(num) { ArrayList(1) }.add(raw)
            }
        }

        for (chunk in originalsByNumericId.keys.chunked(FeedbinApiClient.MAX_WRITE_IDS_CHUNK_SIZE)) {
            try {
                val affected = if (seen) {
                    apiClient.markRead(account, chunk)
                } else {
                    apiClient.markUnread(account, chunk)
                }
                for (id in chunk) {
                    val targets = originalsByNumericId[id].orEmpty()
                    if (id in affected) {
                        succeededIds.addAll(targets)
                    } else {
                        permanentFailedIds.addAll(targets)
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: BackendException.Unauthorized) {
                throw err
            } catch (err: BackendException.RateLimited) {
                throw err
            } catch (_: BackendException.PermanentProtocol) {
                for (id in chunk) {
                    permanentFailedIds.addAll(originalsByNumericId[id].orEmpty())
                }
            } catch (_: BackendException) {
                for (id in chunk) {
                    transientFailedIds.addAll(originalsByNumericId[id].orEmpty())
                }
            } catch (_: IOException) {
                for (id in chunk) {
                    transientFailedIds.addAll(originalsByNumericId[id].orEmpty())
                }
            }
        }

        return BulkMutationOutcome(
            succeededRemoteIds = succeededIds,
            permanentFailedRemoteIds = permanentFailedIds,
            transientFailedRemoteIds = transientFailedIds,
        )
    }

    suspend fun setFavorite(
        account: AccountRecord,
        remoteId: String,
        isFavorite: Boolean,
        knownOpaqueTagsJson: String,
    ): String {
        val id = remoteId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Feedbin entry id: $remoteId")
        apiClient.setStarred(account, id, isFavorite)
        return knownOpaqueTagsJson
    }

    suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
        tabSlot: TabSlot,
    ): NormalizedDocument? {
        val id = remoteId.trim().toLongOrNull() ?: return null
        val entry = apiClient.fetchEntry(account, id) ?: return null
        return mapOnDemandEntry(entry, tabSlot)
    }

    suspend fun fetchArticlesHtmlByIds(
        account: AccountRecord,
        remoteIds: List<String>,
    ): List<NormalizedDocument> {
        val numericIds = remoteIds.asSequence()
            .mapNotNull { it.trim().toLongOrNull() }
            .distinct()
            .toList()
        if (numericIds.isEmpty()) return emptyList()
        return apiClient.fetchEntriesByIds(account, numericIds).mapNotNull { entry ->
            mapOnDemandEntry(entry, TabSlot.FEED)
        }
    }

    private fun mapOnDemandEntry(
        entry: FeedbinEntryDto,
        tabSlot: TabSlot,
    ): NormalizedDocument? {
        val html = buildEntryHtml(entry) ?: return null
        val location = if (tabSlot == TabSlot.FEED) {
            NormalizedArticleLocation.FEED
        } else {
            NormalizedArticleLocation.LATER
        }
        val host = PlainTextSanitizer.sanitizeHttpUrl(entry.url)
            ?.toHttpUrlOrNull()
            ?.host
            ?.removePrefix("www.")
            ?.let(PlainTextSanitizer::sanitizeSourceName)
            ?.takeIf { it.isNotEmpty() }
        val fallbackSource = if (tabSlot == TabSlot.LATER) "Feedbin Pages" else "Feedbin"
        return mapEntryToNormalized(
            entry = entry,
            tabSlot = tabSlot,
            location = location,
            sourceName = host ?: fallbackSource,
            feedHomeUrl = null,
            sourceIconUrl = null,
            htmlContent = html,
            isSeen = false,
            isFavorite = false,
        )
    }

    suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
        cachedExtractedUrl: String?,
    ): ExtractedArticleContent? {
        val id = remoteId.trim().toLongOrNull() ?: return null
        val cachedClean = PlainTextSanitizer.sanitizeHttpUrl(cachedExtractedUrl)
        val usedCachedUrl = cachedClean != null
        var targetUrl = cachedClean ?: run {
            val entry = apiClient.fetchEntry(account, id) ?: return null
            PlainTextSanitizer.sanitizeHttpUrl(entry.extractedContentUrl) ?: return null
        }

        var fetchResult = apiClient.fetchExtractedContent(targetUrl)
        if (fetchResult is FeedbinExtractedFetchResult.Expired && usedCachedUrl) {
            val refreshedEntry = apiClient.fetchEntry(account, id) ?: return null
            val freshUrl = PlainTextSanitizer.sanitizeHttpUrl(refreshedEntry.extractedContentUrl)
                ?: return null
            targetUrl = freshUrl
            fetchResult = apiClient.fetchExtractedContent(freshUrl)
        }

        val dto = (fetchResult as? FeedbinExtractedFetchResult.Ok)?.content ?: return null
        val content = dto.content?.takeIf { it.isNotBlank() } ?: return null
        return ExtractedArticleContent(
            htmlContent = content,
            title = dto.title?.takeIf { it.isNotBlank() },
            author = dto.author?.takeIf { it.isNotBlank() },
            sourceUrl = PlainTextSanitizer.sanitizeHttpUrl(dto.url),
            wordCount = dto.wordCount?.takeIf { it > 0 },
            freshExtractedContentUrl = targetUrl,
        )
    }

    private fun mapFeedEntry(
        entry: FeedbinEntryDto,
        subscription: FeedbinSubscriptionDto?,
        iconIndex: IconIndex,
        unreadIds: Set<Long>,
        starredIds: Set<Long>,
    ): NormalizedDocument {
        val siteUrl = PlainTextSanitizer.sanitizeHttpUrl(subscription?.siteUrl)
        val feedUrl = PlainTextSanitizer.sanitizeHttpUrl(subscription?.feedUrl)
        val homeUrl = siteUrl ?: feedUrl
        val iconUrl = iconIndex.resolveForUrls(siteUrl, feedUrl, entry.url)
        val sourceName = PlainTextSanitizer.sanitizeSourceName(subscription?.title)
            .ifEmpty {
                homeUrl?.toHttpUrlOrNull()?.host?.removePrefix("www.")
                    ?.let(PlainTextSanitizer::sanitizeSourceName).orEmpty()
            }
            .ifEmpty { "Feedbin" }
        return mapEntryToNormalized(
            entry = entry,
            tabSlot = TabSlot.FEED,
            location = NormalizedArticleLocation.FEED,
            sourceName = sourceName,
            feedHomeUrl = homeUrl,
            sourceIconUrl = iconUrl,
            htmlContent = buildEntryHtml(entry),
            isSeen = entry.id !in unreadIds,
            isFavorite = entry.id in starredIds,
        )
    }

    private fun mapPagesEntry(
        entry: FeedbinEntryDto,
        iconIndex: IconIndex,
        unreadIds: Set<Long>,
        starredIds: Set<Long>,
        includeHtmlContent: Boolean,
    ): NormalizedDocument {
        val cleanSourceUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.url)
        val host = cleanSourceUrl?.toHttpUrlOrNull()?.host?.removePrefix("www.")
        val sourceName = PlainTextSanitizer.sanitizeSourceName(host).ifEmpty { "Feedbin Pages" }
        val isUnread = entry.id in unreadIds
        val location = if (isUnread) NormalizedArticleLocation.LATER else NormalizedArticleLocation.ARCHIVE
        val htmlContent = if (includeHtmlContent && location == NormalizedArticleLocation.LATER) {
            buildEntryHtml(entry)
        } else {
            null
        }
        return mapEntryToNormalized(
            entry = entry,
            tabSlot = TabSlot.LATER,
            location = location,
            sourceName = sourceName,
            feedHomeUrl = cleanSourceUrl?.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" },
            sourceIconUrl = iconIndex.resolveForUrls(cleanSourceUrl),
            htmlContent = htmlContent,
            isSeen = !isUnread,
            isFavorite = entry.id in starredIds,
        )
    }

    private fun mapEntryToNormalized(
        entry: FeedbinEntryDto,
        tabSlot: TabSlot,
        location: NormalizedArticleLocation,
        sourceName: String,
        feedHomeUrl: String?,
        sourceIconUrl: String?,
        htmlContent: String?,
        isSeen: Boolean,
        isFavorite: Boolean,
    ): NormalizedDocument {
        val publishedMs = IsoTimestamps.parseEpochMs(entry.publishedIso)
        val createdMs = IsoTimestamps.parseEpochMs(entry.createdAtIso)
        val resolvedPublishedMs = publishedMs.takeIf { it > 0L } ?: createdMs
        val resolvedAddedMs = createdMs.takeIf { it > 0L } ?: resolvedPublishedMs
        val cleanTitle = PlainTextSanitizer.sanitizeTitle(entry.title).ifEmpty { "Untitled Article" }
        val cleanAuthor = PlainTextSanitizer.sanitizeAuthor(entry.author)
        val cleanSummary = PlainTextSanitizer.sanitizeSummary(entry.summary ?: entry.content)
        val approxWords = PlainTextSanitizer.estimateWordCount(htmlContent ?: entry.summary ?: entry.content)
        val readingMinutes = PlainTextSanitizer.estimateReadingMinutes(approxWords)
        return NormalizedDocument(
            remoteId = entry.id.toString(),
            tabSlot = tabSlot,
            location = location,
            title = cleanTitle,
            author = cleanAuthor,
            sourceName = sourceName,
            summary = cleanSummary,
            wordCount = approxWords,
            readingMinutes = readingMinutes,
            coverUrl = null,
            sourceUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.url),
            htmlContent = htmlContent,
            isFullTextContent = false,
            extractedContentUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.extractedContentUrl),
            isSeen = isSeen,
            readingProgress = 0f,
            isFavorite = isFavorite,
            remoteUpdatedAtMs = maxOf(resolvedPublishedMs, resolvedAddedMs),
            addedAtMs = resolvedAddedMs,
            publishedAtMs = resolvedPublishedMs,
            lastMovedAtMs = 0L,
            opaqueTagsJson = "[]",
            feedId = entry.feedId.toString(),
            feedHomeUrl = feedHomeUrl,
            sourceIconUrl = sourceIconUrl,
        )
    }

    private fun buildEntryHtml(entry: FeedbinEntryDto): String? {
        val content = entry.content?.takeIf { it.isNotBlank() }
        if (content != null) return content
        val summary = entry.summary?.takeIf { it.isNotBlank() } ?: return null
        return "<p>${HtmlEntities.escape(summary)}</p>"
    }

    private suspend fun getOrFetchSharedAccountSnapshot(
        account: AccountRecord,
        syncCycleId: String?,
    ): SharedAccountSnapshot {
        val cycleId = syncCycleId?.trim()?.takeIf { it.isNotEmpty() }
            ?: return fetchSharedAccountSnapshot(account)

        return cycleCache.getOrFetch(CycleCacheKey(account.id, cycleId)) {
            fetchSharedAccountSnapshot(account)
        }
    }

    suspend fun fetchFeedDirectory(account: AccountRecord): FeedDirectorySnapshot {
        val knownPagesFeedId = readAccountExtras(account.id).pagesFeedId
        val subscriptions = apiClient.listSubscriptions(account)
        val iconIndex = buildIconIndex(apiClient.listIcons(account))
        val taggings = apiClient.listTaggings(account)
        return buildFeedDirectorySnapshot(
            subscriptions = subscriptions,
            taggings = taggings,
            iconIndex = iconIndex,
            pagesFeedId = knownPagesFeedId,
        )
    }

    suspend fun subscribeFeed(
        account: AccountRecord,
        feedUrl: String,
        folderIds: List<String> = emptyList(),
        newFolderTitles: List<String> = emptyList(),
    ): SubscribeFeedResult {
        val result = apiClient.createSubscription(account, feedUrl)
        return when (result) {
            is FeedbinCreateSubscriptionResult.MultipleChoices -> {
                val choices = result.choices.mapNotNull { choice ->
                    val cleanUrl = validateFeedSubscribeUrl(choice.feedUrl) ?: return@mapNotNull null
                    val title = PlainTextSanitizer.sanitizeSourceName(choice.title).ifBlank { cleanUrl }
                    DiscoveredFeed(feedUrl = cleanUrl, title = title)
                }.distinctBy { it.feedUrl }
                SubscribeFeedResult.MultipleChoices(choices)
            }
            is FeedbinCreateSubscriptionResult.Created -> {
                val sub = result.subscription
                val desiredTags = (folderIds + newFolderTitles)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                for (tagName in desiredTags) {
                    apiClient.createTagging(account = account, feedId = sub.feedId, name = tagName)
                }
                val snapshot = fetchFeedDirectory(account)
                val normalizedFeed = snapshot.feeds.firstOrNull { it.feedId == sub.feedId.toString() }
                    ?: NormalizedFeed(
                        feedId = sub.feedId.toString(),
                        subscriptionId = sub.id.toString(),
                        title = PlainTextSanitizer.sanitizeSourceName(sub.title).ifBlank { "Feed" },
                        feedUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.feedUrl),
                        homeUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.siteUrl),
                        folderIds = desiredTags,
                    )
                SubscribeFeedResult.Subscribed(feed = normalizedFeed, directorySnapshot = snapshot)
            }
        }
    }

    suspend fun unsubscribeFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String? = null,
    ): FeedDirectorySnapshot {
        val resolvedSubId = resolveSubscriptionId(account, feedId, subscriptionId)
        apiClient.deleteSubscription(account, resolvedSubId)
        return fetchFeedDirectory(account)
    }

    suspend fun updateFeed(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String? = null,
        newTitle: String? = null,
        targetFolderIds: List<String>? = null,
        newFolderTitles: List<String> = emptyList(),
    ): FeedDirectorySnapshot {
        val numericFeedId = feedId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Feedbin feed ID.")
        val cleanTitle = newTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanTitle != null) {
            val resolvedSubId = resolveSubscriptionId(account, feedId, subscriptionId)
            apiClient.updateSubscriptionTitle(account, resolvedSubId, cleanTitle)
        }
        if (targetFolderIds != null || newFolderTitles.isNotEmpty()) {
            val desiredTags = (targetFolderIds.orEmpty() + newFolderTitles)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toCollection(LinkedHashSet())
            val existingTaggings = apiClient.listTaggings(account).filter { it.feedId == numericFeedId }
            val existingNames = existingTaggings.mapTo(HashSet()) { it.name.trim() }
            for (tagging in existingTaggings) {
                if (tagging.name.trim() !in desiredTags) {
                    apiClient.deleteTagging(account, tagging.id)
                }
            }
            for (tagName in desiredTags) {
                if (tagName !in existingNames) {
                    apiClient.createTagging(account, numericFeedId, tagName)
                }
            }
        }
        return fetchFeedDirectory(account)
    }

    suspend fun renameFolder(
        account: AccountRecord,
        folderId: String,
        newTitle: String,
    ): FeedDirectorySnapshot {
        val oldName = folderId.trim()
        val cleanNew = newTitle.trim()
        if (oldName.isEmpty() || cleanNew.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Folder name cannot be empty.")
        }
        if (oldName != cleanNew) {
            apiClient.renameTag(account = account, oldName = oldName, newName = cleanNew)
        }
        return fetchFeedDirectory(account)
    }

    suspend fun deleteFolder(
        account: AccountRecord,
        folderId: String,
    ): FeedDirectorySnapshot {
        val name = folderId.trim()
        if (name.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Invalid folder name.")
        }
        apiClient.deleteTag(account = account, name = name)
        return fetchFeedDirectory(account)
    }

    private suspend fun resolveSubscriptionId(
        account: AccountRecord,
        feedId: String,
        subscriptionId: String?,
    ): Long {
        subscriptionId?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
        val numericFeedId = feedId.trim().toLongOrNull()
            ?: throw BackendException.PermanentProtocol(400, "Invalid Feedbin feed ID.")
        val sub = apiClient.listSubscriptions(account).firstOrNull { it.feedId == numericFeedId }
            ?: throw BackendException.PermanentProtocol(404, "Feedbin subscription not found.")
        return sub.id
    }

    private fun buildFeedDirectorySnapshot(
        subscriptions: List<FeedbinSubscriptionDto>,
        taggings: List<FeedbinTaggingDto>,
        iconIndex: IconIndex,
        pagesFeedId: Long?,
    ): FeedDirectorySnapshot {
        val visibleSubs = subscriptions.filter { it.feedId != pagesFeedId }
        val visibleFeedIds = visibleSubs.mapTo(HashSet(visibleSubs.size)) { it.feedId }
        val tagsByFeedId = HashMap<Long, LinkedHashSet<String>>()
        val folderNames = LinkedHashSet<String>()
        for (tagging in taggings) {
            if (tagging.feedId !in visibleFeedIds) continue
            val cleanName = tagging.name.trim()
            if (cleanName.isEmpty()) continue
            folderNames.add(cleanName)
            tagsByFeedId.getOrPut(tagging.feedId) { LinkedHashSet() }.add(cleanName)
        }
        val folders = folderNames.map { name ->
            NormalizedFeedFolder(folderId = name, title = name)
        }
        val feeds = visibleSubs.map { sub ->
            val feedUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.feedUrl)
            val homeUrl = PlainTextSanitizer.sanitizeHttpUrl(sub.siteUrl)
            val title = PlainTextSanitizer.sanitizeSourceName(sub.title).ifBlank { "Feed" }
            NormalizedFeed(
                feedId = sub.feedId.toString(),
                subscriptionId = sub.id.toString(),
                title = title,
                feedUrl = feedUrl,
                homeUrl = homeUrl,
                iconUrl = iconIndex.resolveForUrls(homeUrl, feedUrl),
                folderIds = tagsByFeedId[sub.feedId]?.toList().orEmpty(),
            )
        }
        return FeedDirectorySnapshot(folders = folders, feeds = feeds)
    }

    private suspend fun fetchSharedAccountSnapshot(account: AccountRecord): SharedAccountSnapshot {
        val subscriptions = apiClient.listSubscriptions(account)
        val subscribedFeedIds = subscriptions.mapTo(HashSet(subscriptions.size)) { it.feedId }
        val subscribedByFeedId = subscriptions.associateBy { it.feedId }
        val iconIndex = buildIconIndex(apiClient.listIcons(account))
        val unreadIds = apiClient.listUnreadEntryIds(account).toHashSet()
        val starredIds = apiClient.listStarredEntryIds(account).toHashSet()
        return SharedAccountSnapshot(
            subscriptions = subscriptions,
            subscribedFeedIds = subscribedFeedIds,
            subscribedByFeedId = subscribedByFeedId,
            iconIndex = iconIndex,
            unreadIds = unreadIds,
            starredIds = starredIds,
        )
    }

    private fun computeMissingIncrementalIds(
        unreadIds: Set<Long>,
        starredIds: Set<Long>,
        prevExtras: FeedbinTabSyncExtras,
        alreadyFetchedIds: Set<Long>,
    ): List<Long> {
        if (!prevExtras.initialized) {
            return unreadIds.asSequence()
                .filter { it !in alreadyFetchedIds }
                .sortedDescending()
                .take(maxMissingUnreadIds)
                .toList()
        }
        val candidates = LinkedHashSet<Long>()
        for (id in unreadIds) {
            if (id !in alreadyFetchedIds &&
                id !in prevExtras.lastUnreadIds &&
                (prevExtras.unreadFloorId == null || id >= prevExtras.unreadFloorId)
            ) {
                candidates.add(id)
            }
        }
        for (id in starredIds) {
            if (id !in alreadyFetchedIds &&
                id !in prevExtras.lastStarredIds &&
                (prevExtras.starredFloorId == null || id >= prevExtras.starredFloorId)
            ) {
                candidates.add(id)
            }
        }
        return candidates
            .sortedDescending()
            .take(maxMissingUnreadIds)
    }

    private fun readAccountExtras(accountId: AccountId): FeedbinAccountExtras {
        val raw = accountExtrasStore.getAccountExtrasJson(accountId)
        return runCatching {
            SharedJson.json.decodeFromString(FeedbinAccountExtras.serializer(), raw)
        }.getOrDefault(FeedbinAccountExtras())
    }

    private suspend fun persistPagesFeedId(
        accountId: AccountId,
        pagesFeedId: Long,
        isAuthoritative: Boolean,
    ) {
        val existing = readAccountExtras(accountId)
        if (existing.pagesFeedId == pagesFeedId && (existing.isAuthoritative || !isAuthoritative)) return
        val next = FeedbinAccountExtras(
            pagesFeedId = pagesFeedId,
            isAuthoritative = isAuthoritative || existing.isAuthoritative,
        )
        accountExtrasStore.setAccountExtrasJson(
            accountId = accountId,
            extrasJson = SharedJson.json.encodeToString(FeedbinAccountExtras.serializer(), next),
        )
    }

    private fun decodeTabSyncExtras(rawJson: String?): FeedbinTabSyncExtras {
        if (rawJson.isNullOrBlank() || rawJson.trim() == "{}") return FeedbinTabSyncExtras()
        return runCatching {
            SharedJson.json.decodeFromString(FeedbinTabSyncExtras.serializer(), rawJson)
        }.getOrDefault(FeedbinTabSyncExtras())
    }

    private fun encodeTabSyncExtras(unreadIds: Set<Long>, starredIds: Set<Long>): String {
        val cappedUnread: Set<Long>
        val unreadFloorId: Long?
        if (unreadIds.size > maxStoredExtraIds) {
            val sorted = unreadIds.sortedDescending().take(maxStoredExtraIds)
            cappedUnread = sorted.toHashSet()
            unreadFloorId = sorted.minOrNull()
        } else {
            cappedUnread = unreadIds
            unreadFloorId = null
        }
        val cappedStarred: Set<Long>
        val starredFloorId: Long?
        if (starredIds.size > maxStoredExtraIds) {
            val sorted = starredIds.sortedDescending().take(maxStoredExtraIds)
            cappedStarred = sorted.toHashSet()
            starredFloorId = sorted.minOrNull()
        } else {
            cappedStarred = starredIds
            starredFloorId = null
        }
        return SharedJson.json.encodeToString(
            FeedbinTabSyncExtras.serializer(),
            FeedbinTabSyncExtras(
                initialized = true,
                lastUnreadIds = cappedUnread,
                lastStarredIds = cappedStarred,
                unreadFloorId = unreadFloorId,
                starredFloorId = starredFloorId,
            ),
        )
    }

    private fun isFeedbinPagesFeed(feed: FeedbinFeedDto): Boolean {
        val feedUrl = feed.feedUrl?.trim()
        val siteUrl = feed.siteUrl?.trim()
        if (isFeedbinPagesUrl(feedUrl) || isFeedbinPagesUrl(siteUrl)) {
            return true
        }
        if (!feed.title?.trim().equals("Pages", ignoreCase = true)) {
            return false
        }
        val host = (feedUrl ?: siteUrl)?.toHttpUrlOrNull()?.host?.lowercase(Locale.US)
        return host == null ||
            host == "feedbin.com" ||
            host.endsWith(".feedbin.com") ||
            host == "localhost" ||
            host == "127.0.0.1"
    }

    private fun isFeedbinPagesUrl(rawUrl: String?): Boolean {
        val parsed = rawUrl?.toHttpUrlOrNull() ?: return false
        val host = parsed.host.lowercase(Locale.US)
        val isFeedbinHost = host == "feedbin.com" ||
            host.endsWith(".feedbin.com") ||
            host == "localhost" ||
            host == "127.0.0.1"
        return isFeedbinHost && parsed.encodedPath.contains("/pages", ignoreCase = true)
    }

    private class IconIndex(
        private val byExactHost: Map<String, String>,
        private val byBareHost: Map<String, String>,
    ) {
        fun resolveForUrls(vararg urls: String?): String? {
            for (rawUrl in urls) {
                val host = rawUrl?.toHttpUrlOrNull()?.host?.trim()?.lowercase(Locale.US) ?: continue
                byExactHost[host]?.let { return it }
                val bare = host.removePrefix("www.")
                byBareHost[bare]?.let { return it }
            }
            return null
        }

        companion object {
            val EMPTY = IconIndex(emptyMap(), emptyMap())
        }
    }

    private fun buildIconIndex(icons: List<FeedbinIconDto>): IconIndex {
        if (icons.isEmpty()) return IconIndex.EMPTY
        val exact = LinkedHashMap<String, String>(icons.size)
        val bare = LinkedHashMap<String, String>(icons.size)
        for (icon in icons) {
            val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(icon.url) ?: continue
            val host = icon.host.trim().lowercase(Locale.US)
            if (host.isEmpty()) continue
            exact.putIfAbsent(host, cleanUrl)
            bare.putIfAbsent(host.removePrefix("www."), cleanUrl)
        }
        return IconIndex(exact, bare)
    }

    companion object {
        private const val THIRTY_DAYS_MS = 30L * 24L * 3_600_000L
        private const val INCREMENTAL_OVERLAP_MS = 120_000L
        private const val MAX_FEED_ENTRY_PAGES = 20
        private const val MAX_PAGES_INITIAL_ARCHIVE_PAGES = 5
        private const val MAX_PAGES_DISCOVERY_PAGES = 5
        private const val MAX_PAGES_DISCOVERY_FEED_PROBES = 5
        internal const val MAX_MISSING_UNREAD_IDS = 500
        internal const val MAX_FEED_UNREAD_IDS = 10_000
        internal const val MAX_STORED_EXTRA_IDS = 10_000
        private const val MAX_CYCLE_CACHE_ENTRIES = 8

        val FEED_CAPABILITIES = BackendCapabilities(
            supportsRemoteProgressSync = false,
            canMoveFromFeedInPlace = false,
            supportsManualFullTextFetch = true,
            supportsReadingSessions = false,
            supportsLoadMoreHistory = false,
            supportsArchive = false,
            supportsFavorites = true,
            supportsFavicons = true,
            supportsSaveUrl = false,
            supportsFeedDirectory = true,
            supportsFeedFolders = true,
            supportsMultipleFoldersPerFeed = true,
            supportsStandaloneFolderCreation = false,
            supportsFeedManagement = true,
        )

        val LATER_CAPABILITIES = BackendCapabilities(
            supportsRemoteProgressSync = false,
            canMoveFromFeedInPlace = false,
            supportsManualFullTextFetch = true,
            supportsReadingSessions = false,
            supportsLoadMoreHistory = true,
            supportsArchive = true,
            supportsFavorites = true,
            supportsFavicons = true,
            supportsSaveUrl = true,
        )
    }
}
