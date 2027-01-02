package com.epod.reader.ui.reader

import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.RemoteProgressSyncSheetState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Owns remote book progress checks, reconciliation, pending-prompt queuing across overlays,
 * and jump/dismiss handling for [RemoteProgressSyncSheetState].
 */
internal class ReaderRemoteProgressController(
    private val scope: CoroutineScope,
    private val accountStore: AccountStore,
    private val preferences: AppPreferences,
    private val documentDao: ReaderDocumentDao,
    private val syncCoordinator: SyncCoordinator,
    private val sessionController: ReaderSessionController,
    private val paginationNavigator: ReaderPaginationNavigator,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val isNetworkOnline: () -> Boolean,
) {
    private var remoteProgressCheckJob: Job? = null
    private var pendingRemoteBookProgress: PendingRemoteBookProgress? = null
    private val dismissedRemoteProgressByDocId = HashMap<String, DismissedRemoteProgress>()
    private var lastRemoteCheckDocId: String? = null
    private var lastRemoteCheckStartedMs: Long = 0L
    private var pendingOfflineRemoteCheckDocId: String? = null

    private data class PendingRemoteBookProgress(
        val docId: String,
        val remoteProgress: Float,
        val remoteUpdatedAtMs: Long,
    )

    private data class DismissedRemoteProgress(
        val remoteProgress: Float,
        val remoteUpdatedAtMs: Long,
    )

    fun resetForNewDocument(docId: String) {
        remoteProgressCheckJob?.cancel()
        remoteProgressCheckJob = null
        pendingRemoteBookProgress = null
        pendingOfflineRemoteCheckDocId = null
        lastRemoteCheckDocId = null
        lastRemoteCheckStartedMs = 0L
        dismissedRemoteProgressByDocId.remove(docId)
    }

    fun cancelAndClear() {
        remoteProgressCheckJob?.cancel()
        remoteProgressCheckJob = null
        pendingRemoteBookProgress = null
        pendingOfflineRemoteCheckDocId = null
        lastRemoteCheckDocId = null
        lastRemoteCheckStartedMs = 0L
        dismissedRemoteProgressByDocId.clear()
    }

    fun checkActiveBookRemoteProgress(force: Boolean = false) {
        val state = uiState.value
        val doc = state.activeDoc ?: return
        if (state.route !is AppRoute.Reader || !doc.isBook || doc.isDoneBook) return
        if (accountStore.bindingFor(TabSlot.BOOKS) == null ||
            !state.capabilitiesFor(TabSlot.BOOKS).supportsRemoteProgressSync
        ) {
            return
        }
        if (!isNetworkOnline()) {
            pendingOfflineRemoteCheckDocId = doc.id
            return
        }
        if (remoteProgressCheckJob?.isActive == true && lastRemoteCheckDocId == doc.id) {
            return
        }
        val now = nowMs()
        if (!force &&
            lastRemoteCheckDocId == doc.id &&
            (now - lastRemoteCheckStartedMs) in 0L until REMOTE_PROGRESS_CHECK_DEDUP_MS
        ) {
            return
        }
        pendingOfflineRemoteCheckDocId = null
        lastRemoteCheckDocId = doc.id
        lastRemoteCheckStartedMs = now
        remoteProgressCheckJob?.cancel()
        val targetDocId = doc.id
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val remote = syncCoordinator.fetchRemoteBookProgress(targetDocId)
                if (remoteProgressCheckJob === job && remote != null) {
                    onRemoteBookProgressObserved(targetDocId, remote)
                }
            } finally {
                if (remoteProgressCheckJob === job) {
                    remoteProgressCheckJob = null
                }
            }
        }
        remoteProgressCheckJob = job
        job.start()
    }

    fun onNetworkReconnected() {
        val state = uiState.value
        val doc = state.activeDoc ?: return
        if (state.route !is AppRoute.Reader || !doc.isBook || doc.isDoneBook) return
        val wasPendingOffline = pendingOfflineRemoteCheckDocId == doc.id
        checkActiveBookRemoteProgress(force = wasPendingOffline)
    }

    fun onRemoteBookProgressObserved(
        docId: String,
        remoteState: RemoteProgressState,
    ) {
        val remoteProgress = remoteState.readingProgress
            .takeIf { it.isFinite() }
            ?.coerceIn(0f, 1f)
            ?: return
        val remoteUpdatedAtMs = remoteState.remoteUpdatedAtMs.coerceAtLeast(0L)
        evaluateRemoteBookProgress(
            docId = docId,
            remoteProgress = remoteProgress,
            remoteUpdatedAtMs = remoteUpdatedAtMs,
        )
    }

    private fun hasBlockingOverlayForRemoteSync(state: ReaderUiState): Boolean =
        state.showFormattingSheet ||
            state.confirmAction != ConfirmAction.NONE ||
            state.selectedLinkUrl != null ||
            state.shareSheetState != null ||
            state.activeFootnoteId != null ||
            state.activeTableBlockIndex != null ||
            state.activeImageBlockIndex != null ||
            state.activeImageAlt != null ||
            state.wordLookupSheet != null

    private fun stashPendingRemoteBookProgress(
        docId: String,
        remoteProgress: Float,
        remoteUpdatedAtMs: Long,
    ) {
        val prev = pendingRemoteBookProgress
        if (prev == null ||
            prev.docId != docId ||
            remoteProgress > prev.remoteProgress ||
            remoteUpdatedAtMs > prev.remoteUpdatedAtMs
        ) {
            pendingRemoteBookProgress = PendingRemoteBookProgress(
                docId = docId,
                remoteProgress = remoteProgress,
                remoteUpdatedAtMs = remoteUpdatedAtMs,
            )
        }
    }

    fun consumePendingRemoteBookProgressIfReady() {
        val pending = pendingRemoteBookProgress ?: return
        val state = uiState.value
        if (!state.route.isDocumentSessionRoute() || state.activeDoc?.id != pending.docId) {
            pendingRemoteBookProgress = null
            return
        }
        if (state.route !is AppRoute.Reader ||
            state.parsedDocument == null ||
            state.paginatedDocument == null ||
            hasBlockingOverlayForRemoteSync(state)
        ) {
            return
        }
        pendingRemoteBookProgress = null
        evaluateRemoteBookProgress(
            docId = pending.docId,
            remoteProgress = pending.remoteProgress,
            remoteUpdatedAtMs = pending.remoteUpdatedAtMs,
        )
    }

    private fun evaluateRemoteBookProgress(
        docId: String,
        remoteProgress: Float,
        remoteUpdatedAtMs: Long,
    ) {
        val state = uiState.value
        val doc = state.activeDoc
        if (!state.route.isDocumentSessionRoute() ||
            doc == null ||
            doc.id != docId ||
            !doc.isBook ||
            doc.isDoneBook ||
            state.documentLoadError != null
        ) {
            return
        }
        val parsed = state.parsedDocument
        val paginated = state.paginatedDocument
        if (state.route !is AppRoute.Reader ||
            parsed == null ||
            paginated == null ||
            paginated.pages.isEmpty()
        ) {
            stashPendingRemoteBookProgress(docId, remoteProgress, remoteUpdatedAtMs)
            return
        }

        // If this device has unsynced local navigation/scrub (e.g. TOC jump backward while online),
        // ignore stale server positions whose server timestamp has not advanced past what we knew.
        if (sessionController.hasDirtyProgressFor(docId) && remoteUpdatedAtMs <= doc.remoteUpdatedAtMs) {
            return
        }

        val dismissed = dismissedRemoteProgressByDocId[docId]
        if (dismissed != null &&
            remoteProgress <= dismissed.remoteProgress + REMOTE_PROGRESS_EPSILON &&
            (remoteUpdatedAtMs <= 0L || remoteUpdatedAtMs <= dismissed.remoteUpdatedAtMs)
        ) {
            return
        }

        val totalChars = parsed.totalChars.coerceAtLeast(1)
        val targetCharOffset = (remoteProgress * totalChars).roundToInt().coerceIn(0, totalChars)
        val currentPageIdx = state.currentReaderPage.coerceIn(0, paginated.pages.lastIndex)
        val visibleEndPageIdx = if (state.isEffectiveDualPane) {
            minOf(currentPageIdx + 1, paginated.pages.lastIndex)
        } else {
            currentPageIdx
        }
        val currentStartPage = paginated.pages[currentPageIdx]
        val currentEndPage = paginated.pages[visibleEndPageIdx]
        val currentProgress = state.anchoredProgress.coerceIn(0f, 1f)

        val isLaterRemotePosition = !currentEndPage.isFinalPage &&
            remoteProgress >= currentProgress + MIN_REMOTE_PROGRESS_DELTA &&
            targetCharOffset >= currentEndPage.endCharOffset &&
            targetCharOffset > currentStartPage.startCharOffset
        if (!isLaterRemotePosition) {
            if (state.remoteProgressSyncSheet?.docId == docId) {
                uiState.update { cur ->
                    if (cur.remoteProgressSyncSheet?.docId == docId) {
                        cur.copy(remoteProgressSyncSheet = null)
                    } else {
                        cur
                    }
                }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
            }
            return
        }

        if (hasBlockingOverlayForRemoteSync(state)) {
            stashPendingRemoteBookProgress(docId, remoteProgress, remoteUpdatedAtMs)
            return
        }

        val existingSheet = state.remoteProgressSyncSheet
        if (existingSheet != null &&
            existingSheet.docId == docId &&
            existingSheet.remoteProgress >= remoteProgress - REMOTE_PROGRESS_EPSILON
        ) {
            return
        }

        val currentChapter = resolveChapterTitleForCharOffset(parsed, currentStartPage.startCharOffset)
        val targetChapter = resolveChapterTitleForCharOffset(parsed, targetCharOffset)

        uiState.update { cur ->
            if (cur.route !is AppRoute.Reader || cur.activeDoc?.id != docId) {
                cur
            } else {
                cur.copy(
                    showOverlay = false,
                    remoteProgressSyncSheet = RemoteProgressSyncSheetState(
                        docId = docId,
                        currentProgress = currentProgress,
                        remoteProgress = remoteProgress,
                        remoteUpdatedAtMs = remoteUpdatedAtMs,
                        currentChapterTitle = currentChapter,
                        targetChapterTitle = targetChapter,
                    ),
                )
            }
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissRemoteProgressSyncSheet() {
        val state = uiState.value
        val sheet = state.remoteProgressSyncSheet ?: return
        val localProgress = state.anchoredProgress.coerceIn(0f, 1f)
        dismissedRemoteProgressByDocId[sheet.docId] = DismissedRemoteProgress(
            remoteProgress = sheet.remoteProgress,
            remoteUpdatedAtMs = sheet.remoteUpdatedAtMs,
        )
        if (pendingRemoteBookProgress?.docId == sheet.docId) {
            pendingRemoteBookProgress = null
        }
        uiState.update { cur ->
            val updatedActive = cur.activeDoc?.let { active ->
                if (active.id == sheet.docId &&
                    abs(active.readingProgress - localProgress) >= 1e-4f
                ) {
                    active.copy(readingProgress = localProgress)
                } else {
                    active
                }
            }
            if (cur.remoteProgressSyncSheet == null && updatedActive === cur.activeDoc) {
                cur
            } else {
                cur.copy(
                    activeDoc = updatedActive,
                    remoteProgressSyncSheet = null,
                )
            }
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        // Preserve the user's chosen local position in Room if a background catalog sync had
        // already written the remote progress, without overwriting the server.
        scope.launch {
            val stored = withContext(ioDispatcher) { documentDao.getById(sheet.docId) }
            if (stored != null &&
                stored.isBook &&
                !stored.isDoneBook &&
                abs(stored.readingProgress - localProgress) >= 1e-4f
            ) {
                syncCoordinator.recordReadingProgress(
                    docId = sheet.docId,
                    progress = localProgress,
                    enqueueSync = false,
                )
            }
        }
    }

    fun jumpToRemoteSyncedProgress() {
        val state = uiState.value
        val sheet = state.remoteProgressSyncSheet ?: return
        val doc = state.activeDoc
        if (doc == null || doc.id != sheet.docId) {
            dismissRemoteProgressSyncSheet()
            return
        }
        if (pendingRemoteBookProgress?.docId == doc.id) {
            pendingRemoteBookProgress = null
        }
        dismissedRemoteProgressByDocId.remove(doc.id)

        val parsed = state.parsedDocument
        val paginated = state.paginatedDocument
        val remoteProgress = sheet.remoteProgress.coerceIn(0f, 1f)
        val targetCharOffset = parsed?.let {
            (remoteProgress * it.totalChars.coerceAtLeast(1)).roundToInt().coerceIn(0, it.totalChars)
        }
        paginationNavigator.anchoredCharOffset = targetCharOffset
        val dualPane = state.isEffectiveDualPane
        val inWindow = paginated != null &&
            targetCharOffset != null &&
            paginationNavigator.isCharOffsetInPaginatedRange(paginated, targetCharOffset)
        val resolvedInWindowPage = if (inWindow) {
            val raw = paginated!!.pageIndexForCharOffset(targetCharOffset!!)
            if (dualPane) raw - (raw % 2) else raw
        } else {
            null
        }
        val promoteFromWtr = doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            remoteProgress > 0f &&
            paginationNavigator.autoPromotedDocId != doc.id
        val now = nowMs()
        val effectiveReadMs = maxOf(doc.lastReadAtMs, sheet.remoteUpdatedAtMs, now)

        uiState.update { cur ->
            if (cur.activeDoc?.id != doc.id) {
                cur.copy(remoteProgressSyncSheet = null)
            } else {
                val updatedDoc = cur.activeDoc.copy(
                    location = if (promoteFromWtr) DocumentLocations.LATER else cur.activeDoc.location,
                    shelf = if (promoteFromWtr) BookStatus.READING.mcpShelf else cur.activeDoc.shelf,
                    readingProgress = remoteProgress,
                    remoteUpdatedAtMs = maxOf(cur.activeDoc.remoteUpdatedAtMs, sheet.remoteUpdatedAtMs),
                    lastReadAtMs = effectiveReadMs,
                    sortTimestampMs = maxOf(cur.activeDoc.sortTimestampMs, effectiveReadMs, cur.activeDoc.addedAtMs),
                )
                cur.clearReaderOverlays(clearFootnoteReturnAnchor = true).copy(
                    activeDoc = updatedDoc,
                    lastReadBookId = if (promoteFromWtr) doc.id else cur.lastReadBookId,
                    currentReaderPage = resolvedInWindowPage ?: cur.currentReaderPage,
                    anchoredProgress = remoteProgress,
                    readerJumpSeq = cur.readerJumpSeq + 1L,
                )
            }
        }
        if (promoteFromWtr) {
            paginationNavigator.autoPromotedDocId = doc.id
            preferences.setLastReadBookId(doc.id)
            sessionController.ensureBookSessionActive(uiState.value)
        }
        val latestState = uiState.value
        val activeDocNow = latestState.activeDoc ?: doc
        val spreadChars = if (resolvedInWindowPage != null && paginated != null) {
            paginationNavigator.spreadCharCount(paginated, resolvedInWindowPage, dualPane)
        } else {
            0
        }
        sessionController.onRemoteProgressSynced(
            doc = activeDocNow,
            newProgress = remoteProgress,
            targetPage = resolvedInWindowPage,
            spreadChars = spreadChars,
            newCharOffset = targetCharOffset,
            state = latestState,
        )
        if (!inWindow) {
            paginationNavigator.invalidatePaginationAndRepaginate()
        }
        scope.launch {
            syncCoordinator.adoptRemoteReadingProgress(
                docId = doc.id,
                progress = remoteProgress,
                remoteUpdatedAtMs = sheet.remoteUpdatedAtMs,
            )
            if (promoteFromWtr) {
                syncCoordinator.setBookStatus(
                    docId = doc.id,
                    status = BookStatus.READING,
                    preserveProgressOverride = true,
                )
            }
        }
    }

    companion object {
        internal const val MIN_REMOTE_PROGRESS_DELTA = 0.001f
        private const val REMOTE_PROGRESS_EPSILON = 0.0005f
        private const val REMOTE_PROGRESS_CHECK_DEDUP_MS = 2_000L

        internal fun resolveChapterTitleForCharOffset(
            parsed: ParsedDocument,
            charOffset: Int,
        ): String? {
            if (parsed.toc.isEmpty()) return null
            val clamped = charOffset.coerceIn(0, parsed.totalChars.coerceAtLeast(0))
            var bestTitle: String? = null
            var bestOffset = -1
            for (entry in parsed.toc) {
                val entryOffset = parsed.globalCharOffset(entry.blockIndex, entry.charOffset)
                if (entryOffset <= clamped && entryOffset >= bestOffset) {
                    val clean = entry.title.trim()
                    if (clean.isNotEmpty()) {
                        bestTitle = clean
                        bestOffset = entryOffset
                    }
                }
            }
            return bestTitle
        }
    }
}
