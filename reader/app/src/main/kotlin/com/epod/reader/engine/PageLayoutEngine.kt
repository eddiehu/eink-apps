package com.epod.reader.engine

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import androidx.core.content.res.ResourcesCompat
import com.epod.reader.data.ReaderFontFamily
import com.epod.reader.data.ReaderFormatting
import kotlin.math.ceil
import kotlin.math.roundToInt

data class BlockTextStyle(
    val fontFamily: ReaderFontFamily,
    val textSizePx: Float,
    val lineHeightMultiplier: Float,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val justify: Boolean = false,
    val isCodeBlock: Boolean = false,
)

data class MeasureRequest(
    val text: RichText,
    val style: BlockTextStyle,
    val maxWidthPx: Int,
)

interface MeasuredParagraph {
    val lineCount: Int
    val totalHeightPx: Int
    val renderHandle: Any?

    fun getLineTop(line: Int): Int
    fun getLineBottom(line: Int): Int
    fun getLineCharStart(line: Int): Int
    fun getLineCharEnd(line: Int): Int
}

interface ParagraphMeasurer {
    fun measure(request: MeasureRequest): MeasuredParagraph
}

class AndroidStaticLayoutMeasurer(
    context: Context? = null,
) : ParagraphMeasurer {

    private val appContext = context?.applicationContext
    private val typefaceCache = HashMap<Pair<ReaderFontFamily, Int>, Typeface>()

    @Synchronized
    private fun resolveTypeface(family: ReaderFontFamily, style: Int): Typeface {
        val key = family to style
        typefaceCache[key]?.let { return it }

        val loaded = appContext?.let { ctx ->
            val resId = when (style) {
                Typeface.BOLD -> family.boldResId
                Typeface.ITALIC -> family.italicResId
                Typeface.BOLD_ITALIC -> family.boldItalicResId
                else -> family.regularResId
            }
            runCatching { ResourcesCompat.getFont(ctx, resId) }.getOrNull()
        }

        val fallbackBase = when (family) {
            ReaderFontFamily.SERIF -> Typeface.SERIF
            ReaderFontFamily.SANS -> Typeface.SANS_SERIF
            ReaderFontFamily.MONO -> Typeface.MONOSPACE
        }
        val resolved = if (loaded != null) {
            if (family == ReaderFontFamily.SANS && style != Typeface.NORMAL) {
                Typeface.create(loaded, style)
            } else {
                loaded
            }
        } else {
            Typeface.create(fallbackBase, style)
        }
        typefaceCache[key] = resolved
        return resolved
    }

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val width = request.maxWidthPx.coerceAtLeast(32)
        val baseStyle = when {
            request.style.bold && request.style.italic -> Typeface.BOLD_ITALIC
            request.style.bold -> Typeface.BOLD
            request.style.italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val effectiveFamily = if (request.style.isCodeBlock) {
            ReaderFontFamily.MONO
        } else {
            request.style.fontFamily
        }

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            isSubpixelText = false
            textSize = request.style.textSizePx
            typeface = resolveTypeface(effectiveFamily, baseStyle)
        }

        val spannable = buildSpannable(request.text)
        val justify = request.style.justify && !request.style.isCodeBlock

        val layout = StaticLayout.Builder
            .obtain(spannable, 0, spannable.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, request.style.lineHeightMultiplier)
            .setIncludePad(true)
            .setBreakStrategy(
                if (request.style.isCodeBlock) {
                    Layout.BREAK_STRATEGY_SIMPLE
                } else {
                    Layout.BREAK_STRATEGY_HIGH_QUALITY
                },
            )
            .setJustificationMode(
                if (justify) {
                    Layout.JUSTIFICATION_MODE_INTER_WORD
                } else {
                    Layout.JUSTIFICATION_MODE_NONE
                },
            )
            .setHyphenationFrequency(
                if (justify) {
                    Layout.HYPHENATION_FREQUENCY_NORMAL
                } else {
                    Layout.HYPHENATION_FREQUENCY_NONE
                },
            )
            .build()

        return StaticLayoutParagraph(layout)
    }

    private fun buildSpannable(rich: RichText): SpannableStringBuilder {
        val ssb = SpannableStringBuilder(rich.plainText)
        val len = ssb.length
        for (span in rich.spans) {
            val s = span.start.coerceIn(0, len)
            val e = span.end.coerceIn(0, len)
            if (e <= s) continue
            val androidSpan: Any = when (span.style) {
                InlineStyle.BOLD -> StyleSpan(Typeface.BOLD)
                InlineStyle.ITALIC -> StyleSpan(Typeface.ITALIC)
                InlineStyle.UNDERLINE -> UnderlineSpan()
                InlineStyle.CODE -> TypefaceSpan("monospace")
            }
            ssb.setSpan(androidSpan, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return ssb
    }

    private class StaticLayoutParagraph(
        private val layout: StaticLayout,
    ) : MeasuredParagraph {
        override val lineCount: Int
            get() = layout.lineCount.coerceAtLeast(1)
        override val totalHeightPx: Int
            get() = layout.height
        override val renderHandle: Any
            get() = layout

        override fun getLineTop(line: Int): Int = layout.getLineTop(line)
        override fun getLineBottom(line: Int): Int = layout.getLineBottom(line)
        override fun getLineCharStart(line: Int): Int = layout.getLineStart(line)
        override fun getLineCharEnd(line: Int): Int = layout.getLineEnd(line)
    }

    companion object {
        fun drawTextSlice(
            canvas: Canvas,
            slice: PageSlice.TextSlice,
            textColorArgb: Int,
        ) {
            val staticLayout = slice.measuredParagraph.renderHandle as? StaticLayout ?: return
            staticLayout.paint.color = textColorArgb

            if (slice.quoteBarWidthPx > 0) {
                val barPaint = staticLayout.paint
                canvas.drawRect(
                    slice.quoteBarX.toFloat(),
                    slice.yPx.toFloat(),
                    (slice.quoteBarX + slice.quoteBarWidthPx).toFloat(),
                    (slice.yPx + slice.heightPx).toFloat(),
                    barPaint,
                )
            }

            if (!slice.listPrefix.isNullOrEmpty()) {
                val baselineOffset = staticLayout.getLineBaseline(slice.firstLine) -
                    staticLayout.getLineTop(slice.firstLine)
                canvas.drawText(
                    slice.listPrefix,
                    slice.listPrefixX.toFloat(),
                    (slice.yPx + baselineOffset).toFloat(),
                    staticLayout.paint,
                )
            }

            val sliceTop = slice.measuredParagraph.getLineTop(slice.firstLine)
            canvas.save()
            canvas.clipRect(
                slice.xPx,
                slice.yPx,
                slice.xPx + slice.widthPx,
                slice.yPx + slice.heightPx,
            )
            canvas.translate(slice.xPx.toFloat(), (slice.yPx - sliceTop).toFloat())
            staticLayout.draw(canvas)
            canvas.restore()
        }
    }
}

class DeterministicTestMeasurer(
    private val averageCharWidthFactor: Float = 0.54f,
) : ParagraphMeasurer {

    override fun measure(request: MeasureRequest): MeasuredParagraph {
        val text = request.text.plainText
        val charWidthPx = (request.style.textSizePx * averageCharWidthFactor).coerceAtLeast(4f)
        val maxCharsPerLine = (request.maxWidthPx / charWidthPx).toInt().coerceAtLeast(6)
        val lineHeightPx = ceil(request.style.textSizePx * request.style.lineHeightMultiplier)
            .toInt()
            .coerceAtLeast(10)

        val lineRanges = ArrayList<IntRange>()
        if (text.isEmpty()) {
            lineRanges.add(0..0)
        } else {
            var pos = 0
            val len = text.length
            while (pos < len) {
                val nl = text.indexOf('\n', startIndex = pos)
                val hardLimit = minOf(len, pos + maxCharsPerLine)
                if (nl in pos until hardLimit) {
                    lineRanges.add(pos..(nl + 1))
                    pos = nl + 1
                    continue
                }
                if (hardLimit >= len) {
                    lineRanges.add(pos..len)
                    break
                }
                var breakAt = -1
                if (!request.style.isCodeBlock) {
                    for (k in hardLimit downTo (pos + 1)) {
                        if (text[k - 1] == ' ') {
                            breakAt = k
                            break
                        }
                    }
                }
                val end = if (breakAt > pos) breakAt else hardLimit
                lineRanges.add(pos..end)
                pos = end
            }
            if (lineRanges.isEmpty()) {
                lineRanges.add(0..len)
            }
        }

        return DeterministicMeasuredParagraph(
            ranges = lineRanges,
            lineHeightPx = lineHeightPx,
        )
    }

    private class DeterministicMeasuredParagraph(
        private val ranges: List<IntRange>,
        private val lineHeightPx: Int,
    ) : MeasuredParagraph {
        override val lineCount: Int = ranges.size
        override val totalHeightPx: Int = ranges.size * lineHeightPx
        override val renderHandle: Any? = null

        override fun getLineTop(line: Int): Int = line * lineHeightPx
        override fun getLineBottom(line: Int): Int = (line + 1) * lineHeightPx
        override fun getLineCharStart(line: Int): Int = ranges[line].first
        override fun getLineCharEnd(line: Int): Int = ranges[line].last
    }
}

sealed interface PageSlice {
    val blockIndex: Int
    val xPx: Int
    val yPx: Int
    val widthPx: Int
    val heightPx: Int

    data class TextSlice(
        override val blockIndex: Int,
        override val xPx: Int,
        override val yPx: Int,
        override val widthPx: Int,
        override val heightPx: Int,
        val measuredParagraph: MeasuredParagraph,
        val firstLine: Int,
        val lastLine: Int,
        val plainTextSlice: String,
        val isHeading: Boolean = false,
        val isCodeBlock: Boolean = false,
        val quoteBarX: Int = 0,
        val quoteBarWidthPx: Int = 0,
        val listPrefix: String? = null,
        val listPrefixX: Int = 0,
    ) : PageSlice

    data class RuleSlice(
        override val blockIndex: Int,
        override val xPx: Int,
        override val yPx: Int,
        override val widthPx: Int,
        override val heightPx: Int,
    ) : PageSlice

    data class ImageSlice(
        override val blockIndex: Int,
        override val xPx: Int,
        override val yPx: Int,
        override val widthPx: Int,
        override val heightPx: Int,
        val src: String,
        val localPath: String?,
        val alt: String?,
    ) : PageSlice
}

data class RenderedPage(
    val pageIndex: Int,
    val items: List<PageSlice>,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val activeChapterTitle: String?,
    val isFinalPage: Boolean,
    val contentBottomPx: Int,
)

data class PaginatedDocument(
    val docId: String,
    val totalChars: Int,
    val pages: List<RenderedPage>,
) {
    val pageCount: Int
        get() = pages.size

    fun progressForPage(pageIndex: Int): Float =
        progressForPage(pages, totalChars, pageIndex)

    fun pageIndexForProgress(progress: Float): Int =
        pageIndexForProgress(pages, totalChars, progress)

    fun pageIndexForCharOffset(charOffset: Int): Int =
        pageIndexForCharOffset(pages, totalChars, charOffset)

    companion object {
        fun progressForPage(
            pages: List<RenderedPage>,
            totalChars: Int,
            pageIndex: Int,
        ): Float {
            if (pages.isEmpty() || pages.size == 1) return 1f
            val idx = pageIndex.coerceIn(0, pages.lastIndex)
            if (idx >= pages.lastIndex || pages[idx].isFinalPage) return 1f
            val denom = totalChars.coerceAtLeast(1)
            val raw = pages[idx].endCharOffset.toFloat() / denom.toFloat()
            val maxBeforeFinal = ((denom - 1).coerceAtLeast(0).toFloat() / denom.toFloat())
                .coerceAtMost(0.999f)
            return raw.coerceIn(0f, maxBeforeFinal)
        }

        fun pageIndexForProgress(
            pages: List<RenderedPage>,
            totalChars: Int,
            progress: Float,
        ): Int {
            if (pages.isEmpty()) return 0
            if (!progress.isFinite() || progress <= 0f) return 0
            if (progress >= 1f) return pages.lastIndex
            val denom = totalChars.coerceAtLeast(1)
            val targetEndChar = (progress.coerceIn(0f, 1f) * denom).roundToInt().coerceIn(1, denom)
            val hit = pages.indexOfFirst { it.endCharOffset >= targetEndChar }
            return if (hit >= 0) hit else pages.lastIndex
        }

        fun pageIndexForCharOffset(
            pages: List<RenderedPage>,
            totalChars: Int,
            charOffset: Int,
        ): Int {
            if (pages.isEmpty()) return 0
            val clamped = charOffset.coerceIn(0, totalChars.coerceAtLeast(0))
            if (clamped <= 0) return 0
            for (i in pages.indices) {
                val p = pages[i]
                if (clamped >= p.startCharOffset && clamped < p.endCharOffset) {
                    return i
                }
            }
            val fallback = pages.indexOfFirst { it.endCharOffset >= clamped }
            return if (fallback >= 0) fallback else pages.lastIndex
        }
    }
}

class PageLayoutEngine(
    private val measurer: ParagraphMeasurer,
    private val maxCachedLayouts: Int = 8,
) {
    private data class CacheKey(
        val docId: String,
        val contentStamp: Int,
        val widthPx: Int,
        val heightPx: Int,
        val densityBits: Int,
        val scaledDensityBits: Int,
        val footerReservePx: Int,
        val formatting: ReaderFormatting,
    )

    private val lruCache = object : LinkedHashMap<CacheKey, PaginatedDocument>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, PaginatedDocument>?): Boolean =
            size > maxCachedLayouts
    }

    fun paginate(
        doc: ParsedDocument,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        formatting: ReaderFormatting,
        density: Float = 1f,
        scaledDensity: Float = density,
        finalPageFooterReservePx: Int = 0,
        contentStamp: Int = computeContentStamp(doc),
    ): PaginatedDocument {
        val safeWidth = viewportWidthPx.coerceAtLeast(160)
        val safeHeight = viewportHeightPx.coerceAtLeast(200)
        val safeFooterReserve = finalPageFooterReservePx.coerceIn(0, safeHeight / 2)

        val key = CacheKey(
            docId = doc.docId,
            contentStamp = contentStamp,
            widthPx = safeWidth,
            heightPx = safeHeight,
            densityBits = density.toRawBits(),
            scaledDensityBits = scaledDensity.toRawBits(),
            footerReservePx = safeFooterReserve,
            formatting = formatting,
        )
        synchronized(lruCache) {
            lruCache[key]?.let { return it }
        }

        val computed = computeLayout(
            doc = doc,
            viewportWidthPx = safeWidth,
            viewportHeightPx = safeHeight,
            formatting = formatting,
            density = density.coerceAtLeast(0.5f),
            scaledDensity = scaledDensity.coerceAtLeast(0.5f),
            finalPageFooterReservePx = safeFooterReserve,
        )
        synchronized(lruCache) {
            lruCache[key] = computed
        }
        return computed
    }

    @Synchronized
    fun clearCache() {
        synchronized(lruCache) {
            lruCache.clear()
        }
    }

    private fun computeLayout(
        doc: ParsedDocument,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        formatting: ReaderFormatting,
        density: Float,
        scaledDensity: Float,
        finalPageFooterReservePx: Int,
    ): PaginatedDocument {
        val hPadPx = (formatting.marginPreset.horizontalDp * density).roundToInt()
            .coerceIn(8, viewportWidthPx / 4)
        val vPadPx = (formatting.marginPreset.verticalDp * density).roundToInt()
            .coerceIn(6, viewportHeightPx / 6)

        val contentLeftPx = hPadPx
        val contentWidthPx = (viewportWidthPx - 2 * hPadPx).coerceAtLeast(64)
        val contentTopPx = vPadPx
        val contentBottomLimitPx = (viewportHeightPx - vPadPx).coerceAtLeast(contentTopPx + 64)
        val fullPageBudgetPx = contentBottomLimitPx - contentTopPx

        val bodyTextSizePx = (formatting.fontSizeSp * scaledDensity).coerceAtLeast(10f)
        val bodyLineApproxPx = ceil(bodyTextSizePx * formatting.lineHeightMultiplier).toInt().coerceAtLeast(12)
        val paragraphGapPx = (bodyTextSizePx * 0.55f).roundToInt().coerceAtLeast(6)
        val headingTopGapPx = (bodyTextSizePx * 0.85f).roundToInt().coerceAtLeast(8)
        val headingBottomGapPx = (bodyTextSizePx * 0.35f).roundToInt().coerceAtLeast(4)

        val sortedToc = doc.toc.map { entry ->
            doc.globalCharOffset(entry.blockIndex, entry.charOffset) to entry.title
        }.sortedBy { it.first }

        fun resolveChapterTitle(charOffset: Int): String? {
            if (sortedToc.isEmpty()) return null
            var active: String? = null
            for ((tocChar, title) in sortedToc) {
                if (tocChar <= charOffset) {
                    active = title
                } else {
                    break
                }
            }
            return active ?: sortedToc.first().second
        }

        if (doc.blocks.isEmpty()) {
            val emptyPage = RenderedPage(
                pageIndex = 0,
                items = emptyList(),
                startCharOffset = 0,
                endCharOffset = doc.totalChars,
                activeChapterTitle = null,
                isFinalPage = true,
                contentBottomPx = contentTopPx,
            )
            return PaginatedDocument(doc.docId, doc.totalChars, listOf(emptyPage))
        }

        val rawPages = ArrayList<PageBuilder>()
        var currentPage = PageBuilder(contentTopPx)

        fun commitCurrentPageAndReset() {
            if (currentPage.items.isNotEmpty()) {
                rawPages.add(currentPage)
                currentPage = PageBuilder(contentTopPx)
            }
        }

        for ((blockIndex, block) in doc.blocks.withIndex()) {
            val blockGlobalStart = doc.blockStartOffsets[blockIndex]
            val blockCharLen = block.charLength()
            val blockGlobalEnd = blockGlobalStart + blockCharLen

            when (block) {
                is DocBlock.HorizontalRule -> {
                    val ruleHeightPx = (2f * density).roundToInt().coerceAtLeast(1)
                    val topGap = if (currentPage.items.isEmpty()) 0 else paragraphGapPx
                    val totalRuleSlot = topGap + ruleHeightPx + paragraphGapPx
                    if (currentPage.items.isNotEmpty() && currentPage.cursorY + totalRuleSlot > contentBottomLimitPx) {
                        commitCurrentPageAndReset()
                    }
                    val y = currentPage.cursorY + (if (currentPage.items.isEmpty()) 0 else paragraphGapPx)
                    val ruleWidth = (contentWidthPx * 0.45f).roundToInt().coerceAtLeast(24)
                    val ruleX = contentLeftPx + (contentWidthPx - ruleWidth) / 2
                    currentPage.addSlice(
                        slice = PageSlice.RuleSlice(
                            blockIndex = blockIndex,
                            xPx = ruleX,
                            yPx = y,
                            widthPx = ruleWidth,
                            heightPx = ruleHeightPx,
                        ),
                        charStart = blockGlobalStart,
                        charEnd = blockGlobalEnd,
                        nextCursorY = y + ruleHeightPx + paragraphGapPx,
                    )
                }

                is DocBlock.ImageBlock -> {
                    val topGap = if (currentPage.items.isEmpty()) 0 else paragraphGapPx
                    val maxImgHeight = (fullPageBudgetPx * 0.78f).roundToInt().coerceAtLeast(48)
                    val (drawW, drawH) = computeImageDimensions(
                        intrinsicW = block.intrinsicWidth,
                        intrinsicH = block.intrinsicHeight,
                        maxWidthPx = contentWidthPx,
                        maxHeightPx = maxImgHeight,
                    )
                    if (currentPage.items.isNotEmpty() &&
                        currentPage.cursorY + topGap + drawH > contentBottomLimitPx
                    ) {
                        commitCurrentPageAndReset()
                    }
                    val y = currentPage.cursorY + (if (currentPage.items.isEmpty()) 0 else paragraphGapPx)
                    val x = contentLeftPx + (contentWidthPx - drawW) / 2
                    currentPage.addSlice(
                        slice = PageSlice.ImageSlice(
                            blockIndex = blockIndex,
                            xPx = x,
                            yPx = y,
                            widthPx = drawW,
                            heightPx = drawH,
                            src = block.src,
                            localPath = block.localPath,
                            alt = block.alt,
                        ),
                        charStart = blockGlobalStart,
                        charEnd = blockGlobalEnd,
                        nextCursorY = y + drawH + paragraphGapPx,
                    )
                }

                is DocBlock.Heading,
                is DocBlock.Paragraph,
                is DocBlock.Blockquote,
                is DocBlock.ListItem,
                is DocBlock.CodeBlock,
                -> {
                    val spec = buildTextBlockSpec(
                        block = block,
                        formatting = formatting,
                        bodyTextSizePx = bodyTextSizePx,
                        density = density,
                        contentLeftPx = contentLeftPx,
                        contentWidthPx = contentWidthPx,
                        paragraphGapPx = paragraphGapPx,
                        headingTopGapPx = headingTopGapPx,
                        headingBottomGapPx = headingBottomGapPx,
                    )
                    val measured = measurer.measure(
                        MeasureRequest(
                            text = spec.richText,
                            style = spec.style,
                            maxWidthPx = spec.textWidthPx,
                        ),
                    )
                    val lineCount = measured.lineCount.coerceAtLeast(1)

                    // Keep headings from stranding at the very bottom of a page without a body line below
                    if (spec.isHeading && currentPage.items.isNotEmpty()) {
                        val totalH = measured.getLineBottom(lineCount - 1) - measured.getLineTop(0)
                        val minNeededWithFollow = spec.topGapPx + totalH + spec.bottomGapPx + bodyLineApproxPx
                        if (currentPage.cursorY + minNeededWithFollow > contentBottomLimitPx) {
                            commitCurrentPageAndReset()
                        }
                    }

                    var firstLine = 0
                    while (firstLine < lineCount) {
                        val gapBefore = if (currentPage.items.isEmpty() || firstLine > 0) 0 else spec.topGapPx
                        val availablePx = contentBottomLimitPx - (currentPage.cursorY + gapBefore)
                        val firstLineHeight = measured.getLineBottom(firstLine) - measured.getLineTop(firstLine)

                        if (firstLineHeight > availablePx && currentPage.items.isNotEmpty()) {
                            commitCurrentPageAndReset()
                            continue
                        }

                        val sliceTop = measured.getLineTop(firstLine)
                        var lastLine = firstLine
                        while (lastLine + 1 < lineCount) {
                            val candidateHeight = measured.getLineBottom(lastLine + 1) - sliceTop
                            if (candidateHeight <= availablePx) {
                                lastLine++
                            } else {
                                break
                            }
                        }

                        val sliceHeight = (measured.getLineBottom(lastLine) - sliceTop).coerceAtLeast(1)
                        val y = currentPage.cursorY + gapBefore
                        val localStart = measured.getLineCharStart(firstLine).coerceIn(0, blockCharLen)
                        val localEnd = if (lastLine == lineCount - 1) {
                            blockCharLen
                        } else {
                            measured.getLineCharEnd(lastLine).coerceIn(localStart, blockCharLen)
                        }

                        val rawPlain = spec.richText.plainText
                        val safeSubStart = localStart.coerceIn(0, rawPlain.length)
                        val safeSubEnd = localEnd.coerceIn(safeSubStart, rawPlain.length)

                        currentPage.addSlice(
                            slice = PageSlice.TextSlice(
                                blockIndex = blockIndex,
                                xPx = spec.textLeftPx,
                                yPx = y,
                                widthPx = spec.textWidthPx,
                                heightPx = sliceHeight,
                                measuredParagraph = measured,
                                firstLine = firstLine,
                                lastLine = lastLine,
                                plainTextSlice = rawPlain.substring(safeSubStart, safeSubEnd),
                                isHeading = spec.isHeading,
                                isCodeBlock = spec.style.isCodeBlock,
                                quoteBarX = spec.quoteBarX,
                                quoteBarWidthPx = spec.quoteBarWidthPx,
                                listPrefix = if (firstLine == 0) spec.listPrefix else null,
                                listPrefixX = spec.listPrefixX,
                            ),
                            charStart = blockGlobalStart + localStart,
                            charEnd = blockGlobalStart + localEnd,
                            nextCursorY = y + sliceHeight + (if (lastLine == lineCount - 1) spec.bottomGapPx else 0),
                        )

                        firstLine = lastLine + 1
                        if (firstLine < lineCount) {
                            commitCurrentPageAndReset()
                        }
                    }
                }
            }
        }

        if (currentPage.items.isNotEmpty()) {
            rawPages.add(currentPage)
        }
        if (rawPages.isEmpty()) {
            rawPages.add(PageBuilder(contentTopPx))
        }

        // Enforce finalPageFooterReservePx on the final page so inline end-of-doc action button never clips
        if (finalPageFooterReservePx > 0) {
            val maxFinalBottomPx = contentBottomLimitPx - finalPageFooterReservePx
            val lastPage = rawPages.last()
            if (lastPage.contentBottomPx > maxFinalBottomPx) {
                rebalanceFinalPageForFooter(
                    rawPages = rawPages,
                    contentTopPx = contentTopPx,
                    maxFinalBottomPx = maxFinalBottomPx,
                    totalChars = doc.totalChars,
                )
            }
        }

        // Materialize RenderedPages with monotonic char offsets and active TOC chapter titles
        val finalPages = ArrayList<RenderedPage>(rawPages.size)
        var runningEndChar = 0
        for ((idx, pb) in rawPages.withIndex()) {
            val isLast = (idx == rawPages.lastIndex)
            val startChar = if (idx == 0) {
                0
            } else {
                (pb.minCharStart ?: runningEndChar).coerceAtLeast(runningEndChar)
            }
            val endChar = when {
                isLast -> doc.totalChars
                pb.maxCharEnd != null -> pb.maxCharEnd!!.coerceIn(startChar, doc.totalChars)
                else -> startChar
            }
            runningEndChar = endChar
            finalPages.add(
                RenderedPage(
                    pageIndex = idx,
                    items = pb.items.toList(),
                    startCharOffset = startChar,
                    endCharOffset = endChar,
                    activeChapterTitle = resolveChapterTitle(startChar),
                    isFinalPage = isLast,
                    contentBottomPx = pb.contentBottomPx,
                ),
            )
        }

        return PaginatedDocument(
            docId = doc.docId,
            totalChars = doc.totalChars,
            pages = finalPages,
        )
    }

    private fun rebalanceFinalPageForFooter(
        rawPages: ArrayList<PageBuilder>,
        contentTopPx: Int,
        maxFinalBottomPx: Int,
        totalChars: Int,
    ) {
        val lastIdx = rawPages.lastIndex
        val originalLast = rawPages[lastIdx]
        if (originalLast.slicesWithBounds.size <= 1) {
            // Single slice (e.g. tall image or single multi-line slice): check if TextSlice can split lines
            val single = originalLast.slicesWithBounds.firstOrNull()
            val textSlice = single?.slice as? PageSlice.TextSlice
            if (textSlice != null && textSlice.lastLine > textSlice.firstLine) {
                val mp = textSlice.measuredParagraph
                val top0 = mp.getLineTop(textSlice.firstLine)
                val avail = (maxFinalBottomPx - contentTopPx).coerceAtLeast(1)
                // Keep full page as penultimate if needed, or move trailing lines to final page
                var splitAfter = textSlice.lastLine - 1
                while (splitAfter > textSlice.firstLine) {
                    val tailTop = mp.getLineTop(splitAfter + 1)
                    val tailHeight = mp.getLineBottom(textSlice.lastLine) - tailTop
                    if (tailHeight <= avail) {
                        break
                    }
                    splitAfter--
                }
                val headHeight = (mp.getLineBottom(splitAfter) - top0).coerceAtLeast(1)
                val tailTop = mp.getLineTop(splitAfter + 1)
                val tailHeight = (mp.getLineBottom(textSlice.lastLine) - tailTop).coerceAtLeast(1)
                if (tailHeight <= avail) {
                    val blockBase = single.charStart - mp.getLineCharStart(textSlice.firstLine)
                    val midChar = (blockBase + mp.getLineCharEnd(splitAfter)).coerceIn(single.charStart, single.charEnd)

                    val penultimate = PageBuilder(contentTopPx)
                    penultimate.addSlice(
                        slice = textSlice.copy(
                            yPx = contentTopPx,
                            heightPx = headHeight,
                            lastLine = splitAfter,
                        ),
                        charStart = single.charStart,
                        charEnd = midChar,
                        nextCursorY = contentTopPx + headHeight,
                    )

                    val trailing = PageBuilder(contentTopPx)
                    trailing.addSlice(
                        slice = textSlice.copy(
                            yPx = contentTopPx,
                            heightPx = tailHeight,
                            firstLine = splitAfter + 1,
                            listPrefix = null,
                        ),
                        charStart = midChar,
                        charEnd = single.charEnd,
                        nextCursorY = contentTopPx + tailHeight,
                    )
                    rawPages[lastIdx] = penultimate
                    rawPages.add(trailing)
                    return
                }
            }
            // Otherwise append a clean footer-ready completion page
            val footerPage = PageBuilder(contentTopPx).apply {
                minCharStart = totalChars
                maxCharEnd = totalChars
            }
            rawPages.add(footerPage)
            return
        }

        // Multiple slices on last page: move trailing slice(s) onto a new final page
        var splitIndex = originalLast.slicesWithBounds.size - 1
        val availOnFinal = (maxFinalBottomPx - contentTopPx).coerceAtLeast(1)
        while (splitIndex > 1) {
            val candidateSpan = originalLast.slicesWithBounds.last().let { it.slice.yPx + it.slice.heightPx } -
                originalLast.slicesWithBounds[splitIndex - 1].slice.yPx
            if (candidateSpan <= availOnFinal) {
                val headBottom = originalLast.slicesWithBounds[splitIndex - 1].let { it.slice.yPx + it.slice.heightPx }
                if (headBottom <= maxFinalBottomPx) break
            }
            splitIndex--
        }

        val headSlices = originalLast.slicesWithBounds.subList(0, splitIndex)
        val tailSlices = originalLast.slicesWithBounds.subList(splitIndex, originalLast.slicesWithBounds.size)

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

        if (tailPage.contentBottomPx > maxFinalBottomPx) {
            val footerPage = PageBuilder(contentTopPx).apply {
                minCharStart = totalChars
                maxCharEnd = totalChars
            }
            rawPages.add(footerPage)
        }
    }

    private fun shiftSliceY(slice: PageSlice, deltaY: Int): PageSlice = when (slice) {
        is PageSlice.TextSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.RuleSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.ImageSlice -> slice.copy(yPx = slice.yPx + deltaY)
    }

    private fun computeImageDimensions(
        intrinsicW: Int,
        intrinsicH: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): Pair<Int, Int> {
        val baseW = if (intrinsicW > 0) intrinsicW else maxWidthPx
        val baseH = if (intrinsicH > 0) intrinsicH else (maxWidthPx * 3) / 4
        val scaleW = maxWidthPx.toFloat() / baseW.toFloat()
        val scaleH = maxHeightPx.toFloat() / baseH.toFloat()
        val scale = minOf(scaleW, scaleH, 2.0f)
        val w = (baseW * scale).roundToInt().coerceIn(24, maxWidthPx)
        val h = (baseH * scale).roundToInt().coerceIn(24, maxHeightPx)
        return w to h
    }

    private fun buildTextBlockSpec(
        block: DocBlock,
        formatting: ReaderFormatting,
        bodyTextSizePx: Float,
        density: Float,
        contentLeftPx: Int,
        contentWidthPx: Int,
        paragraphGapPx: Int,
        headingTopGapPx: Int,
        headingBottomGapPx: Int,
    ): TextBlockSpec {
        return when (block) {
            is DocBlock.Heading -> {
                val scale = when (block.level) {
                    1 -> 1.34f
                    2 -> 1.22f
                    3 -> 1.12f
                    else -> 1.05f
                }
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = bodyTextSizePx * scale,
                        lineHeightMultiplier = (formatting.lineHeightMultiplier * 0.92f).coerceAtLeast(1.15f),
                        bold = true,
                        justify = false,
                    ),
                    textLeftPx = contentLeftPx,
                    textWidthPx = contentWidthPx,
                    topGapPx = headingTopGapPx,
                    bottomGapPx = headingBottomGapPx,
                    isHeading = true,
                )
            }

            is DocBlock.Paragraph -> TextBlockSpec(
                richText = block.text,
                style = BlockTextStyle(
                    fontFamily = formatting.fontFamily,
                    textSizePx = bodyTextSizePx,
                    lineHeightMultiplier = formatting.lineHeightMultiplier,
                    justify = formatting.justified,
                ),
                textLeftPx = contentLeftPx,
                textWidthPx = contentWidthPx,
                topGapPx = 0,
                bottomGapPx = paragraphGapPx,
            )

            is DocBlock.Blockquote -> {
                val indentPx = (16f * density).roundToInt().coerceAtLeast(8)
                val barWidthPx = (2f * density).roundToInt().coerceAtLeast(2)
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = bodyTextSizePx * 0.96f,
                        lineHeightMultiplier = formatting.lineHeightMultiplier,
                        italic = true,
                        justify = formatting.justified,
                    ),
                    textLeftPx = contentLeftPx + indentPx,
                    textWidthPx = (contentWidthPx - indentPx).coerceAtLeast(48),
                    topGapPx = (paragraphGapPx / 2),
                    bottomGapPx = paragraphGapPx,
                    quoteBarX = contentLeftPx + (4f * density).roundToInt(),
                    quoteBarWidthPx = barWidthPx,
                )
            }

            is DocBlock.ListItem -> {
                val depthIndent = (block.depth.coerceIn(0, 4) * 14f * density).roundToInt()
                val gutterPx = (22f * density).roundToInt().coerceAtLeast(14)
                val totalIndent = depthIndent + gutterPx
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = bodyTextSizePx,
                        lineHeightMultiplier = formatting.lineHeightMultiplier,
                        justify = formatting.justified,
                    ),
                    textLeftPx = contentLeftPx + totalIndent,
                    textWidthPx = (contentWidthPx - totalIndent).coerceAtLeast(48),
                    topGapPx = 0,
                    bottomGapPx = (paragraphGapPx * 0.65f).roundToInt().coerceAtLeast(4),
                    listPrefix = block.prefix,
                    listPrefixX = contentLeftPx + depthIndent,
                )
            }

            is DocBlock.CodeBlock -> {
                val padPx = (8f * density).roundToInt().coerceAtLeast(4)
                TextBlockSpec(
                    richText = RichText.plain(block.code),
                    style = BlockTextStyle(
                        fontFamily = ReaderFontFamily.MONO,
                        textSizePx = (bodyTextSizePx * 0.86f).coerceAtLeast(10f),
                        lineHeightMultiplier = 1.3f,
                        justify = false,
                        isCodeBlock = true,
                    ),
                    textLeftPx = contentLeftPx + padPx,
                    textWidthPx = (contentWidthPx - 2 * padPx).coerceAtLeast(48),
                    topGapPx = (paragraphGapPx / 2),
                    bottomGapPx = paragraphGapPx,
                )
            }

            else -> error("Non-text block passed to buildTextBlockSpec: $block")
        }
    }

    private data class TextBlockSpec(
        val richText: RichText,
        val style: BlockTextStyle,
        val textLeftPx: Int,
        val textWidthPx: Int,
        val topGapPx: Int,
        val bottomGapPx: Int,
        val isHeading: Boolean = false,
        val quoteBarX: Int = 0,
        val quoteBarWidthPx: Int = 0,
        val listPrefix: String? = null,
        val listPrefixX: Int = 0,
    )

    private data class SliceBounds(
        val slice: PageSlice,
        val charStart: Int,
        val charEnd: Int,
    )

    private class PageBuilder(initialTopPx: Int) {
        val items = ArrayList<PageSlice>()
        val slicesWithBounds = ArrayList<SliceBounds>()
        var cursorY: Int = initialTopPx
        var contentBottomPx: Int = initialTopPx
        var minCharStart: Int? = null
        var maxCharEnd: Int? = null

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

    companion object {
        fun computeContentStamp(doc: ParsedDocument): Int {
            var h = doc.docId.hashCode()
            h = 31 * h + doc.totalChars
            h = 31 * h + doc.blocks.size
            h = 31 * h + doc.toc.size
            return h
        }
    }
}
