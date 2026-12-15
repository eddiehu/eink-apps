package com.epod.reader.engine

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class RawInternalLink(
    val blockIndex: Int,
    val start: Int,
    val end: Int,
    val targetKey: String,
    val fallbackExternalUrl: String? = null,
    val isExplicitNoteref: Boolean = false,
    val isExplicitBacklink: Boolean = false,
    val inSup: Boolean = false,
    val sourceAnchorId: String? = null,
    val tableRowIndex: Int = -1,
    val tableCellIndex: Int = -1,
    val isCrossOriginFootnoteCandidate: Boolean = false,
)

data class AnchorBlockScope(
    val startBlockIndex: Int,
    val endBlockIndexExclusive: Int,
    val tag: String,
    val isExplicitFootnote: Boolean = false,
    val insideFootnotesContainer: Boolean = false,
)

data class CapturedAsideFootnote(
    val id: String,
    val blocks: List<DocBlock>,
    val internalLinks: List<RawInternalLink> = emptyList(),
    val isExplicitFootnote: Boolean = true,
)

internal data class OutOfFlowNoteTarget(
    val blocks: List<DocBlock>,
    val startBlockIndex: Int,
    val endBlockIndexExclusive: Int,
    val internalLinks: List<RawInternalLink> = emptyList(),
    val isExplicitFootnote: Boolean = true,
    val insideFootnotesContainer: Boolean = true,
)

internal data class ResolvedFootnotes(
    val blocks: List<DocBlock>,
    val footnotes: Map<String, FootnoteDefinition>,
)

internal object HtmlFootnoteExtractor {

    const val MAX_FOOTNOTES_PER_DOC = 512
    const val MAX_FOOTNOTE_BLOCKS = 16
    const val MAX_FOOTNOTE_CHARS = 8_000
    const val MAX_PILL_LABEL_CHARS = 6
    const val MAX_ASIDE_CAPTURE_BLOCKS = 512

    private val COMPACT_MARKER_REGEX = Regex(
        "^[\\[(]?(?:\\d{1,3}|[*†‡§#]{1,3}|[a-zA-Z]|[ivxIVX]{1,4})[\\]).]?$",
    )
    private val STRONG_FOOTNOTE_ID_REGEX = Regex(
        "^(?:fn(?:ref|r|note)?[:_-]?|footnote[:_-]?|endnote[:_-]?|rearnote[:_-]?|cite_note[:_-]?|ftn[:_-]?|note[:_-]?|en[:_-]?|nt[:_-]?|n)\\d*.*$",
        RegexOption.IGNORE_CASE,
    )
    private val STRICT_CROSS_ORIGIN_FOOTNOTE_FRAGMENT_REGEX = Regex(
        "^(?:footnote|fn|fnref|endnote|rearnote|cite_note|ftn)[_-]?\\d+$",
        RegexOption.IGNORE_CASE,
    )
    private val ANCHORLESS_BRACKET_DEF_REGEX = Regex("^\\s*\\[(\\d{1,2})\\][ \\t\\u00A0]+\\S")
    private val PLAIN_BRACKET_REF_REGEX = Regex("\\[(\\d{1,2})\\]")
    private val SINGLE_FOOTNOTE_PUNCT_CHARS = setOf('.', ',', ';', ':', '!', '?', '"', '\'', '”', '’', ')')
    private val NUMERIC_LABEL_REGEX = Regex("^\\d{1,3}$")
    private val BACKLINK_WORDS = setOf("↩", "↩︎", "↩️", "↑", "^", "↵", "back", "return", "back to text")
    private val NON_FOOTNOTE_ASIDE_MARKERS = setOf("sidebar", "toc", "landmarks", "page-list", "glossary", "pullquote")
    private val FOOTNOTE_ASIDE_TYPES = setOf(
        "footnote",
        "endnote",
        "rearnote",
        "footnotes",
        "endnotes",
        "rearnotes",
        "note",
        "notes",
    )
    private val FOOTNOTE_ASIDE_ROLES = setOf(
        "doc-footnote",
        "doc-endnote",
        "doc-rearnote",
        "doc-endnotes",
        "note",
    )
    private val FOOTNOTE_ASIDE_CLASSES = setOf("footnote", "endnote", "rearnote", "footnotes", "endnotes")
    private val FOOTNOTES_CONTAINER_MARKERS = setOf(
        "footnotes",
        "endnotes",
        "rearnotes",
        "doc-endnotes",
        "footnote-list",
        "endnote-list",
        "notes-list",
    )
    private val NOTEREF_TYPES = setOf("noteref", "doc-noteref")
    private val NOTEREF_CLASS_TOKENS = setOf(
        "noteref",
        "footnote-ref",
        "footnote-anchor",
        "footnote-link",
        "footnoteref",
        "endnoteref",
        "endnote-ref",
    )
    private val BACKLINK_TYPES = setOf("doc-backlink", "backlink")
    private val BACKLINK_CLASS_TOKENS = setOf(
        "footnotebacklink",
        "footnote-backlink",
        "footnote-back",
        "reversefootnote",
        "backlink",
        "endnote-backlink",
    )

    fun isStrictCrossOriginFootnoteFragment(frag: String): Boolean =
        STRICT_CROSS_ORIGIN_FOOTNOTE_FRAGMENT_REGEX.matches(frag.trim())

