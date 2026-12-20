package com.epod.reader.engine

import com.epod.reader.data.ReadingSessionHistoryEntity
import com.epod.reader.data.XRayAliasMergeRow
import com.epod.reader.data.XRayBlockSummary
import com.epod.reader.data.XRayBookIndexStatus
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.data.XRayEntityAliasRow
import com.epod.reader.data.XRayEntityCard
import com.epod.reader.data.XRayEntityCategory
import com.epod.reader.data.XRayEntityDeltaRow
import com.epod.reader.data.XRayEntityRow
import com.epod.reader.data.XRayEntityTimelineEntry
import com.epod.reader.data.XRayMentionExcerpt
import com.epod.reader.data.XRayRecapSnapshot
import com.epod.reader.data.XRaySessionRecapRange
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure-Kotlin (<50 ms) offline X-Ray spoiler cutoff, causal entity graph resolver,
 * page entity matcher, prior-mention excerpt extractor, and exact char-offset slicer.
 *
 * All offset slicing uses [ParsedDocument.findBlockAndLocalOffset] and
 * [ParsedDocument.blockStartOffsets] directly—never slicing a joined full-book string.
 */
object XRayLocalSearch {

    private const val DEFAULT_MAX_EXCERPTS = 8
    private const val DEFAULT_SNIPPET_RADIUS_CHARS = 110
    private const val DEFAULT_MAX_SLICE_CHARS = 24_000

    fun computeCutoffBlockExclusive(
        blocks: List<XRayBlockSummary>,
        leftPageStartCharOffset: Int,
        isFinishedBook: Boolean,
    ): Int {
        if (blocks.isEmpty()) return 0
        if (isFinishedBook) return blocks.size
        val safeOffset = leftPageStartCharOffset.coerceAtLeast(0)
        return blocks.count { it.endCharOffset <= safeOffset }
    }

    fun computeEffectiveCutoff(
        cutoffBlockExclusive: Int,
        completedBlocks: Int,
    ): Int = minOf(cutoffBlockExclusive, completedBlocks).coerceAtLeast(0)

