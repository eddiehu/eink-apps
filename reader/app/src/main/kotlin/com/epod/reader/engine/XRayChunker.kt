package com.epod.reader.engine

import com.epod.reader.data.XRayBlockChunk
import com.epod.reader.data.XRayChunkedBook
import com.epod.reader.data.XRayIndexingEstimate
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Normalizes a [ParsedDocument] into causal narrative chunks (~3k–6k words / ~15k–28k chars)
 * aligned to TOC chapter boundaries and `PageBreak`/`HorizontalRule` scene breaks, while skipping
 * obvious front/back non-narrative boilerplate and recording exact [ParsedDocument.blockStartOffsets]
 * ranges `[startCharOffset, endCharOffset)`.
 */
object XRayChunker {

    const val DEFAULT_TARGET_MIN_WORDS = 3_000
    const val DEFAULT_TARGET_MAX_WORDS = 6_000
    const val DEFAULT_TARGET_MAX_CHARS = 28_000
    const val DEFAULT_MERGE_SHORT_CHAPTER_WORDS = 800
    const val DEFAULT_MIN_SECTIONS_BEFORE_MERGING = 16
    const val ACT_SIZE_BLOCKS = 8

    private const val ESTIMATED_OVERHEAD_INPUT_TOKENS_PER_BLOCK = 1_200
    private const val ESTIMATED_OUTPUT_TOKENS_PER_BLOCK = 900
    private const val MAX_BOILERPLATE_WORDS_SOFT = 1_500
    private const val SHORT_COPYRIGHT_MAX_WORDS = 120
    private const val CONTENT_HASH_SCHEMA_TAG = "xray_content_v1\n"

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val FRONT_BOILERPLATE_TITLES = setOf(
        "cover",
        "cover page",
        "title",
        "title page",
        "titlepage",
        "half title",
        "half-title",
        "copyright",
        "copyright page",
        "table of contents",
        "contents",
        "toc",
        "also by",
        "books by",
        "other books by",
        "praise for",
        "acclaim for",
        "dedication",
        "frontispiece",
        "colophon",
        "front matter",
        "frontmatter",
        "publication info",
        "imprint",
        "isbn",
    )
    private val BACK_BOILERPLATE_TITLES = setOf(
        "about the author",
        "about the publisher",
        "acknowledgments",
        "acknowledgements",
        "copyright",
        "colophon",
        "index",
        "bibliography",
        "references",
        "also by",
        "books by",
        "other books by",
        "preview",
        "excerpt",
        "sneak peek",
        "newsletter",
        "back matter",
        "backmatter",
        "credits",
        "permissions",
        "further reading",
        "endnotes",
        "notes",
    )
    private val UNMISTAKABLE_BOILERPLATE_PREFIXES = listOf(
        "table of contents",
        "copyright",
        "acknowledgments",
        "acknowledgements",
        "about the author",
        "about the publisher",
        "also by ",
        "books by ",
        "other books by ",
        "praise for ",
        "acclaim for ",
        "bibliography",
        "index",
    )
    private val COPYRIGHT_BODY_MARKERS = listOf(
        "all rights reserved",
        "library of congress",
        "isbn ",
        "isbn:",
        "isbn-",
        "published by ",
        "copyright ©",
        "copyright (c)",
        "first edition",
    )

    private data class RawSection(
        val title: String,
        val startDocBlockIndex: Int,
        val endDocBlockIndexExclusive: Int,
        val wordCount: Int,
        val text: String,
    )

