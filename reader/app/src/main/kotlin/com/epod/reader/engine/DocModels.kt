package com.epod.reader.engine

import java.net.URI
import java.util.Locale

private const val MAX_EXTERNAL_HTTP_URL_CHARS = 2048

/**
 * Validates and resolves [rawHref] (optionally against [baseUrl]) to an ASCII `http`/`https` URL.
 * Rejects blank inputs, `#...` fragment-only links, unsafe schemes (`javascript:`, `data:`, etc.),
 * control characters, missing hosts, and URLs exceeding 2048 characters.
 */
fun resolveExternalHttpUrl(rawHref: String?, baseUrl: String? = null): String? {
    val trimmed = rawHref?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.length > MAX_EXTERNAL_HTTP_URL_CHARS) {
        return null
    }
    if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) {
        return null
    }

    val candidate = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    val parsed = runCatching { URI(candidate) }.getOrNull() ?: return null

    val resolved = if (parsed.scheme != null) {
        parsed
    } else {
        val base = parseValidHttpBaseUri(baseUrl) ?: return null
        runCatching { base.resolve(parsed) }.getOrNull() ?: return null
    }

    val scheme = resolved.scheme?.lowercase(Locale.US) ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (resolved.host.isNullOrBlank()) return null

    val ascii = runCatching { resolved.toASCIIString() }.getOrNull() ?: return null
    return ascii.takeIf { it.length <= MAX_EXTERNAL_HTTP_URL_CHARS }
}

private fun parseValidHttpBaseUri(baseUrl: String?): URI? {
    val trimmed = baseUrl?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > MAX_EXTERNAL_HTTP_URL_CHARS) return null
    if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    return if (uri.rawPath.isNullOrEmpty()) {
        runCatching {
            URI(uri.scheme, uri.rawUserInfo, uri.host, uri.port, "/", uri.rawQuery, null)
        }.getOrDefault(uri)
    } else {
        uri
    }
}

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
    ) : DocBlock

    data class Paragraph(
        val text: RichText,
        val isCaption: Boolean = false,
    ) : DocBlock

    data class Blockquote(
        val text: RichText,
        val quoteGroupId: Int = 0,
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
    is DocBlock.ArticleMeta -> text.length.coerceAtLeast(1)
    DocBlock.ArticleHeaderRule -> 1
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
        val firstBlock = blocks.firstOrNull()
        val dropLeadingHeading = cleanTitle.isNotEmpty() &&
            firstBlock is DocBlock.Heading &&
            firstBlock.level <= 2 &&
            normalizeHeading(firstBlock.text.plainText) == normalizeHeading(cleanTitle)

        val bodyBlocks = if (dropLeadingHeading) blocks.drop(1) else blocks
        val headerBlocks = buildList {
            if (cleanTitle.isNotEmpty()) {
                add(DocBlock.Heading(level = 1, text = RichText.plain(cleanTitle), linkUrl = validTitleUrl))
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
