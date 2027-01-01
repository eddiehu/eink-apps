package com.epod.reader.ui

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
    private val documentOpenHelper: () -> ReaderDocumentOpenHelper,
    private val homeBooksStateHelper: () -> HomeBooksStateHelper,
    private val homeFeedDirectoryHelper: () -> HomeFeedDirectoryHelper,
    private val stepActiveHomePage: (Int) -> Unit,
) {
    fun navigateBack() {
        val state = uiState.value
        val xray = xrayController()
        val openHelper = documentOpenHelper()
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
                    openHelper.consumePendingRemoteBookProgressIfReady()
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
                openHelper.consumePendingRemoteBookProgressIfReady()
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
                    openHelper.consumePendingRemoteBookProgressIfReady()
                }
            }
            is AppRoute.Reader -> {
                when {
                    state.activeImageAlt != null -> openHelper.dismissImageAlt()
                    state.activeFootnoteId != null -> openHelper.dismissFootnote()
                    state.selectedLinkUrl != null -> openHelper.dismissLinkActionSheet()
                    state.shareSheetState != null -> openHelper.dismissShareSheet()
                    state.activeTableBlockIndex != null -> openHelper.dismissTableViewer()
                    state.activeImageBlockIndex != null -> openHelper.dismissImageViewer()
                    state.wordLookupSheet != null -> xray.dismissWordLookupSheet()
                    state.remoteProgressSyncSheet != null -> openHelper.dismissRemoteProgressSyncSheet()
                    state.confirmAction != ConfirmAction.NONE -> openHelper.cancelConfirmAction()
                    state.showFormattingSheet -> {
                        uiState.update { it.copy(showFormattingSheet = false) }
                        sessionController.notifyReaderVisibilityChanged(uiState.value)
                        openHelper.consumePendingRemoteBookProgressIfReady()
                    }
                    state.footnoteReturnAnchor != null -> openHelper.returnFromFootnoteJump()
                    else -> openHelper.closeReaderToHome()
                }
            }
        }
    }

    fun onVolumeUpPressed(): Boolean = handleVolumeKey(delta = -1)

    fun onVolumeDownPressed(): Boolean = handleVolumeKey(delta = +1)

    private fun handleVolumeKey(delta: Int): Boolean {
        val state = uiState.value
        val xray = xrayController()
        val openHelper = documentOpenHelper()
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
                    state.activeImageAlt != null -> openHelper.dismissImageAlt()
                    state.activeFootnoteId != null -> {
                        if (state.activeFootnoteTotalPages > 1) {
                            openHelper.setActiveFootnotePage(state.activeFootnotePage + delta)
                        } else {
                            openHelper.dismissFootnote()
                        }
                    }
                    state.selectedLinkUrl != null -> openHelper.dismissLinkActionSheet()
                    state.shareSheetState != null -> openHelper.dismissShareSheet()
                    state.wordLookupSheet != null -> xray.dismissWordLookupSheet()
                    state.remoteProgressSyncSheet != null -> openHelper.dismissRemoteProgressSyncSheet()
                    state.activeTableBlockIndex != null -> {
                        if (delta < 0) {
                            when {
                                state.activeTableRowPage > 0 ->
                                    openHelper.setActiveTableRowPage(state.activeTableRowPage - 1)
                                state.activeTableColPage > 0 ->
                                    openHelper.setActiveTableColPage(state.activeTableColPage - 1)
                            }
                        } else {
                            when {
                                state.activeTableRowPage + 1 < state.activeTableTotalRowPages ->
                                    openHelper.setActiveTableRowPage(state.activeTableRowPage + 1)
                                state.activeTableColPage + 1 < state.activeTableTotalColPages -> {
                                    openHelper.setActiveTableRowPage(0)
                                    openHelper.setActiveTableColPage(state.activeTableColPage + 1)
                                }
                            }
                        }
                    }
                    state.activeImageBlockIndex != null -> {
                        if (delta < 0) {
                            when {
                                state.activeImageRowPage > 0 ->
                                    openHelper.setActiveImageRowPage(state.activeImageRowPage - 1)
                                state.activeImageColPage > 0 -> {
                                    openHelper.setActiveImageColPage(state.activeImageColPage - 1)
                                    openHelper.setActiveImageRowPage((state.activeImageTotalRowPages - 1).coerceAtLeast(0))
                                }
                            }
                        } else {
                            when {
                                state.activeImageRowPage + 1 < state.activeImageTotalRowPages ->
                                    openHelper.setActiveImageRowPage(state.activeImageRowPage + 1)
                                state.activeImageColPage + 1 < state.activeImageTotalColPages -> {
                                    openHelper.setActiveImageRowPage(0)
                                    openHelper.setActiveImageColPage(state.activeImageColPage + 1)
                                }
                            }
                        }
                    }
                    state.showFormattingSheet || state.confirmAction != ConfirmAction.NONE -> Unit
                    else -> if (delta < 0) openHelper.prevReaderPage() else openHelper.nextReaderPage()
                }
                true
            }
            is AppRoute.Toc -> {
                if (state.nonEInkMode) {
                    false
                } else {
                    openHelper.setTocPage(state.tocPage + delta)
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
