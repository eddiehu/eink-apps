package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.FakeXRayLlmClient
import com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.InMemoryReadingSessionHistoryDao
import com.epod.reader.testutil.InMemoryXRayApiKeyStore
import com.epod.reader.testutil.InMemoryXRayDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.RecordingXRaySchedulerPort
import com.epod.reader.testutil.TestSyncHarness
import java.io.FileNotFoundException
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
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.db.ReadingSessionHistoryEntity
import com.epod.reader.data.db.XRayBlockEntity
import com.epod.reader.data.db.XRayDao
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.prefs.persistCompletedBookSessionHistory
import com.epod.reader.data.xray.PendingXRayJobSpec
import com.epod.reader.data.xray.XRayBatchRunOutcome
import com.epod.reader.data.xray.XRayBookIndexer
import com.epod.reader.data.xray.XRayEnqueueResult
import com.epod.reader.data.xray.XRayError
import com.epod.reader.data.xray.XRayIndexJobService
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayIndexScheduler
import com.epod.reader.data.xray.XRayJobSchedulerOps
import com.epod.reader.data.xray.XRayLlmAliasMerge
import com.epod.reader.data.xray.XRayLlmBlockResult
import com.epod.reader.data.xray.XRayLlmEntityDelta
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayPendingScheduleTarget
import com.epod.reader.data.xray.XRayThinkingLevel

