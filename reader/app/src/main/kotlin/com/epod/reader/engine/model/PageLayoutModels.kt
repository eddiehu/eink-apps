package com.epod.reader.engine.model

import com.epod.eink.ui.font.EInkFontWeight
import kotlin.math.ceil
import kotlin.math.roundToInt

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
    val fontWidthPercent: Int? = null,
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
        fontWidthPercent = if (isCodeBlock) null else formatting.fontWidthPercent,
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
        val srcLeftPx: Int = 0,
        val srcTopPx: Int = 0,
        val srcWidthPx: Int = 0,
        val srcHeightPx: Int = 0,
        val stripIndex: Int = 0,
        val stripCount: Int = 1,
        val hasOverlapFromPrevious: Boolean = false,
        val overlapFractionFromPrevious: Float = 0f,
        val isTallImageStrip: Boolean = false,
        val intrinsicWidthPx: Int = 0,
        val intrinsicHeightPx: Int = 0,
        val unavailableReason: ImageUnavailableReason = ImageUnavailableReason.NOT_CACHED,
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

data class ProvisionalBookPageEstimate(
    val pageOffset: Int,
    val totalPages: Int,
)

data class PaginatedDocument(
    val docId: String,
    val totalChars: Int,
    val pages: List<RenderedPage>,
    val chapterStartPages: List<Int> = listOf(0),
    val layoutMetrics: PageLayoutMetrics = PageLayoutMetrics(),
    val contentStamp: Int = 0,
    val isComplete: Boolean = true,
    val provisionalBookPageEstimate: ProvisionalBookPageEstimate? = null,
) {
    val pageCount: Int
        get() = pages.size

    fun progressForPage(pageIndex: Int, dualPane: Boolean = false): Float =
        progressForPage(pages, totalChars, pageIndex, dualPane, isComplete)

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
            isComplete: Boolean = true,
        ): Float {
            if (pages.isEmpty()) return 1f
            if (isComplete && pages.size == 1) return 1f
            val rawIdx = pageIndex.coerceIn(0, pages.lastIndex)
            val idx = if (dualPane) rawIdx - (rawIdx % 2) else rawIdx
            val lastVisibleIdx = if (dualPane) minOf(idx + 1, pages.lastIndex) else idx
            if (pages[lastVisibleIdx].isFinalPage || (isComplete && lastVisibleIdx >= pages.lastIndex)) return 1f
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
                h = 31 * h + block.unavailableReason.ordinal
                h = 31 * h + (block.publisherStyle?.hashCode() ?: 0)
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
                h = 31 * h + block.listDepth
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
