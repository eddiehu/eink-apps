package com.epod.reader.engine.layout

import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineBacklinkSpan
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.MeasuredParagraph
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RenderedTableRow
import com.epod.reader.engine.model.TableRenderMode

internal data class SliceBounds(
    val slice: PageSlice,
    val charStart: Int,
    val charEnd: Int,
)

internal class PageBuilder(initialTopPx: Int) {
    val items = ArrayList<PageSlice>()
    val slicesWithBounds = ArrayList<SliceBounds>()
    var cursorY: Int = initialTopPx
    var contentBottomPx: Int = initialTopPx
    var minCharStart: Int? = null
    var maxCharEnd: Int? = null
    var lastCssBottomGapPx: Int = 0

    fun addSlice(
        slice: PageSlice,
        charStart: Int,
        charEnd: Int,
        nextCursorY: Int,
    ) {
        items.add(slice)
        slicesWithBounds.add(SliceBounds(slice, charStart, charEnd))
        contentBottomPx = maxOf(contentBottomPx, slice.yPx + slice.heightPx)
        cursorY = nextCursorY
        minCharStart = minCharStart?.let { minOf(it, charStart) } ?: charStart
        maxCharEnd = maxCharEnd?.let { maxOf(it, charEnd) } ?: charEnd
    }
}

/** Vertical span for a continuous blockquote left-border bar rendered on a single page. */
data class QuoteBarRun(
    val xPx: Int,
    val widthPx: Int,
    val topPx: Int,
    val bottomPx: Int,
)

/**
 * Coalesces consecutive [PageSlice.TextSlice] items that belong to the same non-zero
 * [PageSlice.TextSlice.quoteGroupId] and share identical bar geometry into single continuous
 * [QuoteBarRun] spans per page.
 */
fun computePageQuoteBarRuns(items: List<PageSlice>): List<QuoteBarRun> {
    if (items.isEmpty()) return emptyList()
    val runs = ArrayList<QuoteBarRun>()
    var activeGroupId = 0
    var activeX = 0
    var activeWidth = 0
    var activeTop = 0
    var activeBottom = 0

    fun flushActive() {
        if (activeWidth > 0) {
            runs.add(
                QuoteBarRun(
                    xPx = activeX,
                    widthPx = activeWidth,
                    topPx = activeTop,
                    bottomPx = activeBottom,
                ),
            )
            activeGroupId = 0
            activeX = 0
            activeWidth = 0
            activeTop = 0
            activeBottom = 0
        }
    }

    for (slice in items) {
        if (slice is PageSlice.TextSlice && slice.quoteBarWidthPx > 0) {
            val sliceTop = slice.yPx
            val sliceBottom = slice.yPx + slice.heightPx
            val canMerge = activeWidth > 0 &&
                slice.quoteGroupId > 0 &&
                activeGroupId == slice.quoteGroupId &&
                activeX == slice.quoteBarX &&
                activeWidth == slice.quoteBarWidthPx
            if (canMerge) {
                activeTop = minOf(activeTop, sliceTop)
                activeBottom = maxOf(activeBottom, sliceBottom)
            } else {
                flushActive()
                activeGroupId = slice.quoteGroupId
                activeX = slice.quoteBarX
                activeWidth = slice.quoteBarWidthPx
                activeTop = sliceTop
                activeBottom = sliceBottom
            }
        } else {
            flushActive()
        }
    }
    flushActive()
    return runs
}

/**
 * Handles final-page footer reservation rebalancing, trailing slice splitting, and Y-shift/link
 * helpers for [PageLayoutEngine].
 */
internal object PageFooterAndSpreadBalancer {

