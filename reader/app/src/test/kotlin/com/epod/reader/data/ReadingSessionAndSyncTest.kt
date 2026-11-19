package com.epod.reader.data

import com.epod.reader.api.BookSessionPayload
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.InMemoryAuthStore
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReaderApiDocument
import com.epod.reader.api.ReaderListResponse
import com.epod.reader.api.ReadwiseApiException
import com.epod.reader.api.ReadwiseBook
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.HtmlAndEpubParserTest
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.first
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

        // 4. Articles never start book sessions
        tracker.onArticleOpened()
        assertNull(tracker.activeDocId)
    }

    @Test
    fun syncCoordinator_reconcilesBooksAutoDownloadsDeduplicatesOutboxAndPrunesOnFinish() = runTest {
        val tempDir = Files.createTempDirectory("sync_test").toFile()
        try {
            var now = 1_700_000_000_000L
            val authStore = InMemoryAuthStore("valid_token")
            val docDao = InMemoryReaderDocumentDao()
            val outboxDao = InMemoryOutboxDao()
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true, postSessionsToFeed = true)
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val sampleEpubFile = File(tempDir, "fixture.epub")
            HtmlAndEpubParserTest.writeZip(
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
                    "cover.png" to HtmlAndEpubParserTest.makeValidPngHeader(240, 360),
                    "ch1.xhtml" to "<html><body><h1>Ch 1</h1><p>Body text.</p></body></html>".toByteArray(),
                ),
            )
            val sampleEpubBytes = sampleEpubFile.readBytes()
            val inlinePngBytes = HtmlAndEpubParserTest.makeValidPngHeader(200, 120)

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
                binaryAssets = mapOf(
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
            )
            val downloadManager = ContentDownloadManager(
                filesRootDir = File(tempDir, "files"),
                cacheRootDir = File(tempDir, "cache"),
                readerApi = fakeReaderApi,
                documentDao = docDao,
                artworkRepository = artworkRepo,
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
                nowMs = { now },
            )

            assertTrue(coordinator.syncAll())

            // Verify Later articles auto-downloaded (including inline image!), Archive stays uncached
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
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

private class FakeReaderApi(
    var laterDocs: List<ReaderApiDocument> = emptyList(),
    var archiveDocs: List<ReaderApiDocument> = emptyList(),
    var epubDocs: List<ReaderApiDocument> = emptyList(),
    val binaryAssets: Map<String, ByteArray> = emptyMap(),
) : ReaderApi {
    val updates = ArrayList<Triple<String, Float?, String?>>()

    override suspend fun verifyToken(token: String?): Boolean = true

    override suspend fun listDocuments(
        location: String?,
        category: String?,
        updatedAfter: String?,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
        pageCursor: String?,
    ): ReaderListResponse {
        val list = when {
            category == "epub" -> epubDocs
            location == "later" -> laterDocs
            location == "archive" -> archiveDocs
            else -> emptyList()
        }
        return ReaderListResponse(count = list.size, nextPageCursor = null, results = list)
    }

    override suspend fun listAllDocuments(
        location: String?,
        category: String?,
        updatedAfter: String?,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
        maxPages: Int,
    ): List<ReaderApiDocument> =
        listDocuments(location, category, updatedAfter, withHtmlContent, withRawSourceUrl, null).results

    override suspend fun fetchDocumentById(
        docId: String,
        withHtmlContent: Boolean,
        withRawSourceUrl: Boolean,
    ): ReaderApiDocument? =
        (laterDocs + archiveDocs + epubDocs).firstOrNull { it.id == docId }

    override suspend fun updateDocument(docId: String, readingProgress: Float?, location: String?) {
        updates.add(Triple(docId, readingProgress, location))
    }

    override suspend fun fetchRawBytes(url: String, maxBytes: Int): ByteArray =
        binaryAssets[url] ?: throw ReadwiseApiException(404, "Not found: $url")

    override suspend fun downloadToFile(url: String, destFile: File, resumePartFile: File): File {
        val bytes = fetchRawBytes(url)
        destFile.parentFile?.mkdirs()
        resumePartFile.writeBytes(bytes)
        resumePartFile.copyTo(destFile, overwrite = true)
        resumePartFile.delete()
        return destFile
    }
}

private class FakeBooksMcpApi(
    val initialBooks: MutableList<ReadwiseBook> = mutableListOf(),
) : BooksMcpApi {
    val createdBooks = ArrayList<ReadwiseBook>()
    val updatedShelves = ArrayList<Pair<String, String?>>()
    val recordedSessions = ArrayList<BookSessionPayload>()
    private var nextId = 500

    override suspend fun listBooks(shelf: String?, updatedAfter: String?): List<ReadwiseBook> =
        initialBooks.toList()

    override suspend fun createBook(title: String, author: String?, isbn: String?): ReadwiseBook {
        val created = ReadwiseBook(
            id = "created_${nextId++}",
            title = title,
            author = author,
            isbn = isbn,
            shelf = "currently_reading",
        )
        createdBooks.add(created)
        initialBooks.add(created)
        return created
    }

    override suspend fun updateBook(bookId: String, shelf: String?, pageCount: Int?): ReadwiseBook? {
        updatedShelves.add(bookId to shelf)
        val idx = initialBooks.indexOfFirst { it.id == bookId }
        if (idx >= 0) {
            val updated = initialBooks[idx].copy(
                shelf = shelf ?: initialBooks[idx].shelf,
                pageCount = pageCount ?: initialBooks[idx].pageCount,
            )
            initialBooks[idx] = updated
            return updated
        }
        return null
    }

    override suspend fun createSession(session: BookSessionPayload) {
        recordedSessions.add(session)
    }
}