    fun isFootnoteAside(attrs: Map<String, String>, captureAnyIdAside: Boolean): Boolean {
        val epubTypeTokens = splitTokens(attrs["epub:type"] ?: attrs["type"])
        val roleTokens = splitTokens(attrs["role"])
        if (epubTypeTokens.any { it in NON_FOOTNOTE_ASIDE_MARKERS } ||
            roleTokens.any { it in NON_FOOTNOTE_ASIDE_MARKERS }
        ) {
            return false
        }
        if (epubTypeTokens.any { it in FOOTNOTE_ASIDE_TYPES } ||
            roleTokens.any { it in FOOTNOTE_ASIDE_ROLES }
        ) {
            return true
        }
        val classTokens = splitTokens(attrs["class"])
        val hasId = !attrs["id"].isNullOrBlank() || !attrs["name"].isNullOrBlank()
        if (hasId && classTokens.any { it in FOOTNOTE_ASIDE_CLASSES }) {
            return true
        }
        return captureAnyIdAside && hasId
    }

    fun isExplicitFootnoteElement(attrs: Map<String, String>): Boolean {
        val epubTypeTokens = splitTokens(attrs["epub:type"] ?: attrs["type"])
        val roleTokens = splitTokens(attrs["role"])
        if (epubTypeTokens.any { it in FOOTNOTE_ASIDE_TYPES } ||
            roleTokens.any { it in FOOTNOTE_ASIDE_ROLES }
        ) {
            return true
        }
        val classTokens = splitTokens(attrs["class"])
        return classTokens.any { it in FOOTNOTE_ASIDE_CLASSES }
    }

    fun isFootnotesContainer(tag: String, attrs: Map<String, String>): Boolean {
        if (tag !in CONTAINER_CANDIDATE_TAGS) return false
        val epubTypeTokens = splitTokens(attrs["epub:type"] ?: attrs["type"])
        val roleTokens = splitTokens(attrs["role"])
        val classTokens = splitTokens(attrs["class"])
        val idLower = (attrs["id"] ?: attrs["name"])?.trim()?.lowercase(Locale.US).orEmpty()
        if (epubTypeTokens.any { it in FOOTNOTES_CONTAINER_MARKERS } ||
            roleTokens.any { it in FOOTNOTES_CONTAINER_MARKERS } ||
            classTokens.any { it in FOOTNOTES_CONTAINER_MARKERS }
        ) {
            return true
        }
        return idLower in FOOTNOTES_CONTAINER_MARKERS
    }

    fun isExplicitNoterefAttr(attrs: Map<String, String>): Boolean {
        val epubTypeTokens = splitTokens(attrs["epub:type"] ?: attrs["type"])
        val roleTokens = splitTokens(attrs["role"])
        val relTokens = splitTokens(attrs["rel"])
        val classTokens = splitTokens(attrs["class"])
        return epubTypeTokens.any { it in NOTEREF_TYPES } ||
            roleTokens.any { it in NOTEREF_TYPES } ||
            "footnote" in relTokens ||
            classTokens.any { it in NOTEREF_CLASS_TOKENS }
    }

    fun isExplicitBacklinkAttr(attrs: Map<String, String>): Boolean {
        val epubTypeTokens = splitTokens(attrs["epub:type"] ?: attrs["type"])
        val roleTokens = splitTokens(attrs["role"])
        val relTokens = splitTokens(attrs["rel"])
        val classTokens = splitTokens(attrs["class"])
        return epubTypeTokens.any { it in BACKLINK_TYPES } ||
            roleTokens.any { it in BACKLINK_TYPES } ||
            "backlink" in relTokens ||
            classTokens.any { it in BACKLINK_CLASS_TOKENS }
    }

    fun normalizePillLabel(rawText: String): String {
        var s = rawText.trim()
        if (s.startsWith('[') && s.endsWith(']') && s.length > 2) {
            s = s.substring(1, s.length - 1).trim()
        } else if (s.startsWith('(') && s.endsWith(')') && s.length > 2) {
            s = s.substring(1, s.length - 1).trim()
        }
        if (s.endsWith('.') && s.length > 1) {
            s = s.dropLast(1).trim()
        }
        if (s.isEmpty()) {
            val fallback = rawText.trim()
            return fallback.take(MAX_PILL_LABEL_CHARS).ifEmpty { "*" }
        }
        return s
    }

    fun resolveArticleFootnotes(result: HtmlParseResult): ResolvedFootnotes =
        resolveFootnotes(
            blocks = result.blocks,
            internalLinks = result.internalLinks,
            anchors = result.anchors,
            anchorScopes = result.anchorScopes,
            outOfFlowTargets = result.asideFootnotes.mapValues { (_, aside) ->
                OutOfFlowNoteTarget(
                    blocks = aside.blocks,
                    startBlockIndex = 0,
                    endBlockIndexExclusive = aside.blocks.size,
                    internalLinks = aside.internalLinks,
                    isExplicitFootnote = aside.isExplicitFootnote,
                    insideFootnotesContainer = true,
                )
            },
            footnoteContainerBlockIndices = result.footnoteContainerBlockIndices,
            allowAnchorlessFallback = true,
        )

    fun resolveEpubFootnotes(
        blocks: List<DocBlock>,
        internalLinks: List<RawInternalLink>,
        anchors: Map<String, AnchorPosition>,
        anchorScopes: Map<String, AnchorBlockScope>,
        outOfFlowTargets: Map<String, OutOfFlowNoteTarget>,
        footnoteContainerBlockIndices: Set<Int>,
    ): ResolvedFootnotes =
        resolveFootnotes(
            blocks = blocks,
            internalLinks = internalLinks,
            anchors = anchors,
            anchorScopes = anchorScopes,
            outOfFlowTargets = outOfFlowTargets,
            footnoteContainerBlockIndices = footnoteContainerBlockIndices,
            allowAnchorlessFallback = false,
        )

