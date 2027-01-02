package com.epod.reader.engine.html

import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineStyle
import com.epod.reader.engine.model.RichText

internal object PlainTextFootnoteResolver {

    private val ANCHORLESS_BRACKET_DEF_REGEX = Regex("^\\s*\\[(\\d{1,2})\\][ \\t\\u00A0]+\\S")
    private val PLAIN_BRACKET_REF_REGEX = Regex("\\[(\\d{1,2})\\]")
    private val SINGLE_FOOTNOTE_PUNCT_CHARS = setOf('.', ',', ';', ':', '!', '?', '"', '\'', '”', '’', ')')
    private val PLAIN_SYMBOL_OPENING_PUNCT_CHARS = setOf('(', '[', '“', '"', '‘', '\'', '—', '–')
    private val PLAIN_SYMBOL_SUP_FORBIDDEN_PREV_CHARS = setOf('[', ']', '\\', '*', '†', '‡')
    private val PLAIN_SYMBOL_NEXT_FORBIDDEN_CHARS = setOf('_', '(', '[', '/', '\\', '=', '+', '*', '†', '‡')

    private data class PlainTextBracketRef(
        val blockIndex: Int,
        val matchStart: Int,
        val matchEnd: Int,
        val num: Int,
        val prevChar: Char,
        val isInSup: Boolean,
    )

    private data class PlainTextSymbolRef(
        val blockIndex: Int,
        val matchStart: Int,
        val matchEnd: Int,
        val marker: String,
    )

