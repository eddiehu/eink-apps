package com.epod.reader.engine.html

import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.RichText

internal object FootnoteRichTextCleaner {

    private data class ExtractedParagraphEntry(
        val blockIndex: Int,
        val richText: RichText,
        val shiftedBlockLinks: List<RawInternalLink>,
    )

    fun cleanExtractedParagraphs(
        slicedBlocks: List<DocBlock>,
        startBlockIndex: Int,
        pillLabel: String,
        linksByBlock: Map<Int, List<RawInternalLink>>,
        sourceAnchorId: String?,
    ): List<RichText> {
        if (slicedBlocks.isEmpty()) return emptyList()
        val rawParagraphs = ArrayList<ExtractedParagraphEntry>(slicedBlocks.size)
        for ((offset, block) in slicedBlocks.withIndex()) {
            val origIdx = startBlockIndex + offset
            val blockLinks = linksByBlock[origIdx].orEmpty()
            when (block) {
                is DocBlock.TableBlock -> {
                    val cap = block.caption
                    if (cap != null && !cap.isBlank()) {
                        val capLinks = blockLinks.filter { it.tableRowIndex == -2 }
                        rawParagraphs.add(ExtractedParagraphEntry(origIdx, cap, capLinks))
                    }
                    for ((rIdx, row) in block.rows.withIndex()) {
                        val sb = StringBuilder()
                        val spans = ArrayList<InlineStyleSpan>()
                        val links = ArrayList<InlineLinkSpan>()
                        val shiftedRawLinks = ArrayList<RawInternalLink>()
                        var appendedAny = false
                        for ((cIdx, cell) in row.cells.withIndex()) {
                            if (cell.isRowSpanPlaceholder) continue
                            if (appendedAny) sb.append(" | ")
                            appendedAny = true
                            val cellOffset = sb.length
                            val flatText = cell.text.plainText.replace('\n', ' ')
                            sb.append(flatText)
                            for (sp in cell.text.spans) {
                                spans.add(sp.copy(start = cellOffset + sp.start, end = cellOffset + sp.end))
                            }
                            for (lk in cell.text.links) {
                                links.add(InlineLinkSpan(cellOffset + lk.start, cellOffset + lk.end, lk.url))
                            }
                            for (lk in blockLinks) {
                                if (lk.tableRowIndex == rIdx && lk.tableCellIndex == cIdx) {
                                    shiftedRawLinks.add(
                                        lk.copy(
                                            start = cellOffset + lk.start,
                                            end = cellOffset + lk.end,
                                        ),
                                    )
                                }
                            }
                        }
                        val rowRich = RichText(
                            plainText = sb.toString(),
                            spans = HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans(spans),
                            links = HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks(links),
                        )
                        if (!rowRich.isBlank()) {
                            rawParagraphs.add(ExtractedParagraphEntry(origIdx, rowRich, shiftedRawLinks))
                        }
                    }
                }
                else -> {
                    val rich = when (block) {
                        is DocBlock.Paragraph -> block.text
                        is DocBlock.ListItem -> block.text
                        is DocBlock.Blockquote -> block.text
                        is DocBlock.Heading -> block.text
                        is DocBlock.CodeBlock -> RichText(
                            plainText = block.code,
                            spans = listOf(InlineStyleSpan(0, block.code.length, InlineStyle.CODE)),
                        )
                        is DocBlock.ArticleMeta -> block.text
                        DocBlock.HorizontalRule,
                        DocBlock.ArticleHeaderRule,
                        DocBlock.PageBreak,
                        is DocBlock.ImageBlock,
                        is DocBlock.EmbedBlock,
                        -> null
                        is DocBlock.TableBlock -> null
                    }
                    if (rich != null && !rich.isBlank()) {
                        rawParagraphs.add(ExtractedParagraphEntry(origIdx, rich, blockLinks))
                    }
                }
            }
        }
        if (rawParagraphs.isEmpty()) return emptyList()

        val cleaned = ArrayList<RichText>(rawParagraphs.size)
        var totalChars = 0

        for (i in rawParagraphs.indices) {
            val entry = rawParagraphs[i]
            var current = entry.richText
            var shiftedByPrefix = 0

            if (i == 0) {
                val stripLen = computeLeadingDuplicateLabelLen(current.plainText, pillLabel)
                if (stripLen > 0 && stripLen < current.length) {
                    current = sliceRichText(current, stripLen, current.length)
                    shiftedByPrefix = stripLen
                }
            }

            if (i == rawParagraphs.lastIndex) {
                val blockLinks = entry.shiftedBlockLinks.map { lk ->
                    lk.copy(
                        start = (lk.start - shiftedByPrefix).coerceAtLeast(0),
                        end = (lk.end - shiftedByPrefix).coerceAtLeast(0),
                    )
                }
                current = stripTrailingBacklinks(current, blockLinks, sourceAnchorId)
            }

            val trimmed = trimRichTextHorizontalWhitespace(current)
            if (trimmed != null && !trimmed.isBlank()) {
                val remaining = HtmlFootnoteExtractor.MAX_FOOTNOTE_CHARS - totalChars
                if (remaining <= 0) break
                val capped = if (trimmed.length > remaining) {
                    var cut = remaining
                    if (cut > 0 && cut < trimmed.length &&
                        Character.isHighSurrogate(trimmed.plainText[cut - 1]) &&
                        Character.isLowSurrogate(trimmed.plainText[cut])
                    ) {
                        cut--
                    }
                    if (cut <= 0) break
                    sliceRichText(trimmed, 0, cut)
                } else {
                    trimmed
                }
                if (!capped.isBlank()) {
                    cleaned.add(capped)
                    totalChars += capped.length
                }
            }
        }
        return cleaned
    }

