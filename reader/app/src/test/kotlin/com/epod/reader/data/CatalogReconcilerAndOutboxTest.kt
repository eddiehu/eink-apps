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

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogReconcilerAndOutboxTest {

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
    fun syncAndOutbox_reconcileFavoriteBooleanOpaqueTagsAndLegacyFallbackTags() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("favorites_sync_test")
        var now = 1_760_000_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.FEED to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 3_600_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L)),
                TabSlot.LATER to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 3_600_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L)),
                TabSlot.BOOKS to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 3_600_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 3_600_000L)),
            ),
        )
        val feedBackend = FakeFeedBackend(
            feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = "feed_fav",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Fav Feed",
                    isFavorite = true,
                    opaqueTagsJson = """["favorite","reading"]""",
                    publishedAtMs = now - 1_000L,
                    remoteUpdatedAtMs = now - 1_000L,
                ),
            ),
        )
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = "later_plain",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Plain Later",
                    isFavorite = false,
                    opaqueTagsJson = """["reading"]""",
                    htmlContent = "<p>Body</p>",
                    remoteUpdatedAtMs = now - 1_000L,
                ),
            ),
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = "book_fav",
                    remoteBookId = "101",
                    title = "Meditations",
                    author = "Marcus Aurelius",
                    shelf = NormalizedBookShelf.CURRENTLY_READING,
                    isFavorite = true,
                    opaqueTagsJson = """["Favorite","philosophy"]""",
                    remoteUpdatedAtMs = now - 1_000L,
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = prefs,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))

        val syncedFeed = docDao.getById("feed_fav")!!
        assertTrue(syncedFeed.isFavorite)
        assertEquals("""["favorite","reading"]""", syncedFeed.tagsJson)

        val syncedLater = docDao.getById("later_plain")!!
        assertFalse(syncedLater.isFavorite)
        assertEquals("""["reading"]""", syncedLater.tagsJson)

        val syncedBook = docDao.getById("book_fav")!!
        assertTrue(syncedBook.isFavorite)
        assertEquals("""["Favorite","philosophy"]""", syncedBook.tagsJson)

        // Book delta returning default opaqueTagsJson = "[]" preserves local favorite & opaque tagsJson when book_fav wasn't touched
        now += 10_000L
        booksBackend.books = listOf(
            testNormalizedBook(
                remoteDocId = "book_fav",
                remoteBookId = "101",
                title = "Meditations",
                author = "Marcus Aurelius",
                shelf = NormalizedBookShelf.CURRENTLY_READING,
                isFavorite = false,
                opaqueTagsJson = "[]",
                remoteUpdatedAtMs = now - 20_000L, // older than local
            ),
        )
        assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = false))
        assertTrue(docDao.getById("book_fav")!!.isFavorite)
        assertEquals("""["Favorite","philosophy"]""", docDao.getById("book_fav")!!.tagsJson)

        // Queue pure-boolean setDocumentFavorite on later_plain -> passes local opaqueTagsJson cleanly
        harness.syncCoordinator.setDocumentFavorite("later_plain", isFavorite = true)
        assertTrue(docDao.getById("later_plain")!!.isFavorite)
        assertTrue(laterBackend.favoriteCalls.any { it.first == "later_plain" && it.second && it.third == """["reading"]""" })

        // v7 legacy fallbackTags SetFavoriteMutationPayload Compatibility
        val legacyFavPayload = """{"isFavorite":true,"fallbackTags":["deep-work","old-tag"]}"""
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = accId,
                docId = "legacy_v7_fav",
                mutationType = MutationTypes.SET_FAVORITE,
                payloadJson = legacyFavPayload,
                createdAtMs = now,
            ),
        )
        assertTrue(harness.syncCoordinator.flushOutboxForTab(TabSlot.LATER))
        assertTrue(
            laterBackend.favoriteCalls.any {
                it.first == "legacy_v7_fav" && it.second && it.third == """["deep-work","old-tag"]"""
            },
        )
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
    fun flushOutbox_preservesNewerUpdateProgressAfterOlderArchiveMutation() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("outbox_order_test")
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "doc_1",
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Doc 1",
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()
        val laterBackend = FakeLaterBackend()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            laterBackend = laterBackend,
        )

        outboxDao.insertAll(
            listOf(
                OutboxMutationEntity(
                    id = 1L,
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId,
                    docId = "doc_1",
                    mutationType = MutationTypes.ARCHIVE_ARTICLE,
                    payloadJson = "{}",
                    createdAtMs = 1_000L,
                ),
                OutboxMutationEntity(
                    id = 2L,
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId,
                    docId = "doc_1",
                    mutationType = MutationTypes.UPDATE_PROGRESS,
                    payloadJson = """{"readingProgress":0.75}""",
                    createdAtMs = 2_000L,
                ),
            ),
        )

        assertTrue(harness.syncCoordinator.flushOutbox())
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertEquals(listOf("doc_1"), laterBackend.archivedCalls)
        assertEquals(1, laterBackend.progressUpdates.size)
        assertEquals(0.75f, laterBackend.progressUpdates.single().second, 0.001f)
    }

    @Test
    fun setBookStatus_syncsAllFourStatusesPreservesDnfProgressPrunesEpubAndReconciles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("book_status_test")
        var now = 1_760_100_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val bookDoc = ReaderDocumentEntity(
            id = "doc_b",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "doc_b",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_book_77",
            shelf = BookStatus.READING.mcpShelf,
            title = "Dune",
            author = "Frank Herbert",
            readingProgress = 0.62f,
            pageCount = 400,
            isDownloaded = true,
        )
        val docDao = InMemoryReaderDocumentDao(listOf(bookDoc))
        val outboxDao = InMemoryOutboxDao()
        val booksBackend = FakeBooksBackend(
            books = mutableListOf(
                testNormalizedBook(
                    remoteDocId = "doc_b",
                    remoteBookId = "rw_book_77",
                    title = "Dune",
                    author = "Frank Herbert",
                    shelf = NormalizedBookShelf.CURRENTLY_READING,
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            booksBackend = booksBackend,
            nowMs = { now },
        )
        val epubFile = harness.downloadManager.bookEpubFile("doc_b").apply {
            parentFile?.mkdirs()
            writeBytes(ReaderTestFixtures.minimalEpubBytes("Dune", author = "Frank Herbert"))
        }
        docDao.upsert(bookDoc.copy(localContentPath = epubFile.absolutePath))

        // 1. DID_NOT_FINISH moves to archive, preserves readingProgress = 0.62f, and prunes local EPUB
        harness.syncCoordinator.setBookStatus("doc_b", BookStatus.DID_NOT_FINISH)
        val afterDnf = docDao.getById("doc_b")!!
        assertEquals(BookStatus.DID_NOT_FINISH.mcpShelf, afterDnf.shelf)
        assertEquals(DocumentLocations.ARCHIVE, afterDnf.location)
        assertEquals(0.62f, afterDnf.readingProgress, 0.001f)
        assertFalse(afterDnf.isDownloaded)
        assertFalse(epubFile.exists())
        assertEquals(NormalizedBookShelf.DID_NOT_FINISH, booksBackend.setBookStatusCalls.last().shelf)

        // 2. WANT_TO_READ
        now += 1_000L
        harness.syncCoordinator.setBookStatus("doc_b", BookStatus.WANT_TO_READ)
        assertEquals(BookStatus.WANT_TO_READ.mcpShelf, docDao.getById("doc_b")!!.shelf)
        assertEquals(DocumentLocations.LATER, docDao.getById("doc_b")!!.location)
        assertEquals(NormalizedBookShelf.WANT_TO_READ, booksBackend.setBookStatusCalls.last().shelf)

        // 3. FINISHED sets progress = 1f
        now += 1_000L
        harness.syncCoordinator.setBookStatus("doc_b", BookStatus.FINISHED)
        val afterFinish = docDao.getById("doc_b")!!
        assertEquals(BookStatus.FINISHED.mcpShelf, afterFinish.shelf)
        assertEquals(DocumentLocations.ARCHIVE, afterFinish.location)
        assertEquals(1f, afterFinish.readingProgress, 0.001f)
        assertEquals(NormalizedBookShelf.FINISHED, booksBackend.setBookStatusCalls.last().shelf)
        assertNotNull(booksBackend.setBookStatusCalls.last().finishedAtIso)

        // 4. READING preserves or restores progress cleanly
        now += 1_000L
        harness.syncCoordinator.setBookStatus("doc_b", BookStatus.READING, preserveProgressOverride = false)
        val afterReading = docDao.getById("doc_b")!!
        assertEquals(BookStatus.READING.mcpShelf, afterReading.shelf)
        assertEquals(DocumentLocations.LATER, afterReading.location)
        assertEquals(0f, afterReading.readingProgress, 0.001f)
        assertEquals(NormalizedBookShelf.CURRENTLY_READING, booksBackend.setBookStatusCalls.last().shelf)
    }

    @Test
    fun outboxDedupe_preservesNewerProgressAfterReset_keepsProgressBeforeNonTerminalStatus_andSupportsLegacyV7Payloads() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("book_outbox_dedupe_test")
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val booksBackend = FakeBooksBackend(
            books = mutableListOf(
                testNormalizedBook(remoteDocId = "doc_1", remoteBookId = "rw_1", shelf = NormalizedBookShelf.WANT_TO_READ),
                testNormalizedBook(remoteDocId = "doc_2", remoteBookId = "rw_2", shelf = NormalizedBookShelf.FINISHED),
                testNormalizedBook(remoteDocId = "doc_3", remoteBookId = "rw_3", shelf = NormalizedBookShelf.FINISHED),
            ),
        )
        val doc1 = ReaderDocumentEntity(
            id = "doc_1",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            remoteBookId = "rw_1",
            title = "One",
            readingProgress = 0.35f,
        )
        val doc2 = ReaderDocumentEntity(
            id = "doc_2",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            remoteBookId = "rw_2",
            shelf = "finished",
            title = "Two",
            readingProgress = 1f,
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = InMemoryReaderDocumentDao(listOf(doc1, doc2)),
            booksBackend = booksBackend,
        )

        // Legacy v7 @JsonNames("readwiseBookId") deserialization across all book payloads
        val statusFinishedPayload = """{"status":"FINISHED","targetProgress":1.0,"resetProgress":true,"readwiseBookId":"rw_1","title":"One"}"""
        val statusRestartPayload = """{"status":"READING","targetProgress":0.0,"resetProgress":true,"readwiseBookId":"rw_1","title":"One"}"""
        val statusPreservePayload = """{"status":"READING","targetProgress":0.35,"resetProgress":false,"readwiseBookId":"rw_1","title":"One"}"""
        harness.outboxDao.insert(OutboxMutationEntity(id = 1L, tabSlot = TabSlot.BOOKS.name, accountId = accId, docId = "doc_1", mutationType = MutationTypes.UPDATE_PROGRESS, payloadJson = """{"readingProgress":0.10}""", createdAtMs = 1_000L))
        harness.outboxDao.insert(OutboxMutationEntity(id = 2L, tabSlot = TabSlot.BOOKS.name, accountId = accId, docId = "doc_1", mutationType = MutationTypes.SET_BOOK_STATUS, payloadJson = statusFinishedPayload, createdAtMs = 2_000L))
        harness.outboxDao.insert(OutboxMutationEntity(id = 3L, tabSlot = TabSlot.BOOKS.name, accountId = accId, docId = "doc_1", mutationType = MutationTypes.SET_BOOK_STATUS, payloadJson = statusRestartPayload, createdAtMs = 3_000L))
        harness.outboxDao.insert(OutboxMutationEntity(id = 4L, tabSlot = TabSlot.BOOKS.name, accountId = accId, docId = "doc_1", mutationType = MutationTypes.UPDATE_PROGRESS, payloadJson = """{"readingProgress":0.35}""", createdAtMs = 4_000L))
        harness.outboxDao.insert(OutboxMutationEntity(id = 5L, tabSlot = TabSlot.BOOKS.name, accountId = accId, docId = "doc_1", mutationType = MutationTypes.SET_BOOK_STATUS, payloadJson = statusPreservePayload, createdAtMs = 5_000L))

        // Legacy FINISH_BOOK & RESTART_BOOK JSON with readwiseBookId field name
        harness.outboxDao.insert(
            OutboxMutationEntity(
                id = 10L,
                tabSlot = TabSlot.BOOKS.name,
                accountId = accId,
                docId = "doc_2",
                mutationType = MutationTypes.FINISH_BOOK,
                payloadJson = """{"readwiseBookId":"rw_2","title":"Two","author":"","pageCount":10}""",
                createdAtMs = 6_000L,
            ),
        )
        harness.outboxDao.insert(
            OutboxMutationEntity(
                id = 11L,
                tabSlot = TabSlot.BOOKS.name,
                accountId = accId,
                docId = "doc_3",
                mutationType = MutationTypes.RESTART_BOOK,
                payloadJson = """{"readwiseBookId":"rw_3","title":"Three","author":""}""",
                createdAtMs = 7_000L,
            ),
        )

        assertTrue(harness.syncCoordinator.flushOutbox())
        assertTrue(harness.outboxDao.getAllOrdered().isEmpty())
        val doc1ProgressUpdates = booksBackend.progressUpdates.filter { it.first == "doc_1" }.map { it.second }
        assertFalse("Older progress 0.10 before reset must be superseded", doc1ProgressUpdates.any { kotlin.math.abs(it - 0.10f) < 0.01f })
        assertTrue("Newer progress 0.35 after reset must be preserved and uploaded", doc1ProgressUpdates.any { kotlin.math.abs(it - 0.35f) < 0.01f })
        assertTrue(booksBackend.setBookStatusCalls.any { it.remoteBookId == "rw_2" && it.shelf == NormalizedBookShelf.FINISHED })
        assertTrue(booksBackend.setBookStatusCalls.any { it.remoteBookId == "rw_3" && it.shelf == NormalizedBookShelf.CURRENTLY_READING })
    }

    @Test
    fun outboxProcessor_401UnauthorizedShortCircuitsZeroAttemptsZeroDropsAndResumesAfterReauth() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("outbox_401_guard")
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "doc_1",
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId.value,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Offline Doc 1",
                ),
                ReaderDocumentEntity(
                    id = "doc_2",
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId.value,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Offline Doc 2",
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()
        outboxDao.insertAll(
            listOf(
                OutboxMutationEntity(
                    id = 1L,
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId.value,
                    docId = "doc_1",
                    mutationType = MutationTypes.ARCHIVE_ARTICLE,
                    payloadJson = "{}",
                    createdAtMs = 1_000L,
                    attemptCount = 4, // max attempts threshold - 1: must NEVER drop on 401!
                ),
                OutboxMutationEntity(
                    id = 2L,
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId.value,
                    docId = "doc_2",
                    mutationType = MutationTypes.ARCHIVE_ARTICLE,
                    payloadJson = "{}",
                    createdAtMs = 2_000L,
                    attemptCount = 0,
                ),
            ),
        )

        val laterBackend = FakeLaterBackend(
            failMoveOrArchiveException = BackendException.Unauthorized(401, "Token expired"),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            laterBackend = laterBackend,
        )

        // Repeated flush attempts while unauthorized: marks needsReauth, increments 0 attempts, drops 0 rows
        assertFalse(harness.syncCoordinator.flushOutboxForTab(TabSlot.LATER))
        assertTrue(harness.accountStore.accountFor(accId)!!.needsReauth)
        assertFalse(harness.syncCoordinator.flushOutboxForTab(TabSlot.LATER))

        val rowsAfter401 = outboxDao.getOrderedForTab(TabSlot.LATER.name)
        assertEquals(2, rowsAfter401.size)
        assertEquals(4, rowsAfter401[0].attemptCount)
        assertEquals(0, rowsAfter401[1].attemptCount)

        // Simulate user re-authenticating -> pending outbox flushes cleanly
        laterBackend.failMoveOrArchiveException = null
        harness.accountStore.markNeedsReauth(accId, false)
        assertTrue(harness.syncCoordinator.flushOutboxForTab(TabSlot.LATER))
        assertTrue(outboxDao.getOrderedForTab(TabSlot.LATER.name).isEmpty())
        assertEquals(listOf("doc_1", "doc_2"), laterBackend.archivedCalls)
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
    fun flushOutbox_partialSetBookStatusRetryAfterNewerProgressSendsLatestLocalProgress() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("partial_status_retry_test")
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val bookDoc = ReaderDocumentEntity(
            id = "doc_retry",
            tabSlot = TabSlot.BOOKS.name,
            accountId = accId,
            remoteId = "doc_retry",
            remoteBookId = "rw_retry",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Retry Book",
            readingProgress = 0.45f,
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = InMemoryReaderDocumentDao(listOf(bookDoc)),
        )
        val payload = SharedJson.json.encodeToString(
            SetBookStatusMutationPayload.serializer(),
            SetBookStatusMutationPayload(
                status = BookStatus.READING,
                targetProgress = 0.45f,
                resetProgress = false,
                remoteBookId = "rw_retry",
                title = "Retry Book",
            ),
        )
        harness.outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.BOOKS.name,
                accountId = accId,
                docId = "doc_retry",
                mutationType = MutationTypes.SET_BOOK_STATUS,
                payloadJson = payload,
                createdAtMs = 1_000L,
            ),
        )
        assertTrue(harness.syncCoordinator.flushOutbox())
        assertTrue(
            harness.booksBackend.setBookStatusCalls.any {
                it.remoteDocId == "doc_retry" && kotlin.math.abs((it.targetProgress ?: -1f) - 0.45f) < 0.01f
            },
        )
    }

    @Test
    fun saveExternalUrlToLater_queuesOfflineDeduplicatesAndOptimisticallyMovesLocalArticleToLater() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("save_url_offline_test")
        var now = 1_760_100_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID
        val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val laterBackend = FakeLaterBackend()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            networkMonitor = network,
            laterBackend = laterBackend,
            nowMs = { now },
        )

        val cachedHtmlFile = harness.downloadManager.articleHtmlFile("arch_cached").apply {
            parentFile?.mkdirs()
            writeText("<p>Cached content</p>")
        }
        val missingHtmlFile = harness.downloadManager.articleHtmlFile("arch_missing")

        docDao.upsertAll(
            listOf(
                ReaderDocumentEntity(
                    id = "later_existing",
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId.value,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Already Later",
                    sourceUrl = "https://blog.example.com/post?a=1",
                ),
                ReaderDocumentEntity(
                    id = "arch_cached",
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId.value,
                    remoteId = "arch_cached",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Archived Cached",
                    sourceUrl = "https://arch.example.com/cached",
                    isDownloaded = true,
                    localContentPath = cachedHtmlFile.absolutePath,
                    addedAtMs = 2_000L,
                    sortTimestampMs = 2_000L,
                ),
                ReaderDocumentEntity(
                    id = "arch_missing",
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId.value,
                    remoteId = "arch_missing",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Archived Missing File",
                    sourceUrl = "https://arch.example.com/missing",
                    isDownloaded = true,
                    localContentPath = missingHtmlFile.absolutePath,
                    addedAtMs = 3_000L,
                    sortTimestampMs = 3_000L,
                ),
            ),
        )

        // Invalid URLs return false and enqueue nothing
        assertFalse(harness.syncCoordinator.saveExternalUrlToLater("javascript:alert(1)"))
        assertFalse(harness.syncCoordinator.saveExternalUrlToLater("  "))
        assertFalse(harness.syncCoordinator.saveExternalUrlToLater("https://example.com:0/post"))
        assertFalse(harness.syncCoordinator.saveExternalUrlToLater("https://example.com:99999/post"))
        assertTrue(outboxDao.getAllOrdered().isEmpty())

        // Matching LATER article clears stale SAVE_URL_TO_LATER without duplicating outbox
        val expectedBlogSaveDocId = buildSaveUrlOutboxDocId(accId, "https://blog.example.com/post?a=1")
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = accId.value,
                docId = expectedBlogSaveDocId,
                mutationType = MutationTypes.SAVE_URL_TO_LATER,
                payloadJson = """{"url":"https://blog.example.com/post?a=1"}""",
                createdAtMs = now - 10_000L,
            ),
        )
        assertTrue(harness.syncCoordinator.saveExternalUrlToLater("  https://blog.example.com/post?a=1  "))
        assertTrue(outboxDao.getAllOrdered().none { it.docId == expectedBlogSaveDocId })

        // Archive items preserve valid local content only when file exists on disk and enqueue MOVE_TO_LATER
        assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://arch.example.com/cached"))
        val movedCached = docDao.getById("arch_cached")!!
        assertEquals(DocumentLocations.LATER, movedCached.location)
        assertTrue(movedCached.isDownloaded)
        assertEquals(cachedHtmlFile.absolutePath, movedCached.localContentPath)

        assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://arch.example.com/missing"))
        val movedMissing = docDao.getById("arch_missing")!!
        assertEquals(DocumentLocations.LATER, movedMissing.location)
        assertFalse(movedMissing.isDownloaded)
        assertNull(movedMissing.localContentPath)

        // Unmatched URL enqueues SAVE_URL_TO_LATER under buildSaveUrlOutboxDocId and deduplicates
        val unmatchedUrl = "https://unmatched.example.com/post"
        val expectedUnmatchedDocId = buildSaveUrlOutboxDocId(accId, unmatchedUrl)
        assertTrue(harness.syncCoordinator.saveExternalUrlToLater(unmatchedUrl))
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = accId.value,
                docId = expectedUnmatchedDocId,
                mutationType = MutationTypes.SAVE_URL_TO_LATER,
                payloadJson = """{"url":"$unmatchedUrl"}""",
                createdAtMs = now + 10_000L,
            ),
        )

        laterBackend.docById["doc_unmatched"] = testNormalizedDocument(
            remoteId = "doc_unmatched",
            tabSlot = TabSlot.LATER,
            location = NormalizedArticleLocation.LATER,
            title = "Unmatched Post",
            sourceUrl = unmatchedUrl,
            htmlContent = "<p>Fetched post</p>",
        )
        laterBackend.saveUrlHandler = { url ->
            SavedRemoteDoc(remoteId = "doc_unmatched", canonicalUrl = url)
        }

        network.setState(isConnected = true, isUnmeteredWifi = true)
        assertTrue(harness.syncCoordinator.flushOutbox())
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertEquals(listOf(unmatchedUrl), laterBackend.savedUrls)
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "arch_cached" })
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "arch_missing" })
    }

    @Test
    fun saveExternalUrlToLater_onlineFlushReconcilesLaterRespectsAntiStubGuardAndHandles4xx5xx() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("save_url_online_test")
        val now = 1_760_200_000_000L
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val laterBackend = FakeLaterBackend()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = prefs,
            laterBackend = laterBackend,
            nowMs = { now },
        )

        laterBackend.saveUrlHandler = { url ->
            when (url) {
                "https://new.example.com/scraping" -> SavedRemoteDoc("doc_scraping", url)
                "https://new.example.com/ready" -> SavedRemoteDoc("doc_ready", url)
                else -> SavedRemoteDoc("doc_other", url)
            }
        }
        laterBackend.docById["doc_scraping"] = testNormalizedDocument(
            remoteId = "doc_scraping",
            tabSlot = TabSlot.LATER,
            location = NormalizedArticleLocation.LATER,
            sourceUrl = "https://new.example.com/scraping",
            htmlContent = "   ",
        )
        laterBackend.docById["doc_ready"] = testNormalizedDocument(
            remoteId = "doc_ready",
            tabSlot = TabSlot.LATER,
            location = NormalizedArticleLocation.LATER,
            sourceUrl = "https://new.example.com/ready",
            htmlContent = "<p>Ready HTML</p>",
        )

        assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://new.example.com/scraping"))
        assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://new.example.com/ready"))

        val scrapingDoc = docDao.getById("doc_scraping")!!
        assertEquals(DocumentLocations.LATER, scrapingDoc.location)
        assertFalse("Blank htmlContent must keep isDownloaded = false", scrapingDoc.isDownloaded)

        val readyDoc = docDao.getById("doc_ready")!!
        assertTrue(readyDoc.isDownloaded)

        // Permanent 422 drops outbox item immediately; transient 503 preserves attempt for retry
        laterBackend.failSaveUrlException = BackendException.PermanentProtocol(422, "Unprocessable URL")
        assertFalse(harness.syncCoordinator.saveExternalUrlToLater("https://bad.example.com/422"))
        assertTrue(outboxDao.getAllOrdered().isEmpty())

        laterBackend.failSaveUrlException = BackendException.TransientServer(503, "Service Unavailable")
        assertFalse(harness.syncCoordinator.saveExternalUrlToLater("https://retry.example.com/503"))
        assertEquals(1, outboxDao.getAllOrdered().size)
        assertEquals(1, outboxDao.getAllOrdered().single().attemptCount)
    }

    @Test
    fun saveExternalUrlToLater_followedByArchiveArticle_supersedesMoveToLaterAndNeverResurrectsOnRetry() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("save_then_archive_test")
        var now = 1_760_300_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "arch_doc",
                    tabSlot = TabSlot.LATER.name,
                    accountId = accId,
                    remoteId = "arch_doc",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Archive Doc",
                    sourceUrl = "https://example.com/arch-doc",
                    isSeen = true,
                    addedAtMs = 2_000L,
                    sortTimestampMs = 2_000L,
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()
        val laterBackend = FakeLaterBackend()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            networkMonitor = network,
            laterBackend = laterBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://example.com/arch-doc"))
        assertEquals(DocumentLocations.LATER, docDao.getById("arch_doc")!!.location)

        now += 1_000L
        harness.syncCoordinator.archiveArticle("arch_doc")
        val pending = outboxDao.getAllOrdered()
        assertTrue(pending.none { it.mutationType == MutationTypes.MOVE_TO_LATER })
        assertEquals(listOf(MutationTypes.ARCHIVE_ARTICLE), pending.map { it.mutationType })

        network.setState(isConnected = true, isUnmeteredWifi = true)
        laterBackend.failMoveOrArchiveException = BackendException.TransientServer(503, "Service Unavailable")
        assertFalse(harness.syncCoordinator.flushOutbox())
        assertEquals(1, outboxDao.getAllOrdered().single().attemptCount)

        laterBackend.failMoveOrArchiveException = null
        assertTrue(harness.syncCoordinator.flushOutbox())
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertTrue(laterBackend.movedToLaterCalls.isEmpty())
        assertEquals(listOf("arch_doc"), laterBackend.archivedCalls)
    }

    @Test
    fun saveExternalUrlToLater_pendingMoveToLaterSurvivesTransientPreSyncFailureWithoutPruningLocalHtml() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("save_url_sync_survive_test")
        val now = 1_760_400_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.LATER to TabSyncState(accountId = accId, lastFullSyncEpochMs = now - 60_000L, lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 60_000L)),
            ),
        )
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val laterBackend = FakeLaterBackend(
            archiveDocs = listOf(
                testNormalizedDocument(
                    remoteId = "arch_keep",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.ARCHIVE,
                    title = "Archived Keep",
                    sourceUrl = "https://arch.example.com/keep",
                    addedAtMs = 1_000L,
                    remoteUpdatedAtMs = 2_000L,
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.LATER),
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = prefs,
            laterBackend = laterBackend,
            nowMs = { now },
        )
        val cachedHtmlFile = harness.downloadManager.articleHtmlFile("arch_keep").apply {
            parentFile?.mkdirs()
            writeText("<p>Preserved offline HTML</p>")
        }
        docDao.upsert(
            ReaderDocumentEntity(
                id = "arch_keep",
                tabSlot = TabSlot.LATER.name,
                accountId = accId,
                remoteId = "arch_keep",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archived Keep",
                sourceUrl = "https://arch.example.com/keep",
                isDownloaded = true,
                localContentPath = cachedHtmlFile.absolutePath,
                addedAtMs = 1_000L,
                sortTimestampMs = 1_000L,
            ),
        )

        laterBackend.failMoveOrArchiveException = BackendException.TransientServer(503, "Service Unavailable")
        assertTrue(harness.syncCoordinator.saveExternalUrlToLater("https://arch.example.com/keep"))
        assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
        val afterSync = docDao.getById("arch_keep")!!
        assertEquals(DocumentLocations.LATER, afterSync.location)
        assertTrue(afterSync.isDownloaded)
        assertTrue(cachedHtmlFile.exists())

        laterBackend.failMoveOrArchiveException = null
        assertTrue(harness.syncCoordinator.flushOutbox())
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "arch_keep" })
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
    fun flushOutbox_dropsMalformedSaveUrlToLaterPayloadPermanentlyOnFirstAttempt() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("save_url_malformed_outbox_test")
        val now = 1_760_600_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val outboxDao = InMemoryOutboxDao()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            outboxDao = outboxDao,
            nowMs = { now },
        )

        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = accId,
                docId = "save_url:malformed",
                mutationType = MutationTypes.SAVE_URL_TO_LATER,
                payloadJson = """{"url":"https://example.com:99999/bad"}""",
                createdAtMs = now,
            ),
        )

        assertFalse(harness.syncCoordinator.flushOutbox())
        assertTrue(
            "Malformed SAVE_URL_TO_LATER payload must be dropped permanently on first flush",
            outboxDao.getAllOrdered().isEmpty(),
        )
        assertTrue(harness.laterBackend.savedUrls.isEmpty())
        assertTrue(harness.syncCoordinator.lastSyncErrorFlow.value.orEmpty().contains("Invalid"))
    }

    @Test
    fun moveArticleToLater_preservesPendingFavoriteAndProgressOutboxRowsRebindsToLaterAndRetainsAcrossReconcile() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("move_to_later_preserve_outbox_test")
        var now = 1_760_700_000_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val accId = acc.id.value
        val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "feed_fav_doc",
                    tabSlot = TabSlot.FEED.name,
                    accountId = accId,
                    remoteId = "feed_fav_doc",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Feed Favorite Article",
                    isSeen = false,
                    isFavorite = false,
                    readingProgress = 0f,
                    tagsJson = """["tech"]""",
                    addedAtMs = 1_000L,
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.LATER to TabSyncState(
                    accountId = accId,
                    lastFullSyncEpochMs = now - 60_000L,
                    lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 60_000L),
                    backfillCompleted = true,
                ),
            ),
        )
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = "feed_fav_doc",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.FEED,
                    title = "Feed Favorite Article",
                    isFavorite = false,
                    readingProgress = 0f,
                    remoteUpdatedAtMs = now,
                    opaqueTagsJson = """["tech"]""",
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
            laterBackend = laterBackend,
            nowMs = { now },
        )

        // Queue offline favorite, progress, and stale unseen in FEED
        harness.syncCoordinator.setDocumentFavorite("feed_fav_doc", true)
        now += 100L
        harness.syncCoordinator.recordReadingProgress("feed_fav_doc", 0.45f, enqueueSync = true)
        now += 100L
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.FEED.name,
                accountId = accId,
                docId = "feed_fav_doc",
                mutationType = MutationTypes.MARK_UNSEEN,
                payloadJson = "{}",
                createdAtMs = now,
            ),
        )

        now += 100L
        harness.syncCoordinator.moveArticleToLater("feed_fav_doc")

        val movedDoc = docDao.getById("feed_fav_doc")!!
        assertEquals(TabSlot.LATER.name, movedDoc.tabSlot)
        assertEquals(DocumentLocations.LATER, movedDoc.location)
        assertTrue(movedDoc.isFavorite)
        assertEquals(0.45f, movedDoc.readingProgress, 0.001f)

        val outboxAfterMove = outboxDao.getAllOrdered()
        assertTrue(outboxAfterMove.all { it.tabSlot == TabSlot.LATER.name && it.accountId == accId })
        val typesAfterMove = outboxAfterMove.map { it.mutationType }.toSet()
        assertTrue(MutationTypes.SET_FAVORITE in typesAfterMove)
        assertTrue(MutationTypes.UPDATE_PROGRESS in typesAfterMove)
        assertTrue(MutationTypes.MOVE_TO_LATER in typesAfterMove)
        assertTrue(MutationTypes.MARK_SEEN in typesAfterMove)
        assertFalse(MutationTypes.MARK_UNSEEN in typesAfterMove)

        // Even if pre-sync outbox fails transiently during syncTab(LATER), reconcile retains favorite & progress
        network.setState(isConnected = true, isUnmeteredWifi = true)
        laterBackend.failMoveOrArchiveException = BackendException.TransientServer(503, "Offline")
        laterBackend.failBulkException = BackendException.TransientServer(503, "Offline")
        assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = false))

        val afterReconcile = docDao.getById("feed_fav_doc")!!
        assertTrue("isFavorite must survive LATER reconcile while SET_FAVORITE is pending", afterReconcile.isFavorite)
        assertEquals(0.45f, afterReconcile.readingProgress, 0.001f)
        assertEquals(DocumentLocations.LATER, afterReconcile.location)

        // Recovery flushes all rebound mutations under LATER
        laterBackend.failMoveOrArchiveException = null
        laterBackend.failBulkException = null
        assertTrue(harness.syncCoordinator.flushOutboxForTab(TabSlot.LATER))
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertTrue(laterBackend.favoriteCalls.any { it.first == "feed_fav_doc" && it.second })
        assertTrue(laterBackend.progressUpdates.any { it.first == "feed_fav_doc" && kotlin.math.abs(it.second - 0.45f) < 0.001f })
        assertTrue(laterBackend.movedToLaterCalls.any { it.first == "feed_fav_doc" })
    }

    @Test
    fun outboxProcessor_readwise403RestBulk207AndMcpShortCircuitZeroAttemptsZeroDropsAndSetNeedsReauth() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("outbox_403_reauth_test")
        val server = MockWebServer()
        val okHttp = OkHttpClient()
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val feedAcc = AccountRecord(
                id = AccountId("rw_feed_403"),
                provider = ProviderType.READWISE,
                displayLabel = "Token ••••1111",
                serverHost = server.hostName,
                credentials = AuthCredentials.ReadwiseToken("tok_feed_1", sha256Hex("tok_feed_1")),
                useBareLocalIds = true,
            )
            val laterAcc = AccountRecord(
                id = AccountId("rw_later_403"),
                provider = ProviderType.READWISE,
                displayLabel = "Token ••••2222",
                serverHost = server.hostName,
                credentials = AuthCredentials.ReadwiseToken("tok_later_2", sha256Hex("tok_later_2")),
                useBareLocalIds = true,
            )
            val booksAcc = AccountRecord(
                id = AccountId("rw_books_403"),
                provider = ProviderType.READWISE,
                displayLabel = "Token ••••3333",
                serverHost = server.hostName,
                credentials = AuthCredentials.ReadwiseToken("tok_books_3", sha256Hex("tok_books_3")),
                useBareLocalIds = true,
            )
            val accountStore = InMemoryAccountStore(
                com.epod.reader.backends.auth.AccountStoreSnapshot(
                    version = 1,
                    legacyMigrationDone = true,
                    accounts = listOf(feedAcc, laterAcc, booksAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to feedAcc.id,
                        TabSlot.LATER to laterAcc.id,
                        TabSlot.BOOKS to booksAcc.id,
                    ),
                ),
            )
            val outboxDao = InMemoryOutboxDao()
            outboxDao.insertAll(
                listOf(
                    OutboxMutationEntity(
                        id = 1L,
                        tabSlot = TabSlot.FEED.name,
                        accountId = feedAcc.id.value,
                        docId = "doc_feed_207",
                        mutationType = MutationTypes.MARK_SEEN,
                        payloadJson = "{}",
                        createdAtMs = 1_000L,
                        attemptCount = 3,
                    ),
                    OutboxMutationEntity(
                        id = 2L,
                        tabSlot = TabSlot.LATER.name,
                        accountId = laterAcc.id.value,
                        docId = "doc_later_403",
                        mutationType = MutationTypes.ARCHIVE_ARTICLE,
                        payloadJson = "{}",
                        createdAtMs = 2_000L,
                        attemptCount = 4,
                    ),
                    OutboxMutationEntity(
                        id = 3L,
                        tabSlot = TabSlot.BOOKS.name,
                        accountId = booksAcc.id.value,
                        docId = "doc_book_mcp_403",
                        mutationType = MutationTypes.SET_BOOK_STATUS,
                        payloadJson = """{"status":"FINISHED","targetProgress":1.0,"remoteBookId":"9001","title":"Book"}""",
                        createdAtMs = 3_000L,
                        attemptCount = 5,
                    ),
                ),
            )
            val registry = DefaultBackendRegistry(
                callFactory = okHttp,
                credentialsUpdater = AccountCredentialsUpdater { _, _, _ -> true },
                accountExtrasStore = accountStore,
                readwiseBaseUrl = baseUrl,
                readwiseMcpUrl = "$baseUrl/mcp",
                nowMs = { DEFAULT_TEST_NOW_MS },
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                outboxDao = outboxDao,
                backendRegistry = registry,
            )

            // 1. Bulk 207 sub-status 403 on FEED
            server.enqueue(
                MockResponse().setResponseCode(207).setBody(
                    """{"results":[{"id":"doc_feed_207","status":403,"error":"Forbidden"}]}""",
                ),
            )
            assertFalse(harness.syncCoordinator.flushOutboxForTab(TabSlot.FEED))
            assertTrue(accountStore.accountFor(feedAcc.id)!!.needsReauth)
            assertTrue(harness.syncCoordinator.tabStatusFlow.value.getValue(TabSlot.FEED).needsReauth)
            assertEquals(3, outboxDao.getOrderedForTab(TabSlot.FEED.name).single().attemptCount)

            // 2. REST 403 on LATER
            server.enqueue(MockResponse().setResponseCode(403))
            assertFalse(harness.syncCoordinator.flushOutboxForTab(TabSlot.LATER))
            assertTrue(accountStore.accountFor(laterAcc.id)!!.needsReauth)
            assertTrue(harness.syncCoordinator.tabStatusFlow.value.getValue(TabSlot.LATER).needsReauth)
            assertEquals(4, outboxDao.getOrderedForTab(TabSlot.LATER.name).single().attemptCount)

            // 3. MCP 403 on BOOKS
            server.enqueue(MockResponse().setResponseCode(403))
            assertFalse(harness.syncCoordinator.flushOutboxForTab(TabSlot.BOOKS))
            assertTrue(accountStore.accountFor(booksAcc.id)!!.needsReauth)
            assertTrue(harness.syncCoordinator.tabStatusFlow.value.getValue(TabSlot.BOOKS).needsReauth)
            assertEquals(5, outboxDao.getOrderedForTab(TabSlot.BOOKS.name).single().attemptCount)

            assertEquals(3, outboxDao.getAllOrdered().size)
        } finally {
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
            server.shutdown()
        }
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
    fun flushOutbox_deletesSucceededRowsEvenOnUnauthorizedOrCancellation_andRespectsHasNewerMutation() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("outbox_finally_delete_test")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val docFavId = buildLocalDocId(acc, "fav_doc")
        val docArchId = buildLocalDocId(acc, "arch_doc")
        val outboxDao = InMemoryOutboxDao()
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = docFavId,
                    tabSlot = TabSlot.LATER.name,
                    providerId = acc.provider.id,
                    accountId = acc.id.value,
                    remoteId = "fav_doc",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Fav Doc",
                ),
                ReaderDocumentEntity(
                    id = docArchId,
                    tabSlot = TabSlot.LATER.name,
                    providerId = acc.provider.id,
                    accountId = acc.id.value,
                    remoteId = "arch_doc",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Arch Doc",
                ),
            ),
        )
        val laterBackend = FakeLaterBackend(
            failMoveOrArchiveException = BackendException.Unauthorized(401, "Expired token"),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.LATER),
            documentDao = docDao,
            outboxDao = outboxDao,
            laterBackend = laterBackend,
        )

        // Seed superseded m1 (false), active m2 (true), and failing m3 (401)
        val m1Id = outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                docId = docFavId,
                mutationType = MutationTypes.SET_FAVORITE,
                payloadJson = SharedJson.json.encodeToString(
                    SetFavoriteMutationPayload.serializer(),
                    SetFavoriteMutationPayload(isFavorite = false),
                ),
                createdAtMs = 1000L,
            ),
        )
        val m2Id = outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                docId = docFavId,
                mutationType = MutationTypes.SET_FAVORITE,
                payloadJson = SharedJson.json.encodeToString(
                    SetFavoriteMutationPayload.serializer(),
                    SetFavoriteMutationPayload(isFavorite = true),
                ),
                createdAtMs = 2000L,
            ),
        )
        val m3Id = outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                docId = docArchId,
                mutationType = MutationTypes.ARCHIVE_ARTICLE,
                payloadJson = "{}",
                createdAtMs = 3000L,
            ),
        )

        assertFalse(harness.syncCoordinator.flushOutboxForTab(TabSlot.LATER))
        assertEquals(1, laterBackend.favoriteCalls.size)
        assertEquals(true, laterBackend.favoriteCalls.single().second)
        assertNull("Superseded favorite row must be deleted", outboxDao.getById(m1Id))
        assertNull("Succeeded favorite row must be deleted even after later 401", outboxDao.getById(m2Id))
        assertEquals(m3Id, outboxDao.getById(m3Id)?.id)

        // Clear needsReauth set by 401 above and verify CancellationException STILL deletes prior succeeded item in finally
        harness.accountStore.markNeedsReauth(acc.id, false)
        laterBackend.failMoveOrArchiveException = kotlinx.coroutines.CancellationException("Cancelled mid-flush")
        val m4Id = outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                docId = docFavId,
                mutationType = MutationTypes.SET_FAVORITE,
                payloadJson = SharedJson.json.encodeToString(
                    SetFavoriteMutationPayload.serializer(),
                    SetFavoriteMutationPayload(isFavorite = false),
                ),
                createdAtMs = 4000L,
            ),
        )
        outboxDao.deleteByIds(listOf(m3Id))
        val m5Id = outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                docId = docArchId,
                mutationType = MutationTypes.ARCHIVE_ARTICLE,
                payloadJson = "{}",
                createdAtMs = 5000L,
            ),
        )
        var cancelled = false
        try {
            harness.syncCoordinator.flushOutboxForTab(TabSlot.LATER)
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertNull("Succeeded m4 must be deleted in NonCancellable finally on cancellation", outboxDao.getById(m4Id))
        assertEquals(m5Id, outboxDao.getById(m5Id)?.id)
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
    fun outboxUpdateProgress_adoptsNewerRemoteProgressAndReconcilerYieldsStalePendingProgress() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("progress_conflict_guard_test")
        val t1 = 1_760_000_000_000L
        val t2 = t1 + 3_600_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val book = ReaderDocumentEntity(
            id = "book_commute",
            tabSlot = TabSlot.BOOKS.name,
            accountId = acc.id.value,
            remoteId = "book_commute",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Commute Book",
            readingProgress = 0.10f,
            lastReadAtMs = t1,
            remoteUpdatedAtMs = t1,
            sortTimestampMs = t1,
        )
        val article = ReaderDocumentEntity(
            id = "art_commute",
            tabSlot = TabSlot.LATER.name,
            accountId = acc.id.value,
            remoteId = "art_commute",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Commute Article",
            readingProgress = 0.10f,
            lastReadAtMs = t1,
            remoteUpdatedAtMs = t1,
            sortTimestampMs = t1,
        )
        val docDao = InMemoryReaderDocumentDao(listOf(book, article))
        val outboxDao = InMemoryOutboxDao()
        outboxDao.insert(
            OutboxMutationEntity(
                id = 1L,
                tabSlot = TabSlot.BOOKS.name,
                accountId = acc.id.value,
                docId = book.id,
                mutationType = MutationTypes.UPDATE_PROGRESS,
                payloadJson = """{"readingProgress":0.10}""",
                createdAtMs = t1,
            ),
        )
        outboxDao.insert(
            OutboxMutationEntity(
                id = 2L,
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                docId = article.id,
                mutationType = MutationTypes.UPDATE_PROGRESS,
                payloadJson = """{"readingProgress":0.10}""",
                createdAtMs = t1,
            ),
        )

        // 1. CatalogReconciler yields stale pending UPDATE_PROGRESS (T1) when remote is newer (T2 > T1)
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            nowMs = { t2 },
        )
        val reconciler = CatalogReconciler(harness.downloadManager, nowMs = { t2 })
        reconciler.reconcileBooks(
            documentDao = docDao,
            outboxDao = outboxDao,
            account = acc,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = listOf(
                    testNormalizedBook(
                        remoteDocId = "book_commute",
                        shelf = NormalizedBookShelf.CURRENTLY_READING,
                        readingProgress = 0.25f,
                        remoteUpdatedAtMs = t2,
                    ),
                ),
            ),
        )
        assertEquals(0.25f, docDao.getById(book.id)!!.readingProgress, 1e-4f)

        reconciler.reconcileArticlesForTab(
            documentDao = docDao,
            outboxDao = outboxDao,
            tabSlot = TabSlot.LATER,
            account = acc,
            syncResult = com.epod.reader.backends.model.BackendSyncResult(
                items = listOf(
                    testNormalizedDocument(
                        remoteId = "art_commute",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        readingProgress = 0.35f,
                        remoteUpdatedAtMs = t2,
                    ),
                ),
            ),
            feedCutoffMs = 0L,
        )
        assertEquals(0.35f, docDao.getById(article.id)!!.readingProgress, 1e-4f)

        // 2. Outbox flush adopts newer RemoteProgressState returned by backend and deletes outbox row
        docDao.upsert(book) // reset local back to 0.10 @ T1
        var capturedLocalTs = -1L
        harness.booksBackend.updateProgressHandler = { _, _, localUpdatedAtMs ->
            capturedLocalTs = localUpdatedAtMs
            com.epod.reader.backends.model.RemoteProgressState(
                readingProgress = 0.25f,
                remoteUpdatedAtMs = t2,
            )
        }
        assertTrue(harness.syncCoordinator.flushOutboxForTab(TabSlot.BOOKS))
        assertEquals(t1, capturedLocalTs)
        val adopted = docDao.getById(book.id)!!
        assertEquals(0.25f, adopted.readingProgress, 1e-4f)
        assertEquals(t2, adopted.remoteUpdatedAtMs)
        assertEquals(t2, adopted.lastReadAtMs)
        assertEquals(t2, adopted.sortTimestampMs)
        assertTrue(outboxDao.getOrderedForTab(TabSlot.BOOKS.name).isEmpty())
    }

    @Test
    fun outboxUpdateProgress_newerRemoteDoesNotOverwriteNewerLocalCheckpointOrArchivedArticle() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("newer_remote_guards_test")
        val t1 = 1_760_000_000_000L
        val t2 = t1 + 60_000L
        val t3 = t2 + 60_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()

        // Case 1: Local book already has a newer 15s checkpoint (0.50 @ T3 > remote T2)
        val checkpointedBook = ReaderDocumentEntity(
            id = "book_newer_ckpt",
            tabSlot = TabSlot.BOOKS.name,
            accountId = acc.id.value,
            remoteId = "book_newer_ckpt",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = BookStatus.READING.mcpShelf,
            title = "Checkpointed Book",
            readingProgress = 0.50f,
            lastReadAtMs = t3,
            remoteUpdatedAtMs = t1,
            sortTimestampMs = t3,
        )
        // Case 2: Local article was archived locally (progress 1.0 @ T1)
        val archivedArticle = ReaderDocumentEntity(
            id = "art_archived",
            tabSlot = TabSlot.LATER.name,
            accountId = acc.id.value,
            remoteId = "art_archived",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.ARCHIVE,
            title = "Archived Article",
            readingProgress = 1f,
            lastReadAtMs = t1,
            remoteUpdatedAtMs = t1,
            sortTimestampMs = t1,
        )
        val docDao = InMemoryReaderDocumentDao(listOf(checkpointedBook, archivedArticle))
        val outboxDao = InMemoryOutboxDao()
        outboxDao.insert(
            OutboxMutationEntity(
                id = 1L,
                tabSlot = TabSlot.BOOKS.name,
                accountId = acc.id.value,
                docId = checkpointedBook.id,
                mutationType = MutationTypes.UPDATE_PROGRESS,
                payloadJson = """{"readingProgress":0.10}""",
                createdAtMs = t1,
            ),
        )
        outboxDao.insert(
            OutboxMutationEntity(
                id = 2L,
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                docId = archivedArticle.id,
                mutationType = MutationTypes.UPDATE_PROGRESS,
                payloadJson = """{"readingProgress":0.10}""",
                createdAtMs = t1,
            ),
        )

        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            nowMs = { t3 },
        )
        harness.booksBackend.updateProgressHandler = { _, _, _ ->
            com.epod.reader.backends.model.RemoteProgressState(readingProgress = 0.25f, remoteUpdatedAtMs = t2)
        }
        harness.laterBackend.updateProgressHandler = { _, _, _ ->
            com.epod.reader.backends.model.RemoteProgressState(readingProgress = 0.25f, remoteUpdatedAtMs = t2)
        }

        assertTrue(harness.syncCoordinator.flushOutbox())
        assertTrue(outboxDao.getAllOrdered().isEmpty())

        // Newer local checkpoint (0.50 @ T3) must NOT be regressed to 0.25 @ T2
        val afterBook = docDao.getById(checkpointedBook.id)!!
        assertEquals(0.50f, afterBook.readingProgress, 1e-4f)
        assertEquals(t3, afterBook.lastReadAtMs)

        // Archived article (1.0) must NOT be regressed to 0.25 @ T2
        val afterArticle = docDao.getById(archivedArticle.id)!!
        assertEquals(DocumentLocations.ARCHIVE, afterArticle.location)
        assertEquals(1f, afterArticle.readingProgress, 1e-4f)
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
    fun saveExternalUrlToLater_legacyOutboxPayloadAndOversizedHtmlFallbackAndNoRawHtmlInOutbox() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("save_url_legacy_oversized_test")
        val now = 1_760_600_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID
        val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
        val docDao = InMemoryReaderDocumentDao()
        val outboxDao = InMemoryOutboxDao()
        val laterBackend = FakeLaterBackend()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            outboxDao = outboxDao,
            networkMonitor = network,
            laterBackend = laterBackend,
            nowMs = { now },
        )

        // 1. Legacy {"url":"..."} row in sync_outbox deserializes and flushes with metadata == null
        val legacyUrl = "https://legacy.example.com/article"
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = accId.value,
                docId = buildSaveUrlOutboxDocId(accId, legacyUrl),
                mutationType = MutationTypes.SAVE_URL_TO_LATER,
                payloadJson = """{"url":"$legacyUrl"}""",
                createdAtMs = now - 5_000L,
            ),
        )

        // 2. Oversized full-text HTML (> 2_000_000 bytes) is never stored in outbox and falls back to metadata-only
        val oversizedFile = harness.downloadManager.articleHtmlFile("feed_oversized").apply {
            parentFile?.mkdirs()
            writeText("<p>" + "a".repeat(2_000_050) + "</p>")
        }
        val oversizedSourceDoc = ReaderDocumentEntity(
            id = "feed_oversized",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.FEEDBIN.id,
            accountId = "fb_1",
            remoteId = "oversized_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Oversized Article",
            author = "Dana",
            coverUrl = "https://cdn.example.com/oversized.jpg",
            feedPublishedAtMs = 1_710_000_000_000L,
            sourceUrl = "https://oversized.example.com/post",
            isDownloaded = true,
            localContentPath = oversizedFile.absolutePath,
            isFullTextFetched = true,
        )
        docDao.upsert(oversizedSourceDoc)

        assertTrue(
            harness.syncCoordinator.saveExternalUrlToLater(
                rawUrl = "https://oversized.example.com/post",
                sourceDoc = oversizedSourceDoc,
            ),
        )
        val queued = outboxDao.getAllOrdered()
        assertEquals(2, queued.size)
        val oversizedRow = queued.first { it.payloadJson.contains("oversized.example.com") }
        assertFalse("Raw HTML must never be stored in sync_outbox", oversizedRow.payloadJson.contains("<p>"))
        assertFalse(oversizedRow.payloadJson.contains("aaaa"))

        network.setState(isConnected = true, isUnmeteredWifi = true)
        assertTrue(harness.syncCoordinator.flushOutbox())
        assertTrue(outboxDao.getAllOrdered().isEmpty())

        val legacyCall = laterBackend.saveUrlCalls.first { it.url == legacyUrl }
        assertNull(legacyCall.metadata)

        val oversizedCall = laterBackend.saveUrlCalls.first { it.url == "https://oversized.example.com/post" }
        assertEquals(
            SaveUrlMetadata(
                title = "Oversized Article",
                author = "Dana",
                publishedAtMs = 1_710_000_000_000L,
                imageUrl = "https://cdn.example.com/oversized.jpg",
                html = null,
                shouldCleanHtml = false,
            ),
            oversizedCall.metadata,
        )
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
    fun syncCoordinator_gatesCompletedSessionsByCapabilityHandlesFinishedBooksAndRestart() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        var now = 1_700_000_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val epubBytes = ReaderTestFixtures.minimalEpubBytes("Book One")
        val coverBytes = ReaderTestFixtures.makeValidPngHeader(100, 150)
        val rawUrl = "https://s3.example.com/books/b_fin.epub"
        val coverUrl = "https://covers.example.com/b_fin.png"

        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "fin_restart",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = accId,
                    remoteId = "fin_restart",
                    remoteBookId = "rw_restart",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.ARCHIVE,
                    shelf = BookStatus.FINISHED.mcpShelf,
                    title = "Old Finished",
                    readingProgress = 1f,
                    lastReadAtMs = now,
                ),
            ),
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = "b_reading",
                    remoteBookId = "rw_reading",
                    shelf = NormalizedBookShelf.CURRENTLY_READING,
                    coverUrl = coverUrl,
                    rawDownloadUrl = rawUrl,
                    remoteUpdatedAtMs = now,
                ),
                testNormalizedBook(
                    remoteDocId = "fin_1",
                    shelf = NormalizedBookShelf.FINISHED,
                    location = NormalizedArticleLocation.ARCHIVE,
                    title = "Finished One",
                    coverUrl = coverUrl,
                    rawDownloadUrl = rawUrl,
                    lastActivityAtMs = now - 1_000L,
                ),
                testNormalizedBook(
                    remoteDocId = "fin_restart",
                    remoteBookId = "rw_restart",
                    shelf = NormalizedBookShelf.CURRENTLY_READING,
                    location = NormalizedArticleLocation.LATER,
                    title = "Old Finished",
                    readingProgress = 0.9f,
                    remoteUpdatedAtMs = now - 60_000L,
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempFolder.newFolder("books_cap_fin"),
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
            documentDao = docDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false, postSessionsToFeed = true),
            assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(rawUrl to epubBytes, coverUrl to coverBytes)),
            booksBackend = booksBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
        assertTrue(docDao.getById("b_reading")!!.isDownloaded)
        val fin = docDao.getById("fin_1")!!
        assertFalse("Finished book does not auto-download EPUB", fin.isDownloaded)
        assertNotNull("Finished book still caches cover", fin.localCoverPath)
        assertTrue(harness.syncCoordinator.downloadDocumentNow("fin_1")!!.isDownloaded)

        // recordCompletedSession sends when supportsReadingSessions == true
        val session = CompletedBookSession(
            docId = "b_reading",
            remoteBookId = "rw_reading",
            startTimeIso = "2025-01-01T00:00:00Z",
            endTimeIso = "2025-01-01T00:10:00Z",
            durationSeconds = 600,
            startProgress = 0.25f,
            endProgress = 0.45f,
        )
        harness.syncCoordinator.recordCompletedSession(session)
        assertEquals(1, booksBackend.recordedSessions.size)

        // markBookFinished prunes EPUB cleanly
        harness.syncCoordinator.markBookFinished("b_reading")
        val finished = docDao.getById("b_reading")!!
        assertFalse(finished.isDownloaded)
        assertEquals(DocumentLocations.ARCHIVE, finished.location)
        assertFalse(harness.downloadManager.bookEpubFile("b_reading").exists())

        // restartFinishedBook ignores stale remote progress older than local restart
        now += 1_000L
        harness.syncCoordinator.restartFinishedBook("fin_restart")
        assertEquals(0f, docDao.getById("fin_restart")!!.readingProgress, 0.001f)
        assertTrue(harness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = false))
        assertEquals(0f, docDao.getById("fin_restart")!!.readingProgress, 0.001f)

        // supportsReadingSessions == false drops nothing and enqueues nothing
        val noSessionsBooks = FakeBooksBackend(
            capabilities = com.epod.reader.testutil.TEST_READWISE_BOOKS_CAPS.copy(supportsReadingSessions = false),
        )
        val noSessionsHarness = TestSyncHarness(
            tempDir = tempFolder.newFolder("no_sessions_cap"),
            ioDispatcher = ioDispatcher,
            outboxDao = InMemoryOutboxDao(),
            booksBackend = noSessionsBooks,
            nowMs = { now },
        )
        noSessionsHarness.syncCoordinator.recordCompletedSession(session)
        assertTrue(noSessionsHarness.outboxDao.getAllOrdered().isEmpty())
        assertTrue(noSessionsBooks.recordedSessions.isEmpty())
    }

    @Test
    fun persistedSessionRecovery_survivesProcessKillTransientOutageAndLegacyReadwiseBookId() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val now = 1_700_400_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val prefs = InMemoryAppPreferences(postSessionsToFeed = true)
        prefs.persistedBookSessionJson =
            """{"docId":"book_p","readwiseBookId":"rw_legacy_55","pageCount":300,"sessionStartWallMs":${now - 600_000L},"lastActiveWallMs":${now - 300_000L},"startProgress":0.10,"currentProgress":0.25,"accumulatedActiveMs":180000,"isScreenInteractive":true,"lastInteractionMs":${now - 300_000L},"validPageTurns":3}"""
        val booksBackend = FakeBooksBackend(failCreateSessionException = IOException("Temporary network glitch"))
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
        val harness = TestSyncHarness(
            tempDir = tempFolder.newFolder("persisted_session_recovery"),
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.BOOKS),
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = prefs,
            booksBackend = booksBackend,
            sessionTracker = ReadingSessionTracker(nowMs = { now }, checkpointStore = SessionCheckpointStore.fromPreferences(prefs)),
            nowMs = { now },
        )

        assertFalse(harness.syncCoordinator.flushOutboxForTab(TabSlot.BOOKS))
        assertNull(prefs.persistedBookSessionJson)
        assertEquals(1, outboxDao.getOrderedForTab(TabSlot.BOOKS.name).single().attemptCount)

        booksBackend.failCreateSessionException = null
        assertTrue(harness.syncCoordinator.flushOutboxForTab(TabSlot.BOOKS))
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertEquals("rw_legacy_55", booksBackend.recordedSessions.single().remoteBookId)
        assertEquals(180, booksBackend.recordedSessions.single().durationSeconds)
    }

    @Test
    fun syncCoordinator_isolatesBulkUpdateOutcomesAndResetsUnseenProgress() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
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
            tempDir = tempFolder.newFolder("bulk_outcome_isolation"),
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.FEED),
            documentDao = docDao,
            outboxDao = outboxDao,
            feedBackend = feedBackend,
        )

        harness.syncCoordinator.markArticlesSeen(listOf("f_ok", "f_perm", "f_trans"), flushImmediately = true)
        val remaining = outboxDao.getOrderedForTab(TabSlot.FEED.name)
        assertEquals(listOf("f_trans"), remaining.map { it.docId })
        assertEquals(1, remaining.single().attemptCount)

        harness.syncCoordinator.markArticleUnseen("f_trans")
        val unseen = docDao.getById("f_trans")!!
        assertFalse(unseen.isSeen)
        assertEquals(0f, unseen.readingProgress, 0.001f)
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