@OptIn(ExperimentalCoroutinesApi::class)
class XRayIndexRepositoryAndSchedulerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeXRayJobSchedulerOps(
        var pendingJob: PendingXRayJobSpec? = null,
    ) : XRayJobSchedulerOps {
        val scheduledSpecs = ArrayList<PendingXRayJobSpec>()
        val cancelledJobIds = ArrayList<Int>()

        override fun getPendingJob(jobId: Int): PendingXRayJobSpec? =
            pendingJob?.takeIf { it.jobId == jobId }

        override fun scheduleOneShotJob(spec: PendingXRayJobSpec): Int {
            scheduledSpecs.add(spec)
            pendingJob = spec
            return 1
        }

        override fun cancel(jobId: Int) {
            cancelledJobIds.add(jobId)
            if (pendingJob?.jobId == jobId) pendingJob = null
        }
    }

    private fun sampleBookEntity(id: String = "book_1"): ReaderDocumentEntity = ReaderDocumentEntity(
        id = id,
        tabSlot = TabSlot.BOOKS.name,
        accountId = "readwise_legacy",
        remoteId = id,
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = BookStatus.READING.mcpShelf,
        title = "The Way of Kings",
        author = "Brandon Sanderson",
        isDownloaded = true,
        localContentPath = "/books/$id.epub",
    )

    private fun sampleParsedBook(
        docId: String = "book_1",
        chapterCount: Int = 3,
        suffix: String = "v1",
    ): ParsedDocument {
        val blocks = ArrayList<DocBlock>()
        val toc = ArrayList<TocEntry>()
        for (i in 0 until chapterCount) {
            toc.add(TocEntry("Chapter ${i + 1}", blockIndex = blocks.size, charOffset = 0))
            blocks.add(DocBlock.Heading(1, RichText.plain("Chapter ${i + 1}")))
            blocks.add(
                DocBlock.Paragraph(
                    RichText.plain("Chapter ${i + 1} narrative prose ($suffix) featuring Kaladin and Shallan."),
                ),
            )
            if (i + 1 < chapterCount) blocks.add(DocBlock.PageBreak)
        }
        return ParsedDocument.create(docId, "The Way of Kings", "Brandon Sanderson", blocks, toc)
    }

    @Test
    fun indexer_processesCausallyResumesMidBookRejectsInvalidMergesAndWipesOnContentHashChange() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_1")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyIndexerTestKey1234567890ABCD")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()
        var currentParsedDoc = sampleParsedBook("book_1", chapterCount = 3, suffix = "v1")
        var failBlock1Once = true

        val llm = FakeXRayLlmClient(
            onIndexBlock = { idx, title, _, _, _, _ ->
                if (idx == 1 && failBlock1Once) {
                    failBlock1Once = false
                    throw XRayError.TransientServer(503, "Temporary overload")
                }
                when (idx) {
                    0 -> XRayLlmBlockResult(
                        blockSummary = "Ch1 summary",
                        storySoFar = "Story 1",
                        entityDeltas = listOf(
                            XRayLlmEntityDelta("strider", "Strider", XRayEntityCategory.CHARACTER, listOf("Ranger"), "Bio 1", "Event 1"),
                        ),
                    )
                    1 -> XRayLlmBlockResult(
                        blockSummary = "Ch2 summary",
                        storySoFar = "Story 2",
                        entityDeltas = listOf(
                            XRayLlmEntityDelta("aragorn", "Aragorn", XRayEntityCategory.CHARACTER, emptyList(), "Bio 2", "Event 2"),
                        ),
                        aliasMerges = listOf(
                            XRayLlmAliasMerge("strider", "aragorn"), // valid
                            XRayLlmAliasMerge("aragorn", "strider"), // cycle -> MUST be rejected!
                            XRayLlmAliasMerge("unknown_id", "aragorn"), // unknown -> MUST be rejected!
                            XRayLlmAliasMerge("aragorn", "aragorn"), // self -> MUST be rejected!
                        ),
                    )
                    else -> XRayLlmBlockResult(
                        blockSummary = "Ch3 summary ($title)",
                        storySoFar = "Story 3",
                        entityDeltas = listOf(
                            XRayLlmEntityDelta("strider", "King Strider", XRayEntityCategory.CHARACTER, listOf("Heir"), "Bio 3", "Event 3"),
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
            parseBookTextOnly = { currentParsedDoc },
            ioDispatcher = dispatcher,
            nowMs = { 1_760_000_000_000L },
        )

        assertTrue(repo.enqueueBookIndex("book_1", allowCellular = false) is XRayEnqueueResult.Queued)

        // First pass: block 0 commits, block 1 fails transiently -> status returns to QUEUED at completedBlocks = 1
        val run1 = repo.processPendingBooks()
        assertTrue(run1.hitTransientFailure)
        val afterRun1 = xrayDao.getBookState("book_1")!!
        assertEquals(XRayBookIndexStatus.QUEUED, afterRun1.resolvedStatus)
        assertEquals(1, afterRun1.completedBlocks)
        assertEquals(3, afterRun1.totalBlocks)
        assertEquals(listOf(0, 1), llm.indexedBlockIndices)

        // Second pass: resumes strictly from block 1 (never re-indexes block 0!) and finishes READY
        val run2 = repo.processPendingBooks()
        assertTrue(run2.processedAny)
        assertFalse(run2.hitTransientFailure)
        val afterRun2 = xrayDao.getBookState("book_1")!!
        assertEquals(XRayBookIndexStatus.READY, afterRun2.resolvedStatus)
        assertEquals(3, afterRun2.completedBlocks)
        assertEquals(listOf(0, 1, 1, 2), llm.indexedBlockIndices)

        // Verify index-time aliasMerge validation accepted only strider -> aragorn (rejected cycle/self/unknown)
        val merges = xrayDao.getAliasMerges("book_1")
        assertEquals(1, merges.size)
        assertEquals("strider", merges[0].sourceEntityId)
        assertEquals("aragorn", merges[0].targetEntityId)
        assertEquals(1, merges[0].revealedAtBlock)

        // Verify immutable canonicalName at firstBlockIndex ("Strider", not overwritten to "King Strider")
        val striderRow = xrayDao.getEntities("book_1").single { it.entityId == "strider" }
        assertEquals("Strider", striderRow.canonicalName)
        assertEquals(0, striderRow.firstBlockIndex)

        // ContentHash change wipes old rows and restarts at block 0
        currentParsedDoc = sampleParsedBook("book_1", chapterCount = 2, suffix = "v2_updated")
        llm.indexedBlockIndices.clear()
        xrayDao.updateBookStatus("book_1", XRayBookIndexStatus.QUEUED.name, null, 1_760_000_010_000L)
        repo.processPendingBooks()
        val afterReindex = xrayDao.getBookState("book_1")!!
        assertEquals(XRayBookIndexStatus.READY, afterReindex.resolvedStatus)
        assertEquals(2, afterReindex.totalBlocks)
        assertEquals(2, afterReindex.completedBlocks)
        assertEquals(listOf(0, 1), llm.indexedBlockIndices)
        assertEquals("Stale block 2 must be wiped on contentHash change", 2, xrayDao.getBlocks("book_1").size)
        assertTrue(
            "Stale block-2 alias 'Heir' must be wiped on contentHash change",
            xrayDao.getAliases("book_1").none { it.alias == "Heir" },
        )
        assertTrue(
            "Stale block-2 deltas must be wiped on contentHash change",
            xrayDao.getDeltas("book_1").none { it.blockIndex >= 2 },
        )

        // enqueueBookIndex with mismatched currentContentHash resets READY book cleanly from block 0
        val reenqueue = repo.enqueueBookIndex(
            docId = "book_1",
            allowCellular = false,
            currentContentHash = "different_epub_hash",
        )
        assertTrue(reenqueue is XRayEnqueueResult.Queued)
        val resetState = xrayDao.getBookState("book_1")!!
        assertEquals(XRayBookIndexStatus.QUEUED, resetState.resolvedStatus)
        assertEquals(0, resetState.completedBlocks)
        assertTrue(xrayDao.getBlocks("book_1").isEmpty())
    }

    @Test
    fun indexer_rechecksPausedBeforeCommitAndTransitionsToPausedWhenEpubVanishes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_pause")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyPauseTestKey1234567890ABCDEF")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()

        val httpStarted = CompletableDeferred<Unit>()
        val releaseHttp = CompletableDeferred<Unit>()
        var epubMissing = false

        val llm = FakeXRayLlmClient(
            onIndexBlock = { idx, _, _, _, _, _ ->
                if (idx == 0) {
                    httpStarted.complete(Unit)
                    releaseHttp.await()
                }
                XRayLlmBlockResult("Summary $idx", "Story $idx", emptyList())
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
            parseBookTextOnly = {
                if (epubMissing) throw FileNotFoundException("EPUB deleted")
                sampleParsedBook("book_pause", chapterCount = 2)
            },
            ioDispatcher = dispatcher,
        )

        repo.enqueueBookIndex("book_pause", allowCellular = false)
        val indexingJob = launch(dispatcher) { repo.processPendingBooks() }
        runCurrent()
        httpStarted.await()

        // Simulate status turning PAUSED while HTTP call is in flight (without cancelling HTTP)
        xrayDao.updateBookStatus("book_pause", XRayBookIndexStatus.PAUSED.name, null, 2_000L)
        releaseHttp.complete(Unit)
        indexingJob.join()

        // Block 0 result MUST be discarded because PAUSED was set before atomic commit!
        val pausedState = xrayDao.getBookState("book_pause")!!
        assertEquals(XRayBookIndexStatus.PAUSED, pausedState.resolvedStatus)
        assertEquals(0, pausedState.completedBlocks)
        assertNull(xrayDao.getBlocks("book_pause").first().blockSummary)

        // Now simulate EPUB missing on resume -> PAUSED with "Re-download book to resume"
        epubMissing = true
        repo.enqueueBookIndex("book_pause", allowCellular = false)
        val vanishOutcome = repo.processPendingBooks()
        assertTrue(vanishOutcome.hitPermanentFailure)
        val vanishedState = xrayDao.getBookState("book_pause")!!
        assertEquals(XRayBookIndexStatus.PAUSED, vanishedState.resolvedStatus)
        assertEquals(XRayIndexRepository.ERROR_REDOWNLOAD_TO_RESUME, vanishedState.lastError)
    }

    @Test
    fun priorBlockSummaryContext_coversUnrolledBlocksAndEnforcesCompactBounds() {
        assertEquals(3, XRayBookIndexer.STORY_SO_FAR_ROLLUP_INTERVAL)
        assertEquals(40, XRayBookIndexer.MAX_PROMPT_ACTIVE_ENTITIES)
        assertEquals(120, XRayBookIndexer.MAX_PROMPT_COMPACT_ROSTER)
        assertEquals(8, XRayBookIndexer.ROLLING_WINDOW_AHEAD_BLOCKS)
        assertEquals(3, XRayBookIndexer.ROLLING_WINDOW_TOPUP_THRESHOLD)

        fun makeBlocks(count: Int, rollupEvery: Int = 3) = (0 until count).map { idx ->
            val hasRollup = (idx + 1) % rollupEvery == 0
            XRayBlockEntity(
                docId = "epic",
                blockIndex = idx,
                title = "Chapter ${idx + 1}",
                startCharOffset = idx * 1000,
                endCharOffset = (idx + 1) * 1000,
                blockSummary = "Key event in chapter ${idx + 1}. Extra detail sentence.",
                storySoFar = if (hasRollup) "Story $idx" else null,
                actIndex = idx / 8,
            )
        }

        // Standard 3-block rollup cadence (30 completed blocks, last rollup at block 29): keeps last 4 summaries
        val standardLines = XRayIndexRepository.buildPriorBlockSummaryContext(makeBlocks(30))
        assertEquals(4, standardLines.size)
        assertTrue(standardLines.first().startsWith("Section 27"))
        assertTrue(standardLines.last().startsWith("Section 30"))

        // When 5 blocks are unrolled after the last rollup, includes all 5 unrolled blocks (<=6 cap)
        val fiveUnrolled = (0 until 10).map { idx ->
            XRayBlockEntity(
                docId = "epic",
                blockIndex = idx,
                title = "Chapter ${idx + 1}",
                startCharOffset = idx * 1000,
                endCharOffset = (idx + 1) * 1000,
                blockSummary = "Beat $idx.",
                storySoFar = if (idx == 4) "Rollup at 4" else null,
            )
        }
        val unrolledFiveLines = XRayIndexRepository.buildPriorBlockSummaryContext(fiveUnrolled)
        assertEquals(5, unrolledFiveLines.size)
        assertTrue(unrolledFiveLines.first().startsWith("Section 6"))
        assertTrue(unrolledFiveLines.last().startsWith("Section 10"))

        // Caps at 6 even if >6 blocks have null storySoFar
        val manyUnrolled = (0 until 12).map { idx ->
            XRayBlockEntity(
                docId = "epic",
                blockIndex = idx,
                title = "Chapter ${idx + 1}",
                startCharOffset = idx * 1000,
                endCharOffset = (idx + 1) * 1000,
                blockSummary = "Beat $idx.",
                storySoFar = null,
            )
        }
        val cappedLines = XRayIndexRepository.buildPriorBlockSummaryContext(manyUnrolled)
        assertEquals(6, cappedLines.size)
        assertTrue(cappedLines.first().startsWith("Section 7"))
        assertTrue(cappedLines.last().startsWith("Section 12"))
    }

    @Test
    fun lifecycle_removeDownloadPreservesXRayWhileBooksDisconnectAndRemoteDeleteCancelAndClearPreservingApiKey() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("xray_lifecycle_test")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val book1 = sampleBookEntity("book_1")
        val book2 = sampleBookEntity("book_2")
        val docDao = InMemoryReaderDocumentDao(listOf(book1, book2))
        val outboxDao = InMemoryOutboxDao()
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyKeepMyKeyAcrossSignout123456")
        val prefs = InMemoryAppPreferences()
        val scheduler = RecordingXRaySchedulerPort()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val booksBackend = FakeBooksBackend(
            deletedRemoteIds = mutableSetOf("book_1"),
        )

        val repo = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = FakeXRayLlmClient(),
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { doc -> sampleParsedBook(doc.id, chapterCount = 1) },
            ioDispatcher = ioDispatcher,
        )

        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = prefs,
            networkMonitor = net,
            booksBackend = booksBackend,
            onBooksDisconnected = { repo.cancelAndClearForBooksDisconnect() },
            onBookPurged = { docId -> repo.cancelAndClearDoc(docId) },
            onPruneOrphanedBooks = { validIds -> repo.pruneOrphanedBooks(validIds) },
            hasOrphanedBookSideData = { xrayDao.hasAnyBookState() || sessionHistoryDao.hasAnySessions() },
        )

        // Index both books + store session history
        repo.enqueueBookIndex("book_1", allowCellular = false)
        repo.enqueueBookIndex("book_2", allowCellular = false)
        repo.processPendingBooks()
        sessionHistoryDao.insert(
            ReadingSessionHistoryEntity(docId = "book_1", startTimeMs = 100L, endTimeMs = 300L, durationSeconds = 200, startProgress = 0f, endProgress = 0.2f),
        )
        sessionHistoryDao.insert(
            ReadingSessionHistoryEntity(docId = "book_2", startTimeMs = 100L, endTimeMs = 300L, durationSeconds = 200, startProgress = 0f, endProgress = 0.2f),
        )
        assertEquals(XRayBookIndexStatus.READY, xrayDao.getBookState("book_1")?.resolvedStatus)
        assertEquals(XRayBookIndexStatus.READY, xrayDao.getBookState("book_2")?.resolvedStatus)

        // 1. Remove Download preserves X-Ray cache and session history!
        harness.syncCoordinator.removeBookDownload("book_1")
        assertEquals(XRayBookIndexStatus.READY, xrayDao.getBookState("book_1")?.resolvedStatus)
        assertNotNull(sessionHistoryDao.getRecentForDoc("book_1", 1).firstOrNull())

        // 2. Remote deleted book (404 Deleted on downloadDocumentNow) purges ONLY that book's X-Ray & history
        val deletedBook = docDao.getById("book_1")!!.copy(isDownloaded = false, localContentPath = null)
        docDao.upsert(deletedBook)
        var sawDeleted = false
        try {
            harness.syncCoordinator.downloadDocumentNow("book_1")
        } catch (_: BackendException.Deleted) {
            sawDeleted = true
        }
        assertTrue(sawDeleted)
        assertNull(xrayDao.getBookState("book_1"))
        assertNull(sessionHistoryDao.getRecentForDoc("book_1", 1).firstOrNull())
        assertEquals(XRayBookIndexStatus.READY, xrayDao.getBookState("book_2")?.resolvedStatus)

        // 3. Books tab disconnect cancels Job 4103 and wipes remaining X-Ray & history while preserving Gemini API key!
        prefs.setXRayModelId("gemini-2.5-pro")
        prefs.setXRayAutoIndexOnWifi(true)
        harness.syncCoordinator.disconnectTab(TabSlot.BOOKS)
        assertNull(xrayDao.getBookState("book_2"))
        assertFalse(sessionHistoryDao.hasAnySessions())
        assertTrue("Expected force cancel on Books disconnect", scheduler.cancelCalls.contains(true))
        assertEquals("AIzaSyKeepMyKeyAcrossSignout123456", keyStore.getGeminiApiKey())

        // 4. AppPreferences.resetSyncState preserves X-Ray preferences
        prefs.resetSyncState()
        assertEquals("gemini-2.5-pro", prefs.xrayModelIdFlow.value)
        assertTrue(prefs.xrayAutoIndexOnWifiFlow.value)
    }

    @Test
    fun schedulerAndJobService_enforceActiveRunGuardConstraintSwitchAndPermanentNoReschedule() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val component = "com.epod.reader/com.epod.reader.data.xray.XRayIndexJobService"
        val ops = FakeXRayJobSchedulerOps()

        // 1. Deduplicates identical Wi-Fi schedule; replaces when switching to cellular-approved (NETWORK_TYPE_ANY)
        XRayIndexScheduler.schedule(component, ops, requiresUnmetered = true, requiresBatteryNotLow = true)
        XRayIndexScheduler.schedule(component, ops, requiresUnmetered = true, requiresBatteryNotLow = true)
        assertEquals(1, ops.scheduledSpecs.size)
        assertTrue(ops.scheduledSpecs[0].requiresUnmetered)
        assertTrue(ops.scheduledSpecs[0].requiresBatteryNotLow)

        XRayIndexScheduler.schedule(component, ops, requiresUnmetered = false, requiresBatteryNotLow = false)
        assertEquals(2, ops.scheduledSpecs.size)
        assertFalse(ops.scheduledSpecs[1].requiresUnmetered)
        assertFalse(ops.scheduledSpecs[1].requiresBatteryNotLow)

        val service = XRayIndexJobService()

        // 2. Constraint switch: ran cellular-approved (NETWORK_TYPE_ANY), remaining work is Wi-Fi-only ->
        //    explicitly schedules NETWORK_TYPE_UNMETERED + requiresBatteryNotLow=true and returns wantsReschedule=false!
        val explicitSchedules = ArrayList<Pair<Boolean, Boolean>>()
        val finishedFlags = ArrayList<Boolean>()
        var sawRunningDuringBatch = false
        val coreGate = CompletableDeferred<Unit>()
        val job = service.launchIndexJob(
            scope = this,
            dispatcher = dispatcher,
            ranRequiresUnmetered = false,
            awaitCoreReady = { coreGate.await() },
            runBatchFn = {
                sawRunningDuringBatch = XRayIndexScheduler.isServiceRunning
                // Concurrent schedule while running must NOT call JobScheduler directly
                XRayIndexScheduler.schedule(component, ops, requiresUnmetered = true, requiresBatteryNotLow = true)
                XRayBatchRunOutcome(processedAny = true, skippedDueToMeteredNetwork = true)
            },
            inspectPendingTargetFn = {
                XRayPendingScheduleTarget(
                    hasPendingWork = true,
                    requiresUnmetered = true,
                    requiresBatteryNotLow = true,
                )
            },
            explicitScheduleFn = { unmetered, batteryNotLow ->
                explicitSchedules.add(unmetered to batteryNotLow)
            },
            cancelJobFn = {},
            onFinished = { wantsReschedule -> finishedFlags.add(wantsReschedule) },
        )
        runCurrent()
        assertTrue(job.isActive)
        coreGate.complete(Unit)
        runCurrent()

        assertTrue(sawRunningDuringBatch)
        assertFalse(XRayIndexScheduler.isServiceRunning)
        assertEquals("Schedule during service run must be suppressed", 2, ops.scheduledSpecs.size)
        assertEquals(listOf(true to true), explicitSchedules)
        assertEquals(listOf(false), finishedFlags)

        // 3. Permanent error with no pending work -> cancels & wantsReschedule = false
        val permanentOutcomes = ArrayList<Boolean>()
        var cancels = 0
        service.launchIndexJob(
            scope = this,
            dispatcher = dispatcher,
            ranRequiresUnmetered = true,
            runBatchFn = { XRayBatchRunOutcome(hitPermanentFailure = true) },
            inspectPendingTargetFn = {
                XRayPendingScheduleTarget(hasPendingWork = false, requiresUnmetered = true, requiresBatteryNotLow = true)
            },
            explicitScheduleFn = { _, _ -> },
            cancelJobFn = { cancels++ },
            onFinished = { permanentOutcomes.add(it) },
        )
        runCurrent()
        assertEquals(listOf(false), permanentOutcomes)
        assertEquals(1, cancels)

        // 4. Transient error with matching constraints -> wantsReschedule = true
        val transientOutcomes = ArrayList<Boolean>()
        service.launchIndexJob(
            scope = this,
            dispatcher = dispatcher,
            ranRequiresUnmetered = true,
            runBatchFn = { XRayBatchRunOutcome(hitTransientFailure = true) },
            inspectPendingTargetFn = {
                XRayPendingScheduleTarget(hasPendingWork = true, requiresUnmetered = true, requiresBatteryNotLow = true)
            },
            explicitScheduleFn = { _, _ -> },
            cancelJobFn = {},
            onFinished = { transientOutcomes.add(it) },
        )
        runCurrent()
        assertEquals(listOf(true), transientOutcomes)
    }

    @Test
    fun readingSessionTracker_tracksCharOffsetsElapsedMsAndPersistsHistoryIndependentOfRemoteSupport() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("xray_session_history_test")
        var clockMs = 1_760_000_000_000L
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val persisted = ArrayList<CompletedBookSession>()

        val tracker = ReadingSessionTracker(
            nowMs = { clockMs },
            onSessionCompleted = { completed ->
                persisted.add(completed)
            },
        )

        // Active session with char offsets & read-only activeSessionElapsedMs()
        tracker.onBookOpened(
            docId = "book_local_sess",
            remoteBookId = null,
            initialProgress = 0.10f,
            pageCount = 100,
            initialCharOffset = 1_000,
        )
        clockMs += 65_000L
        assertEquals(65_000L, tracker.activeSessionElapsedMs())
        tracker.onPageTurn(newProgress = 0.12f, pageDelta = 1, newCharOffset = 1_500)
        clockMs += 120_000L // exceeds 90s idle cap -> activeSessionElapsedMs caps tail to 90s
        assertEquals(65_000L + 90_000L, tracker.activeSessionElapsedMs())
        tracker.onPageTurn(newProgress = 0.15f, pageDelta = 1, newCharOffset = 2_400)
        assertEquals(0.05f, tracker.activeSessionProgressDelta(), 0.0001f)

        // Wire a Books backend that does NOT support remote reading sessions (supportsReadingSessions = false)
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val book = sampleBookEntity("book_local_sess")
        val docDao = InMemoryReaderDocumentDao(listOf(book))
        val outboxDao = InMemoryOutboxDao()
        val booksBackend = FakeBooksBackend(
            capabilities = TEST_READWISE_BOOKS_CAPS.copy(supportsReadingSessions = false),
        )
        val registry = FakeBackendRegistry.readwiseOnly(
            feedBackend = FakeFeedBackend(),
            laterBackend = FakeLaterBackend(),
            booksBackend = booksBackend,
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
            documentDao = docDao,
            outboxDao = outboxDao,
            backendRegistry = registry,
            booksBackend = booksBackend,
            nowMs = { clockMs },
            sessionTracker = tracker,
        )

        // Marking book finished via SyncMutationDelegate.setBookStatus closes session & fires central callback
        // even though remote supportsReadingSessions == false (zero CREATE_BOOK_SESSION outbox row)!
        harness.syncCoordinator.setBookStatus("book_local_sess", BookStatus.FINISHED)
        assertEquals(1, persisted.size)
        val closed = persisted.single()
        assertEquals(1_000, closed.startCharOffset)
        assertEquals(2_400, closed.endCharOffset)
        assertTrue(outboxDao.getAllOrdered().none { it.mutationType == MutationTypes.CREATE_BOOK_SESSION })

        persistCompletedBookSessionHistory(sessionHistoryDao, closed)
        val savedRow = sessionHistoryDao.getRecentForDoc("book_local_sess", 1).firstOrNull()
        assertNotNull(savedRow)
        assertEquals(1_000, savedRow!!.startCharOffset)
        assertEquals(2_400, savedRow.endCharOffset)
        assertEquals(155, savedRow.durationSeconds)
    }

    @Test
    fun batchIndexing_isolatesPerBookCancellationAndJobServiceReconcilesUnderNonCancellableOnStop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_a"), sampleBookEntity("book_b")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyIsoTestKey1234567890ABCDEFG")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()

        val bookAInHttp = CompletableDeferred<Unit>()
        val bookAHold = CompletableDeferred<Unit>()
        var clock = 1_000L
        val llm = FakeXRayLlmClient(
            onIndexBlock = { idx, title, _, _, _, _ ->
                if (title.contains("Chapter 1") && !bookAInHttp.isCompleted) {
                    bookAInHttp.complete(Unit)
                    bookAHold.await()
                }
                XRayLlmBlockResult("Summary $idx", "Story $idx", emptyList())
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
            parseBookTextOnly = { doc -> sampleParsedBook(doc.id, chapterCount = 1) },
            ioDispatcher = dispatcher,
            nowMs = { clock++ },
        )

        repo.enqueueBookIndex("book_a", allowCellular = false)
        repo.enqueueBookIndex("book_b", allowCellular = false)

        val batchJob = launch(dispatcher) { repo.processPendingBooks() }
        runCurrent()
        bookAInHttp.await()

        // Pause book_a while its HTTP call is in flight -> cancels ONLY book_a's child Job; book_b MUST still complete!
        repo.pauseIndexing("book_a")
        batchJob.join()

        assertEquals(XRayBookIndexStatus.PAUSED, xrayDao.getBookState("book_a")?.resolvedStatus)
        assertEquals(0, xrayDao.getBookState("book_a")?.completedBlocks)
        assertEquals(XRayBookIndexStatus.READY, xrayDao.getBookState("book_b")?.resolvedStatus)
        assertEquals(1, xrayDao.getBookState("book_b")?.completedBlocks)

        // JobService.launchIndexJob cancelled mid-run still runs inspectPendingTargetFn under NonCancellable
        val service = XRayIndexJobService()
        val batchStarted = CompletableDeferred<Unit>()
        val explicitSchedules = ArrayList<Pair<Boolean, Boolean>>()
        val finishedFlags = ArrayList<Boolean>()
        val svcJob = service.launchIndexJob(
            scope = this,
            dispatcher = dispatcher,
            ranRequiresUnmetered = false,
            runBatchFn = {
                batchStarted.complete(Unit)
                CompletableDeferred<Unit>().await()
                XRayBatchRunOutcome()
            },
            inspectPendingTargetFn = {
                // Suspending call inside withContext(dispatcher) would fail without NonCancellable!
                kotlinx.coroutines.withContext(dispatcher) {
                    XRayPendingScheduleTarget(
                        hasPendingWork = true,
                        requiresUnmetered = true,
                        requiresBatteryNotLow = true,
                    )
                }
            },
            explicitScheduleFn = { unmetered, batteryNotLow ->
                explicitSchedules.add(unmetered to batteryNotLow)
            },
            cancelJobFn = {},
            onFinished = { finishedFlags.add(it) },
        )
        runCurrent()
        batchStarted.await()
        svcJob.cancel()
        runCurrent()

        assertEquals(listOf(true to true), explicitSchedules)
        assertEquals(listOf(false), finishedFlags)
    }

    @Test
    fun clearAndBooksDisconnect_waitForInFlightParseAndCommitWithoutReinsertingRows() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_race")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyRaceTestKey1234567890ABCDEF")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()

        // 1. Race during prepareChunksForIndexing (parseBookTextOnly suspended) vs clearAllXRayData()
        val parseStarted = CompletableDeferred<Unit>()
        val releaseParse = CompletableDeferred<Unit>()
        val repo1 = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = FakeXRayLlmClient(),
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { doc ->
                parseStarted.complete(Unit)
                // Ignore cancellation briefly as a blocking parser might, then return ParsedDocument
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    releaseParse.await()
                }
                sampleParsedBook(doc.id, chapterCount = 2)
            },
            ioDispatcher = dispatcher,
        )

        repo1.enqueueBookIndex("book_race", allowCellular = false)
        val indexJob1 = launch(dispatcher) { repo1.processPendingBooks() }
        runCurrent()
        parseStarted.await()

        val clearJob = launch(dispatcher) { repo1.clearAllXRayData() }
        runCurrent()
        releaseParse.complete(Unit)
        clearJob.join()
        indexJob1.join()

        assertNull("clearAllXRayData must leave zero book state rows", xrayDao.getBookState("book_race"))
        assertTrue("clearAllXRayData must leave zero block rows", xrayDao.getBlocks("book_race").isEmpty())

        // 2. Race during HTTP / before commitBlockResult vs cancelAndClearForBooksDisconnect()
        val httpStarted = CompletableDeferred<Unit>()
        val releaseHttp = CompletableDeferred<Unit>()
        val repo2 = XRayIndexRepository(
            documentDao = docDao,
            xrayDao = xrayDao,
            sessionHistoryDao = sessionHistoryDao,
            credentialStore = keyStore,
            preferences = prefs,
            llmClient = FakeXRayLlmClient(
                onIndexBlock = { idx, _, _, _, _, _ ->
                    httpStarted.complete(Unit)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        releaseHttp.await()
                    }
                    XRayLlmBlockResult("Summary $idx", "Story $idx", emptyList())
                },
            ),
            networkMonitor = net,
            scheduler = scheduler,
            parseBookTextOnly = { doc -> sampleParsedBook(doc.id, chapterCount = 2) },
            ioDispatcher = dispatcher,
        )

        repo2.enqueueBookIndex("book_race", allowCellular = false)
        val indexJob2 = launch(dispatcher) { repo2.processPendingBooks() }
        runCurrent()
        httpStarted.await()

        // Simulate Books disconnect purging reader_documents and calling cancelAndClearForBooksDisconnect
        docDao.deleteByIds(listOf("book_race"))
        val disconnectJob = launch(dispatcher) { repo2.cancelAndClearForBooksDisconnect() }
        runCurrent()
        releaseHttp.complete(Unit)
        disconnectJob.join()
        indexJob2.join()

        assertNull(xrayDao.getBookState("book_race"))
        assertTrue(xrayDao.getBlocks("book_race").isEmpty())
        assertFalse(sessionHistoryDao.hasAnySessions())

        // Detached onSessionCompleted after Books disconnect must NOT re-insert session history
        val insertedId = repo2.persistCompletedBookSessionIfPresent(
            CompletedBookSession(
                docId = "book_race",
                startTimeIso = "2026-12-20T00:00:00Z",
                endTimeIso = "2026-12-20T00:05:00Z",
                durationSeconds = 300,
                startProgress = 0.1f,
                endProgress = 0.2f,
            ),
        )
        assertNull(insertedId)
        assertFalse(sessionHistoryDao.hasAnySessions())
    }

    @Test
    fun apiKeyRevocation_stopsSubsequentBlocksMidIndexAndCancelForApiKeyClearedPausesPending() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val docDao = InMemoryReaderDocumentDao(listOf(sampleBookEntity("book_key"), sampleBookEntity("book_queued")))
        val xrayDao = InMemoryXRayDao()
        val sessionHistoryDao = InMemoryReadingSessionHistoryDao()
        val keyStore = InMemoryXRayApiKeyStore("AIzaSyRevokeMidRunKey1234567890ABC")
        val prefs = InMemoryAppPreferences()
        val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val scheduler = RecordingXRaySchedulerPort()

        val llm = FakeXRayLlmClient(
            onIndexBlock = { idx, _, _, _, _, _ ->
                if (idx == 0) {
                    // Clear key while block 0 finishes -> block 1 must NEVER call llmClient!
                    keyStore.clearGeminiApiKey()
                }
                XRayLlmBlockResult("Summary $idx", "Story $idx", emptyList())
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
            parseBookTextOnly = { doc -> sampleParsedBook(doc.id, chapterCount = 3) },
            ioDispatcher = dispatcher,
        )

        repo.enqueueBookIndex("book_key", allowCellular = false)
        val outcome = repo.processPendingBooks()
        assertTrue(outcome.hitPermanentFailure)
        assertEquals("Only block 0 should have called llmClient", listOf(0), llm.indexedBlockIndices)
        val state = xrayDao.getBookState("book_key")!!
        assertEquals(XRayBookIndexStatus.PAUSED, state.resolvedStatus)
        assertEquals(1, state.completedBlocks)
        assertEquals(XRayError.MissingApiKey().message, state.lastError)

        // Restore key, queue book_queued, then call cancelForApiKeyCleared -> force-cancels scheduler & pauses pending
        keyStore.setGeminiApiKey("AIzaSySecondKeyForCancelCheck12345")
        repo.enqueueBookIndex("book_queued", allowCellular = false)
        keyStore.clearGeminiApiKey()
        repo.cancelForApiKeyCleared()
        assertEquals(XRayBookIndexStatus.PAUSED, xrayDao.getBookState("book_queued")?.resolvedStatus)
        assertTrue(scheduler.cancelCalls.contains(true))
    }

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