    fun resolvePlainTextBracketedFootnotes(
        blocks: List<DocBlock>,
        linearLinksByBlock: Map<Int, List<RawInternalLink>>,
        linearFootnoteBlockRangeByLinkBlock: List<IntRange>,
        footnotesMap: MutableMap<String, FootnoteDefinition>,
        additionsByBlock: MutableMap<Int, HashMap<Pair<Int, Int>, HtmlFootnoteExtractor.CellSpanAdditions>>,
    ) {
        val existingLabels = footnotesMap.values.mapTo(HashSet()) { it.label }
        val lastDefByNum = HashMap<Int, Int>()

        // Step A: Discover candidate [N] <body...> endnote definitions
        for (defIdx in blocks.indices) {
            val plain = when (val block = blocks[defIdx]) {
                is DocBlock.Paragraph -> block.text.plainText
                is DocBlock.ListItem -> block.text.plainText
                else -> continue
            }
            if (linearFootnoteBlockRangeByLinkBlock.any { defIdx in it }) continue
            val match = ANCHORLESS_BRACKET_DEF_REGEX.find(plain) ?: continue
            val num = match.groupValues[1].toIntOrNull() ?: continue
            if (num !in 1..99) continue
            if (num.toString() in existingLabels) continue
            lastDefByNum[num] = defIdx
        }
        if (lastDefByNum.isEmpty()) return

        val sortedDefs = lastDefByNum.entries
            .sortedBy { it.key }
            .map { it.key to it.value }
        val coherentPairs = if (sortedDefs.size >= 2) {
            AnchorlessEndnoteMatcher.longestStrictlyIncreasingDefPairs(sortedDefs)
        } else {
            sortedDefs
        }
        if (sortedDefs.size >= 2 && coherentPairs.size < 2) return
        val monotonicDefs = coherentPairs.toMap()
        if (monotonicDefs.isEmpty()) return

        val endnoteDefIndices = monotonicDefs.values.toSet()

        // Step B: Scan body blocks for plain-text [N] references
        val acceptedRefs = ArrayList<PlainTextBracketRef>()
        for (blockIndex in blocks.indices) {
            val block = blocks[blockIndex]
            if (block !is DocBlock.Paragraph &&
                block !is DocBlock.ListItem &&
                block !is DocBlock.Blockquote
            ) {
                continue
            }
            if (blockIndex in endnoteDefIndices) continue
            if (linearFootnoteBlockRangeByLinkBlock.any { blockIndex in it }) continue

            val blockText = HtmlFootnoteExtractor.extractBlockRichText(block) ?: continue
            val plainText = blockText.plainText
            val existingAdditions = additionsByBlock[blockIndex]?.get(-1 to -1)

            for (match in PLAIN_BRACKET_REF_REGEX.findAll(plainText)) {
                val num = match.groupValues[1].toIntOrNull() ?: continue
                val defIdx = monotonicDefs[num] ?: continue
                if (blockIndex >= defIdx) continue

                val matchStart = match.range.first
                val matchEnd = match.range.last + 1
                if (matchStart <= 0) continue

                if (overlapsExistingBlockSpans(blockText, existingAdditions, matchStart, matchEnd)) {
                    continue
                }

                val prevChar = plainText[matchStart - 1]
                val isInSup = blockText.spans.any {
                    it.style == InlineStyle.SUPERSCRIPT && it.start <= matchStart && it.end >= matchEnd
                }
                val invalidPrev = if (isInSup) {
                    prevChar == '[' || prevChar == ']' || prevChar == '\\'
                } else {
                    prevChar.isLetterOrDigit() ||
                        prevChar == '_' ||
                        prevChar == '[' ||
                        prevChar == ']' ||
                        prevChar == '\\'
                }
                if (invalidPrev) continue

                val nextChar = plainText.getOrNull(matchEnd)
                if (nextChar != null && (nextChar.isLetterOrDigit() || nextChar == '_' || nextChar == '(')) {
                    continue
                }

                acceptedRefs.add(
                    PlainTextBracketRef(
                        blockIndex = blockIndex,
                        matchStart = matchStart,
                        matchEnd = matchEnd,
                        num = num,
                        prevChar = prevChar,
                        isInSup = isInSup,
                    ),
                )
            }
        }
        if (acceptedRefs.isEmpty()) return

        // Step C: Single-footnote extra guard
        val distinctNums = acceptedRefs.mapTo(HashSet()) { it.num }
        if (distinctNums.size == 1) {
            val allSafeSingleRefs = acceptedRefs.all {
                it.isInSup || it.prevChar in SINGLE_FOOTNOTE_PUNCT_CHARS
            }
            if (!allSafeSingleRefs) return
        }

        // Step D: Emit FootnoteDefinition + InlineFootnoteSpan
        val emittedKeyByNum = HashMap<Int, String>(distinctNums.size)
        for (ref in acceptedRefs) {
            val key = emittedKeyByNum[ref.num] ?: run {
                if (footnotesMap.size >= HtmlFootnoteExtractor.MAX_FOOTNOTES_PER_DOC) {
                    null
                } else {
                    val defIdx = monotonicDefs[ref.num] ?: return@run null
                    val extractedParagraphs = FootnoteRichTextCleaner.cleanExtractedParagraphs(
                        slicedBlocks = listOf(blocks[defIdx]),
                        startBlockIndex = defIdx,
                        pillLabel = ref.num.toString(),
                        linksByBlock = linearLinksByBlock,
                        sourceAnchorId = null,
                    )
                    if (extractedParagraphs.isEmpty()) {
                        null
                    } else {
                        val candidateKey = allocatePlainFootnoteKey(footnotesMap, ref.num)
                        footnotesMap[candidateKey] = FootnoteDefinition(
                            id = candidateKey,
                            label = ref.num.toString(),
                            paragraphs = extractedParagraphs,
                            targetBlockIndex = defIdx,
                            targetCharOffset = 0,
                        )
                        emittedKeyByNum[ref.num] = candidateKey
                        candidateKey
                    }
                }
            } ?: continue

            additionsByBlock
                .getOrPut(ref.blockIndex) { HashMap() }
                .getOrPut(-1 to -1) { HtmlFootnoteExtractor.CellSpanAdditions() }
                .footnotes
                .add(
                    InlineFootnoteSpan(
                        start = ref.matchStart,
                        end = ref.matchEnd,
                        footnoteId = key,
                        label = ref.num.toString(),
                    ),
                )
        }
    }

