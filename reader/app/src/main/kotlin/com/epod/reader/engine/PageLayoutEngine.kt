package com.epod.reader.engine

import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import kotlin.math.ceil
import kotlin.math.roundToInt

internal const val PARAGRAPH_GAP_EM = 0.85f
internal const val IMAGE_CAPTION_GAP_EM = 0.38f
internal const val INLINE_GLYPH_SIZE_EM = 1.2f

data class BlockTextStyle(
    val fontFamily: ReaderFontFamily,
    val textSizePx: Float,
    val lineHeightMultiplier: Float,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val justify: Boolean = false,
    val isCodeBlock: Boolean = false,
    val centerAlign: Boolean = false,
    val fontId: String = fontFamily.defaultFontId,
    val fontWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    val customFontGeneration: Long = 0L,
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
    fun forLayoutPass(): ParagraphMeasurer = this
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
        val quoteGroupId: Int = 0,
        val listPrefix: String? = null,
        val listPrefixX: Int = 0,
        val links: List<InlineLinkSpan> = emptyList(),
        val blockLinkUrl: String? = null,
        val role: TextSliceRole = TextSliceRole.BODY,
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
        val isAnimated: Boolean = false,
        val linkUrl: String? = null,
    ) : PageSlice

    /**
     * Unsplittable embed card. Vertical stack inside [heightPx]: optional thumbnail band
     * ([thumbnailHeightPx], 0 when absent) on top, then a text area with [paddingPx] insets holding a
     * provider/author header line, optional [measuredBody] (for social embeds) or up to [titleMaxLines]
     * title lines, and a display-URL / footer line (see [EmbedCardMetrics]).
     */
    data class EmbedSlice(
        override val blockIndex: Int,
        override val xPx: Int,
        override val yPx: Int,
        override val widthPx: Int,
        override val heightPx: Int,
        val kind: EmbedKind,
        val url: String,
        val title: String?,
        val providerLabel: String,
        val displayUrl: String,
        val thumbnailLocalPath: String?,
        val thumbnailHeightPx: Int,
        val titleMaxLines: Int = 0,
        val paddingPx: Int = 0,
        val authorLabel: String? = null,
        val footerMeta: String? = null,
        val measuredBody: MeasuredParagraph? = null,
        val bodyFirstLine: Int = 0,
        val bodyLastLine: Int = -1,
        val bodyTopOffsetPx: Int = 0,
        val bodyHeightPx: Int = 0,
        val bodyPlainText: String? = null,
        val bodyLinks: List<InlineLinkSpan> = emptyList(),
    ) : PageSlice
}