    /**
     * Resolves visible entity cards strictly for `blockIndex < effectiveCutoff`:
     * - Entity rows included iff `firstBlockIndex < effectiveCutoff`.
     * - Aliases included iff `firstBlockIndex < effectiveCutoff`.
     * - Deltas included iff `blockIndex < effectiveCutoff`.
     * - Transitive alias merges applied iff `revealedAtBlock < effectiveCutoff` with a visited-set
     *   cycle guard so corrupted or cyclic edges never loop or throw.
     * - Root entity's `canonicalName` remains immutable from `xray_entities` at `firstBlockIndex`.
     */
    fun resolveVisibleEntities(
        entities: List<XRayEntityRow>,
        aliases: List<XRayEntityAliasRow>,
        deltas: List<XRayEntityDeltaRow>,
        aliasMerges: List<XRayAliasMergeRow>,
        blocksByIndex: Map<Int, XRayBlockSummary>,
        effectiveCutoff: Int,
    ): List<XRayEntityCard> {
        if (effectiveCutoff <= 0 || entities.isEmpty()) return emptyList()

        val visibleById = LinkedHashMap<String, XRayEntityRow>()
        for (entity in entities) {
            if (entity.firstBlockIndex < effectiveCutoff) {
                visibleById[entity.entityId] = entity
            }
        }
        if (visibleById.isEmpty()) return emptyList()

        // Active directed merge edges: sourceEntityId -> targetEntityId (earliest reveal wins)
        val parentMap = LinkedHashMap<String, String>()
        val sortedMerges = aliasMerges
            .filter {
                it.revealedAtBlock < effectiveCutoff &&
                    it.sourceEntityId != it.targetEntityId &&
                    it.sourceEntityId in visibleById &&
                    it.targetEntityId in visibleById
            }
            .sortedWith(compareBy<XRayAliasMergeRow> { it.revealedAtBlock }.thenBy { it.targetEntityId })
        for (merge in sortedMerges) {
            parentMap.putIfAbsent(merge.sourceEntityId, merge.targetEntityId)
        }

        val resolvedRootCache = HashMap<String, String>(visibleById.size)
        fun resolveRoot(startId: String): String {
            resolvedRootCache[startId]?.let { return it }
            val path = ArrayList<String>()
            val visited = HashSet<String>()
            var cur = startId
            while (true) {
                if (!visited.add(cur)) {
                    // Cycle detected: pick deterministic oldest member of the cycle as root
                    val cycleStart = path.indexOf(cur).coerceAtLeast(0)
                    val cycleMembers = path.subList(cycleStart, path.size)
                    val deterministicRoot = cycleMembers.minWith(
                        compareBy<String> { visibleById[it]?.firstBlockIndex ?: Int.MAX_VALUE }
                            .thenBy { it },
                    )
                    for (node in path) {
                        resolvedRootCache[node] = deterministicRoot
                    }
                    return deterministicRoot
                }
                path.add(cur)
                val next = parentMap[cur]
                if (next == null || next !in visibleById) {
                    for (node in path) {
                        resolvedRootCache[node] = cur
                    }
                    return cur
                }
                resolvedRootCache[next]?.let { cached ->
                    for (node in path) {
                        resolvedRootCache[node] = cached
                    }
                    return cached
                }
                cur = next
            }
        }

        // Group visible entities by resolved canonical root
        val membersByRoot = LinkedHashMap<String, MutableList<XRayEntityRow>>()
        for (entity in visibleById.values) {
            val rootId = resolveRoot(entity.entityId)
            membersByRoot.getOrPut(rootId) { ArrayList() }.add(entity)
        }

        // Group visible aliases by resolved root
        val aliasesByRoot = HashMap<String, LinkedHashMap<String, String>>()
        for (aliasRow in aliases) {
            if (aliasRow.firstBlockIndex >= effectiveCutoff) continue
            if (aliasRow.entityId !in visibleById) continue
            val rootId = resolveRoot(aliasRow.entityId)
            val clean = aliasRow.alias.trim()
            if (clean.isEmpty()) continue
            val map = aliasesByRoot.getOrPut(rootId) { LinkedHashMap() }
            map.putIfAbsent(clean.lowercase(Locale.US), clean)
        }

        // Group visible deltas by resolved root
        val deltasByRoot = HashMap<String, MutableList<XRayEntityDeltaRow>>()
        for (delta in deltas) {
            if (delta.blockIndex >= effectiveCutoff) continue
            if (delta.entityId !in visibleById) continue
            val rootId = resolveRoot(delta.entityId)
            deltasByRoot.getOrPut(rootId) { ArrayList() }.add(delta)
        }

        val cards = ArrayList<XRayEntityCard>(membersByRoot.size)
        for ((rootId, members) in membersByRoot) {
            val rootEntity = visibleById[rootId] ?: continue
            val canonicalName = rootEntity.canonicalName.trim()
            val canonicalLower = canonicalName.lowercase(Locale.US)

            val aliasMap = aliasesByRoot[rootId] ?: LinkedHashMap()
            // Merged non-root members contribute their canonical names as revealed aliases
            for (member in members) {
                if (member.entityId != rootId) {
                    val memberName = member.canonicalName.trim()
                    if (memberName.isNotEmpty()) {
                        aliasMap.putIfAbsent(memberName.lowercase(Locale.US), memberName)
                    }
                }
            }
            aliasMap.remove(canonicalLower)

            val rawDeltas = deltasByRoot[rootId].orEmpty()
            val byBlock = LinkedHashMap<Int, MutableList<XRayEntityDeltaRow>>()
            for (d in rawDeltas.sortedBy { it.blockIndex }) {
                byBlock.getOrPut(d.blockIndex) { ArrayList() }.add(d)
            }
            val timeline = byBlock.entries
                .sortedByDescending { it.key }
                .map { (blockIdx, blockDeltas) ->
                    val preferred = blockDeltas.firstOrNull { it.entityId == rootId } ?: blockDeltas.last()
                    val combinedEvent = blockDeltas
                        .map { it.eventInBlock.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .joinToString(" ")
                    val bestBio = preferred.bioSnapshot.trim().ifEmpty {
                        blockDeltas.lastOrNull { it.bioSnapshot.isNotBlank() }?.bioSnapshot?.trim().orEmpty()
                    }
                    val blockTitle = blocksByIndex[blockIdx]?.title ?: "Section ${blockIdx + 1}"
                    XRayEntityTimelineEntry(
                        blockIndex = blockIdx,
                        blockTitle = blockTitle,
                        bioSnapshot = bestBio,
                        eventInBlock = combinedEvent,
                    )
                }

            val firstBlock = members.minOf { it.firstBlockIndex }
            val lastSeen = timeline.firstOrNull()?.blockIndex ?: firstBlock
            val latestBio = timeline.firstOrNull { it.bioSnapshot.isNotBlank() }?.bioSnapshot.orEmpty()

            cards.add(
                XRayEntityCard(
                    entityId = rootId,
                    category = XRayEntityCategory.fromStorageOrDefault(rootEntity.category),
                    canonicalName = canonicalName,
                    aliases = aliasMap.values.toList(),
                    firstBlockIndex = firstBlock,
                    latestBio = latestBio,
                    timeline = timeline,
                    lastSeenBlockIndex = lastSeen,
                ),
            )
        }

        return cards.sortedWith(
            compareByDescending<XRayEntityCard> { it.lastSeenBlockIndex }
                .thenByDescending { it.timeline.size }
                .thenBy { it.canonicalName.lowercase(Locale.US) },
        )
    }

    /**
     * Matches visible entities (by canonical name or any visible alias) appearing in [pageText]
     * with case-insensitive word-boundary checks, ordered by first appearance on the page.
     */
    fun matchEntitiesOnPage(
        pageText: String,
        visibleEntities: List<XRayEntityCard>,
    ): List<XRayEntityCard> {
        if (pageText.isBlank() || visibleEntities.isEmpty()) return emptyList()
        val lowerPage = pageText.lowercase(Locale.US)
        val matched = ArrayList<Triple<Int, Int, XRayEntityCard>>()
        for (card in visibleEntities) {
            var earliestPos = Int.MAX_VALUE
            var bestLen = 0
            val terms = buildList(1 + card.aliases.size) {
                add(card.canonicalName)
                addAll(card.aliases)
            }
            for (term in terms) {
                val needle = normalizeTerm(term)
                if (needle.length < 2) continue
                val pos = indexOfWordBoundary(lowerPage, needle, startIndex = 0)
                if (pos >= 0) {
                    if (pos < earliestPos || (pos == earliestPos && needle.length > bestLen)) {
                        earliestPos = pos
                        bestLen = needle.length
                    }
                }
            }
            if (earliestPos != Int.MAX_VALUE) {
                matched.add(Triple(earliestPos, bestLen, card))
            }
        }
        return matched
            .sortedWith(
                compareBy<Triple<Int, Int, XRayEntityCard>> { it.first }
                    .thenByDescending { it.second }
                    .thenBy { it.third.canonicalName.lowercase(Locale.US) },
            )
            .map { it.third }
    }

    /**
     * Finds the best matching visible entity card for a long-pressed word/phrase.
     */
    fun findBestEntityMatchForPhrase(
        tappedWord: String,
        expandedPhrase: String,
        visibleEntities: List<XRayEntityCard>,
    ): XRayEntityCard? {
        if (visibleEntities.isEmpty()) return null
        val normPhrase = normalizeTerm(expandedPhrase)
        val normWord = normalizeTerm(tappedWord)
        if (normPhrase.isEmpty() && normWord.isEmpty()) return null

        // 1. Exact canonical or alias match on expanded phrase
        if (normPhrase.isNotEmpty()) {
            visibleEntities.firstOrNull { card ->
                normalizeTerm(card.canonicalName) == normPhrase ||
                    card.aliases.any { normalizeTerm(it) == normPhrase }
            }?.let { return it }
        }

        // 2. Exact canonical or alias match on single tapped word
        if (normWord.isNotEmpty() && normWord != normPhrase) {
            visibleEntities.firstOrNull { card ->
                normalizeTerm(card.canonicalName) == normWord ||
                    card.aliases.any { normalizeTerm(it) == normWord }
            }?.let { return it }
        }

        // 3. Multi-word entity token match (e.g., tapping "Kholin" matches "Dalinar Kholin")
        if (normWord.length >= 3) {
            val tokenMatches = visibleEntities.filter { card ->
                val names = listOf(card.canonicalName) + card.aliases
                names.any { name ->
                    normalizeTerm(name).split(' ').any { it == normWord }
                }
            }
            if (tokenMatches.isNotEmpty()) {
                return tokenMatches.firstOrNull { card ->
                    normalizeTerm(card.canonicalName).split(' ').firstOrNull() == normWord
                } ?: tokenMatches.first()
            }
        }
        return null
    }

    /**
     * Extracts offline prior-mention excerpts strictly before [anchorGlobalCharOffset] using
     * [ParsedDocument.findBlockAndLocalOffset] and [ParsedDocument.blockStartOffsets].
     * Never includes any occurrence at or after [anchorGlobalCharOffset].
     */
    fun extractPriorMentions(
        parsedDoc: ParsedDocument,
        query: String,
        anchorGlobalCharOffset: Int,
        maxExcerpts: Int = DEFAULT_MAX_EXCERPTS,
        snippetRadiusChars: Int = DEFAULT_SNIPPET_RADIUS_CHARS,
    ): List<XRayMentionExcerpt> {
        if (parsedDoc.blocks.isEmpty() || maxExcerpts <= 0) return emptyList()
        val needle = normalizeTerm(query)
        if (needle.length < 2) return emptyList()

        val safeAnchor = anchorGlobalCharOffset.coerceIn(0, parsedDoc.totalChars)
        if (safeAnchor <= 0) return emptyList()

        val anchorPos = parsedDoc.findBlockAndLocalOffset(safeAnchor)
        val sortedToc = parsedDoc.toc.sortedBy { it.blockIndex }
        val results = ArrayList<XRayMentionExcerpt>(minOf(maxExcerpts, 16))

        for (blockIdx in anchorPos.blockIndex downTo 0) {
            if (results.size >= maxExcerpts) break
            val rawText = blockSourceTextForOffsets(parsedDoc.blocks[blockIdx])
            if (rawText.isEmpty()) continue

            val blockStart = parsedDoc.blockStartOffsets[blockIdx]
            if (blockStart >= safeAnchor) continue

            val maxLocalEnd = if (blockIdx == anchorPos.blockIndex) {
                minOf(anchorPos.charOffset, safeAnchor - blockStart, rawText.length).coerceAtLeast(0)
            } else {
                minOf(safeAnchor - blockStart, rawText.length).coerceAtLeast(0)
            }
            if (maxLocalEnd < needle.length) continue

            val searchable = rawText.substring(0, maxLocalEnd)
            val lowerSearchable = searchable.lowercase(Locale.US)

            // Collect matches within this block (most recent match first)
            val blockMatches = ArrayList<Int>()
            var pos = indexOfWordBoundary(lowerSearchable, needle, startIndex = 0)
            while (pos >= 0 && pos + needle.length <= maxLocalEnd) {
                blockMatches.add(pos)
                pos = indexOfWordBoundary(lowerSearchable, needle, startIndex = pos + needle.length)
            }

            val chapterTitle = resolveChapterTitle(sortedToc, blockIdx)
            for (matchIdx in blockMatches.indices.reversed()) {
                if (results.size >= maxExcerpts) break
                val matchStart = blockMatches[matchIdx]
                val matchEnd = matchStart + needle.length
                val globalOffset = blockStart + matchStart
                if (globalOffset >= safeAnchor || blockStart + matchEnd > safeAnchor) continue

                val (snippet, relStart, relEnd) = buildBoundedSnippet(
                    text = searchable,
                    matchStart = matchStart,
                    matchEnd = matchEnd,
                    radiusChars = snippetRadiusChars,
                )
                results.add(
                    XRayMentionExcerpt(
                        blockIndex = blockIdx,
                        globalCharOffset = globalOffset,
                        chapterTitle = chapterTitle,
                        snippet = snippet,
                        matchStartInSnippet = relStart,
                        matchEndInSnippet = relEnd,
                    ),
                )
            }
        }
        return results
    }

    /**
     * Extracts exact narrative text strictly within `[startGlobalCharOffset, endGlobalCharOffsetExclusive)`
     * using [ParsedDocument.findBlockAndLocalOffset] and [ParsedDocument.blockStartOffsets].
     * Never slices a joined full-book string and never leaks a single char at or past
     * [endGlobalCharOffsetExclusive].
     */
    fun extractTextRange(
        parsedDoc: ParsedDocument,
        startGlobalCharOffset: Int,
        endGlobalCharOffsetExclusive: Int,
        maxChars: Int = DEFAULT_MAX_SLICE_CHARS,
    ): String {
        if (parsedDoc.blocks.isEmpty() || maxChars <= 0) return ""
        val safeEnd = endGlobalCharOffsetExclusive.coerceIn(0, parsedDoc.totalChars)
        val safeStart = startGlobalCharOffset.coerceIn(0, safeEnd)
        if (safeEnd <= safeStart) return ""

        val startPos = parsedDoc.findBlockAndLocalOffset(safeStart)
        val endPos = parsedDoc.findBlockAndLocalOffset(safeEnd)
        val segments = ArrayList<String>()

        for (blockIdx in startPos.blockIndex..endPos.blockIndex) {
            val blockStart = parsedDoc.blockStartOffsets[blockIdx]
            if (blockStart >= safeEnd) break
            val rawText = blockSourceTextForOffsets(parsedDoc.blocks[blockIdx])
            if (rawText.isEmpty()) continue

            val localStart = (safeStart - blockStart).coerceIn(0, rawText.length)
            val localEnd = (safeEnd - blockStart).coerceIn(localStart, rawText.length)
            if (localEnd > localStart) {
                val slice = rawText.substring(localStart, localEnd).trim()
                if (slice.isNotEmpty()) {
                    segments.add(slice)
                }
            }
        }
        if (segments.isEmpty()) return ""
        val joined = segments.joinToString("\n\n")
        return if (joined.length <= maxChars) {
            joined
        } else {
            // Keep the most recent portion up to safeEnd, snapping cleanly after whitespace
            val cutStart = (joined.length - maxChars).coerceAtLeast(0)
            val nextSpace = joined.indexOf(' ', startIndex = cutStart)
            if (nextSpace in cutStart until (cutStart + 80).coerceAtMost(joined.length)) {
                joined.substring(nextSpace + 1)
            } else {
                joined.substring(cutStart)
            }
        }
    }

    /**
     * Builds the offline [XRayRecapSnapshot] for the reader's current open position, enforcing
     * zero-spoiler cutoffs and blocking stale reads when `contentHash` mismatches or status is `STALE`.
     */
    fun buildRecapSnapshot(
        docId: String,
        bookState: XRayBookStateEntity?,
        blocks: List<XRayBlockSummary>,
        latestSession: ReadingSessionHistoryEntity?,
        leftPageStartCharOffset: Int,
        totalDocChars: Int,
        isFinishedBook: Boolean,
        currentContentHash: String? = null,
    ): XRayRecapSnapshot {
        val rawStatus = bookState?.resolvedStatus ?: XRayBookIndexStatus.NOT_INDEXED
        val hashMismatch = bookState != null &&
            currentContentHash != null &&
            bookState.contentHash.isNotEmpty() &&
            bookState.contentHash != currentContentHash
        val isStale = rawStatus == XRayBookIndexStatus.STALE || hashMismatch
        val effectiveStatus = if (isStale) XRayBookIndexStatus.STALE else rawStatus

        val totalBlocks = bookState?.totalBlocks?.takeIf { it > 0 } ?: blocks.size
        val completedBlocks = if (isStale) 0 else (bookState?.completedBlocks ?: 0).coerceAtLeast(0)
        val cutoffExclusive = if (isStale) {
            0
        } else {
            computeCutoffBlockExclusive(blocks, leftPageStartCharOffset, isFinishedBook)
        }
        val effectiveCutoff = if (isStale) {
            0
        } else {
            computeEffectiveCutoff(cutoffExclusive, completedBlocks)
        }

        val visibleCompletedBlocks = if (effectiveCutoff > 0) {
            blocks.filter { it.blockIndex < effectiveCutoff && !it.blockSummary.isNullOrBlank() }
                .sortedBy { it.blockIndex }
        } else {
            emptyList()
        }

        val currentBlock = if (!isStale && blocks.isNotEmpty()) {
            blocks.firstOrNull { leftPageStartCharOffset in it.startCharOffset until it.endCharOffset }
                ?: blocks.getOrNull(cutoffExclusive.coerceIn(0, blocks.lastIndex))
        } else {
            null
        }
        val lastCompletedBlock = visibleCompletedBlocks.lastOrNull()

        val lastSessionRange = if (!isStale && latestSession != null && effectiveCutoff > 0) {
            mapSessionToBlockRange(
                session = latestSession,
                blocks = blocks,
                effectiveCutoff = effectiveCutoff,
                totalDocChars = totalDocChars,
            )
        } else {
            null
        }
        val lastSessionSummaries = if (lastSessionRange != null) {
            visibleCompletedBlocks.filter {
                it.blockIndex >= lastSessionRange.startBlockIndex &&
                    it.blockIndex < lastSessionRange.endBlockIndexExclusive
            }
        } else {
            emptyList()
        }

        return XRayRecapSnapshot(
            docId = docId,
            status = effectiveStatus,
            totalBlocks = totalBlocks,
            completedBlocks = completedBlocks,
            cutoffBlockExclusive = cutoffExclusive,
            effectiveCutoff = effectiveCutoff,
            currentChapterTitle = currentBlock?.title,
            lastCompletedBlockTitle = lastCompletedBlock?.title,
            isStale = isStale,
            lastSession = lastSessionRange,
            lastSessionSummaries = lastSessionSummaries,
            recentBlocks = visibleCompletedBlocks,
            storySoFar = lastCompletedBlock?.storySoFar?.takeIf { it.isNotBlank() },
            lastError = bookState?.lastError,
        )
    }

    private fun mapSessionToBlockRange(
        session: ReadingSessionHistoryEntity,
        blocks: List<XRayBlockSummary>,
        effectiveCutoff: Int,
        totalDocChars: Int,
    ): XRaySessionRecapRange {
        val denom = totalDocChars.coerceAtLeast(1)
        val startOffset = session.startCharOffset
            ?: (session.startProgress.coerceIn(0f, 1f) * denom).roundToInt()
        val endOffset = session.endCharOffset
            ?: (session.endProgress.coerceIn(0f, 1f) * denom).roundToInt()
        val safeStart = minOf(startOffset, endOffset).coerceAtLeast(0)
        val safeEnd = maxOf(startOffset, endOffset).coerceAtLeast(safeStart)

        var startBlock = effectiveCutoff
        var endBlockExcl = 0
        for (blk in blocks) {
            if (blk.blockIndex >= effectiveCutoff) break
            val overlaps = blk.endCharOffset > safeStart && blk.startCharOffset < safeEnd
            if (overlaps) {
                startBlock = minOf(startBlock, blk.blockIndex)
                endBlockExcl = maxOf(endBlockExcl, blk.blockIndex + 1)
            }
        }
        if (endBlockExcl <= startBlock) {
            // Fall back to the most recent completed block before cutoff
            val fallbackIdx = (effectiveCutoff - 1).coerceAtLeast(0)
            startBlock = fallbackIdx
            endBlockExcl = (fallbackIdx + 1).coerceAtMost(effectiveCutoff)
        }
        return XRaySessionRecapRange(
            sessionId = session.id,
            startTimeMs = session.startTimeMs,
            endTimeMs = session.endTimeMs,
            durationSeconds = session.durationSeconds,
            startProgress = session.startProgress,
            endProgress = session.endProgress,
            startCharOffset = session.startCharOffset,
            endCharOffset = session.endCharOffset,
            startBlockIndex = startBlock,
            endBlockIndexExclusive = endBlockExcl,
        )
    }

    internal fun blockSourceTextForOffsets(block: DocBlock): String = when (block) {
        is DocBlock.Heading -> block.text.plainText
        is DocBlock.Paragraph -> block.text.plainText
        is DocBlock.Blockquote -> block.text.plainText
        is DocBlock.ListItem -> block.text.plainText
        is DocBlock.CodeBlock -> block.code
        is DocBlock.ArticleMeta -> block.text.plainText
        is DocBlock.EmbedBlock -> block.quoteBody?.plainText.orEmpty()
        is DocBlock.TableBlock -> buildString {
            block.caption?.plainText?.let { append(it) }
            for (row in block.rows) {
                for (cell in row.cells) {
                    append(cell.text.plainText)
                }
            }
        }
        DocBlock.HorizontalRule,
        DocBlock.ArticleHeaderRule,
        DocBlock.PageBreak,
        is DocBlock.ImageBlock,
        -> ""
    }

    internal fun normalizeTerm(raw: String): String {
        var cleaned = raw.trim().lowercase(Locale.US)
        if (cleaned.endsWith("'s") || cleaned.endsWith("\u2019s")) {
            cleaned = cleaned.dropLast(2)
        }
        return cleaned.trim()
    }

    internal fun indexOfWordBoundary(
        lowerHaystack: String,
        lowerNeedle: String,
        startIndex: Int = 0,
    ): Int {
        if (lowerNeedle.isEmpty() || startIndex >= lowerHaystack.length) return -1
        var idx = lowerHaystack.indexOf(lowerNeedle, startIndex = startIndex)
        while (idx >= 0) {
            val end = idx + lowerNeedle.length
            val leftOk = idx == 0 || !isWordTokenChar(lowerHaystack[idx - 1])
            val rightOk = end >= lowerHaystack.length || !isWordTokenChar(lowerHaystack[end])
            if (leftOk && rightOk) return idx
            idx = lowerHaystack.indexOf(lowerNeedle, startIndex = idx + 1)
        }
        return -1
    }

    private fun isWordTokenChar(ch: Char): Boolean = ch.isLetterOrDigit()

    private fun resolveChapterTitle(sortedToc: List<TocEntry>, blockIndex: Int): String? {
        var matched: String? = null
        for (entry in sortedToc) {
            if (entry.blockIndex <= blockIndex) {
                matched = entry.title.trim().takeIf { it.isNotEmpty() }
            } else {
                break
            }
        }
        return matched
    }

    private fun buildBoundedSnippet(
        text: String,
        matchStart: Int,
        matchEnd: Int,
        radiusChars: Int,
    ): Triple<String, Int, Int> {
        var rawStart = (matchStart - radiusChars).coerceAtLeast(0)
        var rawEnd = (matchEnd + radiusChars).coerceAtMost(text.length)

        if (rawStart > 0) {
            val nextSpace = text.indexOf(' ', startIndex = rawStart)
            if (nextSpace in rawStart until matchStart) {
                rawStart = nextSpace + 1
            }
        }
        if (rawEnd < text.length) {
            val prevSpace = text.lastIndexOf(' ', startIndex = rawEnd)
            if (prevSpace in matchEnd until rawEnd) {
                rawEnd = prevSpace
            }
        }

        val prefixEllipsis = rawStart > 0
        val suffixEllipsis = rawEnd < text.length
        val core = text.substring(rawStart, rawEnd).replace('\n', ' ').replace('\r', ' ')
        val prefix = if (prefixEllipsis) "…" else ""
        val suffix = if (suffixEllipsis) "…" else ""
        val snippet = "$prefix$core$suffix"
        val relStart = (matchStart - rawStart + prefix.length).coerceIn(0, snippet.length)
        val relEnd = (matchEnd - rawStart + prefix.length).coerceIn(relStart, snippet.length)
        return Triple(snippet, relStart, relEnd)
    }
}
