package com.epod.reader.ui.reader

import com.epod.reader.ui.account.AccountConnectionController
import com.epod.reader.ui.home.HomeBooksStateHelper
import com.epod.reader.ui.home.HomeFeedDirectoryHelper
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.XRayTab
import com.epod.reader.ui.state.toTabSlot
import com.epod.reader.ui.xray.XRayController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Routes system Back and hardware Volume Up/Down presses across Home, Reader, TOC, X-Ray, and
 * Settings routes with consistent overlay/modal dismissal precedence.
 */
internal class ReaderHardwareKeyAndBackHandler(
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val xrayController: () -> XRayController,
    private val accountController: () -> AccountConnectionController,
    private val sessionController: ReaderSessionController,
    private val sessionLoader: () -> ReaderDocumentSessionLoader,
    private val paginationNavigator: () -> ReaderPaginationNavigator,
    private val overlayController: () -> ReaderOverlayAndViewerController,
    private val actionsController: () -> ReaderDocumentActionsController,
    private val remoteProgressController: () -> ReaderRemoteProgressController,
    private val homeBooksStateHelper: () -> HomeBooksStateHelper,
    private val homeFeedDirectoryHelper: () -> HomeFeedDirectoryHelper,
    private val stepActiveHomePage: (Int) -> Unit,
) {
    fun navigateBack() {
        val state = uiState.value
        val xray = xrayController()
        val loader = sessionLoader()
        val overlays = overlayController()
        val actions = actionsController()
        val remoteProgress = remoteProgressController()
        val booksHelper = homeBooksStateHelper()
        val feedDirHelper = homeFeedDirectoryHelper()
        when (val r = state.route) {
            AppRoute.Home -> when {
                state.xrayState.cellularConfirmDocId != null -> xray.dismissCellularConfirm()
                state.selectedBookForDetails != null -> booksHelper.closeBookDetails()
                state.showBooksSortSheet -> booksHelper.setBooksSortSheetVisible(false)
                state.feedManageSheet != null -> feedDirHelper.dismissManageSheet()
                state.feedMarkReadConfirm != null -> feedDirHelper.dismissMarkDirectoryScopeRead()
                state.showFeedSortSheet -> feedDirHelper.setShowFeedSortSheet(false)
                state.isInsidePushedFeedList -> feedDirHelper.navigateBackToFeedDirectory()
                state.selectedTab == HomeTab.BOOKS && state.openedSeriesKey != null -> booksHelper.closeSeriesStack()
                else -> Unit
            }
            AppRoute.Settings -> uiState.update { it.copy(route = AppRoute.Home) }
            is AppRoute.XRayConfig -> {
                xray.navigateBackFromXRayConfig()
                if (uiState.value.route.isDocumentSessionRoute()) {
                    sessionController.ensureBookSessionActive(uiState.value)
                    sessionController.notifyReaderVisibilityChanged(uiState.value)
                    remoteProgress.consumePendingRemoteBookProgressIfReady()
                }
            }
            AppRoute.Accounts -> accountController().navigateBackFromAccounts()
            is AppRoute.ConnectSource -> accountController().navigateBackFromConnectSource(r.returnToAccounts)
            AppRoute.AppearanceSettings -> uiState.update { it.copy(route = AppRoute.Settings) }
            AppRoute.UiFontPicker -> uiState.update { it.copy(route = AppRoute.Settings) }
            AppRoute.DevSettings -> uiState.update { it.copy(route = AppRoute.Settings) }
            is AppRoute.Toc -> {
                uiState.update {
                    it.copy(
                        route = AppRoute.Reader(r.docId),
                        showOverlay = false,
                        showFormattingSheet = false,
                    )
                }
                sessionController.ensureBookSessionActive(uiState.value)
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                remoteProgress.consumePendingRemoteBookProgressIfReady()
            }
            is AppRoute.XRay -> when {
                state.xrayState.cellularConfirmDocId != null -> xray.dismissCellularConfirm()
                state.xrayState.selectedEntityCard != null -> xray.dismissEntityCard()
                else -> {
                    uiState.update {
                        it.copy(
                            route = AppRoute.Reader(r.docId),
                            showOverlay = false,
                            showFormattingSheet = false,
                        )
                    }
                    sessionController.ensureBookSessionActive(uiState.value)
                    sessionController.notifyReaderVisibilityChanged(uiState.value)
                    remoteProgress.consumePendingRemoteBookProgressIfReady()
                }
            }
            is AppRoute.Reader -> {
                when {
                    state.activeImageAlt != null -> overlays.dismissImageAlt()
                    state.activeFootnoteId != null -> overlays.dismissFootnote()
                    state.selectedLinkUrl != null -> actions.dismissLinkActionSheet()
                    state.shareSheetState != null -> actions.dismissShareSheet()
                    state.activeTableBlockIndex != null -> overlays.dismissTableViewer()
                    state.activeImageBlockIndex != null -> overlays.dismissImageViewer()
                    state.wordLookupSheet != null -> xray.dismissWordLookupSheet()
                    state.remoteProgressSyncSheet != null -> remoteProgress.dismissRemoteProgressSyncSheet()
                    state.confirmAction != ConfirmAction.NONE -> actions.cancelConfirmAction()
                    state.showFormattingSheet -> {
                        uiState.update { it.copy(showFormattingSheet = false) }
                        sessionController.notifyReaderVisibilityChanged(uiState.value)
                        remoteProgress.consumePendingRemoteBookProgressIfReady()
                    }
                    state.footnoteReturnAnchor != null -> overlays.returnFromFootnoteJump()
                    else -> loader.closeReaderToHome()
                }
            }
        }
    }

    fun onVolumeUpPressed(): Boolean = handleVolumeKey(delta = -1)

    fun onVolumeDownPressed(): Boolean = handleVolumeKey(delta = +1)

    private fun handleVolumeKey(delta: Int): Boolean {
        val state = uiState.value
        val xray = xrayController()
        val navigator = paginationNavigator()
        val overlays = overlayController()
        val actions = actionsController()
        val remoteProgress = remoteProgressController()
        return when (state.route) {
            AppRoute.Home -> when {
                (state.selectedTab == HomeTab.BOOKS && (state.selectedBookForDetails != null || state.showBooksSortSheet)) ||
                    (state.selectedTab == HomeTab.FEED && (state.showFeedSortSheet || state.feedMarkReadConfirm != null || state.feedManageSheet != null)) ||
                    state.xrayState.cellularConfirmDocId != null -> true
                !state.isTabConfigured(state.selectedTab.toTabSlot()) -> false
                else -> {
                    stepActiveHomePage(delta)
                    true
                }
            }
            is AppRoute.Reader -> {
                when {
                    state.activeImageAlt != null -> overlays.dismissImageAlt()
                    state.activeFootnoteId != null -> {
                        if (state.activeFootnoteTotalPages > 1) {
                            overlays.setActiveFootnotePage(state.activeFootnotePage + delta)
                        } else {
                            overlays.dismissFootnote()
                        }
                    }
                    state.selectedLinkUrl != null -> actions.dismissLinkActionSheet()
                    state.shareSheetState != null -> actions.dismissShareSheet()
                    state.wordLookupSheet != null -> xray.dismissWordLookupSheet()
                    state.remoteProgressSyncSheet != null -> remoteProgress.dismissRemoteProgressSyncSheet()
                    state.activeTableBlockIndex != null -> {
                        if (delta < 0) {
                            when {
                                state.activeTableRowPage > 0 ->
                                    overlays.setActiveTableRowPage(state.activeTableRowPage - 1)
                                state.activeTableColPage > 0 ->
                                    overlays.setActiveTableColPage(state.activeTableColPage - 1)
                            }
                        } else {
                            when {
                                state.activeTableRowPage + 1 < state.activeTableTotalRowPages ->
                                    overlays.setActiveTableRowPage(state.activeTableRowPage + 1)
                                state.activeTableColPage + 1 < state.activeTableTotalColPages -> {
                                    overlays.setActiveTableRowPage(0)
                                    overlays.setActiveTableColPage(state.activeTableColPage + 1)
                                }
                            }
                        }
                    }
                    state.activeImageBlockIndex != null -> {
                        if (delta < 0) {
                            when {
                                state.activeImageRowPage > 0 ->
                                    overlays.setActiveImageRowPage(state.activeImageRowPage - 1)
                                state.activeImageColPage > 0 -> {
                                    overlays.setActiveImageColPage(state.activeImageColPage - 1)
                                    overlays.setActiveImageRowPage((state.activeImageTotalRowPages - 1).coerceAtLeast(0))
                                }
                            }
                        } else {
                            when {
                                state.activeImageRowPage + 1 < state.activeImageTotalRowPages ->
                                    overlays.setActiveImageRowPage(state.activeImageRowPage + 1)
                                state.activeImageColPage + 1 < state.activeImageTotalColPages -> {
                                    overlays.setActiveImageRowPage(0)
                                    overlays.setActiveImageColPage(state.activeImageColPage + 1)
                                }
                            }
                        }
                    }
                    state.showFormattingSheet || state.confirmAction != ConfirmAction.NONE -> Unit
                    else -> if (delta < 0) navigator.prevReaderPage() else navigator.nextReaderPage()
                }
                true
            }
            is AppRoute.Toc -> {
                if (state.nonEInkMode) {
                    false
                } else {
                    navigator.setTocPage(state.tocPage + delta)
                    true
                }
            }
            is AppRoute.XRay -> {
                if (state.nonEInkMode) {
                    false
                } else if (state.xrayState.selectedEntityCard != null ||
                    state.xrayState.cellularConfirmDocId != null
                ) {
                    true
                } else {
                    when (state.xrayState.activeTab) {
                        XRayTab.CHAPTERS,
                        XRayTab.RECAP,
                        -> xray.setRecapPage(state.xrayState.recapPage + delta)
                        XRayTab.INDEX -> xray.setIndexPage(state.xrayState.indexPage + delta)
                    }
                    true
                }
            }
            else -> false
        }
    }
}
