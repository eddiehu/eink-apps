package com.epod.reader.data

import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.FakeAssetDownloader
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorIntegrityAndBatchTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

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

}