    private data class BlockTextTargetKey(
        val blockIndex: Int,
        val tableRowIndex: Int,
        val tableCellIndex: Int,
    )

    private data class CellSpanAdditions(
        val footnotes: ArrayList<InlineFootnoteSpan> = ArrayList(),
        val restoredLinks: ArrayList<InlineLinkSpan> = ArrayList(),
        val backlinks: ArrayList<InlineBacklinkSpan> = ArrayList(),
    )

    private fun RawInternalLink.targetKey(): BlockTextTargetKey =
        BlockTextTargetKey(blockIndex, tableRowIndex, tableCellIndex)

    private fun extractTargetRichText(block: DocBlock, link: RawInternalLink): RichText? = when {
        block is DocBlock.TableBlock && link.tableRowIndex == -2 -> block.caption
        block is DocBlock.TableBlock && link.tableRowIndex >= 0 ->
            block.rows.getOrNull(link.tableRowIndex)?.cells?.getOrNull(link.tableCellIndex)?.text
        else -> extractBlockRichText(block)
    }

    private fun targetCharOffsetForLink(
        block: DocBlock,
        link: RawInternalLink,
        safeStart: Int,
    ): Int = if (block is DocBlock.TableBlock) {
        block.charOffsetForCell(link.tableRowIndex, link.tableCellIndex, safeStart)
    } else {
        safeStart
    }

    private fun isSameCellOrBlock(
        blocks: List<DocBlock>,
        link: RawInternalLink,
        linkTextLength: Int,
        targetBlockIdx: Int,
        targetCharOffset: Int?,
    ): Boolean {
        if (targetBlockIdx != link.blockIndex) return false
        val blk = blocks.getOrNull(link.blockIndex)
        if (blk !is DocBlock.TableBlock) return true
        if (targetCharOffset == null) return false
        val cellStart = blk.charOffsetForCell(link.tableRowIndex, link.tableCellIndex, 0)
        return if (linkTextLength <= 0) {
            targetCharOffset == cellStart
        } else {
            targetCharOffset in cellStart until (cellStart + linkTextLength)
        }
    }

