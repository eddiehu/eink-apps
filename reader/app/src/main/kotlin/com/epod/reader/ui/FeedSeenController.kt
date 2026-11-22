package com.epod.reader.ui

import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.SyncCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
 * Coordinates Feed `Unseen` session-seen tracking, optimistic `suppressedFeedUnseenIds` filtering,
 * 1.5s debounced outbox flushing, and serialized `pendingFeedSeenWriteJob` ordering.
 */
internal class FeedSeenController(
    private val scope: CoroutineScope,
    private val syncCoordinator: SyncCoordinator,
    private val flushDebounceMs: Long = DEFAULT_FLUSH_DEBOUNCE_MS,
) {
    private val _sessionSeenIds = MutableStateFlow<Set<String>>(emptySet())
    val sessionSeenIdsFlow: StateFlow<Set<String>> = _sessionSeenIds.asStateFlow()

    @Volatile
    var suppressedFeedUnseenIds: Set<String> = emptySet()
        private set

    private var feedSeenFlushJob: Job? = null
    private var pendingFeedSeenWriteJob: Job? = null

    fun resolveFeedSlices(
        feedDocs: List<ReaderDocumentEntity>,
        rawUnseen: List<ReaderDocumentEntity>,
        rawSeen: List<ReaderDocumentEntity>,
        sessionSeen: Set<String>,
    ): ResolvedFeedSlices {
        val suppressedIds = suppressedFeedUnseenIds
        val feedUnseen = if (suppressedIds.isNotEmpty()) {
            rawUnseen.filterNot { it.id in suppressedIds }
        } else {
            rawUnseen
        }
        if (suppressedIds.isNotEmpty() &&
            feedDocs.none { it.id in suppressedIds && !it.isSeen }
        ) {
            suppressedFeedUnseenIds = emptySet()
        }
        val effectiveSessionSeen = if (suppressedIds.isNotEmpty()) {
            sessionSeen - suppressedIds
        } else {
            sessionSeen
        }
        return ResolvedFeedSlices(
            feedUnseen = feedUnseen,
            feedSeen = rawSeen,
            effectiveSessionSeen = effectiveSessionSeen,
        )
    }

    fun onFeedUnseenPageTurn(
        items: List<ReaderDocumentEntity>,
        prevPage: Int,
        targetPage: Int,
        feedPageSize: Int,
    ): Pair<Int, Set<String>> {
        val clampedTarget = HomePaginationHelper.clampPage(targetPage, items.size, feedPageSize)
        val pageIds = HomePaginationHelper.feedUnseenPageIdsToMark(
            items = items,
            prevPage = prevPage,
            targetPage = clampedTarget,
            markSeenOnFlip = true,
            pageSize = feedPageSize,
        )
        if (pageIds.isNotEmpty()) {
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
        _sessionSeenIds.update { it + toMark }
        launchFeedSeenWrite(toMark, flushImmediately = false)
        scheduleFeedSeenFlush()
        return _sessionSeenIds.value
    }

    fun markSingleArticleSeenOnOpen(docId: String): Set<String> {
        _sessionSeenIds.update { it + docId }
        launchFeedSeenWrite(listOf(docId), flushImmediately = true)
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
        suppressedFeedUnseenIds = suppressedSet
        val remainingUnseen = if (suppressedSet.isEmpty()) {
            emptyList()
        } else {
            prevFeedUnseen.filterNot { it.id in suppressedSet }
        }
        _sessionSeenIds.value = emptySet()
        onOptimisticClear(remainingUnseen)

        val previousWriteJob = pendingFeedSeenWriteJob
        val clearJob = scope.launch {
            try {
                previousWriteJob?.join()
                if (idsToMark.isNotEmpty()) {
                    syncCoordinator.markArticlesSeen(idsToMark, flushImmediately = false)
                }
                syncCoordinator.flushOutbox()
                if (idsToMark.isEmpty()) {
                    suppressedFeedUnseenIds = emptySet()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                suppressedFeedUnseenIds = emptySet()
                _sessionSeenIds.update { it + prevSessionSeen }
                onRollback(prevFeedUnseen, prevFeedUnseenPage, _sessionSeenIds.value, remainingUnseen)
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
        suppressedFeedUnseenIds = emptySet()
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
