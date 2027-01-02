package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayEntityCategory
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
import com.epod.reader.testutil.RecordingXRaySchedulerPort
import com.epod.reader.testutil.TestSyncHarness
import java.io.FileNotFoundException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.ReadingSessionHistoryEntity
import com.epod.reader.data.db.XRayBlockEntity
import com.epod.reader.data.prefs.CompletedBookSession
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.prefs.persistCompletedBookSessionHistory
import com.epod.reader.data.xray.XRayBatchRunOutcome
import com.epod.reader.data.xray.XRayBookIndexer
import com.epod.reader.data.xray.XRayEnqueueResult
import com.epod.reader.data.xray.XRayError
import com.epod.reader.data.xray.XRayIndexJobService
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayIndexScheduler
import com.epod.reader.data.xray.XRayLlmAliasMerge
import com.epod.reader.data.xray.XRayLlmBlockResult
import com.epod.reader.data.xray.XRayLlmEntityDelta
import com.epod.reader.data.xray.XRayPendingScheduleTarget

@OptIn(ExperimentalCoroutinesApi::class)
class XRayBookIndexerAndLifecycleTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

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

}