    private fun computeLeadingDuplicateLabelLen(plainText: String, pillLabel: String): Int {
        if (pillLabel.isEmpty() || plainText.isEmpty()) return 0
        var i = 0
        while (i < plainText.length && isHorizontalNoteWs(plainText[i])) {
            i++
        }
        val rem = plainText.substring(i)
        var allowDirectSymbolStrip = false
        val afterLabelStart: Int = when {
            rem.startsWith("[$pillLabel]") -> i + pillLabel.length + 2
            rem.startsWith("($pillLabel)") -> i + pillLabel.length + 2
            rem.startsWith(pillLabel) -> {
                val after = i + pillLabel.length
                if (after >= plainText.length) {
                    return 0
                }
                val sep = plainText[after]
                when {
                    sep == '.' || sep == ')' || sep == ':' -> after + 1
                    isHorizontalNoteWs(sep) && isNumericOrSymbolLabel(pillLabel) -> after
                    isSymbolOnlyLabel(pillLabel) && sep !in FOOTNOTE_SYMBOL_LABEL_CHARS -> {
                        allowDirectSymbolStrip = true
                        after
                    }
                    else -> return 0
                }
            }
            else -> return 0
        }
        var end = afterLabelStart
        if (end < plainText.length && (plainText[end] == ':' || plainText[end] == '.')) {
            end++
        }
        var consumedWs = 0
        while (end < plainText.length && isHorizontalNoteWs(plainText[end])) {
            end++
            consumedWs++
        }
        val hadBracketOrPunct = afterLabelStart > i + pillLabel.length
        return if (hadBracketOrPunct || consumedWs > 0 || allowDirectSymbolStrip) end else 0
    }

    private fun isNumericOrSymbolLabel(label: String): Boolean =
        label.all { it.isDigit() || it in FOOTNOTE_SYMBOL_LABEL_CHARS }

    private fun isSymbolOnlyLabel(label: String): Boolean =
        label.isNotEmpty() && label.all { it in FOOTNOTE_SYMBOL_LABEL_CHARS }

