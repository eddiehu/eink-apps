package com.epod.reader.engine

import com.epod.reader.data.ReadingSessionHistoryEntity
import com.epod.reader.data.XRayAliasMergeRow
import com.epod.reader.data.XRayBlockSummary
import com.epod.reader.data.XRayBookIndexStatus
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.data.XRayEntityAliasRow
import com.epod.reader.data.XRayEntityCategory
import com.epod.reader.data.XRayEntityDeltaRow
import com.epod.reader.data.XRayEntityRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XRayLocalSearchTest {

    private val sampleBlocks = listOf(
        XRayBlockSummary(0, "Chapter 1", 0, 1_000, "Ch1 summary", "Story through ch1"),
        XRayBlockSummary(1, "Chapter 2", 1_000, 2_000, "Ch2 summary", "Story through ch2"),
        XRayBlockSummary(2, "Chapter 3", 2_000, 3_000, "Ch3 summary", "Story through ch3"),
        XRayBlockSummary(3, "Chapter 4", 3_000, 4_000, "Ch4 summary", "Story through ch4"),
    )

    @Test
    fun spoilerCutoff_handlesBlockZeroPartialIndexingFinishedBookAndStaleContentHash() {
        // k == 0 (inside Chapter 1): nothing visible
        val k0 = XRayLocalSearch.computeCutoffBlockExclusive(sampleBlocks, leftPageStartCharOffset = 500, isFinishedBook = false)
        assertEquals(0, k0)
        assertEquals(0, XRayLocalSearch.computeEffectiveCutoff(k0, completedBlocks = 4))

        // Start of Chapter 3 (offset 2000): blocks 0 and 1 strictly before cutoff (k = 2)
        val k2 = XRayLocalSearch.computeCutoffBlockExclusive(sampleBlocks, leftPageStartCharOffset = 2_000, isFinishedBook = false)
        assertEquals(2, k2)

        // Partial indexing caps effectiveCutoff at completedBlocks
        assertEquals(1, XRayLocalSearch.computeEffectiveCutoff(k2, completedBlocks = 1))

        // Finished book unlocks all blocks up to completedBlocks
        val kFin = XRayLocalSearch.computeCutoffBlockExclusive(sampleBlocks, leftPageStartCharOffset = 100, isFinishedBook = true)
        assertEquals(4, kFin)
        assertEquals(3, XRayLocalSearch.computeEffectiveCutoff(kFin, completedBlocks = 3))

        // Stale contentHash blocks reads completely
        val state = XRayBookStateEntity(
            docId = "b1",
            contentHash = "hash_old",
            modelId = "gemini-2.5-flash",
            status = XRayBookIndexStatus.READY.name,
            totalBlocks = 4,
            completedBlocks = 4,
            estimatedTokens = 10_000,
            updatedAtMs = 1_000L,
        )
        val staleSnapshot = XRayLocalSearch.buildRecapSnapshot(
            docId = "b1",
            bookState = state,
            blocks = sampleBlocks,
            latestSession = ReadingSessionHistoryEntity(
                id = 1L,
                docId = "b1",
                startTimeMs = 100L,
                endTimeMs = 400L,
                durationSeconds = 300,
                startProgress = 0.0f,
                endProgress = 0.5f,
                startCharOffset = 0,
                endCharOffset = 2_000,
            ),
            leftPageStartCharOffset = 2_500,
            totalDocChars = 4_000,
            isFinishedBook = false,
            currentContentHash = "hash_new",
        )
        assertTrue(staleSnapshot.isStale)
        assertEquals(XRayBookIndexStatus.STALE, staleSnapshot.status)
        assertEquals(0, staleSnapshot.effectiveCutoff)
        assertTrue(staleSnapshot.recentBlocks.isEmpty())
        assertNull(staleSnapshot.storySoFar)
        assertNull(staleSnapshot.lastSession)

        // Matching contentHash returns blocks 0..1 and last session mapping
        val freshSnapshot = XRayLocalSearch.buildRecapSnapshot(
            docId = "b1",
            bookState = state,
            blocks = sampleBlocks,
            latestSession = ReadingSessionHistoryEntity(
                id = 1L,
                docId = "b1",
                startTimeMs = 100L,
                endTimeMs = 400L,
                durationSeconds = 300,
                startProgress = 0.25f,
                endProgress = 0.5f,
                startCharOffset = 1_000,
                endCharOffset = 2_000,
            ),
            leftPageStartCharOffset = 2_500,
            totalDocChars = 4_000,
            isFinishedBook = false,
            currentContentHash = "hash_old",
        )
        assertFalse(freshSnapshot.isStale)
        assertEquals(2, freshSnapshot.effectiveCutoff)
        assertEquals(listOf(0, 1), freshSnapshot.recentBlocks.map { it.blockIndex })
        assertEquals("Story through ch2", freshSnapshot.storySoFar)
        assertNotNull(freshSnapshot.lastSession)
        assertEquals(listOf(1), freshSnapshot.lastSessionSummaries.map { it.blockIndex })
    }

    @Test
    fun resolveVisibleEntities_isolatesBlockScopedAliasesAndAppliesTransitiveMergesOnlyAfterReveal() {
        val blocksMap = sampleBlocks.associateBy { it.blockIndex }
        val entities = listOf(
            XRayEntityRow("b1", "strider", "CHARACTER", "Strider", firstBlockIndex = 0),
            XRayEntityRow("b1", "aragorn", "CHARACTER", "Aragorn", firstBlockIndex = 1),
            XRayEntityRow("b1", "king_elessar", "CHARACTER", "King Elessar", firstBlockIndex = 2),
        )
        val aliases = listOf(
            XRayEntityAliasRow("b1", "strider", "the ranger", "The Ranger", firstBlockIndex = 0),
            // Secret royal title only learned in block 3 — must NOT leak before block 4!
            XRayEntityAliasRow("b1", "aragorn", "heir of isildur", "Heir of Isildur", firstBlockIndex = 3),
        )
        val deltas = listOf(
            XRayEntityDeltaRow("b1", "strider", 0, "A mysterious ranger in Bree.", "Watches Frodo at the Prancing Pony."),
            XRayEntityDeltaRow("b1", "aragorn", 1, "Strider reveals his true name is Aragorn.", "Leads the hobbits toward Rivendell."),
            XRayEntityDeltaRow("b1", "king_elessar", 2, "Prophesied returning king.", "Mentioned in Gondor's annals."),
            XRayEntityDeltaRow("b1", "king_elessar", 3, "Aragorn claims his royal title.", "Crowned King Elessar."),
        )
        // Transitive chain: strider -> aragorn (revealed at block 1), aragorn -> king_elessar (revealed at block 3)
        val merges = listOf(
            XRayAliasMergeRow("b1", "strider", "aragorn", revealedAtBlock = 1),
            XRayAliasMergeRow("b1", "aragorn", "king_elessar", revealedAtBlock = 3),
        )

        // At cutoff = 1 (read block 0 only): only Strider exists, no Aragorn or secret alias!
        val atCutoff1 = XRayLocalSearch.resolveVisibleEntities(entities, aliases, deltas, merges, blocksMap, effectiveCutoff = 1)
        assertEquals(1, atCutoff1.size)
        assertEquals("Strider", atCutoff1[0].canonicalName)
        assertEquals(listOf("The Ranger"), atCutoff1[0].aliases)
        assertFalse(atCutoff1[0].aliases.any { it.contains("Heir") })

        // At cutoff = 3 (read blocks 0..2): strider -> aragorn merged, but king_elessar is STILL separate!
        val atCutoff3 = XRayLocalSearch.resolveVisibleEntities(entities, aliases, deltas, merges, blocksMap, effectiveCutoff = 3)
        assertEquals(2, atCutoff3.size)
        val aragornCard = atCutoff3.single { it.entityId == "aragorn" }
        assertEquals("Aragorn", aragornCard.canonicalName)
        assertTrue("Strider" in aragornCard.aliases)
        assertTrue("The Ranger" in aragornCard.aliases)
        assertFalse("Heir of Isildur" in aragornCard.aliases)
        assertEquals(listOf(1, 0), aragornCard.timeline.map { it.blockIndex })
        assertTrue(atCutoff3.any { it.entityId == "king_elessar" })

        // At cutoff = 4 (read blocks 0..3): full transitive merge strider -> aragorn -> king_elessar!
        val atCutoff4 = XRayLocalSearch.resolveVisibleEntities(entities, aliases, deltas, merges, blocksMap, effectiveCutoff = 4)
        assertEquals(1, atCutoff4.size)
        val merged = atCutoff4.single()
        assertEquals("king_elessar", merged.entityId)
        assertEquals("King Elessar", merged.canonicalName)
        assertTrue("Strider" in merged.aliases)
        assertTrue("Aragorn" in merged.aliases)
        assertTrue("The Ranger" in merged.aliases)
        assertTrue("Heir of Isildur" in merged.aliases)
        assertEquals(listOf(3, 2, 1, 0), merged.timeline.map { it.blockIndex })
    }

    @Test
    fun resolveVisibleEntities_handlesCyclicAliasMergesWithoutLooping() {
        val blocksMap = sampleBlocks.associateBy { it.blockIndex }
        val entities = listOf(
            XRayEntityRow("b1", "a", "CHARACTER", "Alpha", firstBlockIndex = 0),
            XRayEntityRow("b1", "b", "CHARACTER", "Beta", firstBlockIndex = 1),
            XRayEntityRow("b1", "c", "CHARACTER", "Gamma", firstBlockIndex = 2),
        )
        val deltas = listOf(
            XRayEntityDeltaRow("b1", "a", 0, "Alpha bio", "Alpha appears"),
            XRayEntityDeltaRow("b1", "b", 1, "Beta bio", "Beta appears"),
        )
        val cyclicMerges = listOf(
            XRayAliasMergeRow("b1", "a", "b", revealedAtBlock = 1),
            XRayAliasMergeRow("b1", "b", "c", revealedAtBlock = 2),
            XRayAliasMergeRow("b1", "c", "a", revealedAtBlock = 2),
        )

        val resolved = XRayLocalSearch.resolveVisibleEntities(entities, emptyList(), deltas, cyclicMerges, blocksMap, effectiveCutoff = 3)
        assertEquals(1, resolved.size)
        // Oldest entity in cycle ("a", firstBlockIndex = 0) chosen deterministically
        assertEquals("a", resolved[0].entityId)
        assertEquals("Alpha", resolved[0].canonicalName)
        assertTrue("Beta" in resolved[0].aliases)
        assertTrue("Gamma" in resolved[0].aliases)
    }

    @Test
    fun matchEntitiesOnPage_andFindBestPhraseMatch_respectWordBoundariesAndPossessives() {
        val kaladin = XRayLocalSearch.resolveVisibleEntities(
            entities = listOf(
                XRayEntityRow("b1", "kaladin", "CHARACTER", "Kaladin Stormblessed", 0),
                XRayEntityRow("b1", "ash", "CHARACTER", "Ash", 0),
            ),
            aliases = listOf(XRayEntityAliasRow("b1", "kaladin", "bridgeboy", "Bridgeboy", 0)),
            deltas = listOf(
                XRayEntityDeltaRow("b1", "kaladin", 0, "Bridge Four leader.", "Leads squad."),
                XRayEntityDeltaRow("b1", "ash", 0, "Herald.", "Destroys statues."),
            ),
            aliasMerges = emptyList(),
            blocksByIndex = sampleBlocks.associateBy { it.blockIndex },
            effectiveCutoff = 1,
        )

        // "Crash" must NOT falsely match entity "Ash"; "Bridgeboy's" MUST match Kaladin!
        val onPage = XRayLocalSearch.matchEntitiesOnPage(
            pageText = "A loud crash echoed as Bridgeboy's spear caught the light.",
            visibleEntities = kaladin,
        )
        assertEquals(listOf("kaladin"), onPage.map { it.entityId })

        val phraseMatch = XRayLocalSearch.findBestEntityMatchForPhrase(
            tappedWord = "Kaladin's",
            expandedPhrase = "Kaladin's",
            visibleEntities = kaladin,
        )
        assertEquals("kaladin", phraseMatch?.entityId)
    }

    @Test
    fun extractPriorMentions_andExtractTextRange_stayStrictlyBeforeAnchorOffset() {
        val blocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter 1")),
            DocBlock.Paragraph(RichText.plain("The Shardblade gleamed in the dawn light.")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 2")),
            DocBlock.Paragraph(RichText.plain("Later, the Shardblade struck again, and then another Shardblade fell.")),
        )
        val toc = listOf(
            TocEntry("Chapter 1", blockIndex = 0, charOffset = 0),
            TocEntry("Chapter 2", blockIndex = 3, charOffset = 0),
        )
        val doc = ParsedDocument.create("b1", "Book", "Author", blocks, toc)

        // Anchor precisely at the FIRST "Shardblade" inside block 4
        val p4Text = (blocks[4] as DocBlock.Paragraph).text.plainText
        val firstShardInP4 = p4Text.indexOf("Shardblade")
        val anchorOffset = doc.globalCharOffset(4, firstShardInP4)

        val excerpts = XRayLocalSearch.extractPriorMentions(
            parsedDoc = doc,
            query = "Shardblade",
            anchorGlobalCharOffset = anchorOffset,
        )
        // Must find ONLY the Chapter 1 mention; must NOT include the anchored or second mention in Chapter 2!
        assertEquals(1, excerpts.size)
        assertEquals(1, excerpts[0].blockIndex)
        assertEquals("Chapter 1", excerpts[0].chapterTitle)
        assertTrue(excerpts[0].globalCharOffset < anchorOffset)
        assertEquals(
            "Shardblade",
            excerpts[0].snippet.substring(excerpts[0].matchStartInSnippet, excerpts[0].matchEndInSnippet),
        )

        // extractTextRange strictly excludes everything at/after anchorOffset
        val sliced = XRayLocalSearch.extractTextRange(
            parsedDoc = doc,
            startGlobalCharOffset = doc.blockStartOffsets[3],
            endGlobalCharOffsetExclusive = anchorOffset,
        )
        assertTrue(sliced.contains("Chapter 2"))
        assertTrue(sliced.contains("Later, the"))
        assertFalse("Must not leak text at or past anchorOffset: $sliced", sliced.contains("Shardblade"))
        assertFalse(sliced.contains("struck again"))
    }
}
