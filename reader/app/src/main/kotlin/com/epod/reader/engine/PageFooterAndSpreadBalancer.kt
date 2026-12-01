package com.epod.reader.engine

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

        // Even slices.last() alone exceeds availOnFinal: split its lines if it's a multi-line TextSlice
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

        // Otherwise keep originalLast intact as penultimate page and append a single footerPage
        appendCompletionFooterPage()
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
        var splitAfter = textSlice.lastLine - 1
        while (splitAfter > textSlice.firstLine) {
            val tailTop = mp.getLineTop(splitAfter + 1)
            val tailHeight = mp.getLineBottom(textSlice.lastLine) - tailTop
            if (tailHeight <= availOnFinal) {
                break
            }
            splitAfter--
        }
        val tailTop = mp.getLineTop(splitAfter + 1)
        val tailHeight = (mp.getLineBottom(textSlice.lastLine) - tailTop).coerceAtLeast(1)
        if (tailHeight > availOnFinal) return false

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
    }

    fun shiftSliceY(slice: PageSlice, deltaY: Int): PageSlice = when (slice) {
        is PageSlice.TextSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.RuleSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.ImageSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.EmbedSlice -> slice.copy(yPx = slice.yPx + deltaY)
    }
}
