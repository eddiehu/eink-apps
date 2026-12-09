package com.epod.reader.engine

import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.reader.engine.PageFooterAndSpreadBalancer.filterBacklinksForRange
import com.epod.reader.engine.PageFooterAndSpreadBalancer.filterFootnotesForRange
import com.epod.reader.engine.PageFooterAndSpreadBalancer.filterLinksForRange
import com.epod.reader.engine.PageFooterAndSpreadBalancer.rebalanceFinalPageForFooter
import kotlinx.coroutines.CancellationException
import kotlin.math.ceil
import kotlin.math.roundToInt

internal const val PARAGRAPH_GAP_EM = 0.85f
internal const val IMAGE_CAPTION_GAP_EM = 0.38f
internal const val INLINE_GLYPH_SIZE_EM = 1.2f

enum class BlockAlignment {
    NORMAL,
    CENTER,
    OPPOSITE,
}

data class BlockTextStyle(
    val fontFamily: ReaderFontFamily,
    val textSizePx: Float,
    val lineHeightMultiplier: Float,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val justify: Boolean = false,
    val isCodeBlock: Boolean = false,
    val fontId: String = fontFamily.defaultFontId,
    val fontWeight: EInkFontWeight = EInkFontWeight.REGULAR,
    val customFontGeneration: Long = 0L,
    val alignment: BlockAlignment = BlockAlignment.NORMAL,
    val firstLineIndentPx: Int = 0,
    val hangingIndentPx: Int = 0,
    val applyPublisherTextSizing: Boolean = false,
    val applyPublisherTextTransform: Boolean = false,
    val applyPublisherTextDecorations: Boolean = false,
    val tabularFigures: Boolean = false,
    val enableHyphenation: Boolean = false,
) {
    val centerAlign: Boolean
        get() = alignment == BlockAlignment.CENTER
}

internal fun resolveTextBlockStyle(
    formatting: ReaderFormatting,
    textSizePx: Float,
    lineHeightMultiplier: Float,
    bold: Boolean = false,
    italic: Boolean = false,
    justify: Boolean = false,
    isCodeBlock: Boolean = false,
    alignment: BlockAlignment = BlockAlignment.NORMAL,
    firstLineIndentPx: Int = 0,
    hangingIndentPx: Int = 0,
    tabularFigures: Boolean = false,
    enableHyphenation: Boolean = false,
): BlockTextStyle {
    val opts = formatting.publisherStyles
    return BlockTextStyle(
        fontFamily = if (isCodeBlock) ReaderFontFamily.MONO else formatting.fontFamily,
        textSizePx = textSizePx,
        lineHeightMultiplier = lineHeightMultiplier,
        bold = bold,
        italic = italic,
        justify = justify,
        isCodeBlock = isCodeBlock,
        fontId = formatting.fontId,
        fontWeight = formatting.fontWeight,
        customFontGeneration = formatting.customFontGeneration,
        alignment = alignment,
        firstLineIndentPx = firstLineIndentPx,
        hangingIndentPx = hangingIndentPx,
        applyPublisherTextSizing = if (isCodeBlock) false else opts.textSizing,
        applyPublisherTextTransform = if (isCodeBlock) false else opts.textTransform,
        applyPublisherTextDecorations = if (isCodeBlock) false else opts.textDecorations,
        tabularFigures = tabularFigures,
        enableHyphenation = enableHyphenation,
    )
}

data class MeasureRequest(
    val text: RichText,
    val style: BlockTextStyle,
    val maxWidthPx: Int,
)

interface MeasuredParagraph {
    val lineCount: Int
    val totalHeightPx: Int
    val renderHandle: Any?
    val lastLineTrailingExtraPx: Int
        get() = 0

    fun getLineTop(line: Int): Int
    fun getLineBottom(line: Int): Int
    fun getLineCharStart(line: Int): Int
    fun getLineCharEnd(line: Int): Int
}

interface ParagraphMeasurer {
    fun measure(request: MeasureRequest): MeasuredParagraph
    fun forLayoutPass(): ParagraphMeasurer = this

    /**
     * Returns the widest single unwrapped line of [text] under [style] in pixels.
     * Implementations MUST NOT call Android StaticLayout directly inside unit-test doubles.
     */
    fun measureIntrinsicWidthPx(text: RichText, style: BlockTextStyle): Int = 0
}

enum class TableRenderMode {
    /** Columns fit within pane width -> crisp multi-column grid. */
    GRID,
    /** Wide table in Non-E-Ink continuous scroll -> virtual width scrolled inline via HorizontalScroll. */
    WIDE_SCROLL_GRID,
    /** Wide table in E-Ink or paginated mode -> ruled per-row cards + [View table] affordance. */
    STACKED_CARDS,
}

data class RenderedTableCell(
    val rowIndex: Int,
    val cellIndex: Int,
    val colStart: Int,
    val colSpan: Int,
    val isHeader: Boolean,
    val isRowSpanPlaceholder: Boolean,
    val align: BlockAlignment,
    /** Relative to virtual table left (0 for stacked-card fields). */
    val xOffsetPx: Int,
    /** Relative to RenderedTableRow.yOffsetPx. */
    val yOffsetPx: Int,
    val boxWidthPx: Int,
    val boxHeightPx: Int,
    val textPadLeftPx: Int,
    val textPadTopPx: Int,
    val textWidthPx: Int,
    val text: RichText,
    val measured: MeasuredParagraph?,
    val firstLine: Int = 0,
    val lastLine: Int = -1,
    val hasTopRule: Boolean = true,
    /** Stacked-card label (column header RichText, or null for card title row). */
    val stackedLabelText: RichText? = null,
    val stackedLabelMeasured: MeasuredParagraph? = null,
    val stackedLabelWidthPx: Int = 0,
    val stackedValueOffsetX: Int = 0,
)