    fun resolvePlainTextSymbolFootnotes(
        blocks: List<DocBlock>,
        linearLinksByBlock: Map<Int, List<RawInternalLink>>,
        linearFootnoteBlockRangeByLinkBlock: List<IntRange>,
        footnotesMap: MutableMap<String, FootnoteDefinition>,
        additionsByBlock: MutableMap<Int, HashMap<Pair<Int, Int>, HtmlFootnoteExtractor.CellSpanAdditions>>,
    ) {
        val existingLabels = footnotesMap.values.mapTo(HashSet()) { it.label }
        val claimedDefBlocks = footnotesMap.values.mapNotNullTo(HashSet()) { it.targetBlockIndex }
        val lastHrIndex = blocks.indexOfLast { it is DocBlock.HorizontalRule }

        // Step A: Discover candidate leading symbol endnote definitions (*, **, ***, †, ‡)
        val candidateDefsByMarker = LinkedHashMap<String, ArrayList<Int>>()
        for (defIdx in blocks.indices) {
            val plain = when (val block = blocks[defIdx]) {
                is DocBlock.Paragraph -> block.text.plainText
                is DocBlock.ListItem -> block.text.plainText
                else -> continue
            }
            if (defIdx in claimedDefBlocks) continue
            if (linearFootnoteBlockRangeByLinkBlock.any { defIdx in it }) continue
            val marker = extractLeadingPlainSymbolMarker(plain) ?: continue
            if (marker in existingLabels) continue
            candidateDefsByMarker.getOrPut(marker) { ArrayList(2) }.add(defIdx)
        }
        if (candidateDefsByMarker.isEmpty()) return

        // Disambiguate against plain-text bullet lists (* Item 1 / * Item 2): require a unique
        // definition per marker in the document, or uniquely one definition after the last <hr>.
        val defByMarker = LinkedHashMap<String, Int>()
        for ((marker, indices) in candidateDefsByMarker) {
            val chosen = when {
                indices.size == 1 -> indices[0]
                lastHrIndex >= 0 -> {
                    val afterHr = indices.filter { it > lastHrIndex }
                    if (afterHr.size == 1) afterHr[0] else null
                }
                else -> null
            }
            if (chosen != null) {
                defByMarker[marker] = chosen
            }
        }
        if (defByMarker.isEmpty()) return

        val endnoteDefIndices = defByMarker.values.toSet()

        // Step B: Scan body blocks for plain-text symbol references matching discovered definitions
        val acceptedRefs = ArrayList<PlainTextSymbolRef>()
        for (blockIndex in blocks.indices) {
            val block = blocks[blockIndex]
            if (block !is DocBlock.Paragraph &&
                block !is DocBlock.ListItem &&
                block !is DocBlock.Blockquote
            ) {
                continue
            }
            if (blockIndex in endnoteDefIndices) continue
            if (linearFootnoteBlockRangeByLinkBlock.any { blockIndex in it }) continue

            val blockText = HtmlFootnoteExtractor.extractBlockRichText(block) ?: continue
            val plainText = blockText.plainText
            val existingAdditions = additionsByBlock[blockIndex]?.get(-1 to -1)
            val markdownClosedAsteriskStarts = collectMarkdownClosingAsteriskStarts(plainText)

            var i = 0
            while (i < plainText.length) {
                val ch = plainText[i]
                if (ch != '*' && ch != '†' && ch != '‡') {
                    i++
                    continue
                }
                val runStart = i
                while (i < plainText.length && plainText[i] == ch) {
                    i++
                }
                val runEnd = i
                val runLen = runEnd - runStart
                val marker = when (ch) {
                    '*' -> if (runLen in 1..3) plainText.substring(runStart, runEnd) else continue
                    '†', '‡' -> if (runLen == 1) ch.toString() else continue
                    else -> continue
                }

                val defIdx = defByMarker[marker] ?: continue
                if (blockIndex >= defIdx) continue
                if (runStart <= 0) continue

                if (overlapsExistingBlockSpans(blockText, existingAdditions, runStart, runEnd)) {
                    continue
                }

                val isInSup = blockText.spans.any {
                    it.style == InlineStyle.SUPERSCRIPT && it.start <= runStart && it.end >= runEnd
                }
                if (ch == '*' && !isInSup && runStart in markdownClosedAsteriskStarts) {
                    continue
                }

                val prevChar = plainText[runStart - 1]
                val validPrev = if (isInSup) {
                    prevChar !in PLAIN_SYMBOL_SUP_FORBIDDEN_PREV_CHARS
                } else {
                    prevChar.isLetterOrDigit() ||
                        prevChar == '%' ||
                        prevChar == ']' ||
                        prevChar in SINGLE_FOOTNOTE_PUNCT_CHARS
                }
                if (!validPrev) continue

                val nextChar = plainText.getOrNull(runEnd)
                if (nextChar != null &&
                    (nextChar.isLetterOrDigit() || nextChar in PLAIN_SYMBOL_NEXT_FORBIDDEN_CHARS)
                ) {
                    continue
                }

                acceptedRefs.add(
                    PlainTextSymbolRef(
                        blockIndex = blockIndex,
                        matchStart = runStart,
                        matchEnd = runEnd,
                        marker = marker,
                    ),
                )
            }
        }
        if (acceptedRefs.isEmpty()) return

        // Step C: Guard against orphan multi-asterisk markers (**/***) and out-of-order sequences
        val matchedMarkers = acceptedRefs.mapTo(HashSet()) { it.marker }
        val validMarkers = HashSet(matchedMarkers)
        val hasSingleStar = "*" in validMarkers || "*" in existingLabels
        if ("**" in validMarkers && !hasSingleStar) {
            validMarkers.remove("**")
        }
        if ("***" in validMarkers && ("**" !in validMarkers && "**" !in existingLabels)) {
            validMarkers.remove("***")
        }
        // Enforce strictly increasing definition order within asterisk (* < ** < ***) and dagger (* < † < ‡) chains
        if ("*" in validMarkers && "**" in validMarkers &&
            defByMarker.getValue("*") >= defByMarker.getValue("**")
        ) {
            validMarkers.remove("**")
            validMarkers.remove("***")
        }
        if ("**" in validMarkers && "***" in validMarkers &&
            defByMarker.getValue("**") >= defByMarker.getValue("***")
        ) {
            validMarkers.remove("***")
        }
        if ("*" in validMarkers && "†" in validMarkers &&
            defByMarker.getValue("*") >= defByMarker.getValue("†")
        ) {
            validMarkers.remove("†")
            validMarkers.remove("‡")
        }
        if ("†" in validMarkers && "‡" in validMarkers &&
            defByMarker.getValue("†") >= defByMarker.getValue("‡")
        ) {
            validMarkers.remove("‡")
        }
        if (validMarkers.isEmpty()) return

        // Step D: Emit FootnoteDefinition + InlineFootnoteSpan
        val emittedKeyByMarker = HashMap<String, String>(validMarkers.size)
        for (ref in acceptedRefs) {
            if (ref.marker !in validMarkers) continue
            val key = emittedKeyByMarker[ref.marker] ?: run {
                if (footnotesMap.size >= HtmlFootnoteExtractor.MAX_FOOTNOTES_PER_DOC) {
                    null
                } else {
                    val defIdx = defByMarker[ref.marker] ?: return@run null
                    val extractedParagraphs = FootnoteRichTextCleaner.cleanExtractedParagraphs(
                        slicedBlocks = listOf(blocks[defIdx]),
                        startBlockIndex = defIdx,
                        pillLabel = ref.marker,
                        linksByBlock = linearLinksByBlock,
                        sourceAnchorId = null,
                    )
                    if (extractedParagraphs.isEmpty()) {
                        null
                    } else {
                        val candidateKey = allocatePlainSymbolFootnoteKey(footnotesMap, ref.marker)
                        footnotesMap[candidateKey] = FootnoteDefinition(
                            id = candidateKey,
                            label = ref.marker,
                            paragraphs = extractedParagraphs,
                            targetBlockIndex = defIdx,
                            targetCharOffset = 0,
                        )
                        emittedKeyByMarker[ref.marker] = candidateKey
                        candidateKey
                    }
                }
            } ?: continue

            additionsByBlock
                .getOrPut(ref.blockIndex) { HashMap() }
                .getOrPut(-1 to -1) { HtmlFootnoteExtractor.CellSpanAdditions() }
                .footnotes
                .add(
                    InlineFootnoteSpan(
                        start = ref.matchStart,
                        end = ref.matchEnd,
                        footnoteId = key,
                        label = ref.marker,
                    ),
                )
        }
    }

