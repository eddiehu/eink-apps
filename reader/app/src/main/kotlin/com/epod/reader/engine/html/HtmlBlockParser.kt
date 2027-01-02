package com.epod.reader.engine.html

import com.epod.common.HtmlEntities
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_BODY_CHARS
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_PARAGRAPHS_HARD
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.buildSocialEmbedFromCapture
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.buildSubstackTweetBody
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.classifySubstackYoutubeWrapper
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.classifyYoutubeWrapperDiv
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.decodeEmbedAttr
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.detectSocialBlockquote
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.isSocialAvatarOrIconImage
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.joinRichTextParagraphs
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.parseSubstackTweetWrapper
import com.epod.reader.engine.html.HtmlSocialAndMediaEmbedParser.splitClassTokens
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.epod.reader.engine.epub.EpubCssStylesheet
import com.epod.reader.engine.epub.EpubParser
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.TocEntry

data class ResolvedImageAsset(
    val resolvedSrc: String? = null,
    val localPath: String? = null,
    val intrinsicWidth: Int = 0,
    val intrinsicHeight: Int = 0,
    val isAnimated: Boolean = false,
    val unavailableReason: ImageUnavailableReason = ImageUnavailableReason.NOT_CACHED,
)

data class HtmlParseResult(
    val blocks: List<DocBlock>,
    val anchors: Map<String, AnchorPosition>,
    val headingsToc: List<TocEntry>,
    internal val internalLinks: List<RawInternalLink> = emptyList(),
    internal val anchorScopes: Map<String, AnchorBlockScope> = emptyMap(),
    internal val asideFootnotes: Map<String, CapturedAsideFootnote> = emptyMap(),
    internal val footnoteContainerBlockIndices: Set<Int> = emptySet(),
)

object HtmlBlockParser {

    internal const val MAX_OPEN_INLINE_STACK_DEPTH = 32
    internal const val MAX_SPANS_PER_BLOCK = 4_096
    internal const val MAX_AUX_TAG_STACK_DEPTH = 128

    fun parseDocument(
        docId: String,
        title: String,
        author: String?,
        html: String,
        baseUrl: String? = null,
        cssStylesheet: EpubCssStylesheet? = null,
        imageResolver: ((String) -> ResolvedImageAsset?)? = null,
    ): ParsedDocument {
        val result = parseBlocks(
            html = html,
            baseUrl = baseUrl,
            cssStylesheet = cssStylesheet,
            imageResolver = imageResolver,
        )
        val resolvedFootnotes = HtmlFootnoteExtractor.resolveArticleFootnotes(result)
        return ParsedDocument.create(
            docId = docId,
            title = title,
            author = author,
            blocks = resolvedFootnotes.blocks,
            toc = result.headingsToc,
            footnotes = resolvedFootnotes.footnotes,
        )
    }

    fun parseBlocks(
        html: String,
        baseUrl: String? = null,
        cssStylesheet: EpubCssStylesheet? = null,
        chapterZipPath: String? = null,
        imageResolver: ((String) -> ResolvedImageAsset?)? = null,
    ): HtmlParseResult {
        if (html.isBlank()) {
            return HtmlParseResult(emptyList(), emptyMap(), emptyList())
        }

        return HtmlBlockParseSession(
            html = html,
            baseUrl = baseUrl,
            cssStylesheet = cssStylesheet,
            chapterZipPath = chapterZipPath,
            imageResolver = imageResolver,
        ).parse()
    }

    /**
     * True when an `<img>` is an inline glyph (emoji, ™/® marks, smileys) rather than an in-flow
     * figure: emoji class tokens, known emoji CDNs, `height: 1em`-style sizing, or tiny (≤32px)
     * declared dimensions while inside a running text paragraph.
     */
    internal fun isInlineGlyphImage(
        attrs: Map<String, String>,
        src: String,
        attrW: Int,
        attrH: Int,
        inTextRun: Boolean,
    ): Boolean {
        if (attrW > MAX_INLINE_GLYPH_DECLARED_PX || attrH > MAX_INLINE_GLYPH_DECLARED_PX) return false
        val classTokens = attrs["class"].orEmpty().lowercase(Locale.US).split(' ', '\t', '\n').filter { it.isNotEmpty() }
        if (classTokens.any { token -> INLINE_GLYPH_CLASS_MARKERS.any { token.contains(it) } }) return true
        val lowerSrc = src.lowercase(Locale.US)
        if (INLINE_GLYPH_SRC_MARKERS.any { lowerSrc.contains(it) }) return true
        val style = attrs["style"].orEmpty().lowercase(Locale.US).replace(" ", "")
        if (style.contains("height:1em") || style.contains("width:1em")) return true
        return inTextRun && attrW in 1..MAX_INLINE_GLYPH_PX && attrH in 1..MAX_INLINE_GLYPH_PX
    }

