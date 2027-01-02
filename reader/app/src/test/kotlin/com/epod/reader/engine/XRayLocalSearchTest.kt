package com.epod.reader.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.xray.XRayAliasMergeRecord
import com.epod.reader.engine.xray.XRayBlockSummary
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayBookStateRecord
import com.epod.reader.engine.xray.XRayEntityAliasRecord
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayEntityDeltaRecord
import com.epod.reader.engine.xray.XRayEntityRecord
import com.epod.reader.engine.xray.XRayEntityTimelineEntry
import com.epod.reader.engine.xray.XRayLocalSearch
import com.epod.reader.engine.xray.XRayMentionExcerpt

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
        val state = XRayBookStateRecord(
            docId = "b1",
            contentHash = "hash_old",
            status = XRayBookIndexStatus.READY,
            totalBlocks = 4,
            completedBlocks = 4,
        )
        val staleSnapshot = XRayLocalSearch.buildRecapSnapshot(
            docId = "b1",
            bookState = state,
            blocks = sampleBlocks,
            leftPageStartCharOffset = 2_500,
            isFinishedBook = false,
            currentContentHash = "hash_new",
        )
        assertTrue(staleSnapshot.isStale)
        assertEquals(XRayBookIndexStatus.STALE, staleSnapshot.status)
        assertEquals(0, staleSnapshot.effectiveCutoff)
        assertTrue(staleSnapshot.recentBlocks.isEmpty())
        assertNull(staleSnapshot.storySoFar)

        // Matching contentHash returns blocks 0..1
        val freshSnapshot = XRayLocalSearch.buildRecapSnapshot(
            docId = "b1",
            bookState = state,
            blocks = sampleBlocks,
            leftPageStartCharOffset = 2_500,
            isFinishedBook = false,
            currentContentHash = "hash_old",
        )
        assertFalse(freshSnapshot.isStale)
        assertEquals(2, freshSnapshot.effectiveCutoff)
        assertEquals(listOf(0, 1), freshSnapshot.recentBlocks.map { it.blockIndex })
        assertEquals("Story through ch2", freshSnapshot.storySoFar)
    }

    @Test
    fun resolveVisibleEntities_isolatesBlockScopedAliasesAndAppliesTransitiveMergesOnlyAfterReveal() {
        val blocksMap = sampleBlocks.associateBy { it.blockIndex }
        val entities = listOf(
            XRayEntityRecord("strider", XRayEntityCategory.CHARACTER, "Strider", firstBlockIndex = 0),
            XRayEntityRecord("aragorn", XRayEntityCategory.CHARACTER, "Aragorn", firstBlockIndex = 1),
            XRayEntityRecord("king_elessar", XRayEntityCategory.CHARACTER, "King Elessar", firstBlockIndex = 2),
        )
        val aliases = listOf(
            XRayEntityAliasRecord("strider", "The Ranger", firstBlockIndex = 0),
            // Secret royal title only learned in block 3 — must NOT leak before block 4!
            XRayEntityAliasRecord("aragorn", "Heir of Isildur", firstBlockIndex = 3),
        )
        val deltas = listOf(
            XRayEntityDeltaRecord("strider", 0, "A mysterious ranger in Bree.", "Watches Frodo at the Prancing Pony."),
            XRayEntityDeltaRecord("aragorn", 1, "Strider reveals his true name is Aragorn.", "Leads the hobbits toward Rivendell."),
            XRayEntityDeltaRecord("king_elessar", 2, "Prophesied returning king.", "Mentioned in Gondor's annals."),
            XRayEntityDeltaRecord("king_elessar", 3, "Aragorn claims his royal title.", "Crowned King Elessar."),
        )
        // Transitive chain: strider -> aragorn (revealed at block 1), aragorn -> king_elessar (revealed at block 3)
        val merges = listOf(
            XRayAliasMergeRecord("strider", "aragorn", revealedAtBlock = 1),
            XRayAliasMergeRecord("aragorn", "king_elessar", revealedAtBlock = 3),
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
            XRayEntityRecord("a", XRayEntityCategory.CHARACTER, "Alpha", firstBlockIndex = 0),
            XRayEntityRecord("b", XRayEntityCategory.CHARACTER, "Beta", firstBlockIndex = 1),
            XRayEntityRecord("c", XRayEntityCategory.CHARACTER, "Gamma", firstBlockIndex = 2),
        )
        val deltas = listOf(
            XRayEntityDeltaRecord("a", 0, "Alpha bio", "Alpha appears"),
            XRayEntityDeltaRecord("b", 1, "Beta bio", "Beta appears"),
        )
        val cyclicMerges = listOf(
            XRayAliasMergeRecord("a", "b", revealedAtBlock = 1),
            XRayAliasMergeRecord("b", "c", revealedAtBlock = 2),
            XRayAliasMergeRecord("c", "a", revealedAtBlock = 2),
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
                XRayEntityRecord("kaladin", XRayEntityCategory.CHARACTER, "Kaladin Stormblessed", 0),
                XRayEntityRecord("ash", XRayEntityCategory.CHARACTER, "Ash", 0),
            ),
            aliases = listOf(XRayEntityAliasRecord("kaladin", "Bridgeboy", 0)),
            deltas = listOf(
                XRayEntityDeltaRecord("kaladin", 0, "Bridge Four leader.", "Leads squad."),
                XRayEntityDeltaRecord("ash", 0, "Herald.", "Destroys statues."),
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
    fun findBestEntityMatchForPhrase_resolvesTitlePlusNameViaBioPriorMentionsAndHonorificsWithoutFalsePositives() {
        val thaleWithBio = testCard(
            entityId = "thale_pavitar",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Thale Pavitar",
            aliases = listOf("Pavitar"),
            latestBio = "The jari of the court of Yarrow, a priest-like figure who enforces oaths.",
            lastSeenBlockIndex = 5,
        )
        val thaleWithoutJariInBio = testCard(
            entityId = "thale_pavitar",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Thale Pavitar",
            aliases = listOf("Pavitar"),
            latestBio = "A priest of the court of Yarrow who enforces oaths and ancestral fealty.",
            lastSeenBlockIndex = 5,
        )
        val dalinar = testCard(
            entityId = "dalinar_kholin",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Dalinar Kholin",
            aliases = listOf("Dalinar"),
            latestBio = "Highprince of Alethkar and father of Adolin.",
            lastSeenBlockIndex = 4,
        )
        val adolin = testCard(
            entityId = "adolin_kholin",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Adolin Kholin",
            aliases = listOf("Adolin"),
            latestBio = "Skilled duelist and eldest son of Dalinar.",
            lastSeenBlockIndex = 6,
        )
        val elena = testCard(
            entityId = "elena_vance",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Elena Vance",
            aliases = listOf("Vance"),
            latestBio = "Investigates the harbor smuggling ring.",
            lastSeenBlockIndex = 3,
        )
        val alethkar = testCard(
            entityId = "alethkar",
            category = XRayEntityCategory.PLACE,
            canonicalName = "Alethkar",
            latestBio = "Eastern kingdom of Roshar.",
            lastSeenBlockIndex = 2,
        )

        // 1. In-world title + surname ("Jari Pavitar") tapping "Jari" matches via lowercase bio attestation
        assertEquals(
            "thale_pavitar",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Pavitar",
                visibleEntities = listOf(thaleWithBio),
            )?.entityId,
        )
        // Possessive phrase ("Jari Pavitar's") and appositive ("Pavitar the Jari") also match
        assertEquals(
            "thale_pavitar",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Pavitar's",
                visibleEntities = listOf(thaleWithBio),
            )?.entityId,
        )
        assertEquals(
            "thale_pavitar",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Pavitar the Jari",
                visibleEntities = listOf(thaleWithBio),
            )?.entityId,
        )

        // 2. Bio omits coined title ("jari"), but prior excerpt associates lowercase "jari" with Pavitar
        val excerptSnippet = "The purple-faced man, Pavitar, is the jari of the court. A priest who enforces oaths."
        val jariStart = excerptSnippet.indexOf("jari")
        val priorJariMention = XRayMentionExcerpt(
            blockIndex = 1,
            globalCharOffset = 200,
            chapterTitle = "Chapter 20",
            snippet = excerptSnippet,
            matchStartInSnippet = jariStart,
            matchEndInSnippet = jariStart + 4,
        )
        assertNull(
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Pavitar",
                visibleEntities = listOf(thaleWithoutJariInBio),
            ),
        )
        assertEquals(
            "thale_pavitar",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Pavitar",
                visibleEntities = listOf(thaleWithoutJariInBio),
                priorMentionsForTappedWord = listOf(priorJariMention),
            )?.entityId,
        )

        // 3. Standard honorific/title ("Captain Vance") matches CHARACTER even when title absent from bio
        assertEquals(
            "elena_vance",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Captain",
                expandedPhrase = "Captain Vance",
                visibleEntities = listOf(elena),
            )?.entityId,
        )

        // 4. Exact 2-word sub-phrase ("Jari Thale Pavitar") matches even when title absent from bio
        assertEquals(
            "thale_pavitar",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Thale Pavitar",
                visibleEntities = listOf(thaleWithoutJariInBio),
            )?.entityId,
        )

        // 5. Disambiguates shared surname ("Highprince Kholin") to Dalinar over more-recent Adolin
        // whether tapping "Highprince" OR "Kholin"
        val kholinPair = listOf(adolin, dalinar)
        assertEquals(
            "dalinar_kholin",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Highprince",
                expandedPhrase = "Highprince Kholin",
                visibleEntities = kholinPair,
            )?.entityId,
        )
        assertEquals(
            "dalinar_kholin",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Kholin",
                expandedPhrase = "Highprince Kholin",
                visibleEntities = kholinPair,
            )?.entityId,
        )

        // 6. Negative: unindexed relative ("Adolin Kholin") must NOT match Dalinar even though
        // Dalinar's bio mentions "father of Adolin" or "Adolin's"
        val dalinarWithPossessiveBio = dalinar.copy(
            latestBio = "Adolin's father and Highprince of Alethkar.",
        )
        val adolinMentionSnippet = "Dalinar greeted Adolin at the pavilion."
        val adolinIdx = adolinMentionSnippet.indexOf("Adolin")
        val capitalizedAdolinMention = XRayMentionExcerpt(
            blockIndex = 1,
            globalCharOffset = 100,
            chapterTitle = "Chapter 2",
            snippet = adolinMentionSnippet,
            matchStartInSnippet = adolinIdx,
            matchEndInSnippet = adolinIdx + 6,
        )
        assertNull(
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Adolin",
                expandedPhrase = "Adolin Kholin",
                visibleEntities = listOf(dalinar),
                priorMentionsForTappedWord = listOf(capitalizedAdolinMention),
            ),
        )
        assertNull(
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Adolin",
                expandedPhrase = "Adolin Kholin",
                visibleEntities = listOf(dalinarWithPossessiveBio),
            ),
        )

        // 7. Negative: sentence-initial stopwords, genitive "of" phrases, and PLACE targets do not falsely match
        assertNull(
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Suddenly",
                expandedPhrase = "Suddenly Thale Pavitar",
                visibleEntities = listOf(thaleWithBio),
            ),
        )
        assertNull(
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "King",
                expandedPhrase = "King of Alethkar",
                visibleEntities = listOf(alethkar, dalinar),
            ),
        )
        assertNull(
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Son",
                expandedPhrase = "Son of Dalinar",
                visibleEntities = listOf(dalinar),
            ),
        )

        // 8. Exact tapped-word entity still wins if "Jari" is its own standalone CONCEPT card
        val jariConcept = testCard(
            entityId = "jari_concept",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Jari",
            latestBio = "A court priest who enforces oaths.",
            lastSeenBlockIndex = 5,
        )
        assertEquals(
            "jari_concept",
            XRayLocalSearch.findBestEntityMatchForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Pavitar",
                visibleEntities = listOf(thaleWithBio, jariConcept),
            )?.entityId,
        )
    }

    @Test
    fun extractPriorMentions_zeroAllocScanResolvesDescendingTocAndWordBoundariesAcrossManyBlocks() {
        val blocks = ArrayList<DocBlock>()
        val toc = ArrayList<TocEntry>()
        // Create 40 chapters with filler paragraphs; place "Ash" (and false positive "crash") across specific chapters
        for (ch in 0 until 40) {
            toc.add(TocEntry("Chapter ${ch + 1}", blockIndex = blocks.size, charOffset = 0))
            blocks.add(DocBlock.Heading(1, RichText.plain("Chapter ${ch + 1}")))
            val body = when (ch) {
                2 -> "A loud crash rang out, yet ASH stepped calmly into the hall, and later Ash spoke."
                15 -> "No match here, just crashing waves and ashes everywhere."
                28 -> "The herald Ash lingered near the marble pillar."
                39 -> "Final anchor mention: Ash drew her blade, and Ash smiled."
                else -> "Routine filler paragraph for chapter ${ch + 1} with unrelated dialogue."
            }
            blocks.add(DocBlock.Paragraph(RichText.plain(body)))
        }
        // Pass intentionally unsorted TOC to verify sorting fallback too
        val doc = ParsedDocument.create("big_toc", "Big Book", "Author", blocks, toc.reversed())
        val anchorBlockIdx = blocks.lastIndex
        val anchorOffset = doc.globalCharOffset(anchorBlockIdx, (blocks[anchorBlockIdx] as DocBlock.Paragraph).text.plainText.indexOf("Ash"))

        val excerpts = XRayLocalSearch.extractPriorMentions(
            parsedDoc = doc,
            query = "Ash's",
            anchorGlobalCharOffset = anchorOffset,
            maxExcerpts = 5,
        )

        // Expect 3 matches in reverse chronological order: Ch 29 ("Ash"), Ch 3 second ("Ash"), Ch 3 first ("ASH")
        // Must NOT match "crash", "crashing", "ashes", or Ch 40 anchor!
        assertEquals(3, excerpts.size)
        assertEquals("Chapter 29", excerpts[0].chapterTitle)
        assertEquals("Ash", excerpts[0].snippet.substring(excerpts[0].matchStartInSnippet, excerpts[0].matchEndInSnippet))
        assertEquals("Chapter 3", excerpts[1].chapterTitle)
        assertEquals("Ash", excerpts[1].snippet.substring(excerpts[1].matchStartInSnippet, excerpts[1].matchEndInSnippet))
        assertEquals("Chapter 3", excerpts[2].chapterTitle)
        assertEquals("ASH", excerpts[2].snippet.substring(excerpts[2].matchStartInSnippet, excerpts[2].matchEndInSnippet))
        assertTrue(excerpts[1].globalCharOffset > excerpts[2].globalCharOffset)
    }

    @Test
    fun extractTextRange_backwardScanMatchesForwardTruncationParityAndCapsSingleHugeBlock() {
        val blocks = (0 until 30).map { i ->
            DocBlock.Paragraph(RichText.plain("Paragraph $i contains distinct marker_${i}_text and several trailing words."))
        }
        val doc = ParsedDocument.create("range_parity", "Book", "Author", blocks)
        val endOffset = doc.totalChars - 5

        // Compute reference forward result for comparison
        val fullForward = blocks.indices.mapNotNull { idx ->
            val bs = doc.blockStartOffsets[idx]
            val raw = (blocks[idx] as DocBlock.Paragraph).text.plainText
            val ls = (0 - bs).coerceIn(0, raw.length)
            val le = (endOffset - bs).coerceIn(ls, raw.length)
            if (le > ls) raw.substring(ls, le).trim().takeIf { it.isNotEmpty() } else null
        }.joinToString("\n\n")

        // 1. Range <= maxChars matches byte-for-byte, and non-zero startGlobalCharOffset respects lower/upper bounds
        assertEquals(
            fullForward,
            XRayLocalSearch.extractTextRange(doc, 0, endOffset, maxChars = fullForward.length + 100),
        )
        val nonZeroStartSlice = XRayLocalSearch.extractTextRange(
            doc,
            startGlobalCharOffset = doc.blockStartOffsets[5],
            endGlobalCharOffsetExclusive = doc.globalCharOffset(6, 11),
            maxChars = fullForward.length,
        )
        assertTrue(nonZeroStartSlice.startsWith("Paragraph 5"))
        assertTrue(nonZeroStartSlice.contains("Paragraph 6"))
        assertFalse(nonZeroStartSlice.contains("Paragraph 4"))
        assertFalse(nonZeroStartSlice.contains("marker_6_text"))

        // 2. Range > maxChars matches trailing forward truncation byte-for-byte
        val maxChars = 400
        val cutStart = fullForward.length - maxChars
        val nextSpace = fullForward.indexOf(' ', startIndex = cutStart)
        val expectedTruncated = if (nextSpace in cutStart until (cutStart + 80).coerceAtMost(fullForward.length)) {
            fullForward.substring(nextSpace + 1)
        } else {
            fullForward.substring(cutStart)
        }
        val actualTruncated = XRayLocalSearch.extractTextRange(doc, 0, endOffset, maxChars = maxChars)
        assertEquals(expectedTruncated, actualTruncated)
        assertTrue(actualTruncated.length <= maxChars)
        assertTrue(actualTruncated.contains("marker_29_text"))
        assertFalse(actualTruncated.contains("marker_0_text"))

        // 3. Single huge block > maxChars extracts strictly trailing <= maxChars before endOffset
        val huge = "START_MARKER " + "word ".repeat(2_000) + "BEFORE_END AFTER_END"
        val hugeDoc = ParsedDocument.create("huge_blk", "Huge", null, listOf(DocBlock.Paragraph(RichText.plain(huge))))
        val stopAt = huge.indexOf("AFTER_END")
        val hugeSlice = XRayLocalSearch.extractTextRange(hugeDoc, 0, stopAt, maxChars = 120)
        assertTrue(hugeSlice.length <= 120)
        assertTrue(hugeSlice.endsWith("BEFORE_END"))
        assertFalse(hugeSlice.contains("AFTER_END"))
        assertFalse(hugeSlice.contains("START_MARKER"))
    }

    @Test
    fun buildRecapSnapshot_composesPeriodicRollupWithTrailingBlockSummariesAndExposesTargetBlocks() {
        val periodicBlocks = listOf(
            XRayBlockSummary(0, "Chapter 1", 0, 1_000, "Beat 0.", storySoFar = null),
            XRayBlockSummary(1, "Chapter 2", 1_000, 2_000, "Beat 1.", storySoFar = null),
            XRayBlockSummary(2, "Chapter 3", 2_000, 3_000, "Beat 2.", storySoFar = "Rollup through ch 3."),
            XRayBlockSummary(3, "Chapter 4", 3_000, 4_000, "Beat 3.", storySoFar = null),
            XRayBlockSummary(4, "Chapter 5", 4_000, 5_000, "Beat 4.", storySoFar = null),
        )
        val partialState = XRayBookStateRecord(
            docId = "b_periodic",
            contentHash = "h1",
            status = XRayBookIndexStatus.READY,
            totalBlocks = 12,
            completedBlocks = 5,
            targetBlocks = 8,
        )

        // Before first rollup (cutoff = 2 -> blocks 0, 1): joins trailing blockSummaries
        val beforeRollup = XRayLocalSearch.buildRecapSnapshot(
            docId = "b_periodic",
            bookState = partialState,
            blocks = periodicBlocks,
            leftPageStartCharOffset = 2_000,
            isFinishedBook = false,
        )
        assertEquals("Beat 0.\n\nBeat 1.", beforeRollup.storySoFar)
        assertEquals(8, beforeRollup.targetBlocks)
        assertTrue(beforeRollup.isPartiallyIndexed)
        assertFalse(beforeRollup.isFullBookIndexed)

        // Exactly at rollup block 2 (cutoff = 3 -> blocks 0, 1, 2): uses rolled-up storySoFar alone
        val atRollup = XRayLocalSearch.buildRecapSnapshot(
            docId = "b_periodic",
            bookState = partialState,
            blocks = periodicBlocks,
            leftPageStartCharOffset = 3_000,
            isFinishedBook = false,
        )
        assertEquals("Rollup through ch 3.", atRollup.storySoFar)

        // After rollup (cutoff = 5 -> blocks 0..4): composes rollup + trailing blocks 3 and 4
        val afterRollup = XRayLocalSearch.buildRecapSnapshot(
            docId = "b_periodic",
            bookState = partialState,
            blocks = periodicBlocks,
            leftPageStartCharOffset = 5_000,
            isFinishedBook = false,
        )
        assertEquals("Rollup through ch 3.\n\nBeat 3.\n\nBeat 4.", afterRollup.storySoFar)

        // Full book indexed helper
        val fullState = partialState.copy(completedBlocks = 12, targetBlocks = null)
        val fullSnap = XRayLocalSearch.buildRecapSnapshot(
            docId = "b_periodic",
            bookState = fullState,
            blocks = periodicBlocks,
            leftPageStartCharOffset = 5_000,
            isFinishedBook = false,
        )
        assertTrue(fullSnap.isFullBookIndexed)
        assertFalse(fullSnap.isPartiallyIndexed)
        assertNull(fullSnap.targetBlocks)
    }

    @Test
    fun matchEntitiesOnPage_guardsShortCapitalizedAliasesCaseSensitivelyAndBlankBioFallsBackToPriorBio() {
        val entities = XRayLocalSearch.resolveVisibleEntities(
            entities = listOf(
                XRayEntityRecord("dinios_kol", XRayEntityCategory.CHARACTER, "Dinios Kol", firstBlockIndex = 0),
                XRayEntityRecord("afp", XRayEntityCategory.CONCEPT, "Australian Federal Police", firstBlockIndex = 0),
            ),
            aliases = listOf(
                XRayEntityAliasRecord("dinios_kol", "Din", firstBlockIndex = 0),
                XRayEntityAliasRecord("afp", "AFP", firstBlockIndex = 0),
            ),
            deltas = listOf(
                XRayEntityDeltaRecord("dinios_kol", 0, "Engraver serving Ana Dolabra.", "Arrives at the estate."),
                // Blank bioSnapshot on returning entity must preserve timeline event and keep prior bio
                XRayEntityDeltaRecord("dinios_kol", 1, "", "Inspects the locked ledger."),
                XRayEntityDeltaRecord("afp", 0, "Australian law enforcement agency.", "Opens investigation."),
            ),
            aliasMerges = emptyList(),
            blocksByIndex = sampleBlocks.associateBy { it.blockIndex },
            effectiveCutoff = 2,
        )

        val dinCard = entities.single { it.entityId == "dinios_kol" }
        assertEquals("Engraver serving Ana Dolabra.", dinCard.latestBio)
        assertEquals(listOf(1, 0), dinCard.timeline.map { it.blockIndex })
        assertEquals("Inspects the locked ledger.", dinCard.timeline[0].eventInBlock)

        // Lowercase "din and chaos" and "afp" must NOT match capitalized <=3-char aliases "Din" / "AFP"
        val noFalsePositive = XRayLocalSearch.matchEntitiesOnPage(
            pageText = "A deafening din and chaos filled the market while an afp tag sat unused.",
            visibleEntities = entities,
        )
        assertTrue("Expected no false matches, got ${noFalsePositive.map { it.entityId }}", noFalsePositive.isEmpty())

        // Exact capitalized "Din!" and "AFP" DO match
        val exactMatches = XRayLocalSearch.matchEntitiesOnPage(
            pageText = "Din! Did the AFP confirm the arrest?",
            visibleEntities = entities,
        )
        assertEquals(listOf("dinios_kol", "afp"), exactMatches.map { it.entityId })
    }

    private fun testCard(
        entityId: String,
        category: XRayEntityCategory = XRayEntityCategory.CHARACTER,
        canonicalName: String = entityId,
        aliases: List<String> = emptyList(),
        latestBio: String = "",
        lastSeenBlockIndex: Int = 0,
        mentionCount: Int = 1,
    ): XRayEntityCard {
        val timeline = (0 until mentionCount).map { idx ->
            XRayEntityTimelineEntry(
                blockIndex = (lastSeenBlockIndex - idx).coerceAtLeast(0),
                blockTitle = "Section",
                bioSnapshot = latestBio,
                eventInBlock = "Event $idx",
            )
        }
        return XRayEntityCard(
            entityId = entityId,
            category = category,
            canonicalName = canonicalName,
            aliases = aliases,
            firstBlockIndex = 0,
            latestBio = latestBio,
            timeline = timeline,
            lastSeenBlockIndex = lastSeenBlockIndex,
        )
    }

    @Test
    fun rankEntitiesForIndex_prioritizesOnPageMentionsAndRecencyWithDeterministicTiebreakers() {
        assertTrue(
            XRayLocalSearch.rankEntitiesForIndex(
                entities = emptyList(),
                onThisPageEntityIds = setOf("kaladin"),
                effectiveCutoff = 10,
            ).isEmpty(),
        )

        val onPageMinorOld = testCard(
            entityId = "minor_on_page",
            canonicalName = "Zebra Guard",
            lastSeenBlockIndex = 1,
            mentionCount = 1,
        )
        val majorRecent = testCard(
            entityId = "major_recent",
            canonicalName = "Kaladin",
            lastSeenBlockIndex = 19,
            mentionCount = 20,
        )
        val minorCurrent = testCard(
            entityId = "minor_current",
            canonicalName = "Messenger",
            lastSeenBlockIndex = 20,
            mentionCount = 1,
        )
        val minorEarlyForgotten = testCard(
            entityId = "minor_forgotten",
            canonicalName = "Early Innkeeper",
            lastSeenBlockIndex = 0,
            mentionCount = 1,
        )
        val tieAlpha = testCard(
            entityId = "tie_a",
            canonicalName = "Alpha",
            lastSeenBlockIndex = 5,
            mentionCount = 2,
        )
        val tieBeta = testCard(
            entityId = "tie_b",
            canonicalName = "beta",
            lastSeenBlockIndex = 5,
            mentionCount = 2,
        )

        val ranked = XRayLocalSearch.rankEntitiesForIndex(
            entities = listOf(
                minorEarlyForgotten,
                tieBeta,
                minorCurrent,
                majorRecent,
                onPageMinorOld,
                tieAlpha,
            ),
            onThisPageEntityIds = setOf("minor_on_page"),
            effectiveCutoff = 21,
        )

        // 1. On-page always first regardless of low mention count / older block
        // 2. Major character (20 mentions, 1 block ago) outranks 1-mention latest-block minor character
        // 3. Newly introduced minor character (blocksAgo = 0) outranks tied/older forgotten ones
        // 4. Ties fall back alphabetically case-insensitively (Alpha before beta)
        assertEquals(
            listOf(
                "minor_on_page",
                "major_recent",
                "minor_current",
                "tie_a",
                "tie_b",
                "minor_forgotten",
            ),
            ranked.map { it.entityId },
        )
    }

    @Test
    fun rankEntitiesForIndex_searchTiersAndExactCategoryKeywordsPreventFalsePositives() {
        val bioMatch = testCard(
            entityId = "bio_kal",
            category = XRayEntityCategory.PLACE,
            canonicalName = "Hearthstone",
            latestBio = "Where Kal spent his youth.",
            lastSeenBlockIndex = 10,
            mentionCount = 15,
        )
        val aliasPrefixMatch = testCard(
            entityId = "alias_prefix",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Bridge Four Leader",
            aliases = listOf("Kaladin"),
            lastSeenBlockIndex = 2,
            mentionCount = 1,
        )
        val canonicalContainsMatch = testCard(
            entityId = "name_contains",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Young Kal",
            lastSeenBlockIndex = 10,
            mentionCount = 15,
        )
        val canonicalPrefixMatch = testCard(
            entityId = "name_prefix",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Kaladin Stormblessed",
            lastSeenBlockIndex = 5,
            mentionCount = 3,
        )
        val loreStormlight = testCard(
            entityId = "stormlight",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Stormlight",
            latestBio = "Luminous sphere energy.",
            lastSeenBlockIndex = 8,
            mentionCount = 10,
        )
        val placePlains = testCard(
            entityId = "shattered_plains",
            category = XRayEntityCategory.PLACE,
            canonicalName = "Shattered Plains",
            latestBio = "Fractured plateau.",
            lastSeenBlockIndex = 6,
            mentionCount = 5,
        )

        val entities = listOf(
            bioMatch,
            aliasPrefixMatch,
            canonicalContainsMatch,
            canonicalPrefixMatch,
            loreStormlight,
            placePlains,
        )

        // Tier 0 (prefix on canonical/alias) > Tier 1 (substring on canonical/alias) > Tier 2 (bio)
        // Within Tier 0, canonicalPrefixMatch has higher score (more recent + more mentions) than aliasPrefixMatch
        val kalResults = XRayLocalSearch.rankEntitiesForIndex(
            entities = entities,
            onThisPageEntityIds = emptySet(),
            effectiveCutoff = 12,
            query = "  kal ",
        )
        assertEquals(
            listOf("name_prefix", "alias_prefix", "name_contains", "bio_kal"),
            kalResults.map { it.entityId },
        )

        // Exact category keyword matches only that category
        assertEquals(
            listOf("bio_kal", "shattered_plains"),
            XRayLocalSearch.rankEntitiesForIndex(entities, emptySet(), 12, query = "places").map { it.entityId },
        )
        assertEquals(
            listOf("stormlight"),
            XRayLocalSearch.rankEntitiesForIndex(entities, emptySet(), 12, query = "lore").map { it.entityId },
        )
        assertEquals(
            listOf("name_contains", "name_prefix", "alias_prefix"),
            XRayLocalSearch.rankEntitiesForIndex(entities, emptySet(), 12, query = "people").map { it.entityId },
        )

        // Partial substrings like "or" or "lor" must NOT match "Lore" category label
        // ("or" matches "Stormlight" bio/name? Wait: "Stormlight" contains "or", "Bridge Four Leader" does not;
        // "lor" does NOT appear in any name/alias/bio -> empty!)
        assertTrue(
            XRayLocalSearch.rankEntitiesForIndex(entities, emptySet(), 12, query = "lor").isEmpty(),
        )
        // "or" matches "Stormlight" (name contains "or") but NOT unrelated Lore cards without "or"
        val extraLoreWithoutOr = testCard(
            entityId = "spren",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Spren",
            latestBio = "Spirits of emotion.",
        )
        val orResults = XRayLocalSearch.rankEntitiesForIndex(
            entities = listOf(extraLoreWithoutOr, loreStormlight),
            onThisPageEntityIds = emptySet(),
            effectiveCutoff = 12,
            query = "or",
        )
        assertEquals(listOf("stormlight"), orResults.map { it.entityId })
    }

    @Test
    fun findEntityMatchesForPhrase_collectsMultiEntityMatchesAcrossTiersAndCapsAndPreservesNegativeGuards() {
        val jariConcept = testCard(
            entityId = "jari_concept",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Jari",
            latestBio = "A court priest who enforces oaths.",
            lastSeenBlockIndex = 5,
        )
        val thaleWithBio = testCard(
            entityId = "thale_pavitar",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Thale Pavitar",
            aliases = listOf("Pavitar"),
            latestBio = "Serves as the jari of the court of Yarrow.",
            lastSeenBlockIndex = 5,
        )
        val thaleWithoutJariInBio = testCard(
            entityId = "thale_pavitar",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Thale Pavitar",
            aliases = listOf("Pavitar"),
            latestBio = "A priest of the court of Yarrow who enforces oaths.",
            lastSeenBlockIndex = 5,
        )
        val snippet = "The purple-faced man, Pavitar, is the jari of the court."
        val jariStart = snippet.indexOf("jari")
        val priorJariMention = XRayMentionExcerpt(
            blockIndex = 1,
            globalCharOffset = 200,
            chapterTitle = "Chapter 20",
            snippet = snippet,
            matchStartInSnippet = jariStart,
            matchEndInSnippet = jariStart + 4,
        )

        // 1. "Jari Pavitar" returns BOTH Jari (Concept) and Thale Pavitar (Character) via bio
        assertEquals(
            listOf("jari_concept", "thale_pavitar"),
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Pavitar",
                visibleEntities = listOf(thaleWithBio, jariConcept),
            ).map { it.entityId },
        )

        // 2. "Jari Pavitar" returns BOTH even when "jari" is omitted from Pavitar's bio if priorMentions attests it
        assertEquals(
            listOf("jari_concept"),
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Pavitar",
                visibleEntities = listOf(thaleWithoutJariInBio, jariConcept),
            ).map { it.entityId },
        )
        assertEquals(
            listOf("jari_concept", "thale_pavitar"),
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "Jari",
                expandedPhrase = "Jari Pavitar",
                visibleEntities = listOf(thaleWithoutJariInBio, jariConcept),
                priorMentionsForTappedWord = listOf(priorJariMention),
            ).map { it.entityId },
        )

        // 3. Shared surname "Kholin" orders title-attested card first, then remaining in visibleEntities order, capped by maxMatches
        val adolin = testCard(
            entityId = "adolin_kholin",
            canonicalName = "Adolin Kholin",
            latestBio = "Skilled duelist.",
            lastSeenBlockIndex = 8,
        )
        val dalinar = testCard(
            entityId = "dalinar_kholin",
            canonicalName = "Dalinar Kholin",
            latestBio = "Highprince of Alethkar.",
            lastSeenBlockIndex = 6,
        )
        val jasnah = testCard(
            entityId = "jasnah_kholin",
            canonicalName = "Jasnah Kholin",
            latestBio = "Scholar and radiant.",
            lastSeenBlockIndex = 4,
        )
        val kholinCards = listOf(adolin, dalinar, jasnah)
        assertEquals(
            listOf("dalinar_kholin", "adolin_kholin", "jasnah_kholin"),
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "Kholin",
                expandedPhrase = "Highprince Kholin",
                visibleEntities = kholinCards,
                maxMatches = 6,
            ).map { it.entityId },
        )
        assertEquals(
            listOf("dalinar_kholin", "adolin_kholin"),
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "Kholin",
                expandedPhrase = "Highprince Kholin",
                visibleEntities = kholinCards,
                maxMatches = 2,
            ).map { it.entityId },
        )

        // 4. Negative guards return empty list
        val alethkar = testCard(
            entityId = "alethkar",
            category = XRayEntityCategory.PLACE,
            canonicalName = "Alethkar",
            latestBio = "Eastern kingdom.",
        )
        assertTrue(
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "Adolin",
                expandedPhrase = "Adolin Kholin",
                visibleEntities = listOf(dalinar),
            ).isEmpty(),
        )
        assertTrue(
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "Suddenly",
                expandedPhrase = "Suddenly Thale Pavitar",
                visibleEntities = listOf(thaleWithBio),
            ).isEmpty(),
        )
        assertTrue(
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "King",
                expandedPhrase = "King of Alethkar",
                visibleEntities = listOf(alethkar, dalinar),
            ).isEmpty(),
        )
        assertTrue(
            XRayLocalSearch.findEntityMatchesForPhrase(
                tappedWord = "Son",
                expandedPhrase = "Son of Dalinar",
                visibleEntities = listOf(dalinar),
            ).isEmpty(),
        )
    }
}