    private fun stripTrailingBacklinks(
        rich: RichText,
        blockLinks: List<RawInternalLink>,
        sourceAnchorId: String?,
    ): RichText {
        var end = rich.length
        while (end > 0) {
            var trimEnd = end
            while (trimEnd > 0 && isTrailingBacklinkNoiseChar(rich.plainText[trimEnd - 1])) {
                trimEnd--
            }
            if (trimEnd <= 0) return RichText.plain("")

            val matchingLink = blockLinks.lastOrNull { lk ->
                lk.end in (trimEnd - 1)..end && lk.end > lk.start && lk.start < trimEnd &&
                    isBacklinkLink(lk, rich.plainText.substring(lk.start, lk.end), sourceAnchorId)
            }
            if (matchingLink != null) {
                var newEnd = matchingLink.start
                while (newEnd > 0 && (rich.plainText[newEnd - 1] == '[' || rich.plainText[newEnd - 1] == '(')) {
                    newEnd--
                }
                end = newEnd
                continue
            }

            // Also strip standalone trailing ↩ / ↩︎ even if wrapped without an internal link
            val ch = rich.plainText[trimEnd - 1]
            if (ch == '↩' || ch == '↵') {
                end = trimEnd - 1
                continue
            }
            end = trimEnd
            break
        }
        return if (end == rich.length) rich else sliceRichText(rich, 0, end)
    }

    private fun isBacklinkLink(
        link: RawInternalLink,
        linkText: String,
        sourceAnchorId: String?,
    ): Boolean {
        if (link.isExplicitBacklink || HtmlFootnoteExtractor.isBacklinkText(linkText)) return true
        if (!sourceAnchorId.isNullOrBlank()) {
            val targetFrag = HtmlFootnoteExtractor.extractFragmentPart(link.targetKey)
            val sourceFrag = HtmlFootnoteExtractor.extractFragmentPart(sourceAnchorId)
            if (targetFrag.equals(sourceFrag, ignoreCase = true)) return true
        }
        return false
    }

    private fun trimRichTextHorizontalWhitespace(rich: RichText): RichText? {
        val raw = rich.plainText
        var start = 0
        while (start < raw.length && isHorizontalNoteWs(raw[start])) {
            start++
        }
        var end = raw.length
        while (end > start && isHorizontalNoteWs(raw[end - 1])) {
            end--
        }
        if (end <= start) return null
        return if (start == 0 && end == raw.length) rich else sliceRichText(rich, start, end)
    }

    private fun sliceRichText(rich: RichText, start: Int, end: Int): RichText {
        val safeStart = start.coerceIn(0, rich.length)
        val safeEnd = end.coerceIn(safeStart, rich.length)
        val sub = rich.plainText.substring(safeStart, safeEnd)
        val newLen = sub.length
        if (newLen == 0) return RichText.plain("")
        val spans = rich.spans.mapNotNull { sp ->
            val ns = (sp.start - safeStart).coerceIn(0, newLen)
            val ne = (sp.end - safeStart).coerceIn(0, newLen)
            if (ne > ns) sp.copy(start = ns, end = ne) else null
        }
        val links = rich.links.mapNotNull { lk ->
            val ns = (lk.start - safeStart).coerceIn(0, newLen)
            val ne = (lk.end - safeStart).coerceIn(0, newLen)
            if (ne > ns) InlineLinkSpan(ns, ne, lk.url) else null
        }
        return RichText(
            plainText = sub,
            spans = HtmlSocialAndMediaEmbedParser.mergeAdjacentSpans(spans),
            links = HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks(links),
        )
    }

    private fun isTrailingBacklinkNoiseChar(ch: Char): Boolean =
        isHorizontalNoteWs(ch) || ch == '\uFE0E' || ch == '\uFE0F' || ch == ']' || ch == ')'
}

internal fun isHorizontalNoteWs(ch: Char): Boolean =
    ch == ' ' || ch == '\t' || ch == '\u00A0' || ch == '\u200B' || ch == '\r' || ch == '\n'

internal val FOOTNOTE_SYMBOL_LABEL_CHARS = setOf('*', '†', '‡', '§', '#')
