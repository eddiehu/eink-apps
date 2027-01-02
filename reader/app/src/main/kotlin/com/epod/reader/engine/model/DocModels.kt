package com.epod.reader.engine.model

import com.epod.reader.backends.common.resolveExternalHttpUrl
import java.util.Locale
import com.epod.reader.engine.layout.PageLayoutEngine

enum class InlineStyle {
    BOLD,
    ITALIC,
    CODE,
    UNDERLINE,
    STRIKETHROUGH,
    UPPERCASE,
    LOWERCASE,
    CAPITALIZE,
    SMALL_CAPS,
    FONT_SIZE,
    SUPERSCRIPT,
    SUBSCRIPT,
}

enum class BlockTextAlign {
    LEFT,
    CENTER,
    RIGHT,
    JUSTIFY,
}

enum class CssFontWeight {
    NORMAL,
    BOLD,
}

enum class CssFontStyle {
    NORMAL,
    ITALIC,
}

enum class CssTextTransform {
    NONE,
    UPPERCASE,
    LOWERCASE,
    CAPITALIZE,
}

enum class CssLengthUnit {
    EM,
    PERCENT,
    PX,
}

data class CssLength(
    val value: Float,
    val unit: CssLengthUnit,
)

data class PublisherImageStyle(
    val width: CssLength? = null,
    val maxWidth: CssLength? = null,
    val height: CssLength? = null,
    val maxHeight: CssLength? = null,
    val containerWidth: CssLength? = null,
    val containerMaxWidths: List<CssLength> = emptyList(),
    val textAlign: BlockTextAlign? = null,
    val marginTopEm: Float? = null,
    val marginBottomEm: Float? = null,
) {
    fun isEmpty(): Boolean =
        width == null &&
            maxWidth == null &&
            height == null &&
            maxHeight == null &&
            containerWidth == null &&
            containerMaxWidths.isEmpty() &&
            textAlign == null &&
            marginTopEm == null &&
            marginBottomEm == null
}

data class PublisherBlockStyle(
    val fontSizeScale: Float? = null,
    val fontWeight: CssFontWeight? = null,
    val fontStyle: CssFontStyle? = null,
    val textAlign: BlockTextAlign? = null,
    val marginTopEm: Float? = null,
    val marginBottomEm: Float? = null,
    val marginLeftEm: Float? = null,
    val marginRightEm: Float? = null,
    val textIndentEm: Float? = null,
) {
    fun isEmpty(): Boolean =
        fontSizeScale == null &&
            fontWeight == null &&
            fontStyle == null &&
            textAlign == null &&
            marginTopEm == null &&
            marginBottomEm == null &&
            marginLeftEm == null &&
            marginRightEm == null &&
            textIndentEm == null
}

data class InlineStyleSpan(
    val start: Int,
    val end: Int,
    val style: InlineStyle,
    val fromCss: Boolean = false,
    val sizeScale: Float = 1f,
)

data class InlineLinkSpan(
    val start: Int,
    val end: Int,
    val url: String,
)

data class InlineFootnoteSpan(
    val start: Int,
    val end: Int,
    val footnoteId: String,
    val label: String,
)

data class InlineBacklinkSpan(
    val start: Int,
    val end: Int,
    val targetBlockIndex: Int,
    val targetCharOffset: Int,
)

data class FootnoteDefinition(
    val id: String,
    val label: String,
    val paragraphs: List<RichText>,
    val targetBlockIndex: Int? = null,
    val targetCharOffset: Int = 0,
)

data class RichText(
    val plainText: String,
    val spans: List<InlineStyleSpan> = emptyList(),
    val links: List<InlineLinkSpan> = emptyList(),
    val footnotes: List<InlineFootnoteSpan> = emptyList(),
    val backlinks: List<InlineBacklinkSpan> = emptyList(),
) {
    val length: Int
        get() = plainText.length

    fun isBlank(): Boolean = plainText.isBlank()

    companion object {
        fun plain(text: String): RichText = RichText(text, emptyList(), emptyList())
    }
}

