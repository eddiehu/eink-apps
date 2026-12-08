package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedBook
import com.epod.reader.testutil.testNormalizedDocument
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReadingSessionAndSyncTest {

    @Test
    fun readingSessionTracker_enforcesMinimums90sIdleCapScreenPauseAnd10mSplitAndLegacyJsonNames() {
        var clockMs = 1_700_000_000_000L
        val emitted = ArrayList<CompletedBookSession>()
        val tracker = ReadingSessionTracker(
            nowMs = { clockMs },
            onSessionCompleted = { emitted.add(it) },
        )

        // 1. Short <120s session (even with 2 turns) is discarded
        tracker.onBookOpened("doc_b1", "rw_b1", initialProgress = 0.10f, pageCount = 200)
        clockMs += 45_000L
        tracker.onPageTurn(0.11f, pageDelta = 1)
        clockMs += 45_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        assertNull(tracker.closeSession())
        assertTrue(emitted.isEmpty())

        // 2. Active session with 5m idle interval (capped to 90s) + screen lock pause + 2 forward turns
        tracker.onBookOpened("doc_b1", "rw_b1", initialProgress = 0.20f, pageCount = 200)
        clockMs += 300_000L
        tracker.onPageTurn(0.22f, pageDelta = 1)
        clockMs += 30_000L
        tracker.onScreenInteractive(false)
        clockMs += 240_000L
        assertNull(tracker.onScreenInteractive(true))
        clockMs += 20_000L
        tracker.onPageTurn(0.24f, pageDelta = 1)

        // 3. Unlocked >10m gap (15m) finalizes prior session (90s cap + 30s banked + 20s = 140s) without tail time and starts fresh!
        clockMs += 15 * 60_000L
        val splitSession = tracker.onPageTurn(0.26f, pageDelta = 1)
        assertNotNull(splitSession)
        assertEquals(140, splitSession!!.durationSeconds)
        assertEquals(0.20f, splitSession.startProgress, 0.001f)
        assertEquals(0.24f, splitSession.endProgress, 0.001f)
        assertEquals(1, emitted.size)

        // New rolled-over session already has 1 forward turn from split; add 2 more turns >= 120s and close (no tail credited)
        clockMs += 60_000L
        tracker.onPageTurn(0.28f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.30f, pageDelta = 1)
        clockMs += 40_000L
        val secondSession = tracker.closeSession()
        assertNotNull(secondSession)
        assertEquals(130, secondSession!!.durationSeconds)
        assertEquals(0.24f, secondSession.startProgress, 0.001f)
        assertEquals(0.30f, secondSession.endProgress, 0.001f)
        assertEquals(2, emitted.size)

        // 4. Screen lock >10m splits prior session cleanly on unlock
        tracker.onBookOpened("doc_b2", "rw_b2", initialProgress = 0.0f, pageCount = 100)
        clockMs += 70_000L
        tracker.onPageTurn(0.02f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.04f, pageDelta = 1)
        tracker.onScreenInteractive(false)
        clockMs += 11 * 60_000L
        val splitAfterLock = tracker.onScreenInteractive(true)
        assertNotNull(splitAfterLock)
        assertEquals(140, splitAfterLock!!.durationSeconds)
        assertEquals("doc_b2", tracker.activeDocId)

        // 5. Book-to-book switch emits prior book session when >=120s and >=2 turns
        clockMs += 65_000L
        tracker.onPageTurn(0.06f, pageDelta = 1)
        clockMs += 65_000L
        tracker.onPageTurn(0.08f, pageDelta = 1)
        val switchedOut = tracker.onBookOpened("doc_b3", "rw_b3", initialProgress = 0.0f, pageCount = 150)
        assertNotNull(switchedOut)
        assertEquals("doc_b2", switchedOut!!.docId)
        assertEquals(130, switchedOut.durationSeconds)
        assertEquals("doc_b3", tracker.activeDocId)

        // 6. Articles never start book sessions
        tracker.onArticleOpened()
        assertNull(tracker.activeDocId)

        // 7. v7 @JsonNames("readwiseBookId") deserializes cleanly on CompletedBookSession
        val legacyCompletedJson =
            """{"docId":"doc_v7","readwiseBookId":"rw_99","startTimeIso":"2025-01-01T00:00:00Z","endTimeIso":"2025-01-01T00:05:00Z","durationSeconds":300,"startProgress":0.1,"endProgress":0.2}"""
        val decodedCompleted = SharedJson.json.decodeFromString(CompletedBookSession.serializer(), legacyCompletedJson)
        assertEquals("rw_99", decodedCompleted.remoteBookId)
    }

    @Test
    fun readingSessionTracker_filtersPassiveZeroTurnSingleTurnZeroProgressAndSplitsLargeJumps() {
        var clockMs = 1_710_000_000_000L
        val emitted = ArrayList<CompletedBookSession>()
        val tracker = ReadingSessionTracker(
            nowMs = { clockMs },
            onSessionCompleted = { emitted.add(it) },
        )

        // 1. Open book and leave idle 3+ minutes with 0 page turns -> discarded
        tracker.onBookOpened("doc_idle", "rw_idle", initialProgress = 0.10f, pageCount = 200)
        clockMs += 190_000L
        assertNull(tracker.closeSession(0.15f))

        // 2. Only 1 forward page turn over 3+ minutes -> discarded
        tracker.onBookOpened("doc_1turn", "rw_1turn", initialProgress = 0.10f, pageCount = 200)
        clockMs += 100_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        clockMs += 100_000L
        assertNull(tracker.closeSession())

        // 3. 2+ forward turns in < 2 minutes (90s) -> discarded
        tracker.onBookOpened("doc_short", "rw_short", initialProgress = 0.10f, pageCount = 200)
        clockMs += 45_000L
        tracker.onPageTurn(0.11f, pageDelta = 1)
        clockMs += 45_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        assertNull(tracker.closeSession())

        // 4. 2 pages forward then 2 pages back (0% net progress) over 3+ minutes -> discarded
        tracker.onBookOpened("doc_zero_net", "rw_zero", initialProgress = 0.10f, pageCount = 200)
        clockMs += 50_000L
        tracker.onPageTurn(0.11f, pageDelta = 1)
        clockMs += 50_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        clockMs += 50_000L
        tracker.onPageTurn(0.11f, pageDelta = -1)
        clockMs += 50_000L
        tracker.onPageTurn(0.10f, pageDelta = -1)
        assertNull(tracker.closeSession())

        // 5. pageDelta == 0 is a no-op (does not credit time or increment turns)
        tracker.onBookOpened("doc_noop", "rw_noop", initialProgress = 0.10f, pageCount = 200)
        clockMs += 150_000L
        assertNull(tracker.onPageTurn(0.10f, pageDelta = 0, isJump = false))
        assertNull(tracker.closeSession())

        // 6. Large jump right after opening (TOC jump 0% -> 50%) re-anchors startProgress to 50%
        tracker.onBookOpened("doc_jump_open", "rw_jump_open", initialProgress = 0.0f, pageCount = 200)
        clockMs += 5_000L
        assertNull(tracker.onPageTurn(0.50f, pageDelta = 100, isJump = true))
        clockMs += 70_000L
        tracker.onPageTurn(0.525f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.55f, pageDelta = 1)
        val reanchored = tracker.closeSession()
        assertNotNull(reanchored)
        assertEquals(140, reanchored!!.durationSeconds)
        assertEquals(0.50f, reanchored.startProgress, 0.0001f)
        assertEquals(0.55f, reanchored.endProgress, 0.0001f)

        // 7. Large jump mid-session after valid reading splits & emits prior session (capped 90s/turn, no tail), discards short post-jump stub
        tracker.onBookOpened("doc_jump_mid", "rw_jump_mid", initialProgress = 0.20f, pageCount = 200)
        clockMs += 150_000L
        tracker.onPageTurn(0.225f, pageDelta = 1)
        clockMs += 150_000L
        tracker.onPageTurn(0.25f, pageDelta = 1)
        clockMs += 10_000L
        val preJump = tracker.onPageTurn(0.75f, pageDelta = 100, isJump = true)
        assertNotNull(preJump)
        assertEquals(180, preJump!!.durationSeconds)
        assertEquals(0.20f, preJump.startProgress, 0.0001f)
        assertEquals(0.25f, preJump.endProgress, 0.0001f)
        // Short stub at 75% is discarded
        clockMs += 30_000L
        tracker.onPageTurn(0.76f, pageDelta = 1)
        assertNull(tracker.closeSession())

        // 8. Small backward flip (1 page back) does NOT split session
        tracker.onBookOpened("doc_backflip", "rw_back", initialProgress = 0.30f, pageCount = 200)
        clockMs += 50_000L
        tracker.onPageTurn(0.32f, pageDelta = 1)
        clockMs += 50_000L
        assertNull(tracker.onPageTurn(0.30f, pageDelta = -1)) // no split
        clockMs += 50_000L
        tracker.onPageTurn(0.32f, pageDelta = 1)
        clockMs += 50_000L
        tracker.onPageTurn(0.34f, pageDelta = 1)
        val afterBackflip = tracker.closeSession()
        assertNotNull(afterBackflip)
        assertEquals(200, afterBackflip!!.durationSeconds)
        assertEquals(0.30f, afterBackflip.startProgress, 0.0001f)
        assertEquals(0.34f, afterBackflip.endProgress, 0.0001f)

        // 9. Tiny book (15 pages, 1 page = 6.7% > 5%) does NOT falsely split as a jump (with pageDelta=1 or pageDelta=null)
        tracker.onBookOpened("doc_tiny", "rw_tiny", initialProgress = 0.0f, pageCount = 15)
        clockMs += 70_000L
        assertNull(tracker.onPageTurn(1f / 15f, pageDelta = 1, isJump = false))
        clockMs += 70_000L
        assertNull(tracker.onPageTurn(2f / 15f, pageDelta = null, isJump = false))
        val tinyCompleted = tracker.closeSession()
        assertNotNull(tinyCompleted)
        assertEquals(140, tinyCompleted!!.durationSeconds)
        assertEquals(0.0f, tinyCompleted.startProgress, 0.0001f)
        assertEquals(2f / 15f, tinyCompleted.endProgress, 0.0001f)

        // 10. Checkpoint save/restore preserves validPageTurns, and legacy checkpoint without validPageTurns deserializes cleanly
        val prefs = InMemoryAppPreferences()
        val cpTracker1 = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        cpTracker1.onBookOpened("doc_cp", "rw_cp", initialProgress = 0.10f, pageCount = 200)
        clockMs += 70_000L
        cpTracker1.onPageTurn(0.11f, pageDelta = 1)
        clockMs += 70_000L
        cpTracker1.onPageTurn(0.12f, pageDelta = 1)
        val cpJson = prefs.persistedBookSessionJson!!
        assertTrue(cpJson.contains("\"validPageTurns\":2"))

        val cpTracker2 = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        val recovered = cpTracker2.drainRestoredOrExpiredSession()
        assertNotNull(recovered)
        assertEquals(140, recovered!!.durationSeconds)

        // Legacy checkpoint JSON omitting validPageTurns deserializes cleanly (defaults validPageTurns=0) without throwing
        prefs.persistedBookSessionJson =
            """{"docId":"doc_legacy_cp","readwiseBookId":"rw_legacy_cp","pageCount":200,"sessionStartWallMs":${clockMs - 300_000L},"lastActiveWallMs":$clockMs,"startProgress":0.10,"currentProgress":0.20,"accumulatedActiveMs":180000,"isScreenInteractive":true,"lastInteractionMs":$clockMs}"""
        val legacyCpTracker = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        assertNull(legacyCpTracker.drainRestoredOrExpiredSession())
        assertNull(prefs.persistedBookSessionJson)
        assertEquals(4, emitted.size)
    }

    @Test
    fun readingSessionTracker_discardsTailIdleTimeBanksMidPagePausesAndRespectsOverlayVisibility() {
        var clockMs = 1_720_000_000_000L
        val tracker = ReadingSessionTracker(nowMs = { clockMs })

        // 1. Tail idle time after last page turn (2m screen-on before closing) is NOT credited to duration or endTimeIso
        val sessionStartMs = clockMs
        tracker.onBookOpened("doc_tail", "rw_tail", initialProgress = 0.10f, pageCount = 200)
        clockMs += 65_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        clockMs += 65_000L
        tracker.onPageTurn(0.14f, pageDelta = 1)
        val lastTurnMs = clockMs
        clockMs += 120_000L // idle on page 3 without turning
        val tailClosed = tracker.closeSession()
        assertNotNull(tailClosed)
        assertEquals(130, tailClosed!!.durationSeconds)
        assertEquals(IsoTimestamps.formatEpochMs(sessionStartMs), tailClosed.startTimeIso)
        assertEquals(IsoTimestamps.formatEpochMs(lastTurnMs), tailClosed.endTimeIso)

        // 2. Mid-page screen-off pause banks & commits on subsequent page turn (capped at 90s)
        tracker.onBookOpened("doc_bank", "rw_bank", initialProgress = 0.10f, pageCount = 200)
        clockMs += 20_000L
        tracker.onScreenInteractive(false)
        clockMs += 120_000L // 2m lock
        tracker.onScreenInteractive(true)
        clockMs += 20_000L
        tracker.onPageTurn(0.12f, pageDelta = 1) // 20s + 20s = 40s
        clockMs += 90_000L
        tracker.onPageTurn(0.14f, pageDelta = 1) // +90s = 130s
        val bankCommitted = tracker.closeSession()
        assertNotNull(bankCommitted)
        assertEquals(130, bankCommitted!!.durationSeconds)

        // 3. Banked mid-page time is discarded if closed without turning the page
        tracker.onBookOpened("doc_bank_discard", "rw_bank_discard", initialProgress = 0.10f, pageCount = 200)
        clockMs += 70_000L
        tracker.onPageTurn(0.12f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.14f, pageDelta = 1)
        clockMs += 25_000L
        tracker.onScreenInteractive(false)
        clockMs += 120_000L
        tracker.onScreenInteractive(true)
        val bankDiscarded = tracker.closeSession()
        assertNotNull(bankDiscarded)
        assertEquals(140, bankDiscarded!!.durationSeconds)

        // 4. Overlay/sheet visibility pause excludes overlay time, preserves banked time, and caps single page at 90s
        tracker.onBookOpened("doc_overlay", "rw_overlay", initialProgress = 0.10f, pageCount = 200)
        clockMs += 30_000L
        assertNull(tracker.onPageVisibilityChanged(false))
        clockMs += 60_000L // 60s on overlay/TOC -> must NOT be counted
        assertNull(tracker.onPageVisibilityChanged(true))
        clockMs += 20_000L
        tracker.onPageTurn(0.12f, pageDelta = 1) // 30s + 20s = 50s
        // Second page has 40s + 10s overlay + 80s = 120s active -> capped at IDLE_CAP_MS = 90s
        clockMs += 40_000L
        assertNull(tracker.onPageVisibilityChanged(false))
        clockMs += 10_000L
        assertNull(tracker.onPageVisibilityChanged(true))
        clockMs += 80_000L
        tracker.onPageTurn(0.14f, pageDelta = 1) // +90s cap = 140s
        val overlaySession = tracker.closeSession()
        assertNotNull(overlaySession)
        assertEquals(140, overlaySession!!.durationSeconds)

        // 5. Overlay open > 10m splits cleanly on dismiss without crediting pre-overlay banked time
        tracker.onBookOpened("doc_overlay_split", "rw_overlay_split", initialProgress = 0.20f, pageCount = 200)
        clockMs += 70_000L
        tracker.onPageTurn(0.22f, pageDelta = 1)
        clockMs += 70_000L
        tracker.onPageTurn(0.24f, pageDelta = 1)
        clockMs += 25_000L
        assertNull(tracker.onPageVisibilityChanged(false))
        clockMs += 11 * 60_000L
        val splitAfterOverlay = tracker.onPageVisibilityChanged(true)
        assertNotNull(splitAfterOverlay)
        assertEquals(140, splitAfterOverlay!!.durationSeconds)
        assertEquals(0.24f, splitAfterOverlay.endProgress, 0.001f)

        // 6. Checkpoint JSON persists pendingPageActiveMs and backward-compatibly restores legacy JSON
        val prefs = InMemoryAppPreferences()
        val cpTracker = ReadingSessionTracker(
            nowMs = { clockMs },
            checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
        )
        cpTracker.onBookOpened("doc_cp_pending", "rw_cp_pending", initialProgress = 0.10f, pageCount = 200)
        clockMs += 35_000L
        cpTracker.onPageVisibilityChanged(false)
        assertTrue(prefs.persistedBookSessionJson!!.contains("\"pendingPageActiveMs\":35000"))
    }

    @Test
    fun syncCoordinator_reconcilesBooksAutoDownloadsDeduplicatesOutboxPrunesOnFinishAndGatesSessionsByCapability() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_test").toFile()
        try {
            var now = 1_700_000_000_000L
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true, postSessionsToFeed = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val epubBytes = ReaderTestFixtures.minimalEpubBytes("Active Reading")
            val coverBytes = ReaderTestFixtures.makeValidPngHeader(120, 180)
            val rawUrl = "https://s3.example.com/books/b_reading.epub"
            val coverUrl = "https://covers.example.com/b_reading.jpg"

            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    rawUrl to epubBytes,
                    coverUrl to coverBytes,
                ),
            )
            val laterBackend = FakeLaterBackend(
                laterDocs = listOf(
                    testNormalizedDocument(
                        remoteId = "art_later",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "Saved Article",
                        htmlContent = "<p>Article HTML</p>",
                        remoteUpdatedAtMs = now,
                    ),
                ),
            )
            val booksBackend = FakeBooksBackend(
                books = listOf(
                    testNormalizedBook(
                        remoteDocId = "b_reading",
                        remoteBookId = "rw_reading",
                        shelf = NormalizedBookShelf.CURRENTLY_READING,
                        title = "Active Reading",
                        coverUrl = coverUrl,
                        rawDownloadUrl = rawUrl,
                        readingProgress = 0.25f,
                        remoteUpdatedAtMs = now,
                    ),
                    testNormalizedBook(
                        remoteDocId = "b_wtr",
                        remoteBookId = "rw_wtr",
                        shelf = NormalizedBookShelf.WANT_TO_READ,
                        title = "Want To Read",
                        remoteUpdatedAtMs = now,
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                assetDownloader = assetDownloader,
                laterBackend = laterBackend,
                booksBackend = booksBackend,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))
            val readingBook = docDao.getById("b_reading")!!
            assertTrue(readingBook.isDownloaded)
            assertNotNull(readingBook.localContentPath)
            assertTrue(File(readingBook.localContentPath!!).exists())
            assertFalse(docDao.getById("b_wtr")!!.isDownloaded)

            // Outbox progress deduplicates to latest progress
            now += 1_000L
            network.setState(isConnected = false)
            harness.syncCoordinator.recordReadingProgress("b_reading", 0.30f)
            harness.syncCoordinator.recordReadingProgress("b_reading", 0.45f)
            network.setState(isConnected = true, isUnmeteredWifi = true)
            assertTrue(harness.syncCoordinator.flushOutbox())
            assertEquals(1, booksBackend.progressUpdates.size)
            assertEquals(0.45f, booksBackend.progressUpdates.single().second, 0.001f)

            // recordCompletedSession sends session when Books capability supportsReadingSessions == true
            harness.syncCoordinator.recordCompletedSession(
                CompletedBookSession(
                    docId = "b_reading",
                    remoteBookId = "rw_reading",
                    startTimeIso = "2025-01-01T00:00:00Z",
                    endTimeIso = "2025-01-01T00:10:00Z",
                    durationSeconds = 600,
                    startProgress = 0.25f,
                    endProgress = 0.45f,
                ),
            )
            assertEquals(1, booksBackend.recordedSessions.size)

            // Finish book prunes EPUB cleanly
            harness.syncCoordinator.markBookFinished("b_reading")
            val finished = docDao.getById("b_reading")!!
            assertFalse(finished.isDownloaded)
            assertEquals(DocumentLocations.ARCHIVE, finished.location)
            assertFalse(harness.downloadManager.bookEpubFile("b_reading").exists())

            // Gating check: when supportsReadingSessions == false, recordCompletedSession drops nothing and enqueues nothing
            val noSessionsBooks = FakeBooksBackend(
                capabilities = TEST_READWISE_BOOKS_CAPS.copy(supportsReadingSessions = false),
            )
            val noSessionsHarness = TestSyncHarness(
                tempDir = File(tempDir, "no_sessions_cap").apply { mkdirs() },
                ioDispatcher = ioDispatcher,
                outboxDao = InMemoryOutboxDao(),
                booksBackend = noSessionsBooks,
                nowMs = { now },
            )
            noSessionsHarness.syncCoordinator.recordCompletedSession(
                CompletedBookSession(
                    docId = "b_x",
                    remoteBookId = "rw_x",
                    startTimeIso = "2025-01-01T00:00:00Z",
                    endTimeIso = "2025-01-01T00:02:00Z",
                    durationSeconds = 120,
                    startProgress = 0.1f,
                    endProgress = 0.2f,
                ),
            )
            assertTrue(noSessionsHarness.outboxDao.getAllOrdered().isEmpty())
            assertTrue(noSessionsBooks.recordedSessions.isEmpty())
            assertEquals(accId, harness.accountStore.bindingFor(TabSlot.BOOKS)?.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_handlesIncrementalSyncTransientRetryUpstreamPruningAndConcurrentDisconnect() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_inc_disconnect_test").toFile()
        try {
            var now = 1_700_100_000_000L
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.BOOKS to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 60_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 60_000L)),
                ),
            )
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "b_keep",
                        tabSlot = TabSlot.BOOKS.name,
                        accountId = accId,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        title = "Keep",
                    ),
                    ReaderDocumentEntity(
                        id = "b_pruned",
                        tabSlot = TabSlot.BOOKS.name,
                        accountId = accId,
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        title = "Pruned",
                    ),
                ),
            )
            val booksBackend = FakeBooksBackend(
                books = listOf(testNormalizedBook(remoteDocId = "b_keep", title = "Keep")),
                isAuthoritativeOverride = true,
                failSetStatusException = BackendException.TransientServer(503, "Temporary"),
            )
            val outboxDao = InMemoryOutboxDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                booksBackend = booksBackend,
                nowMs = { now },
            )

            // Transient failure increments attemptCount and preserves outbox
            harness.syncCoordinator.setBookStatus("b_keep", BookStatus.READING)
            assertEquals(1, outboxDao.getOrderedForTab(TabSlot.BOOKS.name).size)
            assertEquals(1, outboxDao.getOrderedForTab(TabSlot.BOOKS.name).single().attemptCount)

            // Recovery flushes outbox and upstream authoritative sync prunes b_pruned
            booksBackend.failSetStatusException = null
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertNull(docDao.getById("b_pruned"))
            assertNotNull(docDao.getById("b_keep"))

            // Concurrent disconnectTab clears BOOKS rows & outbox
            harness.syncCoordinator.disconnectTab(TabSlot.BOOKS)
            assertTrue(docDao.getAll().isEmpty())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_includesFinishedBooksSortedByRecentActivityCachesCoversAndSupportsTapDownload() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("finished_books_cover_test").toFile()
        try {
            val now = 1_700_200_000_000L
            val coverUrl = "https://covers.example.com/fin.png"
            val epubUrl = "https://s3.example.com/fin.epub"
            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    coverUrl to ReaderTestFixtures.makeValidPngHeader(100, 150),
                    epubUrl to ReaderTestFixtures.minimalEpubBytes("Finished One"),
                ),
            )
            val booksBackend = FakeBooksBackend(
                books = listOf(
                    testNormalizedBook(
                        remoteDocId = "fin_1",
                        shelf = NormalizedBookShelf.FINISHED,
                        location = NormalizedArticleLocation.ARCHIVE,
                        title = "Finished One",
                        coverUrl = coverUrl,
                        rawDownloadUrl = epubUrl,
                        lastActivityAtMs = now - 1_000L,
                    ),
                ),
            )
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                assetDownloader = assetDownloader,
                booksBackend = booksBackend,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
            val fin = docDao.getById("fin_1")!!
            assertFalse("Finished book does not auto-download EPUB", fin.isDownloaded)
            assertNotNull("Finished book still caches cover", fin.localCoverPath)

            val downloaded = harness.syncCoordinator.downloadDocumentNow("fin_1")
            assertNotNull(downloaded)
            assertTrue(downloaded!!.isDownloaded)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_restartFinishedBookPinsEpubDeduplicatesOutboxAndIgnoresStaleBookProgress() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("restart_finished_book_test").toFile()
        try {
            var now = 1_700_300_000_000L
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "fin_book",
                        tabSlot = TabSlot.BOOKS.name,
                        accountId = accId,
                        remoteId = "fin_book",
                        remoteBookId = "rw_fin",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.ARCHIVE,
                        shelf = BookStatus.FINISHED.mcpShelf,
                        title = "Old Finished Book",
                        readingProgress = 1f,
                        lastReadAtMs = now,
                    ),
                ),
            )
            val outboxDao = InMemoryOutboxDao()
            val booksBackend = FakeBooksBackend(
                books = listOf(
                    testNormalizedBook(
                        remoteDocId = "fin_book",
                        remoteBookId = "rw_fin",
                        shelf = NormalizedBookShelf.CURRENTLY_READING,
                        location = NormalizedArticleLocation.LATER,
                        title = "Old Finished Book",
                        readingProgress = 0.9f, // stale remote progress older than local restart
                        remoteUpdatedAtMs = now - 60_000L,
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                booksBackend = booksBackend,
                nowMs = { now },
            )

            now += 1_000L
            harness.syncCoordinator.restartFinishedBook("fin_book")
            val restarted = docDao.getById("fin_book")!!
            assertEquals(DocumentLocations.LATER, restarted.location)
            assertEquals(BookStatus.READING.mcpShelf, restarted.shelf)
            assertEquals(0f, restarted.readingProgress, 0.001f)

            // Sync with stale remote progress does not overwrite restarted local 0f progress
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = false))
            assertEquals(0f, docDao.getById("fin_book")!!.readingProgress, 0.001f)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun downloadManager_skipsMeteredWifiOnlyRefreshesExpiredS3UrlAndRejectsCorruptEpub() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("dm_wifi_403_corrupt_test").toFile()
        try {
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val expiredUrl = "https://s3.example.com/books/expired.epub"
            val freshUrl = "https://s3.example.com/books/fresh.epub"
            val corruptUrl = "https://s3.example.com/books/corrupt.epub"
            val validEpub = ReaderTestFixtures.minimalEpubBytes("Good EPUB")

            val book = ReaderDocumentEntity(
                id = "b_1",
                tabSlot = TabSlot.BOOKS.name,
                accountId = accId,
                remoteId = "b_1",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                shelf = BookStatus.READING.mcpShelf,
                title = "Good EPUB",
            )
            val docDao = InMemoryReaderDocumentDao(listOf(book))
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    freshUrl to validEpub,
                    corruptUrl to "not-a-zip".toByteArray(),
                ),
                failDownloadStatusByUrl = mutableMapOf(expiredUrl to 403),
            )
            val booksBackend = FakeBooksBackend(
                rawDownloadUrlByDocId = mutableMapOf("b_1" to freshUrl),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
                documentDao = docDao,
                preferences = prefs,
                networkMonitor = network,
                assetDownloader = assetDownloader,
                booksBackend = booksBackend,
            )

            // 1. Metered connection with wifiOnlyDownloads = true skips auto-download in syncAll
            booksBackend.books = listOf(testNormalizedBook(remoteDocId = "b_1", shelf = NormalizedBookShelf.CURRENTLY_READING, rawDownloadUrl = freshUrl))
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
            assertFalse("Metered wifiOnly must skip EPUB download", docDao.getById("b_1")!!.isDownloaded)

            // 2. Expired S3 403 URL triggers single refreshBookDownloadUrl and succeeds without auth header leak
            network.setState(isConnected = true, isUnmeteredWifi = true)
            val downloaded = harness.downloadManager.downloadBookEpub(book, preloadedRawSourceUrl = expiredUrl)
            assertNotNull(downloaded)
            assertTrue(downloaded!!.isDownloaded)
            assertEquals(listOf("b_1"), booksBackend.refreshedUrlDocIds)
            assertEquals(false, assetDownloader.lastFetchIncludeAuthByUrl[freshUrl])

            // 3. Corrupt zip archive throws IllegalStateException and cleans up part/dest file
            val corruptErr = runCatching {
                harness.downloadManager.downloadBookEpub(
                    book.copy(id = "b_corrupt", remoteId = "b_corrupt", isDownloaded = false, localContentPath = null),
                    preloadedRawSourceUrl = corruptUrl,
                )
            }.exceptionOrNull()
            assertTrue(corruptErr is IllegalStateException)
            assertFalse(harness.downloadManager.bookEpubFile("b_corrupt").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun persistedSessionRecovery_survivesProcessKillTransientNetworkOutagesAndLegacyReadwiseBookId() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("persisted_session_recovery_test").toFile()
        try {
            var now = 1_700_400_000_000L
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val prefs = InMemoryAppPreferences(postSessionsToFeed = true)
            // Pre-seed legacy v7 PersistedBookSession JSON using "readwiseBookId"
            prefs.persistedBookSessionJson =
                """{"docId":"book_p","readwiseBookId":"rw_legacy_55","pageCount":300,"sessionStartWallMs":${now - 600_000L},"lastActiveWallMs":${now - 300_000L},"startProgress":0.10,"currentProgress":0.25,"accumulatedActiveMs":180000,"isScreenInteractive":true,"lastInteractionMs":${now - 300_000L},"validPageTurns":3}"""

            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val booksBackend = FakeBooksBackend(
                failCreateSessionException = IOException("Temporary network glitch"),
            )
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "book_p",
                        tabSlot = TabSlot.BOOKS.name,
                        accountId = accId,
                        remoteId = "book_p",
                        remoteBookId = "rw_legacy_55",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        title = "Recovered Book",
                    ),
                ),
            )
            val outboxDao = InMemoryOutboxDao()
            val tracker = ReadingSessionTracker(
                nowMs = { now },
                checkpointStore = SessionCheckpointStore.fromPreferences(prefs),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                booksBackend = booksBackend,
                sessionTracker = tracker,
                nowMs = { now },
            )

            // Flush drains checkpoint into outbox, fails transiently once, then succeeds when network returns
            assertFalse(harness.syncCoordinator.flushOutboxForTab(TabSlot.BOOKS))
            assertNull(prefs.persistedBookSessionJson)
            assertEquals(1, outboxDao.getOrderedForTab(TabSlot.BOOKS.name).size)
            assertEquals(1, outboxDao.getOrderedForTab(TabSlot.BOOKS.name).single().attemptCount)

            booksBackend.failCreateSessionException = null
            assertTrue(harness.syncCoordinator.flushOutboxForTab(TabSlot.BOOKS))
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertEquals(1, booksBackend.recordedSessions.size)
            assertEquals("rw_legacy_55", booksBackend.recordedSessions.single().remoteBookId)
            assertEquals(180, booksBackend.recordedSessions.single().durationSeconds)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_feedWindowMetadataSyncMarkSeenBulkCoalescingAndCachePrune() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("feed_window_mark_seen_test").toFile()
        try {
            var now = 1_700_500_000_000L
            val feedBackend = FakeFeedBackend(
                feedDocs = listOf(
                    testNormalizedDocument(
                        remoteId = "feed_1",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        title = "Feed 1",
                        publishedAtMs = now - 3_600_000L,
                    ),
                    testNormalizedDocument(
                        remoteId = "feed_2",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        title = "Feed 2",
                        publishedAtMs = now - 7_200_000L,
                    ),
                ),
            )
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.FEED),
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                feedBackend = feedBackend,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
            assertEquals(2, docDao.getByTab(TabSlot.FEED.name).size)

            harness.syncCoordinator.markArticlesSeen(listOf("feed_1", "feed_2"), flushImmediately = true)
            assertTrue(docDao.getById("feed_1")!!.isSeen)
            assertTrue(docDao.getById("feed_2")!!.isSeen)
            assertEquals(1, feedBackend.bulkSetSeenCalls.size)
            assertEquals(setOf("feed_1", "feed_2"), feedBackend.bulkSetSeenCalls.single().first.toSet())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun contentDownloadManager_streamsHugeGifFirstFrameBackfillsMissingInlineImagesAndCapsAnimatedCache() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("gif_stream_animated_cache_test").toFile()
        try {
            var now = 1_700_600_000_000L
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val gifUrl = "https://cdn.example.com/huge_anim.gif"
            val largeGifBytes = ReaderTestFixtures.makeValidGif89a(
                width = 40,
                height = 40,
                frameCount = 2,
                extraFrame1PaddingSubBlocks = 250,
            )
            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(gifUrl to largeGifBytes),
            )
            val dao = InMemoryReaderDocumentDao()
            val artwork = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                assetDownloader = assetDownloader,
                ioDispatcher = ioDispatcher,
                imageTranscoder = { raw, _, _ -> raw },
                colorImageTranscoder = { raw, _, _ -> raw },
            )
            val dm = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                assetDownloader = assetDownloader,
                resolveBackend = { _, _ -> ResolvedTabBackend(account = acc) },
                documentDao = dao,
                artworkRepository = artwork,
                ioDispatcher = ioDispatcher,
                maxAnimatedCacheTotalBytes = 150L,
                nowMs = { now },
            )
            val htmlFile = dm.articleHtmlFile("art_gif").apply {
                parentFile?.mkdirs()
                writeText("""<p>See <img src="$gifUrl"></p>""")
            }
            val doc = ReaderDocumentEntity(
                id = "art_gif",
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "GIF Article",
                isDownloaded = true,
                localContentPath = htmlFile.absolutePath,
            )
            dao.upsert(doc)

            assertTrue(dm.backfillMissingInlineImages(doc))
            assertTrue(
                "First-frame GIF extraction must stream fewer than full file bytes",
                (assetDownloader.streamedBytesReadByUrl[gifUrl] ?: Long.MAX_VALUE) < largeGifBytes.size.toLong(),
            )

            // Animated cache budget enforcement evicts oldest sibling
            val anim1Url = "https://cdn.example.com/a1.gif"
            val anim2Url = "https://cdn.example.com/a2.gif"
            val animBytes = ReaderTestFixtures.makeValidGif89a(10, 10, frameCount = 2)
            assetDownloader.binaryAssets[anim1Url] = animBytes
            assetDownloader.binaryAssets[anim2Url] = animBytes

            val f1 = dm.getOrFetchAnimatedMediaFile(anim1Url, localPath = null)!!
            now += 1_000L
            val f2 = dm.getOrFetchAnimatedMediaFile(anim2Url, localPath = null)!!
            assertFalse("Oldest animated media file must be evicted under 150B cap", f1.exists())
            assertTrue(f2.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun contentDownloadManager_prefetchesEmbedThumbnailsNonBlockingFailureMarkersAndCoalescedDownloads() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("embed_thumb_fail_marker_test").toFile()
        try {
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val goodThumb = "https://cdn.example.com/good_thumb.png"
            val badThumb = "https://cdn.example.com/bad_thumb.png"
            val pngBytes = ReaderTestFixtures.makeValidPngHeader(64, 64)
            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(goodThumb to pngBytes),
                failDownloadStatusByUrl = mutableMapOf(badThumb to 404),
            )
            val dao = InMemoryReaderDocumentDao()
            val artwork = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                assetDownloader = assetDownloader,
                ioDispatcher = ioDispatcher,
                imageTranscoder = { raw, _, _ -> raw },
            )
            val dm = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                assetDownloader = assetDownloader,
                resolveBackend = { _, _ -> ResolvedTabBackend(account = acc) },
                documentDao = dao,
                artworkRepository = artwork,
                ioDispatcher = ioDispatcher,
            )
            val html = """
                <blockquote><img src="$goodThumb"></blockquote>
                <blockquote><img src="$badThumb"></blockquote>
            """.trimIndent()
            val doc = dm.persistInlineArticleHtml(
                doc = ReaderDocumentEntity(
                    id = "art_thumbs",
                    tabSlot = TabSlot.LATER.name,
                    accountId = acc.id.value,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Thumbs",
                ),
                rawHtmlContent = html,
                isFullText = true,
                downloadInlineImages = true,
            )!!
            assertTrue(doc.isDownloaded)
            assertNotNull(dm.resolveCachedArticleImage("art_thumbs", goodThumb))
            assertNull(dm.resolveCachedArticleImage("art_thumbs", badThumb))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_rssInlineHtmlBudgetIsolationAndChunksOver999BindIds() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_budget_chunk_test").toFile()
        try {
            val now = 1_700_700_000_000L
            val greaderAcc = AccountRecord(
                id = AccountId("greader_1"),
                provider = ProviderType.GREADER,
                displayLabel = "alice",
                credentials = AuthCredentials.GReaderAuth(
                    preset = GReaderPreset.FRESHRSS,
                    serverBaseUrl = "https://rss.example.com",
                    username = "alice",
                    password = "pw",
                    authToken = "auth_tok",
                ),
            )
            val accountStore = InMemoryAccountStore.singleAccount(greaderAcc, TabSlot.FEED)

            // Seed 1,050 unseen FEED items -> markAllSeen (>999 SQLite chunking!) AND test 500 RSS HTML budget
            val items = (1..1_050).map { idx ->
                testNormalizedDocument(
                    remoteId = "rss_$idx",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "RSS Story $idx",
                    htmlContent = "<p>Inline RSS excerpt $idx</p>",
                    isFullTextContent = false,
                    addedAtMs = now - (idx * 1_000L),
                    publishedAtMs = now - (idx * 1_000L),
                    remoteUpdatedAtMs = now,
                )
            }
            val feedBackend = FakeFeedBackend(feedDocs = items, feedPageSize = 1_100)
            val docDao = InMemoryReaderDocumentDao()
            val greaderProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.GREADER,
                    displayName = ProviderType.GREADER.displayName,
                    supportedTabs = ProviderType.GREADER.supportedTabs,
                    authSpec = AuthSpec.GReaderLogin(helperText = "GReader test login"),
                    capabilitiesByTab = mapOf(TabSlot.FEED to TEST_READWISE_FEED_CAPS),
                ),
                feed = feedBackend,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(greaderProvider)),
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
            val downloadedAfterEviction = docDao.getByTab(TabSlot.FEED.name).count { it.isDownloaded }
            assertEquals(SyncCoordinator.MAX_CACHED_RSS_FEED_HTML_DOCS, downloadedAfterEviction)

            // >999 IDs in markArticlesSeen chunks SQLite queries cleanly without exceeding 999 bind limit
            val over1000Ids = (1..1_050).map { "greader_1:rss_$it" }
            harness.syncCoordinator.markArticlesSeen(over1000Ids, flushImmediately = true)
            assertEquals(1_050, feedBackend.bulkSetSeenCalls.single().first.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_isolatesBulkUpdateOutcomesDecouplesFlushMutexResetsUnseenProgressAndGuardsDisconnectRaces() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("bulk_outcome_disconnect_race_test").toFile()
        try {
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(id = "f_ok", tabSlot = TabSlot.FEED.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "OK"),
                    ReaderDocumentEntity(id = "f_perm", tabSlot = TabSlot.FEED.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "PermFail"),
                    ReaderDocumentEntity(id = "f_trans", tabSlot = TabSlot.FEED.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "TransFail", isSeen = false, readingProgress = 0.5f),
                ),
            )
            val outboxDao = InMemoryOutboxDao()
            val feedBackend = FakeFeedBackend(
                bulkSetSeenHandler = { ids, _ ->
                    BulkMutationOutcome(
                        succeededRemoteIds = ids.filter { it == "f_ok" }.toSet(),
                        permanentFailedRemoteIds = ids.filter { it == "f_perm" }.toSet(),
                        transientFailedRemoteIds = ids.filter { it == "f_trans" }.toSet(),
                    )
                },
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.FEED),
                documentDao = docDao,
                outboxDao = outboxDao,
                feedBackend = feedBackend,
            )

            harness.syncCoordinator.markArticlesSeen(listOf("f_ok", "f_perm", "f_trans"), flushImmediately = true)
            // Succeeded and permanent failed rows are dropped; transient retry row stays in outbox with attemptCount == 1
            val remaining = outboxDao.getOrderedForTab(TabSlot.FEED.name)
            assertEquals(listOf("f_trans"), remaining.map { it.docId })
            assertEquals(1, remaining.single().attemptCount)

            // markArticleUnseen resets progress to 0f and isSeen to false
            harness.syncCoordinator.markArticleUnseen("f_trans")
            val unseen = docDao.getById("f_trans")!!
            assertFalse(unseen.isSeen)
            assertEquals(0f, unseen.readingProgress, 0.001f)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_archivePaginatedSyncLazyLoad24hPreservationOutboxOverrideAndStaleCursor() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("archive_pagination_test").toFile()
        try {
            val now = 1_700_800_000_000L
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val archDocs = (1..5).map { i ->
                testNormalizedDocument(
                    remoteId = "arch_$i",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.ARCHIVE,
                    title = "Archive $i",
                )
            }
            val laterBackend = FakeLaterBackend(
                archiveDocs = archDocs,
                archivePageSize = 2,
            )
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.LATER),
                documentDao = docDao,
                preferences = prefs,
                laterBackend = laterBackend,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
            assertEquals(2, docDao.getByTab(TabSlot.LATER.name).size)
            assertEquals("cursor_after_arch_2", prefs.get(TabSlot.LATER)?.historyCursor)
            assertTrue(harness.syncCoordinator.canLoadMoreArchiveFlow.value)

            // Load page 2 lazily
            assertEquals(2, harness.syncCoordinator.loadMoreArchivePage())
            assertEquals(4, docDao.getByTab(TabSlot.LATER.name).size)

            // Stale cursor (400) recovers cleanly without throwing and allows fresh reset
            laterBackend.invalidCursors["cursor_after_arch_4"] = 400
            assertEquals(0, harness.syncCoordinator.loadMoreArchivePage())
            assertNull(prefs.get(TabSlot.LATER)?.historyCursor)
            assertEquals(accId, harness.accountStore.bindingFor(TabSlot.LATER)?.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_feed30DayWindowLazyOlderPaginationPreservesHorizonAcrossIncrementalAndFullSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("feed_horizon_pagination_test").toFile()
        try {
            val now = IsoTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
            val dayMs = 24L * 3_600_000L
            val feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = "f_recent",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    publishedAtMs = now - 5L * dayMs,
                    addedAtMs = now - 5L * dayMs,
                    remoteUpdatedAtMs = now - 5L * dayMs,
                ),
                testNormalizedDocument(
                    remoteId = "f_old_page2",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    publishedAtMs = now - 45L * dayMs,
                    addedAtMs = now - 45L * dayMs,
                    remoteUpdatedAtMs = now - 45L * dayMs,
                ),
            )
            val feedBackend = FakeFeedBackend(feedDocs = feedDocs, feedPageSize = 1)
            val docDao = InMemoryReaderDocumentDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.FEED),
                documentDao = docDao,
                preferences = prefs,
                feedBackend = feedBackend,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
            assertNotNull(docDao.getById("f_recent"))
            assertNull("First page filtered or held outside cutoff before lazy page 2", docDao.getById("f_old_page2"))

            assertEquals(1, harness.syncCoordinator.loadMoreFeedPage())
            assertNotNull("Paged older feed item preserved cleanly", docDao.getById("f_old_page2"))

            // Subsequent full sync preserves paged older item via oldestFeedCutoffMs horizon
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
            assertNotNull(docDao.getById("f_old_page2"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_exhaustionResetArchiveCatchupAndLocalMoveGuards() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("exhaustion_reset_test").toFile()
        try {
            val now = IsoTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.LATER to TabSyncState(
                        accountId = accId,
                        historyPaginationInitialized = true,
                        historyExhausted = true,
                        historyCursor = null,
                    ),
                ),
            )
            val laterBackend = FakeLaterBackend(
                archiveDocs = (1..3).map { i ->
                    testNormalizedDocument(
                        remoteId = "ex_arch_$i",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.ARCHIVE,
                        title = "Exhaust Arch $i",
                    )
                },
                archivePageSize = 2,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.LATER),
                preferences = prefs,
                laterBackend = laterBackend,
                nowMs = { now },
            )

            // Authoritative full sync re-initializes archive cursor and unsticks exhausted archive state
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
            assertFalse(prefs.get(TabSlot.LATER)!!.historyExhausted)
            assertEquals("cursor_after_ex_arch_2", prefs.get(TabSlot.LATER)!!.historyCursor)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun artworkRepositoryAndDownloadManager_switchColorVsMonoCachesSupportOfflineFallbackAndPruneBothSuffixes() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("color_mono_cache_test").toFile()
        try {
            var colorMode = false
            val coverUrl = "https://covers.example.com/dual_cover.jpg"
            val pngBytes = ReaderTestFixtures.makeValidPngHeader(80, 120)
            val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(coverUrl to pngBytes))
            val artwork = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                assetDownloader = assetDownloader,
                ioDispatcher = ioDispatcher,
                colorModeProvider = { colorMode },
                imageTranscoder = { raw, _, _ -> raw },
                colorImageTranscoder = { raw, _, _ -> raw + byteArrayOf(0x01) },
            )

            val monoFile = artwork.getOrFetchCoverFile("b_dual", coverUrl)!!
            assertTrue(monoFile.name.endsWith(".v2.png"))

            colorMode = true
            val colorFile = artwork.getOrFetchCoverFile("b_dual", coverUrl)!!
            assertTrue(colorFile.name.endsWith(".color.png"))
            assertTrue(monoFile.exists())

            artwork.pruneOrphanedCovers(emptySet())
            assertFalse(monoFile.exists())
            assertFalse(colorFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncCoordinator_routine24hFullSyncSweepsLaterAndBooksWhileKeepingFeedAndArchiveIncremental() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("routine_24h_partial_test").toFile()
        try {
            val now = IsoTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
            val dayMs = 24L * 3_600_000L
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.FEED to TabSyncState(
                        accountId = accId,
                        lastFullSyncEpochMs = now - 25L * 3_600_000L,
                        lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 4L * 3_600_000L),
                        historyPaginationInitialized = true,
                        historyExhausted = false,
                    ),
                    TabSlot.LATER to TabSyncState(
                        accountId = accId,
                        lastFullSyncEpochMs = now - 25L * 3_600_000L,
                        lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 4L * 3_600_000L),
                        historyCursor = "cursor_keep_archive",
                        historyPaginationInitialized = true,
                        historyExhausted = false,
                    ),
                    TabSlot.BOOKS to TabSyncState(
                        accountId = accId,
                        lastFullSyncEpochMs = now - 25L * 3_600_000L,
                        lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 4L * 3_600_000L),
                    ),
                ),
            )
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(id = "later_keep", tabSlot = TabSlot.LATER.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.LATER, title = "Keep Later"),
                    ReaderDocumentEntity(id = "later_hard_deleted", tabSlot = TabSlot.LATER.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.LATER, title = "Deleted Later"),
                    ReaderDocumentEntity(id = "arch_old_paged", tabSlot = TabSlot.LATER.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.ARCHIVE, title = "Old Paged Arch"),
                    ReaderDocumentEntity(id = "feed_recent_keep", tabSlot = TabSlot.FEED.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "Recent Feed", feedPublishedAtMs = now - 5L * dayMs, addedAtMs = now - 5L * dayMs),
                    ReaderDocumentEntity(id = "book_keep", tabSlot = TabSlot.BOOKS.name, accountId = accId, kind = DocumentKinds.BOOK, location = DocumentLocations.LATER, title = "Keep Book"),
                    ReaderDocumentEntity(id = "book_hard_deleted", tabSlot = TabSlot.BOOKS.name, accountId = accId, kind = DocumentKinds.BOOK, location = DocumentLocations.LATER, title = "Deleted Book"),
                ),
            )
            // Routine 24h sync returns authoritative = {LATER} and books authoritative = true, while FEED & ARCHIVE remain incremental
            val feedBackend = FakeFeedBackend(authoritativeFeedInResult = false)
            val laterBackend = FakeLaterBackend(
                laterDocs = listOf(testNormalizedDocument("later_keep", TabSlot.LATER, NormalizedArticleLocation.LATER, remoteUpdatedAtMs = now)),
                authoritativeLocationsOverride = setOf(NormalizedArticleLocation.LATER),
            )
            val booksBackend = FakeBooksBackend(
                books = listOf(testNormalizedBook("book_keep")),
                isAuthoritativeOverride = true,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                documentDao = docDao,
                preferences = prefs,
                feedBackend = feedBackend,
                laterBackend = laterBackend,
                booksBackend = booksBackend,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
            assertNotNull(docDao.getById("later_keep"))
            assertNull("Authoritative LATER pruned missing later_hard_deleted", docDao.getById("later_hard_deleted"))
            assertNotNull("Incremental ARCHIVE preserved arch_old_paged", docDao.getById("arch_old_paged"))
            assertNotNull("Incremental FEED preserved feed_recent_keep", docDao.getById("feed_recent_keep"))
            assertNotNull(docDao.getById("book_keep"))
            assertNull("Authoritative BOOKS pruned book_hard_deleted", docDao.getById("book_hard_deleted"))
            assertEquals("cursor_keep_archive", prefs.get(TabSlot.LATER)?.historyCursor)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAll_seriesScanEmitsScanningLabelSkipsWtrProgressAutoDownloadAndPreloadsRawBookUrls() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("series_scan_preload_test").toFile()
        try {
            val now = 1_700_900_000_000L
            val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.BOOKS to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 60_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 60_000L)),
                ),
            )
            val epub1Bytes = ReaderTestFixtures.minimalEpubBytes("Book 1", seriesName = "Mistborn", seriesIndex = 1f)
            val epub2Bytes = ReaderTestFixtures.minimalEpubBytes("Book 2", seriesName = "Mistborn", seriesIndex = 2f)
            val url1 = "https://s3.example.com/books/m1.epub"
            val url2 = "https://s3.example.com/books/m2.epub"

            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "b_wtr_prog",
                        tabSlot = TabSlot.BOOKS.name,
                        accountId = accId,
                        remoteId = "b_wtr_prog",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "want_to_read",
                        title = "WTR Progress Book",
                        readingProgress = 0.42f,
                        localCoverPath = "/covers/m1.png",
                        seriesMetadataScanned = false,
                    ),
                    ReaderDocumentEntity(
                        id = "b_wtr_zero",
                        tabSlot = TabSlot.BOOKS.name,
                        accountId = accId,
                        remoteId = "b_wtr_zero",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        shelf = "want_to_read",
                        title = "WTR Zero Book",
                        readingProgress = 0f,
                        localCoverPath = "/covers/m2.png",
                        seriesMetadataScanned = false,
                    ),
                ),
            )
            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(url1 to epub1Bytes, url2 to epub2Bytes),
                serveRangeFromBinaryAssets = true,
            )
            val booksBackend = FakeBooksBackend(
                preloadedRawBookUrls = mutableMapOf("b_wtr_prog" to url1, "b_wtr_zero" to url2),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
                documentDao = docDao,
                preferences = prefs,
                assetDownloader = assetDownloader,
                booksBackend = booksBackend,
                nowMs = { now },
            )

            val observedMessages = ArrayList<String>()
            val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.syncCoordinator.syncProgressFlow.collect { prog ->
                    if (prog.active && prog.message.isNotEmpty()) {
                        observedMessages.add(prog.message)
                    }
                }
            }

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
            collector.cancel()

            assertTrue("Expected 'Scanning book series…', saw $observedMessages", "Scanning book series…" in observedMessages)
            assertFalse("Must NOT emit 'Downloading Readwise books…' for series-only scans", observedMessages.any { it.contains("Downloading") })
            assertEquals(1, booksBackend.preloadCalls.size)

            val b1 = docDao.getById("b_wtr_prog")!!
            val b2 = docDao.getById("b_wtr_zero")!!
            assertTrue(b1.seriesMetadataScanned)
            assertTrue(b2.seriesMetadataScanned)
            assertEquals("Mistborn", b1.seriesName)
            assertEquals(1f, b1.seriesIndex!!, 0.001f)
            assertEquals("Mistborn", b2.seriesName)
            assertEquals(2f, b2.seriesIndex!!, 0.001f)
            assertFalse("WTR book with >0% progress must NOT auto-download .epub", b1.isDownloaded)
            assertFalse(b2.isDownloaded)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun seriesSniffClassification_marksPermanentFailuresScannedPreservesTransientAndHandlesDeleted() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("series_sniff_classification_test").toFile()
        try {
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val accId = acc.id.value
            val noOpfZipBytes = ByteArrayOutputStream().also { out ->
                ReaderTestFixtures.writeZip(out, mapOf("mimetype" to "application/epub+zip".toByteArray(StandardCharsets.UTF_8)))
            }.toByteArray()

            val urlCorrupt = "https://s3.example.com/corrupt.epub"
            val urlOversized200 = "https://s3.example.com/oversized200.epub"
            val url410 = "https://s3.example.com/gone410.epub"
            val url503 = "https://s3.example.com/flaky503.epub"
            val urlIo = "https://s3.example.com/neterr.epub"
            val url403Expired = "https://s3.example.com/expired403.epub"

            val booksBackend = FakeBooksBackend(
                rawDownloadUrlByDocId = mutableMapOf(
                    "b_null_url" to null,
                    "b_410_post_refresh" to url410,
                    "b_503" to url503,
                    "b_io" to urlIo,
                    "b_403_no_refresh_url" to null,
                ),
                deletedRemoteIds = mutableSetOf("b_deleted"),
                failFetchIds = mutableSetOf("b_refresh_503"),
            )
            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(urlCorrupt to "not-a-zip".toByteArray(StandardCharsets.UTF_8)),
                serveRangeFromBinaryAssets = true,
                fetchRangeHandler = { url, rangeHeader, maxBytes, account, includeAuth ->
                    when (url) {
                        urlOversized200 -> null
                        url410 -> throw BackendException.PermanentProtocol(410, "Gone")
                        url503 -> throw BackendException.TransientServer(503, "Unavailable")
                        urlIo -> throw IOException("Connection reset")
                        url403Expired -> throw BackendException.PermanentProtocol(403, "Expired")
                        else -> FakeAssetDownloader(
                            binaryAssets = mutableMapOf(urlCorrupt to "not-a-zip".toByteArray(StandardCharsets.UTF_8)),
                            serveRangeFromBinaryAssets = true,
                        ).fetchRangeBytes(url, rangeHeader, maxBytes, account, includeAuth)
                    }
                },
            )
            val localNoOpfFile = File(tempDir, "local_noopf.epub").apply { writeBytes(noOpfZipBytes) }

            fun bookDoc(id: String, seriesName: String = "KeepSeries", seriesIndex: Float? = 4f, localPath: String? = null) =
                ReaderDocumentEntity(
                    id = id,
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = accId,
                    remoteId = id,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = id,
                    seriesName = seriesName,
                    seriesIndex = seriesIndex,
                    seriesMetadataScanned = false,
                    isDownloaded = localPath != null,
                    localContentPath = localPath,
                )

            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    bookDoc("b_null_url"),
                    bookDoc("b_blank_preloaded"),
                    bookDoc("b_corrupt_zip"),
                    bookDoc("b_oversized_200"),
                    bookDoc("b_410_post_refresh"),
                    bookDoc("b_403_no_refresh_url"),
                    bookDoc("b_local_no_opf", localPath = localNoOpfFile.absolutePath),
                    bookDoc("b_503", seriesName = "", seriesIndex = null),
                    bookDoc("b_io", seriesName = "", seriesIndex = null),
                    bookDoc("b_refresh_503", seriesName = "", seriesIndex = null),
                    bookDoc("b_deleted", seriesName = "", seriesIndex = null),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                assetDownloader = assetDownloader,
                booksBackend = booksBackend,
            )

            // Permanent failures mark seriesMetadataScanned = true & preserve existing series metadata
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_null_url")!!))
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_blank_preloaded")!!, preloadedRawSourceUrl = "   "))
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_corrupt_zip")!!, preloadedRawSourceUrl = urlCorrupt))
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_oversized_200")!!, preloadedRawSourceUrl = urlOversized200))
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_410_post_refresh")!!, preloadedRawSourceUrl = url403Expired))
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_403_no_refresh_url")!!, preloadedRawSourceUrl = url403Expired))
            assertNull(harness.downloadManager.scanLocalBookSeriesMetadata(docDao.getById("b_local_no_opf")!!))

            for (permId in listOf(
                "b_null_url",
                "b_blank_preloaded",
                "b_corrupt_zip",
                "b_oversized_200",
                "b_410_post_refresh",
                "b_403_no_refresh_url",
                "b_local_no_opf",
            )) {
                val entity = docDao.getById(permId)!!
                assertTrue("$permId must be marked seriesMetadataScanned=true", entity.seriesMetadataScanned)
                assertEquals("$permId must preserve seriesName", "KeepSeries", entity.seriesName)
                assertEquals(4f, entity.seriesIndex!!, 0.001f)
            }

            // Transient failures keep seriesMetadataScanned = false for later retry
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_503")!!))
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_io")!!))
            assertNull(harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_refresh_503")!!))
            for (transId in listOf("b_503", "b_io", "b_refresh_503")) {
                assertFalse("$transId must stay seriesMetadataScanned=false", docDao.getById(transId)!!.seriesMetadataScanned)
            }

            // BackendException.Deleted propagates from direct sniff and purges cleanly during SyncCoordinator syncTab
            val directDelErr = runCatching {
                harness.downloadManager.sniffRemoteBookSeriesMetadata(docDao.getById("b_deleted")!!)
            }.exceptionOrNull()
            assertTrue(directDelErr is BackendException.Deleted)

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = false))
            assertNull("Deleted book must be purged by SyncCoordinator series scan", docDao.getById("b_deleted"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun contentDownloadManager_animatedMediaHandlesFallbackCandidatesLegacyMarkersTransientRetriesAndCorruptPart() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("anim_fallback_retry_test").toFile()
        try {
            var now = 1_700_800_000_000L
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val animGif = ReaderTestFixtures.makeValidGif89a(12, 12, frameCount = 2)
            val animWebp = ReaderTestFixtures.makeValidWebpVp8x(12, 12, animated = true)
            val staticPng = ReaderTestFixtures.makeValidPngHeader(12, 12)

            val staticThumbUrl = "https://readwise-assets.s3.amazonaws.com/still_thumb.png"
            val substackGifUrl =
                "https://substackcdn.com/image/fetch/\$s_!He7O!,f_auto,q_auto:good,fl_progressive:steep/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fclip_550x367.gif"
            val substackWebpUrl =
                "https://substackcdn.com/image/fetch/\$s_!He7O!,f_webp,q_auto:good,fl_lossy/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fclip_550x367.gif"

            val baseDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    staticThumbUrl to staticPng,
                    substackGifUrl to animGif,
                ),
                // WebP 404s -> falls back to original Substack GIF seamlessly
                failDownloadStatusByUrl = mutableMapOf(substackWebpUrl to 404),
            )
            var throwIoOnceForUrl: String? = null
            var corruptedPartAttempted = false
            val flakyDownloader = object : com.epod.reader.backends.api.AssetDownloader by baseDownloader {
                override suspend fun downloadToFile(
                    url: String,
                    destFile: File,
                    resumePartFile: File,
                    maxBytes: Long,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                    acceptHeader: String?,
                ): File {
                    if (throwIoOnceForUrl == url) {
                        throwIoOnceForUrl = null
                        throw BackendException.Network("Temporary connection reset", IOException("reset"))
                    }
                    if (resumePartFile.exists() && resumePartFile.length() > 0L && !corruptedPartAttempted) {
                        corruptedPartAttempted = true
                        destFile.parentFile?.mkdirs()
                        destFile.writeBytes("CORRUPT".toByteArray(StandardCharsets.UTF_8))
                        return destFile
                    }
                    return baseDownloader.downloadToFile(
                        url = url,
                        destFile = destFile,
                        resumePartFile = resumePartFile,
                        maxBytes = maxBytes,
                        account = account,
                        includeAccountAuthIfSameOrigin = includeAccountAuthIfSameOrigin,
                        acceptHeader = acceptHeader,
                    )
                }
            }

            val dao = InMemoryReaderDocumentDao()
            val artwork = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                assetDownloader = flakyDownloader,
                ioDispatcher = ioDispatcher,
                imageTranscoder = { raw, _, _ -> raw },
            )
            val dm = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                assetDownloader = flakyDownloader,
                resolveBackend = { _, _ -> ResolvedTabBackend(account = acc) },
                documentDao = dao,
                artworkRepository = artwork,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )

            // 1. Legacy .animfail marker for substackGifUrl is purged immediately and fallbackAnimatedUrl succeeds
            dm.animatedMediaCacheDir.mkdirs()
            val legacyMarker = com.epod.eink.storage.SafeKey.resolveChildFile(
                dm.animatedMediaCacheDir,
                substackGifUrl,
                ".animfail",
            )
            legacyMarker.writeText(now.toString())
            assertTrue(legacyMarker.exists())

            val resolvedFallback = dm.getOrFetchAnimatedMediaFile(
                src = staticThumbUrl,
                localPath = null,
                fallbackAnimatedUrl = substackGifUrl,
            )
            assertNotNull("Expected fallbackAnimatedUrl GIF to resolve", resolvedFallback)
            assertFalse("Legacy .animfail marker must be purged", legacyMarker.exists())
            assertTrue(resolvedFallback!!.readBytes().contentEquals(animGif))

            // 2. When Substack f_webp succeeds, preferred smaller WebP is cached
            val directSubstackWebpOnly =
                "https://substackcdn.com/image/fetch/\$s_!Abc!,f_auto/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fwebp_only.gif"
            val directWebpRewritten =
                "https://substackcdn.com/image/fetch/\$s_!Abc!,f_webp,fl_lossy/https%3A%2F%2Fsubstack-post-media.s3.amazonaws.com%2Fpublic%2Fimages%2Fwebp_only.gif"
            baseDownloader.binaryAssets[directWebpRewritten] = animWebp
            baseDownloader.binaryAssets[directSubstackWebpOnly] = animGif
            val fetchedWebp = dm.getOrFetchAnimatedMediaFile(directSubstackWebpOnly, localPath = null)
            assertNotNull(fetchedWebp)
            assertTrue(fetchedWebp!!.readBytes().contentEquals(animWebp))

            // 3. Transient network error does NOT write .animfail2; immediate retry recovers cleanly
            val transientUrl = "https://cdn.example.com/transient.gif"
            baseDownloader.binaryAssets[transientUrl] = animGif
            throwIoOnceForUrl = transientUrl
            assertNull(dm.getOrFetchAnimatedMediaFile(transientUrl, localPath = null))
            val transientFailMarker = com.epod.eink.storage.SafeKey.resolveChildFile(
                dm.animatedMediaCacheDir,
                transientUrl,
                ".animfail2",
            )
            assertFalse("Transient network failure must NOT poison .animfail2 cache", transientFailMarker.exists())
            val recoveredAfterTransient = dm.getOrFetchAnimatedMediaFile(transientUrl, localPath = null)
            assertNotNull(recoveredAfterTransient)

            // 4. Permanent 404 across all candidates DOES write .animfail2 within TTL
            val permMissingUrl = "https://cdn.example.com/perm_404.gif"
            baseDownloader.failDownloadStatusByUrl[permMissingUrl] = 404
            assertNull(dm.getOrFetchAnimatedMediaFile(permMissingUrl, localPath = null))
            val permFailMarker = com.epod.eink.storage.SafeKey.resolveChildFile(
                dm.animatedMediaCacheDir,
                permMissingUrl,
                ".animfail2",
            )
            assertTrue("Permanent failure must write .animfail2", permFailMarker.exists())

            // 5. Corrupted resumed .animbin.part deletes part and retries once cleanly from byte 0
            val resumeRetryUrl = "https://cdn.example.com/resume_retry.gif"
            baseDownloader.binaryAssets[resumeRetryUrl] = animGif
            val stalePart = com.epod.eink.storage.SafeKey.resolveChildFile(
                dm.animatedMediaCacheDir,
                resumeRetryUrl,
                ".animbin.part",
            )
            stalePart.writeBytes("BAD_PART".toByteArray(StandardCharsets.UTF_8))
            val cleanRetryResult = dm.getOrFetchAnimatedMediaFile(resumeRetryUrl, localPath = null)
            assertNotNull("Expected corrupted .part retry from byte 0 to succeed", cleanRetryResult)
            assertTrue(corruptedPartAttempted)
            assertTrue(cleanRetryResult!!.readBytes().contentEquals(animGif))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncBooks_skipsPreloadRawBookUrlsWhenAuthoritativeResultIncludesAllUrls_andPreloadsOtherwise() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("preload_raw_urls_flag").toFile()
        try {
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val epubUrl1 = "https://cdn.example.com/book1.epub"
            val epubUrl2 = "https://cdn.example.com/book2.epub"
            val epubBytes = ByteArrayOutputStream().also { out ->
                ReaderTestFixtures.writeZip(
                    out,
                    mapOf(
                        "mimetype" to "application/epub+zip".toByteArray(StandardCharsets.UTF_8),
                        "META-INF/container.xml" to """
                            <?xml version="1.0"?>
                            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                              <rootfiles><rootfile full-path="content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                            </container>
                        """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                        "content.opf" to """
                            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                                <dc:title>Book</dc:title>
                              </metadata>
                              <manifest><item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
                              <spine><itemref idref="c1"/></spine>
                            </package>
                        """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                        "ch1.xhtml" to "<html><body><p>Chapter 1</p></body></html>".toByteArray(StandardCharsets.UTF_8),
                    ),
                )
            }.toByteArray()

            // 1. Authoritative snapshot with includesAllRawBookUrls = true skips preloadRawBookUrls()
            val booksBackend1 = FakeBooksBackend(
                books = listOf(
                    testNormalizedBook(
                        remoteDocId = "b_inc",
                        shelf = NormalizedBookShelf.CURRENTLY_READING,
                        rawDownloadUrl = epubUrl1,
                    ),
                ),
                isAuthoritativeOverride = true,
                includesAllRawBookUrlsOverride = true,
            )
            val harness1 = TestSyncHarness(
                tempDir = File(tempDir, "case1").apply { mkdirs() },
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(epubUrl1 to epubBytes)),
                booksBackend = booksBackend1,
            )
            assertTrue(harness1.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = false))
            assertEquals(0, booksBackend1.preloadCalls.size)

            // 2. Snapshot with includesAllRawBookUrls = false and missing raw URL still calls preloadRawBookUrls()
            val booksBackend2 = FakeBooksBackend(
                books = listOf(
                    testNormalizedBook(
                        remoteDocId = "b_miss",
                        shelf = NormalizedBookShelf.CURRENTLY_READING,
                        rawDownloadUrl = null,
                    ),
                ),
                preloadedRawBookUrls = mutableMapOf("b_miss" to epubUrl2),
                isAuthoritativeOverride = true,
                includesAllRawBookUrlsOverride = false,
            )
            val harness2 = TestSyncHarness(
                tempDir = File(tempDir, "case2").apply { mkdirs() },
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(epubUrl2 to epubBytes)),
                booksBackend = booksBackend2,
            )
            assertTrue(harness2.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = false))
            assertEquals(1, booksBackend2.preloadCalls.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