/** Deterministic embed-card text metrics shared by layout (Run 1) and drawing (Run 2). */
data class EmbedCardMetrics(
    val paddingPx: Int,
    val smallTextSizePx: Float,
    val smallLinePx: Int,
    val titleTextSizePx: Float,
    val titleLinePx: Int,
    val bodyGapPx: Int = (paddingPx * 0.6f).roundToInt().coerceAtLeast(4),
) {
    fun textAreaHeightPx(titleLines: Int): Int =
        paddingPx * 2 + smallLinePx + titleLines.coerceAtLeast(0) * titleLinePx + smallLinePx

    fun socialTextAreaHeightPx(bodyHeightPx: Int): Int =
        paddingPx * 2 +
            smallLinePx +
            (if (bodyHeightPx > 0) bodyGapPx + bodyHeightPx + bodyGapPx else bodyGapPx) +
            smallLinePx

    companion object {
        const val SMALL_TEXT_EM = 0.8f
        const val SMALL_LINE_MULT = 1.25f
        const val TITLE_LINE_EM = 1.25f
        const val PADDING_DP = 10f

        fun from(bodyTextSizePx: Float, density: Float): EmbedCardMetrics {
            val small = bodyTextSizePx * SMALL_TEXT_EM
            val pad = (PADDING_DP * density).roundToInt().coerceAtLeast(6)
            return EmbedCardMetrics(
                paddingPx = pad,
                smallTextSizePx = small,
                smallLinePx = ceil(small * SMALL_LINE_MULT).toInt().coerceAtLeast(10),
                titleTextSizePx = bodyTextSizePx,
                titleLinePx = ceil(bodyTextSizePx * TITLE_LINE_EM).toInt().coerceAtLeast(12),
                bodyGapPx = (pad * 0.6f).roundToInt().coerceAtLeast(4),
            )
        }
    }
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

data class PageLayoutMetrics(
    val dualPane: Boolean = false,
    val outerHorizontalMarginPx: Int = 0,
    val outerVerticalMarginPx: Int = 0,
    val centerGutterPx: Int = 0,
    val paneWidthPx: Int = 0,
    val outerBottomMarginPx: Int = outerVerticalMarginPx,
)

data class PaginatedDocument(
    val docId: String,
    val totalChars: Int,
    val pages: List<RenderedPage>,
    val chapterStartPages: List<Int> = listOf(0),
    val layoutMetrics: PageLayoutMetrics = PageLayoutMetrics(),
) {
    val pageCount: Int
        get() = pages.size

    fun progressForPage(pageIndex: Int): Float =
        progressForPage(pages, totalChars, pageIndex)

    fun pageIndexForProgress(progress: Float): Int =
        pageIndexForProgress(pages, totalChars, progress)

    fun pageIndexForCharOffset(charOffset: Int): Int =
        pageIndexForCharOffset(pages, totalChars, charOffset)

    fun nextChapterStartPage(pageIndex: Int): Int {
        if (pages.isEmpty()) return 0
        val idx = pageIndex.coerceIn(0, pages.lastIndex)
        return chapterStartPages.firstOrNull { it > idx } ?: pages.size
    }

    fun currentChapterStartPage(pageIndex: Int): Int {
        if (pages.isEmpty()) return 0
        val idx = pageIndex.coerceIn(0, pages.lastIndex)
        return chapterStartPages.lastOrNull { it <= idx }?.coerceIn(0, idx) ?: 0
    }

    fun chapterPagePosition(pageIndex: Int): Pair<Int, Int> {
        if (pages.isEmpty()) return 1 to 1
        val idx = pageIndex.coerceIn(0, pages.lastIndex)
        val start = currentChapterStartPage(idx)
        val endExclusive = nextChapterStartPage(idx).coerceIn(start + 1, pages.size)
        return ((idx - start) + 1) to (endExclusive - start)
    }

    fun remainingCharsInBook(pageIndex: Int): Int {
        if (pages.isEmpty()) return 0
        val idx = pageIndex.coerceIn(0, pages.lastIndex)
        return (totalChars - pages[idx].startCharOffset).coerceAtLeast(0)
    }

    fun remainingCharsInChapter(pageIndex: Int): Int {
        if (pages.isEmpty()) return 0
        val idx = pageIndex.coerceIn(0, pages.lastIndex)
        val lastChapterPageIdx = (nextChapterStartPage(idx) - 1).coerceIn(idx, pages.lastIndex)
        return (pages[lastChapterPageIdx].endCharOffset - pages[idx].startCharOffset).coerceAtLeast(0)
    }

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
    private val maxCachedLayouts: Int = DEFAULT_MAX_CACHED_LAYOUTS,
    private val maxCachedChars: Int = DEFAULT_MAX_CACHED_CHARS,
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
        val cutoutInsets: DisplayCutoutInsets,
        val dualPane: Boolean,
        val centerGutterDpBits: Int,
    )

    private val lruCache = LinkedHashMap<CacheKey, PaginatedDocument>(16, 0.75f, true)
    private var cachedCharsTotal: Long = 0L

    fun paginate(
        doc: ParsedDocument,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        formatting: ReaderFormatting,
        density: Float = 1f,
        scaledDensity: Float = density,
        finalPageFooterReservePx: Int = 0,
        contentStamp: Int = computeContentStamp(doc),
        cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
        dualPane: Boolean = false,
        centerGutterDp: Float = DEFAULT_DUAL_PANE_GUTTER_DP,
    ): PaginatedDocument {
        val safeWidth = viewportWidthPx.coerceAtLeast(160)
        val safeHeight = viewportHeightPx.coerceAtLeast(200)
        val safeFooterReserve = finalPageFooterReservePx.coerceIn(0, safeHeight / 2)
        val safeCenterGutterDp = centerGutterDp.takeIf { it.isFinite() && it >= 0f } ?: DEFAULT_DUAL_PANE_GUTTER_DP

        val key = CacheKey(
            docId = doc.docId,
            contentStamp = contentStamp,
            widthPx = safeWidth,
            heightPx = safeHeight,
            densityBits = density.toRawBits(),
            scaledDensityBits = scaledDensity.toRawBits(),
            footerReservePx = safeFooterReserve,
            formatting = formatting,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDpBits = safeCenterGutterDp.toRawBits(),
        )
        synchronized(lruCache) {
            lruCache[key]?.let { return it }
            val incomingChars = doc.totalChars.coerceAtLeast(1).toLong()
            if (maxCachedLayouts <= 0) {
                lruCache.clear()
                cachedCharsTotal = 0L
            } else {
                val iter = lruCache.entries.iterator()
                while (iter.hasNext() &&
                    (lruCache.size >= maxCachedLayouts || incomingChars + cachedCharsTotal > maxCachedChars.toLong())
                ) {
                    val eldest = iter.next()
                    cachedCharsTotal -= eldest.value.totalChars.coerceAtLeast(1).toLong()
                    iter.remove()
                }
                cachedCharsTotal = cachedCharsTotal.coerceAtLeast(0L)
            }
        }

        val computed = computeLayout(
            doc = doc,
            viewportWidthPx = safeWidth,
            viewportHeightPx = safeHeight,
            formatting = formatting,
            density = density.coerceAtLeast(0.5f),
            scaledDensity = scaledDensity.coerceAtLeast(0.5f),
            finalPageFooterReservePx = safeFooterReserve,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDp = safeCenterGutterDp,
        )
        synchronized(lruCache) {
            if (maxCachedLayouts <= 0) {
                lruCache.clear()
                cachedCharsTotal = 0L
                return computed
            }
            val addedChars = computed.totalChars.coerceAtLeast(1).toLong()
            lruCache.remove(key)?.let { prev ->
                cachedCharsTotal -= prev.totalChars.coerceAtLeast(1).toLong()
            }
            lruCache[key] = computed
            cachedCharsTotal += addedChars

            val iter = lruCache.entries.iterator()
            while (iter.hasNext() && lruCache.size > 1 &&
                (lruCache.size > maxCachedLayouts || cachedCharsTotal > maxCachedChars.toLong())
            ) {
                val eldest = iter.next()
                cachedCharsTotal -= eldest.value.totalChars.coerceAtLeast(1).toLong()
                iter.remove()
            }
            cachedCharsTotal = cachedCharsTotal.coerceAtLeast(0L)
        }
        return computed
    }

    fun evictDocument(docId: String) {
        synchronized(lruCache) {
            val iter = lruCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.docId == docId) {
                    cachedCharsTotal -= entry.value.totalChars.coerceAtLeast(1).toLong()
                    iter.remove()
                }
            }
            if (lruCache.isEmpty()) cachedCharsTotal = 0L
        }
    }

    fun evictExcept(docId: String) {
        synchronized(lruCache) {
            val iter = lruCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.docId != docId) {
                    cachedCharsTotal -= entry.value.totalChars.coerceAtLeast(1).toLong()
                    iter.remove()
                }
            }
            if (lruCache.isEmpty()) cachedCharsTotal = 0L
        }
    }

    fun clearCache() {
        synchronized(lruCache) {
            lruCache.clear()
            cachedCharsTotal = 0L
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
        cutoutInsets: DisplayCutoutInsets,
        dualPane: Boolean,
        centerGutterDp: Float,
    ): PaginatedDocument {
        val symCutoutHPx = maxOf(cutoutInsets.leftPx.coerceAtLeast(0), cutoutInsets.rightPx.coerceAtLeast(0))
        val cutoutTopPx = cutoutInsets.topPx.coerceAtLeast(0)
        val cutoutBottomPx = cutoutInsets.bottomPx.coerceAtLeast(0)
        val cutoutBufferPx = (4f * density).roundToInt()
        val minCutoutHPx = if (symCutoutHPx > 0) symCutoutHPx + cutoutBufferPx else 0
        val minCutoutTopPx = if (cutoutTopPx > 0) cutoutTopPx + cutoutBufferPx else 0
        val minCutoutBottomPx = if (cutoutBottomPx > 0) cutoutBottomPx + cutoutBufferPx else 0

        val userHPx = (formatting.horizontalMarginDp * density).roundToInt()
        val userVPx = (formatting.verticalMarginDp * density).roundToInt()
        val maxHPx = if (dualPane) {
            (viewportWidthPx * 0.20f).roundToInt().coerceAtLeast(8)
        } else {
            (viewportWidthPx * 0.35f).roundToInt().coerceAtLeast(8)
        }
        val maxVPx = (viewportHeightPx * 0.25f).roundToInt().coerceAtLeast(6)
        val hPadPx = maxOf(userHPx, minCutoutHPx).coerceIn(8, maxHPx)
        val topPadPx = maxOf(userVPx, minCutoutTopPx).coerceIn(6, maxVPx)
        val bottomPadPx = maxOf(userVPx, minCutoutBottomPx).coerceIn(6, maxVPx)

        val contentLeftPx: Int
        val contentWidthPx: Int
        val layoutMetrics: PageLayoutMetrics
        if (dualPane) {
            val minGutterPx = (16f * density).roundToInt().coerceAtLeast(1)
            val maxGutterPx = (viewportWidthPx * 0.15f).roundToInt().coerceAtLeast(minGutterPx)
            val gutterPx = maxOf((centerGutterDp * density).roundToInt(), (hPadPx * 0.75f).roundToInt())
                .coerceIn(minGutterPx, maxGutterPx)
            val paneWidthPx = ((viewportWidthPx - 2 * hPadPx - gutterPx) / 2).coerceAtLeast(64)
            contentLeftPx = 0
            contentWidthPx = paneWidthPx
            layoutMetrics = PageLayoutMetrics(
                dualPane = true,
                outerHorizontalMarginPx = hPadPx,
                outerVerticalMarginPx = topPadPx,
                centerGutterPx = gutterPx,
                paneWidthPx = paneWidthPx,
                outerBottomMarginPx = bottomPadPx,
            )
        } else {
            contentLeftPx = hPadPx
            contentWidthPx = (viewportWidthPx - 2 * hPadPx).coerceAtLeast(64)
            layoutMetrics = PageLayoutMetrics(
                dualPane = false,
                outerHorizontalMarginPx = hPadPx,
                outerVerticalMarginPx = topPadPx,
                centerGutterPx = 0,
                paneWidthPx = viewportWidthPx,
                outerBottomMarginPx = bottomPadPx,
            )
        }
        val contentTopPx = topPadPx
        val contentBottomLimitPx = (viewportHeightPx - bottomPadPx).coerceAtLeast(contentTopPx + 64)
        val fullPageBudgetPx = contentBottomLimitPx - contentTopPx

        val bodyTextSizePx = (formatting.fontSizeSp * scaledDensity).coerceAtLeast(10f)
        val bodyLineApproxPx = ceil(bodyTextSizePx * formatting.lineHeightMultiplier).toInt().coerceAtLeast(12)
        val paragraphGapPx = (bodyTextSizePx * PARAGRAPH_GAP_EM).roundToInt().coerceAtLeast(8)
        val imageCaptionGapPx = (bodyTextSizePx * IMAGE_CAPTION_GAP_EM).roundToInt().coerceAtLeast(4)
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
            return PaginatedDocument(
                docId = doc.docId,
                totalChars = doc.totalChars,
                pages = listOf(emptyPage),
                layoutMetrics = layoutMetrics,
            )
        }

        val rawPages = ArrayList<PageBuilder>()
        var currentPage = PageBuilder(contentTopPx)
        val passMeasurer = measurer.forLayoutPass()
        val explicitBreakStartPages = LinkedHashSet<Int>().apply { add(0) }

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
                DocBlock.PageBreak -> {
                    commitCurrentPageAndReset()
                    explicitBreakStartPages.add(rawPages.size)
                }

                DocBlock.ArticleHeaderRule -> {
                    val ruleHeightPx = (1f * density).roundToInt().coerceAtLeast(1)
                    if (currentPage.items.isNotEmpty() && currentPage.cursorY + ruleHeightPx > contentBottomLimitPx) {
                        commitCurrentPageAndReset()
                    }
                    val y = currentPage.cursorY
                    currentPage.addSlice(
                        slice = PageSlice.RuleSlice(
                            blockIndex = blockIndex,
                            xPx = contentLeftPx,
                            yPx = y,
                            widthPx = contentWidthPx,
                            heightPx = ruleHeightPx,
                        ),
                        charStart = blockGlobalStart,
                        charEnd = blockGlobalEnd,
                        nextCursorY = y + ruleHeightPx + paragraphGapPx,
                    )
                }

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
                    val (drawW, drawH) = if (block.isInlineGlyph) {
                        val glyphPx = (bodyTextSizePx * INLINE_GLYPH_SIZE_EM).roundToInt().coerceAtLeast(16)
                        computeImageDimensions(
                            intrinsicW = block.intrinsicWidth.takeIf { it > 0 } ?: glyphPx,
                            intrinsicH = block.intrinsicHeight.takeIf { it > 0 } ?: glyphPx,
                            maxWidthPx = minOf(contentWidthPx, glyphPx * 4),
                            maxHeightPx = glyphPx,
                            minDimensionPx = 16,
                        )
                    } else {
                        val maxImgHeight = (fullPageBudgetPx * 0.88f).roundToInt().coerceAtLeast(48)
                        val wideCappedWidth = minOf(
                            contentWidthPx,
                            (MAX_WIDE_IMAGE_WIDTH_DP * density).roundToInt().coerceAtLeast(24),
                        )
                        val effectiveMaxImgWidth = if (block.intrinsicWidth > 0) {
                            minOf(
                                wideCappedWidth,
                                maxOf(block.intrinsicWidth * 2, (240f * density).roundToInt()),
                            )
                        } else {
                            wideCappedWidth
                        }.coerceAtLeast(24)
                        computeImageDimensions(
                            intrinsicW = block.intrinsicWidth,
                            intrinsicH = block.intrinsicHeight,
                            maxWidthPx = effectiveMaxImgWidth,
                            maxHeightPx = maxImgHeight,
                        )
                    }
                    if (currentPage.items.isNotEmpty() &&
                        currentPage.cursorY + topGap + drawH > contentBottomLimitPx
                    ) {
                        commitCurrentPageAndReset()
                    }
                    val y = currentPage.cursorY + (if (currentPage.items.isEmpty()) 0 else paragraphGapPx)
                    val x = contentLeftPx + (contentWidthPx - drawW) / 2
                    val followedByCaption = (doc.blocks.getOrNull(blockIndex + 1) as? DocBlock.Paragraph)?.isCaption == true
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
                            isAnimated = block.isAnimated,
                            linkUrl = block.linkUrl,
                        ),
                        charStart = blockGlobalStart,
                        charEnd = blockGlobalEnd,
                        nextCursorY = y + drawH + (if (followedByCaption) imageCaptionGapPx else paragraphGapPx),
                    )
                }

                is DocBlock.EmbedBlock -> {
                    val metrics = EmbedCardMetrics.from(bodyTextSizePx, density)
                    val maxCardHeight = (fullPageBudgetPx * 0.88f).roundToInt().coerceAtLeast(48)
                    val cardWidthPx = minOf(
                        contentWidthPx,
                        (MAX_WIDE_EMBED_WIDTH_DP * density).roundToInt().coerceAtLeast(64),
                    )
                    val cardLeftPx = contentLeftPx + (contentWidthPx - cardWidthPx) / 2
                    val quoteBody = block.quoteBody?.takeUnless { it.isBlank() }
                    val hasThumb = block.thumbnailLocalPath != null ||
                        (block.kind == EmbedKind.YOUTUBE && block.thumbnailSrc != null)

                    val slice: PageSlice.EmbedSlice
                    val cardH: Int
                    if (quoteBody != null) {
                        val innerWidthPx = (cardWidthPx - 2 * metrics.paddingPx).coerceAtLeast(24)
                        val measured = passMeasurer.measure(
                            MeasureRequest(
                                text = quoteBody,
                                style = BlockTextStyle(
                                    fontFamily = formatting.fontFamily,
                                    textSizePx = (bodyTextSizePx * 0.94f).coerceAtLeast(10f),
                                    lineHeightMultiplier = formatting.lineHeightMultiplier.coerceIn(1.2f, 1.45f),
                                    bold = false,
                                    italic = false,
                                    justify = false,
                                    fontId = formatting.fontId,
                                    fontWeight = formatting.fontWeight,
                                    customFontGeneration = formatting.customFontGeneration,
                                ),
                                maxWidthPx = innerWidthPx,
                            ),
                        )
                        val lineCount = measured.lineCount.coerceAtLeast(1)
                        val line0Top = measured.getLineTop(0)
                        val socialBaseH = metrics.socialTextAreaHeightPx(0)
                        val maxBodyPx = (maxCardHeight - socialBaseH - metrics.bodyGapPx).coerceAtLeast(0)
                        var bodyLastLine = -1
                        for (line in (lineCount - 1) downTo 0) {
                            if (measured.getLineBottom(line) - line0Top <= maxBodyPx) {
                                bodyLastLine = line
                                break
                            }
                        }
                        val bodyHeightPx = if (bodyLastLine >= 0) {
                            (measured.getLineBottom(bodyLastLine) - line0Top).coerceAtLeast(1)
                        } else {
                            0
                        }
                        val textAreaH = metrics.socialTextAreaHeightPx(bodyHeightPx).coerceAtMost(maxCardHeight)
                        var thumbH = if (hasThumb) {
                            minOf(
                                cardWidthPx * 9 / 16,
                                (fullPageBudgetPx * 0.35f).toInt(),
                                (maxCardHeight - textAreaH).coerceAtLeast(0),
                            ).coerceAtLeast(0)
                        } else {
                            0
                        }
                        if (thumbH < (36f * density).roundToInt()) {
                            thumbH = 0
                        }
                        val visibleCharEnd = when {
                            bodyLastLine < 0 -> 0
                            bodyLastLine >= lineCount - 1 -> quoteBody.plainText.length
                            else -> measured.getLineCharEnd(bodyLastLine).coerceIn(0, quoteBody.plainText.length)
                        }
                        val bodyPlainText = if (bodyLastLine >= 0 && visibleCharEnd > 0) {
                            quoteBody.plainText.substring(0, visibleCharEnd)
                        } else {
                            null
                        }
                        val bodyLinks = if (bodyLastLine >= 0 && visibleCharEnd > 0) {
                            filterLinksForRange(quoteBody.links, 0, visibleCharEnd)
                        } else {
                            emptyList()
                        }
                        cardH = (thumbH + textAreaH).coerceAtLeast(1)
                        val topGap = if (currentPage.items.isEmpty()) 0 else paragraphGapPx
                        if (currentPage.items.isNotEmpty() &&
                            currentPage.cursorY + topGap + cardH > contentBottomLimitPx
                        ) {
                            commitCurrentPageAndReset()
                        }
                        val y = currentPage.cursorY + (if (currentPage.items.isEmpty()) 0 else paragraphGapPx)
                        slice = PageSlice.EmbedSlice(
                            blockIndex = blockIndex,
                            xPx = cardLeftPx,
                            yPx = y,
                            widthPx = cardWidthPx,
                            heightPx = cardH,
                            kind = block.kind,
                            url = block.url,
                            title = block.title,
                            providerLabel = block.providerLabel,
                            displayUrl = block.displayUrl,
                            thumbnailLocalPath = if (thumbH > 0) block.thumbnailLocalPath else null,
                            thumbnailHeightPx = thumbH,
                            titleMaxLines = 0,
                            paddingPx = metrics.paddingPx,
                            authorLabel = block.authorLabel,
                            footerMeta = block.footerMeta,
                            measuredBody = if (bodyLastLine >= 0) measured else null,
                            bodyFirstLine = 0,
                            bodyLastLine = bodyLastLine,
                            bodyTopOffsetPx = thumbH + metrics.paddingPx + metrics.smallLinePx + metrics.bodyGapPx,
                            bodyHeightPx = bodyHeightPx,
                            bodyPlainText = bodyPlainText,
                            bodyLinks = bodyLinks,
                        )
                        currentPage.addSlice(
                            slice = slice,
                            charStart = blockGlobalStart,
                            charEnd = blockGlobalEnd,
                            nextCursorY = y + cardH + paragraphGapPx,
                        )
                    } else {
                        var thumbH = if (hasThumb) {
                            minOf(cardWidthPx * 9 / 16, (fullPageBudgetPx * 0.45f).toInt()).coerceAtLeast(0)
                        } else {
                            0
                        }
                        var titleLines = estimateEmbedTitleLines(
                            title = block.title,
                            innerWidthPx = cardWidthPx - 2 * metrics.paddingPx,
                            titleTextSizePx = metrics.titleTextSizePx,
                        )
                        while (titleLines > 0 && metrics.textAreaHeightPx(titleLines) > maxCardHeight) {
                            titleLines--
                        }
                        val usesSocialGap = titleLines == 0 && (block.authorLabel != null || block.footerMeta != null)
                        val textAreaH = if (usesSocialGap) {
                            metrics.socialTextAreaHeightPx(0).coerceAtMost(maxCardHeight)
                        } else {
                            metrics.textAreaHeightPx(titleLines).coerceAtMost(maxCardHeight)
                        }
                        if (thumbH + textAreaH > maxCardHeight) {
                            thumbH = (maxCardHeight - textAreaH).coerceAtLeast(0)
                        }
                        cardH = (thumbH + textAreaH).coerceAtLeast(1)
                        val topGap = if (currentPage.items.isEmpty()) 0 else paragraphGapPx
                        if (currentPage.items.isNotEmpty() &&
                            currentPage.cursorY + topGap + cardH > contentBottomLimitPx
                        ) {
                            commitCurrentPageAndReset()
                        }
                        val y = currentPage.cursorY + (if (currentPage.items.isEmpty()) 0 else paragraphGapPx)
                        slice = PageSlice.EmbedSlice(
                            blockIndex = blockIndex,
                            xPx = cardLeftPx,
                            yPx = y,
                            widthPx = cardWidthPx,
                            heightPx = cardH,
                            kind = block.kind,
                            url = block.url,
                            title = block.title,
                            providerLabel = block.providerLabel,
                            displayUrl = block.displayUrl,
                            thumbnailLocalPath = if (thumbH > 0) block.thumbnailLocalPath else null,
                            thumbnailHeightPx = thumbH,
                            titleMaxLines = titleLines,
                            paddingPx = metrics.paddingPx,
                            authorLabel = block.authorLabel,
                            footerMeta = block.footerMeta,
                        )
                        currentPage.addSlice(
                            slice = slice,
                            charStart = blockGlobalStart,
                            charEnd = blockGlobalEnd,
                            nextCursorY = y + cardH + paragraphGapPx,
                        )
                    }
                }

                is DocBlock.Heading,
                is DocBlock.ArticleMeta,
                is DocBlock.Paragraph,
                is DocBlock.Blockquote,
                is DocBlock.ListItem,
                is DocBlock.CodeBlock,
                -> {
                    val spec = buildTextBlockSpec(
                        block = block,
                        prevBlock = doc.blocks.getOrNull(blockIndex - 1),
                        nextBlock = doc.blocks.getOrNull(blockIndex + 1),
                        formatting = formatting,
                        bodyTextSizePx = bodyTextSizePx,
                        density = density,
                        contentLeftPx = contentLeftPx,
                        contentWidthPx = contentWidthPx,
                        paragraphGapPx = paragraphGapPx,
                        headingTopGapPx = headingTopGapPx,
                        headingBottomGapPx = headingBottomGapPx,
                    )
                    val measured = passMeasurer.measure(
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
                        val sliceLinks = filterLinksForRange(spec.richText.links, safeSubStart, safeSubEnd)
                        val blockLinkUrl = (block as? DocBlock.Heading)?.linkUrl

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
                                quoteGroupId = spec.quoteGroupId,
                                listPrefix = if (firstLine == 0) spec.listPrefix else null,
                                listPrefixX = spec.listPrefixX,
                                links = sliceLinks,
                                blockLinkUrl = blockLinkUrl,
                                role = spec.role,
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
                    doc = doc,
                    rawPages = rawPages,
                    contentTopPx = contentTopPx,
                    maxFinalBottomPx = maxFinalBottomPx,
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

        val chapterStartPagesSet = LinkedHashSet<Int>().apply {
            add(0)
            for (pageIdx in explicitBreakStartPages) {
                if (pageIdx in finalPages.indices) add(pageIdx)
            }
            for ((tocChar, _) in sortedToc) {
                add(PaginatedDocument.pageIndexForCharOffset(finalPages, doc.totalChars, tocChar))
            }
        }

        return PaginatedDocument(
            docId = doc.docId,
            totalChars = doc.totalChars,
            pages = finalPages,
            chapterStartPages = chapterStartPagesSet.sorted(),
            layoutMetrics = layoutMetrics,
        )
    }

    private fun rebalanceFinalPageForFooter(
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
            ),
            charStart = midChar,
            charEnd = targetBounds.charEnd,
            nextCursorY = contentTopPx + tailHeight,
        )

        rawPages[lastIdx] = headPage
        rawPages.add(tailPage)
        return true
    }

    private fun filterLinksForRange(
        links: List<InlineLinkSpan>,
        rangeStart: Int,
        rangeEnd: Int,
    ): List<InlineLinkSpan> {
        if (links.isEmpty() || rangeEnd <= rangeStart) return emptyList()
        return links.filter { it.end > rangeStart && it.start < rangeEnd }
    }

    private fun slicePlainText(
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

    private fun extractBlockPlainText(block: DocBlock): String = when (block) {
        is DocBlock.Heading -> block.text.plainText
        is DocBlock.Paragraph -> block.text.plainText
        is DocBlock.Blockquote -> block.text.plainText
        is DocBlock.ListItem -> block.text.plainText
        is DocBlock.CodeBlock -> block.code
        DocBlock.HorizontalRule, DocBlock.ArticleHeaderRule, DocBlock.PageBreak, is DocBlock.ImageBlock -> ""
        is DocBlock.ArticleMeta -> block.text.plainText
        is DocBlock.EmbedBlock -> block.quoteBody?.plainText ?: block.title.orEmpty()
    }

    private fun estimateEmbedTitleLines(title: String?, innerWidthPx: Int, titleTextSizePx: Float): Int {
        if (title.isNullOrBlank()) return 0
        val avgCharPx = (titleTextSizePx * 0.5f).coerceAtLeast(1f)
        val charsPerLine = (innerWidthPx.coerceAtLeast(1) / avgCharPx).toInt().coerceAtLeast(1)
        return if (title.length <= charsPerLine) 1 else 2
    }

    private fun shiftSliceY(slice: PageSlice, deltaY: Int): PageSlice = when (slice) {
        is PageSlice.TextSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.RuleSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.ImageSlice -> slice.copy(yPx = slice.yPx + deltaY)
        is PageSlice.EmbedSlice -> slice.copy(yPx = slice.yPx + deltaY)
    }

    private fun computeImageDimensions(
        intrinsicW: Int,
        intrinsicH: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
        minDimensionPx: Int = 24,
    ): Pair<Int, Int> {
        val safeMaxW = maxWidthPx.coerceAtLeast(1)
        val safeMaxH = maxHeightPx.coerceAtLeast(1)
        val minW = minOf(minDimensionPx, safeMaxW).coerceAtLeast(1)
        val minH = minOf(minDimensionPx, safeMaxH).coerceAtLeast(1)
        val baseW = if (intrinsicW > 0) intrinsicW else safeMaxW
        val baseH = if (intrinsicH > 0) intrinsicH else (safeMaxW * 3) / 4
        val scaleW = safeMaxW.toFloat() / baseW.toFloat()
        val scaleH = safeMaxH.toFloat() / baseH.toFloat()
        val isTinyIcon = intrinsicW in 1..63 && intrinsicH in 1..63
        val scale = if (isTinyIcon) {
            minOf(scaleW, scaleH, 2.0f)
        } else {
            minOf(scaleW, scaleH)
        }
        val w = (baseW * scale).roundToInt().coerceIn(minW, safeMaxW)
        val h = (baseH * scale).roundToInt().coerceIn(minH, safeMaxH)
        return w to h
    }

    private fun buildTextBlockSpec(
        block: DocBlock,
        prevBlock: DocBlock?,
        nextBlock: DocBlock?,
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
                        lineHeightMultiplier = (formatting.lineHeightMultiplier * 0.92f)
                            .coerceAtLeast(ReaderFormatting.MIN_LINE_HEIGHT),
                        bold = true,
                        justify = false,
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        customFontGeneration = formatting.customFontGeneration,
                    ),
                    textLeftPx = contentLeftPx,
                    textWidthPx = contentWidthPx,
                    topGapPx = headingTopGapPx,
                    bottomGapPx = headingBottomGapPx,
                    isHeading = true,
                    role = TextSliceRole.HEADING,
                )
            }

            is DocBlock.ArticleMeta -> {
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = ReaderFontFamily.SANS,
                        textSizePx = (bodyTextSizePx * 0.78f).coerceAtLeast(10f),
                        lineHeightMultiplier = 1.3f,
                        bold = false,
                        italic = false,
                        justify = false,
                        centerAlign = false,
                        fontId = EInkFontCatalog.DEFAULT_READING_SANS_ID,
                        fontWeight = EInkFontWeight.REGULAR,
                        customFontGeneration = formatting.customFontGeneration,
                    ),
                    textLeftPx = contentLeftPx,
                    textWidthPx = contentWidthPx,
                    topGapPx = 0,
                    bottomGapPx = (bodyTextSizePx * 0.55f).roundToInt().coerceAtLeast(6),
                    role = TextSliceRole.META,
                )
            }

            is DocBlock.Paragraph -> {
                if (block.isCaption) {
                    TextBlockSpec(
                        richText = block.text,
                        style = BlockTextStyle(
                            fontFamily = formatting.fontFamily,
                            textSizePx = (bodyTextSizePx * 0.88f).coerceAtLeast(10f),
                            lineHeightMultiplier = formatting.lineHeightMultiplier,
                            italic = true,
                            justify = false,
                            centerAlign = true,
                            fontId = formatting.fontId,
                            fontWeight = formatting.fontWeight,
                            customFontGeneration = formatting.customFontGeneration,
                        ),
                        textLeftPx = contentLeftPx,
                        textWidthPx = contentWidthPx,
                        topGapPx = 0,
                        bottomGapPx = paragraphGapPx,
                        role = TextSliceRole.CAPTION,
                    )
                } else {
                    TextBlockSpec(
                        richText = block.text,
                        style = BlockTextStyle(
                            fontFamily = formatting.fontFamily,
                            textSizePx = bodyTextSizePx,
                            lineHeightMultiplier = formatting.lineHeightMultiplier,
                            justify = formatting.justified,
                            centerAlign = false,
                            fontId = formatting.fontId,
                            fontWeight = formatting.fontWeight,
                            customFontGeneration = formatting.customFontGeneration,
                        ),
                        textLeftPx = contentLeftPx,
                        textWidthPx = contentWidthPx,
                        topGapPx = 0,
                        bottomGapPx = paragraphGapPx,
                        role = TextSliceRole.BODY,
                    )
                }
            }

            is DocBlock.Blockquote -> {
                val indentPx = (16f * density).roundToInt().coerceAtLeast(8)
                val barWidthPx = (2f * density).roundToInt().coerceAtLeast(2)
                val sameAsPrev = block.quoteGroupId > 0 &&
                    prevBlock is DocBlock.Blockquote &&
                    prevBlock.quoteGroupId == block.quoteGroupId
                val sameAsNext = block.quoteGroupId > 0 &&
                    nextBlock is DocBlock.Blockquote &&
                    nextBlock.quoteGroupId == block.quoteGroupId
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = bodyTextSizePx * 0.96f,
                        lineHeightMultiplier = formatting.lineHeightMultiplier,
                        italic = true,
                        justify = formatting.justified,
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        customFontGeneration = formatting.customFontGeneration,
                    ),
                    textLeftPx = contentLeftPx + indentPx,
                    textWidthPx = (contentWidthPx - indentPx).coerceAtLeast(48),
                    topGapPx = if (sameAsPrev) 0 else (paragraphGapPx / 2),
                    bottomGapPx = if (sameAsNext) (paragraphGapPx * 0.7f).roundToInt().coerceAtLeast(4) else paragraphGapPx,
                    quoteBarX = contentLeftPx + (4f * density).roundToInt(),
                    quoteBarWidthPx = barWidthPx,
                    quoteGroupId = block.quoteGroupId,
                    role = TextSliceRole.BLOCKQUOTE,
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
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        customFontGeneration = formatting.customFontGeneration,
                    ),
                    textLeftPx = contentLeftPx + totalIndent,
                    textWidthPx = (contentWidthPx - totalIndent).coerceAtLeast(48),
                    topGapPx = 0,
                    bottomGapPx = (paragraphGapPx * 0.65f).roundToInt().coerceAtLeast(4),
                    listPrefix = block.prefix,
                    listPrefixX = contentLeftPx + depthIndent,
                    role = TextSliceRole.BODY,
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
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        customFontGeneration = formatting.customFontGeneration,
                    ),
                    textLeftPx = contentLeftPx + padPx,
                    textWidthPx = (contentWidthPx - 2 * padPx).coerceAtLeast(48),
                    topGapPx = (paragraphGapPx / 2),
                    bottomGapPx = paragraphGapPx,
                    role = TextSliceRole.CODE_BLOCK,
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
        val quoteGroupId: Int = 0,
        val listPrefix: String? = null,
        val listPrefixX: Int = 0,
        val role: TextSliceRole = TextSliceRole.BODY,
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
        const val DEFAULT_DUAL_PANE_GUTTER_DP = 32f
        const val MAX_WIDE_IMAGE_WIDTH_DP = 440f
        const val MAX_WIDE_EMBED_WIDTH_DP = 480f

        fun computeContentStamp(doc: ParsedDocument): Int {
            var h = doc.docId.hashCode()
            h = 31 * h + doc.totalChars
            h = 31 * h + doc.blocks.size
            h = 31 * h + doc.toc.size
            for (block in doc.blocks) {
                when (block) {
                    is DocBlock.ImageBlock -> {
                        h = 31 * h + block.src.hashCode()
                        h = 31 * h + (block.localPath?.hashCode() ?: 0)
                        h = 31 * h + block.intrinsicWidth
                        h = 31 * h + block.intrinsicHeight
                        h = 31 * h + if (block.isAnimated) 1 else 0
                        h = 31 * h + (block.linkUrl?.hashCode() ?: 0)
                    }
                    is DocBlock.EmbedBlock -> {
                        h = 31 * h + block.kind.ordinal
                        h = 31 * h + block.url.hashCode()
                        h = 31 * h + (block.thumbnailLocalPath?.hashCode() ?: 0)
                        h = 31 * h + (block.title?.hashCode() ?: 0)
                        h = 31 * h + (block.authorLabel?.hashCode() ?: 0)
                        h = 31 * h + (block.footerMeta?.hashCode() ?: 0)
                        h = 31 * h + (block.quoteBody?.plainText?.hashCode() ?: 0)
                        if (block.quoteBody != null) {
                            h = hashLinks(h, block.quoteBody.links)
                        }
                    }
                    is DocBlock.ArticleMeta -> {
                        h = 31 * h + block.text.plainText.hashCode()
                        h = hashLinks(h, block.text.links)
                    }
                    is DocBlock.Heading -> {
                        h = 31 * h + (block.linkUrl?.hashCode() ?: 0)
                        h = hashLinks(h, block.text.links)
                    }
                    is DocBlock.Paragraph -> {
                        h = hashLinks(h, block.text.links)
                    }
                    is DocBlock.Blockquote -> {
                        h = hashLinks(h, block.text.links)
                    }
                    is DocBlock.ListItem -> {
                        h = hashLinks(h, block.text.links)
                    }
                    is DocBlock.CodeBlock,
                    DocBlock.HorizontalRule,
                    DocBlock.ArticleHeaderRule,
                    DocBlock.PageBreak,
                    -> Unit
                }
            }
            return h
        }

        private fun hashLinks(initial: Int, links: List<InlineLinkSpan>): Int {
            var h = 31 * initial + links.size
            for (link in links) {
                h = 31 * h + link.start
                h = 31 * h + link.end
                h = 31 * h + link.url.hashCode()
            }
            return h
        }

        const val DEFAULT_MAX_CACHED_LAYOUTS = 2
        const val DEFAULT_MAX_CACHED_CHARS = 600_000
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
