package com.epod.reader.data

import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.DefaultBackendRegistry
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.common.SharedJson
import com.epod.reader.backends.common.sha256Hex
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedBookShelf
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedBook
import com.epod.reader.testutil.testNormalizedDocument
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.CatalogReconciler
import com.epod.reader.data.sync.SetBookStatusMutationPayload
import com.epod.reader.data.sync.SetFavoriteMutationPayload

@OptIn(ExperimentalCoroutinesApi::class)
class OutboxMutationsAndAuthTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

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

}