data class RenderedTableRow(
    val sourceRowIndex: Int,
    val isHeaderRow: Boolean,
    val isFooterRow: Boolean,
    val isRepeatedHeader: Boolean,
    val isRowSplitContinuation: Boolean = false,
    /** Relative to TableSlice.yPx. */
    val yOffsetPx: Int,
    val heightPx: Int,
    val cells: List<RenderedTableCell>,
)

data class RelativeRectPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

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
        val footnotes: List<InlineFootnoteSpan> = emptyList(),
        val backlinks: List<InlineBacklinkSpan> = emptyList(),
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
        val title: String? = null,
        val showAltBadge: Boolean = false,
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

    data class TableSlice(
        override val blockIndex: Int,
        override val xPx: Int,
        override val yPx: Int,
        override val widthPx: Int,
        override val heightPx: Int,
        val renderMode: TableRenderMode,
        val virtualWidthPx: Int,
        val columnCount: Int,
        val columnWidthsPx: List<Int>,
        val columnOffsetsPx: List<Int>,
        val ruleWidthPx: Int,
        val headerDividerHeightPx: Int,
        val isWideTable: Boolean,
        val isContinuation: Boolean,
        val repeatedHeaderRowCount: Int,
        val repeatedHeaderHeightPx: Int,
        val captionText: RichText? = null,
        val captionMeasured: MeasuredParagraph? = null,
        val captionOffsetYPx: Int = 0,
        val captionHeightPx: Int = 0,
        val gridTopOffsetYPx: Int = 0,
        val rows: List<RenderedTableRow>,
        val truncationNoticeText: String? = null,
        val truncationNoticeMeasured: MeasuredParagraph? = null,
        val truncationNoticeOffsetYPx: Int = 0,
        val truncationNoticeHeightPx: Int = 0,
        /** Emitted on every STACKED_CARDS slice (and stationary header on WIDE_SCROLL_GRID slice 0 if wide). */
        val expandButtonRectPx: RelativeRectPx? = null,
        val expandBarHeightPx: Int = 0,
        val expandButtonLabel: String? = null,
        val expandHeaderMetaText: String? = null,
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
    val contentStamp: Int = 0,
) {
    val pageCount: Int
        get() = pages.size

    fun progressForPage(pageIndex: Int, dualPane: Boolean = false): Float =
        progressForPage(pages, totalChars, pageIndex, dualPane)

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
            dualPane: Boolean = false,
        ): Float {
            if (pages.isEmpty() || pages.size == 1) return 1f
            val rawIdx = pageIndex.coerceIn(0, pages.lastIndex)
            val idx = if (dualPane) rawIdx - (rawIdx % 2) else rawIdx
            val lastVisibleIdx = if (dualPane) minOf(idx + 1, pages.lastIndex) else idx
            if (lastVisibleIdx >= pages.lastIndex || pages[lastVisibleIdx].isFinalPage) return 1f
            val denom = totalChars.coerceAtLeast(1)
            val raw = pages[idx].startCharOffset.toFloat() / denom.toFloat()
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
            val targetChar = (progress.coerceIn(0f, 1f) * denom).roundToInt().coerceIn(0, denom)
            return pageIndexForCharOffset(pages, totalChars, targetChar)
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
        val enableWideTableHorizontalScroll: Boolean,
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
        enableWideTableHorizontalScroll: Boolean = false,
        isCancelled: () -> Boolean = { false },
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
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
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
            contentStamp = contentStamp,
            cutoutInsets = cutoutInsets,
            dualPane = dualPane,
            centerGutterDp = safeCenterGutterDp,
            enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
            isCancelled = isCancelled,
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
        contentStamp: Int,
        cutoutInsets: DisplayCutoutInsets,
        dualPane: Boolean,
        centerGutterDp: Float,
        enableWideTableHorizontalScroll: Boolean,
        isCancelled: () -> Boolean = { false },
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
                contentStamp = contentStamp,
            )
        }

        val rawPages = ArrayList<PageBuilder>()
        var currentPage = PageBuilder(contentTopPx)
        val passMeasurer = measurer.forLayoutPass()
        val explicitBreakStartPages = LinkedHashSet<Int>().apply { add(0) }

        fun commitCurrentPageAndReset(): PageBuilder {
            if (currentPage.items.isNotEmpty()) {
                rawPages.add(currentPage)
                currentPage = PageBuilder(contentTopPx)
            }
            return currentPage
        }

        for ((blockIndex, block) in doc.blocks.withIndex()) {
            if (isCancelled()) {
                throw CancellationException("Pagination cancelled")
            }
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
                    currentPage.lastCssBottomGapPx = 0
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
                    currentPage.lastCssBottomGapPx = 0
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
                    val nextCaptionParagraph = (doc.blocks.getOrNull(blockIndex + 1) as? DocBlock.Paragraph)
                        ?.takeIf { it.isCaption }
                    val followedByCaption = nextCaptionParagraph != null
                    val cleanTitle = block.title?.trim()?.takeIf { it.isNotEmpty() }
                    val altDisplay = resolveImageAltDisplay(block.alt, block.title)
                    val altMatchesCaption = cleanTitle == null &&
                        nextCaptionParagraph != null &&
                        block.alt != null &&
                        normalizeImageTextForComparison(nextCaptionParagraph.text.plainText) ==
                        normalizeImageTextForComparison(block.alt)
                    val showAltBadge = !block.isInlineGlyph && altDisplay != null && !altMatchesCaption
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
                            title = block.title,
                            showAltBadge = showAltBadge,
                        ),
                        charStart = blockGlobalStart,
                        charEnd = blockGlobalEnd,
                        nextCursorY = y + drawH + (if (followedByCaption) imageCaptionGapPx else paragraphGapPx),
                    )
                    currentPage.lastCssBottomGapPx = 0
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
                        currentPage.lastCssBottomGapPx = 0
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
                        currentPage.lastCssBottomGapPx = 0
                    }
                }

                is DocBlock.TableBlock -> {
                    currentPage = TableLayoutEngine.layoutTable(
                        blockIndex = blockIndex,
                        table = block,
                        blockGlobalStart = blockGlobalStart,
                        blockGlobalEnd = blockGlobalEnd,
                        measurer = passMeasurer,
                        contentLeftPx = contentLeftPx,
                        contentWidthPx = contentWidthPx,
                        contentTopPx = contentTopPx,
                        contentBottomLimitPx = contentBottomLimitPx,
                        enableWideTableHorizontalScroll = enableWideTableHorizontalScroll,
                        formatting = formatting,
                        bodyTextSizePx = bodyTextSizePx,
                        paragraphGapPx = paragraphGapPx,
                        density = density,
                        scaledDensity = scaledDensity,
                        currentPage = currentPage,
                        commitCurrentPageAndReset = ::commitCurrentPageAndReset,
                    )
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
                        val collapsedTopGap = collapseCssTopGap(
                            topGapPx = spec.topGapPx,
                            usesCssVerticalMargins = spec.usesCssVerticalMargins,
                            lastCssBottomGapPx = currentPage.lastCssBottomGapPx,
                        )
                        val minNeededWithFollow =
                            collapsedTopGap + totalH + measured.lastLineTrailingExtraPx + spec.bottomGapPx + bodyLineApproxPx
                        if (currentPage.cursorY + minNeededWithFollow > contentBottomLimitPx) {
                            commitCurrentPageAndReset()
                        }
                    }

                    var firstLine = 0
                    while (firstLine < lineCount) {
                        val gapBefore = if (currentPage.items.isEmpty() || firstLine > 0) {
                            0
                        } else {
                            collapseCssTopGap(
                                topGapPx = spec.topGapPx,
                                usesCssVerticalMargins = spec.usesCssVerticalMargins,
                                lastCssBottomGapPx = currentPage.lastCssBottomGapPx,
                            )
                        }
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
                        val sliceFootnotes = filterFootnotesForRange(spec.richText.footnotes, safeSubStart, safeSubEnd)
                        val sliceBacklinks = filterBacklinksForRange(spec.richText.backlinks, safeSubStart, safeSubEnd)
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
                                footnotes = sliceFootnotes,
                                backlinks = sliceBacklinks,
                                blockLinkUrl = blockLinkUrl,
                                role = spec.role,
                            ),
                            charStart = blockGlobalStart + localStart,
                            charEnd = blockGlobalStart + localEnd,
                            nextCursorY = y + sliceHeight + (
                                if (lastLine == lineCount - 1) measured.lastLineTrailingExtraPx + spec.bottomGapPx else 0
                            ),
                        )
                        if (lastLine == lineCount - 1) {
                            currentPage.lastCssBottomGapPx = if (spec.usesCssVerticalMargins) spec.bottomGapPx else 0
                        }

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
            contentStamp = contentStamp,
        )
    }

    private fun estimateEmbedTitleLines(title: String?, innerWidthPx: Int, titleTextSizePx: Float): Int {
        if (title.isNullOrBlank()) return 0
        val avgCharPx = (titleTextSizePx * 0.5f).coerceAtLeast(1f)
        val charsPerLine = (innerWidthPx.coerceAtLeast(1) / avgCharPx).toInt().coerceAtLeast(1)
        return if (title.length <= charsPerLine) 1 else 2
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

    private fun DocBlock?.quoteGroupIdOrZero(): Int = when (this) {
        is DocBlock.Blockquote -> quoteGroupId
        is DocBlock.ListItem -> quoteGroupId
        is DocBlock.Heading -> quoteGroupId
        else -> 0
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
        val opts = formatting.publisherStyles
        return when (block) {
            is DocBlock.Heading -> {
                val ps = block.publisherStyle
                val isQuoted = block.quoteGroupId > 0
                val quoteIndentPx = if (isQuoted) (16f * density).roundToInt().coerceAtLeast(8) else 0
                val barWidthPx = if (isQuoted) (2f * density).roundToInt().coerceAtLeast(2) else 0
                val sameAsPrev = isQuoted && prevBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val sameAsNext = isQuoted && nextBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val baseWidth = if (isQuoted) (contentWidthPx - quoteIndentPx).coerceAtLeast(48) else contentWidthPx
                val defaultScale = when (block.level) {
                    1 -> 1.34f
                    2 -> 1.22f
                    3 -> 1.12f
                    else -> 1.05f
                }
                val scale = if (opts.textSizing && ps?.fontSizeScale != null) {
                    ps.fontSizeScale.coerceIn(1.0f, EpubCssParser.MAX_TEXT_SIZE_SCALE)
                } else {
                    defaultScale
                }
                val resolved = resolveBlockCssTextProps(
                    ps = ps,
                    opts = opts,
                    bodyTextSizePx = bodyTextSizePx,
                    availableWidthPx = baseWidth,
                    defaultBold = true,
                    defaultItalic = false,
                    userJustified = false,
                    allowUserJustify = false,
                )
                val usesCssMargins = opts.paragraphSpacing &&
                    ps != null &&
                    (ps.marginTopEm != null || ps.marginBottomEm != null)
                val topGap = when {
                    usesCssMargins -> cssVerticalMarginPx(ps?.marginTopEm, bodyTextSizePx)
                    isQuoted && sameAsPrev -> 0
                    else -> headingTopGapPx
                }
                val bottomGap = when {
                    usesCssMargins -> cssVerticalMarginPx(ps?.marginBottomEm, bodyTextSizePx)
                    isQuoted && !sameAsNext -> paragraphGapPx
                    else -> headingBottomGapPx
                }
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = (bodyTextSizePx * scale).coerceAtLeast(10f),
                        lineHeightMultiplier = (formatting.lineHeightMultiplier * 0.92f)
                            .coerceAtLeast(ReaderFormatting.MIN_LINE_HEIGHT),
                        bold = resolved.bold,
                        italic = resolved.italic,
                        justify = false,
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        customFontGeneration = formatting.customFontGeneration,
                        alignment = resolved.alignment,
                        firstLineIndentPx = resolved.firstLineIndentPx,
                        hangingIndentPx = resolved.hangingIndentPx,
                        applyPublisherTextSizing = opts.textSizing,
                        applyPublisherTextTransform = opts.textTransform,
                        applyPublisherTextDecorations = opts.textDecorations,
                    ),
                    textLeftPx = contentLeftPx + quoteIndentPx + resolved.leftIndentPx,
                    textWidthPx = resolved.textWidthPx,
                    topGapPx = topGap,
                    bottomGapPx = bottomGap,
                    isHeading = true,
                    quoteBarX = if (isQuoted) contentLeftPx + (4f * density).roundToInt() else 0,
                    quoteBarWidthPx = barWidthPx,
                    quoteGroupId = if (isQuoted) block.quoteGroupId else 0,
                    role = TextSliceRole.HEADING,
                    usesCssVerticalMargins = usesCssMargins,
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
                            fontId = formatting.fontId,
                            fontWeight = formatting.fontWeight,
                            customFontGeneration = formatting.customFontGeneration,
                            alignment = BlockAlignment.CENTER,
                            applyPublisherTextSizing = opts.textSizing,
                            applyPublisherTextTransform = opts.textTransform,
                            applyPublisherTextDecorations = opts.textDecorations,
                        ),
                        textLeftPx = contentLeftPx,
                        textWidthPx = contentWidthPx,
                        topGapPx = 0,
                        bottomGapPx = paragraphGapPx,
                        role = TextSliceRole.CAPTION,
                    )
                } else {
                    val ps = block.publisherStyle
                    val sizeScale = if (opts.textSizing && ps?.fontSizeScale != null) {
                        ps.fontSizeScale.coerceIn(
                            EpubCssParser.MIN_TEXT_SIZE_SCALE,
                            EpubCssParser.MAX_TEXT_SIZE_SCALE,
                        )
                    } else {
                        1f
                    }
                    val effectiveTextSizePx = (bodyTextSizePx * sizeScale).coerceAtLeast(10f)
                    val isPromotedHeading = sizeScale >= 1.15f && block.text.length <= 200
                    val effectiveLineHeight = if (isPromotedHeading) {
                        (formatting.lineHeightMultiplier * 0.92f)
                            .coerceAtLeast(ReaderFormatting.MIN_LINE_HEIGHT)
                    } else {
                        formatting.lineHeightMultiplier
                    }
                    val resolved = resolveBlockCssTextProps(
                        ps = ps,
                        opts = opts,
                        bodyTextSizePx = bodyTextSizePx,
                        availableWidthPx = contentWidthPx,
                        defaultBold = false,
                        defaultItalic = false,
                        userJustified = formatting.justified,
                        allowUserJustify = true,
                    )
                    val usesCssMargins = opts.paragraphSpacing &&
                        ps != null &&
                        (ps.marginTopEm != null || ps.marginBottomEm != null)
                    val topGap: Int
                    val bottomGap: Int
                    if (usesCssMargins) {
                        topGap = cssVerticalMarginPx(ps?.marginTopEm, bodyTextSizePx)
                        var rawBottom = cssVerticalMarginPx(ps?.marginBottomEm, bodyTextSizePx)
                        if (rawBottom == 0 && nextBlock is DocBlock.Paragraph && !nextBlock.isCaption) {
                            val nextPs = nextBlock.publisherStyle
                            val nextTopPx = if (nextPs != null && (nextPs.marginTopEm != null || nextPs.marginBottomEm != null)) {
                                cssVerticalMarginPx(nextPs.marginTopEm, bodyTextSizePx)
                            } else {
                                0
                            }
                            val nextHasVisibleFirstLineIndent = opts.firstLineIndent && (nextPs?.textIndentEm ?: 0f) > 0.05f
                            val curDifferentiated = isVisuallyDifferentiatedParagraph(ps, opts)
                            val nextDifferentiated = isVisuallyDifferentiatedParagraph(nextPs, opts)
                            if (nextTopPx == 0 && !nextHasVisibleFirstLineIndent && !curDifferentiated && !nextDifferentiated) {
                                rawBottom = paragraphGapPx
                            }
                        }
                        bottomGap = rawBottom
                    } else {
                        topGap = if (isPromotedHeading) headingTopGapPx else 0
                        bottomGap = if (isPromotedHeading) headingBottomGapPx else paragraphGapPx
                    }
                    TextBlockSpec(
                        richText = block.text,
                        style = BlockTextStyle(
                            fontFamily = formatting.fontFamily,
                            textSizePx = effectiveTextSizePx,
                            lineHeightMultiplier = effectiveLineHeight,
                            bold = resolved.bold,
                            italic = resolved.italic,
                            justify = resolved.justify,
                            fontId = formatting.fontId,
                            fontWeight = formatting.fontWeight,
                            customFontGeneration = formatting.customFontGeneration,
                            alignment = resolved.alignment,
                            firstLineIndentPx = resolved.firstLineIndentPx,
                            hangingIndentPx = resolved.hangingIndentPx,
                            applyPublisherTextSizing = opts.textSizing,
                            applyPublisherTextTransform = opts.textTransform,
                            applyPublisherTextDecorations = opts.textDecorations,
                        ),
                        textLeftPx = contentLeftPx + resolved.leftIndentPx,
                        textWidthPx = resolved.textWidthPx,
                        topGapPx = topGap,
                        bottomGapPx = bottomGap,
                        isHeading = isPromotedHeading,
                        role = TextSliceRole.BODY,
                        usesCssVerticalMargins = usesCssMargins,
                    )
                }
            }

            is DocBlock.Blockquote -> {
                val ps = block.publisherStyle
                val indentPx = (16f * density).roundToInt().coerceAtLeast(8)
                val barWidthPx = (2f * density).roundToInt().coerceAtLeast(2)
                val sameAsPrev = block.quoteGroupId > 0 &&
                    prevBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val sameAsNext = block.quoteGroupId > 0 &&
                    nextBlock.quoteGroupIdOrZero() == block.quoteGroupId
                val baseWidth = (contentWidthPx - indentPx).coerceAtLeast(48)
                val resolved = resolveBlockCssTextProps(
                    ps = ps,
                    opts = opts,
                    bodyTextSizePx = bodyTextSizePx,
                    availableWidthPx = baseWidth,
                    defaultBold = false,
                    defaultItalic = true,
                    userJustified = formatting.justified,
                    allowUserJustify = true,
                )
                val scale = if (opts.textSizing && ps?.fontSizeScale != null) {
                    (ps.fontSizeScale * 0.96f).coerceIn(
                        EpubCssParser.MIN_TEXT_SIZE_SCALE,
                        EpubCssParser.MAX_TEXT_SIZE_SCALE,
                    )
                } else {
                    0.96f
                }
                TextBlockSpec(
                    richText = block.text,
                    style = BlockTextStyle(
                        fontFamily = formatting.fontFamily,
                        textSizePx = (bodyTextSizePx * scale).coerceAtLeast(10f),
                        lineHeightMultiplier = formatting.lineHeightMultiplier,
                        bold = resolved.bold,
                        italic = resolved.italic,
                        justify = resolved.justify,
                        fontId = formatting.fontId,
                        fontWeight = formatting.fontWeight,
                        customFontGeneration = formatting.customFontGeneration,
                        alignment = resolved.alignment,
                        firstLineIndentPx = resolved.firstLineIndentPx,
                        hangingIndentPx = resolved.hangingIndentPx,
                        applyPublisherTextSizing = opts.textSizing,
                        applyPublisherTextTransform = opts.textTransform,
                        applyPublisherTextDecorations = opts.textDecorations,
                    ),
                    textLeftPx = contentLeftPx + indentPx + resolved.leftIndentPx,
                    textWidthPx = resolved.textWidthPx,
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
                val isFollowedByContinuation = nextBlock is DocBlock.ListItem && nextBlock.prefix.isEmpty()
                if (block.quoteGroupId <= 0) {
                    val totalIndent = depthIndent + gutterPx
                    val bottomGapPx = when {
                        isFollowedByContinuation -> (paragraphGapPx * 0.75f).roundToInt().coerceAtLeast(4)
                        block.prefix.isEmpty() -> paragraphGapPx
                        else -> (paragraphGapPx * 0.65f).roundToInt().coerceAtLeast(4)
                    }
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
                            applyPublisherTextSizing = opts.textSizing,
                            applyPublisherTextTransform = opts.textTransform,
                            applyPublisherTextDecorations = opts.textDecorations,
                        ),
                        textLeftPx = contentLeftPx + totalIndent,
                        textWidthPx = (contentWidthPx - totalIndent).coerceAtLeast(48),
                        topGapPx = 0,
                        bottomGapPx = bottomGapPx,
                        listPrefix = block.prefix,
                        listPrefixX = contentLeftPx + depthIndent,
                        role = TextSliceRole.BODY,
                    )
                } else {
                    val quoteIndentPx = (16f * density).roundToInt().coerceAtLeast(8)
                    val barWidthPx = (2f * density).roundToInt().coerceAtLeast(2)
                    val sameAsPrev = prevBlock.quoteGroupIdOrZero() == block.quoteGroupId
                    val sameAsNext = nextBlock.quoteGroupIdOrZero() == block.quoteGroupId
                    val baseWidth = (contentWidthPx - quoteIndentPx).coerceAtLeast(48)
                    val ps = block.publisherStyle
                    val bold = if (opts.textDecorations && ps?.fontWeight != null) {
                        ps.fontWeight == CssFontWeight.BOLD
                    } else {
                        false
                    }
                    val italic = if (opts.textDecorations && ps?.fontStyle != null) {
                        ps.fontStyle == CssFontStyle.ITALIC
                    } else {
                        true
                    }
                    val scale = if (opts.textSizing && ps?.fontSizeScale != null) {
                        (ps.fontSizeScale * 0.96f).coerceIn(
                            EpubCssParser.MIN_TEXT_SIZE_SCALE,
                            EpubCssParser.MAX_TEXT_SIZE_SCALE,
                        )
                    } else {
                        0.96f
                    }
                    val (cssLeftIndentPx, cssRightIndentPx, _) = computeHorizontalBlockIndents(
                        ps = ps,
                        opts = opts,
                        bodyTextSizePx = bodyTextSizePx,
                        availableWidthPx = baseWidth,
                    )
                    val availableAfterCss = (baseWidth - cssLeftIndentPx - cssRightIndentPx).coerceAtLeast(48)
                    val maxListIndent = (availableAfterCss - 48).coerceAtLeast(0)
                    val effectiveGutterPx = gutterPx.coerceAtMost(maxListIndent)
                    val effectiveDepthIndent = depthIndent.coerceAtMost((maxListIndent - effectiveGutterPx).coerceAtLeast(0))
                    val listPrefixX = contentLeftPx + quoteIndentPx + cssLeftIndentPx + effectiveDepthIndent
                    val textLeftPx = listPrefixX + effectiveGutterPx
                    val textWidthPx = (availableAfterCss - effectiveDepthIndent - effectiveGutterPx).coerceAtLeast(48)
                    val topGapPx = if (sameAsPrev) 0 else (paragraphGapPx / 2)
                    val bottomGapPx = when {
                        !sameAsNext -> paragraphGapPx
                        isFollowedByContinuation -> (paragraphGapPx * 0.75f).roundToInt().coerceAtLeast(4)
                        block.prefix.isEmpty() -> paragraphGapPx
                        nextBlock is DocBlock.ListItem -> (paragraphGapPx * 0.65f).roundToInt().coerceAtLeast(4)
                        else -> (paragraphGapPx * 0.7f).roundToInt().coerceAtLeast(4)
                    }
                    TextBlockSpec(
                        richText = block.text,
                        style = BlockTextStyle(
                            fontFamily = formatting.fontFamily,
                            textSizePx = (bodyTextSizePx * scale).coerceAtLeast(10f),
                            lineHeightMultiplier = formatting.lineHeightMultiplier,
                            bold = bold,
                            italic = italic,
                            justify = formatting.justified,
                            fontId = formatting.fontId,
                            fontWeight = formatting.fontWeight,
                            customFontGeneration = formatting.customFontGeneration,
                            applyPublisherTextSizing = opts.textSizing,
                            applyPublisherTextTransform = opts.textTransform,
                            applyPublisherTextDecorations = opts.textDecorations,
                        ),
                        textLeftPx = textLeftPx,
                        textWidthPx = textWidthPx,
                        topGapPx = topGapPx,
                        bottomGapPx = bottomGapPx,
                        quoteBarX = contentLeftPx + (4f * density).roundToInt(),
                        quoteBarWidthPx = barWidthPx,
                        quoteGroupId = block.quoteGroupId,
                        listPrefix = block.prefix,
                        listPrefixX = listPrefixX,
                        role = TextSliceRole.BLOCKQUOTE,
                    )
                }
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

    private data class ResolvedBlockCssTextProps(
        val bold: Boolean,
        val italic: Boolean,
        val alignment: BlockAlignment,
        val justify: Boolean,
        val leftIndentPx: Int,
        val rightIndentPx: Int,
        val textWidthPx: Int,
        val firstLineIndentPx: Int,
        val hangingIndentPx: Int,
    )

    private fun resolveBlockCssTextProps(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
        bodyTextSizePx: Float,
        availableWidthPx: Int,
        defaultBold: Boolean,
        defaultItalic: Boolean,
        userJustified: Boolean,
        allowUserJustify: Boolean,
    ): ResolvedBlockCssTextProps {
        val bold = if (opts.textDecorations && ps?.fontWeight != null) {
            ps.fontWeight == CssFontWeight.BOLD
        } else {
            defaultBold
        }
        val italic = if (opts.textDecorations && ps?.fontStyle != null) {
            ps.fontStyle == CssFontStyle.ITALIC
        } else {
            defaultItalic
        }
        val (alignment, justify) = resolveBlockAlignmentAndJustify(
            ps = ps,
            opts = opts,
            userJustified = userJustified,
            allowUserJustify = allowUserJustify,
        )
        val (leftIndentPx, rightIndentPx, hangingPx) = computeHorizontalBlockIndents(
            ps = ps,
            opts = opts,
            bodyTextSizePx = bodyTextSizePx,
            availableWidthPx = availableWidthPx,
        )
        val textWidthPx = (availableWidthPx - leftIndentPx - rightIndentPx).coerceAtLeast(48)
        val firstLineIndentPx = computeFirstLineIndentPx(
            ps = ps,
            opts = opts,
            alignment = alignment,
            bodyTextSizePx = bodyTextSizePx,
            textWidthPx = textWidthPx,
        )
        return ResolvedBlockCssTextProps(
            bold = bold,
            italic = italic,
            alignment = alignment,
            justify = justify,
            leftIndentPx = leftIndentPx,
            rightIndentPx = rightIndentPx,
            textWidthPx = textWidthPx,
            firstLineIndentPx = firstLineIndentPx,
            hangingIndentPx = hangingPx,
        )
    }

    private fun cssVerticalMarginPx(marginEm: Float?, bodyTextSizePx: Float): Int =
        ((marginEm ?: 0f).coerceIn(0f, EpubCssParser.MAX_VERTICAL_MARGIN_EM) * bodyTextSizePx)
            .roundToInt()
            .coerceAtLeast(0)

    private fun collapseCssTopGap(
        topGapPx: Int,
        usesCssVerticalMargins: Boolean,
        lastCssBottomGapPx: Int,
    ): Int = if (usesCssVerticalMargins && lastCssBottomGapPx > 0) {
        (topGapPx - lastCssBottomGapPx).coerceAtLeast(0)
    } else {
        topGapPx
    }

    private fun resolveBlockAlignmentAndJustify(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
        userJustified: Boolean,
        allowUserJustify: Boolean,
    ): Pair<BlockAlignment, Boolean> {
        if (opts.alignment && ps?.textAlign != null) {
            return when (ps.textAlign) {
                BlockTextAlign.CENTER -> BlockAlignment.CENTER to false
                BlockTextAlign.RIGHT -> BlockAlignment.OPPOSITE to false
                BlockTextAlign.LEFT -> BlockAlignment.NORMAL to false
                BlockTextAlign.JUSTIFY -> BlockAlignment.NORMAL to (allowUserJustify && userJustified)
            }
        }
        return BlockAlignment.NORMAL to (allowUserJustify && userJustified)
    }

    private fun computeHorizontalBlockIndents(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
        bodyTextSizePx: Float,
        availableWidthPx: Int,
    ): Triple<Int, Int, Int> {
        if (!opts.blockIndents || ps == null) return Triple(0, 0, 0)
        var rawLeft = ((ps.marginLeftEm ?: 0f).coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM) * bodyTextSizePx)
            .roundToInt()
            .coerceAtLeast(0)
        var rawRight = ((ps.marginRightEm ?: 0f).coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM) * bodyTextSizePx)
            .roundToInt()
            .coerceAtLeast(0)
        val maxTotalPx = (availableWidthPx * 0.40f).roundToInt().coerceAtLeast(0)
        if (rawLeft + rawRight > maxTotalPx && (rawLeft + rawRight) > 0) {
            val ratio = maxTotalPx.toFloat() / (rawLeft + rawRight).toFloat()
            rawLeft = (rawLeft * ratio).roundToInt()
            rawRight = (rawRight * ratio).roundToInt()
        }
        val rawHang = if ((ps.textIndentEm ?: 0f) < 0f && rawLeft > 0) {
            ((-(ps.textIndentEm!!)).coerceIn(0f, EpubCssParser.MAX_HANGING_INDENT_EM) * bodyTextSizePx)
                .roundToInt()
                .coerceIn(0, rawLeft)
        } else {
            0
        }
        val effectiveLeft = (rawLeft - rawHang).coerceAtLeast(0)
        return Triple(effectiveLeft, rawRight.coerceAtLeast(0), rawHang)
    }

    private fun computeFirstLineIndentPx(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
        alignment: BlockAlignment,
        bodyTextSizePx: Float,
        textWidthPx: Int,
    ): Int {
        if (!opts.firstLineIndent || ps?.textIndentEm == null || ps.textIndentEm <= 0f) return 0
        if (alignment != BlockAlignment.NORMAL) return 0
        return (ps.textIndentEm.coerceIn(0f, EpubCssParser.MAX_HORIZONTAL_INDENT_EM) * bodyTextSizePx)
            .roundToInt()
            .coerceIn(0, textWidthPx / 3)
    }

    private fun isVisuallyDifferentiatedParagraph(
        ps: PublisherBlockStyle?,
        opts: PublisherStyleOptions,
    ): Boolean {
        if (ps == null) return false
        if (opts.textSizing && ps.fontSizeScale != null && ps.fontSizeScale !in 0.97f..1.03f) {
            return true
        }
        if (opts.alignment && (ps.textAlign == BlockTextAlign.CENTER || ps.textAlign == BlockTextAlign.RIGHT)) {
            return true
        }
        if (opts.blockIndents &&
            ((ps.marginLeftEm ?: 0f) > 0.05f || (ps.marginRightEm ?: 0f) > 0.05f || (ps.textIndentEm ?: 0f) < -0.05f)
        ) {
            return true
        }
        return false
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
        val usesCssVerticalMargins: Boolean = false,
    )

    companion object {
        const val DEFAULT_DUAL_PANE_GUTTER_DP = 32f
        const val MAX_WIDE_IMAGE_WIDTH_DP = 440f
        const val MAX_WIDE_EMBED_WIDTH_DP = 480f

        fun computeContentStamp(doc: ParsedDocument): Int {
            var h = doc.docId.hashCode()
            h = 31 * h + doc.totalChars
            h = 31 * h + doc.blocks.size
            h = 31 * h + doc.toc.size
            h = hashFootnoteDefinitions(h, doc.footnotes)
            for (block in doc.blocks) {
                when (block) {
                    is DocBlock.ImageBlock -> {
                        h = 31 * h + 1
                        h = 31 * h + block.src.hashCode()
                        h = 31 * h + (block.alt?.hashCode() ?: 0)
                        h = 31 * h + (block.title?.hashCode() ?: 0)
                        h = 31 * h + (block.localPath?.hashCode() ?: 0)
                        h = 31 * h + block.intrinsicWidth
                        h = 31 * h + block.intrinsicHeight
                        h = 31 * h + if (block.isAnimated) 1 else 0
                        h = 31 * h + if (block.isInlineGlyph) 1 else 0
                        h = 31 * h + (block.linkUrl?.hashCode() ?: 0)
                    }
                    is DocBlock.EmbedBlock -> {
                        h = 31 * h + 2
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
                        h = 31 * h + 3
                        h = 31 * h + block.text.plainText.hashCode()
                        h = hashLinks(h, block.text.links)
                        h = hashFootnotes(h, block.text.footnotes)
                        h = hashBacklinks(h, block.text.backlinks)
                    }
                    is DocBlock.Heading -> {
                        h = 31 * h + 4
                        h = 31 * h + block.level
                        h = 31 * h + block.text.plainText.hashCode()
                        h = 31 * h + block.quoteGroupId
                        h = 31 * h + (block.linkUrl?.hashCode() ?: 0)
                        h = 31 * h + (block.publisherStyle?.hashCode() ?: 0)
                        h = hashSpans(h, block.text.spans)
                        h = hashLinks(h, block.text.links)
                        h = hashFootnotes(h, block.text.footnotes)
                        h = hashBacklinks(h, block.text.backlinks)
                    }
                    is DocBlock.Paragraph -> {
                        h = 31 * h + 5
                        h = 31 * h + block.text.plainText.hashCode()
                        h = 31 * h + if (block.isCaption) 1 else 0
                        h = 31 * h + (block.publisherStyle?.hashCode() ?: 0)
                        h = hashSpans(h, block.text.spans)
                        h = hashLinks(h, block.text.links)
                        h = hashFootnotes(h, block.text.footnotes)
                        h = hashBacklinks(h, block.text.backlinks)
                    }
                    is DocBlock.Blockquote -> {
                        h = 31 * h + 6
                        h = 31 * h + block.text.plainText.hashCode()
                        h = 31 * h + block.quoteGroupId
                        h = 31 * h + (block.publisherStyle?.hashCode() ?: 0)
                        h = hashSpans(h, block.text.spans)
                        h = hashLinks(h, block.text.links)
                        h = hashFootnotes(h, block.text.footnotes)
                        h = hashBacklinks(h, block.text.backlinks)
                    }
                    is DocBlock.ListItem -> {
                        h = 31 * h + 7
                        h = 31 * h + block.text.plainText.hashCode()
                        h = 31 * h + block.prefix.hashCode()
                        h = 31 * h + block.depth
                        h = 31 * h + block.quoteGroupId
                        h = 31 * h + (block.publisherStyle?.hashCode() ?: 0)
                        h = hashSpans(h, block.text.spans)
                        h = hashLinks(h, block.text.links)
                        h = hashFootnotes(h, block.text.footnotes)
                        h = hashBacklinks(h, block.text.backlinks)
                    }
                    is DocBlock.TableBlock -> {
                        h = 31 * h + 8
                        h = 31 * h + (block.caption?.plainText?.hashCode() ?: 0)
                        if (block.caption != null) {
                            h = hashSpans(h, block.caption.spans)
                            h = hashLinks(h, block.caption.links)
                            h = hashFootnotes(h, block.caption.footnotes)
                            h = hashBacklinks(h, block.caption.backlinks)
                        }
                        h = 31 * h + block.columnCount
                        h = 31 * h + if (block.hasExplicitHeader) 1 else 0
                        h = 31 * h + if (block.truncatedByCap) 1 else 0
                        for (align in block.columnAlignments) {
                            h = 31 * h + align.ordinal
                        }
                        h = 31 * h + block.rows.size
                        for (row in block.rows) {
                            h = 31 * h + if (row.isHeaderRow) 1 else 0
                            h = 31 * h + if (row.isFooterRow) 1 else 0
                            h = 31 * h + row.cells.size
                            for (cell in row.cells) {
                                h = 31 * h + cell.text.plainText.hashCode()
                                h = 31 * h + if (cell.isHeader) 1 else 0
                                h = 31 * h + cell.colSpan
                                h = 31 * h + (cell.align?.ordinal ?: -1)
                                h = 31 * h + if (cell.isRowSpanPlaceholder) 1 else 0
                                h = hashSpans(h, cell.text.spans)
                                h = hashLinks(h, cell.text.links)
                                h = hashFootnotes(h, cell.text.footnotes)
                                h = hashBacklinks(h, cell.text.backlinks)
                            }
                        }
                    }
                    is DocBlock.CodeBlock -> {
                        h = 31 * h + 9
                        h = 31 * h + block.code.hashCode()
                    }
                    DocBlock.HorizontalRule -> {
                        h = 31 * h + 10
                    }
                    DocBlock.ArticleHeaderRule -> {
                        h = 31 * h + 11
                    }
                    DocBlock.PageBreak -> {
                        h = 31 * h + 12
                    }
                }
            }
            return h
        }

        private fun hashSpans(initial: Int, spans: List<InlineStyleSpan>): Int {
            var h = 31 * initial + spans.size
            for (span in spans) {
                h = 31 * h + span.start
                h = 31 * h + span.end
                h = 31 * h + span.style.ordinal
                h = 31 * h + if (span.fromCss) 1 else 0
                h = 31 * h + span.sizeScale.toRawBits()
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

        private fun hashFootnotes(initial: Int, footnotes: List<InlineFootnoteSpan>): Int {
            var h = 31 * initial + footnotes.size
            for (fn in footnotes) {
                h = 31 * h + fn.start
                h = 31 * h + fn.end
                h = 31 * h + fn.footnoteId.hashCode()
                h = 31 * h + fn.label.hashCode()
            }
            return h
        }

        private fun hashFootnoteDefinitions(initial: Int, footnotes: Map<String, FootnoteDefinition>): Int {
            var h = 31 * initial + footnotes.size
            for ((key, def) in footnotes) {
                h = 31 * h + key.hashCode()
                h = 31 * h + def.id.hashCode()
                h = 31 * h + def.label.hashCode()
                h = 31 * h + (def.targetBlockIndex ?: -1)
                h = 31 * h + def.targetCharOffset
                h = 31 * h + def.paragraphs.size
                for (para in def.paragraphs) {
                    h = 31 * h + para.plainText.hashCode()
                    h = hashSpans(h, para.spans)
                    h = hashLinks(h, para.links)
                }
            }
            return h
        }

        private fun hashBacklinks(initial: Int, backlinks: List<InlineBacklinkSpan>): Int {
            var h = 31 * initial + backlinks.size
            for (bl in backlinks) {
                h = 31 * h + bl.start
                h = 31 * h + bl.end
                h = 31 * h + bl.targetBlockIndex
                h = 31 * h + bl.targetCharOffset
            }
            return h
        }

        const val DEFAULT_MAX_CACHED_LAYOUTS = 2
        const val DEFAULT_MAX_CACHED_CHARS = 600_000
    }
}
