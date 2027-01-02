package com.epod.reader.ui.reader

import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.resolveImageAltDisplay
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderReturnAnchor
import com.epod.reader.ui.state.ReaderUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Owns reader overlay chrome visibility, formatting sheet toggle, footnote and backlink jumps,
 * and inline table / image / alt-text viewer overlays.
 */
internal class ReaderOverlayAndViewerController(
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val sessionController: ReaderSessionController,
    private val paginationNavigator: ReaderPaginationNavigator,
    private val onOverlayDismissed: () -> Unit,
) {
    fun toggleReaderOverlay() {
        uiState.update { cur ->
            val next = !cur.showOverlay
            cur.clearReaderOverlays(
                showOverlay = next,
                showFormattingSheet = if (next) cur.showFormattingSheet else false,
                confirmAction = if (next) cur.confirmAction else ConfirmAction.NONE,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun hideReaderOverlay() {
        uiState.update { it.clearReaderOverlays() }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun setReaderOverlayVisible(visible: Boolean) {
        val cur = uiState.value
        if (cur.showOverlay == visible) return
        if (visible) {
            uiState.update { state ->
                if (state.showOverlay) state else state.clearReaderOverlays(
                    showOverlay = true,
                    showFormattingSheet = state.showFormattingSheet,
                    confirmAction = state.confirmAction,
                )
            }
            sessionController.notifyReaderVisibilityChanged(uiState.value)
        } else {
            hideReaderOverlay()
        }
    }

    fun toggleFormattingSheet() {
        uiState.update { cur ->
            cur.clearReaderOverlays(
                showOverlay = true,
                showFormattingSheet = !cur.showFormattingSheet,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun openFootnote(footnoteId: String) {
        val parsed = uiState.value.parsedDocument ?: return
        if (!parsed.footnotes.containsKey(footnoteId)) return
        uiState.update {
            it.clearReaderOverlays().copy(
                activeFootnoteId = footnoteId,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissFootnote() {
        if (uiState.value.activeFootnoteId == null) return
        uiState.update {
            it.copy(
                activeFootnoteId = null,
                activeFootnotePage = 0,
                activeFootnoteTotalPages = 1,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun openTableViewer(blockIndex: Int) {
        val parsed = uiState.value.parsedDocument ?: return
        val table = parsed.blocks.getOrNull(blockIndex) as? DocBlock.TableBlock ?: return
        val captionTitle = table.caption?.plainText?.trim()?.takeIf { it.isNotEmpty() }
        val firstHeaderTitle = table.rows.firstOrNull()
            ?.takeIf { it.isHeaderRow }
            ?.cells?.firstOrNull()
            ?.takeIf { !it.isRowSpanPlaceholder }
            ?.text?.plainText?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedTitle = captionTitle ?: firstHeaderTitle ?: "Table"
        uiState.update {
            it.clearReaderOverlays().copy(
                activeTableBlockIndex = blockIndex,
                activeTablePinFirstColumn = true,
                activeTableTitle = resolvedTitle,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissTableViewer() {
        if (uiState.value.activeTableBlockIndex == null) return
        uiState.update {
            it.copy(
                activeTableBlockIndex = null,
                activeTableColPage = 0,
                activeTableTotalColPages = 1,
                activeTableRowPage = 0,
                activeTableTotalRowPages = 1,
                activeTableTitle = null,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun openImageAlt(alt: ImageAltText) {
        uiState.update {
            it.clearReaderOverlays().copy(
                activeImageAlt = alt,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissImageAlt() {
        if (uiState.value.activeImageAlt == null) return
        uiState.update { it.copy(activeImageAlt = null) }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun setActiveTableColPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeTableTotalColPages - 1).coerceAtLeast(0)
            cur.copy(activeTableColPage = page.coerceIn(0, maxPage))
        }
    }

    fun setActiveTableRowPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeTableTotalRowPages - 1).coerceAtLeast(0)
            cur.copy(activeTableRowPage = page.coerceIn(0, maxPage))
        }
    }

    fun setTableViewerPageBounds(totalColPages: Int, totalRowPages: Int) {
        val safeCols = totalColPages.coerceAtLeast(1)
        val safeRows = totalRowPages.coerceAtLeast(1)
        uiState.update { cur ->
            val nextCol = cur.activeTableColPage.coerceIn(0, safeCols - 1)
            val nextRow = cur.activeTableRowPage.coerceIn(0, safeRows - 1)
            if (cur.activeTableTotalColPages == safeCols &&
                cur.activeTableTotalRowPages == safeRows &&
                cur.activeTableColPage == nextCol &&
                cur.activeTableRowPage == nextRow
            ) {
                cur
            } else {
                cur.copy(
                    activeTableTotalColPages = safeCols,
                    activeTableColPage = nextCol,
                    activeTableTotalRowPages = safeRows,
                    activeTableRowPage = nextRow,
                )
            }
        }
    }

    fun toggleTablePinFirstColumn() {
        uiState.update { cur ->
            cur.copy(
                activeTablePinFirstColumn = !cur.activeTablePinFirstColumn,
                activeTableColPage = 0,
            )
        }
    }

    fun openImageViewer(blockIndex: Int) {
        val parsed = uiState.value.parsedDocument ?: return
        val image = parsed.blocks.getOrNull(blockIndex) as? DocBlock.ImageBlock ?: return
        val altDisplay = resolveImageAltDisplay(image.alt, image.title)
        val resolvedTitle = altDisplay?.primary ?: altDisplay?.secondary ?: "Image"
        uiState.update {
            it.clearReaderOverlays().copy(
                activeImageBlockIndex = blockIndex,
                activeImageTitle = resolvedTitle,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissImageViewer() {
        if (uiState.value.activeImageBlockIndex == null) return
        uiState.update {
            it.copy(
                activeImageBlockIndex = null,
                activeImageColPage = 0,
                activeImageTotalColPages = 1,
                activeImageRowPage = 0,
                activeImageTotalRowPages = 1,
                activeImageTitle = null,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun setActiveImageColPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeImageTotalColPages - 1).coerceAtLeast(0)
            cur.copy(activeImageColPage = page.coerceIn(0, maxPage))
        }
    }

    fun setActiveImageRowPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeImageTotalRowPages - 1).coerceAtLeast(0)
            cur.copy(activeImageRowPage = page.coerceIn(0, maxPage))
        }
    }

    fun setImageViewerPageBounds(totalColPages: Int, totalRowPages: Int) {
        val safeCols = totalColPages.coerceAtLeast(1)
        val safeRows = totalRowPages.coerceAtLeast(1)
        uiState.update { cur ->
            val nextCol = cur.activeImageColPage.coerceIn(0, safeCols - 1)
            val nextRow = cur.activeImageRowPage.coerceIn(0, safeRows - 1)
            if (cur.activeImageTotalColPages == safeCols &&
                cur.activeImageTotalRowPages == safeRows &&
                cur.activeImageColPage == nextCol &&
                cur.activeImageRowPage == nextRow
            ) {
                cur
            } else {
                cur.copy(
                    activeImageTotalColPages = safeCols,
                    activeImageColPage = nextCol,
                    activeImageTotalRowPages = safeRows,
                    activeImageRowPage = nextRow,
                )
            }
        }
    }

    fun setActiveFootnotePage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeFootnoteTotalPages - 1).coerceAtLeast(0)
            cur.copy(activeFootnotePage = page.coerceIn(0, maxPage))
        }
    }

    fun setActiveFootnoteTotalPages(totalPages: Int) {
        val safe = totalPages.coerceAtLeast(1)
        uiState.update { cur ->
            if (cur.activeFootnoteTotalPages == safe && cur.activeFootnotePage in 0 until safe) {
                cur
            } else {
                cur.copy(
                    activeFootnoteTotalPages = safe,
                    activeFootnotePage = cur.activeFootnotePage.coerceIn(0, safe - 1),
                )
            }
        }
    }

    fun jumpToActiveFootnote() {
        val state = uiState.value
        val def = state.activeFootnote ?: return
        val targetBlockIndex = def.targetBlockIndex ?: return
        val parsed = state.parsedDocument ?: return
        val paginated = state.paginatedDocument ?: return

        val currentPageObj = paginated.pages.getOrNull(state.currentReaderPage)
        val originCharOffset = currentPageObj?.startCharOffset ?: paginationNavigator.anchoredCharOffset ?: 0
        val originPageNumber = if (state.isEffectiveReaderPaginated) {
            (paginated.provisionalBookPageEstimate?.pageOffset ?: 0) + state.currentReaderPage + 1
        } else {
            null
        }
        val anchor = state.footnoteReturnAnchor ?: ReaderReturnAnchor(
            charOffset = originCharOffset,
            sourcePageNumber = originPageNumber,
            sourceProgress = state.anchoredProgress,
        )

        val targetGlobalOffset = parsed.globalCharOffset(targetBlockIndex, def.targetCharOffset)
        val inCurrentWindow = paginationNavigator.isCharOffsetInPaginatedRange(paginated, targetGlobalOffset)
        val targetPage = if (inCurrentWindow) paginated.pageIndexForCharOffset(targetGlobalOffset) else 0

        uiState.update {
            it.copy(
                activeFootnoteId = null,
                activeFootnotePage = 0,
                activeFootnoteTotalPages = 1,
                activeTableBlockIndex = null,
                activeTableColPage = 0,
                activeTableTotalColPages = 1,
                activeTableRowPage = 0,
                activeTableTotalRowPages = 1,
                activeTableTitle = null,
                activeImageBlockIndex = null,
                activeImageColPage = 0,
                activeImageTotalColPages = 1,
                activeImageRowPage = 0,
                activeImageTotalRowPages = 1,
                activeImageTitle = null,
                activeImageAlt = null,
                footnoteReturnAnchor = anchor,
                readerJumpSeq = it.readerJumpSeq + 1L,
            )
        }
        if (inCurrentWindow) {
            paginationNavigator.goToReaderPageInternal(
                pageIndex = targetPage,
                recordPaceSample = false,
                explicitCharOffset = targetGlobalOffset,
                suppressProgressSync = true,
                suppressAutoPromote = true,
            )
        } else {
            paginationNavigator.anchoredCharOffset = targetGlobalOffset
            sessionController.notifyReaderVisibilityChanged(uiState.value)
            paginationNavigator.invalidatePaginationAndRepaginate()
        }
    }

    fun returnFromFootnoteJump() {
        val state = uiState.value
        val anchor = state.footnoteReturnAnchor ?: return
        val paginated = state.paginatedDocument
        val inCurrentWindow = paginated != null &&
            paginationNavigator.isCharOffsetInPaginatedRange(paginated, anchor.charOffset)
        val targetPage = if (inCurrentWindow) paginated!!.pageIndexForCharOffset(anchor.charOffset) else state.currentReaderPage
        uiState.update {
            it.copy(
                activeFootnoteId = null,
                activeFootnotePage = 0,
                activeFootnoteTotalPages = 1,
                activeTableBlockIndex = null,
                activeTableColPage = 0,
                activeTableTotalColPages = 1,
                activeTableRowPage = 0,
                activeTableTotalRowPages = 1,
                activeTableTitle = null,
                activeImageBlockIndex = null,
                activeImageColPage = 0,
                activeImageTotalColPages = 1,
                activeImageRowPage = 0,
                activeImageTotalRowPages = 1,
                activeImageTitle = null,
                activeImageAlt = null,
                wordLookupSheet = null,
                footnoteReturnAnchor = null,
                readerJumpSeq = it.readerJumpSeq + 1L,
            )
        }
        if (paginated != null) {
            if (inCurrentWindow) {
                paginationNavigator.goToReaderPageInternal(
                    pageIndex = targetPage,
                    recordPaceSample = false,
                    explicitCharOffset = anchor.charOffset,
                    suppressAutoPromote = true,
                )
            } else {
                paginationNavigator.anchoredCharOffset = anchor.charOffset
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                paginationNavigator.invalidatePaginationAndRepaginate()
            }
        } else {
            paginationNavigator.anchoredCharOffset = anchor.charOffset
            sessionController.notifyReaderVisibilityChanged(uiState.value)
        }
    }

    fun dismissFootnoteReturnAnchor() {
        val state = uiState.value
        if (state.footnoteReturnAnchor == null) return
        val paginated = state.paginatedDocument
        val dualPane = state.isEffectiveDualPane
        val resolvedProgress = paginated?.progressForPage(state.currentReaderPage, dualPane = dualPane)
            ?: state.anchoredProgress
        uiState.update {
            it.copy(
                footnoteReturnAnchor = null,
                anchoredProgress = resolvedProgress,
            )
        }
    }

    fun jumpToBacklink(targetBlockIndex: Int, targetCharOffset: Int) {
        val state = uiState.value
        val parsed = state.parsedDocument ?: return
        val paginated = state.paginatedDocument ?: return
        val currentStartCharOffset = paginated.pages.getOrNull(state.currentReaderPage)?.startCharOffset ?: 0
        val targetGlobalOffset = parsed.globalCharOffset(targetBlockIndex, targetCharOffset)
        val inCurrentWindow = paginationNavigator.isCharOffsetInPaginatedRange(paginated, targetGlobalOffset)
        val targetPage = if (inCurrentWindow) paginated.pageIndexForCharOffset(targetGlobalOffset) else 0
        val newProgress = if (!inCurrentWindow) {
            paginationNavigator.progressForOutOfWindowOffset(paginated, targetGlobalOffset)
        } else {
            null
        }
        uiState.update {
            it.copy(
                activeFootnoteId = null,
                activeFootnotePage = 0,
                activeFootnoteTotalPages = 1,
                activeTableBlockIndex = null,
                activeTableColPage = 0,
                activeTableTotalColPages = 1,
                activeTableRowPage = 0,
                activeTableTotalRowPages = 1,
                activeTableTitle = null,
                activeImageBlockIndex = null,
                activeImageColPage = 0,
                activeImageTotalColPages = 1,
                activeImageRowPage = 0,
                activeImageTotalRowPages = 1,
                activeImageTitle = null,
                activeImageAlt = null,
                wordLookupSheet = null,
                footnoteReturnAnchor = null,
                readerJumpSeq = it.readerJumpSeq + 1L,
                anchoredProgress = newProgress ?: it.anchoredProgress,
            )
        }
        if (inCurrentWindow) {
            paginationNavigator.goToReaderPageInternal(
                pageIndex = targetPage,
                recordPaceSample = false,
                explicitCharOffset = targetGlobalOffset,
            )
        } else {
            paginationNavigator.anchoredCharOffset = targetGlobalOffset
            paginationNavigator.retargetJumpOutOfWindow(
                previousPage = state.currentReaderPage,
                currentStartCharOffset = currentStartCharOffset,
                targetOffset = targetGlobalOffset,
                newProgress = newProgress!!,
                dualPane = state.isEffectiveDualPane,
            )
        }
    }
}
