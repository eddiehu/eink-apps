package com.epod.reader.ui.home

import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class ResolvedFeedSlices(
    val feedUnseen: List<ReaderDocumentEntity>,
    val feedSeen: List<ReaderDocumentEntity>,
    val effectiveSessionSeen: Set<String>,
)

/**
 * Coordinates Feed `Unseen` session-seen tracking, optimistic `pendingUnseenIds` &
 * `suppressedFeedUnseenIds` filtering, 1.5s debounced outbox flushing, and serialized
 * `pendingFeedSeenWriteJob` ordering.
 */
internal class FeedSeenController(
    private val scope: CoroutineScope,
    private val syncCoordinator: SyncCoordinator,
    private val flushDebounceMs: Long = DEFAULT_FLUSH_DEBOUNCE_MS,
) {
    private val _sessionSeenIds = MutableStateFlow<Set<String>>(emptySet())
    val sessionSeenIdsFlow: StateFlow<Set<String>> = _sessionSeenIds.asStateFlow()

    private val _pendingUnseenIds = MutableStateFlow<Set<String>>(emptySet())
    val pendingUnseenIdsFlow: StateFlow<Set<String>> = _pendingUnseenIds.asStateFlow()

    @Volatile
    var suppressedFeedUnseenIds: Set<String> = emptySet()
        private set

    @Volatile
    private var lastObservedUnseenIds: Set<String> = emptySet()

    private val inFlightLock = Any()
    private val inFlightUnseenCounts = mutableMapOf<String, Int>()
    private val inFlightSuppressedCounts = mutableMapOf<String, Int>()
    private var feedSeenFlushJob: Job? = null
    private var pendingFeedSeenWriteJob: Job? = null

    private fun incrementInFlightUnseen(docId: String) {
        synchronized(inFlightLock) {
            inFlightUnseenCounts[docId] = (inFlightUnseenCounts[docId] ?: 0) + 1
        }
    }

    private fun decrementInFlightUnseen(docId: String) {
        synchronized(inFlightLock) {
            val next = (inFlightUnseenCounts[docId] ?: 0) - 1
            if (next <= 0) {
                inFlightUnseenCounts.remove(docId)
            } else {
                inFlightUnseenCounts[docId] = next
            }
        }
    }

    private fun isUnseenWriteInFlight(docId: String): Boolean =
        synchronized(inFlightLock) { (inFlightUnseenCounts[docId] ?: 0) > 0 }

    private fun incrementInFlightSuppressed(docIds: Collection<String>) {
        if (docIds.isEmpty()) return
        synchronized(inFlightLock) {
            for (docId in docIds) {
                inFlightSuppressedCounts[docId] = (inFlightSuppressedCounts[docId] ?: 0) + 1
            }
        }
    }

    private fun decrementInFlightSuppressedAndGetReleasable(docIds: Collection<String>): Set<String> {
        if (docIds.isEmpty()) return emptySet()
        return synchronized(inFlightLock) {
            val releasable = HashSet<String>(docIds.size)
            for (docId in docIds) {
                val next = (inFlightSuppressedCounts[docId] ?: 0) - 1
                if (next <= 0) {
                    inFlightSuppressedCounts.remove(docId)
                    releasable.add(docId)
                } else {
                    inFlightSuppressedCounts[docId] = next
                }
            }
            releasable
        }
    }

    private fun isSuppressedWriteInFlight(docId: String): Boolean =
        synchronized(inFlightLock) { (inFlightSuppressedCounts[docId] ?: 0) > 0 }

    fun resolveFeedSlices(
        feedDocs: List<ReaderDocumentEntity>,
        rawUnseen: List<ReaderDocumentEntity>,
        rawSeen: List<ReaderDocumentEntity>,
        sessionSeen: Set<String>,
        sortOrder: FeedSortOrder = FeedSortOrder.OLDEST_FIRST,
        allFeedDocs: List<ReaderDocumentEntity> = feedDocs,
    ): ResolvedFeedSlices {
        pruneConfirmedPendingUnseen(allFeedDocs)
        val pendingUnseen = _pendingUnseenIds.value
        val unseenWithPending = if (pendingUnseen.isEmpty()) {
            rawUnseen
        } else {
            val existingIds = rawUnseen.mapTo(HashSet(rawUnseen.size)) { it.id }
            val missingPending = feedDocs.filter { it.id in pendingUnseen && it.id !in existingIds }
            if (missingPending.isEmpty()) {
                rawUnseen.map { if (it.id in pendingUnseen && it.isSeen) it.copy(isSeen = false) else it }
            } else {
                (rawUnseen + missingPending)
                    .map { if (it.id in pendingUnseen && it.isSeen) it.copy(isSeen = false) else it }
                    .sortedWith(FeedDirectoryOrganizer.unreadComparator(sortOrder))
            }
        }
        val suppressedIds = suppressedFeedUnseenIds
        val feedUnseen = if (suppressedIds.isNotEmpty()) {
            unseenWithPending.filterNot { it.id in suppressedIds }
        } else {
            unseenWithPending
        }
        val feedSeen = if (pendingUnseen.isEmpty()) {
            rawSeen
        } else {
            rawSeen.filterNot { it.id in pendingUnseen }
        }
        val currentUnseenIds = allFeedDocs.mapNotNullTo(HashSet()) { doc ->
            if (!doc.isSeen) doc.id else null
        }
        lastObservedUnseenIds = currentUnseenIds
        if (suppressedIds.isNotEmpty()) {
            val confirmedIds = suppressedIds.filterTo(HashSet()) { id ->
                !isSuppressedWriteInFlight(id) && id !in currentUnseenIds
            }
            if (confirmedIds.isNotEmpty()) {
                suppressedFeedUnseenIds = suppressedFeedUnseenIds - confirmedIds
            }
        }
        val effectiveSessionSeen = if (suppressedIds.isNotEmpty()) {
            sessionSeen - suppressedIds
        } else {
            sessionSeen
        }
        return ResolvedFeedSlices(
            feedUnseen = feedUnseen,
            feedSeen = feedSeen,
            effectiveSessionSeen = effectiveSessionSeen,
        )
    }

    fun pruneConfirmedPendingUnseen(rawFeedDocs: List<ReaderDocumentEntity>) {
        val current = _pendingUnseenIds.value
        if (current.isEmpty()) return
        val seenById = rawFeedDocs.associate { it.id to it.isSeen }
        val retained = current.filterTo(HashSet()) { id ->
            isUnseenWriteInFlight(id) || seenById[id] == true
        }
        if (retained != current) {
            _pendingUnseenIds.update { latest ->
                latest.filterTo(HashSet()) { id ->
                    isUnseenWriteInFlight(id) || seenById[id] == true
                }
            }
        }
    }

    fun onFeedUnseenPageTurn(
        items: List<ReaderDocumentEntity>,
        prevPage: Int,
        targetPage: Int,
        feedPageSize: Int,
        markSeenOnFlip: Boolean = true,
    ): Pair<Int, Set<String>> {
        val clampedTarget = HomePaginationHelper.clampPage(targetPage, items.size, feedPageSize)
        val pageIds = HomePaginationHelper.feedUnseenPageIdsToMark(
            items = items,
            prevPage = prevPage,
            targetPage = clampedTarget,
            markSeenOnFlip = markSeenOnFlip,
            pageSize = feedPageSize,
        )
        if (pageIds.isNotEmpty()) {
            val pageIdSet = pageIds.toSet()
            _pendingUnseenIds.update { it - pageIdSet }
            _sessionSeenIds.update { it + pageIds }
            launchFeedSeenWrite(pageIds, flushImmediately = false)
            scheduleFeedSeenFlush()
        }
        return clampedTarget to _sessionSeenIds.value
    }

    fun markArticlesSeenOnScroll(
        nonEInkMode: Boolean,
        feedUnseenArticles: List<ReaderDocumentEntity>,
        docIds: List<String>,
    ): Set<String>? {
        if (!nonEInkMode || docIds.isEmpty()) return null
        val unseenById = feedUnseenArticles.associateBy { it.id }
        val currentSessionSeen = _sessionSeenIds.value
        val toMark = docIds.distinct().filter { id ->
            val doc = unseenById[id]
            doc != null && !doc.isSeen && id !in currentSessionSeen
        }
        if (toMark.isEmpty()) return null
        val toMarkSet = toMark.toSet()
        _pendingUnseenIds.update { it - toMarkSet }
        _sessionSeenIds.update { it + toMark }
        launchFeedSeenWrite(toMark, flushImmediately = false)
        scheduleFeedSeenFlush()
        return _sessionSeenIds.value
    }

    fun markSingleArticleSeen(docId: String): Set<String> {
        suppressedFeedUnseenIds = suppressedFeedUnseenIds - docId
        _pendingUnseenIds.update { it - docId }
        _sessionSeenIds.update { it + docId }
        launchFeedSeenWrite(listOf(docId), flushImmediately = false)
        scheduleFeedSeenFlush()
        return _sessionSeenIds.value
    }

    fun markSingleArticleSeenOnOpen(docId: String): Set<String> {
        _pendingUnseenIds.update { it - docId }
        _sessionSeenIds.update { it + docId }
        launchFeedSeenWrite(listOf(docId), flushImmediately = true)
        return _sessionSeenIds.value
    }

    fun markSingleArticleUnseen(
        docId: String,
        flushImmediately: Boolean = false,
    ): Set<String> {
        suppressedFeedUnseenIds = suppressedFeedUnseenIds - docId
        _sessionSeenIds.update { it - docId }
        incrementInFlightUnseen(docId)
        _pendingUnseenIds.update { it + docId }

        val previousJob = pendingFeedSeenWriteJob
        val nextJob = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            try {
                previousJob?.join()
                syncCoordinator.markArticleUnseen(docId, flushImmediately = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                _pendingUnseenIds.update { it - docId }
            } finally {
                decrementInFlightUnseen(docId)
                if (pendingFeedSeenWriteJob === currentJob) {
                    pendingFeedSeenWriteJob = null
                }
            }
        }
        pendingFeedSeenWriteJob = nextJob
        nextJob.start()
        if (flushImmediately) {
            feedSeenFlushJob?.cancel()
            val flushJob = scope.launch(start = CoroutineStart.LAZY) {
                val currentJob = coroutineContext[Job]
                try {
                    nextJob.join()
                    if (!nextJob.isCancelled) {
                        syncCoordinator.flushOutboxForTab(TabSlot.FEED)
                    }
                } finally {
                    if (feedSeenFlushJob === currentJob) {
                        feedSeenFlushJob = null
                    }
                }
            }
            feedSeenFlushJob = flushJob
            flushJob.start()
        } else {
            scheduleFeedSeenFlush()
        }
        return _sessionSeenIds.value
    }

    fun launchFeedSeenWrite(
        docIds: List<String>,
        flushImmediately: Boolean = false,
    ) {
        val previousJob = pendingFeedSeenWriteJob
        val nextJob = scope.launch {
            previousJob?.join()
            syncCoordinator.markArticlesSeen(docIds, flushImmediately = flushImmediately)
        }
        pendingFeedSeenWriteJob = nextJob
        nextJob.invokeOnCompletion {
            if (pendingFeedSeenWriteJob === nextJob) {
                pendingFeedSeenWriteJob = null
            }
        }
    }

    fun suppressAndMarkDirectoryScopeRead(
        idsToMark: List<String>,
        onOptimisticSuppress: () -> Unit,
        onRollback: () -> Unit,
    ) {
        val batchIds = idsToMark.toSet()
        if (batchIds.isEmpty()) return
        _pendingUnseenIds.update { it - batchIds }
        _sessionSeenIds.update { it - batchIds }
        incrementInFlightSuppressed(batchIds)
        suppressedFeedUnseenIds = suppressedFeedUnseenIds + batchIds
        onOptimisticSuppress()

        val previousWriteJob = pendingFeedSeenWriteJob
        val markJob = scope.launch {
            var writeSucceeded = false
            var failedNonCancel = false
            try {
                previousWriteJob?.join()
                syncCoordinator.markArticlesSeen(idsToMark, flushImmediately = true)
                writeSucceeded = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                failedNonCancel = true
            } finally {
                val releasable = decrementInFlightSuppressedAndGetReleasable(batchIds)
                if (failedNonCancel) {
                    if (releasable.isNotEmpty()) {
                        suppressedFeedUnseenIds = suppressedFeedUnseenIds - releasable
                    }
                    onRollback()
                } else if (writeSucceeded) {
                    val alreadyConfirmed = releasable.filterTo(HashSet()) { it !in lastObservedUnseenIds }
                    if (alreadyConfirmed.isNotEmpty()) {
                        suppressedFeedUnseenIds = suppressedFeedUnseenIds - alreadyConfirmed
                    }
                } else if (releasable.isNotEmpty()) {
                    suppressedFeedUnseenIds = suppressedFeedUnseenIds - releasable
                }
            }
        }
        pendingFeedSeenWriteJob = markJob
        markJob.invokeOnCompletion {
            if (pendingFeedSeenWriteJob === markJob) {
                pendingFeedSeenWriteJob = null
            }
        }
    }

    fun clearFeedUnseenAndMarkIds(
        idsToMark: List<String>,
        prevFeedUnseen: List<ReaderDocumentEntity>,
        prevFeedUnseenPage: Int,
        onOptimisticClear: (remainingUnseen: List<ReaderDocumentEntity>) -> Unit,
        onRollback: (
            prevFeedUnseen: List<ReaderDocumentEntity>,
            prevFeedUnseenPage: Int,
            restoredSessionSeen: Set<String>,
            optimisticRemaining: List<ReaderDocumentEntity>,
        ) -> Unit,
    ) {
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        val prevSessionSeen = _sessionSeenIds.value
        val suppressedSet = if (idsToMark.isEmpty() && prevSessionSeen.isEmpty()) {
            emptySet()
        } else {
            (prevSessionSeen + idsToMark).toSet()
        }
        if (suppressedSet.isNotEmpty()) {
            _pendingUnseenIds.update { it - suppressedSet }
            incrementInFlightSuppressed(suppressedSet)
            suppressedFeedUnseenIds = suppressedFeedUnseenIds + suppressedSet
        }
        val allSuppressed = suppressedFeedUnseenIds
        val remainingUnseen = if (suppressedSet.isEmpty()) {
            emptyList()
        } else {
            prevFeedUnseen.filterNot { it.id in allSuppressed }
        }
        _sessionSeenIds.value = emptySet()
        onOptimisticClear(remainingUnseen)

        val previousWriteJob = pendingFeedSeenWriteJob
        val clearJob = scope.launch {
            var writeSucceeded = false
            var failedNonCancel = false
            try {
                previousWriteJob?.join()
                if (idsToMark.isNotEmpty()) {
                    syncCoordinator.markArticlesSeen(idsToMark, flushImmediately = false)
                }
                writeSucceeded = true
                syncCoordinator.flushOutbox()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                failedNonCancel = true
            } finally {
                val releasable = decrementInFlightSuppressedAndGetReleasable(suppressedSet)
                if (failedNonCancel) {
                    if (releasable.isNotEmpty()) {
                        suppressedFeedUnseenIds = suppressedFeedUnseenIds - releasable
                    }
                    _sessionSeenIds.update { it + prevSessionSeen }
                    onRollback(prevFeedUnseen, prevFeedUnseenPage, _sessionSeenIds.value, remainingUnseen)
                } else if (writeSucceeded) {
                    val toRelease = if (idsToMark.isEmpty()) {
                        releasable
                    } else {
                        releasable.filterTo(HashSet()) { it !in lastObservedUnseenIds }
                    }
                    if (toRelease.isNotEmpty()) {
                        suppressedFeedUnseenIds = suppressedFeedUnseenIds - toRelease
                    }
                } else if (releasable.isNotEmpty()) {
                    suppressedFeedUnseenIds = suppressedFeedUnseenIds - releasable
                }
            }
        }
        pendingFeedSeenWriteJob = clearJob
        clearJob.invokeOnCompletion {
            if (pendingFeedSeenWriteJob === clearJob) {
                pendingFeedSeenWriteJob = null
            }
        }
    }

    fun removeFromSessionSeen(
        docId: String,
        alsoUnsuppress: Boolean,
    ): Set<String> {
        if (alsoUnsuppress) {
            suppressedFeedUnseenIds = suppressedFeedUnseenIds - docId
            _pendingUnseenIds.update { it - docId }
        }
        _sessionSeenIds.update { it - docId }
        return _sessionSeenIds.value
    }

    fun clearSessionSeenAndFlush(
        flushOutbox: Boolean = true,
        onResetPageAndSeen: () -> Unit,
    ) {
        val hadPendingDebounce = feedSeenFlushJob?.isActive == true
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        val hadSessionSeen = _sessionSeenIds.value.isNotEmpty()
        if (hadSessionSeen) {
            _sessionSeenIds.value = emptySet()
            onResetPageAndSeen()
        }
        if (flushOutbox && (hadSessionSeen || hadPendingDebounce || pendingFeedSeenWriteJob?.isActive == true)) {
            val pendingWrite = pendingFeedSeenWriteJob
            scope.launch {
                pendingWrite?.join()
                syncCoordinator.flushOutbox()
            }
        }
    }

    fun resetForSyncNow(onResetPageAndSeen: () -> Unit) {
        suppressedFeedUnseenIds = emptySet()
        _pendingUnseenIds.value = emptySet()
        clearSessionSeenAndFlush(flushOutbox = false, onResetPageAndSeen = onResetPageAndSeen)
    }

    fun cancelFlushTimerAndFlushPendingIfNeeded(alreadyFlushingOutbox: Boolean) {
        val hadPendingFeedSeenFlush = feedSeenFlushJob?.isActive == true
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        if (!alreadyFlushingOutbox && (hadPendingFeedSeenFlush || pendingFeedSeenWriteJob?.isActive == true)) {
            val pendingWrite = pendingFeedSeenWriteJob
            scope.launch {
                pendingWrite?.join()
                syncCoordinator.flushOutbox()
            }
        }
    }

    fun cancelAndClearOnSignOut() {
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = null
        pendingFeedSeenWriteJob?.cancel()
        pendingFeedSeenWriteJob = null
        synchronized(inFlightLock) {
            inFlightUnseenCounts.clear()
            inFlightSuppressedCounts.clear()
        }
        suppressedFeedUnseenIds = emptySet()
        lastObservedUnseenIds = emptySet()
        _pendingUnseenIds.value = emptySet()
        _sessionSeenIds.value = emptySet()
    }

    private fun scheduleFeedSeenFlush() {
        feedSeenFlushJob?.cancel()
        feedSeenFlushJob = scope.launch {
            delay(flushDebounceMs)
            pendingFeedSeenWriteJob?.join()
            syncCoordinator.flushOutbox()
        }
    }

    companion object {
        const val DEFAULT_FLUSH_DEBOUNCE_MS = 1_500L
    }
}
