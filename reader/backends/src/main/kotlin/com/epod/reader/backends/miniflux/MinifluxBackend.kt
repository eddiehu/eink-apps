package com.epod.reader.backends.miniflux

import com.epod.common.isAllowedLocalCleartextHost
import com.epod.reader.backends.api.FeedBackend
import com.epod.reader.backends.auth.AccountExtrasReader
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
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
import com.epod.reader.backends.model.SubscribeFeedResult
import com.epod.reader.backends.model.TabSyncState
import java.io.IOException
import java.util.Collections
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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
    private val maxStoredSharedEntryCodes: Int = MAX_STORED_SHARED_ENTRY_CODES,
    private val unreadAscSwitchThreshold: Int = UNREAD_ASC_SWITCH_THRESHOLD,
) {
    private data class CachedAccountExtrasState(
        val rawJson: String,
        val feedCrawlerKnown: Boolean,
        val crawlerFeedIds: Set<String>,
        val sharedEntryCodes: Map<String, String>,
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

    private class AccountShareMutationTracker {
        var version: Long = 0L
        var activeFetches: Int = 0
        val overrides: MutableMap<String, Long> = HashMap()
    }

    private val accountExtrasMutex = Mutex()
    private val accountExtrasCache = ConcurrentHashMap<AccountId, CachedAccountExtrasState>()
    private val accountCrawlerMutations = HashMap<AccountId, AccountCrawlerMutationTracker>()
    private val accountShareMutations = HashMap<AccountId, AccountShareMutationTracker>()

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

        override fun cachedPublicShareLink(
            account: AccountRecord,
            remoteId: String,
        ): String? =
            this@MinifluxBackend.cachedPublicShareLink(account = account, remoteId = remoteId)

        override suspend fun createPublicShareLink(
            account: AccountRecord,
            remoteId: String,
        ): String =
            this@MinifluxBackend.createPublicShareLink(account = account, remoteId = remoteId)

        override suspend fun revokePublicShareLink(
            account: AccountRecord,
            remoteId: String,
        ): Boolean =
            this@MinifluxBackend.revokePublicShareLink(account = account, remoteId = remoteId)

        override suspend fun fetchFeedDirectory(
            account: AccountRecord,
        ): FeedDirectorySnapshot =
            this@MinifluxBackend.fetchFeedDirectory(account = account)

        override suspend fun subscribeFeed(
            account: AccountRecord,
            feedUrl: String,
            folderIds: List<String>,
            newFolderTitles: List<String>,
        ): SubscribeFeedResult =
            this@MinifluxBackend.subscribeFeed(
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
            this@MinifluxBackend.unsubscribeFeed(account = account, feedId = feedId)

        override suspend fun updateFeed(
            account: AccountRecord,
            feedId: String,
            subscriptionId: String?,
            newTitle: String?,
            targetFolderIds: List<String>?,
            newFolderTitles: List<String>,
        ): FeedDirectorySnapshot =
            this@MinifluxBackend.updateFeed(
                account = account,
                feedId = feedId,
                newTitle = newTitle,
                targetFolderIds = targetFolderIds,
                newFolderTitles = newFolderTitles,
            )

        override suspend fun createFolder(
            account: AccountRecord,
            title: String,
        ): NormalizedFeedFolder =
            this@MinifluxBackend.createFolder(account = account, title = title)

        override suspend fun renameFolder(
            account: AccountRecord,
            folderId: String,
            newTitle: String,
        ): FeedDirectorySnapshot =
            this@MinifluxBackend.renameFolder(account = account, folderId = folderId, newTitle = newTitle)

        override suspend fun deleteFolder(
            account: AccountRecord,
            folderId: String,
            moveFeedsToFolderId: String?,
        ): FeedDirectorySnapshot =
            this@MinifluxBackend.deleteFolder(
                account = account,
                folderId = folderId,
                moveFeedsToFolderId = moveFeedsToFolderId,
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

        val preFetchVersion = accountExtrasMutex.withLock {
            val tracker = accountCrawlerMutations.getOrPut(account.id) { AccountCrawlerMutationTracker() }
            tracker.activeFetches += 1
            tracker.version
        }
        var fetchAccountedFor = false
        val feedsById: Map<Long, MinifluxFeedDto>
        val fetchedFeeds: List<MinifluxFeedDto>
        try {
            val feeds = apiClient.fetchFeeds(account)
            fetchedFeeds = feeds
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
            accountExtrasMutex.withLock {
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
                val current = readAccountExtrasState(account.id)
                persistAccountExtrasLocked(
                    accountId = account.id,
                    feedCrawlerKnown = true,
                    crawlerFeedIds = merged,
                    sharedEntryCodes = current.sharedEntryCodes,
                )
            }
        } finally {
            if (!fetchAccountedFor) {
                withContext(NonCancellable) {
                    accountExtrasMutex.withLock {
                        val tracker = accountCrawlerMutations[account.id]
                        if (tracker != null) {
                            tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
                        }
                    }
                }
            }
        }

        val categoriesForDirectory = try {
            apiClient.fetchCategories(account)
        } catch (err: CancellationException) {
            throw err
        } catch (err: BackendException.Unauthorized) {
            throw err
        } catch (err: BackendException.RateLimited) {
            throw err
        } catch (_: Throwable) {
            null
        }
        val directorySnapshot = categoriesForDirectory?.let { resolvedCategories ->
            buildFeedDirectorySnapshot(
                feeds = fetchedFeeds,
                categories = resolvedCategories,
            )
        }

        val prevExtras = decodeTabSyncExtras(syncState?.providerExtrasJson)
        val isFullSync = forceFullSync ||
            syncState == null ||
            !syncState.backfillCompleted ||
            !prevExtras.initialized ||
            prevExtras.needsFullResync

        val preEntrySyncShareVersion = accountExtrasMutex.withLock {
            val tracker = accountShareMutations.getOrPut(account.id) { AccountShareMutationTracker() }
            tracker.activeFetches += 1
            tracker.version
        }
        var shareFetchAccountedFor = false
        val observedShareCodes = LinkedHashMap<String, String?>()
        return try {
            val result = if (isFullSync) {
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
                    observedShareCodes = observedShareCodes,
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
                    observedShareCodes = observedShareCodes,
                )
            }.copy(feedDirectory = directorySnapshot)
            accountExtrasMutex.withLock {
                shareFetchAccountedFor = true
                mergeObservedShareCodesLocked(
                    accountId = account.id,
                    preFetchVersion = preEntrySyncShareVersion,
                    observedUpdates = observedShareCodes,
                )
            }
            result
        } finally {
            if (!shareFetchAccountedFor) {
                withContext(NonCancellable) {
                    accountExtrasMutex.withLock {
                        releaseShareFetchLocked(account.id)
                    }
                }
            }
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
        observedShareCodes: MutableMap<String, String?>,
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
                    observedShareCodes[entry.id.toString()] = null
                    continue
                }
                observedShareCodes[entry.id.toString()] = sanitizeMinifluxShareCode(entry.shareCode)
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
        observedShareCodes: MutableMap<String, String?>,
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
                        observedShareCodes[entry.id.toString()] = null
                    }
                    else -> {
                        observedShareCodes[entry.id.toString()] = sanitizeMinifluxShareCode(entry.shareCode)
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

        val preFetchVersion = accountExtrasMutex.withLock {
            val tracker = accountShareMutations.getOrPut(account.id) { AccountShareMutationTracker() }
            tracker.activeFetches += 1
            tracker.version
        }
        var shareFetchAccountedFor = false
        val observedShareCodes = LinkedHashMap<String, String?>()

        try {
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
                    if (entry.status.equals(MINIFLUX_STATUS_REMOVED, ignoreCase = true)) {
                        observedShareCodes[entry.id.toString()] = null
                        continue
                    }
                    observedShareCodes[entry.id.toString()] = sanitizeMinifluxShareCode(entry.shareCode)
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
            accountExtrasMutex.withLock {
                shareFetchAccountedFor = true
                mergeObservedShareCodesLocked(
                    accountId = account.id,
                    preFetchVersion = preFetchVersion,
                    observedUpdates = observedShareCodes,
                )
            }
        } finally {
            if (!shareFetchAccountedFor) {
                withContext(NonCancellable) {
                    accountExtrasMutex.withLock {
                        releaseShareFetchLocked(account.id)
                    }
                }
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
        val preFetchVersion = accountExtrasMutex.withLock {
            val tracker = accountShareMutations.getOrPut(account.id) { AccountShareMutationTracker() }
            tracker.activeFetches += 1
            tracker.version
        }
        var shareFetchAccountedFor = false
        val entry = try {
            val fetched = apiClient.fetchEntry(account, entryId)
            accountExtrasMutex.withLock {
                shareFetchAccountedFor = true
                val observed = if (fetched != null) {
                    val code = if (fetched.status.equals(MINIFLUX_STATUS_REMOVED, ignoreCase = true)) {
                        null
                    } else {
                        sanitizeMinifluxShareCode(fetched.shareCode)
                    }
                    mapOf(entryId.toString() to code)
                } else {
                    emptyMap()
                }
                mergeObservedShareCodesLocked(
                    accountId = account.id,
                    preFetchVersion = preFetchVersion,
                    observedUpdates = observed,
                )
            }
            fetched
        } finally {
            if (!shareFetchAccountedFor) {
                withContext(NonCancellable) {
                    accountExtrasMutex.withLock {
                        releaseShareFetchLocked(account.id)
                    }
                }
            }
        } ?: return null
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
        val observedShareCodes = Collections.synchronizedMap(LinkedHashMap<String, String?>())
        val preFetchVersion = accountExtrasMutex.withLock {
            val tracker = accountShareMutations.getOrPut(account.id) { AccountShareMutationTracker() }
            tracker.activeFetches += 1
            tracker.version
        }
        var shareFetchAccountedFor = false

        val fetchedDocs = try {
            val docs = coroutineScope {
                numericIds.map { entryId ->
                    async {
                        if (stopFetching.get()) return@async null
                        semaphore.withPermit {
                            if (stopFetching.get()) return@withPermit null
                            try {
                                val entry = apiClient.fetchEntry(account, entryId) ?: return@withPermit null
                                val observedCode = if (entry.status.equals(MINIFLUX_STATUS_REMOVED, ignoreCase = true)) {
                                    null
                                } else {
                                    sanitizeMinifluxShareCode(entry.shareCode)
                                }
                                observedShareCodes[entryId.toString()] = observedCode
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
            val snapshot = synchronized(observedShareCodes) { LinkedHashMap(observedShareCodes) }
            accountExtrasMutex.withLock {
                shareFetchAccountedFor = true
                mergeObservedShareCodesLocked(
                    accountId = account.id,
                    preFetchVersion = preFetchVersion,
                    observedUpdates = snapshot,
                )
            }
            docs
        } finally {
            if (!shareFetchAccountedFor) {
                withContext(NonCancellable) {
                    accountExtrasMutex.withLock {
                        releaseShareFetchLocked(account.id)
                    }
                }
            }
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
        val state = readAccountExtrasState(account.id)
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
        accountExtrasMutex.withLock {
            val current = readAccountExtrasState(account.id)
            val nextIds = LinkedHashSet(current.crawlerFeedIds)
            if (updatedFeed.crawler) {
                nextIds.add(canonicalId)
            } else {
                nextIds.remove(canonicalId)
            }
            val tracker = accountCrawlerMutations.getOrPut(account.id) { AccountCrawlerMutationTracker() }
            tracker.version += 1L
            tracker.overrides[canonicalId] = tracker.version to updatedFeed.crawler
            persistAccountExtrasLocked(
                accountId = account.id,
                feedCrawlerKnown = true,
                crawlerFeedIds = nextIds,
                sharedEntryCodes = current.sharedEntryCodes,
            )
        }
        return updatedFeed.crawler
    }

    fun cachedPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String? {
        val canonicalId = remoteId.trim().toLongOrNull()?.takeIf { it > 0L }?.toString() ?: return null
        val state = readAccountExtrasState(account.id)
        val shareCode = state.sharedEntryCodes[canonicalId] ?: return null
        return buildPublicShareUrl(account, shareCode)
    }

    suspend fun createPublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): String {
        val entryId = remoteId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux entry id: $remoteId")
        val shareCode = apiClient.shareEntry(
            account = account,
            entryId = entryId,
        )
        val publicUrl = buildPublicShareUrl(account, shareCode)
            ?: throw BackendException.PermanentProtocol(500, "Unable to construct Miniflux public share URL")
        val canonicalId = entryId.toString()
        accountExtrasMutex.withLock {
            val current = readAccountExtrasState(account.id)
            val nextCodes = LinkedHashMap(current.sharedEntryCodes)
            nextCodes[canonicalId] = shareCode
            val tracker = accountShareMutations[account.id]
            if (tracker != null && tracker.activeFetches > 0) {
                tracker.version += 1L
                tracker.overrides[canonicalId] = tracker.version
            }
            persistAccountExtrasLocked(
                accountId = account.id,
                feedCrawlerKnown = current.feedCrawlerKnown,
                crawlerFeedIds = current.crawlerFeedIds,
                sharedEntryCodes = nextCodes,
            )
        }
        return publicUrl
    }

    suspend fun revokePublicShareLink(
        account: AccountRecord,
        remoteId: String,
    ): Boolean {
        val entryId = remoteId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux entry id: $remoteId")
        apiClient.unshareEntry(
            account = account,
            entryId = entryId,
        )
        val canonicalId = entryId.toString()
        accountExtrasMutex.withLock {
            val current = readAccountExtrasState(account.id)
            val nextCodes = LinkedHashMap(current.sharedEntryCodes)
            nextCodes.remove(canonicalId)
            val tracker = accountShareMutations[account.id]
            if (tracker != null && tracker.activeFetches > 0) {
                tracker.version += 1L
                tracker.overrides[canonicalId] = tracker.version
            }
            persistAccountExtrasLocked(
                accountId = account.id,
                feedCrawlerKnown = current.feedCrawlerKnown,
                crawlerFeedIds = current.crawlerFeedIds,
                sharedEntryCodes = nextCodes,
            )
        }
        return true
    }

    internal fun buildPublicShareUrl(
        account: AccountRecord,
        shareCode: String,
    ): String? {
        val cleanCode = sanitizeMinifluxShareCode(shareCode) ?: return null
        val creds = account.credentials as? AuthCredentials.MinifluxAuth ?: return null
        val baseHttpUrl = creds.serverBaseUrl.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
        if (baseHttpUrl.scheme.equals("http", ignoreCase = true) &&
            !isAllowedLocalCleartextHost(baseHttpUrl.host)
        ) {
            return null
        }
        if (baseHttpUrl.username.isNotEmpty() ||
            baseHttpUrl.password.isNotEmpty() ||
            baseHttpUrl.encodedQuery != null ||
            baseHttpUrl.encodedFragment != null
        ) {
            return null
        }
        return baseHttpUrl.newBuilder()
            .addPathSegment("share")
            .addPathSegment(cleanCode)
            .build()
            .toString()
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

    suspend fun fetchFeedDirectory(account: AccountRecord): FeedDirectorySnapshot {
        val feeds = apiClient.fetchFeeds(account)
        val categories = apiClient.fetchCategories(account)
        return buildFeedDirectorySnapshot(feeds = feeds, categories = categories)
    }

    suspend fun subscribeFeed(
        account: AccountRecord,
        feedUrl: String,
        folderIds: List<String> = emptyList(),
        newFolderTitles: List<String> = emptyList(),
    ): SubscribeFeedResult {
        val cleanUrl = PlainTextSanitizer.sanitizeHttpUrl(feedUrl)
            ?.takeIf { it.toHttpUrlOrNull()?.host?.isNotBlank() == true }
            ?: throw BackendException.PermanentProtocol(400, "Enter a valid http(s) feed URL.")

        val discovered = runCatching { apiClient.discoverFeeds(account, cleanUrl) }
            .onFailure { if (it is CancellationException || it is BackendException.Unauthorized) throw it }
            .getOrDefault(emptyList())
            .mapNotNull { item ->
                val url = PlainTextSanitizer.sanitizeHttpUrl(item.url) ?: return@mapNotNull null
                val title = PlainTextSanitizer.sanitizeSourceName(item.title).ifBlank { url }
                DiscoveredFeed(feedUrl = url, title = title)
            }
            .distinctBy { it.feedUrl }

        val targetFeedUrl = when {
            discovered.size > 1 -> {
                val exactMatch = discovered.firstOrNull { it.feedUrl.equals(cleanUrl, ignoreCase = true) }
                exactMatch?.feedUrl ?: return SubscribeFeedResult.MultipleChoices(discovered)
            }
            discovered.size == 1 -> discovered.first().feedUrl
            else -> cleanUrl
        }

        val resolvedCategoryId = resolveOrCreateMinifluxCategoryId(
            account = account,
            folderIds = folderIds,
            newFolderTitles = newFolderTitles,
        )
        val createdFeedId = apiClient.createFeed(
            account = account,
            feedUrl = targetFeedUrl,
            categoryId = resolvedCategoryId,
        )
        val snapshot = fetchFeedDirectory(account)
        val createdFeed = snapshot.feeds.firstOrNull { it.feedId == createdFeedId.toString() }
            ?: NormalizedFeed(
                feedId = createdFeedId.toString(),
                title = targetFeedUrl,
                feedUrl = targetFeedUrl,
                folderIds = listOfNotNull(resolvedCategoryId?.toString()),
            )
        return SubscribeFeedResult.Subscribed(feed = createdFeed, directorySnapshot = snapshot)
    }

    suspend fun unsubscribeFeed(
        account: AccountRecord,
        feedId: String,
    ): FeedDirectorySnapshot {
        val numericFeedId = feedId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux feed ID.")
        apiClient.deleteFeed(account, numericFeedId)
        return fetchFeedDirectory(account)
    }

    suspend fun updateFeed(
        account: AccountRecord,
        feedId: String,
        newTitle: String? = null,
        targetFolderIds: List<String>? = null,
        newFolderTitles: List<String> = emptyList(),
    ): FeedDirectorySnapshot {
        val numericFeedId = feedId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux feed ID.")
        val cleanTitle = newTitle?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedCategoryId = if (targetFolderIds != null || newFolderTitles.isNotEmpty()) {
            resolveOrCreateMinifluxCategoryId(
                account = account,
                folderIds = targetFolderIds.orEmpty(),
                newFolderTitles = newFolderTitles,
            )
        } else {
            null
        }
        if (cleanTitle != null || resolvedCategoryId != null) {
            apiClient.updateFeedMetadata(
                account = account,
                feedId = numericFeedId,
                title = cleanTitle,
                categoryId = resolvedCategoryId,
            )
        }
        return fetchFeedDirectory(account)
    }

    suspend fun createFolder(
        account: AccountRecord,
        title: String,
    ): NormalizedFeedFolder {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Folder name cannot be empty.")
        }
        val created = apiClient.createCategory(account, cleanTitle)
        return NormalizedFeedFolder(
            folderId = created.id.toString(),
            title = PlainTextSanitizer.sanitizeSourceName(created.title).ifBlank { cleanTitle },
        )
    }

    suspend fun renameFolder(
        account: AccountRecord,
        folderId: String,
        newTitle: String,
    ): FeedDirectorySnapshot {
        val categoryId = folderId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux folder ID.")
        val cleanTitle = newTitle.trim()
        if (cleanTitle.isEmpty()) {
            throw BackendException.PermanentProtocol(400, "Folder name cannot be empty.")
        }
        apiClient.updateCategory(account, categoryId, cleanTitle)
        return fetchFeedDirectory(account)
    }

    suspend fun deleteFolder(
        account: AccountRecord,
        folderId: String,
        moveFeedsToFolderId: String? = null,
    ): FeedDirectorySnapshot {
        val categoryId = folderId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: throw BackendException.PermanentProtocol(400, "Invalid Miniflux folder ID.")
        val targetMoveId = moveFeedsToFolderId?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        if (targetMoveId != null && targetMoveId == categoryId) {
            throw BackendException.PermanentProtocol(400, "Choose a different folder to move feeds into.")
        }
        if (targetMoveId != null) {
            val feedsInCategory = apiClient.fetchFeeds(account)
                .filter { it.id > 0L && it.category?.id == categoryId }
            for (feed in feedsInCategory) {
                apiClient.updateFeedMetadata(account = account, feedId = feed.id, categoryId = targetMoveId)
            }
        }
        apiClient.deleteCategory(account, categoryId)
        return fetchFeedDirectory(account)
    }

    private suspend fun resolveOrCreateMinifluxCategoryId(
        account: AccountRecord,
        folderIds: List<String>,
        newFolderTitles: List<String>,
    ): Long? {
        val newTitle = newFolderTitles.firstOrNull { it.trim().isNotEmpty() }?.trim()
        if (newTitle != null) {
            val existing = apiClient.fetchCategories(account)
                .firstOrNull { !it.hideGlobally && it.title.trim().equals(newTitle, ignoreCase = true) }
            if (existing != null && existing.id > 0L) return existing.id
            val created = apiClient.createCategory(account, newTitle)
            if (created.id > 0L) return created.id
        }
        val explicitId = folderIds.firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        if (explicitId != null) return explicitId
        return apiClient.fetchCategories(account)
            .firstOrNull { !it.hideGlobally && it.id > 0L }
            ?.id
    }

    private fun buildFeedDirectorySnapshot(
        feeds: List<MinifluxFeedDto>,
        categories: List<MinifluxCategoryDto>,
    ): FeedDirectorySnapshot {
        val hiddenCategoryIds = categories
            .filter { it.id > 0L && it.hideGlobally }
            .mapTo(HashSet()) { it.id }
        val folderById = LinkedHashMap<String, NormalizedFeedFolder>()
        for (cat in categories) {
            if (cat.id <= 0L || cat.hideGlobally) continue
            val idStr = cat.id.toString()
            val title = PlainTextSanitizer.sanitizeSourceName(cat.title).ifBlank { "Folder" }
            folderById[idStr] = NormalizedFeedFolder(folderId = idStr, title = title)
        }
        val normalizedFeeds = ArrayList<NormalizedFeed>(feeds.size)
        for (feed in feeds) {
            if (feed.id <= 0L) continue
            val cat = feed.category
            if (feed.hideGlobally || cat?.hideGlobally == true || (cat != null && cat.id in hiddenCategoryIds)) {
                continue
            }
            val folderIds = if (cat != null && cat.id > 0L) {
                val catIdStr = cat.id.toString()
                if (catIdStr !in folderById) {
                    val catTitle = PlainTextSanitizer.sanitizeSourceName(cat.title).ifBlank { "Folder" }
                    folderById[catIdStr] = NormalizedFeedFolder(folderId = catIdStr, title = catTitle)
                }
                listOf(catIdStr)
            } else {
                emptyList()
            }
            val title = PlainTextSanitizer.sanitizeSourceName(feed.title).ifBlank { "Feed" }
            normalizedFeeds.add(
                NormalizedFeed(
                    feedId = feed.id.toString(),
                    title = title,
                    feedUrl = PlainTextSanitizer.sanitizeHttpUrl(feed.feedUrl),
                    homeUrl = PlainTextSanitizer.sanitizeHttpUrl(feed.siteUrl),
                    iconUrl = null,
                    folderIds = folderIds,
                ),
            )
        }
        return FeedDirectorySnapshot(
            folders = folderById.values.toList(),
            feeds = normalizedFeeds,
        )
    }

    private fun readAccountExtrasState(accountId: AccountId): CachedAccountExtrasState {
        val raw = accountExtrasStore.getAccountExtrasJson(accountId)
        val cached = accountExtrasCache[accountId]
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
        val state = CachedAccountExtrasState(
            rawJson = raw,
            feedCrawlerKnown = decoded.feedCrawlerKnown,
            crawlerFeedIds = decoded.crawlerFeedIds,
            sharedEntryCodes = canonicalizeSharedEntryCodes(decoded.sharedEntryCodes),
        )
        accountExtrasCache[accountId] = state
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

    private fun canonicalizeSharedEntryCodes(rawCodes: Map<String, String>): LinkedHashMap<String, String> {
        val validEntries = LinkedHashMap<Long, String>(rawCodes.size)
        for ((rawId, rawCode) in rawCodes) {
            val id = rawId.trim().toLongOrNull()?.takeIf { it > 0L } ?: continue
            val cleanCode = sanitizeMinifluxShareCode(rawCode) ?: continue
            validEntries[id] = cleanCode
        }
        val kept = if (validEntries.size > maxStoredSharedEntryCodes) {
            validEntries.entries
                .sortedByDescending { it.key }
                .take(maxStoredSharedEntryCodes)
                .sortedBy { it.key }
        } else {
            validEntries.entries.sortedBy { it.key }
        }
        val canonical = LinkedHashMap<String, String>(kept.size)
        for ((id, code) in kept) {
            canonical[id.toString()] = code
        }
        return canonical
    }

    private suspend fun mergeObservedShareCodesLocked(
        accountId: AccountId,
        preFetchVersion: Long,
        observedUpdates: Map<String, String?>,
    ) {
        val current = readAccountExtrasState(accountId)
        val nextCodes = LinkedHashMap(current.sharedEntryCodes)
        val tracker = accountShareMutations[accountId]
        for ((entryIdKey, observedCode) in observedUpdates) {
            val overrideVersion = tracker?.overrides?.get(entryIdKey)
            if (overrideVersion != null && overrideVersion > preFetchVersion) continue
            if (observedCode != null) {
                nextCodes[entryIdKey] = observedCode
            } else {
                nextCodes.remove(entryIdKey)
            }
        }
        if (tracker != null) {
            tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
            if (tracker.activeFetches == 0) {
                tracker.overrides.clear()
                accountShareMutations.remove(accountId)
            }
        }
        val canonicalCodes = canonicalizeSharedEntryCodes(nextCodes)
        if (canonicalCodes != current.sharedEntryCodes) {
            persistAccountExtrasLocked(
                accountId = accountId,
                feedCrawlerKnown = current.feedCrawlerKnown,
                crawlerFeedIds = current.crawlerFeedIds,
                sharedEntryCodes = canonicalCodes,
            )
        }
    }

    private fun releaseShareFetchLocked(accountId: AccountId) {
        val tracker = accountShareMutations[accountId] ?: return
        tracker.activeFetches = (tracker.activeFetches - 1).coerceAtLeast(0)
        if (tracker.activeFetches == 0) {
            tracker.overrides.clear()
            accountShareMutations.remove(accountId)
        }
    }

    private suspend fun persistAccountExtrasLocked(
        accountId: AccountId,
        feedCrawlerKnown: Boolean,
        crawlerFeedIds: Set<String>,
        sharedEntryCodes: Map<String, String>,
    ) {
        val canonicalIds = canonicalizeCrawlerFeedIds(crawlerFeedIds)
        val canonicalCodes = canonicalizeSharedEntryCodes(sharedEntryCodes)
        val encoded = SharedJson.json.encodeToString(
            MinifluxAccountExtras.serializer(),
            MinifluxAccountExtras(
                feedCrawlerKnown = feedCrawlerKnown,
                crawlerFeedIds = canonicalIds,
                sharedEntryCodes = canonicalCodes,
            ),
        )
        accountExtrasStore.setAccountExtrasJson(accountId, encoded)
        accountExtrasCache[accountId] = CachedAccountExtrasState(
            rawJson = encoded,
            feedCrawlerKnown = feedCrawlerKnown,
            crawlerFeedIds = canonicalIds,
            sharedEntryCodes = canonicalCodes,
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
        internal const val MAX_STORED_SHARED_ENTRY_CODES = 200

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
            supportsPublicShareLink = true,
            supportsFeedDirectory = true,
            supportsFeedFolders = true,
            supportsMultipleFoldersPerFeed = false,
            supportsStandaloneFolderCreation = true,
            supportsFeedManagement = true,
        )
    }
}