    fun computeContentHash(parsedDoc: ParsedDocument): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(CONTENT_HASH_SCHEMA_TAG.toByteArray(StandardCharsets.UTF_8))
        md.update("total=${parsedDoc.totalChars};blocks=${parsedDoc.blocks.size}\n".toByteArray(StandardCharsets.UTF_8))
        for (block in parsedDoc.blocks) {
            val tag = blockKindTag(block)
            val len = block.charLength()
            val text = extractBlockPlainText(block)
            md.update("$tag:$len:".toByteArray(StandardCharsets.UTF_8))
            if (text.isNotEmpty()) {
                md.update(text.toByteArray(StandardCharsets.UTF_8))
            }
            md.update('\n'.code.toByte())
        }
        return md.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }

    fun chunk(
        parsedDoc: ParsedDocument,
        targetMinWords: Int = DEFAULT_TARGET_MIN_WORDS,
        targetMaxWords: Int = DEFAULT_TARGET_MAX_WORDS,
        targetMaxChars: Int = DEFAULT_TARGET_MAX_CHARS,
        mergeShortChapterWords: Int = DEFAULT_MERGE_SHORT_CHAPTER_WORDS,
        minSectionsBeforeMerging: Int = DEFAULT_MIN_SECTIONS_BEFORE_MERGING,
    ): XRayChunkedBook {
        val contentHash = computeContentHash(parsedDoc)
        val blocks = parsedDoc.blocks
        if (blocks.isEmpty()) {
            return XRayChunkedBook(
                docId = parsedDoc.docId,
                contentHash = contentHash,
                chunks = emptyList(),
                estimate = XRayIndexingEstimate(0, 0, 0, 0, 0, 0),
            )
        }

        val safeMinWords = targetMinWords.coerceAtLeast(50)
        val safeMaxWords = targetMaxWords.coerceAtLeast(safeMinWords)
        val safeMaxChars = targetMaxChars.coerceAtLeast(1_000)

        val blockTexts = Array(blocks.size) { idx -> extractBlockPlainText(blocks[idx]) }
        val blockWords = IntArray(blocks.size) { idx -> countWords(blockTexts[idx]) }

        // 1. Partition document into initial logical sections using TOC (or PageBreaks when TOC absent)
        val rawSections = buildInitialSections(parsedDoc, blockTexts, blockWords)

        // 2. Skip obvious front/back non-narrative boilerplate (keeping safety fallback)
        val narrativeSections = filterBoilerplateSections(rawSections)

        // 3. Split any oversized section along scene breaks (PageBreak / HorizontalRule) or paragraph boundaries
        val splitSections = ArrayList<RawSection>(narrativeSections.size)
        for (section in narrativeSections) {
            if (section.wordCount <= safeMaxWords && section.text.length <= safeMaxChars) {
                splitSections.add(section)
            } else {
                splitSections.addAll(
                    splitOversizedSection(
                        section = section,
                        blocks = blocks,
                        blockTexts = blockTexts,
                        blockWords = blockWords,
                        targetMinWords = safeMinWords,
                        targetMaxWords = safeMaxWords,
                        targetMaxChars = safeMaxChars,
                    ),
                )
            }
        }

        // 4. Optionally coalesce micro-chapters when a book has many tiny sections
        val coalescedSections = if (mergeShortChapterWords > 0 && splitSections.size >= minSectionsBeforeMerging) {
            coalesceMicroSections(
                sections = splitSections,
                blocks = blocks,
                blockTexts = blockTexts,
                blockWords = blockWords,
                mergeShortChapterWords = mergeShortChapterWords,
                targetMinWords = safeMinWords,
                targetMaxWords = safeMaxWords,
                targetMaxChars = safeMaxChars,
            )
        } else {
            splitSections
        }

        // 5. Materialize chunks with exact ParsedDocument.blockStartOffsets mapping
        val chunks = ArrayList<XRayBlockChunk>(coalescedSections.size)
        for ((idx, sec) in coalescedSections.withIndex()) {
            val startBlock = sec.startDocBlockIndex.coerceIn(0, blocks.lastIndex)
            val endBlockExcl = sec.endDocBlockIndexExclusive.coerceIn(startBlock + 1, blocks.size)
            val startOffset = parsedDoc.blockStartOffsets[startBlock]
            val endOffset = if (endBlockExcl < blocks.size) {
                parsedDoc.blockStartOffsets[endBlockExcl]
            } else {
                parsedDoc.totalChars
            }.coerceAtLeast(startOffset)
            chunks.add(
                XRayBlockChunk(
                    blockIndex = idx,
                    title = sec.title.ifBlank { "Section ${idx + 1}" },
                    startDocBlockIndex = startBlock,
                    endDocBlockIndexExclusive = endBlockExcl,
                    startCharOffset = startOffset,
                    endCharOffset = endOffset,
                    wordCount = sec.wordCount,
                    text = sec.text,
                    actIndex = idx / ACT_SIZE_BLOCKS,
                ),
            )
        }

        val totalWords = chunks.sumOf { it.wordCount }
        val totalTextChars = chunks.sumOf { it.text.length }
        val estimatedInputTokens = (totalTextChars / 4) +
            chunks.size * ESTIMATED_OVERHEAD_INPUT_TOKENS_PER_BLOCK
        val estimatedOutputTokens = chunks.size * ESTIMATED_OUTPUT_TOKENS_PER_BLOCK
        val estimate = XRayIndexingEstimate(
            blockCount = chunks.size,
            totalWords = totalWords,
            estimatedInputTokens = estimatedInputTokens,
            estimatedOutputTokens = estimatedOutputTokens,
            estimatedTotalTokens = estimatedInputTokens + estimatedOutputTokens,
            estimatedApiCalls = chunks.size,
        )
        return XRayChunkedBook(
            docId = parsedDoc.docId,
            contentHash = contentHash,
            chunks = chunks,
            estimate = estimate,
        )
    }

    private fun buildInitialSections(
        parsedDoc: ParsedDocument,
        blockTexts: Array<String>,
        blockWords: IntArray,
    ): List<RawSection> {
        val blocks = parsedDoc.blocks
        // Deduplicate TOC entries by blockIndex (keeping shallowest depth, then first occurrence)
        val tocByStart = LinkedHashMap<Int, TocEntry>()
        for (entry in parsedDoc.toc) {
            if (entry.blockIndex !in blocks.indices) continue
            val alignedIdx = alignSectionStart(blocks, entry.blockIndex)
            val existing = tocByStart[alignedIdx]
            if (existing == null || entry.depth < existing.depth) {
                tocByStart[alignedIdx] = entry.copy(blockIndex = alignedIdx)
            }
        }
        val sortedToc = tocByStart.values.sortedBy { it.blockIndex }

        val boundaries = ArrayList<Pair<Int, String>>()
        if (sortedToc.isNotEmpty()) {
            val firstTocIdx = sortedToc.first().blockIndex
            if (firstTocIdx > 0) {
                val leadingTitle = firstHeadingTitle(blocks, 0, firstTocIdx) ?: "Front Matter"
                boundaries.add(0 to leadingTitle)
            }
            for (entry in sortedToc) {
                boundaries.add(entry.blockIndex to entry.title.trim())
            }
        } else {
            // Fall back to PageBreak boundaries (spine chapters)
            boundaries.add(0 to (firstHeadingTitle(blocks, 0, blocks.size) ?: "Section 1"))
            for (i in blocks.indices) {
                if (blocks[i] === DocBlock.PageBreak && i + 1 < blocks.size) {
                    val nextStart = alignSectionStart(blocks, i + 1)
                    if (nextStart > boundaries.last().first) {
                        val title = firstHeadingTitle(blocks, nextStart, minOf(nextStart + 4, blocks.size))
                            ?: "Section ${boundaries.size + 1}"
                        boundaries.add(nextStart to title)
                    }
                }
            }
        }

        val sections = ArrayList<RawSection>(boundaries.size)
        for (i in boundaries.indices) {
            val start = boundaries[i].first
            val endExcl = if (i + 1 < boundaries.size) boundaries[i + 1].first else blocks.size
            if (endExcl <= start) continue
            val (text, words) = joinBlockRange(blockTexts, blockWords, start, endExcl)
            val title = boundaries[i].second.ifBlank {
                firstHeadingTitle(blocks, start, endExcl) ?: "Section ${sections.size + 1}"
            }
            sections.add(
                RawSection(
                    title = title,
                    startDocBlockIndex = start,
                    endDocBlockIndexExclusive = endExcl,
                    wordCount = words,
                    text = text,
                ),
            )
        }
        return sections
    }

    private fun filterBoilerplateSections(sections: List<RawSection>): List<RawSection> {
        if (sections.isEmpty()) return emptyList()
        val keep = BooleanArray(sections.size) { true }

        // Trim front boilerplate strictly from index 0 forward until first real narrative section
        var frontIdx = 0
        while (frontIdx < sections.size) {
            val sec = sections[frontIdx]
            if (isBoilerplateSection(sec, isFront = true)) {
                keep[frontIdx] = false
                frontIdx++
            } else {
                break
            }
        }

        // Trim back boilerplate strictly from lastIndex backward until last real narrative section
        var backIdx = sections.lastIndex
        while (backIdx >= frontIdx) {
            val sec = sections[backIdx]
            if (isBoilerplateSection(sec, isFront = false)) {
                keep[backIdx] = false
                backIdx--
            } else {
                break
            }
        }

        // Also drop purely empty (0-word) interior placeholder sections (e.g., lone cover/illustration breaks)
        val kept = ArrayList<RawSection>(sections.size)
        for (i in sections.indices) {
            if (keep[i] && sections[i].wordCount > 0) {
                kept.add(sections[i])
            }
        }

        // Safety fallback: never strip every section in a small/unusual book
        if (kept.isEmpty()) {
            return sections.filter { it.wordCount > 0 }
        }
        return kept
    }

    private fun isBoilerplateSection(section: RawSection, isFront: Boolean): Boolean {
        if (section.wordCount == 0) return true
        val normTitle = normalizeTitle(section.title)
        val exactTitles = if (isFront) FRONT_BOILERPLATE_TITLES else BACK_BOILERPLATE_TITLES
        val matchesExactTitle = normTitle in exactTitles
        val matchesPrefix = UNMISTAKABLE_BOILERPLATE_PREFIXES.any { prefix ->
            normTitle == prefix.trim() || normTitle.startsWith(prefix)
        }
        if (matchesPrefix) return true
        if (matchesExactTitle && section.wordCount <= MAX_BOILERPLATE_WORDS_SOFT) return true

        if (section.wordCount <= SHORT_COPYRIGHT_MAX_WORDS) {
            val lowerBody = section.text.lowercase(Locale.US)
            if (COPYRIGHT_BODY_MARKERS.any { marker -> marker in lowerBody }) {
                return true
            }
        }
        return false
    }

    private fun splitOversizedSection(
        section: RawSection,
        blocks: List<DocBlock>,
        blockTexts: Array<String>,
        blockWords: IntArray,
        targetMinWords: Int,
        targetMaxWords: Int,
        targetMaxChars: Int,
    ): List<RawSection> {
        // 1. Collect scene runs separated by PageBreak / HorizontalRule inside [start, endExcl)
        val sceneRanges = ArrayList<IntRange>()
        var runStart = section.startDocBlockIndex
        for (idx in section.startDocBlockIndex until section.endDocBlockIndexExclusive) {
            val blk = blocks[idx]
            if (blk === DocBlock.PageBreak || blk === DocBlock.HorizontalRule) {
                if (idx > runStart) {
                    sceneRanges.add(runStart until idx)
                }
                runStart = idx + 1
            }
        }
        if (runStart < section.endDocBlockIndexExclusive) {
            sceneRanges.add(runStart until section.endDocBlockIndexExclusive)
        }
        if (sceneRanges.isEmpty()) return listOf(section)

        // 2. Sub-split any individual scene run that itself exceeds targetMaxWords or targetMaxChars
        val atomicRuns = ArrayList<IntRange>(sceneRanges.size)
        val preferredSplitWords = ((targetMinWords + targetMaxWords) / 2)
            .coerceIn(targetMinWords, targetMaxWords)
        for (range in sceneRanges) {
            val runWords = rangeWords(blockWords, range.first, range.last + 1)
            val runChars = rangeEstimatedChars(blockTexts, range.first, range.last + 1)
            if (runWords <= targetMaxWords && runChars <= targetMaxChars) {
                atomicRuns.add(range)
            } else {
                var subStart = range.first
                var accWords = 0
                var accChars = 0
                for (bIdx in range.first..range.last) {
                    val bw = blockWords[bIdx]
                    val bc = blockTexts[bIdx].length + if (accChars > 0) 2 else 0
                    val wouldOverflowHard = accWords > 0 &&
                        (accWords + bw > targetMaxWords || accChars + bc > targetMaxChars)
                    val hitPreferredSplit = accWords >= preferredSplitWords && bw > 0
                    if (wouldOverflowHard || hitPreferredSplit) {
                        atomicRuns.add(subStart until bIdx)
                        subStart = bIdx
                        accWords = bw
                        accChars = blockTexts[bIdx].length
                    } else {
                        accWords += bw
                        accChars += bc
                    }
                }
                if (subStart <= range.last) {
                    atomicRuns.add(subStart..range.last)
                }
            }
        }

        // 3. Pack atomic scene runs greedily into balanced chunks <= targetMaxWords & <= targetMaxChars
        val packedRanges = ArrayList<Pair<Int, Int>>()
        var curStart = atomicRuns.first().first
        var curEndExcl = atomicRuns.first().last + 1
        var curWords = rangeWords(blockWords, curStart, curEndExcl)
        var curChars = rangeEstimatedChars(blockTexts, curStart, curEndExcl)

        for (i in 1 until atomicRuns.size) {
            val next = atomicRuns[i]
            val nextEndExcl = next.last + 1
            val nextWords = rangeWords(blockWords, next.first, nextEndExcl)
            val nextChars = rangeEstimatedChars(blockTexts, next.first, nextEndExcl)
            val combinedWords = curWords + nextWords
            val combinedChars = curChars + nextChars + 2
            if (curWords > 0 && (combinedWords > targetMaxWords || combinedChars > targetMaxChars)) {
                packedRanges.add(curStart to curEndExcl)
                curStart = next.first
                curEndExcl = nextEndExcl
                curWords = nextWords
                curChars = nextChars
            } else {
                curEndExcl = nextEndExcl
                curWords = combinedWords
                curChars = combinedChars
            }
        }
        packedRanges.add(curStart to curEndExcl)

        if (packedRanges.size == 1) {
            return listOf(section)
        }
        val out = ArrayList<RawSection>(packedRanges.size)
        for ((partIdx, pair) in packedRanges.withIndex()) {
            val (s, e) = pair
            val (text, words) = joinBlockRange(blockTexts, blockWords, s, e)
            if (words <= 0) continue
            out.add(
                RawSection(
                    title = "${section.title} (Part ${partIdx + 1})",
                    startDocBlockIndex = s,
                    endDocBlockIndexExclusive = e,
                    wordCount = words,
                    text = text,
                ),
            )
        }
        return if (out.isEmpty()) listOf(section) else out
    }

    private fun coalesceMicroSections(
        sections: List<RawSection>,
        blocks: List<DocBlock>,
        blockTexts: Array<String>,
        blockWords: IntArray,
        mergeShortChapterWords: Int,
        targetMinWords: Int,
        targetMaxWords: Int,
        targetMaxChars: Int,
    ): List<RawSection> {
        if (sections.size <= 1) return sections
        val merged = ArrayList<RawSection>(sections.size)
        var i = 0
        while (i < sections.size) {
            val first = sections[i]
            if (first.wordCount >= mergeShortChapterWords) {
                merged.add(first)
                i++
                continue
            }
            var accStart = first.startDocBlockIndex
            var accEndExcl = first.endDocBlockIndexExclusive
            var accWords = first.wordCount
            var accChars = first.text.length
            var lastTitle = first.title
            var j = i + 1
            while (j < sections.size) {
                val next = sections[j]
                if (next.wordCount >= mergeShortChapterWords) break
                if (!onlyNonNarrativeBetween(blocks, accEndExcl, next.startDocBlockIndex)) break
                val combinedWords = accWords + next.wordCount
                val combinedChars = accChars + next.text.length + 2
                if (combinedWords > targetMinWords && accWords >= mergeShortChapterWords) break
                if (combinedWords > targetMaxWords || combinedChars > targetMaxChars) break
                accEndExcl = next.endDocBlockIndexExclusive
                accWords = combinedWords
                accChars = combinedChars
                lastTitle = next.title
                j++
            }
            if (j == i + 1) {
                merged.add(first)
            } else {
                val (text, words) = joinBlockRange(blockTexts, blockWords, accStart, accEndExcl)
                val title = if (first.title == lastTitle) {
                    first.title
                } else {
                    "${first.title} – $lastTitle"
                }
                merged.add(
                    RawSection(
                        title = title,
                        startDocBlockIndex = accStart,
                        endDocBlockIndexExclusive = accEndExcl,
                        wordCount = words,
                        text = text,
                    ),
                )
            }
            i = j
        }
        return merged
    }

    private fun onlyNonNarrativeBetween(
        blocks: List<DocBlock>,
        fromExcl: Int,
        toStart: Int,
    ): Boolean {
        if (toStart <= fromExcl) return true
        for (idx in fromExcl until toStart) {
            val blk = blocks.getOrNull(idx) ?: continue
            if (extractBlockPlainText(blk).isNotBlank()) return false
        }
        return true
    }

    private fun alignSectionStart(blocks: List<DocBlock>, rawIndex: Int): Int {
        var idx = rawIndex.coerceIn(0, blocks.lastIndex)
        while (idx < blocks.lastIndex && blocks[idx] === DocBlock.PageBreak) {
            idx++
        }
        return idx
    }

    private fun firstHeadingTitle(blocks: List<DocBlock>, start: Int, endExcl: Int): String? {
        val limit = minOf(endExcl, start + 6)
        for (idx in start until limit) {
            val blk = blocks.getOrNull(idx)
            if (blk is DocBlock.Heading) {
                val cleaned = blk.text.plainText.trim().replace(WHITESPACE_REGEX, " ")
                if (cleaned.isNotEmpty()) return cleaned.take(80)
            }
        }
        return null
    }

    private fun joinBlockRange(
        blockTexts: Array<String>,
        blockWords: IntArray,
        start: Int,
        endExcl: Int,
    ): Pair<String, Int> {
        val sb = StringBuilder()
        var words = 0
        for (idx in start until endExcl) {
            val t = blockTexts[idx]
            if (t.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append(t)
                words += blockWords[idx]
            }
        }
        return sb.toString() to words
    }

    private fun rangeWords(blockWords: IntArray, start: Int, endExcl: Int): Int {
        var total = 0
        for (idx in start until endExcl) {
            total += blockWords[idx]
        }
        return total
    }

    private fun rangeEstimatedChars(blockTexts: Array<String>, start: Int, endExcl: Int): Int {
        var total = 0
        for (idx in start until endExcl) {
            val len = blockTexts[idx].length
            if (len > 0) {
                if (total > 0) total += 2
                total += len
            }
        }
        return total
    }

    private fun normalizeTitle(raw: String): String =
        raw.trim().lowercase(Locale.US).replace(WHITESPACE_REGEX, " ").trimEnd(':', '.', '—', '-')

    private fun blockKindTag(block: DocBlock): String = when (block) {
        is DocBlock.Heading -> "H${block.level}"
        is DocBlock.Paragraph -> "P"
        is DocBlock.Blockquote -> "Q"
        is DocBlock.ListItem -> "L"
        is DocBlock.CodeBlock -> "C"
        DocBlock.HorizontalRule -> "HR"
        is DocBlock.ArticleMeta -> "M"
        DocBlock.ArticleHeaderRule -> "AHR"
        DocBlock.PageBreak -> "PB"
        is DocBlock.ImageBlock -> "IMG"
        is DocBlock.EmbedBlock -> "EMB"
        is DocBlock.TableBlock -> "TBL"
    }

    internal fun extractBlockPlainText(block: DocBlock): String = when (block) {
        is DocBlock.Heading -> block.text.plainText
        is DocBlock.Paragraph -> block.text.plainText
        is DocBlock.Blockquote -> block.text.plainText
        is DocBlock.ListItem -> if (block.prefix.isNotBlank()) {
            "${block.prefix} ${block.text.plainText}"
        } else {
            block.text.plainText
        }
        is DocBlock.CodeBlock -> block.code
        is DocBlock.ArticleMeta -> block.text.plainText
        is DocBlock.EmbedBlock -> block.quoteBody?.plainText ?: block.title.orEmpty()
        is DocBlock.TableBlock -> buildString {
            val cap = block.caption?.plainText?.trim().orEmpty()
            if (cap.isNotEmpty()) append(cap)
            for (row in block.rows) {
                val line = row.cells.mapNotNull { cell ->
                    cell.text.plainText.trim().takeIf { it.isNotEmpty() }
                }.joinToString(" | ")
                if (line.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(line)
                }
            }
        }
        DocBlock.HorizontalRule,
        DocBlock.ArticleHeaderRule,
        DocBlock.PageBreak,
        is DocBlock.ImageBlock,
        -> ""
    }

    internal fun countWords(text: String): Int {
        var count = 0
        var inWord = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                inWord = true
                count++
            }
        }
        return count
    }
}
