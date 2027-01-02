package com.epod.reader.ui.reader

import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.ui.home.toPreferenceKey
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.footerItemType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Owns viewport pagination, page/chapter/TOC navigation, out-of-window retargeting,
 * and Want-to-Read auto-promotion when advancing into a book.
 */
internal class ReaderPaginationNavigator(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val documentDao: ReaderDocumentDao,
    private val syncCoordinator: SyncCoordinator,
    private val pageLayoutEngine: PageLayoutEngine,
    private val sessionController: ReaderSessionController,
    private val ioDispatcher: CoroutineDispatcher,
    private val defaultDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val resolveReaderModes: (ReaderUiState) -> ReaderUiState,
    private val onPaginationSettled: () -> Unit,
) {
    private var paginateJob: Job? = null
    private var lastViewportSpec: ViewportSpec? = null
    private var lastPaginationRequestKey: PaginationRequestKey? = null
    var anchoredCharOffset: Int? = null
    var autoPromotedDocId: String? = null

    private data class ViewportSpec(
        val widthPx: Int,
        val heightPx: Int,
        val density: Float,
        val scaledDensity: Float,
        val footerReservePx: Int,
        val cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    )

    private class PaginationRequestKey(
        val parsedDocument: ParsedDocument,
        val viewportSpec: ViewportSpec,
        val formatting: ReaderFormatting,
        val effectiveDualPane: Boolean,
        val effectiveReaderPaginated: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PaginationRequestKey) return false
            return parsedDocument === other.parsedDocument &&
                viewportSpec == other.viewportSpec &&
                formatting == other.formatting &&
                effectiveDualPane == other.effectiveDualPane &&
                effectiveReaderPaginated == other.effectiveReaderPaginated
        }

        override fun hashCode(): Int {
            var result = System.identityHashCode(parsedDocument)
            result = 31 * result + viewportSpec.hashCode()
            result = 31 * result + formatting.hashCode()
            result = 31 * result + effectiveDualPane.hashCode()
            result = 31 * result + effectiveReaderPaginated.hashCode()
            return result
        }
    }

    fun clearAutoPromoteDocId() {
        autoPromotedDocId = null
    }

    fun resetAnchoredCharOffsetToZero() {
        anchoredCharOffset = 0
    }

    fun cancelAndResetForNewDocument() {
        paginateJob?.cancel()
        paginateJob = null
        lastViewportSpec = null
        lastPaginationRequestKey = null
        anchoredCharOffset = null
        autoPromotedDocId = null
    }

    fun cancelPaginateJobAndClearKey(): Boolean {
        val wasPaginating = paginateJob?.isActive == true
        paginateJob?.cancel()
        paginateJob = null
        lastPaginationRequestKey = null
        return wasPaginating
    }

    fun invalidatePaginationKey() {
        lastPaginationRequestKey = null
    }

    fun invalidatePaginationAndRepaginate() {
        lastPaginationRequestKey = null
        repaginateLastViewportIfOpen()
    }

    fun paginateReaderViewport(
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    ) {
        if (viewportWidthPx <= 0 || viewportHeightPx <= 0) return
        val safeDensity = density.coerceAtLeast(0.5f)
        val bucket = DisplayConfigBucket.fromDp(
            widthDp = viewportWidthPx / safeDensity,
            heightDp = viewportHeightPx / safeDensity,
        )
        val curBeforeViewport = uiState.value
        val activeTabKey = curBeforeViewport.activeDoc?.footerItemType()
            ?: curBeforeViewport.selectedTab.toPreferenceKey()
        val activeDoc = curBeforeViewport.activeDoc
        val isBook = activeDoc?.isBook == true
        val bucketFormatting = preferences.formattingFor(
            bucket = bucket,
            tabKey = activeTabKey,
            customFontGeneration = curBeforeViewport.customFontGeneration,
            userFonts = curBeforeViewport.userFonts,
            docId = activeDoc?.id,
            isBook = isBook,
        )
        val hasBookOverride = activeDoc != null &&
            isBook &&
            preferences.hasBookPublisherStyleOverride(activeDoc.id)
        val viewportSpec = ViewportSpec(
            widthPx = viewportWidthPx,
            heightPx = viewportHeightPx,
            density = density,
            scaledDensity = scaledDensity,
            footerReservePx = footerReservePx,
            cutoutInsets = cutoutInsets,
        )
        lastViewportSpec = viewportSpec
        uiState.update { cur ->
            if (cur.activeConfigBucket == bucket &&
                cur.formatting == bucketFormatting &&
                cur.hasActiveBookStyleOverride == hasBookOverride
            ) {
                cur
            } else {
                cur.copy(
                    activeConfigBucket = bucket,
                    formatting = bucketFormatting,
                    hasActiveBookStyleOverride = hasBookOverride,
                )
            }
        }
        val state = uiState.value
        val parsed = state.parsedDocument ?: return

        val formatting = state.formatting
        val effectiveDualPane = state.isEffectiveDualPane
        val effectiveReaderPaginated = state.isEffectiveReaderPaginated
        val requestKey = PaginationRequestKey(
            parsedDocument = parsed,
            viewportSpec = viewportSpec,
            formatting = formatting,
            effectiveDualPane = effectiveDualPane,
            effectiveReaderPaginated = effectiveReaderPaginated,
        )
        if (lastPaginationRequestKey == requestKey &&
            (paginateJob?.isActive == true || state.paginatedDocument != null)
        ) {
            return
        }
        lastPaginationRequestKey = requestKey
        val targetCharOffset = anchoredCharOffset
        val targetProgress = state.anchoredProgress
        val initialTargetCharOffset = targetCharOffset ?: when {
            !targetProgress.isFinite() || targetProgress <= 0f -> 0
            targetProgress >= 1f -> parsed.totalChars
            else -> (targetProgress.coerceIn(0f, 1f) * parsed.totalChars.coerceAtLeast(1))
                .roundToInt()
                .coerceIn(0, parsed.totalChars.coerceAtLeast(0))
        }

        paginateJob?.cancel()
        paginateJob = scope.launch {
            val callerContext = coroutineContext
            var partialDisplayed = false
            val paginated = withContext(defaultDispatcher) {
                pageLayoutEngine.paginateProgressive(
                    doc = parsed,
                    viewportWidthPx = viewportWidthPx,
                    viewportHeightPx = viewportHeightPx,
                    formatting = formatting,
                    targetCharOffset = initialTargetCharOffset,
                    density = density,
                    scaledDensity = scaledDensity,
                    finalPageFooterReservePx = footerReservePx,
                    cutoutInsets = cutoutInsets,
                    dualPane = effectiveDualPane,
                    enableWideTableHorizontalScroll = !effectiveReaderPaginated,
                    enableContinuousTallImageStrips = !effectiveReaderPaginated,
                    layoutDispatcher = defaultDispatcher,
                    onPartial = { partial ->
                        withContext(callerContext) {
                            ensureActive()
                            if (
                                applyPaginatedResult(
                                    parsed = parsed,
                                    paginated = partial,
                                    charOffset = targetCharOffset,
                                    targetProgress = targetProgress,
                                    effectiveDualPane = effectiveDualPane,
                                    reindexOnly = false,
                                )
                            ) {
                                partialDisplayed = true
                            }
                        }
                    },
                )
            }
            ensureActive()
            applyPaginatedResult(
                parsed = parsed,
                paginated = paginated,
                charOffset = anchoredCharOffset,
                targetProgress = targetProgress,
                effectiveDualPane = effectiveDualPane,
                reindexOnly = partialDisplayed,
            )
        }
    }

    private fun applyPaginatedResult(
        parsed: ParsedDocument,
        paginated: PaginatedDocument,
        charOffset: Int?,
        targetProgress: Float,
        effectiveDualPane: Boolean,
        reindexOnly: Boolean,
    ): Boolean {
        if (uiState.value.parsedDocument !== parsed) return false
        val rawResolvedPage = charOffset?.let { paginated.pageIndexForCharOffset(it) }
            ?: paginated.pageIndexForProgress(targetProgress)
        val resolvedPage = if (effectiveDualPane) {
            rawResolvedPage - (rawResolvedPage % 2)
        } else {
            rawResolvedPage
        }
        var updatedStateSnapshot: ReaderUiState? = null
        uiState.update { cur ->
            if (cur.parsedDocument !== parsed) {
                cur
            } else {
                cur.copy(
                    paginatedDocument = paginated,
                    currentReaderPage = resolvedPage,
                ).also { updatedStateSnapshot = it }
            }
        }
        val updatedState = updatedStateSnapshot ?: return false
        val doc = updatedState.activeDoc
        if (reindexOnly) {
            sessionController.onPaginationReindexed(
                parsedDocId = parsed.docId,
                resolvedPage = resolvedPage,
            )
        } else {
            sessionController.onPaginationDisplayed(
                parsedDocId = parsed.docId,
                activeDoc = doc,
                resolvedPage = resolvedPage,
                spreadChars = spreadCharCount(paginated, resolvedPage, effectiveDualPane),
                state = updatedState,
            )
            if (doc != null && doc.id == parsed.docId && doc.charCount != paginated.totalChars && paginated.totalChars > 0) {
                scope.launch(ioDispatcher) {
                    documentDao.updateCharCount(doc.id, paginated.totalChars)
                }
            }
        }
        onPaginationSettled()
        return true
    }

    fun goToReaderPage(pageIndex: Int) {
        goToReaderPageInternal(pageIndex, recordPaceSample = true, dismissOverlay = true)
    }

    fun onScrollReaderPageVisible(pageIndex: Int) {
        val cur = uiState.value
        val total = cur.paginatedDocument?.pageCount ?: return
        val clamped = pageIndex.coerceIn(0, (total - 1).coerceAtLeast(0))
        if (clamped == cur.currentReaderPage) return
        goToReaderPageInternal(clamped, recordPaceSample = clamped > cur.currentReaderPage)
    }

    internal fun goToReaderPageInternal(
        pageIndex: Int,
        recordPaceSample: Boolean,
        explicitCharOffset: Int? = null,
        suppressProgressSync: Boolean = false,
        suppressAutoPromote: Boolean = false,
        dismissOverlay: Boolean = false,
    ) {
        val state = uiState.value
        val paginated = state.paginatedDocument
        val doc = state.activeDoc
        if (paginated == null || doc == null) {
            if (dismissOverlay) {
                dismissReaderOverlayChromeIfVisible()
            }
            return
        }
        val total = paginated.pageCount.coerceAtLeast(1)
        val rawClamped = pageIndex.coerceIn(0, total - 1)
        val dualPane = state.isEffectiveDualPane
        val clamped = if (dualPane) rawClamped - (rawClamped % 2) else rawClamped
        val previousPage = state.currentReaderPage
        val keepReturnProgress = suppressProgressSync || state.footnoteReturnAnchor != null
        val newProgress = if (keepReturnProgress) {
            state.anchoredProgress
        } else {
            paginated.progressForPage(clamped, dualPane = dualPane)
        }
        val shouldAutoPromoteWtr = !suppressAutoPromote &&
            state.footnoteReturnAnchor == null &&
            doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            clamped >= 1 &&
            clamped > previousPage &&
            autoPromotedDocId != doc.id
        anchoredCharOffset = explicitCharOffset ?: paginated.pages.getOrNull(clamped)?.startCharOffset

        applyPageTransitionEffects(
            doc = doc,
            previousPage = previousPage,
            targetReaderPage = clamped,
            sessionPage = clamped,
            newProgress = newProgress,
            spreadChars = spreadCharCount(paginated, clamped, dualPane),
            dualPane = dualPane,
            recordPaceSample = recordPaceSample,
            forceJump = false,
            keepReturnProgress = keepReturnProgress,
            shouldAutoPromoteWtr = shouldAutoPromoteWtr,
            dismissOverlay = dismissOverlay,
            explicitCharOffset = explicitCharOffset,
        )
    }

    private fun applyPageTransitionEffects(
        doc: ReaderDocumentEntity?,
        previousPage: Int,
        targetReaderPage: Int?,
        sessionPage: Int,
        newProgress: Float,
        spreadChars: Int,
        dualPane: Boolean,
        recordPaceSample: Boolean,
        forceJump: Boolean,
        keepReturnProgress: Boolean,
        shouldAutoPromoteWtr: Boolean,
        dismissOverlay: Boolean,
        alwaysNotifyVisibility: Boolean = false,
        explicitCharOffset: Int? = null,
    ) {
        var dismissedOverlay = false
        uiState.update { cur ->
            val promotedDoc = if (shouldAutoPromoteWtr && doc != null && cur.activeDoc?.id == doc.id) {
                val now = nowMs()
                cur.activeDoc.copy(
                    location = DocumentLocations.LATER,
                    shelf = BookStatus.READING.mcpShelf,
                    lastReadAtMs = now,
                    sortTimestampMs = maxOf(now, cur.activeDoc.addedAtMs),
                )
            } else {
                cur.activeDoc
            }
            val dismissChrome = dismissOverlay && (
                cur.showOverlay ||
                    cur.showFormattingSheet ||
                    cur.confirmAction != ConfirmAction.NONE
                )
            dismissedOverlay = dismissChrome
            val resolvedPage = targetReaderPage ?: cur.currentReaderPage
            cur.copy(
                activeDoc = promotedDoc,
                currentReaderPage = resolvedPage,
                anchoredProgress = newProgress,
                showOverlay = if (dismissChrome) false else cur.showOverlay,
                showFormattingSheet = if (dismissChrome) false else cur.showFormattingSheet,
                confirmAction = if (dismissChrome || (targetReaderPage != null && !cur.showOverlay && resolvedPage != cur.currentReaderPage)) {
                    ConfirmAction.NONE
                } else {
                    cur.confirmAction
                },
                activeImageAlt = null,
            )
        }

        if (shouldAutoPromoteWtr && doc != null) {
            autoPromotedDocId = doc.id
            preferences.setLastReadBookId(doc.id)
            uiState.update { cur ->
                if (cur.lastReadBookId == doc.id) cur else cur.copy(lastReadBookId = doc.id)
            }
            sessionController.ensureBookSessionActive(uiState.value)
            scope.launch {
                syncCoordinator.setBookStatus(
                    docId = doc.id,
                    status = BookStatus.READING,
                    preserveProgressOverride = true,
                )
            }
        }

        if (!keepReturnProgress && doc != null) {
            if (dismissedOverlay || alwaysNotifyVisibility) {
                sessionController.notifyReaderVisibilityChanged(uiState.value)
            }
            val paceUpdated = sessionController.onPageChanged(
                doc = uiState.value.activeDoc ?: doc,
                previousPage = previousPage,
                clampedPage = sessionPage,
                newProgress = newProgress,
                spreadChars = spreadChars,
                dualPane = dualPane,
                recordPaceSample = recordPaceSample,
                isActivelyVisible = sessionController.isReaderPageActivelyVisible(uiState.value),
                forceJump = forceJump,
                currentCharOffset = explicitCharOffset
                    ?: uiState.value.paginatedDocument?.pages?.getOrNull(sessionPage)?.startCharOffset
                    ?: anchoredCharOffset,
            )
            if (paceUpdated) {
                uiState.update { resolveReaderModes(it) }
            }
        } else {
            sessionController.notifyReaderVisibilityChanged(uiState.value)
        }
    }

    private fun dismissReaderOverlayChromeIfVisible() {
        val cur = uiState.value
        if (!cur.showOverlay && !cur.showFormattingSheet && cur.confirmAction == ConfirmAction.NONE) {
            return
        }
        uiState.update {
            it.copy(
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun nextChapter() {
        val cur = uiState.value
        val paginated = cur.paginatedDocument ?: return
        val lastPage = paginated.pages.lastOrNull()
        if (!paginated.isComplete &&
            lastPage != null &&
            !lastPage.isFinalPage &&
            lastPage.endCharOffset < paginated.totalChars
        ) {
            retargetAcrossChapterBoundary(
                cur = cur,
                paginated = paginated,
                targetOffset = lastPage.endCharOffset,
                forward = true,
            )
        }
    }

    fun prevChapter() {
        val cur = uiState.value
        val paginated = cur.paginatedDocument ?: return
        val firstPage = paginated.pages.firstOrNull()
        if (!paginated.isComplete && firstPage != null && firstPage.startCharOffset > 0) {
            retargetAcrossChapterBoundary(
                cur = cur,
                paginated = paginated,
                targetOffset = (firstPage.startCharOffset - 1).coerceAtLeast(0),
                forward = false,
            )
        }
    }

    fun nextReaderPage() {
        val cur = uiState.value
        val paginated = cur.paginatedDocument
        val total = paginated?.pageCount ?: 0
        if (paginated == null || total <= 0) {
            dismissReaderOverlayChromeIfVisible()
            return
        }
        if (cur.isEffectiveDualPane) {
            val lastSpreadStart = ((total - 1).coerceAtLeast(0) / 2) * 2
            val currentSpreadStart = cur.currentReaderPage - (cur.currentReaderPage % 2)
            if (currentSpreadStart < lastSpreadStart) {
                goToReaderPage(minOf(currentSpreadStart + 2, lastSpreadStart))
                return
            }
        } else if (cur.currentReaderPage < total - 1) {
            goToReaderPage(cur.currentReaderPage + 1)
            return
        }
        val lastPage = paginated.pages.lastOrNull()
        if (!paginated.isComplete &&
            lastPage != null &&
            !lastPage.isFinalPage &&
            lastPage.endCharOffset < paginated.totalChars
        ) {
            retargetAcrossChapterBoundary(
                cur = cur,
                paginated = paginated,
                targetOffset = lastPage.endCharOffset,
                forward = true,
            )
        } else {
            dismissReaderOverlayChromeIfVisible()
        }
    }

    fun prevReaderPage() {
        val cur = uiState.value
        val paginated = cur.paginatedDocument
        val total = paginated?.pageCount ?: 0
        if (paginated == null || total <= 0) {
            dismissReaderOverlayChromeIfVisible()
            return
        }
        if (cur.isEffectiveDualPane) {
            val currentSpreadStart = cur.currentReaderPage - (cur.currentReaderPage % 2)
            if (currentSpreadStart > 0) {
                goToReaderPage((currentSpreadStart - 2).coerceAtLeast(0))
                return
            }
        } else if (cur.currentReaderPage > 0) {
            goToReaderPage(cur.currentReaderPage - 1)
            return
        }
        val firstPage = paginated.pages.firstOrNull()
        if (!paginated.isComplete && firstPage != null && firstPage.startCharOffset > 0) {
            retargetAcrossChapterBoundary(
                cur = cur,
                paginated = paginated,
                targetOffset = (firstPage.startCharOffset - 1).coerceAtLeast(0),
                forward = false,
            )
        } else {
            dismissReaderOverlayChromeIfVisible()
        }
    }

    private fun retargetAcrossChapterBoundary(
        cur: ReaderUiState,
        paginated: PaginatedDocument,
        targetOffset: Int,
        forward: Boolean,
    ) {
        val doc = cur.activeDoc
        val keepReturnProgress = cur.footnoteReturnAnchor != null
        val newProgress = if (keepReturnProgress) {
            cur.anchoredProgress
        } else {
            progressForOutOfWindowOffset(paginated, targetOffset)
        }
        val shouldAutoPromoteWtr = forward &&
            !keepReturnProgress &&
            doc != null &&
            doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            autoPromotedDocId != doc.id
        anchoredCharOffset = targetOffset

        val step = if (cur.isEffectiveDualPane) 2 else 1
        val syntheticNextPage = cur.currentReaderPage + if (forward) step else -step
        applyPageTransitionEffects(
            doc = doc,
            previousPage = cur.currentReaderPage,
            targetReaderPage = null,
            sessionPage = syntheticNextPage,
            newProgress = newProgress,
            spreadChars = 0,
            dualPane = cur.isEffectiveDualPane,
            recordPaceSample = true,
            forceJump = false,
            keepReturnProgress = keepReturnProgress,
            shouldAutoPromoteWtr = shouldAutoPromoteWtr,
            dismissOverlay = true,
            explicitCharOffset = targetOffset,
        )

        lastPaginationRequestKey = null
        repaginateLastViewportIfOpen()
    }

    internal fun isCharOffsetInPaginatedRange(
        paginated: PaginatedDocument,
        targetOffset: Int,
    ): Boolean {
        if (paginated.isComplete) return true
        val first = paginated.pages.firstOrNull() ?: return false
        val last = paginated.pages.lastOrNull() ?: return false
        if (targetOffset < first.startCharOffset) return false
        if (targetOffset < last.endCharOffset) return true
        return last.isFinalPage && targetOffset <= paginated.totalChars
    }

    internal fun progressForOutOfWindowOffset(
        paginated: PaginatedDocument,
        targetOffset: Int,
    ): Float {
        val denom = paginated.totalChars.coerceAtLeast(1)
        val clamped = targetOffset.coerceIn(0, denom)
        val maxBeforeFinal = ((denom - 1).coerceAtLeast(0).toFloat() / denom.toFloat())
            .coerceAtMost(0.999f)
        val upperBound = if (clamped >= paginated.totalChars && paginated.totalChars > 0) 1f else maxBeforeFinal
        return (clamped.toFloat() / denom.toFloat()).coerceIn(0f, upperBound)
    }

    internal fun retargetJumpOutOfWindow(
        previousPage: Int,
        currentStartCharOffset: Int,
        targetOffset: Int,
        newProgress: Float,
        dualPane: Boolean,
        suppressAutoPromote: Boolean = false,
    ) {
        val state = uiState.value
        val doc = state.activeDoc
        val keepReturnProgress = state.footnoteReturnAnchor != null
        val shouldAutoPromoteWtr = !suppressAutoPromote &&
            !keepReturnProgress &&
            doc != null &&
            doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            targetOffset > currentStartCharOffset &&
            targetOffset > 0 &&
            autoPromotedDocId != doc.id
        applyPageTransitionEffects(
            doc = doc,
            previousPage = previousPage,
            targetReaderPage = null,
            sessionPage = previousPage,
            newProgress = newProgress,
            spreadChars = 0,
            dualPane = dualPane,
            recordPaceSample = false,
            forceJump = true,
            keepReturnProgress = keepReturnProgress,
            shouldAutoPromoteWtr = shouldAutoPromoteWtr,
            dismissOverlay = true,
            alwaysNotifyVisibility = true,
            explicitCharOffset = targetOffset,
        )
        lastPaginationRequestKey = null
        repaginateLastViewportIfOpen()
    }

    fun openToc() {
        val doc = uiState.value.activeDoc ?: return
        if (!doc.isBook) return
        uiState.update {
            it.clearReaderOverlays(showOverlay = it.showOverlay).copy(
                route = AppRoute.Toc(doc.id),
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun setTocPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.tocTotalPages - 1).coerceAtLeast(0)
            cur.copy(tocPage = page.coerceIn(0, maxPage))
        }
    }

    fun setTocTotalPages(totalPages: Int) {
        val safe = totalPages.coerceAtLeast(1)
        uiState.update { cur ->
            cur.copy(
                tocTotalPages = safe,
                tocPage = cur.tocPage.coerceIn(0, safe - 1),
            )
        }
    }

    fun jumpToTocEntry(entry: TocEntry) {
        val state = uiState.value
        val docId = state.activeDoc?.id ?: return
        val paginated = state.paginatedDocument
        val currentStartCharOffset = paginated?.pages?.getOrNull(state.currentReaderPage)?.startCharOffset ?: 0
        val globalOffset = state.parsedDocument?.globalCharOffset(entry.blockIndex, entry.charOffset)
            ?: entry.charOffset
        anchoredCharOffset = globalOffset
        val inCurrentWindow = paginated != null && isCharOffsetInPaginatedRange(paginated, globalOffset)
        val targetPage = if (inCurrentWindow) paginated!!.pageIndexForCharOffset(globalOffset) else 0
        val newProgress = if (paginated != null && !inCurrentWindow) {
            progressForOutOfWindowOffset(paginated, globalOffset)
        } else {
            null
        }
        uiState.update {
            it.clearReaderOverlays(clearSelectedLink = false, clearFootnoteReturnAnchor = true).copy(
                route = AppRoute.Reader(docId),
                readerJumpSeq = it.readerJumpSeq + 1L,
                anchoredProgress = newProgress ?: it.anchoredProgress,
            )
        }
        sessionController.ensureBookSessionActive(uiState.value)
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        if (paginated != null) {
            if (inCurrentWindow) {
                goToReaderPageInternal(
                    pageIndex = targetPage,
                    recordPaceSample = false,
                    explicitCharOffset = globalOffset,
                )
            } else {
                retargetJumpOutOfWindow(
                    previousPage = state.currentReaderPage,
                    currentStartCharOffset = currentStartCharOffset,
                    targetOffset = globalOffset,
                    newProgress = newProgress!!,
                    dualPane = state.isEffectiveDualPane,
                )
            }
        } else if (paginateJob?.isActive == true) {
            lastPaginationRequestKey = null
            repaginateLastViewportIfOpen()
        }
    }

    fun repaginateLastViewportIfOpen() {
        if (uiState.value.parsedDocument == null) return
        val spec = lastViewportSpec ?: return
        paginateReaderViewport(
            viewportWidthPx = spec.widthPx,
            viewportHeightPx = spec.heightPx,
            density = spec.density,
            scaledDensity = spec.scaledDensity,
            footerReservePx = spec.footerReservePx,
            cutoutInsets = spec.cutoutInsets,
        )
    }

    private fun pageCharCount(
        paginated: PaginatedDocument,
        pageIndex: Int,
    ): Int {
        val page = paginated.pages.getOrNull(pageIndex) ?: return 0
        return (page.endCharOffset - page.startCharOffset).coerceAtLeast(0)
    }

    internal fun spreadCharCount(
        paginated: PaginatedDocument,
        pageIndex: Int,
        dualPane: Boolean,
    ): Int {
        val leftChars = pageCharCount(paginated, pageIndex)
        if (!dualPane) return leftChars
        return leftChars + pageCharCount(paginated, pageIndex + 1)
    }
}
