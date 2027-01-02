package com.epod.reader.ui.screens

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.xray.PageWordHit
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.xray.XRayWordHitTester
import com.epod.reader.ui.ReaderImageLoadContext
import com.epod.reader.ui.WordLookupSheetState
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.findPageImageAltAt
import com.epod.reader.ui.components.findPageTapHit
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.components.tryOpenExternalUrl
import java.io.File
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun ReaderContinuousViewport(
    context: Context,
    density: Density,
    activePaginated: PaginatedDocument,
    listState: LazyListState,
    continuousPageMetrics: List<ContinuousScrollPageMetrics>,
    continuousPageIndexOffset: Int,
    isPaginated: Boolean,
    currentPage: Int,
    readerJumpSeq: Long,
    doc: ReaderDocumentEntity?,
    parsedDocument: ParsedDocument?,
    formatting: ReaderFormatting,
    nonEInkMode: Boolean,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    selectedLinkUrl: String?,
    activeFootnote: FootnoteDefinition?,
    activeTableBlockIndex: Int?,
    activeImageBlockIndex: Int? = null,
    effectiveActiveImageAlt: ImageAltText?,
    wordLookupSheet: WordLookupSheetState?,
    hasRemoteProgressSyncSheet: Boolean = false,
    isTopHeaderDocked: Boolean,
    lockOverlayExpanded: Boolean,
    showIncompletePrevChapterButton: Boolean,
    showIncompleteNextChapterButton: Boolean,
    showFinalFetchFullArticle: Boolean,
    isFetchingFullArticle: Boolean,
    linkHorizontalSlopPx: Float,
    linkVerticalSlopPx: Float,
    footnoteHorizontalSlopPx: Float,
    footnoteVerticalSlopPx: Float,
    chromePadding: PaddingValues,
    symHorizontalCutoutDp: Dp,
    onScrollPageChanged: (Int) -> Unit,
    onToggleOverlay: () -> Unit,
    onOpenLinkActionSheet: (String) -> Unit,
    onOpenFootnote: (String) -> Unit,
    onJumpToBacklink: (Int, Int) -> Unit,
    onOpenTableViewer: (Int) -> Unit,
    onOpenImageViewer: (Int) -> Unit = {},
    onOpenImageAlt: (ImageAltText) -> Unit,
    onDismissImageAlt: () -> Unit,
    onBookWordLongPressed: (PageWordHit) -> Unit,
    onDismissWordLookup: () -> Unit,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onConfirmPendingAction: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit,
    onFetchFullArticle: () -> Unit,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
) {
    val colors = EInkTheme.colors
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
    val latestActiveImageBlockIndex by rememberUpdatedState(activeImageBlockIndex)
    val latestActiveImageAlt by rememberUpdatedState(effectiveActiveImageAlt)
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
    val latestOnOpenImageViewer by rememberUpdatedState(onOpenImageViewer)
    val latestOnOpenImageAlt by rememberUpdatedState(onOpenImageAlt)
    val latestOnDismissImageAlt by rememberUpdatedState(onDismissImageAlt)
    val latestIsBook by rememberUpdatedState(doc?.isBook == true)
    val latestWordLookupSheet by rememberUpdatedState(wordLookupSheet)
    val latestHasRemoteProgressSyncSheet by rememberUpdatedState(hasRemoteProgressSyncSheet)
    val latestOnBookWordLongPressed by rememberUpdatedState(onBookWordLongPressed)
    val latestOnDismissWordLookup by rememberUpdatedState(onDismissWordLookup)
    val canDoubleTapFetchFullArticle = showFinalFetchFullArticle && !isFetchingFullArticle
    val latestCanDoubleTapFetchFullArticle by rememberUpdatedState(canDoubleTapFetchFullArticle)
    val latestOnFetchFullArticle by rememberUpdatedState(onFetchFullArticle)
    fun hasBlockingOverlay(): Boolean =
        latestShowOverlay ||
            latestShowFormattingSheet ||
            latestSelectedLinkUrl != null ||
            latestActiveFootnote != null ||
            latestActiveTableBlockIndex != null ||
            latestActiveImageBlockIndex != null ||
            latestActiveImageAlt != null ||
            latestWordLookupSheet != null ||
            latestHasRemoteProgressSyncSheet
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
            .then(
                if (canDoubleTapFetchFullArticle) {
                    Modifier.semantics {
                        customActions = listOf(
                            CustomAccessibilityAction("Fetch full article") {
                                latestOnFetchFullArticle()
                                true
                            },
                        )
                    }
                } else {
                    Modifier
                },
            )
            .pointerInput(Unit) {
                detectReaderTapGestures(
                    onTap = {
                        if (latestActiveImageAlt != null) {
                            latestOnDismissImageAlt()
                        } else if (latestWordLookupSheet != null) {
                            latestOnDismissWordLookup()
                        } else {
                            toggleOverlayUnlessDockedCollapsed()
                        }
                    },
                    onDoubleTap = { latestOnFetchFullArticle() },
                    shouldAwaitDoubleTap = {
                        latestCanDoubleTapFetchFullArticle && !hasBlockingOverlay()
                    },
                )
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
                                    detectReaderTapGestures(
                                        onLongPress = { offset ->
                                            if (!hasBlockingOverlay()) {
                                                val pageTapY = offset.y + trimTopPx
                                                val imageAlt = findPageImageAltAt(
                                                    page = page,
                                                    tapX = offset.x,
                                                    tapY = pageTapY,
                                                )
                                                if (imageAlt != null) {
                                                    latestOnOpenImageAlt(imageAlt)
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
                                        shouldAwaitDoubleTap = { offset ->
                                            latestCanDoubleTapFetchFullArticle &&
                                                !hasBlockingOverlay() &&
                                                findPageTapHit(
                                                    page = page,
                                                    tapX = offset.x,
                                                    tapY = offset.y + trimTopPx,
                                                    horizontalSlopPx = linkHorizontalSlopPx,
                                                    verticalSlopPx = linkVerticalSlopPx,
                                                    footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                                                    footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                                                    includeExternalLinks = latestCanOpenExternalUrls || !latestNonEInkMode,
                                                    includeImageViewer = true,
                                                    density = density.density,
                                                ) == null
                                        },
                                        onDoubleTap = { latestOnFetchFullArticle() },
                                        onTap = { offset ->
                                            if (latestActiveImageAlt != null) {
                                                latestOnDismissImageAlt()
                                                return@detectReaderTapGestures
                                            }
                                            if (latestWordLookupSheet != null) {
                                                latestOnDismissWordLookup()
                                                return@detectReaderTapGestures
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
                                                    includeImageViewer = true,
                                                    density = density.density,
                                                )
                                                when (hit) {
                                                    is PageTapHit.TableViewer -> {
                                                        latestOnOpenTableViewer(hit.blockIndex)
                                                        return@detectReaderTapGestures
                                                    }
                                                    is PageTapHit.ImageViewer -> {
                                                        latestOnOpenImageViewer(hit.blockIndex)
                                                        return@detectReaderTapGestures
                                                    }
                                                    is PageTapHit.Footnote -> {
                                                        latestOnOpenFootnote(hit.footnoteId)
                                                        return@detectReaderTapGestures
                                                    }
                                                    is PageTapHit.Backlink -> {
                                                        latestOnJumpToBacklink(
                                                            hit.targetBlockIndex,
                                                            hit.targetCharOffset,
                                                        )
                                                        return@detectReaderTapGestures
                                                    }
                                                    is PageTapHit.ExternalLink -> {
                                                        if (!latestNonEInkMode && !hit.isArticleTitleLink) {
                                                            latestOnOpenLinkActionSheet(hit.url)
                                                            return@detectReaderTapGestures
                                                        }
                                                        if (tryOpenExternalUrl(context, hit.url)) {
                                                            return@detectReaderTapGestures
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
                                nonEInkMode = formattingInputsNonEInk(nonEInkMode),
                                shouldPlayAnimation = shouldPlayAnimation,
                                canOpenExternalUrls = canOpenExternalUrls,
                                paints = paints,
                                peekInlineImageBitmap = peekInlineImageBitmap,
                                loadInlineImageBitmap = loadInlineImageBitmap,
                                peekInlineImageRegionBitmap = peekInlineImageRegionBitmap,
                                loadInlineImageRegionBitmap = loadInlineImageRegionBitmap,
                                loadAnimatedMediaFile = loadAnimatedMediaFile,
                                imageLoadContext = imageLoadContext,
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

private fun formattingInputsNonEInk(nonEInkMode: Boolean): Boolean = nonEInkMode