    private fun resolveFootnotes(
        blocks: List<DocBlock>,
        internalLinks: List<RawInternalLink>,
        anchors: Map<String, AnchorPosition>,
        anchorScopes: Map<String, AnchorBlockScope>,
        outOfFlowTargets: Map<String, OutOfFlowNoteTarget>,
        footnoteContainerBlockIndices: Set<Int>,
        allowAnchorlessFallback: Boolean = false,
    ): ResolvedFootnotes {
        if (blocks.isEmpty() || (internalLinks.isEmpty() && !allowAnchorlessFallback)) {
            return ResolvedFootnotes(blocks = blocks, footnotes = emptyMap())
        }

        val footnotesMap = LinkedHashMap<String, FootnoteDefinition>()
        val additionsByBlock = HashMap<Int, HashMap<Pair<Int, Int>, CellSpanAdditions>>()

        fun additionsFor(link: RawInternalLink): CellSpanAdditions =
            additionsByBlock
                .getOrPut(link.blockIndex) { HashMap() }
                .getOrPut(link.tableRowIndex to link.tableCellIndex) { CellSpanAdditions() }

        val refAnchorBySourceId = LinkedHashMap<String, AnchorPosition>()
        val linearFootnoteBlockRangeByLinkBlock = ArrayList<IntRange>()

        // Index linear block internal links by block index for fast backlink stripping when extracting linear notes
        val linearLinksByBlock = HashMap<Int, ArrayList<RawInternalLink>>()
        for (link in internalLinks) {
            if (link.blockIndex in blocks.indices) {
                linearLinksByBlock.getOrPut(link.blockIndex) { ArrayList(2) }.add(link)
            }
        }

        // Precompute block indices that begin a distinct anchor (used to stop Priority 3 fallback slicing cleanly)
        val anchorBlockIndices = HashMap<Int, MutableList<String>>()
        for ((key, pos) in anchors) {
            anchorBlockIndices.getOrPut(pos.blockIndex) { ArrayList(2) }.add(key)
        }

        val anchorlessBlockByLinkIndex = if (allowAnchorlessFallback && internalLinks.isNotEmpty()) {
            resolveAnchorlessEndnoteMatches(
                blocks = blocks,
                internalLinks = internalLinks,
                anchors = anchors,
                anchorScopes = anchorScopes,
                outOfFlowTargets = outOfFlowTargets,
            )
        } else {
            emptyMap()
        }

        // Pass 1: resolve forward footnote references
        for ((linkIndex, link) in internalLinks.withIndex()) {
            if (link.blockIndex !in blocks.indices) continue
            val block = blocks[link.blockIndex]
            val blockText = extractTargetRichText(block, link) ?: continue
            val safeStart = link.start.coerceIn(0, blockText.length)
            val safeEnd = link.end.coerceIn(safeStart, blockText.length)
            if (safeEnd <= safeStart) continue

            val rawLinkText = blockText.plainText.substring(safeStart, safeEnd)
            val trimmedLinkText = rawLinkText.trim()
            if (trimmedLinkText.isEmpty()) continue

            if (link.isExplicitBacklink ||
                isBacklinkText(trimmedLinkText) ||
                lookupEntryWithNormalizedKeys(refAnchorBySourceId, link.targetKey) != null
            ) {
                continue
            }

            // Prose cross-origin links (e.g. <a href="https://other.com/post#footnote-1">see note</a>)
            // must never become footnote pills and must always keep their external URL.
            if (link.isCrossOriginFootnoteCandidate && !link.inSup && !isCompactMarker(trimmedLinkText)) {
                link.fallbackExternalUrl?.let { fallbackUrl ->
                    additionsFor(link).restoredLinks.add(InlineLinkSpan(safeStart, safeEnd, fallbackUrl))
                }
                continue
            }

            val outOfFlowMatch = lookupEntryWithNormalizedKeys(outOfFlowTargets, link.targetKey)
            val scopeMatch = if (outOfFlowMatch == null) {
                lookupEntryWithNormalizedKeys(anchorScopes, link.targetKey)
            } else {
                null
            }
            val anchorMatch = if (outOfFlowMatch == null) {
                lookupEntryWithNormalizedKeys(anchors, link.targetKey)
            } else {
                null
            }
            val anchorlessDefIdx = if (outOfFlowMatch == null && scopeMatch == null && anchorMatch == null) {
                anchorlessBlockByLinkIndex[linkIndex]
            } else {
                null
            }

            if (outOfFlowMatch == null && scopeMatch == null && anchorMatch == null && anchorlessDefIdx == null) {
                link.fallbackExternalUrl?.let { fallbackUrl ->
                    additionsFor(link).restoredLinks.add(InlineLinkSpan(safeStart, safeEnd, fallbackUrl))
                }
                continue
            }

            val resolvedLinearBlockIdx = when {
                outOfFlowMatch != null -> null
                scopeMatch != null && scopeMatch.value.startBlockIndex in blocks.indices -> scopeMatch.value.startBlockIndex
                anchorMatch != null && anchorMatch.value.blockIndex in blocks.indices -> anchorMatch.value.blockIndex
                anchorlessDefIdx != null && anchorlessDefIdx in blocks.indices -> anchorlessDefIdx
                else -> null
            }

            // Skip self-targeting links in the exact same block (or same table cell)
            val targetOffsetInBlock = anchorMatch?.value?.takeIf { it.blockIndex == resolvedLinearBlockIdx }?.charOffset
            if (resolvedLinearBlockIdx != null &&
                isSameCellOrBlock(blocks, link, blockText.length, resolvedLinearBlockIdx, targetOffsetInBlock)
            ) {
                link.fallbackExternalUrl?.let { fallbackUrl ->
                    additionsFor(link).restoredLinks.add(InlineLinkSpan(safeStart, safeEnd, fallbackUrl))
                }
                continue
            }

            val targetIsOutOfFlow = outOfFlowMatch != null
            val targetHasExplicitScope = scopeMatch?.value?.let {
                it.isExplicitFootnote || it.insideFootnotesContainer
            } == true
            val targetInFootnotesContainer = resolvedLinearBlockIdx != null &&
                resolvedLinearBlockIdx in footnoteContainerBlockIndices
            val targetFragmentId = extractFragmentPart(link.targetKey)
            val hasStrongFootnoteId = STRONG_FOOTNOTE_ID_REGEX.matches(targetFragmentId)
            val targetFirstBlock = resolvedLinearBlockIdx?.let { blocks[it] }
            val targetIsHeading = targetFirstBlock is DocBlock.Heading
            val looksTypographicMarker = (link.inSup || isCompactMarker(trimmedLinkText)) && !targetIsHeading

            val accepted = link.isExplicitNoteref ||
                targetIsOutOfFlow ||
                targetHasExplicitScope ||
                targetInFootnotesContainer ||
                (hasStrongFootnoteId && !targetIsHeading) ||
                looksTypographicMarker

            if (!accepted) {
                link.fallbackExternalUrl?.let { fallbackUrl ->
                    additionsFor(link).restoredLinks.add(InlineLinkSpan(safeStart, safeEnd, fallbackUrl))
                }
                continue
            }

            val rawCanonicalKey = outOfFlowMatch?.key
                ?: scopeMatch?.key
                ?: anchorMatch?.key
                ?: link.targetKey
            val baseCanonicalFnId = canonicalizeFootnoteKey(rawCanonicalKey)
            val existingForBase = footnotesMap[baseCanonicalFnId]
            val canonicalFnId = if (
                anchorlessDefIdx != null &&
                existingForBase != null &&
                existingForBase.targetBlockIndex != anchorlessDefIdx
            ) {
                canonicalizeFootnoteKey("anchorless-block-$anchorlessDefIdx")
            } else {
                baseCanonicalFnId
            }
            val pillLabel = normalizePillLabel(rawLinkText)

            val existingDef = footnotesMap[canonicalFnId]
            if (existingDef != null) {
                additionsFor(link).footnotes.add(
                    InlineFootnoteSpan(
                        start = safeStart,
                        end = safeEnd,
                        footnoteId = canonicalFnId,
                        label = pillLabel,
                    ),
                )
                link.sourceAnchorId?.let { srcKey ->
                    val pos = AnchorPosition(
                        link.blockIndex,
                        targetCharOffsetForLink(block, link, safeStart),
                    )
                    refAnchorBySourceId.putIfAbsent(srcKey, pos)
                    val canonicalSrc = canonicalizeFootnoteKey(srcKey)
                    if (canonicalSrc != srcKey) {
                        refAnchorBySourceId.putIfAbsent(canonicalSrc, pos)
                    }
                }
                continue
            }

            if (footnotesMap.size >= MAX_FOOTNOTES_PER_DOC) {
                link.fallbackExternalUrl?.let { fallbackUrl ->
                    additionsFor(link).restoredLinks.add(InlineLinkSpan(safeStart, safeEnd, fallbackUrl))
                }
                continue
            }

            val extractedParagraphs: List<RichText>
            val targetBlockIndexForJump: Int?
            val targetCharOffsetForJump: Int

            if (outOfFlowMatch != null) {
                val target = outOfFlowMatch.value
                val sliced = sliceTargetBlocks(
                    sourceBlocks = target.blocks,
                    startIdx = target.startBlockIndex,
                    endExclusive = target.endBlockIndexExclusive,
                )
                extractedParagraphs = cleanExtractedParagraphs(
                    slicedBlocks = sliced,
                    startBlockIndex = target.startBlockIndex,
                    pillLabel = pillLabel,
                    linksByBlock = target.internalLinks.groupBy { it.blockIndex },
                    sourceAnchorId = link.sourceAnchorId,
                )
                targetBlockIndexForJump = null
                targetCharOffsetForJump = 0
            } else {
                val startIdx = resolvedLinearBlockIdx ?: continue
                val endExclusive = if (anchorlessDefIdx != null) {
                    (startIdx + 1).coerceAtMost(blocks.size)
                } else {
                    resolveLinearFootnoteEndExclusive(
                        blocks = blocks,
                        startIdx = startIdx,
                        scope = scopeMatch?.value,
                        anchorScopes = anchorScopes,
                        footnoteContainerBlockIndices = footnoteContainerBlockIndices,
                        anchorBlockIndices = anchorBlockIndices,
                        targetKey = canonicalFnId,
                    )
                }
                val sliced = sliceTargetBlocks(
                    sourceBlocks = blocks,
                    startIdx = startIdx,
                    endExclusive = endExclusive,
                )
                extractedParagraphs = cleanExtractedParagraphs(
                    slicedBlocks = sliced,
                    startBlockIndex = startIdx,
                    pillLabel = pillLabel,
                    linksByBlock = linearLinksByBlock,
                    sourceAnchorId = link.sourceAnchorId,
                )
                targetBlockIndexForJump = startIdx
                targetCharOffsetForJump = anchorMatch?.value?.charOffset ?: 0
                if (endExclusive > startIdx) {
                    linearFootnoteBlockRangeByLinkBlock.add(startIdx until endExclusive)
                }
            }

            if (extractedParagraphs.isEmpty()) {
                link.fallbackExternalUrl?.let { fallbackUrl ->
                    additionsFor(link).restoredLinks.add(InlineLinkSpan(safeStart, safeEnd, fallbackUrl))
                }
                continue
            }

            footnotesMap[canonicalFnId] = FootnoteDefinition(
                id = canonicalFnId,
                label = pillLabel,
                paragraphs = extractedParagraphs,
                targetBlockIndex = targetBlockIndexForJump,
                targetCharOffset = targetCharOffsetForJump,
            )
            additionsFor(link).footnotes.add(
                InlineFootnoteSpan(
                    start = safeStart,
                    end = safeEnd,
                    footnoteId = canonicalFnId,
                    label = pillLabel,
                ),
            )
            link.sourceAnchorId?.let { srcKey ->
                val pos = AnchorPosition(
                    link.blockIndex,
                    targetCharOffsetForLink(block, link, safeStart),
                )
                refAnchorBySourceId.putIfAbsent(srcKey, pos)
                val canonicalSrc = canonicalizeFootnoteKey(srcKey)
                if (canonicalSrc != srcKey) {
                    refAnchorBySourceId.putIfAbsent(canonicalSrc, pos)
                }
            }
        }

        // Pass 2: attach InlineBacklinkSpan to backlinks inside linear note blocks
        for (link in internalLinks) {
            if (link.blockIndex !in blocks.indices) continue
            val block = blocks[link.blockIndex]
            val blockText = extractTargetRichText(block, link) ?: continue
            val safeStart = link.start.coerceIn(0, blockText.length)
            val safeEnd = link.end.coerceIn(safeStart, blockText.length)
            if (safeEnd <= safeStart) continue
            val trimmed = blockText.plainText.substring(safeStart, safeEnd).trim()
            if (trimmed.isEmpty()) continue

            val inLinearNote = link.blockIndex in footnoteContainerBlockIndices ||
                linearFootnoteBlockRangeByLinkBlock.any { link.blockIndex in it }
            val refDest = lookupEntryWithNormalizedKeys(refAnchorBySourceId, link.targetKey)?.value
            val isBacklinkCandidate = link.isExplicitBacklink ||
                isBacklinkText(trimmed) ||
                (inLinearNote && refDest != null)
            if (!isBacklinkCandidate) continue

            val dest = refDest ?: lookupEntryWithNormalizedKeys(anchors, link.targetKey)?.value
            if (dest != null &&
                dest.blockIndex in blocks.indices &&
                !isSameCellOrBlock(blocks, link, blockText.length, dest.blockIndex, dest.charOffset)
            ) {
                additionsFor(link).backlinks.add(
                    InlineBacklinkSpan(
                        start = safeStart,
                        end = safeEnd,
                        targetBlockIndex = dest.blockIndex,
                        targetCharOffset = dest.charOffset,
                    ),
                )
            } else if (link.fallbackExternalUrl != null) {
                additionsFor(link).restoredLinks.add(
                    InlineLinkSpan(safeStart, safeEnd, link.fallbackExternalUrl),
                )
            }
        }

        if (allowAnchorlessFallback) {
            resolvePlainTextBracketedFootnotes(
                blocks = blocks,
                linearLinksByBlock = linearLinksByBlock,
                linearFootnoteBlockRangeByLinkBlock = linearFootnoteBlockRangeByLinkBlock,
                footnotesMap = footnotesMap,
                additionsByBlock = additionsByBlock,
            )
            resolvePlainTextSymbolFootnotes(
                blocks = blocks,
                linearLinksByBlock = linearLinksByBlock,
                linearFootnoteBlockRangeByLinkBlock = linearFootnoteBlockRangeByLinkBlock,
                footnotesMap = footnotesMap,
                additionsByBlock = additionsByBlock,
            )
        }

        if (additionsByBlock.isEmpty()) {
            return ResolvedFootnotes(blocks = blocks, footnotes = footnotesMap)
        }

        val updatedBlocks = blocks.mapIndexed { idx, block ->
            val perBlock = additionsByBlock[idx]
            if (perBlock.isNullOrEmpty()) {
                block
            } else {
                updateBlockWithResolvedSpans(
                    block = block,
                    additionsByCell = perBlock,
                )
            }
        }
        return ResolvedFootnotes(blocks = updatedBlocks, footnotes = footnotesMap)
    }