    private fun overlapsExistingBlockSpans(
        blockText: RichText,
        existingAdditions: HtmlFootnoteExtractor.CellSpanAdditions?,
        start: Int,
        end: Int,
    ): Boolean {
        if (blockText.links.any { rangesOverlap(it.start, it.end, start, end) }) return true
        if (blockText.footnotes.any { rangesOverlap(it.start, it.end, start, end) }) return true
        if (blockText.backlinks.any { rangesOverlap(it.start, it.end, start, end) }) return true
        if (blockText.spans.any { it.style == InlineStyle.CODE && rangesOverlap(it.start, it.end, start, end) }) {
            return true
        }
        if (existingAdditions != null) {
            if (existingAdditions.footnotes.any { rangesOverlap(it.start, it.end, start, end) }) return true
            if (existingAdditions.restoredLinks.any { rangesOverlap(it.start, it.end, start, end) }) return true
            if (existingAdditions.backlinks.any { rangesOverlap(it.start, it.end, start, end) }) return true
        }
        return false
    }

    private fun rangesOverlap(startA: Int, endA: Int, startB: Int, endB: Int): Boolean =
        startA < endB && startB < endA

    private fun allocatePlainFootnoteKey(
        footnotesMap: Map<String, FootnoteDefinition>,
        num: Int,
    ): String {
        val base = "plain-footnote-$num"
        if (!footnotesMap.containsKey(base)) return base
        var suffix = 2
        while (footnotesMap.containsKey("$base-$suffix")) {
            suffix++
        }
        return "$base-$suffix"
    }

