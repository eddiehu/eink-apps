package com.epod.reader.data

import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.api.RangeBytesResult
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.ExtractedArticleContent
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testGReaderAccount
import com.epod.reader.testutil.testNormalizedBook
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.db.BookSeriesMetadataUpdate
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.InlineHtmlUpdate
import com.epod.reader.data.db.LocalCoverUpdate
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.data.sync.SyncProgress


@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorFeedAndLaterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun syncAll_isolatesFeed401AndLeavesLaterAndBooksHealthyWithCachedFeedIntact() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("multi_tab_401_isolation")
        val greaderAcc = testGReaderAccount(username = "alice")
        val readwiseAcc = InMemoryAccountStore.readwiseLegacyRecord()
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(greaderAcc, readwiseAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to greaderAcc.id,
                    TabSlot.LATER to readwiseAcc.id,
                    TabSlot.BOOKS to readwiseAcc.id,
                ),
            ),
        )
        val feedDocId = buildLocalDocId(greaderAcc, "item_1")
        val cachedFeedDoc = ReaderDocumentEntity(
            id = feedDocId,
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.GREADER.id,
            accountId = greaderAcc.id.value,
            remoteId = "item_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Cached Offline Feed Story",
            isDownloaded = true,
        )
        val docDao = InMemoryReaderDocumentDao(listOf(cachedFeedDoc))
        val outboxDao = InMemoryOutboxDao()
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.FEED.name,
                accountId = greaderAcc.id.value,
                docId = feedDocId,
                mutationType = MutationTypes.MARK_SEEN,
                payloadJson = "{}",
                createdAtMs = 1_000L,
            ),
        )

        val feedBackend = FakeFeedBackend(
            capabilities = TEST_READWISE_FEED_CAPS.copy(
                supportsManualFullTextFetch = true,
            ),
            failSyncException = BackendException.Unauthorized(401, "GReader session expired"),
            failBulkException = BackendException.Unauthorized(401, "GReader session expired"),
        )
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = "later_ok",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Healthy Later Story",
                    htmlContent = "<p>Later works</p>",
                ),
            ),
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(
                testNormalizedBook(
                    remoteDocId = "book_ok",
                    title = "Healthy Book",
                ),
            ),
        )
        val registry = FakeBackendRegistry(
            listOf(
                FakeBackendProvider(
                    descriptor = BackendDescriptor(
                        provider = ProviderType.GREADER,
                        displayName = ProviderType.GREADER.displayName,
                        supportedTabs = ProviderType.GREADER.supportedTabs,
                        authSpec = FakeBackendRegistry.readwiseOnly(
                            feedBackend,
                            laterBackend,
                            booksBackend,
                        ).providerFor(ProviderType.READWISE).descriptor.authSpec,
                        capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                    ),
                    feed = feedBackend,
                ),
                FakeBackendRegistry.readwiseOnly(feedBackend, laterBackend, booksBackend)
                    .providerFor(ProviderType.READWISE),
            ),
        )

        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = registry,
        )

        val allOk = harness.syncCoordinator.syncAll(forceFullSync = true)
        assertFalse("syncAll returns false when one tab fails with 401", allOk)

        // Only GReader account marked needsReauth; Readwise remains healthy & synced!
        assertTrue(accountStore.accountFor(greaderAcc.id)!!.needsReauth)
        assertFalse(accountStore.accountFor(readwiseAcc.id)!!.needsReauth)

        val statuses = harness.syncCoordinator.tabStatusFlow.value
        assertTrue(statuses.getValue(TabSlot.FEED).needsReauth)
        assertFalse(statuses.getValue(TabSlot.LATER).needsReauth)
        assertNull(statuses.getValue(TabSlot.LATER).errorMessage)
        assertFalse(statuses.getValue(TabSlot.BOOKS).needsReauth)
        assertNull(statuses.getValue(TabSlot.BOOKS).errorMessage)

        // Cached Feed row and pending Feed outbox remain preserved offline
        assertNotNull(docDao.getById(feedDocId))
        assertEquals(1, outboxDao.getOrderedForTab(TabSlot.FEED.name).size)
        assertEquals(0, outboxDao.getOrderedForTab(TabSlot.FEED.name).single().attemptCount)

        // LATER & BOOKS synced normally
        assertNotNull(docDao.getById("later_ok"))
        assertNotNull(docDao.getById("book_ok"))
    }

    @Test
    fun disconnectTab_guardsEpochSharedFilesAndClearsBooksSessionOnlyWhenBooksDisconnected() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("disconnect_tab_test")
        val readwiseAcc = InMemoryAccountStore.readwiseLegacyRecord()
        val accountStore = InMemoryAccountStore.readwiseLegacy()
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
        prefs.setLastReadBookId("book_1")
        prefs.setLastReadLaterArticleId("shared_doc_moved_to_later")
        prefs.persistedBookSessionJson = """{"docId":"book_1","remoteBookId":"rw_1"}"""
        prefs.save(TabSlot.FEED, TabSyncState(accountId = readwiseAcc.id.value, lastSyncWatermark = "2026-01-01T00:00:00Z"))
        prefs.save(TabSlot.LATER, TabSyncState(accountId = readwiseAcc.id.value, lastSyncWatermark = "2026-01-01T00:00:00Z"))
        prefs.save(TabSlot.BOOKS, TabSyncState(accountId = readwiseAcc.id.value, lastSyncWatermark = "2026-01-01T00:00:00Z"))

        val feedEntered = CompletableDeferred<Unit>()
        val allowFeedReturn = CompletableDeferred<Unit>()
        val feedBackend = FakeFeedBackend(
            feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = "late_feed_resurrection",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Should Never Persist",
                    htmlContent = "<p>Late</p>",
                ),
            ),
            onSyncFeedHook = { _, _, _, _ ->
                feedEntered.complete(Unit)
                allowFeedReturn.await()
            },
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            preferences = prefs,
            feedBackend = feedBackend,
        )

        val sharedId = "shared_doc_moved_to_later"
        val sharedHtmlFile = harness.downloadManager.articleHtmlFile(sharedId).apply {
            parentFile?.mkdirs()
            writeText("<p>Shared Later HTML</p>")
        }
        val feedOnlyHtmlFile = harness.downloadManager.articleHtmlFile("feed_only").apply {
            parentFile?.mkdirs()
            writeText("<p>Feed Only</p>")
        }
        harness.documentDao.upsertAll(
            listOf(
                ReaderDocumentEntity(
                    id = sharedId,
                    tabSlot = TabSlot.LATER.name,
                    accountId = readwiseAcc.id.value,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Shared In Later",
                    isDownloaded = true,
                    localContentPath = sharedHtmlFile.absolutePath,
                ),
                ReaderDocumentEntity(
                    id = "feed_only",
                    tabSlot = TabSlot.FEED.name,
                    accountId = readwiseAcc.id.value,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Feed Only",
                    isDownloaded = true,
                    localContentPath = feedOnlyHtmlFile.absolutePath,
                ),
                ReaderDocumentEntity(
                    id = "book_1",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = readwiseAcc.id.value,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    title = "Book One",
                ),
            ),
        )
        harness.sessionTracker.onBookOpened(
            docId = "book_1",
            remoteBookId = "rw_1",
            initialProgress = 0.2f,
            pageCount = 100,
        )

        // Launch FEED sync, suspend mid-network, then disconnectTab(FEED)
        var feedDisconnectCallbacks = 0
        val harnessWithCallback = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = harness.documentDao,
            outboxDao = harness.outboxDao,
            preferences = prefs,
            feedBackend = feedBackend,
            onFeedDisconnected = { feedDisconnectCallbacks++ },
        )

        val syncJob = launch {
            harnessWithCallback.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true)
        }
        feedEntered.await()

        harnessWithCallback.syncCoordinator.disconnectTab(TabSlot.FEED)
        allowFeedReturn.complete(Unit)
        syncJob.join()

        // FEED binding, DB rows, and feed-only files are gone; late FEED sync must NOT resurrect
        assertNull(accountStore.bindingFor(TabSlot.FEED))
        assertTrue(harness.documentDao.getByTab(TabSlot.FEED.name).isEmpty())
        assertNull(harness.documentDao.getById("late_feed_resurrection"))
        assertNull(prefs.get(TabSlot.FEED))
        assertFalse(feedOnlyHtmlFile.exists())
        assertEquals(1, feedDisconnectCallbacks)

        // LATER shared file, LATER/BOOKS bindings, and BOOKS session state remain intact
        assertNotNull(accountStore.bindingFor(TabSlot.LATER))
        assertNotNull(accountStore.bindingFor(TabSlot.BOOKS))
        assertTrue(sharedHtmlFile.exists())
        assertNotNull(harness.documentDao.getById(sharedId))
        assertEquals("book_1", prefs.lastReadBookIdFlow.value)
        assertNotNull(prefs.persistedBookSessionJson)

        // Now disconnectTab(BOOKS) -> clears lastReadBookId, persistedBookSessionJson, sessionTracker
        harnessWithCallback.syncCoordinator.disconnectTab(TabSlot.BOOKS)
        assertNull(accountStore.bindingFor(TabSlot.BOOKS))
        assertTrue(harness.documentDao.getByTab(TabSlot.BOOKS.name).isEmpty())
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(prefs.persistedBookSessionJson)
        assertNull(harnessWithCallback.sessionTracker.activeDocId)
        assertTrue(readwiseAcc.id in harnessWithCallback.booksBackend.clearedSessionCacheAccounts)

        // LATER remains completely intact
        assertNotNull(accountStore.bindingFor(TabSlot.LATER))
        assertNotNull(harness.documentDao.getById(sharedId))
        assertEquals(sharedId, prefs.lastReadLaterArticleIdFlow.value)

        // Now disconnectTab(LATER) -> clears lastReadLaterArticleId without touching other prefs
        harnessWithCallback.syncCoordinator.disconnectTab(TabSlot.LATER)
        assertNull(accountStore.bindingFor(TabSlot.LATER))
        assertTrue(harness.documentDao.getByTab(TabSlot.LATER.name).isEmpty())
        assertNull(prefs.lastReadLaterArticleIdFlow.value)
    }

    @Test
    fun syncAll_coalescesReadwiseDeltaWatermarksAndFeedReconcilePreservesSharedFiles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("coalesce_shared_prune_test")
        val readwiseAcc = InMemoryAccountStore.readwiseLegacyRecord()
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
        prefs.save(
            TabSlot.FEED,
            TabSyncState(accountId = readwiseAcc.id.value, lastSyncWatermark = "2026-06-01T10:00:00Z"),
        )
        prefs.save(
            TabSlot.LATER,
            TabSyncState(accountId = readwiseAcc.id.value, lastSyncWatermark = "2026-06-01T08:00:00Z"),
        )
        prefs.save(
            TabSlot.BOOKS,
            TabSyncState(accountId = readwiseAcc.id.value, lastSyncWatermark = "2026-06-01T09:00:00Z"),
        )

        val movedId = "doc_moved_from_feed"
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = movedId,
                    tabSlot = TabSlot.FEED.name,
                    accountId = readwiseAcc.id.value,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Moving Story",
                    isDownloaded = true,
                ),
                ReaderDocumentEntity(
                    id = "unscanned_book",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = readwiseAcc.id.value,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    title = "Unscanned WTR",
                    shelf = "want_to_read",
                    seriesMetadataScanned = false,
                ),
            ),
        )
        val feedBackend = FakeFeedBackend(
            deletedOrMovedOutIds = setOf(movedId),
        )
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(
                testNormalizedDocument(
                    remoteId = movedId,
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    title = "Moving Story",
                    htmlContent = "<p>Kept</p>",
                    remoteUpdatedAtMs = IsoTimestamps.parseEpochMs("2026-06-01T11:00:00Z"),
                ),
            ),
        )
        val booksBackend = FakeBooksBackend()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            preferences = prefs,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
        )
        val sharedHtmlFile = harness.downloadManager.articleHtmlFile(movedId).apply {
            parentFile?.mkdirs()
            writeText("<p>Kept</p>")
        }

        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))

        // Cycle coalescing passed identical syncCycleId + minimum watermark ("08:00:00Z")
        val feedCall = feedBackend.syncCalls.single()
        val laterCall = laterBackend.syncCalls.single()
        assertNotNull(feedCall.syncCycleId)
        assertEquals(feedCall.syncCycleId, laterCall.syncCycleId)
        assertEquals("2026-06-01T08:00:00Z", feedCall.sharedMinWatermark)
        assertEquals("2026-06-01T08:00:00Z", laterCall.sharedMinWatermark)

        // Shared doc now owned by LATER, HTML file preserved on disk
        val row = docDao.getById(movedId)!!
        assertEquals(TabSlot.LATER.name, row.tabSlot)
        assertTrue(sharedHtmlFile.exists())
    }

    @Test
    fun ensureIntegrity_wipesPendingLegacyResidualsAndOrphanedAccountRowsBeforeUiReady() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("ensure_integrity_test")
        val newAcc = InMemoryAccountStore.readwiseLegacyRecord(
            token = "new_user_token",
            id = AccountId("rw_new"),
            useBareLocalIds = false,
        )
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                pendingLegacyResidualWipe = true,
                accounts = listOf(newAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to newAcc.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val prefs = InMemoryAppPreferences()
        prefs.setLastReadBookId("legacy_book")
        prefs.setLastReadLaterArticleId("legacy_later")
        prefs.persistedBookSessionJson = """{"docId":"legacy_book"}"""
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "legacy_book",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    title = "Old Account Book",
                ),
                ReaderDocumentEntity(
                    id = "orphan_feed",
                    tabSlot = TabSlot.FEED.name,
                    accountId = "ghost_account",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Ghost Feed",
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.BOOKS.name,
                accountId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value,
                docId = "legacy_book",
                mutationType = MutationTypes.UPDATE_PROGRESS,
                payloadJson = "{}",
                createdAtMs = 1_000L,
            ),
        )

        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = prefs,
        )
        val legacyHtml = harness.downloadManager.articleHtmlFile("legacy_book").apply {
            parentFile?.mkdirs()
            writeText("<p>Stale</p>")
        }

        assertFalse(harness.syncCoordinator.ensureIntegrity())
        assertFalse(accountStore.hasPendingLegacyResidualWipe())
        assertTrue(docDao.getAll().isEmpty())
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(prefs.lastReadLaterArticleIdFlow.value)
        assertNull(prefs.persistedBookSessionJson)
        assertFalse(legacyHtml.exists())
    }

    @Test
    fun ensureIntegrity_withPendingLegacyResidualWipeFalse_cleansMismatchedAndUnboundTabsAndPreservesValidTab() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("ensure_integrity_non_wipe")
        val greaderAcc = testGReaderAccount(id = "greader_keep", username = "alice")
        val unboundRwAcc = InMemoryAccountStore.readwiseLegacyRecord(
            token = "unbound_tok",
            id = AccountId("rw_unbound"),
            useBareLocalIds = false,
        )
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                pendingLegacyResidualWipe = false,
                accounts = listOf(greaderAcc, unboundRwAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to greaderAcc.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        )
        val prefs = InMemoryAppPreferences()
        prefs.setLastReadBookId("unbound_book")
        prefs.setLastReadLaterArticleId("unbound_later")
        prefs.persistedBookSessionJson = """{"docId":"unbound_book"}"""
        prefs.save(TabSlot.FEED, TabSyncState(accountId = greaderAcc.id.value, lastSyncWatermark = "wm_feed"))
        prefs.save(TabSlot.LATER, TabSyncState(accountId = unboundRwAcc.id.value, lastSyncWatermark = "wm_later"))
        prefs.save(TabSlot.BOOKS, TabSyncState(accountId = unboundRwAcc.id.value, lastSyncWatermark = "wm_books"))

        val validFeedId = buildLocalDocId(greaderAcc, "feed_valid")
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = validFeedId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.GREADER.id,
                    accountId = greaderAcc.id.value,
                    remoteId = "feed_valid",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Valid Feed Article",
                    isDownloaded = true,
                ),
                ReaderDocumentEntity(
                    id = "mismatched_feed",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.READWISE.id,
                    accountId = unboundRwAcc.id.value,
                    remoteId = "mismatched_feed",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Tab Mismatched Feed",
                ),
                ReaderDocumentEntity(
                    id = "unbound_later",
                    tabSlot = TabSlot.LATER.name,
                    accountId = unboundRwAcc.id.value,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Unbound Later",
                ),
                ReaderDocumentEntity(
                    id = "unbound_book",
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = unboundRwAcc.id.value,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    title = "Unbound Book",
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.FEED.name,
                accountId = greaderAcc.id.value,
                docId = validFeedId,
                mutationType = MutationTypes.MARK_SEEN,
                payloadJson = "{}",
                createdAtMs = 1_000L,
            ),
        )
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.FEED.name,
                accountId = unboundRwAcc.id.value,
                docId = "mismatched_feed",
                mutationType = MutationTypes.MARK_SEEN,
                payloadJson = "{}",
                createdAtMs = 1_050L,
            ),
        )
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.LATER.name,
                accountId = unboundRwAcc.id.value,
                docId = "unbound_later",
                mutationType = MutationTypes.ARCHIVE_ARTICLE,
                payloadJson = "{}",
                createdAtMs = 1_100L,
            ),
        )
        outboxDao.insert(
            OutboxMutationEntity(
                tabSlot = TabSlot.BOOKS.name,
                accountId = unboundRwAcc.id.value,
                docId = "unbound_book",
                mutationType = MutationTypes.UPDATE_PROGRESS,
                payloadJson = "{}",
                createdAtMs = 1_200L,
            ),
        )

        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = docDao,
            outboxDao = outboxDao,
            preferences = prefs,
        )
        val validFeedHtml = harness.downloadManager.articleHtmlFile(validFeedId).apply {
            parentFile?.mkdirs()
            writeText("<p>Keep me</p>")
        }
        val mismatchedHtml = harness.downloadManager.articleHtmlFile("mismatched_feed").apply {
            parentFile?.mkdirs()
            writeText("<p>Prune me</p>")
        }
        val unboundBookEpub = harness.downloadManager.bookEpubFile("unbound_book").apply {
            parentFile?.mkdirs()
            writeText("fake")
        }

        assertTrue(harness.syncCoordinator.ensureIntegrity())

        // Valid FEED doc, HTML file, outbox, and state preserved
        assertNotNull(docDao.getById(validFeedId))
        assertTrue(validFeedHtml.exists())
        assertEquals(listOf(validFeedId), outboxDao.getAllOrdered().map { it.docId })
        assertEquals("wm_feed", prefs.get(TabSlot.FEED)?.lastSyncWatermark)

        // Tab-mismatched FEED row + unbound LATER/BOOKS rows, outbox, files, and BOOKS session prefs wiped
        assertNull(docDao.getById("mismatched_feed"))
        assertNull(docDao.getById("unbound_later"))
        assertNull(docDao.getById("unbound_book"))
        assertFalse(mismatchedHtml.exists())
        assertFalse(unboundBookEpub.exists())
        assertNull(prefs.get(TabSlot.LATER))
        assertNull(prefs.get(TabSlot.BOOKS))
        assertNull(prefs.lastReadBookIdFlow.value)
        assertNull(prefs.lastReadLaterArticleIdFlow.value)
        assertNull(prefs.persistedBookSessionJson)
    }

    @Test
    fun disconnectTabLater_clearsLastReadLaterArticleIdWithoutTouchingLastReadBookId() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("disconnect_later_only_test")
        val accStore = InMemoryAccountStore.readwiseLegacy()
        val prefs = InMemoryAppPreferences()
        prefs.setLastReadBookId("keep_book")
        prefs.setLastReadLaterArticleId("clear_later")
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accStore,
            preferences = prefs,
        )

        harness.syncCoordinator.disconnectTab(TabSlot.LATER)
        assertNull(prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("keep_book", prefs.lastReadBookIdFlow.value)
    }

    @Test
    fun syncAll_concurrentTabCompletions_updateDerivedFlowsConsistentWithTabStatus() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("tab_status_lock_test")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val feedBackend = FakeFeedBackend(
            feedDocs = listOf(testNormalizedDocument("f1", TabSlot.FEED, NormalizedArticleLocation.FEED)),
        )
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(testNormalizedDocument("l1", TabSlot.LATER, NormalizedArticleLocation.LATER)),
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(testNormalizedBook("b1")),
            failSyncException = BackendException.TransientServer(503, "Books hiccup"),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(acc),
                    tabBindings = TabSlot.entries.associateWith { acc.id },
                ),
            ),
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
        )

        assertFalse(harness.syncCoordinator.syncAll(forceFullSync = true))
        val tabStatuses = harness.syncCoordinator.tabStatusFlow.value
        assertFalse(harness.syncCoordinator.isSyncingFlow.value)
        assertFalse(harness.syncCoordinator.syncProgressFlow.value.active)
        assertEquals(tabStatuses.values.any { it.isSyncing }, harness.syncCoordinator.isSyncingFlow.value)
        assertEquals(
            tabStatuses.values.firstNotNullOfOrNull { it.errorMessage },
            harness.syncCoordinator.lastSyncErrorFlow.value,
        )
        assertEquals("Books hiccup", harness.syncCoordinator.lastSyncErrorFlow.value)
    }

    @Test
    fun invalidateTabDownloads_abortsMidFlightBackfillImagesSourceUrlAndLoadParsedDocumentWhileLeavingSiblingTabsIntact() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("invalidate_tab_dl_test")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val imgUrl = "https://cdn.example.com/slow_img.png"
        val pngBytes = ReaderTestFixtures.makeValidPngHeader(64, 64)
        val baseDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to pngBytes))
        val streamEntered = CompletableDeferred<Unit>()
        val allowStreamResume = CompletableDeferred<Unit>()
        val suspendingDownloader = object : AssetDownloader by baseDownloader {
            override suspend fun <T> streamRemoteAsset(
                url: String,
                account: AccountRecord?,
                includeAccountAuthIfSameOrigin: Boolean,
                acceptHeader: String?,
                block: (InputStream) -> T,
            ): T {
                if (url == imgUrl) {
                    streamEntered.complete(Unit)
                    allowStreamResume.await()
                }
                return baseDownloader.streamRemoteAsset(url, account, includeAccountAuthIfSameOrigin, acceptHeader, block)
            }
        }

        val feedFetchEntered = CompletableDeferred<Unit>()
        val allowFeedFetchResume = CompletableDeferred<Unit>()
        val feedBackend = FakeFeedBackend(
            docById = mutableMapOf(
                "feed_src" to testNormalizedDocument(
                    remoteId = "feed_src",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    sourceUrl = "https://example.com/resolved-source",
                ),
            ),
            onFetchDocumentHook = { id ->
                if (id == "feed_src") {
                    feedFetchEntered.complete(Unit)
                    allowFeedFetchResume.await()
                }
            },
        )
        val laterBackend = FakeLaterBackend(
            docById = mutableMapOf(
                "later_src" to testNormalizedDocument(
                    remoteId = "later_src",
                    tabSlot = TabSlot.LATER,
                    location = NormalizedArticleLocation.LATER,
                    sourceUrl = "https://example.com/later-source",
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(acc),
                    tabBindings = mapOf(
                        TabSlot.FEED to acc.id,
                        TabSlot.LATER to acc.id,
                        TabSlot.BOOKS to null,
                    ),
                ),
            ),
            assetDownloader = baseDownloader,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
        )
        val dm = ContentDownloadManager(
            filesRootDir = harness.filesDir,
            cacheRootDir = harness.cacheDir,
            assetDownloader = suspendingDownloader,
            resolveBackend = { tab, accountId ->
                val account = harness.accountStore.accountFor(accountId) ?: return@ContentDownloadManager null
                ResolvedTabBackend(
                    account = account,
                    feedBackend = if (tab == TabSlot.FEED) feedBackend else null,
                    laterBackend = if (tab == TabSlot.LATER) laterBackend else null,
                )
            },
            documentDao = harness.documentDao,
            artworkRepository = harness.artworkRepository,
            ioDispatcher = ioDispatcher,
        )

        val feedImgHtml = dm.articleHtmlFile("feed_img").apply {
            parentFile?.mkdirs()
            writeText("""<p><img src="$imgUrl"></p>""")
        }
        val feedImgDoc = ReaderDocumentEntity(
            id = "feed_img",
            tabSlot = TabSlot.FEED.name,
            accountId = acc.id.value,
            remoteId = "feed_img",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Images",
            isDownloaded = true,
            localContentPath = feedImgHtml.absolutePath,
        )
        val feedSrcDoc = ReaderDocumentEntity(
            id = "feed_src",
            tabSlot = TabSlot.FEED.name,
            accountId = acc.id.value,
            remoteId = "feed_src",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Feed Missing Source",
            sourceUrl = null,
        )
        val laterSrcDoc = ReaderDocumentEntity(
            id = "later_src",
            tabSlot = TabSlot.LATER.name,
            accountId = acc.id.value,
            remoteId = "later_src",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Later Missing Source",
            sourceUrl = null,
        )
        harness.documentDao.upsertAll(listOf(feedImgDoc, feedSrcDoc, laterSrcDoc))

        val imgBackfillJob = async { dm.backfillMissingInlineImages(feedImgDoc) }
        val srcBackfillJob = async { dm.backfillMissingSourceUrl(feedSrcDoc) }
        val laterSrcJob = async { dm.backfillMissingSourceUrl(laterSrcDoc) }
        streamEntered.await()
        feedFetchEntered.await()

        // Invalidate ONLY TabSlot.FEED mid-flight
        dm.invalidateTabDownloads(TabSlot.FEED)
        allowStreamResume.complete(Unit)
        allowFeedFetchResume.complete(Unit)

        assertFalse("Invalidated FEED inline image backfill must abort without caching", imgBackfillJob.await())
        assertNull("Invalidated FEED sourceUrl backfill must abort", srcBackfillJob.await())
        assertNull(dm.resolveCachedArticleImage("feed_img", imgUrl))
        assertFalse(dm.articleInlineImageFile("feed_img", imgUrl).exists())
        assertNull(harness.documentDao.getById("feed_src")!!.sourceUrl)

        // Sibling LATER tab remains completely unaffected!
        assertEquals("https://example.com/later-source", laterSrcJob.await())
        assertEquals("https://example.com/later-source", harness.documentDao.getById("later_src")!!.sourceUrl)

        // loadParsedDocument aborts when TabSlot.FEED is invalidated mid-flight during download
        val slowLoadEntered = CompletableDeferred<Unit>()
        val allowSlowLoad = CompletableDeferred<Unit>()
        feedBackend.docById["feed_slow_open"] = testNormalizedDocument(
            remoteId = "feed_slow_open",
            tabSlot = TabSlot.FEED,
            location = NormalizedArticleLocation.FEED,
            htmlContent = "<p>Slow</p>",
        )
        feedBackend.onFetchDocumentHook = { id ->
            if (id == "feed_slow_open") {
                slowLoadEntered.complete(Unit)
                allowSlowLoad.await()
            }
        }
        val openDoc = ReaderDocumentEntity(
            id = "feed_slow_open",
            tabSlot = TabSlot.FEED.name,
            accountId = acc.id.value,
            remoteId = "feed_slow_open",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Slow Open",
        )
        harness.documentDao.upsert(openDoc)
        val loadJob = async {
            runCatching { dm.loadParsedDocument(openDoc) }.exceptionOrNull()
        }
        slowLoadEntered.await()
        dm.invalidateTabDownloads(TabSlot.FEED)
        allowSlowLoad.complete(Unit)
        val loadErr = loadJob.await()
        assertTrue("Expected CancellationException/IllegalStateException on invalidated tab, got $loadErr", loadErr is CancellationException || loadErr is IllegalStateException)
        assertFalse(dm.articleHtmlFile("feed_slow_open").exists())
    }

    @Test
    fun syncAll_runsSingleCacheEvictionAndRechecksPinnedStatusBeforeDeletingFiles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("syncall_eviction_pin_test")
        val now = 1_760_500_000_000L
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(acc),
                tabBindings = TabSlot.entries.associateWith { acc.id },
            ),
        )
        val docDao = InMemoryReaderDocumentDao()
        val recentWatermark = IsoTimestamps.formatEpochMs(now - 60_000L)
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = TabSlot.entries.associateWith {
                TabSyncState(
                    accountId = acc.id.value,
                    lastFullSyncEpochMs = now - 60_000L,
                    lastSyncWatermark = recentWatermark,
                    backfillCompleted = true,
                )
            },
        )
        val feedBackend = FakeFeedBackend()
        val laterBackend = FakeLaterBackend()
        val booksBackend = FakeBooksBackend()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = docDao,
            preferences = prefs,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            nowMs = { now },
        )

        // Seed 27 unpinned archived articles (limit = 25) + 1 pinned LATER article
        val seededDocs = (1..27).map { i ->
            val f = harness.downloadManager.articleHtmlFile("arch_ev_$i").apply {
                parentFile?.mkdirs()
                writeText("<p>Archive $i</p>")
            }
            ReaderDocumentEntity(
                id = "arch_ev_$i",
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                remoteId = "arch_ev_$i",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Arch $i",
                isDownloaded = true,
                localContentPath = f.absolutePath,
                addedAtMs = now - (30 - i) * 1_000L,
                lastReadAtMs = now - (30 - i) * 1_000L,
            )
        } + listOf(
            ReaderDocumentEntity(
                id = "later_pinned",
                tabSlot = TabSlot.LATER.name,
                accountId = acc.id.value,
                remoteId = "later_pinned",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Pinned Later",
                isDownloaded = true,
                localContentPath = harness.downloadManager.articleHtmlFile("later_pinned").apply {
                    parentFile?.mkdirs()
                    writeText("<p>Pinned</p>")
                }.absolutePath,
            ),
        )
        docDao.upsertAll(seededDocs)

        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))

        // Excess oldest 2 archived items pruned, newest 25 kept, pinned LATER kept
        assertFalse(harness.downloadManager.articleHtmlFile("arch_ev_1").exists())
        assertFalse(harness.downloadManager.articleHtmlFile("arch_ev_2").exists())
        assertTrue(harness.downloadManager.articleHtmlFile("arch_ev_3").exists())
        assertTrue(harness.downloadManager.articleHtmlFile("later_pinned").exists())
    }

    @Test
    fun ensureIntegrity_cleanStateSkipsFullScan_andDirtyCleanupDefersDiskFilesWhenScoped() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("integrity_scope_test")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val rawDocDao = InMemoryReaderDocumentDao()
        var getAllCalls = 0
        var deleteByIdsCalls = 0
        var armCleanupGate = false
        val cleanupGate = CompletableDeferred<Unit>()
        val countingDocDao = object : ReaderDocumentDao by rawDocDao {
            override suspend fun getById(id: String): ReaderDocumentEntity? {
                if (armCleanupGate) {
                    cleanupGate.await()
                }
                return rawDocDao.getById(id)
            }

            override suspend fun getAll(): List<ReaderDocumentEntity> {
                getAllCalls++
                return rawDocDao.getAll()
            }

            override suspend fun deleteByIds(ids: List<String>) {
                deleteByIdsCalls++
                rawDocDao.deleteByIds(ids)
            }
        }
        val accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.LATER)
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = rawDocDao,
        )
        val cleanupScope = kotlinx.coroutines.CoroutineScope(ioDispatcher + kotlinx.coroutines.SupervisorJob())
        val coordinator = SyncCoordinator(
            accountStore = accountStore,
            backendRegistry = harness.backendRegistry,
            tabSyncStateStore = harness.preferences,
            documentDao = countingDocDao,
            outboxDao = harness.outboxDao,
            downloadManager = harness.downloadManager,
            artworkRepository = harness.artworkRepository,
            preferences = harness.preferences,
            networkMonitor = harness.networkMonitor,
            sessionTracker = harness.sessionTracker,
            ioDispatcher = ioDispatcher,
            nowMs = harness.nowMs,
            orphanCleanupScope = cleanupScope,
        )

        // 1. Clean state performs zero getAll() or delete calls
        rawDocDao.upsert(
            ReaderDocumentEntity(
                id = buildLocalDocId(acc, "clean_1"),
                tabSlot = TabSlot.LATER.name,
                providerId = acc.provider.id,
                accountId = acc.id.value,
                remoteId = "clean_1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Clean",
            ),
        )
        assertTrue(coordinator.ensureIntegrity())
        assertEquals(0, getAllCalls)
        assertEquals(0, deleteByIdsCalls)

        // 2. Dirty orphaned account row is removed synchronously from DB, while disk cleanup runs on cleanupScope
        val orphanId = "orphan_acc:doc_1"
        val orphanFile = harness.downloadManager.articleHtmlFile(orphanId).apply {
            parentFile?.mkdirs()
            writeText("<p>Orphan</p>")
        }
        rawDocDao.upsert(
            ReaderDocumentEntity(
                id = orphanId,
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                accountId = "orphan_acc",
                remoteId = "doc_1",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Orphaned",
                isDownloaded = true,
                localContentPath = orphanFile.absolutePath,
            ),
        )

        armCleanupGate = true
        assertTrue(coordinator.ensureIntegrity())
        assertNull("Orphan row must be wiped synchronously from Room", rawDocDao.getById(orphanId))
        assertTrue("Orphan file cleanup should be deferred onto orphanCleanupScope", orphanFile.exists())
        assertEquals(0, getAllCalls)

        cleanupGate.complete(Unit)
        runCurrent()
        assertFalse("Deferred cleanup should delete orphan disk file", orphanFile.exists())
    }

    @Test
    fun syncTab_batchesInlineHtmlBookCoverSeriesAndCacheEvictionWithoutFullScan() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("sync_batching_non_full_scan")
        val fbAcc = AccountRecord(
            id = AccountId("fb_batch"),
            provider = ProviderType.FEEDBIN,
            displayLabel = "fb@example.com",
            serverHost = "api.feedbin.com",
            credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
        )
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val rawDocDao = InMemoryReaderDocumentDao()
        var getAllCalls = 0
        var fullTextBatchCalls = 0
        var coverBatchCalls = 0
        var seriesBatchCalls = 0
        var downloadedOrLocalCalls = 0
        val countingDocDao = object : ReaderDocumentDao by rawDocDao {
            override suspend fun getAll(): List<ReaderDocumentEntity> {
                getAllCalls++
                return rawDocDao.getAll()
            }

            override suspend fun updateFullTextBatch(updates: List<InlineHtmlUpdate>) {
                fullTextBatchCalls++
                rawDocDao.updateFullTextBatch(updates)
            }

            override suspend fun updateLocalCoverPathsBatch(updates: List<LocalCoverUpdate>) {
                coverBatchCalls++
                rawDocDao.updateLocalCoverPathsBatch(updates)
            }

            override suspend fun updateBookSeriesMetadataBatch(updates: List<BookSeriesMetadataUpdate>) {
                seriesBatchCalls++
                rawDocDao.updateBookSeriesMetadataBatch(updates)
            }

            override suspend fun getDownloadedOrLocalDocs(): List<ReaderDocumentEntity> {
                downloadedOrLocalCalls++
                return rawDocDao.getDownloadedOrLocalDocs()
            }
        }

        val feedDocs = (1..35).map { idx ->
            testNormalizedDocument(
                remoteId = "art_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Article $idx",
                htmlContent = "<p>Body $idx</p>",
                addedAtMs = 1_700_000_000_000L + idx * 1_000L,
                publishedAtMs = 1_700_000_000_000L + idx * 1_000L,
                remoteUpdatedAtMs = 1_700_000_000_000L + idx * 1_000L,
            )
        }
        val coverUrl1 = "https://cdn.example.com/cover1.png"
        val coverUrl2 = "https://cdn.example.com/cover2.png"
        val book1 = testNormalizedBook(
            remoteDocId = "b1",
            coverUrl = coverUrl1,
            shelf = com.epod.reader.backends.model.NormalizedBookShelf.WANT_TO_READ,
        )
        val book2 = testNormalizedBook(
            remoteDocId = "b2",
            coverUrl = coverUrl2,
            shelf = com.epod.reader.backends.model.NormalizedBookShelf.WANT_TO_READ,
        )

        val feedBackend = FakeFeedBackend(feedDocs = feedDocs)
        val booksBackend = FakeBooksBackend(books = listOf(book1, book2))
        val fbProvider = FakeBackendProvider(
            descriptor = BackendDescriptor(
                provider = ProviderType.FEEDBIN,
                displayName = "Feedbin",
                supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                authSpec = AuthSpec.BasicAuth(helperText = "Feedbin"),
                capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
            ),
            feed = feedBackend,
        )
        val rwProvider = FakeBackendProvider(
            descriptor = BackendDescriptor(
                provider = ProviderType.READWISE,
                displayName = "Readwise",
                supportedTabs = ProviderType.READWISE.supportedTabs,
                authSpec = AuthSpec.TokenAuth(
                    tokenLabel = "ACCESS TOKEN",
                    helperText = "Readwise",
                    allowPasteButton = true,
                ),
                capabilitiesByTab = mapOf(TabSlot.BOOKS to booksBackend.capabilities),
            ),
            books = booksBackend,
        )
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                coverUrl1 to ReaderTestFixtures.makeValidPngHeader(100, 150),
                coverUrl2 to ReaderTestFixtures.makeValidPngHeader(100, 150),
            ),
        )
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(fbAcc, acc),
                tabBindings = mapOf(
                    TabSlot.FEED to fbAcc.id,
                    TabSlot.BOOKS to acc.id,
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = rawDocDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            assetDownloader = assetDownloader,
            feedBackend = feedBackend,
            booksBackend = booksBackend,
            backendRegistry = FakeBackendRegistry(listOf(fbProvider, rwProvider)),
            nowMs = { 1_700_000_100_000L },
        )
        val coordinator = SyncCoordinator(
            accountStore = accountStore,
            backendRegistry = harness.backendRegistry,
            tabSyncStateStore = harness.preferences,
            documentDao = countingDocDao,
            outboxDao = harness.outboxDao,
            downloadManager = harness.downloadManager,
            artworkRepository = harness.artworkRepository,
            preferences = harness.preferences,
            networkMonitor = harness.networkMonitor,
            sessionTracker = harness.sessionTracker,
            ioDispatcher = ioDispatcher,
            nowMs = harness.nowMs,
        )

        assertTrue(coordinator.syncTab(TabSlot.FEED, forceFullSync = true))
        assertTrue("Expected chunked batch full-text updates", fullTextBatchCalls in 1..2)
        assertEquals(35, rawDocDao.getByTab(TabSlot.FEED.name).count { it.isDownloaded })

        assertTrue(coordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
        assertEquals(1, coverBatchCalls)
        assertEquals(1, seriesBatchCalls)

        coordinator.clearUnpinnedCache()
        assertTrue(downloadedOrLocalCalls > 0)
        assertEquals(0, getAllCalls)
    }

    @Test
    fun ensureIntegrity_deferredOrphanCleanup_preservesFilesAndCoversCreatedByImmediateSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("integrity_race_test")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val accountStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(acc),
                tabBindings = mapOf(
                    TabSlot.LATER to acc.id,
                    TabSlot.BOOKS to acc.id,
                ),
            ),
        )
        val coverUrl1 = "https://cdn.example.com/race_cover1.png"
        val laterDoc = testNormalizedDocument(
            remoteId = "shared_art",
            tabSlot = TabSlot.LATER,
            location = NormalizedArticleLocation.LATER,
            title = "Recreated Article",
            htmlContent = "<p>Fresh content</p>",
        )
        val book1 = testNormalizedBook(
            remoteDocId = "b1",
            coverUrl = coverUrl1,
            shelf = com.epod.reader.backends.model.NormalizedBookShelf.WANT_TO_READ,
        )
        val laterBackend = FakeLaterBackend(laterDocs = listOf(laterDoc))
        val booksBackend = FakeBooksBackend(books = listOf(book1))
        val rwProvider = FakeBackendProvider(
            descriptor = BackendDescriptor(
                provider = ProviderType.READWISE,
                displayName = "Readwise",
                supportedTabs = ProviderType.READWISE.supportedTabs,
                authSpec = AuthSpec.TokenAuth(
                    tokenLabel = "ACCESS TOKEN",
                    helperText = "Readwise",
                    allowPasteButton = true,
                ),
                capabilitiesByTab = mapOf(
                    TabSlot.LATER to laterBackend.capabilities,
                    TabSlot.BOOKS to booksBackend.capabilities,
                ),
            ),
            later = laterBackend,
            books = booksBackend,
        )
        val staleCoverUrl = "https://cdn.example.com/stale_book.png"
        val assetDownloader = FakeAssetDownloader(
            binaryAssets = mutableMapOf(
                coverUrl1 to ReaderTestFixtures.makeValidPngHeader(100, 150),
                staleCoverUrl to ReaderTestFixtures.makeValidPngHeader(80, 120),
            ),
        )

        val rawDocDao = InMemoryReaderDocumentDao()
        val queuedCleanupTasks = ArrayDeque<Runnable>()
        val cleanupDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                queuedCleanupTasks.addLast(block)
            }
        }
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = rawDocDao,
            preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
            assetDownloader = assetDownloader,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            backendRegistry = FakeBackendRegistry(listOf(rwProvider)),
            nowMs = { 1_700_000_200_000L },
        )
        val cleanupScope = kotlinx.coroutines.CoroutineScope(cleanupDispatcher + kotlinx.coroutines.SupervisorJob())
        val coordinator = SyncCoordinator(
            accountStore = accountStore,
            backendRegistry = harness.backendRegistry,
            tabSyncStateStore = harness.preferences,
            documentDao = rawDocDao,
            outboxDao = harness.outboxDao,
            downloadManager = harness.downloadManager,
            artworkRepository = harness.artworkRepository,
            preferences = harness.preferences,
            networkMonitor = harness.networkMonitor,
            sessionTracker = harness.sessionTracker,
            ioDispatcher = ioDispatcher,
            nowMs = harness.nowMs,
            orphanCleanupScope = cleanupScope,
        )

        // Seed orphaned rows & stale files ("gone_1" first so cleanup pauses before reaching "shared_art")
        val goneFile = harness.downloadManager.articleHtmlFile("gone_1").apply {
            parentFile?.mkdirs()
            writeText("<p>Gone</p>")
        }
        val staleArtFile = harness.downloadManager.articleHtmlFile("shared_art").apply {
            parentFile?.mkdirs()
            writeText("<p>Stale</p>")
        }
        val staleCoverFile = harness.artworkRepository.getOrFetchCoverFile(
            cacheKey = "stale_book",
            remoteUrl = staleCoverUrl,
        )
        assertNotNull(staleCoverFile)
        rawDocDao.upsertAll(
            listOf(
                ReaderDocumentEntity(
                    id = "gone_1",
                    tabSlot = TabSlot.LATER.name,
                    providerId = ProviderType.READWISE.id,
                    accountId = "stale_acc",
                    remoteId = "gone_1",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Gone",
                    isDownloaded = true,
                    localContentPath = goneFile.absolutePath,
                ),
                ReaderDocumentEntity(
                    id = "shared_art",
                    tabSlot = TabSlot.LATER.name,
                    providerId = ProviderType.READWISE.id,
                    accountId = "stale_acc",
                    remoteId = "shared_art",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Old Shared",
                    isDownloaded = true,
                    localContentPath = staleArtFile.absolutePath,
                ),
                ReaderDocumentEntity(
                    id = "stale_book",
                    tabSlot = TabSlot.BOOKS.name,
                    providerId = ProviderType.READWISE.id,
                    accountId = "stale_acc",
                    remoteId = "stale_book",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    title = "Stale Book",
                ),
            ),
        )

        assertTrue(coordinator.ensureIntegrity())
        assertTrue("Cleanup work should be queued onto orphanCleanupScope", queuedCleanupTasks.isNotEmpty())
        assertTrue("Orphan file should remain until deferred cleanup executes", goneFile.exists())

        // Immediately run syncTab for LATER and BOOKS before deferred cleanup executes
        assertTrue(coordinator.syncTab(TabSlot.LATER, forceFullSync = true))
        assertTrue(coordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))

        val recreatedDoc = rawDocDao.getById("shared_art")
        assertNotNull(recreatedDoc)
        assertTrue(recreatedDoc!!.isDownloaded)
        val syncedArtFile = File(recreatedDoc.localContentPath!!)
        assertTrue(syncedArtFile.exists())

        val syncedBook = rawDocDao.getById("b1")
        assertNotNull(syncedBook)
        val syncedCoverFile = File(syncedBook!!.localCoverPath!!)
        assertTrue(syncedCoverFile.exists())

        // Drain deferred cleanup and ensure it wipes genuinely orphaned files/covers without deleting synced ones
        while (queuedCleanupTasks.isNotEmpty()) {
            queuedCleanupTasks.removeFirst().run()
            runCurrent()
        }
        advanceUntilIdle()

        assertFalse("Stale orphan file should be deleted", goneFile.exists())
        assertFalse("Stale orphan book cover should be deleted", staleCoverFile!!.exists())
        assertTrue("Recreated Later HTML file must survive deferred cleanup", syncedArtFile.exists())
        assertTrue("Freshly downloaded Book cover must survive deferred cleanup", syncedCoverFile.exists())
    }

    @Test
    fun signOutAccount_unbindsEachTabUnderLockAndClearsAnimatedMediaCache() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("signout_unbind_race")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val accountStore = InMemoryAccountStore.readwiseLegacy()
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(
                    id = "rw_1:feed_doc",
                    tabSlot = TabSlot.FEED.name,
                    accountId = acc.id.value,
                    remoteId = "feed_doc",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Feed Doc",
                ),
                ReaderDocumentEntity(
                    id = "rw_1:later_doc",
                    tabSlot = TabSlot.LATER.name,
                    accountId = acc.id.value,
                    remoteId = "later_doc",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.LATER,
                    title = "Later Doc",
                ),
            ),
        )
        val outboxDao = InMemoryOutboxDao()
        var allDisconnectedCalls = 0
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            documentDao = docDao,
            outboxDao = outboxDao,
            onAllTabsDisconnected = { allDisconnectedCalls++ },
        )

        // Seed animated_media cache file to confirm it is wiped on disconnect/sign-out
        val animDir = File(tempDir, "cache/animated_media").apply { mkdirs() }
        val animFile = File(animDir, "sample.gif").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertTrue(animFile.exists())

        harness.syncCoordinator.signOutAccount(acc.id)

        assertEquals(1, allDisconnectedCalls)
        assertNull(accountStore.accountFor(acc.id))
        assertFalse(accountStore.hasAnyConfiguredTab())
        assertTrue(docDao.getAll().isEmpty())
        assertTrue(outboxDao.getAllOrdered().isEmpty())
        assertFalse("Expected animated_media cache to be cleared on sign-out", animFile.exists())

        // Any mutation attempting to run after signOutAccount must not resurrect outbox rows
        harness.syncCoordinator.markArticleUnseen("rw_1:feed_doc", flushImmediately = false)
        assertTrue(outboxDao.getAllOrdered().isEmpty())
    }

    @Test
    fun stalePreReauth401_doesNotPoisonReauthenticatedAccountAndDisconnectProtectsHistory400Reset() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("stale_401_and_400_guard")
        // Part A (#2): Stale pre-reauth 401 returning after credential update + onAccountReauthenticated
        // must NOT flip needsReauth = true on the updated credentials.
        val oldAcc = InMemoryAccountStore.readwiseLegacyRecord()
        val accountStore = InMemoryAccountStore.readwiseLegacy()
        val syncEntered = CompletableDeferred<Unit>()
        val release401 = CompletableDeferred<Unit>()
        val reauthFeedBackend = FakeFeedBackend(
            onSyncFeedHook = { _, _, _, _ ->
                syncEntered.complete(Unit)
                release401.await()
                throw BackendException.Unauthorized(401, "Old token expired")
            },
        )
        val harnessA = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            feedBackend = reauthFeedBackend,
        )
        val staleSyncJob = async {
            harnessA.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true)
        }
        testScheduler.runCurrent()
        assertTrue("Expected stale sync to reach backend", syncEntered.isCompleted)

        // Reauthenticate in place with new credentials and notify coordinator
        accountStore.upsertAndBindAccount(
            oldAcc.copy(
                credentials = AuthCredentials.ReadwiseToken("fresh_token_v2"),
                needsReauth = false,
            ),
            bindToTab = TabSlot.FEED,
        )
        harnessA.syncCoordinator.onAccountReauthenticated(TabSlot.FEED, oldAcc.id)
        release401.complete(Unit)
        testScheduler.advanceUntilIdle()
        val cancelledErr = runCatching { staleSyncJob.await() }.exceptionOrNull()
        assertTrue(
            "onAccountReauthenticated must cancel in-flight stale tab sync job",
            cancelledErr is CancellationException || staleSyncJob.isCancelled,
        )

        assertFalse(
            "Stale pre-reauth 401 must not mark reauthenticated account needsReauth=true",
            accountStore.accountFor(oldAcc.id)!!.needsReauth,
        )
        assertFalse(
            "Stale pre-reauth 401 must not mark tab status needsReauth=true",
            harnessA.syncCoordinator.tabStatusFlow.value[TabSlot.FEED]?.needsReauth == true,
        )

        // Also verify credential-equality guard even if 401 returns BEFORE onAccountReauthenticated cancels the job
        val syncEntered2 = CompletableDeferred<Unit>()
        val release401Second = CompletableDeferred<Unit>()
        val reauthFeedBackend2 = FakeFeedBackend(
            onSyncFeedHook = { _, _, _, _ ->
                syncEntered2.complete(Unit)
                release401Second.await()
                throw BackendException.Unauthorized(401, "Previous credential expired")
            },
        )
        val harnessA2 = TestSyncHarness(
            tempDir = File(tempDir, "partA2").apply { mkdirs() },
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            feedBackend = reauthFeedBackend2,
        )
        val staleSyncJob2 = async {
            harnessA2.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true)
        }
        testScheduler.runCurrent()
        assertTrue(syncEntered2.isCompleted)
        accountStore.upsertAndBindAccount(
            oldAcc.copy(
                credentials = AuthCredentials.ReadwiseToken("fresh_token_v3"),
                needsReauth = false,
            ),
            bindToTab = TabSlot.FEED,
        )
        release401Second.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(staleSyncJob2.await())
        assertFalse(
            "Credential mismatch guard must prevent stale 401 from setting needsReauth=true",
            accountStore.accountFor(oldAcc.id)!!.needsReauth,
        )
        assertFalse(
            "Credential mismatch guard must prevent stale 401 from poisoning tabStatus",
            harnessA2.syncCoordinator.tabStatusFlow.value[TabSlot.FEED]?.needsReauth == true,
        )

        // Part B (#10): Stale HTTP 400 from Account A's loadMoreFeedPage after Account A is disconnected
        // and Account B is bound to FEED must NOT reset Account B's TabSyncState.
        val accA = AccountRecord(
            id = AccountId("rw_a"),
            provider = ProviderType.READWISE,
            displayLabel = "Account A",
            credentials = AuthCredentials.ReadwiseToken("tok_a"),
        )
        val accB = AccountRecord(
            id = AccountId("rw_b"),
            provider = ProviderType.READWISE,
            displayLabel = "Account B",
            credentials = AuthCredentials.ReadwiseToken("tok_b"),
        )
        val multiStore = InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(accA, accB),
                tabBindings = mapOf(TabSlot.FEED to accA.id),
            ),
        )
        val prefsB = InMemoryAppPreferences()
        prefsB.save(
            TabSlot.FEED,
            TabSyncState(
                accountId = accA.id.value,
                historyCursor = "cursor_a",
                historyPaginationInitialized = true,
                historyExhausted = false,
            ),
        )
        val loadMoreEntered = CompletableDeferred<Unit>()
        val release400 = CompletableDeferred<Unit>()
        val history400FeedBackend = FakeFeedBackend(
            onLoadMoreFeedHook = { _, _ ->
                loadMoreEntered.complete(Unit)
                release400.await()
                throw BackendException.PermanentProtocol(400, "Expired cursor for Account A")
            },
        )
        val harnessB = TestSyncHarness(
            tempDir = File(tempDir, "partB").apply { mkdirs() },
            ioDispatcher = ioDispatcher,
            accountStore = multiStore,
            preferences = prefsB,
            feedBackend = history400FeedBackend,
        )
        val staleHistoryJob = async {
            harnessB.syncCoordinator.loadMoreFeedPage()
        }
        testScheduler.runCurrent()
        assertTrue("Expected loadMoreFeedPage to enter backend", loadMoreEntered.isCompleted)

        // Rebind FEED to Account B and save Account B's TabSyncState while Account A's request is in flight
        multiStore.upsertAndBindAccount(accB, bindToTab = TabSlot.FEED)
        val accountBState = TabSyncState(
            accountId = accB.id.value,
            historyCursor = "cursor_b_valid",
            historyPaginationInitialized = true,
            historyExhausted = false,
        )
        prefsB.save(TabSlot.FEED, accountBState)

        release400.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(0, staleHistoryJob.await())

        assertEquals(
            "Account B's TabSyncState must remain intact after Account A's stale HTTP 400",
            accountBState,
            prefsB.get(TabSlot.FEED),
        )
    }

    @Test
    fun onAccountReauthenticated_clearsSyncingNeedsReauthErrorAndProgressEvenWhenCancellingInFlightSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("reauth_resets_status")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val accountStore = InMemoryAccountStore.readwiseLegacy()
        val syncEntered = CompletableDeferred<Unit>()
        val holdSync = CompletableDeferred<Unit>()
        val feedBackend = FakeFeedBackend(
            onSyncFeedHook = { _, _, _, _ ->
                syncEntered.complete(Unit)
                holdSync.await()
            },
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = accountStore,
            feedBackend = feedBackend,
        )

        val inFlightJob = async {
            harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true)
        }
        testScheduler.runCurrent()
        assertTrue("Expected sync to enter backend", syncEntered.isCompleted)

        val syncingStatus = harness.syncCoordinator.tabStatusFlow.value[TabSlot.FEED]!!
        assertTrue(syncingStatus.isSyncing)
        assertTrue(syncingStatus.syncProgress.active)

        // Reauthenticate while the previous sync is still in flight
        accountStore.upsertAndBindAccount(
            acc.copy(
                credentials = AuthCredentials.ReadwiseToken("fresh_reauth_token"),
                needsReauth = false,
            ),
            bindToTab = TabSlot.FEED,
        )
        harness.syncCoordinator.onAccountReauthenticated(TabSlot.FEED, acc.id)

        // Immediately after onAccountReauthenticated, tab status must be clean (not stuck isSyncing=true)
        val resetStatus = harness.syncCoordinator.tabStatusFlow.value[TabSlot.FEED]!!
        assertFalse("isSyncing must be cleared on reauth", resetStatus.isSyncing)
        assertFalse("needsReauth must be cleared on reauth", resetStatus.needsReauth)
        assertNull("errorMessage must be cleared on reauth", resetStatus.errorMessage)
        assertEquals(SyncProgress(), resetStatus.syncProgress)

        holdSync.complete(Unit)
        testScheduler.advanceUntilIdle()
        val err = runCatching { inFlightJob.await() }.exceptionOrNull()
        assertTrue(
            "In-flight sync job must be cancelled on reauth",
            err is CancellationException || inFlightJob.isCancelled,
        )
        val settledStatus = harness.syncCoordinator.tabStatusFlow.value[TabSlot.FEED]!!
        assertFalse(settledStatus.isSyncing)
        assertFalse(settledStatus.needsReauth)
        assertNull(settledStatus.errorMessage)
        assertEquals(SyncProgress(), settledStatus.syncProgress)
    }

    @Test
    fun signOutAccount_drainsAdditionalTabsReturnedByRemoveAccount_andDisconnectTabDoesNotUnbindReboundAccount() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("sync_signout_drain_test")
        val accA = AccountRecord(
            id = AccountId("rw_signout_a"),
            provider = ProviderType.READWISE,
            displayLabel = "Token A",
            serverHost = "readwise.io",
            credentials = AuthCredentials.ReadwiseToken("tok_a"),
        )
        val accB = AccountRecord(
            id = AccountId("rw_signout_b"),
            provider = ProviderType.READWISE,
            displayLabel = "Token B",
            serverHost = "readwise.io",
            credentials = AuthCredentials.ReadwiseToken("tok_b"),
        )
        // Simulate a concurrent bind of LATER -> accA arriving right before removeAccount executes
        val racingStore = object : InMemoryAccountStore(
            AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(accA, accB),
                tabBindings = mapOf(
                    TabSlot.FEED to accA.id,
                    TabSlot.LATER to null,
                    TabSlot.BOOKS to null,
                ),
            ),
        ) {
            override suspend fun removeAccount(accountId: AccountId): Set<TabSlot> {
                if (accountId == accA.id) {
                    bindTab(TabSlot.LATER, accA.id)
                }
                return super.removeAccount(accountId)
            }
        }
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = racingStore,
        )
        harness.documentDao.upsert(
            ReaderDocumentEntity(
                id = "feed_doc_a",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                accountId = accA.id.value,
                remoteId = "feed_doc_a",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed A",
            ),
        )
        harness.documentDao.upsert(
            ReaderDocumentEntity(
                id = "later_doc_a",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                accountId = accA.id.value,
                remoteId = "later_doc_a",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later A",
            ),
        )

        val disconnectedTabs = harness.syncCoordinator.signOutAccount(accA.id)
        assertEquals(setOf(TabSlot.FEED, TabSlot.LATER), disconnectedTabs)
        assertTrue("FEED docs must be cleared", harness.documentDao.getByTab(TabSlot.FEED.name).isEmpty())
        assertTrue("Additional LATER tab returned by removeAccount must also be drained", harness.documentDao.getByTab(TabSlot.LATER.name).isEmpty())
        assertNull(racingStore.accountFor(accA.id))
        assertNull(racingStore.bindingFor(TabSlot.FEED))
        assertNull(racingStore.bindingFor(TabSlot.LATER))
    }
}
