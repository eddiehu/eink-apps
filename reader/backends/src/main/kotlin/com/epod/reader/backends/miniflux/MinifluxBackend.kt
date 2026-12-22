package com.epod.reader.backends.miniflux

import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.RemotePageBatch
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class MinifluxBackend(
    private val apiClient: MinifluxApiClient,
    private val accountExtrasStore: AccountExtrasReader,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val maxUnreadPages: Int = MAX_UNREAD_PAGES,
    private val maxReadPages: Int = MAX_READ_PAGES,
    private val maxStarredPages: Int = MAX_STARRED_PAGES,
    private val maxDeltaPages: Int = MAX_DELTA_PAGES,
    private val maxFeedUnreadIds: Int = MAX_FEED_UNREAD_IDS,
    private val maxStoredExtraIds: Int = MAX_STORED_EXTRA_IDS,
) {
    private data class CachedCrawlerState(
        val rawJson: String,
        val feedCrawlerKnown: Boolean,
        val crawlerFeedIds: Set<String>,
    )

    private data class PagedEntriesResult(
        val entries: List<MinifluxEntryDto>,
        val truncated: Boolean,
    )

    private class AccountCrawlerMutationTracker {
        var version: Long = 0L
        var activeFetches: Int = 0
        val overrides: HashMap<String, Pair<Long, Boolean>> = HashMap()
    }

    private val crawlerStateMutex = Mutex()
    private val crawlerStateCache = ConcurrentHashMap<AccountId, CachedCrawlerState>()
    private val accountCrawlerMutations = HashMap<AccountId, AccountCrawlerMutationTracker>()

    fun feedCapabilities(): BackendCapabilities = FEED_CAPABILITIES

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
            this@MinifluxBackend.syncFeed(
                account = account,
                syncState = syncState,
                forceFullSync = forceFullSync,
                feedWindowCutoffMs = feedWindowCutoffMs,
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
            this@MinifluxBackend.loadMoreFeedHistory(
                account = account,
                syncState = syncState,
                knownRemoteIds = knownRemoteIds,
            )

        override suspend fun bulkSetSeen(
            account: AccountRecord,
            remoteIds: List<String>,
            seen: Boolean,
        ): BulkMutationOutcome =
            this@MinifluxBackend.bulkSetSeen(account = account, remoteIds = remoteIds, seen = seen)

        override suspend fun setFavorite(
            account: AccountRecord,
            remoteId: String,
            isFavorite: Boolean,
            knownOpaqueTagsJson: String,
        ): String =
            this@MinifluxBackend.setFavorite(
                account = account,
                remoteId = remoteId,
                isFavorite = isFavorite,
                knownOpaqueTagsJson = knownOpaqueTagsJson,
            )

        override suspend fun fetchArticleHtml(
            account: AccountRecord,
            remoteId: String,
        ): NormalizedDocument? =
            this@MinifluxBackend.fetchArticleHtml(account = account, remoteId = remoteId)

        override suspend fun fetchArticlesHtmlByIds(
            account: AccountRecord,
            remoteIds: List<String>,
        ): List<NormalizedDocument> =
            this@MinifluxBackend.fetchArticlesHtmlByIds(account = account, remoteIds = remoteIds)

        override suspend fun fetchFullArticleHtml(
            account: AccountRecord,
            remoteId: String,
            cachedExtractedUrl: String?,
        ): ExtractedArticleContent? =
            this@MinifluxBackend.fetchFullArticleHtml(account = account, remoteId = remoteId)

        override fun isFeedAutoFullTextEnabled(
            account: AccountRecord,
            feedId: String,
        ): Boolean? =
            this@MinifluxBackend.isFeedAutoFullTextEnabled(account = account, feedId = feedId)

        override suspend fun setFeedAutoFullText(
            account: AccountRecord,
            feedId: String,
            enabled: Boolean,
        ): Boolean =
            this@MinifluxBackend.setFeedAutoFullText(
                account = account,
                feedId = feedId,
                enabled = enabled,
            )
    }

    suspend fun syncFeed(
        account: AccountRecord,
        syncState: TabSyncState?,
        forceFullSync: Boolean,
        feedWindowCutoffMs: Long,
        onProgress: ((loaded: Int, total: Int) -> Unit)? = null,
        knownLocalFeedRemoteIds: Set<String> = emptySet(),
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)? = null,
    ): BackendSyncResult<NormalizedDocument> {
        val syncStartedMs = nowMs()
        val watermarkIso = IsoTimestamps.formatEpochMs(syncStartedMs)

        val preFetchVersion = crawlerStateMutex.withLock {
            val tracker = accountCrawlerMutations.getOrPut(account.id) { AccountCrawlerMutationTracker() }
            tracker.activeFetches += 1
            tracker.version
        }
        var fetchAccountedFor = false
        val feedsById: Map<Long, MinifluxFeedDto>
        val crawlerFeedIds: Set<String>
        try {
            val feeds = apiClient.fetchFeeds(account)
            val localFeedsById = HashMap<Long, MinifluxFeedDto>(feeds.size)
            val fetchedCrawlerFeedIds = LinkedHashSet<String>()
            for (feed in feeds) {
                localFeedsById[feed.id] = feed
                if (feed.crawler) {
                    fetchedCrawlerFeedIds.add(feed.id.toString())
                }
            }
            feedsById = localFeedsById
            crawlerFeedIds = crawlerStateMutex.withLock {
                fetchAccountedFor = true
                val merged = LinkedHashSet(fetchedCrawlerFeedIds)
                val tracker = accountCrawlerMutations[account.id]
                if (tracker != null) {
                    tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
                    for ((feedIdKey, versionAndEnabled) in tracker.overrides) {
                        val (overrideVersion, enabled) = versionAndEnabled
                        if (overrideVersion > preFetchVersion) {
                            if (enabled) merged.add(feedIdKey) else merged.remove(feedIdKey)
                        }
                    }
                    if (tracker.activeFetches == 0) {
                        tracker.overrides.entries.removeAll { it.value.first <= preFetchVersion }
                    }
                }
                persistCrawlerStateLocked(account.id, merged)
                merged
            }
        } finally {
            if (!fetchAccountedFor) {
                withContext(NonCancellable) {
                    crawlerStateMutex.withLock {
                        val tracker = accountCrawlerMutations[account.id]
                        if (tracker != null) {
                            tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
                        }
                    }
                }
            }
        }

        val prevExtras = decodeTabSyncExtras(syncState?.providerExtrasJson)
        val isFullSync = forceFullSync ||
            syncState == null ||
            !syncState.backfillCompleted ||
            !prevExtras.initialized

        return if (isFullSync) {
            runFullFeedSync(
                account = account,
                syncState = syncState,
                syncStartedMs = syncStartedMs,
                watermarkIso = watermarkIso,
                feedWindowCutoffMs = feedWindowCutoffMs,
                feedsById = feedsById,
                crawlerFeedIds = crawlerFeedIds,
                onProgress = onProgress,
                knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
                onHtmlChunk = onHtmlChunk,
            )
        } else {
            runIncrementalFeedSync(
                account = account,
                syncState = syncState,
                prevExtras = prevExtras,
                watermarkIso = watermarkIso,
                feedsById = feedsById,
                crawlerFeedIds = crawlerFeedIds,
                onProgress = onProgress,
                knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
                onHtmlChunk = onHtmlChunk,
            )
        }
    }

    private suspend fun runFullFeedSync(
        account: AccountRecord,
        syncState: TabSyncState?,
        syncStartedMs: Long,
        watermarkIso: String,
        feedWindowCutoffMs: Long,
        feedsById: Map<Long, MinifluxFeedDto>,
        crawlerFeedIds: Set<String>,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
        knownLocalFeedRemoteIds: Set<String>,
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        val unreadResult = fetchEntriesPaged(
            maxPages = maxUnreadPages,
            maxItems = maxFeedUnreadIds,
        ) { offset, limit ->
            apiClient.fetchEntries(
                account = account,
                status = STATUS_UNREAD,
                globallyVisible = true,
                order = "published_at",
                direction = "desc",
                limit = limit,
                offset = offset,
            )
        }

        val cutoffMs = feedWindowCutoffMs.takeIf { it > 0L }
            ?: (syncStartedMs - THIRTY_DAYS_MS).coerceAtLeast(0L)
        val cutoffSec = (cutoffMs / 1_000L).coerceAtLeast(0L)

        val readResult = fetchEntriesPaged(
            maxPages = maxReadPages,
            maxItems = null,
        ) { offset, limit ->
            apiClient.fetchEntries(
                account = account,
                status = STATUS_READ,
                globallyVisible = true,
                publishedAfterSec = cutoffSec,
                order = "published_at",
                direction = "desc",
                limit = limit,
                offset = offset,
            )
        }

        val starredResult = fetchEntriesPaged(
            maxPages = maxStarredPages,
            maxItems = null,
        ) { offset, limit ->
            apiClient.fetchEntries(
                account = account,
                starred = true,
                order = "published_at",
                direction = "desc",
                limit = limit,
                offset = offset,
            )
        }

        val entriesById = LinkedHashMap<Long, MinifluxEntryDto>(
            unreadResult.entries.size + readResult.entries.size + starredResult.entries.size,
        )
        val unreadIds = LinkedHashSet<Long>(unreadResult.entries.size)
        val starredIds = LinkedHashSet<Long>(starredResult.entries.size)
        var maxChangedAtSec = 0L
        var maxEntryId = 0L
        var oldestReadPublishedSec = Long.MAX_VALUE

        fun recordEntry(entry: MinifluxEntryDto, isFromReadWindow: Boolean) {
            if (entry.id <= 0L) return
            if (entry.status.equals(STATUS_REMOVED, ignoreCase = true)) return
            entriesById[entry.id] = entry
            if (entry.id > maxEntryId) maxEntryId = entry.id
            val entryChangedSec = resolveEntryChangedSec(entry)
            if (entryChangedSec > maxChangedAtSec) maxChangedAtSec = entryChangedSec
            if (entry.status.equals(STATUS_UNREAD, ignoreCase = true)) {
                unreadIds.add(entry.id)
            }
            if (entry.starred) {
                starredIds.add(entry.id)
            }
            if (isFromReadWindow) {
                val pubSec = resolveEntryPublishedSec(entry)
                if (pubSec in 1L until oldestReadPublishedSec) {
                    oldestReadPublishedSec = pubSec
                }
            }
        }

        for (entry in unreadResult.entries) recordEntry(entry, isFromReadWindow = false)
        for (entry in readResult.entries) recordEntry(entry, isFromReadWindow = true)
        for (entry in starredResult.entries) recordEntry(entry, isFromReadWindow = false)

        val resolvedChangedAtSec = maxChangedAtSec.takeIf { it > 0L } ?: (syncStartedMs / 1_000L)
        val normalized = mapAndStreamChunks(
            entries = entriesById.values.toList(),
            feedsById = feedsById,
            onProgress = onProgress,
            knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
            onHtmlChunk = onHtmlChunk,
        )

        val feedTruncated = unreadResult.truncated || readResult.truncated
        val unreadComplete = !unreadResult.truncated && unreadIds.size <= maxStoredExtraIds
        val starredComplete = !starredResult.truncated && starredIds.size <= maxStoredExtraIds
        val initialHistoryCursorSec = when {
            readResult.truncated && oldestReadPublishedSec in 1L until Long.MAX_VALUE -> oldestReadPublishedSec
            cutoffSec > 0L -> cutoffSec
            else -> null
        }

        return BackendSyncResult(
            items = normalized,
            authoritativeLocations = if (!feedTruncated) {
                setOf(NormalizedArticleLocation.FEED)
            } else {
                emptySet()
            },
            truncatedLocations = if (feedTruncated) {
                setOf(NormalizedArticleLocation.FEED)
            } else {
                emptySet()
            },
            nextHistoryCursor = initialHistoryCursorSec?.toString(),
            historyInitialized = initialHistoryCursorSec != null,
            historyExhausted = false,
            updatedExtrasJson = encodeTabSyncExtras(
                lastChangedAtSec = resolvedChangedAtSec,
                lastMaxEntryId = maxEntryId,
                unreadIds = unreadIds,
                starredIds = starredIds,
                unreadIdsComplete = unreadComplete,
                starredIdsComplete = starredComplete,
                crawlerFeedIds = crawlerFeedIds,
            ),
            syncWatermarkIsoOrMs = if (feedTruncated) syncState?.lastSyncWatermark else watermarkIso,
            authoritativeUnreadRemoteIds = if (!unreadResult.truncated) {
                unreadIds.mapTo(HashSet(unreadIds.size)) { it.toString() }
            } else {
                null
            },
            authoritativeStarredRemoteIds = if (!starredResult.truncated) {
                starredIds.mapTo(HashSet(starredIds.size)) { it.toString() }
            } else {
                null
            },
        )
    }

    private suspend fun runIncrementalFeedSync(
        account: AccountRecord,
        syncState: TabSyncState?,
        prevExtras: MinifluxTabSyncExtras,
        watermarkIso: String,
        feedsById: Map<Long, MinifluxFeedDto>,
        crawlerFeedIds: Set<String>,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
        knownLocalFeedRemoteIds: Set<String>,
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        val sinceSec = (prevExtras.lastChangedAtSec - INCREMENTAL_OVERLAP_SEC).coerceAtLeast(0L)
        val changedResult = fetchEntriesPaged(
            maxPages = maxDeltaPages,
            maxItems = null,
        ) { offset, limit ->
            apiClient.fetchEntries(
                account = account,
                globallyVisible = true,
                changedAfterSec = sinceSec,
                order = "changed_at",
                direction = "asc",
                limit = limit,
                offset = offset,
            )
        }

        val afterIdResult = if (prevExtras.lastMaxEntryId > 0L) {
            fetchEntriesPaged(
                maxPages = maxDeltaPages,
                maxItems = null,
            ) { offset, limit ->
                apiClient.fetchEntries(
                    account = account,
                    globallyVisible = true,
                    afterEntryId = prevExtras.lastMaxEntryId,
                    order = "id",
                    direction = "asc",
                    limit = limit,
                    offset = offset,
                )
            }
        } else {
            PagedEntriesResult(entries = emptyList(), truncated = false)
        }

        val mergedDelta = LinkedHashMap<Long, MinifluxEntryDto>(
            changedResult.entries.size + afterIdResult.entries.size,
        )
        for (entry in changedResult.entries) {
            if (entry.id > 0L) {
                mergedDelta[entry.id] = entry
            }
        }
        for (entry in afterIdResult.entries) {
            if (entry.id <= 0L) continue
            val existing = mergedDelta[entry.id]
            if (existing == null || resolveEntryChangedSec(entry) >= resolveEntryChangedSec(existing)) {
                mergedDelta[entry.id] = entry
            }
        }

        val nextUnreadIds = LinkedHashSet<Long>(prevExtras.lastUnreadIds)
        val nextStarredIds = LinkedHashSet<Long>(prevExtras.lastStarredIds)
        val removedRemoteIds = LinkedHashSet<String>()
        val activeEntries = ArrayList<MinifluxEntryDto>(mergedDelta.size)
        var nextChangedAtSec = prevExtras.lastChangedAtSec
        for (entry in changedResult.entries) {
            if (entry.id <= 0L) continue
            val entryChangedSec = resolveEntryChangedSec(entry)
            if (entryChangedSec > nextChangedAtSec) nextChangedAtSec = entryChangedSec
        }
        if (!changedResult.truncated) {
            for (entry in afterIdResult.entries) {
                if (entry.id <= 0L) continue
                val entryChangedSec = resolveEntryChangedSec(entry)
                if (entryChangedSec > nextChangedAtSec) nextChangedAtSec = entryChangedSec
            }
        }

        var nextMaxEntryId = prevExtras.lastMaxEntryId
        for (entry in afterIdResult.entries) {
            if (entry.id > nextMaxEntryId) nextMaxEntryId = entry.id
        }
        if (!afterIdResult.truncated) {
            for (entry in changedResult.entries) {
                if (entry.id > nextMaxEntryId) nextMaxEntryId = entry.id
            }
        }

        for (entry in mergedDelta.values) {
            val statusLower = entry.status.trim().lowercase(Locale.US)
            when (statusLower) {
                STATUS_UNREAD -> {
                    nextUnreadIds.add(entry.id)
                    if (entry.starred) nextStarredIds.add(entry.id) else nextStarredIds.remove(entry.id)
                    activeEntries.add(entry)
                }
                STATUS_REMOVED -> {
                    nextUnreadIds.remove(entry.id)
                    nextStarredIds.remove(entry.id)
                    removedRemoteIds.add(entry.id.toString())
                }
                else -> {
                    nextUnreadIds.remove(entry.id)
                    if (entry.starred) nextStarredIds.add(entry.id) else nextStarredIds.remove(entry.id)
                    activeEntries.add(entry)
                }
            }
        }

        val normalized = mapAndStreamChunks(
            entries = activeEntries,
            feedsById = feedsById,
            onProgress = onProgress,
            knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
            onHtmlChunk = onHtmlChunk,
        )

        val deltaTruncated = changedResult.truncated || afterIdResult.truncated
        val unreadComplete = prevExtras.unreadIdsComplete &&
            !deltaTruncated &&
            nextUnreadIds.size <= maxStoredExtraIds
        val starredComplete = prevExtras.starredIdsComplete &&
            !deltaTruncated &&
            nextStarredIds.size <= maxStoredExtraIds

        return BackendSyncResult(
            items = normalized,
            deletedOrMovedOutRemoteIds = removedRemoteIds,
            authoritativeLocations = emptySet(),
            truncatedLocations = if (deltaTruncated) {
                setOf(NormalizedArticleLocation.FEED)
            } else {
                emptySet()
            },
            nextHistoryCursor = null,
            historyInitialized = false,
            historyExhausted = false,
            updatedExtrasJson = encodeTabSyncExtras(
                lastChangedAtSec = nextChangedAtSec,
                lastMaxEntryId = nextMaxEntryId,
                unreadIds = nextUnreadIds,
                starredIds = nextStarredIds,
                unreadIdsComplete = unreadComplete,
                starredIdsComplete = starredComplete,
                crawlerFeedIds = crawlerFeedIds,
            ),
            syncWatermarkIsoOrMs = if (deltaTruncated) syncState?.lastSyncWatermark else watermarkIso,
            authoritativeUnreadRemoteIds = if (unreadComplete) {
                nextUnreadIds.mapTo(HashSet(nextUnreadIds.size)) { it.toString() }
            } else {
                null
            },
            authoritativeStarredRemoteIds = if (starredComplete) {
                nextStarredIds.mapTo(HashSet(nextStarredIds.size)) { it.toString() }
            } else {
                null
            },
        )
    }

    suspend fun loadMoreFeedHistory(
        account: AccountRecord,
        syncState: TabSyncState,
        knownRemoteIds: Set<String>,
    ): RemotePageBatch<NormalizedDocument> {
        if (syncState.historyPaginationInitialized &&
            (syncState.historyExhausted || syncState.historyCursor.isNullOrBlank())
        ) {
            return RemotePageBatch(items = emptyList(), nextCursor = null)
        }

        val feeds = apiClient.fetchFeeds(account)
        val feedsById = feeds.associateBy { it.id }

        var cursorSec: Long? = syncState.historyCursor?.trim()?.toLongOrNull()?.takeIf { it > 0L }
            ?: syncState.oldestFeedCutoffMs.takeIf { it > 0L }?.div(1_000L)?.takeIf { it > 0L }
        val collected = ArrayList<NormalizedDocument>()
        val seenIds = HashSet<String>(knownRemoteIds)
        var pagesWalked = 0
        var reportedTotal = 0

        while (pagesWalked < MAX_HISTORY_CATCHUP_PAGES) {
            val response = apiClient.fetchEntries(
                account = account,
                globallyVisible = true,
                publishedBeforeSec = cursorSec,
                order = "published_at",
                direction = "desc",
                limit = pageSize,
                offset = 0,
            )
            pagesWalked++
            reportedTotal = response.total

            if (response.entries.isEmpty()) {
                cursorSec = null
                break
            }

            var pageOldestPublishedSec = Long.MAX_VALUE
            for (entry in response.entries) {
                if (entry.id <= 0L) continue
                val pubSec = resolveEntryPublishedSec(entry)
                if (pubSec in 1L until pageOldestPublishedSec) {
                    pageOldestPublishedSec = pubSec
                }
                if (entry.status.equals(STATUS_REMOVED, ignoreCase = true)) continue
                val remoteId = entry.id.toString()
                if (seenIds.add(remoteId)) {
                    collected.add(mapEntryToNormalized(entry, feedsById))
                }
            }

            val hasMore = response.entries.size >= pageSize &&
                (response.total <= 0 || response.entries.size < response.total)
            if (!hasMore || pageOldestPublishedSec == Long.MAX_VALUE) {
                cursorSec = null
                break
            }

            val nextSec = if (cursorSec != null && pageOldestPublishedSec >= cursorSec) {
                (cursorSec - 1L).takeIf { it > 0L }
            } else {
                pageOldestPublishedSec
            }
            cursorSec = nextSec
            if (collected.isNotEmpty() || cursorSec == null) {
                break
            }
        }

        return RemotePageBatch(
            items = collected,
            nextCursor = cursorSec?.toString(),
            reportedTotal = reportedTotal,
        )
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
            val num = raw.trim().toLongOrNull()?.takeIf { it > 0L }
            if (num == null) {
                permanentFailedIds.add(raw)
            } else {
                originalsByNumericId.getOrPut(num) { ArrayList(1) }.add(raw)
            }
        }

        val targetStatus = if (seen) STATUS_READ else STATUS_UNREAD
        for (chunk in originalsByNumericId.keys.chunked(BULK_STATUS_CHUNK_SIZE)) {
            try {
                apiClient.updateEntriesStatus(
                    account = account,
                    entryIds = chunk,
                    status = targetStatus,
                )
                for (id in chunk) {
                    succeededIds.addAll(originalsByNumericId[id].orEmpty())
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
        val entryId = remoteId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux entry id: $remoteId")
        apiClient.updateEntryStarred(
            account = account,
            entryId = entryId,
            starred = isFavorite,
        )
        return knownOpaqueTagsJson
    }

    suspend fun fetchArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): NormalizedDocument? {
        val entryId = remoteId.trim().toLongOrNull()?.takeIf { it > 0L } ?: return null
        val entry = apiClient.fetchEntry(account, entryId) ?: return null
        if (entry.status.equals(STATUS_REMOVED, ignoreCase = true)) return null
        val cachedCrawler = entry.feedId.takeIf { it > 0L }
            ?.let { isFeedAutoFullTextEnabled(account, it.toString()) == true }
            ?: false
        val doc = mapEntryToNormalized(
            entry = entry,
            feedsById = emptyMap(),
            crawlerOverride = cachedCrawler,
        )
        return doc.takeIf { !it.htmlContent.isNullOrBlank() }
    }

    suspend fun fetchArticlesHtmlByIds(
        account: AccountRecord,
        remoteIds: List<String>,
    ): List<NormalizedDocument> {
        val numericIds = remoteIds.asSequence()
            .mapNotNull { it.trim().toLongOrNull()?.takeIf { id -> id > 0L } }
            .distinct()
            .toList()
        if (numericIds.isEmpty()) return emptyList()
        val results = ArrayList<NormalizedDocument>(numericIds.size)
        for (entryId in numericIds) {
            val entry = apiClient.fetchEntry(account, entryId) ?: continue
            if (entry.status.equals(STATUS_REMOVED, ignoreCase = true)) continue
            val cachedCrawler = entry.feedId.takeIf { it > 0L }
                ?.let { isFeedAutoFullTextEnabled(account, it.toString()) == true }
                ?: false
            val doc = mapEntryToNormalized(
                entry = entry,
                feedsById = emptyMap(),
                crawlerOverride = cachedCrawler,
            )
            if (!doc.htmlContent.isNullOrBlank()) {
                results.add(doc)
            }
        }
        return results
    }

    suspend fun fetchFullArticleHtml(
        account: AccountRecord,
        remoteId: String,
    ): ExtractedArticleContent? {
        val entryId = remoteId.trim().toLongOrNull()?.takeIf { it > 0L } ?: return null
        val response = apiClient.fetchEntryOriginalContent(
            account = account,
            entryId = entryId,
            updateContent = true,
        ) ?: return null
        val html = response.content?.takeIf { it.isNotBlank() } ?: return null
        val wordCount = PlainTextSanitizer.estimateWordCount(html).takeIf { it > 0 }
        return ExtractedArticleContent(
            htmlContent = html,
            wordCount = wordCount,
        )
    }

    fun isFeedAutoFullTextEnabled(
        account: AccountRecord,
        feedId: String,
    ): Boolean? {
        val cleanFeedId = feedId.trim()
        if (cleanFeedId.isEmpty()) return null
        val state = readCrawlerState(account.id)
        if (!state.feedCrawlerKnown) return null
        return cleanFeedId in state.crawlerFeedIds
    }

    suspend fun setFeedAutoFullText(
        account: AccountRecord,
        feedId: String,
        enabled: Boolean,
    ): Boolean {
        val numericFeedId = feedId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux feed id: $feedId")
        val updatedFeed = apiClient.updateFeedCrawler(
            account = account,
            feedId = numericFeedId,
            crawler = enabled,
        )
        val canonicalId = numericFeedId.toString()
        crawlerStateMutex.withLock {
            val current = readCrawlerState(account.id)
            val nextIds = LinkedHashSet(current.crawlerFeedIds)
            if (updatedFeed.crawler) {
                nextIds.add(canonicalId)
            } else {
                nextIds.remove(canonicalId)
            }
            val tracker = accountCrawlerMutations.getOrPut(account.id) { AccountCrawlerMutationTracker() }
            tracker.version += 1L
            tracker.overrides[canonicalId] = tracker.version to updatedFeed.crawler
            persistCrawlerStateLocked(account.id, nextIds)
        }
        return updatedFeed.crawler
    }

    private suspend fun fetchEntriesPaged(
        maxPages: Int,
        maxItems: Int?,
        fetchPage: suspend (offset: Int, limit: Int) -> MinifluxEntriesResponseDto,
    ): PagedEntriesResult {
        val collected = ArrayList<MinifluxEntryDto>()
        var offset = 0
        var pagesFetched = 0
        var truncated = false

        while (pagesFetched < maxPages) {
            val remainingCap = if (maxItems != null) maxItems - collected.size else pageSize
            if (remainingCap <= 0) {
                truncated = true
                break
            }
            val requestLimit = minOf(pageSize, remainingCap).coerceAtLeast(1)
            val response = fetchPage(offset, requestLimit)
            pagesFetched++
            if (response.entries.isEmpty()) {
                break
            }
            collected.addAll(response.entries)
            offset += response.entries.size

            val hasMoreByCount = response.entries.size >= requestLimit &&
                (response.total <= 0 || offset < response.total)
            if (!hasMoreByCount) {
                break
            }
            if (pagesFetched >= maxPages || (maxItems != null && collected.size >= maxItems)) {
                truncated = true
                break
            }
        }

        return PagedEntriesResult(
            entries = collected,
            truncated = truncated,
        )
    }

    private suspend fun mapAndStreamChunks(
        entries: List<MinifluxEntryDto>,
        feedsById: Map<Long, MinifluxFeedDto>,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
        knownLocalFeedRemoteIds: Set<String>,
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
    ): List<NormalizedDocument> {
        if (entries.isEmpty()) return emptyList()
        val total = entries.size
        val normalized = ArrayList<NormalizedDocument>(total)
        var processed = 0
        onProgress?.invoke(0, total)

        for (chunk in entries.chunked(HTML_STREAM_CHUNK_SIZE)) {
            val mappedChunk = chunk.map { entry -> mapEntryToNormalized(entry, feedsById) }
            if (onHtmlChunk != null) {
                val htmlChunk = mappedChunk.filter { doc ->
                    !doc.htmlContent.isNullOrBlank() &&
                        (doc.remoteId !in knownLocalFeedRemoteIds || doc.isFullTextContent)
                }
                if (htmlChunk.isNotEmpty()) {
                    onHtmlChunk(htmlChunk)
                }
                for (doc in mappedChunk) {
                    normalized.add(
                        if (doc.htmlContent != null) doc.copy(htmlContent = null) else doc,
                    )
                }
            } else {
                normalized.addAll(mappedChunk)
            }
            processed += chunk.size
            onProgress?.invoke(processed, total)
        }
        return normalized
    }

    private fun mapEntryToNormalized(
        entry: MinifluxEntryDto,
        feedsById: Map<Long, MinifluxFeedDto>,
        crawlerOverride: Boolean = false,
    ): NormalizedDocument {
        val feed = feedsById[entry.feedId] ?: entry.feed
        val rawHtml = entry.content?.takeIf { it.isNotBlank() }
        val isCrawlerEnabled = (feed?.crawler == true) || crawlerOverride
        val isFullText = isCrawlerEnabled && !rawHtml.isNullOrBlank()

        val publishedMs = IsoTimestamps.parseEpochMs(entry.publishedAt)
        val createdMs = IsoTimestamps.parseEpochMs(entry.createdAt)
        val changedMs = IsoTimestamps.parseEpochMs(entry.changedAt)
        val resolvedPublishedMs = publishedMs.takeIf { it > 0L }
            ?: createdMs.takeIf { it > 0L }
            ?: changedMs
        val resolvedAddedMs = createdMs.takeIf { it > 0L } ?: resolvedPublishedMs
        val resolvedUpdatedMs = maxOf(changedMs, resolvedPublishedMs, resolvedAddedMs)

        val cleanTitle = PlainTextSanitizer.sanitizeTitle(entry.title).ifEmpty { "Untitled Article" }
        val cleanAuthor = PlainTextSanitizer.sanitizeAuthor(entry.author)
        val cleanSourceName = PlainTextSanitizer.sanitizeSourceName(feed?.title).ifEmpty { "Feed" }
        val cleanSummary = PlainTextSanitizer.sanitizeSummary(rawHtml)
        val approxWords = PlainTextSanitizer.estimateWordCount(rawHtml)
        val readingMinutes = entry.readingTime.takeIf { it > 0 }
            ?: PlainTextSanitizer.estimateReadingMinutes(approxWords)

        val resolvedFeedId = entry.feedId.takeIf { it > 0L }?.toString()
            ?: feed?.id?.takeIf { it > 0L }?.toString()
        val feedHomeUrl = PlainTextSanitizer.sanitizeHttpUrl(feed?.siteUrl)
            ?: PlainTextSanitizer.sanitizeHttpUrl(feed?.feedUrl)

        return NormalizedDocument(
            remoteId = entry.id.toString(),
            tabSlot = TabSlot.FEED,
            location = NormalizedArticleLocation.FEED,
            title = cleanTitle,
            author = cleanAuthor,
            sourceName = cleanSourceName,
            summary = cleanSummary,
            wordCount = approxWords,
            readingMinutes = readingMinutes,
            coverUrl = null,
            sourceUrl = PlainTextSanitizer.sanitizeHttpUrl(entry.url),
            htmlContent = rawHtml,
            isFullTextContent = isFullText,
            extractedContentUrl = null,
            isSeen = !entry.status.equals(STATUS_UNREAD, ignoreCase = true),
            readingProgress = 0f,
            isFavorite = entry.starred,
            remoteUpdatedAtMs = resolvedUpdatedMs,
            addedAtMs = resolvedAddedMs,
            publishedAtMs = resolvedPublishedMs,
            lastMovedAtMs = 0L,
            opaqueTagsJson = "[]",
            feedId = resolvedFeedId,
            feedHomeUrl = feedHomeUrl,
            sourceIconUrl = null,
        )
    }

    private fun resolveEntryChangedSec(entry: MinifluxEntryDto): Long {
        val ms = IsoTimestamps.parseEpochMs(entry.changedAt).takeIf { it > 0L }
            ?: IsoTimestamps.parseEpochMs(entry.createdAt).takeIf { it > 0L }
            ?: IsoTimestamps.parseEpochMs(entry.publishedAt)
        return (ms / 1_000L).coerceAtLeast(0L)
    }

    private fun resolveEntryPublishedSec(entry: MinifluxEntryDto): Long {
        val ms = IsoTimestamps.parseEpochMs(entry.publishedAt).takeIf { it > 0L }
            ?: IsoTimestamps.parseEpochMs(entry.createdAt).takeIf { it > 0L }
            ?: IsoTimestamps.parseEpochMs(entry.changedAt)
        return (ms / 1_000L).coerceAtLeast(0L)
    }

    private fun readCrawlerState(accountId: AccountId): CachedCrawlerState {
        val raw = accountExtrasStore.getAccountExtrasJson(accountId)
        val cached = crawlerStateCache[accountId]
        if (cached != null && cached.rawJson == raw) {
            return cached
        }
        val decoded = if (raw.isBlank() || raw.trim() == "{}") {
            MinifluxAccountExtras()
        } else {
            runCatching {
                SharedJson.json.decodeFromString(MinifluxAccountExtras.serializer(), raw)
            }.getOrDefault(MinifluxAccountExtras())
        }
        val state = CachedCrawlerState(
            rawJson = raw,
            feedCrawlerKnown = decoded.feedCrawlerKnown,
            crawlerFeedIds = decoded.crawlerFeedIds,
        )
        crawlerStateCache[accountId] = state
        return state
    }

    private suspend fun persistCrawlerStateLocked(
        accountId: AccountId,
        crawlerFeedIds: Set<String>,
    ) {
        val encoded = SharedJson.json.encodeToString(
            MinifluxAccountExtras.serializer(),
            MinifluxAccountExtras(
                feedCrawlerKnown = true,
                crawlerFeedIds = crawlerFeedIds,
            ),
        )
        accountExtrasStore.setAccountExtrasJson(accountId, encoded)
        crawlerStateCache[accountId] = CachedCrawlerState(
            rawJson = encoded,
            feedCrawlerKnown = true,
            crawlerFeedIds = crawlerFeedIds.toSet(),
        )
    }

    private fun decodeTabSyncExtras(rawJson: String?): MinifluxTabSyncExtras {
        if (rawJson.isNullOrBlank() || rawJson.trim() == "{}") return MinifluxTabSyncExtras()
        return runCatching {
            SharedJson.json.decodeFromString(MinifluxTabSyncExtras.serializer(), rawJson)
        }.getOrDefault(MinifluxTabSyncExtras())
    }

    private fun encodeTabSyncExtras(
        lastChangedAtSec: Long,
        lastMaxEntryId: Long,
        unreadIds: Set<Long>,
        starredIds: Set<Long>,
        unreadIdsComplete: Boolean,
        starredIdsComplete: Boolean,
        crawlerFeedIds: Set<String>,
    ): String {
        val cappedUnread = if (unreadIds.size > maxStoredExtraIds) {
            unreadIds.sortedDescending().take(maxStoredExtraIds).toHashSet()
        } else {
            unreadIds
        }
        val cappedStarred = if (starredIds.size > maxStoredExtraIds) {
            starredIds.sortedDescending().take(maxStoredExtraIds).toHashSet()
        } else {
            starredIds
        }
        return SharedJson.json.encodeToString(
            MinifluxTabSyncExtras.serializer(),
            MinifluxTabSyncExtras(
                initialized = true,
                lastChangedAtSec = lastChangedAtSec,
                lastMaxEntryId = lastMaxEntryId,
                lastUnreadIds = cappedUnread,
                lastStarredIds = cappedStarred,
                unreadIdsComplete = unreadIdsComplete && unreadIds.size <= maxStoredExtraIds,
                starredIdsComplete = starredIdsComplete && starredIds.size <= maxStoredExtraIds,
                crawlerFeedIds = crawlerFeedIds,
                feedCrawlerKnown = true,
            ),
        )
    }

    companion object {
        private const val STATUS_UNREAD = "unread"
        private const val STATUS_READ = "read"
        private const val STATUS_REMOVED = "removed"

        private const val THIRTY_DAYS_MS = 30L * 24L * 3_600_000L
        private const val INCREMENTAL_OVERLAP_SEC = 120L
        private const val DEFAULT_PAGE_SIZE = MinifluxApiClient.DEFAULT_PAGE_SIZE
        private const val HTML_STREAM_CHUNK_SIZE = 100
        private const val BULK_STATUS_CHUNK_SIZE = 100
        private const val MAX_HISTORY_CATCHUP_PAGES = 5

        internal const val MAX_UNREAD_PAGES = 20
        internal const val MAX_READ_PAGES = 5
        internal const val MAX_STARRED_PAGES = 10
        internal const val MAX_DELTA_PAGES = 20
        internal const val MAX_FEED_UNREAD_IDS = 10_000
        internal const val MAX_STORED_EXTRA_IDS = 10_000

        val FEED_CAPABILITIES = BackendCapabilities(
            supportsRemoteProgressSync = false,
            canMoveFromFeedInPlace = false,
            supportsManualFullTextFetch = true,
            supportsPerFeedAutoFullText = true,
            supportsReadingSessions = false,
            supportsLoadMoreHistory = true,
            supportsArchive = false,
            supportsFavorites = true,
            supportsFavicons = true,
            supportsSaveUrl = false,
        )
    }
}