    internal fun isHiddenOrTrackingPixelImage(
        attrs: Map<String, String>,
        attrW: Int,
        attrH: Int,
        altText: String?,
    ): Boolean {
        if (attrW in 1..2 && attrH in 1..2) return true
        if ((attrW == 1 || attrH == 1) && altText.isNullOrBlank()) return true
        val rawStyle = attrs["style"]?.takeIf { it.isNotBlank() } ?: return false
        val compact = buildString(rawStyle.length) {
            for (ch in rawStyle) {
                if (!ch.isWhitespace()) append(ch.lowercaseChar())
            }
        }
        return compact.contains("display:none") || compact.contains("visibility:hidden")
    }

    internal fun extractBestImageUrl(attrs: Map<String, String>): String? {
        decodeUsableAttr(attrs["src"])?.let { return it }
        decodeUsableAttr(attrs["data-src"])?.let { return it }
        decodeUsableAttr(attrs["data-lazy-src"])?.let { return it }
        decodeUsableAttr(attrs["data-original"])?.let { return it }
        selectBestSrcsetUrl(attrs["srcset"])?.let { return it }
        selectBestSrcsetUrl(attrs["data-srcset"])?.let { return it }
        decodeUsableAttr(attrs["href"])?.let { return it }
        decodeUsableAttr(attrs["xlink:href"])?.let { return it }
        return null
    }

    internal fun decodedTitleAttr(attrs: Map<String, String>): String? =
        (attrs["title"] ?: attrs["aria-label"])?.let(HtmlEntities::decode)

    internal fun decodeUsableAttr(rawValue: String?): String? {
        if (rawValue.isNullOrBlank()) return null
        val start = rawValue.indexOfFirst { !it.isWhitespace() }
        if (start < 0) return null
        if (rawValue.regionMatches(start, "data:", 0, 5, ignoreCase = true)) return null
        val decoded = HtmlEntities.decode(rawValue).trim()
        return decoded.takeIf(::isUsableImageCandidate)
    }

    private fun isUsableImageCandidate(url: String): Boolean {
        if (url.isBlank()) return false
        if (url.equals("about:blank", ignoreCase = true)) return false
        if (url.startsWith("data:", ignoreCase = true)) return false
        return true
    }