sealed interface DocBlock {
    data class Heading(
        val level: Int,
        val text: RichText,
        val linkUrl: String? = null,
        val publisherStyle: PublisherBlockStyle? = null,
        val quoteGroupId: Int = 0,
    ) : DocBlock

    data class Paragraph(
        val text: RichText,
        val isCaption: Boolean = false,
        val publisherStyle: PublisherBlockStyle? = null,
    ) : DocBlock

    data class Blockquote(
        val text: RichText,
        val quoteGroupId: Int = 0,
        val publisherStyle: PublisherBlockStyle? = null,
        val listDepth: Int = -1,
    ) : DocBlock

    data class ListItem(
        val prefix: String,
        val text: RichText,
        val depth: Int = 0,
        val quoteGroupId: Int = 0,
        val publisherStyle: PublisherBlockStyle? = null,
    ) : DocBlock

    data class CodeBlock(
        val code: String,
    ) : DocBlock

    data object HorizontalRule : DocBlock

    data class ArticleMeta(
        val text: RichText,
    ) : DocBlock

    data object ArticleHeaderRule : DocBlock

    data object PageBreak : DocBlock

    data class ImageBlock(
        val src: String,
        val alt: String? = null,
        val title: String? = null,
        val localPath: String? = null,
        val intrinsicWidth: Int = 0,
        val intrinsicHeight: Int = 0,
        val isAnimated: Boolean = false,
        /** Emoji/glyph image without usable alt text; laid out at ~text size instead of full width. */
        val isInlineGlyph: Boolean = false,
        val linkUrl: String? = null,
        val unavailableReason: ImageUnavailableReason = ImageUnavailableReason.NOT_CACHED,
        val publisherStyle: PublisherImageStyle? = null,
    ) : DocBlock

    /**
     * Unsplittable card for `<iframe>`/`<video>`/`<audio>` or social embeds. [url] is always a
     * canonical http(s) URL (validated by [EmbedClassifier]); [displayUrl] is a short host+path (≤ 48 chars).
     */
    data class EmbedBlock(
        val kind: EmbedKind,
        val url: String,
        val title: String?,
        val providerLabel: String,
        val displayUrl: String,
        val thumbnailSrc: String? = null,
        val thumbnailLocalPath: String? = null,
        val thumbnailWidth: Int = 0,
        val thumbnailHeight: Int = 0,
        val authorLabel: String? = null,
        val quoteBody: RichText? = null,
        val footerMeta: String? = null,
    ) : DocBlock

    data class TableBlock(
        val caption: RichText? = null,
        val rows: List<TableRow>,
        val columnCount: Int,
        val columnAlignments: List<TableColumnAlign>,
        val hasExplicitHeader: Boolean,
        val truncatedByCap: Boolean = false,
    ) : DocBlock {
        /**
         * Maps `(rowIndex, cellIndex, inCellOffset)` (where `rowIndex == -2` addresses [caption])
         * into the `0..charLength()` coordinate space used by [DocBlock.charLength] and
         * [ParsedDocument.globalCharOffset].
         */
        fun charOffsetForCell(
            rowIndex: Int,
            cellIndex: Int,
            inCellOffset: Int = 0,
        ): Int {
            val capLen = caption?.plainText?.length ?: 0
            if (rowIndex == -2) {
                return inCellOffset.coerceIn(0, capLen)
            }
            var offset = capLen
            val targetRow = rowIndex.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
            for (r in rows.indices) {
                val cells = rows[r].cells
                if (r < targetRow) {
                    for (cell in cells) {
                        offset += cell.text.plainText.length
                    }
                } else if (r == targetRow) {
                    val targetCell = cellIndex.coerceIn(0, (cells.size - 1).coerceAtLeast(0))
                    for (c in cells.indices) {
                        val cellLen = cells[c].text.plainText.length
                        if (c < targetCell) {
                            offset += cellLen
                        } else if (c == targetCell) {
                            return offset + inCellOffset.coerceIn(0, cellLen)
                        }
                    }
                }
            }
            return offset.coerceIn(0, charLength())
        }
    }
}

