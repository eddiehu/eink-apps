package com.epod.reader.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import com.epod.eink.ui.theme.NightModeSetting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.EmbedCardMetrics
import com.epod.reader.engine.EmbedKind
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.computePageQuoteBarRuns
import com.epod.eink.ui.components.BackArrowGlyph
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.components.ClockGlyph
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EyeOffGlyph
import com.epod.reader.ui.components.HeartGlyph
import com.epod.reader.ui.components.TocListGlyph
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

@Composable
fun ReaderScreen(
    doc: ReaderDocumentEntity?,
    parsedDocument: ParsedDocument?,
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    formatting: ReaderFormatting,
    footerMetricMode: com.epod.reader.engine.ReaderFooterMetricMode,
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
    onScrollPageChanged: (Int) -> Unit = {},
    onToggleOverlay: () -> Unit,
    onBack: () -> Unit,
    onOpenToc: () -> Unit,
    onToggleFormattingSheet: () -> Unit,
    onRequestConfirmAction: (ConfirmAction?) -> Unit,
    onConfirmPendingAction: () -> Unit,
    onCancelConfirmAction: () -> Unit,
    onSaveFeedToLater: () -> Unit = {},
    onMarkFeedUnseen: () -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    onRetryLoad: () -> Unit,
    onSetFontFamily: (ReaderFontFamily) -> Unit,
    onSetFontSizeSp: (Int) -> Unit,
    onSetLineHeightMultiplier: (Float) -> Unit,
    onSetHorizontalMarginDp: (Int) -> Unit,
    onSetVerticalMarginDp: (Int) -> Unit,
    onSetJustified: (Boolean) -> Unit,
    onSetDualPane: (Boolean) -> Unit = {},
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    onSetPaginationEnabled: (Boolean) -> Unit = {},
    onCycleFooterMetricMode: () -> Unit,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?) -> java.io.File? = { _, _ -> null },
    modifier: Modifier = Modifier,
    overlayTopInset: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val context = LocalContext.current
    val density = LocalDensity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isLifecycleResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> isLifecycleResumed = true
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY,
                -> isLifecycleResumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val shouldPlayAnimation = nonEInkMode && isLifecycleResumed && isScreenInteractive
    val isPaginated = !nonEInkMode || paginationEnabled
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val effectiveCutoutInsets = if (isKompaktPreview) DisplayCutoutInsets.ZERO else cutoutInsets
    val symHorizontalCutoutDp = with(density) {
        maxOf(effectiveCutoutInsets.leftPx, effectiveCutoutInsets.rightPx)
            .coerceAtLeast(0)
            .toDp()
    }
    val canOpenExternalUrls = remember(context) { canResolveHttpViewIntent(context) }
    val currentPageData = paginatedDocument?.pages?.getOrNull(
        currentPage.coerceIn(0, (paginatedDocument.pageCount - 1).coerceAtLeast(0)),
    )
    val effectiveDualPane = isPaginated && (paginatedDocument?.layoutMetrics?.dualPane ?: isDualPane)
    val statusStripPage = resolveStatusStripPageIndex(
        currentPage = currentPage,
        pageCount = paginatedDocument?.pageCount ?: 0,
        dualPane = effectiveDualPane,
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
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
            val footerReservePx = with(density) { 56.dp.roundToPx() }

            LaunchedEffect(
                parsedDocument,
                viewportWidthPx,
                viewportHeightPx,
                formatting,
                effectiveCutoutInsets,
                isPaginated,
                isDualPane,
                density.density,
                density.fontScale,
            ) {
                if (parsedDocument != null && viewportWidthPx > 0 && viewportHeightPx > 0) {
                    onViewportMeasured(
                        viewportWidthPx,
                        viewportHeightPx,
                        density.density,
                        density.fontScale * density.density,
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
                    val latestLeftPage by rememberUpdatedState(leftPage)
                    val latestRightPage by rememberUpdatedState(rightPage)
                    val latestMetrics by rememberUpdatedState(metrics)
                    val latestCanOpenExternalUrls by rememberUpdatedState(canOpenExternalUrls)
                    val latestShowOverlay by rememberUpdatedState(showOverlay)
                    val latestOnPrevPage by rememberUpdatedState(onPrevPage)
                    val latestOnNextPage by rememberUpdatedState(onNextPage)
                    val latestOnToggleOverlay by rememberUpdatedState(onToggleOverlay)
                    val paints = rememberReaderDrawPaints(
                        inkArgb = colors.ink.toArgb(),
                        formatting = formatting,
                    )

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .eInkHorizontalSwipe(
                                threshold = 64.dp,
                                onSwipeLeft = onNextPage,
                                onSwipeRight = onPrevPage,
                            )
                            .eInkVerticalSwipe(
                                threshold = 56.dp,
                                onSwipeDown = onToggleOverlay,
                            )
                            .pointerInput(Unit) {
                                detectTapGestures { offset ->
                                    val activeMetrics = latestMetrics
                                    val handled = if (activeMetrics.dualPane) {
                                        val hit = resolveDualPaneTapTarget(
                                            tapX = offset.x,
                                            metrics = activeMetrics,
                                            hasRightPage = latestRightPage != null,
                                        )
                                        when (hit?.paneIndex) {
                                            0 -> tryHandlePageLinkOrEmbedTap(
                                                context = context,
                                                page = latestLeftPage,
                                                tapX = hit.localTapX,
                                                tapY = offset.y,
                                                showOverlay = latestShowOverlay,
                                                canOpenExternalUrls = latestCanOpenExternalUrls,
                                            )
                                            1 -> latestRightPage?.let { rp ->
                                                tryHandlePageLinkOrEmbedTap(
                                                    context = context,
                                                    page = rp,
                                                    tapX = hit.localTapX,
                                                    tapY = offset.y,
                                                    showOverlay = latestShowOverlay,
                                                    canOpenExternalUrls = latestCanOpenExternalUrls,
                                                )
                                            } ?: false
                                            else -> false
                                        }
                                    } else {
                                        tryHandlePageLinkOrEmbedTap(
                                            context = context,
                                            page = latestLeftPage,
                                            tapX = offset.x,
                                            tapY = offset.y,
                                            showOverlay = latestShowOverlay,
                                            canOpenExternalUrls = latestCanOpenExternalUrls,
                                        )
                                    }
                                    if (handled) {
                                        return@detectTapGestures
                                    }
                                    val third = size.width / 3f
                                    when {
                                        offset.x < third -> latestOnPrevPage()
                                        offset.x > third * 2f -> latestOnNextPage()
                                        else -> latestOnToggleOverlay()
                                    }
                                }
                            },
                    ) {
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
                                    onSaveFeedToLater = onSaveFeedToLater,
                                    onMarkFeedUnseen = onMarkFeedUnseen,
                                    onToggleFavorite = onToggleFavorite,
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
                                            onSaveFeedToLater = onSaveFeedToLater,
                                            onMarkFeedUnseen = onMarkFeedUnseen,
                                            onToggleFavorite = onToggleFavorite,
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
                                onSaveFeedToLater = onSaveFeedToLater,
                                onMarkFeedUnseen = onMarkFeedUnseen,
                                onToggleFavorite = onToggleFavorite,
                                horizontalActionBarInset = symHorizontalCutoutDp,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }

                else -> {
                    val activePaginated = paginatedDocument
                    val listState = rememberLazyListState()
                    var lastReportedScrollPage by remember(activePaginated, isPaginated) {
                        mutableIntStateOf(-1)
                    }
                    val latestCurrentPage by rememberUpdatedState(currentPage)
                    val latestOnScrollPageChanged by rememberUpdatedState(onScrollPageChanged)
                    val latestCanOpenExternalUrls by rememberUpdatedState(canOpenExternalUrls)
                    val latestShowOverlay by rememberUpdatedState(showOverlay)
                    val latestOnToggleOverlay by rememberUpdatedState(onToggleOverlay)
                    val paints = rememberReaderDrawPaints(
                        inkArgb = colors.ink.toArgb(),
                        formatting = formatting,
                    )
                    val bodyTextSizePx = (formatting.fontSizeSp * density.fontScale * density.density)
                        .coerceAtLeast(10f)
                    val paragraphGapPx = (bodyTextSizePx * 0.85f).roundToInt().coerceAtLeast(8)
                    val scrollBottomPadDp = maxOf(
                        16.dp,
                        with(density) { activePaginated.layoutMetrics.outerVerticalMarginPx.toDp() },
                    )
                    val scrollHorizPadDp = maxOf(
                        12.dp,
                        with(density) { activePaginated.layoutMetrics.outerHorizontalMarginPx.toDp() },
                        symHorizontalCutoutDp,
                    )

                    LaunchedEffect(activePaginated, isPaginated) {
                        val maxIdx = (activePaginated.pageCount - 1).coerceAtLeast(0)
                        val target = latestCurrentPage.coerceIn(0, maxIdx)
                        lastReportedScrollPage = target
                        if (listState.firstVisibleItemIndex != target) {
                            listState.scrollToItem(target)
                        }
                        snapshotFlow {
                            computeVisibleReaderPageIndex(
                                visibleItems = listState.layoutInfo.visibleItemsInfo.map {
                                    VisiblePageItemBounds(index = it.index, offset = it.offset, size = it.size)
                                },
                                viewportStartOffset = listState.layoutInfo.viewportStartOffset,
                                viewportEndOffset = listState.layoutInfo.viewportEndOffset,
                                canScrollForward = listState.canScrollForward,
                                pageCount = activePaginated.pageCount,
                            )
                        }
                            .distinctUntilChanged()
                            .collect { visiblePage ->
                                if (visiblePage != null && visiblePage != latestCurrentPage) {
                                    lastReportedScrollPage = visiblePage
                                    latestOnScrollPageChanged(visiblePage)
                                }
                            }
                    }

                    LaunchedEffect(currentPage, activePaginated, isPaginated) {
                        if (currentPage != lastReportedScrollPage && !listState.isScrollInProgress) {
                            val maxIdx = (activePaginated.pageCount - 1).coerceAtLeast(0)
                            val target = currentPage.coerceIn(0, maxIdx)
                            lastReportedScrollPage = target
                            listState.scrollToItem(target)
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTapGestures {
                                    latestOnToggleOverlay()
                                }
                            },
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            itemsIndexed(
                                items = activePaginated.pages,
                                key = { index, _ -> "page_$index" },
                            ) { index, page ->
                                if (page.items.isEmpty() && index > 0) {
                                    Spacer(modifier = Modifier.height(0.dp))
                                } else {
                                    val trimTopPx = if (index == 0) {
                                        0
                                    } else {
                                        page.items.minOfOrNull { it.yPx }
                                            ?: activePaginated.layoutMetrics.outerVerticalMarginPx
                                    }
                                    val topGapPx = if (index > 0 && page.items.isNotEmpty()) {
                                        val prevLastBlock = activePaginated.pages[index - 1]
                                            .items.lastOrNull()?.blockIndex
                                        val curFirstBlock = page.items.first().blockIndex
                                        if (prevLastBlock != null && prevLastBlock == curFirstBlock) {
                                            0
                                        } else {
                                            paragraphGapPx
                                        }
                                    } else {
                                        0
                                    }
                                    val pageContentHeightPx = if (page.items.isEmpty()) {
                                        page.contentBottomPx.coerceAtLeast(1)
                                    } else {
                                        (page.contentBottomPx - trimTopPx).coerceAtLeast(1)
                                    }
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
                                                .pointerInput(page, trimTopPx) {
                                                    detectTapGestures { offset ->
                                                        if (tryHandlePageLinkOrEmbedTap(
                                                                context = context,
                                                                page = page,
                                                                tapX = offset.x,
                                                                tapY = offset.y + trimTopPx,
                                                                showOverlay = latestShowOverlay,
                                                                canOpenExternalUrls = latestCanOpenExternalUrls,
                                                            )
                                                        ) {
                                                            return@detectTapGestures
                                                        }
                                                        latestOnToggleOverlay()
                                                    }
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
                                        onSaveFeedToLater = onSaveFeedToLater,
                                        onMarkFeedUnseen = onMarkFeedUnseen,
                                        onToggleFavorite = onToggleFavorite,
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

        EInkDivider(thickness = 1.dp)
        ReaderBottomStatusStrip(
            doc = doc,
            paginatedDocument = paginatedDocument,
            currentPage = statusStripPage,
            footerMetricMode = footerMetricMode,
            readingCharsPerMinute = readingCharsPerMinute,
            horizontalCutoutInset = symHorizontalCutoutDp,
            onCycleMode = onCycleFooterMetricMode,
        )
    }

        if (showOverlay) {
            val effectiveOverlayTopInset = if (isKompaktPreview) 0.dp else overlayTopInset
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(colors.background)
                    .pointerInput(Unit) {
                        detectTapGestures { /* Consume overlay taps */ }
                    },
            ) {
                if (effectiveOverlayTopInset > 0.dp) {
                    Spacer(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(effectiveOverlayTopInset),
                    )
                }
                ReaderTopOverlayBar(
                    title = doc?.title.orEmpty(),
                    horizontalCutoutInset = symHorizontalCutoutDp,
                    onBack = onBack,
                )
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(colors.background)
                    .pointerInput(Unit) {
                        detectTapGestures { /* Consume overlay taps */ }
                    },
            ) {
                if (showFormattingSheet) {
                    FormattingSheet(
                        formatting = formatting,
                        nightModeSetting = nightModeSetting,
                        nonEInkMode = nonEInkMode,
                        paginationEnabled = paginationEnabled,
                        supportsDualPane = supportsDualPane,
                        horizontalCutoutInset = symHorizontalCutoutDp,
                        onSetFontFamily = onSetFontFamily,
                        onSetFontSizeSp = onSetFontSizeSp,
                        onSetLineHeightMultiplier = onSetLineHeightMultiplier,
                        onSetHorizontalMarginDp = onSetHorizontalMarginDp,
                        onSetVerticalMarginDp = onSetVerticalMarginDp,
                        onSetJustified = onSetJustified,
                        onSetDualPane = onSetDualPane,
                        onSetNightModeSetting = onSetNightModeSetting,
                        onSetPaginationEnabled = onSetPaginationEnabled,
                    )
                }
                EInkDivider(thickness = 2.dp)
                ReaderBottomOverlayBar(
                    doc = doc,
                    hasToc = doc?.isBook == true && !parsedDocument?.toc.isNullOrEmpty(),
                    showFormattingSheet = showFormattingSheet,
                    confirmAction = confirmAction,
                    horizontalCutoutInset = symHorizontalCutoutDp,
                    onOpenToc = onOpenToc,
                    onToggleFormatting = onToggleFormattingSheet,
                    onRequestConfirm = { onRequestConfirmAction(null) },
                    onConfirm = onConfirmPendingAction,
                    onCancel = onCancelConfirmAction,
                    onSaveFeedToLater = onSaveFeedToLater,
                    onMarkFeedUnseen = onMarkFeedUnseen,
                    onToggleFavorite = onToggleFavorite,
                )
            }
        }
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
    loadAnimatedMediaFile: suspend (String, String?) -> File?,
    onConfirmPendingAction: () -> Unit,
    onSaveFeedToLater: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit,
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
                onSaveFeedToLater = onSaveFeedToLater,
                onMarkFeedUnseen = onMarkFeedUnseen,
                onToggleFavorite = onToggleFavorite,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 12.dp + horizontalActionBarInset, vertical = 4.dp),
            )
        }
    }
}

internal data class DualPaneTapTarget(
    val paneIndex: Int,
    val localTapX: Float,
)

internal fun resolveDualPaneTapTarget(
    tapX: Float,
    metrics: PageLayoutMetrics,
    hasRightPage: Boolean,
): DualPaneTapTarget? {
    if (!metrics.dualPane || !tapX.isFinite()) return null
    val leftStart = metrics.outerHorizontalMarginPx.toFloat()
    val leftEnd = leftStart + metrics.paneWidthPx.toFloat()
    if (tapX in leftStart..leftEnd) {
        return DualPaneTapTarget(paneIndex = 0, localTapX = tapX - leftStart)
    }
    if (!hasRightPage) return null
    val rightStart = leftEnd + metrics.centerGutterPx.toFloat()
    val rightEnd = rightStart + metrics.paneWidthPx.toFloat()
    if (tapX in rightStart..rightEnd) {
        return DualPaneTapTarget(paneIndex = 1, localTapX = tapX - rightStart)
    }
    return null
}

internal fun resolveStatusStripPageIndex(
    currentPage: Int,
    pageCount: Int,
    dualPane: Boolean,
): Int {
    if (pageCount <= 0) return 0
    val lastIdx = pageCount - 1
    if (!dualPane) return currentPage.coerceIn(0, lastIdx)
    val spreadStart = (currentPage.coerceIn(0, lastIdx)).let { it - (it % 2) }
    return minOf(spreadStart + 1, lastIdx)
}

internal data class VisiblePageItemBounds(
    val index: Int,
    val offset: Int,
    val size: Int,
)

internal fun computeVisibleReaderPageIndex(
    visibleItems: List<VisiblePageItemBounds>,
    viewportStartOffset: Int,
    viewportEndOffset: Int,
    canScrollForward: Boolean,
    pageCount: Int,
): Int? {
    if (pageCount <= 0 || visibleItems.isEmpty()) return null
    val maxPageIdx = pageCount - 1
    if (!canScrollForward && visibleItems.any { it.index >= maxPageIdx }) {
        return maxPageIdx
    }
    val viewportCenter = (viewportStartOffset + viewportEndOffset) / 2
    val centered = visibleItems.firstOrNull { item ->
        item.index <= maxPageIdx &&
            item.offset <= viewportCenter &&
            item.offset + item.size >= viewportCenter
    }
    return (centered ?: visibleItems.firstOrNull { it.index <= maxPageIdx })
        ?.index
        ?.coerceIn(0, maxPageIdx)
}

private data class ReaderDrawPaints(
    val inkArgb: Int,
    val badgeTextPaint: Paint,
    val fallbackTextPaint: TextPaint,
    val embedMetrics: EmbedCardMetrics,
    val embedProviderPaint: TextPaint,
    val embedTitlePaint: TextPaint,
    val embedUrlPaint: TextPaint,
)

@Composable
private fun rememberReaderDrawPaints(
    inkArgb: Int,
    formatting: ReaderFormatting,
): ReaderDrawPaints {
    val density = LocalDensity.current
    val badgeTextPaint = remember(inkArgb, density.density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = with(density) { 10.sp.toPx() }
        }
    }
    val fallbackTextPaint = remember(inkArgb, density.density) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = with(density) { 12.sp.toPx() }
        }
    }
    val bodyTextSizePx = (formatting.fontSizeSp * density.fontScale * density.density)
        .coerceAtLeast(10f)
    val embedMetrics = remember(bodyTextSizePx, density.density) {
        EmbedCardMetrics.from(bodyTextSizePx, density.density)
    }
    val embedProviderPaint = remember(inkArgb, embedMetrics.smallTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = embedMetrics.smallTextSizePx
        }
    }
    val embedTitlePaint = remember(inkArgb, embedMetrics.titleTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = embedMetrics.titleTextSizePx
        }
    }
    val embedUrlPaint = remember(inkArgb, embedMetrics.smallTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textSize = embedMetrics.smallTextSizePx
        }
    }
    return remember(
        inkArgb,
        badgeTextPaint,
        fallbackTextPaint,
        embedMetrics,
        embedProviderPaint,
        embedTitlePaint,
        embedUrlPaint,
    ) {
        ReaderDrawPaints(
            inkArgb = inkArgb,
            badgeTextPaint = badgeTextPaint,
            fallbackTextPaint = fallbackTextPaint,
            embedMetrics = embedMetrics,
            embedProviderPaint = embedProviderPaint,
            embedTitlePaint = embedTitlePaint,
            embedUrlPaint = embedUrlPaint,
        )
    }
}

