package com.epod.reader.engine

import java.net.URI
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val MAX_EXTERNAL_HTTP_URL_CHARS = 2048
private val SCHEME_PREFIX_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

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
    if (hasEmptyHttpAuthority(candidate)) {
        return null
    }

    val uriParsed = runCatching { URI(candidate) }.getOrNull()
    if (uriParsed != null) {
        val resolved = if (uriParsed.scheme != null) {
            uriParsed
        } else {
            val base = parseValidHttpBaseUri(baseUrl)
            if (base != null) {
                runCatching { base.resolve(uriParsed) }.getOrNull() ?: return null
            } else {
                val baseHttp = parseValidHttpBaseHttpUrl(baseUrl) ?: return null
                val resolvedHttp = baseHttp.resolve(candidate) ?: return null
                if (resolvedHttp.scheme != "http" && resolvedHttp.scheme != "https") return null
                if (resolvedHttp.host.isBlank()) return null
                val finalUrl = resolvedHttp.toString()
                return finalUrl.takeIf { it.length <= MAX_EXTERNAL_HTTP_URL_CHARS }
            }
        }
        val scheme = resolved.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (resolved.host.isNullOrBlank()) return null
        if (resolved.port != -1 && resolved.port !in 1..65535) return null

        val ascii = runCatching { resolved.toASCIIString() }.getOrNull() ?: return null
        if (ascii.toHttpUrlOrNull()?.host.isNullOrBlank()) return null
        return ascii.takeIf { it.length <= MAX_EXTERNAL_HTTP_URL_CHARS }
    }

    // Fallback to OkHttp's WHATWG HttpUrl parser for valid real-world URLs containing
    // unencoded spaces, brackets, pipes, carets, or bare '%' that java.net.URI rejects.
    val hasExplicitScheme = SCHEME_PREFIX_REGEX.containsMatchIn(candidate)
    val resolvedHttpUrl = if (hasExplicitScheme) {
        if (!candidate.startsWith("http://", ignoreCase = true) &&
            !candidate.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        candidate.toHttpUrlOrNull()
    } else {
        val baseHttp = parseValidHttpBaseHttpUrl(baseUrl) ?: return null
        baseHttp.resolve(candidate)
    } ?: return null

    if (resolvedHttpUrl.scheme != "http" && resolvedHttpUrl.scheme != "https") return null
    if (resolvedHttpUrl.host.isBlank()) return null
    val finalUrl = resolvedHttpUrl.toString()
    return finalUrl.takeIf { it.length <= MAX_EXTERNAL_HTTP_URL_CHARS }
}

private fun hasEmptyHttpAuthority(raw: String): Boolean =
    raw.startsWith("///") ||
        raw.startsWith("http:///", ignoreCase = true) ||
        raw.startsWith("https:///", ignoreCase = true) ||
        raw.equals("http://", ignoreCase = true) ||
        raw.equals("https://", ignoreCase = true)

private fun parseValidHttpBaseUri(baseUrl: String?): URI? {
    val trimmed = baseUrl?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > MAX_EXTERNAL_HTTP_URL_CHARS) return null
    if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) return null
    if (hasEmptyHttpAuthority(trimmed)) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    if (uri.port != -1 && uri.port !in 1..65535) return null
    return if (uri.rawPath.isNullOrEmpty()) {
        runCatching {
            URI(uri.scheme, uri.rawUserInfo, uri.host, uri.port, "/", uri.rawQuery, null)
        }.getOrDefault(uri)
    } else {
        uri
    }
}

private fun parseValidHttpBaseHttpUrl(baseUrl: String?): HttpUrl? {
    val trimmed = baseUrl?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > MAX_EXTERNAL_HTTP_URL_CHARS) return null
    if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) return null
    if (hasEmptyHttpAuthority(trimmed)) return null
    if (!trimmed.startsWith("http://", ignoreCase = true) &&
        !trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return null
    }
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    if (parsed.scheme != "http" && parsed.scheme != "https") return null
    if (parsed.host.isBlank()) return null
    return parsed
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