enum class TableColumnAlign { START, CENTER, END }

data class TableCell(
    val text: RichText,
    val isHeader: Boolean = false,
    val colSpan: Int = 1,
    val align: TableColumnAlign? = null,
    val isRowSpanPlaceholder: Boolean = false,
)

data class TableRow(
    val cells: List<TableCell>,
    val isHeaderRow: Boolean = false,
    val isFooterRow: Boolean = false,
)

enum class EmbedKind { YOUTUBE, VIMEO, TWITTER, SPOTIFY, SOCIAL, VIDEO, AUDIO, GENERIC }

enum class ImageUnavailableReason { NOT_CACHED, DOWNLOAD_FAILED, UNAVAILABLE }

enum class TextSliceRole { BODY, HEADING, META, CAPTION, BLOCKQUOTE, CODE_BLOCK }

data class ImageAltText(
    val primary: String,
    val secondary: String? = null,
)

private val IMAGE_TEXT_WHITESPACE_REGEX = Regex("\\s+")

internal fun normalizeImageTextForComparison(text: String): String =
    text.trim().replace(IMAGE_TEXT_WHITESPACE_REGEX, " ").lowercase(Locale.US)

/**
 * Resolves displayable image hover/alt text from HTML `alt` and `title` attributes,
 * prioritizing `title` (e.g., xkcd punchlines) and avoiding duplicate display when both match.
 */
fun resolveImageAltDisplay(alt: String?, title: String?): ImageAltText? {
    val cleanAlt = alt?.trim()?.takeIf { it.isNotEmpty() }
    val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanAlt == null && cleanTitle == null) return null
    if (cleanAlt != null && cleanTitle != null) {
        return if (normalizeImageTextForComparison(cleanTitle) == normalizeImageTextForComparison(cleanAlt)) {
            ImageAltText(primary = cleanTitle)
        } else {
            ImageAltText(primary = cleanTitle, secondary = cleanAlt)
        }
    }
    return ImageAltText(primary = cleanTitle ?: cleanAlt!!)
}

const val TALL_IMAGE_CHAR_SPAN = 100

fun DocBlock.charLength(): Int = when (this) {
    is DocBlock.Heading -> text.length.coerceAtLeast(1)
    is DocBlock.Paragraph -> text.length.coerceAtLeast(1)
    is DocBlock.Blockquote -> text.length.coerceAtLeast(1)
    is DocBlock.ListItem -> text.length.coerceAtLeast(1)
    is DocBlock.CodeBlock -> code.length.coerceAtLeast(1)
    DocBlock.HorizontalRule -> 1
    is DocBlock.ArticleMeta -> text.length.coerceAtLeast(1)
    DocBlock.ArticleHeaderRule -> 1
    DocBlock.PageBreak -> 0
    is DocBlock.ImageBlock -> if (
        !isInlineGlyph &&
        !isAnimated &&
        intrinsicWidth >= PageLayoutEngine.TALL_IMAGE_MIN_INTRINSIC_WIDTH_PX &&
        intrinsicHeight > 0 &&
        intrinsicHeight.toFloat() / intrinsicWidth.toFloat() >= PageLayoutEngine.TALL_IMAGE_MIN_ASPECT_RATIO
    ) {
        TALL_IMAGE_CHAR_SPAN
    } else {
        1
    }
    is DocBlock.EmbedBlock -> (quoteBody?.length ?: 1).coerceAtLeast(1)
    is DocBlock.TableBlock -> {
        val captionLen = caption?.plainText?.length ?: 0
        val cellsLen = rows.sumOf { row -> row.cells.sumOf { it.text.plainText.length } }
        maxOf(1, captionLen + cellsLen)
    }
}

data class AnchorPosition(
    val blockIndex: Int,
    val charOffset: Int,
)

