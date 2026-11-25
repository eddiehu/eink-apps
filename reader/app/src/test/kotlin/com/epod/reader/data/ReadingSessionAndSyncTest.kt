package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.engine.DocBlock
import com.epod.reader.testutil.FakeBooksMcpApi
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.FakeReaderApi
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryAuthStore
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TestSyncHarness
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingSessionAndSyncTest {

    @Test
    fun readingSessionTracker_enforces60sMinimum3mIdleCapScreenPauseAnd10mSplit() {
        var clockMs = 1_700_000_000_000L
        val emitted = ArrayList<CompletedBookSession>()
        val tracker = ReadingSessionTracker(
            nowMs = { clockMs },
            onSessionCompleted = { emitted.add(it) },
        )

        // 1. Short <60s session is discarded
        tracker.onBookOpened("doc_b1", "rw_b1", initialProgress = 0.10f, pageCount = 200)
        clockMs += 45_000L
        tracker.onPageTurn(0.12f)
        assertNull(tracker.closeSession())
        assertTrue(emitted.isEmpty())

        // 2. Active session with 5m idle interval (capped to 3m = 180s) + screen lock pause
        tracker.onBookOpened("doc_b1", "rw_b1", initialProgress = 0.20f, pageCount = 200)
        clockMs += 300_000L // 5 minutes without page turn -> capped at 180s
        tracker.onPageTurn(0.25f)
        clockMs += 30_000L // +30s -> 210s total
        tracker.onScreenInteractive(false) // Lock screen
        clockMs += 240_000L // 4 minutes locked (<10m gap -> zero time added, session preserved)
        assertNull(tracker.onScreenInteractive(true))
        clockMs += 20_000L // +20s -> 230s total
        tracker.onPageTurn(0.28f)

        // 3. Unlocked >10m gap (15m) finalizes prior session (230s + 180s cap = 410s) and starts fresh!
        clockMs += 15 * 60_000L
        val splitSession = tracker.onPageTurn(0.30f)
        assertNotNull(splitSession)
        assertEquals(410, splitSession!!.durationSeconds)
        assertEquals(0.20f, splitSession.startProgress, 0.001f)
        assertEquals(0.28f, splitSession.endProgress, 0.001f)
        assertEquals(1, emitted.size)

        // New rolled-over session: read 70s and close
        clockMs += 70_000L
        val secondSession = tracker.closeSession()
        assertNotNull(secondSession)
        assertEquals(70, secondSession!!.durationSeconds)
        assertEquals(0.28f, secondSession.startProgress, 0.001f)
        assertEquals(0.30f, secondSession.endProgress, 0.001f)
        assertEquals(2, emitted.size)

        // 4. Screen lock >10m splits prior session cleanly on unlock
        tracker.onBookOpened("doc_b2", "rw_b2", initialProgress = 0.0f, pageCount = 100)
        clockMs += 90_000L
        tracker.onPageTurn(0.10f)
        tracker.onScreenInteractive(false)
        clockMs += 11 * 60_000L // >10m locked gap
        val splitAfterLock = tracker.onScreenInteractive(true)
        assertNotNull(splitAfterLock)
        assertEquals(90, splitAfterLock!!.durationSeconds)
        assertEquals("doc_b2", tracker.activeDocId)

        // 5. Book-to-book switch emits prior book session when >=60s
        clockMs += 75_000L
        tracker.onPageTurn(0.20f)
        val switchedOut = tracker.onBookOpened("doc_b3", "rw_b3", initialProgress = 0.0f, pageCount = 150)
        assertNotNull(switchedOut)
        assertEquals("doc_b2", switchedOut!!.docId)
        assertEquals(75, switchedOut.durationSeconds)
        assertEquals("doc_b3", tracker.activeDocId)

        // 6. Articles never start book sessions
        tracker.onArticleOpened()
        assertNull(tracker.activeDocId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_reconcilesBooksAutoDownloadsDeduplicatesOutboxAndPrunesOnFinish() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_test").toFile()
        try {
            var now = 1_700_000_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true, postSessionsToFeed = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val sampleEpubBytes = ReaderTestFixtures.minimalEpubBytes(
                title = "Book Started",
                chapters = listOf("Ch 1" to "<html><body><h1>Ch 1</h1><p>Body text.</p></body></html>"),
                includeNav = false,
                coverBytes = ReaderTestFixtures.makeValidPngHeader(240, 360),
            )
            val inlinePngBytes = ReaderTestFixtures.makeValidPngHeader(200, 120)

            val fakeReaderApi = FakeReaderApi(
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "art_later_1",
                        title = "Offline First Design",
                        siteName = "LocalFirst.dev",
                        category = "article",
                        location = "later",
                        wordCount = 880,
                        readingProgress = 0.25f,
                        htmlContent = "<p>Read me offline</p><img src=\"https://cdn.example.com/fig.png\"/>",
                        savedAt = "2026-11-18T08:00:00Z",
                        updatedAt = "2026-11-18T09:00:00Z",
                    ),
                ),
                archiveDocs = listOf(
                    ReaderApiDocument(
                        id = "art_arch_1",
                        title = "Old Archived Essay",
                        category = "article",
                        location = "archive",
                        readingProgress = 1.0f,
                        savedAt = "2026-11-10T08:00:00Z",
                        updatedAt = "2026-11-10T09:00:00Z",
                    ),
                ),
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "epub_started",
                        title = "Book Started",
                        author = "Jane Roe",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.40f,
                        rawSourceUrl = "https://s3.example.com/epub_started.epub",
                        savedAt = "2026-11-15T08:00:00Z",
                        updatedAt = "2026-11-18T10:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "epub_unstarted",
                        title = "Book Unstarted",
                        author = "John Doe",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.0f,
                        rawSourceUrl = "https://s3.example.com/epub_unstarted.epub",
                        savedAt = "2026-11-17T08:00:00Z",
                        updatedAt = "2026-11-17T08:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "epub_finished_remote",
                        title = "Already Finished",
                        author = "Author X",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.9f,
                        rawSourceUrl = "https://s3.example.com/done.epub",
                        savedAt = "2026-11-01T08:00:00Z",
                        updatedAt = "2026-11-16T08:00:00Z",
                    ),
                ),
                binaryAssets = mutableMapOf(
                    "https://cdn.example.com/fig.png" to inlinePngBytes,
                    "https://s3.example.com/epub_started.epub" to sampleEpubBytes,
                    "https://s3.example.com/epub_unstarted.epub" to sampleEpubBytes,
                ),
            )

            val fakeMcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "rw_book_101",
                        title = "Book Started",
                        author = "Jane Roe",
                        shelf = "currently_reading",
                        pageCount = 300,
                        readerDocId = "epub_started",
                        updatedAt = "2026-11-18T10:00:00Z",
                    ),
                    ReadwiseBook(
                        id = "rw_book_done",
                        title = "Already Finished",
                        author = "Author X",
                        shelf = "finished",
                        readerDocId = "epub_finished_remote",
                    ),
                    ReadwiseBook(
                        id = "rw_catalog_only",
                        title = "Physical Paperback Without EPUB",
                        author = "No Epub",
                        shelf = "currently_reading",
                    ),
                ),
            )

            val sessionTracker = ReadingSessionTracker(nowMs = { now })
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = fakeReaderApi,
                mcpApi = fakeMcp,
                nowMs = { now },
                sessionTracker = sessionTracker,
            )
            val downloadManager = harness.downloadManager
            val coordinator = harness.syncCoordinator

            assertTrue(coordinator.syncAll())

            // Verify Later articles auto-downloaded (including inline image with includeAuth=false!), Archive stays uncached
            assertEquals(false, fakeReaderApi.lastFetchIncludeAuthByUrl["https://cdn.example.com/fig.png"])
            val laterArticles = docDao.observeArticles(DocumentLocations.LATER).first()
            assertEquals(1, laterArticles.size)
            assertTrue(laterArticles[0].isDownloaded)
            val parsedArticle = downloadManager.loadParsedDocument(laterArticles[0])
            val cachedInlineImg = parsedArticle.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
            assertNotNull(cachedInlineImg.localPath)
            assertTrue(File(cachedInlineImg.localPath!!).exists())

            val archiveArticles = docDao.observeArticles(DocumentLocations.ARCHIVE).first()
            assertEquals(1, archiveArticles.size)
            assertFalse(archiveArticles[0].isDownloaded)

            // Verify Books: includes finished EPUBs at 100%, excludes catalog-only book; auto-downloads started EPUB only!
            val books = docDao.observeBooks().first()
            assertEquals(listOf("epub_started", "epub_unstarted", "epub_finished_remote"), books.map { it.id })
            val startedBook = books.first { it.id == "epub_started" }
            val unstartedBook = books.first { it.id == "epub_unstarted" }
            val finishedRemoteBook = books.first { it.id == "epub_finished_remote" }
            assertTrue("Started book must auto-download", startedBook.isDownloaded)
            assertNotNull("Embedded cover extracted as fallback", startedBook.localCoverPath)
            assertFalse("Unstarted 0% book must wait for tap", unstartedBook.isDownloaded)
            assertTrue(finishedRemoteBook.isFinishedBook)
            assertEquals(1f, finishedRemoteBook.readingProgress, 0.001f)
            assertEquals(1f, finishedRemoteBook.bookListProgress, 0.001f)
            assertFalse("Finished book EPUB must not auto-download", finishedRemoteBook.isDownloaded)

            // Offline progress updates deduplicate in outbox and beat older remote progress until synced
            network.setState(isConnected = false)
            now += 10_000L
            coordinator.recordReadingProgress("art_later_1", 0.55f)
            now += 10_000L
            coordinator.recordReadingProgress("art_later_1", 0.72f)
            assertEquals(1, outboxDao.getAllOrdered().size)

            // Reconnect & sync: flushes single deduplicated PATCH 0.72f!
            network.setState(isConnected = true, isUnmeteredWifi = true)
            fakeReaderApi.updates.clear()
            assertTrue(coordinator.syncAll())
            assertEquals(1, fakeReaderApi.updates.size)
            assertEquals("art_later_1", fakeReaderApi.updates[0].first)
            assertEquals(0.72f, fakeReaderApi.updates[0].second!!, 0.001f)

            // Silent Last-Write-Wins: newer remote updated_at updates local progress when outbox is clean
            fakeReaderApi.laterDocs = listOf(
                fakeReaderApi.laterDocs[0].copy(
                    readingProgress = 0.88f,
                    updatedAt = "2026-11-19T12:00:00Z",
                ),
            )
            assertTrue(coordinator.syncAll())
            assertEquals(0.88f, docDao.getById("art_later_1")!!.readingProgress, 0.001f)

            // Open unstarted book on tap -> downloads EPUB -> read 90s -> markBookFinished!
            val downloadedUnstarted = coordinator.downloadDocumentNow("epub_unstarted")
            assertNotNull(downloadedUnstarted)
            assertTrue(downloadedUnstarted!!.isDownloaded)
            val unstartedEpubFile = File(downloadedUnstarted.localContentPath!!)
            assertTrue(unstartedEpubFile.exists())

            sessionTracker.onBookOpened("epub_unstarted", readwiseBookId = null, initialProgress = 0f, pageCount = 180)
            now += 90_000L
            sessionTracker.onPageTurn(0.15f)
            coordinator.markBookFinished("epub_unstarted")

            // Verify EPUB pruned immediately, book stays in Books list at 100% with cover preserved, lazy createBook + session + finish flushed!
            assertFalse("Finished EPUB must be pruned from disk immediately", unstartedEpubFile.exists())
            assertEquals(
                listOf("epub_started", "epub_unstarted", "epub_finished_remote"),
                docDao.observeBooks().first().map { it.id },
            )
            val finishedUnstarted = docDao.getById("epub_unstarted")!!
            assertTrue(finishedUnstarted.isFinishedBook)
            assertEquals(1f, finishedUnstarted.readingProgress, 0.001f)
            assertEquals(1f, finishedUnstarted.bookListProgress, 0.001f)
            assertNotNull("Cover must be preserved on book finish", finishedUnstarted.localCoverPath)
            assertTrue("Cover file on disk must remain after finish", File(finishedUnstarted.localCoverPath!!).exists())
            assertEquals(1, fakeMcp.createdBooks.size)
            assertEquals("Book Unstarted", fakeMcp.createdBooks[0].title)
            assertEquals(1, fakeMcp.recordedSessions.size)
            assertEquals(90, fakeMcp.recordedSessions[0].durationSeconds)
            assertTrue(fakeMcp.recordedSessions[0].postToFeed)
            assertTrue(fakeMcp.updatedShelves.any { it.second == "finished" })
            assertTrue(
                "Finishing an ebook must not overwrite manual_total_pages",
                fakeMcp.updatedPageCounts.all { it.second == null },
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_handlesIncrementalSyncTransientMcpRetryUpstreamPruningAndConcurrentSignOut() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_hardening_test").toFile()
        try {
            var now = 1_750_000_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val epubBytes = ReaderTestFixtures.minimalEpubBytes(
                title = "Active Book",
                chapters = listOf("Ch 1" to "<html><body><p>Body</p><img src=\"fig.png\"/></body></html>"),
                includeNav = false,
                extraAssets = mapOf(
                    "fig.png" to ("image/png" to ReaderTestFixtures.makeValidPngHeader(120, 120)),
                ),
            )

            val api = FakeReaderApi(
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "art_to_archive",
                        title = "Will Archive Upstream",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Cached later body</p>",
                        savedAt = "2025-06-15T10:00:00Z",
                        updatedAt = "2025-06-15T10:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "art_move_feed",
                        title = "Will Move To Feed",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Moved to feed</p>",
                        savedAt = "2025-06-15T10:00:00Z",
                        updatedAt = "2025-06-15T10:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "art_move_new",
                        title = "Will Move To New",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Moved to new</p>",
                        savedAt = "2025-06-15T10:00:00Z",
                        updatedAt = "2025-06-15T10:00:00Z",
                    ),
                ),
                archiveDocs = listOf(
                    ReaderApiDocument(
                        id = "art_on_tap_arch",
                        title = "Already Archived On-Tap",
                        category = "article",
                        location = "archive",
                        htmlContent = "<p>Downloaded on tap</p>",
                        savedAt = "2025-06-10T10:00:00Z",
                        updatedAt = "2025-06-10T10:00:00Z",
                    ),
                ),
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "book_active",
                        title = "Active Book",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.2f,
                        rawSourceUrl = "https://s3.example.com/active.epub",
                        savedAt = "2025-06-12T10:00:00Z",
                        updatedAt = "2025-06-12T10:00:00Z",
                    ),
                ),
                binaryAssets = mutableMapOf("https://s3.example.com/active.epub" to epubBytes),
            )
            val mcp = FakeBooksMcpApi()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )
            val downloadManager = harness.downloadManager
            val coordinator = harness.syncCoordinator

            // 1. Initial full sync
            assertTrue(coordinator.syncAll())
            assertTrue(downloadManager.articleHtmlFile("art_to_archive").exists())
            assertTrue(downloadManager.bookEpubFile("book_active").exists())

            // Parse active book so epub_assets/<stem> exists, and download archived article on tap
            val activeBookEntity = docDao.getById("book_active")!!
            downloadManager.loadParsedDocument(activeBookEntity)
            val activeBookAssetsDir = File(downloadManager.epubAssetsCacheDir, "book_active")
            assertTrue(activeBookAssetsDir.exists() && activeBookAssetsDir.listFiles()!!.isNotEmpty())

            coordinator.downloadDocumentNow("art_on_tap_arch")
            assertTrue(downloadManager.articleHtmlFile("art_on_tap_arch").exists())

            // 2. clearUnpinnedCache preserves pinned book's epub_assets while pruning on-tap archived article
            coordinator.clearUnpinnedCache()
            assertTrue("Pinned book epub_assets must survive clearUnpinnedCache", activeBookAssetsDir.exists())
            assertFalse(downloadManager.articleHtmlFile("art_on_tap_arch").exists())

            // Re-download archived article on tap to verify incremental sync does NOT prune already-archived articles
            coordinator.downloadDocumentNow("art_on_tap_arch")
            assertTrue(downloadManager.articleHtmlFile("art_on_tap_arch").exists())

            // Local unqueued page-turn progress with newer lastReadAtMs must beat older remote updated_at
            now += 60_000L
            coordinator.recordReadingProgress("book_active", 0.65f, enqueueSync = false)

            // 3. Incremental delta sync: art_to_archive moves Later->Archive, art_move_feed moves to "feed", art_move_new moves to "new"
            api.listCalls.clear()
            api.laterDocs = emptyList()
            api.archiveDocs = listOf(
                ReaderApiDocument(
                    id = "art_to_archive",
                    title = "Will Archive Upstream",
                    category = "article",
                    location = "archive",
                    updatedAt = "2025-06-16T10:00:00Z",
                ),
                ReaderApiDocument(
                    id = "art_on_tap_arch",
                    title = "Already Archived On-Tap",
                    category = "article",
                    location = "archive",
                    updatedAt = "2025-06-10T10:00:00Z",
                ),
            )
            api.otherDocs = listOf(
                ReaderApiDocument(
                    id = "art_move_feed",
                    title = "Will Move To Feed",
                    category = "article",
                    location = "feed",
                    savedAt = "2025-06-15T10:00:00Z",
                    updatedAt = "2025-06-16T10:00:00Z",
                ),
                ReaderApiDocument(
                    id = "art_move_new",
                    title = "Will Move To New",
                    category = "article",
                    location = "new",
                    savedAt = "2025-06-15T10:00:00Z",
                    updatedAt = "2025-06-16T10:00:00Z",
                ),
            )

            now += 60_000L
            assertTrue(coordinator.syncAll())
            // Incremental sync makes single metadata-only updatedAfter Reader call (withHtmlContent == false)
            assertEquals(1, api.listCalls.size)
            assertNotNull(api.listCalls[0].updatedAfter)
            assertNull(api.listCalls[0].location)
            assertFalse("Incremental sync must set withHtmlContent = false", api.listCalls[0].withHtmlContent)

            // Newly archived Later->Archive article is pruned; already-archived on-tap article is preserved!
            assertFalse(downloadManager.articleHtmlFile("art_to_archive").exists())
            assertFalse(docDao.getById("art_to_archive")!!.isDownloaded)
            assertTrue(downloadManager.articleHtmlFile("art_on_tap_arch").exists())
            assertTrue(docDao.getById("art_on_tap_arch")!!.isDownloaded)
            // Article moved to "feed" within 90d is retained in FEED; article moved to "new" is removed and pruned!
            assertEquals(DocumentLocations.FEED, docDao.getById("art_move_feed")!!.location)
            assertNull(docDao.getById("art_move_new"))
            assertFalse(downloadManager.articleHtmlFile("art_move_new").exists())
            // Local progress 0.65f preserved over older remote 0.20f
            assertEquals(0.65f, docDao.getById("book_active")!!.readingProgress, 0.001f)

            // 4. Transient MCP error on SET_BOOK_STATUS increments attemptCount without calling createBook or dropping
            mcp.failListBooksException = com.epod.reader.api.ReadwiseApiException(502, "MCP Bad Gateway")
            coordinator.markBookFinished("book_active")
            val pendingFinish = outboxDao.getAllOrdered().single { it.mutationType == MutationTypes.SET_BOOK_STATUS }
            assertEquals(1, pendingFinish.attemptCount)
            assertTrue("Must not call createBook when listBooks failed transiently", mcp.createdBooks.isEmpty())

            mcp.failListBooksException = null
            assertTrue(coordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertEquals(1, mcp.createdBooks.size)

            // 5. Upstream book finish prunes cached EPUB, and moveArticleToLater updates location + outbox
            mcp.initialBooks.add(
                ReadwiseBook(
                    id = "rw_book_active_upstream",
                    title = "Active Book",
                    shelf = "finished",
                    readerDocId = "book_active",
                ),
            )
            val bookActiveEpub = downloadManager.bookEpubFile("book_active")
            bookActiveEpub.writeBytes(epubBytes)
            docDao.upsert(
                docDao.getById("book_active")!!.copy(
                    shelf = "currently_reading",
                    location = DocumentLocations.LATER,
                    isDownloaded = true,
                    localContentPath = bookActiveEpub.absolutePath,
                ),
            )
            assertTrue(bookActiveEpub.exists())

            // Re-sync: upstream finished book prunes .epub and keeps unchanged art_on_tap_arch in DB
            api.laterDocs = emptyList()
            api.otherDocs = emptyList()
            now += 60_000L
            assertTrue(coordinator.syncAll())
            assertFalse("Upstream finished book must prune .epub", downloadManager.bookEpubFile("book_active").exists())
            assertNotNull("Incremental sync must not delete unchanged rows", docDao.getById("art_on_tap_arch"))

            coordinator.moveArticleToLater("art_on_tap_arch")
            assertEquals(DocumentLocations.LATER, docDao.getById("art_on_tap_arch")!!.location)
            assertEquals("later", api.updatedLocations["art_on_tap_arch"])

            // 6. Concurrent archive-during-sync preserves local archive mutation
            api.laterDocs = listOf(
                ReaderApiDocument(
                    id = "art_concurrent",
                    title = "Concurrent Archive",
                    category = "article",
                    location = "later",
                    htmlContent = "<p>Concurrent</p>",
                    updatedAt = "2025-06-16T12:00:00Z",
                ),
            )
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "art_concurrent",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Concurrent Archive",
                ),
            )
            var archivedMidSync = false
            api.onListHook = { _, _, _ ->
                if (!archivedMidSync) {
                    archivedMidSync = true
                    coordinator.archiveArticle("art_concurrent")
                }
            }
            now += 60_000L
            assertTrue(coordinator.syncAll(forceFullSync = true))
            assertEquals(DocumentLocations.ARCHIVE, docDao.getById("art_concurrent")!!.location)
            assertEquals("archive", api.updatedLocations["art_concurrent"])

            // 7. Sign-out mid-sync aborts sync writes and leaves local DB empty
            api.onListHook = { _, _, _ ->
                authStore.clear()
            }
            assertFalse(coordinator.syncAll(forceFullSync = true))
            coordinator.signOutAndClearLocalData()
            assertTrue(docDao.getAll().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_includesFinishedBooksSortedByRecentActivityCachesCoversAndSupportsTapDownload() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("finished_books_test").toFile()
        try {
            var now = 1_800_000_000_000L // 2027-01-15
            val authStore = InMemoryAuthStore("valid_token")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val epubBytes = ReaderTestFixtures.minimalEpubBytes(
                title = "Finished Tap Book",
                chapters = listOf("Ch 1" to "<html><body><p>Finished chapter.</p></body></html>"),
                includeNav = false,
            )
            val coverBytes = ReaderTestFixtures.makeValidPngHeader(120, 180)
            val api = FakeReaderApi(
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "book_fin_recent",
                        title = "Recently Finished",
                        category = "epub",
                        location = "archive",
                        readingProgress = 0.85f,
                        rawSourceUrl = "https://s3.example.com/fin_recent.epub",
                        savedAt = "2026-11-01T08:00:00Z",
                        updatedAt = "2026-11-10T08:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "book_active_mid",
                        title = "Active Mid",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.40f,
                        rawSourceUrl = "https://s3.example.com/active_mid.epub",
                        savedAt = "2026-11-02T08:00:00Z",
                        updatedAt = "2026-11-15T08:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "book_active_old",
                        title = "Active Old",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.10f,
                        rawSourceUrl = "https://s3.example.com/active_old.epub",
                        savedAt = "2026-11-01T08:00:00Z",
                        updatedAt = "2026-11-05T08:00:00Z",
                    ),
                ),
                binaryAssets = mutableMapOf(
                    "https://covers.example.com/fin_recent.jpg" to coverBytes,
                    "https://covers.example.com/active_mid.jpg" to coverBytes,
                    "https://covers.example.com/active_old.jpg" to coverBytes,
                    "https://s3.example.com/fin_recent.epub" to epubBytes,
                    "https://s3.example.com/active_mid.epub" to epubBytes,
                    "https://s3.example.com/active_old.epub" to epubBytes,
                ),
            )
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "rw_fin_recent",
                        title = "Recently Finished",
                        shelf = "finished",
                        coverUrl = "https://covers.example.com/fin_recent.jpg",
                        readerDocId = "book_fin_recent",
                        updatedAt = "2026-11-18T12:00:00Z",
                    ),
                    ReadwiseBook(
                        id = "rw_active_mid",
                        title = "Active Mid",
                        shelf = "currently_reading",
                        coverUrl = "https://covers.example.com/active_mid.jpg",
                        readerDocId = "book_active_mid",
                        updatedAt = "2026-11-15T08:00:00Z",
                    ),
                    ReadwiseBook(
                        id = "rw_active_old",
                        title = "Active Old",
                        shelf = "currently_reading",
                        coverUrl = "https://covers.example.com/active_old.jpg",
                        readerDocId = "book_active_old",
                        updatedAt = "2026-11-05T08:00:00Z",
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )
            val coordinator = harness.syncCoordinator

            assertTrue(coordinator.syncAll())
            val initialOrder = docDao.observeBooks().first()
            assertEquals(listOf("book_fin_recent", "book_active_mid", "book_active_old"), initialOrder.map { it.id })
            val syncedFin = initialOrder[0]
            assertFalse("Finished EPUB must not auto-download", syncedFin.isDownloaded)
            assertNotNull("Finished book cover must auto-download", syncedFin.localCoverPath)
            assertTrue(File(syncedFin.localCoverPath!!).exists())
            assertEquals(1f, syncedFin.bookListProgress, 0.001f)

            // Finishing the oldest book at a newer wall-clock time promotes it to top, prunes EPUB, keeps cover
            now += 60_000L
            val finishTimestampMs = now
            assertTrue(harness.downloadManager.bookEpubFile("book_active_old").exists())
            coordinator.markBookFinished("book_active_old")
            assertFalse(harness.downloadManager.bookEpubFile("book_active_old").exists())
            assertEquals(
                com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(finishTimestampMs),
                mcp.updatedFinishedReadingAtByBookId["rw_active_old"],
            )
            val orderAfterFinish = docDao.observeBooks().first()
            assertEquals(listOf("book_active_old", "book_fin_recent", "book_active_mid"), orderAfterFinish.map { it.id })
            val newlyFinished = orderAfterFinish[0]
            assertEquals(1f, newlyFinished.bookListProgress, 0.001f)
            assertNotNull(newlyFinished.localCoverPath)
            assertTrue(File(newlyFinished.localCoverPath!!).exists())

            // Full sync preserves finished book covers and taps re-download finished EPUB as unpinned cache
            assertTrue(coordinator.syncAll(forceFullSync = true))
            assertTrue(File(docDao.getById("book_active_old")!!.localCoverPath!!).exists())

            val redownloaded = coordinator.downloadDocumentNow("book_fin_recent")
            assertNotNull(redownloaded)
            assertTrue(redownloaded!!.isDownloaded)
            assertTrue(harness.downloadManager.bookEpubFile("book_fin_recent").exists())

            // Incremental sync retains on-tap finished EPUB and browsing earlier chapter keeps bookListProgress at 100%
            coordinator.recordReadingProgress("book_fin_recent", 0.25f, enqueueSync = true)
            assertTrue(
                "Browsing finished book must never enqueue UPDATE_PROGRESS",
                outboxDao.getAllOrdered().none { it.docId == "book_fin_recent" && it.mutationType == MutationTypes.UPDATE_PROGRESS },
            )
            assertEquals(1f, docDao.getById("book_fin_recent")!!.bookListProgress, 0.001f)
            now += 60_000L
            assertTrue(coordinator.syncAll(forceFullSync = false))
            assertTrue("Already-finished EPUB downloaded on tap survives incremental sync", harness.downloadManager.bookEpubFile("book_fin_recent").exists())

            // clearUnpinnedCache evicts finished book EPUB while preserving pinned active book EPUB and cover
            coordinator.clearUnpinnedCache()
            assertFalse(harness.downloadManager.bookEpubFile("book_fin_recent").exists())
            assertTrue(harness.downloadManager.bookEpubFile("book_active_mid").exists())
            assertTrue(File(docDao.getById("book_fin_recent")!!.localCoverPath!!).exists())

            // Incremental sync where active book is marked finished solely via MCP (without Reader deltaDocs)
            // prunes EPUB immediately while preserving its cached cover
            val midCoverPath = docDao.getById("book_active_mid")!!.localCoverPath!!
            assertTrue(File(midCoverPath).exists())
            api.epubDocs = emptyList()
            val midIdx = mcp.initialBooks.indexOfFirst { it.id == "rw_active_mid" }
            mcp.initialBooks[midIdx] = mcp.initialBooks[midIdx].copy(
                shelf = "finished",
                updatedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now + 30_000L),
            )
            now += 60_000L
            assertTrue(coordinator.syncAll(forceFullSync = false))
            assertFalse("MCP-only active->finished transition must prune EPUB", harness.downloadManager.bookEpubFile("book_active_mid").exists())
            val mcpFinishedMid = docDao.getById("book_active_mid")!!
            assertTrue(mcpFinishedMid.isFinishedBook)
            assertEquals(1f, mcpFinishedMid.bookListProgress, 0.001f)
            assertTrue("Cover must remain on disk after MCP-only finish", File(mcpFinishedMid.localCoverPath!!).exists())

            // Remote transition back from finished (isFinishedBook: true -> false) restores progress and EPUB auto-download
            val unfinishIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now + 30_000L)
            api.epubDocs = listOf(
                ReaderApiDocument(
                    id = "book_active_mid",
                    title = "Active Mid",
                    category = "epub",
                    location = "later",
                    readingProgress = 0.35f,
                    rawSourceUrl = "https://s3.example.com/active_mid.epub",
                    savedAt = "2026-11-02T08:00:00Z",
                    updatedAt = unfinishIso,
                ),
            )
            mcp.initialBooks[midIdx] = mcp.initialBooks[midIdx].copy(
                shelf = "currently_reading",
                progress = 0.35f,
                updatedAt = unfinishIso,
            )
            now += 60_000L
            assertTrue(coordinator.syncAll(forceFullSync = false))
            val unretiredMid = docDao.getById("book_active_mid")!!
            assertFalse(unretiredMid.isFinishedBook)
            assertEquals(0.35f, unretiredMid.readingProgress, 0.001f)
            assertEquals(0.35f, unretiredMid.bookListProgress, 0.001f)
            assertTrue(unretiredMid.isDownloaded)
            assertTrue(harness.downloadManager.bookEpubFile("book_active_mid").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_restartFinishedBookPinsEpubDeduplicatesOutboxAndIgnoresStaleMcpProgress() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("restart_book_sync_test").toFile()
        try {
            var now = 1_800_000_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val epubBytes = ReaderTestFixtures.minimalEpubBytes(
                title = "Restart Book",
                chapters = listOf("Ch 1" to "<html><body><p>Restart body.</p></body></html>"),
                includeNav = false,
            )
            val api = FakeReaderApi(
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "book_restart",
                        title = "Restart Book",
                        author = "Author R",
                        category = "epub",
                        location = "archive",
                        readingProgress = 1f,
                        rawSourceUrl = "https://s3.example.com/restart.epub",
                        savedAt = "2026-11-01T08:00:00Z",
                        updatedAt = "2026-11-10T08:00:00Z",
                    ),
                ),
                binaryAssets = mutableMapOf("https://s3.example.com/restart.epub" to epubBytes),
            )
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "rw_restart",
                        title = "Restart Book",
                        author = "Author R",
                        shelf = "finished",
                        progress = 1.0f,
                        readerDocId = "book_restart",
                        updatedAt = "2026-11-10T08:00:00Z",
                    ),
                ),
            )
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                networkMonitor = network,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )
            val coordinator = harness.syncCoordinator

            // 1. Initial sync -> finished book on tap downloads EPUB -> restartFinishedBook pins it & syncs
            assertTrue(coordinator.syncAll())
            assertNotNull(coordinator.downloadDocumentNow("book_restart"))
            assertTrue(harness.downloadManager.bookEpubFile("book_restart").exists())

            now += 60_000L
            coordinator.restartFinishedBook("book_restart")
            val restarted = docDao.getById("book_restart")!!
            assertFalse(restarted.isFinishedBook)
            assertEquals(DocumentLocations.LATER, restarted.location)
            assertEquals("currently_reading", restarted.shelf)
            assertEquals(0f, restarted.readingProgress, 0.0001f)
            assertEquals(0f, restarted.bookListProgress, 0.0001f)
            assertTrue(restarted.isDownloaded)
            assertEquals("later", api.updatedLocations["book_restart"])
            assertEquals(0f, api.updatedProgress["book_restart"]!!, 0.0001f)
            assertEquals("currently_reading", mcp.updatedShelvesByBookId["rw_restart"])

            // Promoted to pinned storage: clearUnpinnedCache preserves restarted EPUB
            coordinator.clearUnpinnedCache()
            assertTrue("Restarted book EPUB must be pinned", harness.downloadManager.bookEpubFile("book_restart").exists())

            // 2. Offline FINISH -> RESTART -> newer UPDATE_PROGRESS deduplicates cleanly and survives sync
            network.setState(isConnected = false)
            now += 10_000L
            coordinator.markBookFinished("book_restart")
            assertFalse(harness.downloadManager.bookEpubFile("book_restart").exists())

            now += 10_000L
            coordinator.restartFinishedBook("book_restart")
            now += 10_000L
            coordinator.recordReadingProgress("book_restart", 0.15f, enqueueSync = true)

            val queuedTypes = outboxDao.getAllOrdered().map { it.mutationType }
            assertEquals(listOf(MutationTypes.SET_BOOK_STATUS, MutationTypes.UPDATE_PROGRESS), queuedTypes)
            val localOffline = docDao.getById("book_restart")!!
            assertFalse(localOffline.isFinishedBook)
            assertEquals(0.15f, localOffline.readingProgress, 0.001f)

            // 3. Reconnect & sync where MCP still reports stale progress=1.0 on currently_reading while Reader EPUB has 0.15
            network.setState(isConnected = true, isUnmeteredWifi = true)
            val afterRestartIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now + 60_000L)
            api.epubDocs = listOf(
                ReaderApiDocument(
                    id = "book_restart",
                    title = "Restart Book",
                    author = "Author R",
                    category = "epub",
                    location = "later",
                    readingProgress = 0.15f,
                    rawSourceUrl = "https://s3.example.com/restart.epub",
                    savedAt = "2026-11-01T08:00:00Z",
                    updatedAt = afterRestartIso,
                ),
            )
            mcp.initialBooks[0] = mcp.initialBooks[0].copy(
                shelf = "currently_reading",
                progress = 1.0f,
                updatedAt = afterRestartIso,
            )
            now += 120_000L
            assertTrue(coordinator.syncAll())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            val syncedRestarted = docDao.getById("book_restart")!!
            assertFalse(syncedRestarted.isFinishedBook)
            assertEquals(0.15f, syncedRestarted.readingProgress, 0.001f)
            assertEquals(0.15f, syncedRestarted.bookListProgress, 0.001f)
            assertEquals("Restarted active book EPUB auto-downloads on sync", true, harness.downloadManager.bookEpubFile("book_restart").exists())

            // 4. Offline UPDATE_PROGRESS -> RESTART supersedes older progress, and RESTART -> FINISH supersedes restart
            network.setState(isConnected = false)
            now += 10_000L
            coordinator.recordReadingProgress("book_restart", 0.42f, enqueueSync = true)
            assertEquals(listOf(MutationTypes.UPDATE_PROGRESS), outboxDao.getAllOrdered().map { it.mutationType })

            now += 10_000L
            coordinator.restartFinishedBook("book_restart")
            assertEquals(
                "RESTART_BOOK must supersede older UPDATE_PROGRESS",
                listOf(MutationTypes.SET_BOOK_STATUS),
                outboxDao.getAllOrdered().map { it.mutationType },
            )

            now += 10_000L
            coordinator.markBookFinished("book_restart")
            assertFalse("FINISH_BOOK after RESTART_BOOK must prune EPUB", harness.downloadManager.bookEpubFile("book_restart").exists())
            assertEquals(
                "FINISH_BOOK must supersede prior RESTART_BOOK",
                listOf(MutationTypes.SET_BOOK_STATUS),
                outboxDao.getAllOrdered().map { it.mutationType },
            )

            network.setState(isConnected = true, isUnmeteredWifi = true)
            assertTrue(coordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertEquals("finished", mcp.updatedShelvesByBookId["rw_restart"])
            assertEquals("archive", api.updatedLocations["book_restart"])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun downloadManager_skipsMeteredWifiOnlyRefreshesExpiredS3UrlAndRejectsCorruptEpub() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("dl_policy_test").toFile()
        try {
            var now = 1_750_100_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))

            val validBytes = ReaderTestFixtures.minimalEpubBytes(
                title = "Refreshed",
                chapters = listOf("Chapter 1" to "<html><body><p>OK</p></body></html>"),
                includeNav = false,
            )

            val baseApi = FakeReaderApi(
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "art_metered",
                        title = "Metered Skip",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Body</p>",
                        updatedAt = "2025-06-16T10:00:00Z",
                    ),
                ),
                docById = mutableMapOf(
                    "book_s3" to ReaderApiDocument(
                        id = "book_s3",
                        title = "S3 Refresh Book",
                        category = "epub",
                        rawSourceUrl = "https://s3.example.com/fresh.epub",
                    ),
                    "book_corrupt" to ReaderApiDocument(
                        id = "book_corrupt",
                        title = "Corrupt Book",
                        category = "epub",
                        rawSourceUrl = "https://s3.example.com/corrupt.epub",
                    ),
                ),
                binaryAssets = mutableMapOf(
                    "https://s3.example.com/fresh.epub" to validBytes,
                    "https://s3.example.com/corrupt.epub" to "NOT_A_ZIP_ARCHIVE".toByteArray(),
                ),
            )
            val apiWithExpiredUrl = object : com.epod.reader.api.ReaderApi by baseApi {
                override suspend fun downloadToFile(
                    url: String,
                    destFile: File,
                    resumePartFile: File,
                    maxBytes: Long,
                    includeAuth: Boolean,
                    acceptHeader: String?,
                ): File {
                    if (url == "https://s3.example.com/expired.epub") {
                        throw ReadwiseApiException(403, "Pre-signed URL expired")
                    }
                    return baseApi.downloadToFile(url, destFile, resumePartFile, maxBytes, includeAuth, acceptHeader)
                }
            }

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = apiWithExpiredUrl,
                nowMs = { now },
            )
            val downloadManager = harness.downloadManager
            val coordinator = harness.syncCoordinator

            // 1. wifiOnlyDownloads=true on metered connection skips auto-download
            assertTrue(coordinator.syncAll())
            val meteredDoc = docDao.getById("art_metered")!!
            assertFalse("Metered connection with wifiOnlyDownloads must skip auto-download", meteredDoc.isDownloaded)

            // 2. S3 403 refreshes pre-signed URL via fetchDocumentById and succeeds
            val s3Doc = ReaderDocumentEntity(
                id = "book_s3",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                title = "S3 Refresh Book",
            )
            docDao.upsert(s3Doc)
            val downloaded = downloadManager.downloadBookEpub(
                s3Doc,
                preloadedRawSourceUrl = "https://s3.example.com/expired.epub",
            )
            assertNotNull(downloaded)
            assertTrue(downloaded!!.isDownloaded)
            assertTrue(downloadManager.bookEpubFile("book_s3").exists())

            // 3. Corrupt non-ZIP EPUB throws and cleans up destination file
            val corruptDoc = ReaderDocumentEntity(
                id = "book_corrupt",
                kind = DocumentKinds.BOOK,
                location = DocumentLocations.LATER,
                title = "Corrupt Book",
            )
            docDao.upsert(corruptDoc)
            val corruptErr = runCatching {
                downloadManager.downloadBookEpub(corruptDoc)
            }.exceptionOrNull()
            assertTrue(corruptErr is IllegalStateException)
            assertFalse(downloadManager.bookEpubFile("book_corrupt").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun persistedSessionRecovery_survivesProcessKillTransientNetworkOutagesAndSyncsBookProgress() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("session_recovery_test").toFile()
        try {
            var now = 1_763_533_753_000L // 2025-11-19T06:29:13Z
            val sharedPrefs = InMemoryAppPreferences(wifiOnlyDownloads = true, postSessionsToFeed = true)
            val sharedOutbox = InMemoryOutboxDao()
            val docDao = InMemoryReaderDocumentDao(
                initial = listOf(
                    ReaderDocumentEntity(
                        id = "epub_night_book",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        readwiseBookId = "5518534",
                        title = "Night Reading Book",
                        author = "Author Night",
                        pageCount = 320,
                        readingProgress = 0.7021822f,
                    ),
                ),
            )

            // Process 1: user opens book, turns pages over 10 minutes, locks screen for the night, then OS/Obtainium kills process
            val trackerProcess1 = ReadingSessionTracker(
                nowMs = { now },
                checkpointStore = SessionCheckpointStore.fromPreferences(sharedPrefs),
            )
            trackerProcess1.onBookOpened(
                docId = "epub_night_book",
                readwiseBookId = "5518534",
                initialProgress = 0.7021822f,
                pageCount = 320,
                isScreenInteractive = true,
            )
            repeat(5) { step ->
                now += 120_000L // 5 x 2m = 10m (600s) active reading
                val nextProg = 0.7021822f + (step + 1) * 0.00545372f
                assertNull(trackerProcess1.onPageTurn(nextProg))
            }
            trackerProcess1.onScreenInteractive(false)
            assertNotNull("Paused session must be checkpointed to preferences", sharedPrefs.persistedBookSessionJson)

            // 8 hours pass overnight while device is asleep and process is killed/updated
            now += 8 * 3_600_000L

            // Process 2: new ReadingSessionTracker + SyncCoordinator boot against persisted preferences & outbox
            val authStore = InMemoryAuthStore("valid_tok")
            val fakeApi = FakeReaderApi(
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "epub_night_book",
                        title = "Night Reading Book",
                        author = "Author Night",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.7021822f,
                        updatedAt = "2025-11-18T10:00:00Z",
                    ),
                ),
            )
            val fakeMcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "5518534",
                        title = "Night Reading Book",
                        author = "Author Night",
                        shelf = "currently_reading",
                        progress = 0.85f,
                        updatedAt = "2025-11-19T15:00:00Z",
                    ),
                ),
            )
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
            val trackerProcess2 = ReadingSessionTracker(
                nowMs = { now },
                checkpointStore = SessionCheckpointStore.fromPreferences(sharedPrefs),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = sharedOutbox,
                preferences = sharedPrefs,
                networkMonitor = network,
                readerApi = fakeApi,
                mcpApi = fakeMcp,
                nowMs = { now },
                sessionTracker = trackerProcess2,
            )
            val coordinatorProcess2 = harness.syncCoordinator

            // Simulate 12 transient IOExceptions (> MAX_OUTBOX_ATTEMPTS = 10): session MUST NOT be dropped!
            fakeMcp.failCreateSessionException = java.io.IOException("DNS temporary failure")
            assertTrue(coordinatorProcess2.syncAll())
            assertNull("Persisted session checkpoint must be drained into outbox", sharedPrefs.persistedBookSessionJson)
            repeat(12) {
                assertFalse(coordinatorProcess2.flushOutbox())
            }
            val queuedAfterTransient = sharedOutbox.getAllOrdered()
            assertEquals("Transient IOException must never drop CREATE_BOOK_SESSION", 1, queuedAfterTransient.size)
            assertTrue(queuedAfterTransient[0].attemptCount >= 12)
            assertEquals("DNS temporary failure", coordinatorProcess2.lastSyncErrorFlow.value)

            // Network recovers -> session flushes cleanly with exact 600s duration (no 8h phantom sleep time!) and postToFeed=true
            fakeMcp.failCreateSessionException = null
            assertTrue(coordinatorProcess2.flushOutbox())
            assertTrue(sharedOutbox.getAllOrdered().isEmpty())
            assertNull(coordinatorProcess2.lastSyncErrorFlow.value)
            assertEquals(1, fakeMcp.recordedSessions.size)
            val syncedSession = fakeMcp.recordedSessions[0]
            assertEquals("5518534", syncedSession.bookId)
            assertEquals(600, syncedSession.durationSeconds)
            assertEquals(0.7021822f, syncedSession.startProgress, 0.0001f)
            assertEquals(0.7294508f, syncedSession.endProgress, 0.0001f)
            assertTrue(syncedSession.postToFeed)

            // Remote ReadwiseBook.progress (0.85f with newer updated timestamp) synced onto local entity
            assertEquals(0.85f, docDao.getById("epub_night_book")!!.readingProgress, 0.001f)

            // Non-transient MCP error surfaces lastSyncErrorFlow and drops after MAX_OUTBOX_ATTEMPTS (10)
            fakeMcp.failCreateSessionException = com.epod.reader.api.ReadwiseMcpException(-32002, "[invalid_book] Book deleted")
            coordinatorProcess2.recordCompletedSession(
                CompletedBookSession(
                    docId = "epub_night_book",
                    readwiseBookId = "5518534",
                    startTimeIso = "2025-11-19T16:00:00Z",
                    endTimeIso = "2025-11-19T16:05:00Z",
                    durationSeconds = 300,
                    startProgress = 0.85f,
                    endProgress = 0.88f,
                ),
            )
            assertEquals("[invalid_book] Book deleted", coordinatorProcess2.lastSyncErrorFlow.value)
            repeat(9) {
                assertFalse(coordinatorProcess2.flushOutbox())
            }
            assertTrue("Permanent MCP item error must drop after MAX_OUTBOX_ATTEMPTS", sharedOutbox.getAllOrdered().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_feed90DayWindowMetadataSyncMarkSeenBulkCoalescingSaveToLaterAndCachePrune() = runTest {
        assertEquals(HomeTabKey.FEED, HomeTabKey.fromStorageKey(null))
        assertEquals(HomeTabKey.FEED, HomeTabKey.fromStorageKey("unknown_key"))
        assertEquals(HomeTabKey.LATER, HomeTabKey.fromStorageKey("ARTICLES"))
        assertEquals(HomeTabKey.LATER, HomeTabKey.fromStorageKey("LATER"))
        assertEquals(HomeTabKey.BOOKS, HomeTabKey.fromStorageKey("BOOKS"))

        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("feed_sync_test").toFile()
        try {
            var now = com.epod.reader.api.ReadwiseTimestamps.parseEpochMs("2026-06-15T12:00:00Z")
            val authStore = InMemoryAuthStore("valid_token")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            assertEquals(HomeTabKey.FEED, prefs.selectedHomeTabFlow.value)
            assertFalse(prefs.nonEInkModeFlow.value)

            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakeReaderApi(
                feedDocs = listOf(
                    ReaderApiDocument(
                        id = "feed_unseen_older",
                        title = "Older Unseen Feed Post",
                        siteName = "Blog A",
                        summary = "  Line one\n   line two   ",
                        category = "rss",
                        location = "feed",
                        htmlContent = "<p>Feed older body</p>",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive("2026-06-10T08:00:00Z"),
                        savedAt = "2026-06-10T08:05:00Z",
                        updatedAt = "2026-06-10T08:05:00Z",
                        firstOpenedAt = null,
                    ),
                    ReaderApiDocument(
                        id = "feed_unseen_newer",
                        title = "Newer Unseen Feed Post",
                        siteName = "Blog B",
                        summary = "Quick summary",
                        category = "rss",
                        location = "feed",
                        htmlContent = "<p>Feed newer body</p>",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive(
                            com.epod.reader.api.ReadwiseTimestamps.parseEpochMs("2026-06-12T08:00:00Z") / 1000L,
                        ),
                        savedAt = "2026-06-12T08:05:00Z",
                        updatedAt = "2026-06-12T08:05:00Z",
                        firstOpenedAt = null,
                    ),
                    ReaderApiDocument(
                        id = "feed_already_seen",
                        title = "Already Opened In Readwise",
                        siteName = "Blog C",
                        category = "rss",
                        location = "feed",
                        htmlContent = "<p>Seen feed body</p>",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive("2026-06-11T08:00:00Z"),
                        savedAt = "2026-06-11T08:05:00Z",
                        updatedAt = "2026-06-11T09:00:00Z",
                        firstOpenedAt = "2026-06-11T09:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "feed_archive_backfill",
                        title = "2020 Essay Newly Subscribed Today",
                        siteName = "Classic Blog",
                        category = "rss",
                        location = "feed",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive("2020-05-01"),
                        savedAt = "2026-06-14T10:00:00Z",
                        updatedAt = "2026-06-14T10:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "feed_expired_45d",
                        title = "45 Days Old Feed Post",
                        siteName = "Stale 45d RSS",
                        category = "rss",
                        location = "feed",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive("2026-04-30T00:00:00Z"),
                        savedAt = "2026-04-30T00:00:00Z",
                        updatedAt = "2026-06-14T00:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "feed_expired_120d",
                        title = "120 Days Old Feed Post",
                        siteName = "Stale RSS",
                        category = "rss",
                        location = "feed",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive("2026-02-01T00:00:00Z"),
                        savedAt = "2026-02-01T00:00:00Z",
                        updatedAt = "2026-06-14T00:00:00Z",
                    ),
                ),
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "later_pinned",
                        title = "Pinned Later Essay",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Pinned body</p>",
                        savedAt = "2026-06-14T08:00:00Z",
                        updatedAt = "2026-06-14T08:00:00Z",
                    ),
                ),
            )

            var signOutCancelledSchedule = false
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
                onSignOutCallback = { signOutCancelledSchedule = true },
            )
            val downloadManager = harness.downloadManager
            val coordinator = harness.syncCoordinator

            // 1. Full sync fetches Feed metadata-only with 90-day updatedAfter window
            assertTrue(coordinator.syncAll())
            val feedListCall = api.listCalls.first { it.location == DocumentLocations.FEED }
            assertFalse("Feed list must never request inline HTML", feedListCall.withHtmlContent)
            assertEquals(
                com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - SyncCoordinator.FEED_SYNC_WINDOW_MS),
                feedListCall.updatedAfter,
            )

            // Feed items are ordered chronologically (feedPublishedAtMs ASC), never auto-downloaded, and >30d excluded
            val feedEntities = docDao.observeFeedArticles().first()
            assertEquals(
                listOf("feed_archive_backfill", "feed_unseen_older", "feed_already_seen", "feed_unseen_newer"),
                feedEntities.map { it.id },
            )
            assertNull("Feed items older than 30d (45d) must be dropped on initial sync", docDao.getById("feed_expired_45d"))
            assertNull("Feed items older than 30d (120d) must be dropped", docDao.getById("feed_expired_120d"))
            assertTrue("Feed items must remain metadata-only after sync", feedEntities.none { it.isDownloaded })
            assertTrue("Later items must still auto-download", docDao.getById("later_pinned")!!.isDownloaded)

            val olderEntity = docDao.getById("feed_unseen_older")!!
            assertEquals("Line one line two", olderEntity.summary)
            assertFalse(olderEntity.isSeen)
            assertTrue(docDao.getById("feed_already_seen")!!.isSeen)

            // 2. Offline markArticlesSeen + markArticleUnseen coalesces into a single bulkUpdateDocuments call
            network.setState(isConnected = false)
            now += 5_000L
            coordinator.markArticlesSeen(listOf("feed_archive_backfill", "feed_unseen_older"), flushImmediately = false)
            now += 5_000L
            coordinator.markArticlesSeen(listOf("feed_unseen_older", "feed_unseen_newer"), flushImmediately = false)
            now += 5_000L
            coordinator.markArticleUnseen("feed_archive_backfill")

            assertFalse(docDao.getById("feed_archive_backfill")!!.isSeen)
            assertTrue(docDao.getById("feed_unseen_older")!!.isSeen)
            assertTrue(docDao.getById("feed_unseen_newer")!!.isSeen)
            assertEquals("Each doc must have at most 1 seen/unseen outbox entry", 3, outboxDao.getAllOrdered().size)

            // Transient failure on bulk_update increments attemptCount without dropping
            network.setState(isConnected = true, isUnmeteredWifi = true)
            api.failBulkUpdateException = ReadwiseApiException(503, "Service unavailable")
            assertFalse(coordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().all { it.attemptCount == 1 })

            api.failBulkUpdateException = null
            assertTrue(coordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertEquals("Pending seen/unseen mutations must coalesce into 1 bulk_update call", 1, api.bulkUpdateCalls.size)
            assertEquals(false, api.updatedSeen["feed_archive_backfill"])
            assertEquals(true, api.updatedSeen["feed_unseen_older"])
            assertEquals(true, api.updatedSeen["feed_unseen_newer"])

            // 3. On-tap Feed download: Save to Later preserves local HTML without re-download; Clear Unpinned Cache prunes remaining Feed HTML
            val tappedToSave = coordinator.downloadDocumentNow("feed_unseen_older")!!
            val tappedStayFeed = coordinator.downloadDocumentNow("feed_unseen_newer")!!
            assertTrue(tappedToSave.isDownloaded && downloadManager.articleHtmlFile("feed_unseen_older").exists())
            assertTrue(tappedStayFeed.isDownloaded && downloadManager.articleHtmlFile("feed_unseen_newer").exists())

            api.failFetchIds.add("feed_unseen_older") // Prove moveArticleToLater does NOT re-fetch already cached Feed HTML!
            coordinator.moveArticleToLater("feed_unseen_older")
            val movedLater = docDao.getById("feed_unseen_older")!!
            assertEquals(DocumentLocations.LATER, movedLater.location)
            assertTrue(movedLater.isSeen)
            assertTrue("Moving cached Feed item to Later must preserve downloaded HTML", movedLater.isDownloaded)
            assertTrue(downloadManager.articleHtmlFile("feed_unseen_older").exists())

            coordinator.clearUnpinnedCache()
            assertTrue("Moved-to-Later article is pinned and must survive clearUnpinnedCache", downloadManager.articleHtmlFile("feed_unseen_older").exists())
            assertFalse("On-tap Feed article is unpinned and must be pruned by clearUnpinnedCache", downloadManager.articleHtmlFile("feed_unseen_newer").exists())
            assertFalse(docDao.getById("feed_unseen_newer")!!.isDownloaded)

            // 4. Advance clock >30 days (35d) -> incremental sync evicts aged-out Feed rows & prunes any cached files, while fetching new Later content
            coordinator.downloadDocumentNow("feed_unseen_newer")
            assertTrue(downloadManager.articleHtmlFile("feed_unseen_newer").exists())
            api.listCalls.clear()
            api.feedDocs = emptyList()
            api.laterDocs = listOf(
                ReaderApiDocument(
                    id = "later_delta_new",
                    title = "Delta Later Article",
                    category = "article",
                    location = "later",
                    htmlContent = "<p>Fetched on demand during runAutoDownloads</p>",
                    savedAt = "2026-07-20T10:00:00Z",
                    updatedAt = "2026-07-20T10:00:00Z",
                ),
            )
            // Keep lastFullSyncEpochMs fresh so syncAll runs the incremental branch
            now += 35L * 24L * 3_600_000L
            prefs.lastFullSyncEpochMs = now - 3_600_000L
            assertTrue(coordinator.syncAll())
            assertEquals(1, api.listCalls.size)
            assertFalse("Incremental sync must pass withHtmlContent = false", api.listCalls[0].withHtmlContent)
            assertNull("Aged-out >30d local Feed item must be evicted on incremental sync when unpaged", docDao.getById("feed_unseen_newer"))
            assertFalse("Evicted >30d Feed item's cached HTML must be pruned", downloadManager.articleHtmlFile("feed_unseen_newer").exists())
            assertTrue("New Later article from metadata-only delta sync must still auto-download via downloadDocument", docDao.getById("later_delta_new")!!.isDownloaded)

            // 5. Sign-out triggers background sync cancellation callback
            coordinator.signOutAndClearLocalData()
            assertTrue(signOutCancelledSchedule)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun contentDownloadManager_streamsHugeGifFirstFrameBackfillsMissingInlineImagesAndCapsAnimatedCache() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("gif_cache_test").toFile()
        try {
            var clockMs = 1_780_000_000_000L
            val prefs = InMemoryAppPreferences()
            assertFalse(prefs.nonEInkModeFlow.value)
            prefs.setNonEInkMode(true)
            assertTrue(prefs.nonEInkModeFlow.value)

            val hugeGifUrl =
                "https://substackcdn.com/image/fetch/w_1456,c_limit,f_auto/https%3A%2F%2Fs3.example.com%2Fhuge_12mb.gif"
            val backfillGifUrl = "https://cdn.example.com/backfill_clip.gif"
            val animUrl1 = "https://cdn.example.com/anim_1.gif"
            val animUrl2 = "https://cdn.example.com/anim_2.gif"
            val animUrl3 = "https://cdn.example.com/anim_3.gif"
            val staticFakeUrl = "https://cdn.example.com/not_animated.gif"

            val backfillGifBytes = ReaderTestFixtures.makeValidGif89a(width = 480, height = 270, frameCount = 2)
            // Each padded 2-frame GIF is ~1,100 bytes (4 x 255-byte sub-blocks + headers)
            val paddedAnim1 = ReaderTestFixtures.makeValidGif89a(320, 200, frameCount = 2, extraFrame1PaddingSubBlocks = 4)
            val paddedAnim2 = ReaderTestFixtures.makeValidGif89a(320, 200, frameCount = 2, extraFrame1PaddingSubBlocks = 4)
            val paddedAnim3 = ReaderTestFixtures.makeValidGif89a(320, 200, frameCount = 2, extraFrame1PaddingSubBlocks = 4)

            val api = FakeReaderApi(
                binaryAssets = mutableMapOf(
                    animUrl1 to paddedAnim1,
                    animUrl2 to paddedAnim2,
                    animUrl3 to paddedAnim3,
                    staticFakeUrl to ReaderTestFixtures.makeValidPngHeader(100, 100),
                ),
                streamProviders = mutableMapOf(
                    hugeGifUrl to {
                        ReaderTestFixtures.openLargeMultiFrameGifStream(
                            width = 600,
                            height = 338,
                            trailingBytes = 12L * 1024L * 1024L,
                        )
                    },
                ),
            )
            val docDao = InMemoryReaderDocumentDao()
            val artworkRepo = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                readerApi = api,
                ioDispatcher = ioDispatcher,
            )
            // Cap animated media cache to 2,500 bytes so 2 x ~1.1 KB files fit, 3rd evicts oldest!
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = api,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
                maxAnimatedCacheTotalBytes = 2_500L,
                nowMs = { clockMs },
            )

            // 1. Article with 12 MB remote GIF downloads Frame 0 (< 2 KB read!) with includeAuth = false
            val hugeGifDoc = ReaderDocumentEntity(
                id = "art_huge_gif",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Huge Substack GIF",
            )
            docDao.upsert(hugeGifDoc)
            val downloaded = downloadManager.downloadArticle(
                doc = hugeGifDoc,
                preloadedHtml = """<p>Intro</p><img src="$hugeGifUrl" alt="Demo"/>""",
            )
            assertNotNull(downloaded)
            assertEquals(false, api.lastFetchIncludeAuthByUrl[hugeGifUrl])
            assertTrue(api.lastFetchAcceptHeaderByUrl[hugeGifUrl].orEmpty().startsWith("image/gif,image/webp"))
            val bytesStreamed = api.streamedBytesReadByUrl[hugeGifUrl] ?: Long.MAX_VALUE
            assertTrue("Expected < 2 KB read from 12 MB GIF stream, got $bytesStreamed", bytesStreamed in 30L..2_048L)

            val parsedHuge = downloadManager.loadParsedDocument(downloaded!!)
            val hugeImgBlock = parsedHuge.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
            assertNotNull(hugeImgBlock.localPath)
            assertTrue(hugeImgBlock.isAnimated)
            assertEquals(600, hugeImgBlock.intrinsicWidth)
            assertEquals(338, hugeImgBlock.intrinsicHeight)

            // 2. Non-blocking loadParsedDocument + explicit backfillMissingInlineImages with 24h .fail marker
            val legacyHtmlFile = downloadManager.articleHtmlFile("art_legacy_gif")
            com.epod.eink.storage.SafeKey.writeTextAtomically(
                legacyHtmlFile,
                """<p>Cached earlier</p><img src="$backfillGifUrl" alt="Missing"/>""",
            )
            val legacyDoc = ReaderDocumentEntity(
                id = "art_legacy_gif",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Legacy Cached Article",
                isDownloaded = true,
                localContentPath = legacyHtmlFile.absolutePath,
            )
            docDao.upsert(legacyDoc)

            // Offline (asset missing -> 404): loadParsedDocument returns immediately without touching network
            val parsedOffline = downloadManager.loadParsedDocument(legacyDoc)
            val offlineImg = parsedOffline.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
            assertNull(offlineImg.localPath)
            assertTrue(offlineImg.isAnimated)
            assertFalse(downloadManager.backfillMissingInlineImages(legacyDoc))
            assertTrue(downloadManager.articleInlineFailMarkerFile("art_legacy_gif", backfillGifUrl).exists())

            // Advance past 24h .fail TTL while online: backfillMissingInlineImages heals .v2.png + .anim marker!
            clockMs += ContentDownloadManager.FAILURE_MARKER_TTL_MS + 1_000L
            api.binaryAssets[backfillGifUrl] = backfillGifBytes
            assertTrue(downloadManager.backfillMissingInlineImages(legacyDoc))
            assertFalse(downloadManager.articleInlineFailMarkerFile("art_legacy_gif", backfillGifUrl).exists())
            val parsedHealed = downloadManager.loadParsedDocument(legacyDoc)
            val healedImg = parsedHealed.blocks.filterIsInstance<DocBlock.ImageBlock>().single()
            assertNotNull("Missing inline GIF must resolve after backfill", healedImg.localPath)
            assertTrue(healedImg.isAnimated)
            assertEquals(480, healedImg.intrinsicWidth)
            assertEquals(270, healedImg.intrinsicHeight)
            assertEquals(false, api.lastFetchIncludeAuthByUrl[backfillGifUrl])

            // 3. On-demand animated_media cache enforces includeAuth = false, rejects non-animated responses, and evicts LRU
            assertNull(
                "Static PNG disguised at .gif URL must be rejected & deleted from animated_media",
                downloadManager.getOrFetchAnimatedMediaFile(staticFakeUrl, localPath = null),
            )
            assertEquals(false, api.lastFetchIncludeAuthByUrl[staticFakeUrl])

            clockMs += 10_000L
            val file1 = downloadManager.getOrFetchAnimatedMediaFile(animUrl1, localPath = null)
            assertNotNull(file1)
            assertTrue(file1!!.exists())
            assertEquals(false, api.lastFetchIncludeAuthByUrl[animUrl1])
            assertEquals("image/webp,image/gif,*/*;q=0.8", api.lastFetchAcceptHeaderByUrl[animUrl1])

            clockMs += 10_000L
            val file2 = downloadManager.getOrFetchAnimatedMediaFile(animUrl2, localPath = null)
            assertNotNull(file2)
            val ensuredFile2 = file2!!
            assertTrue(file1.exists() && ensuredFile2.exists())

            // Touch file1 so file2 becomes oldest, then fetch file3 -> file2 evicted!
            clockMs += 10_000L
            assertEquals(file1, downloadManager.getOrFetchAnimatedMediaFile(animUrl1, localPath = null))
            clockMs += 10_000L
            val file3 = downloadManager.getOrFetchAnimatedMediaFile(animUrl3, localPath = null)
            assertNotNull(file3)
            assertFalse("Least-recently-used animated media file must be evicted over budget", ensuredFile2.exists())
            assertTrue("Recently touched file1 must survive LRU eviction", file1.exists())
            assertTrue("Newly fetched file3 must exist", file3!!.exists())

            val statsBeforeClear = downloadManager.computeStorageStats()
            assertTrue(statsBeforeClear.articleBytes > file1.length() + file3.length())

            // clearUnpinnedCache wipes animated_media cache directory
            downloadManager.clearUnpinnedCache(pinnedDocIds = setOf("art_huge_gif", "art_legacy_gif"))
            assertFalse(file1.exists())
            assertFalse(file3.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun contentDownloadManager_prefetchesEmbedThumbnailsNonBlockingBackfillFailureMarkersAndCoalescedAnimatedDownloads() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("embed_backfill_fail_test").toFile()
        try {
            var clockMs = 1_790_000_000_000L
            var allowAutoBackfill = true
            val ytId = "dQw4w9WgXcQ"
            val ytThumbUrl = "https://i.ytimg.com/vi/$ytId/hqdefault.jpg"
            val ytThumbBytes = ReaderTestFixtures.makeValidPngHeader(480, 360)

            val slowInlineUrl = "https://cdn.example.com/slow_inline.png"
            val failingInlineUrl = "https://cdn.example.com/flaky_inline.png"
            val oversizedAnimUrl = "https://cdn.example.com/oversized_frame0.gif"
            val coalescedAnimUrl = "https://cdn.example.com/shared_loop.gif"

            val streamAttempts = HashMap<String, Int>()
            val downloadAttempts = HashMap<String, Int>()
            var blockInlineStreamGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
            var blockAnimDownloadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

            val baseApi = FakeReaderApi(
                binaryAssets = mutableMapOf(
                    ytThumbUrl to ytThumbBytes,
                    slowInlineUrl to ReaderTestFixtures.makeValidPngHeader(640, 320),
                    coalescedAnimUrl to ReaderTestFixtures.makeValidGif89a(200, 150, frameCount = 2),
                ),
            )
            val trackedApi = object : com.epod.reader.api.ReaderApi by baseApi {
                override suspend fun <T> streamRemoteAsset(
                    url: String,
                    includeAuth: Boolean,
                    acceptHeader: String?,
                    block: (java.io.InputStream) -> T,
                ): T {
                    streamAttempts[url] = (streamAttempts[url] ?: 0) + 1
                    if (url == slowInlineUrl) {
                        blockInlineStreamGate?.await()
                    }
                    return baseApi.streamRemoteAsset(url, includeAuth, acceptHeader, block)
                }

                override suspend fun downloadToFile(
                    url: String,
                    destFile: File,
                    resumePartFile: File,
                    maxBytes: Long,
                    includeAuth: Boolean,
                    acceptHeader: String?,
                ): File {
                    downloadAttempts[url] = (downloadAttempts[url] ?: 0) + 1
                    if (url == coalescedAnimUrl) {
                        blockAnimDownloadGate?.await()
                    }
                    if (url == oversizedAnimUrl) {
                        // Stream >16 MB Frame 0 directly to destFile without 16 MB heap allocation
                        destFile.parentFile?.mkdirs()
                        java.io.BufferedOutputStream(destFile.outputStream(), 65_536).use { out ->
                            out.write("GIF89a".toByteArray(java.nio.charset.StandardCharsets.US_ASCII))
                            out.write(byteArrayOf(16, 0, 16, 0, 0x00, 0, 0))
                            out.write(byteArrayOf(0x2C, 0, 0, 0, 0, 16, 0, 16, 0, 0x00, 0x02))
                            val sub = ByteArray(255) { 0x33 }
                            // 66,000 * 256 = ~16.89 MB > DEFAULT_MAX_GIF_FRAME_BYTES (16 MB)
                            repeat(66_000) {
                                out.write(255)
                                out.write(sub)
                            }
                            out.write(0x00)
                            out.write(byteArrayOf(0x2C, 0, 0, 0, 0, 16, 0, 16, 0, 0x00, 0x02, 0x02, 0x4C, 0x01, 0x00, 0x3B))
                        }
                        return destFile
                    }
                    return baseApi.downloadToFile(url, destFile, resumePartFile, maxBytes, includeAuth, acceptHeader)
                }
            }

            val docDao = InMemoryReaderDocumentDao()
            val artworkRepo = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                readerApi = trackedApi,
                ioDispatcher = ioDispatcher,
            )
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = trackedApi,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
                canAutoBackfill = { allowAutoBackfill },
                nowMs = { clockMs },
            )

            // 1. YouTube EmbedBlock.thumbnailSrc prefetched with includeAuth == false & resolved into thumbnailLocalPath
            val ytDoc = ReaderDocumentEntity(
                id = "art_yt_embed",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "YouTube Embed Article",
            )
            docDao.upsert(ytDoc)
            val downloadedYt = downloadManager.downloadArticle(
                doc = ytDoc,
                preloadedHtml = """<p>Watch this:</p><iframe src="https://www.youtube.com/embed/$ytId" title="Demo Talk"></iframe>""",
            )!!
            assertEquals(false, baseApi.lastFetchIncludeAuthByUrl[ytThumbUrl])
            val parsedYt = downloadManager.loadParsedDocument(downloadedYt)
            val ytBlock = parsedYt.blocks.filterIsInstance<DocBlock.EmbedBlock>().single()
            assertNotNull(ytBlock.thumbnailLocalPath)
            assertTrue(File(ytBlock.thumbnailLocalPath!!).exists())
            assertEquals(480, ytBlock.thumbnailWidth)
            assertEquals(360, ytBlock.thumbnailHeight)

            // 2. loadParsedDocument returns immediately without awaiting remote stream; Wi-Fi-only metered skips backfill
            val slowHtmlFile = downloadManager.articleHtmlFile("art_slow_backfill")
            com.epod.eink.storage.SafeKey.writeTextAtomically(
                slowHtmlFile,
                """<p>Instant body</p><img src="$slowInlineUrl" alt="Slow"/>""",
            )
            val slowDoc = ReaderDocumentEntity(
                id = "art_slow_backfill",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Slow Inline",
                isDownloaded = true,
                localContentPath = slowHtmlFile.absolutePath,
            )
            docDao.upsert(slowDoc)

            val hungGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            blockInlineStreamGate = hungGate
            val instantParsed = downloadManager.loadParsedDocument(slowDoc)
            assertEquals("loadParsedDocument must not touch network", null, streamAttempts[slowInlineUrl])
            assertNull(instantParsed.blocks.filterIsInstance<DocBlock.ImageBlock>().single().localPath)

            // Metered + Wi-Fi-only (canAutoBackfill == false) skips backfill completely
            allowAutoBackfill = false
            assertFalse(downloadManager.backfillMissingInlineImages(slowDoc))
            assertEquals(null, streamAttempts[slowInlineUrl])

            // Unmetered Wi-Fi (canAutoBackfill == true): cancelling mid-stream rethrows CancellationException without writing .fail!
            allowAutoBackfill = true
            val cancelJob = kotlinx.coroutines.CoroutineScope(ioDispatcher).launch {
                downloadManager.backfillMissingInlineImages(slowDoc)
            }
            testScheduler.runCurrent()
            assertEquals(1, streamAttempts[slowInlineUrl])
            cancelJob.cancel()
            testScheduler.runCurrent()
            assertFalse(
                "Cancelled backfill must not poison URL with .fail marker",
                downloadManager.articleInlineFailMarkerFile("art_slow_backfill", slowInlineUrl).exists(),
            )

            // Unblocked backfill caches image and returns true
            blockInlineStreamGate = null
            assertTrue(downloadManager.backfillMissingInlineImages(slowDoc))
            assertNotNull(
                downloadManager.loadParsedDocument(slowDoc)
                    .blocks.filterIsInstance<DocBlock.ImageBlock>().single().localPath,
            )

            // 3. Failing inline image writes .fail, skips within 24h, and refetches after 24h expiry
            val flakyHtmlFile = downloadManager.articleHtmlFile("art_flaky")
            com.epod.eink.storage.SafeKey.writeTextAtomically(
                flakyHtmlFile,
                """<p>Flaky</p><img src="$failingInlineUrl"/>""",
            )
            val flakyDoc = ReaderDocumentEntity(
                id = "art_flaky",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Flaky",
                isDownloaded = true,
                localContentPath = flakyHtmlFile.absolutePath,
            )
            docDao.upsert(flakyDoc)

            assertFalse(downloadManager.backfillMissingInlineImages(flakyDoc))
            assertEquals(1, streamAttempts[failingInlineUrl])
            assertTrue(downloadManager.articleInlineFailMarkerFile("art_flaky", failingInlineUrl).exists())

            // Even once remote asset recovers, within 24h it is NOT refetched
            baseApi.binaryAssets[failingInlineUrl] = ReaderTestFixtures.makeValidPngHeader(200, 100)
            clockMs += ContentDownloadManager.FAILURE_MARKER_TTL_MS - 60_000L
            assertFalse(downloadManager.backfillMissingInlineImages(flakyDoc))
            assertEquals("Must skip .fail URL within 24h", 1, streamAttempts[failingInlineUrl])

            // Past 24h: refetches, caches .v2.png, and deletes .fail marker
            clockMs += 120_000L
            assertTrue(downloadManager.backfillMissingInlineImages(flakyDoc))
            assertEquals(2, streamAttempts[failingInlineUrl])
            assertFalse(downloadManager.articleInlineFailMarkerFile("art_flaky", failingInlineUrl).exists())

            // 4. getOrFetchAnimatedMediaFile: >16 MB Frame-0 writes .animfail (<24h skip), stale .part (>1h) pruned, 2 concurrent calls coalesced into 1 download
            downloadManager.animatedMediaCacheDir.mkdirs()
            val stalePart = File(downloadManager.animatedMediaCacheDir, "orphan_old.animbin.part").apply {
                writeBytes(ByteArray(64))
                setLastModified(clockMs - ContentDownloadManager.STALE_ANIMATED_PART_TTL_MS - 5_000L)
            }
            val freshPart = File(downloadManager.animatedMediaCacheDir, "active_recent.animbin.part").apply {
                writeBytes(ByteArray(64))
                setLastModified(clockMs - 30_000L)
            }

            assertNull(downloadManager.getOrFetchAnimatedMediaFile(oversizedAnimUrl, localPath = null))
            assertEquals(1, downloadAttempts[oversizedAnimUrl])
            assertTrue(downloadManager.animatedMediaFailMarkerFile(oversizedAnimUrl).exists())
            assertFalse("Stale >1h .animbin.part must be pruned", stalePart.exists())
            assertTrue("Recent <1h .animbin.part must be preserved", freshPart.exists())

            // Within 24h, oversizedAnimUrl returns null immediately without re-downloading
            clockMs += 3_600_000L
            assertNull(downloadManager.getOrFetchAnimatedMediaFile(oversizedAnimUrl, localPath = null))
            assertEquals("Must not re-download .animfail URL within 24h", 1, downloadAttempts[oversizedAnimUrl])

            // Concurrent coalescing: 2 simultaneous requests for coalescedAnimUrl execute only 1 download
            val animGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            blockAnimDownloadGate = animGate
            val req1 = kotlinx.coroutines.CoroutineScope(ioDispatcher).async {
                downloadManager.getOrFetchAnimatedMediaFile(coalescedAnimUrl, localPath = null)
            }
            val req2 = kotlinx.coroutines.CoroutineScope(ioDispatcher).async {
                downloadManager.getOrFetchAnimatedMediaFile(coalescedAnimUrl, localPath = null)
            }
            testScheduler.runCurrent()
            assertEquals(1, downloadAttempts[coalescedAnimUrl])
            animGate.complete(Unit)
            val res1 = req1.await()
            val res2 = req2.await()
            assertNotNull(res1)
            assertEquals(res1, res2)
            assertEquals("Concurrent calls for same animated URL must coalesce into 1 download", 1, downloadAttempts[coalescedAnimUrl])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_v3FeedBackfillAutoEvictsUnpinnedCacheAndChunksOver999BindIds() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("backfill_evict_chunk_test").toFile()
        try {
            var now = 1_770_000_000_000L
            val authStore = InMemoryAuthStore("tok_v3")
            val existingLater = ReaderDocumentEntity(
                id = "later_v2_existing",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Existing V2 Later",
                isDownloaded = true,
                addedAtMs = now - 86_400_000L,
                sortTimestampMs = now - 86_400_000L,
            )
            val docDao = InMemoryReaderDocumentDao(listOf(existingLater))
            val outboxDao = InMemoryOutboxDao()
            // Simulate upgraded v2 user: recent lastReaderSyncIso + recent lastFullSyncEpochMs, but hasCompletedFeedBackfill == false!
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 600_000L),
                lastFullSyncEpochMs = now - 600_000L,
                hasCompletedFeedBackfill = false,
            )
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakeReaderApi(
                feedDocs = listOf(
                    ReaderApiDocument(
                        id = "feed_backfilled",
                        title = "<b>Backfilled</b> &amp; Clean\u202E",
                        author = "Ada\u0007 Lovelace",
                        siteName = "Tech\u202ESpoof",
                        summary = "<p>Hello &#8217;world&#8217;<br/>from RSS</p>",
                        imageUrl = "javascript:evil()",
                        category = "rss",
                        location = "feed",
                        savedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 3_600_000L),
                        updatedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 3_600_000L),
                    ),
                ),
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "later_v2_existing",
                        title = "Existing V2 Later",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Pinned later body</p>",
                        savedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 86_400_000L),
                        updatedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 86_400_000L),
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )
            val downloadManager = harness.downloadManager
            com.epod.eink.storage.SafeKey.writeTextAtomically(
                downloadManager.articleHtmlFile("later_v2_existing"),
                "<p>Pinned later body</p>",
            )
            docDao.upsert(
                existingLater.copy(localContentPath = downloadManager.articleHtmlFile("later_v2_existing").absolutePath),
            )

            val coordinator = harness.syncCoordinator

            // #1 + #5: Even with recent lastFullSyncEpochMs and forceFullSync = false, !hasCompletedFeedBackfill forces full sync & sanitizes fields!
            assertTrue(coordinator.syncAll(forceFullSync = false))
            assertTrue("hasCompletedFeedBackfill must flip true after full sync succeeds", prefs.hasCompletedFeedBackfill)
            assertTrue(api.listCalls.any { it.location == DocumentLocations.FEED })
            val backfilled = docDao.getById("feed_backfilled")!!
            assertEquals("Backfilled & Clean", backfilled.title)
            assertEquals("Ada Lovelace", backfilled.author)
            assertEquals("TechSpoof", backfilled.sourceName)
            assertEquals("Hello ’world’ from RSS", backfilled.summary)
            assertNull("Non-http(s) imageUrl must be stripped to null", backfilled.coverUrl)

            // #4: Seed 28 recent unpinned Feed cached docs + 1 >7d stale unpinned Archive doc + 1 >7d 0% Book (with cover!) + 1 >30d Later pinned doc
            val staleArchiveHtml = downloadManager.articleHtmlFile("arch_stale_8d")
            com.epod.eink.storage.SafeKey.writeTextAtomically(staleArchiveHtml, "<p>Stale archive</p>")
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "arch_stale_8d",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Stale Archive",
                    isDownloaded = true,
                    localContentPath = staleArchiveHtml.absolutePath,
                    addedAtMs = now - 8L * 24L * 3_600_000L,
                    lastReadAtMs = now - 8L * 24L * 3_600_000L,
                ),
            )
            val unstartedBookEpub = downloadManager.bookEpubFile("book_0pct_stale")
            val unstartedBookCover = harness.artworkRepository.cachedCoverFileFor("book_0pct_stale")
            com.epod.eink.storage.SafeKey.writeTextAtomically(unstartedBookEpub, "epub_bytes")
            com.epod.eink.storage.SafeKey.writeBytesAtomically(unstartedBookCover, ReaderTestFixtures.makeValidPngHeader(80, 120))
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "book_0pct_stale",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "later",
                    title = "Unstarted 0% Book",
                    readingProgress = 0f,
                    isDownloaded = true,
                    localContentPath = unstartedBookEpub.absolutePath,
                    localCoverPath = unstartedBookCover.absolutePath,
                    addedAtMs = now - 10L * 24L * 3_600_000L,
                ),
            )
            val oldPinnedLaterHtml = downloadManager.articleHtmlFile("later_old_pinned")
            com.epod.eink.storage.SafeKey.writeTextAtomically(oldPinnedLaterHtml, "<p>Old pinned</p>")
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "later_old_pinned",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Old Pinned Later",
                    isDownloaded = true,
                    localContentPath = oldPinnedLaterHtml.absolutePath,
                    addedAtMs = now - 30L * 24L * 3_600_000L,
                ),
            )
            for (idx in 1..28) {
                val id = "feed_cached_$idx"
                val htmlFile = downloadManager.articleHtmlFile(id)
                com.epod.eink.storage.SafeKey.writeTextAtomically(htmlFile, "<p>Cached $idx</p>")
                docDao.upsert(
                    ReaderDocumentEntity(
                        id = id,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Cached Feed $idx",
                        isDownloaded = true,
                        localContentPath = htmlFile.absolutePath,
                        addedAtMs = now - (29 - idx) * 60_000L, // idx=28 newest, idx=1 oldest (all within 1 hour < 7d)
                        feedPublishedAtMs = now - (29 - idx) * 60_000L,
                    ),
                )
            }

            api.listCalls.clear()
            now += 60_000L
            assertTrue(coordinator.syncAll(forceFullSync = false))
            assertEquals("Subsequent sync must be incremental once backfill completed", 1, api.listCalls.size)

            // Verify >7d Archive & >7d 0% Book EPUB evicted (while 0% Book cover & old Later article remain!)
            assertFalse(staleArchiveHtml.exists())
            assertFalse(docDao.getById("arch_stale_8d")!!.isDownloaded)
            assertFalse(unstartedBookEpub.exists())
            assertFalse(docDao.getById("book_0pct_stale")!!.isDownloaded)
            assertEquals("Active 0% book cover must survive unpinned EPUB eviction", unstartedBookCover.absolutePath, docDao.getById("book_0pct_stale")!!.localCoverPath)
            assertTrue("Old Later article is pinned and must never be evicted", oldPinnedLaterHtml.exists())

            // Verify newest 25 unpinned Feed docs (idx 4..28) remain cached while oldest 3 beyond cap (idx 1..3) are evicted!
            for (idx in 1..3) {
                assertFalse("Feed doc $idx beyond MAX_UNPINNED_CACHED_DOCS=25 must be evicted", downloadManager.articleHtmlFile("feed_cached_$idx").exists())
                assertFalse(docDao.getById("feed_cached_$idx")!!.isDownloaded)
            }
            for (idx in 4..28) {
                assertTrue("Newest 25 unpinned Feed doc $idx must remain cached", downloadManager.articleHtmlFile("feed_cached_$idx").exists())
                assertTrue(docDao.getById("feed_cached_$idx")!!.isDownloaded)
            }

            // #8: 1,250 Feed rows (> 999 SQLite bind limit) batch-marked seen, transiently retried, flushed, and >90d expired cleanly!
            val largeFeedBatch = (1..1_250).map { idx ->
                ReaderDocumentEntity(
                    id = "bulk_999_$idx",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Bulk $idx",
                    isSeen = false,
                    addedAtMs = now - 10_000L,
                    feedPublishedAtMs = now - 10_000L,
                )
            }
            docDao.upsertAll(largeFeedBatch)
            val largeIds = largeFeedBatch.map { it.id }

            api.failBulkUpdateException = ReadwiseApiException(503, "Temp 503")
            coordinator.markArticlesSeen(largeIds, flushImmediately = true)
            assertEquals(1_250, outboxDao.getAllOrdered().size)
            assertTrue(outboxDao.getAllOrdered().all { it.attemptCount == 1 })

            api.failBulkUpdateException = null
            assertTrue(coordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())

            // Advance >95d -> incremental sync expires all >90d Feed rows (>1,250 IDs) in <=500-ID batches
            now += 95L * 24L * 3_600_000L
            prefs.lastFullSyncEpochMs = now - 60_000L
            assertTrue(coordinator.syncAll(forceFullSync = false))
            assertNull(docDao.getById("bulk_999_1"))
            assertNull(docDao.getById("bulk_999_1250"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_isolatesBulkUpdateOutcomesDecouplesFlushMutexResetsUnseenProgressAndGuardsSignOutRaces() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("concurrency_epoch_test").toFile()
        try {
            var now = 1_775_000_000_000L
            val authStore = InMemoryAuthStore("tok_race")
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(id = "f_ok", kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "OK", isSeen = false),
                    ReaderDocumentEntity(id = "f_perm", kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "Perm 404", isSeen = false),
                    ReaderDocumentEntity(id = "f_tran", kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "Tran 503", isSeen = false),
                    ReaderDocumentEntity(id = "f_race", kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "Race Doc", isSeen = false),
                ),
            )
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakeReaderApi(
                docById = mutableMapOf(
                    "f_race" to ReaderApiDocument(
                        id = "f_race",
                        title = "Race Doc",
                        category = "article",
                        location = "feed",
                        htmlContent = "<p>Downloaded body</p>",
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )
            val downloadManager = harness.downloadManager
            val coordinator = harness.syncCoordinator

            // 1. #2: Partial BulkUpdateOutcome deletes succeeded + permanentFailedIds and increments ONLY transientFailedIds
            coordinator.markArticlesSeen(listOf("f_ok", "f_perm", "f_tran"), flushImmediately = false)
            api.bulkUpdateHandler = {
                com.epod.reader.api.BulkUpdateOutcome(
                    succeededIds = setOf("f_ok"),
                    permanentFailedIds = setOf("f_perm"),
                    transientFailedIds = setOf("f_tran"),
                )
            }
            assertFalse(coordinator.flushOutbox())
            val remainingAfterPartial = outboxDao.getAllOrdered()
            assertEquals(listOf("f_tran"), remainingAfterPartial.map { it.docId })
            assertEquals(1, remainingAfterPartial.single().attemptCount)
            api.bulkUpdateHandler = null
            assertTrue(coordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())

            // 2. #11 + #9: markArticleUnseen resets readingProgress = 0f, purges pending UPDATE_PROGRESS, and survives concurrent MARK_SEEN flush!
            network.setState(isConnected = false)
            coordinator.markArticlesSeen(listOf("f_race"), flushImmediately = false)
            coordinator.recordReadingProgress("f_race", 1.0f, enqueueSync = true)
            assertEquals(1.0f, docDao.getById("f_race")!!.readingProgress, 0.001f)
            assertTrue(outboxDao.getAllOrdered().any { it.docId == "f_race" && it.mutationType == MutationTypes.UPDATE_PROGRESS })

            coordinator.markArticleUnseen("f_race")
            val resetDoc = docDao.getById("f_race")!!
            assertFalse(resetDoc.isSeen)
            assertEquals("markArticleUnseen must reset local readingProgress to 0f", 0f, resetDoc.readingProgress, 0.001f)
            val pendingForRace = outboxDao.getAllOrdered().filter { it.docId == "f_race" }
            assertEquals(listOf(MutationTypes.MARK_UNSEEN), pendingForRace.map { it.mutationType })

            // Now test #9 flushMutex decoupling: while bulkUpdateDocuments is mid-flight, markArticlesSeen("f_race") runs WITHOUT blocking on outboxMutex
            // and its newly assigned higher OutboxMutationEntity.id is NOT deleted when the older MARK_UNSEEN flush finishes!
            network.setState(isConnected = true, isUnmeteredWifi = true)
            var mutatedDuringInFlightFlush = false
            api.bulkUpdateHandler = { batch ->
                if (!mutatedDuringInFlightFlush) {
                    mutatedDuringInFlightFlush = true
                    coordinator.markArticlesSeen(listOf("f_race"), flushImmediately = false)
                }
                com.epod.reader.api.BulkUpdateOutcome(succeededIds = batch.mapTo(LinkedHashSet()) { it.id })
            }
            assertTrue(coordinator.flushOutbox())
            api.bulkUpdateHandler = null
            val postRaceOutbox = outboxDao.getAllOrdered()
            assertEquals("Newer MARK_SEEN enqueued during in-flight flush must survive with higher ID", 1, postRaceOutbox.size)
            assertEquals(MutationTypes.MARK_SEEN, postRaceOutbox.single().mutationType)
            assertTrue(coordinator.flushOutbox())
            assertTrue(outboxDao.getAllOrdered().isEmpty())
            assertEquals("No UPDATE_PROGRESS call should ever have been sent", 0, api.updates.count { it.first == "f_race" })

            // 3. #6: Deleted doc progress is ignored; concurrent downloadArticle + recordReadingProgress raced with signOutAndClearLocalData writes zero rows/files!
            coordinator.recordReadingProgress("non_existent_doc", 0.5f, enqueueSync = true)
            assertTrue("recordReadingProgress for missing docId must not insert outbox row", outboxDao.getAllOrdered().isEmpty())

            var signOutTriggeredMidDownload = false
            api.onFetchDocumentHook = { docId ->
                if (docId == "f_race" && !signOutTriggeredMidDownload) {
                    signOutTriggeredMidDownload = true
                    coordinator.signOutAndClearLocalData()
                }
            }
            val racedDownload = downloadManager.downloadArticle(docDao.getById("f_race")!!)
            assertNull("Download raced with signOutAndClearLocalData must abort cleanly", racedDownload)
            coordinator.recordReadingProgress("f_race", 0.75f, enqueueSync = true)
            assertFalse("Zero .html files may remain on disk after signOut race", downloadManager.articleHtmlFile("f_race").exists())
            assertTrue("Room must stay empty after signOut race", docDao.getAll().isEmpty())
            assertTrue("Outbox must stay empty after signOut race", outboxDao.getAllOrdered().isEmpty())
            assertFalse("hasCompletedFeedBackfill must reset to false on signOut", prefs.hasCompletedFeedBackfill)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_archivePaginatedSyncLazyLoad24hPreservationOutboxOverrideStaleCursorAndSignOut() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("archive_pagination_test").toFile()
        try {
            var now = com.epod.reader.api.ReadwiseTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
            val authStore = InMemoryAuthStore("tok_arch")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val remoteArchive = (1..320).map { idx ->
                val savedMs = now - idx * 3_600_000L
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(savedMs)
                ReaderApiDocument(
                    id = "arch_$idx",
                    title = "Archived Essay $idx",
                    category = "article",
                    location = "archive",
                    readingProgress = 1f,
                    savedAt = iso,
                    updatedAt = iso,
                )
            }
            val api = FakeReaderApi(
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "later_keep",
                        title = "Keep In Later",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Keep body</p>",
                        savedAt = "2026-10-01T10:00:00Z",
                        updatedAt = "2026-10-01T10:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "later_deleted_upstream",
                        title = "Will Delete Upstream",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Delete body</p>",
                        savedAt = "2026-10-01T09:00:00Z",
                        updatedAt = "2026-10-01T09:00:00Z",
                    ),
                ),
                archiveDocs = remoteArchive,
            )

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )
            val coordinator = harness.syncCoordinator

            // (a) Initial full sync fetches ONLY 2 Archive pages (200 items) with withHtmlContent = false and records cursor
            val observedArchiveTotals = ArrayList<Int>()
            val progressCollector = kotlinx.coroutines.CoroutineScope(ioDispatcher).launch {
                coordinator.syncProgressFlow.collect { prog ->
                    if (prog.message == "Syncing Archive…" && prog.total > 0) {
                        observedArchiveTotals.add(prog.total)
                    }
                }
            }
            assertTrue(coordinator.syncAll())
            testScheduler.runCurrent()
            progressCollector.cancel()

            val archiveCalls = api.listCalls.filter { it.location == DocumentLocations.ARCHIVE }
            assertEquals("Initial full sync must stop at 2 Archive pages", 2, archiveCalls.size)
            assertTrue("Archive sync must keep withHtmlContent = false", archiveCalls.all { !it.withHtmlContent })
            assertTrue("Archive progress total must be capped to <= 200", observedArchiveTotals.all { it <= 200 })

            val initialArchiveRows = docDao.observeArticles(DocumentLocations.ARCHIVE).first()
            assertEquals(200, initialArchiveRows.size)
            assertTrue(initialArchiveRows.none { it.isDownloaded })
            assertTrue(prefs.archivePaginationInitialized)
            assertFalse(prefs.archiveHistoryExhausted)
            assertEquals("cursor_after_arch_200", prefs.archiveNextPageCursor)
            assertTrue(coordinator.canLoadMoreArchiveFlow.value)

            // (d) Seed pending offline MOVE_TO_LATER mutation on older archived doc arch_205 before paging page 3
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "arch_205",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Archived Essay 205",
                    addedAtMs = now - 205 * 3_600_000L,
                    sortTimestampMs = now,
                ),
            )
            outboxDao.insert(
                OutboxMutationEntity(
                    docId = "arch_205",
                    mutationType = MutationTypes.MOVE_TO_LATER,
                    payloadJson = "{}",
                    createdAtMs = now,
                ),
            )

            // (b) loadMoreArchivePage() issues exactly 1 API request (+100 remote docs), preserves arch_205 in LATER, advances cursor
            api.listCalls.clear()
            val addedPage3 = coordinator.loadMoreArchivePage()
            assertEquals("99 newly added ARCHIVE rows (arch_205 kept in LATER by outbox)", 99, addedPage3)
            assertEquals(1, api.listCalls.size)
            assertEquals("cursor_after_arch_200", api.listCalls[0].pageCursor)
            assertFalse(api.listCalls[0].withHtmlContent)
            assertEquals("cursor_after_arch_300", prefs.archiveNextPageCursor)
            assertFalse(prefs.archiveHistoryExhausted)
            assertEquals("Pending MOVE_TO_LATER must beat remote archive location", DocumentLocations.LATER, docDao.getById("arch_205")!!.location)
            assertEquals(299, docDao.observeArticles(DocumentLocations.ARCHIVE).first().size)

            // (c) Routine 24h sync keeps Archive incremental while pruning deleted LATER item and preserving 201..300 & deeper cursor;
            // forceFullSync = true bounds Archive head fetch to 2 pages and still preserves 201..300 & deeper cursor.
            // Also simulate preSyncOutbox moving arch_205 to Later upstream + 1 finished EPUB in Archive diluting page counts
            val movedArch205 = remoteArchive.first { it.id == "arch_205" }.copy(
                location = "later",
                updatedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now + 1_000L),
            )
            val archivedEpubDilution = ReaderApiDocument(
                id = "epub_finished_in_arch",
                title = "Finished EPUB In Archive",
                category = "epub",
                location = "archive",
                savedAt = "2026-10-01T11:30:00Z",
                updatedAt = "2026-10-01T11:30:00Z",
            )
            api.archiveDocs = listOf(archivedEpubDilution) + remoteArchive.filterNot { it.id == "arch_205" }
            api.laterDocs = api.laterDocs.filterNot { it.id == "later_deleted_upstream" } + movedArch205
            assertTrue(harness.downloadManager.articleHtmlFile("later_deleted_upstream").exists())
            now += 25L * 3_600_000L
            api.listCalls.clear()
            assertTrue(coordinator.syncAll())

            val routineArchiveCalls = api.listCalls.filter { it.location == DocumentLocations.ARCHIVE }
            assertEquals("Routine 24h sync must keep Archive incremental (0 Archive head calls)", 0, routineArchiveCalls.size)
            assertEquals(1, api.listCalls.count { it.location == null && it.category == null && it.updatedAfter != null })
            assertNull("Deleted LATER item must be pruned on 24h full sync", docDao.getById("later_deleted_upstream"))
            assertFalse(harness.downloadManager.articleHtmlFile("later_deleted_upstream").exists())
            assertEquals("Moved arch_205 must remain in LATER", DocumentLocations.LATER, docDao.getById("arch_205")!!.location)
            assertNotNull("Paged-in older Archive row arch_250 must survive 24h full sync", docDao.getById("arch_250"))
            assertNotNull("Paged-in older Archive row arch_300 must survive 24h full sync", docDao.getById("arch_300"))
            assertEquals("24h full sync must NOT rewind deeper archiveNextPageCursor", "cursor_after_arch_300", prefs.archiveNextPageCursor)
            assertTrue(coordinator.canLoadMoreArchiveFlow.value)

            api.listCalls.clear()
            assertTrue(coordinator.syncAll(forceFullSync = true))
            val fullSyncArchiveCalls = api.listCalls.filter { it.location == DocumentLocations.ARCHIVE }
            assertEquals("Force full sync must bound Archive head fetch to 2 pages", 2, fullSyncArchiveCalls.size)
            assertNotNull("Paged-in older Archive row arch_250 must survive force full sync", docDao.getById("arch_250"))
            assertNotNull("Paged-in older Archive row arch_300 must survive force full sync", docDao.getById("arch_300"))
            assertEquals("Force full sync must NOT rewind deeper archiveNextPageCursor", "cursor_after_arch_300", prefs.archiveNextPageCursor)
            assertTrue(coordinator.canLoadMoreArchiveFlow.value)

            // (e) HTTP 400 stale cursor recovery re-walks from startCursor = null (advancing past EPUB-diluted 299 local articles!), loads final 20 items (301..320), and marks exhausted
            prefs.archiveNextPageCursor = "stale_broken_cursor"
            api.listCalls.clear()
            val addedRecovered = coordinator.loadMoreArchivePage()
            assertEquals(20, addedRecovered)
            assertEquals("stale_broken_cursor", api.listCalls[0].pageCursor)
            assertNull("Re-walk must restart from startCursor = null", api.listCalls[1].pageCursor)
            assertNotNull(docDao.getById("arch_320"))
            assertNull(prefs.archiveNextPageCursor)
            assertTrue(prefs.archiveHistoryExhausted)
            assertFalse(coordinator.canLoadMoreArchiveFlow.value)

            // Once exhausted, loadMoreArchivePage() is an immediate 0-request no-op
            api.listCalls.clear()
            assertEquals(0, coordinator.loadMoreArchivePage())
            assertTrue("Exhausted Archive must issue 0 API requests", api.listCalls.isEmpty())

            // Sign-out resets all Archive pagination state
            coordinator.signOutAndClearLocalData()
            assertNull(prefs.archiveNextPageCursor)
            assertFalse(prefs.archivePaginationInitialized)
            assertFalse(prefs.archiveHistoryExhausted)
            assertFalse(coordinator.canLoadMoreArchiveFlow.value)

            // When remote archive fits in <=2 pages (nextPageCursor == null), stale local ARCHIVE rows ARE pruned on full sync
            authStore.saveToken("tok_arch_small")
            api.archiveDocs = listOf(remoteArchive[0], remoteArchive[1])
            assertTrue(coordinator.syncAll(forceFullSync = true))
            assertTrue(prefs.archivePaginationInitialized)
            assertTrue(prefs.archiveHistoryExhausted)
            api.archiveDocs = listOf(remoteArchive[0])
            assertTrue(coordinator.syncAll(forceFullSync = true))
            assertNull("Non-truncated full sync must prune deleted Archive row", docDao.getById("arch_2"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_feed30DayWindowLazyOlderPaginationPreservesHorizonAcrossIncrementalAndFullSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("feed_pagination_test").toFile()
        try {
            var now = com.epod.reader.api.ReadwiseTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
            val dayMs = 24L * 3_600_000L
            val authStore = InMemoryAuthStore("tok_feed_page")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            // 40 recent Feed items (1..20 days old, inside 30d) + 120 older Feed items (35..154 days old, outside 30d)
            val recentFeed = (1..40).map { idx ->
                val ts = now - (idx * 12L * 3_600_000L) // 0.5d .. 20d old
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(ts)
                ReaderApiDocument(
                    id = "feed_recent_$idx",
                    title = "Recent Feed $idx",
                    category = "rss",
                    location = "feed",
                    publishedDate = kotlinx.serialization.json.JsonPrimitive(iso),
                    savedAt = iso,
                    updatedAt = iso,
                )
            }
            val olderFeed = (41..160).map { idx ->
                val ts = now - ((idx - 5) * dayMs) // 36d .. 155d old (> 30d)
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(ts)
                ReaderApiDocument(
                    id = "feed_old_$idx",
                    title = "Older Feed $idx",
                    category = "rss",
                    location = "feed",
                    publishedDate = kotlinx.serialization.json.JsonPrimitive(iso),
                    savedAt = iso,
                    updatedAt = iso,
                )
            }
            val api = FakeReaderApi(feedDocs = recentFeed + olderFeed)
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                nowMs = { now },
            )
            val coordinator = harness.syncCoordinator

            // (a) Initial full sync queries 30-day window and loads ONLY the 40 recent (<30d) Feed docs
            assertEquals(30L * dayMs, SyncCoordinator.FEED_SYNC_WINDOW_MS)
            assertTrue(coordinator.syncAll())
            assertEquals(40, docDao.observeFeedArticles().first().size)
            assertNull(docDao.getById("feed_old_41"))
            assertFalse(prefs.feedPaginationInitialized)
            assertTrue(coordinator.canLoadMoreFeedFlow.value)

            // (b) First loadMoreFeedPage() queries location=feed WITHOUT updatedAfter (1 single API call!) and adds 60 older >30d items
            api.listCalls.clear()
            val firstLazyAdded = coordinator.loadMoreFeedPage()
            assertEquals(60, firstLazyAdded)
            assertEquals("First lazy Feed load with <100 30d items must take 1 API call", 1, api.listCalls.size)
            assertEquals(DocumentLocations.FEED, api.listCalls[0].location)
            assertNull("Lazy Feed load must omit updatedAfter", api.listCalls[0].updatedAfter)
            assertFalse(api.listCalls[0].withHtmlContent)
            assertTrue(prefs.feedPaginationInitialized)
            assertFalse(prefs.feedHistoryExhausted)
            assertEquals("cursor_after_feed_old_100", prefs.feedNextPageCursor)
            assertTrue(prefs.oldestLoadedFeedCutoffMs > 0L)
            assertEquals(100, docDao.observeFeedArticles().first().size)
            assertNotNull(docDao.getById("feed_old_100"))

            // (c) Incremental sync AND 24h full sync preserve lazily loaded >30d Feed items + cursor while pruning deleted <30d item
            now += 10 * 60_000L
            assertTrue(coordinator.syncAll(forceFullSync = false))
            assertNotNull("Lazily loaded >30d Feed doc must survive incremental sync", docDao.getById("feed_old_100"))

            // Delete recent <30d item feed_recent_1 upstream: routine 24h sync keeps Feed incremental (preserves feed_recent_1 + horizon),
            // while forceFullSync = true sweeps 30d Feed and prunes deleted <30d item while preserving >30d horizon + cursor
            api.feedDocs = api.feedDocs.filterNot { it.id == "feed_recent_1" }
            now += 25L * 3_600_000L
            api.listCalls.clear()
            assertTrue(coordinator.syncAll())
            assertTrue("Routine 24h sync must not full-sweep location=feed", api.listCalls.none { it.location == DocumentLocations.FEED })
            assertNotNull("Routine 24h incremental Feed must preserve un-expired feed_recent_1", docDao.getById("feed_recent_1"))
            assertNotNull("Lazily loaded >30d Feed item must survive routine 24h sync", docDao.getById("feed_old_41"))
            assertNotNull("Oldest loaded >30d Feed item must survive routine 24h sync", docDao.getById("feed_old_100"))
            assertEquals("Routine 24h sync must preserve feedNextPageCursor", "cursor_after_feed_old_100", prefs.feedNextPageCursor)

            assertTrue(coordinator.syncAll(forceFullSync = true))
            assertNull("Deleted <30d Feed item inside force-full-sync window must be pruned", docDao.getById("feed_recent_1"))
            assertNotNull("Lazily loaded >30d Feed item outside 30d query window must survive force-full sync", docDao.getById("feed_old_41"))
            assertNotNull("Oldest loaded >30d Feed item must survive force-full sync", docDao.getById("feed_old_100"))
            assertEquals("Force-full sync must preserve feedNextPageCursor", "cursor_after_feed_old_100", prefs.feedNextPageCursor)

            // Normal subsequent loadMoreFeedPage() step: 1 API call loads remaining 60 items (101..160) and marks exhausted
            api.listCalls.clear()
            val secondLazyAdded = coordinator.loadMoreFeedPage()
            assertEquals(60, secondLazyAdded)
            assertEquals(1, api.listCalls.size)
            assertEquals("cursor_after_feed_old_100", api.listCalls[0].pageCursor)
            assertNull(prefs.feedNextPageCursor)
            assertTrue(prefs.feedHistoryExhausted)
            assertFalse(coordinator.canLoadMoreFeedFlow.value)
            assertNotNull(docDao.getById("feed_old_160"))

            // Exhausted Feed pagination is a 0-request no-op
            api.listCalls.clear()
            assertEquals(0, coordinator.loadMoreFeedPage())
            assertTrue(api.listCalls.isEmpty())

            // Verify HTTP 404 stale cursor recovery + sign-out reset
            prefs.updateFeedPaginationState(nextPageCursor = "stale_404_feed_cursor", initialized = true, exhausted = false)
            api.invalidCursors["stale_404_feed_cursor"] = 404
            docDao.deleteByIds(listOf("feed_old_160"))
            val recoveredFeedAdded = coordinator.loadMoreFeedPage()
            assertEquals(1, recoveredFeedAdded)
            assertNotNull(docDao.getById("feed_old_160"))
            assertTrue(prefs.feedHistoryExhausted)

            coordinator.signOutAndClearLocalData()
            assertNull(prefs.feedNextPageCursor)
            assertFalse(prefs.feedPaginationInitialized)
            assertFalse(prefs.feedHistoryExhausted)
            assertEquals(0L, prefs.oldestLoadedFeedCutoffMs)
            assertTrue(coordinator.canLoadMoreFeedFlow.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_exhaustionResetUpgradedArchiveCatchupLocalMoveGuardsAndMissingSavedAtFeedPreservation() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("pagination_edge_fixes_test").toFile()
        try {
            var now = com.epod.reader.api.ReadwiseTimestamps.parseEpochMs("2026-11-01T12:00:00Z")
            val dayMs = 24L * 3_600_000L

            // --- Part 1: Upgraded install (>200 pre-existing Archive rows, pre-full-sync canLoadMoreArchiveFlow, catch-up) ---
            val existingArchiveEntities = (1..350).map { idx ->
                val ts = now - idx * 3_600_000L
                ReaderDocumentEntity(
                    id = "upg_arch_$idx",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Upgraded Archive $idx",
                    addedAtMs = ts,
                    remoteUpdatedAtMs = ts,
                    sortTimestampMs = ts,
                )
            }
            val remoteUpgradedArchive = (1..450).map { idx ->
                val ts = now - idx * 3_600_000L
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(ts)
                ReaderApiDocument(
                    id = "upg_arch_$idx",
                    title = "Upgraded Archive $idx",
                    category = "article",
                    location = "archive",
                    savedAt = iso,
                    updatedAt = iso,
                )
            }
            val upgPrefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 3_600_000L),
                lastFullSyncEpochMs = now - 3_600_000L,
                archivePaginationInitialized = false,
            )
            // Bug 2A: Upgraded install with prior sync timestamp exposes canLoadMoreArchiveFlow = true before next full sync!
            assertTrue("Upgraded install with lastReaderSyncIso must allow Archive load-more", upgPrefs.canLoadMoreArchiveFlow.value)

            val upgDao = InMemoryReaderDocumentDao(existingArchiveEntities)
            val upgOutbox = InMemoryOutboxDao()
            val upgApi = FakeReaderApi(archiveDocs = remoteUpgradedArchive)
            val upgHarness = TestSyncHarness(
                tempDir = File(tempDir, "upg"),
                ioDispatcher = ioDispatcher,
                authStore = InMemoryAuthStore("tok_upg"),
                documentDao = upgDao,
                outboxDao = upgOutbox,
                preferences = upgPrefs,
                readerApi = upgApi,
                nowMs = { now },
            )

            // Bug 2B: Full sync with >200 pre-existing local Archive rows preserves 201..350 AND leaves archivePaginationInitialized = false
            assertTrue(upgHarness.syncCoordinator.syncAll(forceFullSync = true))
            assertEquals(350, upgDao.observeArticles(DocumentLocations.ARCHIVE).first().size)
            assertFalse("Full sync must not rewind uninitialized cursor to 200 when >200 local Archive rows exist", upgPrefs.archivePaginationInitialized)
            assertTrue(upgHarness.syncCoordinator.canLoadMoreArchiveFlow.value)

            // loadMoreArchivePage() walks past all 350 local rows in 1 batch (4 pages = 1..400), adding 351..400 (+50)
            val addedAfterUpgrade = upgHarness.syncCoordinator.loadMoreArchivePage()
            assertEquals(50, addedAfterUpgrade)
            assertTrue(upgPrefs.archivePaginationInitialized)
            assertEquals("cursor_after_upg_arch_400", upgPrefs.archiveNextPageCursor)
            assertEquals(400, upgDao.observeArticles(DocumentLocations.ARCHIVE).first().size)

            // --- Part 2: Archive & Feed exhaustion unsticking + missing savedAt Feed preservation + >500 RSS catch-up ---
            val exhaustPrefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val exhaustDao = InMemoryReaderDocumentDao()
            val exhaustOutbox = InMemoryOutboxDao()
            val smallArchive = (1..150).map { idx ->
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - idx * 60_000L)
                ReaderApiDocument(id = "ex_arch_$idx", title = "Ex $idx", category = "article", location = "archive", savedAt = iso, updatedAt = iso)
            }
            val recentSmallFeed = (1..5).map { idx ->
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - idx * 3_600_000L)
                ReaderApiDocument(
                    id = "ex_feed_$idx",
                    title = "Feed $idx",
                    category = "rss",
                    location = "feed",
                    publishedDate = kotlinx.serialization.json.JsonPrimitive(iso),
                    savedAt = iso,
                    updatedAt = iso,
                )
            }
            val missingSavedAtOldIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 45L * dayMs)
            val missingSavedAtFeedDoc = ReaderApiDocument(
                id = "feed_missing_saved_at",
                title = "Legacy RSS Without saved_at",
                category = "rss",
                location = "feed",
                publishedDate = kotlinx.serialization.json.JsonPrimitive(missingSavedAtOldIso),
                savedAt = null,
                createdAt = null,
                updatedAt = missingSavedAtOldIso,
            )
            val exhaustApi = FakeReaderApi(
                archiveDocs = smallArchive,
                feedDocs = recentSmallFeed + missingSavedAtFeedDoc,
            )
            val exhaustHarness = TestSyncHarness(
                tempDir = File(tempDir, "exhaust"),
                ioDispatcher = ioDispatcher,
                authStore = InMemoryAuthStore("tok_ex"),
                documentDao = exhaustDao,
                outboxDao = exhaustOutbox,
                preferences = exhaustPrefs,
                readerApi = exhaustApi,
                nowMs = { now },
            )
            val exCoordinator = exhaustHarness.syncCoordinator

            // <= 200 Archive items marks archiveHistoryExhausted = true; lazy Feed load marks feedHistoryExhausted = true
            assertTrue(exCoordinator.syncAll())
            assertTrue(exhaustPrefs.archiveHistoryExhausted)
            assertFalse(exCoordinator.canLoadMoreArchiveFlow.value)

            assertEquals(1, exCoordinator.loadMoreFeedPage())
            assertNotNull(exhaustDao.getById("feed_missing_saved_at"))
            assertTrue(exhaustPrefs.feedHistoryExhausted)
            assertFalse(exCoordinator.canLoadMoreFeedFlow.value)
            val savedHorizon = exhaustPrefs.oldestLoadedFeedCutoffMs
            assertTrue(savedHorizon > 0L)

            // Fix 4 + Fix 1 (Archive): Grow remote archive to 240 items (>200) and run force-full sync:
            // - feed_missing_saved_at (savedAt == null, addedAtMs == now, remoteUpdatedAtMs == now-45d) MUST survive force-full sync!
            // - archiveHistoryExhausted MUST unstick from true -> false with cursor_after_ex_arch_200!
            exhaustApi.archiveDocs = (1..240).map { idx ->
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - idx * 60_000L)
                ReaderApiDocument(id = "ex_arch_$idx", title = "Ex $idx", category = "article", location = "archive", savedAt = iso, updatedAt = iso)
            }
            now += 25L * 3_600_000L
            assertTrue(exCoordinator.syncAll(forceFullSync = true))
            assertNotNull(
                "Older Feed doc missing savedAt/createdAt must survive 24h full sync via remoteUpdatedAtMs",
                exhaustDao.getById("feed_missing_saved_at"),
            )
            assertFalse("Archive growing past 200 items must unstick archiveHistoryExhausted", exhaustPrefs.archiveHistoryExhausted)
            assertEquals("cursor_after_ex_arch_200", exhaustPrefs.archiveNextPageCursor)
            assertTrue(exCoordinator.canLoadMoreArchiveFlow.value)
            assertEquals(40, exCoordinator.loadMoreArchivePage())

            // Fix 1 (Feed): Expiring an ultra-old Feed item (older than oldestLoadedFeedCutoffMs) unsticks feedHistoryExhausted while keeping horizon
            val ultraOldIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 200L * dayMs)
            exhaustApi.feedDocs = exhaustApi.feedDocs + ReaderApiDocument(
                id = "feed_ultra_expired",
                title = "Ultra Expired",
                category = "rss",
                location = "feed",
                publishedDate = kotlinx.serialization.json.JsonPrimitive(ultraOldIso),
                savedAt = ultraOldIso,
                updatedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now),
            )
            now += 60_000L
            assertTrue(exCoordinator.syncAll(forceFullSync = false))
            assertFalse("Expired feed item during sync must reset feedHistoryExhausted", exhaustPrefs.feedHistoryExhausted)
            assertFalse(exhaustPrefs.feedPaginationInitialized)
            assertEquals(savedHorizon, exhaustPrefs.oldestLoadedFeedCutoffMs)
            assertTrue(exCoordinator.canLoadMoreFeedFlow.value)

            // Re-exhaust Feed, then advance >30d (32d inactivity gap) -> full sync unsticks feedHistoryExhausted!
            exhaustApi.feedDocs = recentSmallFeed
            exCoordinator.loadMoreFeedPage()
            assertTrue(exhaustPrefs.feedHistoryExhausted)
            now += 32L * dayMs
            assertTrue(exCoordinator.syncAll())
            assertFalse(">30d inactivity gap on full sync must reset feedHistoryExhausted", exhaustPrefs.feedHistoryExhausted)
            assertTrue(exCoordinator.canLoadMoreFeedFlow.value)

            // Bug 2C: Heavy RSS account with 550 <30d Feed items (>500, 6 pages) + 30 >30d older Feed items reaches older items on 1st loadMoreFeedPage
            val heavyRecent = (1..550).map { idx ->
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - idx * 60_000L)
                ReaderApiDocument(id = "heavy_r_$idx", title = "HR $idx", category = "rss", location = "feed", publishedDate = kotlinx.serialization.json.JsonPrimitive(iso), savedAt = iso, updatedAt = iso)
            }
            val heavyOlder = (551..580).map { idx ->
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 40L * dayMs - idx * 60_000L)
                ReaderApiDocument(id = "heavy_o_$idx", title = "HO $idx", category = "rss", location = "feed", publishedDate = kotlinx.serialization.json.JsonPrimitive(iso), savedAt = iso, updatedAt = iso)
            }
            val heavyPrefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val heavyDao = InMemoryReaderDocumentDao()
            val heavyHarness = TestSyncHarness(
                tempDir = File(tempDir, "heavy"),
                ioDispatcher = ioDispatcher,
                authStore = InMemoryAuthStore("tok_heavy"),
                documentDao = heavyDao,
                preferences = heavyPrefs,
                readerApi = FakeReaderApi(feedDocs = heavyRecent + heavyOlder),
                nowMs = { now },
            )
            assertTrue(heavyHarness.syncCoordinator.syncAll())
            assertEquals(550, heavyDao.observeFeedArticles().first().size)
            assertEquals(30, heavyHarness.syncCoordinator.loadMoreFeedPage())
            assertNotNull(heavyDao.getById("heavy_o_580"))

            // --- Part 3: Fix 3 — LATER doc with pending UPDATE_PROGRESS, flushed moveArticleToLater, and dilution re-walk ---
            val movePrefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val moveDao = InMemoryReaderDocumentDao()
            val moveOutbox = InMemoryOutboxDao()
            val moveArchiveDocs = (1..210).map { idx ->
                val iso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - idx * 3_600_000L)
                ReaderApiDocument(
                    id = "mv_arch_$idx",
                    title = "Move Guard $idx",
                    category = "article",
                    location = "archive",
                    savedAt = iso,
                    updatedAt = iso,
                )
            }
            val moveApi = FakeReaderApi(archiveDocs = moveArchiveDocs)
            val moveHarness = TestSyncHarness(
                tempDir = File(tempDir, "move_guard"),
                ioDispatcher = ioDispatcher,
                authStore = InMemoryAuthStore("tok_mv"),
                documentDao = moveDao,
                outboxDao = moveOutbox,
                preferences = movePrefs,
                readerApi = moveApi,
                nowMs = { now },
            )
            val mvCoordinator = moveHarness.syncCoordinator
            assertTrue(mvCoordinator.syncAll())
            assertEquals(200, moveDao.observeArticles(DocumentLocations.ARCHIVE).first().size)

            // 1) mv_arch_201 is locally in LATER with downloaded HTML and ONLY a pending UPDATE_PROGRESS outbox entry
            now += 10_000L
            val mv201Html = moveHarness.downloadManager.articleHtmlFile("mv_arch_201")
            com.epod.eink.storage.SafeKey.writeTextAtomically(mv201Html, "<p>Pinned Later HTML</p>")
            moveDao.upsert(
                ReaderDocumentEntity(
                    id = "mv_arch_201",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Move Guard 201",
                    isDownloaded = true,
                    localContentPath = mv201Html.absolutePath,
                    readingProgress = 0.4f,
                    lastReadAtMs = now,
                    sortTimestampMs = now,
                    addedAtMs = now - 201 * 3_600_000L,
                ),
            )
            moveOutbox.insert(
                OutboxMutationEntity(
                    docId = "mv_arch_201",
                    mutationType = MutationTypes.UPDATE_PROGRESS,
                    payloadJson = """{"readingProgress":0.4}""",
                    createdAtMs = now,
                ),
            )

            // 2) mv_arch_200 is moved to LATER via moveArticleToLater and immediately flushed (pending is EMPTY, sortTimestampMs = now!)
            now += 10_000L
            mvCoordinator.moveArticleToLater("mv_arch_200")
            assertEquals(DocumentLocations.LATER, moveDao.getById("mv_arch_200")!!.location)
            assertTrue("mv_arch_200 outbox entry must have flushed", moveOutbox.getAllOrdered().none { it.docId == "mv_arch_200" })
            assertEquals(199, moveDao.observeArticles(DocumentLocations.ARCHIVE).first().size)

            // 3) Trigger stale-cursor re-walk (199 local ARCHIVE rows + mv_arch_200 in LATER on page 2 + mv_arch_201 in LATER on page 3):
            //    - Re-walk must NOT count mv_arch_200 as a new ARCHIVE row (advances to page 3 via extraPages!)
            //    - Neither mv_arch_200 (flushed moveArticleToLater) nor mv_arch_201 (pending UPDATE_PROGRESS) may revert to ARCHIVE!
            movePrefs.archiveNextPageCursor = "stale_mv_cursor"
            val addedMv = mvCoordinator.loadMoreArchivePage()
            assertEquals("mv_arch_202..210 = 9 newly added ARCHIVE rows", 9, addedMv)
            assertEquals("mv_arch_200 with flushed sortTimestampMs must stay LATER", DocumentLocations.LATER, moveDao.getById("mv_arch_200")!!.location)
            assertEquals("mv_arch_201 with pending UPDATE_PROGRESS must stay LATER", DocumentLocations.LATER, moveDao.getById("mv_arch_201")!!.location)
            assertTrue("mv_arch_201 pinned HTML must NOT be pruned by stale archive page", mv201Html.exists())
            assertNotNull(moveDao.getById("mv_arch_210"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun artworkRepositoryAndDownloadManager_switchColorVsMonoCachesSupportOfflineFallbackAndPruneBothSuffixes() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("non_eink_artwork_test").toFile()
        try {
            val prefs = InMemoryAppPreferences(nonEInkMode = false)
            val coverUrl = "https://cdn.example.com/book_cover.png"
            val inlineUrl = "https://cdn.example.com/inline_photo.png"
            val rawCover = ReaderTestFixtures.makeValidPngHeader(320, 480)
            val rawInline = ReaderTestFixtures.makeValidPngHeader(400, 300)
            var monoTranscodeCalls = 0
            var colorTranscodeCalls = 0
            val api = FakeReaderApi(
                binaryAssets = mutableMapOf(
                    coverUrl to rawCover,
                    inlineUrl to rawInline,
                ),
            )
            val coversDir = File(tempDir, "covers").apply { mkdirs() }
            val docDao = InMemoryReaderDocumentDao()
            val artworkRepo = MonochromeArtworkRepository(
                coversDir = coversDir,
                readerApi = api,
                ioDispatcher = ioDispatcher,
                colorModeProvider = { prefs.nonEInkModeFlow.value },
                imageTranscoder = { bytes, _, _ ->
                    monoTranscodeCalls++
                    bytes + byteArrayOf(0x01)
                },
                colorImageTranscoder = { bytes, _, _ ->
                    colorTranscodeCalls++
                    bytes + byteArrayOf(0x02)
                },
            )
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = api,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
            )

            // 1. E-Ink mode OFF -> fetches cover and inline image with .v2.png and mono transcoder
            val monoCover = artworkRepo.getOrFetchCoverFile("book_1", coverUrl)
            assertNotNull(monoCover)
            assertTrue(monoCover!!.name.endsWith(MonochromeArtworkRepository.PNG_SUFFIX))
            assertEquals(1, monoTranscodeCalls)
            assertEquals(0, colorTranscodeCalls)

            val doc = ReaderDocumentEntity(
                id = "art_mode_switch",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Mode Switch Article",
            )
            docDao.upsert(doc)
            val downloaded = downloadManager.downloadArticle(
                doc = doc,
                preloadedHtml = """<p>Photo</p><img src="$inlineUrl" alt="Photo"/>""",
            )!!
            val monoInline = downloadManager.articleInlineImageFile(doc.id, inlineUrl, colorMode = false)
            assertTrue(monoInline.exists())

            // 2. Toggle Non E-Ink Mode ON while offline -> inline image falls back to .v2.png, cover falls back to .v2.png
            prefs.setNonEInkMode(true)
            val offlineFallbackInline = downloadManager.resolveCachedArticleImage(doc.id, inlineUrl)
            assertNotNull(offlineFallbackInline)
            assertEquals(monoInline.absolutePath, offlineFallbackInline!!.localPath)

            // 3. Backfill when online fetches .color.png for active mode; cover fetch writes .color.png
            assertTrue(downloadManager.backfillMissingInlineImages(downloaded))
            val colorInline = downloadManager.articleInlineImageFile(doc.id, inlineUrl, colorMode = true)
            assertTrue(colorInline.exists())
            val resolvedColorInline = downloadManager.resolveCachedArticleImage(doc.id, inlineUrl)
            assertEquals(colorInline.absolutePath, resolvedColorInline?.localPath)

            val colorCover = artworkRepo.getOrFetchCoverFile("book_1", coverUrl)
            assertNotNull(colorCover)
            assertTrue(colorCover!!.name.endsWith(MonochromeArtworkRepository.COLOR_PNG_SUFFIX))
            assertEquals(2, colorTranscodeCalls)

            // 4. Switching back to E-Ink Mode OFF serves existing .v2.png immediately without re-transcoding
            prefs.setNonEInkMode(false)
            val backToMonoCover = artworkRepo.getOrFetchCoverFile("book_1", coverUrl)
            assertEquals(monoCover.absolutePath, backToMonoCover?.absolutePath)
            assertEquals(2, monoTranscodeCalls)

            // 5. pruneOrphanedCovers retains both .v2.png and .color.png for active keys and deletes orphans of both
            val orphanMono = artworkRepo.cachedCoverFileFor("orphan_book", colorMode = false).apply { writeBytes(byteArrayOf(1)) }
            val orphanColor = artworkRepo.cachedCoverFileFor("orphan_book", colorMode = true).apply { writeBytes(byteArrayOf(2)) }
            assertTrue(orphanMono.exists() && orphanColor.exists())
            artworkRepo.pruneOrphanedCovers(setOf("book_1"))
            assertTrue(monoCover.exists())
            assertTrue(colorCover.exists())
            assertFalse(orphanMono.exists())
            assertFalse(orphanColor.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncCoordinator_routine24hFullSyncSweepsLaterAndBooksWhileKeepingFeedAndArchiveIncremental() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("routine_24h_incremental_feed_archive_test").toFile()
        try {
            val now = com.epod.reader.api.ReadwiseTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
            val dayMs = 24L * 3_600_000L
            val lastSyncMs = now - 4L * 3_600_000L
            val lastFullSyncMs = now - 25L * 3_600_000L

            val authStore = InMemoryAuthStore("tok_routine_24h")
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                lastReaderSyncIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(lastSyncMs),
                lastFullSyncEpochMs = lastFullSyncMs,
                hasCompletedFeedBackfill = true,
                archiveNextPageCursor = "cursor_keep_archive",
                archivePaginationInitialized = true,
                archiveHistoryExhausted = false,
                feedNextPageCursor = "cursor_keep_feed",
                feedPaginationInitialized = true,
                feedHistoryExhausted = true,
                oldestLoadedFeedCutoffMs = now - 60L * dayMs,
            )

            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "later_keep",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Keep Later",
                        addedAtMs = now - 2L * dayMs,
                        sortTimestampMs = now - 2L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "later_hard_deleted",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.LATER,
                        title = "Hard Deleted Later",
                        addedAtMs = now - 2L * dayMs,
                        sortTimestampMs = now - 2L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "book_keep",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        readwiseBookId = "rw_keep",
                        shelf = "later",
                        title = "Keep Book",
                        addedAtMs = now - 3L * dayMs,
                        sortTimestampMs = now - 3L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "book_hard_deleted",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        readwiseBookId = "rw_deleted",
                        shelf = "later",
                        title = "Hard Deleted Book",
                        addedAtMs = now - 3L * dayMs,
                        sortTimestampMs = now - 3L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "feed_recent_keep",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Recent Unchanged Feed",
                        addedAtMs = now - 5L * dayMs,
                        feedPublishedAtMs = now - 5L * dayMs,
                        remoteUpdatedAtMs = now - 5L * dayMs,
                        sortTimestampMs = now - 5L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "feed_paged_old_keep",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Paged Older Feed",
                        addedAtMs = now - 45L * dayMs,
                        feedPublishedAtMs = now - 45L * dayMs,
                        remoteUpdatedAtMs = now - 45L * dayMs,
                        sortTimestampMs = now - 45L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "feed_expired_unpaged",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Expired Unpaged Feed",
                        addedAtMs = now - 70L * dayMs,
                        feedPublishedAtMs = now - 70L * dayMs,
                        remoteUpdatedAtMs = now - 70L * dayMs,
                        sortTimestampMs = now - 70L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "feed_moved_new",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Feed Moved To New",
                        addedAtMs = now - 2L * dayMs,
                        feedPublishedAtMs = now - 2L * dayMs,
                        remoteUpdatedAtMs = now - 2L * dayMs,
                        sortTimestampMs = now - 2L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "arch_old_paged_keep",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.ARCHIVE,
                        title = "Old Paged Archive",
                        addedAtMs = now - 90L * dayMs,
                        remoteUpdatedAtMs = now - 90L * dayMs,
                        sortTimestampMs = now - 90L * dayMs,
                    ),
                    ReaderDocumentEntity(
                        id = "arch_moved_new",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.ARCHIVE,
                        title = "Archive Moved To New",
                        addedAtMs = now - 10L * dayMs,
                        remoteUpdatedAtMs = now - 10L * dayMs,
                        sortTimestampMs = now - 10L * dayMs,
                    ),
                ),
            )

            val recentFeedIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 2L * 3_600_000L)
            val overlapFeedIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(lastSyncMs - 90_000L)
            val recentArchIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 3_600_000L)
            val oldIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 10L * dayMs)
            val api = FakeReaderApi(
                laterDocs = listOf(
                    ReaderApiDocument(
                        id = "later_keep",
                        title = "Keep Later",
                        category = "article",
                        location = "later",
                        htmlContent = "<p>Later body</p>",
                        savedAt = oldIso,
                        updatedAt = oldIso,
                    ),
                ),
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "book_keep",
                        title = "Keep Book",
                        category = "epub",
                        location = "later",
                        savedAt = oldIso,
                        updatedAt = oldIso,
                    ),
                ),
                feedDocs = listOf(
                    ReaderApiDocument(
                        id = "feed_recent_keep",
                        title = "Recent Unchanged Feed",
                        category = "rss",
                        location = "feed",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive(
                            com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 5L * dayMs),
                        ),
                        savedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 5L * dayMs),
                        updatedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 5L * dayMs),
                    ),
                    ReaderApiDocument(
                        id = "feed_new_recent",
                        title = "New Feed Within 4h",
                        category = "rss",
                        location = "feed",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive(recentFeedIso),
                        savedAt = recentFeedIso,
                        updatedAt = recentFeedIso,
                    ),
                    ReaderApiDocument(
                        id = "feed_updated_overlap",
                        title = "Feed Inside 2m Overlap",
                        category = "rss",
                        location = "feed",
                        publishedDate = kotlinx.serialization.json.JsonPrimitive(overlapFeedIso),
                        savedAt = overlapFeedIso,
                        updatedAt = overlapFeedIso,
                    ),
                ),
                archiveDocs = listOf(
                    ReaderApiDocument(
                        id = "arch_old_paged_keep",
                        title = "Old Paged Archive",
                        category = "article",
                        location = "archive",
                        savedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 90L * dayMs),
                        updatedAt = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 90L * dayMs),
                    ),
                    ReaderApiDocument(
                        id = "arch_new_recent",
                        title = "New Archive Within 4h",
                        category = "article",
                        location = "archive",
                        savedAt = recentArchIso,
                        updatedAt = recentArchIso,
                    ),
                ),
                otherDocs = listOf(
                    ReaderApiDocument(
                        id = "feed_moved_new",
                        title = "Feed Moved To New",
                        category = "rss",
                        location = "new",
                        updatedAt = recentArchIso,
                    ),
                    ReaderApiDocument(
                        id = "arch_moved_new",
                        title = "Archive Moved To New",
                        category = "article",
                        location = "new",
                        updatedAt = recentArchIso,
                    ),
                ),
            )
            val mcp = FakeBooksMcpApi(
                initialBooks = mutableListOf(
                    ReadwiseBook(
                        id = "rw_keep",
                        title = "Keep Book",
                        shelf = "later",
                        readerDocId = "book_keep",
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                preferences = prefs,
                readerApi = api,
                mcpApi = mcp,
                nowMs = { now },
            )
            val deletedLaterHtml = harness.downloadManager.articleHtmlFile("later_hard_deleted")
            com.epod.eink.storage.SafeKey.writeTextAtomically(deletedLaterHtml, "<p>Deleted</p>")
            val deletedBookEpub = harness.downloadManager.bookEpubFile("book_hard_deleted")
            com.epod.eink.storage.SafeKey.writeTextAtomically(deletedBookEpub, "deleted-epub")

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))

            // 1. No location=feed or location=archive head sweeps; single updatedAfter = lastSyncMs - 2m delta call instead
            assertTrue("Routine 24h sync must NOT call location=feed", api.listCalls.none { it.location == DocumentLocations.FEED })
            assertTrue("Routine 24h sync must NOT call location=archive", api.listCalls.none { it.location == DocumentLocations.ARCHIVE })
            assertEquals(1, api.listCalls.count { it.location == DocumentLocations.LATER })
            assertEquals(1, api.listCalls.count { it.category == "epub" })

            val deltaCalls = api.listCalls.filter { it.location == null && it.category == null }
            assertEquals(1, deltaCalls.size)
            assertFalse(deltaCalls[0].withHtmlContent)
            assertEquals(
                com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(lastSyncMs - 120_000L),
                deltaCalls[0].updatedAfter,
            )

            // 2. Later & Books are still full-swept so hard-deleted items and their cached files are pruned
            assertNotNull(docDao.getById("later_keep"))
            assertNull("Hard-deleted Later article must be pruned on routine 24h sync", docDao.getById("later_hard_deleted"))
            assertFalse(deletedLaterHtml.exists())

            assertNotNull(docDao.getById("book_keep"))
            assertNull("Hard-deleted Book must be pruned on routine 24h sync", docDao.getById("book_hard_deleted"))
            assertFalse(deletedBookEpub.exists())

            // 3. Feed & Archive preserve existing <horizon items, expire >horizon Feed (resetting exhaustion), prune moved-out items, and upsert recent delta updates
            assertNotNull(docDao.getById("feed_recent_keep"))
            assertNotNull(docDao.getById("feed_paged_old_keep"))
            assertNotNull(docDao.getById("feed_new_recent"))
            assertNotNull(docDao.getById("feed_updated_overlap"))
            assertNull("Expired unpaged >horizon Feed item must be pruned", docDao.getById("feed_expired_unpaged"))
            assertFalse("Expiring Feed item on routine 24h sync must reset feedHistoryExhausted", prefs.feedHistoryExhausted)
            assertNull("Feed item moved to new must be pruned", docDao.getById("feed_moved_new"))

            assertNotNull("Paged-in older Archive row must survive routine 24h sync", docDao.getById("arch_old_paged_keep"))
            assertNotNull(docDao.getById("arch_new_recent"))
            assertNull("Archive item moved to new must be pruned", docDao.getById("arch_moved_new"))
            assertEquals("cursor_keep_archive", prefs.archiveNextPageCursor)
            assertFalse(prefs.archiveHistoryExhausted)
            assertEquals(now, prefs.lastFullSyncEpochMs)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sessionOwnerTokenIsolation_wipesOutboxSessionsPrefsAndMcpSessionOnAccountSwitchAndChunksLargeMarkSeen() = runTest {
        val tempDir = Files.createTempDirectory("owner_isolation_test").toFile()
        try {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore("token_account_a")
            val prefs = InMemoryAppPreferences()
            prefs.setPostSessionsToFeed(true)
            prefs.persistedBookSessionJson = """{"docId":"book_a"}"""

            val initialDocs = (1..620).map { idx ->
                ReaderDocumentEntity(
                    id = "feed_a_$idx",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Account A Feed $idx",
                    isSeen = false,
                )
            }
            val docDao = InMemoryReaderDocumentDao(initialDocs)
            val outboxDao = InMemoryOutboxDao()

            // Verify ReadwiseMcpClient.clearSession() resets cached Mcp-Session-Id & handshake
            val seenAuthHeaders = ArrayList<String>()
            val seenSessionHeaders = ArrayList<String?>()
            var initHandshakeCount = 0
            val mcpCallFactory = okhttp3.Call.Factory { request ->
                val bodyBuffer = okio.Buffer()
                request.body?.writeTo(bodyBuffer)
                val bodyText = bodyBuffer.readUtf8()
                seenAuthHeaders.add(request.header("Authorization").orEmpty())
                seenSessionHeaders.add(request.header(com.epod.reader.api.ReadwiseMcpClient.HEADER_MCP_SESSION_ID))
                val isInit = bodyText.contains("\"method\":\"initialize\"")
                if (isInit) initHandshakeCount++
                val responseJson = when {
                    isInit -> """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}"""
                    bodyText.contains("notifications/initialized") -> "{}"
                    else -> """{"jsonrpc":"2.0","id":2,"result":{"structuredContent":{"results":[]}}}"""
                }
                object : okhttp3.Call {
                    override fun request(): okhttp3.Request = request
                    override fun execute(): okhttp3.Response = okhttp3.Response.Builder()
                        .request(request)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .header(
                            com.epod.reader.api.ReadwiseMcpClient.HEADER_MCP_SESSION_ID,
                            if (initHandshakeCount == 1) "sess-account-a" else "sess-account-b",
                        )
                        .body(
                            okhttp3.ResponseBody.Companion.run {
                                responseJson.toResponseBody(
                                    okhttp3.MediaType.Companion.run { "application/json".toMediaType() },
                                )
                            },
                        )
                        .build()
                    override fun enqueue(responseCallback: okhttp3.Callback) = error("unused")
                    override fun cancel() = Unit
                    override fun isExecuted(): Boolean = true
                    override fun isCanceled(): Boolean = false
                    override fun timeout(): okio.Timeout = okio.Timeout.NONE
                    override fun clone(): okhttp3.Call = this
                }
            }
            val realMcpClient = com.epod.reader.api.ReadwiseMcpClient(
                callFactory = mcpCallFactory,
                authStore = authStore,
                ioDispatcher = ioDispatcher,
            )
            realMcpClient.listBooks()
            assertEquals(1, initHandshakeCount)
            assertEquals("sess-account-a", seenSessionHeaders.last())

            val api = FakeReaderApi(validToken = "token_account_a")
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                outboxDao = outboxDao,
                preferences = prefs,
                networkMonitor = network,
                readerApi = api,
                mcpApi = FakeBooksMcpApi(),
            )
            val coordinator = SyncCoordinator(
                authStore = authStore,
                readerApi = api,
                booksMcpApi = realMcpClient,
                documentDao = docDao,
                outboxDao = outboxDao,
                downloadManager = harness.downloadManager,
                artworkRepository = harness.artworkRepository,
                preferences = prefs,
                networkMonitor = network,
                sessionTracker = harness.sessionTracker,
                ioDispatcher = ioDispatcher,
            )

            // Stamp Account A owner hash and batch-mark >600 articles seen offline (#11 chunking check)
            assertTrue(coordinator.ensureSessionOwnerIntegrity())
            org.junit.Assert.assertNotNull(prefs.sessionOwnerTokenHash)
            val accountAHash = prefs.sessionOwnerTokenHash
            coordinator.markArticlesSeen(initialDocs.map { it.id }, flushImmediately = false)
            assertEquals(620, outboxDao.getAllOrdered().size)
            assertTrue(docDao.getAll().all { it.isSeen })

            // Simulate sudden token replacement to Account B (e.g. interrupted sign-out / account switch)
            authStore.saveToken("token_account_b")
            network.setState(isConnected = true, isUnmeteredWifi = true)
            api.feedDocs = listOf(
                ReaderApiDocument(
                    id = "feed_b_1",
                    title = "Account B Doc",
                    category = "article",
                    location = "feed",
                ),
            )

            // Calling flushOutbox() under Account B must NEVER replay Account A's 620 MARK_SEEN mutations!
            assertFalse(coordinator.flushOutbox())
            assertTrue("Zero Account A mutations may be sent after token switch", api.bulkUpdateCalls.isEmpty())
            assertTrue("Account A outbox must be wiped", outboxDao.getAllOrdered().isEmpty())
            assertTrue("Account A documents must be wiped", docDao.getAll().isEmpty())
            assertFalse("postSessionsToFeed must reset to false on owner wipe", prefs.postSessionsToFeedFlow.value)
            org.junit.Assert.assertNull("persistedBookSessionJson must be wiped", prefs.persistedBookSessionJson)
            assertFalse(accountAHash == prefs.sessionOwnerTokenHash)

            // Subsequent syncAll() for Account B populates only Account B's catalog and re-handshakes MCP cleanly
            assertTrue(coordinator.syncAll(forceFullSync = true))
            assertEquals(listOf("feed_b_1"), docDao.getAll().map { it.id })
            assertEquals(2, initHandshakeCount)
            org.junit.Assert.assertNull(
                "Fresh MCP initialize handshake for Account B must not send Account A's Mcp-Session-Id",
                seenSessionHeaders[seenSessionHeaders.size - 3],
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncAll_seriesScanEmitsScanningLabelSkipsWtrProgressAutoDownloadAndBatchesRawSourceUrls() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("series_scan_batch_test").toFile()
        try {
            val now = 1_732_000_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val prefs = InMemoryAppPreferences().apply {
                sessionOwnerTokenHash = SyncCoordinator.hashSessionToken("valid_token")
                hasCompletedFeedBackfill = true
                hasCompletedTagsBackfill = true
                lastFullSyncEpochMs = now - 3_600_000L
                lastReaderSyncIso = com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - 3_600_000L)
            }
            val epub1Bytes = ReaderTestFixtures.minimalEpubBytes(
                title = "WTR Progress Book",
                seriesName = "Mistborn",
                seriesIndex = 1f,
                useEpub3Series = true,
            )
            val epub2Bytes = ReaderTestFixtures.minimalEpubBytes(
                title = "WTR Zero Book",
                seriesName = "Mistborn",
                seriesIndex = 2f,
                useEpub3Series = true,
            )
            val url1 = "https://s3.example.com/books/wtr_prog.epub"
            val url2 = "https://s3.example.com/books/wtr_zero.epub"

            val initialBooks = listOf(
                ReaderDocumentEntity(
                    id = "b_wtr_prog",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "WTR Progress Book",
                    readingProgress = 0.42f,
                    localCoverPath = "/covers/b1.png",
                    isDownloaded = false,
                    seriesMetadataScanned = false,
                ),
                ReaderDocumentEntity(
                    id = "b_wtr_zero",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "WTR Zero Book",
                    readingProgress = 0f,
                    localCoverPath = "/covers/b2.png",
                    isDownloaded = false,
                    seriesMetadataScanned = false,
                ),
            )
            val docDao = InMemoryReaderDocumentDao(initialBooks)
            assertTrue(docDao.getPendingAutoDownloadCandidates().isEmpty())

            val fetchByIdCalls = ArrayList<String>()
            val api = FakeReaderApi(
                validToken = "valid_token",
                epubDocs = listOf(
                    ReaderApiDocument(
                        id = "b_wtr_prog",
                        title = "WTR Progress Book",
                        category = "epub",
                        location = "later",
                        readingProgress = 0.42f,
                        rawSourceUrl = url1,
                        updatedAt = "2024-10-01T09:00:00Z",
                    ),
                    ReaderApiDocument(
                        id = "b_wtr_zero",
                        title = "WTR Zero Book",
                        category = "epub",
                        location = "later",
                        readingProgress = 0f,
                        rawSourceUrl = url2,
                        updatedAt = "2024-10-01T09:00:00Z",
                    ),
                ),
                binaryAssets = mutableMapOf(
                    url1 to epub1Bytes,
                    url2 to epub2Bytes,
                ),
                serveRangeFromBinaryAssets = true,
                onFetchDocumentHook = { fetchByIdCalls.add(it) },
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                authStore = authStore,
                documentDao = docDao,
                preferences = prefs,
                readerApi = api,
                nowMs = { now },
            )

            val observedMessages = ArrayList<String>()
            val collector = launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
                harness.syncCoordinator.syncProgressFlow.collect { prog ->
                    if (prog.active && prog.message.isNotEmpty()) {
                        observedMessages.add(prog.message)
                    }
                }
            }

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
            collector.cancel()

            // 1. Progress messages emit "Scanning book series…" and NEVER "Downloading Readwise books…"
            assertTrue("Expected 'Scanning book series…' progress message, saw $observedMessages", "Scanning book series…" in observedMessages)
            assertFalse("Must NOT emit 'Downloading Readwise books…' for series-only scans", "Downloading Readwise books…" in observedMessages)

            // 2. Single batched listAllDocuments(category="epub", withRawSourceUrl=true) used instead of N fetchDocumentById calls
            val epubBatchCalls = api.listCalls.filter { it.category == "epub" && it.withRawSourceUrl }
            assertEquals(1, epubBatchCalls.size)
            assertTrue("Expected 0 fetchDocumentById calls when batch preloaded URLs, got $fetchByIdCalls", fetchByIdCalls.isEmpty())

            // 3. WTR book with >0% progress is series-scanned via Range WITHOUT downloading full .epub
            val b1 = docDao.getById("b_wtr_prog")!!
            val b2 = docDao.getById("b_wtr_zero")!!
            assertTrue(b1.seriesMetadataScanned)
            assertTrue(b2.seriesMetadataScanned)
            assertEquals("Mistborn", b1.seriesName)
            assertEquals(1f, b1.seriesIndex!!, 0.001f)
            assertEquals("Mistborn", b2.seriesName)
            assertEquals(2f, b2.seriesIndex!!, 0.001f)
            assertFalse("Want to Read book with >0% progress must NOT auto-download .epub", b1.isDownloaded)
            assertFalse(b2.isDownloaded)

            // 4. When only 1 unscanned book needs a URL on incremental sync, batch epub list call is NOT triggered
            api.listCalls.clear()
            fetchByIdCalls.clear()
            docDao.upsert(
                ReaderDocumentEntity(
                    id = "b_wtr_single",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "Single Unscanned",
                    readingProgress = 0f,
                    localCoverPath = "/covers/b3.png",
                    isDownloaded = false,
                    seriesMetadataScanned = false,
                ),
            )
            val url3 = "https://s3.example.com/books/single.epub"
            api.docById["b_wtr_single"] = ReaderApiDocument(
                id = "b_wtr_single",
                title = "Single Unscanned",
                category = "epub",
                location = "later",
                rawSourceUrl = url3,
            )
            api.binaryAssets[url3] = epub1Bytes

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
            assertTrue(api.listCalls.none { it.category == "epub" })
            assertEquals(listOf("b_wtr_single"), fetchByIdCalls)
            assertTrue(docDao.getById("b_wtr_single")!!.seriesMetadataScanned)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
