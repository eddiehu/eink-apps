package com.epod.reader.ui.screens

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.PageLayoutMetrics
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.PaginatedDocument
import com.epod.reader.engine.ParsedDocument
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.TableRenderMode
import com.epod.reader.engine.charLength
import com.epod.reader.ui.ConfirmAction
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.PageTapHit
import com.epod.reader.ui.components.findPageImageAltAt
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

internal data class ReaderStatusClockBatterySnapshot(
    val nowEpochMs: Long,
    val batteryPercent: Int?,
)

internal fun readStickyBatteryPercent(context: Context): Int? {
    val stickyBattery = runCatching {
        ContextCompat.registerReceiver(
            context,
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }.getOrNull()
    return extractBatteryPercent(stickyBattery)
}

internal class ReaderStatusClockBatteryState(
    private val nowMsProvider: () -> Long = System::currentTimeMillis,
    private val batteryPercentProvider: () -> Int?,
) {
    private var lastSampleKey: Triple<String?, Int, Long>? = null
    private var lastCompactBookFooterShowClock: Boolean = false
    private var lastSnapshot: ReaderStatusClockBatterySnapshot? = null

    fun sampleIfNeeded(
        isActive: Boolean,
        docId: String?,
        pageIndex: Int,
        jumpSeq: Long,
        compactBookFooterShowClock: Boolean = false,
    ): ReaderStatusClockBatterySnapshot {
        if (!isActive) {
            lastSampleKey = null
            lastCompactBookFooterShowClock = compactBookFooterShowClock
            return lastSnapshot ?: ReaderStatusClockBatterySnapshot(
                nowEpochMs = nowMsProvider(),
                batteryPercent = null,
            ).also { lastSnapshot = it }
        }
        val revealedClock = compactBookFooterShowClock && !lastCompactBookFooterShowClock
        val key = Triple(docId, pageIndex, jumpSeq)
        val existing = lastSnapshot
        if (existing != null && lastSampleKey == key && !revealedClock) {
            lastCompactBookFooterShowClock = compactBookFooterShowClock
            return existing
        }
        val sampled = ReaderStatusClockBatterySnapshot(
            nowEpochMs = nowMsProvider(),
            batteryPercent = batteryPercentProvider() ?: existing?.batteryPercent,
        )
        lastSampleKey = key
        lastCompactBookFooterShowClock = compactBookFooterShowClock
        lastSnapshot = sampled
        return sampled
    }
}

@Composable
internal fun rememberReaderStatusClockBatteryLabel(
    isLifecycleResumed: Boolean,
    isScreenInteractive: Boolean,
    docId: String?,
    pageIndex: Int,
    jumpSeq: Long,
    compactBookFooterShowClock: Boolean = false,
): String {
    val context = LocalContext.current
    val state = remember(context) {
        ReaderStatusClockBatteryState(
            batteryPercentProvider = { readStickyBatteryPercent(context) },
        )
    }
    val snapshot = state.sampleIfNeeded(
        isActive = isLifecycleResumed && isScreenInteractive,
        docId = docId,
        pageIndex = pageIndex,
        jumpSeq = jumpSeq,
        compactBookFooterShowClock = compactBookFooterShowClock,
    )
    return EInkFormatters.formatStatusClockAndBattery(
        nowEpochMs = snapshot.nowEpochMs,
        batteryPercent = snapshot.batteryPercent,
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
    showImageAltBox: Boolean = false,
    allowLinkActionSheetWithoutBrowser: Boolean = false,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
    footnoteHorizontalSlopPx: Float = horizontalSlopPx,
    footnoteVerticalSlopPx: Float = verticalSlopPx,
    density: Float = 1.5f,
): ReaderTapDecision {
    if (showOverlay || showFormattingSheet || showLinkActionSheet || showFootnoteBox || showTableViewer || showImageAltBox) {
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

internal fun resolvePaginatedReaderLongPressImageAlt(
    tapX: Float,
    tapY: Float,
    metrics: PageLayoutMetrics,
    leftPage: RenderedPage,
    rightPage: RenderedPage?,
    showOverlay: Boolean,
    showFormattingSheet: Boolean = false,
    showLinkActionSheet: Boolean = false,
    showFootnoteBox: Boolean = false,
    showTableViewer: Boolean = false,
    showImageAltBox: Boolean = false,
): ImageAltText? {
    if (showOverlay ||
        showFormattingSheet ||
        showLinkActionSheet ||
        showFootnoteBox ||
        showTableViewer ||
        showImageAltBox
    ) {
        return null
    }
    if (metrics.dualPane) {
        val target = resolveDualPaneTapTarget(
            tapX = tapX,
            metrics = metrics,
            hasRightPage = rightPage != null,
        ) ?: return null
        return when (target.paneIndex) {
            0 -> findPageImageAltAt(
                page = leftPage,
                tapX = target.localTapX,
                tapY = tapY,
            )
            1 -> rightPage?.let {
                findPageImageAltAt(
                    page = it,
                    tapX = target.localTapX,
                    tapY = tapY,
                )
            }
            else -> null
        }
    }
    return findPageImageAltAt(
        page = leftPage,
        tapX = tapX,
        tapY = tapY,
    )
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

internal data class ContinuousScrollAnchor(
    val globalCharOffset: Int,
    val lineTopDeltaPx: Int = 0,
)

internal data class ContinuousScrollTarget(
    val pageIndex: Int,
    val scrollOffsetPx: Int,
)

internal fun captureContinuousScrollAnchor(
    parsed: ParsedDocument,
    paginated: PaginatedDocument,
    pageMetrics: List<ContinuousScrollPageMetrics>,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffsetPx: Int,
): ContinuousScrollAnchor {
    if (paginated.pages.isEmpty() || pageMetrics.size != paginated.pages.size) {
        return ContinuousScrollAnchor(0, 0)
    }
    if (firstVisibleItemIndex <= 0 && firstVisibleItemScrollOffsetPx <= 0) {
        return ContinuousScrollAnchor(0, 0)
    }
    val safeTotalChars = parsed.totalChars.coerceAtLeast(0)
    if (firstVisibleItemIndex >= paginated.pages.size) {
        return ContinuousScrollAnchor(safeTotalChars, 0)
    }
    val pageIdx = firstVisibleItemIndex.coerceIn(0, paginated.pages.lastIndex)
    val page = paginated.pages[pageIdx]
    val metrics = pageMetrics[pageIdx]
    if (page.items.isEmpty()) {
        return ContinuousScrollAnchor(page.startCharOffset.coerceIn(0, safeTotalChars), 0)
    }
    val scrollYInItem = firstVisibleItemScrollOffsetPx
        .coerceIn(0, (metrics.totalItemHeightPx - 1).coerceAtLeast(0))
    val anchorPageY = (scrollYInItem - metrics.topGapPx) + metrics.trimTopPx
    val slice = page.items.firstOrNull { it.yPx + it.heightPx > anchorPageY } ?: page.items.last()
    if (slice is PageSlice.TextSlice) {
        val measured = slice.measuredParagraph
        val maxLineIdx = (measured.lineCount - 1).coerceAtLeast(0)
        val sliceFirstLine = slice.firstLine.coerceIn(0, maxLineIdx)
        val sliceLastLine = slice.lastLine.coerceIn(sliceFirstLine, maxLineIdx)
        val baseTop = measured.getLineTop(sliceFirstLine)
        var chosenLine = sliceLastLine
        for (line in sliceFirstLine..sliceLastLine) {
            val linePageBottom = slice.yPx + (measured.getLineBottom(line) - baseTop)
            if (linePageBottom > anchorPageY) {
                chosenLine = line
                break
            }
        }
        val linePageTop = slice.yPx + (measured.getLineTop(chosenLine) - baseTop)
        val linePageBottom = slice.yPx + (measured.getLineBottom(chosenLine) - baseTop)
        val lineHeight = (linePageBottom - linePageTop).coerceAtLeast(1)
        val lineItemLocalY = metrics.topGapPx + (linePageTop - metrics.trimTopPx)
        val maxDelta = maxOf(metrics.totalItemHeightPx, lineHeight)
        val delta = (lineItemLocalY - scrollYInItem).coerceIn(-lineHeight, maxDelta)
        val localChar = measured.getLineCharStart(chosenLine)
        val globalChar = parsed.globalCharOffset(slice.blockIndex, localChar)
        return ContinuousScrollAnchor(globalCharOffset = globalChar, lineTopDeltaPx = delta)
    }
    if (slice is PageSlice.TableSlice && slice.rows.isNotEmpty()) {
        val tableBlock = parsed.blocks.getOrNull(slice.blockIndex) as? DocBlock.TableBlock
        val dataRows = slice.rows.filterNot { it.isRepeatedHeader }.ifEmpty { slice.rows }
        val firstRowPageTop = slice.yPx + dataRows.first().yOffsetPx
        if (!slice.isContinuation && slice.captionMeasured != null && anchorPageY < firstRowPageTop) {
            val capPageTop = slice.yPx + slice.captionOffsetYPx
            val capHeight = slice.captionHeightPx.coerceAtLeast(1)
            val capItemLocalY = metrics.topGapPx + (capPageTop - metrics.trimTopPx)
            val maxDelta = maxOf(metrics.totalItemHeightPx, capHeight)
            val delta = (capItemLocalY - scrollYInItem).coerceIn(-capHeight, maxDelta)
            val localChar = tableBlock?.charOffsetForCell(-2, 0, 0) ?: 0
            val globalChar = parsed.globalCharOffset(slice.blockIndex, localChar)
            return ContinuousScrollAnchor(globalCharOffset = globalChar, lineTopDeltaPx = delta)
        }
        val chosenRow = dataRows.firstOrNull { row ->
            slice.yPx + row.yOffsetPx + row.heightPx > anchorPageY
        } ?: dataRows.last()
        val rowPageTop = slice.yPx + chosenRow.yOffsetPx
        val rowHeight = chosenRow.heightPx.coerceAtLeast(1)
        val rowItemLocalY = metrics.topGapPx + (rowPageTop - metrics.trimTopPx)
        val maxDelta = maxOf(metrics.totalItemHeightPx, rowHeight)
        val delta = (rowItemLocalY - scrollYInItem).coerceIn(-rowHeight, maxDelta)
        val localChar = if (tableBlock != null) {
            val splitCell = if (chosenRow.isRowSplitContinuation) {
                chosenRow.cells.firstOrNull { it.measured != null && it.lastLine >= it.firstLine }
            } else {
                null
            }
            if (splitCell != null) {
                val measured = checkNotNull(splitCell.measured)
                val lineIdx = splitCell.firstLine.coerceIn(0, (measured.lineCount - 1).coerceAtLeast(0))
                tableBlock.charOffsetForCell(
                    rowIndex = chosenRow.sourceRowIndex,
                    cellIndex = splitCell.cellIndex,
                    inCellOffset = measured.getLineCharStart(lineIdx),
                )
            } else {
                tableBlock.charOffsetForCell(chosenRow.sourceRowIndex, 0, 0)
            }
        } else {
            0
        }
        val globalChar = parsed.globalCharOffset(slice.blockIndex, localChar)
        return ContinuousScrollAnchor(globalCharOffset = globalChar, lineTopDeltaPx = delta)
    }
    val sliceItemLocalY = metrics.topGapPx + (slice.yPx - metrics.trimTopPx)
    val sliceHeight = slice.heightPx.coerceAtLeast(1)
    val maxDelta = maxOf(metrics.totalItemHeightPx, sliceHeight)
    val delta = (sliceItemLocalY - scrollYInItem).coerceIn(-sliceHeight, maxDelta)
    val globalChar = parsed.globalCharOffset(slice.blockIndex, 0)
    return ContinuousScrollAnchor(globalCharOffset = globalChar, lineTopDeltaPx = delta)
}

internal fun resolveContinuousScrollTarget(
    parsed: ParsedDocument,
    paginated: PaginatedDocument,
    pageMetrics: List<ContinuousScrollPageMetrics>,
    anchor: ContinuousScrollAnchor,
): ContinuousScrollTarget {
    if (paginated.pages.isEmpty() ||
        pageMetrics.size != paginated.pages.size ||
        (anchor.globalCharOffset <= 0 && anchor.lineTopDeltaPx == 0)
    ) {
        return ContinuousScrollTarget(0, 0)
    }
    val clampedCharOffset = anchor.globalCharOffset.coerceAtLeast(0)
    val rawPageIdx = paginated.pageIndexForCharOffset(clampedCharOffset)
        .coerceIn(0, paginated.pages.lastIndex)
    val blockPos = parsed.findBlockAndLocalOffset(clampedCharOffset)
    val candidatePages = buildList(3) {
        add(rawPageIdx)
        if (rawPageIdx + 1 <= paginated.pages.lastIndex) add(rawPageIdx + 1)
        if (rawPageIdx - 1 >= 0) add(rawPageIdx - 1)
    }

    var exactMatch: Pair<Int, Int>? = null
    var nearestBlockMatch: Pair<Int, Int>? = null
    var bestBlockCharDistance = Int.MAX_VALUE

    for (pIdx in candidatePages) {
        val page = paginated.pages[pIdx]
        val metrics = pageMetrics[pIdx]
        if (page.items.isEmpty()) continue
        for (slice in page.items) {
            if (slice.blockIndex != blockPos.blockIndex) continue
            if (slice is PageSlice.TextSlice) {
                val measured = slice.measuredParagraph
                val maxLineIdx = (measured.lineCount - 1).coerceAtLeast(0)
                val firstLine = slice.firstLine.coerceIn(0, maxLineIdx)
                val lastLine = slice.lastLine.coerceIn(firstLine, maxLineIdx)
                val baseTop = measured.getLineTop(firstLine)
                for (line in firstLine..lastLine) {
                    val lineStart = measured.getLineCharStart(line)
                    val lineEnd = measured.getLineCharEnd(line)
                    val linePageTop = slice.yPx + (measured.getLineTop(line) - baseTop)
                    val itemLocalY = metrics.topGapPx + (linePageTop - metrics.trimTopPx)
                    if (blockPos.charOffset >= lineStart && blockPos.charOffset < lineEnd) {
                        exactMatch = pIdx to itemLocalY
                        break
                    }
                    val dist = when {
                        blockPos.charOffset < lineStart -> lineStart - blockPos.charOffset
                        blockPos.charOffset >= lineEnd -> (blockPos.charOffset - lineEnd) + 1
                        else -> 0
                    }
                    if (dist < bestBlockCharDistance) {
                        bestBlockCharDistance = dist
                        nearestBlockMatch = pIdx to itemLocalY
                    }
                }
                if (exactMatch != null) break
            } else if (slice is PageSlice.TableSlice && slice.rows.isNotEmpty()) {
                val tableBlock = parsed.blocks.getOrNull(slice.blockIndex) as? DocBlock.TableBlock
                val captionLen = tableBlock?.caption?.plainText?.length ?: 0
                if (tableBlock == null) {
                    if (nearestBlockMatch == null) {
                        val itemLocalY = metrics.topGapPx + (slice.yPx - metrics.trimTopPx)
                        exactMatch = pIdx to itemLocalY
                        break
                    }
                } else if (!slice.isContinuation && captionLen > 0 && blockPos.charOffset < captionLen) {
                    val itemLocalY = metrics.topGapPx + ((slice.yPx + slice.captionOffsetYPx) - metrics.trimTopPx)
                    exactMatch = pIdx to itemLocalY
                    break
                } else {
                    val dataRows = slice.rows.filterNot { it.isRepeatedHeader }.ifEmpty { slice.rows }
                    for (row in dataRows) {
                        val rIdx = row.sourceRowIndex.coerceIn(0, (tableBlock.rows.size - 1).coerceAtLeast(0))
                        val rStart = tableBlock.charOffsetForCell(rIdx, 0, 0)
                        val rEnd = if (rIdx + 1 < tableBlock.rows.size) {
                            tableBlock.charOffsetForCell(rIdx + 1, 0, 0)
                        } else {
                            tableBlock.charLength()
                        }
                        val rowPageTop = slice.yPx + row.yOffsetPx
                        val itemLocalY = metrics.topGapPx + (rowPageTop - metrics.trimTopPx)
                        if (blockPos.charOffset >= rStart && blockPos.charOffset < rEnd) {
                            exactMatch = pIdx to itemLocalY
                            break
                        }
                        val dist = when {
                            blockPos.charOffset < rStart -> rStart - blockPos.charOffset
                            blockPos.charOffset >= rEnd -> (blockPos.charOffset - rEnd) + 1
                            else -> 0
                        }
                        if (dist < bestBlockCharDistance) {
                            bestBlockCharDistance = dist
                            nearestBlockMatch = pIdx to itemLocalY
                        }
                    }
                    if (exactMatch != null) break
                }
            } else if (nearestBlockMatch == null) {
                val itemLocalY = metrics.topGapPx + (slice.yPx - metrics.trimTopPx)
                exactMatch = pIdx to itemLocalY
                break
            }
        }
        if (exactMatch != null) break
    }

    val matched = exactMatch ?: nearestBlockMatch
    if (matched != null) {
        var resolvedPage = matched.first
        var desiredOffset = matched.second - anchor.lineTopDeltaPx
        while (desiredOffset < 0 && resolvedPage > 0) {
            resolvedPage--
            desiredOffset += pageMetrics[resolvedPage].totalItemHeightPx
        }
        while (resolvedPage < paginated.pages.lastIndex &&
            desiredOffset >= pageMetrics[resolvedPage].totalItemHeightPx
        ) {
            desiredOffset -= pageMetrics[resolvedPage].totalItemHeightPx
            resolvedPage++
        }
        val maxScroll = (pageMetrics[resolvedPage].totalItemHeightPx - 1).coerceAtLeast(0)
        return ContinuousScrollTarget(
            pageIndex = resolvedPage,
            scrollOffsetPx = desiredOffset.coerceIn(0, maxScroll),
        )
    }

    val rawPage = paginated.pages[rawPageIdx]
    val rawMetrics = pageMetrics[rawPageIdx]
    val fallbackSlice = rawPage.items.firstOrNull { it.blockIndex >= blockPos.blockIndex }
    return if (fallbackSlice != null) {
        val sliceItemLocalY = rawMetrics.topGapPx + (fallbackSlice.yPx - rawMetrics.trimTopPx)
        val maxScroll = (rawMetrics.totalItemHeightPx - 1).coerceAtLeast(0)
        ContinuousScrollTarget(
            pageIndex = rawPageIdx,
            scrollOffsetPx = sliceItemLocalY.coerceIn(0, maxScroll),
        )
    } else {
        ContinuousScrollTarget(rawPageIdx, 0)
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

internal fun shouldShowContinuousTopBarDivider(
    enableScrollOverlayChrome: Boolean,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffsetPx: Int,
    page0TopMarginPx: Int,
    isContentLoaded: Boolean = true,
    forceElevatedSurface: Boolean = false,
): Boolean {
    if (!enableScrollOverlayChrome || forceElevatedSurface) return true
    if (!isContentLoaded) return false
    return firstVisibleItemIndex > 0 ||
        firstVisibleItemScrollOffsetPx > page0TopMarginPx.coerceAtLeast(0)
}

internal fun shouldShowReaderTopBar(
    showOverlay: Boolean,
    isTopHeaderDocked: Boolean,
    lockOverlayExpanded: Boolean = false,
): Boolean = showOverlay || isTopHeaderDocked || lockOverlayExpanded

internal fun shouldPropagateReaderScrollOverlayChange(
    collapsed: Boolean,
    isTopHeaderDocked: Boolean,
    showOverlay: Boolean,
    lockOverlayExpanded: Boolean,
): Boolean = !isTopHeaderDocked || collapsed || showOverlay || lockOverlayExpanded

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