private fun tryHandlePageLinkOrEmbedTap(
    context: Context,
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
    showOverlay: Boolean,
    canOpenExternalUrls: Boolean,
): Boolean {
    if (showOverlay || !canOpenExternalUrls) return false
    val embedHit = page.items
        .filterIsInstance<PageSlice.EmbedSlice>()
        .firstOrNull { slice ->
            tapX >= slice.xPx &&
                tapX <= slice.xPx + slice.widthPx &&
                tapY >= slice.yPx &&
                tapY <= slice.yPx + slice.heightPx
        }
    if (embedHit != null && tryOpenExternalUrl(context, embedHit.url)) {
        return true
    }
    val textLinkUrl = page.items
        .filterIsInstance<PageSlice.TextSlice>()
        .firstNotNullOfOrNull { slice ->
            AndroidStaticLayoutMeasurer.findLinkUrlAt(slice, tapX, tapY)
        }
    return textLinkUrl != null && tryOpenExternalUrl(context, textLinkUrl)
}

@Composable
private fun ReaderPageView(
    page: RenderedPage,
    trimTopPx: Int,
    nonEInkMode: Boolean,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    paints: ReaderDrawPaints,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?) -> File?,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val pageImagePaths = remember(page) {
        page.items
            .mapNotNull { slice ->
                when (slice) {
                    is PageSlice.ImageSlice -> slice.localPath
                    is PageSlice.EmbedSlice -> slice.thumbnailLocalPath
                    else -> null
                }
            }
            .distinct()
    }

    val warmBitmaps = remember(pageImagePaths, nonEInkMode) {
        buildMap {
            for (path in pageImagePaths) {
                peekInlineImageBitmap(path)?.let { bmp ->
                    put(path, bmp.asImageBitmap())
                }
            }
        }
    }

    val decodedImages by produceState<Map<String, ImageBitmap>>(
        initialValue = warmBitmaps,
        key1 = pageImagePaths,
        key2 = nonEInkMode,
    ) {
        if (pageImagePaths.isEmpty()) {
            value = emptyMap()
        } else {
            val missingPaths = pageImagePaths.filterNot { it in warmBitmaps }
            if (missingPaths.isEmpty()) {
                value = warmBitmaps
            } else {
                val loadedMissing = withContext(Dispatchers.IO) {
                    buildMap {
                        for (path in missingPaths) {
                            loadInlineImageBitmap(path)?.let { bmp ->
                                put(path, bmp.asImageBitmap())
                            }
                        }
                    }
                }
                value = warmBitmaps + loadedMissing
            }
        }
    }

    val pageAccessibilitySummary = remember(page) {
        page.items
            .mapNotNull { slice ->
                when (slice) {
                    is PageSlice.TextSlice -> slice.plainTextSlice.trim().takeIf { it.isNotEmpty() }
                    is PageSlice.ImageSlice -> slice.alt?.trim()?.takeIf { it.isNotEmpty() }
                    is PageSlice.RuleSlice -> null
                    is PageSlice.EmbedSlice -> listOfNotNull(
                        slice.providerLabel,
                        slice.title?.trim()?.takeIf { it.isNotEmpty() },
                        slice.displayUrl,
                    ).joinToString(": ")
                }
            }
            .joinToString("\n")
            .ifBlank { "Empty page" }
    }

    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .semantics { contentDescription = pageAccessibilitySummary },
        ) {
            translate(left = 0f, top = -trimTopPx.toFloat()) {
                for (run in computePageQuoteBarRuns(page.items)) {
                    drawRect(
                        color = colors.ink,
                        topLeft = Offset(run.xPx.toFloat(), run.topPx.toFloat()),
                        size = Size(run.widthPx.toFloat(), (run.bottomPx - run.topPx).toFloat()),
                    )
                }
                val nativeCanvas = drawContext.canvas.nativeCanvas
                for (slice in page.items) {
                    when (slice) {
                        is PageSlice.TextSlice -> {
                            AndroidStaticLayoutMeasurer.drawTextSlice(
                                canvas = nativeCanvas,
                                slice = slice,
                                textColorArgb = paints.inkArgb,
                            )
                        }

                        is PageSlice.RuleSlice -> {
                            val midY = slice.yPx + slice.heightPx * 0.5f
                            drawLine(
                                color = colors.ink,
                                start = Offset(slice.xPx.toFloat(), midY),
                                end = Offset((slice.xPx + slice.widthPx).toFloat(), midY),
                                strokeWidth = slice.heightPx.toFloat().coerceAtLeast(1f),
                            )
                        }

                        is PageSlice.ImageSlice -> {
                            val img = slice.localPath?.let { decodedImages[it] }
                            if (img != null) {
                                drawImage(
                                    image = img,
                                    dstOffset = IntOffset(slice.xPx, slice.yPx),
                                    dstSize = IntSize(slice.widthPx, slice.heightPx),
                                )
                                if (slice.isAnimated && !nonEInkMode && slice.widthPx >= 64 && slice.heightPx >= 40) {
                                    val insetPx = 6.dp.toPx()
                                    val borderPx = 1.dp.toPx()
                                    val hPadPx = 5.dp.toPx()
                                    val vPadPx = 3.dp.toPx()
                                    val textWidth = paints.badgeTextPaint.measureText("GIF")
                                    val fm = paints.badgeTextPaint.fontMetrics
                                    val textHeight = fm.descent - fm.ascent
                                    val badgeW = (textWidth + hPadPx * 2f)
                                        .coerceAtMost((slice.widthPx - insetPx * 2f).coerceAtLeast(1f))
                                    val badgeH = (textHeight + vPadPx * 2f)
                                        .coerceAtMost((slice.heightPx - insetPx * 2f).coerceAtLeast(1f))
                                    val left = slice.xPx + slice.widthPx - insetPx - badgeW
                                    val top = slice.yPx + slice.heightPx - insetPx - badgeH
                                    drawRect(
                                        color = colors.background,
                                        topLeft = Offset(left, top),
                                        size = Size(badgeW, badgeH),
                                    )
                                    drawRect(
                                        color = colors.ink,
                                        topLeft = Offset(left, top),
                                        size = Size(badgeW, badgeH),
                                        style = Stroke(width = borderPx),
                                    )
                                    val textX = left + (badgeW - textWidth) * 0.5f
                                    val textY = top + (badgeH - textHeight) * 0.5f - fm.ascent
                                    nativeCanvas.drawText("GIF", textX, textY, paints.badgeTextPaint)
                                }
                            } else {
                                val strokePx = 1.dp.toPx()
                                val halfStroke = strokePx * 0.5f
                                val rectW = (slice.widthPx.toFloat() - strokePx).coerceAtLeast(1f)
                                val rectH = (slice.heightPx.toFloat() - strokePx).coerceAtLeast(1f)
                                drawRect(
                                    color = colors.ink,
                                    topLeft = Offset(slice.xPx + halfStroke, slice.yPx + halfStroke),
                                    size = Size(rectW, rectH),
                                    style = Stroke(width = strokePx),
                                )
                                val label = slice.alt?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: if (slice.isAnimated) "GIF unavailable offline" else "Image unavailable offline"
                                val padPx = 8.dp.toPx().toInt()
                                val availW = (slice.widthPx - padPx * 2).coerceAtLeast(0)
                                val availH = (slice.heightPx - padPx * 2).coerceAtLeast(0)
                                if (availW >= 16 && availH >= 14) {
                                    val lineHeight = (
                                        paints.fallbackTextPaint.fontMetrics.descent -
                                            paints.fallbackTextPaint.fontMetrics.ascent
                                        ).coerceAtLeast(1f)
                                    val maxLines = (availH / lineHeight).toInt().coerceIn(1, 4)
                                    val layout = StaticLayout.Builder
                                        .obtain(label, 0, label.length, paints.fallbackTextPaint, availW)
                                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                                        .setMaxLines(maxLines)
                                        .setEllipsize(TextUtils.TruncateAt.END)
                                        .build()
                                    val textTop = slice.yPx + ((slice.heightPx - layout.height) * 0.5f)
                                        .coerceAtLeast(padPx.toFloat())
                                    nativeCanvas.save()
                                    nativeCanvas.clipRect(
                                        slice.xPx + padPx,
                                        slice.yPx + padPx,
                                        slice.xPx + slice.widthPx - padPx,
                                        slice.yPx + slice.heightPx - padPx,
                                    )
                                    nativeCanvas.translate((slice.xPx + padPx).toFloat(), textTop)
                                    layout.draw(nativeCanvas)
                                    nativeCanvas.restore()
                                }
                            }
                        }

                        is PageSlice.EmbedSlice -> {
                            drawEmbedSlice(
                                slice = slice,
                                thumbnail = slice.thumbnailLocalPath?.let { decodedImages[it] },
                                metrics = paints.embedMetrics,
                                canOpenExternalUrls = canOpenExternalUrls,
                                backgroundColor = colors.background,
                                inkColor = colors.ink,
                                providerPaint = paints.embedProviderPaint,
                                titlePaint = paints.embedTitlePaint,
                                urlPaint = paints.embedUrlPaint,
                            )
                        }
                    }
                }
            }
        }

        if (nonEInkMode) {
            val animatedSlices = page.items
                .filterIsInstance<PageSlice.ImageSlice>()
                .filter { it.isAnimated }
            for (slice in animatedSlices) {
                key(slice.blockIndex, slice.src) {
                    AnimatedGifSliceOverlay(
                        slice = slice,
                        yOffsetPx = -trimTopPx,
                        shouldPlay = shouldPlayAnimation,
                        loadAnimatedMediaFile = loadAnimatedMediaFile,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReaderStatusBox(
    title: String,
    message: String,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (title.isNotBlank()) {
            BasicText(
                text = title,
                style = EInkTypography.rowTitle.copy(
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(10.dp))
        }
        BasicText(
            text = message,
            style = EInkTypography.body.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

@Composable
private fun ReaderErrorBox(
    message: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(
            text = message,
            style = EInkTypography.body.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            EInkButton(
                text = "Retry",
                onClick = onRetry,
                filled = true,
                minHeight = 42.dp,
                modifier = Modifier.defaultMinSize(minWidth = 96.dp),
            )
            EInkButton(
                text = "Back",
                onClick = onBack,
                filled = false,
                minHeight = 42.dp,
                modifier = Modifier.defaultMinSize(minWidth = 96.dp),
            )
        }
    }
}

@Composable
private fun FinalPageInlineActionBar(
    doc: ReaderDocumentEntity,
    onCompleteAction: () -> Unit,
    onSaveFeedToLater: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val buttonLabel = when {
        doc.isBook -> "Mark Book Finished"
        doc.isArchived -> "Move to Later"
        else -> "Archive Article"
    }

    val feedButtonTextStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold)

    Box(
        modifier = modifier.background(colors.background),
        contentAlignment = Alignment.Center,
    ) {
        if (doc.isFeed) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EInkButton(
                    text = "Save to Later",
                    onClick = onSaveFeedToLater,
                    filled = true,
                    minHeight = 40.dp,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                    textStyle = feedButtonTextStyle,
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Mark Unseen",
                    onClick = onMarkFeedUnseen,
                    filled = false,
                    minHeight = 40.dp,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                    textStyle = feedButtonTextStyle,
                    modifier = Modifier.weight(1f),
                )
                EInkIconButton(
                    contentDescription = if (doc.isFavorite) "Remove from favorites" else "Add to favorites",
                    onClick = onToggleFavorite,
                    buttonSize = 40.dp,
                    modifier = Modifier.size(40.dp),
                ) { fgColor ->
                    HeartGlyph(
                        filled = doc.isFavorite,
                        color = fgColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EInkIconButton(
                    contentDescription = if (doc.isFavorite) "Remove from favorites" else "Add to favorites",
                    onClick = onToggleFavorite,
                    buttonSize = 40.dp,
                    modifier = Modifier.size(40.dp),
                ) { fgColor ->
                    HeartGlyph(
                        filled = doc.isFavorite,
                        color = fgColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
                EInkButton(
                    text = buttonLabel,
                    onClick = onCompleteAction,
                    filled = false,
                    minHeight = 40.dp,
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun ReaderTopOverlayBar(
    title: String,
    horizontalCutoutInset: Dp = 0.dp,
    onBack: () -> Unit,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .background(colors.background)
            .padding(horizontal = 10.dp + horizontalCutoutInset, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .eInkClickable(
                    contentDescription = "Back",
                    onClick = onBack,
                ),
            contentAlignment = Alignment.Center,
        ) {
            BackArrowGlyph(
                color = colors.ink,
                modifier = Modifier.size(16.dp),
            )
        }
        BasicText(
            text = title,
            style = EInkTypography.headerTitle.copy(color = colors.ink),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
    EInkDivider(thickness = 2.dp)
}

@Composable
private fun ReaderBottomOverlayBar(
    doc: ReaderDocumentEntity?,
    hasToc: Boolean,
    showFormattingSheet: Boolean,
    confirmAction: ConfirmAction,
    horizontalCutoutInset: Dp = 0.dp,
    onOpenToc: () -> Unit,
    onToggleFormatting: () -> Unit,
    onRequestConfirm: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onSaveFeedToLater: () -> Unit,
    onMarkFeedUnseen: () -> Unit,
    onToggleFavorite: () -> Unit = {},
) {
    val colors = EInkTheme.colors
    val isFeedDoc = doc?.isFeed == true

    if (!isFeedDoc && confirmAction != ConfirmAction.NONE && doc != null) {
        ConfirmActionPromptRow(
            promptText = confirmPromptLabel(doc, confirmAction),
            promptStyle = EInkTypography.headerTitle.copy(color = colors.ink),
            buttonMinHeight = 36.dp,
            buttonMinWidth = 56.dp,
            buttonContentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            buttonTextStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
            fillPromptWeight = true,
            promptModifier = Modifier.padding(start = 2.dp),
            rowModifier = Modifier
                .defaultMinSize(minHeight = 52.dp)
                .background(colors.background)
                .padding(horizontal = 10.dp + horizontalCutoutInset, vertical = 7.dp),
            onConfirm = onConfirm,
            onCancel = onCancel,
        )
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 52.dp)
                .background(colors.background)
                .padding(horizontal = 10.dp + horizontalCutoutInset, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
        ) {
            if (hasToc) {
                EInkIconButton(
                    contentDescription = "Table of contents",
                    onClick = onOpenToc,
                    buttonSize = 40.dp,
                    modifier = Modifier.size(40.dp),
                ) { fgColor ->
                    TocListGlyph(
                        color = fgColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            EInkButton(
                text = "Aa",
                contentDescription = "Formatting options",
                onClick = onToggleFormatting,
                filled = showFormattingSheet,
                minHeight = 40.dp,
                borderWidth = 2.dp,
                contentPadding = PaddingValues(0.dp),
                textStyle = EInkTypography.button.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.size(40.dp),
            )
            EInkIconButton(
                contentDescription = if (doc?.isFavorite == true) "Remove from favorites" else "Add to favorites",
                onClick = onToggleFavorite,
                enabled = doc != null,
                buttonSize = 40.dp,
                modifier = Modifier.size(40.dp),
            ) { fgColor ->
                HeartGlyph(
                    filled = doc?.isFavorite == true,
                    color = fgColor,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (isFeedDoc) {
                EInkIconButton(
                    contentDescription = "Save to Later",
                    onClick = onSaveFeedToLater,
                    buttonSize = 40.dp,
                    modifier = Modifier.size(40.dp),
                ) { fgColor ->
                    ClockGlyph(
                        color = fgColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
                EInkIconButton(
                    contentDescription = "Mark Unseen",
                    onClick = onMarkFeedUnseen,
                    buttonSize = 40.dp,
                    modifier = Modifier.size(40.dp),
                ) { fgColor ->
                    EyeOffGlyph(
                        color = fgColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                EInkIconButton(
                    contentDescription = when {
                        doc?.isBook == true -> "Mark book finished"
                        doc?.isArchived == true -> "Move article to Later"
                        else -> "Archive article"
                    },
                    onClick = onRequestConfirm,
                    enabled = doc != null,
                    buttonSize = 40.dp,
                    modifier = Modifier.size(40.dp),
                ) { fgColor ->
                    CheckmarkGlyph(
                        color = fgColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReaderBottomStatusStrip(
    doc: ReaderDocumentEntity?,
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    footerMetricMode: com.epod.reader.engine.ReaderFooterMetricMode,
    readingCharsPerMinute: Float,
    horizontalCutoutInset: Dp = 0.dp,
    onCycleMode: () -> Unit,
) {
    val colors = EInkTheme.colors
    val totalPages = paginatedDocument?.pageCount?.coerceAtLeast(1) ?: 1
    val safeIndex = currentPage.coerceIn(0, totalPages - 1)
    val pageData = paginatedDocument?.pages?.getOrNull(safeIndex)
    val leftLabel = pageData?.activeChapterTitle
        ?: doc?.sourceName?.ifBlank { doc.author }?.ifBlank { doc.title }
        ?: ""
    val rightLabel = if (paginatedDocument != null) {
        EInkFormatters.formatReaderFooterRightLabel(
            doc = doc,
            paginated = paginatedDocument,
            pageIndex = safeIndex,
            mode = footerMetricMode,
            charsPerMinute = readingCharsPerMinute,
        )
    } else {
        "—"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .background(colors.background)
            .eInkClickable(
                contentDescription = "Reading progress: $rightLabel. Tap to cycle page and time metrics.",
                onClick = onCycleMode,
            )
            .padding(horizontal = 12.dp + horizontalCutoutInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BasicText(
            text = leftLabel,
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontSize = 11.sp,
                lineHeight = 14.sp,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = rightLabel,
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun AnimatedGifSliceOverlay(
    slice: PageSlice.ImageSlice,
    yOffsetPx: Int = 0,
    shouldPlay: Boolean,
    loadAnimatedMediaFile: suspend (String, String?) -> File?,
) {
    val density = LocalDensity.current
    val drawable by produceState<AnimatedImageDrawable?>(
        initialValue = null,
        slice.src,
        slice.localPath,
        slice.widthPx,
        slice.heightPx,
    ) {
        value = withContext(Dispatchers.IO) {
            val file = loadAnimatedMediaFile(slice.src, slice.localPath) ?: return@withContext null
            runCatching {
                val source = ImageDecoder.createSource(file)
                val decoded = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val targetW = slice.widthPx.coerceAtLeast(1)
                    val targetH = slice.heightPx.coerceAtLeast(1)
                    if (info.size.width > targetW * 2 || info.size.height > targetH * 2) {
                        decoder.setTargetSize(targetW, targetH)
                    }
                }
                (decoded as? AnimatedImageDrawable)?.apply {
                    repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                }
            }.getOrNull()
        }
    }

    DisposableEffect(drawable) {
        onDispose {
            drawable?.stop()
        }
    }

    DisposableEffect(drawable, shouldPlay) {
        val current = drawable
        if (current != null) {
            if (shouldPlay) {
                current.start()
            } else {
                current.stop()
            }
        }
        onDispose {
            current?.stop()
        }
    }

    val activeDrawable = drawable
    if (activeDrawable != null) {
        AndroidView(
            factory = { ctx ->
                ImageView(ctx).apply {
                    isClickable = false
                    isLongClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    scaleType = ImageView.ScaleType.FIT_XY
                    setImageDrawable(activeDrawable)
                }
            },
            update = { view ->
                if (view.drawable !== activeDrawable) {
                    view.setImageDrawable(activeDrawable)
                }
                if (shouldPlay) {
                    activeDrawable.start()
                } else {
                    activeDrawable.stop()
                }
            },
            modifier = Modifier
                .offset { IntOffset(slice.xPx, slice.yPx + yOffsetPx) }
                .size(
                    width = with(density) { slice.widthPx.toDp() },
                    height = with(density) { slice.heightPx.toDp() },
                ),
        )
    }
}

private fun DrawScope.drawEmbedSlice(
    slice: PageSlice.EmbedSlice,
    thumbnail: ImageBitmap?,
    metrics: EmbedCardMetrics,
    canOpenExternalUrls: Boolean,
    backgroundColor: Color,
    inkColor: Color,
    providerPaint: TextPaint,
    titlePaint: TextPaint,
    urlPaint: TextPaint,
) {
    val cardLeft = slice.xPx.toFloat()
    val cardTop = slice.yPx.toFloat()
    val cardWidth = slice.widthPx.toFloat().coerceAtLeast(1f)
    val cardHeight = slice.heightPx.toFloat().coerceAtLeast(1f)
    val nativeCanvas = drawContext.canvas.nativeCanvas

    drawRect(
        color = backgroundColor,
        topLeft = Offset(cardLeft, cardTop),
        size = Size(cardWidth, cardHeight),
    )

    if (slice.thumbnailHeightPx > 0) {
        val dstW = slice.widthPx.coerceAtLeast(1)
        val dstH = slice.thumbnailHeightPx.coerceAtLeast(1)
        if (thumbnail != null && thumbnail.width > 0 && thumbnail.height > 0) {
            val srcW = thumbnail.width
            val srcH = thumbnail.height
            val dstAspect = dstW.toFloat() / dstH.toFloat()
            val srcAspect = srcW.toFloat() / srcH.toFloat()
            val cropW: Int
            val cropH: Int
            val cropX: Int
            val cropY: Int
            if (srcAspect > dstAspect) {
                cropH = srcH
                cropW = (srcH * dstAspect).roundToInt().coerceIn(1, srcW)
                cropX = ((srcW - cropW) / 2).coerceAtLeast(0)
                cropY = 0
            } else {
                cropW = srcW
                cropH = (srcW / dstAspect).roundToInt().coerceIn(1, srcH)
                cropX = 0
                cropY = ((srcH - cropH) / 2).coerceAtLeast(0)
            }
            drawImage(
                image = thumbnail,
                srcOffset = IntOffset(cropX, cropY),
                srcSize = IntSize(cropW, cropH),
                dstOffset = IntOffset(slice.xPx, slice.yPx),
                dstSize = IntSize(dstW, dstH),
            )
        }

        val cx = cardLeft + cardWidth * 0.5f
        val cy = cardTop + dstH * 0.5f
        val radiusPx = 20.dp.toPx().coerceAtMost(minOf(dstW, dstH) * 0.38f)
        if (radiusPx >= 6f) {
            drawCircle(
                color = backgroundColor,
                radius = radiusPx,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = inkColor,
                radius = radiusPx,
                center = Offset(cx, cy),
                style = Stroke(width = 2.dp.toPx()),
            )
            val triR = radiusPx * 0.44f
            val shiftX = radiusPx * 0.08f
            val playPath = Path().apply {
                moveTo(cx - triR * 0.65f + shiftX, cy - triR * 0.85f)
                lineTo(cx + triR + shiftX, cy)
                lineTo(cx - triR * 0.65f + shiftX, cy + triR * 0.85f)
                close()
            }
            drawPath(path = playPath, color = inkColor)
        }

        val dividerY = (slice.yPx + slice.thumbnailHeightPx).toFloat()
        drawLine(
            color = inkColor,
            start = Offset(cardLeft, dividerY),
            end = Offset(cardLeft + cardWidth, dividerY),
            strokeWidth = 1.dp.toPx(),
        )
    }

    val textBandTop = slice.yPx + slice.thumbnailHeightPx
    val textBandBottom = slice.yPx + slice.heightPx
    if (textBandBottom > textBandTop) {
        val pad = slice.paddingPx.coerceAtLeast(1)
        val innerW = (slice.widthPx - pad * 2).coerceAtLeast(24)
        val innerLeft = slice.xPx + pad
        var rowY = textBandTop + pad

        nativeCanvas.save()
        nativeCanvas.clipRect(slice.xPx, textBandTop, slice.xPx + slice.widthPx, textBandBottom)

        // Row 1: Provider header + optional kind glyph + external-link arrow
        val row1MidY = rowY + metrics.smallLinePx * 0.5f
        var iconAdvance = 0f
        when (slice.kind) {
            EmbedKind.YOUTUBE,
            EmbedKind.VIMEO,
            EmbedKind.VIDEO,
            -> {
                val iconH = metrics.smallTextSizePx * 0.72f
                val iconW = iconH * 0.85f
                val halfH = iconH * 0.5f
                val leftX = innerLeft.toFloat()
                val iconPath = Path().apply {
                    moveTo(leftX, row1MidY - halfH)
                    lineTo(leftX + iconW, row1MidY)
                    lineTo(leftX, row1MidY + halfH)
                    close()
                }
                drawPath(path = iconPath, color = inkColor)
                iconAdvance = iconW + 4.dp.toPx()
            }

            EmbedKind.SPOTIFY,
            EmbedKind.AUDIO,
            -> {
                val barW = 1.5.dp.toPx()
                val barGap = 1.5.dp.toPx()
                val maxBarH = metrics.smallTextSizePx * 0.78f
                val heights = floatArrayOf(0.45f, 0.88f, 0.62f)
                var bx = innerLeft.toFloat()
                for (ratio in heights) {
                    val bh = (maxBarH * ratio).coerceAtLeast(2f)
                    drawRect(
                        color = inkColor,
                        topLeft = Offset(bx, row1MidY - bh * 0.5f),
                        size = Size(barW, bh),
                    )
                    bx += barW + barGap
                }
                iconAdvance = heights.size * barW + (heights.size - 1) * barGap + 4.dp.toPx()
            }

            EmbedKind.TWITTER,
            EmbedKind.GENERIC,
            -> Unit
        }

        val arrowReserve = if (canOpenExternalUrls) 14.dp.toPx() else 0f
        if (canOpenExternalUrls) {
            val arrowSize = 10.dp.toPx()
            val strokePx = 1.5.dp.toPx()
            val arrowRight = (slice.xPx + slice.widthPx - pad).toFloat()
            val arrowLeft = arrowRight - arrowSize
            val arrowTop = row1MidY - arrowSize * 0.5f
            val arrowBottom = arrowTop + arrowSize
            drawLine(
                color = inkColor,
                start = Offset(arrowLeft + 1.dp.toPx(), arrowBottom - 1.dp.toPx()),
                end = Offset(arrowRight, arrowTop),
                strokeWidth = strokePx,
                cap = StrokeCap.Square,
            )
            drawLine(
                color = inkColor,
                start = Offset(arrowRight - arrowSize * 0.58f, arrowTop),
                end = Offset(arrowRight, arrowTop),
                strokeWidth = strokePx,
                cap = StrokeCap.Square,
            )
            drawLine(
                color = inkColor,
                start = Offset(arrowRight, arrowTop),
                end = Offset(arrowRight, arrowTop + arrowSize * 0.58f),
                strokeWidth = strokePx,
                cap = StrokeCap.Square,
            )
        }

        val providerAvailW = (innerW.toFloat() - iconAdvance - arrowReserve).coerceAtLeast(12f)
        val providerLabel = TextUtils.ellipsize(
            slice.providerLabel.uppercase(Locale.US),
            providerPaint,
            providerAvailW,
            TextUtils.TruncateAt.END,
        )
        val pFm = providerPaint.fontMetrics
        val pBaseline = rowY + (metrics.smallLinePx - (pFm.descent - pFm.ascent)) * 0.5f - pFm.ascent
        nativeCanvas.drawText(
            providerLabel,
            0,
            providerLabel.length,
            innerLeft + iconAdvance,
            pBaseline,
            providerPaint,
        )
        rowY += metrics.smallLinePx

        // Row 2: Optional title
        val titleText = slice.title?.trim()
        if (!titleText.isNullOrEmpty() && slice.titleMaxLines > 0) {
            val titleLayout = StaticLayout.Builder
                .obtain(titleText, 0, titleText.length, titlePaint, innerW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setMaxLines(slice.titleMaxLines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setIncludePad(false)
                .build()
            nativeCanvas.save()
            nativeCanvas.translate(innerLeft.toFloat(), rowY.toFloat())
            titleLayout.draw(nativeCanvas)
            nativeCanvas.restore()
            rowY += slice.titleMaxLines * metrics.titleLinePx
        }

        // Row 3: Display URL
        val urlLabel = TextUtils.ellipsize(
            slice.displayUrl,
            urlPaint,
            innerW.toFloat(),
            TextUtils.TruncateAt.END,
        )
        val uFm = urlPaint.fontMetrics
        val uBaseline = rowY + (metrics.smallLinePx - (uFm.descent - uFm.ascent)) * 0.5f - uFm.ascent
        nativeCanvas.drawText(
            urlLabel,
            0,
            urlLabel.length,
            innerLeft.toFloat(),
            uBaseline,
            urlPaint,
        )

        nativeCanvas.restore()
    }

    val borderPx = 1.5.dp.toPx()
    val halfBorder = borderPx * 0.5f
    drawRect(
        color = inkColor,
        topLeft = Offset(cardLeft + halfBorder, cardTop + halfBorder),
        size = Size(
            (cardWidth - borderPx).coerceAtLeast(1f),
            (cardHeight - borderPx).coerceAtLeast(1f),
        ),
        style = Stroke(width = borderPx),
    )
}

private fun canResolveHttpViewIntent(context: Context): Boolean {
    val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
    }
    return queryViewActivities(context, probe).isNotEmpty()
}

private fun tryOpenExternalUrl(context: Context, rawUrl: String): Boolean {
    val uri = runCatching { Uri.parse(rawUrl.trim()) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
    if (scheme != "http" && scheme != "https") return false
    if (uri.host.isNullOrBlank()) return false
    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        if (!hasActivityContext(context)) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    if (queryViewActivities(context, intent).isEmpty()) return false
    return runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}

private fun hasActivityContext(context: Context): Boolean =
    generateSequence(context) { (it as? ContextWrapper)?.baseContext }.any { it is Activity }

private fun queryViewActivities(context: Context, intent: Intent): List<ResolveInfo> {
    val pm = context.packageManager
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.queryIntentActivities(
            intent,
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
        )
    } else {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    }
}

@Composable
private fun ConfirmActionPromptRow(
    promptText: String,
    promptStyle: TextStyle,
    buttonMinHeight: Dp,
    buttonMinWidth: Dp,
    buttonContentPadding: PaddingValues,
    buttonTextStyle: TextStyle = EInkTypography.button,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(8.dp),
    fillPromptWeight: Boolean = true,
    promptModifier: Modifier = Modifier,
    rowModifier: Modifier = Modifier,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    Row(
        modifier = rowModifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = horizontalArrangement,
    ) {
        BasicText(
            text = promptText,
            style = promptStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = promptModifier.weight(1f, fill = fillPromptWeight),
        )
        EInkButton(
            text = "Yes",
            onClick = onConfirm,
            filled = true,
            minHeight = buttonMinHeight,
            contentPadding = buttonContentPadding,
            textStyle = buttonTextStyle,
            modifier = Modifier.defaultMinSize(minWidth = buttonMinWidth),
        )
        EInkButton(
            text = "No",
            onClick = onCancel,
            filled = false,
            minHeight = buttonMinHeight,
            contentPadding = buttonContentPadding,
            textStyle = buttonTextStyle,
            modifier = Modifier.defaultMinSize(minWidth = buttonMinWidth),
        )
    }
}

private fun confirmPromptLabel(
    doc: ReaderDocumentEntity,
    action: ConfirmAction,
): String = when (action) {
    ConfirmAction.ARCHIVE_ARTICLE -> "Archive?"
    ConfirmAction.MOVE_TO_LATER -> "Move to Later?"
    ConfirmAction.FINISH_BOOK -> "Mark Finished?"
    ConfirmAction.NONE -> when {
        doc.isBook -> "Mark Finished?"
        doc.isArchived -> "Move to Later?"
        else -> "Archive?"
    }
}
