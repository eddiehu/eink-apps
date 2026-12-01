package com.epod.reader.engine

import com.epod.reader.backends.common.resolveExternalHttpUrl
import java.util.Locale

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

data class RichText(
    val plainText: String,
    val spans: List<InlineStyleSpan> = emptyList(),
    val links: List<InlineLinkSpan> = emptyList(),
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
    ) : DocBlock

    data class ListItem(
        val prefix: String,
        val text: RichText,
        val depth: Int = 0,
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
        val localPath: String? = null,
        val intrinsicWidth: Int = 0,
        val intrinsicHeight: Int = 0,
        val isAnimated: Boolean = false,
        /** Emoji/glyph image without usable alt text; laid out at ~text size instead of full width. */
        val isInlineGlyph: Boolean = false,
        val linkUrl: String? = null,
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
}

enum class EmbedKind { YOUTUBE, VIMEO, TWITTER, SPOTIFY, SOCIAL, VIDEO, AUDIO, GENERIC }

enum class TextSliceRole { BODY, HEADING, META, CAPTION, BLOCKQUOTE, CODE_BLOCK }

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
    is DocBlock.ImageBlock -> 1
    is DocBlock.EmbedBlock -> (quoteBody?.length ?: 1).coerceAtLeast(1)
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
) {
    val blockStartOffsets: IntArray = IntArray(blocks.size).also { offsets ->
        var running = 0
        for (i in blocks.indices) {
            offsets[i] = running
            running += blocks[i].charLength()
        }
    }

    fun globalCharOffset(blockIndex: Int, localCharOffset: Int = 0): Int {
        if (blocks.isEmpty()) return 0
        val clampedIdx = blockIndex.coerceIn(0, blocks.lastIndex)
        val blockLen = blocks[clampedIdx].charLength()
        return (blockStartOffsets[clampedIdx] + localCharOffset.coerceIn(0, blockLen))
            .coerceIn(0, totalChars)
    }

    /**
     * Prepends a title + metadata + divider header for articles while deduplicating a matching
     * leading H1/H2 heading and shifting [toc] block indices to stay aligned.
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
            leadingHeading.level <= 2 &&
            normalizeHeading(leadingHeading.text.plainText) == normalizeHeading(cleanTitle)
        val resolvedTitleUrl = validTitleUrl ?: if (dropLeadingHeading) {
            resolveExternalHttpUrl(leadingHeading!!.linkUrl ?: leadingHeading.text.links.firstOrNull()?.url)
        } else {
            null
        }

        val bodyBlocks = if (dropLeadingHeading) blocks.drop(1) else blocks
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
            val delta = headerBlocks.size - 1
            toc.map { entry ->
                if (entry.blockIndex == 0) {
                    entry.copy(title = cleanTitle, blockIndex = 0, charOffset = 0)
                } else {
                    entry.copy(blockIndex = entry.blockIndex + delta)
                }
            }
        } else {
            val delta = headerBlocks.size
            toc.map { entry -> entry.copy(blockIndex = entry.blockIndex + delta) }
        }

        return create(
            docId = docId,
            title = this.title,
            author = author,
            blocks = headerBlocks + bodyBlocks,
            toc = shiftedToc,
        )
    }

    companion object {
        fun create(
            docId: String,
            title: String,
            author: String?,
            blocks: List<DocBlock>,
            toc: List<TocEntry> = emptyList(),
        ): ParsedDocument {
            val sumChars = blocks.sumOf { it.charLength() }.coerceAtLeast(1)
            return ParsedDocument(
                docId = docId,
                title = title,
                author = author,
                blocks = blocks,
                toc = toc,
                totalChars = sumChars,
            )
        }
    }
}
