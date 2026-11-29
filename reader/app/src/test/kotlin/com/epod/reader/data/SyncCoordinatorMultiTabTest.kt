package com.epod.reader.data

import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.GReaderPreset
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
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedBook
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import java.nio.file.Files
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
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorMultiTabTest {

    private fun greaderAccount(
        id: String = "greader_1",
        needsReauth: Boolean = false,
    ): AccountRecord = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.GREADER,
        displayLabel = "alice (FreshRSS)",
        serverHost = "rss.example.com",
        credentials = AuthCredentials.GReaderAuth(
            preset = GReaderPreset.FRESHRSS,
            serverBaseUrl = "https://rss.example.com",
            username = "alice",
            password = "secret",
            authToken = "greader_tok",
        ),
        needsReauth = needsReauth,
        useBareLocalIds = false,
    )

    @Test
    fun syncAll_isolatesFeed401AndLeavesLaterAndBooksHealthyWithCachedFeedIntact() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("multi_tab_401_isolation").toFile()
        try {
            val greaderAcc = greaderAccount()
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
            assertNull(prefs.persistedBookSessionJson)
            assertFalse(legacyHtml.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
