package com.epod.reader.data.sync

import com.epod.eink.system.NetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.TabSyncStateStore
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.buildLocalDocId
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.db.ReaderDocumentDao

/**
 * Handles paged history loading (`loadMoreFeedPage` / `loadMoreArchivePage`) for [SyncCoordinator],
 * keeping tab/epoch locking, outbox/cross-tab filtering, reconciliation, and inline HTML persistence
 * isolated from the main sync orchestrator.
 */
internal class SyncHistoryPaginationHelper(
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val tabSyncStateStore: TabSyncStateStore,
    private val documentDao: ReaderDocumentDao,
    private val outboxDao: OutboxDao,
    private val downloadManager: ContentDownloadManager,
    private val networkMonitor: NetworkMonitor,
    private val reconciler: CatalogReconciler,
    private val cacheHelper: SyncCacheAndAutoDownloadHelper,
    private val outboxDbMutex: Mutex,
    private val tabSyncMutexes: Map<TabSlot, Mutex>,
    private val tabEpochs: Map<TabSlot, AtomicLong>,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val isTabValid: (TabSlot, Long, AccountId) -> Boolean,
    private val isTabBoundToAccount: (TabSlot, Long, AccountId) -> Boolean,
    private val markNeedsReauthIfCurrent: suspend (TabSlot, Long, AccountRecord) -> Boolean = { tab, epoch, acc ->
        if (isTabBoundToAccount(tab, epoch, acc.id) &&
            accountStore.accountFor(acc.id)?.credentials == acc.credentials
        ) {
            accountStore.markNeedsReauth(acc.id, true)
            true
        } else {
            false
        }
    },
    private val updateTabStatus: (TabSlot, (TabSyncStatus) -> TabSyncStatus) -> Unit,
) {
    suspend fun loadMoreHistoryForTab(tab: TabSlot): Int = withContext(ioDispatcher) {
        val callerEpoch = tabEpochs.getValue(tab).get()
        val accountId = accountStore.bindingFor(tab) ?: return@withContext 0
        val account = accountStore.accountFor(accountId) ?: return@withContext 0
        if (!isTabValid(tab, callerEpoch, accountId) || !networkMonitor.isOnline) {
            return@withContext 0
        }
        val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
            ?: return@withContext 0
        val caps = provider.descriptor.capabilitiesByTab[tab] ?: return@withContext 0
        if (!caps.supportsLoadMoreHistory) return@withContext 0

        tabSyncMutexes.getValue(tab).withLock {
            if (!isTabValid(tab, callerEpoch, accountId) || !networkMonitor.isOnline) {
                return@withLock 0
            }

            val currentState = tabSyncStateStore.get(tab) ?: TabSyncState(accountId = account.id.value)
            if (currentState.historyPaginationInitialized &&
                (currentState.historyExhausted || currentState.historyCursor == null)
            ) {
                if (!currentState.historyExhausted) {
                    outboxDbMutex.withLock {
                        val latest = tabSyncStateStore.get(tab) ?: currentState
                        tabSyncStateStore.save(tab, latest.copy(historyExhausted = true))
                    }
                }
                return@withLock 0
            }

            updateTabStatus(tab) { it.copy(isLoadingMoreHistory = true) }
            try {
                val (localFeedDocs, knownRemoteIds) = if (tab == TabSlot.FEED) {
                    outboxDbMutex.withLock {
                        val docs = documentDao.getByTab(TabSlot.FEED.name)
                        val feedDocs = docs.filter { it.isArticle && it.location == DocumentLocations.FEED }
                        val excludedPending = outboxDao.getOrderedForTab(TabSlot.LATER.name)
                            .filter {
                                it.mutationType == MutationTypes.MOVE_TO_LATER ||
                                    it.mutationType == MutationTypes.ARCHIVE_ARTICLE
                            }
                            .mapTo(HashSet()) { it.docId }
                        val knownIds: Set<String> = docs.mapNotNull { doc ->
                            doc.remoteId.takeIf { doc.id !in excludedPending }
                        }.toHashSet()
                        feedDocs.size to knownIds
                    }
                } else {
                    0 to emptySet<String>()
                }

                val batch = when (tab) {
                    TabSlot.FEED -> provider.feedBackend()?.loadMoreFeedHistory(
                        account = account,
                        syncState = currentState,
                        knownRemoteIds = knownRemoteIds,
                        localFeedCount = localFeedDocs,
                    )
                    TabSlot.LATER -> provider.laterBackend()?.loadMoreArchive(
                        account = account,
                        syncState = currentState,
                    )
                    TabSlot.BOOKS -> null
                } ?: return@withLock 0

                if (!isTabValid(tab, callerEpoch, accountId)) return@withLock 0

                val targetLocation = if (tab == TabSlot.FEED) {
                    NormalizedArticleLocation.FEED
                } else {
                    NormalizedArticleLocation.ARCHIVE
                }
                val targetDbLocation = targetLocation.toDbLocation()

                val preloadedHtmlById = HashMap<String, String>()
                val preloadedInlineFlagsById = HashMap<String, Boolean>()
                for (item in batch.items) {
                    val html = item.htmlContent?.takeIf { it.isNotBlank() } ?: continue
                    val localId = buildLocalDocId(account, item.remoteId)
                    preloadedHtmlById[localId] = html
                    preloadedInlineFlagsById[localId] = item.isFullTextContent
                }

                val applyOutcome = outboxDbMutex.withLock {
                    if (!isTabValid(tab, callerEpoch, accountId)) return@withLock null
                    val existingTab = documentDao.getByTab(tab.name).associateBy { it.id }
                    val pendingByDoc = outboxDao.getOrderedForTab(tab.name).groupBy { it.docId }
                    val candidateIds = batch.items.map { buildLocalDocId(account, it.remoteId) }
                    val existingAnyTab = if (tab == TabSlot.FEED) {
                        documentDao.getByIds(candidateIds).associateBy { it.id }
                    } else {
                        emptyMap()
                    }
                    val pendingAnyTab = if (tab == TabSlot.FEED) {
                        outboxDao.getByDocIds(candidateIds).groupBy { it.docId }
                    } else {
                        emptyMap()
                    }

                    val filtered = batch.items.filter { remoteDoc ->
                        val localId = buildLocalDocId(account, remoteDoc.remoteId)
                        if (tab == TabSlot.FEED) {
                            val crossTabMoved = existingAnyTab[localId]?.tabSlot == TabSlot.LATER.name ||
                                pendingAnyTab[localId]?.any { it.mutationType == MutationTypes.MOVE_TO_LATER } == true
                            if (crossTabMoved) return@filter false
                        }
                        val local = existingTab[localId]
                        val pending = pendingByDoc[localId].orEmpty()
                        val hasPendingLoc = pending.any {
                            it.mutationType == MutationTypes.ARCHIVE_ARTICLE ||
                                it.mutationType == MutationTypes.MOVE_TO_LATER
                        }
                        if (local == null || local.location == targetDbLocation || hasPendingLoc) {
                            true
                        } else {
                            val localBaseline = maxOf(
                                local.remoteUpdatedAtMs,
                                local.lastReadAtMs,
                                local.sortTimestampMs,
                            )
                            if (localBaseline <= 0L) remoteDoc.remoteUpdatedAtMs > 0L else remoteDoc.remoteUpdatedAtMs > localBaseline
                        }
                    }

                    val filteredResult = BackendSyncResult(
                        items = filtered,
                        authoritativeLocations = emptySet(),
                    )
                    val reconciled = reconciler.reconcileArticlesForTab(
                        documentDao = documentDao,
                        outboxDao = outboxDao,
                        tabSlot = tab,
                        account = account,
                        syncResult = filteredResult,
                        feedCutoffMs = 0L,
                        supportsRemoteProgressSync = caps.supportsRemoteProgressSync,
                        supportsManualFullTextFetch = caps.supportsManualFullTextFetch,
                    )

                    val latestState = tabSyncStateStore.get(tab) ?: currentState
                    var nextHorizon = latestState.oldestFeedCutoffMs
                    if (tab == TabSlot.FEED) {
                        var minHorizon = Long.MAX_VALUE
                        for (e in reconciled.upserts + existingTab.values) {
                            if (e.isArticle && e.location == DocumentLocations.FEED) {
                                val ts = cacheHelper.minPositiveTimestamp(e.feedPublishedAtMs, e.addedAtMs)
                                if (ts < minHorizon) minHorizon = ts
                            }
                        }
                        val fallbackCutoff = (nowMs() - SyncCoordinator.FEED_SYNC_WINDOW_MS).coerceAtLeast(1L)
                        val candidate = if (minHorizon < Long.MAX_VALUE) minHorizon else fallbackCutoff
                        nextHorizon = if (nextHorizon > 0L) minOf(nextHorizon, candidate) else candidate
                    }

                    val nextState = latestState.copy(
                        historyCursor = batch.nextCursor,
                        historyPaginationInitialized = true,
                        historyExhausted = batch.nextCursor == null,
                        oldestFeedCutoffMs = nextHorizon,
                    )
                    tabSyncStateStore.save(tab, nextState)

                    val newCount = reconciled.upserts.count { entity ->
                        entity.location == targetDbLocation &&
                            existingTab[entity.id]?.location != targetDbLocation
                    }
                    newCount to reconciled
                } ?: return@withLock 0

                val reconciled = applyOutcome.second
                for (prunedId in reconciled.prunedContentDocIds) {
                    downloadManager.pruneDocumentContent(prunedId, clearCover = false)
                }
                val inlinePersistedIds = cacheHelper.persistPreloadedInlineHtmlBatch(
                    tab = tab,
                    callerEpoch = callerEpoch,
                    accountId = accountId,
                    entities = reconciled.upserts,
                    existingById = reconciled.existingById,
                    removedIds = reconciled.removedIds,
                    preloadedHtmlById = preloadedHtmlById,
                    preloadedInlineFlagsById = preloadedInlineFlagsById,
                    canAutoDownload = false,
                    syncStartedMs = nowMs(),
                    applyRssFeedBudgetSlice = true,
                )
                if (inlinePersistedIds.isNotEmpty()) {
                    cacheHelper.evictStaleOrExcessUnpinnedCache(syncStartedMs = nowMs())
                }

                val appliedCount = applyOutcome.first
                val updatedState = tabSyncStateStore.get(tab)
                updateTabStatus(tab) {
                    it.copy(
                        isLoadingMoreHistory = false,
                        canLoadMoreHistory = cacheHelper.computeCanLoadMore(tab, updatedState),
                    )
                }
                appliedCount
            } catch (err: Exception) {
                if (err is CancellationException) throw err
                val markedReauth = err is BackendException.Unauthorized &&
                    markNeedsReauthIfCurrent(tab, callerEpoch, account)
                if (err is BackendException.PermanentProtocol && err.statusCode == 400) {
                    outboxDbMutex.withLock {
                        if (isTabBoundToAccount(tab, callerEpoch, accountId)) {
                            val staleState = tabSyncStateStore.get(tab)
                            if (staleState != null) {
                                tabSyncStateStore.save(
                                    tab,
                                    staleState.copy(
                                        historyCursor = null,
                                        historyPaginationInitialized = false,
                                        historyExhausted = false,
                                    ),
                                )
                            }
                        }
                    }
                }
                if (isTabBoundToAccount(tab, callerEpoch, accountId)) {
                    val refreshedState = tabSyncStateStore.get(tab)
                    updateTabStatus(tab) {
                        it.copy(
                            isLoadingMoreHistory = false,
                            needsReauth = markedReauth || it.needsReauth,
                            canLoadMoreHistory = cacheHelper.computeCanLoadMore(tab, refreshedState),
                            errorMessage = if (err is BackendException.Unauthorized && !markedReauth) {
                                it.errorMessage
                            } else {
                                err.message ?: "Failed to load ${tab.label} history"
                            },
                        )
                    }
                }
                0
            }
        }
    }
}
