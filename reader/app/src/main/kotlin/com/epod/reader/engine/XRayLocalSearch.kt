package com.epod.reader.engine

import java.util.Locale
import kotlin.math.ln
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
    private const val SLICE_SNAP_WINDOW_CHARS = 80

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
        entities: List<XRayEntityRecord>,
        aliases: List<XRayEntityAliasRecord>,
        deltas: List<XRayEntityDeltaRecord>,
        aliasMerges: List<XRayAliasMergeRecord>,
        blocksByIndex: Map<Int, XRayBlockSummary>,
        effectiveCutoff: Int,
    ): List<XRayEntityCard> {
        if (effectiveCutoff <= 0 || entities.isEmpty()) return emptyList()

        val visibleById = LinkedHashMap<String, XRayEntityRecord>()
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
            .sortedWith(compareBy<XRayAliasMergeRecord> { it.revealedAtBlock }.thenBy { it.targetEntityId })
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
        val membersByRoot = LinkedHashMap<String, MutableList<XRayEntityRecord>>()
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
        val deltasByRoot = HashMap<String, MutableList<XRayEntityDeltaRecord>>()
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
            val byBlock = LinkedHashMap<Int, MutableList<XRayEntityDeltaRecord>>()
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
                    category = rootEntity.category,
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

    private data class RankedIndexEntity(
        val card: XRayEntityCard,
        val matchTier: Int,
        val isOnPage: Boolean,
        val score: Double,
        val lowerCanonicalName: String,
    )

    /**
     * Ranks visible X-Ray entities for the Index tab by current-page presence, mention count
     * (with diminishing returns), and recency relative to [effectiveCutoff].
     *
     * When [query] is non-blank, matching entries are tiered by:
     * - `0`: canonical name or alias starts with the trimmed lowercase query
     * - `1`: canonical name or alias contains the query
     * - `2`: latest bio contains the query, or exact category keyword match via
     *   [XRayEntityCategory.fromWireOrNull] (never substring matching on category labels).
     */
    fun rankEntitiesForIndex(
        entities: List<XRayEntityCard>,
        onThisPageEntityIds: Set<String>,
        effectiveCutoff: Int,
        query: String = "",
    ): List<XRayEntityCard> {
        if (entities.isEmpty()) return emptyList()
        val maxLastSeen = entities.maxOfOrNull { it.lastSeenBlockIndex } ?: 0
        val referenceBlock = maxOf((effectiveCutoff - 1).coerceAtLeast(0), maxLastSeen)
        val needle = query.trim().lowercase(Locale.US)
        val queryCategory = if (needle.isNotEmpty()) XRayEntityCategory.fromWireOrNull(needle) else null

        val ranked = ArrayList<RankedIndexEntity>(entities.size)
        for (card in entities) {
            val lowerName = card.canonicalName.lowercase(Locale.US)
            val matchTier = if (needle.isEmpty()) {
                0
            } else {
                var tier = -1
                if (lowerName.startsWith(needle)) {
                    tier = 0
                } else {
                    var aliasContains = false
                    for (alias in card.aliases) {
                        val lowerAlias = alias.lowercase(Locale.US)
                        if (lowerAlias.startsWith(needle)) {
                            tier = 0
                            break
                        }
                        if (!aliasContains && lowerAlias.contains(needle)) {
                            aliasContains = true
                        }
                    }
                    if (tier < 0) {
                        tier = when {
                            lowerName.contains(needle) || aliasContains -> 1
                            card.latestBio.lowercase(Locale.US).contains(needle) ||
                                (queryCategory != null && card.category == queryCategory) -> 2
                            else -> -1
                        }
                    }
                }
                if (tier < 0) continue
                tier
            }

            val mentions = card.timeline.size.coerceAtLeast(1)
            val blocksAgo = (referenceBlock - card.lastSeenBlockIndex).coerceAtLeast(0)
            val score = ln(1.0 + mentions) + 2.0 / (1.0 + blocksAgo / 3.0)
            ranked.add(
                RankedIndexEntity(
                    card = card,
                    matchTier = matchTier,
                    isOnPage = card.entityId in onThisPageEntityIds,
                    score = score,
                    lowerCanonicalName = lowerName,
                ),
            )
        }

        if (ranked.isEmpty()) return emptyList()
        ranked.sortWith(
            compareBy<RankedIndexEntity> { it.matchTier }
                .thenByDescending { it.isOnPage }
                .thenByDescending { it.score }
                .thenByDescending { it.card.lastSeenBlockIndex }
                .thenByDescending { it.card.timeline.size }
                .thenBy { it.lowerCanonicalName },
        )
        return ranked.map { it.card }
    }

    /**
     * Matches visible entities (by canonical name or any visible alias) appearing in [pageText]
     * with word-boundary checks (case-sensitive for `<= 3`-char capitalized aliases like `"Din"` or
     * `"AFP"`, case-insensitive otherwise), ordered by first appearance on the page.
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
                val found = findTermMatchIndex(
                    text = pageText,
                    lowerText = lowerPage,
                    rawTerm = term,
                    minTermLength = 2,
                ) ?: continue
                val (pos, matchLen) = found
                if (pos < earliestPos || (pos == earliestPos && matchLen > bestLen)) {
                    earliestPos = pos
                    bestLen = matchLen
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
     * Scans `rawText` zero-allocation via `indexOf(..., ignoreCase = true)` and defers list/TOC
     * work strictly to matching blocks.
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
        val sortedToc = ensureSortedToc(parsedDoc.toc)
        var tocCursor = sortedToc.lastIndex
        val results = ArrayList<XRayMentionExcerpt>(minOf(maxExcerpts, 16))

        for (blockIdx in anchorPos.blockIndex downTo 0) {
            if (results.size >= maxExcerpts) break
            val blockStart = parsedDoc.blockStartOffsets[blockIdx]
            if (blockStart >= safeAnchor) continue

            val rawText = blockSourceTextForOffsets(parsedDoc.blocks[blockIdx])
            if (rawText.isEmpty()) continue

            val maxLocalEnd = if (blockIdx == anchorPos.blockIndex) {
                minOf(anchorPos.charOffset, safeAnchor - blockStart, rawText.length).coerceAtLeast(0)
            } else {
                minOf(safeAnchor - blockStart, rawText.length).coerceAtLeast(0)
            }
            if (maxLocalEnd < needle.length) continue

            val firstPos = indexOfWordBoundaryIgnoreCase(
                haystack = rawText,
                needle = needle,
                startIndex = 0,
                maxEndExclusive = maxLocalEnd,
            )
            if (firstPos < 0) continue

            // Matching block: collect match starts, advance descending TOC cursor, and build snippets
            val blockMatches = ArrayList<Int>(4)
            var pos = firstPos
            while (pos >= 0 && pos + needle.length <= maxLocalEnd) {
                blockMatches.add(pos)
                pos = indexOfWordBoundaryIgnoreCase(
                    haystack = rawText,
                    needle = needle,
                    startIndex = pos + needle.length,
                    maxEndExclusive = maxLocalEnd,
                )
            }

            while (tocCursor >= 0 && sortedToc[tocCursor].blockIndex > blockIdx) {
                tocCursor--
            }
            val chapterTitle = if (tocCursor >= 0) {
                sortedToc[tocCursor].title.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val searchable = if (maxLocalEnd == rawText.length) rawText else rawText.substring(0, maxLocalEnd)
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
     * Iterates backward from `endPos` up to `maxChars + 80` so long ranges stay bounded in O(maxChars)
     * memory and never leak a single char at or past [endGlobalCharOffsetExclusive].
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
        val collectBudget = maxChars + SLICE_SNAP_WINDOW_CHARS
        val reversedSegments = ArrayList<String>()
        var collectedChars = 0

        for (blockIdx in endPos.blockIndex downTo startPos.blockIndex) {
            val blockStart = parsedDoc.blockStartOffsets[blockIdx]
            if (blockStart >= safeEnd) continue
            val rawText = blockSourceTextForOffsets(parsedDoc.blocks[blockIdx])
            if (rawText.isEmpty()) continue

            val localStart = (safeStart - blockStart).coerceIn(0, rawText.length)
            val localEnd = (safeEnd - blockStart).coerceIn(localStart, rawText.length)
            if (localEnd <= localStart) continue

            // Trim trailing whitespace to match full-segment trim(), avoiding slicing huge blocks unnecessarily
            var trimEnd = localEnd
            while (trimEnd > localStart && rawText[trimEnd - 1].isWhitespace()) {
                trimEnd--
            }
            if (trimEnd <= localStart) continue

            val sepLen = if (reversedSegments.isNotEmpty()) 2 else 0
            val remaining = (collectBudget - collectedChars - sepLen).coerceAtLeast(1)
            val slice = if (trimEnd - localStart > remaining) {
                val cutFrom = (trimEnd - remaining).coerceAtLeast(localStart)
                if (cutFrom == localStart) {
                    rawText.substring(localStart, trimEnd).trimStart()
                } else {
                    rawText.substring(cutFrom, trimEnd)
                }
            } else {
                rawText.substring(localStart, trimEnd).trimStart()
            }

            if (slice.isNotEmpty()) {
                reversedSegments.add(slice)
                collectedChars += sepLen + slice.length
                if (collectedChars >= collectBudget) {
                    break
                }
            }
        }
        if (reversedSegments.isEmpty()) return ""
        reversedSegments.reverse()
        val joined = reversedSegments.joinToString("\n\n")
        return if (joined.length <= maxChars) {
            joined
        } else {
            // Keep the most recent portion up to safeEnd, snapping cleanly after whitespace
            val cutStart = (joined.length - maxChars).coerceAtLeast(0)
            val nextSpace = joined.indexOf(' ', startIndex = cutStart)
            if (nextSpace in cutStart until (cutStart + SLICE_SNAP_WINDOW_CHARS).coerceAtMost(joined.length)) {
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
        bookState: XRayBookStateRecord?,
        blocks: List<XRayBlockSummary>,
        latestSession: XRayReadingSessionRecord?,
        leftPageStartCharOffset: Int,
        totalDocChars: Int,
        isFinishedBook: Boolean,
        currentContentHash: String? = null,
    ): XRayRecapSnapshot {
        val rawStatus = bookState?.status ?: XRayBookIndexStatus.NOT_INDEXED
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

        val lastRolledUp = visibleCompletedBlocks.lastOrNull { !it.storySoFar.isNullOrBlank() }
        val trailingSummaries = visibleCompletedBlocks
            .filter { it.blockIndex > (lastRolledUp?.blockIndex ?: -1) && !it.blockSummary.isNullOrBlank() }
            .map { it.blockSummary!!.trim() }
        val composedStorySoFar = buildList(1 + trailingSummaries.size) {
            lastRolledUp?.storySoFar?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            addAll(trailingSummaries)
        }.joinToString("\n\n").takeIf { it.isNotBlank() }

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
            storySoFar = composedStorySoFar,
            lastError = bookState?.lastError,
            currentChapterStartCharOffset = currentBlock?.startCharOffset,
            leftPageStartCharOffset = leftPageStartCharOffset.coerceAtLeast(0),
            targetBlocks = bookState?.targetBlocks,
        )
    }

    private fun mapSessionToBlockRange(
        session: XRayReadingSessionRecord,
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
            sessionId = session.sessionId,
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

    private fun stripPossessiveSuffix(raw: String): String {
        var cleaned = raw.trim()
        if (cleaned.endsWith("'s", ignoreCase = true) || cleaned.endsWith("\u2019s", ignoreCase = true)) {
            cleaned = cleaned.dropLast(2)
        }
        return cleaned.trim()
    }

    internal fun normalizeTerm(raw: String): String =
        stripPossessiveSuffix(raw).lowercase(Locale.US)

    /**
     * Finds the first word-boundary match for [rawTerm] inside [text]/[lowerText].
     * Short capitalized terms (`length <= 3 && any(Char::isUpperCase)`, e.g. `"Din"`, `"Kal"`,
     * `"AFP"`, `"FBI"`) match case-sensitively against [text] to avoid false positives on common
     * lowercase words; all other terms match case-insensitively against [lowerText].
     */
    internal fun findTermMatchIndex(
        text: String,
        lowerText: String,
        rawTerm: String,
        minTermLength: Int = 2,
    ): Pair<Int, Int>? {
        val stripped = stripPossessiveSuffix(rawTerm)
        if (stripped.length < minTermLength) return null
        val pos = if (stripped.length <= 3 && stripped.any { it.isUpperCase() }) {
            indexOfWordBoundaryCaseSensitive(text, stripped, startIndex = 0)
        } else {
            indexOfWordBoundary(lowerText, stripped.lowercase(Locale.US), startIndex = 0)
        }
        return if (pos >= 0) pos to stripped.length else null
    }

    internal fun matchesTermInText(
        text: String,
        lowerText: String,
        rawTerm: String,
        minTermLength: Int = 2,
    ): Boolean = findTermMatchIndex(text, lowerText, rawTerm, minTermLength) != null

    internal fun indexOfWordBoundary(
        lowerHaystack: String,
        lowerNeedle: String,
        startIndex: Int = 0,
    ): Int = indexOfWordBoundaryCaseSensitive(lowerHaystack, lowerNeedle, startIndex)

    private fun indexOfWordBoundaryCaseSensitive(
        haystack: String,
        needle: String,
        startIndex: Int = 0,
    ): Int {
        if (needle.isEmpty() || startIndex >= haystack.length) return -1
        var idx = haystack.indexOf(needle, startIndex = startIndex)
        while (idx >= 0) {
            val end = idx + needle.length
            val leftOk = idx == 0 || !isWordTokenChar(haystack[idx - 1])
            val rightOk = end >= haystack.length || !isWordTokenChar(haystack[end])
            if (leftOk && rightOk) return idx
            idx = haystack.indexOf(needle, startIndex = idx + 1)
        }
        return -1
    }

    private fun indexOfWordBoundaryIgnoreCase(
        haystack: String,
        needle: String,
        startIndex: Int,
        maxEndExclusive: Int,
    ): Int {
        val needleLen = needle.length
        if (needleLen == 0 || startIndex + needleLen > maxEndExclusive) return -1
        var idx = haystack.indexOf(needle, startIndex = startIndex, ignoreCase = true)
        while (idx >= 0 && idx + needleLen <= maxEndExclusive) {
            val end = idx + needleLen
            val leftOk = idx == 0 || !isWordTokenChar(haystack[idx - 1])
            val rightOk = end >= maxEndExclusive || !isWordTokenChar(haystack[end])
            if (leftOk && rightOk) return idx
            idx = haystack.indexOf(needle, startIndex = idx + 1, ignoreCase = true)
        }
        return -1
    }

    private fun ensureSortedToc(toc: List<TocEntry>): List<TocEntry> {
        if (toc.size <= 1) return toc
        for (i in 1 until toc.size) {
            if (toc[i].blockIndex < toc[i - 1].blockIndex) {
                return toc.sortedBy { it.blockIndex }
            }
        }
        return toc
    }

    private fun isWordTokenChar(ch: Char): Boolean = ch.isLetterOrDigit()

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
