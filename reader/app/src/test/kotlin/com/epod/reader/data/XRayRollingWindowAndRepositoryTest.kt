package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.testutil.FakeXRayLlmClient
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.InMemoryReadingSessionHistoryDao
import com.epod.reader.testutil.InMemoryXRayApiKeyStore
import com.epod.reader.testutil.InMemoryXRayDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.RecordingXRaySchedulerPort
import com.epod.reader.testutil.TestSyncHarness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.db.ReadingSessionHistoryEntity
import com.epod.reader.data.db.XRayDao
import com.epod.reader.data.xray.XRayBookIndexer
import com.epod.reader.data.xray.XRayEnqueueResult
import com.epod.reader.data.xray.XRayError
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayLlmBlockResult
import com.epod.reader.data.xray.XRayLlmEntityDelta
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayThinkingLevel

@OptIn(ExperimentalCoroutinesApi::class)
class XRayRollingWindowAndRepositoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun repositoryApis_coverAutoIndexRefinementsExplainCacheStatsBundleAndOrphanPrune() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val book1 = sampleBookEntity("book_1")
        val book2 = sampleBookEntity("book_2")
        val docDao = InMemoryReaderDocumentDao(listOf(book1, book2))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyRepoApiTestKey1234567890ABCD")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
        val scheduler = RecordingXRaySchedulerPort()
        var capturedRefineLabel = ""
        var capturedRefineExcerpt = ""
        var capturedExplainTerm = ""
        var capturedExplainExcerpts: List<String> = emptyList()

        val llm = FakeXRayLlmClient(
            onRefineRecap = { label, excerpt ->
                capturedRefineLabel = label
                capturedRefineExcerpt = excerpt
                "Refined summary for $label"
            },
            onExplain = { term, excerpts ->
                capturedExplainTerm = term
                capturedExplainExcerpts = excerpts
                "Spoiler-free explanation for $term"
            },
        )
        val parsed = sampleParsedBook("book_1", chapterCount = 2)
        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = llm,
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { parsed },
            ioDispatcher = dispatcher,
        )

        // 1. maybeTriggerAutoIndex gating: pref off -> false; cellular -> false; below threshold -> false; Wi-Fi + threshold -> true
        assertFalse(repo.maybeTriggerAutoIndex("book_1", activeSessionElapsedMs = 150_000L, sessionProgressDelta = 0.05f))
        prefs.setXRayAutoIndexOnWifi(true)
        assertFalse(repo.maybeTriggerAutoIndex("book_1", activeSessionElapsedMs = 150_000L, sessionProgressDelta = 0.05f))
        net.setState(isConnected = true, isUnmeteredWifi = true)
        assertFalse(repo.maybeTriggerAutoIndex("book_1", activeSessionElapsedMs = 30_000L, sessionProgressDelta = 0.005f))
        assertTrue(repo.maybeTriggerAutoIndex("book_1", activeSessionElapsedMs = 120_000L, sessionProgressDelta = 0f))
        assertEquals(XRayBookIndexStatus.QUEUED, xrayDao.getBookState("book_1")?.resolvedStatus)
        // Second trigger returns false because already QUEUED
        assertFalse(repo.maybeTriggerAutoIndex("book_1", activeSessionElapsedMs = 200_000L, sessionProgressDelta = 0.05f))

        // 2. getCacheStats exposes totalTrackedBookCount even for 0-block queued/failed rows (#24)
        val statsBeforeIndex = repo.getCacheStats()
        assertEquals(0, statsBeforeIndex.indexedBookCount)
        assertEquals(1, statsBeforeIndex.totalTrackedBookCount)

        // Index book_1 and verify getBookXRayBundle + getCacheStats
        repo.processPendingBooks()
        val statsAfterIndex = repo.getCacheStats()
        assertEquals(1, statsAfterIndex.indexedBookCount)
        assertEquals(1, statsAfterIndex.readyBookCount)
        assertEquals(1, statsAfterIndex.totalTrackedBookCount)
        assertEquals(2, statsAfterIndex.totalBlockCount)

        val bundle = repo.getBookXRayBundle(
            docId = "book_1",
            leftPageStartCharOffset = parsed.totalChars,
            totalDocChars = parsed.totalChars,
            isFinishedBook = true,
        )
        assertEquals(XRayBookIndexStatus.READY, bundle.recapSnapshot.status)
        assertEquals(2, bundle.recapSnapshot.effectiveCutoff)

        // 3. refineCurrentChapterRecap
        val ch1End = parsed.blockStartOffsets[2]
        val chRefineRes = repo.refineCurrentChapterRecap(
            doc = book1,
            parsedDoc = parsed,
            currentCharOffset = ch1End,
            priorStorySoFar = "Prior story",
            chapterStartCharOffset = 0,
            chapterTitle = "Chapter 1",
        )
        assertTrue(chRefineRes.isSuccess)
        assertEquals("Refined summary for Chapter 1", chRefineRes.getOrNull())
        assertEquals("Chapter 1", capturedRefineLabel)
        assertTrue(capturedRefineExcerpt.contains("Kaladin"))

        val blankRefine = repo.refineCurrentChapterRecap(
            doc = book1,
            parsedDoc = parsed,
            currentCharOffset = 0,
            priorStorySoFar = null,
            chapterStartCharOffset = 0,
            chapterTitle = "Chapter 1",
        )
        assertTrue(blankRefine.exceptionOrNull() is XRayError.MalformedResponse)

        // 4. explainTermOnline extracts prior mentions and redacts leaked key on errors
        val explainRes = repo.explainTermOnline(
            doc = book1,
            parsedDoc = parsed,
            term = "Kaladin",
            anchorGlobalCharOffset = parsed.totalChars,
        )
        assertTrue(explainRes.isSuccess)
        assertEquals("Spoiler-free explanation for Kaladin", explainRes.getOrNull())
        assertEquals("Kaladin", capturedExplainTerm)
        assertTrue(capturedExplainExcerpts.isNotEmpty())

        llm.onExplain = { _, _ ->
            throw XRayError.Network("Upstream error with key ${keyStore.getGeminiApiKey()}")
        }
        val leakedErr = repo.explainTermOnline(book1, parsed, "Kaladin", parsed.totalChars).exceptionOrNull()
        assertNotNull(leakedErr)
        assertFalse("API key must be redacted in Result.failure", leakedErr!!.message.orEmpty().contains("AIzaSy"))

        // 6. pruneOrphanedBooks removes orphaned book_2 state & sessions while preserving book_1
        repo.enqueueBookIndex("book_2", allowCellular = false)
        sessionHistoryDao.insert(
            ReadingSessionHistoryEntity(docId = "book_1", startTimeMs = 1L, endTimeMs = 2L, durationSeconds = 60, startProgress = 0f, endProgress = 0.1f),
        )
        sessionHistoryDao.insert(
            ReadingSessionHistoryEntity(docId = "book_2", startTimeMs = 1L, endTimeMs = 2L, durationSeconds = 60, startProgress = 0f, endProgress = 0.1f),
        )
        repo.pruneOrphanedBooks(validBookIds = setOf("book_1"))
        assertNotNull(xrayDao.getBookState("book_1"))
        assertNull(xrayDao.getBookState("book_2"))
        assertNotNull(sessionHistoryDao.getRecentForDoc("book_1", 1).firstOrNull())
        assertNull(sessionHistoryDao.getRecentForDoc("book_2", 1).firstOrNull())
    }


    @Test
    fun rollingWindow_stopsAt8BlocksAutoTopsUpWithin3BlocksExpandsToFullBookMidRunAndNeverShrinks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_long")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyRollingWindowKey1234567890A")
        val prefs = InMemoryAppPreferences(xrayAutoIndexOnWifi = true)
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()
        val parsed = sampleParsedBook("book_long", chapterCount = 14)

        val llm = FakeXRayLlmClient(
            onIndexBlock = { idx, _, _, _, _, _ ->
                val rollup = XRayBookIndexer.shouldRollUpStorySoFar(idx, 14)
                XRayLlmBlockResult(
                    blockSummary = "Summary $idx.",
                    storySoFar = if (rollup) "Rollup through $idx." else null,
                    entityDeltas = emptyList(),
                )
            },
        )
        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = llm,
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { parsed },
            ioDispatcher = dispatcher,
        )

        // 1. Auto-index triggers 8-block rolling window from offset 0
        assertTrue(
            repo.maybeTriggerAutoIndex(
                docId = "book_long",
                activeSessionElapsedMs = 130_000L,
                sessionProgressDelta = 0.02f,
                currentCharOffset = 0,
            ),
        )
        assertEquals(8, xrayDao.getBookState("book_long")?.targetBlocks)

        // Indexing stops cleanly at READY with completedBlocks = 8 (< 14) and preserves targetBlocks = 8
        val run1 = repo.processPendingBooks()
        assertTrue(run1.processedAny)
        val afterWindow1 = xrayDao.getBookState("book_long")!!
        assertEquals(XRayBookIndexStatus.READY, afterWindow1.resolvedStatus)
        assertEquals(8, afterWindow1.completedBlocks)
        assertEquals(14, afterWindow1.totalBlocks)
        assertEquals(8, afterWindow1.targetBlocks)
        assertEquals((0..7).toList(), llm.indexedBlockIndices)

        // Verify periodic 3-block storySoFar rollup cadence: blocks 2 & 5 rolled up; 0,1,3,4,6,7 omitted
        assertEquals(
            mapOf(
                0 to false,
                1 to false,
                2 to true,
                3 to false,
                4 to false,
                5 to true,
                6 to false,
                7 to false,
            ),
            llm.observedIncludeStorySoFarByBlock,
        )
        assertEquals(
            mapOf(
                0 to null,
                1 to null,
                2 to null,
                3 to 2,
                4 to 2,
                5 to 2,
                6 to 5,
                7 to 5,
            ),
            llm.observedPriorStoryThroughBlockByBlock,
        )
        assertNull(xrayDao.getBlocks("book_long")[0].storySoFar)
        assertEquals("Rollup through 2.", xrayDao.getBlocks("book_long")[2].storySoFar)
        assertNull(xrayDao.getBlocks("book_long")[7].storySoFar)

        // 2. Reader at block 4 (4 + 3 = 7 < 8) -> does NOT top up
        val blocks = xrayDao.getBlocks("book_long")
        assertFalse(repo.maybeTopUpRollingWindow("book_long", currentCharOffset = blocks[4].startCharOffset))
        assertEquals(XRayBookIndexStatus.READY, xrayDao.getBookState("book_long")!!.resolvedStatus)

        // 3. Reader advances to block 5 (5 + 3 = 8 >= 8) -> auto-tops-up targetBlocks to 13!
        assertTrue(
            repo.maybeTriggerAutoIndex(
                docId = "book_long",
                activeSessionElapsedMs = 5_000L,
                sessionProgressDelta = 0.001f,
                currentCharOffset = blocks[5].startCharOffset,
            ),
        )
        val queuedTopUp = xrayDao.getBookState("book_long")!!
        assertEquals(XRayBookIndexStatus.QUEUED, queuedTopUp.resolvedStatus)
        assertEquals(13, queuedTopUp.targetBlocks)

        // 4. Mid-run expansion: pause HTTP on block 12 (the ceiling block of target=13), tap "Index Full Book"
        //    (targetBlocks = null) while INDEXING, and verify the loop seamlessly continues to block 13 -> full book READY!
        val block12Started = CompletableDeferred<Unit>()
        val releaseBlock12 = CompletableDeferred<Unit>()
        llm.onIndexBlock = { idx, _, _, _, _, _ ->
            if (idx == 12) {
                block12Started.complete(Unit)
                releaseBlock12.await()
            }
            val rollup = XRayBookIndexer.shouldRollUpStorySoFar(idx, 14)
            XRayLlmBlockResult(
                blockSummary = "Summary $idx.",
                storySoFar = if (rollup) "Rollup through $idx." else null,
                entityDeltas = emptyList(),
            )
        }
        llm.indexedBlockIndices.clear()
        val midRunJob = launch(dispatcher) { repo.processPendingBooks() }
        runCurrent()
        block12Started.await()

        assertEquals(XRayBookIndexStatus.INDEXING, xrayDao.getBookState("book_long")!!.resolvedStatus)
        val expandResult = repo.enqueueBookIndex(
            docId = "book_long",
            allowCellular = false,
            targetBlocks = null,
        )
        assertTrue(expandResult is XRayEnqueueResult.Queued)
        val expandedMidRun = xrayDao.getBookState("book_long")!!
        assertEquals("Expanding mid-run must preserve INDEXING status", XRayBookIndexStatus.INDEXING, expandedMidRun.resolvedStatus)
        assertNull("Expanding to Full Book must clear targetBlocks to null", expandedMidRun.targetBlocks)

        // Never-shrink guard: requesting a smaller rolling window while full-book target is active must keep null
        repo.enqueueBookIndex("book_long", allowCellular = false, targetBlocks = 10)
        assertNull("Full-book targetBlocks=null must never shrink back to 10", xrayDao.getBookState("book_long")!!.targetBlocks)

        releaseBlock12.complete(Unit)
        midRunJob.join()

        val finalState = xrayDao.getBookState("book_long")!!
        assertEquals(XRayBookIndexStatus.READY, finalState.resolvedStatus)
        assertEquals(14, finalState.completedBlocks)
        assertNull("Full-book completion must clear targetBlocks", finalState.targetBlocks)
        assertEquals((8..13).toList(), llm.indexedBlockIndices)
        assertEquals(true, llm.observedIncludeStorySoFarByBlock[13])
    }


    @Test
    fun indexer_appliesLexicalEntityPreMatchingCompact120RosterShortAliasGuardAndThinkingLevel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_seeds")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyLexicalSeedsKey1234567890AB")
        val prefs = InMemoryAppPreferences(
            xrayModelId = "gemini-3.8-flash",
            xrayThinkingLevel = XRayThinkingLevel.HIGH,
        )
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()

        // Build a 2-chapter book where block 1 mentions dormant entity #1 ("Din") and entity #45 ("Shattered Plains"),
        // plus lowercase "din and chaos" to verify short capitalized alias "Din" doesn't falsely trigger on entity #2 ("Kov")
        val docBlocks = listOf(
            DocBlock.Heading(1, RichText.plain("Chapter 1")),
            DocBlock.Paragraph(RichText.plain("Introductory chapter introducing a cast of fifty named characters.")),
            DocBlock.PageBreak,
            DocBlock.Heading(1, RichText.plain("Chapter 2")),
            DocBlock.Paragraph(RichText.plain("A loud din and chaos echoed until Din reached the Shattered Plains.")),
        )
        val parsed = ParsedDocument.create(
            docId = "book_seeds",
            title = "Chronicles",
            author = "Author",
            blocks = docBlocks,
            toc = listOf(
                TocEntry("Chapter 1", blockIndex = 0, charOffset = 0),
                TocEntry("Chapter 2", blockIndex = 3, charOffset = 0),
            ),
        )

        val llm = FakeXRayLlmClient(
            onIndexBlock = { idx, _, _, _, _, _ ->
                if (idx == 0) {
                    val deltas = (1..50).map { n ->
                        when (n) {
                            1 -> XRayLlmEntityDelta("ent_01", "Dinios Kol", XRayEntityCategory.CHARACTER, listOf("Din"), "Engraver.", "Arrives.")
                            2 -> XRayLlmEntityDelta("ent_02", "Kov", XRayEntityCategory.CHARACTER, listOf("Din_unused"), "Guard.", "Stands watch.")
                            45 -> XRayLlmEntityDelta("ent_45", "Shattered Plains", XRayEntityCategory.PLACE, emptyList(), "War plateau.", "Mentioned.")
                            else -> XRayLlmEntityDelta(
                                entityId = "ent_%02d".format(n),
                                name = "Character %02d".format(n),
                                category = XRayEntityCategory.CHARACTER,
                                aliases = emptyList(),
                                bioSnapshot = "Bio $n.",
                                eventInBlock = "Appears in ch 1.",
                            )
                        }
                    }
                    XRayLlmBlockResult("Ch1 summary.", null, deltas)
                } else {
                    // Emit blank bioSnapshot for returning ent_01 to verify blank bio persists cleanly
                    XRayLlmBlockResult(
                        blockSummary = "Ch2 summary.",
                        storySoFar = "Story through ch2.",
                        entityDeltas = listOf(
                            XRayLlmEntityDelta("ent_01", "Dinios Kol", XRayEntityCategory.CHARACTER, emptyList(), "", "Reaches the plains."),
                        ),
                    )
                }
            },
        )
        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = llm,
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { parsed },
            ioDispatcher = dispatcher,
        )

        repo.enqueueBookIndex("book_seeds", allowCellular = false)
        repo.processPendingBooks()

        val activeOnBlock1 = llm.observedActiveSeedsByBlock[1]!!
        val compactOnBlock1 = llm.observedCompactRosterByBlock[1]!!
        assertEquals(40, activeOnBlock1.size)
        assertEquals(10, compactOnBlock1.size)
        val activeIds = activeOnBlock1.map { it.entityId }
        assertTrue("Lexically matched 'Din' must be promoted into top-40 active seeds", "ent_01" in activeIds)
        assertTrue("Lexically matched 'Shattered Plains' (#45) must be promoted into top-40 active seeds", "ent_45" in activeIds)
        // Verify stable (firstBlockIndex, entityId) ordering on both lists
        assertEquals(activeIds.sorted(), activeIds)
        val compactIds = compactOnBlock1.map { it.entityId }
        assertEquals(compactIds.sorted(), compactIds)
        assertTrue("Active and compact roster must be disjoint", activeIds.intersect(compactIds.toSet()).isEmpty())

        // Verify knownEntityIds passed to block 1 & blank returning bio persisted cleanly
        assertEquals(50, llm.observedKnownEntityIdsByBlock[1]!!.size)
        assertEquals("", xrayDao.getDeltas("book_seeds").single { it.entityId == "ent_01" && it.blockIndex == 1 }.bioSnapshot)

        // Verify custom thinkingLevel threaded through indexBlock and online calls
        assertEquals(listOf(XRayThinkingLevel.HIGH, XRayThinkingLevel.HIGH), llm.observedThinkingLevels)
        llm.observedThinkingLevels.clear()
        repo.testConnection()
        assertEquals(listOf(XRayThinkingLevel.HIGH), llm.observedThinkingLevels)

        // Switching to Flash preset resets effective thinking level to AUTO even if pref remains HIGH
        prefs.setXRayModelId(XRayModelCatalog.FLASH_MODEL_ID)
        llm.observedThinkingLevels.clear()
        repo.testConnection()
        assertEquals(listOf(XRayThinkingLevel.AUTO), llm.observedThinkingLevels)

        // Direct lexical pre-matching negative check: lowercase "din and chaos" does NOT promote "Din" over 40 newer cards
        val manyCards = (1..45).map { idx ->
            com.epod.reader.engine.xray.XRayEntityCard(
                entityId = "c_%02d".format(idx),
                category = XRayEntityCategory.CHARACTER,
                canonicalName = if (idx == 45) "Dinios Kol" else "Person %02d".format(idx),
                aliases = if (idx == 45) listOf("Din") else emptyList(),
                firstBlockIndex = if (idx == 45) 0 else idx,
                latestBio = "Bio $idx",
                timeline = emptyList(),
                lastSeenBlockIndex = 45 - idx,
            )
        }
        val (seedsLower, rosterLower) = XRayBookIndexer.selectEntitySeedsForBlock(
            visibleCards = manyCards,
            blockText = "A loud din and chaos filled the street.",
        )
        assertFalse(
            "Lowercase 'din' must NOT lexically promote capitalized short alias 'Din' into active seeds",
            seedsLower.any { it.entityId == "c_45" },
        )
        assertTrue(rosterLower.any { it.entityId == "c_45" })

        val (seedsExact, _) = XRayBookIndexer.selectEntitySeedsForBlock(
            visibleCards = manyCards,
            blockText = "Din arrived at the gate.",
        )
        assertTrue("Exact capitalized 'Din' MUST promote card into active seeds", seedsExact.any { it.entityId == "c_45" })
    }


    @Test
    fun rollingWindow_indexFullBookFromPartialReadyTransitionsReadyToQueuedAndCompletesBook() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_partial")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyPartialReadyKey1234567890AB")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()
        val parsed = sampleParsedBook("book_partial", chapterCount = 12)
        val llm = FakeXRayLlmClient()
        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = llm,
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { parsed },
            ioDispatcher = dispatcher,
        )

        // Enqueue 8-block rolling window from offset 0 -> finishes READY at 8/12
        val enqWindow = repo.enqueueBookIndex("book_partial", allowCellular = false, rollingFromCharOffset = 0)
        assertTrue(enqWindow is XRayEnqueueResult.Queued)
        repo.processPendingBooks()
        val partial = xrayDao.getBookState("book_partial")!!
        assertEquals(XRayBookIndexStatus.READY, partial.resolvedStatus)
        assertEquals(8, partial.completedBlocks)
        assertEquals(12, partial.totalBlocks)
        assertEquals(8, partial.targetBlocks)

        // Re-requesting an already-covered window (targetBlocks = 8) returns AlreadyReady
        val redundant = repo.enqueueBookIndex("book_partial", allowCellular = false, targetBlocks = 8)
        assertTrue(redundant is XRayEnqueueResult.AlreadyReady)

        // Tapping "Index Full Book" (targetBlocks = null) transitions partial READY -> QUEUED and finishes 8..11
        val fullReq = repo.enqueueBookIndex("book_partial", allowCellular = false, targetBlocks = null)
        assertTrue(fullReq is XRayEnqueueResult.Queued)
        assertEquals(XRayBookIndexStatus.QUEUED, xrayDao.getBookState("book_partial")!!.resolvedStatus)
        assertNull(xrayDao.getBookState("book_partial")!!.targetBlocks)

        llm.indexedBlockIndices.clear()
        repo.processPendingBooks()
        val complete = xrayDao.getBookState("book_partial")!!
        assertEquals(XRayBookIndexStatus.READY, complete.resolvedStatus)
        assertEquals(12, complete.completedBlocks)
        assertNull(complete.targetBlocks)
        assertEquals(listOf(8, 9, 10, 11), llm.indexedBlockIndices)

        // Now book is full READY -> subsequent enqueueBookIndex returns AlreadyReady
        assertTrue(repo.enqueueBookIndex("book_partial", allowCellular = false) is XRayEnqueueResult.AlreadyReady)
    }


    @Test
    fun maybeTopUpRollingWindow_blocksCellularBypassAndNeverResurrectsClearedOrPausedBooks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_guard")))
        val baseXRayDao = InMemoryXRayDao()
        val deleteStarted = CompletableDeferred<Unit>()
        val releaseDelete = CompletableDeferred<Unit>()
        var gateDelete = false
        val clearAllStarted = CompletableDeferred<Unit>()
        val releaseClearAll = CompletableDeferred<Unit>()
        var gateClearAll = false
        val xrayDao = object : XRayDao by baseXRayDao {
            override suspend fun deleteBookXRay(docId: String) {
                if (gateDelete) {
                    deleteStarted.complete(Unit)
                    releaseDelete.await()
                }
                baseXRayDao.deleteBookXRay(docId)
            }

            override suspend fun clearAllXRay() {
                if (gateClearAll) {
                    clearAllStarted.complete(Unit)
                    releaseClearAll.await()
                }
                baseXRayDao.clearAllXRay()
            }
        }
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyGuardRollingKey1234567890AB")
        val prefs = InMemoryAppPreferences(xrayAutoIndexOnWifi = true)
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
        val scheduler = RecordingXRaySchedulerPort()
        val parsed = sampleParsedBook("book_guard", chapterCount = 14)
        val llm = FakeXRayLlmClient()

        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = llm,
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { parsed },
            ioDispatcher = dispatcher,
        )

        // 1. User manually indexes initial 8-block window on cellular (requestedOnCellular = true)
        assertTrue(
            repo.enqueueBookIndex(
                docId = "book_guard",
                allowCellular = true,
                rollingFromCharOffset = 0,
            ) is XRayEnqueueResult.Queued,
        )
        repo.processPendingBooks()
        val initialReady = baseXRayDao.getBookState("book_guard")!!
        assertEquals(XRayBookIndexStatus.READY, initialReady.resolvedStatus)
        assertEquals(8, initialReady.completedBlocks)
        assertEquals(8, initialReady.targetBlocks)
        assertTrue(initialReady.requestedOnCellular)
        val blocks = baseXRayDao.getBlocks("book_guard")

        // 2. Wi-Fi auto-index (allowCellular = false) MUST NOT top up on metered cellular even though
        //    the book's initial window had requestedOnCellular = true!
        scheduler.scheduleCalls.clear()
        assertFalse(
            repo.maybeTriggerAutoIndex(
                docId = "book_guard",
                activeSessionElapsedMs = 150_000L,
                sessionProgressDelta = 0.05f,
                currentCharOffset = blocks[6].startCharOffset,
            ),
        )
        assertFalse(
            repo.maybeTopUpRollingWindow(
                docId = "book_guard",
                currentCharOffset = blocks[6].startCharOffset,
                allowCellular = false,
                requireAutoIndexPref = false,
            ),
        )
        assertEquals(XRayBookIndexStatus.READY, baseXRayDao.getBookState("book_guard")!!.resolvedStatus)
        assertEquals(8, baseXRayDao.getBookState("book_guard")!!.targetBlocks)
        assertTrue(scheduler.scheduleCalls.isEmpty())

        // 3. Switch to Wi-Fi and mark PAUSED: maybeTopUpRollingWindow must NEVER un-pause a PAUSED book
        net.setState(isConnected = true, isUnmeteredWifi = true)
        baseXRayDao.updateBookStatus("book_guard", XRayBookIndexStatus.PAUSED.name, null, 2_000L)
        assertFalse(
            repo.maybeTopUpRollingWindow(
                docId = "book_guard",
                currentCharOffset = blocks[6].startCharOffset,
                allowCellular = true,
                requireAutoIndexPref = false,
            ),
        )
        assertEquals(XRayBookIndexStatus.PAUSED, baseXRayDao.getBookState("book_guard")!!.resolvedStatus)
        assertTrue(scheduler.scheduleCalls.isEmpty())

        // 4. Concurrent clearBookXRay race: maybeTopUpRollingWindow blocked behind clearBookXRay MUST NOT resurrect
        baseXRayDao.updateBookStatus("book_guard", XRayBookIndexStatus.READY.name, null, 3_000L)
        gateDelete = true
        val clearBookJob = launch(dispatcher) { repo.clearBookXRay("book_guard") }
        runCurrent()
        assertTrue(deleteStarted.isCompleted)

        val racingTopUp1 = async(dispatcher) {
            repo.maybeTopUpRollingWindow(
                docId = "book_guard",
                currentCharOffset = blocks[6].startCharOffset,
                allowCellular = true,
                requireAutoIndexPref = false,
            )
        }
        runCurrent()
        assertFalse(racingTopUp1.isCompleted)

        releaseDelete.complete(Unit)
        clearBookJob.join()
        assertFalse(racingTopUp1.await())
        assertNull("Cleared book must never be resurrected by maybeTopUpRollingWindow", baseXRayDao.getBookState("book_guard"))
        assertTrue(scheduler.scheduleCalls.isEmpty())
        gateDelete = false

        // 5. Post-clear call returns false and never resurrects
        assertFalse(
            repo.maybeTopUpRollingWindow(
                docId = "book_guard",
                currentCharOffset = blocks[6].startCharOffset,
                allowCellular = true,
                requireAutoIndexPref = false,
            ),
        )
        assertNull(baseXRayDao.getBookState("book_guard"))

        // 6. Concurrent clearAllXRayData epoch race: restore partial READY, hold bulkClearMutex inside clearAllXRay,
        //    launch maybeTopUpRollingWindow, then release clearAllXRayData -> must return false & leave DB empty
        assertTrue(
            repo.enqueueBookIndex("book_guard", allowCellular = false, rollingFromCharOffset = 0) is XRayEnqueueResult.Queued,
        )
        repo.processPendingBooks()
        assertEquals(XRayBookIndexStatus.READY, baseXRayDao.getBookState("book_guard")!!.resolvedStatus)
        scheduler.scheduleCalls.clear()

        gateClearAll = true
        val clearAllJob = launch(dispatcher) { repo.clearAllXRayData() }
        runCurrent()
        assertTrue(clearAllStarted.isCompleted)

        val racingTopUp2 = async(dispatcher) {
            repo.maybeTopUpRollingWindow(
                docId = "book_guard",
                currentCharOffset = blocks[6].startCharOffset,
                allowCellular = false,
                requireAutoIndexPref = true,
            )
        }
        runCurrent()
        assertFalse(racingTopUp2.isCompleted)

        releaseClearAll.complete(Unit)
        clearAllJob.join()
        assertFalse(racingTopUp2.await())
        assertNull("clearAllXRayData race must never resurrect cleared book", baseXRayDao.getBookState("book_guard"))
        assertTrue(scheduler.scheduleCalls.isEmpty())
    }


    @Test
    fun enqueueBookIndex_propagatesCancellationExceptionFromParseBookTextOnlyInsteadOfFallingBackTo8() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_cancel")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyCancelParseKey1234567890AB")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()
        val parseStarted = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<ParsedDocument?>()

        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = FakeXRayLlmClient(),
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = {
                parseStarted.complete(Unit)
                neverCompletes.await()
            },
            ioDispatcher = dispatcher,
        )

        var caughtCancellation = false
        val enqueueJob = launch(dispatcher) {
            try {
                repo.enqueueBookIndex(
                    docId = "book_cancel",
                    allowCellular = false,
                    rollingFromCharOffset = 500,
                )
                fail("Expected CancellationException to propagate out of enqueueBookIndex")
            } catch (ce: CancellationException) {
                caughtCancellation = true
                throw ce
            }
        }
        runCurrent()
        assertTrue(parseStarted.isCompleted)
        enqueueJob.cancel()
        enqueueJob.join()

        assertTrue("CancellationException during parseBookTextOnly must propagate", caughtCancellation)
        assertNull("Cancelled enqueue must NOT fall back to targetBlocks=8 and write DB state", xrayDao.getBookState("book_cancel"))
        assertTrue("Cancelled enqueue must NOT schedule background work", scheduler.scheduleCalls.isEmpty())
    }


    @Test
    fun rollingWindow_fromBookDetailsWithZeroOffsetUsesSavedReadingProgress() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bookAt25Pct = sampleBookEntity("book_prog_25").copy(readingProgress = 0.25f)
        val docDao = InMemoryReaderDocumentDao(listOf(bookAt25Pct))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyProgressRollingKey12345678")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()
        // 15 chapters (< DEFAULT_MIN_SECTIONS_BEFORE_MERGING=16) so XRayChunker keeps 15 distinct blocks
        val parsed = sampleParsedBook("book_prog_25", chapterCount = 15)
        val llm = FakeXRayLlmClient()
        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = llm,
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { parsed },
            ioDispatcher = dispatcher,
        )

        // 1. Cold parse path: rollingFromCharOffset = 0 on a 15-block book at 25% progress -> curBlock ~3, targetBlocks = curBlock + 8 (11), NOT 8!
        val enq = repo.enqueueBookIndex(
            docId = "book_prog_25",
            allowCellular = false,
            rollingFromCharOffset = 0,
        )
        assertTrue(enq is XRayEnqueueResult.Queued)
        val queuedState = (enq as XRayEnqueueResult.Queued).state
        assertNotNull(queuedState.targetBlocks)
        assertTrue(
            "Expected targetBlocks > 8 based on 25% readingProgress, got ${queuedState.targetBlocks}",
            queuedState.targetBlocks!! in 10..13,
        )

        // 2. Existing-blocks fast path: after advancing progress to 60%, rollingFromCharOffset = 0 extends past previous target (curBlock ~9, 9 + 8 >= 15 -> null)
        repo.processPendingBooks()
        docDao.updateLocalProgress("book_prog_25", 0.60f, 2000L)
        val enq2 = repo.enqueueBookIndex(
            docId = "book_prog_25",
            allowCellular = false,
            rollingFromCharOffset = 0,
        )
        assertTrue(enq2 is XRayEnqueueResult.Queued)
        assertNull(
            "At 60% of a 15-block book, curBlock + 8 >= 15 so targetBlocks must expand to null (full book)",
            (enq2 as XRayEnqueueResult.Queued).state.targetBlocks,
        )
    }


    @Test
    fun productionContentDownloadManagerConstructor_resolvesBookEpubFileFallbackAndPausesWhenFileMissing() = runTest {
        val tempDir = tempFolder.newFolder("xray_prod_cdm_test")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = dispatcher,
        )
        val docIdFallback = "book_cdm_fallback"
        val docFallback = sampleBookEntity(docIdFallback).copy(
            localContentPath = null,
            isDownloaded = true,
        )
        val docMissing = sampleBookEntity("book_cdm_missing").copy(
            localContentPath = null,
            isDownloaded = false,
        )
        harness.documentDao.upsert(docFallback)
        harness.documentDao.upsert(docMissing)

        val fallbackEpub = harness.downloadManager.bookEpubFile(docIdFallback)
        fallbackEpub.parentFile?.mkdirs()
        ReaderTestFixtures.writeMinimalEpub(
            dest = fallbackEpub,
            title = "Fallback EPUB Book",
            chapters = listOf(
                "Chapter 1" to "<html><body><h1>Chapter 1</h1><p>Fallback EPUB text for X-Ray.</p></body></html>",
            ),
        )

        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyProdCdmConstructorKey12345")
        val prefs = InMemoryAppPreferences()
        val llm = FakeXRayLlmClient()
        val scheduler = RecordingXRaySchedulerPort()
        val repo = XRayIndexRepository(
            documentDao = harness.documentDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = llm,
            contentDownloadManager = harness.downloadManager,
            networkMonitor = harness.networkMonitor,
            scheduler = scheduler,
            ioDispatcher = dispatcher,
        )

        // 1. localContentPath == null falls back cleanly to contentDownloadManager.bookEpubFile(doc.id)
        val enqueued = repo.enqueueBookIndex(docIdFallback, allowCellular = false)
        assertTrue(enqueued is XRayEnqueueResult.Queued)
        repo.processPendingBooks()
        val readyState = xrayDao.getBookState(docIdFallback)!!
        assertEquals(XRayBookIndexStatus.READY, readyState.resolvedStatus)
        assertEquals(1, readyState.completedBlocks)

        // 2. Missing EPUB on disk transitions cleanly to PAUSED with ERROR_REDOWNLOAD_TO_RESUME
        val missingEnqueued = repo.enqueueBookIndex(docMissing.id, allowCellular = false)
        assertTrue(missingEnqueued is XRayEnqueueResult.Queued)
        repo.processPendingBooks()
        val pausedState = xrayDao.getBookState(docMissing.id)!!
        assertEquals(XRayBookIndexStatus.PAUSED, pausedState.resolvedStatus)
        assertEquals(XRayIndexRepository.ERROR_REDOWNLOAD_TO_RESUME, pausedState.lastError)
    }

}
