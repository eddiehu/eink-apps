package com.epod.reader.engine.html

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import com.epod.reader.engine.model.AnchorPosition
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.FootnoteDefinition
import com.epod.reader.engine.model.InlineBacklinkSpan
import com.epod.reader.engine.model.InlineFootnoteSpan
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.RichText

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
    private val CONTAINER_CANDIDATE_TAGS = setOf("div", "section", "ol", "ul", "aside")
    private val INNER_NOTE_TAGS = setOf("li", "p", "aside", "dd", "div")

    internal data class CellSpanAdditions(
        val footnotes: ArrayList<InlineFootnoteSpan> = ArrayList(),
        val restoredLinks: ArrayList<InlineLinkSpan> = ArrayList(),
        val backlinks: ArrayList<InlineBacklinkSpan> = ArrayList(),
    )

    internal data class KeyedValue<V>(
        val key: String,
        val value: V,
    )

    fun isStrictCrossOriginFootnoteFragment(frag: String): Boolean =
        STRICT_CROSS_ORIGIN_FOOTNOTE_FRAGMENT_REGEX.matches(frag.trim())

    internal fun isStrongFootnoteId(fragmentId: String): Boolean =
        STRONG_FOOTNOTE_ID_REGEX.matches(fragmentId)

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

    internal fun extractTargetRichText(block: DocBlock, link: RawInternalLink): RichText? = when {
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
            AnchorlessEndnoteMatcher.resolveAnchorlessEndnoteMatches(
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
            val hasStrongFootnoteId = isStrongFootnoteId(targetFragmentId)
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
                extractedParagraphs = FootnoteRichTextCleaner.cleanExtractedParagraphs(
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
                extractedParagraphs = FootnoteRichTextCleaner.cleanExtractedParagraphs(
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
            PlainTextFootnoteResolver.resolvePlainTextBracketedFootnotes(
                blocks = blocks,
                linearLinksByBlock = linearLinksByBlock,
                linearFootnoteBlockRangeByLinkBlock = linearFootnoteBlockRangeByLinkBlock,
                footnotesMap = footnotesMap,
                additionsByBlock = additionsByBlock,
            )
            PlainTextFootnoteResolver.resolvePlainTextSymbolFootnotes(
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

    internal fun extractBlockRichText(block: DocBlock): RichText? = when (block) {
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

    internal fun isBacklinkText(trimmed: String): Boolean {
        val norm = trimmed.lowercase(Locale.US)
            .replace("\uFE0E", "")
            .replace("\uFE0F", "")
            .trim('[', ']', '(', ')', ' ')
        return norm in BACKLINK_WORDS || trimmed.lowercase(Locale.US) in BACKLINK_WORDS
    }

    internal fun isCompactMarker(trimmed: String): Boolean =
        trimmed.length <= MAX_PILL_LABEL_CHARS && COMPACT_MARKER_REGEX.matches(trimmed)

    internal fun extractFragmentPart(targetKey: String): String {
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

    internal fun <V> lookupEntryWithNormalizedKeys(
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

    private fun splitTokens(raw: String?): Set<String> =
        HtmlSocialAndMediaEmbedParser.splitClassTokens(raw)
}