    fun rebalanceFinalPageForFooter(
        doc: ParsedDocument,
        rawPages: ArrayList<PageBuilder>,
        contentTopPx: Int,
        maxFinalBottomPx: Int,
    ) {
        val totalChars = doc.totalChars
        val lastIdx = rawPages.lastIndex
        val originalLast = rawPages[lastIdx]
        val slices = originalLast.slicesWithBounds
        val availOnFinal = (maxFinalBottomPx - contentTopPx).coerceAtLeast(1)

        fun appendCompletionFooterPage() {
            val footerPage = PageBuilder(contentTopPx).apply {
                minCharStart = totalChars
                maxCharEnd = totalChars
            }
            rawPages.add(footerPage)
        }

        if (slices.size <= 1) {
            val single = slices.firstOrNull()
            val textSlice = single?.slice as? PageSlice.TextSlice
            if (single != null && textSlice != null && textSlice.lastLine > textSlice.firstLine) {
                if (trySplitTrailingTextSlice(
                        doc = doc,
                        rawPages = rawPages,
                        lastIdx = lastIdx,
                        prefixSlices = emptyList(),
                        targetBounds = single,
                        textSlice = textSlice,
                        contentTopPx = contentTopPx,
                        availOnFinal = availOnFinal,
                    )
                ) {
                    return
                }
            }
            val tableSlice = single?.slice as? PageSlice.TableSlice
            if (single != null && tableSlice != null) {
                if (trySplitTrailingTableSlice(
                        doc = doc,
                        rawPages = rawPages,
                        lastIdx = lastIdx,
                        prefixSlices = emptyList(),
                        targetBounds = single,
                        tableSlice = tableSlice,
                        contentTopPx = contentTopPx,
                        availOnFinal = availOnFinal,
                    )
                ) {
                    return
                }
            }
            appendCompletionFooterPage()
            return
        }

        // Multiple slices on last page: headPage is non-final and already fits <= contentBottomLimitPx!
        // Check if moving trailing slice(s) starting at splitIndex = slices.size - 1 fits <= availOnFinal.
        val lastSliceBottom = slices.last().let { it.slice.yPx + it.slice.heightPx }
        var splitIndex = slices.size - 1
        val singleLastSpan = lastSliceBottom - slices[splitIndex].slice.yPx
        if (singleLastSpan <= availOnFinal) {
            // Keep immediately preceding heading attached to its body slice if both fit on final page
            if (splitIndex >= 2) {
                val prevSlice = slices[splitIndex - 1].slice
                if (prevSlice is PageSlice.TextSlice && prevSlice.isHeading) {
                    val withHeadingSpan = lastSliceBottom - prevSlice.yPx
                    if (withHeadingSpan <= availOnFinal) {
                        splitIndex--
                    }
                }
            }

            val headSlices = slices.subList(0, splitIndex)
            val tailSlices = slices.subList(splitIndex, slices.size)

            val headPage = PageBuilder(contentTopPx)
            for (entry in headSlices) {
                headPage.addSlice(
                    slice = entry.slice,
                    charStart = entry.charStart,
                    charEnd = entry.charEnd,
                    nextCursorY = entry.slice.yPx + entry.slice.heightPx,
                )
            }

            val shiftY = tailSlices.first().slice.yPx - contentTopPx
            val tailPage = PageBuilder(contentTopPx)
            for (entry in tailSlices) {
                val shifted = shiftSliceY(entry.slice, -shiftY)
                tailPage.addSlice(
                    slice = shifted,
                    charStart = entry.charStart,
                    charEnd = entry.charEnd,
                    nextCursorY = shifted.yPx + shifted.heightPx,
                )
            }

            rawPages[lastIdx] = headPage
            rawPages.add(tailPage)
            return
        }

        // Even slices.last() alone exceeds availOnFinal: split its lines if it's a multi-line TextSlice or multi-row TableSlice
        val lastBounds = slices.last()
        val lastTextSlice = lastBounds.slice as? PageSlice.TextSlice
        if (lastTextSlice != null && lastTextSlice.lastLine > lastTextSlice.firstLine) {
            if (trySplitTrailingTextSlice(
                    doc = doc,
                    rawPages = rawPages,
                    lastIdx = lastIdx,
                    prefixSlices = slices.subList(0, slices.size - 1),
                    targetBounds = lastBounds,
                    textSlice = lastTextSlice,
                    contentTopPx = contentTopPx,
                    availOnFinal = availOnFinal,
                )
            ) {
                return
            }
        }
        val lastTableSlice = lastBounds.slice as? PageSlice.TableSlice
        if (lastTableSlice != null) {
            if (trySplitTrailingTableSlice(
                    doc = doc,
                    rawPages = rawPages,
                    lastIdx = lastIdx,
                    prefixSlices = slices.subList(0, slices.size - 1),
                    targetBounds = lastBounds,
                    tableSlice = lastTableSlice,
                    contentTopPx = contentTopPx,
                    availOnFinal = availOnFinal,
                )
            ) {
                return
            }
        }

        // Otherwise keep originalLast intact as penultimate page and append a single footerPage
        appendCompletionFooterPage()
    }

