package com.epod.reader.ui.screens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.rememberEInkPickerState
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.engine.DisplayCutoutInsets
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.ReaderDrawPaints
import com.epod.reader.ui.components.ReaderPageView
import com.epod.reader.ui.components.canResolveHttpViewIntent
import com.epod.reader.ui.components.findPageLinkOrEmbedUrl
import com.epod.reader.ui.components.rememberReaderDrawPaints
import com.epod.reader.ui.components.tryHandlePageLinkOrEmbedTap
import com.epod.reader.ui.components.tryOpenExternalUrl
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun ReaderScreen(
    doc: ReaderDocumentEntity?,
    parsedDocument: ParsedDocument?,
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    formatting: ReaderFormatting,
    footerMetricMode: ReaderFooterMetricMode,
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
    onCycleFooterMetricMode: () -> Unit,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?) -> File? = { _, _ -> null },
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
    var statusNowEpochMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var statusBatteryPercent by remember { mutableStateOf<Int?>(null) }
    // 0 Hz when paused or screen-off: register system clock/battery receiver only while RESUMED & interactive
    DisposableEffect(context, isLifecycleResumed, isScreenInteractive) {
        if (!isLifecycleResumed || !isScreenInteractive) {
            return@DisposableEffect onDispose { }
        }
        statusNowEpochMs = System.currentTimeMillis()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_TIME_TICK,
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                    -> statusNowEpochMs = System.currentTimeMillis()
                    Intent.ACTION_BATTERY_CHANGED -> {
                        extractBatteryPercent(intent)?.let { statusBatteryPercent = it }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        val stickyBattery = runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.getOrNull()
        extractBatteryPercent(stickyBattery)?.let { statusBatteryPercent = it }
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
    val statusClockBatteryLabel = EInkFormatters.formatStatusClockAndBattery(
        nowEpochMs = statusNowEpochMs,
        batteryPercent = statusBatteryPercent,
    )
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

    val pickerState = rememberEInkPickerState()
    LaunchedEffect(showOverlay, showFormattingSheet) {
        if (!showOverlay || !showFormattingSheet) {
            pickerState.dismiss()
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
                        val latestShowFormattingSheet by rememberUpdatedState(showFormattingSheet)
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
                                .eInkHorizontalSwipe(
                                    threshold = 64.dp,
                                    onSwipeLeft = {
                                        if (latestShowOverlay || latestShowFormattingSheet) {
                                            latestOnToggleOverlay()
                                        } else {
                                            latestOnNextPage()
                                        }
                                    },
                                    onSwipeRight = {
                                        if (latestShowOverlay || latestShowFormattingSheet) {
                                            latestOnToggleOverlay()
                                        } else {
                                            latestOnPrevPage()
                                        }
                                    },
                                )
                                .eInkVerticalSwipe(
                                    threshold = 56.dp,
                                    onSwipeUp = {
                                        if (latestShowOverlay) {
                                            latestOnToggleOverlay()
                                        }
                                    },
                                    onSwipeDown = onToggleOverlay,
                                )
                                .pointerInput(Unit) {
                                    detectTapGestures { offset ->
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
                                        )
                                        val handled = decision.action == ReaderTapAction.OPEN_LINK_OR_EMBED &&
                                            decision.hitUrl != null &&
                                            tryOpenExternalUrl(context, decision.hitUrl)
                                        if (handled) {
                                            return@detectTapGestures
                                        }
                                        val action = if (decision.action == ReaderTapAction.OPEN_LINK_OR_EMBED) {
                                            resolveReaderTapZoneAction(offset.x, size.width)
                                        } else {
                                            decision.action
                                        }
                                        when (action) {
                                            ReaderTapAction.PREV_PAGE -> latestOnPrevPage()
                                            ReaderTapAction.NEXT_PAGE -> latestOnNextPage()
                                            ReaderTapAction.TOGGLE_OVERLAY,
                                            ReaderTapAction.OPEN_LINK_OR_EMBED,
                                            -> latestOnToggleOverlay()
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
                            with(density) { activePaginated.layoutMetrics.outerBottomMarginPx.toDp() },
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

                        val topCutoutDp = with(density) {
                            effectiveCutoutInsets.topPx.coerceAtLeast(0).toDp()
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
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(top = topCutoutDp),
                            ) {
                                itemsIndexed(
                                    items = activePaginated.pages,
                                    key = { index, _ -> "page_$index" },
                                ) { index, page ->
                                    if (page.items.isEmpty() && index > 0) {
                                        Spacer(modifier = Modifier.height(0.dp))
                                    } else {
                                        val trimTopPx = if (index == 0) {
                                            effectiveCutoutInsets.topPx
                                                .coerceAtLeast(0)
                                                .coerceAtMost((page.contentBottomPx - 1).coerceAtLeast(0))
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

            ReaderBottomProgressBar(
                progress = resolveReaderBottomProgressFraction(
                    doc = doc,
                    paginatedDocument = paginatedDocument,
                    statusStripPage = statusStripPage,
                ),
            )
            ReaderBottomStatusStrip(
                doc = doc,
                paginatedDocument = paginatedDocument,
                currentPage = statusStripPage,
                footerMetricMode = footerMetricMode,
                readingCharsPerMinute = readingCharsPerMinute,
                statusClockBatteryLabel = statusClockBatteryLabel,
                horizontalCutoutInset = symHorizontalCutoutDp,
                onCycleMode = onCycleFooterMetricMode,
            )
        }

        if (showOverlay) {
            val effectiveOverlayTopInset = if (isKompaktPreview) 0.dp else overlayTopInset
            val latestOverlayDismiss by rememberUpdatedState(onToggleOverlay)
            Column(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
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

                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    val minExposedHeightDp = computeMinExposedReadingTextHeightDp(
                        availableMiddleHeightDp = maxHeight.value,
                        fontSizeSp = formatting.fontSizeSp,
                        lineHeightMultiplier = formatting.lineHeightMultiplier,
                        verticalMarginDp = formatting.verticalMarginDp,
                        fontScale = density.fontScale,
                    )
                    val maxSheetHeight = (maxHeight - minExposedHeightDp.dp).coerceAtLeast(140.dp)

                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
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

                        if (showFormattingSheet) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = maxSheetHeight)
                                    .background(colors.background)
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
                                    fontPickerSheetHeight = maxSheetHeight,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.background)
                        .pointerInput(Unit) {
                            detectTapGestures { /* Consume overlay taps */ }
                        },
                ) {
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

internal enum class ReaderTapAction {
    OPEN_LINK_OR_EMBED,
    PREV_PAGE,
    NEXT_PAGE,
    TOGGLE_OVERLAY,
}

internal data class ReaderTapDecision(
    val action: ReaderTapAction,
    val hitUrl: String? = null,
)

internal fun resolveReaderTapZoneAction(
    tapX: Float,
    viewportWidthPx: Int,
): ReaderTapAction {
    if (viewportWidthPx <= 0 || !tapX.isFinite()) return ReaderTapAction.TOGGLE_OVERLAY
    val third = viewportWidthPx / 3f
    return when {
        tapX < third -> ReaderTapAction.PREV_PAGE
        tapX > third * 2f -> ReaderTapAction.NEXT_PAGE
        else -> ReaderTapAction.TOGGLE_OVERLAY
    }
}

internal const val MIN_EXPOSED_READING_LINES = 5.5f

internal fun computeMinExposedReadingTextHeightDp(
    availableMiddleHeightDp: Float,
    fontSizeSp: Int,
    lineHeightMultiplier: Float,
    verticalMarginDp: Int,
    fontScale: Float = 1f,
): Float {
    val safeMiddle = (availableMiddleHeightDp.takeIf { it.isFinite() } ?: 320f).coerceAtLeast(160f)
    val safeFontSp = fontSizeSp.coerceIn(ReaderFormatting.MIN_FONT_SIZE_SP, ReaderFormatting.MAX_FONT_SIZE_SP)
    val safeLineHeight = (lineHeightMultiplier.takeIf { it.isFinite() } ?: 1.2f)
        .coerceIn(ReaderFormatting.MIN_LINE_HEIGHT, ReaderFormatting.MAX_LINE_HEIGHT)
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(0.85f, 1.5f)
    val topMarginReserve = verticalMarginDp.coerceIn(8, 24).toFloat()
    val rawTargetDp = (safeFontSp * safeScale * safeLineHeight * MIN_EXPOSED_READING_LINES) + topMarginReserve
    val maxAllowedExposedDp = (safeMiddle - 160f).coerceAtLeast(56f)
    return rawTargetDp.coerceIn(minOf(96f, maxAllowedExposedDp), maxAllowedExposedDp)
}

internal fun resolvePaginatedReaderTapDecision(
    tapX: Float,
    tapY: Float,
    viewportWidthPx: Int,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    showOverlay: Boolean,
    canOpenExternalUrls: Boolean,
    showFormattingSheet: Boolean = false,
): ReaderTapDecision {
    if (showOverlay || showFormattingSheet) {
        return ReaderTapDecision(action = ReaderTapAction.TOGGLE_OVERLAY)
    }
    val hitUrl = if (!showOverlay && canOpenExternalUrls) {
        if (metrics.dualPane) {
            val target = resolveDualPaneTapTarget(
                tapX = tapX,
                metrics = metrics,
                hasRightPage = rightPage != null,
            )
            when (target?.paneIndex) {
                0 -> findPageLinkOrEmbedUrl(leftPage, target.localTapX, tapY)
                1 -> rightPage?.let { findPageLinkOrEmbedUrl(it, target.localTapX, tapY) }
                else -> null
            }
        } else {
            findPageLinkOrEmbedUrl(leftPage, tapX, tapY)
        }
    } else {
        null
    }
    if (hitUrl != null) {
        return ReaderTapDecision(action = ReaderTapAction.OPEN_LINK_OR_EMBED, hitUrl = hitUrl)
    }
    return ReaderTapDecision(action = resolveReaderTapZoneAction(tapX, viewportWidthPx))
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

internal fun resolveActiveReaderCharOffset(
    paginatedDocument: PaginatedDocument?,
    currentPage: Int,
    dualPane: Boolean,
): Int {
    val pages = paginatedDocument?.pages ?: return 0
    if (pages.isEmpty()) return 0
    val effectiveIdx = resolveStatusStripPageIndex(
        currentPage = currentPage,
        pageCount = pages.size,
        dualPane = dualPane,
    )
    val pageObj = pages.getOrNull(effectiveIdx) ?: return 0
    return (pageObj.endCharOffset - 1).coerceAtLeast(pageObj.startCharOffset)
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
