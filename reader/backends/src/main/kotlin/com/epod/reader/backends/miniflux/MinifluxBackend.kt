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
import com.epod.reader.backends.model.TabSyncState
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
    private val unreadAscSwitchThreshold: Int = UNREAD_ASC_SWITCH_THRESHOLD,
) {
    private data class CachedCrawlerState(
        val rawJson: String,
        val feedCrawlerKnown: Boolean,
        val crawlerFeedIds: Set<String>,
    )

    private data class PagedFetchSummary(
        val fetchedCount: Int,
        val truncated: Boolean,
        val firstPageTotal: Int,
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
        try {
            val feeds = apiClient.fetchFeeds(account)
            val localFeedsById = HashMap<Long, MinifluxFeedDto>(feeds.size)
            val fetchedCrawlerFeedIds = LinkedHashSet<String>()
            for (feed in feeds) {
                if (feed.id <= 0L) continue
                localFeedsById[feed.id] = feed
                if (feed.crawler) {
                    fetchedCrawlerFeedIds.add(feed.id.toString())
                }
            }
            feedsById = localFeedsById
            crawlerStateMutex.withLock {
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
            !prevExtras.initialized ||
            prevExtras.needsFullResync

        return if (isFullSync) {
            runFullFeedSync(
                account = account,
                syncState = syncState,
                prevExtras = prevExtras,
                syncStartedMs = syncStartedMs,
                watermarkIso = watermarkIso,
                feedWindowCutoffMs = feedWindowCutoffMs,
                feedsById = feedsById,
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
                onProgress = onProgress,
                knownLocalFeedRemoteIds = knownLocalFeedRemoteIds,
                onHtmlChunk = onHtmlChunk,
            )
        }
    }

    private suspend fun runFullFeedSync(
        account: AccountRecord,
        syncState: TabSyncState?,
        prevExtras: MinifluxTabSyncExtras,
        syncStartedMs: Long,
        watermarkIso: String,
        feedWindowCutoffMs: Long,
        feedsById: Map<Long, MinifluxFeedDto>,
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
        knownLocalFeedRemoteIds: Set<String>,
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        val docsById = LinkedHashMap<Long, NormalizedDocument>()
        val unreadIds = LinkedHashSet<Long>()
        val starredIds = LinkedHashSet<Long>()
        val streamedHtmlIds = HashSet<Long>()
        var maxChangedAtSec = 0L
        var maxEntryId = 0L
        var oldestReadPublishedSec = Long.MAX_VALUE
        var streamedLoadedCount = 0
        var streamedEstimatedTotal = 0

        suspend fun processFullSyncPage(
            entries: List<MinifluxEntryDto>,
            isFromReadWindow: Boolean,
            passEstimatedTotal: Int,
        ) {
            if (entries.isEmpty()) return
            val htmlChunk = if (onHtmlChunk != null) ArrayList<NormalizedDocument>(entries.size) else null
            for (entry in entries) {
                if (entry.id <= 0L) continue
                if (entry.status.equals(MINIFLUX_STATUS_REMOVED, ignoreCase = true)) {
                    docsById.remove(entry.id)
                    unreadIds.remove(entry.id)
                    starredIds.remove(entry.id)
                    continue
                }
                if (entry.id > maxEntryId) maxEntryId = entry.id
                val entryChangedSec = resolveEntryChangedSec(entry)
                if (entryChangedSec > maxChangedAtSec) maxChangedAtSec = entryChangedSec
                if (entry.status.equals(MINIFLUX_STATUS_UNREAD, ignoreCase = true)) {
                    unreadIds.add(entry.id)
                } else {
                    unreadIds.remove(entry.id)
                }
                if (entry.starred) {
                    starredIds.add(entry.id)
                } else {
                    starredIds.remove(entry.id)
                }
                if (isFromReadWindow) {
                    val pubSec = resolveEntryPublishedSec(entry)
                    if (pubSec in 1L until oldestReadPublishedSec) {
                        oldestReadPublishedSec = pubSec
                    }
                }
                val mapped = mapEntryToNormalized(entry, feedsById)
                if (htmlChunk != null) {
                    if (isEligibleForHtmlChunk(mapped, knownLocalFeedRemoteIds) && streamedHtmlIds.add(entry.id)) {
                        htmlChunk.add(mapped)
                    }
                    docsById[entry.id] = mapped.withoutHtmlContent()
                } else {
                    docsById[entry.id] = mapped
                }
            }
            if (!htmlChunk.isNullOrEmpty()) {
                onHtmlChunk!!(htmlChunk)
            }
            streamedLoadedCount += entries.size
            val reportedTotal = maxOf(streamedEstimatedTotal, passEstimatedTotal, streamedLoadedCount)
            streamedEstimatedTotal = reportedTotal
            onProgress?.invoke(streamedLoadedCount, reportedTotal)
        }

        // Pass 1: Unread entries (page 1 desc; switch remaining pages to asc when total in (threshold+1..cap)
        // to avoid evicting newest entries in oldest-first slot trackers without dropping newest when total > cap).
        val effectiveUnreadCap = minOf(
            maxUnreadPages.toLong() * pageSize.toLong(),
            maxFeedUnreadIds.toLong(),
        ).coerceAtLeast(0L).toInt()
        val unreadTruncated = if (maxUnreadPages <= 0 || effectiveUnreadCap <= 0) {
            false
        } else {
            val page1Limit = minOf(pageSize, effectiveUnreadCap).coerceAtLeast(1)
            val page1 = apiClient.fetchEntries(
                account = account,
                status = MINIFLUX_STATUS_UNREAD,
                globallyVisible = true,
                order = "published_at",
                direction = "desc",
                limit = page1Limit,
                offset = 0,
            )
            val unreadPassEst = if (page1.total > 0) minOf(page1.total, effectiveUnreadCap) else page1.entries.size
            val page1Entries = if (page1.entries.size > effectiveUnreadCap) {
                page1.entries.take(effectiveUnreadCap)
            } else {
                page1.entries
            }
            val page1Ids = HashSet<Long>(page1Entries.size)
            for (entry in page1Entries) {
                if (entry.id > 0L) page1Ids.add(entry.id)
            }
            processFullSyncPage(
                entries = page1Entries,
                isFromReadWindow = false,
                passEstimatedTotal = unreadPassEst,
            )

            val page1HasMore = page1.entries.size >= page1Limit &&
                (page1.total <= 0 || page1.entries.size < page1.total)
            when {
                page1.entries.isEmpty() || !page1HasMore -> false
                maxUnreadPages <= 1 || page1Entries.size >= effectiveUnreadCap -> true
                page1.total in (unreadAscSwitchThreshold + 1)..effectiveUnreadCap -> {
                    val unseenPage1Ids = HashSet(page1Ids)
                    fetchEntriesPaged(
                        maxPages = maxUnreadPages - 1,
                        maxItems = (effectiveUnreadCap - page1Entries.size).coerceAtLeast(0),
                        startOffset = 0,
                        isFullyCovered = { offset, total ->
                            total > 0 && offset + unseenPage1Ids.size >= total
                        },
                        fetchPage = { offset, limit ->
                            apiClient.fetchEntries(
                                account = account,
                                status = MINIFLUX_STATUS_UNREAD,
                                globallyVisible = true,
                                order = "published_at",
                                direction = "asc",
                                limit = limit,
                                offset = offset,
                            )
                        },
                        onPage = { entries, total ->
                            for (entry in entries) {
                                unseenPage1Ids.remove(entry.id)
                            }
                            val est = if (total > 0) minOf(total, effectiveUnreadCap) else streamedLoadedCount + entries.size
                            processFullSyncPage(
                                entries = entries,
                                isFromReadWindow = false,
                                passEstimatedTotal = est,
                            )
                        },
                    ).truncated
                }
                else -> {
                    fetchEntriesPaged(
                        maxPages = maxUnreadPages - 1,
                        maxItems = (effectiveUnreadCap - page1Entries.size).coerceAtLeast(0),
                        startOffset = page1.entries.size,
                        fetchPage = { offset, limit ->
                            apiClient.fetchEntries(
                                account = account,
                                status = MINIFLUX_STATUS_UNREAD,
                                globallyVisible = true,
                                order = "published_at",
                                direction = "desc",
                                limit = limit,
                                offset = offset,
                            )
                        },
                        onPage = { entries, total ->
                            val est = if (total > 0) minOf(total, effectiveUnreadCap) else streamedLoadedCount + entries.size
                            processFullSyncPage(
                                entries = entries,
                                isFromReadWindow = false,
                                passEstimatedTotal = est,
                            )
                        },
                    ).truncated
                }
            }
        }

        // Pass 2: Read entries within feed window
        val cutoffMs = feedWindowCutoffMs.takeIf { it > 0L }
            ?: (syncStartedMs - THIRTY_DAYS_MS).coerceAtLeast(0L)
        val cutoffSec = (cutoffMs / 1_000L).coerceAtLeast(0L)
        val readBaseLoaded = streamedLoadedCount
        val maxReadCap = (maxReadPages.toLong() * pageSize.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val readResult = fetchEntriesPaged(
            maxPages = maxReadPages,
            maxItems = null,
            fetchPage = { offset, limit ->
                apiClient.fetchEntries(
                    account = account,
                    status = MINIFLUX_STATUS_READ,
                    globallyVisible = true,
                    publishedAfterSec = cutoffSec,
                    order = "published_at",
                    direction = "desc",
                    limit = limit,
                    offset = offset,
                )
            },
            onPage = { entries, total ->
                val est = readBaseLoaded + if (total > 0) minOf(total, maxReadCap) else entries.size
                processFullSyncPage(
                    entries = entries,
                    isFromReadWindow = true,
                    passEstimatedTotal = est,
                )
            },
        )

        // Pass 3: Starred entries (aligned with globallyVisible = true)
        val starredBaseLoaded = streamedLoadedCount
        val maxStarredCap = (maxStarredPages.toLong() * pageSize.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val starredResult = fetchEntriesPaged(
            maxPages = maxStarredPages,
            maxItems = null,
            fetchPage = { offset, limit ->
                apiClient.fetchEntries(
                    account = account,
                    starred = true,
                    globallyVisible = true,
                    order = "published_at",
                    direction = "desc",
                    limit = limit,
                    offset = offset,
                )
            },
            onPage = { entries, total ->
                val est = starredBaseLoaded + if (total > 0) minOf(total, maxStarredCap) else entries.size
                processFullSyncPage(
                    entries = entries,
                    isFromReadWindow = false,
                    passEstimatedTotal = est,
                )
            },
        )

        val resolvedChangedAtSec = maxChangedAtSec.takeIf { it > 0L } ?: (syncStartedMs / 1_000L)
        val nextMinChangedAfterSec = when {
            prevExtras.needsFullResync -> maxOf(prevExtras.minChangedAfterSec, resolvedChangedAtSec)
            prevExtras.minChangedAfterSec > 0L &&
                (resolvedChangedAtSec - INCREMENTAL_OVERLAP_SEC).coerceAtLeast(0L) <= prevExtras.minChangedAfterSec ->
                prevExtras.minChangedAfterSec
            else -> 0L
        }

        val feedTruncated = unreadTruncated || readResult.truncated || starredResult.truncated
        val unreadComplete = !unreadTruncated && unreadIds.size <= maxStoredExtraIds
        val starredComplete = !starredResult.truncated && starredIds.size <= maxStoredExtraIds
        val initialHistoryCursorSec = when {
            readResult.truncated && oldestReadPublishedSec in 1L until Long.MAX_VALUE -> oldestReadPublishedSec + 1L
            cutoffSec > 0L -> cutoffSec + 1L
            else -> null
        }

        return BackendSyncResult(
            items = docsById.values.toList(),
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
            nextHistoryCursor = initialHistoryCursorSec?.let { formatMinifluxHistoryCursor(it, 0) },
            historyInitialized = initialHistoryCursorSec != null,
            historyExhausted = false,
            updatedExtrasJson = encodeTabSyncExtras(
                lastChangedAtSec = resolvedChangedAtSec,
                lastMaxEntryId = maxEntryId,
                unreadIds = unreadIds,
                starredIds = starredIds,
                unreadIdsComplete = unreadComplete,
                starredIdsComplete = starredComplete,
                needsFullResync = false,
                minChangedAfterSec = nextMinChangedAfterSec,
            ),
            syncWatermarkIsoOrMs = if (feedTruncated) syncState?.lastSyncWatermark else watermarkIso,
            authoritativeUnreadRemoteIds = if (!unreadTruncated) {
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
        onProgress: ((loaded: Int, total: Int) -> Unit)?,
        knownLocalFeedRemoteIds: Set<String>,
        onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
    ): BackendSyncResult<NormalizedDocument> {
        val sinceSec = maxOf(
            (prevExtras.lastChangedAtSec - INCREMENTAL_OVERLAP_SEC).coerceAtLeast(0L),
            prevExtras.minChangedAfterSec,
        )

        val docsById = LinkedHashMap<Long, NormalizedDocument>()
        val entryChangedSecById = HashMap<Long, Long>()
        val streamedHtmlChangedSecById = HashMap<Long, Long>()
        val nextUnreadIds = LinkedHashSet<Long>(prevExtras.lastUnreadIds)
        val nextStarredIds = LinkedHashSet<Long>(prevExtras.lastStarredIds)
        val removedRemoteIds = LinkedHashSet<String>()

        var changedPassMaxChangedSec = prevExtras.lastChangedAtSec
        var changedPassMaxEntryId = prevExtras.lastMaxEntryId
        var afterIdPassMaxChangedSec = prevExtras.lastChangedAtSec
        var afterIdPassMaxEntryId = prevExtras.lastMaxEntryId
        var streamedLoadedCount = 0
        var streamedEstimatedTotal = 0

        suspend fun processIncrementalPage(
            entries: List<MinifluxEntryDto>,
            isAfterIdPass: Boolean,
            passEstimatedTotal: Int,
        ) {
            if (entries.isEmpty()) return
            val htmlChunk = if (onHtmlChunk != null) ArrayList<NormalizedDocument>(entries.size) else null
            for (entry in entries) {
                if (entry.id <= 0L) continue
                val entryChangedSec = resolveEntryChangedSec(entry)
                if (!isAfterIdPass) {
                    if (entryChangedSec > changedPassMaxChangedSec) changedPassMaxChangedSec = entryChangedSec
                    if (entry.id > changedPassMaxEntryId) changedPassMaxEntryId = entry.id
                } else {
                    if (entryChangedSec > afterIdPassMaxChangedSec) afterIdPassMaxChangedSec = entryChangedSec
                    if (entry.id > afterIdPassMaxEntryId) afterIdPassMaxEntryId = entry.id
                }

                val prevChangedSec = entryChangedSecById[entry.id]
                if (prevChangedSec != null && entryChangedSec < prevChangedSec) {
                    continue
                }
                entryChangedSecById[entry.id] = entryChangedSec

                val statusLower = entry.status.trim().lowercase(Locale.US)
                when (statusLower) {
                    MINIFLUX_STATUS_REMOVED -> {
                        nextUnreadIds.remove(entry.id)
                        nextStarredIds.remove(entry.id)
                        docsById.remove(entry.id)
                        removedRemoteIds.add(entry.id.toString())
                    }
                    else -> {
                        if (statusLower == MINIFLUX_STATUS_UNREAD) {
                            nextUnreadIds.add(entry.id)
                        } else {
                            nextUnreadIds.remove(entry.id)
                        }
                        if (entry.starred) {
                            nextStarredIds.add(entry.id)
                        } else {
                            nextStarredIds.remove(entry.id)
                        }
                        removedRemoteIds.remove(entry.id.toString())
                        val mapped = mapEntryToNormalized(entry, feedsById)
                        if (htmlChunk != null) {
                            if (isEligibleForHtmlChunk(mapped, knownLocalFeedRemoteIds)) {
                                val prevStreamedSec = streamedHtmlChangedSecById[entry.id]
                                if (prevStreamedSec == null || entryChangedSec > prevStreamedSec) {
                                    streamedHtmlChangedSecById[entry.id] = entryChangedSec
                                    htmlChunk.add(mapped)
                                }
                            }
                            docsById[entry.id] = mapped.withoutHtmlContent()
                        } else {
                            docsById[entry.id] = mapped
                        }
                    }
                }
            }
            if (!htmlChunk.isNullOrEmpty()) {
                onHtmlChunk!!(htmlChunk)
            }
            streamedLoadedCount += entries.size
            val reportedTotal = maxOf(streamedEstimatedTotal, passEstimatedTotal, streamedLoadedCount)
            streamedEstimatedTotal = reportedTotal
            onProgress?.invoke(streamedLoadedCount, reportedTotal)
        }

        val maxDeltaCap = (maxDeltaPages.toLong() * pageSize.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val changedResult = fetchEntriesPaged(
            maxPages = maxDeltaPages,
            maxItems = null,
            fetchPage = { offset, limit ->
                apiClient.fetchEntries(
                    account = account,
                    globallyVisible = true,
                    changedAfterSec = sinceSec,
                    order = "changed_at",
                    direction = "asc",
                    limit = limit,
                    offset = offset,
                )
            },
            onPage = { entries, total ->
                val est = if (total > 0) minOf(total, maxDeltaCap) else streamedLoadedCount + entries.size
                processIncrementalPage(
                    entries = entries,
                    isAfterIdPass = false,
                    passEstimatedTotal = est,
                )
            },
        )

        val afterIdBaseLoaded = streamedLoadedCount
        val afterIdChangedBeforeSec = if (!changedResult.truncated) sinceSec + 1L else null
        val afterIdResult = if (prevExtras.lastMaxEntryId > 0L) {
            fetchEntriesPaged(
                maxPages = maxDeltaPages,
                maxItems = null,
                fetchPage = { offset, limit ->
                    apiClient.fetchEntries(
                        account = account,
                        globallyVisible = true,
                        changedBeforeSec = afterIdChangedBeforeSec,
                        afterEntryId = prevExtras.lastMaxEntryId,
                        order = "id",
                        direction = "asc",
                        limit = limit,
                        offset = offset,
                    )
                },
                onPage = { entries, total ->
                    val est = afterIdBaseLoaded + if (total > 0) minOf(total, maxDeltaCap) else entries.size
                    processIncrementalPage(
                        entries = entries,
                        isAfterIdPass = true,
                        passEstimatedTotal = est,
                    )
                },
            )
        } else {
            PagedFetchSummary(fetchedCount = 0, truncated = false, firstPageTotal = 0)
        }

        val nextChangedAtSec = if (!changedResult.truncated) {
            maxOf(changedPassMaxChangedSec, afterIdPassMaxChangedSec)
        } else {
            changedPassMaxChangedSec
        }
        val nextMaxEntryId = if (!afterIdResult.truncated) {
            maxOf(afterIdPassMaxEntryId, changedPassMaxEntryId)
        } else {
            afterIdPassMaxEntryId
        }

        val changedStalled = changedResult.truncated &&
            (nextChangedAtSec - INCREMENTAL_OVERLAP_SEC).coerceAtLeast(0L) <= sinceSec
        val nextNeedsFullResync = changedStalled
        val nextMinChangedAfterSec = when {
            changedStalled -> maxOf(prevExtras.minChangedAfterSec, nextChangedAtSec)
            !changedResult.truncated &&
                (nextChangedAtSec - INCREMENTAL_OVERLAP_SEC).coerceAtLeast(0L) > prevExtras.minChangedAfterSec -> 0L
            else -> prevExtras.minChangedAfterSec
        }

        val deltaTruncated = changedResult.truncated || afterIdResult.truncated
        val unreadComplete = prevExtras.unreadIdsComplete &&
            !deltaTruncated &&
            nextUnreadIds.size <= maxStoredExtraIds
        val starredComplete = prevExtras.starredIdsComplete &&
            !deltaTruncated &&
            nextStarredIds.size <= maxStoredExtraIds

        return BackendSyncResult(
            items = docsById.values.toList(),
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
                needsFullResync = nextNeedsFullResync,
                minChangedAfterSec = nextMinChangedAfterSec,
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
        val feedsById = HashMap<Long, MinifluxFeedDto>(feeds.size)
        for (feed in feeds) {
            if (feed.id > 0L) feedsById[feed.id] = feed
        }

        val parsedCursor = parseMinifluxHistoryCursor(syncState.historyCursor)
        val fallbackSec = syncState.oldestFeedCutoffMs.takeIf { it > 0L }?.div(1_000L)?.takeIf { it > 0L }?.plus(1L)
        var cursorSec: Long? = parsedCursor?.publishedBeforeSec ?: fallbackSec
        var cursorOffset: Int = parsedCursor?.offset ?: 0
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
                offset = cursorOffset,
            )
            pagesWalked++
            reportedTotal = response.total

            if (response.entries.isEmpty()) {
                cursorSec = null
                cursorOffset = 0
                break
            }

            var pageOldestPublishedSec = Long.MAX_VALUE
            for (entry in response.entries) {
                if (entry.id <= 0L) continue
                val pubSec = resolveEntryPublishedSec(entry)
                if (pubSec in 1L until pageOldestPublishedSec) {
                    pageOldestPublishedSec = pubSec
                }
                if (entry.status.equals(MINIFLUX_STATUS_REMOVED, ignoreCase = true)) continue
                val remoteId = entry.id.toString()
                if (seenIds.add(remoteId)) {
                    collected.add(mapEntryToNormalized(entry, feedsById))
                }
            }

            val nextOffset = cursorOffset + response.entries.size
            val hasMore = response.entries.isNotEmpty() &&
                if (response.total > 0) {
                    nextOffset < response.total
                } else {
                    response.entries.size >= pageSize
                }
            if (!hasMore) {
                cursorSec = null
                cursorOffset = 0
                break
            }

            val oldestSec = pageOldestPublishedSec.takeIf { it in 1L until Long.MAX_VALUE }
            if (oldestSec != null && (cursorSec == null || oldestSec + 1L < cursorSec)) {
                cursorSec = oldestSec + 1L
                cursorOffset = 0
            } else if (
                cursorSec != null &&
                (response.total <= 0 || nextOffset < response.total) &&
                nextOffset < MAX_HISTORY_SAME_SECOND_OFFSET
            ) {
                cursorOffset = nextOffset
            } else {
                cursorSec = null
                cursorOffset = 0
            }

            if (collected.isNotEmpty() || cursorSec == null) {
                break
            }
        }

        return RemotePageBatch(
            items = collected,
            nextCursor = cursorSec?.let { formatMinifluxHistoryCursor(it, cursorOffset) },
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

        val targetStatus = if (seen) MINIFLUX_STATUS_READ else MINIFLUX_STATUS_UNREAD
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
        if (entry.status.equals(MINIFLUX_STATUS_REMOVED, ignoreCase = true)) return null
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

        val semaphore = Semaphore(FETCH_ARTICLES_CONCURRENCY)
        val stopFetching = AtomicBoolean(false)
        val firstError = AtomicReference<Throwable?>(null)

        val fetchedDocs = coroutineScope {
            numericIds.map { entryId ->
                async {
                    if (stopFetching.get()) return@async null
                    semaphore.withPermit {
                        if (stopFetching.get()) return@withPermit null
                        try {
                            val entry = apiClient.fetchEntry(account, entryId) ?: return@withPermit null
                            if (entry.status.equals(MINIFLUX_STATUS_REMOVED, ignoreCase = true)) {
                                return@withPermit null
                            }
                            val cachedCrawler = entry.feedId.takeIf { it > 0L }
                                ?.let { isFeedAutoFullTextEnabled(account, it.toString()) == true }
                                ?: false
                            val doc = mapEntryToNormalized(
                                entry = entry,
                                feedsById = emptyMap(),
                                crawlerOverride = cachedCrawler,
                            )
                            doc.takeIf { !it.htmlContent.isNullOrBlank() }
                        } catch (err: CancellationException) {
                            throw err
                        } catch (err: BackendException.Unauthorized) {
                            throw err
                        } catch (err: BackendException.RateLimited) {
                            throw err
                        } catch (err: BackendException) {
                            firstError.compareAndSet(null, err)
                            stopFetching.set(true)
                            null
                        } catch (err: IOException) {
                            firstError.compareAndSet(null, err)
                            stopFetching.set(true)
                            null
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }

        if (fetchedDocs.isNotEmpty()) {
            return fetchedDocs
        }
        firstError.get()?.let { throw it }
        return emptyList()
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
        startOffset: Int = 0,
        isFullyCovered: ((offset: Int, total: Int) -> Boolean)? = null,
        fetchPage: suspend (offset: Int, limit: Int) -> MinifluxEntriesResponseDto,
        onPage: suspend (entries: List<MinifluxEntryDto>, total: Int) -> Unit,
    ): PagedFetchSummary {
        var offset = startOffset
        var fetchedCount = 0
        var pagesFetched = 0
        var truncated = false
        var firstPageTotal = 0

        while (pagesFetched < maxPages) {
            val remainingCap = if (maxItems != null) maxItems - fetchedCount else pageSize
            if (remainingCap <= 0) {
                truncated = true
                break
            }
            val requestLimit = minOf(pageSize, remainingCap).coerceAtLeast(1)
            val response = fetchPage(offset, requestLimit)
            if (pagesFetched == 0) {
                firstPageTotal = response.total
            }
            pagesFetched++
            if (response.entries.isEmpty()) {
                break
            }
            val pageEntries = if (maxItems != null && response.entries.size > remainingCap) {
                response.entries.take(remainingCap)
            } else {
                response.entries
            }
            onPage(pageEntries, response.total)
            fetchedCount += pageEntries.size
            offset += response.entries.size

            val hasMoreByCount = response.entries.size >= requestLimit &&
                (response.total <= 0 || offset < response.total)
            if (!hasMoreByCount || (isFullyCovered != null && isFullyCovered(offset, response.total))) {
                break
            }
            if (pagesFetched >= maxPages || (maxItems != null && fetchedCount >= maxItems)) {
                truncated = true
                break
            }
        }

        return PagedFetchSummary(
            fetchedCount = fetchedCount,
            truncated = truncated,
            firstPageTotal = firstPageTotal,
        )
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

    private fun canonicalizeCrawlerFeedIds(rawIds: Collection<String>): LinkedHashSet<String> {
        val sortedValidIds = rawIds.asSequence()
            .mapNotNull { it.trim().toLongOrNull()?.takeIf { id -> id > 0L } }
            .distinct()
            .sorted()
            .take(maxStoredExtraIds)
        val canonical = LinkedHashSet<String>()
        for (id in sortedValidIds) {
            canonical.add(id.toString())
        }
        return canonical
    }

    private suspend fun persistCrawlerStateLocked(
        accountId: AccountId,
        crawlerFeedIds: Set<String>,
    ) {
        val canonicalIds = canonicalizeCrawlerFeedIds(crawlerFeedIds)
        val encoded = SharedJson.json.encodeToString(
            MinifluxAccountExtras.serializer(),
            MinifluxAccountExtras(
                feedCrawlerKnown = true,
                crawlerFeedIds = canonicalIds,
            ),
        )
        accountExtrasStore.setAccountExtrasJson(accountId, encoded)
        crawlerStateCache[accountId] = CachedCrawlerState(
            rawJson = encoded,
            feedCrawlerKnown = true,
            crawlerFeedIds = canonicalIds,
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
        needsFullResync: Boolean,
        minChangedAfterSec: Long,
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
                needsFullResync = needsFullResync,
                minChangedAfterSec = minChangedAfterSec.coerceAtLeast(0L),
            ),
        )
    }

    companion object {
        private const val THIRTY_DAYS_MS = 30L * 24L * 3_600_000L
        private const val INCREMENTAL_OVERLAP_SEC = 120L
        private const val DEFAULT_PAGE_SIZE = MinifluxApiClient.DEFAULT_PAGE_SIZE
        private const val BULK_STATUS_CHUNK_SIZE = 100
        private const val MAX_HISTORY_CATCHUP_PAGES = 5
        private const val MAX_HISTORY_SAME_SECOND_OFFSET = 10_000
        private const val FETCH_ARTICLES_CONCURRENCY = 4
        private const val UNREAD_ASC_SWITCH_THRESHOLD = 1_000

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
