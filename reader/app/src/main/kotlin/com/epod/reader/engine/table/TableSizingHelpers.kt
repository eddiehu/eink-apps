package com.epod.reader.engine.table

import kotlin.math.ceil
import kotlin.math.roundToInt
import com.epod.reader.engine.model.BlockAlignment
import com.epod.reader.engine.model.BlockTextStyle
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.ParagraphMeasurer
import com.epod.reader.engine.model.RelativeRectPx
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRenderMode

internal data class MeasuredTableRowData(
    val sourceRowIndex: Int,
    val isHeaderRow: Boolean,
    val isFooterRow: Boolean,
    val cellStarts: List<Int>,
    val cellMeasured: List<MeasuredParagraph?>,
    val cellStyles: List<BlockTextStyle>,
    val cellAligns: List<BlockAlignment>,
    val cellBoxWidths: List<Int>,
    val cellBoxHeights: Int,
    val bottomBorderPx: Int,
    val rowHeightPx: Int,
    val minLineHeightPx: Int,
)

internal data class ColumnSizingResult(
    val renderMode: TableRenderMode,
    val isWideTable: Boolean,
    val columnWidthsPx: IntArray,
    val preferredColPx: IntArray,
    val effectiveCellPadHPx: Int,
    val cellMaxTokenWidthsPx: Array<IntArray>,
)

internal data class TokenCacheKey(
    val bold: Boolean,
    val textSizeBits: Int,
    val text: String,
)

internal object TableSizingHelpers {

    private data class SpanningCellMetrics(
        val colStart: Int,
        val span: Int,
        val intrinsicPx: Int,
        val maxTokenPx: Int,
    )

    private data class GridCandidate(
        val cellPadHPx: Int,
        val compactFloorPx: Int,
        val preferredColPx: IntArray,
        val minNoBreakColPx: IntArray,
        val preferredSum: Int,
        val minNoBreakSum: Int,
    )

    internal fun TableColumnAlign.toBlockAlignment(): BlockAlignment = when (this) {
        TableColumnAlign.START -> BlockAlignment.NORMAL
        TableColumnAlign.CENTER -> BlockAlignment.CENTER
        TableColumnAlign.END -> BlockAlignment.OPPOSITE
    }

