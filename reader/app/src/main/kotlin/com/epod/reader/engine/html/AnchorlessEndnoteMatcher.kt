package com.epod.reader.engine.html

import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.DocBlock

internal object AnchorlessEndnoteMatcher {

    private val NUMERIC_LABEL_REGEX = Regex("^\\d{1,3}$")

    private data class UnresolvedAnchorlessRef(
        val linkIndex: Int,
        val blockIndex: Int,
        val num: Int,
    )

    fun resolveAnchorlessEndnoteMatches(
        blocks: List<DocBlock>,
        internalLinks: List<RawInternalLink>,
        anchors: Map<String, AnchorPosition>,
        anchorScopes: Map<String, AnchorBlockScope>,
        outOfFlowTargets: Map<String, OutOfFlowNoteTarget>,
    ): Map<Int, Int> {
        val candidatesByNum = HashMap<Int, ArrayList<Int>>()
        for (idx in blocks.indices) {
            val num = extractAnchorlessDefinitionNumber(blocks[idx]) ?: continue
            candidatesByNum.getOrPut(num) { ArrayList(2) }.add(idx)
        }
        if (candidatesByNum.isEmpty()) return emptyMap()

        val unresolvedRefs = ArrayList<UnresolvedAnchorlessRef>()
        for ((linkIndex, link) in internalLinks.withIndex()) {
            if (link.blockIndex !in blocks.indices) continue
            val blockText = HtmlFootnoteExtractor.extractTargetRichText(blocks[link.blockIndex], link) ?: continue
            val safeStart = link.start.coerceIn(0, blockText.length)
            val safeEnd = link.end.coerceIn(safeStart, blockText.length)
            if (safeEnd <= safeStart) continue

            val rawLinkText = blockText.plainText.substring(safeStart, safeEnd)
            val trimmedLinkText = rawLinkText.trim()
            if (trimmedLinkText.isEmpty()) continue
            if (link.isExplicitBacklink || HtmlFootnoteExtractor.isBacklinkText(trimmedLinkText)) continue
            if (link.isCrossOriginFootnoteCandidate && !link.inSup &&
                !HtmlFootnoteExtractor.isCompactMarker(trimmedLinkText)
            ) {
                continue
            }

            if (HtmlFootnoteExtractor.lookupEntryWithNormalizedKeys(outOfFlowTargets, link.targetKey) != null ||
                HtmlFootnoteExtractor.lookupEntryWithNormalizedKeys(anchorScopes, link.targetKey) != null ||
                HtmlFootnoteExtractor.lookupEntryWithNormalizedKeys(anchors, link.targetKey) != null
            ) {
                continue
            }

            val targetFragmentId = HtmlFootnoteExtractor.extractFragmentPart(link.targetKey)
            val hasStrongFootnoteId = HtmlFootnoteExtractor.isStrongFootnoteId(targetFragmentId)
            if (!(link.isExplicitNoteref ||
                    hasStrongFootnoteId ||
                    link.inSup ||
                    HtmlFootnoteExtractor.isCompactMarker(trimmedLinkText))
            ) {
                continue
            }

            val pillLabel = HtmlFootnoteExtractor.normalizePillLabel(rawLinkText)
            if (!NUMERIC_LABEL_REGEX.matches(pillLabel)) continue
            val num = pillLabel.toIntOrNull() ?: continue
            val fragTrailingDigits = extractTrailingDigits(targetFragmentId)
            if (fragTrailingDigits != null && fragTrailingDigits.toIntOrNull() != num) continue

            unresolvedRefs.add(UnresolvedAnchorlessRef(linkIndex = linkIndex, blockIndex = link.blockIndex, num = num))
        }
        if (unresolvedRefs.isEmpty()) return emptyMap()

        val maxGlobalRefBlockIndex = unresolvedRefs.maxOf { it.blockIndex }
        val refsByNum = unresolvedRefs.groupBy { it.num }
        val selectedByNum = ArrayList<Pair<Int, Int>>()
        for (num in refsByNum.keys.sorted()) {
            val refs = refsByNum.getValue(num)
            val maxRefIdxForNum = refs.maxOf { it.blockIndex }
            val candidates = candidatesByNum[num] ?: continue
            val chosen = candidates.lastOrNull { it > maxGlobalRefBlockIndex }
                ?: candidates.lastOrNull { it > maxRefIdxForNum }
                ?: continue
            selectedByNum.add(num to chosen)
        }
        if (selectedByNum.isEmpty()) return emptyMap()

        val coherentPairs = if (selectedByNum.size >= 2) {
            longestStrictlyIncreasingDefPairs(selectedByNum)
        } else {
            selectedByNum
        }
        if (selectedByNum.size >= 2 && coherentPairs.size < 2) {
            return emptyMap()
        }

        val defIdxByNum = coherentPairs.toMap()
        val result = HashMap<Int, Int>(unresolvedRefs.size)
        for (ref in unresolvedRefs) {
            val defIdx = defIdxByNum[ref.num] ?: continue
            if (defIdx > ref.blockIndex) {
                result[ref.linkIndex] = defIdx
            }
        }
        return result
    }

    private fun extractAnchorlessDefinitionNumber(block: DocBlock): Int? {
        val plain = when (block) {
            is DocBlock.Paragraph -> block.text.plainText
            is DocBlock.ListItem -> block.text.plainText
            else -> return null
        }
        var i = 0
        while (i < plain.length && isHorizontalNoteWs(plain[i])) {
            i++
        }
        if (i >= plain.length || plain[i] != '[') return null
        i++
        val digitStart = i
        while (i < plain.length && plain[i] in '0'..'9' && (i - digitStart) < 3) {
            i++
        }
        if (i == digitStart || i >= plain.length || plain[i] != ']') return null
        val num = plain.substring(digitStart, i).toIntOrNull() ?: return null
        i++
        var wsCount = 0
        while (i < plain.length && isHorizontalNoteWs(plain[i])) {
            i++
            wsCount++
        }
        if (wsCount == 0) return null
        while (i < plain.length) {
            if (!plain[i].isWhitespace() && !isHorizontalNoteWs(plain[i])) {
                return num
            }
            i++
        }
        return null
    }

    private fun extractTrailingDigits(fragment: String): String? {
        val trimmed = fragment.trim()
        if (trimmed.isEmpty()) return null
        var start = trimmed.length
        while (start > 0 && trimmed[start - 1] in '0'..'9') {
            start--
        }
        return if (start < trimmed.length) trimmed.substring(start) else null
    }

    fun longestStrictlyIncreasingDefPairs(sortedByNum: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        val n = sortedByNum.size
        val bestLen = IntArray(n) { 1 }
        val prevIdx = IntArray(n) { -1 }
        var globalBestEnd = 0
        for (i in 0 until n) {
            val defI = sortedByNum[i].second
            for (j in 0 until i) {
                if (sortedByNum[j].second < defI && bestLen[j] + 1 >= bestLen[i]) {
                    bestLen[i] = bestLen[j] + 1
                    prevIdx[i] = j
                }
            }
            if (bestLen[i] >= bestLen[globalBestEnd]) {
                globalBestEnd = i
            }
        }
        val out = ArrayList<Pair<Int, Int>>(bestLen[globalBestEnd])
        var cur = globalBestEnd
        while (cur >= 0) {
            out.add(sortedByNum[cur])
            cur = prevIdx[cur]
        }
        out.reverse()
        return out
    }
}
