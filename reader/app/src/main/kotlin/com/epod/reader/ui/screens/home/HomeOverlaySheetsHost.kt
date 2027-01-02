package com.epod.reader.ui.screens

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkToastHost
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.ui.state.HomeTab

@Composable
internal fun BoxScope.HomeOverlaySheetsHost(
    state: HomeScreenState,
    navigationActions: HomeNavigationActions,
    feedActions: HomeFeedActions,
    booksActions: HomeBooksActions,
    xrayActions: HomeXRayActions,
    showRefreshingToast: Boolean,
    rowHorizPadDp: Dp,
    toastBottomPadDp: Dp,
    isInsideSeriesStack: Boolean,
    seriesNavKey: String?,
    seriesCountsByKey: Map<String, Int>,
) {
    val activeHomeToast = state.homeToastMessage ?: if (!state.nonEInkMode && showRefreshingToast) {
        "Refreshing…"
    } else {
        null
    }
    EInkToastHost(
        message = activeHomeToast,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(horizontal = rowHorizPadDp)
            .padding(bottom = toastBottomPadDp),
    )

    EInkAnimatedBottomSheet(
        visible = state.selectedTab == HomeTab.FEED && state.showFeedSortSheet,
        onDismiss = { feedActions.onSetFeedSortSheetVisible(false) },
    ) {
        FeedSortAndOptionsSheet(
            sortOrder = state.feedSortOrder,
            autoMarkRead = state.feedAutoMarkRead,
            onSelectSortOrder = feedActions.onSelectFeedSortOrder,
            onSetAutoMarkRead = feedActions.onSetFeedAutoMarkRead,
            onDismiss = { feedActions.onSetFeedSortSheetVisible(false) },
            hostedInSheet = true,
        )
    }

    val activeMarkReadConfirm = if (state.selectedTab == HomeTab.FEED) state.feedMarkReadConfirm else null
    EInkAnimatedBottomSheet(
        value = activeMarkReadConfirm,
        onDismiss = feedActions.onDismissMarkDirectoryScopeRead,
    ) { target ->
        FeedMarkReadConfirmSheet(
            target = target,
            onConfirm = feedActions.onConfirmMarkDirectoryScopeRead,
            onDismiss = feedActions.onDismissMarkDirectoryScopeRead,
            hostedInSheet = true,
        )
    }

    val activeFeedManageSheet = if (state.selectedTab == HomeTab.FEED) state.feedManageSheet else null
    EInkAnimatedBottomSheet(
        value = activeFeedManageSheet,
        onDismiss = feedActions.onDismissFeedManageSheet,
    ) { sheet ->
        FeedManageSheet(
            sheet = sheet,
            folders = state.feedFolders,
            capabilities = state.feedCapabilities,
            onOpenAddFeed = feedActions.onOpenAddFeedSheet,
            onOpenCreateFolder = feedActions.onOpenCreateFolderSheet,
            onUpdateSheet = feedActions.onUpdateFeedManageSheet,
            onSubmitAddFeed = feedActions.onSubmitAddFeed,
            onSubmitCreateFolder = feedActions.onSubmitCreateFolder,
            onSubmitEditFeed = feedActions.onSubmitEditFeed,
            onSubmitUnsubscribeFeed = feedActions.onSubmitUnsubscribeFeed,
            onSubmitRenameFolder = feedActions.onSubmitRenameFolder,
            onSubmitDeleteFolder = feedActions.onSubmitDeleteFolder,
            onDismiss = feedActions.onDismissFeedManageSheet,
            hostedInSheet = true,
        )
    }

    EInkAnimatedBottomSheet(
        visible = state.selectedTab == HomeTab.BOOKS && state.showBooksSortSheet && !isInsideSeriesStack,
        onDismiss = { booksActions.onSetBooksSortSheetVisible(false) },
    ) {
        BooksSortAndViewSheet(
            sortOption = state.bookSortOption,
            viewMode = state.bookViewMode,
            pinReadingFirst = state.bookPinReadingFirst,
            stackSeries = state.bookStackSeries,
            onSelectSortOption = booksActions.onSelectBookSortOption,
            onSelectViewMode = booksActions.onSelectBookViewMode,
            onSetPinReadingFirst = booksActions.onSetBookPinReadingFirst,
            onSetStackSeries = booksActions.onSetBookStackSeries,
            onDismiss = { booksActions.onSetBooksSortSheetVisible(false) },
            hostedInSheet = true,
        )
    }

    val activeDetailsBook = if (state.selectedTab == HomeTab.BOOKS) state.selectedBookForDetails else null
    var detailsOpenedFromSeriesKey by remember { mutableStateOf(seriesNavKey) }
    if (activeDetailsBook != null) {
        detailsOpenedFromSeriesKey = seriesNavKey
    }
    EInkAnimatedBottomSheet(
        value = activeDetailsBook,
        onDismiss = booksActions.onCloseBookDetails,
    ) { detailsBook ->
        val detailsSeriesKey = BookLibraryOrganizer.normalizeSeriesKey(detailsBook.seriesName)
        val detailsSeriesCount = if (detailsBook.isBook && detailsSeriesKey.isNotEmpty()) {
            seriesCountsByKey[detailsSeriesKey] ?: 0
        } else {
            0
        }
        BookDetailsSheet(
            book = detailsBook,
            isDownloading = detailsBook.id in state.activeDownloads,
            onSetStatus = booksActions.onSetBookStatus,
            onToggleFavorite = booksActions.onToggleBookFavorite,
            onOpenBook = { bookToOpen ->
                booksActions.onCloseBookDetails()
                navigationActions.onOpenDocument(bookToOpen)
            },
            onDownloadBook = booksActions.onDownloadBook,
            onRemoveDownload = booksActions.onRemoveBookDownload,
            onDismiss = booksActions.onCloseBookDetails,
            hostedInSheet = true,
            seriesBookCount = detailsSeriesCount,
            onOpenSeries = if (detailsSeriesCount >= 2 && detailsOpenedFromSeriesKey != detailsSeriesKey) {
                {
                    if (activeDetailsBook != null) {
                        booksActions.onCloseBookDetails()
                        booksActions.onOpenSeriesStack(detailsSeriesKey)
                    }
                }
            } else {
                null
            },
            xrayBookState = state.selectedBookXRayState?.takeIf { it.docId == detailsBook.id },
            xrayHasApiKey = state.xrayHasApiKey,
            onPrepareOrResumeXRay = xrayActions.onPrepareOrResumeXRay,
            onIndexFullBookXRay = xrayActions.onIndexFullBookXRay,
            onPauseXRay = xrayActions.onPauseXRay,
            onOpenXRayConfig = xrayActions.onOpenXRayConfig?.let { openCfg ->
                {
                    booksActions.onCloseBookDetails()
                    openCfg()
                }
            },
            isOnline = state.isOnline,
            isUnmeteredWifi = state.isUnmeteredWifi,
            onIndexNowOnMetered = xrayActions.onIndexNowOnMeteredXRay,
        )
    }

    val cellularDocId = state.xrayCellularConfirmDocId
    if (cellularDocId != null &&
        activeDetailsBook?.id == cellularDocId &&
        xrayActions.onConfirmXRayCellular != null &&
        xrayActions.onDismissXRayCellularConfirm != null
    ) {
        XRayCellularConfirmDialog(
            onUseCellular = { xrayActions.onConfirmXRayCellular(cellularDocId, true) },
            onQueueWifiOnly = { xrayActions.onConfirmXRayCellular(cellularDocId, false) },
            onCancel = xrayActions.onDismissXRayCellularConfirm,
            isFullBook = state.xrayCellularConfirmIsFullBook,
        )
    }
}