    internal fun computeColumnSizing(
        table: DocBlock.TableBlock,
        measurer: ParagraphMeasurer,
        availableWidthPx: Int,
        enableWideTableHorizontalScroll: Boolean,
        baseCellStyle: BlockTextStyle,
        baseHeaderStyle: BlockTextStyle,
        cellPadHPx: Int,
        ruleWidthPx: Int,
        minColWidthPx: Int,
        maxWideColWidthPx: Int,
        density: Float,
    ): ColumnSizingResult {
        val colCount = table.columnCount
        val measureSafetyPx = maxOf(2, (1.5f * density).roundToInt())
        val compactCellPadHPx = (4f * density).roundToInt().coerceAtLeast(2)
        val tokenCache = HashMap<TokenCacheKey, Int>(64)

        val rawColPrefPx = IntArray(colCount)
        val rawColMaxTokenPx = IntArray(colCount)
        val spanningCells = ArrayList<SpanningCellMetrics>()
        val cellMaxTokenWidthsPx = Array(table.rows.size) { rIdx -> IntArray(table.rows[rIdx].cells.size) }

        for ((rIdx, row) in table.rows.withIndex()) {
            var col = 0
            for ((cIdx, cell) in row.cells.withIndex()) {
                val span = cell.colSpan.coerceIn(1, (colCount - col).coerceAtLeast(1))
                if (!cell.isRowSpanPlaceholder && cell.text.plainText.isNotEmpty()) {
                    val align = (cell.align ?: if (span == 1) {
                        table.columnAlignments.getOrElse(col) { TableColumnAlign.START }
                    } else {
                        TableColumnAlign.START
                    }).toBlockAlignment()
                    val style = (if (cell.isHeader) baseHeaderStyle else baseCellStyle).copy(alignment = align)
                    val intrinsic = measurer.measureIntrinsicWidthPx(cell.text, style)
                    val maxTok = measureCellMaxTokenWidthPx(cell.text, style, intrinsic, measurer, tokenCache)
                    cellMaxTokenWidthsPx[rIdx][cIdx] = maxTok
                    if (span == 1) {
                        if (intrinsic > rawColPrefPx[col]) rawColPrefPx[col] = intrinsic
                        if (maxTok > rawColMaxTokenPx[col]) rawColMaxTokenPx[col] = maxTok
                    } else {
                        spanningCells.add(
                            SpanningCellMetrics(
                                colStart = col,
                                span = span,
                                intrinsicPx = intrinsic,
                                maxTokenPx = maxTok,
                            ),
                        )
                    }
                }
                col += span
            }
        }

        val totalBordersPx = (colCount + 1) * ruleWidthPx
        val availableInnerPx = (availableWidthPx - totalBordersPx).coerceAtLeast(1)
        val hardMinTotalPx = colCount * minColWidthPx + totalBordersPx

        fun evaluateGridCandidate(padHPx: Int): GridCandidate {
            val minBoxForLayoutPx = 32 + 2 * padHPx
            val compactFloorPx = maxOf((32f * density).roundToInt(), minBoxForLayoutPx)
            val preferredColPx = IntArray(colCount) { c ->
                if (rawColPrefPx[c] > 0) {
                    maxOf(rawColPrefPx[c] + 2 * padHPx + measureSafetyPx, compactFloorPx)
                } else {
                    compactFloorPx
                }
            }
            val rawTokenBoxPx = IntArray(colCount) { c ->
                if (rawColMaxTokenPx[c] > 0) {
                    maxOf(rawColMaxTokenPx[c] + 2 * padHPx + measureSafetyPx, compactFloorPx)
                } else {
                    compactFloorPx
                }
            }
            for (sc in spanningCells) {
                val endCol = (sc.colStart + sc.span).coerceAtMost(colCount)
                val borderSpan = ((endCol - sc.colStart - 1).coerceAtLeast(0)) * ruleWidthPx
                if (sc.intrinsicPx > 0) {
                    val neededPref = maxOf(sc.intrinsicPx + 2 * padHPx + measureSafetyPx, compactFloorPx)
                    val currentPrefSpan = (sc.colStart until endCol).sumOf { preferredColPx[it] } + borderSpan
                    if (neededPref > currentPrefSpan) {
                        distributeProportional(
                            target = preferredColPx,
                            startCol = sc.colStart,
                            endColExclusive = endCol,
                            extra = neededPref - currentPrefSpan,
                        )
                    }
                }
                if (sc.maxTokenPx > 0) {
                    val neededTok = maxOf(sc.maxTokenPx + 2 * padHPx + measureSafetyPx, compactFloorPx)
                    val currentTokSpan = (sc.colStart until endCol).sumOf { rawTokenBoxPx[it] } + borderSpan
                    if (neededTok > currentTokSpan) {
                        distributeProportional(
                            target = rawTokenBoxPx,
                            startCol = sc.colStart,
                            endColExclusive = endCol,
                            extra = neededTok - currentTokSpan,
                        )
                    }
                }
            }
            val unbreakableWordCapPx = when (colCount) {
                1 -> availableInnerPx.coerceAtLeast(compactFloorPx)
                2 -> minOf((128f * density).roundToInt(), (availableInnerPx * 0.48f).roundToInt())
                    .coerceAtLeast(compactFloorPx)
                else -> minOf((128f * density).roundToInt(), (availableInnerPx * 0.50f).roundToInt())
                    .coerceAtLeast(compactFloorPx)
            }
            val minNoBreakColPx = IntArray(colCount) { c ->
                minOf(preferredColPx[c], rawTokenBoxPx[c].coerceIn(compactFloorPx, unbreakableWordCapPx))
            }
            return GridCandidate(
                cellPadHPx = padHPx,
                compactFloorPx = compactFloorPx,
                preferredColPx = preferredColPx,
                minNoBreakColPx = minNoBreakColPx,
                preferredSum = preferredColPx.sum(),
                minNoBreakSum = minNoBreakColPx.sum(),
            )
        }

        fun expandSurplusForFittingGrid(cand: GridCandidate): IntArray {
            val alloc = cand.preferredColPx.copyOf()
            val wideThreshold = (420f * density).roundToInt()
            val surplus = (availableInnerPx - cand.preferredSum).coerceAtLeast(0)
            if (surplus > 0) {
                if (availableWidthPx <= wideThreshold || cand.preferredSum >= (availableInnerPx * 0.72f).roundToInt()) {
                    distributeProportional(alloc, 0, colCount, surplus)
                } else {
                    val capExtra = (32f * density).roundToInt().coerceAtLeast(0)
                    for (c in 0 until colCount) {
                        val share = ((surplus.toLong() * cand.preferredColPx[c]) / cand.preferredSum.coerceAtLeast(1)).toInt()
                        alloc[c] += minOf(share, capExtra)
                    }
                }
            }
            return alloc
        }

        val std = evaluateGridCandidate(cellPadHPx)
        if (colCount == 1) {
            val cols = if (std.preferredSum <= availableInnerPx) {
                expandSurplusForFittingGrid(std)
            } else {
                intArrayOf(availableInnerPx.coerceAtLeast(std.compactFloorPx))
            }
            return ColumnSizingResult(
                renderMode = TableRenderMode.GRID,
                isWideTable = false,
                columnWidthsPx = cols,
                preferredColPx = std.preferredColPx,
                effectiveCellPadHPx = cellPadHPx,
                cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
            )
        }

        fun tryFitGrid(cand: GridCandidate): ColumnSizingResult? {
            if (hardMinTotalPx > availableWidthPx) return null
            if (cand.preferredSum <= availableInnerPx) {
                return ColumnSizingResult(
                    renderMode = TableRenderMode.GRID,
                    isWideTable = false,
                    columnWidthsPx = expandSurplusForFittingGrid(cand),
                    preferredColPx = cand.preferredColPx,
                    effectiveCellPadHPx = cand.cellPadHPx,
                    cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
                )
            }
            if (cand.minNoBreakSum <= availableInnerPx) {
                val gridAlloc = cand.minNoBreakColPx.copyOf()
                val surplus = availableInnerPx - cand.minNoBreakSum
                if (surplus > 0) {
                    val needs = IntArray(colCount) { c -> (cand.preferredColPx[c] - gridAlloc[c]).coerceAtLeast(0) }
                    val totalNeed = needs.sum()
                    if (totalNeed > 0) {
                        var added = 0
                        for (c in 0 until colCount) {
                            val need = needs[c]
                            if (need > 0) {
                                val delta = minOf(need, ((surplus.toLong() * need) / totalNeed).toInt())
                                gridAlloc[c] += delta
                                added += delta
                            }
                        }
                        var rem = surplus - added
                        var c = 0
                        while (rem > 0 && c < colCount) {
                            if (gridAlloc[c] < cand.preferredColPx[c]) {
                                gridAlloc[c]++
                                rem--
                            }
                            c++
                        }
                        if (rem > 0) {
                            distributeProportional(gridAlloc, 0, colCount, rem)
                        }
                    } else {
                        distributeProportional(gridAlloc, 0, colCount, surplus)
                    }
                }
                val avgCompression = cand.preferredColPx.indices
                    .map { cand.preferredColPx[it].toFloat() / gridAlloc[it].coerceAtLeast(1) }
                    .average()
                if (colCount >= 4 && avgCompression > 3.0) {
                    return null
                }
                return ColumnSizingResult(
                    renderMode = TableRenderMode.GRID,
                    isWideTable = false,
                    columnWidthsPx = gridAlloc,
                    preferredColPx = cand.preferredColPx,
                    effectiveCellPadHPx = cand.cellPadHPx,
                    cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
                )
            }
            return null
        }

        tryFitGrid(std)?.let { return it }
        if (hardMinTotalPx <= availableWidthPx && compactCellPadHPx < cellPadHPx) {
            val cmp = evaluateGridCandidate(compactCellPadHPx)
            tryFitGrid(cmp)?.let { return it }
        }

        if (colCount == 2 && hardMinTotalPx <= availableWidthPx) {
            val floor2 = minOf(std.compactFloorPx, availableInnerPx / 2).coerceAtLeast(1)
            val alloc = IntArray(2) { c ->
                val share = ((availableInnerPx.toLong() * std.minNoBreakColPx[c]) /
                    std.minNoBreakSum.coerceAtLeast(1)).toInt()
                share.coerceAtLeast(floor2)
            }
            val excess = alloc.sum() - availableInnerPx
            if (excess > 0) {
                shrinkViewerWidths(alloc, 0, 2, excess, floorPx = floor2)
            } else if (excess < 0) {
                distributeProportional(alloc, 0, 2, -excess)
            }
            return ColumnSizingResult(
                renderMode = TableRenderMode.GRID,
                isWideTable = false,
                columnWidthsPx = alloc,
                preferredColPx = std.preferredColPx,
                effectiveCellPadHPx = compactCellPadHPx,
                cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
            )
        }

        return if (enableWideTableHorizontalScroll) {
            val wideFloorPx = if (hardMinTotalPx > availableWidthPx) minColWidthPx else std.compactFloorPx
            val wideCols = IntArray(colCount) { c ->
                maxOf(std.minNoBreakColPx[c], std.preferredColPx[c].coerceAtMost(maxWideColWidthPx))
                    .coerceAtLeast(wideFloorPx)
            }
            val wideSum = wideCols.sum()
            if (wideSum <= availableInnerPx) {
                if (wideSum < availableInnerPx) {
                    distributeProportional(wideCols, 0, colCount, availableInnerPx - wideSum)
                }
                ColumnSizingResult(
                    renderMode = TableRenderMode.GRID,
                    isWideTable = false,
                    columnWidthsPx = wideCols,
                    preferredColPx = std.preferredColPx,
                    effectiveCellPadHPx = cellPadHPx,
                    cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
                )
            } else {
                ColumnSizingResult(
                    renderMode = TableRenderMode.WIDE_SCROLL_GRID,
                    isWideTable = true,
                    columnWidthsPx = wideCols,
                    preferredColPx = std.preferredColPx,
                    effectiveCellPadHPx = cellPadHPx,
                    cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
                )
            }
        } else {
            ColumnSizingResult(
                renderMode = TableRenderMode.STACKED_CARDS,
                isWideTable = true,
                columnWidthsPx = std.minNoBreakColPx,
                preferredColPx = std.preferredColPx,
                effectiveCellPadHPx = cellPadHPx,
                cellMaxTokenWidthsPx = cellMaxTokenWidthsPx,
            )
        }
    }

