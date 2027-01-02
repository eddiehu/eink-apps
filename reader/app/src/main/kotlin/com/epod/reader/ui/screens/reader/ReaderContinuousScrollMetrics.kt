package com.epod.reader.ui.screens

import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.TableRenderMode
import com.epod.reader.engine.model.charLength
import com.epod.reader.ui.state.ConfirmAction
import kotlin.math.roundToInt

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
        val page0Start = paginated.pages.firstOrNull()?.startCharOffset
            ?.coerceIn(0, parsed.totalChars.coerceAtLeast(0))
            ?: 0
        return ContinuousScrollAnchor(page0Start, 0)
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
    if (slice is PageSlice.ImageSlice &&
        slice.isTallImageStrip &&
        slice.srcHeightPx > 0 &&
        slice.intrinsicHeightPx > 0
    ) {
        val blockCharLen = parsed.blocks.getOrNull(slice.blockIndex)?.charLength()?.coerceAtLeast(1) ?: 1
        val sliceHeight = slice.heightPx.coerceAtLeast(1)
        val withinSliceY = (anchorPageY - slice.yPx).coerceIn(0, sliceHeight)
        val srcY = slice.srcTopPx.toDouble() +
            (withinSliceY.toDouble() * slice.srcHeightPx.toDouble() / sliceHeight.toDouble())
        val localChar = ((srcY / slice.intrinsicHeightPx.toDouble()) * blockCharLen.toDouble())
            .roundToInt()
            .coerceIn(0, (blockCharLen - 1).coerceAtLeast(0))
        val stripStart = ((slice.srcTopPx.toDouble() / slice.intrinsicHeightPx.toDouble()) * blockCharLen.toDouble())
            .roundToInt()
            .coerceIn(0, (blockCharLen - 1).coerceAtLeast(0))
        val stripEnd = if (slice.stripIndex >= slice.stripCount - 1) {
            blockCharLen
        } else {
            (((slice.srcTopPx + slice.srcHeightPx).toDouble() / slice.intrinsicHeightPx.toDouble()) * blockCharLen.toDouble())
                .roundToInt()
                .coerceIn(stripStart + 1, blockCharLen)
        }
        val stripSpanChars = (stripEnd - stripStart).coerceAtLeast(1)
        val snappedWithinY = (
            ((localChar - stripStart).toDouble() / stripSpanChars.toDouble()).coerceIn(0.0, 1.0) *
                sliceHeight.toDouble()
            ).roundToInt()
        val snappedItemLocalY = metrics.topGapPx + ((slice.yPx + snappedWithinY) - metrics.trimTopPx)
        val maxDelta = maxOf(metrics.totalItemHeightPx, sliceHeight)
        val delta = (snappedItemLocalY - scrollYInItem).coerceIn(-sliceHeight, maxDelta)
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
            } else if (slice is PageSlice.ImageSlice &&
                slice.isTallImageStrip &&
                slice.srcHeightPx > 0 &&
                slice.intrinsicHeightPx > 0
            ) {
                val blockCharLen = parsed.blocks.getOrNull(slice.blockIndex)?.charLength()?.coerceAtLeast(1) ?: 1
                val stripStart = ((slice.srcTopPx.toDouble() / slice.intrinsicHeightPx.toDouble()) * blockCharLen.toDouble())
                    .roundToInt()
                    .coerceIn(0, (blockCharLen - 1).coerceAtLeast(0))
                val isLastStrip = slice.stripIndex >= slice.stripCount - 1
                val stripEnd = if (isLastStrip) {
                    blockCharLen
                } else {
                    (((slice.srcTopPx + slice.srcHeightPx).toDouble() / slice.intrinsicHeightPx.toDouble()) * blockCharLen.toDouble())
                        .roundToInt()
                        .coerceIn(stripStart + 1, blockCharLen)
                }
                val stripSpanChars = (stripEnd - stripStart).coerceAtLeast(1)
                val inStripFrac = ((blockPos.charOffset - stripStart).toDouble() / stripSpanChars.toDouble())
                    .coerceIn(0.0, 1.0)
                val targetPageY = slice.yPx + (inStripFrac * slice.heightPx.toDouble()).roundToInt()
                val itemLocalY = metrics.topGapPx + (targetPageY - metrics.trimTopPx)
                val matchesStrip = blockPos.charOffset >= stripStart &&
                    (blockPos.charOffset < stripEnd || (isLastStrip && blockPos.charOffset <= stripEnd))
                if (matchesStrip) {
                    exactMatch = pIdx to itemLocalY
                    break
                }
                val dist = when {
                    blockPos.charOffset < stripStart -> stripStart - blockPos.charOffset
                    blockPos.charOffset >= stripEnd -> (blockPos.charOffset - stripEnd) + 1
                    else -> 0
                }
                if (dist < bestBlockCharDistance) {
                    bestBlockCharDistance = dist
                    nearestBlockMatch = pIdx to itemLocalY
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
    showImageViewer: Boolean = false,
): Boolean = !showTableViewer && !showImageViewer && (
    showFormattingSheet ||
        (showOverlay && (isPaginated || confirmAction != ConfirmAction.NONE))
)