    internal fun selectBestSrcsetUrl(rawSrcset: String?): String? {
        if (rawSrcset.isNullOrBlank()) return null
        val decoded = HtmlEntities.decode(rawSrcset)
        val len = decoded.length
        var i = 0
        var smallestAdequateWidthUrl: String? = null
        var smallestAdequateWidth = Int.MAX_VALUE
        var largestSubTargetWidthUrl: String? = null
        var largestSubTargetWidth = -1
        var bestDensityUrl: String? = null
        var bestDensity = -1f
        var lastFallbackUrl: String? = null

        while (i < len) {
            while (i < len && (decoded[i].isWhitespace() || decoded[i] == ',')) {
                i++
            }
            if (i >= len) break

            val urlStart = i
            while (i < len && !decoded[i].isWhitespace()) {
                i++
            }
            var rawUrl = decoded.substring(urlStart, i)
            var endedAtTrailingComma = false
            while (rawUrl.endsWith(",")) {
                rawUrl = rawUrl.substring(0, rawUrl.length - 1)
                endedAtTrailingComma = true
            }

            var widthDesc = -1
            var densityDesc = -1f
            if (!endedAtTrailingComma) {
                while (i < len && decoded[i].isWhitespace()) {
                    i++
                }
                val descStart = i
                var parenDepth = 0
                while (i < len) {
                    val ch = decoded[i]
                    if (ch == '(') {
                        parenDepth++
                    } else if (ch == ')' && parenDepth > 0) {
                        parenDepth--
                    } else if (ch == ',' && parenDepth == 0) {
                        i++
                        break
                    }
                    i++
                }
                val descRaw = decoded.substring(descStart, i).trimEnd(',').trim()
                if (descRaw.isNotEmpty()) {
                    for (tok in descRaw.split(' ', '\t', '\r', '\n')) {
                        val cleanTok = tok.trim().lowercase()
                        if (cleanTok.endsWith("w") && cleanTok.length > 1) {
                            val w = cleanTok.substring(0, cleanTok.length - 1).toIntOrNull()
                            if (w != null && w > 0) widthDesc = w
                        } else if (cleanTok.endsWith("x") && cleanTok.length > 1) {
                            val d = cleanTok.substring(0, cleanTok.length - 1).toFloatOrNull()
                            if (d != null && d.isFinite() && d > 0f) densityDesc = d
                        }
                    }
                }
            }

            val candidate = rawUrl.trim()
            if (isUsableImageCandidate(candidate)) {
                lastFallbackUrl = candidate
                if (widthDesc >= TARGET_SRCSET_MIN_WIDTH_PX) {
                    if (widthDesc < smallestAdequateWidth) {
                        smallestAdequateWidth = widthDesc
                        smallestAdequateWidthUrl = candidate
                    }
                } else if (widthDesc > 0) {
                    if (widthDesc >= largestSubTargetWidth) {
                        largestSubTargetWidth = widthDesc
                        largestSubTargetWidthUrl = candidate
                    }
                } else if (densityDesc > 0f && densityDesc >= bestDensity) {
                    bestDensity = densityDesc
                    bestDensityUrl = candidate
                }
            }
        }

        return smallestAdequateWidthUrl
            ?: largestSubTargetWidthUrl
            ?: bestDensityUrl
            ?: lastFallbackUrl
    }

    internal fun hasCaptionClassToken(classAttr: String?): Boolean {
        if (classAttr.isNullOrBlank()) return false
        var start = -1
        for (i in 0..classAttr.length) {
            val isSep = (i == classAttr.length) || classAttr[i].isWhitespace()
            if (isSep) {
                if (start >= 0) {
                    val token = classAttr.substring(start, i).lowercase()
                    if (token in CAPTION_CLASS_TOKENS) return true
                    start = -1
                }
            } else if (start < 0) {
                start = i
            }
        }
        return false
    }

