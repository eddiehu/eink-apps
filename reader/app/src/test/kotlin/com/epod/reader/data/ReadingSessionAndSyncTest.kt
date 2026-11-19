package com.epod.reader.data

import com.epod.eink.artwork.MonochromeLuminanceConverter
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
    fun monochromeLuminanceConverter_preservesExtremesAndCompositesAlphaOverWhite() {
        assertEquals(0, MonochromeLuminanceConverter.rgbToCarta1300Gray(0, 0, 0))
        assertEquals(255, MonochromeLuminanceConverter.rgbToCarta1300Gray(255, 255, 255))

        // Fully transparent black pixel must composite over white -> opaque #FFFFFF
        val transparentBlack = 0x00000000
        assertEquals(0xFFFFFFFF.toInt(), MonochromeLuminanceConverter.argbToMonochromeArgb(transparentBlack))

        // Opaque mid-gray stays grayscale with R == G == B and alpha == 0xFF
        val mid = MonochromeLuminanceConverter.argbToMonochromeArgb(0xFF4080C0.toInt())
        val a = mid ushr 24
        val r = (mid shr 16) and 0xFF
        val g = (mid shr 8) and 0xFF
        val b = mid and 0xFF
        assertEquals(0xFF, a)
        assertEquals(r, g)
        assertEquals(g, b)
    }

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

            val sampleEpubFile = File(tempDir, "fixture.epub")
            ReaderTestFixtures.writeZip(
                sampleEpubFile,
                mapOf(
                    "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>""".toByteArray(),
                    "content.opf" to """
                        <package version="3.0">
                          <metadata><dc:title>Book Started</dc:title></metadata>
                          <manifest>
                            <item id="cov" href="cover.png" media-type="image/png" properties="cover-image"/>
                            <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine><itemref idref="c1"/></spine>
                        </package>
                    """.trimIndent().toByteArray(),
                    "cover.png" to ReaderTestFixtures.makeValidPngHeader(240, 360),
                    "ch1.xhtml" to "<html><body><h1>Ch 1</h1><p>Body text.</p></body></html>".toByteArray(),
                ),
            )
            val sampleEpubBytes = sampleEpubFile.readBytes()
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

            val artworkRepo = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                readerApi = fakeReaderApi,
                ioDispatcher = ioDispatcher,
            )
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = fakeReaderApi,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
            )

            lateinit var coordinator: SyncCoordinator
            val sessionTracker = ReadingSessionTracker(nowMs = { now })
            coordinator = SyncCoordinator(
                authStore = authStore,
                readerApi = fakeReaderApi,
                booksMcpApi = fakeMcp,
                documentDao = docDao,
                outboxDao = outboxDao,
                downloadManager = downloadManager,
                artworkRepository = artworkRepo,
                preferences = prefs,
                networkMonitor = network,
                sessionTracker = sessionTracker,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )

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

            // Verify Active Books: excludes finished book & catalog-only book; auto-downloads started EPUB only!
            val activeBooks = docDao.observeActiveBooks().first()
            assertEquals(listOf("epub_started", "epub_unstarted"), activeBooks.map { it.id })
            val startedBook = activeBooks.first { it.id == "epub_started" }
            val unstartedBook = activeBooks.first { it.id == "epub_unstarted" }
            assertTrue("Started book must auto-download", startedBook.isDownloaded)
            assertNotNull("Embedded cover extracted as fallback", startedBook.localCoverPath)
            assertFalse("Unstarted 0% book must wait for tap", unstartedBook.isDownloaded)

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

            // Verify EPUB pruned immediately, book removed from active shelf, lazy createBook + session + finish flushed!
            assertFalse("Finished EPUB must be pruned from disk immediately", unstartedEpubFile.exists())
            assertEquals(listOf("epub_started"), docDao.observeActiveBooks().first().map { it.id })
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

            val epubFixture = File(tempDir, "book.epub")
            ReaderTestFixtures.writeZip(
                epubFixture,
                mapOf(
                    "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>""".toByteArray(),
                    "content.opf" to """
                        <package version="3.0">
                          <metadata><dc:title>Active Book</dc:title></metadata>
                          <manifest>
                            <item id="fig" href="fig.png" media-type="image/png"/>
                            <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                          </manifest>
                          <spine><itemref idref="c1"/></spine>
                        </package>
                    """.trimIndent().toByteArray(),
                    "fig.png" to ReaderTestFixtures.makeValidPngHeader(120, 120),
                    "ch1.xhtml" to "<html><body><p>Body</p><img src=\"fig.png\"/></body></html>".toByteArray(),
                ),
            )
            val epubBytes = epubFixture.readBytes()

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
            val artworkRepo = MonochromeArtworkRepository(
                coversDir = File(tempDir, "covers"),
                readerApi = api,
                ioDispatcher = ioDispatcher,
            )
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = api,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
            )
            val coordinator = SyncCoordinator(
                authStore = authStore,
                readerApi = api,
                booksMcpApi = mcp,
                documentDao = docDao,
                outboxDao = outboxDao,
                downloadManager = downloadManager,
                artworkRepository = artworkRepo,
                preferences = prefs,
                networkMonitor = network,
                sessionTracker = ReadingSessionTracker(nowMs = { now }),
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )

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

            // 4. Transient MCP error on FINISH_BOOK increments attemptCount without calling createBook or dropping
            mcp.failListBooksException = com.epod.reader.api.ReadwiseApiException(502, "MCP Bad Gateway")
            coordinator.markBookFinished("book_active")
            val pendingFinish = outboxDao.getAllOrdered().single { it.mutationType == MutationTypes.FINISH_BOOK }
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

            val validEpubFile = File(tempDir, "valid.epub")
            ReaderTestFixtures.writeZip(
                validEpubFile,
                mapOf(
                    "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>""".toByteArray(),
                    "content.opf" to """<package version="3.0"><metadata><dc:title>Refreshed</dc:title></metadata><manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>""".toByteArray(),
                    "c1.xhtml" to "<html><body><p>OK</p></body></html>".toByteArray(),
                ),
            )
            val validBytes = validEpubFile.readBytes()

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

            val artworkRepo = MonochromeArtworkRepository(File(tempDir, "covers"), apiWithExpiredUrl, ioDispatcher = ioDispatcher)
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = apiWithExpiredUrl,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
            )
            val coordinator = SyncCoordinator(
                authStore = authStore,
                readerApi = apiWithExpiredUrl,
                booksMcpApi = FakeBooksMcpApi(),
                documentDao = docDao,
                outboxDao = outboxDao,
                downloadManager = downloadManager,
                artworkRepository = artworkRepo,
                preferences = prefs,
                networkMonitor = network,
                sessionTracker = ReadingSessionTracker(nowMs = { now }),
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )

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
            val artworkRepo = MonochromeArtworkRepository(File(tempDir, "covers"), fakeApi, ioDispatcher = ioDispatcher)
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = fakeApi,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
            )
            val trackerProcess2 = ReadingSessionTracker(
                nowMs = { now },
                checkpointStore = SessionCheckpointStore.fromPreferences(sharedPrefs),
            )
            val coordinatorProcess2 = SyncCoordinator(
                authStore = authStore,
                readerApi = fakeApi,
                booksMcpApi = fakeMcp,
                documentDao = docDao,
                outboxDao = sharedOutbox,
                downloadManager = downloadManager,
                artworkRepository = artworkRepo,
                preferences = sharedPrefs,
                networkMonitor = network,
                sessionTracker = trackerProcess2,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )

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
            assertTrue(prefs.feedMarkSeenOnFlipFlow.value)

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
            val artworkRepo = MonochromeArtworkRepository(File(tempDir, "covers"), api, ioDispatcher = ioDispatcher)
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = api,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
            )
            val coordinator = SyncCoordinator(
                authStore = authStore,
                readerApi = api,
                booksMcpApi = FakeBooksMcpApi(),
                documentDao = docDao,
                outboxDao = outboxDao,
                downloadManager = downloadManager,
                artworkRepository = artworkRepo,
                preferences = prefs,
                networkMonitor = network,
                sessionTracker = ReadingSessionTracker(nowMs = { now }),
                ioDispatcher = ioDispatcher,
                nowMs = { now },
                onSignOutCallback = { signOutCancelledSchedule = true },
            )

            // 1. Full sync fetches Feed metadata-only with 90-day updatedAfter window
            assertTrue(coordinator.syncAll())
            val feedListCall = api.listCalls.first { it.location == DocumentLocations.FEED }
            assertFalse("Feed list must never request inline HTML", feedListCall.withHtmlContent)
            assertEquals(
                com.epod.reader.api.ReadwiseTimestamps.formatEpochMs(now - SyncCoordinator.FEED_SYNC_WINDOW_MS),
                feedListCall.updatedAfter,
            )

            // Feed items are ordered chronologically (feedPublishedAtMs ASC), never auto-downloaded, and >90d excluded
            val feedEntities = docDao.observeFeedArticles().first()
            assertEquals(
                listOf("feed_archive_backfill", "feed_unseen_older", "feed_already_seen", "feed_unseen_newer"),
                feedEntities.map { it.id },
            )
            assertNull("Feed items older than 90d in both published and saved time must be dropped", docDao.getById("feed_expired_120d"))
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

            // 4. Advance clock >90 days -> incremental sync evicts aged-out Feed rows & prunes any cached files, while fetching new Later content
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
                    savedAt = "2026-09-20T10:00:00Z",
                    updatedAt = "2026-09-20T10:00:00Z",
                ),
            )
            // Keep lastFullSyncEpochMs fresh so syncAll runs the incremental branch
            now += 95L * 24L * 3_600_000L
            prefs.lastFullSyncEpochMs = now - 3_600_000L
            assertTrue(coordinator.syncAll())
            assertEquals(1, api.listCalls.size)
            assertFalse("Incremental sync must pass withHtmlContent = false", api.listCalls[0].withHtmlContent)
            assertNull("Aged-out >90d local Feed item must be evicted on incremental sync", docDao.getById("feed_unseen_newer"))
            assertFalse("Evicted >90d Feed item's cached HTML must be pruned", downloadManager.articleHtmlFile("feed_unseen_newer").exists())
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
            assertFalse(prefs.animateGifsFlow.value)
            prefs.setAnimateGifs(true)
            assertTrue(prefs.animateGifsFlow.value)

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
            val artworkRepo = MonochromeArtworkRepository(File(tempDir, "covers"), api, ioDispatcher)
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = api,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )
            com.epod.eink.storage.SafeKey.writeTextAtomically(
                downloadManager.articleHtmlFile("later_v2_existing"),
                "<p>Pinned later body</p>",
            )
            docDao.upsert(
                existingLater.copy(localContentPath = downloadManager.articleHtmlFile("later_v2_existing").absolutePath),
            )

            val coordinator = SyncCoordinator(
                authStore = authStore,
                readerApi = api,
                booksMcpApi = FakeBooksMcpApi(),
                documentDao = docDao,
                outboxDao = outboxDao,
                downloadManager = downloadManager,
                artworkRepository = artworkRepo,
                preferences = prefs,
                networkMonitor = network,
                sessionTracker = ReadingSessionTracker(nowMs = { now }),
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )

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
            val unstartedBookCover = artworkRepo.cachedCoverFileFor("book_0pct_stale")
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
            val artworkRepo = MonochromeArtworkRepository(File(tempDir, "covers"), api, ioDispatcher)
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = api,
                documentDao = docDao,
                artworkRepository = artworkRepo,
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )
            val coordinator = SyncCoordinator(
                authStore = authStore,
                readerApi = api,
                booksMcpApi = FakeBooksMcpApi(),
                documentDao = docDao,
                outboxDao = outboxDao,
                downloadManager = downloadManager,
                artworkRepository = artworkRepo,
                preferences = prefs,
                networkMonitor = network,
                sessionTracker = ReadingSessionTracker(nowMs = { now }),
                ioDispatcher = ioDispatcher,
                nowMs = { now },
            )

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
}
