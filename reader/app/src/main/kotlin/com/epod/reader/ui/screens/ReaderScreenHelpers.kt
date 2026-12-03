package com.epod.reader.ui.screens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.TableRenderMode
import com.epod.reader.engine.TextSliceRole
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.findPageTapHit

@Composable
internal fun rememberIsLifecycleResumed(): Boolean {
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
    return isLifecycleResumed
}

@Composable
internal fun rememberReaderStatusClockBatteryLabel(
    isLifecycleResumed: Boolean,
    isScreenInteractive: Boolean,
): String {
    val context = LocalContext.current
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
    return EInkFormatters.formatStatusClockAndBattery(
        nowEpochMs = statusNowEpochMs,
        batteryPercent = statusBatteryPercent,
    )
}

internal enum class ReaderTapAction {
    OPEN_FOOTNOTE,
    JUMP_BACKLINK,
    OPEN_LINK_OR_EMBED,
    OPEN_TABLE_VIEWER,
    PREV_PAGE,
    NEXT_PAGE,
    TOGGLE_OVERLAY,
}

internal data class ReaderTapDecision(
    val action: ReaderTapAction,
    val hitUrl: String? = null,
    val isArticleTitleLink: Boolean = false,
    val hitFootnoteId: String? = null,
    val backlinkBlockIndex: Int? = null,
    val backlinkCharOffset: Int = 0,
    val tableBlockIndex: Int? = null,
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
    showLinkActionSheet: Boolean = false,
    showFootnoteBox: Boolean = false,
    showTableViewer: Boolean = false,
    allowLinkActionSheetWithoutBrowser: Boolean = false,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
    footnoteHorizontalSlopPx: Float = horizontalSlopPx,
    footnoteVerticalSlopPx: Float = verticalSlopPx,
    density: Float = 1.5f,
): ReaderTapDecision {
    if (showOverlay || showFormattingSheet || showLinkActionSheet || showFootnoteBox || showTableViewer) {
        return ReaderTapDecision(action = ReaderTapAction.TOGGLE_OVERLAY)
    }
    val includeExternal = canOpenExternalUrls || allowLinkActionSheetWithoutBrowser
    val hit = if (metrics.dualPane) {
        val target = resolveDualPaneTapTarget(
            tapX = tapX,
            metrics = metrics,
            hasRightPage = rightPage != null,
        )
        when (target?.paneIndex) {
            0 -> findPageTapHit(
                page = leftPage,
                tapX = target.localTapX,
                tapY = tapY,
                horizontalSlopPx = horizontalSlopPx,
                verticalSlopPx = verticalSlopPx,
                footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                includeFootnotesAndBacklinks = true,
                includeExternalLinks = includeExternal,
                density = density,
            )
            1 -> rightPage?.let {
                findPageTapHit(
                    page = it,
                    tapX = target.localTapX,
                    tapY = tapY,
                    horizontalSlopPx = horizontalSlopPx,
                    verticalSlopPx = verticalSlopPx,
                    footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
                    footnoteVerticalSlopPx = footnoteVerticalSlopPx,
                    includeFootnotesAndBacklinks = true,
                    includeExternalLinks = includeExternal,
                    density = density,
                )
            }
            else -> null
        }
    } else {
        findPageTapHit(
            page = leftPage,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = horizontalSlopPx,
            verticalSlopPx = verticalSlopPx,
            footnoteHorizontalSlopPx = footnoteHorizontalSlopPx,
            footnoteVerticalSlopPx = footnoteVerticalSlopPx,
            includeFootnotesAndBacklinks = true,
            includeExternalLinks = includeExternal,
            density = density,
        )
    }
    when (hit) {
        is PageTapHit.Footnote -> return ReaderTapDecision(
            action = ReaderTapAction.OPEN_FOOTNOTE,
            hitFootnoteId = hit.footnoteId,
        )
        is PageTapHit.Backlink -> return ReaderTapDecision(
            action = ReaderTapAction.JUMP_BACKLINK,
            backlinkBlockIndex = hit.targetBlockIndex,
            backlinkCharOffset = hit.targetCharOffset,
        )
        is PageTapHit.TableViewer -> return ReaderTapDecision(
            action = ReaderTapAction.OPEN_TABLE_VIEWER,
            tableBlockIndex = hit.blockIndex,
        )
        is PageTapHit.ExternalLink -> {
            if (!(hit.isArticleTitleLink && !canOpenExternalUrls)) {
                return ReaderTapDecision(
                    action = ReaderTapAction.OPEN_LINK_OR_EMBED,
                    hitUrl = hit.url,
                    isArticleTitleLink = hit.isArticleTitleLink,
                )
            }
        }
        null -> Unit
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

internal data class ContinuousScrollPageMetrics(
    val trimTopPx: Int,
    val topGapPx: Int,
    val contentHeightPx: Int,
) {
    val totalItemHeightPx: Int
        get() = topGapPx + contentHeightPx
}

internal fun computeContinuousScrollPageMetrics(
    pages: List<RenderedPage>,
    outerVerticalMarginPx: Int,
    paragraphGapPx: Int,
    effectiveScrollTopCutoutPx: Int = 0,
): List<ContinuousScrollPageMetrics> {
    if (pages.isEmpty()) return emptyList()
    val safeGap = paragraphGapPx.coerceAtLeast(0)
    val safeTopCutout = effectiveScrollTopCutoutPx.coerceAtLeast(0)
    return List(pages.size) { index ->
        val page = pages[index]
        if (page.items.isEmpty() && index > 0) {
            ContinuousScrollPageMetrics(
                trimTopPx = 0,
                topGapPx = 0,
                contentHeightPx = 0,
            )
        } else {
            val curFirstSlice = page.items.firstOrNull()
            val sameBlock = index > 0 && curFirstSlice != null &&
                pages[index - 1].items.lastOrNull()?.blockIndex == curFirstSlice.blockIndex
            val trimTopPx = if (index == 0) {
                safeTopCutout.coerceAtMost((page.contentBottomPx - 1).coerceAtLeast(0))
            } else if (sameBlock && curFirstSlice is PageSlice.TableSlice && curFirstSlice.isContinuation) {
                if (curFirstSlice.renderMode != TableRenderMode.STACKED_CARDS &&
                    curFirstSlice.repeatedHeaderRowCount > 0 &&
                    curFirstSlice.repeatedHeaderHeightPx > 0 &&
                    curFirstSlice.heightPx > curFirstSlice.repeatedHeaderHeightPx
                ) {
                    curFirstSlice.yPx + curFirstSlice.repeatedHeaderHeightPx
                } else if (curFirstSlice.renderMode != TableRenderMode.STACKED_CARDS &&
                    curFirstSlice.repeatedHeaderRowCount == 0 &&
                    curFirstSlice.expandBarHeightPx == 0 &&
                    curFirstSlice.heightPx > curFirstSlice.ruleWidthPx
                ) {
                    curFirstSlice.yPx + curFirstSlice.ruleWidthPx
                } else {
                    page.items.minOfOrNull { it.yPx } ?: outerVerticalMarginPx
                }
            } else {
                page.items.minOfOrNull { it.yPx } ?: outerVerticalMarginPx
            }
            val topGapPx = if (index > 0 && page.items.isNotEmpty() && !sameBlock) {
                safeGap
            } else {
                0
            }
            val contentHeightPx = if (page.items.isEmpty()) {
                page.contentBottomPx.coerceAtLeast(1)
            } else {
                (page.contentBottomPx - trimTopPx).coerceAtLeast(1)
            }
            ContinuousScrollPageMetrics(
                trimTopPx = trimTopPx,
                topGapPx = topGapPx,
                contentHeightPx = contentHeightPx,
            )
        }
    }
}

internal fun computeContinuousScrollProgressFraction(
    pageItemHeightsPx: IntArray,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffsetPx: Int,
    viewportHeightPx: Int,
    canScrollForward: Boolean,
    canScrollBackward: Boolean,
    beforeContentPaddingPx: Int = 0,
): Float {
    if (pageItemHeightsPx.isEmpty()) return 0f
    var totalContentPx = 0L
    for (heightPx in pageItemHeightsPx) {
        totalContentPx += heightPx.coerceAtLeast(0).toLong()
    }
    if (totalContentPx <= 0L) return 0f
    if (!canScrollForward) return 1f
    val safeViewportPx = viewportHeightPx.coerceAtLeast(0).toLong()
    val totalScrollableContentPx = totalContentPx + beforeContentPaddingPx.coerceAtLeast(0).toLong()
    if (totalScrollableContentPx <= safeViewportPx) return 1f
    if (!canScrollBackward && firstVisibleItemIndex <= 0 && firstVisibleItemScrollOffsetPx <= 0) {
        return 0f
    }
    val idx = firstVisibleItemIndex.coerceIn(0, pageItemHeightsPx.size)
    var scrolledPx = 0L
    for (i in 0 until idx) {
        scrolledPx += pageItemHeightsPx[i].coerceAtLeast(0).toLong()
    }
    if (idx < pageItemHeightsPx.size) {
        scrolledPx += firstVisibleItemScrollOffsetPx.coerceAtLeast(0).toLong()
    }
    val maxScrollablePx = (totalScrollableContentPx - safeViewportPx).coerceAtLeast(1L)
    return (scrolledPx.toDouble() / maxScrollablePx.toDouble()).toFloat().coerceIn(0f, 1f)
}

internal fun computeContinuousScrollPage0CutoutTrimPx(
    outerVerticalMarginPx: Int,
    userVerticalMarginPx: Int,
    firstSliceYPx: Int?,
): Int {
    val cutoutExtraPx = (outerVerticalMarginPx - userVerticalMarginPx.coerceAtLeast(0)).coerceAtLeast(0)
    val maxSafeTrimPx = firstSliceYPx?.coerceAtLeast(0) ?: Int.MAX_VALUE
    return cutoutExtraPx.coerceAtMost(maxSafeTrimPx)
}

internal fun computeContinuousScrollArticleTitleBottomInItemPx(
    page0: RenderedPage?,
    page0Metrics: ContinuousScrollPageMetrics?,
    isBook: Boolean,
): Int? {
    if (isBook || page0 == null || page0Metrics == null) return null
    var maxBottomYPx = -1
    for (slice in page0.items) {
        if (slice is PageSlice.TextSlice &&
            slice.blockIndex == 0 &&
            (slice.role == TextSliceRole.HEADING || slice.isHeading)
        ) {
            val sliceBottom = slice.yPx + slice.heightPx
            if (sliceBottom > maxBottomYPx) {
                maxBottomYPx = sliceBottom
            }
        }
    }
    if (maxBottomYPx < 0) return null
    return (maxBottomYPx - page0Metrics.trimTopPx + page0Metrics.topGapPx).coerceAtLeast(1)
}

internal fun isContinuousReaderTopHeaderDocked(
    enableScrollOverlayChrome: Boolean,
    firstVisibleItemIndex: Int?,
    firstVisibleItemOffsetPx: Int,
    beforeContentPaddingPx: Int,
    fallbackCurrentPage: Int,
): Boolean {
    if (!enableScrollOverlayChrome) return false
    if (firstVisibleItemIndex == null) return fallbackCurrentPage == 0
    if (beforeContentPaddingPx <= 0) return false
    return firstVisibleItemIndex == 0 && (firstVisibleItemOffsetPx + beforeContentPaddingPx) > 0
}

internal fun shouldShowContinuousTopBarTitle(
    enableScrollOverlayChrome: Boolean,
    articleTitleBottomInItemPx: Int?,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffsetPx: Int,
    isContentLoaded: Boolean = true,
): Boolean {
    if (!enableScrollOverlayChrome) return true
    if (!isContentLoaded) return false
    if (articleTitleBottomInItemPx == null) return true
    return firstVisibleItemIndex > 0 ||
        firstVisibleItemScrollOffsetPx >= articleTitleBottomInItemPx
}

internal fun shouldShowContinuousTopBarDivider(
    showTopBarTitle: Boolean,
    enableScrollOverlayChrome: Boolean,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffsetPx: Int,
    page0TopMarginPx: Int,
    isContentLoaded: Boolean = true,
): Boolean {
    if (!enableScrollOverlayChrome || showTopBarTitle) return true
    if (!isContentLoaded) return false
    return firstVisibleItemIndex > 0 ||
        firstVisibleItemScrollOffsetPx > page0TopMarginPx.coerceAtLeast(0)
}

internal fun shouldShowReaderOverlayDismissScrim(
    showOverlay: Boolean,
    showFormattingSheet: Boolean,
    confirmAction: ConfirmAction,
    isPaginated: Boolean,
    showTableViewer: Boolean = false,
): Boolean = !showTableViewer && (
    showFormattingSheet ||
        (showOverlay && (isPaginated || confirmAction != ConfirmAction.NONE))
)