    internal fun classifyHref(
        decodedHref: String?,
        baseHttpUrl: HttpUrl?,
        baseUrl: String?,
        chapterZipPath: String?,
        chapterDir: String,
    ): ClassifiedHref? {
        val trimmed = decodedHref?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.any { it.code <= 0x1F || it.code == 0x7F }) return null
        if (trimmed.startsWith('#')) {
            val frag = trimmed.substring(1).trim()
            if (frag.isEmpty()) return null
            val targetKey = if (chapterZipPath != null) "$chapterZipPath#$frag" else frag
            return ClassifiedHref.Internal(targetKey = targetKey, fallbackExternalUrl = null)
        }
        val hashIdx = trimmed.indexOf('#')
        if (hashIdx > 0) {
            val rawBase = trimmed.substring(0, hashIdx)
            val frag = trimmed.substring(hashIdx + 1).trim()
            if (frag.isNotEmpty()) {
                if (chapterZipPath != null &&
                    !SCHEME_PREFIX_REGEX.containsMatchIn(rawBase) &&
                    !rawBase.startsWith("//")
                ) {
                    val cleanPath = rawBase.substringBefore('?')
                    val resolvedZip = if (cleanPath.isEmpty()) {
                        chapterZipPath
                    } else {
                        EpubParser.resolveRelativeZipPath(
                            chapterDir,
                            EpubParser.decodeUrlComponent(cleanPath),
                        )
                    }
                    if (resolvedZip.isNotEmpty()) {
                        return ClassifiedHref.Internal(
                            targetKey = "$resolvedZip#$frag",
                            fallbackExternalUrl = null,
                        )
                    }
                } else if (chapterZipPath == null) {
                    val resolvedFull = resolveExternalHttpUrl(trimmed, baseUrl)
                    val parsedFull = resolvedFull?.toHttpUrlOrNull()
                    if (resolvedFull != null) {
                        if (baseHttpUrl != null && parsedFull != null && isSameDocumentHttpUrl(parsedFull, baseHttpUrl)) {
                            return ClassifiedHref.Internal(
                                targetKey = frag,
                                fallbackExternalUrl = resolvedFull,
                                isCrossOriginFootnoteCandidate = false,
                            )
                        }
                        if (HtmlFootnoteExtractor.isStrictCrossOriginFootnoteFragment(frag)) {
                            return ClassifiedHref.Internal(
                                targetKey = frag,
                                fallbackExternalUrl = resolvedFull,
                                isCrossOriginFootnoteCandidate = true,
                            )
                        }
                    }
                }
            }
        }
        return resolveExternalHttpUrl(trimmed, baseUrl)?.let { ClassifiedHref.External(it) }
    }

    private fun isSameDocumentHttpUrl(candidate: HttpUrl, base: HttpUrl): Boolean {
        if (!candidate.host.equals(base.host, ignoreCase = true)) return false
        if (candidate.port != base.port) return false
        return candidate.encodedPath.trimEnd('/') == base.encodedPath.trimEnd('/')
    }

    internal fun Char.isTrimWhitespace(): Boolean =
        this == ' ' || this == '\t' || this == '\r' || this == '\n' || this == '\u000C'

    internal enum class ActiveBlockKind {
        PARAGRAPH,
        HEADING,
        LIST_ITEM,
    }

    internal data class OpenLinkSpan(
        val url: String?,
        val start: Int,
    )

    internal sealed interface ClassifiedHref {
        data class External(val url: String) : ClassifiedHref
        data class Internal(
            val targetKey: String,
            val fallbackExternalUrl: String? = null,
            val isCrossOriginFootnoteCandidate: Boolean = false,
        ) : ClassifiedHref
    }

    internal data class OpenInternalLinkSpan(
        val start: Int,
        val targetKey: String,
        val fallbackExternalUrl: String? = null,
        val isExplicitNoteref: Boolean = false,
        val isExplicitBacklink: Boolean = false,
        val inSup: Boolean = false,
        val sourceAnchorId: String? = null,
        val sawSupInside: Boolean = false,
        val isCrossOriginFootnoteCandidate: Boolean = false,
    ) {
        fun toPending(endPos: Int): PendingInternalLink = PendingInternalLink(
            start = start,
            end = endPos,
            targetKey = targetKey,
            fallbackExternalUrl = fallbackExternalUrl,
            isExplicitNoteref = isExplicitNoteref,
            isExplicitBacklink = isExplicitBacklink,
            inSup = inSup || sawSupInside,
            sourceAnchorId = sourceAnchorId,
            isCrossOriginFootnoteCandidate = isCrossOriginFootnoteCandidate,
        )
    }

    internal data class PendingInternalLink(
        val start: Int,
        val end: Int,
        val targetKey: String,
        val fallbackExternalUrl: String? = null,
        val isExplicitNoteref: Boolean = false,
        val isExplicitBacklink: Boolean = false,
        val inSup: Boolean = false,
        val sourceAnchorId: String? = null,
        val isCrossOriginFootnoteCandidate: Boolean = false,
    ) {
        fun toRawInternalLink(blockIndex: Int): RawInternalLink = RawInternalLink(
            blockIndex = blockIndex,
            start = start,
            end = end,
            targetKey = targetKey,
            fallbackExternalUrl = fallbackExternalUrl,
            isExplicitNoteref = isExplicitNoteref,
            isExplicitBacklink = isExplicitBacklink,
            inSup = inSup,
            sourceAnchorId = sourceAnchorId,
            isCrossOriginFootnoteCandidate = isCrossOriginFootnoteCandidate,
        )
    }

    internal data class OpenAnchorScope(
        val id: String,
        val tag: String,
        val startBlockIndex: Int,
        val isExplicitFootnote: Boolean,
        val insideFootnotesContainer: Boolean,
    )

    internal class AsideCaptureState(
        val rootId: String?,
        val isExplicitFootnote: Boolean,
        var depth: Int = 1,
        val footnoteContainerStack: ArrayList<Pair<String, Boolean>> = ArrayList(),
        val blocks: ArrayList<DocBlock> = ArrayList(),
        val anchors: LinkedHashMap<String, AnchorPosition> = LinkedHashMap(),
        val openAnchorScopes: ArrayList<OpenAnchorScope> = ArrayList(),
        val anchorScopes: LinkedHashMap<String, AnchorBlockScope> = LinkedHashMap(),
        val internalLinks: ArrayList<RawInternalLink> = ArrayList(),
    )

    internal class ListContext(
        val ordered: Boolean,
        var nextIndex: Int = 0,
        val openedAtBlockquoteDepth: Int = 0,
    ) {
        var currentPrefix: String = "•"
        var prefixConsumed: Boolean = false

        fun advanceItem() {
            nextIndex++
            currentPrefix = if (ordered) "$nextIndex." else "•"
            prefixConsumed = false
        }

        fun copyState(): ListContext = ListContext(
            ordered = ordered,
            nextIndex = nextIndex,
            openedAtBlockquoteDepth = openedAtBlockquoteDepth,
        ).also {
            it.currentPrefix = currentPrefix
            it.prefixConsumed = prefixConsumed
        }
    }

    internal class PendingMedia(
        val tag: String,
        val title: String?,
        var emitted: Boolean,
    )

    internal class WpEmbedWrapper(
        var divDepth: Int,
        val startBlockIndex: Int,
        val startTocSize: Int,
    )

    internal val SCHEME_PREFIX_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private const val TARGET_SRCSET_MIN_WIDTH_PX = 720
    private const val MAX_INLINE_GLYPH_PX = 32
    private const val MAX_INLINE_GLYPH_DECLARED_PX = 96
    internal const val MAX_INLINE_GLYPH_ALT_CHARS = 8
    private val INLINE_GLYPH_CLASS_MARKERS = listOf("emoji", "smiley", "emoticon")
    private val INLINE_GLYPH_SRC_MARKERS = listOf(
        "s.w.org/images/core/emoji",
        "twemoji",
        "/emoji/",
        "emojicdn",
        "notoemoji",
        "twimg.com/emoji",
    )

    internal const val SMALL_TAG_SIZE_SCALE = 0.82f

    internal val STANDALONE_WRAPPER_EMBED_KINDS = setOf(
        EmbedKind.YOUTUBE,
        EmbedKind.VIMEO,
        EmbedKind.TWITTER,
        EmbedKind.SPOTIFY,
    )

    internal val IGNORED_SUBTREE_TAGS = setOf(
        "script", "style", "head", "svg", "noscript", "nav", "footer",
    )

    internal val IGNORED_OR_EMBED_CONTAINER_TAGS = IGNORED_SUBTREE_TAGS + setOf(
        "aside", "iframe", "lite-youtube", "lite-vimeo", "video", "audio",
    )

    internal val BLOCK_LEVEL_TAGS = setOf(
        "p", "div", "section", "article", "main", "header", "h1", "h2", "h3", "h4", "h5", "h6",
        "blockquote", "ul", "ol", "li", "pre", "hr", "figure", "figcaption", "video", "audio", "iframe",
        "table", "tr", "td", "th", "caption",
    )

    internal val SCOPE_TRACKED_TAGS = setOf(
        "li", "div", "section", "article", "main", "header", "address", "dd", "dt", "p", "blockquote",
        "table", "tr", "td", "th", "caption",
    )

    internal val TABLE_STRUCTURE_TAGS = setOf(
        "table", "colgroup", "col", "thead", "tbody", "tfoot", "tr", "td", "th", "caption",
    )

    internal val FOOTNOTE_CONTAINER_TRACKED_TAGS = setOf("div", "section", "ol", "ul")

    private val CAPTION_CLASS_TOKENS = setOf(
        "image-caption",
        "wp-caption-text",
        "figcaption",
        "figure-caption",
        "caption-text",
        "photo-caption",
        "media-caption",
    )
}