    private fun extractLeadingPlainSymbolMarker(plainText: String): String? {
        var i = 0
        while (i < plainText.length && isHorizontalNoteWs(plainText[i])) {
            i++
        }
        if (i >= plainText.length) return null
        val ch = plainText[i]
        if (ch != '*' && ch != '†' && ch != '‡') return null
        val runStart = i
        while (i < plainText.length && plainText[i] == ch) {
            i++
        }
        val runLen = i - runStart
        val marker = when (ch) {
            '*' -> if (runLen in 1..3) plainText.substring(runStart, i) else return null
            '†', '‡' -> if (runLen == 1) ch.toString() else return null
            else -> return null
        }
        if (i >= plainText.length) return null
        val afterChar = plainText[i]
        if (afterChar in FOOTNOTE_SYMBOL_LABEL_CHARS) return null

        val hasSpaceAfter = isHorizontalNoteWs(afterChar)
        if (ch == '*' && !hasSpaceAfter && containsClosingAsteriskRun(plainText, i, runLen)) {
            return null
        }

        // Skip optional separator punctuation/whitespace and verify non-trivial alphanumeric body
        var bodyStart = i
        if (bodyStart < plainText.length && (plainText[bodyStart] == ':' || plainText[bodyStart] == '.')) {
            bodyStart++
        }
        while (bodyStart < plainText.length && isHorizontalNoteWs(plainText[bodyStart])) {
            bodyStart++
        }
        if (bodyStart >= plainText.length) return null
        var hasAlnum = false
        for (j in bodyStart until plainText.length) {
            if (plainText[j].isLetterOrDigit()) {
                hasAlnum = true
                break
            }
        }
        return if (hasAlnum) marker else null
    }

    private fun containsClosingAsteriskRun(
        plainText: String,
        fromIndex: Int,
        runLen: Int,
    ): Boolean {
        var i = fromIndex
        while (i < plainText.length) {
            if (plainText[i] != '*') {
                i++
                continue
            }
            val start = i
            while (i < plainText.length && plainText[i] == '*') {
                i++
            }
            val end = i
            if (end - start == runLen &&
                start > fromIndex &&
                !plainText[start - 1].isWhitespace() &&
                (end == plainText.length || !plainText[end].isLetterOrDigit())
            ) {
                return true
            }
        }
        return false
    }

    private fun collectMarkdownClosingAsteriskStarts(plainText: String): Set<Int> {
        if ('*' !in plainText) return emptySet()
        val closedStarts = HashSet<Int>()
        val openPending = BooleanArray(4) // indexed by runLen 1..3
        var i = 0
        while (i < plainText.length) {
            if (plainText[i] != '*') {
                i++
                continue
            }
            val start = i
            while (i < plainText.length && plainText[i] == '*') {
                i++
            }
            val end = i
            val len = end - start
            if (len !in 1..3) continue

            val prev = if (start > 0) plainText[start - 1] else null
            val next = if (end < plainText.length) plainText[end] else null
            val isOpener = (prev == null || prev.isWhitespace() || prev in PLAIN_SYMBOL_OPENING_PUNCT_CHARS) &&
                (next != null && !next.isWhitespace())
            val isCloser = (prev != null && !prev.isWhitespace()) &&
                (next == null || next.isWhitespace() || !next.isLetterOrDigit())

            if (openPending[len] && isCloser) {
                closedStarts.add(start)
                openPending[len] = false
            } else if (isOpener) {
                openPending[len] = true
            }
        }
        return closedStarts
    }

    private fun allocatePlainSymbolFootnoteKey(
        footnotesMap: Map<String, FootnoteDefinition>,
        marker: String,
    ): String {
        val slug = when (marker) {
            "*" -> "star"
            "**" -> "star2"
            "***" -> "star3"
            "†" -> "dagger"
            "‡" -> "ddagger"
            else -> "sym"
        }
        val base = "plain-footnote-$slug"
        if (!footnotesMap.containsKey(base)) return base
        var suffix = 2
        while (footnotesMap.containsKey("$base-$suffix")) {
            suffix++
        }
        return "$base-$suffix"
    }
}
