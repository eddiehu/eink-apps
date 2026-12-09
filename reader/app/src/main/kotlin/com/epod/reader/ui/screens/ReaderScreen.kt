package com.epod.reader.ui.screens

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkAnimatedFullScreenModal
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.BookStatus
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.FootnoteDefinition
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.PublisherStyleOptions
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.ReaderReturnAnchor
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.ReaderDrawPaints
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.canResolveHttpViewIntent
import com.epod.reader.ui.components.findPageImageAltAt
import com.epod.reader.ui.components.findPageTapHit
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.components.tryOpenExternalUrl
import com.epod.reader.ui.components.tryShareArticleUrl
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@Composable
fun ReaderScreen(
    doc: ReaderDocumentEntity?,
    parsedDocument: ParsedDocument?,
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    formatting: ReaderFormatting,
    footerMetricMode: ReaderFooterMetricMode,
    compactBookFooterShowClock: Boolean = false,
    readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean = false,
    paginationEnabled: Boolean = false,
    isScreenInteractive: Boolean = true,
    isDownloading: Boolean,
    isLoading: Boolean,
    loadError: String?,
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    confirmAction: ConfirmAction,
    selectedLinkUrl: String? = null,
    activeFootnote: FootnoteDefinition? = null,
    activeFootnotePage: Int = 0,
    activeTableBlockIndex: Int? = null,
    activeTableTitle: String? = null,
    activeTableColPage: Int = 0,
    activeTableRowPage: Int = 0,
    activeTablePinFirstColumn: Boolean = true,
    activeImageAlt: ImageAltText? = null,
    footnoteReturnAnchor: ReaderReturnAnchor? = null,
    readerJumpSeq: Long = 0L,
    cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    supportsDualPane: Boolean = false,
    isDualPane: Boolean = false,
    onViewportMeasured: (
        widthPx: Int,
        heightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets,
    ) -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onGoToPage: (Int) -> Unit = {},
    onScrollPageChanged: (Int) -> Unit = {},
    onToggleOverlay: () -> Unit,
    onSetOverlayVisible: (Boolean) -> Unit = {},
    onBack: () -> Unit,
    onOpenToc: () -> Unit,
    onToggleFormattingSheet: () -> Unit,
    onOpenLinkActionSheet: (String) -> Unit = {},
    onDismissLinkActionSheet: () -> Unit = {},
    onOpenFootnote: (String) -> Unit = {},
    onDismissFootnote: () -> Unit = {},
    onSetFootnotePage: (Int) -> Unit = {},
    onSetFootnoteTotalPages: (Int) -> Unit = {},
    onJumpToActiveFootnote: () -> Unit = {},
    onOpenTableViewer: (Int) -> Unit = {},
    onDismissTableViewer: () -> Unit = {},
    onSetTableColPage: (Int) -> Unit = {},
    onSetTableRowPage: (Int) -> Unit = {},
    onToggleTablePinFirstColumn: () -> Unit = {},
    onSetTableViewerPageBounds: (Int, Int) -> Unit = { _, _ -> },
    onOpenImageAlt: ((ImageAltText) -> Unit)? = null,
    onDismissImageAlt: (() -> Unit)? = null,
    onReturnFromFootnoteJump: () -> Unit = {},
    onDismissFootnoteReturnAnchor: () -> Unit = {},
    onJumpToBacklink: (Int, Int) -> Unit = { _, _ -> },
    onSaveLinkToLater: (String) -> Unit = {},
    onRequestConfirmAction: (ConfirmAction?) -> Unit,
    onConfirmPendingAction: () -> Unit,
    onCancelConfirmAction: () -> Unit,
    onSaveFeedToLater: () -> Unit = {},
    onMarkFeedUnseen: () -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    onSetBookStatus: (BookStatus) -> Unit = {},
    onRetryLoad: () -> Unit,
    readingFontSelection: EInkFontSelection = EInkFontSelection(
        fontId = formatting.fontId,
        weight = formatting.fontWeight,
    ),
    userFonts: List<EInkFontFamily> = emptyList(),
    readingTabDisplayName: String = "Feed",
    onSetReadingFontSelection: (EInkFontSelection) -> Unit = {},
    onSetFontSizeSp: (Int) -> Unit,
    onSetLineHeightMultiplier: (Float) -> Unit,
    onSetHorizontalMarginDp: (Int) -> Unit,
    onSetVerticalMarginDp: (Int) -> Unit,
    onSetJustified: (Boolean) -> Unit,
    onSetDualPane: (Boolean) -> Unit = {},
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetPaginationEnabled: (Boolean) -> Unit = {},
    hasBookStyleOverride: Boolean = false,
    onSetPublisherStyles: (PublisherStyleOptions) -> Unit = {},
    onResetPublisherStyles: () -> Unit = {},
    onCycleFooterMetricMode: () -> Unit,
    onToggleCompactBookFooterShowClock: () -> Unit = {},
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File? = { _, _, _ -> null },
    showFetchFullArticle: Boolean = false,
    isFetchingFullArticle: Boolean = false,
    onFetchFullArticle: () -> Unit = {},
    toastMessage: String? = null,
    onDismissToast: () -> Unit = {},
    onTopBarVisibleChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    overlayTopInset: Dp = 0.dp,
    statusClockBatteryLabelOverride: String? = null,
) {
    val colors = EInkTheme.colors
    val context = LocalContext.current
    val density = LocalDensity.current
    val readingFontScale = EInkTheme.systemFontScale
    val isLifecycleResumed = rememberIsLifecycleResumed()
    val shouldPlayAnimation = nonEInkMode && isLifecycleResumed && isScreenInteractive
    val statusClockBatteryLabel = statusClockBatteryLabelOverride ?: rememberReaderStatusClockBatteryLabel(
        isLifecycleResumed = isLifecycleResumed,
        isScreenInteractive = isScreenInteractive,
        docId = doc?.id,
        pageIndex = currentPage,
        jumpSeq = readerJumpSeq,
        compactBookFooterShowClock = compactBookFooterShowClock,
    )
    val isPaginated = !nonEInkMode || paginationEnabled
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val effectiveCutoutInsets = if (isKompaktPreview) DisplayCutoutInsets.ZERO else cutoutInsets
    val symHorizontalCutoutDp = with(density) {
        maxOf(effectiveCutoutInsets.leftPx, effectiveCutoutInsets.rightPx)
            .coerceAtLeast(0)
            .toDp()
    }
    val canOpenExternalUrls = remember(context, isLifecycleResumed) { canResolveHttpViewIntent(context) }
    val shareableArticleUrl = remember(doc?.isBook, doc?.sourceUrl) {
        resolveShareableArticleUrl(doc = doc)
    }
    val showFinalFetchFullArticle = showFetchFullArticle && doc != null && !doc.isBook
    val linkHorizontalSlopPx = with(density) { 8.dp.toPx() }
    val linkVerticalSlopPx = with(density) { 4.dp.toPx() }
    val footnoteHorizontalSlopPx = with(density) { 14.dp.toPx() }
    val footnoteVerticalSlopPx = with(density) { 8.dp.toPx() }
    val currentPageData = paginatedDocument?.pages?.getOrNull(
        currentPage.coerceIn(0, (paginatedDocument.pageCount - 1).coerceAtLeast(0)),
    )
    val effectiveDualPane = isPaginated && (paginatedDocument?.layoutMetrics?.dualPane ?: isDualPane)
    val statusStripPage = resolveStatusStripPageIndex(
        currentPage = currentPage,
        pageCount = paginatedDocument?.pageCount ?: 0,
        dualPane = effectiveDualPane,
    )

    var isFormattingSheetMounted by remember { mutableStateOf(showFormattingSheet) }
    var isFootnoteSheetMounted by remember { mutableStateOf(activeFootnote != null) }
    var isTableModalMounted by remember { mutableStateOf(activeTableBlockIndex != null) }
    var canSwipeDismissFormatting by remember { mutableStateOf(true) }
    if (showFormattingSheet) isFormattingSheetMounted = true
    if (activeFootnote != null) isFootnoteSheetMounted = true
    if (activeTableBlockIndex != null) isTableModalMounted = true

    val pickerState = rememberEInkPickerState()
    var localActiveImageAlt by remember(doc?.id) { mutableStateOf<ImageAltText?>(null) }
    val effectiveActiveImageAlt = if (onOpenImageAlt != null) activeImageAlt else localActiveImageAlt
    val latestActiveImageAlt by rememberUpdatedState(effectiveActiveImageAlt)
    val latestOnOpenImageAlt by rememberUpdatedState(onOpenImageAlt)
    val latestOnDismissImageAlt by rememberUpdatedState(onDismissImageAlt)
    val openImageAltHandler: (ImageAltText) -> Unit = { alt ->
        val callback = latestOnOpenImageAlt
        if (callback != null) {
            callback(alt)
        } else {
            localActiveImageAlt = alt
        }
    }
    val dismissImageAltHandler: () -> Unit = {
        val callback = latestOnDismissImageAlt
        if (callback != null) {
            callback()
        } else {
            localActiveImageAlt = null
        }
    }
    LaunchedEffect(showOverlay) {
        if (!showOverlay) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(showFormattingSheet) {
        pickerState.dismiss()
    }
    LaunchedEffect(selectedLinkUrl) {
        pickerState.dismiss()
    }
    LaunchedEffect(activeFootnote?.id) {
        pickerState.dismiss()
    }
    LaunchedEffect(activeTableBlockIndex) {
        pickerState.dismiss()
    }
    LaunchedEffect(effectiveActiveImageAlt) {
        if (effectiveActiveImageAlt != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(
        currentPage,
        readerJumpSeq,
        showOverlay,
        showFormattingSheet,
        selectedLinkUrl,
        activeFootnote?.id,
        activeTableBlockIndex,
    ) {
        if (latestOnOpenImageAlt == null) {
            localActiveImageAlt = null
        }
    }

    val activeContinuousPaginated = if (
        !isDownloading &&
        loadError == null &&
        !isLoading &&
        paginatedDocument != null &&
        currentPageData != null &&
        !isPaginated
    ) {
        paginatedDocument
    } else {
        null
    }
    val bodyTextSizePx = (formatting.fontSizeSp * readingFontScale * density.density)
        .coerceAtLeast(10f)
    val paragraphGapPx = (bodyTextSizePx * 0.85f).roundToInt().coerceAtLeast(8)
    val userVerticalMarginPx = with(density) { formatting.verticalMarginDp.dp.roundToPx() }
        .coerceAtLeast(0)
    val page0FirstSliceYPx = remember(activeContinuousPaginated) {
        activeContinuousPaginated?.pages?.firstOrNull()?.items?.minOfOrNull { it.yPx }
    }
    val continuousPageMetrics = remember(
        activeContinuousPaginated,
        paragraphGapPx,
        userVerticalMarginPx,
    ) {
        if (activeContinuousPaginated == null) {
            emptyList()
        } else {
            val page0CutoutTrimPx = computeContinuousScrollPage0CutoutTrimPx(
                outerVerticalMarginPx = activeContinuousPaginated.layoutMetrics.outerVerticalMarginPx,
                userVerticalMarginPx = userVerticalMarginPx,
                firstSliceYPx = page0FirstSliceYPx,
            )
            computeContinuousScrollPageMetrics(
                pages = activeContinuousPaginated.pages,
                outerVerticalMarginPx = activeContinuousPaginated.layoutMetrics.outerVerticalMarginPx,
                paragraphGapPx = paragraphGapPx,
                effectiveScrollTopCutoutPx = page0CutoutTrimPx,
            )
        }
    }
    val continuousPageItemHeightsPx = remember(continuousPageMetrics) {
        IntArray(continuousPageMetrics.size) { index ->
            continuousPageMetrics[index].totalItemHeightPx
        }
    }
    val continuousListState: LazyListState? = if (activeContinuousPaginated != null) {
        val initialContinuousPageIndex = currentPage.coerceIn(
            0,
            (activeContinuousPaginated.pageCount - 1).coerceAtLeast(0),
        )
        key(activeContinuousPaginated.docId, activeContinuousPaginated.contentStamp, isPaginated) {
            rememberLazyListState(initialFirstVisibleItemIndex = initialContinuousPageIndex)
        }
    } else {
        null
    }
    val fallbackProgressFraction = resolveReaderBottomProgressFraction(
        doc = doc,
        paginatedDocument = paginatedDocument,
        statusStripPage = statusStripPage,
        dualPane = effectiveDualPane,
    )
    val latestFallbackProgressFraction by rememberUpdatedState(fallbackProgressFraction)
    val continuousProgressProvider: (() -> Float)? = remember(
        activeContinuousPaginated,
        continuousListState,
        continuousPageItemHeightsPx,
    ) {
        if (activeContinuousPaginated == null || continuousListState == null) {
            null
        } else {
            {
                val layoutInfo = continuousListState.layoutInfo
                val viewportHeightPx = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset)
                    .coerceAtLeast(0)
                if (layoutInfo.totalItemsCount <= 0 || viewportHeightPx <= 0) {
                    latestFallbackProgressFraction
                } else {
                    computeContinuousScrollProgressFraction(
                        pageItemHeightsPx = continuousPageItemHeightsPx,
                        firstVisibleItemIndex = continuousListState.firstVisibleItemIndex,
                        firstVisibleItemScrollOffsetPx = continuousListState.firstVisibleItemScrollOffset,
                        viewportHeightPx = viewportHeightPx,
                        canScrollForward = continuousListState.canScrollForward,
                        canScrollBackward = continuousListState.canScrollBackward,
                        beforeContentPaddingPx = layoutInfo.beforeContentPadding,
                    )
                }
            }
        }
    }

    val isTonal = EInkTheme.style.isTonal
    val isContinuousReader = !isPaginated && loadError == null
    val isContinuousContentLoaded = activeContinuousPaginated != null
    val enableScrollOverlayChrome = !isPaginated && activeContinuousPaginated != null
    val continuousCanScroll = remember(continuousListState) {
        derivedStateOf {
            continuousListState != null &&
                (continuousListState.canScrollForward || continuousListState.canScrollBackward)
        }
    }.value
    val page0TopMarginPx = ((page0FirstSliceYPx ?: userVerticalMarginPx) -
        (continuousPageMetrics.firstOrNull()?.trimTopPx ?: 0)).coerceAtLeast(0)
    val latestCurrentPageForTopHeader by rememberUpdatedState(currentPage)
    val isTopHeaderDocked = remember(
        isContinuousReader,
        continuousListState,
    ) {
        derivedStateOf {
            val layoutInfo = continuousListState?.layoutInfo
            val firstVisible = layoutInfo?.visibleItemsInfo?.firstOrNull()
            isContinuousReaderTopHeaderDocked(
                enableScrollOverlayChrome = isContinuousReader,
                firstVisibleItemIndex = firstVisible?.index,
                firstVisibleItemOffsetPx = firstVisible?.offset ?: 0,
                beforeContentPaddingPx = layoutInfo?.beforeContentPadding ?: 0,
                fallbackCurrentPage = latestCurrentPageForTopHeader,
            )
        }
    }.value
    val lockOverlayExpanded = showFormattingSheet ||
        confirmAction != ConfirmAction.NONE ||
        pickerState.activePicker != null
    val forceElevatedTopBarSurface = lockOverlayExpanded
    val showTopBarDivider = remember(
        isContinuousReader,
        isContinuousContentLoaded,
        continuousListState,
        page0TopMarginPx,
        forceElevatedTopBarSurface,
    ) {
        derivedStateOf {
            shouldShowContinuousTopBarDivider(
                enableScrollOverlayChrome = isContinuousReader,
                firstVisibleItemIndex = continuousListState?.firstVisibleItemIndex ?: 0,
                firstVisibleItemScrollOffsetPx = continuousListState?.firstVisibleItemScrollOffset ?: 0,
                page0TopMarginPx = page0TopMarginPx,
                isContentLoaded = isContinuousContentLoaded,
                forceElevatedSurface = forceElevatedTopBarSurface,
            )
        }
    }.value
    val showTopBar = shouldShowReaderTopBar(
        showOverlay = showOverlay,
        isTopHeaderDocked = isTopHeaderDocked,
        lockOverlayExpanded = lockOverlayExpanded,
    )
    val latestOnSetOverlayVisible by rememberUpdatedState(onSetOverlayVisible)
    val latestOnTopBarVisibleChanged by rememberUpdatedState(onTopBarVisibleChanged)
    val latestIsTopHeaderDockedForCollapse by rememberUpdatedState(isTopHeaderDocked)
    val latestShowOverlayForCollapse by rememberUpdatedState(showOverlay)
    val latestLockOverlayExpandedForCollapse by rememberUpdatedState(lockOverlayExpanded)
    val barCollapseState = rememberEInkScrollBarCollapseState(
        enabled = true,
        lockExpanded = lockOverlayExpanded,
        canScroll = if (enableScrollOverlayChrome) continuousCanScroll else false,
        isNearTop = { false },
        resetKey = listOf(doc?.id, isPaginated),
        initialCollapsed = !showOverlay,
        expandWhenCannotScroll = false,
        allowBoundaryOverscroll = enableScrollOverlayChrome && !isTopHeaderDocked,
        onScrollCollapseTargetChanged = { collapsed ->
            if (shouldPropagateReaderScrollOverlayChange(
                    collapsed = collapsed,
                    isTopHeaderDocked = latestIsTopHeaderDockedForCollapse,
                    showOverlay = latestShowOverlayForCollapse,
                    lockOverlayExpanded = latestLockOverlayExpandedForCollapse,
                )
            ) {
                latestOnSetOverlayVisible(!collapsed)
            }
        },
    )
    val topBarCollapseState = rememberEInkScrollBarCollapseState(
        enabled = true,
        lockExpanded = false,
        canScroll = false,
        isNearTop = { false },
        resetKey = listOf(doc?.id, isPaginated),
        initialCollapsed = !showTopBar,
        expandWhenCannotScroll = false,
        allowBoundaryOverscroll = false,
    )
    LaunchedEffect(showTopBar) {
        if (!showTopBar) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(isTopHeaderDocked, lockOverlayExpanded, showOverlay) {
        if (isTopHeaderDocked && showOverlay && !lockOverlayExpanded) {
            latestOnSetOverlayVisible(false)
        }
    }
    LaunchedEffect(showOverlay, isTonal) {
        if (showOverlay) {
            if (isTonal) barCollapseState.expand() else barCollapseState.snapExpanded()
        } else {
            if (isTonal) barCollapseState.collapse() else barCollapseState.snapCollapsed()
        }
    }
    LaunchedEffect(showTopBar, isTonal) {
        if (showTopBar) {
            if (isTonal) topBarCollapseState.expand() else topBarCollapseState.snapExpanded()
        } else {
            if (isTonal) topBarCollapseState.collapse() else topBarCollapseState.snapCollapsed()
        }
    }
    LaunchedEffect(showTopBar) {
        latestOnTopBarVisibleChanged(showTopBar)
    }
    DisposableEffect(Unit) {
        onDispose {
            latestOnTopBarVisibleChanged(false)
        }
    }

    EInkPickerHost(
        pickerState = pickerState,
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            @OptIn(ExperimentalComposeUiApi::class)
            EInkCollapsibleChromeLayout(
                overlayBars = true,
                collapseFraction = {
                    if (isTonal) topBarCollapseState.collapseFraction else if (showTopBar) 0f else 1f
                },
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background)
                    .then(
                        if (activeTableBlockIndex != null) {
                            Modifier.semantics { invisibleToUser() }
                        } else {
                            Modifier
                        },
                    )
                    .then(
                        if (enableScrollOverlayChrome) {
                            Modifier.nestedScroll(barCollapseState.nestedScrollConnection)
                        } else {
                            Modifier
                        },
                    ),
                topBar = {
                    val effectiveOverlayTopInset = if (isKompaktPreview) 0.dp else overlayTopInset
                    val topBarBg = if (showTopBarDivider) colors.surface else colors.background
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(topBarBg),
                    ) {
                        if (effectiveOverlayTopInset > 0.dp) {
                            Spacer(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(effectiveOverlayTopInset),
                            )
                        }
                        ReaderTopOverlayBar(
                            doc = doc,
                            hasToc = doc?.isBook == true && !parsedDocument?.toc.isNullOrEmpty(),
                            showFormattingSheet = showFormattingSheet,
                            confirmAction = confirmAction,
                            horizontalCutoutInset = symHorizontalCutoutDp,
                            showBottomDivider = showTopBarDivider,
                            onBack = onBack,
                            onOpenToc = onOpenToc,
                            onToggleFormatting = onToggleFormattingSheet,
                            onRequestConfirm = {
                                if (!showOverlay) {
                                    onSetOverlayVisible(true)
                                }
                                onRequestConfirmAction(null)
                            },
                            onConfirm = onConfirmPendingAction,
                            onCancel = onCancelConfirmAction,
                            onSaveFeedToLater = onSaveFeedToLater,
                            onMarkFeedUnseen = onMarkFeedUnseen,
                            onToggleFavorite = onToggleFavorite,
                            onOpenBookStatusPicker = {
                                if (!showOverlay) {
                                    onSetOverlayVisible(true)
                                }
                            },
                            onSetBookStatus = onSetBookStatus,
                            onShare = shareableArticleUrl?.let { url ->
                                {
                                    tryShareArticleUrl(
                                        context = context,
                                        title = doc?.title.orEmpty(),
                                        rawUrl = url,
                                    )
                                }
                            },
                        )
                    }
                },
            ) { chromePadding, _ ->
                Box(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(colors.background),
                    ) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(colors.background),
            ) {
                val viewportWidthPx = constraints.maxWidth
                val viewportHeightPx = constraints.maxHeight
                val footerReservePx = with(density) {
                    resolveFinalPageFooterReserveDp(showFinalFetchFullArticle).dp.roundToPx()
                }

                LaunchedEffect(
                    parsedDocument,
                    viewportWidthPx,
                    viewportHeightPx,
                    formatting,
                    effectiveCutoutInsets,
                    isPaginated,
                    isDualPane,
                    density.density,
                    readingFontScale,
                    footerReservePx,
                ) {
                    if (parsedDocument != null && viewportWidthPx > 0 && viewportHeightPx > 0) {
                        onViewportMeasured(
                            viewportWidthPx,
                            viewportHeightPx,
                            density.density,
                            readingFontScale * density.density,
                            footerReservePx,
                            effectiveCutoutInsets,
                        )
                    }
                }

                when {
                    isDownloading -> {
                        ReaderStatusBox(
                            title = doc?.title.orEmpty(),
                            message = "Downloading…",
                        )
                    }

                    loadError != null -> {
                        ReaderErrorBox(
                            message = loadError,
                            onRetry = onRetryLoad,
                            onBack = onBack,
                        )
                    }

                    isLoading || paginatedDocument == null || currentPageData == null -> {
                        ReaderStatusBox(
                            title = doc?.title.orEmpty(),
                            message = "Formatting pages…",
                        )
                    }

                    isPaginated -> {
                        val metrics = paginatedDocument.layoutMetrics
                        val isSpreadMode = metrics.dualPane
                        val animationsEnabled = LocalEInkAnimationsEnabled.current
                        val latestOnGoToPage by rememberUpdatedState(onGoToPage)
                        val paints = rememberReaderDrawPaints(
                            inkArgb = colors.ink.toArgb(),
                            secondaryInkArgb = colors.inkSecondary.toArgb(),
                            accentArgb = colors.accent.toArgb(),
                            formatting = formatting,
                        )

                        if (animationsEnabled) {
                            val spreadCount = computePaginatedSpreadCount(
                                pageCount = paginatedDocument.pageCount,
                                isSpreadMode = isSpreadMode,
                            ).coerceAtLeast(1)
                            val targetSpread = resolvePaginatedSpreadIndex(
                                pageIndex = currentPage,
                                pageCount = paginatedDocument.pageCount,
                                isSpreadMode = isSpreadMode,
                            )
                            val latestSpreadCount by rememberUpdatedState(spreadCount)
                            val latestPageCount by rememberUpdatedState(paginatedDocument.pageCount)
                            val latestIsSpreadMode by rememberUpdatedState(isSpreadMode)
                            val latestPaginatedDoc by rememberUpdatedState(paginatedDocument)
                            val latestReaderJumpSeq by rememberUpdatedState(readerJumpSeq)
                            val userScrollEnabled = !(
                                showOverlay ||
                                    showFormattingSheet ||
                                    activeFootnote != null ||
                                    activeTableBlockIndex != null ||
                                    selectedLinkUrl != null ||
                                    effectiveActiveImageAlt != null
                                )

                            key(paginatedDocument.docId, paginatedDocument.contentStamp, isSpreadMode) {
                                val pagerState = rememberPagerState(
                                    initialPage = targetSpread,
                                    pageCount = { latestSpreadCount },
                                )
                                val coroutineScope = rememberCoroutineScope()
                                var lastSyncedSpread by remember { mutableIntStateOf(targetSpread) }
                                var lastHandledJumpSeq by remember { mutableLongStateOf(readerJumpSeq) }
                                var lastPaginatedDoc by remember { mutableStateOf(paginatedDocument) }

                                LaunchedEffect(pagerState) {
                                    snapshotFlow { pagerState.settledPage to pagerState.isScrollInProgress }
                                        .distinctUntilChanged()
                                        .collect { (settledSpread, isScrolling) ->
                                            if (
                                                !isScrolling &&
                                                latestPaginatedDoc === lastPaginatedDoc &&
                                                latestReaderJumpSeq == lastHandledJumpSeq &&
                                                settledSpread != lastSyncedSpread
                                            ) {
                                                lastSyncedSpread = settledSpread
                                                val targetPage = resolvePageIndexForSpread(
                                                    spreadIndex = settledSpread,
                                                    pageCount = latestPageCount,
                                                    isSpreadMode = latestIsSpreadMode,
                                                )
                                                latestOnGoToPage(targetPage)
                                            }
                                        }
                                }
                                LaunchedEffect(targetSpread, readerJumpSeq, paginatedDocument) {
                                    val repaginated = paginatedDocument !== lastPaginatedDoc
                                    val action = resolvePaginatedPagerSyncAction(
                                        targetSpread = targetSpread,
                                        currentPagerSpread = pagerState.currentPage,
                                        lastSyncedSpread = lastSyncedSpread,
                                        readerJumpSeq = readerJumpSeq,
                                        lastHandledJumpSeq = lastHandledJumpSeq,
                                        isScrollInProgress = pagerState.isScrollInProgress,
                                        repaginated = repaginated,
                                    )
                                    lastHandledJumpSeq = readerJumpSeq
                                    lastPaginatedDoc = paginatedDocument
                                    when (action) {
                                        PaginatedPagerSyncAction.SNAP_TO_TARGET -> {
                                            lastSyncedSpread = targetSpread
                                            pagerState.scrollToPage(targetSpread)
                                        }
                                        PaginatedPagerSyncAction.ANIMATE_TO_TARGET -> {
                                            lastSyncedSpread = targetSpread
                                            pagerState.animateScrollToPage(targetSpread)
                                        }
                                        PaginatedPagerSyncAction.NONE -> {
                                            lastSyncedSpread = targetSpread
                                        }
                                    }
                                }

                                val visibleSpread = pagerState.currentPage.coerceIn(0, spreadCount - 1)
                                val visibleSpreadStart = resolvePageIndexForSpread(
                                    spreadIndex = visibleSpread,
                                    pageCount = paginatedDocument.pageCount,
                                    isSpreadMode = isSpreadMode,
                                )
                                val visibleLeftPage = paginatedDocument.pages[visibleSpreadStart]
                                val visibleRightPage = if (isSpreadMode) {
                                    paginatedDocument.pages.getOrNull(visibleSpreadStart + 1)
                                } else {
                                    null
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .then(
                                            paginatedReaderInputModifier(
                                                context = context,
                                                density = density,
                                                tapKey = pagerState,
                                                metrics = metrics,
                                                leftPage = visibleLeftPage,
                                                rightPage = visibleRightPage,
                                                showOverlay = showOverlay,
                                                showFormattingSheet = showFormattingSheet,
                                                nonEInkMode = nonEInkMode,
                                                canOpenExternalUrls = canOpenExternalUrls,
                                                selectedLinkUrl = selectedLinkUrl,
                                                activeFootnote = activeFootnote,
                                                activeTableBlockIndex = activeTableBlockIndex,
                                                activeImageAlt = effectiveActiveImageAlt,
                                                linkHorizontalSlopPx = linkHorizontalSlopPx,
                                                linkVerticalSlopPx = linkVerticalSlopPx,
                                                footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                                                footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                                                enableDiscreteHorizontalSwipe = false,
                                                onPrevPage = onPrevPage,
                                                onNextPage = onNextPage,
                                                onTapPrevPage = {
                                                    val prevSpread = (pagerState.targetPage - 1).coerceAtLeast(0)
                                                    if (prevSpread != pagerState.targetPage) {
                                                        coroutineScope.launch {
                                                            pagerState.animateScrollToPage(prevSpread)
                                                        }
                                                    }
                                                },
                                                onTapNextPage = {
                                                    val maxSpread = (latestSpreadCount - 1).coerceAtLeast(0)
                                                    val nextSpread = (pagerState.targetPage + 1).coerceAtMost(maxSpread)
                                                    if (nextSpread != pagerState.targetPage) {
                                                        coroutineScope.launch {
                                                            pagerState.animateScrollToPage(nextSpread)
                                                        }
                                                    }
                                                },
                                                onToggleOverlay = onToggleOverlay,
                                                onOpenLinkActionSheet = onOpenLinkActionSheet,
                                                onDismissLinkActionSheet = onDismissLinkActionSheet,
                                                onOpenFootnote = onOpenFootnote,
                                                onDismissFootnote = onDismissFootnote,
                                                onJumpToBacklink = onJumpToBacklink,
                                                onOpenTableViewer = onOpenTableViewer,
                                                onDismissTableViewer = onDismissTableViewer,
                                                onOpenImageAlt = openImageAltHandler,
                                                onDismissImageAlt = dismissImageAltHandler,
                                            ),
                                        ),
                                ) {
                                    HorizontalPager(
                                        state = pagerState,
                                        beyondViewportPageCount = 1,
                                        userScrollEnabled = userScrollEnabled,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .testTag("reader_paginated_pager"),
                                    ) { spreadIdx ->
                                        val pageSpreadStart = resolvePageIndexForSpread(
                                            spreadIndex = spreadIdx,
                                            pageCount = paginatedDocument.pageCount,
                                            isSpreadMode = isSpreadMode,
                                        )
                                        val pageLeft = paginatedDocument.pages[pageSpreadStart]
                                        val pageRight = if (isSpreadMode) {
                                            paginatedDocument.pages.getOrNull(pageSpreadStart + 1)
                                        } else {
                                            null
                                        }
                                        ReaderPaginatedSpreadContent(
                                            isSpreadMode = isSpreadMode,
                                            metrics = metrics,
                                            leftPage = pageLeft,
                                            rightPage = pageRight,
                                            doc = doc,
                                            nonEInkMode = nonEInkMode,
                                            shouldPlayAnimation = shouldPlayAnimation,
                                            canOpenExternalUrls = canOpenExternalUrls,
                                            paints = paints,
                                            peekInlineImageBitmap = peekInlineImageBitmap,
                                            loadInlineImageBitmap = loadInlineImageBitmap,
                                            loadAnimatedMediaFile = loadAnimatedMediaFile,
                                            onConfirmPendingAction = onConfirmPendingAction,
                                            onMarkFeedUnseen = onMarkFeedUnseen,
                                            onToggleFavorite = onToggleFavorite,
                                            showFinalFetchFullArticle = showFinalFetchFullArticle,
                                            isFetchingFullArticle = isFetchingFullArticle,
                                            onFetchFullArticle = onFetchFullArticle,
                                            symHorizontalCutoutDp = symHorizontalCutoutDp,
                                        )
                                    }
                                }
                            }
                        } else {
                            val spreadStart = if (isSpreadMode) {
                                (currentPage - (currentPage % 2))
                                    .coerceIn(0, (paginatedDocument.pageCount - 1).coerceAtLeast(0))
                            } else {
                                currentPage.coerceIn(0, (paginatedDocument.pageCount - 1).coerceAtLeast(0))
                            }
                            val leftPage = paginatedDocument.pages[spreadStart]
                            val rightPage = if (isSpreadMode) {
                                paginatedDocument.pages.getOrNull(spreadStart + 1)
                            } else {
                                null
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .then(
                                        paginatedReaderInputModifier(
                                            context = context,
                                            density = density,
                                            tapKey = Unit,
                                            metrics = metrics,
                                            leftPage = leftPage,
                                            rightPage = rightPage,
                                            showOverlay = showOverlay,
                                            showFormattingSheet = showFormattingSheet,
                                            nonEInkMode = nonEInkMode,
                                            canOpenExternalUrls = canOpenExternalUrls,
                                            selectedLinkUrl = selectedLinkUrl,
                                            activeFootnote = activeFootnote,
                                            activeTableBlockIndex = activeTableBlockIndex,
                                            activeImageAlt = effectiveActiveImageAlt,
                                            linkHorizontalSlopPx = linkHorizontalSlopPx,
                                            linkVerticalSlopPx = linkVerticalSlopPx,
                                            footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                                            footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                                            enableDiscreteHorizontalSwipe = true,
                                            onPrevPage = onPrevPage,
                                            onNextPage = onNextPage,
                                            onTapPrevPage = onPrevPage,
                                            onTapNextPage = onNextPage,
                                            onToggleOverlay = onToggleOverlay,
                                            onOpenLinkActionSheet = onOpenLinkActionSheet,
                                            onDismissLinkActionSheet = onDismissLinkActionSheet,
                                            onOpenFootnote = onOpenFootnote,
                                            onDismissFootnote = onDismissFootnote,
                                            onJumpToBacklink = onJumpToBacklink,
                                            onOpenTableViewer = onOpenTableViewer,
                                            onDismissTableViewer = onDismissTableViewer,
                                            onOpenImageAlt = openImageAltHandler,
                                            onDismissImageAlt = dismissImageAltHandler,
                                        ),
                                    ),
                            ) {
                                ReaderPaginatedSpreadContent(
                                    isSpreadMode = isSpreadMode,
                                    metrics = metrics,
                                    leftPage = leftPage,
                                    rightPage = rightPage,
                                    doc = doc,
                                    nonEInkMode = nonEInkMode,
                                    shouldPlayAnimation = shouldPlayAnimation,
                                    canOpenExternalUrls = canOpenExternalUrls,
                                    paints = paints,
                                    peekInlineImageBitmap = peekInlineImageBitmap,
                                    loadInlineImageBitmap = loadInlineImageBitmap,
                                    loadAnimatedMediaFile = loadAnimatedMediaFile,
                                    onConfirmPendingAction = onConfirmPendingAction,
                                    onMarkFeedUnseen = onMarkFeedUnseen,
                                    onToggleFavorite = onToggleFavorite,
                                    showFinalFetchFullArticle = showFinalFetchFullArticle,
                                    isFetchingFullArticle = isFetchingFullArticle,
                                    onFetchFullArticle = onFetchFullArticle,
                                    symHorizontalCutoutDp = symHorizontalCutoutDp,
                                )
                            }
                        }
                    }

                    else -> {
                        val activePaginated = checkNotNull(activeContinuousPaginated)
                        val listState = checkNotNull(continuousListState)
                        var activeScrollAnchor by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableStateOf<ContinuousScrollAnchor?>(null)
                        }
                        var suppressAnchorCapture by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableStateOf(false)
                        }
                        var hasUserScrolledSinceRestore by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableStateOf(false)
                        }
                        var lastReportedScrollPage by remember(activePaginated, isPaginated) {
                            mutableIntStateOf(-1)
                        }
                        var lastHandledJumpSeq by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
                            mutableLongStateOf(readerJumpSeq)
                        }
                        val latestCurrentPage by rememberUpdatedState(currentPage)
                        val latestParsedDocument by rememberUpdatedState(parsedDocument)
                        val latestContinuousPageMetrics by rememberUpdatedState(continuousPageMetrics)
                        val latestReaderJumpSeq by rememberUpdatedState(readerJumpSeq)
                        val latestOnScrollPageChanged by rememberUpdatedState(onScrollPageChanged)
                        val latestShowOverlay by rememberUpdatedState(showOverlay)
                        val latestShowFormattingSheet by rememberUpdatedState(showFormattingSheet)
                        val latestSelectedLinkUrl by rememberUpdatedState(selectedLinkUrl)
                        val latestActiveFootnote by rememberUpdatedState(activeFootnote)
                        val latestActiveTableBlockIndex by rememberUpdatedState(activeTableBlockIndex)
                        val latestIsTopHeaderDocked by rememberUpdatedState(isTopHeaderDocked)
                        val latestLockOverlayExpanded by rememberUpdatedState(lockOverlayExpanded)
                        val latestNonEInkMode by rememberUpdatedState(nonEInkMode)
                        val latestCanOpenExternalUrls by rememberUpdatedState(canOpenExternalUrls)
                        val latestOnToggleOverlay by rememberUpdatedState(onToggleOverlay)
                        val toggleOverlayUnlessDockedCollapsed = {
                            if (!latestIsTopHeaderDocked || latestShowOverlay || latestLockOverlayExpanded) {
                                latestOnToggleOverlay()
                            }
                        }
                        val latestOnOpenLinkActionSheet by rememberUpdatedState(onOpenLinkActionSheet)
                        val latestOnOpenFootnote by rememberUpdatedState(onOpenFootnote)
                        val latestOnJumpToBacklink by rememberUpdatedState(onJumpToBacklink)
                        val latestOnOpenTableViewer by rememberUpdatedState(onOpenTableViewer)
                        val wideTableScrollOffsets = remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                        ) {
                            mutableStateMapOf<Int, Int>()
                        }
                        val paints = rememberReaderDrawPaints(
                            inkArgb = colors.ink.toArgb(),
                            secondaryInkArgb = colors.inkSecondary.toArgb(),
                            accentArgb = colors.accent.toArgb(),
                            formatting = formatting,
                        )
                        val scrollBottomPadDp = maxOf(
                            16.dp,
                            with(density) { activePaginated.layoutMetrics.outerBottomMarginPx.toDp() },
                        )
                        val scrollHorizPadDp = maxOf(
                            12.dp,
                            with(density) { activePaginated.layoutMetrics.outerHorizontalMarginPx.toDp() },
                            symHorizontalCutoutDp,
                        )

                        LaunchedEffect(activePaginated, isPaginated) {
                            val maxIdx = (activePaginated.pageCount - 1).coerceAtLeast(0)
                            if (latestReaderJumpSeq != lastHandledJumpSeq) {
                                activeScrollAnchor = null
                                lastHandledJumpSeq = latestReaderJumpSeq
                            }
                            lastReportedScrollPage = latestCurrentPage.coerceIn(0, maxIdx)
                            val anchor = activeScrollAnchor
                            val parsed = latestParsedDocument
                            val target = if (anchor != null && parsed != null) {
                                resolveContinuousScrollTarget(
                                    parsed = parsed,
                                    paginated = activePaginated,
                                    pageMetrics = latestContinuousPageMetrics,
                                    anchor = anchor,
                                )
                            } else {
                                ContinuousScrollTarget(
                                    pageIndex = latestCurrentPage.coerceIn(0, maxIdx),
                                    scrollOffsetPx = 0,
                                )
                            }
                            if (listState.firstVisibleItemIndex != target.pageIndex ||
                                listState.firstVisibleItemScrollOffset != target.scrollOffsetPx
                            ) {
                                listState.scrollToItem(target.pageIndex, target.scrollOffsetPx)
                            }
                            hasUserScrolledSinceRestore = false
                            snapshotFlow {
                                val visiblePage = computeVisibleReaderPageIndex(
                                    visibleItems = listState.layoutInfo.visibleItemsInfo.map {
                                        VisiblePageItemBounds(index = it.index, offset = it.offset, size = it.size)
                                    },
                                    viewportStartOffset = listState.layoutInfo.viewportStartOffset,
                                    viewportEndOffset = listState.layoutInfo.viewportEndOffset,
                                    canScrollForward = listState.canScrollForward,
                                    pageCount = activePaginated.pageCount,
                                )
                                Triple(
                                    listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset,
                                    listState.isScrollInProgress,
                                    visiblePage,
                                )
                            }
                                .distinctUntilChanged()
                                .collect { (scrollPos, isScrolling, visiblePage) ->
                                    if (isScrolling && !suppressAnchorCapture) {
                                        hasUserScrolledSinceRestore = true
                                    }
                                    if (hasUserScrolledSinceRestore && !suppressAnchorCapture) {
                                        latestParsedDocument?.let { curParsed ->
                                            activeScrollAnchor = captureContinuousScrollAnchor(
                                                parsed = curParsed,
                                                paginated = activePaginated,
                                                pageMetrics = latestContinuousPageMetrics,
                                                firstVisibleItemIndex = scrollPos.first,
                                                firstVisibleItemScrollOffsetPx = scrollPos.second,
                                            )
                                        }
                                    }
                                    if (visiblePage != null && visiblePage != latestCurrentPage) {
                                        lastReportedScrollPage = visiblePage
                                        latestOnScrollPageChanged(visiblePage)
                                    }
                                }
                        }

                        LaunchedEffect(currentPage, readerJumpSeq, activePaginated, isPaginated) {
                            val maxIdx = (activePaginated.pageCount - 1).coerceAtLeast(0)
                            val target = currentPage.coerceIn(0, maxIdx)
                            val jumpTriggered = readerJumpSeq != lastHandledJumpSeq
                            if ((target != lastReportedScrollPage || jumpTriggered) &&
                                (!listState.isScrollInProgress || jumpTriggered)
                            ) {
                                activeScrollAnchor = null
                                hasUserScrolledSinceRestore = false
                                lastReportedScrollPage = target
                                lastHandledJumpSeq = readerJumpSeq
                                suppressAnchorCapture = true
                                try {
                                    listState.scrollToItem(target)
                                } finally {
                                    suppressAnchorCapture = false
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(Unit) {
                                    detectTapGestures {
                                        if (latestActiveImageAlt != null) {
                                            dismissImageAltHandler()
                                        } else {
                                            toggleOverlayUnlessDockedCollapsed()
                                        }
                                    }
                                },
                        ) {
                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(top = chromePadding.calculateTopPadding()),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                itemsIndexed(
                                    items = activePaginated.pages,
                                    key = { index, _ -> "page_$index" },
                                ) { index, page ->
                                    if (page.items.isEmpty() && index > 0) {
                                        Spacer(modifier = Modifier.height(0.dp))
                                    } else {
                                        val pageMetrics = continuousPageMetrics[index]
                                        val trimTopPx = pageMetrics.trimTopPx
                                        val topGapPx = pageMetrics.topGapPx
                                        val pageContentHeightPx = pageMetrics.contentHeightPx
                                        Column(modifier = Modifier.fillMaxWidth()) {
                                            if (topGapPx > 0) {
                                                Spacer(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .height(with(density) { topGapPx.toDp() }),
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(with(density) { pageContentHeightPx.toDp() })
                                                    .clipToBounds()
                                                    .pointerInput(
                                                        page,
                                                        trimTopPx,
                                                        linkHorizontalSlopPx,
                                                        linkVerticalSlopPx,
                                                        footnoteHorizontalSlopPx,
                                                        footnoteVerticalSlopPx,
                                                    ) {
                                                        detectTapGestures(
                                                            onLongPress = { offset ->
                                                                if (!latestShowOverlay &&
                                                                    !latestShowFormattingSheet &&
                                                                    latestSelectedLinkUrl == null &&
                                                                    latestActiveFootnote == null &&
                                                                    latestActiveTableBlockIndex == null &&
                                                                    latestActiveImageAlt == null
                                                                ) {
                                                                    findPageImageAltAt(
                                                                        page = page,
                                                                        tapX = offset.x,
                                                                        tapY = offset.y + trimTopPx,
                                                                    )?.let(openImageAltHandler)
                                                                }
                                                            },
                                                            onTap = { offset ->
                                                                if (latestActiveImageAlt != null) {
                                                                    dismissImageAltHandler()
                                                                    return@detectTapGestures
                                                                }
                                                                if (!latestShowOverlay) {
                                                                    val hit = findPageTapHit(
                                                                        page = page,
                                                                        tapX = offset.x,
                                                                        tapY = offset.y + trimTopPx,
                                                                        horizontalSlopPx = linkHorizontalSlopPx,
                                                                        verticalSlopPx = linkVerticalSlopPx,
                                                                        footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                                                                        footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                                                                        includeExternalLinks = latestCanOpenExternalUrls || !latestNonEInkMode,
                                                                        density = density.density,
                                                                    )
                                                                    when (hit) {
                                                                        is PageTapHit.TableViewer -> {
                                                                            latestOnOpenTableViewer(hit.blockIndex)
                                                                            return@detectTapGestures
                                                                        }
                                                                        is PageTapHit.Footnote -> {
                                                                            latestOnOpenFootnote(hit.footnoteId)
                                                                            return@detectTapGestures
                                                                        }
                                                                        is PageTapHit.Backlink -> {
                                                                            latestOnJumpToBacklink(
                                                                                hit.targetBlockIndex,
                                                                                hit.targetCharOffset,
                                                                            )
                                                                            return@detectTapGestures
                                                                        }
                                                                        is PageTapHit.ExternalLink -> {
                                                                            if (!latestNonEInkMode && !hit.isArticleTitleLink) {
                                                                                latestOnOpenLinkActionSheet(hit.url)
                                                                                return@detectTapGestures
                                                                            }
                                                                            if (tryOpenExternalUrl(context, hit.url)) {
                                                                                return@detectTapGestures
                                                                            }
                                                                        }
                                                                        null -> Unit
                                                                    }
                                                                }
                                                                toggleOverlayUnlessDockedCollapsed()
                                                            },
                                                        )
                                                    },
                                            ) {
                                                ReaderPageView(
                                                    page = page,
                                                    trimTopPx = trimTopPx,
                                                    nonEInkMode = nonEInkMode,
                                                    shouldPlayAnimation = shouldPlayAnimation,
                                                    canOpenExternalUrls = canOpenExternalUrls,
                                                    paints = paints,
                                                    peekInlineImageBitmap = peekInlineImageBitmap,
                                                    loadInlineImageBitmap = loadInlineImageBitmap,
                                                    loadAnimatedMediaFile = loadAnimatedMediaFile,
                                                    modifier = Modifier.fillMaxSize(),
                                                    isScrollableMode = true,
                                                    wideTableScrollOffsets = wideTableScrollOffsets,
                                                    showOverlay = latestShowOverlay,
                                                    allowLinkActionSheetWithoutBrowser = !latestNonEInkMode,
                                                    onToggleOverlay = toggleOverlayUnlessDockedCollapsed,
                                                    onOpenTableViewer = latestOnOpenTableViewer,
                                                    onOpenFootnote = latestOnOpenFootnote,
                                                    onJumpToBacklink = latestOnJumpToBacklink,
                                                    onOpenLink = { url ->
                                                        if (!latestNonEInkMode) {
                                                            latestOnOpenLinkActionSheet(url)
                                                        } else {
                                                            tryOpenExternalUrl(context, url)
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                                if (doc != null) {
                                    item(key = "final_action_bar") {
                                        FinalPageInlineActionBar(
                                            doc = doc,
                                            onCompleteAction = onConfirmPendingAction,
                                            onMarkFeedUnseen = onMarkFeedUnseen,
                                            onToggleFavorite = onToggleFavorite,
                                            showFetchFullArticle = showFinalFetchFullArticle,
                                            isFetchingFullArticle = isFetchingFullArticle,
                                            onFetchFullArticle = onFetchFullArticle,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = scrollHorizPadDp,
                                                    end = scrollHorizPadDp,
                                                    top = 16.dp,
                                                    bottom = scrollBottomPadDp,
                                                ),
                                        )
                                    }
                                } else {
                                    item(key = "scroll_bottom_spacer") {
                                        Spacer(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(scrollBottomPadDp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (continuousProgressProvider != null) {
                ReaderBottomProgressBar(progressProvider = continuousProgressProvider)
            } else {
                ReaderBottomProgressBar(progress = fallbackProgressFraction)
            }
            ReaderBottomStatusStrip(
                doc = doc,
                paginatedDocument = paginatedDocument,
                currentPage = statusStripPage,
                footerMetricMode = footerMetricMode,
                readingCharsPerMinute = readingCharsPerMinute,
                statusClockBatteryLabel = statusClockBatteryLabel,
                horizontalCutoutInset = symHorizontalCutoutDp,
                isPaginated = isPaginated,
                dualPane = effectiveDualPane,
                continuousProgressProvider = if (doc?.isBook != true) continuousProgressProvider else null,
                compactBookFooterShowClock = compactBookFooterShowClock,
                onToggleCompactBookFooterShowClock = onToggleCompactBookFooterShowClock,
                onCycleMode = onCycleFooterMetricMode,
            )
                    }

                    val showMiddleDismissScrim = shouldShowReaderOverlayDismissScrim(
                        showOverlay = showOverlay,
                        showFormattingSheet = showFormattingSheet,
                        confirmAction = confirmAction,
                        isPaginated = isPaginated,
                        showTableViewer = activeTableBlockIndex != null,
                    )
                    run {
                        val latestOverlayDismiss by rememberUpdatedState(onToggleOverlay)
                        val latestShowFormattingSheet by rememberUpdatedState(showFormattingSheet)
                        val latestOnToggleFormattingSheet by rememberUpdatedState(onToggleFormattingSheet)
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(chromePadding),
                        ) {
                            val minExposedHeightDp = computeMinExposedReadingTextHeightDp(
                                availableMiddleHeightDp = maxHeight.value,
                                fontSizeSp = formatting.fontSizeSp,
                                lineHeightMultiplier = formatting.lineHeightMultiplier,
                                verticalMarginDp = formatting.verticalMarginDp,
                                fontScale = readingFontScale,
                            )
                            val maxSheetHeight = (maxHeight - minExposedHeightDp.dp).coerceAtLeast(140.dp)

                            if (showMiddleDismissScrim) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(Unit) {
                                            awaitEachGesture {
                                                val down = awaitFirstDown(requireUnconsumed = false)
                                                down.consume()
                                                val touchSlop = viewConfiguration.touchSlop
                                                var dismissed = false
                                                while (true) {
                                                    val event = awaitPointerEvent()
                                                    event.changes.forEach { it.consume() }
                                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                                    if (!change.pressed) {
                                                        if (!dismissed) {
                                                            latestOverlayDismiss()
                                                        }
                                                        break
                                                    }
                                                    if (!dismissed && (change.position - down.position).getDistance() > touchSlop) {
                                                        dismissed = true
                                                        latestOverlayDismiss()
                                                    }
                                                }
                                            }
                                        },
                                )
                            }

                            EInkAnimatedBottomSheet(
                                visible = showFormattingSheet,
                                onDismiss = {
                                    if (latestShowFormattingSheet) {
                                        latestOnToggleFormattingSheet()
                                    }
                                },
                                scrimColor = Color.Transparent,
                                dismissOnScrimTap = false,
                                swipeDismissEnabled = canSwipeDismissFormatting,
                                canSwipeDismiss = { canSwipeDismissFormatting },
                                fullScreenOverlay = false,
                                applyWindowInsets = false,
                                onMountedChanged = { isFormattingSheetMounted = it },
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .heightIn(max = maxSheetHeight),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = maxSheetHeight)
                                        .background(colors.surface)
                                        .pointerInput(Unit) {
                                            detectTapGestures { /* Consume overlay taps */ }
                                        },
                                ) {
                                    FormattingSheet(
                                        formatting = formatting,
                                        nightModeSetting = nightModeSetting,
                                        nonEInkMode = nonEInkMode,
                                        paginationEnabled = paginationEnabled,
                                        supportsDualPane = supportsDualPane,
                                        horizontalCutoutInset = symHorizontalCutoutDp,
                                        readingFontSelection = readingFontSelection,
                                        userFonts = userFonts,
                                        readingTabDisplayName = readingTabDisplayName,
                                        onSetReadingFontSelection = onSetReadingFontSelection,
                                        onSetFontSizeSp = onSetFontSizeSp,
                                        onSetLineHeightMultiplier = onSetLineHeightMultiplier,
                                        onSetHorizontalMarginDp = onSetHorizontalMarginDp,
                                        onSetVerticalMarginDp = onSetVerticalMarginDp,
                                        onSetJustified = onSetJustified,
                                        onSetDualPane = onSetDualPane,
                                        onSetNightModeSetting = onSetNightModeSetting,
                                        onSetPaginationEnabled = onSetPaginationEnabled,
                                        isBook = doc?.isBook == true,
                                        hasBookStyleOverride = hasBookStyleOverride,
                                        onSetPublisherStyles = onSetPublisherStyles,
                                        onResetPublisherStyles = onResetPublisherStyles,
                                        fontPickerMaxSheetHeight = maxSheetHeight,
                                        onSwipeDismissAllowedChanged = { canSwipeDismissFormatting = it },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }
            }

        val isFinalPageActionBarVisible = isPaginated && doc != null && (
            currentPageData?.isFinalPage == true ||
                (
                    effectiveDualPane &&
                        paginatedDocument?.pages?.getOrNull((currentPage - (currentPage % 2)) + 1)?.isFinalPage == true
                    )
            )
        val fetchExtraBottomDp = if (isFinalPageActionBarVisible && showFinalFetchFullArticle) 48.dp else 0.dp

        if (footnoteReturnAnchor != null &&
            activeFootnote == null &&
            !isFootnoteSheetMounted &&
            activeTableBlockIndex == null &&
            !isTableModalMounted &&
            selectedLinkUrl == null &&
            effectiveActiveImageAlt == null &&
            !showFormattingSheet &&
            !isFormattingSheetMounted
        ) {
            val returnPillBottomPad = when {
                !toastMessage.isNullOrBlank() -> (if (isFinalPageActionBarVisible) 136.dp else 90.dp) + fetchExtraBottomDp
                isFinalPageActionBarVisible -> 96.dp + fetchExtraBottomDp
                else -> 44.dp
            }
            ReaderFootnoteReturnPill(
                returnAnchor = footnoteReturnAnchor,
                onReturnToText = onReturnFromFootnoteJump,
                onDismissReturn = onDismissFootnoteReturnAnchor,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = 16.dp + symHorizontalCutoutDp,
                        end = 16.dp + symHorizontalCutoutDp,
                        bottom = returnPillBottomPad,
                    ),
            )
        }

        EInkAnimatedBottomSheet(
            value = activeFootnote,
            onDismiss = onDismissFootnote,
            onMountedChanged = { isFootnoteSheetMounted = it },
        ) { footnote ->
            ReaderFootnoteBox(
                footnote = footnote,
                currentPage = activeFootnotePage,
                nonEInkMode = nonEInkMode,
                formatting = formatting,
                readingFontSelection = readingFontSelection,
                userFonts = userFonts,
                horizontalCutoutInset = symHorizontalCutoutDp,
                onPageChange = onSetFootnotePage,
                onTotalPagesChanged = onSetFootnoteTotalPages,
                onJumpToNote = onJumpToActiveFootnote,
                onClickExternalUrl = { url ->
                    if (!nonEInkMode) {
                        onOpenLinkActionSheet(url)
                    } else {
                        tryOpenExternalUrl(context, url)
                    }
                },
                onDismiss = onDismissFootnote,
                hostedInSheet = true,
            )
        }

        val shownImageAlt = effectiveActiveImageAlt
        if (shownImageAlt != null) {
            ReaderImageAltBox(
                imageAlt = shownImageAlt,
                formatting = formatting,
                readingFontSelection = readingFontSelection,
                userFonts = userFonts,
                horizontalCutoutInset = symHorizontalCutoutDp,
                onDismiss = dismissImageAltHandler,
            )
        }

        val activeTableIdx = activeTableBlockIndex
        val activeTableBlock = activeTableIdx?.let { idx ->
            parsedDocument?.blocks?.getOrNull(idx) as? DocBlock.TableBlock
        }
        val activeTableModalPayload = activeTableBlock?.let { tableBlock ->
            (activeTableIdx ?: 0) to tableBlock
        }
        EInkAnimatedFullScreenModal(
            value = activeTableModalPayload,
            onDismiss = onDismissTableViewer,
            onMountedChanged = { isTableModalMounted = it },
        ) { (_, tableBlock) ->
            ReaderTableViewerSheet(
                table = tableBlock,
                titleLabel = activeTableTitle,
                colPage = activeTableColPage,
                rowPage = activeTableRowPage,
                pinFirstColumn = activeTablePinFirstColumn,
                nonEInkMode = nonEInkMode,
                formatting = formatting,
                userFonts = userFonts,
                horizontalCutoutInset = symHorizontalCutoutDp,
                topCutoutInset = with(density) { effectiveCutoutInsets.topPx.toDp() },
                bottomCutoutInset = with(density) { effectiveCutoutInsets.bottomPx.toDp() },
                canOpenExternalUrls = canOpenExternalUrls,
                allowLinkActionSheetWithoutBrowser = !nonEInkMode,
                onColPageChange = onSetTableColPage,
                onRowPageChange = onSetTableRowPage,
                onTogglePinFirstColumn = onToggleTablePinFirstColumn,
                onReportPageBounds = onSetTableViewerPageBounds,
                onOpenFootnote = onOpenFootnote,
                onJumpToBacklink = onJumpToBacklink,
                onOpenLink = { url ->
                    if (!nonEInkMode) {
                        onOpenLinkActionSheet(url)
                    } else {
                        tryOpenExternalUrl(context, url)
                    }
                },
                onDismiss = onDismissTableViewer,
                hostedInModal = true,
            )
        }

        if (!nonEInkMode && selectedLinkUrl != null) {
            var linkBrowserError by remember(selectedLinkUrl) { mutableStateOf<String?>(null) }
            ReaderLinkActionSheet(
                url = selectedLinkUrl,
                horizontalCutoutInset = symHorizontalCutoutDp,
                browserErrorMessage = linkBrowserError,
                onSaveToLater = { onSaveLinkToLater(selectedLinkUrl) },
                onOpenInBrowser = {
                    if (tryOpenExternalUrl(context, selectedLinkUrl)) {
                        onDismissLinkActionSheet()
                    } else {
                        linkBrowserError = "No browser app found on this device."
                    }
                },
                onDismiss = onDismissLinkActionSheet,
            )
        }

        val toastBottomPad = if (isFinalPageActionBarVisible) {
            96.dp + fetchExtraBottomDp
        } else {
            44.dp
        }
        EInkToastHost(
            message = toastMessage,
            maxLines = 2,
            onClick = onDismissToast,
            clickContentDescription = "Dismiss notification",
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(
                    start = 16.dp + symHorizontalCutoutDp,
                    end = 16.dp + symHorizontalCutoutDp,
                    bottom = toastBottomPad,
                ),
        )
    }
    }
}

@Composable
private fun paginatedReaderInputModifier(
    context: Context,
    density: Density,
    tapKey: Any,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    nonEInkMode: Boolean,
    canOpenExternalUrls: Boolean,
    selectedLinkUrl: String?,
    activeFootnote: FootnoteDefinition?,
    activeTableBlockIndex: Int?,
    activeImageAlt: ImageAltText?,
    linkHorizontalSlopPx: Float,
    linkVerticalSlopPx: Float,
    footnoteHorizontalSlopPx: Float,
    footnoteVerticalSlopPx: Float,
    enableDiscreteHorizontalSwipe: Boolean,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onTapPrevPage: () -> Unit,
    onTapNextPage: () -> Unit,
    onToggleOverlay: () -> Unit,
    onOpenLinkActionSheet: (String) -> Unit,
    onDismissLinkActionSheet: () -> Unit,
    onOpenFootnote: (String) -> Unit,
    onDismissFootnote: () -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenTableViewer: (Int) -> Unit,
    onDismissTableViewer: () -> Unit,
    onOpenImageAlt: (ImageAltText) -> Unit,
    onDismissImageAlt: () -> Unit,
): Modifier {
    val latestMetrics by rememberUpdatedState(metrics)
    val latestLeftPage by rememberUpdatedState(leftPage)
    val latestRightPage by rememberUpdatedState(rightPage)
    val latestLinkHorizontalSlopPx by rememberUpdatedState(linkHorizontalSlopPx)
    val latestLinkVerticalSlopPx by rememberUpdatedState(linkVerticalSlopPx)
    val latestFootnoteHorizontalSlopPx by rememberUpdatedState(footnoteHorizontalSlopPx)
    val latestFootnoteVerticalSlopPx by rememberUpdatedState(footnoteVerticalSlopPx)
    val latestShowOverlay by rememberUpdatedState(showOverlay)
    val latestShowFormattingSheet by rememberUpdatedState(showFormattingSheet)
    val latestNonEInkMode by rememberUpdatedState(nonEInkMode)
    val latestCanOpenExternalUrls by rememberUpdatedState(canOpenExternalUrls)
    val latestSelectedLinkUrl by rememberUpdatedState(selectedLinkUrl)
    val latestActiveFootnote by rememberUpdatedState(activeFootnote)
    val latestActiveTableBlockIndex by rememberUpdatedState(activeTableBlockIndex)
    val latestActiveImageAlt by rememberUpdatedState(activeImageAlt)
    val latestOnPrevPage by rememberUpdatedState(onPrevPage)
    val latestOnNextPage by rememberUpdatedState(onNextPage)
    val latestOnTapPrevPage by rememberUpdatedState(onTapPrevPage)
    val latestOnTapNextPage by rememberUpdatedState(onTapNextPage)
    val latestOnToggleOverlay by rememberUpdatedState(onToggleOverlay)
    val latestOnOpenLinkActionSheet by rememberUpdatedState(onOpenLinkActionSheet)
    val latestOnDismissLinkActionSheet by rememberUpdatedState(onDismissLinkActionSheet)
    val latestOnOpenFootnote by rememberUpdatedState(onOpenFootnote)
    val latestOnDismissFootnote by rememberUpdatedState(onDismissFootnote)
    val latestOnJumpToBacklink by rememberUpdatedState(onJumpToBacklink)
    val latestOnOpenTableViewer by rememberUpdatedState(onOpenTableViewer)
    val latestOnDismissTableViewer by rememberUpdatedState(onDismissTableViewer)
    val latestOnOpenImageAlt by rememberUpdatedState(onOpenImageAlt)
    val latestOnDismissImageAlt by rememberUpdatedState(onDismissImageAlt)

    return Modifier
        .semantics {
            customActions = listOf(
                CustomAccessibilityAction("Next page") {
                    latestOnNextPage()
                    true
                },
                CustomAccessibilityAction("Previous page") {
                    latestOnPrevPage()
                    true
                },
                CustomAccessibilityAction("Toggle reader controls") {
                    latestOnToggleOverlay()
                    true
                },
            )
        }
        .then(
            if (enableDiscreteHorizontalSwipe) {
                Modifier.eInkHorizontalSwipe(
                    threshold = 64.dp,
                    onSwipeLeft = {
                        when {
                            latestActiveImageAlt != null -> latestOnDismissImageAlt()
                            latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                            latestActiveFootnote != null -> latestOnDismissFootnote()
                            latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                            latestShowOverlay || latestShowFormattingSheet -> latestOnToggleOverlay()
                            else -> latestOnNextPage()
                        }
                    },
                    onSwipeRight = {
                        when {
                            latestActiveImageAlt != null -> latestOnDismissImageAlt()
                            latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                            latestActiveFootnote != null -> latestOnDismissFootnote()
                            latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                            latestShowOverlay || latestShowFormattingSheet -> latestOnToggleOverlay()
                            else -> latestOnPrevPage()
                        }
                    },
                )
            } else {
                Modifier
            },
        )
        .eInkVerticalSwipe(
            threshold = 56.dp,
            onSwipeUp = {
                when {
                    latestActiveImageAlt != null -> latestOnDismissImageAlt()
                    latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                    latestActiveFootnote != null -> latestOnDismissFootnote()
                    latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                    latestShowOverlay -> latestOnToggleOverlay()
                }
            },
            onSwipeDown = {
                when {
                    latestActiveImageAlt != null -> latestOnDismissImageAlt()
                    latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                    latestActiveFootnote != null -> latestOnDismissFootnote()
                    latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                    else -> latestOnToggleOverlay()
                }
            },
        )
        .pointerInput(tapKey) {
            detectTapGestures(
                onLongPress = { offset ->
                    resolvePaginatedReaderLongPressImageAlt(
                        tapX = offset.x,
                        tapY = offset.y,
                        metrics = latestMetrics,
                        leftPage = latestLeftPage,
                        rightPage = latestRightPage,
                        showOverlay = latestShowOverlay,
                        showFormattingSheet = latestShowFormattingSheet,
                        showLinkActionSheet = latestSelectedLinkUrl != null,
                        showFootnoteBox = latestActiveFootnote != null,
                        showTableViewer = latestActiveTableBlockIndex != null,
                        showImageAltBox = latestActiveImageAlt != null,
                    )?.let { alt -> latestOnOpenImageAlt(alt) }
                },
                onTap = { offset ->
                    val decision = resolvePaginatedReaderTapDecision(
                        tapX = offset.x,
                        tapY = offset.y,
                        viewportWidthPx = size.width,
                        metrics = latestMetrics,
                        leftPage = latestLeftPage,
                        rightPage = latestRightPage,
                        showOverlay = latestShowOverlay,
                        canOpenExternalUrls = latestCanOpenExternalUrls,
                        showFormattingSheet = latestShowFormattingSheet,
                        showLinkActionSheet = latestSelectedLinkUrl != null,
                        showFootnoteBox = latestActiveFootnote != null,
                        showTableViewer = latestActiveTableBlockIndex != null,
                        showImageAltBox = latestActiveImageAlt != null,
                        allowLinkActionSheetWithoutBrowser = !latestNonEInkMode,
                        horizontalSlopPx = latestLinkHorizontalSlopPx,
                        verticalSlopPx = latestLinkVerticalSlopPx,
                        footnoteHorizontalSlopPx = latestFootnoteHorizontalSlopPx,
                        footnoteVerticalSlopPx = latestFootnoteVerticalSlopPx,
                        density = density.density,
                    )
                    if (latestActiveImageAlt != null) {
                        latestOnDismissImageAlt()
                        return@detectTapGestures
                    }
                    if (latestActiveTableBlockIndex != null) {
                        latestOnDismissTableViewer()
                        return@detectTapGestures
                    }
                    if (latestActiveFootnote != null) {
                        latestOnDismissFootnote()
                        return@detectTapGestures
                    }
                    if (latestSelectedLinkUrl != null) {
                        latestOnDismissLinkActionSheet()
                        return@detectTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_TABLE_VIEWER &&
                        decision.tableBlockIndex != null
                    ) {
                        latestOnOpenTableViewer(decision.tableBlockIndex)
                        return@detectTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_FOOTNOTE &&
                        decision.hitFootnoteId != null
                    ) {
                        latestOnOpenFootnote(decision.hitFootnoteId)
                        return@detectTapGestures
                    }
                    if (decision.action == ReaderTapAction.JUMP_BACKLINK &&
                        decision.backlinkBlockIndex != null
                    ) {
                        latestOnJumpToBacklink(
                            decision.backlinkBlockIndex,
                            decision.backlinkCharOffset,
                        )
                        return@detectTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_LINK_OR_EMBED &&
                        decision.hitUrl != null
                    ) {
                        if (!latestNonEInkMode && !decision.isArticleTitleLink) {
                            latestOnOpenLinkActionSheet(decision.hitUrl)
                            return@detectTapGestures
                        }
                        if (tryOpenExternalUrl(context, decision.hitUrl)) {
                            return@detectTapGestures
                        }
                    }
                    val action = if (decision.action == ReaderTapAction.OPEN_LINK_OR_EMBED) {
                        resolveReaderTapZoneAction(offset.x, size.width)
                    } else {
                        decision.action
                    }
                    when (action) {
                        ReaderTapAction.PREV_PAGE -> latestOnTapPrevPage()
                        ReaderTapAction.NEXT_PAGE -> latestOnTapNextPage()
                        ReaderTapAction.TOGGLE_OVERLAY,
                        ReaderTapAction.OPEN_LINK_OR_EMBED,
                        ReaderTapAction.OPEN_FOOTNOTE,
                        ReaderTapAction.JUMP_BACKLINK,
                        ReaderTapAction.OPEN_TABLE_VIEWER,
                        -> latestOnToggleOverlay()
                    }
                },
            )
        }
}

@Composable
private fun ReaderPaginatedSpreadContent(
    isSpreadMode: Boolean,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    doc: ReaderDocumentEntity?,
    nonEInkMode: Boolean,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    paints: ReaderDrawPaints,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
    onConfirmPendingAction: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit,
    showFinalFetchFullArticle: Boolean,
    isFetchingFullArticle: Boolean,
    onFetchFullArticle: () -> Unit,
    symHorizontalCutoutDp: Dp,
) {
    val density = LocalDensity.current
    if (isSpreadMode) {
        val outerHorizontalMarginDp = with(density) { metrics.outerHorizontalMarginPx.toDp() }
        val paneWidthDp = with(density) { metrics.paneWidthPx.toDp() }
        val centerGutterDp = with(density) { metrics.centerGutterPx.toDp() }
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = outerHorizontalMarginDp),
        ) {
            ReaderPaneSlot(
                page = leftPage,
                doc = doc,
                nonEInkMode = nonEInkMode,
                shouldPlayAnimation = shouldPlayAnimation,
                canOpenExternalUrls = canOpenExternalUrls,
                paints = paints,
                peekInlineImageBitmap = peekInlineImageBitmap,
                loadInlineImageBitmap = loadInlineImageBitmap,
                loadAnimatedMediaFile = loadAnimatedMediaFile,
                onConfirmPendingAction = onConfirmPendingAction,
                onMarkFeedUnseen = onMarkFeedUnseen,
                onToggleFavorite = onToggleFavorite,
                showFetchFullArticle = showFinalFetchFullArticle,
                isFetchingFullArticle = isFetchingFullArticle,
                onFetchFullArticle = onFetchFullArticle,
                horizontalActionBarInset = 0.dp,
                modifier = Modifier
                    .width(paneWidthDp)
                    .fillMaxHeight(),
            )
            Spacer(modifier = Modifier.width(centerGutterDp))
            Box(
                modifier = Modifier
                    .width(paneWidthDp)
                    .fillMaxHeight(),
            ) {
                if (rightPage != null) {
                    ReaderPaneSlot(
                        page = rightPage,
                        doc = doc,
                        nonEInkMode = nonEInkMode,
                        shouldPlayAnimation = shouldPlayAnimation,
                        canOpenExternalUrls = canOpenExternalUrls,
                        paints = paints,
                        peekInlineImageBitmap = peekInlineImageBitmap,
                        loadInlineImageBitmap = loadInlineImageBitmap,
                        loadAnimatedMediaFile = loadAnimatedMediaFile,
                        onConfirmPendingAction = onConfirmPendingAction,
                        onMarkFeedUnseen = onMarkFeedUnseen,
                        onToggleFavorite = onToggleFavorite,
                        showFetchFullArticle = showFinalFetchFullArticle,
                        isFetchingFullArticle = isFetchingFullArticle,
                        onFetchFullArticle = onFetchFullArticle,
                        horizontalActionBarInset = 0.dp,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    } else {
        ReaderPaneSlot(
            page = leftPage,
            doc = doc,
            nonEInkMode = nonEInkMode,
            shouldPlayAnimation = shouldPlayAnimation,
            canOpenExternalUrls = canOpenExternalUrls,
            paints = paints,
            peekInlineImageBitmap = peekInlineImageBitmap,
            loadInlineImageBitmap = loadInlineImageBitmap,
            loadAnimatedMediaFile = loadAnimatedMediaFile,
            onConfirmPendingAction = onConfirmPendingAction,
            onMarkFeedUnseen = onMarkFeedUnseen,
            onToggleFavorite = onToggleFavorite,
            showFetchFullArticle = showFinalFetchFullArticle,
            isFetchingFullArticle = isFetchingFullArticle,
            onFetchFullArticle = onFetchFullArticle,
            horizontalActionBarInset = symHorizontalCutoutDp,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun ReaderPaneSlot(
    page: RenderedPage,
    doc: ReaderDocumentEntity?,
    nonEInkMode: Boolean,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    paints: ReaderDrawPaints,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
    onConfirmPendingAction: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit,
    showFetchFullArticle: Boolean,
    isFetchingFullArticle: Boolean,
    onFetchFullArticle: () -> Unit,
    horizontalActionBarInset: Dp,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        ReaderPageView(
            page = page,
            trimTopPx = 0,
            nonEInkMode = nonEInkMode,
            shouldPlayAnimation = shouldPlayAnimation,
            canOpenExternalUrls = canOpenExternalUrls,
            paints = paints,
            peekInlineImageBitmap = peekInlineImageBitmap,
            loadInlineImageBitmap = loadInlineImageBitmap,
            loadAnimatedMediaFile = loadAnimatedMediaFile,
            modifier = Modifier.fillMaxSize(),
        )
        if (page.isFinalPage && doc != null) {
            FinalPageInlineActionBar(
                doc = doc,
                onCompleteAction = onConfirmPendingAction,
                onMarkFeedUnseen = onMarkFeedUnseen,
                onToggleFavorite = onToggleFavorite,
                showFetchFullArticle = showFetchFullArticle,
                isFetchingFullArticle = isFetchingFullArticle,
                onFetchFullArticle = onFetchFullArticle,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(resolveFinalPageActionBarHeightDp(showFetchFullArticle).dp)
                    .padding(horizontal = 12.dp + horizontalActionBarInset, vertical = 4.dp),
            )
        }
    }
}