    internal fun distributeProportional(
        target: IntArray,
        startCol: Int,
        endColExclusive: Int,
        extra: Int,
    ) {
        if (extra <= 0 || endColExclusive <= startCol) return
        val sum = (startCol until endColExclusive).sumOf { target[it] }
        if (sum <= 0) {
            val count = endColExclusive - startCol
            val each = extra / count
            var rem = extra % count
            for (c in startCol until endColExclusive) {
                target[c] += each + if (rem > 0) { rem--; 1 } else 0
            }
            return
        }
        var added = 0
        for (c in startCol until endColExclusive) {
            val share = ((extra.toLong() * target[c]) / sum).toInt()
            target[c] += share
            added += share
        }
        var rem = extra - added
        var c = endColExclusive - 1
        while (rem > 0 && c >= startCol) {
            target[c]++
            rem--
            c--
        }
    }

    internal fun extractUnbreakableTokenRanges(text: String): List<IntRange> {
        val len = text.length
        if (len == 0) return emptyList()
        val ranges = ArrayList<IntRange>()
        var i = 0
        while (i < len) {
            while (i < len && text[i].isWhitespace()) i++
            if (i >= len) break
            val runStart = i
            while (i < len && !text[i].isWhitespace()) i++
            val runEnd = i

            var segStart = runStart
            var idx = runStart
            while (idx < runEnd) {
                val ch = text[idx]
                when {
                    ch.isCjkBreakable() -> {
                        if (segStart < idx) {
                            ranges.add(IntRange(segStart, idx - 1))
                        }
                        ranges.add(IntRange(idx, idx))
                        segStart = idx + 1
                    }
                    ch == '\u00AD' || ch == '\u200B' -> {
                        ranges.add(IntRange(segStart, idx))
                        segStart = idx + 1
                    }
                    ch == '-' || ch == '/' || ch == '\u2013' || ch == '\u2014' -> {
                        if (idx - segStart >= 2 &&
                            text[idx - 1].isLetterOrDigit() &&
                            idx + 2 < runEnd &&
                            text[idx + 1].isLetterOrDigit()
                        ) {
                            ranges.add(IntRange(segStart, idx))
                            segStart = idx + 1
                        }
                    }
                }
                idx++
            }
            if (segStart < runEnd) {
                ranges.add(IntRange(segStart, runEnd - 1))
            }
        }
        return ranges
    }