    private fun trySplitTrailingTableSlice(
        doc: ParsedDocument,
        rawPages: ArrayList<PageBuilder>,
        lastIdx: Int,
        prefixSlices: List<SliceBounds>,
        targetBounds: SliceBounds,
        tableSlice: PageSlice.TableSlice,
        contentTopPx: Int,
        availOnFinal: Int,
    ): Boolean {
        val headerCount = if (tableSlice.renderMode == TableRenderMode.STACKED_CARDS) {
            0
        } else {
            tableSlice.repeatedHeaderRowCount.coerceIn(0, tableSlice.rows.size)
        }
        if (tableSlice.rows.size - headerCount < 2) {
            return false
        }

        val noticeGapPx = if (tableSlice.truncationNoticeMeasured != null && tableSlice.rows.isNotEmpty()) {
            val lastRowBottom = tableSlice.rows.last().let { it.yOffsetPx + it.heightPx }
            (tableSlice.truncationNoticeOffsetYPx - lastRowBottom).coerceAtLeast(0)
        } else {
            0
        }
        val noticeTotalH = if (tableSlice.truncationNoticeMeasured != null) {
            noticeGapPx + tableSlice.truncationNoticeHeightPx
        } else {
            0
        }

        val tailHeaderReservePx = when {
            tableSlice.renderMode == TableRenderMode.STACKED_CARDS ->
                tableSlice.expandBarHeightPx + tableSlice.ruleWidthPx
            headerCount > 0 -> tableSlice.ruleWidthPx + (0 until headerCount).sumOf { tableSlice.rows[it].heightPx }
            else -> tableSlice.ruleWidthPx
        }

        // Find earliest splitRowIdx in (headerCount + 1)..lastIndex whose moved suffix fits inside availOnFinal
        var chosenSplitIdx = -1
        var runningMovedH = noticeTotalH
        for (idx in tableSlice.rows.lastIndex downTo (headerCount + 1)) {
            if (idx < tableSlice.rows.lastIndex) {
                val curR = tableSlice.rows[idx]
                val nxtR = tableSlice.rows[idx + 1]
                runningMovedH += (nxtR.yOffsetPx - (curR.yOffsetPx + curR.heightPx)).coerceAtLeast(0)
            }
            runningMovedH += tableSlice.rows[idx].heightPx
            if (tailHeaderReservePx + runningMovedH <= availOnFinal) {
                chosenSplitIdx = idx
            } else {
                break
            }
        }
        if (chosenSplitIdx < 0) return false

        val headRows = tableSlice.rows.subList(0, chosenSplitIdx).toList()
        val movedRowsRaw = tableSlice.rows.subList(chosenSplitIdx, tableSlice.rows.size)

        val headLastBottom = headRows.last().let { it.yOffsetPx + it.heightPx }
        val headY = if (prefixSlices.isEmpty()) contentTopPx else tableSlice.yPx
        val headSlice = tableSlice.copy(
            yPx = headY,
            heightPx = headLastBottom,
            rows = headRows,
            truncationNoticeText = null,
            truncationNoticeMeasured = null,
            truncationNoticeOffsetYPx = 0,
            truncationNoticeHeightPx = 0,
        )

        val tailRows = ArrayList<RenderedTableRow>(headerCount + movedRowsRaw.size)
        var tailCurY = if (tableSlice.renderMode == TableRenderMode.STACKED_CARDS) {
            tableSlice.expandBarHeightPx + tableSlice.ruleWidthPx
        } else {
            tableSlice.ruleWidthPx
        }

        if (tableSlice.renderMode != TableRenderMode.STACKED_CARDS && headerCount > 0) {
            for (hIdx in 0 until headerCount) {
                val hdr = tableSlice.rows[hIdx]
                tailRows.add(
                    hdr.copy(
                        isRepeatedHeader = true,
                        yOffsetPx = tailCurY,
                    ),
                )
                tailCurY += hdr.heightPx
            }
        }
        val tailGridTopY = if (tableSlice.renderMode == TableRenderMode.STACKED_CARDS) {
            tableSlice.expandBarHeightPx
        } else {
            0
        }
        val tailRepeatedHeaderH = if (tableSlice.renderMode == TableRenderMode.STACKED_CARDS) {
            tableSlice.expandBarHeightPx
        } else if (headerCount > 0) {
            tailCurY
        } else {
            0
        }

        for ((mIdx, row) in movedRowsRaw.withIndex()) {
            if (mIdx > 0) {
                val prevOrig = movedRowsRaw[mIdx - 1]
                val gap = (row.yOffsetPx - (prevOrig.yOffsetPx + prevOrig.heightPx)).coerceAtLeast(0)
                tailCurY += gap
            }
            val updatedCells = if (mIdx == 0 && row.cells.any { !it.hasTopRule }) {
                row.cells.map { it.copy(hasTopRule = true) }
            } else {
                row.cells
            }
            tailRows.add(row.copy(yOffsetPx = tailCurY, cells = updatedCells))
            tailCurY += row.heightPx
        }

        val tailNoticeOffsetY: Int
        val tailNoticeH: Int
        if (tableSlice.truncationNoticeMeasured != null) {
            tailNoticeOffsetY = tailCurY + noticeGapPx
            tailNoticeH = tableSlice.truncationNoticeHeightPx
            tailCurY = tailNoticeOffsetY + tailNoticeH
        } else {
            tailNoticeOffsetY = 0
            tailNoticeH = 0
        }

        val tailExpandRect = tableSlice.expandButtonRectPx?.let { rect ->
            val btnH = rect.bottom - rect.top
            val top = ((tableSlice.expandBarHeightPx - btnH) / 2).coerceAtLeast(0)
            rect.copy(top = top, bottom = top + btnH)
        }

        val tailSlice = tableSlice.copy(
            yPx = contentTopPx,
            heightPx = tailCurY,
            isContinuation = true,
            repeatedHeaderRowCount = if (tableSlice.renderMode == TableRenderMode.STACKED_CARDS) 0 else headerCount,
            repeatedHeaderHeightPx = tailRepeatedHeaderH,
            captionText = null,
            captionMeasured = null,
            captionOffsetYPx = 0,
            captionHeightPx = 0,
            gridTopOffsetYPx = tailGridTopY,
            rows = tailRows,
            truncationNoticeOffsetYPx = tailNoticeOffsetY,
            truncationNoticeHeightPx = tailNoticeH,
            expandButtonRectPx = tailExpandRect,
        )

        val tableBlock = doc.blocks.getOrNull(tableSlice.blockIndex) as? DocBlock.TableBlock
        val blockBase = doc.blockStartOffsets.getOrElse(tableSlice.blockIndex) { targetBounds.charStart }
        val midChar = if (tableBlock != null) {
            val firstMovedRow = movedRowsRaw.first()
            val firstCell = firstMovedRow.cells.firstOrNull { !it.isRowSpanPlaceholder }
                ?: firstMovedRow.cells.firstOrNull()
            val localInCell = if (firstCell?.measured != null && firstCell.firstLine > 0) {
                firstCell.measured.getLineCharStart(firstCell.firstLine)
            } else {
                0
            }
            val localOffset = tableBlock.charOffsetForCell(
                rowIndex = firstMovedRow.sourceRowIndex,
                cellIndex = firstCell?.cellIndex?.coerceAtLeast(0) ?: 0,
                inCellOffset = localInCell,
            )
            (blockBase + localOffset).coerceIn(targetBounds.charStart, targetBounds.charEnd)
        } else {
            targetBounds.charEnd
        }

        val headPage = PageBuilder(contentTopPx)
        for (entry in prefixSlices) {
            headPage.addSlice(
                slice = entry.slice,
                charStart = entry.charStart,
                charEnd = entry.charEnd,
                nextCursorY = entry.slice.yPx + entry.slice.heightPx,
            )
        }
        headPage.addSlice(
            slice = headSlice,
            charStart = targetBounds.charStart,
            charEnd = midChar,
            nextCursorY = headY + headSlice.heightPx,
        )

        val tailPage = PageBuilder(contentTopPx)
        tailPage.addSlice(
            slice = tailSlice,
            charStart = midChar,
            charEnd = targetBounds.charEnd,
            nextCursorY = contentTopPx + tailSlice.heightPx,
        )

        rawPages[lastIdx] = headPage
        rawPages.add(tailPage)
        return true
    }

