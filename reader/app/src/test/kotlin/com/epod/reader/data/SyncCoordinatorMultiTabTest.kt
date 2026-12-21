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
import java.nio.file.Files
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
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorMultiTabTest {

    @Test
    fun syncAll_isolatesFeed401AndLeavesLaterAndBooksHealthyWithCachedFeedIntact() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("multi_tab_401_isolation").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun disconnectTab_guardsEpochSharedFilesAndClearsBooksSessionOnlyWhenBooksDisconnected() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("disconnect_tab_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAll_coalescesReadwiseDeltaWatermarksAndFeedReconcilePreservesSharedFiles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("coalesce_shared_prune_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ensureIntegrity_wipesPendingLegacyResidualsAndOrphanedAccountRowsBeforeUiReady() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("ensure_integrity_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ensureIntegrity_withPendingLegacyResidualWipeFalse_cleansMismatchedAndUnboundTabsAndPreservesValidTab() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("ensure_integrity_non_wipe").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun disconnectTabLater_clearsLastReadLaterArticleIdWithoutTouchingLastReadBookId() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("disconnect_later_only_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncTabFeed_andLoadMoreFeedPageConcurrent_serializeOnTabMutexAndPreserveOlderItemsAndCursors() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("feed_sync_load_more_race").toFile()
        try {
            val now = IsoTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
            val dayMs = 24L * 3_600_000L
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.FEED to TabSyncState(
                        accountId = acc.id.value,
                        lastSyncWatermark = null,
                        historyCursor = "cursor_after_f_recent",
                        historyPaginationInitialized = true,
                        historyExhausted = false,
                        oldestFeedCutoffMs = now - 5L * dayMs,
                    ),
                ),
            )
            val recentDoc = testNormalizedDocument(
                remoteId = "f_recent",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Recent",
                publishedAtMs = now - 5L * dayMs,
                addedAtMs = now - 5L * dayMs,
                remoteUpdatedAtMs = now - 5L * dayMs,
            )
            val olderDoc = testNormalizedDocument(
                remoteId = "f_old_45d",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Old Paged",
                publishedAtMs = now - 45L * dayMs,
                addedAtMs = now - 45L * dayMs,
                remoteUpdatedAtMs = now - 45L * dayMs,
            )

            val loadMoreEntered = CompletableDeferred<Unit>()
            val allowLoadMoreFinish = CompletableDeferred<Unit>()
            val feedBackend = object : FakeFeedBackend(
                feedDocs = listOf(recentDoc, olderDoc),
                feedPageSize = 1,
                authoritativeFeedInResult = true,
                nextSyncWatermark = IsoTimestamps.formatEpochMs(now),
                onLoadMoreFeedHook = { _, _ ->
                    loadMoreEntered.complete(Unit)
                    allowLoadMoreFinish.await()
                },
            ) {
                override suspend fun syncFeed(
                    account: AccountRecord,
                    syncState: TabSyncState?,
                    forceFullSync: Boolean,
                    feedWindowCutoffMs: Long,
                    syncCycleId: String?,
                    sharedMinWatermark: String?,
                    includeRawBookUrlsInDelta: Boolean,
                    onProgress: ((loaded: Int, total: Int) -> Unit)?,
                    knownLocalFeedRemoteIds: Set<String>,
                    onHtmlChunk: (suspend (List<com.epod.reader.backends.model.NormalizedDocument>) -> Unit)?,
                ): com.epod.reader.backends.model.BackendSyncResult<com.epod.reader.backends.model.NormalizedDocument> {
                    val base = super.syncFeed(
                        account,
                        syncState,
                        forceFullSync,
                        feedWindowCutoffMs,
                        syncCycleId,
                        sharedMinWatermark,
                        includeRawBookUrlsInDelta,
                        onProgress,
                        knownLocalFeedRemoteIds,
                        onHtmlChunk,
                    )
                    // Authoritative FEED full sweep returns only recent items within 30d without resetting pagination
                    return base.copy(
                        items = listOf(recentDoc),
                        authoritativeLocations = setOf(NormalizedArticleLocation.FEED),
                        historyInitialized = false,
                        syncWatermarkIsoOrMs = IsoTimestamps.formatEpochMs(now),
                    )
                }
            }

            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = docDao,
                preferences = prefs,
                feedBackend = feedBackend,
                nowMs = { now },
            )

            val loadMoreJob = async { harness.syncCoordinator.loadMoreFeedPage() }
            loadMoreEntered.await()

            // Concurrent authoritative syncTab(FEED) MUST wait on tabSyncMutexes[FEED] until loadMore completes
            val syncJob = async { harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true) }
            runCurrent()
            assertTrue("syncTab must wait for unified tabSyncMutex before hitting network", feedBackend.syncCalls.isEmpty())

            allowLoadMoreFinish.complete(Unit)
            assertEquals(1, loadMoreJob.await())
            assertTrue(syncJob.await())

            // Both >30d older item AND pagination cursor/cutoff AND sync watermark survive!
            assertNotNull(docDao.getById("f_old_45d"))
            assertNotNull(docDao.getById("f_recent"))
            val finalState = prefs.get(TabSlot.FEED)!!
            assertEquals(IsoTimestamps.formatEpochMs(now), finalState.lastSyncWatermark)
            assertTrue(finalState.historyPaginationInitialized)
            assertTrue(finalState.historyExhausted)
            assertTrue(finalState.oldestFeedCutoffMs <= now - 45L * dayMs)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAll_concurrentTabCompletions_updateDerivedFlowsConsistentWithTabStatus() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("tab_status_lock_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun invalidateTabDownloads_abortsMidFlightBackfillImagesSourceUrlAndLoadParsedDocumentWhileLeavingSiblingTabsIntact() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("invalidate_tab_dl_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAll_runsSingleCacheEvictionAndRechecksPinnedStatusBeforeDeletingFiles() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("syncall_eviction_pin_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rssFeedHtmlBudgetPartitions1000Docs_keepsFullTextFirst_andFetchFullArticle401MarksNeedsReauth() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_budget_and_401_test").toFile()
        try {
            val now = 1_760_500_000_000L
            val fbAcc = AccountRecord(
                id = AccountId("fb_feed"),
                provider = ProviderType.FEEDBIN,
                displayLabel = "fb@example.com",
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
            )
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(fbAcc),
                    tabBindings = mapOf(TabSlot.FEED to fbAcc.id),
                ),
            )
            val docDao = InMemoryReaderDocumentDao()
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.FEED to TabSyncState(
                        accountId = fbAcc.id.value,
                        lastFullSyncEpochMs = now - 60_000L,
                        lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 60_000L),
                        backfillCompleted = true,
                    ),
                ),
            )
            val feedBackend = object : FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                ),
            ) {
                override suspend fun fetchFullArticleHtml(
                    account: AccountRecord,
                    remoteId: String,
                    cachedExtractedUrl: String?,
                ): ExtractedArticleContent? {
                    throw BackendException.Unauthorized(401, "Feedbin session expired")
                }
            }
            val fbProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.FEEDBIN,
                    displayName = ProviderType.FEEDBIN.displayName,
                    supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                    authSpec = AuthSpec.BasicAuth(helperText = "Feedbin test"),
                    capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                ),
                feed = feedBackend,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = prefs,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(fbProvider)),
                nowMs = { now },
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 10,
                    htmlLowWater = 8,
                    maxImageDocs = 5,
                    imageLowWater = 3,
                ),
            )

            // Seed 12 RSS docs: 1 old unseen full-text doc + 11 unseen excerpts (limit = 10 oldest-first; full-text + oldest kept, newest evicted)
            val seeded = ArrayList<ReaderDocumentEntity>(12)
            val oldFullFile = harness.downloadManager.articleHtmlFile("fb_full_old").apply {
                parentFile?.mkdirs()
                writeText("<p>Full old</p>")
            }
            seeded.add(
                ReaderDocumentEntity(
                    id = "fb_full_old",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = fbAcc.id.value,
                    remoteId = "full_old",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Old Full Text",
                    isSeen = false,
                    isFullTextFetched = true,
                    isDownloaded = true,
                    localContentPath = oldFullFile.absolutePath,
                    feedPublishedAtMs = now - 10 * 24 * 3_600_000L,
                    addedAtMs = now - 10 * 24 * 3_600_000L,
                    lastReadAtMs = 0L,
                ),
            )
            for (i in 1..11) {
                val id = "fb_ex_$i"
                val f = harness.downloadManager.articleHtmlFile(id).apply {
                    parentFile?.mkdirs()
                    writeText("<p>Excerpt $i</p>")
                }
                seeded.add(
                    ReaderDocumentEntity(
                        id = id,
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.FEEDBIN.id,
                        accountId = fbAcc.id.value,
                        remoteId = "ex_$i",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Excerpt $i",
                        isSeen = false,
                        isFullTextFetched = false,
                        isDownloaded = true,
                        localContentPath = f.absolutePath,
                        feedPublishedAtMs = now - (200 - i) * 1_000L,
                        addedAtMs = now - (200 - i) * 1_000L,
                        lastReadAtMs = 0L,
                    ),
                )
            }
            docDao.upsertAll(seeded)

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))

            // 10 unseen RSS docs kept (full-text doc + oldest 9 excerpts kept; newest 2 excerpts evicted!)
            assertTrue(harness.downloadManager.articleHtmlFile("fb_full_old").exists())
            assertTrue(harness.downloadManager.articleHtmlFile("fb_ex_1").exists())
            assertTrue(harness.downloadManager.articleHtmlFile("fb_ex_9").exists())
            assertFalse(harness.downloadManager.articleHtmlFile("fb_ex_10").exists())
            assertFalse(harness.downloadManager.articleHtmlFile("fb_ex_11").exists())

            // Unauthorized on fetchAndStoreFullArticle marks needsReauth
            assertNull(harness.syncCoordinator.fetchAndStoreFullArticle("fb_ex_3"))
            assertTrue(accountStore.accountFor(fbAcc.id)!!.needsReauth)
            assertTrue(harness.syncCoordinator.tabStatusFlow.value.getValue(TabSlot.FEED).needsReauth)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rssFeedSync_cachesInlineHtmlWithoutImageStorm_partitionsArchiveBooksAnd3dTtl_andPreservesUpgradedFullText() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_e2e_partition_preserve_test").toFile()
        try {
            val dayMs = 24L * 3_600_000L
            val now = 1_760_500_000_000L
            val fbAcc = AccountRecord(
                id = AccountId("fb_feed_e2e"),
                provider = ProviderType.FEEDBIN,
                displayLabel = "fb@example.com",
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
            )
            val rwAcc = InMemoryAccountStore.readwiseLegacyRecord()
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(fbAcc, rwAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to fbAcc.id,
                        TabSlot.LATER to rwAcc.id,
                        TabSlot.BOOKS to rwAcc.id,
                    ),
                ),
            )
            val docDao = InMemoryReaderDocumentDao()
            val recentWatermark = IsoTimestamps.formatEpochMs(now - 60_000L)
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.FEED to TabSyncState(
                        accountId = fbAcc.id.value,
                        lastFullSyncEpochMs = now - 60_000L,
                        lastSyncWatermark = recentWatermark,
                        backfillCompleted = true,
                    ),
                    TabSlot.LATER to TabSyncState(
                        accountId = rwAcc.id.value,
                        lastFullSyncEpochMs = now - 60_000L,
                        lastSyncWatermark = recentWatermark,
                        backfillCompleted = true,
                    ),
                    TabSlot.BOOKS to TabSyncState(
                        accountId = rwAcc.id.value,
                        lastFullSyncEpochMs = now - 60_000L,
                        lastSyncWatermark = recentWatermark,
                        backfillCompleted = true,
                    ),
                ),
            )

            val imgUrl = "https://cdn.example.com/rss_inline.png"
            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(imgUrl to ReaderTestFixtures.makeValidPngHeader(80, 80)),
            )
            val liveFeedRemoteId = "live_rss_1"
            val liveFeedLocalId = buildLocalDocId(fbAcc, liveFeedRemoteId)
            val feedBackend = object : FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                ),
                feedDocs = listOf(
                    testNormalizedDocument(
                        remoteId = liveFeedRemoteId,
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        title = "Live RSS Story",
                        htmlContent = """<p>RSS excerpt body</p><img src="$imgUrl"/>""",
                        isFullTextContent = false,
                        isSeen = false,
                        isFavorite = false,
                        publishedAtMs = now - 30_000L,
                        addedAtMs = now - 30_000L,
                        remoteUpdatedAtMs = now - 30_000L,
                    ),
                ),
                fullArticleById = mutableMapOf(
                    liveFeedRemoteId to ExtractedArticleContent(
                        htmlContent = "<article><p>Complete fetched full text.</p></article>",
                        wordCount = 220,
                    ),
                ),
            ) {
                var authUnread: Set<String>? = null
                var authStarred: Set<String>? = null

                override suspend fun syncFeed(
                    account: AccountRecord,
                    syncState: TabSyncState?,
                    forceFullSync: Boolean,
                    feedWindowCutoffMs: Long,
                    syncCycleId: String?,
                    sharedMinWatermark: String?,
                    includeRawBookUrlsInDelta: Boolean,
                    onProgress: ((loaded: Int, total: Int) -> Unit)?,
                    knownLocalFeedRemoteIds: Set<String>,
                    onHtmlChunk: (suspend (List<com.epod.reader.backends.model.NormalizedDocument>) -> Unit)?,
                ): com.epod.reader.backends.model.BackendSyncResult<com.epod.reader.backends.model.NormalizedDocument> {
                    val base = super.syncFeed(
                        account,
                        syncState,
                        forceFullSync,
                        feedWindowCutoffMs,
                        syncCycleId,
                        sharedMinWatermark,
                        includeRawBookUrlsInDelta,
                        onProgress,
                        knownLocalFeedRemoteIds,
                        onHtmlChunk,
                    )
                    return base.copy(
                        authoritativeUnreadRemoteIds = authUnread,
                        authoritativeStarredRemoteIds = authStarred,
                    )
                }
            }
            val rwRegistry = FakeBackendRegistry.readwiseOnly(feedBackend, FakeLaterBackend(), FakeBooksBackend())
            val fbProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.FEEDBIN,
                    displayName = ProviderType.FEEDBIN.displayName,
                    supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                    authSpec = AuthSpec.BasicAuth(helperText = "Feedbin"),
                    capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                ),
                feed = feedBackend,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = prefs,
                assetDownloader = assetDownloader,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(
                    listOf(fbProvider, rwRegistry.providerFor(ProviderType.READWISE)),
                ),
                nowMs = { now },
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 10,
                    htmlLowWater = 8,
                    maxImageDocs = 5,
                    imageLowWater = 3,
                ),
            )

            // Seed 11 unseen RSS docs (incl. 1 8-day-old unseen survivor; 8 older than live_rss_1, 2 newer overflow)
            // + 1 2d-old seen doc + 1 4d-old seen RSS TTL victim + 20 ARCHIVE docs + 5 unpinned WTR BOOKS
            val seeded = ArrayList<ReaderDocumentEntity>(40)
            for (i in 1..10) {
                val id = buildLocalDocId(fbAcc, "rss_$i")
                val f = harness.downloadManager.articleHtmlFile(id).apply {
                    parentFile?.mkdirs()
                    writeText("<p>RSS $i</p>")
                }
                val ts = if (i <= 8) {
                    now - (200 - i) * 1_000L
                } else {
                    now - (11 - i) * 1_000L // newer than live_rss_1 (now - 30s) -> trimmed by oldest-first 10-doc budget
                }
                seeded.add(
                    ReaderDocumentEntity(
                        id = id,
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.FEEDBIN.id,
                        accountId = fbAcc.id.value,
                        remoteId = "rss_$i",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "RSS $i",
                        isSeen = false,
                        isFullTextFetched = false,
                        isDownloaded = true,
                        localContentPath = f.absolutePath,
                        feedPublishedAtMs = ts,
                        addedAtMs = ts,
                        lastReadAtMs = 0L,
                    ),
                )
            }
            val rssSeen2dId = buildLocalDocId(fbAcc, "rss_seen_2d")
            val rssSeen2dFile = harness.downloadManager.articleHtmlFile(rssSeen2dId).apply {
                parentFile?.mkdirs()
                writeText("<p>2d seen RSS kept</p>")
            }
            seeded.add(
                ReaderDocumentEntity(
                    id = rssSeen2dId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = fbAcc.id.value,
                    remoteId = "rss_seen_2d",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "2d Seen RSS",
                    isSeen = true,
                    seenAtMs = now - 2 * dayMs,
                    isFullTextFetched = false,
                    isDownloaded = true,
                    localContentPath = rssSeen2dFile.absolutePath,
                    addedAtMs = now - 5 * dayMs,
                    lastReadAtMs = now - 2 * dayMs,
                ),
            )
            val rss8dId = buildLocalDocId(fbAcc, "rss_8d")
            val rss8dFile = harness.downloadManager.articleHtmlFile(rss8dId).apply {
                parentFile?.mkdirs()
                writeText("<p>8d RSS kept</p>")
            }
            seeded.add(
                ReaderDocumentEntity(
                    id = rss8dId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = fbAcc.id.value,
                    remoteId = "rss_8d",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "8d RSS",
                    isSeen = false, // unseen -> indefinite TTL, oldest-first keeps it at index 0
                    isFullTextFetched = false,
                    isDownloaded = true,
                    localContentPath = rss8dFile.absolutePath,
                    feedPublishedAtMs = now - 8 * dayMs,
                    addedAtMs = now - 8 * dayMs,
                    lastReadAtMs = 0L,
                ),
            )
            val rss4dSeenId = buildLocalDocId(fbAcc, "rss_15d")
            val rss15dFile = harness.downloadManager.articleHtmlFile(rss4dSeenId).apply {
                parentFile?.mkdirs()
                writeText("<p>4d seen RSS expired</p>")
            }
            seeded.add(
                ReaderDocumentEntity(
                    id = rss4dSeenId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = fbAcc.id.value,
                    remoteId = "rss_15d",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "4d Seen RSS",
                    isSeen = true,
                    seenAtMs = now - 4 * dayMs,
                    isFullTextFetched = false,
                    isDownloaded = true,
                    localContentPath = rss15dFile.absolutePath,
                    addedAtMs = now - 15 * dayMs,
                    lastReadAtMs = now - 4 * dayMs,
                ),
            )

            val archiveDocs = (1..20).map { i ->
                val ageMs = if (i == 1) 8 * dayMs else (21 - i) * 1_000L
                val id = "arch_$i"
                val f = harness.downloadManager.articleHtmlFile(id).apply {
                    parentFile?.mkdirs()
                    writeText("<p>Archive $i</p>")
                }
                ReaderDocumentEntity(
                    id = id,
                    tabSlot = TabSlot.LATER.name,
                    accountId = rwAcc.id.value,
                    remoteId = id,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.ARCHIVE,
                    title = "Archive $i",
                    isDownloaded = true,
                    localContentPath = f.absolutePath,
                    addedAtMs = now - ageMs,
                    lastReadAtMs = now - ageMs,
                )
            }
            val bookDocs = (1..5).map { i ->
                val id = "wtr_book_$i"
                val f = harness.downloadManager.bookEpubFile(id).apply {
                    parentFile?.mkdirs()
                    writeBytes(ReaderTestFixtures.minimalEpubBytes("Book $i"))
                }
                ReaderDocumentEntity(
                    id = id,
                    tabSlot = TabSlot.BOOKS.name,
                    accountId = rwAcc.id.value,
                    remoteId = id,
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = BookStatus.WANT_TO_READ.mcpShelf,
                    title = "Book $i",
                    isDownloaded = true,
                    localContentPath = f.absolutePath,
                    seriesMetadataScanned = true,
                    addedAtMs = now - (10 - i) * 1_000L,
                    lastReadAtMs = now - (10 - i) * 1_000L,
                )
            }
            docDao.upsertAll(seeded + archiveDocs + bookDocs)

            // 1. First syncAll: caches live_rss_1 inline without image downloads, trims unseen RSS to 1,000 + 3d seen TTL,
            //    keeps 2d seen independently, and leaves 19 fresh ARCHIVE + 5 WTR BOOKS (<= 25) untouched while evicting 8d ARCHIVE (> 7d)
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))

            val liveEntity = docDao.getById(liveFeedLocalId)!!
            assertTrue(liveEntity.isDownloaded)
            assertFalse(liveEntity.isFullTextFetched)
            assertTrue(harness.downloadManager.articleHtmlFile(liveFeedLocalId).exists())
            assertTrue(
                "FEED inline RSS sync must not eagerly fetch inline images",
                assetDownloader.streamedBytesReadByUrl.isEmpty(),
            )
            assertTrue("8d unseen RSS must survive indefinitely", rss8dFile.exists())
            assertTrue("2d seen RSS must survive 3d seen TTL independently of 1,000 unseen slots", rssSeen2dFile.exists())
            assertFalse("4d seen RSS must be evicted past 3d RSS seen TTL", rss15dFile.exists())
            assertFalse("8d ARCHIVE must be evicted past 7d standard TTL", harness.downloadManager.articleHtmlFile("arch_1").exists())
            assertTrue("Fresh ARCHIVE docs must NOT be evicted by RSS 1000-doc budget", harness.downloadManager.articleHtmlFile("arch_2").exists())
            assertTrue("Cached WTR BOOKS must NOT be evicted by RSS 1000-doc budget", harness.downloadManager.bookEpubFile("wtr_book_1").exists())

            val survivingUnseenRssCount = docDao.getByTab(TabSlot.FEED.name).count {
                !it.isSeen && harness.downloadManager.articleHtmlFile(it.id).exists()
            }
            assertEquals(10, survivingUnseenRssCount)

            // 2. Upgrade live_rss_1 to full text and save local readingProgress = 0.45f
            val upgraded = harness.syncCoordinator.fetchAndStoreFullArticle(liveFeedLocalId)!!
            assertTrue(upgraded.isFullTextFetched)
            docDao.updateLocalProgress(liveFeedLocalId, readingProgress = 0.45f, lastReadAtMs = now + 5_000L)

            // 3. Subsequent RSS sync returns !isFullTextContent excerpt + authoritative unread/starred sets:
            //    must NOT overwrite full-text disk HTML or clear isFullTextFetched, while updating seen/favorite & keeping progress
            feedBackend.feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = liveFeedRemoteId,
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Live RSS Story",
                    htmlContent = "<p>Shorter RSS excerpt on re-sync</p>",
                    isFullTextContent = false,
                    isSeen = false,
                    isFavorite = false,
                    readingProgress = 0f,
                    publishedAtMs = now - 30_000L,
                    addedAtMs = now - 30_000L,
                    remoteUpdatedAtMs = now + 10_000L,
                ),
            )
            feedBackend.authUnread = emptySet() // live_rss_1 is now seen remotely
            feedBackend.authStarred = setOf(liveFeedRemoteId) // live_rss_1 is now starred remotely
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = false))

            val afterResync = docDao.getById(liveFeedLocalId)!!
            assertTrue(afterResync.isFullTextFetched)
            assertTrue(afterResync.isSeen)
            assertTrue(afterResync.isFavorite)
            assertEquals(0.45f, afterResync.readingProgress, 0.0001f)
            assertEquals(
                "<article><p>Complete fetched full text.</p></article>",
                harness.downloadManager.articleHtmlFile(liveFeedLocalId).readText(),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncFeed_preFiltersRssFeed1000And3dBudget() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_budget_pre_filter_test").toFile()
        try {
            val dayMs = 24L * 3_600_000L
            val now = 1_760_500_000_000L
            val fbAcc = AccountRecord(
                id = AccountId("fb_budget_2"),
                provider = ProviderType.FEEDBIN,
                displayLabel = "fb@example.com",
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
            )
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(fbAcc),
                    tabBindings = mapOf(TabSlot.FEED to fbAcc.id),
                ),
            )
            // 15 unseen RSS items + 3 RSS seen items >3d -> keeps oldest 10 unseen and skips >3d seen
            val feedDocs = (1..15).map { i ->
                testNormalizedDocument(
                    remoteId = "rss_fresh_$i",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Fresh $i",
                    htmlContent = "<p>Fresh body $i</p>",
                    publishedAtMs = now - (100 - i) * 1_000L,
                    addedAtMs = now - (100 - i) * 1_000L,
                    remoteUpdatedAtMs = now - (100 - i) * 1_000L,
                )
            } + (1..3).map { i ->
                testNormalizedDocument(
                    remoteId = "rss_stale_$i",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Stale $i",
                    htmlContent = "<p>Stale body $i</p>",
                    isSeen = true,
                    seenAtMs = now - 4 * dayMs,
                    publishedAtMs = now - 16 * dayMs,
                    addedAtMs = now - 16 * dayMs,
                    remoteUpdatedAtMs = now - 16 * dayMs,
                )
            }
            val feedBackend = FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                    supportsLoadMoreHistory = true,
                ),
                feedDocs = feedDocs,
                feedPageSize = 20,
            )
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
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(fbProvider)),
                nowMs = { now },
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 10,
                    htmlLowWater = 8,
                    maxImageDocs = 5,
                    imageLowWater = 3,
                ),
            )

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))

            // Strictly <= 10 oldest-first unseen RSS docs written on disk; expired seen >3d and newest excess remain !isDownloaded
            val cachedFeedFiles = docDao.getByTab(TabSlot.FEED.name).count {
                it.isDownloaded && harness.downloadManager.articleHtmlFile(it.id).exists()
            }
            assertEquals(10, cachedFeedFiles)
            assertFalse(harness.downloadManager.articleHtmlFile(buildLocalDocId(fbAcc, "rss_stale_1")).exists())
            assertTrue(harness.downloadManager.articleHtmlFile(buildLocalDocId(fbAcc, "rss_fresh_1")).exists())
            assertFalse(harness.downloadManager.articleHtmlFile(buildLocalDocId(fbAcc, "rss_fresh_15")).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAndLoadMoreLaterArchive_skipsArchiveDiskWritesAndImages_andPrunesTransitionedLater() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("archive_later_prune_test").toFile()
        try {
            val now = 1_760_500_000_000L
            val fbAcc = AccountRecord(
                id = AccountId("fb_later_arch"),
                provider = ProviderType.FEEDBIN,
                displayLabel = "fb@example.com",
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
            )
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(fbAcc),
                    tabBindings = mapOf(TabSlot.LATER to fbAcc.id),
                ),
            )
            val laterImgUrl = "https://cdn.example.com/later_only.png"
            val archiveImgUrl = "https://cdn.example.com/archive_skip.png"
            val pngBytes = ReaderTestFixtures.makeValidPngHeader(64, 64)
            val assetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    laterImgUrl to pngBytes,
                    archiveImgUrl to pngBytes,
                ),
            )
            val laterRemote = testNormalizedDocument(
                remoteId = "later_1",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.LATER,
                title = "Later 1",
                htmlContent = """<p>Later</p><img src="$laterImgUrl"/>""",
                addedAtMs = now - 1_000L,
                remoteUpdatedAtMs = now - 1_000L,
            )
            val archRemote = testNormalizedDocument(
                remoteId = "arch_1",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.ARCHIVE,
                title = "Arch 1",
                htmlContent = """<p>Archive</p><img src="$archiveImgUrl"/>""",
                isSeen = true,
                addedAtMs = now - 2_000L,
                remoteUpdatedAtMs = now - 2_000L,
            )
            val archPage2 = testNormalizedDocument(
                remoteId = "arch_2",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.ARCHIVE,
                title = "Arch 2",
                htmlContent = """<p>Archive 2</p><img src="$archiveImgUrl"/>""",
                isSeen = true,
                addedAtMs = now - 3_000L,
                remoteUpdatedAtMs = now - 3_000L,
            )
            val laterBackend = object : FakeLaterBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsArchive = true,
                    supportsSaveUrl = true,
                    supportsLoadMoreHistory = true,
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                ),
                laterDocs = listOf(laterRemote),
                archiveDocs = listOf(archRemote, archPage2),
                archivePageSize = 1,
                nextSyncWatermark = IsoTimestamps.formatEpochMs(now),
            ) {
                var authUnread: Set<String>? = setOf("later_1")
                override suspend fun syncLaterAndArchive(
                    account: AccountRecord,
                    syncState: TabSyncState?,
                    forceFullSync: Boolean,
                    includeHtmlContent: Boolean,
                    syncCycleId: String?,
                    sharedMinWatermark: String?,
                    includeRawBookUrlsInDelta: Boolean,
                    onProgress: ((loaded: Int, total: Int) -> Unit)?,
                ): com.epod.reader.backends.model.BackendSyncResult<com.epod.reader.backends.model.NormalizedDocument> {
                    val base = super.syncLaterAndArchive(
                        account, syncState, forceFullSync, includeHtmlContent, syncCycleId, sharedMinWatermark, includeRawBookUrlsInDelta, onProgress,
                    )
                    return base.copy(authoritativeUnreadRemoteIds = authUnread)
                }
            }
            val fbProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.FEEDBIN,
                    displayName = "Feedbin",
                    supportedTabs = ProviderType.FEEDBIN.supportedTabs,
                    authSpec = AuthSpec.BasicAuth(helperText = "Feedbin"),
                    capabilitiesByTab = mapOf(TabSlot.LATER to laterBackend.capabilities),
                ),
                later = laterBackend,
            )
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                assetDownloader = assetDownloader,
                laterBackend = laterBackend,
                backendRegistry = FakeBackendRegistry(listOf(fbProvider)),
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = true))

            // LATER persisted + downloaded inline image; ARCHIVE skipped disk write and image fetch
            val laterLocalId = buildLocalDocId(fbAcc, "later_1")
            val archLocalId = buildLocalDocId(fbAcc, "arch_1")
            assertTrue(harness.downloadManager.articleHtmlFile(laterLocalId).exists())
            assertFalse(harness.downloadManager.articleHtmlFile(archLocalId).exists())
            assertFalse(docDao.getById(archLocalId)!!.isDownloaded)
            assertTrue(assetDownloader.streamedBytesReadByUrl.containsKey(laterImgUrl))
            assertFalse(assetDownloader.streamedBytesReadByUrl.containsKey(archiveImgUrl))

            // loadMoreArchivePage must NOT write ARCHIVE HTML to disk or fetch archive images
            assertEquals(1, harness.syncCoordinator.loadMoreArchivePage())
            val arch2LocalId = buildLocalDocId(fbAcc, "arch_2")
            assertNotNull(docDao.getById(arch2LocalId))
            assertFalse(harness.downloadManager.articleHtmlFile(arch2LocalId).exists())
            assertFalse(assetDownloader.streamedBytesReadByUrl.containsKey(archiveImgUrl))

            // Incremental LATER sync marking later_1 archived prunes its disk HTML cleanly
            laterBackend.laterDocs = emptyList()
            laterBackend.archiveDocs = emptyList()
            laterBackend.authUnread = emptySet()
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = false))
            assertEquals(DocumentLocations.ARCHIVE, docDao.getById(laterLocalId)!!.location)
            assertFalse(harness.downloadManager.articleHtmlFile(laterLocalId).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun loadMoreFeedPage_skipsExpired3dRssHtml_andTrimsCachedRssBudgetAt1000() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("load_more_feed_budget_test").toFile()
        try {
            val dayMs = 24L * 3_600_000L
            val now = 1_760_500_000_000L
            val fbAcc = AccountRecord(
                id = AccountId("fb_lm"),
                provider = ProviderType.FEEDBIN,
                displayLabel = "fb@example.com",
                serverHost = "api.feedbin.com",
                credentials = AuthCredentials.FeedbinBasic("fb@example.com", "pw"),
            )
            val docDao = InMemoryReaderDocumentDao()
            val prefs = InMemoryAppPreferences(
                wifiOnlyDownloads = false,
                tabSyncStates = mapOf(
                    TabSlot.FEED to TabSyncState(
                        accountId = fbAcc.id.value,
                        historyPaginationInitialized = false,
                        historyCursor = null,
                    ),
                ),
            )
            val feedBackend = FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                    supportsLoadMoreHistory = true,
                ),
                feedDocs = listOf(
                    testNormalizedDocument(
                        remoteId = "lm_recent_10d",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        title = "Recent Paged 10d",
                        htmlContent = "<p>Recent paged body</p>",
                        isSeen = false,
                        publishedAtMs = now - 10 * dayMs,
                        addedAtMs = now - 10 * dayMs,
                        remoteUpdatedAtMs = now - 10 * dayMs,
                    ),
                    testNormalizedDocument(
                        remoteId = "lm_old_20d",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        title = "Old Paged 20d",
                        htmlContent = "<p>Old paged body</p>",
                        isSeen = true,
                        seenAtMs = now - 20 * dayMs,
                        publishedAtMs = now - 20 * dayMs,
                        addedAtMs = now - 20 * dayMs,
                        remoteUpdatedAtMs = now - 20 * dayMs,
                    ),
                ),
                feedPageSize = 2,
            )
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
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(fbAcc),
                        tabBindings = mapOf(TabSlot.FEED to fbAcc.id),
                    ),
                ),
                documentDao = docDao,
                preferences = prefs,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(fbProvider)),
                nowMs = { now },
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 10,
                    htmlLowWater = 8,
                    maxImageDocs = 5,
                    imageLowWater = 3,
                ),
            )

            // Seed 10 unseen RSS cached docs (seed_1 oldest .. seed_10 newest)
            val seeded = (1..10).map { i ->
                val id = buildLocalDocId(fbAcc, "seed_$i")
                val f = harness.downloadManager.articleHtmlFile(id).apply {
                    parentFile?.mkdirs()
                    writeText("<p>Seed $i</p>")
                }
                ReaderDocumentEntity(
                    id = id,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = fbAcc.id.value,
                    remoteId = "seed_$i",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Seed $i",
                    isSeen = false,
                    isDownloaded = true,
                    localContentPath = f.absolutePath,
                    feedPublishedAtMs = now - (100 - i) * 1_000L,
                    addedAtMs = now - (100 - i) * 1_000L,
                    lastReadAtMs = 0L,
                )
            }
            docDao.upsertAll(seeded)

            assertEquals(2, harness.syncCoordinator.loadMoreFeedPage())
            // Recent unseen 10d item is older than seed_10 -> persisted (evicting newest seed_10 to stay <= 10); seen 20d item (>3d) skipped!
            assertTrue(harness.downloadManager.articleHtmlFile(buildLocalDocId(fbAcc, "lm_recent_10d")).exists())
            assertFalse(harness.downloadManager.articleHtmlFile(buildLocalDocId(fbAcc, "lm_old_20d")).exists())
            assertFalse(harness.downloadManager.articleHtmlFile(buildLocalDocId(fbAcc, "seed_10")).exists())
            val totalCached = docDao.getByTab(TabSlot.FEED.name).count {
                harness.downloadManager.articleHtmlFile(it.id).exists()
            }
            assertEquals(10, totalCached)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ensureIntegrity_cleanStateSkipsFullScan_andDirtyCleanupDefersDiskFilesWhenScoped() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("integrity_scope_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncTab_batchesInlineHtmlBookCoverSeriesAndCacheEvictionWithoutFullScan() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_batching_non_full_scan").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ensureIntegrity_deferredOrphanCleanup_preservesFilesAndCoversCreatedByImmediateSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("integrity_race_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncTabLater_fallbackDownloadsNewestFirst_skipsSingleError_andAbortsOnRateLimited() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("later_fallback_download_test").toFile()
        try {
            val readwiseAcc = InMemoryAccountStore.readwiseLegacyRecord("tok_fallback")
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(readwiseAcc),
                    tabBindings = mapOf(TabSlot.LATER to readwiseAcc.id),
                ),
            )
            val docs = listOf(
                testNormalizedDocument(
                    remoteId = "art_1",
                    htmlContent = null,
                    isFullTextContent = false,
                    addedAtMs = 1_000L,
                ),
                testNormalizedDocument(
                    remoteId = "art_2",
                    htmlContent = null,
                    isFullTextContent = false,
                    addedAtMs = 2_000L,
                ),
                testNormalizedDocument(
                    remoteId = "art_3",
                    htmlContent = null,
                    isFullTextContent = false,
                    addedAtMs = 3_000L,
                ),
                testNormalizedDocument(
                    remoteId = "art_4",
                    htmlContent = null,
                    isFullTextContent = false,
                    addedAtMs = 4_000L,
                ),
            )
            val fetchCalls = ArrayList<String>()
            val laterBackend = object : FakeLaterBackend(
                laterDocs = docs,
                nextSyncWatermark = IsoTimestamps.formatEpochMs(1_700_000_000_000L),
            ) {
                override suspend fun fetchArticleHtml(
                    account: AccountRecord,
                    remoteId: String,
                ): com.epod.reader.backends.model.NormalizedDocument? {
                    fetchCalls.add(remoteId)
                    return when (remoteId) {
                        "art_4" -> testNormalizedDocument(
                            remoteId = "art_4",
                            htmlContent = "<p>Newest article</p>",
                            isFullTextContent = true,
                            addedAtMs = 4_000L,
                        )
                        "art_3" -> throw BackendException.PermanentProtocol(413, "Article too large")
                        "art_2" -> throw BackendException.RateLimited(60_000L, "Rate limited")
                        else -> error("Unexpected fetch for $remoteId")
                    }
                }
            }
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                laterBackend = laterBackend,
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
            val status = harness.syncCoordinator.tabStatusFlow.value.getValue(TabSlot.LATER)
            assertNull(status.errorMessage)
            assertFalse(status.isSyncing)

            assertEquals(listOf("art_4", "art_3", "art_2"), fetchCalls)
            val byRemoteId = docDao.getByTab(TabSlot.LATER.name).associateBy { it.remoteId }
            assertEquals(setOf("art_1", "art_2", "art_3", "art_4"), byRemoteId.keys)
            assertTrue(byRemoteId.getValue("art_4").isDownloaded)
            assertTrue(File(byRemoteId.getValue("art_4").localContentPath!!).exists())
            assertFalse(byRemoteId.getValue("art_3").isDownloaded)
            assertFalse(byRemoteId.getValue("art_2").isDownloaded)
            assertFalse(byRemoteId.getValue("art_1").isDownloaded)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun autoDownload_401MarksNeedsReauthAndAbortsLoop_and429AbortsBookDownloadAndSeriesLoops() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("autodownload_401_429_test").toFile()
        try {
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.LATER, TabSlot.BOOKS)

            // 1. Article auto-download 401 marks needsReauth=true and aborts remaining articles
            val articleFetchCalls = mutableListOf<String>()
            val laterBackend = object : FakeLaterBackend(
                laterDocs = listOf(
                    testNormalizedDocument(remoteId = "a_1", tabSlot = TabSlot.LATER, location = NormalizedArticleLocation.LATER, addedAtMs = 1_000L),
                    testNormalizedDocument(remoteId = "a_2", tabSlot = TabSlot.LATER, location = NormalizedArticleLocation.LATER, addedAtMs = 2_000L),
                ),
            ) {
                override suspend fun fetchArticleHtml(
                    account: AccountRecord,
                    remoteId: String,
                ): com.epod.reader.backends.model.NormalizedDocument? {
                    articleFetchCalls.add(remoteId)
                    throw BackendException.Unauthorized(401, "Expired token")
                }
            }
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                laterBackend = laterBackend,
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
            assertEquals(listOf("a_2"), articleFetchCalls)
            assertTrue(accountStore.accountFor(acc.id)?.needsReauth == true)

            // Reset needsReauth and test book auto-download 429 abort
            accountStore.markNeedsReauth(acc.id, false)
            val bookDownloadCalls = mutableListOf<String>()
            val booksBackend = FakeBooksBackend(
                books = listOf(
                    com.epod.reader.backends.model.NormalizedBook(
                        remoteDocId = "b_1",
                        remoteBookId = "b_1",
                        shelf = com.epod.reader.backends.model.NormalizedBookShelf.CURRENTLY_READING,
                        location = NormalizedArticleLocation.LATER,
                        title = "Book 1",
                        addedAtMs = 1_000L,
                    ),
                    com.epod.reader.backends.model.NormalizedBook(
                        remoteDocId = "b_2",
                        remoteBookId = "b_2",
                        shelf = com.epod.reader.backends.model.NormalizedBookShelf.CURRENTLY_READING,
                        location = NormalizedArticleLocation.LATER,
                        title = "Book 2",
                        addedAtMs = 2_000L,
                    ),
                ),
                refreshUrlHandler = { remoteDocId ->
                    bookDownloadCalls.add(remoteDocId)
                    throw BackendException.RateLimited(60_000L, "Rate limited")
                },
            )
            val booksHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = InMemoryReaderDocumentDao(),
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                booksBackend = booksBackend,
            )
            assertTrue(booksHarness.syncCoordinator.syncTab(TabSlot.BOOKS, forceFullSync = true))
            assertEquals(1, bookDownloadCalls.distinct().size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun signOutAccount_unbindsEachTabUnderLockAndClearsAnimatedMediaCache() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("signout_unbind_race").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun stalePreReauth401_doesNotPoisonReauthenticatedAccountAndDisconnectProtectsHistory400Reset() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("stale_401_and_400_guard").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun onAccountReauthenticated_clearsSyncingNeedsReauthErrorAndProgressEvenWhenCancellingInFlightSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("reauth_resets_status").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun signOutAccount_drainsAdditionalTabsReturnedByRemoveAccount_andDisconnectTabDoesNotUnbindReboundAccount() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_signout_drain_test").toFile()
        try {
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
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