    private fun Char.isCjkBreakable(): Boolean =
        this in '\u3040'..'\u30FF' ||
            this in '\u3400'..'\u4DBF' ||
            this in '\u4E00'..'\u9FFF' ||
            this in '\uAC00'..'\uD7AF' ||
            this in '\uF900'..'\uFAFF'

    internal fun sliceRichText(
        rich: RichText,
        start: Int,
        endExclusive: Int,
    ): RichText {
        val sub = rich.plainText.substring(start, endExclusive)
        val subLen = sub.length
        val slicedSpans = if (rich.spans.isEmpty()) {
            emptyList()
        } else {
            rich.spans.mapNotNull { span ->
                val s = (maxOf(span.start, start) - start).coerceIn(0, subLen)
                val e = (minOf(span.end, endExclusive) - start).coerceIn(0, subLen)
                if (e > s) span.copy(start = s, end = e) else null
            }
        }
        val slicedFootnotes = if (rich.footnotes.isEmpty()) {
            emptyList()
        } else {
            rich.footnotes.mapNotNull { fn ->
                if (fn.start < endExclusive && fn.end > start) {
                    val s = (maxOf(fn.start, start) - start).coerceIn(0, subLen)
                    val e = (minOf(fn.end, endExclusive) - start).coerceIn(0, subLen)
                    if (e > s) fn.copy(start = s, end = e) else null
                } else {
                    null
                }
            }
        }
        return RichText(
            plainText = sub,
            spans = slicedSpans,
            footnotes = slicedFootnotes,
        )
    }