    private fun trySplitTrailingTextSlice(
        doc: ParsedDocument,
        rawPages: ArrayList<PageBuilder>,
        lastIdx: Int,
        prefixSlices: List<SliceBounds>,
        targetBounds: SliceBounds,
        textSlice: PageSlice.TextSlice,
        contentTopPx: Int,
        availOnFinal: Int,
    ): Boolean {
        val mp = textSlice.measuredParagraph
        var chosenSplitAfter = -1
        for (candidate in (textSlice.lastLine - 1) downTo textSlice.firstLine) {
            val tailTop = mp.getLineTop(candidate + 1)
            val tailHeight = (mp.getLineBottom(textSlice.lastLine) - tailTop).coerceAtLeast(1)
            if (tailHeight <= availOnFinal) {
                chosenSplitAfter = candidate
            } else {
                break
            }
        }
        if (chosenSplitAfter < 0) return false
        val splitAfter = chosenSplitAfter
        val tailTop = mp.getLineTop(splitAfter + 1)
        val tailHeight = (mp.getLineBottom(textSlice.lastLine) - tailTop).coerceAtLeast(1)

        val top0 = mp.getLineTop(textSlice.firstLine)
        val headHeight = (mp.getLineBottom(splitAfter) - top0).coerceAtLeast(1)
        val rawPlain = doc.blocks.getOrNull(textSlice.blockIndex)?.let(::extractBlockPlainText).orEmpty()

        val blockBase = targetBounds.charStart - mp.getLineCharStart(textSlice.firstLine)
        val midChar = (blockBase + mp.getLineCharEnd(splitAfter))
            .coerceIn(targetBounds.charStart, targetBounds.charEnd)

        val headPage = PageBuilder(contentTopPx)
        for (entry in prefixSlices) {
            headPage.addSlice(
                slice = entry.slice,
                charStart = entry.charStart,
                charEnd = entry.charEnd,
                nextCursorY = entry.slice.yPx + entry.slice.heightPx,
            )
        }
        val headY = if (prefixSlices.isEmpty()) contentTopPx else textSlice.yPx
        val headStart = mp.getLineCharStart(textSlice.firstLine).coerceIn(0, rawPlain.length)
        val headEnd = if (splitAfter >= mp.lineCount - 1) {
            rawPlain.length
        } else {
            mp.getLineCharEnd(splitAfter).coerceIn(headStart, rawPlain.length)
        }
        val tailStart = mp.getLineCharStart(splitAfter + 1).coerceIn(0, rawPlain.length)
        val tailEnd = if (textSlice.lastLine >= mp.lineCount - 1) {
            rawPlain.length
        } else {
            mp.getLineCharEnd(textSlice.lastLine).coerceIn(tailStart, rawPlain.length)
        }
        headPage.addSlice(
            slice = textSlice.copy(
                yPx = headY,
                heightPx = headHeight,
                lastLine = splitAfter,
                plainTextSlice = slicePlainText(mp, rawPlain, textSlice.firstLine, splitAfter),
                links = filterLinksForRange(textSlice.links, headStart, headEnd),
                footnotes = filterFootnotesForRange(textSlice.footnotes, headStart, headEnd),
                backlinks = filterBacklinksForRange(textSlice.backlinks, headStart, headEnd),
            ),
            charStart = targetBounds.charStart,
            charEnd = midChar,
            nextCursorY = headY + headHeight,
        )

        val tailPage = PageBuilder(contentTopPx)
        tailPage.addSlice(
            slice = textSlice.copy(
                yPx = contentTopPx,
                heightPx = tailHeight,
                firstLine = splitAfter + 1,
                plainTextSlice = slicePlainText(mp, rawPlain, splitAfter + 1, textSlice.lastLine),
                listPrefix = null,
                links = filterLinksForRange(textSlice.links, tailStart, tailEnd),
                footnotes = filterFootnotesForRange(textSlice.footnotes, tailStart, tailEnd),
                backlinks = filterBacklinksForRange(textSlice.backlinks, tailStart, tailEnd),
            ),
            charStart = midChar,
            charEnd = targetBounds.charEnd,
            nextCursorY = contentTopPx + tailHeight,
        )

        rawPages[lastIdx] = headPage
        rawPages.add(tailPage)
        return true
    }

