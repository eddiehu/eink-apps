package com.epod.reader.ui.reader

import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.ui.state.ConfirmAction

/**
 * Cohesive facade over the active-document reader controllers: session loading, viewport
 * pagination & TOC navigation, overlay/viewer chrome, document actions, and remote progress sync.
 */
internal class ReaderActionsFacade(
    private val sessionLoader: ReaderDocumentSessionLoader,
    private val paginationNavigator: ReaderPaginationNavigator,
    private val overlayController: ReaderOverlayAndViewerController,
    private val actionsController: ReaderDocumentActionsController,
    private val remoteProgressController: ReaderRemoteProgressController,
) {
    fun retryOpenActiveDocument() = sessionLoader.retryOpenActiveDocument()
    fun closeReaderToHome() = sessionLoader.closeReaderToHome()

    fun paginateReaderViewport(
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    ) = paginationNavigator.paginateReaderViewport(
        viewportWidthPx = viewportWidthPx,
        viewportHeightPx = viewportHeightPx,
        density = density,
        scaledDensity = scaledDensity,
        footerReservePx = footerReservePx,
        cutoutInsets = cutoutInsets,
    )

    fun goToReaderPage(pageIndex: Int) = paginationNavigator.goToReaderPage(pageIndex)
    fun onScrollReaderPageVisible(pageIndex: Int) = paginationNavigator.onScrollReaderPageVisible(pageIndex)
    fun nextReaderPage() = paginationNavigator.nextReaderPage()
    fun prevReaderPage() = paginationNavigator.prevReaderPage()
    fun nextChapter() = paginationNavigator.nextChapter()
    fun prevChapter() = paginationNavigator.prevChapter()
    fun openToc() = paginationNavigator.openToc()
    fun setTocPage(page: Int) = paginationNavigator.setTocPage(page)
    fun setTocTotalPages(totalPages: Int) = paginationNavigator.setTocTotalPages(totalPages)
    fun jumpToTocEntry(entry: TocEntry) = paginationNavigator.jumpToTocEntry(entry)

    fun toggleReaderOverlay() = overlayController.toggleReaderOverlay()
    fun hideReaderOverlay() = overlayController.hideReaderOverlay()
    fun setReaderOverlayVisible(visible: Boolean) = overlayController.setReaderOverlayVisible(visible)
    fun toggleFormattingSheet() = overlayController.toggleFormattingSheet()
    fun openFootnote(footnoteId: String) = overlayController.openFootnote(footnoteId)
    fun dismissFootnote() = overlayController.dismissFootnote()
    fun setActiveFootnotePage(page: Int) = overlayController.setActiveFootnotePage(page)
    fun setActiveFootnoteTotalPages(totalPages: Int) = overlayController.setActiveFootnoteTotalPages(totalPages)
    fun jumpToActiveFootnote() = overlayController.jumpToActiveFootnote()
    fun returnFromFootnoteJump() = overlayController.returnFromFootnoteJump()
    fun dismissFootnoteReturnAnchor() = overlayController.dismissFootnoteReturnAnchor()
    fun jumpToBacklink(targetBlockIndex: Int, targetCharOffset: Int) =
        overlayController.jumpToBacklink(targetBlockIndex, targetCharOffset)
    fun openTableViewer(blockIndex: Int) = overlayController.openTableViewer(blockIndex)
    fun dismissTableViewer() = overlayController.dismissTableViewer()
    fun openImageAlt(alt: ImageAltText) = overlayController.openImageAlt(alt)
    fun dismissImageAlt() = overlayController.dismissImageAlt()
    fun setActiveTableColPage(page: Int) = overlayController.setActiveTableColPage(page)
    fun setActiveTableRowPage(page: Int) = overlayController.setActiveTableRowPage(page)
    fun setTableViewerPageBounds(totalColPages: Int, totalRowPages: Int) =
        overlayController.setTableViewerPageBounds(totalColPages, totalRowPages)
    fun toggleTablePinFirstColumn() = overlayController.toggleTablePinFirstColumn()
    fun openImageViewer(blockIndex: Int) = overlayController.openImageViewer(blockIndex)
    fun dismissImageViewer() = overlayController.dismissImageViewer()
    fun setActiveImageColPage(page: Int) = overlayController.setActiveImageColPage(page)
    fun setActiveImageRowPage(page: Int) = overlayController.setActiveImageRowPage(page)
    fun setImageViewerPageBounds(totalColPages: Int, totalRowPages: Int) =
        overlayController.setImageViewerPageBounds(totalColPages, totalRowPages)

    fun openLinkActionSheet(rawUrl: String) = actionsController.openLinkActionSheet(rawUrl)
    fun dismissLinkActionSheet() = actionsController.dismissLinkActionSheet()
    fun openShareSheet() = actionsController.openShareSheet()
    fun dismissShareSheet() = actionsController.dismissShareSheet()
    fun shareActiveOriginalLink() = actionsController.shareActiveOriginalLink()
    fun shareActivePublicLink() = actionsController.shareActivePublicLink()
    fun revokeActivePublicLink() = actionsController.revokeActivePublicLink()
    fun consumePendingExternalShare(seq: Long, launched: Boolean) =
        actionsController.consumePendingExternalShare(seq, launched)
    fun onPublicShareLinkCopied() = actionsController.onPublicShareLinkCopied()
    fun saveLinkUrlToLater(rawUrl: String) = actionsController.saveLinkUrlToLater(rawUrl)
    fun requestConfirmAction(action: ConfirmAction? = null) = actionsController.requestConfirmAction(action)
    fun cancelConfirmAction() = actionsController.cancelConfirmAction()
    fun confirmPendingAction() = actionsController.confirmPendingAction()
    fun toggleActiveDocumentFavorite() = actionsController.toggleActiveDocumentFavorite()
    fun saveActiveFeedArticleToLater() = actionsController.saveActiveFeedArticleToLater()
    fun fetchFullArticleForActiveDoc() = actionsController.fetchFullArticleForActiveDoc()
    fun setActiveFeedAutoFullText(enabled: Boolean) = actionsController.setActiveFeedAutoFullText(enabled)
    fun markActiveFeedArticleUnseen() = actionsController.markActiveFeedArticleUnseen()

    fun jumpToRemoteSyncedProgress() = remoteProgressController.jumpToRemoteSyncedProgress()
    fun dismissRemoteProgressSyncSheet() = remoteProgressController.dismissRemoteProgressSyncSheet()
}
