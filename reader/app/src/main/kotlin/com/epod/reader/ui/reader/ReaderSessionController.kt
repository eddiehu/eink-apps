package com.epod.reader.ui.reader

import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.sync.SyncCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.footerItemType
import com.epod.reader.ui.state.updatesReadingPace

/**
 * Coordinates active book/article reading sessions, EWMA pace tracking, screen-lock session split
 * timers, and throttled SQLite reading-progress checkpoints.
 */
internal class ReaderSessionController(
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope?,
    private val preferences: AppPreferences,
    private val syncCoordinator: SyncCoordinator,
    private val sessionTracker: ReadingSessionTracker,
    private val readingPaceTracker: ReadingPaceTracker,
    private val progressPersistDebounceMs: Long = DEFAULT_PROGRESS_PERSIST_DEBOUNCE_MS,
    private val onAutoIndexThresholdMet: ((docId: String, activeSessionElapsedMs: Long, sessionProgressDelta: Float) -> Unit)? = null,
) {
    @Volatile
    var isScreenInteractive: Boolean = true
        private set

    @Volatile
    var isAppInForeground: Boolean = true
        private set

    private var progressPersistJob: Job? = null
    private var lockedSessionSplitJob: Job? = null
    private var dirtyProgressDocId: String? = null

    fun recoverStartupSessionIfLoggedIn(isLoggedIn: Boolean) {
        if (!isLoggedIn) return
        val recovered = sessionTracker.drainRestoredOrExpiredSession()
        if (recovered != null) {
            scope.launch {
                syncCoordinator.recordCompletedSession(recovered)
            }
        }
    }

    fun isReaderPageActivelyVisible(state: ReaderUiState): Boolean =
        isAppInForeground &&
            isScreenInteractive &&
            state.route is AppRoute.Reader &&
            !state.showOverlay &&
            state.selectedLinkUrl == null &&
            state.shareSheetState == null &&
            state.activeFootnoteId == null &&
            state.activeTableBlockIndex == null &&
            state.activeImageBlockIndex == null &&
            state.activeImageAlt == null &&
            state.wordLookupSheet == null &&
            state.remoteProgressSyncSheet == null &&
            !state.isLoadingDocument &&
            !state.isDownloadingDocument &&
            state.documentLoadError == null

    fun onDocumentOpened(
        doc: ReaderDocumentEntity,
        previousDoc: ReaderDocumentEntity?,
        wasInDocumentSession: Boolean,
        previousAnchoredProgress: Float,
    ) {
        val hadDirtyPrev = previousDoc != null &&
            previousDoc.id != doc.id &&
            wasInDocumentSession &&
            (dirtyProgressDocId == previousDoc.id || progressPersistJob?.isActive == true)
        cancelLockedSessionSplitTimer()
        cancelProgressPersistJob()
        dirtyProgressDocId = null
        readingPaceTracker.clearSession()

        if (hadDirtyPrev) {
            val shouldSyncPrev = !previousDoc!!.isDoneBook
            (appScope ?: scope).launch {
                syncCoordinator.recordReadingProgress(
                    docId = previousDoc.id,
                    progress = previousAnchoredProgress,
                    enqueueSync = shouldSyncPrev,
                )
                if (shouldSyncPrev) {
                    syncCoordinator.flushOutbox()
                }
            }
        }

        val closedPrevSession = if (doc.kind == DocumentKinds.BOOK &&
            !doc.isDoneBook
        ) {
            sessionTracker.onBookOpened(
                docId = doc.id,
                remoteBookId = doc.remoteBookId,
                initialProgress = doc.readingProgress,
                pageCount = doc.pageCount.takeIf { it > 0 },
                isScreenInteractive = isScreenInteractive,
            )
        } else {
            sessionTracker.onArticleOpened()
        }
        if (closedPrevSession != null) {
            scope.launch { syncCoordinator.recordCompletedSession(closedPrevSession) }
        }
    }

    fun onPaginationDisplayed(
        parsedDocId: String,
        activeDoc: ReaderDocumentEntity?,
        resolvedPage: Int,
        spreadChars: Int,
        state: ReaderUiState,
    ) {
        if (activeDoc != null && activeDoc.id == parsedDocId && activeDoc.updatesReadingPace()) {
            readingPaceTracker.onPageDisplayed(
                docId = parsedDocId,
                pageIndex = resolvedPage,
                pageChars = spreadChars,
                isActive = isReaderPageActivelyVisible(state),
            )
        } else {
            readingPaceTracker.clearSession()
        }
        if (activeDoc != null &&
            activeDoc.id == parsedDocId &&
            activeDoc.isBook &&
            !activeDoc.isDoneBook
        ) {
            if (!activeDoc.remoteBookId.isNullOrBlank()) {
                sessionTracker.updateBookMetadata(activeDoc.remoteBookId, activeDoc.pageCount.takeIf { it > 0 })
            }
            val startCharOffset = state.paginatedDocument?.pages?.getOrNull(resolvedPage)?.startCharOffset
            if (startCharOffset != null) {
                sessionTracker.updateCurrentProgress(
                    progress = state.anchoredProgress,
                    charOffset = startCharOffset,
                )
            }
            val activelyVisible = isReaderPageActivelyVisible(state)
            val split = sessionTracker.onPageVisibilityChanged(activelyVisible)
            if (split != null) {
                scope.launch { syncCoordinator.recordCompletedSession(split) }
            }
            if (activelyVisible && sessionTracker.activeDocId == activeDoc.id) {
                maybeNotifyAutoIndexThreshold(activeDoc.id)
            }
        }
    }

    fun onPaginationReindexed(
        parsedDocId: String,
        resolvedPage: Int,
    ) {
        readingPaceTracker.rebasePageIndex(
            docId = parsedDocId,
            newPageIndex = resolvedPage,
        )
    }

    fun onPageChanged(
        doc: ReaderDocumentEntity,
        previousPage: Int,
        clampedPage: Int,
        newProgress: Float,
        spreadChars: Int,
        dualPane: Boolean,
        recordPaceSample: Boolean,
        isActivelyVisible: Boolean,
        forceJump: Boolean = false,
        currentCharOffset: Int? = null,
    ): Boolean {
        var paceUpdated = false
        if (!doc.updatesReadingPace()) {
            readingPaceTracker.clearSession()
        } else if (recordPaceSample) {
            if (clampedPage != previousPage) {
                val itemType = doc.footerItemType()
                readingPaceTracker.onPageChanged(
                    docId = doc.id,
                    newPageIndex = clampedPage,
                    newPageChars = spreadChars,
                    currentCpm = preferences.readingCharsPerMinute(itemType),
                    isActive = isActivelyVisible,
                    expectedStep = if (dualPane) 2 else 1,
                )?.let { updatedCpm ->
                    preferences.setReadingCharsPerMinute(itemType, updatedCpm)
                    paceUpdated = true
                }
            }
        } else {
            readingPaceTracker.onPageDisplayed(
                docId = doc.id,
                pageIndex = clampedPage,
                pageChars = spreadChars,
                isActive = isActivelyVisible,
            )
        }

        if (doc.isBook && !doc.isDoneBook) {
            val pageDelta = clampedPage - previousPage
            val maxNormalStep = if (dualPane) 4 else ReadingSessionTracker.MAX_NORMAL_PAGE_STEP
            val isJump = forceJump || kotlin.math.abs(pageDelta) > maxNormalStep ||
                (!recordPaceSample && kotlin.math.abs(pageDelta) > if (dualPane) 2 else 1)
            val splitSession = sessionTracker.onPageTurn(
                newProgress = newProgress,
                pageDelta = pageDelta,
                isJump = isJump,
                newCharOffset = currentCharOffset,
            )
            if (splitSession != null) {
                scope.launch { syncCoordinator.recordCompletedSession(splitSession) }
            }
            if (sessionTracker.activeDocId == doc.id) {
                maybeNotifyAutoIndexThreshold(doc.id)
            }
        }

        if (clampedPage != previousPage || forceJump) {
            dirtyProgressDocId = doc.id
            progressPersistJob?.cancel()
            val docId = doc.id
            progressPersistJob = scope.launch {
                delay(progressPersistDebounceMs)
                syncCoordinator.recordReadingProgress(docId, newProgress, enqueueSync = false)
            }
        }
        return paceUpdated
    }

    fun notifyReaderVisibilityChanged(state: ReaderUiState) {
        val visible = isReaderPageActivelyVisible(state)
        readingPaceTracker.onReaderActiveChanged(visible)
        val split = sessionTracker.onPageVisibilityChanged(visible)
        if (split != null) {
            scope.launch { syncCoordinator.recordCompletedSession(split) }
        }
    }

    fun ensureBookSessionActive(state: ReaderUiState) {
        val doc = state.activeDoc ?: return
        if (doc.isBook &&
            !doc.isDoneBook &&
            sessionTracker.activeDocId != doc.id
        ) {
            val closedPrev = sessionTracker.onBookOpened(
                docId = doc.id,
                remoteBookId = doc.remoteBookId,
                initialProgress = state.anchoredProgress,
                pageCount = doc.pageCount.takeIf { it > 0 },
                isScreenInteractive = isScreenInteractive,
                isPageVisible = isReaderPageActivelyVisible(state),
                initialCharOffset = resolveLeftPageStartCharOffset(state),
            )
            if (closedPrev != null) {
                scope.launch { syncCoordinator.recordCompletedSession(closedPrev) }
            }
        }
    }

    fun onScreenInteractiveChanged(interactive: Boolean, currentStateProvider: () -> ReaderUiState) {
        isScreenInteractive = interactive
        val state = currentStateProvider()
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible(state))
        if (interactive) {
            cancelLockedSessionSplitTimer()
        }
        val session = if (interactive && !isAppInForeground) {
            sessionTracker.drainRestoredOrExpiredSession()
        } else {
            sessionTracker.onScreenInteractive(interactive)
        }
        if (session != null) {
            scope.launch { syncCoordinator.recordCompletedSession(session) }
        }
        if (interactive) {
            if (isAppInForeground) {
                val curState = currentStateProvider()
                if (curState.route.isDocumentSessionRoute()) {
                    ensureBookSessionActive(curState)
                }
            }
        } else if (sessionTracker.hasPausedSession) {
            val curState = currentStateProvider()
            sessionTracker.updateCurrentProgress(
                progress = curState.anchoredProgress,
                charOffset = resolveLeftPageStartCharOffset(curState),
            )
            scheduleLockedSessionSplitTimer()
        }
    }

    fun onForegroundStart(state: ReaderUiState) {
        isAppInForeground = true
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible(state))
        if (isScreenInteractive && state.route.isDocumentSessionRoute()) {
            val splitSession = sessionTracker.onScreenInteractive(true)
            if (splitSession != null) {
                scope.launch { syncCoordinator.recordCompletedSession(splitSession) }
            }
            ensureBookSessionActive(state)
        }
    }

    /**
     * Handles backgrounding session/progress checkpointing.
     * Returns `true` if a coroutine was launched that will call `syncCoordinator.flushOutbox()`.
     */
    fun onBackgroundStop(state: ReaderUiState): Boolean {
        isAppInForeground = false
        readingPaceTracker.onReaderActiveChanged(isReaderPageActivelyVisible(state))
        val hadPendingProgress = progressPersistJob?.isActive == true
        cancelProgressPersistJob()

        val doc = state.activeDoc
        val leftCharOffset = resolveLeftPageStartCharOffset(state)
        val closedSession = if (isScreenInteractive) {
            cancelLockedSessionSplitTimer()
            sessionTracker.closeSession(state.anchoredProgress, finalCharOffset = leftCharOffset)
        } else {
            if (sessionTracker.hasPausedSession) {
                sessionTracker.updateCurrentProgress(state.anchoredProgress, charOffset = leftCharOffset)
                scheduleLockedSessionSplitTimer()
            }
            null
        }
        val inDocSession = state.route.isDocumentSessionRoute() && doc != null
        val hadDirtyProgress = inDocSession && (dirtyProgressDocId == doc!!.id || hadPendingProgress)
        if (hadDirtyProgress) {
            dirtyProgressDocId = null
        }
        val shouldSyncProgress = hadDirtyProgress && !doc!!.isDoneBook
        if (hadDirtyProgress || closedSession != null) {
            val progress = state.anchoredProgress
            (appScope ?: scope).launch {
                if (hadDirtyProgress) {
                    syncCoordinator.recordReadingProgress(doc!!.id, progress, enqueueSync = shouldSyncProgress)
                }
                if (closedSession != null) {
                    syncCoordinator.recordCompletedSession(closedSession)
                }
                if (shouldSyncProgress || closedSession != null) {
                    syncCoordinator.flushOutbox()
                }
            }
            return shouldSyncProgress || closedSession != null
        }
        return false
    }

    fun closeDocumentSessionAndFlush(
        doc: ReaderDocumentEntity?,
        progress: Float,
        charOffset: Int? = null,
    ) {
        val hadDirtyProgress = doc != null &&
            (dirtyProgressDocId == doc.id || progressPersistJob?.isActive == true)
        dirtyProgressDocId = null
        val closedSession = sessionTracker.closeSession(progress, finalCharOffset = charOffset)
        val shouldSyncProgress = hadDirtyProgress && !doc!!.isDoneBook
        if (!hadDirtyProgress && closedSession == null) return
        (appScope ?: scope).launch {
            if (hadDirtyProgress) {
                syncCoordinator.recordReadingProgress(doc!!.id, progress, enqueueSync = shouldSyncProgress)
            }
            if (closedSession != null) {
                syncCoordinator.recordCompletedSession(closedSession)
            }
            if (shouldSyncProgress || closedSession != null) {
                syncCoordinator.flushOutbox()
            }
        }
    }

    fun onFeedArticleMarkedUnseen() {
        sessionTracker.onArticleOpened()
    }

    fun hasDirtyProgressFor(docId: String): Boolean = dirtyProgressDocId == docId

    fun clearDirtyProgress(docId: String? = null) {
        if (docId == null || dirtyProgressDocId == docId) {
            dirtyProgressDocId = null
        }
    }

    fun onRemoteProgressSynced(
        doc: ReaderDocumentEntity,
        newProgress: Float,
        targetPage: Int?,
        spreadChars: Int,
        newCharOffset: Int?,
        state: ReaderUiState,
    ) {
        cancelProgressPersistJob()
        if (dirtyProgressDocId == doc.id) {
            dirtyProgressDocId = null
        }
        val activelyVisible = isReaderPageActivelyVisible(state)
        if (!doc.updatesReadingPace()) {
            readingPaceTracker.clearSession()
        } else if (targetPage != null) {
            readingPaceTracker.onPageDisplayed(
                docId = doc.id,
                pageIndex = targetPage,
                pageChars = spreadChars,
                isActive = activelyVisible,
            )
        } else {
            readingPaceTracker.clearSession()
        }
        if (doc.isBook && !doc.isDoneBook) {
            val splitSession = sessionTracker.onPageTurn(
                newProgress = newProgress,
                pageDelta = null,
                isJump = true,
                newCharOffset = newCharOffset,
            )
            if (splitSession != null) {
                scope.launch { syncCoordinator.recordCompletedSession(splitSession) }
            }
            val visibilitySplit = sessionTracker.onPageVisibilityChanged(activelyVisible)
            if (visibilitySplit != null) {
                scope.launch { syncCoordinator.recordCompletedSession(visibilitySplit) }
            }
        }
    }

    fun cancelTimersAndPace() {
        cancelLockedSessionSplitTimer()
        cancelProgressPersistJob()
        readingPaceTracker.clearSession()
    }

    fun onCleared(state: ReaderUiState) {
        val hadPendingProgress = progressPersistJob?.isActive == true
        cancelTimersAndPace()
        val activeDoc = state.activeDoc?.takeIf { state.route.isDocumentSessionRoute() }
        val hadDirtyProgress = activeDoc != null && (dirtyProgressDocId == activeDoc.id || hadPendingProgress)
        dirtyProgressDocId = null
        val progress = state.anchoredProgress
        val closed = sessionTracker.closeSession(
            finalProgress = progress,
            finalCharOffset = resolveLeftPageStartCharOffset(state),
        )
        if (closed != null || hadDirtyProgress) {
            appScope?.launch {
                if (hadDirtyProgress) {
                    syncCoordinator.recordReadingProgress(
                        activeDoc!!.id,
                        progress,
                        enqueueSync = !activeDoc.isDoneBook,
                    )
                }
                if (closed != null) {
                    syncCoordinator.recordCompletedSession(closed)
                }
                syncCoordinator.flushOutbox()
            }
        }
    }

    private fun cancelProgressPersistJob() {
        progressPersistJob?.cancel()
        progressPersistJob = null
    }

    private fun scheduleLockedSessionSplitTimer() {
        lockedSessionSplitJob?.cancel()
        if (!sessionTracker.hasPausedSession) {
            lockedSessionSplitJob = null
            return
        }
        lockedSessionSplitJob = scope.launch {
            delay(ReadingSessionTracker.SESSION_SPLIT_GAP_MS + 1_000L)
            val expired = sessionTracker.drainRestoredOrExpiredSession()
            if (expired != null) {
                syncCoordinator.recordCompletedSession(expired)
                syncCoordinator.flushOutbox()
            }
        }
    }

    private fun cancelLockedSessionSplitTimer() {
        lockedSessionSplitJob?.cancel()
        lockedSessionSplitJob = null
    }

    private fun maybeNotifyAutoIndexThreshold(docId: String) {
        val callback = onAutoIndexThresholdMet ?: return
        val elapsedMs = sessionTracker.activeSessionElapsedMs()
        val progressDelta = sessionTracker.activeSessionProgressDelta()
        callback(docId, elapsedMs, progressDelta)
    }

    private fun resolveLeftPageStartCharOffset(state: ReaderUiState): Int? {
        val pages = state.paginatedDocument?.pages ?: return null
        if (pages.isEmpty()) return null
        val idx = state.currentReaderPage.coerceIn(0, pages.lastIndex)
        return pages[idx].startCharOffset.coerceAtLeast(0)
    }

    companion object {
        const val DEFAULT_PROGRESS_PERSIST_DEBOUNCE_MS = 15_000L
    }
}

internal fun AppRoute.isDocumentSessionRoute(): Boolean =
    this is AppRoute.Reader ||
        this is AppRoute.Toc ||
        this is AppRoute.XRay ||
        (this is AppRoute.XRayConfig && this.returnRoute.isDocumentSessionRoute())
