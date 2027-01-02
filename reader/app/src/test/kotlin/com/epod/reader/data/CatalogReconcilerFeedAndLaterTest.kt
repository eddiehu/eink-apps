package com.epod.reader.data

import com.epod.reader.backends.common.IsoTimestamps
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.SavedRemoteDoc
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryOutboxDao
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.MutationTypes
import com.epod.reader.data.db.OutboxMutationEntity
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.CatalogReconciler
import com.epod.reader.data.sync.SyncCoordinator

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogReconcilerFeedAndLaterTest {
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

}
