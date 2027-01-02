package com.epod.reader.ui.screens

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.PageLayoutMetrics
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.ui.components.ReaderDrawPaints
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.components.tryOpenExternalUrl
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal fun computePaginatedSpreadCount(
    pageCount: Int,
    isSpreadMode: Boolean,
): Int {
    if (pageCount <= 0) return 0
    return if (isSpreadMode) (pageCount + 1) / 2 else pageCount
}

internal fun resolvePaginatedSpreadIndex(
    pageIndex: Int,
    pageCount: Int,
    isSpreadMode: Boolean,
): Int {
    val spreadCount = computePaginatedSpreadCount(pageCount, isSpreadMode)
    if (spreadCount <= 0) return 0
    val clampedPage = pageIndex.coerceIn(0, pageCount - 1)
    val rawSpread = if (isSpreadMode) clampedPage / 2 else clampedPage
    return rawSpread.coerceIn(0, spreadCount - 1)
}

internal fun resolvePageIndexForSpread(
    spreadIndex: Int,
    pageCount: Int,
    isSpreadMode: Boolean,
): Int {
    if (pageCount <= 0) return 0
    val spreadCount = computePaginatedSpreadCount(pageCount, isSpreadMode)
    val clampedSpread = spreadIndex.coerceIn(0, spreadCount - 1)
    val page = if (isSpreadMode) clampedSpread * 2 else clampedSpread
    return page.coerceIn(0, pageCount - 1)
}

internal enum class PaginatedPagerSyncAction {
    NONE,
    ANIMATE_TO_TARGET,
    SNAP_TO_TARGET,
}

internal fun resolvePaginatedPagerSyncAction(
    targetSpread: Int,
    currentPagerSpread: Int,
    lastSyncedSpread: Int,
    readerJumpSeq: Long,
    lastHandledJumpSeq: Long,
    isScrollInProgress: Boolean,
    repaginated: Boolean = false,
): PaginatedPagerSyncAction {
    val forceSnap = repaginated || readerJumpSeq != lastHandledJumpSeq
    if (forceSnap) {
        return if (currentPagerSpread != targetSpread || isScrollInProgress) {
            PaginatedPagerSyncAction.SNAP_TO_TARGET
        } else {
            PaginatedPagerSyncAction.NONE
        }
    }
    if (targetSpread == lastSyncedSpread) {
        return PaginatedPagerSyncAction.NONE
    }
    return if (currentPagerSpread != targetSpread) {
        PaginatedPagerSyncAction.ANIMATE_TO_TARGET
    } else {
        PaginatedPagerSyncAction.NONE
    }
}