    private data class PlainTextBracketRef(
        val blockIndex: Int,
        val matchStart: Int,
        val matchEnd: Int,
        val num: Int,
        val prevChar: Char,
        val isInSup: Boolean,
    )

    private fun resolvePlainTextBracketedFootnotes(
        blocks: List<DocBlock>,
        linearLinksByBlock: Map<Int, List<RawInternalLink>>,
        linearFootnoteBlockRangeByLinkBlock: List<IntRange>,
        footnotesMap: MutableMap<String, FootnoteDefinition>,
        additionsByBlock: MutableMap<Int, HashMap<Pair<Int, Int>, CellSpanAdditions>>,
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
            longestStrictlyIncreasingDefPairs(sortedDefs)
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

            val blockText = extractBlockRichText(block) ?: continue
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
                if (footnotesMap.size >= MAX_FOOTNOTES_PER_DOC) {
                    null
                } else {
                    val defIdx = monotonicDefs[ref.num] ?: return@run null
                    val extractedParagraphs = cleanExtractedParagraphs(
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
                .getOrPut(-1 to -1) { CellSpanAdditions() }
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

    private fun overlapsExistingBlockSpans(
        blockText: RichText,
        existingAdditions: CellSpanAdditions?,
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

    private data class PlainTextSymbolRef(
        val blockIndex: Int,
        val matchStart: Int,
        val matchEnd: Int,
        val marker: String,
    )

    private fun resolvePlainTextSymbolFootnotes(
        blocks: List<DocBlock>,
        linearLinksByBlock: Map<Int, List<RawInternalLink>>,
        linearFootnoteBlockRangeByLinkBlock: List<IntRange>,
        footnotesMap: MutableMap<String, FootnoteDefinition>,
        additionsByBlock: MutableMap<Int, HashMap<Pair<Int, Int>, CellSpanAdditions>>,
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

            val blockText = extractBlockRichText(block) ?: continue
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
                if (footnotesMap.size >= MAX_FOOTNOTES_PER_DOC) {
                    null
                } else {
                    val defIdx = defByMarker[ref.marker] ?: return@run null
                    val extractedParagraphs = cleanExtractedParagraphs(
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
                .getOrPut(-1 to -1) { CellSpanAdditions() }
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
        if (afterChar in SYMBOL_LABEL_CHARS) return null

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

    private data class UnresolvedAnchorlessRef(
        val linkIndex: Int,
        val blockIndex: Int,
        val num: Int,
    )

    private fun resolveAnchorlessEndnoteMatches(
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
            val blockText = extractTargetRichText(blocks[link.blockIndex], link) ?: continue
            val safeStart = link.start.coerceIn(0, blockText.length)
            val safeEnd = link.end.coerceIn(safeStart, blockText.length)
            if (safeEnd <= safeStart) continue

            val rawLinkText = blockText.plainText.substring(safeStart, safeEnd)
            val trimmedLinkText = rawLinkText.trim()
            if (trimmedLinkText.isEmpty()) continue
            if (link.isExplicitBacklink || isBacklinkText(trimmedLinkText)) continue
            if (link.isCrossOriginFootnoteCandidate && !link.inSup && !isCompactMarker(trimmedLinkText)) continue

            if (lookupEntryWithNormalizedKeys(outOfFlowTargets, link.targetKey) != null ||
                lookupEntryWithNormalizedKeys(anchorScopes, link.targetKey) != null ||
                lookupEntryWithNormalizedKeys(anchors, link.targetKey) != null
            ) {
                continue
            }

            val targetFragmentId = extractFragmentPart(link.targetKey)
            val hasStrongFootnoteId = STRONG_FOOTNOTE_ID_REGEX.matches(targetFragmentId)
            if (!(link.isExplicitNoteref || hasStrongFootnoteId || link.inSup || isCompactMarker(trimmedLinkText))) {
                continue
            }

            val pillLabel = normalizePillLabel(rawLinkText)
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

    private fun longestStrictlyIncreasingDefPairs(sortedByNum: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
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

    private fun resolveLinearFootnoteEndExclusive(
        blocks: List<DocBlock>,
        startIdx: Int,
        scope: AnchorBlockScope?,
        anchorScopes: Map<String, AnchorBlockScope>,
        footnoteContainerBlockIndices: Set<Int>,
        anchorBlockIndices: Map<Int, List<String>>,
        targetKey: String,
    ): Int {
        if (scope != null && scope.endBlockIndexExclusive > scope.startBlockIndex) {
            val spanLen = scope.endBlockIndexExclusive - scope.startBlockIndex
            if (spanLen <= MAX_FOOTNOTE_BLOCKS && !isBroadWrapperScope(blocks, scope, anchorScopes)) {
                return scope.endBlockIndexExclusive.coerceAtMost(blocks.size)
            }
        }

        // Priority 3 fallback: take startIdx plus continuation blocks inside footnotes container up to next anchor/break
        val maxEnd = minOf(blocks.size, startIdx + MAX_FOOTNOTE_BLOCKS)
        var end = startIdx + 1
        if (startIdx in footnoteContainerBlockIndices) {
            val targetFrag = extractFragmentPart(targetKey)
            while (end < maxEnd) {
                val blk = blocks[end]
                if (blk is DocBlock.Heading || blk is DocBlock.HorizontalRule || blk is DocBlock.PageBreak) break
                if (end !in footnoteContainerBlockIndices) break
                val blockAnchors = anchorBlockIndices[end]
                if (blockAnchors != null && blockAnchors.any { extractFragmentPart(it) != targetFrag }) {
                    break
                }
                end++
            }
        }
        return end
    }

    internal fun isBroadWrapperScopePublic(
        blocks: List<DocBlock>,
        scope: AnchorBlockScope,
        anchorScopes: Map<String, AnchorBlockScope>,
    ): Boolean = isBroadWrapperScope(blocks, scope, anchorScopes)

    private fun isBroadWrapperScope(
        blocks: List<DocBlock>,
        scope: AnchorBlockScope,
        anchorScopes: Map<String, AnchorBlockScope>,
    ): Boolean {
        if (scope.tag != "div" && scope.tag != "section" && scope.tag != "article") return false
        val start = scope.startBlockIndex.coerceAtLeast(0)
        val end = scope.endBlockIndexExclusive.coerceAtMost(blocks.size)
        for (i in start until end) {
            if (blocks[i] is DocBlock.Heading) return true
        }
        if (end - start > 1) {
            for ((_, other) in anchorScopes) {
                if (other !== scope &&
                    other.startBlockIndex > scope.startBlockIndex &&
                    other.startBlockIndex < end &&
                    other.tag in INNER_NOTE_TAGS
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun sliceTargetBlocks(
        sourceBlocks: List<DocBlock>,
        startIdx: Int,
        endExclusive: Int,
    ): List<DocBlock> {
        if (startIdx !in sourceBlocks.indices) return emptyList()
        val safeEnd = endExclusive.coerceIn(startIdx + 1, minOf(sourceBlocks.size, startIdx + MAX_FOOTNOTE_BLOCKS))
        return sourceBlocks.subList(startIdx, safeEnd)
    }

    private data class ExtractedParagraphEntry(
        val blockIndex: Int,
        val richText: RichText,
        val shiftedBlockLinks: List<RawInternalLink>,
    )

    private fun cleanExtractedParagraphs(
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
                val remaining = MAX_FOOTNOTE_CHARS - totalChars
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
                    isSymbolOnlyLabel(pillLabel) && sep !in SYMBOL_LABEL_CHARS -> {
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
        label.all { it.isDigit() || it in SYMBOL_LABEL_CHARS }

    private fun isSymbolOnlyLabel(label: String): Boolean =
        label.isNotEmpty() && label.all { it in SYMBOL_LABEL_CHARS }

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
        if (link.isExplicitBacklink || isBacklinkText(linkText)) return true
        if (!sourceAnchorId.isNullOrBlank()) {
            val targetFrag = extractFragmentPart(link.targetKey)
            val sourceFrag = extractFragmentPart(sourceAnchorId)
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

    private fun updateBlockWithResolvedSpans(
        block: DocBlock,
        additionsByCell: Map<Pair<Int, Int>, CellSpanAdditions>,
    ): DocBlock {
        fun RichText.mergeAdditions(additions: CellSpanAdditions?): RichText {
            if (additions == null) return this
            val mergedLinks = if (additions.restoredLinks.isEmpty()) {
                links
            } else {
                HtmlSocialAndMediaEmbedParser.mergeAdjacentLinks(links + additions.restoredLinks)
            }
            val mergedFootnotes = if (additions.footnotes.isEmpty()) {
                this.footnotes
            } else {
                (this.footnotes + additions.footnotes).sortedWith(compareBy<InlineFootnoteSpan> { it.start }.thenBy { it.end })
            }
            val mergedBacklinks = if (additions.backlinks.isEmpty()) {
                this.backlinks
            } else {
                (this.backlinks + additions.backlinks).sortedWith(compareBy<InlineBacklinkSpan> { it.start }.thenBy { it.end })
            }
            return copy(
                links = mergedLinks,
                footnotes = mergedFootnotes,
                backlinks = mergedBacklinks,
            )
        }
        val singleAdditions = additionsByCell[-1 to -1]
        return when (block) {
            is DocBlock.Heading -> block.copy(text = block.text.mergeAdditions(singleAdditions))
            is DocBlock.Paragraph -> block.copy(text = block.text.mergeAdditions(singleAdditions))
            is DocBlock.Blockquote -> block.copy(text = block.text.mergeAdditions(singleAdditions))
            is DocBlock.ListItem -> block.copy(text = block.text.mergeAdditions(singleAdditions))
            is DocBlock.ArticleMeta -> block.copy(text = block.text.mergeAdditions(singleAdditions))
            is DocBlock.TableBlock -> {
                val capAdd = additionsByCell[-2 to 0]
                val updatedCaption = block.caption?.mergeAdditions(capAdd)
                val updatedRows = block.rows.mapIndexed { rIdx, row ->
                    var rowModified = false
                    val newCells = row.cells.mapIndexed { cIdx, cell ->
                        val cellAdd = additionsByCell[rIdx to cIdx]
                        if (cellAdd == null) {
                            cell
                        } else {
                            rowModified = true
                            cell.copy(text = cell.text.mergeAdditions(cellAdd))
                        }
                    }
                    if (rowModified) row.copy(cells = newCells) else row
                }
                block.copy(caption = updatedCaption, rows = updatedRows)
            }
            is DocBlock.CodeBlock,
            DocBlock.HorizontalRule,
            DocBlock.ArticleHeaderRule,
            DocBlock.PageBreak,
            is DocBlock.ImageBlock,
            is DocBlock.EmbedBlock,
            -> block
        }
    }

    private fun extractBlockRichText(block: DocBlock): RichText? = when (block) {
        is DocBlock.Heading -> block.text
        is DocBlock.Paragraph -> block.text
        is DocBlock.Blockquote -> block.text
        is DocBlock.ListItem -> block.text
        is DocBlock.ArticleMeta -> block.text
        is DocBlock.TableBlock,
        is DocBlock.CodeBlock,
        DocBlock.HorizontalRule,
        DocBlock.ArticleHeaderRule,
        DocBlock.PageBreak,
        is DocBlock.ImageBlock,
        is DocBlock.EmbedBlock,
        -> null
    }

    private fun isBacklinkText(trimmed: String): Boolean {
        val norm = trimmed.lowercase(Locale.US)
            .replace("\uFE0E", "")
            .replace("\uFE0F", "")
            .trim('[', ']', '(', ')', ' ')
        return norm in BACKLINK_WORDS || trimmed.lowercase(Locale.US) in BACKLINK_WORDS
    }

    private fun isCompactMarker(trimmed: String): Boolean =
        trimmed.length <= MAX_PILL_LABEL_CHARS && COMPACT_MARKER_REGEX.matches(trimmed)

    private fun extractFragmentPart(targetKey: String): String {
        val hash = targetKey.indexOf('#')
        return if (hash >= 0) targetKey.substring(hash + 1) else targetKey
    }

    private fun canonicalizeFootnoteKey(key: String): String {
        val hash = key.indexOf('#')
        return if (hash > 0) {
            "${key.substring(0, hash).lowercase(Locale.US)}${key.substring(hash)}"
        } else {
            key
        }
    }

    private data class KeyedValue<V>(
        val key: String,
        val value: V,
    )

    private fun <V> lookupEntryWithNormalizedKeys(
        map: Map<String, V>,
        rawKey: String,
    ): KeyedValue<V>? {
        if (map.isEmpty() || rawKey.isEmpty()) return null
        val candidates = buildKeyCandidates(rawKey)
        for (cand in candidates) {
            val found = map[cand]
            if (found != null) {
                return KeyedValue(cand, found)
            }
        }
        return null
    }

    private fun buildKeyCandidates(rawKey: String): List<String> {
        val out = ArrayList<String>(6)
        out.add(rawKey)
        val hash = rawKey.indexOf('#')
        if (hash >= 0) {
            val path = rawKey.substring(0, hash)
            val frag = rawKey.substring(hash + 1)
            val decFrag = decodePercentSafe(frag)
            if (decFrag != frag) out.add("$path#$decFrag")
            val lowerPath = path.lowercase(Locale.US)
            if (lowerPath != path) {
                out.add("$lowerPath#$frag")
                if (decFrag != frag) out.add("$lowerPath#$decFrag")
            }
            val lowerFrag = decFrag.lowercase(Locale.US)
            if (lowerFrag != decFrag) {
                out.add("$path#$lowerFrag")
                if (lowerPath != path) out.add("$lowerPath#$lowerFrag")
            }
        } else {
            val dec = decodePercentSafe(rawKey)
            if (dec != rawKey) out.add(dec)
            val lower = dec.lowercase(Locale.US)
            if (lower != dec) out.add(lower)
        }
        return out
    }

    internal fun decodePercentSafe(raw: String): String =
        if (!raw.contains('%')) {
            raw
        } else {
            runCatching {
                URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            }.getOrDefault(raw)
        }

    private fun isHorizontalNoteWs(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\u00A0' || ch == '\u200B' || ch == '\r' || ch == '\n'

    private fun isTrailingBacklinkNoiseChar(ch: Char): Boolean =
        isHorizontalNoteWs(ch) || ch == '\uFE0E' || ch == '\uFE0F' || ch == ']' || ch == ')'

    private fun splitTokens(raw: String?): Set<String> =
        HtmlSocialAndMediaEmbedParser.splitClassTokens(raw)

    private val SYMBOL_LABEL_CHARS = setOf('*', '†', '‡', '§', '#')
    private val PLAIN_SYMBOL_OPENING_PUNCT_CHARS = setOf('(', '[', '“', '"', '‘', '\'', '—', '–')
    private val PLAIN_SYMBOL_SUP_FORBIDDEN_PREV_CHARS = setOf('[', ']', '\\', '*', '†', '‡')
    private val PLAIN_SYMBOL_NEXT_FORBIDDEN_CHARS = setOf('_', '(', '[', '/', '\\', '=', '+', '*', '†', '‡')
    private val CONTAINER_CANDIDATE_TAGS = setOf("div", "section", "ol", "ul", "aside")
    private val INNER_NOTE_TAGS = setOf("li", "p", "aside", "dd", "div")
}
