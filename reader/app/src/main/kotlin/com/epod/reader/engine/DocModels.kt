package com.epod.reader.engine

enum class InlineStyle {
    BOLD,
    ITALIC,
    CODE,
    UNDERLINE,
}

data class InlineStyleSpan(
    val start: Int,
    val end: Int,
    val style: InlineStyle,
)

data class RichText(
    val plainText: String,
    val spans: List<InlineStyleSpan> = emptyList(),
) {
    val length: Int
        get() = plainText.length

    fun isBlank(): Boolean = plainText.isBlank()

    companion object {
        fun plain(text: String): RichText = RichText(text, emptyList())
    }
}

sealed interface DocBlock {
    data class Heading(
        val level: Int,
        val text: RichText,
    ) : DocBlock

    data class Paragraph(
        val text: RichText,
        val isCaption: Boolean = false,
    ) : DocBlock

    data class Blockquote(
        val text: RichText,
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

    data object PageBreak : DocBlock

    data class ImageBlock(
        val src: String,
        val alt: String? = null,
        val localPath: String? = null,
        val intrinsicWidth: Int = 0,
        val intrinsicHeight: Int = 0,
        val isAnimated: Boolean = false,
    ) : DocBlock

    /**
     * Unsplittable card for `<iframe>`/`<video>`/`<audio>` embeds. [url] is always a canonical
     * http(s) URL (validated by [EmbedClassifier]); [displayUrl] is a short host+path (≤ 48 chars).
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
    ) : DocBlock
}

enum class EmbedKind { YOUTUBE, VIMEO, TWITTER, SPOTIFY, VIDEO, AUDIO, GENERIC }

fun DocBlock.charLength(): Int = when (this) {
    is DocBlock.Heading -> text.length.coerceAtLeast(1)
    is DocBlock.Paragraph -> text.length.coerceAtLeast(1)
    is DocBlock.Blockquote -> text.length.coerceAtLeast(1)
    is DocBlock.ListItem -> text.length.coerceAtLeast(1)
    is DocBlock.CodeBlock -> code.length.coerceAtLeast(1)
    DocBlock.HorizontalRule -> 1
    DocBlock.PageBreak -> 0
    is DocBlock.ImageBlock -> 1
    is DocBlock.EmbedBlock -> 1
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