@Composable
internal fun ReaderPaginatedViewport(
    context: Context,
    density: Density,
    paginatedDocument: PaginatedDocument,
    docInputs: ReaderDocumentInputs,
    formattingInputs: ReaderFormattingInputs,
    overlayInputs: ReaderOverlayInputs,
    mediaInputs: ReaderMediaAndChromeInputs,
    callbacks: ReaderActionCallbacks,
    hitSlop: ReaderHitSlopPx,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    effectiveActiveImageAlt: ImageAltText?,
    showFinalFetchFullArticle: Boolean,
    symHorizontalCutoutDp: Dp,
    onOpenImageAlt: (ImageAltText) -> Unit,
    onDismissImageAlt: () -> Unit,
) {
    val colors = EInkTheme.colors
    val metrics = paginatedDocument.layoutMetrics
    val isSpreadMode = metrics.dualPane
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val currentPage = docInputs.currentPage
    val readerJumpSeq = docInputs.readerJumpSeq
    val latestOnGoToPage by rememberUpdatedState(callbacks.onGoToPage)
    val latestOnPrevPage by rememberUpdatedState(callbacks.onPrevPage)
    val latestOnNextPage by rememberUpdatedState(callbacks.onNextPage)
    val paints = rememberReaderDrawPaints(
        inkArgb = colors.ink.toArgb(),
        secondaryInkArgb = colors.inkSecondary.toArgb(),
        accentArgb = colors.accent.toArgb(),
        formatting = formattingInputs.formatting,
    )

    @Composable
    fun buildInputModifier(
        tapKey: Any,
        leftPage: RenderedPage,
        rightPage: RenderedPage?,
        enableDiscreteHorizontalSwipe: Boolean,
        onTapPrevPage: () -> Unit,
        onTapNextPage: () -> Unit,
    ): Modifier = paginatedReaderInputModifier(
        context = context,
        density = density,
        tapKey = tapKey,
        metrics = metrics,
        leftPage = leftPage,
        rightPage = rightPage,
        docInputs = docInputs,
        formattingInputs = formattingInputs,
        overlayInputs = overlayInputs,
        callbacks = callbacks,
        hitSlop = hitSlop,
        canOpenExternalUrls = canOpenExternalUrls,
        activeImageAlt = effectiveActiveImageAlt,
        enableDiscreteHorizontalSwipe = enableDiscreteHorizontalSwipe,
        canDoubleTapFetchFullArticle = showFinalFetchFullArticle && !docInputs.isFetchingFullArticle,
        onTapPrevPage = onTapPrevPage,
        onTapNextPage = onTapNextPage,
        onOpenImageAlt = onOpenImageAlt,
        onDismissImageAlt = onDismissImageAlt,
    )

    @Composable
    fun RenderSpread(leftPage: RenderedPage, rightPage: RenderedPage?) {
        ReaderPaginatedSpreadContent(
            isSpreadMode = isSpreadMode,
            metrics = metrics,
            leftPage = leftPage,
            rightPage = rightPage,
            docInputs = docInputs,
            formattingInputs = formattingInputs,
            mediaInputs = mediaInputs,
            callbacks = callbacks,
            shouldPlayAnimation = shouldPlayAnimation,
            canOpenExternalUrls = canOpenExternalUrls,
            paints = paints,
            showFinalFetchFullArticle = showFinalFetchFullArticle,
            symHorizontalCutoutDp = symHorizontalCutoutDp,
        )
    }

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
            overlayInputs.showOverlay ||
                overlayInputs.showFormattingSheet ||
                overlayInputs.activeFootnote != null ||
                overlayInputs.activeTableBlockIndex != null ||
                overlayInputs.activeImageBlockIndex != null ||
                overlayInputs.selectedLinkUrl != null ||
                effectiveActiveImageAlt != null ||
                overlayInputs.wordLookupSheet != null ||
                overlayInputs.remoteProgressSyncSheet != null
            )
        val latestUserScrollEnabled by rememberUpdatedState(userScrollEnabled)

        key(paginatedDocument.docId, paginatedDocument.contentStamp, isSpreadMode) {
            val pagerState = rememberPagerState(
                initialPage = targetSpread,
                pageCount = { latestSpreadCount },
            )
            val coroutineScope = rememberCoroutineScope()
            var lastSyncedSpread by remember { mutableIntStateOf(targetSpread) }
            var lastHandledJumpSeq by remember { mutableLongStateOf(readerJumpSeq) }
            var lastPaginatedDoc by remember { mutableStateOf(paginatedDocument) }
            var suppressPagerReport by remember { mutableStateOf(false) }
            val boundaryOverscrollThresholdPx = with(density) { 48.dp.toPx() }
            val boundaryOverscrollConnection = remember(pagerState, boundaryOverscrollThresholdPx) {
                object : NestedScrollConnection {
                    private var overscrollX = 0f
                    private var firedForGesture = false

                    override fun onPostScroll(
                        consumed: Offset,
                        available: Offset,
                        source: NestedScrollSource,
                    ): Offset {
                        if (source != NestedScrollSource.UserInput ||
                            latestPaginatedDoc.isComplete ||
                            !latestUserScrollEnabled ||
                            firedForGesture ||
                            consumed.x != 0f ||
                            available.x == 0f
                        ) {
                            if (consumed.x != 0f) {
                                overscrollX = 0f
                            }
                            return Offset.Zero
                        }
                        val maxSpread = (latestSpreadCount - 1).coerceAtLeast(0)
                        val canStepPrev = pagerState.settledPage <= 0 &&
                            (latestPaginatedDoc.pages.firstOrNull()?.startCharOffset ?: 0) > 0
                        val canStepNext = pagerState.settledPage >= maxSpread &&
                            latestPaginatedDoc.pages.lastOrNull()?.isFinalPage == false
                        when {
                            available.x > 0f && canStepPrev -> {
                                overscrollX = (if (overscrollX > 0f) overscrollX else 0f) + available.x
                                if (overscrollX >= boundaryOverscrollThresholdPx) {
                                    firedForGesture = true
                                    overscrollX = 0f
                                    latestOnPrevPage()
                                }
                            }
                            available.x < 0f && canStepNext -> {
                                overscrollX = (if (overscrollX < 0f) overscrollX else 0f) + available.x
                                if (overscrollX <= -boundaryOverscrollThresholdPx) {
                                    firedForGesture = true
                                    overscrollX = 0f
                                    latestOnNextPage()
                                }
                            }
                            else -> overscrollX = 0f
                        }
                        return Offset.Zero
                    }

                    override suspend fun onPreFling(available: Velocity): Velocity {
                        overscrollX = 0f
                        firedForGesture = false
                        return Velocity.Zero
                    }

                    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                        overscrollX = 0f
                        firedForGesture = false
                        return Velocity.Zero
                    }
                }
            }

            LaunchedEffect(pagerState) {
                snapshotFlow {
                    Triple(
                        suppressPagerReport,
                        pagerState.settledPage,
                        pagerState.isScrollInProgress,
                    )
                }
                    .distinctUntilChanged()
                    .collect { (suppressed, settledSpread, isScrolling) ->
                        if (
                            !suppressed &&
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
                when (action) {
                    PaginatedPagerSyncAction.SNAP_TO_TARGET -> {
                        suppressPagerReport = true
                        try {
                            lastHandledJumpSeq = readerJumpSeq
                            lastPaginatedDoc = paginatedDocument
                            lastSyncedSpread = targetSpread
                            pagerState.scrollToPage(targetSpread)
                        } finally {
                            suppressPagerReport = false
                        }
                    }
                    PaginatedPagerSyncAction.ANIMATE_TO_TARGET -> {
                        lastHandledJumpSeq = readerJumpSeq
                        lastPaginatedDoc = paginatedDocument
                        lastSyncedSpread = targetSpread
                        pagerState.animateScrollToPage(targetSpread)
                    }
                    PaginatedPagerSyncAction.NONE -> {
                        lastHandledJumpSeq = readerJumpSeq
                        lastPaginatedDoc = paginatedDocument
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
                        if (!paginatedDocument.isComplete) {
                            Modifier.nestedScroll(boundaryOverscrollConnection)
                        } else {
                            Modifier
                        },
                    )
                    .then(
                        buildInputModifier(
                            tapKey = pagerState,
                            leftPage = visibleLeftPage,
                            rightPage = visibleRightPage,
                            enableDiscreteHorizontalSwipe = false,
                            onTapPrevPage = {
                                val prevSpread = (pagerState.targetPage - 1).coerceAtLeast(0)
                                if (prevSpread != pagerState.targetPage) {
                                    coroutineScope.launch {
                                        pagerState.animateScrollToPage(prevSpread)
                                    }
                                } else if (!latestPaginatedDoc.isComplete &&
                                    pagerState.settledPage <= 0 &&
                                    (latestPaginatedDoc.pages.firstOrNull()?.startCharOffset ?: 0) > 0
                                ) {
                                    latestOnPrevPage()
                                }
                            },
                            onTapNextPage = {
                                val maxSpread = (latestSpreadCount - 1).coerceAtLeast(0)
                                val nextSpread = (pagerState.targetPage + 1).coerceAtMost(maxSpread)
                                if (nextSpread != pagerState.targetPage) {
                                    coroutineScope.launch {
                                        pagerState.animateScrollToPage(nextSpread)
                                    }
                                } else if (!latestPaginatedDoc.isComplete &&
                                    pagerState.settledPage >= maxSpread &&
                                    latestPaginatedDoc.pages.lastOrNull()?.isFinalPage == false
                                ) {
                                    latestOnNextPage()
                                }
                            },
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
                    RenderSpread(leftPage = pageLeft, rightPage = pageRight)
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
                    buildInputModifier(
                        tapKey = Unit,
                        leftPage = leftPage,
                        rightPage = rightPage,
                        enableDiscreteHorizontalSwipe = true,
                        onTapPrevPage = callbacks.onPrevPage,
                        onTapNextPage = callbacks.onNextPage,
                    ),
                ),
        ) {
            RenderSpread(leftPage = leftPage, rightPage = rightPage)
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
    docInputs: ReaderDocumentInputs,
    formattingInputs: ReaderFormattingInputs,
    overlayInputs: ReaderOverlayInputs,
    callbacks: ReaderActionCallbacks,
    hitSlop: ReaderHitSlopPx,
    canOpenExternalUrls: Boolean,
    activeImageAlt: ImageAltText?,
    enableDiscreteHorizontalSwipe: Boolean,
    canDoubleTapFetchFullArticle: Boolean,
    onTapPrevPage: () -> Unit,
    onTapNextPage: () -> Unit,
    onOpenImageAlt: (ImageAltText) -> Unit,
    onDismissImageAlt: () -> Unit,
): Modifier {
    val latestMetrics by rememberUpdatedState(metrics)
    val latestLeftPage by rememberUpdatedState(leftPage)
    val latestRightPage by rememberUpdatedState(rightPage)
    val latestParsedDocument by rememberUpdatedState(docInputs.parsedDocument)
    val latestIsBook by rememberUpdatedState(docInputs.doc?.isBook == true)
    val latestHitSlop by rememberUpdatedState(hitSlop)
    val latestShowOverlay by rememberUpdatedState(overlayInputs.showOverlay)
    val latestShowFormattingSheet by rememberUpdatedState(overlayInputs.showFormattingSheet)
    val latestNonEInkMode by rememberUpdatedState(formattingInputs.nonEInkMode)
    val latestCanOpenExternalUrls by rememberUpdatedState(canOpenExternalUrls)
    val latestSelectedLinkUrl by rememberUpdatedState(overlayInputs.selectedLinkUrl)
    val latestActiveFootnote by rememberUpdatedState(overlayInputs.activeFootnote)
    val latestActiveTableBlockIndex by rememberUpdatedState(overlayInputs.activeTableBlockIndex)
    val latestActiveImageBlockIndex by rememberUpdatedState(overlayInputs.activeImageBlockIndex)
    val latestActiveImageAlt by rememberUpdatedState(activeImageAlt)
    val latestWordLookupSheet by rememberUpdatedState(overlayInputs.wordLookupSheet)
    val latestOnPrevPage by rememberUpdatedState(callbacks.onPrevPage)
    val latestOnNextPage by rememberUpdatedState(callbacks.onNextPage)
    val latestOnTapPrevPage by rememberUpdatedState(onTapPrevPage)
    val latestOnTapNextPage by rememberUpdatedState(onTapNextPage)
    val latestOnToggleOverlay by rememberUpdatedState(callbacks.onToggleOverlay)
    val latestCanDoubleTapFetchFullArticle by rememberUpdatedState(canDoubleTapFetchFullArticle)
    val latestOnFetchFullArticle by rememberUpdatedState(callbacks.onFetchFullArticle)
    val latestOnOpenLinkActionSheet by rememberUpdatedState(callbacks.onOpenLinkActionSheet)
    val latestOnDismissLinkActionSheet by rememberUpdatedState(callbacks.onDismissLinkActionSheet)
    val latestOnOpenFootnote by rememberUpdatedState(callbacks.onOpenFootnote)
    val latestOnDismissFootnote by rememberUpdatedState(callbacks.onDismissFootnote)
    val latestOnJumpToBacklink by rememberUpdatedState(callbacks.onJumpToBacklink)
    val latestOnOpenTableViewer by rememberUpdatedState(callbacks.onOpenTableViewer)
    val latestOnDismissTableViewer by rememberUpdatedState(callbacks.onDismissTableViewer)
    val latestOnOpenImageViewer by rememberUpdatedState(callbacks.onOpenImageViewer)
    val latestOnDismissImageViewer by rememberUpdatedState(callbacks.onDismissImageViewer)
    val latestOnOpenImageAlt by rememberUpdatedState(onOpenImageAlt)
    val latestOnDismissImageAlt by rememberUpdatedState(onDismissImageAlt)
    val latestOnBookWordLongPressed by rememberUpdatedState(callbacks.onBookWordLongPressed)
    val latestOnDismissWordLookup by rememberUpdatedState(callbacks.onDismissWordLookup)

    return Modifier
        .semantics {
            val actions = mutableListOf(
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
            if (canDoubleTapFetchFullArticle) {
                actions += CustomAccessibilityAction("Fetch full article") {
                    latestOnFetchFullArticle()
                    true
                }
            }
            customActions = actions
        }
        .then(
            if (enableDiscreteHorizontalSwipe) {
                Modifier.eInkHorizontalSwipe(
                    threshold = 64.dp,
                    onSwipeLeft = {
                        when {
                            latestActiveImageAlt != null -> latestOnDismissImageAlt()
                            latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                            latestActiveImageBlockIndex != null -> latestOnDismissImageViewer()
                            latestActiveFootnote != null -> latestOnDismissFootnote()
                            latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                            latestWordLookupSheet != null -> latestOnDismissWordLookup()
                            latestShowOverlay || latestShowFormattingSheet -> latestOnToggleOverlay()
                            else -> latestOnNextPage()
                        }
                    },
                    onSwipeRight = {
                        when {
                            latestActiveImageAlt != null -> latestOnDismissImageAlt()
                            latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                            latestActiveImageBlockIndex != null -> latestOnDismissImageViewer()
                            latestActiveFootnote != null -> latestOnDismissFootnote()
                            latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                            latestWordLookupSheet != null -> latestOnDismissWordLookup()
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
                    latestActiveImageBlockIndex != null -> latestOnDismissImageViewer()
                    latestActiveFootnote != null -> latestOnDismissFootnote()
                    latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                    latestWordLookupSheet != null -> latestOnDismissWordLookup()
                    latestShowOverlay -> latestOnToggleOverlay()
                }
            },
            onSwipeDown = {
                when {
                    latestActiveImageAlt != null -> latestOnDismissImageAlt()
                    latestActiveTableBlockIndex != null -> latestOnDismissTableViewer()
                    latestActiveImageBlockIndex != null -> latestOnDismissImageViewer()
                    latestActiveFootnote != null -> latestOnDismissFootnote()
                    latestSelectedLinkUrl != null -> latestOnDismissLinkActionSheet()
                    latestWordLookupSheet != null -> latestOnDismissWordLookup()
                    else -> latestOnToggleOverlay()
                }
            },
        )
        .pointerInput(tapKey) {
            fun hasBlockingOverlay(): Boolean =
                latestShowOverlay ||
                    latestShowFormattingSheet ||
                    latestActiveFootnote != null ||
                    latestActiveTableBlockIndex != null ||
                    latestActiveImageBlockIndex != null ||
                    latestSelectedLinkUrl != null ||
                    latestActiveImageAlt != null ||
                    latestWordLookupSheet != null

            fun resolveDecision(offset: Offset): ReaderTapDecision =
                resolvePaginatedReaderTapDecision(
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
                    showImageViewer = latestActiveImageBlockIndex != null,
                    showImageAltBox = latestActiveImageAlt != null,
                    showWordLookupSheet = latestWordLookupSheet != null,
                    allowLinkActionSheetWithoutBrowser = !latestNonEInkMode,
                    horizontalSlopPx = latestHitSlop.linkHorizontalPx,
                    verticalSlopPx = latestHitSlop.linkVerticalPx,
                    footnoteHorizontalSlopPx = latestHitSlop.footnoteHorizontalPx,
                    footnoteVerticalSlopPx = latestHitSlop.footnoteVerticalPx,
                    density = density.density,
                )

            detectReaderTapGestures(
                onLongPress = { offset ->
                    when (
                        val hit = resolvePaginatedReaderLongPressHit(
                            tapX = offset.x,
                            tapY = offset.y,
                            metrics = latestMetrics,
                            leftPage = latestLeftPage,
                            rightPage = latestRightPage,
                            parsedDoc = latestParsedDocument,
                            isBook = latestIsBook,
                            showOverlay = latestShowOverlay,
                            showFormattingSheet = latestShowFormattingSheet,
                            showLinkActionSheet = latestSelectedLinkUrl != null,
                            showFootnoteBox = latestActiveFootnote != null,
                            showTableViewer = latestActiveTableBlockIndex != null,
                            showImageViewer = latestActiveImageBlockIndex != null,
                            showImageAltBox = latestActiveImageAlt != null,
                            showWordLookupSheet = latestWordLookupSheet != null,
                        )
                    ) {
                        is PaginatedLongPressHit.ImageAlt -> latestOnOpenImageAlt(hit.imageAlt)
                        is PaginatedLongPressHit.BookWord -> latestOnBookWordLongPressed(hit.wordHit)
                        null -> Unit
                    }
                },
                shouldAwaitDoubleTap = { offset ->
                    val decision = resolveDecision(offset)
                    shouldPaginatedTapAwaitDoubleTapFetch(
                        decision = decision,
                        canFetchFullArticle = latestCanDoubleTapFetchFullArticle,
                        hasBlockingOverlay = hasBlockingOverlay(),
                    )
                },
                onDoubleTap = {
                    latestOnFetchFullArticle()
                },
                onTap = { offset ->
                    val decision = resolveDecision(offset)
                    if (latestActiveImageAlt != null) {
                        latestOnDismissImageAlt()
                        return@detectReaderTapGestures
                    }
                    if (latestActiveTableBlockIndex != null) {
                        latestOnDismissTableViewer()
                        return@detectReaderTapGestures
                    }
                    if (latestActiveImageBlockIndex != null) {
                        latestOnDismissImageViewer()
                        return@detectReaderTapGestures
                    }
                    if (latestActiveFootnote != null) {
                        latestOnDismissFootnote()
                        return@detectReaderTapGestures
                    }
                    if (latestSelectedLinkUrl != null) {
                        latestOnDismissLinkActionSheet()
                        return@detectReaderTapGestures
                    }
                    if (latestWordLookupSheet != null) {
                        latestOnDismissWordLookup()
                        return@detectReaderTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_TABLE_VIEWER &&
                        decision.tableBlockIndex != null
                    ) {
                        latestOnOpenTableViewer(decision.tableBlockIndex)
                        return@detectReaderTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_IMAGE_VIEWER &&
                        decision.imageBlockIndex != null
                    ) {
                        latestOnOpenImageViewer(decision.imageBlockIndex)
                        return@detectReaderTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_FOOTNOTE &&
                        decision.hitFootnoteId != null
                    ) {
                        latestOnOpenFootnote(decision.hitFootnoteId)
                        return@detectReaderTapGestures
                    }
                    if (decision.action == ReaderTapAction.JUMP_BACKLINK &&
                        decision.backlinkBlockIndex != null
                    ) {
                        latestOnJumpToBacklink(
                            decision.backlinkBlockIndex,
                            decision.backlinkCharOffset,
                        )
                        return@detectReaderTapGestures
                    }
                    if (decision.action == ReaderTapAction.OPEN_LINK_OR_EMBED &&
                        decision.hitUrl != null
                    ) {
                        if (!latestNonEInkMode && !decision.isArticleTitleLink) {
                            latestOnOpenLinkActionSheet(decision.hitUrl)
                            return@detectReaderTapGestures
                        }
                        if (tryOpenExternalUrl(context, decision.hitUrl)) {
                            return@detectReaderTapGestures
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
                        ReaderTapAction.OPEN_IMAGE_VIEWER,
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
    docInputs: ReaderDocumentInputs,
    formattingInputs: ReaderFormattingInputs,
    mediaInputs: ReaderMediaAndChromeInputs,
    callbacks: ReaderActionCallbacks,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    paints: ReaderDrawPaints,
    showFinalFetchFullArticle: Boolean,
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
                docInputs = docInputs,
                formattingInputs = formattingInputs,
                mediaInputs = mediaInputs,
                callbacks = callbacks,
                shouldPlayAnimation = shouldPlayAnimation,
                canOpenExternalUrls = canOpenExternalUrls,
                paints = paints,
                showFetchFullArticle = showFinalFetchFullArticle,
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
                        docInputs = docInputs,
                        formattingInputs = formattingInputs,
                        mediaInputs = mediaInputs,
                        callbacks = callbacks,
                        shouldPlayAnimation = shouldPlayAnimation,
                        canOpenExternalUrls = canOpenExternalUrls,
                        paints = paints,
                        showFetchFullArticle = showFinalFetchFullArticle,
                        horizontalActionBarInset = 0.dp,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    } else {
        ReaderPaneSlot(
            page = leftPage,
            docInputs = docInputs,
            formattingInputs = formattingInputs,
            mediaInputs = mediaInputs,
            callbacks = callbacks,
            shouldPlayAnimation = shouldPlayAnimation,
            canOpenExternalUrls = canOpenExternalUrls,
            paints = paints,
            showFetchFullArticle = showFinalFetchFullArticle,
            horizontalActionBarInset = symHorizontalCutoutDp,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun ReaderPaneSlot(
    page: RenderedPage,
    docInputs: ReaderDocumentInputs,
    formattingInputs: ReaderFormattingInputs,
    mediaInputs: ReaderMediaAndChromeInputs,
    callbacks: ReaderActionCallbacks,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    paints: ReaderDrawPaints,
    showFetchFullArticle: Boolean,
    horizontalActionBarInset: Dp,
    modifier: Modifier = Modifier,
) {
    val doc = docInputs.doc
    Box(modifier = modifier) {
        ReaderPageView(
            page = page,
            trimTopPx = 0,
            nonEInkMode = formattingInputs.nonEInkMode,
            shouldPlayAnimation = shouldPlayAnimation,
            canOpenExternalUrls = canOpenExternalUrls,
            paints = paints,
            peekInlineImageBitmap = mediaInputs.peekInlineImageBitmap,
            loadInlineImageBitmap = mediaInputs.loadInlineImageBitmap,
            peekInlineImageRegionBitmap = mediaInputs.peekInlineImageRegionBitmap,
            loadInlineImageRegionBitmap = mediaInputs.loadInlineImageRegionBitmap,
            loadAnimatedMediaFile = mediaInputs.loadAnimatedMediaFile,
            imageLoadContext = mediaInputs.imageLoadContext,
            modifier = Modifier.fillMaxSize(),
        )
        if (page.isFinalPage && doc != null) {
            FinalPageInlineActionBar(
                doc = doc,
                onCompleteAction = callbacks.onConfirmPendingAction,
                onMarkFeedUnseen = callbacks.onMarkFeedUnseen,
                onToggleFavorite = callbacks.onToggleFavorite,
                showFetchFullArticle = showFetchFullArticle,
                isFetchingFullArticle = docInputs.isFetchingFullArticle,
                onFetchFullArticle = callbacks.onFetchFullArticle,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(resolveFinalPageActionBarHeightDp(showFetchFullArticle).dp)
                    .padding(horizontal = 12.dp + horizontalActionBarInset, vertical = 4.dp),
            )
        }
    }
}
