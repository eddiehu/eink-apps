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
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.RssOfflineCacheConfig


@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorArchiveAndPaginationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun syncTabFeed_andLoadMoreFeedPageConcurrent_serializeOnTabMutexAndPreserveOlderItemsAndCursors() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("feed_sync_load_more_race")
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
    }

    @Test
    fun rssFeedHtmlBudgetPartitions1000Docs_keepsFullTextFirst_andFetchFullArticle401MarksNeedsReauth() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("rss_budget_and_401_test")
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
    }

    @Test
    fun rssFeedSync_cachesInlineHtmlWithoutImageStorm_partitionsArchiveBooksAnd3dTtl_andPreservesUpgradedFullText() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("rss_e2e_partition_preserve_test")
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
    }

    @Test
    fun syncFeed_preFiltersRssFeed1000And3dBudget() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("rss_budget_pre_filter_test")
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
    }

    @Test
    fun syncAndLoadMoreLaterArchive_skipsArchiveDiskWritesAndImages_andPrunesTransitionedLater() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("archive_later_prune_test")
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
    }

    @Test
    fun loadMoreFeedPage_skipsExpired3dRssHtml_andTrimsCachedRssBudgetAt1000() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("load_more_feed_budget_test")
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
    }

    @Test
    fun syncTabLater_fallbackDownloadsNewestFirst_skipsSingleError_andAbortsOnRateLimited() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("later_fallback_download_test")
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
    }

    @Test
    fun autoDownload_401MarksNeedsReauthAndAbortsLoop_and429AbortsBookDownloadAndSeriesLoops() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("autodownload_401_429_test")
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
    }

    @Test
    fun syncCoordinator_chunksOver999MarkArticlesSeenAndResetsExhaustedArchiveOnFullSync() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val now = IsoTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
        val acc = InMemoryAccountStore.readwiseLegacyRecord()
        val items = (1..1_050).map { idx ->
            testNormalizedDocument(
                remoteId = "rss_$idx",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                title = "Story $idx",
                publishedAtMs = now - idx * 1_000L,
                addedAtMs = now - idx * 1_000L,
                remoteUpdatedAtMs = now,
            )
        }
        val feedBackend = FakeFeedBackend(feedDocs = items, feedPageSize = 1_100)
        val laterBackend = FakeLaterBackend(
            archiveDocs = (1..3).map { i ->
                testNormalizedDocument(remoteId = "ex_arch_$i", tabSlot = TabSlot.LATER, location = NormalizedArticleLocation.ARCHIVE)
            },
            archivePageSize = 2,
        )
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.LATER to TabSyncState(
                    accountId = acc.id.value,
                    historyPaginationInitialized = true,
                    historyExhausted = true,
                    historyCursor = null,
                ),
            ),
        )
        val harness = TestSyncHarness(
            tempDir = tempFolder.newFolder("chunk_999_exhaust_reset"),
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(acc),
                    tabBindings = mapOf(TabSlot.FEED to acc.id, TabSlot.LATER to acc.id),
                ),
            ),
            preferences = prefs,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
        harness.syncCoordinator.markArticlesSeen((1..1_050).map { buildLocalDocId(acc, "rss_$it") }, flushImmediately = true)
        assertEquals(1_050, feedBackend.bulkSetSeenCalls.single().first.size)

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
        assertFalse(prefs.get(TabSlot.LATER)!!.historyExhausted)
        assertEquals("cursor_after_ex_arch_2", prefs.get(TabSlot.LATER)!!.historyCursor)
    }

    @Test
    fun loadMoreArchivePage_liveAccountHttp400StaleCursor_resetsCursorAndPreservesBinding() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("archive_stale_cursor_400")
        val now = 1_700_800_000_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val archDocs = (1..5).map { i ->
            testNormalizedDocument(
                remoteId = "arch_$i",
                tabSlot = TabSlot.LATER,
                location = NormalizedArticleLocation.ARCHIVE,
                title = "Archive $i",
            )
        }
        val laterBackend = FakeLaterBackend(
            archiveDocs = archDocs,
            archivePageSize = 2,
        )
        val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
        val docDao = InMemoryReaderDocumentDao()
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            accountStore = InMemoryAccountStore.singleAccount(InMemoryAccountStore.readwiseLegacyRecord(), TabSlot.LATER),
            documentDao = docDao,
            preferences = prefs,
            laterBackend = laterBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER, forceFullSync = true))
        assertEquals(2, docDao.getByTab(TabSlot.LATER.name).size)
        assertEquals("cursor_after_arch_2", prefs.get(TabSlot.LATER)?.historyCursor)
        assertTrue(harness.syncCoordinator.canLoadMoreArchiveFlow.value)

        // Load page 2 lazily
        assertEquals(2, harness.syncCoordinator.loadMoreArchivePage())
        assertEquals(4, docDao.getByTab(TabSlot.LATER.name).size)

        // Stale cursor (400) returns 0, resets historyCursor, and preserves tab binding
        laterBackend.invalidCursors["cursor_after_arch_4"] = 400
        assertEquals(0, harness.syncCoordinator.loadMoreArchivePage())
        assertNull(prefs.get(TabSlot.LATER)?.historyCursor)
        assertEquals(accId, harness.accountStore.bindingFor(TabSlot.LATER)?.value)
    }

    @Test
    fun syncAll_partialAuthoritative24hSweep_prunesMissingLaterAndPreservesPagedArchiveAndCursor() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = tempFolder.newFolder("routine_24h_partial_authoritative")
        val now = IsoTimestamps.parseEpochMs("2026-10-01T12:00:00Z")
        val dayMs = 24L * 3_600_000L
        val accId = InMemoryAccountStore.LEGACY_ACCOUNT_ID.value
        val prefs = InMemoryAppPreferences(
            wifiOnlyDownloads = false,
            tabSyncStates = mapOf(
                TabSlot.FEED to TabSyncState(
                    accountId = accId,
                    lastFullSyncEpochMs = now - 25L * 3_600_000L,
                    lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 4L * 3_600_000L),
                    historyPaginationInitialized = true,
                    historyExhausted = false,
                ),
                TabSlot.LATER to TabSyncState(
                    accountId = accId,
                    lastFullSyncEpochMs = now - 25L * 3_600_000L,
                    lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 4L * 3_600_000L),
                    historyCursor = "cursor_keep_archive",
                    historyPaginationInitialized = true,
                    historyExhausted = false,
                ),
                TabSlot.BOOKS to TabSyncState(
                    accountId = accId,
                    lastFullSyncEpochMs = now - 25L * 3_600_000L,
                    lastSyncWatermark = IsoTimestamps.formatEpochMs(now - 4L * 3_600_000L),
                ),
            ),
        )
        val docDao = InMemoryReaderDocumentDao(
            listOf(
                ReaderDocumentEntity(id = "later_keep", tabSlot = TabSlot.LATER.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.LATER, title = "Keep Later"),
                ReaderDocumentEntity(id = "later_hard_deleted", tabSlot = TabSlot.LATER.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.LATER, title = "Deleted Later"),
                ReaderDocumentEntity(id = "arch_old_paged", tabSlot = TabSlot.LATER.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.ARCHIVE, title = "Old Paged Arch"),
                ReaderDocumentEntity(id = "feed_recent_keep", tabSlot = TabSlot.FEED.name, accountId = accId, kind = DocumentKinds.ARTICLE, location = DocumentLocations.FEED, title = "Recent Feed", feedPublishedAtMs = now - 5L * dayMs, addedAtMs = now - 5L * dayMs),
                ReaderDocumentEntity(id = "book_keep", tabSlot = TabSlot.BOOKS.name, accountId = accId, kind = DocumentKinds.BOOK, location = DocumentLocations.LATER, title = "Keep Book"),
                ReaderDocumentEntity(id = "book_hard_deleted", tabSlot = TabSlot.BOOKS.name, accountId = accId, kind = DocumentKinds.BOOK, location = DocumentLocations.LATER, title = "Deleted Book"),
            ),
        )
        val feedBackend = FakeFeedBackend(authoritativeFeedInResult = false)
        val laterBackend = FakeLaterBackend(
            laterDocs = listOf(testNormalizedDocument("later_keep", TabSlot.LATER, NormalizedArticleLocation.LATER, remoteUpdatedAtMs = now)),
            authoritativeLocationsOverride = setOf(NormalizedArticleLocation.LATER),
        )
        val booksBackend = FakeBooksBackend(
            books = listOf(testNormalizedBook("book_keep")),
            isAuthoritativeOverride = true,
        )
        val harness = TestSyncHarness(
            tempDir = tempDir,
            ioDispatcher = ioDispatcher,
            documentDao = docDao,
            preferences = prefs,
            feedBackend = feedBackend,
            laterBackend = laterBackend,
            booksBackend = booksBackend,
            nowMs = { now },
        )

        assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
        assertNotNull(docDao.getById("later_keep"))
        assertNull("Authoritative LATER pruned missing later_hard_deleted", docDao.getById("later_hard_deleted"))
        assertNotNull("Incremental ARCHIVE preserved arch_old_paged", docDao.getById("arch_old_paged"))
        assertNotNull("Incremental FEED preserved feed_recent_keep", docDao.getById("feed_recent_keep"))
        assertNotNull(docDao.getById("book_keep"))
        assertNull("Authoritative BOOKS pruned book_hard_deleted", docDao.getById("book_hard_deleted"))
        assertEquals("cursor_keep_archive", prefs.get(TabSlot.LATER)?.historyCursor)
    }
}