    fun filterLinksForRange(
        links: List<InlineLinkSpan>,
        rangeStart: Int,
        rangeEnd: Int,
    ): List<InlineLinkSpan> {
        if (links.isEmpty() || rangeEnd <= rangeStart) return emptyList()
        return links.filter { it.end > rangeStart && it.start < rangeEnd }
    }

    fun filterFootnotesForRange(
        footnotes: List<InlineFootnoteSpan>,
        rangeStart: Int,
        rangeEnd: Int,
    ): List<InlineFootnoteSpan> {
        if (footnotes.isEmpty() || rangeEnd <= rangeStart) return emptyList()
        return footnotes.filter { it.end > rangeStart && it.start < rangeEnd }
    }

    fun filterBacklinksForRange(
        backlinks: List<InlineBacklinkSpan>,
        rangeStart: Int,
        rangeEnd: Int,
    ): List<InlineBacklinkSpan> {
        if (backlinks.isEmpty() || rangeEnd <= rangeStart) return emptyList()
        return backlinks.filter { it.end > rangeStart && it.start < rangeEnd }
    }

    fun slicePlainText(
        mp: MeasuredParagraph,
        rawPlain: String,
        startLine: Int,
        endLineInclusive: Int,
    ): String {
        if (rawPlain.isEmpty() || endLineInclusive < startLine) return ""
        val charStart = mp.getLineCharStart(startLine).coerceIn(0, rawPlain.length)
        val charEnd = if (endLineInclusive >= mp.lineCount - 1) {
            rawPlain.length
        } else {
            mp.getLineCharEnd(endLineInclusive).coerceIn(charStart, rawPlain.length)
        }
        return rawPlain.substring(charStart, charEnd)
    }

