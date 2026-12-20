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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkAnimatedFullScreenModal
import com.epod.eink.ui.components.EInkButton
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
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.BookStatus
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.FootnoteDefinition
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PARAGRAPH_GAP_EM
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageWordHit
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.PublisherStyleOptions
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.XRayWordHitTester
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.ReaderReturnAnchor
import com.epod.reader.ui.WordLookupSheetState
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
    wordLookupSheet: WordLookupSheetState? = null,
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
    onPrevChapter: () -> Unit = onPrevPage,
    onNextChapter: () -> Unit = onNextPage,
    onGoToPage: (Int) -> Unit = {},
    onScrollPageChanged: (Int) -> Unit = {},
    onToggleOverlay: () -> Unit,
    onSetOverlayVisible: (Boolean) -> Unit = {},
    onBack: () -> Unit,
    onOpenToc: () -> Unit,
    onOpenXRay: () -> Unit = {},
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
    onBookWordLongPressed: (PageWordHit) -> Unit = {},
    onExplainWordOnline: () -> Unit = {},
    onDismissWordLookup: () -> Unit = {},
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
    muditaDisplayMode: MuditaDisplayMode? = null,
    onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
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
    val style = EInkTheme.style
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
    var isWordLookupSheetMounted by remember { mutableStateOf(wordLookupSheet != null) }
    var canSwipeDismissFormatting by remember { mutableStateOf(true) }
    if (showFormattingSheet) isFormattingSheetMounted = true
    if (activeFootnote != null) isFootnoteSheetMounted = true
    if (activeTableBlockIndex != null) isTableModalMounted = true
    if (wordLookupSheet != null) isWordLookupSheetMounted = true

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
    LaunchedEffect(wordLookupSheet) {
        if (wordLookupSheet != null) {
            pickerState.dismiss()
        }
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
    val paragraphGapPx = (bodyTextSizePx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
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
    val showIncompletePrevChapterButton = activeContinuousPaginated != null &&
        !activeContinuousPaginated.isComplete &&
        (activeContinuousPaginated.pages.firstOrNull()?.startCharOffset ?: 0) > 0
    val showIncompleteNextChapterButton = activeContinuousPaginated != null &&
        !activeContinuousPaginated.isComplete &&
        activeContinuousPaginated.pages.lastOrNull()?.isFinalPage == false
    val continuousPageIndexOffset = if (showIncompletePrevChapterButton) 1 else 0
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
        val initialContinuousItemIndex = if (initialContinuousPageIndex == 0) {
            0
        } else {
            initialContinuousPageIndex + continuousPageIndexOffset
        }
        key(activeContinuousPaginated.docId, activeContinuousPaginated.contentStamp, isPaginated) {
            rememberLazyListState(initialFirstVisibleItemIndex = initialContinuousItemIndex)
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
        continuousPageIndexOffset,
        doc?.isBook,
    ) {
        if (activeContinuousPaginated == null ||
            continuousListState == null ||
            (doc?.isBook == true && !activeContinuousPaginated.isComplete)
        ) {
            null
        } else {
            {
                val layoutInfo = continuousListState.layoutInfo
                val viewportHeightPx = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset)
                    .coerceAtLeast(0)
                if (layoutInfo.totalItemsCount <= 0 || viewportHeightPx <= 0) {
                    latestFallbackProgressFraction
                } else {
                    val rawFirstIdx = continuousListState.firstVisibleItemIndex
                    val rawFirstOffset = continuousListState.firstVisibleItemScrollOffset
                    computeContinuousScrollProgressFraction(
                        pageItemHeightsPx = continuousPageItemHeightsPx,
                        firstVisibleItemIndex = (rawFirstIdx - continuousPageIndexOffset).coerceAtLeast(0),
                        firstVisibleItemScrollOffsetPx = if (rawFirstIdx < continuousPageIndexOffset) 0 else rawFirstOffset,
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
                    val shadowTint = colors.shadowTint()
                    val topBarShadow = if (showTopBarDivider && style.barShadowElevation > 0.dp) {
                        Modifier.shadow(
                            elevation = style.barShadowElevation,
                            shape = RectangleShape,
                            clip = false,
                            ambientColor = shadowTint,
                            spotColor = shadowTint,
                        )
                    } else {
                        Modifier
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(topBarShadow)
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
                            onOpenXRay = onOpenXRay,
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
                        ReaderPaginatedViewport(
                            context = context,
                            density = density,
                            parsedDocument = parsedDocument,
                            paginatedDocument = paginatedDocument,
                            currentPage = currentPage,
                            readerJumpSeq = readerJumpSeq,
                            doc = doc,
                            formatting = formatting,
                            nonEInkMode = nonEInkMode,
                            shouldPlayAnimation = shouldPlayAnimation,
                            canOpenExternalUrls = canOpenExternalUrls,
                            showOverlay = showOverlay,
                            showFormattingSheet = showFormattingSheet,
                            selectedLinkUrl = selectedLinkUrl,
                            activeFootnote = activeFootnote,
                            activeTableBlockIndex = activeTableBlockIndex,
                            effectiveActiveImageAlt = effectiveActiveImageAlt,
                            wordLookupSheet = wordLookupSheet,
                            linkHorizontalSlopPx = linkHorizontalSlopPx,
                            linkVerticalSlopPx = linkVerticalSlopPx,
                            footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                            footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                            showFinalFetchFullArticle = showFinalFetchFullArticle,
                            isFetchingFullArticle = isFetchingFullArticle,
                            symHorizontalCutoutDp = symHorizontalCutoutDp,
                            onGoToPage = onGoToPage,
                            onPrevPage = onPrevPage,
                            onNextPage = onNextPage,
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
                            onBookWordLongPressed = onBookWordLongPressed,
                            onDismissWordLookup = onDismissWordLookup,
                            peekInlineImageBitmap = peekInlineImageBitmap,
                            loadInlineImageBitmap = loadInlineImageBitmap,
                            loadAnimatedMediaFile = loadAnimatedMediaFile,
                            onConfirmPendingAction = onConfirmPendingAction,
                            onMarkFeedUnseen = onMarkFeedUnseen,
                            onToggleFavorite = onToggleFavorite,
                            onFetchFullArticle = onFetchFullArticle,
                        )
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
                        var lastReportedScrollPage by remember(
                            activePaginated.docId,
                            activePaginated.contentStamp,
                            isPaginated,
                        ) {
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
                        val latestIsBook by rememberUpdatedState(doc?.isBook == true)
                        val latestWordLookupSheet by rememberUpdatedState(wordLookupSheet)
                        val latestOnBookWordLongPressed by rememberUpdatedState(onBookWordLongPressed)
                        val latestOnDismissWordLookup by rememberUpdatedState(onDismissWordLookup)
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
                            val targetItemIndex = if (target.pageIndex == 0 && target.scrollOffsetPx == 0) {
                                0
                            } else {
                                target.pageIndex + continuousPageIndexOffset
                            }
                            suppressAnchorCapture = true
                            try {
                                if (listState.firstVisibleItemIndex != targetItemIndex ||
                                    listState.firstVisibleItemScrollOffset != target.scrollOffsetPx
                                ) {
                                    listState.scrollToItem(targetItemIndex, target.scrollOffsetPx)
                                    withFrameNanos { }
                                }
                            } finally {
                                suppressAnchorCapture = false
                            }
                            hasUserScrolledSinceRestore = false
                            snapshotFlow {
                                val suppressed = suppressAnchorCapture
                                val visiblePage = if (suppressed) {
                                    null
                                } else {
                                    computeVisibleReaderPageIndex(
                                        visibleItems = listState.layoutInfo.visibleItemsInfo.mapNotNull { item ->
                                            val pageIdx = item.index - continuousPageIndexOffset
                                            if (pageIdx in 0 until activePaginated.pageCount) {
                                                VisiblePageItemBounds(index = pageIdx, offset = item.offset, size = item.size)
                                            } else {
                                                null
                                            }
                                        },
                                        viewportStartOffset = listState.layoutInfo.viewportStartOffset,
                                        viewportEndOffset = listState.layoutInfo.viewportEndOffset,
                                        canScrollForward = listState.canScrollForward,
                                        pageCount = activePaginated.pageCount,
                                    )
                                }
                                Triple(
                                    suppressed to (listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset),
                                    listState.isScrollInProgress,
                                    visiblePage,
                                )
                            }
                                .distinctUntilChanged()
                                .collect { (suppressedAndPos, isScrolling, visiblePage) ->
                                    val (suppressed, scrollPos) = suppressedAndPos
                                    if (suppressed) return@collect
                                    if (isScrolling) {
                                        hasUserScrolledSinceRestore = true
                                    }
                                    if (hasUserScrolledSinceRestore) {
                                        latestParsedDocument?.let { curParsed ->
                                            val adjustedPageIdx = (scrollPos.first - continuousPageIndexOffset)
                                                .coerceAtLeast(0)
                                            val adjustedOffsetPx = if (scrollPos.first < continuousPageIndexOffset) {
                                                0
                                            } else {
                                                scrollPos.second
                                            }
                                            activeScrollAnchor = captureContinuousScrollAnchor(
                                                parsed = curParsed,
                                                paginated = activePaginated,
                                                pageMetrics = latestContinuousPageMetrics,
                                                firstVisibleItemIndex = adjustedPageIdx,
                                                firstVisibleItemScrollOffsetPx = adjustedOffsetPx,
                                            )
                                        }
                                    }
                                    if (visiblePage != null && visiblePage != latestCurrentPage && visiblePage != lastReportedScrollPage) {
                                        lastReportedScrollPage = visiblePage
                                        latestOnScrollPageChanged(visiblePage)
                                    }
                                }
                        }

                        LaunchedEffect(currentPage, readerJumpSeq, activePaginated, isPaginated) {
                            val maxIdx = (activePaginated.pageCount - 1).coerceAtLeast(0)
                            val target = currentPage.coerceIn(0, maxIdx)
                            val targetItemIndex = if (target == 0) 0 else target + continuousPageIndexOffset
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
                                    listState.scrollToItem(targetItemIndex)
                                    withFrameNanos { }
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
                                        } else if (latestWordLookupSheet != null) {
                                            latestOnDismissWordLookup()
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
                                if (showIncompletePrevChapterButton) {
                                    item(key = "prev_chapter_button") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = scrollHorizPadDp,
                                                    end = scrollHorizPadDp,
                                                    top = 8.dp,
                                                    bottom = 4.dp,
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            EInkButton(
                                                text = "Previous chapter",
                                                contentDescription = "Previous chapter",
                                                onClick = onPrevChapter,
                                                filled = false,
                                                minHeight = 40.dp,
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                                modifier = Modifier
                                                    .widthIn(max = 360.dp)
                                                    .fillMaxWidth(),
                                            )
                                        }
                                    }
                                }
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
                                                                    latestActiveImageAlt == null &&
                                                                    latestWordLookupSheet == null
                                                                ) {
                                                                    val pageTapY = offset.y + trimTopPx
                                                                    val imageAlt = findPageImageAltAt(
                                                                        page = page,
                                                                        tapX = offset.x,
                                                                        tapY = pageTapY,
                                                                    )
                                                                    if (imageAlt != null) {
                                                                        openImageAltHandler(imageAlt)
                                                                    } else if (latestIsBook) {
                                                                        latestParsedDocument?.let { parsed ->
                                                                            XRayWordHitTester.findPageWordAt(
                                                                                page = page,
                                                                                parsedDoc = parsed,
                                                                                pageTapX = offset.x,
                                                                                pageTapY = pageTapY,
                                                                            )?.let(latestOnBookWordLongPressed)
                                                                        }
                                                                    }
                                                                }
                                                            },
                                                            onTap = { offset ->
                                                                if (latestActiveImageAlt != null) {
                                                                    dismissImageAltHandler()
                                                                    return@detectTapGestures
                                                                }
                                                                if (latestWordLookupSheet != null) {
                                                                    latestOnDismissWordLookup()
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
                                if (doc != null && activePaginated.pages.lastOrNull()?.isFinalPage == true) {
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
                                } else if (showIncompleteNextChapterButton) {
                                    item(key = "next_chapter_button") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(
                                                    start = scrollHorizPadDp,
                                                    end = scrollHorizPadDp,
                                                    top = 12.dp,
                                                    bottom = scrollBottomPadDp,
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            EInkButton(
                                                text = "Next chapter",
                                                contentDescription = "Next chapter",
                                                onClick = onNextChapter,
                                                filled = false,
                                                minHeight = 40.dp,
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                                modifier = Modifier
                                                    .widthIn(max = 360.dp)
                                                    .fillMaxWidth(),
                                            )
                                        }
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
                                val sheetShape = if (style.isTonal) {
                                    RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                                } else {
                                    RectangleShape
                                }
                                val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.surface
                                val sheetShadowTint = colors.shadowTint()
                                val sheetShadowModifier = if (style.overlayShadowElevation > 0.dp) {
                                    Modifier.shadow(
                                        elevation = style.overlayShadowElevation,
                                        shape = sheetShape,
                                        clip = false,
                                        ambientColor = sheetShadowTint,
                                        spotColor = sheetShadowTint,
                                    )
                                } else {
                                    Modifier
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = maxSheetHeight)
                                        .then(sheetShadowModifier)
                                        .background(sheetBg, sheetShape)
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
                                        muditaDisplayMode = muditaDisplayMode,
                                        onSetMuditaDisplayMode = onSetMuditaDisplayMode,
                                        isBook = doc?.isBook == true,
                                        hasBookStyleOverride = hasBookStyleOverride,
                                        onSetPublisherStyles = onSetPublisherStyles,
                                        onResetPublisherStyles = onResetPublisherStyles,
                                        fontPickerMaxSheetHeight = maxSheetHeight,
                                        hostedInSheet = true,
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

        ReaderOverlaysHost(
            context = context,
            density = density,
            parsedDocument = parsedDocument,
            nonEInkMode = nonEInkMode,
            formatting = formatting,
            readingFontSelection = readingFontSelection,
            userFonts = userFonts,
            canOpenExternalUrls = canOpenExternalUrls,
            symHorizontalCutoutDp = symHorizontalCutoutDp,
            effectiveCutoutInsets = effectiveCutoutInsets,
            isFinalPageActionBarVisible = isFinalPageActionBarVisible,
            footnoteReturnAnchor = footnoteReturnAnchor,
            activeFootnote = activeFootnote,
            activeFootnotePage = activeFootnotePage,
            effectiveActiveImageAlt = effectiveActiveImageAlt,
            activeTableBlockIndex = activeTableBlockIndex,
            activeTableColPage = activeTableColPage,
            activeTableRowPage = activeTableRowPage,
            activeTablePinFirstColumn = activeTablePinFirstColumn,
            activeTableTitle = activeTableTitle,
            selectedLinkUrl = selectedLinkUrl,
            wordLookupSheet = wordLookupSheet,
            toastMessage = toastMessage,
            showFormattingSheet = showFormattingSheet,
            isFormattingSheetMounted = isFormattingSheetMounted,
            isFootnoteSheetMounted = isFootnoteSheetMounted,
            isTableModalMounted = isTableModalMounted,
            isWordLookupSheetMounted = isWordLookupSheetMounted,
            onFootnoteSheetMountedChanged = { isFootnoteSheetMounted = it },
            onTableModalMountedChanged = { isTableModalMounted = it },
            onWordLookupSheetMountedChanged = { isWordLookupSheetMounted = it },
            onReturnFromFootnoteJump = onReturnFromFootnoteJump,
            onDismissFootnoteReturnAnchor = onDismissFootnoteReturnAnchor,
            onSetFootnotePage = onSetFootnotePage,
            onSetFootnoteTotalPages = onSetFootnoteTotalPages,
            onJumpToActiveFootnote = onJumpToActiveFootnote,
            onOpenLinkActionSheet = onOpenLinkActionSheet,
            onDismissLinkActionSheet = onDismissLinkActionSheet,
            onSaveLinkToLater = onSaveLinkToLater,
            onOpenFootnote = onOpenFootnote,
            onDismissFootnote = onDismissFootnote,
            onJumpToBacklink = onJumpToBacklink,
            onSetTableColPage = onSetTableColPage,
            onSetTableRowPage = onSetTableRowPage,
            onToggleTablePinFirstColumn = onToggleTablePinFirstColumn,
            onSetTableViewerPageBounds = onSetTableViewerPageBounds,
            onDismissTableViewer = onDismissTableViewer,
            onDismissImageAlt = dismissImageAltHandler,
            onExplainWordOnline = onExplainWordOnline,
            onDismissWordLookup = onDismissWordLookup,
            onDismissToast = onDismissToast,
        )
    }
    }
}
