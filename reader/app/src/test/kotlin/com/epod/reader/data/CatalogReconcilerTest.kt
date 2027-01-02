package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.DefaultBackendRegistry
import com.epod.reader.backends.api.RangeBytesResult
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BulkMutationOutcome
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBook
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.SaveUrlMetadata
import com.epod.reader.backends.model.SavedRemoteDoc
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.backends.model.buildSaveUrlOutboxDocId
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.eink.testutil.FakeNetworkMonitor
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.CatalogReconciler
import com.epod.reader.data.sync.SyncCoordinator


@OptIn(ExperimentalCoroutinesApi::class)
class CatalogReconcilerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun catalogReconcilerAndDownloadManager_persistSanitizedSourceUrlWithFallbacks() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("source_url_test")
        val now = 1_750_200_000_000L
        val docDao = InMemoryReaderDocumentDao()
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = "art_direct_src",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    sourceUrl = "https://blog.example.com/direct",
                    title = "Direct Source",
                    htmlContent = "<p>Body 1</p>",
                    remoteUpdatedAtMs = IsoTimestamps.parseEpochMs("2025-06-16T10:00:00Z"),
                ),
                testNormalizedDocument(
                    remoteId = "art_unsafe_url",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    sourceUrl = "javascript:alert(1)",
                    title = "Unsafe URL",
                    htmlContent = "<p>Body 2</p>",
                    remoteUpdatedAtMs = IsoTimestamps.parseEpochMs("2025-06-16T10:00:00Z"),
                ),
            ),
            docById = mutableMapOf(
                "art_backfill_src" to testNormalizedDocument(
                    remoteId = "art_backfill_src",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.ARCHIVE,
                    sourceUrl = "https://example.org/original-post",
                    title = "Backfilled Source",
                    htmlContent = "<p>Fetched body</p>",
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            preferences = prefs,
            laterBackend = laterBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))
        assertEquals("https://blog.example.com/direct", docDao.getById("art_direct_src")?.sourceUrl)
        assertNull(docDao.getById("art_unsafe_url")?.sourceUrl)

        // Subsequent sync where remote omits sourceUrl retains local sourceUrl
        laterBackend.laterDocs = listOf(
            testNormalizedDocument(
                remoteId = "art_direct_src",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.LATER,
                sourceUrl = null,
                title = "Direct Source",
                htmlContent = "<p>Body 1 updated</p>",
                remoteUpdatedAtMs = now + 10_000L,
            ),
        )
        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
        assertEquals("https://blog.example.com/direct", docDao.getById("art_direct_src")?.sourceUrl)

        // backfillMissingSourceUrl updates blank DB row cleanly
        val missingEntity = ReaderDocumentEntity(
            id = "art_backfill_src",
            tabSlot = TabSlot.LATER.name,
            accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
            remoteId = "art_backfill_src",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Backfilled Source",
            sourceUrl = null,
        )
        docDao.upsert(missingEntity)
        val resolved = harness.downloadManager.backfillMissingSourceUrl(missingEntity)
        assertEquals("https://example.org/original-post", resolved)
        assertEquals("https://example.org/original-post", docDao.getById("art_backfill_src")?.sourceUrl)
    }

    @Test
    fun catalogReconciler_crossTabMoveToLaterGuardAndIsFullTextFetchedPreservation() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("cross_tab_full_text_guard")
        val now = 1_760_050_000_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val feedBackend = FakeFeedBackend(
            capabilities = com.epod.reader.testutil.TEST_READWISE_FEED_CAPS.copy(
                supportsManualFullTextFetch = true,
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            feedBackend = feedBackend,
            nowMs = { now },
        )

        // 1. Seed a doc already moved to LATER locally + an offline FEED doc with pending MOVE_TO_LATER outbox
        val movedInLater = ReaderDocumentEntity(
            id = "doc_moved_later",
            tabSlot = TabSlot.LATER.name,
            accountId = acc.id.value,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Already In Later",
        )
        val fullTextFile = harness.downloadManager.articleHtmlFile("doc_rss_fulltext").apply {
            parentFile?.mkdirs()
            writeText("<article><p>Complete full text fetched from source website.</p></article>")
        }
        val rssWithFullText = ReaderDocumentEntity(
            id = "doc_rss_fulltext",
            tabSlot = TabSlot.FEED.name,
            accountId = acc.id.value,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed With Full Text",
            isDownloaded = true,
            localContentPath = fullTextFile.absolutePath,
            isFullTextFetched = true,
            charCount = 500,
            wordCount = 90,
            readingMinutes = 1,
            remoteUpdatedAtMs = 1_000L,
        )
        val pendingMoveId = "doc_pending_move"
        docDao.upsertAll(listOf(movedInLater, rssWithFullText))
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                docId = pendingMoveId,
                mutationType = MutationTypes.MOVE_TO_LATER,
                payloadJson = "{}",
                createdAtMs = now,
            ),
        )

        // Routine RSS feed sync delivers excerpts (!isFullTextContent) including movedInLater, pendingMoveId, and rssWithFullText
        feedBackend.feedDocs = listOf(
            testNormalizedDocument(
                remoteId = "doc_moved_later",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Should Be Skipped By FEED",
                htmlContent = "<p>Excerpt</p>",
                isFullTextContent = false,
                publishedAtMs = now - 1_000L,
                remoteUpdatedAtMs = now,
            ),
            testNormalizedDocument(
                remoteId = pendingMoveId,
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Also Skipped By Pending Move",
                htmlContent = "<p>Excerpt</p>",
                isFullTextContent = false,
                publishedAtMs = now - 1_000L,
                remoteUpdatedAtMs = now,
            ),
            testNormalizedDocument(
                remoteId = "doc_rss_fulltext",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Feed With Full Text",
                htmlContent = "<p>Short RSS snippet only.</p>",
                isFullTextContent = false,
                wordCount = 4,
                readingMinutes = 1,
                publishedAtMs = now - 1_000L,
                remoteUpdatedAtMs = now,
            ),
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))

        // Cross-tab MOVE_TO_LATER guards prevented overwriting LATER doc or re-adding pendingMoveId to FEED
        assertEquals(TabSlot.LATER.name, docDao.getById("doc_moved_later")?.tabSlot)
        assertNull(docDao.getById(pendingMoveId))

        // RSS sync did NOT clobber full-text disk HTML or downgrade isFullTextFetched/charCount
        val keptFullText = docDao.getById("doc_rss_fulltext")!!
        assertTrue(keptFullText.isFullTextFetched)
        assertTrue(keptFullText.isDownloaded)
        assertEquals(500, keptFullText.charCount)
        assertEquals(90, keptFullText.wordCount)
        assertTrue(fullTextFile.readText().contains("Complete full text fetched from source website."))
    }

    @Test
    fun syncAll_scansLocalEpubSeriesAndSniffsUnscanned0PercentBookWith403Refresh() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("series_sync_scan_test")
        val now = 1_760_200_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val localEpubBytes = ReaderTestFixtures.minimalEpubBytes(
            title = "Local Dune",
            author = "Frank Herbert",
            seriesName = "Dune Chronicles",
            seriesIndex = 1f,
        )
        val remoteEpubBytes = ReaderTestFixtures.minimalEpubBytes(
            title = "Remote Dune Messiah",
            author = "Frank Herbert",
            seriesName = "Dune Chronicles",
            seriesIndex = 2f,
            useEpub3Series = true,
        )
        val expiredUrl = "https://s3.example.com/books/expired_messiah.epub"
        val freshUrl = "https://s3.example.com/books/fresh_messiah.epub"

        val localBook = ReaderDocumentEntity(
            id = "b_local",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "b_local",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Local Dune",
            author = "Frank Herbert",
            isDownloaded = true,
            localCoverPath = "/covers/b_local.v2.png",
            seriesMetadataScanned = false,
        )
        val docDao = InMemoryReaderDocumentDao(listOf(localBook))
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(freshUrl to remoteEpubBytes),
            serveRangeFromBinaryAssets = true,
            fetchRangeHandler = { url, rangeHeader, maxBytes, account, includeAuth ->
                if (url == expiredUrl) {
                    throw BackendException.PermanentProtocol(403, "Expired URL")
                }
                FakeAssetDownloader(
                    binaryAssets = mutableMapOf(freshUrl to remoteEpubBytes),
                    serveRangeFromBinaryAssets = true,
                ).fetchRangeBytes(url, rangeHeader, maxBytes, account, includeAuth)
            },
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = "b_local",
                    title = "Local Dune",
                    author = "Frank Herbert",
                    shelf = NormalizedBookShelf.CURRENTLY_READING,
                ),
                testNormalizedBook(
                    remoteDocId = "b_remote_wtr",
                    title = "Remote Dune Messiah",
                    author = "Frank Herbert",
                    shelf = NormalizedBookShelf.WANT_TO_READ,
                    rawDownloadUrl = expiredUrl,
                ),
            ),
            rawDownloadUrlByDocId = mutableMapOf("b_remote_wtr" to freshUrl),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            assetDownloader = assetDownloader,
            booksBackend = booksBackend,
            nowMs = { now },
        )
        val localFile = harness.downloadManager.bookEpubFile("b_local").apply {
            parentFile?.mkdirs()
            writeBytes(localEpubBytes)
        }
        docDao.upsert(localBook.copy(localContentPath = localFile.absolutePath))

        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))

        val scannedLocal = docDao.getById("b_local")!!
        assertTrue(scannedLocal.seriesMetadataScanned)
        assertEquals("Dune Chronicles", scannedLocal.seriesName)
        assertEquals(1f, scannedLocal.seriesIndex!!, 0.001f)

        val sniffedRemote = docDao.getById("b_remote_wtr")!!
        assertTrue(sniffedRemote.seriesMetadataScanned)
        assertEquals("Dune Chronicles", sniffedRemote.seriesName)
        assertEquals(2f, sniffedRemote.seriesIndex!!, 0.001f)
        assertFalse("WTR book sniffed via Range must NOT be downloaded locally", sniffedRemote.isDownloaded)
        assertTrue("Expired 403 URL must trigger 1 refreshBookDownloadUrl call", "b_remote_wtr" in booksBackend.refreshedUrlDocIds)
    }

    @Test
    fun syncAll_reconcileBooksCatalogPrunesDeletedBooksWithin24hWhilePreservingOutboxAndIncrementalArticles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("reconcile_books_24h_test")
        val now = 1_760_300_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.FEED to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 3_600_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L)),
                TabSlot.LATER to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 3_600_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L)),
                TabSlot.BOOKS to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 3_600_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L)),
            ),
        )
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "book_keep",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = accId,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    title = "Keep Book",
                ),
                ReaderDocumentEntity(
                    id = "book_deleted_remotely",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = accId,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.ARCHIVE,
                    shelf = "finished",
                    title = "Deleted Ghost",
                ),
                ReaderDocumentEntity(
                    id = "later_unchanged",
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Keep Later",
                ),
            ),
        )
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend(
            books = listOf(testNormalizedBook(remoteDocId = "book_keep", title = "Keep Book")),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            preferences = prefs,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, reconcileBooksCatalog = true))
        assertTrue("reconcileBooksCatalog=true must force full sweep on BOOKS", booksBackend.syncCalls.single().third)
        assertFalse("reconcileBooksCatalog=true must keep LATER incremental", laterBackend.syncCalls.single().forceFullSync)
        assertNotNull(docDao.getById("book_keep"))
        assertNull("Deleted book must be pruned when authoritative snapshot arrives", docDao.getById("book_deleted_remotely"))
        assertNotNull("Incremental LATER article must remain intact", docDao.getById("later_unchanged"))
    }

    @Test
    fun syncAll_incrementalNewEpubInDeltaAutomaticallySweepsAndPrunesOldDuplicate() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("new_epub_delta_sweep_test")
        val server = MockWebServer()
        val okHttp = OkHttpClient()
        server.start()
        try {
            val now = DEFAULT_TEST_NOW_MS
            val baseUrl = server.url("").toString().trimEnd('/')
            val readwiseAcc = InMemoryAccountStore.readwiseLegacyRecord()
            val accId = readwiseAcc.id.value
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.BOOKS to TabSyncState(
                        accountId = accId,
                        lastSyncEpochMs = now - 3_600_000L,
                        lastFullSyncEpochMs = now - 3_600_000L,
                        lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L),
                        backfillCompleted = true,
                    ),
                ),
            )
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = "old_dup",
                        tabSlot = TabSlot.BOOKS.name,
                        accountId = accId,
                        remoteId = "old_dup",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.LATER,
                        title = "Old Duplicate",
                    ),
                ),
            )

            val listPaths = CopyOnWriteArrayList<String>()
            val mcpSeq = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.startsWith("/api/v3/list/") && path.contains("updatedAfter=") -> {
                            listPaths.add(path)
                            MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "count": 1,
                                  "nextPageCursor": null,
                                  "results": [
                                    {"id":"new_replacement","url":"https://read.io/new","title":"Wind and Truth","author":"Brandon Sanderson","category":"epub","location":"later","raw_source_url":"https://s3.example.com/new.epub"}
                                  ]
                                }
                                """.trimIndent(),
                            )
                        }
                        path.startsWith("/api/v3/list/") && path.contains("category=epub") -> {
                            listPaths.add(path)
                            MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "count": 1,
                                  "nextPageCursor": null,
                                  "results": [
                                    {"id":"new_replacement","url":"https://read.io/new","title":"Wind and Truth","author":"Brandon Sanderson","category":"epub","location":"later","raw_source_url":"https://s3.example.com/new.epub"}
                                  ]
                                }
                                """.trimIndent(),
                            )
                        }
                        path == "/mcp" -> {
                            when (mcpSeq.getAndIncrement()) {
                                0 -> MockResponse().setResponseCode(200)
                                    .addHeader("Mcp-Session-Id", "sess_new_epub")
                                    .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}""")
                                1 -> MockResponse().setResponseCode(202)
                                else -> MockResponse().setResponseCode(200)
                                    .setBody("""{"jsonrpc":"2.0","id":2,"result":{"structuredContent":{"books":[{"id":"9002","reader_doc_id":"new_replacement","title":"Wind and Truth","author":"Brandon Sanderson","status":"want_to_read"}]}}}""")
                            }
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val accountStore = InMemoryAccountStore.singleAccount(readwiseAcc, TabSlot.BOOKS)
            accountStore.setAccountExtrasJson(readwiseAcc.id, """{"favoriteTagBackfillV1Done":true}""")
            val registry = DefaultBackendRegistry(
                callFactory = okHttp,
                credentialsUpdater = AccountCredentialsUpdater { _, _, _ -> true },
                accountExtrasStore = accountStore,
                readwiseBaseUrl = baseUrl,
                readwiseMcpUrl = "$baseUrl/mcp",
                nowMs = { now },
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = prefs,
                backendRegistry = registry,
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, reconcileBooksCatalog = false))
            assertEquals(2, listPaths.size)
            assertTrue(listPaths[0].contains("updatedAfter="))
            assertTrue(listPaths[1].contains("category=epub"))
            assertNull(docDao.getById("old_dup"))
            assertNotNull(docDao.getById("new_replacement"))
        } finally {
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test
    fun syncAll_truncatedBooksCatalogPreservesUnseenLocalBooks() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("truncated_books_test")
        val now = 1_760_500_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "book_unseen_page2",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = accId,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    title = "Unseen Beyond Cap",
                ),
            ),
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(testNormalizedBook(remoteDocId = "book_visible", title = "Visible Book")),
            isTruncatedOverride = true,
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
            documentDao = docDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            booksBackend = booksBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
        assertNotNull("Truncated snapshot must preserve unseen local book", docDao.getById("book_unseen_page2"))
        assertNotNull(docDao.getById("book_visible"))
    }

    @Test
    fun downloadDocumentNowAndAutoDownloads_purgeConfirmed404GhostWhileKeepingBlankUrlBook() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("book_404_ghost_purge_test")
        val now = 1_760_600_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val validEpubBytes = ReaderTestFixtures.minimalEpubBytes("Valid Book")
        val validUrl = "https://s3.example.com/books/valid.epub"
        val expired403Url = "https://s3.example.com/books/expired403.epub"

        val ghost404 = ReaderDocumentEntity(
            id = "book_404_ghost",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "book_404_ghost",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Ghost 404 Book",
        )
        val blankUrlBook = ReaderDocumentEntity(
            id = "book_blank_url",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "book_blank_url",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Blank URL Book",
        )
        val expired403Ghost = ReaderDocumentEntity(
            id = "book_403_then_404",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "book_403_then_404",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Expired 403 Ghost",
        )
        val validReading = ReaderDocumentEntity(
            id = "book_valid_reading",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "book_valid_reading",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Valid Reading Book",
            localCoverPath = "/covers/valid.v2.png",
        )

        val docDao = InMemoryReaderDocumentDao(listOf(ghost404, blankUrlBook, validReading))
        val outboxDao = InMemoryOutboxDao()
        outboxDao.insert(
            OutboxMutationEntity(
                id = 1L,
                tabSlot = TabSlot.BOOKS.name,
                accountId = accId,
                docId = "book_404_ghost",
                mutationType = MutationTypes.UPDATE_PROGRESS,
                payloadJson = """{"readingProgress":0.25}""",
                createdAtMs = now - 500L,
            ),
        )
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(validUrl to validEpubBytes),
            failDownloadStatusByUrl = mutableMapOf(expired403Url to 403),
        )
        val booksBackend = FakeBooksBackend(
            deletedRemoteIds = mutableSetOf("book_404_ghost", "book_403_then_404", "auto_404_ghost"),
            rawDownloadUrlByDocId = mutableMapOf(
                "book_blank_url" to "   ",
                "book_valid_reading" to validUrl,
            ),
        )
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.BOOKS to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 3_600_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L)),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = prefs,
            assetDownloader = assetDownloader,
            booksBackend = booksBackend,
            nowMs = { now },
        )
        val ghostCover = File(harness.coversDir, "book_404_ghost.v2.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }

        // 1. Confirmed 404 (BackendException.Deleted) throws Deleted and purges row, outbox & cover
        val deletedErr = runCatching { harness.syncCoordinator.downloadDocumentNow("book_404_ghost") }.exceptionOrNull()
        assertTrue("Expected BackendException.Deleted, got $deletedErr", deletedErr is BackendException.Deleted)
        assertNull(docDao.getById("book_404_ghost"))
        assertTrue(outboxDao.getAllOrdered().none { it.docId == "book_404_ghost" })
        assertFalse(ghostCover.exists())

        // 2. Existing doc with blank rawDownloadUrl throws PermanentProtocol(404) and preserves SQLite row
        val blankErr = runCatching { harness.syncCoordinator.downloadDocumentNow("book_blank_url") }.exceptionOrNull()
        assertTrue(blankErr is BackendException.PermanentProtocol)
        assertEquals(404, (blankErr as BackendException.PermanentProtocol).statusCode)
        assertNotNull("Book existing remotely with blank URL must NOT be purged", docDao.getById("book_blank_url"))

        // 3. Expired pre-signed URL (403) followed by BackendException.Deleted propagates Deleted
        val refresh403Err = runCatching {
            harness.downloadManager.downloadBookEpub(expired403Ghost, preloadedRawSourceUrl = expired403Url)
        }.exceptionOrNull()
        assertTrue(refresh403Err is BackendException.Deleted)

        // 4. runTabAutoDownloads during syncAll purges deleted READING book and continues downloading other books
        val autoDeleteGhost = ReaderDocumentEntity(
            id = "auto_404_ghost",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "auto_404_ghost",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Auto 404 Ghost",
        )
        docDao.upsert(autoDeleteGhost)
        val autoGhostCover = File(harness.coversDir, "auto_404_ghost.v2.png").apply {
            writeBytes(byteArrayOf(9, 8, 7))
        }
        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, reconcileBooksCatalog = false))
        assertNull("Auto-download 404 ghost must be purged", docDao.getById("auto_404_ghost"))
        assertFalse(autoGhostCover.exists())
        assertTrue("Sibling READING book must still finish auto-downloading", docDao.getById("book_valid_reading")!!.isDownloaded)
    }

    @Test
    fun syncAll_booksTransitionsArchivedBooksToWantToReadAndReadingResolvingLaterAndAutoDownload() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("book_shelf_transition_test")
        val now = 1_760_700_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val epubUrl = "https://s3.example.com/books/reopened.epub"
        val epubBytes = ReaderTestFixtures.minimalEpubBytes("Reopened Book")
        val archivedReading = ReaderDocumentEntity(
            id = "b_reopen",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "b_reopen",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            title = "Reopened Book",
            readingProgress = 1f,
            remoteUpdatedAtMs = now - 60_000L,
        )
        val docDao = InMemoryReaderDocumentDao(listOf(archivedReading))
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = "b_reopen",
                    shelf = NormalizedBookShelf.CURRENTLY_READING,
                    location = NormalizedArticleLocation.LATER,
                    title = "Reopened Book",
                    rawDownloadUrl = epubUrl,
                    readingProgress = 0.1f,
                    remoteUpdatedAtMs = now,
                ),
            ),
        )
        val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(epubUrl to epubBytes))
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            assetDownloader = assetDownloader,
            booksBackend = booksBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))
        val updated = docDao.getById("b_reopen")!!
        assertEquals(DocumentLocations.LATER, updated.location)
        assertEquals(BookStatus.READING.mcpShelf, updated.shelf)
        assertTrue("Reopened READING book must auto-download EPUB", updated.isDownloaded)
    }

    @Test
    fun reconcileNewlySavedLaterDocument_abortsSafelyWithoutMutatingDbOrFilesWhenDisconnectInvalidatesEpochMidFlight() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("save_url_midflight_disconnect_test")
        val now = 1_760_500_000_000L
        val backingDocDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val fetchEntered = CompletableDeferred<Unit>()
        val allowFetchReturn = CompletableDeferred<Unit>()
        val laterBackend = FakeLaterBackend(
            saveUrlHandler = { url -> SavedRemoteDoc("doc_signout", url) },
            docById = mutableMapOf(
                "doc_signout" to testNormalizedDocument(
                    remoteId = "doc_signout",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Midflight Disconnect",
                    sourceUrl = "https://new.example.com/signout",
                    htmlContent = "<p>Should not be saved</p>",
                ),
            ),
            onFetchDocumentHook = { docId ->
                if (docId == "doc_signout") {
                    fetchEntered.complete(Unit)
                    allowFetchReturn.await()
                }
            },
        )

        var trackUpserts = false
        val upsertsAfterDisconnect = ArrayList<String>()
        val spyDocDao = object : ReaderDocumentDao by backingDocDao {
            override suspend fun upsert(entity: ReaderDocumentEntity) {
                if (trackUpserts) upsertsAfterDisconnect.add(entity.id)
                backingDocDao.upsert(entity)
            }

            override suspend fun upsertAll(entities: List<ReaderDocumentEntity>) {
                if (trackUpserts) upsertsAfterDisconnect.addAll(entities.map { it.id })
                backingDocDao.upsertAll(entities)
            }
        }
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = backingDocDao,
            outboxDao = outboxDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            laterBackend = laterBackend,
            nowMs = { now },
        )
        val coordinator = SyncCoordinator(
            accountStore = harness.accountStore,
            backendRegistry = harness.backendRegistry,
            tabSyncStateStore = harness.preferences,
            documentDao = spyDocDao,
            outboxDao = outboxDao,
            downloadManager = harness.downloadManager,
            artworkRepository = harness.artworkRepository,
            preferences = harness.preferences,
            networkMonitor = harness.networkMonitor,
            sessionTracker = harness.sessionTracker,
            ioDispatcher = ioDispatcher,
            nowMs = { now },
        )

        val saveJob = launch {
            coordinator.saveExternalUrlToLater("https://new.example.com/signout")
        }
        fetchEntered.await()

        trackUpserts = true
        val disconnectJob = launch {
            coordinator.disconnectTab(TabSlot.LATER)
        }
        runCurrent()

        allowFetchReturn.complete(Unit)
        saveJob.join()
        disconnectJob.join()

        assertTrue(
            "Must not upsert after disconnectTab invalidated epoch: $upsertsAfterDisconnect",
            upsertsAfterDisconnect.isEmpty(),
        )
        assertTrue(backingDocDao.getAll().isEmpty())
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertFalse(harness.downloadManager.articleHtmlFile("doc_signout").exists())
    }

    @Test
    fun `reconciler preserves local progress when remote progress unsupported and applies authoritative unread and starred sets`() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("reconciler_auth_sets_test")
        val acc = AccountRecord(
            id = AccountId("fb_reconcile"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "fb@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
        )
        val a1Id = buildLocalDocId(acc, "101")
        val a2Id = buildLocalDocId(acc, "102")
        val remainId = buildLocalDocId(acc, "103")
        val pendingId = buildLocalDocId(acc, "104")

        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = a1Id,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "101",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "A1",
                    isSeen = true,
                    isFavorite = true,
                    readingProgress = 0.65f,
                    remoteUpdatedAtMs = 5_000L,
                ),
                ReaderDocumentEntity(
                    id = remainId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "103",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Omitted Local Row",
                    isSeen = false,
                    isFavorite = false,
                    readingProgress = 0.30f,
                    remoteUpdatedAtMs = 4_000L,
                ),
                ReaderDocumentEntity(
                    id = pendingId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "104",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Pending Outbox Row",
                    isSeen = false,
                    isFavorite = false,
                    remoteUpdatedAtMs = 4_000L,
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()
        outboxDao.insertAll(
            listOf(
                OutboxMutationEntity(
                    id = 1L,
                    tabSlot = TabSlot.FEED.name,
                    accountId = acc.id.value,
                    docId = pendingId,
                    mutationType = MutationTypes.MARK_UNSEEN,
                    payloadJson = "{}",
                    createdAtMs = 10_000L,
                ),
                OutboxMutationEntity(
                    id = 2L,
                    tabSlot = TabSlot.FEED.name,
                    accountId = acc.id.value,
                    docId = pendingId,
                    mutationType = MutationTypes.SET_FAVORITE,
                    payloadJson = """{"isFavorite":false}""",
                    createdAtMs = 10_001L,
                ),
            ),
        )
        val accountStore = InMemoryAccountStore(
            com.epod.reader.backends.auth.AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(acc),
                tabBindings = mapOf(TabSlot.FEED to acc.id),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = docDao,
            outboxDao = outboxDao,
        )
        val reconciler = CatalogReconciler(
            downloadManager = harness.downloadManager,
            nowMs = harness.nowMs,
        )

        val incomingA1 = NormalizedDocument(
            remoteId = "101",
            tabSlot = TabSlot.FEED,
            location = NormalizedArticleLocation.FEED,
            title = "A1 Updated",
            readingProgress = 0f,
            isSeen = true, // overridden by authoritativeUnreadRemoteIds
            isFavorite = true, // overridden by authoritativeStarredRemoteIds
            remoteUpdatedAtMs = 5_000L, // equal timestamp would normally not overwrite!
        )
        val incomingA2 = NormalizedDocument(
            remoteId = "102",
            tabSlot = TabSlot.FEED,
            location = NormalizedArticleLocation.FEED,
            title = "A2 New",
            isSeen = true,
            isFavorite = true,
            remoteUpdatedAtMs = 6_000L,
        )

        reconciler.reconcileArticlesForTab(
            documentDao = docDao,
            outboxDao = outboxDao,
            tabSlot = TabSlot.FEED,
            account = acc,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = listOf(incomingA1, incomingA2),
                authoritativeLocations = emptySet(),
                authoritativeUnreadRemoteIds = setOf("101"),
                authoritativeStarredRemoteIds = setOf("102", "103", "104"),
            ),
            feedCutoffMs = 0L,
            supportsRemoteProgressSync = false,
        )

        val savedA1 = docDao.getById(a1Id)!!
        assertEquals(0.65f, savedA1.readingProgress, 0.0001f)
        assertFalse(savedA1.isSeen)
        assertFalse(savedA1.isFavorite)

        val savedA2 = docDao.getById(a2Id)!!
        assertTrue(savedA2.isSeen)
        assertTrue(savedA2.isFavorite)

        val savedRemain = docDao.getById(remainId)!!
        assertTrue(savedRemain.isSeen)
        assertTrue(savedRemain.isFavorite)
        assertEquals(0.30f, savedRemain.readingProgress, 0.0001f)

        val savedPending = docDao.getById(pendingId)!!
        assertFalse(savedPending.isSeen) // pending MARK_UNSEEN preserved over authoritativeUnreadRemoteIds
        assertFalse(savedPending.isFavorite) // pending SET_FAVORITE(false) preserved
    }

    @Test
    fun catalogReconciler_supportsManualFullTextFetchDefaultsFalse_andIncrementalLaterTransitionsOmittedRows() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("reconciler_fulltext_and_later_transition")
        val now = 1_760_000_000_000L
        val fbAcc = AccountRecord(
            id = AccountId("fb_reconcile"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "fb@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
        )
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore(
                com.epod.reader.backends.auth.AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(fbAcc),
                    tabBindings = mapOf(TabSlot.LATER to fbAcc.id),
                ),
            ),
            documentDao = docDao,
            outboxDao = outboxDao,
            nowMs = { now },
        )
        val reconciler = CatalogReconciler(
            downloadManager = harness.downloadManager,
            nowMs = harness.nowMs,
        )

        // 1. supportsManualFullTextFetch=true -> null htmlContent starts with isFullTextFetched=false; false -> true
        val nullHtmlPage = NormalizedDocument(
            remoteId = "page_null_1",
            tabSlot = TabSlot.LATER,
            location = NormalizedArticleLocation.LATER,
            title = "New Feedbin Page Without Inline Body",
            htmlContent = null,
        )
        val singleFeedbin = reconciler.reconcileSingleArticle(
            account = fbAcc,
            tabSlot = TabSlot.LATER,
            remote = nullHtmlPage,
            local = null,
            supportsRemoteProgressSync = false,
            supportsManualFullTextFetch = true,
        )
        assertFalse(singleFeedbin.isFullTextFetched)
        val singleReadwise = reconciler.reconcileSingleArticle(
            account = fbAcc,
            tabSlot = TabSlot.LATER,
            remote = nullHtmlPage,
            local = null,
            supportsRemoteProgressSync = true,
            supportsManualFullTextFetch = false,
        )
        assertTrue(singleReadwise.isFullTextFetched)

        // Seed omitted LATER doc (to archive), omitted ARCHIVE doc (to unarchive), and pending-archive doc
        val toArchiveId = buildLocalDocId(fbAcc, "201")
        val toLaterId = buildLocalDocId(fbAcc, "202")
        val pendingMoveId = buildLocalDocId(fbAcc, "203")
        docDao.upsertAll(
            listOf(
                ReaderDocumentEntity(
                    id = toArchiveId,
                    tabSlot = TabSlot.LATER.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = fbAcc.id.value,
                    remoteId = "201",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Archived Remotely",
                    isDownloaded = true,
                    localContentPath = harness.downloadManager.articleHtmlFile(toArchiveId).apply {
                        parentFile?.mkdirs()
                        writeText("<p>Cached later</p>")
                    }.absolutePath,
                    isFullTextFetched = true,
                ),
                ReaderDocumentEntity(
                    id = toLaterId,
                    tabSlot = TabSlot.LATER.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = fbAcc.id.value,
                    remoteId = "202",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Restored Remotely",
                    isSeen = true,
                ),
                ReaderDocumentEntity(
                    id = pendingMoveId,
                    tabSlot = TabSlot.LATER.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = fbAcc.id.value,
                    remoteId = "203",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Pending Local Move",
                    isSeen = false,
                ),
            ),
        )
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = fbAcc.id.value,
                docId = pendingMoveId,
                mutationType = MutationTypes.MOVE_TO_LATER,
                payloadJson = "{}",
                createdAtMs = now,
            ),
        )

        // 2. Reconcile incremental LATER result containing only page_null_1, with authUnread={page_null_1, 202}
        val outcome = reconciler.reconcileArticlesForTab(
            documentDao = docDao,
            outboxDao = outboxDao,
            tabSlot = TabSlot.LATER,
            account = fbAcc,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = listOf(nullHtmlPage),
                authoritativeLocations = emptySet(),
                authoritativeUnreadRemoteIds = setOf("page_null_1", "202"),
                authoritativeStarredRemoteIds = emptySet(),
            ),
            feedCutoffMs = 0L,
            supportsRemoteProgressSync = false,
            supportsManualFullTextFetch = true,
        )

        assertFalse(docDao.getById(buildLocalDocId(fbAcc, "page_null_1"))!!.isFullTextFetched)

        val archived = docDao.getById(toArchiveId)!!
        assertEquals(DocumentLocations.ARCHIVE, archived.location)
        assertTrue(archived.isSeen)
        assertFalse(archived.isDownloaded)
        assertNull(archived.localContentPath)
        assertFalse(archived.isFullTextFetched)
        assertEquals(listOf(toArchiveId), outcome.prunedContentDocIds)

        val restoredLater = docDao.getById(toLaterId)!!
        assertEquals(DocumentLocations.LATER, restoredLater.location)
        assertFalse(restoredLater.isSeen)

        // Pending MOVE_TO_LATER kept its local state untouched by omitted-row transition
        val pendingDoc = docDao.getById(pendingMoveId)!!
        assertEquals(DocumentLocations.ARCHIVE, pendingDoc.location)
    }

    @Test
    fun reconciler_unseenFeedArticlesHaveIndefiniteTtl_resolvesSeenAtMsAndPreservesAuthUnreadOnFullSync() = runTest {
        val now = 2_000_000_000_000L
        val tempReconcileDir = tempFolder.newFolder("reconcile_seen_ttl")
        val dm = ContentDownloadManager(
            filesRootDir = File(tempReconcileDir, "files").apply { mkdirs() },
            cacheRootDir = File(tempReconcileDir, "cache").apply { mkdirs() },
            assetDownloader = com.epod.reader.testutil.FakeAssetDownloader(),
            resolveBackend = { _, _ -> null },
            documentDao = InMemoryReaderDocumentDao(),
            artworkRepository = MonochromeArtworkRepository(
                coversDir = File(tempReconcileDir, "covers").apply { mkdirs() },
                assetDownloader = com.epod.reader.testutil.FakeAssetDownloader(),
            ),
        )
        val reconciler = CatalogReconciler(downloadManager = dm, nowMs = { now })
        val account = AccountRecord(
            id = AccountId("fb_seen_ttl"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "Feedbin",
            credentials = AuthCredentials.FeedbinBasic("u@e.com", "pw"),
        )
        val existingUnseenOldId = buildLocalDocId(account, "unseen_old")
        val existingUnseenReadRemoteId = buildLocalDocId(account, "unseen_now_read")
        val existingSeenWithTsId = buildLocalDocId(account, "already_seen")

        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = existingUnseenOldId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = account.id.value,
                    remoteId = "unseen_old",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Old Unseen Kept",
                    isSeen = false,
                    seenAtMs = 0L,
                    addedAtMs = 1_000L,
                    feedPublishedAtMs = 1_000L,
                ),
                ReaderDocumentEntity(
                    id = existingUnseenReadRemoteId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = account.id.value,
                    remoteId = "unseen_now_read",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Marked Seen Post-Pass",
                    isSeen = false,
                    seenAtMs = 0L,
                    addedAtMs = 10_000L,
                    feedPublishedAtMs = 10_000L,
                ),
                ReaderDocumentEntity(
                    id = existingSeenWithTsId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = account.id.value,
                    remoteId = "already_seen",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Already Seen Preserved",
                    isSeen = true,
                    seenAtMs = 777_000L,
                    addedAtMs = now - 100_000L,
                    feedPublishedAtMs = now - 100_000L,
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()

        // 1. isExpiredFeedArticle never expires unseen FEED items regardless of cutoff
        val unseenOld = docDao.getById(existingUnseenOldId)!!
        assertFalse(reconciler.isExpiredFeedArticle(unseenOld, cutoffMs = now))
        assertTrue(reconciler.isExpiredFeedArticle(unseenOld.copy(isSeen = true), cutoffMs = now))

        // 2. Authoritative FEED full sync omitting `unseen_old` (because backend skipped knownLocal) keeps it when remoteId in authUnread!
        val syncResult = com.epod.reader.backends.model.BackendSyncResult(
            items = listOf(
                testNormalizedDocument(
                    remoteId = "already_seen",
                    tabSlot = TabSlot.FEED,
                    isSeen = true,
                    seenAtMs = 999_000L, // should NOT overwrite local existing seenAtMs = 777_000L
                    addedAtMs = now - 100_000L,
                    publishedAtMs = now - 100_000L,
                ),
                testNormalizedDocument(
                    remoteId = "bootstrap_seen",
                    tabSlot = TabSlot.FEED,
                    isSeen = true,
                    seenAtMs = 0L,
                    addedAtMs = now - 80_000L,
                    publishedAtMs = now - 50_000L,
                ),
                testNormalizedDocument(
                    remoteId = "rw_seen_with_ts",
                    tabSlot = TabSlot.FEED,
                    isSeen = true,
                    seenAtMs = 888_000L,
                    addedAtMs = now - 90_000L,
                    publishedAtMs = now - 90_000L,
                ),
            ),
            authoritativeLocations = setOf(NormalizedArticleLocation.FEED),
            authoritativeUnreadRemoteIds = setOf("unseen_old", "unseen_now_read"),
        )
        reconciler.reconcileArticlesForTab(
            documentDao = docDao,
            outboxDao = outboxDao,
            tabSlot = TabSlot.FEED,
            account = account,
            syncResult = syncResult,
            feedCutoffMs = now - 30L * 24L * 3_600_000L,
        )

        // Old unseen item preserved with seenAtMs=0 despite omission from syncResult.items + ancient timestamp
        val keptUnseen = docDao.getById(existingUnseenOldId)!!
        assertFalse(keptUnseen.isSeen)
        assertEquals(0L, keptUnseen.seenAtMs)

        // 3. Incremental sync with authUnread omitting unseen_now_read flips it to isSeen=true with seenAtMs = now
        reconciler.reconcileArticlesForTab(
            documentDao = docDao,
            outboxDao = outboxDao,
            tabSlot = TabSlot.FEED,
            account = account,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = emptyList(),
                authoritativeLocations = emptySet(),
                authoritativeUnreadRemoteIds = setOf("unseen_old"),
            ),
            feedCutoffMs = now - 30L * 24L * 3_600_000L,
        )
        val postPassSeen = docDao.getById(existingUnseenReadRemoteId)!!
        assertTrue(postPassSeen.isSeen)
        assertEquals(now, postPassSeen.seenAtMs)

        // Already-seen local seenAtMs > 0 preserved
        assertEquals(777_000L, docDao.getById(existingSeenWithTsId)!!.seenAtMs)

        // Already-seen bootstrap without remote.seenAtMs falls back to max(feedPublishedMs, addedMs)
        assertEquals(now - 50_000L, docDao.getById(buildLocalDocId(account, "bootstrap_seen"))!!.seenAtMs)

        // remote.seenAtMs > 0 used when available
        assertEquals(888_000L, docDao.getById(buildLocalDocId(account, "rw_seen_with_ts"))!!.seenAtMs)
    }

    @Test
    fun feedReconciliation_preservesIsSavedToLaterAcrossRoutineAndAuthoritativeSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("feed_saved_reconcile_test")
        val now = 1_760_000_000_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val savedFeed = ReaderDocumentEntity(
            id = "feed_saved_1",
            tabSlot = TabSlot.FEED.name,
            accountId = acc.id.value,
            remoteId = "feed_saved_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Saved Feed Article",
            sourceUrl = "https://example.com/saved-feed",
            isSeen = true,
            seenAtMs = now - 5_000L,
            isSavedToLater = true,
            feedPublishedAtMs = now - 10_000L,
            addedAtMs = now - 10_000L,
            remoteUpdatedAtMs = now - 10_000L,
            sortTimestampMs = now - 10_000L,
        )
        val unsavedFeed = ReaderDocumentEntity(
            id = "feed_unsaved_2",
            tabSlot = TabSlot.FEED.name,
            accountId = acc.id.value,
            remoteId = "feed_unsaved_2",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Unsaved Feed Article",
            sourceUrl = "https://example.com/unsaved-feed",
            isSeen = false,
            isSavedToLater = false,
            feedPublishedAtMs = now - 8_000L,
            addedAtMs = now - 8_000L,
            remoteUpdatedAtMs = now - 8_000L,
            sortTimestampMs = now - 8_000L,
        )
        val docDao = InMemoryReaderDocumentDao(listOf(savedFeed, unsavedFeed))
        val feedBackend = FakeFeedBackend(
            feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = "feed_saved_1",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Saved Feed Article (Updated)",
                    sourceUrl = "https://example.com/saved-feed",
                    isSeen = true,
                    publishedAtMs = now - 10_000L,
                    remoteUpdatedAtMs = now,
                ),
                testNormalizedDocument(
                    remoteId = "feed_unsaved_2",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Unsaved Feed Article",
                    sourceUrl = "https://example.com/unsaved-feed",
                    isSeen = false,
                    publishedAtMs = now - 8_000L,
                    remoteUpdatedAtMs = now,
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            feedBackend = feedBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
        val afterFull = docDao.getById("feed_saved_1")!!
        assertEquals("Saved Feed Article (Updated)", afterFull.title)
        assertTrue(afterFull.isSavedToLater)
        assertFalse(docDao.getById("feed_unsaved_2")!!.isSavedToLater)

        // Authoritative unread/starred sync updating other fields on existing feed rows also preserves isSavedToLater
        val reconciler = CatalogReconciler(harness.downloadManager) { now + 5_000L }
        reconciler.reconcileArticlesForTab(
            documentDao = docDao,
            outboxDao = harness.outboxDao,
            tabSlot = TabSlot.FEED,
            account = acc,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = emptyList(),
                authoritativeLocations = emptySet(),
                authoritativeUnreadRemoteIds = setOf("feed_unsaved_2"),
                authoritativeStarredRemoteIds = setOf("feed_saved_1"),
            ),
            feedCutoffMs = 0L,
        )
        val afterAuth = docDao.getById("feed_saved_1")!!
        assertTrue(afterAuth.isFavorite)
        assertTrue(afterAuth.isSavedToLater)
        assertFalse(docDao.getById("feed_unsaved_2")!!.isSavedToLater)
    }

    @Test
    fun catalogReconciler_readwiseMetadataSync_updatesUntitledAndInvalidatesAndRedownloadsStaleHtml() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("readwise_untitled_refresh_test")
        val now = 1_760_700_000_000L
        val rwAcc = InMemoryAccountStore.readwiseLegacyRecord()
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val fetchedIds = ArrayList<String>()
        val laterBackend = FakeLaterBackend(
            onFetchDocumentHook = { remoteId -> fetchedIds.add(remoteId) },
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(rwAcc, TabSlot.LATER),
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            laterBackend = laterBackend,
            nowMs = { now },
        )
        val reconciler = CatalogReconciler(
            downloadManager = harness.downloadManager,
            nowMs = harness.nowMs,
        )

        // 1. Direct reconciler check: Readwise LATER doc stuck on "Untitled Article" with stale cached HTML
        val directRemoteId = "rw_untitled_direct"
        val directLocalId = buildLocalDocId(rwAcc, directRemoteId)
        val directHtmlFile = harness.downloadManager.articleHtmlFile(directLocalId).apply {
            parentFile?.mkdirs()
            writeText("<p>Stale placeholder HTML</p>")
        }
        val directDocDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = directLocalId,
                    tabSlot = TabSlot.LATER.name,
                    providerId = ProviderType.READWISE.id,
                    accountId = rwAcc.id.value,
                    remoteId = directRemoteId,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Untitled Article",
                    author = "",
                    wordCount = 0,
                    readingMinutes = 1,
                    charCount = 27,
                    isDownloaded = true,
                    localContentPath = directHtmlFile.absolutePath,
                    isFullTextFetched = true,
                    remoteUpdatedAtMs = now - 10_000L,
                ),
            ),
        )
        val directOutcome = reconciler.reconcileArticlesForTab(
            documentDao = directDocDao,
            outboxDao = InMemoryOutboxDao(),
            tabSlot = TabSlot.LATER,
            account = rwAcc,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = listOf(
                    testNormalizedDocument(
                        remoteId = directRemoteId,
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "Resolved Title",
                        author = "Ada Lovelace",
                        wordCount = 880,
                        readingMinutes = 4,
                        htmlContent = null,
                        isFullTextContent = false,
                        remoteUpdatedAtMs = now,
                    ),
                ),
                authoritativeLocations = emptySet(),
            ),
            feedCutoffMs = 0L,
            supportsRemoteProgressSync = true,
            supportsManualFullTextFetch = false,
        )
        val reconciledDirect = directDocDao.getById(directLocalId)!!
        assertEquals("Resolved Title", reconciledDirect.title)
        assertEquals("Ada Lovelace", reconciledDirect.author)
        assertEquals(880, reconciledDirect.wordCount)
        assertEquals(4, reconciledDirect.readingMinutes)
        assertTrue(reconciledDirect.isFullTextFetched)
        assertFalse(reconciledDirect.isDownloaded)
        assertNull(reconciledDirect.localContentPath)
        assertEquals(0, reconciledDirect.charCount)
        assertEquals(listOf(directLocalId), directOutcome.prunedContentDocIds)

        // 2. End-to-end SyncCoordinator sync: prunes stale HTML and auto-redownloads fresh HTML on same sync cycle
        val e2eRemoteId = "rw_untitled_e2e"
        val e2eLocalId = buildLocalDocId(rwAcc, e2eRemoteId)
        val staleE2eFile = harness.downloadManager.articleHtmlFile(e2eLocalId).apply {
            parentFile?.mkdirs()
            writeText("<p>Untitled placeholder body</p>")
        }
        docDao.upsert(
            ReaderDocumentEntity(
                id = e2eLocalId,
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                accountId = rwAcc.id.value,
                remoteId = e2eRemoteId,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Untitled Article",
                author = "",
                wordCount = 0,
                readingMinutes = 1,
                charCount = 31,
                isDownloaded = true,
                localContentPath = staleE2eFile.absolutePath,
                isFullTextFetched = true,
                addedAtMs = now - 20_000L,
                remoteUpdatedAtMs = now - 10_000L,
            ),
        )
        laterBackend.laterDocs = listOf(
            testNormalizedDocument(
                remoteId = e2eRemoteId,
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.LATER,
                title = "Deep Work in Practice",
                author = "Cal Newport",
                wordCount = 1100,
                readingMinutes = 5,
                htmlContent = null,
                isFullTextContent = false,
                addedAtMs = now - 20_000L,
                remoteUpdatedAtMs = now,
            ),
        )
        laterBackend.docById[e2eRemoteId] = testNormalizedDocument(
            remoteId = e2eRemoteId,
            tabSlot = TabSlot.LATER,
            location = NormalizedArticleLocation.LATER,
            title = "Deep Work in Practice",
            author = "Cal Newport",
            wordCount = 1100,
            readingMinutes = 5,
            htmlContent = "<article><p>Fresh Readwise HTML body with complete article content.</p></article>",
            isFullTextContent = true,
            addedAtMs = now - 20_000L,
            remoteUpdatedAtMs = now,
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
        assertEquals(listOf(e2eRemoteId), fetchedIds)

        val refreshed = docDao.getById(e2eLocalId)!!
        assertEquals("Deep Work in Practice", refreshed.title)
        assertEquals("Cal Newport", refreshed.author)
        assertEquals(1100, refreshed.wordCount)
        assertEquals(5, refreshed.readingMinutes)
        assertTrue(refreshed.isFullTextFetched)
        assertTrue(refreshed.isDownloaded)
        assertNotNull(refreshed.localContentPath)
        assertTrue(refreshed.charCount > 0)
        assertEquals(
            "<article><p>Fresh Readwise HTML body with complete article content.</p></article>",
            harness.downloadManager.articleHtmlFile(e2eLocalId).readText(),
        )
    }

    @Test
    fun catalogReconciler_readwiseWordCountChangeInvalidatesWhileJitterAndRoutineEditsKeepCache() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("readwise_wordcount_invalidation_test")
        val now = 1_760_800_000_000L
        val rwAcc = InMemoryAccountStore.readwiseLegacyRecord()
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val fetchedIds = ArrayList<String>()
        val laterBackend = FakeLaterBackend(
            onFetchDocumentHook = { remoteId -> fetchedIds.add(remoteId) },
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(rwAcc, TabSlot.LATER),
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            laterBackend = laterBackend,
            nowMs = { now },
        )
        val reconciler = CatalogReconciler(
            downloadManager = harness.downloadManager,
            nowMs = harness.nowMs,
        )

        fun seedCachedDoc(remoteId: String, title: String, wordCount: Int): ReaderDocumentEntity {
            val localId = buildLocalDocId(rwAcc, remoteId)
            val htmlFile = harness.downloadManager.articleHtmlFile(localId).apply {
                parentFile?.mkdirs()
                writeText("<article><p>Cached HTML for $remoteId</p></article>")
            }
            return ReaderDocumentEntity(
                id = localId,
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                accountId = rwAcc.id.value,
                remoteId = remoteId,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = title,
                author = "Author",
                wordCount = wordCount,
                readingMinutes = 3,
                charCount = 40,
                isDownloaded = true,
                localContentPath = htmlFile.absolutePath,
                isFullTextFetched = true,
                addedAtMs = now - 10_000L,
                remoteUpdatedAtMs = now - 5_000L,
            )
        }

        // Material wordCount changes: 0 -> 800 and 500 -> 600 invalidate cached HTML
        val docZeroTo800 = seedCachedDoc("rw_zero_800", "Zero Word Article", wordCount = 0)
        val doc500To600 = seedCachedDoc("rw_500_600", "Growing Article", wordCount = 500)
        // Non-material updates: 500 -> 510 jitter (+ progress/favorite/tags) and 100 -> 120 (< 25 words) and title tweak
        val docJitter = seedCachedDoc("rw_jitter", "Stable Article", wordCount = 500)
        val docSmallFloor = seedCachedDoc("rw_floor", "Short Article", wordCount = 100)
        val docTitleTweak = seedCachedDoc("rw_title_tweak", "Old Title", wordCount = 400)

        val localDao = InMemoryReaderDocumentDao(
            listOf(docZeroTo800, doc500To600, docJitter, docSmallFloor, docTitleTweak),
        )
        val outcome = reconciler.reconcileArticlesForTab(
            documentDao = localDao,
            outboxDao = InMemoryOutboxDao(),
            tabSlot = TabSlot.LATER,
            account = rwAcc,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = listOf(
                    testNormalizedDocument(
                        remoteId = "rw_zero_800",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "Zero Word Article",
                        wordCount = 800,
                        readingMinutes = 4,
                        remoteUpdatedAtMs = now,
                    ),
                    testNormalizedDocument(
                        remoteId = "rw_500_600",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "Growing Article",
                        wordCount = 600,
                        readingMinutes = 3,
                        remoteUpdatedAtMs = now,
                    ),
                    testNormalizedDocument(
                        remoteId = "rw_jitter",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "Stable Article",
                        wordCount = 510,
                        readingProgress = 0.45f,
                        isFavorite = true,
                        opaqueTagsJson = """["focus"]""",
                        remoteUpdatedAtMs = now,
                    ),
                    testNormalizedDocument(
                        remoteId = "rw_floor",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "Short Article",
                        wordCount = 120,
                        remoteUpdatedAtMs = now,
                    ),
                    testNormalizedDocument(
                        remoteId = "rw_title_tweak",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        title = "New Title",
                        wordCount = 400,
                        remoteUpdatedAtMs = now,
                    ),
                ),
                authoritativeLocations = emptySet(),
            ),
            feedCutoffMs = 0L,
            supportsRemoteProgressSync = true,
            supportsManualFullTextFetch = false,
        )

        assertEquals(setOf(docZeroTo800.id, doc500To600.id), outcome.prunedContentDocIds.toSet())
        assertFalse(localDao.getById(docZeroTo800.id)!!.isDownloaded)
        assertNull(localDao.getById(docZeroTo800.id)!!.localContentPath)
        assertEquals(800, localDao.getById(docZeroTo800.id)!!.wordCount)

        assertFalse(localDao.getById(doc500To600.id)!!.isDownloaded)
        assertNull(localDao.getById(doc500To600.id)!!.localContentPath)
        assertEquals(600, localDao.getById(doc500To600.id)!!.wordCount)

        val savedJitter = localDao.getById(docJitter.id)!!
        assertTrue(savedJitter.isDownloaded)
        assertEquals(docJitter.localContentPath, savedJitter.localContentPath)
        assertEquals(510, savedJitter.wordCount)
        assertEquals(0.45f, savedJitter.readingProgress, 0.0001f)
        assertTrue(savedJitter.isFavorite)
        assertEquals("""["focus"]""", savedJitter.tagsJson)

        val savedFloor = localDao.getById(docSmallFloor.id)!!
        assertTrue(savedFloor.isDownloaded)
        assertEquals(docSmallFloor.localContentPath, savedFloor.localContentPath)

        val savedTitleTweak = localDao.getById(docTitleTweak.id)!!
        assertEquals("New Title", savedTitleTweak.title)
        assertTrue(savedTitleTweak.isDownloaded)
        assertEquals(docTitleTweak.localContentPath, savedTitleTweak.localContentPath)

        // End-to-end SyncCoordinator check: routine jitter/progress/favorite sync triggers ZERO re-downloads
        val e2eJitterDoc = seedCachedDoc("rw_e2e_jitter", "Routine Article", wordCount = 500)
        docDao.upsert(e2eJitterDoc)
        laterBackend.laterDocs = listOf(
            testNormalizedDocument(
                remoteId = "rw_e2e_jitter",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.LATER,
                title = "Routine Article",
                wordCount = 510,
                readingProgress = 0.6f,
                isFavorite = true,
                opaqueTagsJson = """["read"]""",
                addedAtMs = now - 10_000L,
                remoteUpdatedAtMs = now,
            ),
        )
        assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
        assertTrue("Minor jitter/progress/favorite update must not trigger re-download", fetchedIds.isEmpty())
        val afterE2e = docDao.getById(e2eJitterDoc.id)!!
        assertTrue(afterE2e.isDownloaded)
        assertEquals(e2eJitterDoc.localContentPath, afterE2e.localContentPath)
        assertEquals(510, afterE2e.wordCount)
        assertEquals(0.6f, afterE2e.readingProgress, 0.0001f)
        assertTrue(afterE2e.isFavorite)
    }

    @Test
    fun catalogReconciler_rssFullTextPreservesMetadataAndHtmlOverRoutineExcerptSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("rss_fulltext_metadata_preserve_test")
        val now = 1_760_900_000_000L
        val fbAcc = AccountRecord(
            id = AccountId("fb_meta_preserve"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "fb@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
        )
        val docDao = InMemoryReaderDocumentDao()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(fbAcc, TabSlot.FEED),
            documentDao = docDao,
            nowMs = { now },
        )
        val reconciler = CatalogReconciler(
            downloadManager = harness.downloadManager,
            nowMs = harness.nowMs,
        )

        val remoteId = "rss_entry_full"
        val localId = buildLocalDocId(fbAcc, remoteId)
        val fullTextFile = harness.downloadManager.articleHtmlFile(localId).apply {
            parentFile?.mkdirs()
            writeText("<article><p>Full extracted RSS article content.</p></article>")
        }
        docDao.upsert(
            ReaderDocumentEntity(
                id = localId,
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.FEEDBIN.id,
                accountId = fbAcc.id.value,
                remoteId = remoteId,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Extracted Full Title",
                author = "Extracted Author",
                wordCount = 1500,
                readingMinutes = 7,
                charCount = 8500,
                isDownloaded = true,
                localContentPath = fullTextFile.absolutePath,
                isFullTextFetched = true,
                remoteUpdatedAtMs = now - 5_000L,
            ),
        )

        val outcome = reconciler.reconcileArticlesForTab(
            documentDao = docDao,
            outboxDao = InMemoryOutboxDao(),
            tabSlot = TabSlot.FEED,
            account = fbAcc,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = listOf(
                    testNormalizedDocument(
                        remoteId = remoteId,
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        title = "RSS Snippet Title",
                        author = "Feed Stub",
                        wordCount = 35,
                        readingMinutes = 1,
                        htmlContent = "<p>Excerpt</p>",
                        isFullTextContent = false,
                        remoteUpdatedAtMs = now,
                    ),
                ),
                authoritativeLocations = emptySet(),
            ),
            feedCutoffMs = 0L,
            supportsRemoteProgressSync = false,
            supportsManualFullTextFetch = true,
        )

        assertTrue(outcome.prunedContentDocIds.isEmpty())
        val preserved = docDao.getById(localId)!!
        assertEquals("Extracted Full Title", preserved.title)
        assertEquals("Extracted Author", preserved.author)
        assertEquals(1500, preserved.wordCount)
        assertEquals(7, preserved.readingMinutes)
        assertEquals(8500, preserved.charCount)
        assertTrue(preserved.isFullTextFetched)
        assertTrue(preserved.isDownloaded)
        assertEquals(fullTextFile.absolutePath, preserved.localContentPath)
    }

    @Test
    fun syncBooks_seriesScanEmitsLabelPurgesDeletedAndRespectsIncludesAllRawBookUrls() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val now = 1_700_900_000_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val epubBytes = ReaderTestFixtures.minimalEpubBytes("Book 1", seriesName = "Mistborn", seriesIndex = 1f)
        val epubUrl1 = "https://cdn.example.com/book1.epub"
        val epubUrl2 = "https://cdn.example.com/book2.epub"

        // 1. Authoritative snapshot with includesAllRawBookUrls = true skips preloadRawBookUrls()
        val booksBackend1 = FakeBooksBackend(
            books = listOf(testNormalizedBook(remoteDocId = "b_inc", shelf = NormalizedBookShelf.CURRENTLY_READING, rawDownloadUrl = epubUrl1)),
            isAuthoritativeOverride = true,
            includesAllRawBookUrlsOverride = true,
        )
        val harness1 = TestSyncHarness(
            tempDir = tempFolder.newFolder("preload_skip"),
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(epubUrl1 to epubBytes)),
            booksBackend = booksBackend1,
            nowMs = { now },
        )
        assertTrue(harness1.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = false))
        assertEquals(0, booksBackend1.preloadCalls.size)

        // 2. Missing raw URL calls preloadRawBookUrls(), emits "Scanning book series…" without "Downloading", skips WTR >0% download, and purges Deleted
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "b_wtr_prog",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = acc.id.value,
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
                    id = "b_deleted",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = acc.id.value,
                    remoteId = "b_deleted",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "Deleted Book",
                    seriesMetadataScanned = false,
                ),
            ),
        )
        val booksBackend2 = FakeBooksBackend(
            books = listOf(testNormalizedBook(remoteDocId = "b_wtr_prog", shelf = NormalizedBookShelf.WANT_TO_READ, rawDownloadUrl = null)),
            preloadedRawBookUrls = mutableMapOf("b_wtr_prog" to epubUrl2),
            deletedRemoteIds = mutableSetOf("b_deleted"),
            isAuthoritativeOverride = false,
            includesAllRawBookUrlsOverride = false,
        )
        val prefs2 = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.BOOKS to TabSyncState(accountId = acc.id.value, lastFullSyncEpochMs = now - 60_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 60_000L)),
            ),
        )
        val harness2 = TestSyncHarness(
            tempDir = tempFolder.newFolder("preload_scan"),
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.BOOKS),
            documentDao = docDao,
            preferences = prefs2,
            assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(epubUrl2 to epubBytes), serveRangeFromBinaryAssets = true),
            booksBackend = booksBackend2,
            nowMs = { now },
        )
        val observedMessages = ArrayList<String>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            harness2.syncCoordinator.syncProgressFlow.collect { prog ->
                if (prog.active && prog.message.isNotEmpty()) observedMessages.add(prog.message)
            }
        }
        assertTrue(harness2.syncCoordinator.syncAll(forceFullSync = false))
        collector.cancel()
        assertTrue("Scanning book series…" in observedMessages)
        assertFalse(observedMessages.any { it.contains("Downloading") })
        assertEquals(1, booksBackend2.preloadCalls.size)
        val b1 = docDao.getById("b_wtr_prog")!!
        assertTrue(b1.seriesMetadataScanned)
        assertEquals("Mistborn", b1.seriesName)
        assertFalse(b1.isDownloaded)
        assertNull("Deleted book must be purged by series scan", docDao.getById("b_deleted"))
    }
}