data class TocEntry(
    val title: String,
    val blockIndex: Int,
    val charOffset: Int,
    val depth: Int = 0,
)

data class ParsedDocument(
    val docId: String,
    val title: String,
    val author: String?,
    val blocks: List<DocBlock>,
    val toc: List<TocEntry>,
    val totalChars: Int,
    val footnotes: Map<String, FootnoteDefinition> = emptyMap(),
) {
    val blockStartOffsets: IntArray = IntArray(blocks.size).also { offsets ->
        var running = 0
        for (i in blocks.indices) {
            offsets[i] = running
            running += blocks[i].charLength()
        }
    }

    val contentStamp: Int by lazy { computeContentStamp(this) }

    fun globalCharOffset(blockIndex: Int, localCharOffset: Int = 0): Int {
        if (blocks.isEmpty()) return 0
        val clampedIdx = blockIndex.coerceIn(0, blocks.lastIndex)
        val blockLen = blocks[clampedIdx].charLength()
        return (blockStartOffsets[clampedIdx] + localCharOffset.coerceIn(0, blockLen))
            .coerceIn(0, totalChars)
    }

    fun findBlockAndLocalOffset(globalCharOffset: Int): AnchorPosition {
        if (blocks.isEmpty()) return AnchorPosition(0, 0)
        val clamped = globalCharOffset.coerceIn(0, totalChars)
        var lo = 0
        var hi = blocks.lastIndex
        var idx = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (blockStartOffsets[mid] <= clamped) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        while (idx > 0 && blocks[idx].charLength() == 0) {
            idx--
        }
        val local = (clamped - blockStartOffsets[idx]).coerceIn(0, blocks[idx].charLength())
        return AnchorPosition(idx, local)
    }

    /**
     * Prepends a title + metadata + divider header for articles while deduplicating a matching
     * leading H1/H2 heading and shifting [toc] and footnote block indices to stay aligned.
     */
    fun withArticleHeader(
        title: String,
        metaLine: String?,
        titleUrl: String? = null,
    ): ParsedDocument {
        val cleanTitle = title.trim()
        val cleanMeta = metaLine?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanTitle.isEmpty() && cleanMeta == null) return this
        val validTitleUrl = resolveExternalHttpUrl(titleUrl)

        val normalizeHeading: (String) -> String = { raw ->
            raw.lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()
        }
        val leadingHeading = blocks.firstOrNull() as? DocBlock.Heading
        val dropLeadingHeading = cleanTitle.isNotEmpty() &&
            leadingHeading != null &&
            leadingHeading.quoteGroupId == 0 &&
            leadingHeading.level <= 2 &&
            normalizeHeading(leadingHeading.text.plainText) == normalizeHeading(cleanTitle)
        val resolvedTitleUrl = validTitleUrl ?: if (dropLeadingHeading) {
            resolveExternalHttpUrl(leadingHeading!!.linkUrl ?: leadingHeading.text.links.firstOrNull()?.url)
        } else {
            null
        }

        val delta = if (dropLeadingHeading) {
            val headerCount = (if (cleanTitle.isNotEmpty()) 1 else 0) +
                (if (cleanMeta != null) 1 else 0) + 1
            headerCount - 1
        } else {
            (if (cleanTitle.isNotEmpty()) 1 else 0) +
                (if (cleanMeta != null) 1 else 0) + 1
        }
        val rawBodyBlocks = if (dropLeadingHeading) blocks.drop(1) else blocks
        val bodyBlocks = if (delta == 0) {
            rawBodyBlocks
        } else {
            rawBodyBlocks.map { it.shiftBacklinkBlockIndices(delta) }
        }
        val headerBlocks = buildList {
            if (cleanTitle.isNotEmpty()) {
                add(DocBlock.Heading(level = 1, text = RichText.plain(cleanTitle), linkUrl = resolvedTitleUrl))
            }
            if (cleanMeta != null) {
                add(DocBlock.ArticleMeta(RichText.plain(cleanMeta)))
            }
            add(DocBlock.ArticleHeaderRule)
        }

        val shiftedToc = if (dropLeadingHeading) {
            toc.map { entry ->
                if (entry.blockIndex == 0) {
                    entry.copy(title = cleanTitle, blockIndex = 0, charOffset = 0)
                } else {
                    entry.copy(blockIndex = (entry.blockIndex + delta).coerceAtLeast(0))
                }
            }
        } else {
            toc.map { entry -> entry.copy(blockIndex = (entry.blockIndex + delta).coerceAtLeast(0)) }
        }

        val shiftedFootnotes = if (footnotes.isEmpty() || delta == 0) {
            footnotes
        } else {
            footnotes.mapValues { (_, def) ->
                val shiftedTarget = def.targetBlockIndex?.let { idx -> (idx + delta).coerceAtLeast(0) }
                if (shiftedTarget == def.targetBlockIndex) {
                    def
                } else {
                    def.copy(targetBlockIndex = shiftedTarget)
                }
            }
        }

        return create(
            docId = docId,
            title = this.title,
            author = author,
            blocks = headerBlocks + bodyBlocks,
            toc = shiftedToc,
            footnotes = shiftedFootnotes,
        )
    }

    companion object {
        fun create(
            docId: String,
            title: String,
            author: String?,
            blocks: List<DocBlock>,
            toc: List<TocEntry> = emptyList(),
            footnotes: Map<String, FootnoteDefinition> = emptyMap(),
        ): ParsedDocument {
            val sumChars = blocks.sumOf { it.charLength() }.coerceAtLeast(1)
            return ParsedDocument(
                docId = docId,
                title = title,
                author = author,
                blocks = blocks,
                toc = toc,
                totalChars = sumChars,
                footnotes = footnotes,
            )
        }
    }
}

