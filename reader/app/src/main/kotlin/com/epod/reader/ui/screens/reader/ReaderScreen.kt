package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkAnimatedBottomSheet
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.engine.layout.PARAGRAPH_GAP_EM
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.ui.components.canResolveHttpViewIntent
import com.epod.reader.ui.components.tryShareArticleUrl
import com.epod.reader.ui.state.ConfirmAction
import kotlin.math.roundToInt

@Composable
fun ReaderScreen(
    docInputs: ReaderDocumentInputs,
    formattingInputs: ReaderFormattingInputs = ReaderFormattingInputs(),
    overlayInputs: ReaderOverlayInputs = ReaderOverlayInputs(),
    mediaInputs: ReaderMediaAndChromeInputs = ReaderMediaAndChromeInputs(),
    callbacks: ReaderActionCallbacks = ReaderActionCallbacks(),
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val context = LocalContext.current
    val density = LocalDensity.current
    val readingFontScale = EInkTheme.systemFontScale
    val isLifecycleResumed = rememberIsLifecycleResumed()
    val shouldPlayAnimation = formattingInputs.nonEInkMode &&
        isLifecycleResumed &&
        formattingInputs.isScreenInteractive
    val statusClockBatteryLabel = mediaInputs.statusClockBatteryLabelOverride
        ?: rememberReaderStatusClockBatteryLabel(
            isLifecycleResumed = isLifecycleResumed,
            isScreenInteractive = formattingInputs.isScreenInteractive,
            docId = docInputs.doc?.id,
            pageIndex = docInputs.currentPage,
            jumpSeq = docInputs.readerJumpSeq,
            compactBookFooterShowClock = formattingInputs.compactBookFooterShowClock,
        )
    val isPaginated = !formattingInputs.nonEInkMode || formattingInputs.paginationEnabled
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val effectiveCutoutInsets = if (isKompaktPreview) DisplayCutoutInsets.ZERO else docInputs.cutoutInsets
    val symHorizontalCutoutDp = with(density) {
        maxOf(effectiveCutoutInsets.leftPx, effectiveCutoutInsets.rightPx)
            .coerceAtLeast(0)
            .toDp()
    }
    val canOpenExternalUrls = remember(context, isLifecycleResumed) { canResolveHttpViewIntent(context) }
    val currentPageData = docInputs.paginatedDocument?.pages?.getOrNull(
        docInputs.currentPage.coerceIn(0, (docInputs.paginatedDocument.pageCount - 1).coerceAtLeast(0)),
    )
    val effectiveDualPane = isPaginated && (docInputs.paginatedDocument?.layoutMetrics?.dualPane ?: docInputs.isDualPane)
    val statusStripPage = resolveStatusStripPageIndex(
        currentPage = docInputs.currentPage,
        pageCount = docInputs.paginatedDocument?.pageCount ?: 0,
        dualPane = effectiveDualPane,
    )

    val pickerState = rememberEInkPickerState()
    var localActiveImageAlt by remember(docInputs.doc?.id) { mutableStateOf<ImageAltText?>(null) }
    val effectiveActiveImageAlt = if (callbacks.onOpenImageAlt != null) overlayInputs.activeImageAlt else localActiveImageAlt
    val latestActiveImageAlt by rememberUpdatedState(effectiveActiveImageAlt)
    val latestOnOpenImageAlt by rememberUpdatedState(callbacks.onOpenImageAlt)
    val latestOnDismissImageAlt by rememberUpdatedState(callbacks.onDismissImageAlt)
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
    LaunchedEffect(overlayInputs.showOverlay) {
        if (!overlayInputs.showOverlay) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(overlayInputs.showFormattingSheet) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.selectedLinkUrl) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.shareSheetState) {
        if (overlayInputs.shareSheetState != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(overlayInputs.activeFootnote?.id) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.activeTableBlockIndex) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.activeImageBlockIndex) {
        pickerState.dismiss()
    }
    LaunchedEffect(overlayInputs.wordLookupSheet) {
        if (overlayInputs.wordLookupSheet != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(overlayInputs.remoteProgressSyncSheet) {
        if (overlayInputs.remoteProgressSyncSheet != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(effectiveActiveImageAlt) {
        if (effectiveActiveImageAlt != null) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(
        docInputs.currentPage,
        docInputs.readerJumpSeq,
        overlayInputs.showOverlay,
        overlayInputs.showFormattingSheet,
        overlayInputs.selectedLinkUrl,
        overlayInputs.shareSheetState != null,
        overlayInputs.activeFootnote?.id,
        overlayInputs.activeTableBlockIndex,
        overlayInputs.activeImageBlockIndex,
    ) {
        if (latestOnOpenImageAlt == null) {
            localActiveImageAlt = null
        }
    }

    val activeContinuousPaginated = if (
        !docInputs.isDownloading &&
        docInputs.loadError == null &&
        !docInputs.isLoading &&
        docInputs.paginatedDocument != null &&
        currentPageData != null &&
        !isPaginated
    ) {
        docInputs.paginatedDocument
    } else {
        null
    }
    val bodyTextSizePx = (formattingInputs.formatting.fontSizeSp * readingFontScale * density.density)
        .coerceAtLeast(10f)
    val paragraphGapPx = (bodyTextSizePx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
    val userVerticalMarginPx = with(density) { formattingInputs.formatting.verticalMarginDp.dp.roundToPx() }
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
        val initialContinuousPageIndex = docInputs.currentPage.coerceIn(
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
        doc = docInputs.doc,
        paginatedDocument = docInputs.paginatedDocument,
        statusStripPage = statusStripPage,
        dualPane = effectiveDualPane,
    )
    val latestFallbackProgressFraction by rememberUpdatedState(fallbackProgressFraction)
    val continuousProgressProvider: (() -> Float)? = remember(
        activeContinuousPaginated,
        continuousListState,
        continuousPageItemHeightsPx,
        continuousPageIndexOffset,
        docInputs.doc?.isBook,
    ) {
        if (activeContinuousPaginated == null ||
            continuousListState == null ||
            (docInputs.doc?.isBook == true && !activeContinuousPaginated.isComplete)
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

    val isContinuousReader = !isPaginated && docInputs.loadError == null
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
    val latestCurrentPageForTopHeader by rememberUpdatedState(docInputs.currentPage)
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
    val lockOverlayExpanded = overlayInputs.showFormattingSheet ||
        overlayInputs.confirmAction != ConfirmAction.NONE ||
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
        showOverlay = overlayInputs.showOverlay,
        isTopHeaderDocked = isTopHeaderDocked,
        lockOverlayExpanded = lockOverlayExpanded,
    )
    val latestOnSetOverlayVisible by rememberUpdatedState(callbacks.onSetOverlayVisible)
    val latestOnTopBarVisibleChanged by rememberUpdatedState(callbacks.onTopBarVisibleChanged)
    val latestIsTopHeaderDockedForCollapse by rememberUpdatedState(isTopHeaderDocked)
    val latestShowOverlayForCollapse by rememberUpdatedState(overlayInputs.showOverlay)
    val latestLockOverlayExpandedForCollapse by rememberUpdatedState(lockOverlayExpanded)
    val barCollapseState = rememberEInkScrollBarCollapseState(
        enabled = true,
        lockExpanded = lockOverlayExpanded,
        canScroll = if (enableScrollOverlayChrome) continuousCanScroll else false,
        isNearTop = { false },
        resetKey = listOf(docInputs.doc?.id, isPaginated),
        initialCollapsed = !overlayInputs.showOverlay,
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
        resetKey = listOf(docInputs.doc?.id, isPaginated),
        initialCollapsed = !showTopBar,
        expandWhenCannotScroll = false,
        allowBoundaryOverscroll = false,
    )
    LaunchedEffect(showTopBar) {
        if (!showTopBar) {
            pickerState.dismiss()
        }
    }
    LaunchedEffect(isTopHeaderDocked, lockOverlayExpanded, overlayInputs.showOverlay) {
        if (isTopHeaderDocked && overlayInputs.showOverlay && !lockOverlayExpanded) {
            latestOnSetOverlayVisible(false)
        }
    }
    LaunchedEffect(overlayInputs.showOverlay, style.isTonal) {
        if (overlayInputs.showOverlay) {
            if (style.isTonal) barCollapseState.expand() else barCollapseState.snapExpanded()
        } else {
            if (style.isTonal) barCollapseState.collapse() else barCollapseState.snapCollapsed()
        }
    }
    LaunchedEffect(showTopBar, style.isTonal) {
        if (showTopBar) {
            if (style.isTonal) topBarCollapseState.expand() else topBarCollapseState.snapExpanded()
        } else {
            if (style.isTonal) topBarCollapseState.collapse() else topBarCollapseState.snapCollapsed()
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
        var isFormattingSheetMounted by remember { mutableStateOf(overlayInputs.showFormattingSheet) }
        var isFootnoteSheetMounted by remember { mutableStateOf(overlayInputs.activeFootnote != null) }
        var isTableModalMounted by remember { mutableStateOf(overlayInputs.activeTableBlockIndex != null) }
        var isImageModalMounted by remember { mutableStateOf(overlayInputs.activeImageBlockIndex != null) }
        var isWordLookupSheetMounted by remember { mutableStateOf(overlayInputs.wordLookupSheet != null) }
        var isShareSheetMounted by remember { mutableStateOf(overlayInputs.shareSheetState != null) }
        var isRemoteProgressSyncSheetMounted by remember { mutableStateOf(overlayInputs.remoteProgressSyncSheet != null) }
        var canSwipeDismissFormatting by remember { mutableStateOf(true) }
        if (overlayInputs.showFormattingSheet) isFormattingSheetMounted = true
        if (overlayInputs.activeFootnote != null) isFootnoteSheetMounted = true
        if (overlayInputs.activeTableBlockIndex != null) isTableModalMounted = true
        if (overlayInputs.activeImageBlockIndex != null) isImageModalMounted = true
        if (overlayInputs.wordLookupSheet != null) isWordLookupSheetMounted = true
        if (overlayInputs.shareSheetState != null) isShareSheetMounted = true
        if (overlayInputs.remoteProgressSyncSheet != null) isRemoteProgressSyncSheetMounted = true

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background),
        ) {
            @OptIn(ExperimentalComposeUiApi::class)
            EInkCollapsibleChromeLayout(
                overlayBars = true,
                collapseFraction = {
                    if (style.isTonal) topBarCollapseState.collapseFraction else if (showTopBar) 0f else 1f
                },
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.background)
                    .then(
                        if (overlayInputs.activeTableBlockIndex != null || overlayInputs.activeImageBlockIndex != null) {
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
                    val shareableArticleUrl = remember(docInputs.doc?.isBook, docInputs.doc?.sourceUrl) {
                        resolveShareableArticleUrl(doc = docInputs.doc)
                    }
                    val shareAction: (() -> Unit)? = when {
                        docInputs.canSharePublicLink -> callbacks.onOpenShareSheet
                        shareableArticleUrl != null -> {
                            {
                                tryShareArticleUrl(
                                    context = context,
                                    title = docInputs.doc?.title.orEmpty(),
                                    rawUrl = shareableArticleUrl,
                                )
                            }
                        }
                        else -> null
                    }
                    val effectiveOverlayTopInset = if (isKompaktPreview) 0.dp else mediaInputs.overlayTopInset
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
                            doc = docInputs.doc,
                            hasToc = docInputs.doc?.isBook == true && !docInputs.parsedDocument?.toc.isNullOrEmpty(),
                            showFormattingSheet = overlayInputs.showFormattingSheet,
                            confirmAction = overlayInputs.confirmAction,
                            horizontalCutoutInset = symHorizontalCutoutDp,
                            showBottomDivider = showTopBarDivider,
                            onBack = callbacks.onBack,
                            onOpenToc = callbacks.onOpenToc,
                            onOpenXRay = callbacks.onOpenXRay,
                            onToggleFormatting = callbacks.onToggleFormattingSheet,
                            onRequestConfirm = {
                                if (!overlayInputs.showOverlay) {
                                    callbacks.onSetOverlayVisible(true)
                                }
                                callbacks.onRequestConfirmAction(null)
                            },
                            onConfirm = callbacks.onConfirmPendingAction,
                            onCancel = callbacks.onCancelConfirmAction,
                            onSaveFeedToLater = callbacks.onSaveFeedToLater,
                            onMarkFeedUnseen = callbacks.onMarkFeedUnseen,
                            onToggleFavorite = callbacks.onToggleFavorite,
                            onOpenBookStatusPicker = {
                                if (!overlayInputs.showOverlay) {
                                    callbacks.onSetOverlayVisible(true)
                                }
                            },
                            onSetBookStatus = callbacks.onSetBookStatus,
                            onShare = shareAction,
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
                val showFinalFetchFullArticle = docInputs.showFetchFullArticle &&
                    docInputs.doc != null &&
                    !docInputs.doc.isBook
                val hitSlop = ReaderHitSlopPx(
                    linkHorizontalPx = with(density) { 8.dp.toPx() },
                    linkVerticalPx = with(density) { 4.dp.toPx() },
                    footnoteHorizontalPx = with(density) { 14.dp.toPx() },
                    footnoteVerticalPx = with(density) { 8.dp.toPx() },
                )
                val viewportWidthPx = constraints.maxWidth
                val viewportHeightPx = constraints.maxHeight
                val footerReservePx = with(density) {
                    resolveFinalPageFooterReserveDp(showFinalFetchFullArticle).dp.roundToPx()
                }

                LaunchedEffect(
                    docInputs.parsedDocument,
                    viewportWidthPx,
                    viewportHeightPx,
                    formattingInputs.formatting,
                    effectiveCutoutInsets,
                    isPaginated,
                    docInputs.isDualPane,
                    density.density,
                    readingFontScale,
                    footerReservePx,
                ) {
                    if (docInputs.parsedDocument != null && viewportWidthPx > 0 && viewportHeightPx > 0) {
                        callbacks.onViewportMeasured(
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
                    docInputs.isDownloading -> {
                        ReaderStatusBox(
                            title = docInputs.doc?.title.orEmpty(),
                            message = "Downloading…",
                        )
                    }

                    docInputs.loadError != null -> {
                        ReaderErrorBox(
                            message = docInputs.loadError,
                            onRetry = callbacks.onRetryLoad,
                            onBack = callbacks.onBack,
                        )
                    }

                    docInputs.isLoading || docInputs.paginatedDocument == null || currentPageData == null -> {
                        ReaderStatusBox(
                            title = docInputs.doc?.title.orEmpty(),
                            message = "Formatting pages…",
                        )
                    }

                    isPaginated -> {
                        ReaderPaginatedViewport(
                            context = context,
                            density = density,
                            paginatedDocument = docInputs.paginatedDocument,
                            docInputs = docInputs,
                            formattingInputs = formattingInputs,
                            overlayInputs = overlayInputs,
                            mediaInputs = mediaInputs,
                            callbacks = callbacks,
                            hitSlop = hitSlop,
                            shouldPlayAnimation = shouldPlayAnimation,
                            canOpenExternalUrls = canOpenExternalUrls,
                            effectiveActiveImageAlt = effectiveActiveImageAlt,
                            showFinalFetchFullArticle = showFinalFetchFullArticle,
                            symHorizontalCutoutDp = symHorizontalCutoutDp,
                            onOpenImageAlt = openImageAltHandler,
                            onDismissImageAlt = dismissImageAltHandler,
                        )
                    }

                    else -> {
                        ReaderContinuousViewport(
                            context = context,
                            density = density,
                            activePaginated = checkNotNull(activeContinuousPaginated),
                            listState = checkNotNull(continuousListState),
                            continuousPageMetrics = continuousPageMetrics,
                            continuousPageIndexOffset = continuousPageIndexOffset,
                            docInputs = docInputs,
                            formattingInputs = formattingInputs,
                            overlayInputs = overlayInputs,
                            mediaInputs = mediaInputs,
                            callbacks = callbacks,
                            hitSlop = hitSlop,
                            isPaginated = isPaginated,
                            shouldPlayAnimation = shouldPlayAnimation,
                            canOpenExternalUrls = canOpenExternalUrls,
                            effectiveActiveImageAlt = effectiveActiveImageAlt,
                            isTopHeaderDocked = isTopHeaderDocked,
                            lockOverlayExpanded = lockOverlayExpanded,
                            showIncompletePrevChapterButton = showIncompletePrevChapterButton,
                            showIncompleteNextChapterButton = showIncompleteNextChapterButton,
                            showFinalFetchFullArticle = showFinalFetchFullArticle,
                            chromePadding = chromePadding,
                            symHorizontalCutoutDp = symHorizontalCutoutDp,
                            onOpenImageAlt = openImageAltHandler,
                            onDismissImageAlt = dismissImageAltHandler,
                        )
                    }
                }
            }

            if (continuousProgressProvider != null) {
                ReaderBottomProgressBar(progressProvider = continuousProgressProvider)
            } else {
                ReaderBottomProgressBar(progress = fallbackProgressFraction)
            }
            ReaderBottomStatusStrip(
                doc = docInputs.doc,
                paginatedDocument = docInputs.paginatedDocument,
                currentPage = statusStripPage,
                footerMetricMode = formattingInputs.footerMetricMode,
                readingCharsPerMinute = formattingInputs.readingCharsPerMinute,
                statusClockBatteryLabel = statusClockBatteryLabel,
                horizontalCutoutInset = symHorizontalCutoutDp,
                isPaginated = isPaginated,
                dualPane = effectiveDualPane,
                continuousProgressProvider = if (docInputs.doc?.isBook != true) continuousProgressProvider else null,
                compactBookFooterShowClock = formattingInputs.compactBookFooterShowClock,
                onToggleCompactBookFooterShowClock = callbacks.onToggleCompactBookFooterShowClock,
                onCycleMode = callbacks.onCycleFooterMetricMode,
            )
                    }

                    val showMiddleDismissScrim = shouldShowReaderOverlayDismissScrim(
                        showOverlay = overlayInputs.showOverlay,
                        showFormattingSheet = overlayInputs.showFormattingSheet,
                        confirmAction = overlayInputs.confirmAction,
                        isPaginated = isPaginated,
                        showTableViewer = overlayInputs.activeTableBlockIndex != null,
                        showImageViewer = overlayInputs.activeImageBlockIndex != null,
                    )
                    run {
                        val latestOverlayDismiss by rememberUpdatedState(callbacks.onToggleOverlay)
                        val latestShowFormattingSheet by rememberUpdatedState(overlayInputs.showFormattingSheet)
                        val latestOnToggleFormattingSheet by rememberUpdatedState(callbacks.onToggleFormattingSheet)
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(chromePadding),
                        ) {
                            val minExposedHeightDp = computeMinExposedReadingTextHeightDp(
                                availableMiddleHeightDp = maxHeight.value,
                                fontSizeSp = formattingInputs.formatting.fontSizeSp,
                                lineHeightMultiplier = formattingInputs.formatting.lineHeightMultiplier,
                                verticalMarginDp = formattingInputs.formatting.verticalMarginDp,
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
                                visible = overlayInputs.showFormattingSheet,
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
                                        formatting = formattingInputs.formatting,
                                        nightModeSetting = formattingInputs.nightModeSetting,
                                        nonEInkMode = formattingInputs.nonEInkMode,
                                        paginationEnabled = formattingInputs.paginationEnabled,
                                        supportsDualPane = docInputs.supportsDualPane,
                                        horizontalCutoutInset = symHorizontalCutoutDp,
                                        readingFontSelection = formattingInputs.readingFontSelection,
                                        userFonts = formattingInputs.userFonts,
                                        readingTabDisplayName = formattingInputs.readingTabDisplayName,
                                        onSetReadingFontSelection = formattingInputs.onSetReadingFontSelection,
                                        onSetFontSizeSp = formattingInputs.onSetFontSizeSp,
                                        onSetLineHeightMultiplier = formattingInputs.onSetLineHeightMultiplier,
                                        onSetHorizontalMarginDp = formattingInputs.onSetHorizontalMarginDp,
                                        onSetVerticalMarginDp = formattingInputs.onSetVerticalMarginDp,
                                        onSetJustified = formattingInputs.onSetJustified,
                                        onSetDualPane = formattingInputs.onSetDualPane,
                                        onSetNightModeSetting = formattingInputs.onSetNightModeSetting,
                                        onSetPaginationEnabled = formattingInputs.onSetPaginationEnabled,
                                        muditaDisplayMode = formattingInputs.muditaDisplayMode,
                                        onSetMuditaDisplayMode = formattingInputs.onSetMuditaDisplayMode,
                                        isBook = docInputs.doc?.isBook == true,
                                        hasBookStyleOverride = formattingInputs.hasBookStyleOverride,
                                        onSetPublisherStyles = formattingInputs.onSetPublisherStyles,
                                        onResetPublisherStyles = formattingInputs.onResetPublisherStyles,
                                        showFeedAutoFullText = formattingInputs.showFeedAutoFullText,
                                        feedAutoFullTextEnabled = formattingInputs.feedAutoFullTextEnabled,
                                        feedAutoFullTextBusy = formattingInputs.feedAutoFullTextBusy,
                                        feedAutoFullTextSourceName = formattingInputs.feedAutoFullTextSourceName,
                                        onSetFeedAutoFullText = callbacks.onSetFeedAutoFullText,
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

        val isFinalPageActionBarVisible = isPaginated && docInputs.doc != null && (
            currentPageData?.isFinalPage == true ||
                (
                    effectiveDualPane &&
                        docInputs.paginatedDocument?.pages?.getOrNull(
                            (docInputs.currentPage - (docInputs.currentPage % 2)) + 1,
                        )?.isFinalPage == true
                    )
            )

        ReaderOverlaysHost(
            context = context,
            density = density,
            docInputs = docInputs,
            formattingInputs = formattingInputs,
            overlayInputs = overlayInputs,
            mediaInputs = mediaInputs,
            callbacks = callbacks,
            mountedState = ReaderOverlaysMountedState(
                isFormattingSheetMounted = isFormattingSheetMounted,
                isFootnoteSheetMounted = isFootnoteSheetMounted,
                isTableModalMounted = isTableModalMounted,
                isImageModalMounted = isImageModalMounted,
                isWordLookupSheetMounted = isWordLookupSheetMounted,
                isShareSheetMounted = isShareSheetMounted,
                isRemoteProgressSyncSheetMounted = isRemoteProgressSyncSheetMounted,
                onFootnoteSheetMountedChanged = { isFootnoteSheetMounted = it },
                onTableModalMountedChanged = { isTableModalMounted = it },
                onImageModalMountedChanged = { isImageModalMounted = it },
                onWordLookupSheetMountedChanged = { isWordLookupSheetMounted = it },
                onShareSheetMountedChanged = { isShareSheetMounted = it },
                onRemoteProgressSyncSheetMountedChanged = { isRemoteProgressSyncSheetMounted = it },
            ),
            canOpenExternalUrls = canOpenExternalUrls,
            symHorizontalCutoutDp = symHorizontalCutoutDp,
            effectiveCutoutInsets = effectiveCutoutInsets,
            isFinalPageActionBarVisible = isFinalPageActionBarVisible,
            effectiveActiveImageAlt = effectiveActiveImageAlt,
            onDismissImageAlt = dismissImageAltHandler,
        )
    }
    }
}