    fun extractBlockPlainText(block: DocBlock): String = when (block) {
        is DocBlock.Heading -> block.text.plainText
        is DocBlock.Paragraph -> block.text.plainText
        is DocBlock.Blockquote -> block.text.plainText
        is DocBlock.ListItem -> block.text.plainText
        is DocBlock.CodeBlock -> block.code
        DocBlock.HorizontalRule, DocBlock.ArticleHeaderRule, DocBlock.PageBreak, is DocBlock.ImageBlock -> ""
        is DocBlock.ArticleMeta -> block.text.plainText
        is DocBlock.EmbedBlock -> block.quoteBody?.plainText ?: block.title.orEmpty()
        is DocBlock.TableBlock -> buildString {
            block.caption?.plainText?.takeIf { it.isNotBlank() }?.let { append(it).append('\n') }
            block.rows.forEachIndexed { rIdx, row ->
                if (rIdx > 0) append('\n')
                append(row.cells.filter { !it.isRowSpanPlaceholder }.joinToString(" | ") { it.text.plainText })
            }
        }
    }

    fun shiftSliceY(slice: PageSlice, deltaY: Int): PageSlice = when (slice) {
        is PageSlice.TextSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.RuleSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.ImageSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.EmbedSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.TableSlice -> slice.copy(yPx = slice.yPx + deltaY)
    }
}