    private fun RichText.hasWidthAffectingSpans(): Boolean =
        footnotes.isNotEmpty() ||
            spans.any { it.style != InlineStyle.UNDERLINE && it.style != InlineStyle.STRIKETHROUGH }

    internal fun measureCellMaxTokenWidthPx(
        text: RichText,
        style: BlockTextStyle,
        intrinsicWidthPx: Int,
        measurer: ParagraphMeasurer,
        cache: MutableMap<TokenCacheKey, Int>,
    ): Int {
        if (text.plainText.isEmpty() || intrinsicWidthPx <= 0) return 0
        val ranges = extractUnbreakableTokenRanges(text.plainText)
        if (ranges.isEmpty()) return 0
        if (ranges.size == 1 && ranges[0].first == 0 && ranges[0].last == text.plainText.lastIndex) {
            return intrinsicWidthPx
        }
        val hasSpans = text.hasWidthAffectingSpans()
        val textSizeBits = style.textSizePx.toRawBits()
        var maxW = 0
        for (r in ranges) {
            val endExclusive = r.last + 1
            val w = if (!hasSpans) {
                val seg = text.plainText.substring(r.first, endExclusive)
                cache.getOrPut(TokenCacheKey(style.bold, textSizeBits, seg)) {
                    measurer.measureIntrinsicWidthPx(RichText.plain(seg), style)
                }
            } else {
                measurer.measureIntrinsicWidthPx(sliceRichText(text, r.first, endExclusive), style)
            }
            if (w > maxW) maxW = w
        }
        return minOf(maxW, intrinsicWidthPx)
    }

    internal fun buildExpandButtonRect(
        sliceWidthPx: Int,
        barTopYPx: Int,
        barHeightPx: Int,
        density: Float,
    ): RelativeRectPx {
        val btnW = minOf((104f * density).roundToInt(), (sliceWidthPx * 0.45f).roundToInt()).coerceAtLeast(48)
        val btnH = (26f * density).roundToInt().coerceIn(18, barHeightPx.coerceAtLeast(18))
        val top = barTopYPx + ((barHeightPx - btnH) / 2).coerceAtLeast(0)
        val right = sliceWidthPx.coerceAtLeast(btnW)
        val left = (right - btnW).coerceAtLeast(0)
        return RelativeRectPx(left = left, top = top, right = right, bottom = top + btnH)
    }