private fun RichText.shiftBacklinkBlockIndices(delta: Int): RichText {
    if (backlinks.isEmpty() || delta == 0) return this
    return copy(
        backlinks = backlinks.map { bl ->
            bl.copy(targetBlockIndex = (bl.targetBlockIndex + delta).coerceAtLeast(0))
        },
    )
}

private fun DocBlock.shiftBacklinkBlockIndices(delta: Int): DocBlock = when (this) {
    is DocBlock.Heading -> if (text.backlinks.isEmpty()) this else copy(text = text.shiftBacklinkBlockIndices(delta))
    is DocBlock.Paragraph -> if (text.backlinks.isEmpty()) this else copy(text = text.shiftBacklinkBlockIndices(delta))
    is DocBlock.Blockquote -> if (text.backlinks.isEmpty()) this else copy(text = text.shiftBacklinkBlockIndices(delta))
    is DocBlock.ListItem -> if (text.backlinks.isEmpty()) this else copy(text = text.shiftBacklinkBlockIndices(delta))
    is DocBlock.ArticleMeta -> if (text.backlinks.isEmpty()) this else copy(text = text.shiftBacklinkBlockIndices(delta))
    is DocBlock.CodeBlock,
    DocBlock.HorizontalRule,
    DocBlock.ArticleHeaderRule,
    DocBlock.PageBreak,
    is DocBlock.ImageBlock,
    is DocBlock.EmbedBlock,
    -> this
    is DocBlock.TableBlock -> {
        val shiftedCaption = caption?.let {
            if (it.backlinks.isEmpty()) it else it.shiftBacklinkBlockIndices(delta)
        }
        var anyCellChanged = false
        val shiftedRows = rows.map { row ->
            var rowChanged = false
            val newCells = row.cells.map { cell ->
                if (cell.text.backlinks.isEmpty()) {
                    cell
                } else {
                    rowChanged = true
                    anyCellChanged = true
                    cell.copy(text = cell.text.shiftBacklinkBlockIndices(delta))
                }
            }
            if (rowChanged) row.copy(cells = newCells) else row
        }
        if (shiftedCaption === caption && !anyCellChanged) {
            this
        } else {
            copy(caption = shiftedCaption, rows = shiftedRows)
        }
    }
}
