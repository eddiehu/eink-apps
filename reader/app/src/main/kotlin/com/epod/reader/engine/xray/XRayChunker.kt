package com.epod.reader.engine.xray

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.model.charLength

/**
 * Normalizes a [ParsedDocument] into causal narrative chunks (~3k–6k words / ~15k–28k chars)
 * aligned to TOC chapter boundaries and `PageBreak`/`HorizontalRule` scene breaks, sub-splitting
 * oversized single blocks with exact char offsets while skipping obvious front/back non-narrative
 * boilerplate and recording exact [ParsedDocument.blockStartOffsets] ranges `[startCharOffset, endCharOffset)`.
 */
object XRayChunker {

    const val DEFAULT_TARGET_MIN_WORDS = 3_000
    const val DEFAULT_TARGET_MAX_WORDS = 6_000
    const val DEFAULT_TARGET_MAX_CHARS = 28_000
    const val DEFAULT_MERGE_SHORT_CHAPTER_WORDS = 800
    const val DEFAULT_STRUCTURAL_DIVIDER_MAX_WORDS = 200
    const val DEFAULT_MIN_SECTIONS_BEFORE_MERGING = 16
    const val ACT_SIZE_BLOCKS = 8

    private const val ESTIMATED_OVERHEAD_INPUT_TOKENS_PER_BLOCK = 1_200
    private const val ESTIMATED_OUTPUT_TOKENS_PER_BLOCK = 900
    private const val MAX_BOILERPLATE_WORDS_SOFT = 1_500
    private const val FRONT_COPYRIGHT_MAX_WORDS = 600
    private const val SHORT_COPYRIGHT_MAX_WORDS = 120
    private const val MAX_SECTION_TITLE_CHARS = 80
    private const val CONTENT_HASH_SCHEMA_TAG = "xray_content_v2\n"

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val PROTECTED_NARRATIVE_PREFIXES = listOf(
        "chapter",
        "prologue",
        "preface",
        "introduction",
        "foreword",
        "epigraph",
        "epilogue",
    )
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
        "maps",
        "list of maps",
        "frontispiece",
        "colophon",
        "front matter",
        "frontmatter",
        "publication info",
        "imprint",
        "isbn",
    )
    private val UNMISTAKABLE_FRONT_PREFIXES = listOf(
        "table of contents",
        "copyright",
        "also by ",
        "books by ",
        "other books by ",
        "praise for ",
        "acclaim for ",
        "list of maps",
    )
    private val UNMISTAKABLE_BACK_TITLES = setOf(
        "author's note",
        "a note on sourcing",
        "note on sources",
        "afterword",
        "cartographic notes",
        "glossary",
        "appendix",
        "appendices",
        "notes",
        "endnotes",
        "acknowledgments",
        "acknowledgements",
        "about the author",
        "about the publisher",
        "bibliography",
        "index",
        "references",
        "copyright",
        "colophon",
        "credits",
        "permissions",
        "further reading",
        "also by",
        "books by",
        "other books by",
        "back matter",
        "backmatter",
    )
    private val UNMISTAKABLE_BACK_PREFIXES = listOf(
        "terminology of ",
        "appendix ",
        "appendix:",
        "author's note",
        "a note on sourcing",
        "note on sources",
        "afterword",
        "cartographic notes",
        "glossary",
        "acknowledgments",
        "acknowledgements",
        "about the author",
        "about the publisher",
        "also by ",
        "books by ",
        "other books by ",
        "bibliography",
        "endnotes",
        "copyright",
    )
    private val SOFT_BACK_BOILERPLATE_TITLES = setOf(
        "preview",
        "excerpt",
        "sneak peek",
        "newsletter",
    )
    private val COPYRIGHT_BODY_MARKERS = listOf(
        "all rights reserved",
        "library of congress",
        "isbn ",
        "isbn:",
        "isbn-",
        "ebook isbn",
        "published by ",
        "copyright ©",
        "copyright (c)",
        "first edition",
        "no part of this book",
        "cataloging-in-publication",
    )

    private data class PlannedSection(
        val title: String,
        val startDocBlockIndex: Int,
        val endDocBlockIndexExclusive: Int,
        val wordCount: Int,
        val charLength: Int,
        val firstBlockLocalStart: Int = 0,
        /** Exclusive end index inside `blocks[endDocBlockIndexExclusive - 1]`, or `-1` for full block end. */
        val lastBlockLocalEnd: Int = -1,
    ) {
        val isSubBlockSliced: Boolean
            get() = firstBlockLocalStart > 0 || lastBlockLocalEnd >= 0
    }

    private data class AtomicPiece(
        val startDocBlockIndex: Int,
        val endDocBlockIndexExclusive: Int,
        val wordCount: Int,
        val charLength: Int,
        val firstBlockLocalStart: Int = 0,
        val lastBlockLocalEnd: Int = -1,
    )

    private data class PlannedLayout(
        val blockTexts: Array<String>,
        val sections: List<PlannedSection>,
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

    /**
     * Lightweight indexing estimate computing exact block, word, and token counts directly from
     * block lengths and word counts without SHA-256 hashing or joined chunk string materialization.
     */
    fun estimate(
        parsedDoc: ParsedDocument,
        targetMinWords: Int = DEFAULT_TARGET_MIN_WORDS,
        targetMaxWords: Int = DEFAULT_TARGET_MAX_WORDS,
        targetMaxChars: Int = DEFAULT_TARGET_MAX_CHARS,
        mergeShortChapterWords: Int = DEFAULT_MERGE_SHORT_CHAPTER_WORDS,
        minSectionsBeforeMerging: Int = DEFAULT_MIN_SECTIONS_BEFORE_MERGING,
    ): XRayIndexingEstimate {
        if (parsedDoc.blocks.isEmpty()) {
            return XRayIndexingEstimate(0, 0, 0, 0, 0, 0)
        }
        val planned = planSections(
            parsedDoc = parsedDoc,
            targetMinWords = targetMinWords,
            targetMaxWords = targetMaxWords,
            targetMaxChars = targetMaxChars,
            mergeShortChapterWords = mergeShortChapterWords,
            minSectionsBeforeMerging = minSectionsBeforeMerging,
        )
        return buildEstimate(
            blockCount = planned.sections.size,
            totalWords = planned.sections.sumOf { it.wordCount },
            totalTextChars = planned.sections.sumOf { it.charLength },
        )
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

        val planned = planSections(
            parsedDoc = parsedDoc,
            targetMinWords = targetMinWords,
            targetMaxWords = targetMaxWords,
            targetMaxChars = targetMaxChars,
            mergeShortChapterWords = mergeShortChapterWords,
            minSectionsBeforeMerging = minSectionsBeforeMerging,
        )

        // Materialize chunks with exact ParsedDocument.blockStartOffsets mapping
        val chunks = ArrayList<XRayBlockChunk>(planned.sections.size)
        for ((idx, sec) in planned.sections.withIndex()) {
            val startBlock = sec.startDocBlockIndex.coerceIn(0, blocks.lastIndex)
            val endBlockExcl = sec.endDocBlockIndexExclusive.coerceIn(startBlock + 1, blocks.size)
            val startOffset = mapLocalToGlobalOffset(
                parsedDoc = parsedDoc,
                blockTexts = planned.blockTexts,
                blockIndex = startBlock,
                localOffset = sec.firstBlockLocalStart,
                isEndOffset = false,
            )
            val endOffset = if (sec.lastBlockLocalEnd < 0) {
                if (endBlockExcl < blocks.size) {
                    parsedDoc.blockStartOffsets[endBlockExcl]
                } else {
                    parsedDoc.totalChars
                }
            } else {
                mapLocalToGlobalOffset(
                    parsedDoc = parsedDoc,
                    blockTexts = planned.blockTexts,
                    blockIndex = endBlockExcl - 1,
                    localOffset = sec.lastBlockLocalEnd,
                    isEndOffset = true,
                )
            }.coerceAtLeast(startOffset)

            val text = materializeSectionText(planned.blockTexts, sec)
            chunks.add(
                XRayBlockChunk(
                    blockIndex = idx,
                    title = sec.title.ifBlank { "Section ${idx + 1}" },
                    startDocBlockIndex = startBlock,
                    endDocBlockIndexExclusive = endBlockExcl,
                    startCharOffset = startOffset,
                    endCharOffset = endOffset,
                    wordCount = sec.wordCount,
                    text = text,
                    actIndex = idx / ACT_SIZE_BLOCKS,
                ),
            )
        }

        val estimate = buildEstimate(
            blockCount = chunks.size,
            totalWords = chunks.sumOf { it.wordCount },
            totalTextChars = chunks.sumOf { it.text.length },
        )
        return XRayChunkedBook(
            docId = parsedDoc.docId,
            contentHash = contentHash,
            chunks = chunks,
            estimate = estimate,
        )
    }

    private fun buildEstimate(
        blockCount: Int,
        totalWords: Int,
        totalTextChars: Int,
    ): XRayIndexingEstimate {
        val estimatedInputTokens = (totalTextChars / 4) +
            blockCount * ESTIMATED_OVERHEAD_INPUT_TOKENS_PER_BLOCK
        val estimatedOutputTokens = blockCount * ESTIMATED_OUTPUT_TOKENS_PER_BLOCK
        return XRayIndexingEstimate(
            blockCount = blockCount,
            totalWords = totalWords,
            estimatedInputTokens = estimatedInputTokens,
            estimatedOutputTokens = estimatedOutputTokens,
            estimatedTotalTokens = estimatedInputTokens + estimatedOutputTokens,
            estimatedApiCalls = blockCount,
        )
    }

    private fun planSections(
        parsedDoc: ParsedDocument,
        targetMinWords: Int,
        targetMaxWords: Int,
        targetMaxChars: Int,
        mergeShortChapterWords: Int,
        minSectionsBeforeMerging: Int,
    ): PlannedLayout {
        val blocks = parsedDoc.blocks
        val safeMinWords = targetMinWords.coerceAtLeast(50)
        val safeMaxWords = targetMaxWords.coerceAtLeast(safeMinWords)
        val safeMaxChars = targetMaxChars.coerceAtLeast(1_000)

        val blockTexts = Array(blocks.size) { idx -> extractBlockPlainText(blocks[idx]) }
        val blockWords = IntArray(blocks.size) { idx -> countWords(blockTexts[idx]) }

        // 1. Partition document into initial logical sections using TOC (or PageBreaks when TOC absent)
        val rawSections = buildInitialSections(parsedDoc, blockTexts, blockWords)

        // 2. Skip obvious front/back non-narrative boilerplate BEFORE folding/splitting/coalescing
        val narrativeSections = filterBoilerplateSections(rawSections, blockTexts)

        // 2b. Fold tiny structural dividers (<200w, e.g. Part/Act/Book headers) into adjacent chapters
        val foldedSections = foldStructuralDividers(
            sections = narrativeSections,
            blocks = blocks,
            blockTexts = blockTexts,
            blockWords = blockWords,
            dividerMaxWords = DEFAULT_STRUCTURAL_DIVIDER_MAX_WORDS,
        )

        // 3. Split any oversized section along scene breaks, paragraph boundaries, or intra-block boundaries
        val splitSections = ArrayList<PlannedSection>(foldedSections.size)
        for (section in foldedSections) {
            if (section.wordCount <= safeMaxWords && section.charLength <= safeMaxChars) {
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

        return PlannedLayout(blockTexts = blockTexts, sections = coalescedSections)
    }

    private fun buildInitialSections(
        parsedDoc: ParsedDocument,
        blockTexts: Array<String>,
        blockWords: IntArray,
    ): List<PlannedSection> {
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
                boundaries.add(entry.blockIndex to sanitizeTitle(entry.title))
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

        val sections = ArrayList<PlannedSection>(boundaries.size)
        for (i in boundaries.indices) {
            val start = boundaries[i].first
            val endExcl = if (i + 1 < boundaries.size) boundaries[i + 1].first else blocks.size
            if (endExcl <= start) continue
            val words = rangeWords(blockWords, start, endExcl)
            val charLen = rangeEstimatedChars(blockTexts, start, endExcl)
            val title = boundaries[i].second.ifBlank {
                firstHeadingTitle(blocks, start, endExcl) ?: "Section ${sections.size + 1}"
            }
            sections.add(
                PlannedSection(
                    title = title,
                    startDocBlockIndex = start,
                    endDocBlockIndexExclusive = endExcl,
                    wordCount = words,
                    charLength = charLen,
                ),
            )
        }
        return sections
    }

    private fun filterBoilerplateSections(
        sections: List<PlannedSection>,
        blockTexts: Array<String>,
    ): List<PlannedSection> {
        if (sections.isEmpty()) return emptyList()
        val keep = BooleanArray(sections.size) { true }

        // Trim front boilerplate strictly from index 0 forward until first real narrative section
        var frontIdx = 0
        while (frontIdx < sections.size) {
            val sec = sections[frontIdx]
            if (isBoilerplateSection(sec, blockTexts, isFront = true)) {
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
            if (isBoilerplateSection(sec, blockTexts, isFront = false)) {
                keep[backIdx] = false
                backIdx--
            } else {
                break
            }
        }

        // Also drop purely empty (0-word) interior placeholder sections (e.g., lone cover/illustration breaks)
        val kept = ArrayList<PlannedSection>(sections.size)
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

    private fun isBoilerplateSection(
        section: PlannedSection,
        blockTexts: Array<String>,
        isFront: Boolean,
    ): Boolean {
        if (section.wordCount == 0) return true
        val normTitle = normalizeTitle(section.title)
        if (isProtectedNarrativeTitle(normTitle)) return false

        if (isFront) {
            val matchesUnmistakableFront = normTitle == "contents" ||
                UNMISTAKABLE_FRONT_PREFIXES.any { prefix ->
                    normTitle == prefix.trim() || normTitle.startsWith(prefix)
                }
            if (matchesUnmistakableFront) return true
            if (normTitle in FRONT_BOILERPLATE_TITLES && section.wordCount <= MAX_BOILERPLATE_WORDS_SOFT) {
                return true
            }
            if (section.wordCount <= FRONT_COPYRIGHT_MAX_WORDS) {
                if (hasCopyrightBodyMarker(section, blockTexts)) {
                    return true
                }
                if (normTitle.startsWith("by ") && isShortTitleListSection(section, blockTexts, normTitle)) {
                    return true
                }
            }
            return false
        }

        // Back matter (strictly backward from lastIndex, stopping at first chapter/epilogue)
        if (normTitle in UNMISTAKABLE_BACK_TITLES) return true
        if (UNMISTAKABLE_BACK_PREFIXES.any { prefix ->
                normTitle == prefix.trim() || normTitle.startsWith(prefix)
            }
        ) {
            return true
        }
        if (normTitle in SOFT_BACK_BOILERPLATE_TITLES && section.wordCount <= MAX_BOILERPLATE_WORDS_SOFT) {
            return true
        }
        if (section.wordCount <= SHORT_COPYRIGHT_MAX_WORDS && hasCopyrightBodyMarker(section, blockTexts)) {
            return true
        }
        return false
    }

    private fun isProtectedNarrativeTitle(normTitle: String): Boolean {
        if (normTitle.isEmpty()) return false
        return PROTECTED_NARRATIVE_PREFIXES.any { prefix ->
            if (normTitle == prefix) {
                true
            } else if (normTitle.startsWith(prefix) && normTitle.length > prefix.length) {
                val next = normTitle[prefix.length]
                next == ' ' || next == ':' || next == '-' || next == '—' || next == '–' || next.isDigit()
            } else {
                false
            }
        }
    }

    private fun hasCopyrightBodyMarker(
        section: PlannedSection,
        blockTexts: Array<String>,
    ): Boolean {
        for (idx in section.startDocBlockIndex until section.endDocBlockIndexExclusive) {
            val lowerBlock = blockTexts[idx].lowercase(Locale.US)
            if (COPYRIGHT_BODY_MARKERS.any { marker -> marker in lowerBlock }) {
                return true
            }
        }
        return false
    }

    private fun isShortTitleListSection(
        section: PlannedSection,
        blockTexts: Array<String>,
        normTitle: String,
    ): Boolean {
        if (section.wordCount > 250) return false
        val bodyLines = ArrayList<String>()
        var skippedHeading = false
        for (idx in section.startDocBlockIndex until section.endDocBlockIndexExclusive) {
            val raw = blockTexts[idx]
            if (raw.isBlank()) continue
            for (line in raw.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (!skippedHeading && normalizeTitle(trimmed) == normTitle) {
                    skippedHeading = true
                    continue
                }
                bodyLines.add(trimmed)
            }
        }
        if (bodyLines.isEmpty()) return true
        var totalWords = 0
        for (line in bodyLines) {
            val words = countWords(line)
            if (words > 14) return false
            totalWords += words
        }
        return (totalWords.toFloat() / bodyLines.size.toFloat()) <= 8f
    }

    /**
     * Folds tiny structural dividers (`< dividerMaxWords`, e.g. `Act I`, `Part II`, `Book One: Dune`,
     * `Epilogue: The Watchman`) forward into the immediately following chapter (even when that chapter
     * is `>= 800` words), or backward into the preceding block if a divider sits at the very end.
     *
     * Books composed exclusively of `< dividerMaxWords` sections (e.g., all-micro vignette books or
     * tiny synthetic tests) are left untouched so [coalesceMicroSections] handles them cleanly.
     */
    private fun foldStructuralDividers(
        sections: List<PlannedSection>,
        blocks: List<DocBlock>,
        blockTexts: Array<String>,
        blockWords: IntArray,
        dividerMaxWords: Int,
    ): List<PlannedSection> {
        if (sections.size <= 1 || dividerMaxWords <= 0) return sections
        if (sections.none { it.wordCount >= dividerMaxWords }) return sections

        val out = ArrayList<PlannedSection>(sections.size)
        val pendingDividers = ArrayList<PlannedSection>(2)
        var pendingWords = 0

        fun combineRun(run: List<PlannedSection>): PlannedSection {
            if (run.size == 1) return run[0]
            val start = run.first().startDocBlockIndex
            val endExcl = run.last().endDocBlockIndexExclusive
            val distinctTitles = ArrayList<String>(run.size)
            for (s in run) {
                val t = s.title.trim()
                if (t.isNotEmpty() && (distinctTitles.isEmpty() || !distinctTitles.last().equals(t, ignoreCase = true))) {
                    distinctTitles.add(t)
                }
            }
            val title = sanitizeTitle(distinctTitles.joinToString(" – "))
                .ifBlank { run.last().title }
            return PlannedSection(
                title = title,
                startDocBlockIndex = start,
                endDocBlockIndexExclusive = endExcl,
                wordCount = rangeWords(blockWords, start, endExcl),
                charLength = rangeEstimatedChars(blockTexts, start, endExcl),
            )
        }

        for (sec in sections) {
            val isDivider = sec.wordCount < dividerMaxWords && !sec.isSubBlockSliced
            if (isDivider) {
                val canJoinPending = pendingDividers.isEmpty() || (
                    pendingWords + sec.wordCount < dividerMaxWords &&
                        onlyNonNarrativeBetween(blocks, pendingDividers.last().endDocBlockIndexExclusive, sec.startDocBlockIndex)
                    )
                if (!canJoinPending) {
                    out.addAll(pendingDividers)
                    pendingDividers.clear()
                    pendingWords = 0
                }
                pendingDividers.add(sec)
                pendingWords += sec.wordCount
            } else {
                if (pendingDividers.isNotEmpty()) {
                    val canFoldForward = !sec.isSubBlockSliced &&
                        onlyNonNarrativeBetween(blocks, pendingDividers.last().endDocBlockIndexExclusive, sec.startDocBlockIndex)
                    if (canFoldForward) {
                        val combined = ArrayList<PlannedSection>(pendingDividers.size + 1)
                        combined.addAll(pendingDividers)
                        combined.add(sec)
                        out.add(combineRun(combined))
                    } else {
                        out.addAll(pendingDividers)
                        out.add(sec)
                    }
                    pendingDividers.clear()
                    pendingWords = 0
                } else {
                    out.add(sec)
                }
            }
        }

        if (pendingDividers.isNotEmpty()) {
            val prev = out.lastOrNull()
            val canFoldBackward = prev != null &&
                !prev.isSubBlockSliced &&
                onlyNonNarrativeBetween(blocks, prev.endDocBlockIndexExclusive, pendingDividers.first().startDocBlockIndex)
            if (canFoldBackward) {
                val combined = ArrayList<PlannedSection>(1 + pendingDividers.size)
                combined.add(out.removeAt(out.lastIndex))
                combined.addAll(pendingDividers)
                out.add(combineRun(combined))
            } else {
                out.addAll(pendingDividers)
            }
        }
        return out
    }

    private fun splitOversizedSection(
        section: PlannedSection,
        blocks: List<DocBlock>,
        blockTexts: Array<String>,
        blockWords: IntArray,
        targetMinWords: Int,
        targetMaxWords: Int,
        targetMaxChars: Int,
    ): List<PlannedSection> {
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

        // 2. Sub-split any individual scene run (or single oversized DocBlock) exceeding caps
        val atomicPieces = ArrayList<AtomicPiece>(sceneRanges.size)
        val preferredSplitWords = ((targetMinWords + targetMaxWords) / 2)
            .coerceIn(targetMinWords, targetMaxWords)
        for (range in sceneRanges) {
            val runWords = rangeWords(blockWords, range.first, range.last + 1)
            val runChars = rangeEstimatedChars(blockTexts, range.first, range.last + 1)
            if (runWords <= targetMaxWords && runChars <= targetMaxChars) {
                atomicPieces.add(
                    AtomicPiece(
                        startDocBlockIndex = range.first,
                        endDocBlockIndexExclusive = range.last + 1,
                        wordCount = runWords,
                        charLength = runChars,
                    ),
                )
            } else {
                var subStart = range.first
                var accWords = 0
                var accChars = 0
                for (bIdx in range.first..range.last) {
                    val text = blockTexts[bIdx]
                    val bw = blockWords[bIdx]
                    val rawLen = text.length

                    // Single DocBlock itself exceeds max chars or max words: sub-split cleanly at text boundaries
                    if (rawLen > targetMaxChars || bw > targetMaxWords) {
                        if (subStart < bIdx && (accWords > 0 || accChars > 0)) {
                            atomicPieces.add(
                                AtomicPiece(
                                    startDocBlockIndex = subStart,
                                    endDocBlockIndexExclusive = bIdx,
                                    wordCount = accWords,
                                    charLength = accChars,
                                ),
                            )
                        }
                        atomicPieces.addAll(
                            splitSingleOversizedBlock(
                                blockIndex = bIdx,
                                text = text,
                                targetMaxWords = targetMaxWords,
                                targetMaxChars = targetMaxChars,
                            ),
                        )
                        subStart = bIdx + 1
                        accWords = 0
                        accChars = 0
                        continue
                    }

                    val bc = if (rawLen > 0) rawLen + if (accChars > 0) 2 else 0 else 0
                    val wouldOverflowHard = accWords > 0 &&
                        (accWords + bw > targetMaxWords || accChars + bc > targetMaxChars)
                    val hitPreferredSplit = accWords >= preferredSplitWords && bw > 0
                    if (wouldOverflowHard || hitPreferredSplit) {
                        atomicPieces.add(
                            AtomicPiece(
                                startDocBlockIndex = subStart,
                                endDocBlockIndexExclusive = bIdx,
                                wordCount = accWords,
                                charLength = accChars,
                            ),
                        )
                        subStart = bIdx
                        accWords = bw
                        accChars = rawLen
                    } else {
                        accWords += bw
                        accChars += bc
                    }
                }
                if (subStart <= range.last) {
                    atomicPieces.add(
                        AtomicPiece(
                            startDocBlockIndex = subStart,
                            endDocBlockIndexExclusive = range.last + 1,
                            wordCount = accWords,
                            charLength = accChars,
                        ),
                    )
                }
            }
        }
        if (atomicPieces.isEmpty()) return listOf(section)

        // 3. Pack atomic pieces greedily into balanced chunks <= targetMaxWords & <= targetMaxChars
        val packed = ArrayList<AtomicPiece>(atomicPieces.size)
        var cur = atomicPieces.first()
        for (i in 1 until atomicPieces.size) {
            val next = atomicPieces[i]
            val canJoinRange = cur.endDocBlockIndexExclusive <= next.startDocBlockIndex &&
                onlyNonNarrativeBetween(blocks, cur.endDocBlockIndexExclusive, next.startDocBlockIndex) &&
                cur.lastBlockLocalEnd < 0 &&
                next.firstBlockLocalStart == 0
            val sep = if (cur.charLength > 0 && next.charLength > 0) 2 else 0
            val combinedWords = cur.wordCount + next.wordCount
            val combinedChars = cur.charLength + next.charLength + sep
            if (canJoinRange &&
                (cur.wordCount == 0 || (combinedWords <= targetMaxWords && combinedChars <= targetMaxChars))
            ) {
                cur = AtomicPiece(
                    startDocBlockIndex = cur.startDocBlockIndex,
                    endDocBlockIndexExclusive = next.endDocBlockIndexExclusive,
                    wordCount = combinedWords,
                    charLength = combinedChars,
                    firstBlockLocalStart = cur.firstBlockLocalStart,
                    lastBlockLocalEnd = next.lastBlockLocalEnd,
                )
            } else {
                packed.add(cur)
                cur = next
            }
        }
        packed.add(cur)

        if (packed.size == 1 && !packed[0].let { it.firstBlockLocalStart > 0 || it.lastBlockLocalEnd >= 0 }) {
            return listOf(section)
        }
        val out = ArrayList<PlannedSection>(packed.size)
        for ((partIdx, piece) in packed.withIndex()) {
            if (piece.wordCount <= 0) continue
            val partTitle = if (packed.size == 1) {
                section.title
            } else {
                "${section.title} (Part ${partIdx + 1})"
            }
            val exactCharLen = computeSectionCharLength(
                blockTexts = blockTexts,
                startBlock = piece.startDocBlockIndex,
                endBlockExcl = piece.endDocBlockIndexExclusive,
                firstBlockLocalStart = piece.firstBlockLocalStart,
                lastBlockLocalEnd = piece.lastBlockLocalEnd,
            )
            out.add(
                PlannedSection(
                    title = partTitle,
                    startDocBlockIndex = piece.startDocBlockIndex,
                    endDocBlockIndexExclusive = piece.endDocBlockIndexExclusive,
                    wordCount = piece.wordCount,
                    charLength = exactCharLen,
                    firstBlockLocalStart = piece.firstBlockLocalStart,
                    lastBlockLocalEnd = piece.lastBlockLocalEnd,
                ),
            )
        }
        return if (out.isEmpty()) listOf(section) else out
    }

    private fun splitSingleOversizedBlock(
        blockIndex: Int,
        text: String,
        targetMaxWords: Int,
        targetMaxChars: Int,
    ): List<AtomicPiece> {
        val len = text.length
        if (len == 0) return emptyList()
        val pieces = ArrayList<AtomicPiece>((len / targetMaxChars).coerceAtLeast(2) + 1)
        var cursor = 0
        while (cursor < len) {
            val wordScan = scanWordBudgetEnd(text, cursor, targetMaxWords, maxEnd = minOf(cursor + targetMaxChars, len))
            val remainingFitsChars = (len - cursor) <= targetMaxChars
            if (remainingFitsChars && !wordScan.exceededWordCap) {
                val (trimLen, words) = measureTrimmedSlice(text, cursor, len)
                if (words > 0) {
                    pieces.add(
                        AtomicPiece(
                            startDocBlockIndex = blockIndex,
                            endDocBlockIndexExclusive = blockIndex + 1,
                            wordCount = words,
                            charLength = trimLen,
                            firstBlockLocalStart = cursor,
                            lastBlockLocalEnd = -1,
                        ),
                    )
                }
                break
            }

            val hardEnd = minOf(cursor + targetMaxChars, wordScan.cappedEnd, len).coerceAtLeast(cursor + 1)
            val cut = findNaturalSplitBoundary(text, cursor, hardEnd)
            val effectiveCut = cut.coerceIn(cursor + 1, len)
            val (trimLen, words) = measureTrimmedSlice(text, cursor, effectiveCut)
            if (words > 0) {
                pieces.add(
                    AtomicPiece(
                        startDocBlockIndex = blockIndex,
                        endDocBlockIndexExclusive = blockIndex + 1,
                        wordCount = words,
                        charLength = trimLen,
                        firstBlockLocalStart = cursor,
                        lastBlockLocalEnd = if (effectiveCut >= len) -1 else effectiveCut,
                    ),
                )
            }
            cursor = effectiveCut
        }
        return pieces
    }

    private data class WordBudgetScan(
        val cappedEnd: Int,
        val exceededWordCap: Boolean,
    )

    private fun scanWordBudgetEnd(
        text: String,
        start: Int,
        maxWords: Int,
        maxEnd: Int,
    ): WordBudgetScan {
        var words = 0
        var inWord = false
        var endAfterMaxWord = maxEnd
        var idx = start
        while (idx < maxEnd) {
            val ch = text[idx]
            if (ch.isWhitespace()) {
                if (inWord && words == maxWords) {
                    endAfterMaxWord = idx
                }
                inWord = false
            } else if (!inWord) {
                if (words >= maxWords) {
                    return WordBudgetScan(
                        cappedEnd = endAfterMaxWord.coerceAtLeast(start + 1),
                        exceededWordCap = true,
                    )
                }
                inWord = true
                words++
            }
            idx++
        }
        return WordBudgetScan(cappedEnd = maxEnd, exceededWordCap = false)
    }

    private fun findNaturalSplitBoundary(
        text: String,
        start: Int,
        hardEnd: Int,
    ): Int {
        if (hardEnd >= text.length) return text.length
        val minSplit = start + ((hardEnd - start) / 2).coerceAtLeast(1)

        // 1. Prefer newline boundary within [minSplit, hardEnd)
        for (i in (hardEnd - 1) downTo minSplit) {
            if (text[i] == '\n') {
                return i + 1
            }
        }

        // 2. Prefer sentence boundary ('.', '!', '?') followed by whitespace
        if (hardEnd < text.length && isSentencePunct(text[hardEnd - 1]) && text[hardEnd].isWhitespace()) {
            return hardEnd
        }
        for (i in (hardEnd - 2) downTo minSplit) {
            if (isSentencePunct(text[i]) && text[i + 1].isWhitespace()) {
                return i + 2
            }
        }

        // 3. Prefer whitespace boundary
        if (text[hardEnd].isWhitespace()) {
            return hardEnd
        }
        for (i in (hardEnd - 1) downTo minSplit) {
            if (text[i].isWhitespace()) {
                return i + 1
            }
        }

        // 4. Hard fallback when no whitespace/punctuation exists in the window
        return hardEnd
    }

    private fun isSentencePunct(ch: Char): Boolean = ch == '.' || ch == '!' || ch == '?'

    private fun measureTrimmedSlice(text: String, start: Int, end: Int): Pair<Int, Int> {
        var s = start
        var e = end
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        if (s >= e) return 0 to 0
        return (e - s) to countWordsRange(text, s, e)
    }

    private fun coalesceMicroSections(
        sections: List<PlannedSection>,
        blocks: List<DocBlock>,
        blockTexts: Array<String>,
        blockWords: IntArray,
        mergeShortChapterWords: Int,
        targetMinWords: Int,
        targetMaxWords: Int,
        targetMaxChars: Int,
    ): List<PlannedSection> {
        if (sections.size <= 1) return sections
        val merged = ArrayList<PlannedSection>(sections.size)
        var i = 0
        while (i < sections.size) {
            val first = sections[i]
            if (first.wordCount >= mergeShortChapterWords || first.isSubBlockSliced) {
                merged.add(first)
                i++
                continue
            }
            val accStart = first.startDocBlockIndex
            var accEndExcl = first.endDocBlockIndexExclusive
            var accWords = first.wordCount
            var accChars = first.charLength
            var lastTitle = first.title
            var j = i + 1
            while (j < sections.size) {
                val next = sections[j]
                if (next.wordCount >= mergeShortChapterWords || next.isSubBlockSliced) break
                if (!onlyNonNarrativeBetween(blocks, accEndExcl, next.startDocBlockIndex)) break
                val combinedWords = accWords + next.wordCount
                val combinedChars = accChars + next.charLength + 2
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
                val words = rangeWords(blockWords, accStart, accEndExcl)
                val charLen = rangeEstimatedChars(blockTexts, accStart, accEndExcl)
                val title = if (first.title == lastTitle) {
                    first.title
                } else {
                    "${first.title} – $lastTitle"
                }
                merged.add(
                    PlannedSection(
                        title = title,
                        startDocBlockIndex = accStart,
                        endDocBlockIndexExclusive = accEndExcl,
                        wordCount = words,
                        charLength = charLen,
                    ),
                )
            }
            i = j
        }
        return merged
    }

    private fun mapLocalToGlobalOffset(
        parsedDoc: ParsedDocument,
        blockTexts: Array<String>,
        blockIndex: Int,
        localOffset: Int,
        isEndOffset: Boolean,
    ): Int {
        val blocks = parsedDoc.blocks
        val clampedIdx = blockIndex.coerceIn(0, blocks.lastIndex)
        val blockStart = parsedDoc.blockStartOffsets[clampedIdx]
        val blockEnd = if (clampedIdx + 1 < blocks.size) {
            parsedDoc.blockStartOffsets[clampedIdx + 1]
        } else {
            parsedDoc.totalChars
        }.coerceAtLeast(blockStart)
        val textLen = blockTexts[clampedIdx].length
        if (localOffset <= 0) {
            return if (isEndOffset && localOffset < 0) blockEnd else blockStart
        }
        if (textLen <= 0 || localOffset >= textLen) {
            return blockEnd
        }
        val blockSpan = blockEnd - blockStart
        if (blockSpan == textLen) {
            return blockStart + localOffset
        }
        val scaled = ((localOffset.toLong() * blockSpan.toLong()) / textLen.toLong()).toInt()
        return (blockStart + scaled.coerceIn(0, blockSpan)).coerceIn(blockStart, blockEnd)
    }

    private fun computeSectionCharLength(
        blockTexts: Array<String>,
        startBlock: Int,
        endBlockExcl: Int,
        firstBlockLocalStart: Int,
        lastBlockLocalEnd: Int,
    ): Int {
        if (startBlock >= endBlockExcl) return 0
        if (startBlock == endBlockExcl - 1) {
            val raw = blockTexts[startBlock]
            val end = if (lastBlockLocalEnd < 0) raw.length else lastBlockLocalEnd.coerceIn(firstBlockLocalStart, raw.length)
            return if (firstBlockLocalStart == 0 && lastBlockLocalEnd < 0) {
                raw.length
            } else {
                measureTrimmedSlice(raw, firstBlockLocalStart, end).first
            }
        }
        var total = 0
        for (idx in startBlock until endBlockExcl) {
            val raw = blockTexts[idx]
            val segLen = when {
                idx == startBlock && firstBlockLocalStart > 0 ->
                    measureTrimmedSlice(raw, firstBlockLocalStart, raw.length).first
                idx == endBlockExcl - 1 && lastBlockLocalEnd >= 0 ->
                    measureTrimmedSlice(raw, 0, lastBlockLocalEnd.coerceIn(0, raw.length)).first
                else -> raw.length
            }
            if (segLen > 0) {
                if (total > 0) total += 2
                total += segLen
            }
        }
        return total
    }

    private fun materializeSectionText(
        blockTexts: Array<String>,
        section: PlannedSection,
    ): String {
        val start = section.startDocBlockIndex
        val endExcl = section.endDocBlockIndexExclusive
        if (start >= endExcl) return ""
        if (start == endExcl - 1) {
            val raw = blockTexts[start]
            if (!section.isSubBlockSliced) return raw
            val end = if (section.lastBlockLocalEnd < 0) {
                raw.length
            } else {
                section.lastBlockLocalEnd.coerceIn(section.firstBlockLocalStart, raw.length)
            }
            return raw.substring(section.firstBlockLocalStart, end).trim()
        }
        val sb = StringBuilder(section.charLength.coerceAtLeast(64))
        for (idx in start until endExcl) {
            val raw = blockTexts[idx]
            val seg = when {
                idx == start && section.firstBlockLocalStart > 0 ->
                    raw.substring(section.firstBlockLocalStart).trim()
                idx == endExcl - 1 && section.lastBlockLocalEnd >= 0 ->
                    raw.substring(0, section.lastBlockLocalEnd.coerceIn(0, raw.length)).trim()
                else -> raw
            }
            if (seg.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append(seg)
            }
        }
        return sb.toString()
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
                val cleaned = sanitizeTitle(blk.text.plainText)
                if (cleaned.isNotEmpty()) return cleaned
            }
        }
        return null
    }

    internal fun sanitizeTitle(raw: String): String =
        raw.replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
            .replace(WHITESPACE_REGEX, " ")
            .take(MAX_SECTION_TITLE_CHARS)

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
        raw.replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .trim()
            .lowercase(Locale.US)
            .replace(WHITESPACE_REGEX, " ")
            .trimEnd(':', '.', '—', '–', '-')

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

    internal fun countWords(text: String): Int = countWordsRange(text, 0, text.length)

    private fun countWordsRange(text: String, start: Int, end: Int): Int {
        var count = 0
        var inWord = false
        for (i in start until end) {
            if (text[i].isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                inWord = true
                count++
            }
        }
        return count
    }
}