    internal fun rowStartGlobalOffset(
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        rowIndex: Int,
    ): Int {
        val row = table.rows.getOrNull(rowIndex) ?: return blockGlobalStart
        val firstCellIdx = row.cells.indexOfFirst { !it.isRowSpanPlaceholder }.takeIf { it >= 0 } ?: 0
        return blockGlobalStart + table.charOffsetForCell(rowIndex, firstCellIdx, 0)
    }

    internal fun rowEndGlobalOffset(
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        blockGlobalEnd: Int,
        rowIndex: Int,
    ): Int {
        val row = table.rows.getOrNull(rowIndex) ?: return blockGlobalEnd
        val lastIdx = row.cells.lastIndex
        val lastLen = if (lastIdx >= 0) row.cells[lastIdx].text.plainText.length else 0
        val off = blockGlobalStart + table.charOffsetForCell(rowIndex, lastIdx.coerceAtLeast(0), lastLen)
        return off.coerceIn(blockGlobalStart, blockGlobalEnd)
    }

    internal fun rowPartGlobalOffset(
        table: DocBlock.TableBlock,
        blockGlobalStart: Int,
        rowIndex: Int,
        data: MeasuredTableRowData,
        cellLineStarts: IntArray,
    ): Int {
        val row = table.rows.getOrNull(rowIndex) ?: return blockGlobalStart
        var minCellStart = Int.MAX_VALUE
        for (cIdx in row.cells.indices) {
            val mp = data.cellMeasured[cIdx] ?: continue
            if (mp.lineCount <= 0 || cellLineStarts[cIdx] >= mp.lineCount) continue
            val line = cellLineStarts[cIdx].coerceAtLeast(0)
            val localInCell = mp.getLineCharStart(line).coerceIn(0, row.cells[cIdx].text.plainText.length)
            val off = table.charOffsetForCell(rowIndex, cIdx, localInCell)
            if (off < minCellStart) minCellStart = off
        }
        return if (minCellStart == Int.MAX_VALUE) {
            rowStartGlobalOffset(table, blockGlobalStart, rowIndex)
        } else {
            blockGlobalStart + minCellStart
        }
    }

    internal fun shrinkViewerWidthsToFloors(
        widths: IntArray,
        startIdx: Int,
        endExclusive: Int,
        amount: Int,
        floors: IntArray,
    ): Int {
        if (amount <= 0 || endExclusive <= startIdx) return amount.coerceAtLeast(0)
        val totalSlack = (startIdx until endExclusive).sumOf { (widths[it] - floors[it]).coerceAtLeast(0) }
        if (totalSlack <= 0) return amount
        var remaining = amount
        for (i in startIdx until endExclusive) {
            val slack = (widths[i] - floors[i]).coerceAtLeast(0)
            if (slack <= 0) continue
            val cut = minOf(slack, ((amount.toLong() * slack) / totalSlack).toInt())
            widths[i] -= cut
            remaining -= cut
        }
        while (remaining > 0) {
            var widestIdx = -1
            var widestSlack = 0
            for (i in startIdx until endExclusive) {
                val slack = (widths[i] - floors[i]).coerceAtLeast(0)
                if (slack > widestSlack) {
                    widestSlack = slack
                    widestIdx = i
                }
            }
            if (widestIdx < 0) break
            widths[widestIdx]--
            remaining--
        }
        return remaining
    }

    internal fun shrinkViewerWidths(
        widths: IntArray,
        startIdx: Int,
        endExclusive: Int,
        amount: Int,
        floorPx: Int,
    ) {
        if (amount <= 0 || endExclusive <= startIdx) return
        val floors = IntArray(widths.size) { floorPx }
        var remaining = shrinkViewerWidthsToFloors(widths, startIdx, endExclusive, amount, floors)
        while (remaining > 0) {
            var widestIdx = -1
            var widestVal = 1
            for (i in startIdx until endExclusive) {
                if (widths[i] > widestVal) {
                    widestVal = widths[i]
                    widestIdx = i
                }
            }
            if (widestIdx < 0) break
            widths[widestIdx]--
            remaining--
        }
    }
}
