package com.epod.reader.data

import com.epod.eink.system.NetworkState
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.BackendSyncResult
import com.epod.reader.backends.model.GReaderPreset
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.NormalizedDocument
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.TabSyncState
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testNormalizedDocument
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorRssOfflineCacheTest {

    private fun feedbinAccount(id: String = "fb_cache") = AccountRecord(
        id = AccountId(id),
        provider = ProviderType.FEEDBIN,
        displayLabel = "Feedbin",
        serverHost = "api.feedbin.com",
        credentials = AuthCredentials.FeedbinBasic("u@e.com", "pw"),
    )

    private fun feedbinProvider(
        feedBackend: FakeFeedBackend,
    ) = FakeBackendProvider(
        descriptor = BackendDescriptor(
            provider = ProviderType.FEEDBIN,
            displayName = "Feedbin",
            supportedTabs = ProviderType.FEEDBIN.supportedTabs,
            authSpec = AuthSpec.BasicAuth(helperText = "Feedbin"),
            capabilitiesByTab = mapOf(
                TabSlot.FEED to TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                ),
            ),
        ),
        feed = feedBackend,
    )

    @Test
    fun rssOfflineCacheConfig_productionDefaultsMatchExpectedLimits() {
        assertEquals(1_000, RssOfflineCacheConfig.DEFAULT.maxHtmlDocs)
        assertEquals(800, RssOfflineCacheConfig.DEFAULT.htmlLowWater)
        assertEquals(300, RssOfflineCacheConfig.DEFAULT.maxImageDocs)
        assertEquals(200, RssOfflineCacheConfig.DEFAULT.imageLowWater)
        assertEquals(3L * 24L * 3_600_000L, RssOfflineCacheConfig.DEFAULT.seenTtlMs)
        assertEquals(100, RssOfflineCacheConfig.DEFAULT.htmlCommitChunk)
        assertEquals(1_000, SyncCoordinator.MAX_CACHED_RSS_FEED_HTML_DOCS)
        assertEquals(800, SyncCoordinator.RSS_FEED_UNSEEN_HTML_LOW_WATER)
        assertEquals(300, SyncCoordinator.MAX_PREFETCHED_RSS_FEED_IMAGE_DOCS)
        assertEquals(200, SyncCoordinator.RSS_FEED_UNSEEN_IMAGE_LOW_WATER)
        assertEquals(3L * 24L * 3_600_000L, SyncCoordinator.RSS_FEED_CACHE_TTL_MS)
    }

    @Test
    fun syncFeed_streamsHtmlChunksToDiskAndRollsBackUncommittedFilesOnFailure() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_stream_rollback").toFile()
        try {
            val acc = feedbinAccount()
            val chunk1Doc = testNormalizedDocument(
                remoteId = "c1",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                htmlContent = "<p>Chunk 1</p>",
                isFullTextContent = false,
            )
            val failingStreamBackend = object : FakeFeedBackend() {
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
                    onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
                ): BackendSyncResult<NormalizedDocument> {
                    onHtmlChunk?.invoke(listOf(chunk1Doc))
                    throw BackendException.TransientServer(503, "Mid-stream abort")
                }
            }
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(acc),
                        tabBindings = mapOf(TabSlot.FEED to acc.id),
                    ),
                ),
                feedBackend = failingStreamBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(failingStreamBackend))),
            )

            assertFalse(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
            val localId = buildLocalDocId(acc, "c1")
            assertFalse(harness.downloadManager.articleHtmlFile(localId).exists())
            assertFalse(harness.documentDao.hasAnyDocumentsInTab(TabSlot.FEED.name))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rssCache_doesNotRewriteHtmlOnMetadataBumpAndPrunesExcessUnseenImageDirsOnlyWhenNotRead() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_no_rewrite_img_prune").toFile()
        try {
            val dayMs = 24L * 3_600_000L
            val now = 1_760_500_000_000L
            val acc = feedbinAccount()
            val feedBackend = FakeFeedBackend()
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(acc),
                        tabBindings = mapOf(TabSlot.FEED to acc.id),
                    ),
                ),
                documentDao = docDao,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                nowMs = { now },
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 10,
                    htmlLowWater = 8,
                    maxImageDocs = 5,
                    imageLowWater = 3,
                ),
            )

            // 1. Metadata bump must NOT rewrite already-valid RSS HTML on disk
            val existingId = buildLocalDocId(acc, "keep_raw")
            val existingFile = harness.downloadManager.articleHtmlFile(existingId).apply {
                parentFile?.mkdirs()
                writeText("<p>Original raw cached HTML</p>")
            }
            val existingDocs = ArrayList<ReaderDocumentEntity>()
            existingDocs.add(
                ReaderDocumentEntity(
                    id = existingId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "keep_raw",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Existing",
                    isSeen = false,
                    isFullTextFetched = false,
                    isDownloaded = true,
                    localContentPath = existingFile.absolutePath,
                    feedPublishedAtMs = now - 60L * dayMs,
                    addedAtMs = now - 60L * dayMs,
                    remoteUpdatedAtMs = 1_000L,
                ),
            )
            // Seed 9 more unseen RSS docs (total 10 <= maxHtmlDocs 10) with image dirs; img_8 has lastReadAtMs > 0L (active reading)
            for (i in 1..9) {
                val id = buildLocalDocId(acc, "img_$i")
                val f = harness.downloadManager.articleHtmlFile(id).apply { writeText("<p>H $i</p>") }
                harness.downloadManager.articleImagesDir(id).apply {
                    mkdirs()
                    java.io.File(this, "x.v2.png").writeBytes(byteArrayOf(1))
                }
                existingDocs.add(
                    ReaderDocumentEntity(
                        id = id,
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.FEEDBIN.id,
                        accountId = acc.id.value,
                        remoteId = "img_$i",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Img $i",
                        isSeen = false,
                        isFullTextFetched = false,
                        isDownloaded = true,
                        localContentPath = f.absolutePath,
                        feedPublishedAtMs = now - (100 - i) * 1_000L,
                        addedAtMs = now - (100 - i) * 1_000L,
                        lastReadAtMs = if (i == 8) now - 5_000L else 0L,
                    ),
                )
            }
            docDao.upsertAll(existingDocs)

            // Sync with higher remoteUpdatedAtMs -> must keep Original raw cached HTML untouched
            feedBackend.feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = "keep_raw",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "Updated Title",
                    htmlContent = "<p>New HTML on metadata bump</p>",
                    isFullTextContent = false,
                    publishedAtMs = now - 60L * dayMs,
                    addedAtMs = now - 60L * dayMs,
                    remoteUpdatedAtMs = now,
                ),
            )
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false))
            assertEquals("<p>Original raw cached HTML</p>", existingFile.readText())
            assertEquals("Updated Title", docDao.getById(existingId)!!.title)

            // Top 5 unseen (keep_raw, img_1..img_4) + active reading img_8 keep image dirs; img_5..img_7 & img_9 lose images ONLY while keeping HTML!
            assertTrue(harness.downloadManager.articleImagesDir(buildLocalDocId(acc, "img_4")).exists())
            assertFalse(harness.downloadManager.articleImagesDir(buildLocalDocId(acc, "img_5")).exists())
            assertTrue(harness.downloadManager.articleHtmlFile(buildLocalDocId(acc, "img_5")).exists())
            assertTrue("Active reading doc past maxImageDocs must keep images", harness.downloadManager.articleImagesDir(buildLocalDocId(acc, "img_8")).exists())
            assertFalse(harness.downloadManager.articleImagesDir(buildLocalDocId(acc, "img_9")).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backfill_stageAThresholdSkipsAtLowWaterRespectsWifiOnlyAndFillsToMaxHtmlDocs() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_backfill_stage_a").toFile()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount()
            val imgUrl = "https://cdn.test/hero.png"
            val seededDocs = (1..14).map { idx ->
                val remoteId = "doc_$idx"
                ReaderDocumentEntity(
                    id = buildLocalDocId(acc, remoteId),
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = remoteId,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Doc $idx",
                    isSeen = false,
                    isFullTextFetched = false,
                    feedPublishedAtMs = now - (200 - idx) * 1_000L,
                    addedAtMs = now - (200 - idx) * 1_000L,
                )
            }
            val remoteById = (1..14).associate { idx ->
                "doc_$idx" to testNormalizedDocument(
                    remoteId = "doc_$idx",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    htmlContent = """<p>Body $idx</p><img src="$imgUrl" width="1080" height="720">""",
                    isFullTextContent = false,
                )
            }.toMutableMap()
            val feedBackend = FakeFeedBackend(docById = remoteById)
            val docDao = InMemoryReaderDocumentDao(seededDocs)
            val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to ReaderTestFixtures.makeValidPngHeader(1080, 720)))
            val netMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true, nonEInkMode = false)
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = docDao,
                preferences = prefs,
                networkMonitor = netMonitor,
                assetDownloader = assetDownloader,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                nowMs = { now },
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 10,
                    htmlLowWater = 8,
                    maxImageDocs = 5,
                    imageLowWater = 3,
                    htmlCommitChunk = 2,
                ),
            )

            // Seed HTML on disk for 1..9 (9 >= htmlLowWater 8)
            val updates = (1..9).map { idx ->
                val ent = docDao.getById(buildLocalDocId(acc, "doc_$idx"))!!
                val f = harness.downloadManager.articleHtmlFile(ent.id).apply {
                    parentFile?.mkdirs()
                    writeText("""<p>Body $idx</p><img src="$imgUrl" width="1080" height="720">""")
                }
                ent.copy(isDownloaded = true, localContentPath = f.absolutePath)
            }
            docDao.upsertAll(updates)

            // 1. THRESHOLD while HTML=9 (>=8) and cellular: skips Stage A and Stage B
            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertTrue(feedBackend.fetchArticlesByIdsCalls.isEmpty())
            assertTrue(assetDownloader.streamedBytesReadByUrl.isEmpty())

            // 2. Drop unseen HTML to 7 (<8) by marking 1..2 seen; cellular+wifiOnly=true blocks Stage A,
            //    switching wifiOnly=false enables Stage A up to maxHtmlDocs=10 (3..9 have HTML -> fetches 10..12 in chunks 2, 1)!
            docDao.updateSeenState((1..2).map { buildLocalDocId(acc, "doc_$it") }, isSeen = true, seenAtMs = now)
            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertTrue("wifiOnly=true on cellular must skip Stage A", feedBackend.fetchArticlesByIdsCalls.isEmpty())

            prefs.setWifiOnlyDownloads(false)
            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertEquals(2, feedBackend.fetchArticlesByIdsCalls.size) // 3 docs in chunks of 2, 1
            assertTrue(docDao.getRssFeedUnseenOrdered().take(10).all { it.isDownloaded })
            assertFalse(docDao.getById(buildLocalDocId(acc, "doc_13"))!!.isDownloaded)
            assertTrue("Stage B still skipped on cellular", assetDownloader.streamedBytesReadByUrl.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backfill_stageBWifiPrefetchesUpToMaxImageDocsAndModeSwitchReplacesOppositeArtifacts() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_backfill_stage_b_mode").toFile()
        val bgScope = this + SupervisorJob()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount()
            val imgUrl = "https://cdn.test/hero.png"
            val png = ReaderTestFixtures.makeValidPngHeader(1080, 720)
            val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to png))
            val docDao = InMemoryReaderDocumentDao()
            val netMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false, nonEInkMode = false)
            val feedBackend = FakeFeedBackend(authoritativeFeedInResult = false)
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = docDao,
                preferences = prefs,
                networkMonitor = netMonitor,
                assetDownloader = assetDownloader,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                nowMs = { now },
                screenMetricsProvider = { DeviceScreenMetricsPx(1080, 2400) },
                prefetchScope = bgScope,
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 10,
                    htmlLowWater = 8,
                    maxImageDocs = 5,
                    imageLowWater = 3,
                ),
            )
            val seeded = (1..7).map { idx ->
                val id = buildLocalDocId(acc, "doc_$idx")
                val f = harness.downloadManager.articleHtmlFile(id).apply {
                    parentFile?.mkdirs()
                    writeText("""<p>Body $idx</p><img src="$imgUrl" width="1080" height="720">""")
                }
                if (idx <= 2) {
                    harness.downloadManager.feedImagePrefetchMarkerFile(id, colorMode = false).apply {
                        parentFile?.mkdirs()
                        writeText("1")
                    }
                }
                ReaderDocumentEntity(
                    id = id,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "doc_$idx",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Doc $idx",
                    isSeen = false,
                    isDownloaded = true,
                    localContentPath = f.absolutePath,
                    feedPublishedAtMs = now - (100 - idx) * 1_000L,
                    addedAtMs = now - (100 - idx) * 1_000L,
                )
            }
            docDao.upsertAll(seeded)

            // 1. Unmetered Wi-Fi + awaitFeedPrefetch=true on syncAll -> Stage B prefetches up to maxImageDocs (5)
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, awaitFeedPrefetch = true))
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_5"), colorMode = false))
            assertFalse(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_6"), colorMode = false))
            assertTrue(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_5"), imgUrl, colorMode = false).exists())

            // 2. MODE_SWITCH to color mode -> prefetches .sm.color.png, deletes mono siblings + .prefetch_mono_v1;
            //    switching back Color -> Mono re-prefetches Mono previews + deletes Color marker & siblings!
            prefs.setNonEInkMode(true)
            harness.syncCoordinator.onColorModeChanged()
            advanceUntilIdle()
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_5"), colorMode = true))
            assertFalse(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_5"), colorMode = false))
            assertTrue(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_5"), imgUrl, colorMode = true).exists())
            assertFalse(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_5"), imgUrl, colorMode = false).exists())

            prefs.setNonEInkMode(false)
            harness.syncCoordinator.onColorModeChanged()
            advanceUntilIdle()
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_5"), colorMode = false))
            assertFalse(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_5"), colorMode = true))
            assertTrue(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_5"), imgUrl, colorMode = false).exists())
            assertFalse(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_5"), imgUrl, colorMode = true).exists())
        } finally {
            bgScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backfill_disconnectCancelsActiveStageBPrefetchWithoutDeadlock() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_backfill_disconnect").toFile()
        val bgScope = this + SupervisorJob()
        try {
            val acc = feedbinAccount()
            val imgUrl = "https://cdn.test/hero.png"
            val png = ReaderTestFixtures.makeValidPngHeader(1080, 720)
            val prefetchStarted = CompletableDeferred<Unit>()
            val holdPrefetch = CompletableDeferred<Unit>()
            val blockingAssetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(imgUrl to png),
                onStreamHook = {
                    prefetchStarted.complete(Unit)
                    holdPrefetch.await()
                },
            )
            val htmlFile = java.io.File(tempDir, "files/articles/hang_1.html").apply {
                parentFile?.mkdirs()
                writeText("""<img src="$imgUrl" width="1080" height="720">""")
            }
            val feedBackend = FakeFeedBackend()
            val blockHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = InMemoryReaderDocumentDao(
                    listOf(
                        ReaderDocumentEntity(
                            id = buildLocalDocId(acc, "hang_1"),
                            tabSlot = TabSlot.FEED.name,
                            providerId = ProviderType.FEEDBIN.id,
                            accountId = acc.id.value,
                            remoteId = "hang_1",
                            kind = DocumentKinds.ARTICLE,
                            location = DocumentLocations.FEED,
                            title = "Hang",
                            isSeen = false,
                            isDownloaded = true,
                            localContentPath = htmlFile.absolutePath,
                        ),
                    ),
                ),
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                assetDownloader = blockingAssetDownloader,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                prefetchScope = bgScope,
            )
            blockHarness.syncCoordinator.onWifiReconnected()
            runCurrent()
            prefetchStarted.await()
            blockHarness.syncCoordinator.disconnectTab(TabSlot.FEED)
            holdPrefetch.complete(Unit)
            advanceUntilIdle()
            assertFalse(blockHarness.documentDao.hasAnyDocumentsInTab(TabSlot.FEED.name))
        } finally {
            bgScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun readwiseFeed_isCompletelyExcludedFromRssHtmlAndImagePrefetch() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rw_feed_excluded").toFile()
        val bgScope = this + SupervisorJob()
        try {
            val acc = InMemoryAccountStore.readwiseLegacyRecord()
            val imgUrl = "https://cdn.test/rw.png"
            val docId = buildLocalDocId(acc, "rw_unseen_1")
            val feedBackend = FakeFeedBackend()
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = docId,
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.READWISE.id,
                        accountId = acc.id.value,
                        remoteId = "rw_unseen_1",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "RW Story",
                        isSeen = false,
                        isDownloaded = true,
                        localContentPath = Files.createTempFile(tempDir.toPath(), "rw", ".html").toFile().apply {
                            writeText("""<img src="$imgUrl" width="800" height="600">""")
                        }.absolutePath,
                    ),
                ),
            )
            val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to ReaderTestFixtures.makeValidPngHeader(800, 600)))
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = docDao,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                assetDownloader = assetDownloader,
                feedBackend = feedBackend,
                prefetchScope = bgScope,
            )
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, awaitFeedPrefetch = true))
            assertTrue(feedBackend.fetchArticlesByIdsCalls.isEmpty())
            assertTrue(assetDownloader.streamedBytesReadByUrl.isEmpty())
            assertFalse(harness.downloadManager.hasFeedImagePrefetchMarker(docId, colorMode = false))
        } finally {
            bgScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun greaderStreamedSync_preservesIsFullTextFetchedFalseUntilManualUpgrade() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("greader_ft_parity").toFile()
        try {
            val now = 1_760_500_000_000L
            val grAcc = AccountRecord(
                id = AccountId("gr_ft"),
                provider = ProviderType.GREADER,
                displayLabel = "gr@example.com",
                credentials = AuthCredentials.GReaderAuth(
                    preset = GReaderPreset.FRESHRSS,
                    serverBaseUrl = "https://gr.example.com",
                    username = "gr",
                    password = "pw",
                    authToken = "tok",
                ),
            )
            val remoteId = "tag:google.com,2005:reader/item/0000000000000001"
            val localId = buildLocalDocId(grAcc, remoteId)
            val feedBackend = FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = false,
                    supportsRemoteProgressSync = false,
                ),
                feedDocs = listOf(
                    testNormalizedDocument(
                        remoteId = remoteId,
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        title = "GReader Excerpt",
                        htmlContent = "<p>Excerpt body</p>",
                        isFullTextContent = false,
                        publishedAtMs = now - 5_000L,
                        addedAtMs = now - 5_000L,
                        remoteUpdatedAtMs = now - 5_000L,
                    ),
                ),
                fullArticleById = mutableMapOf(
                    remoteId to com.epod.reader.backends.model.ExtractedArticleContent(
                        htmlContent = "<article><p>Upgraded full text.</p></article>",
                        wordCount = 150,
                    ),
                ),
            )
            val grProvider = FakeBackendProvider(
                descriptor = BackendDescriptor(
                    provider = ProviderType.GREADER,
                    displayName = "FreshRSS",
                    supportedTabs = ProviderType.GREADER.supportedTabs,
                    authSpec = AuthSpec.GReaderLogin(helperText = "GReader"),
                    capabilitiesByTab = mapOf(TabSlot.FEED to feedBackend.capabilities),
                ),
                feed = feedBackend,
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(grAcc, TabSlot.FEED),
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(grProvider)),
                nowMs = { now },
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
            val streamed = harness.documentDao.getById(localId)!!
            assertTrue(streamed.isDownloaded)
            assertFalse("Streamed GReader excerpt must keep isFullTextFetched = false", streamed.isFullTextFetched)

            // Subsequent remote full-text stream upgrades it to isFullTextFetched = true;
            // later excerpt re-sync must NOT clear isFullTextFetched or overwrite disk full text
            feedBackend.feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = remoteId,
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "GReader Full Text",
                    htmlContent = "<article><p>Upgraded full text.</p></article>",
                    isFullTextContent = true,
                    publishedAtMs = now - 5_000L,
                    addedAtMs = now - 5_000L,
                    remoteUpdatedAtMs = now - 2_000L,
                ),
            )
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = false))
            val upgraded = harness.documentDao.getById(localId)!!
            assertTrue(upgraded.isFullTextFetched)

            feedBackend.feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = remoteId,
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    title = "GReader Excerpt Updated",
                    htmlContent = "<p>Excerpt 2</p>",
                    isFullTextContent = false,
                    publishedAtMs = now - 5_000L,
                    addedAtMs = now - 5_000L,
                    remoteUpdatedAtMs = now,
                ),
            )
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = false))
            val after = harness.documentDao.getById(localId)!!
            assertTrue(after.isFullTextFetched)
            assertEquals("<article><p>Upgraded full text.</p></article>", harness.downloadManager.articleHtmlFile(localId).readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun concurrentFullTextAndMoveToLater_neverOverwrittenByOnHtmlChunkOrStageABackfill() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_race_guards").toFile()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount("fb_race")
            val ftRemote = "race_ft"
            val laterRemote = "race_later"
            val ftLocal = buildLocalDocId(acc, ftRemote)
            val laterLocal = buildLocalDocId(acc, laterRemote)

            val seededDocs = listOf(
                ReaderDocumentEntity(
                    id = ftLocal,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = ftRemote,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Race FT",
                    isSeen = false,
                    isDownloaded = false,
                    isFullTextFetched = false,
                    feedPublishedAtMs = now - 10_000L,
                    addedAtMs = now - 10_000L,
                ),
                ReaderDocumentEntity(
                    id = laterLocal,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = laterRemote,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Race Later",
                    isSeen = false,
                    isDownloaded = false,
                    isFullTextFetched = false,
                    feedPublishedAtMs = now - 9_000L,
                    addedAtMs = now - 9_000L,
                ),
            )
            val docDao = InMemoryReaderDocumentDao(seededDocs)
            val rwAcc = InMemoryAccountStore.readwiseLegacyRecord()
            val rwBackend = FakeFeedBackend()
            val rwProvider = FakeBackendRegistry.readwiseOnly(
                rwBackend,
                com.epod.reader.testutil.FakeLaterBackend(),
                com.epod.reader.testutil.FakeBooksBackend(),
            ).providerFor(ProviderType.READWISE)

            val stageAFetchEntered = CompletableDeferred<Unit>()
            val allowStageAFetchReturn = CompletableDeferred<Unit>()
            val feedBackend = object : FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                ),
                fullArticleById = mutableMapOf(
                    ftRemote to com.epod.reader.backends.model.ExtractedArticleContent(
                        htmlContent = "<article><p>Concurrent FT HTML</p></article>",
                        wordCount = 100,
                    ),
                ),
            ) {
                override suspend fun fetchArticlesHtmlByIds(
                    account: AccountRecord,
                    remoteIds: List<String>,
                ): List<NormalizedDocument> {
                    fetchArticlesByIdsCalls.add(remoteIds)
                    stageAFetchEntered.complete(Unit)
                    allowStageAFetchReturn.await()
                    return remoteIds.map { rid ->
                        testNormalizedDocument(
                            remoteId = rid,
                            tabSlot = TabSlot.FEED,
                            location = NormalizedArticleLocation.FEED,
                            htmlContent = "<p>Stale Stage A excerpt for $rid</p>",
                            isFullTextContent = false,
                        )
                    }
                }
            }
            val laterBackend = com.epod.reader.testutil.FakeLaterBackend()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(acc, rwAcc),
                        tabBindings = mapOf(
                            TabSlot.FEED to acc.id,
                            TabSlot.LATER to rwAcc.id,
                        ),
                    ),
                ),
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false)),
                feedBackend = feedBackend,
                laterBackend = laterBackend,
                backendRegistry = FakeBackendRegistry(
                    listOf(
                        feedbinProvider(feedBackend),
                        FakeBackendProvider(
                            descriptor = rwProvider.descriptor,
                            feed = rwBackend,
                            later = laterBackend,
                            books = com.epod.reader.testutil.FakeBooksBackend(),
                        ),
                    ),
                ),
                nowMs = { now },
            )

            // 1. Stage A fetches in background while fetchAndStoreFullArticle and moveArticleToLater win concurrently!
            coroutineScope {
                val backfillJob: Job = launch {
                    harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
                }
                stageAFetchEntered.await()
                val ftRes = harness.syncCoordinator.fetchAndStoreFullArticle(ftLocal)!!
                assertTrue(ftRes.isFullTextFetched)

                // Move laterLocal to LATER and write Later HTML
                harness.syncCoordinator.moveArticleToLater(laterLocal)
                val laterDoc = docDao.getById(laterLocal)!!
                harness.downloadManager.persistInlineArticleHtml(
                    doc = laterDoc,
                    rawHtmlContent = "<article><p>Pinned Later HTML</p></article>",
                    isFullText = true,
                    downloadInlineImages = false,
                )

                allowStageAFetchReturn.complete(Unit)
                backfillJob.join()
            }

            assertTrue(docDao.getById(ftLocal)!!.isFullTextFetched)
            assertEquals(
                "<article><p>Concurrent FT HTML</p></article>",
                harness.downloadManager.articleHtmlFile(ftLocal).readText(),
            )
            assertEquals(TabSlot.LATER.name, docDao.getById(laterLocal)!!.tabSlot)
            assertEquals(
                "<article><p>Pinned Later HTML</p></article>",
                harness.downloadManager.articleHtmlFile(laterLocal).readText(),
            )

            // 2. prepareRawInlineHtmlFile live guard + full onHtmlChunk syncTab never overwrite live FT or LATER rows
            assertNull(
                harness.downloadManager.prepareRawInlineHtmlFile(
                    doc = seededDocs[0],
                    rawHtmlContent = "<p>Chunk excerpt FT</p>",
                    isFullText = false,
                    skipIfAlreadyDownloaded = true,
                ),
            )
            assertNull(
                harness.downloadManager.prepareRawInlineHtmlFile(
                    doc = seededDocs[1],
                    rawHtmlContent = "<p>Chunk excerpt Later</p>",
                    isFullText = false,
                    skipIfAlreadyDownloaded = true,
                ),
            )
            feedBackend.feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = ftRemote,
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    htmlContent = "<p>Stream chunk excerpt FT</p>",
                    isFullTextContent = false,
                    publishedAtMs = now - 10_000L,
                    addedAtMs = now - 10_000L,
                    remoteUpdatedAtMs = now,
                ),
                testNormalizedDocument(
                    remoteId = laterRemote,
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    htmlContent = "<p>Stream chunk excerpt Later</p>",
                    isFullTextContent = false,
                    publishedAtMs = now - 9_000L,
                    addedAtMs = now - 9_000L,
                    remoteUpdatedAtMs = now,
                ),
            )
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = false))
            assertTrue(docDao.getById(ftLocal)!!.isFullTextFetched)
            assertEquals(
                "<article><p>Concurrent FT HTML</p></article>",
                harness.downloadManager.articleHtmlFile(ftLocal).readText(),
            )
            assertEquals(TabSlot.LATER.name, docDao.getById(laterLocal)!!.tabSlot)
            assertEquals(
                "<article><p>Pinned Later HTML</p></article>",
                harness.downloadManager.articleHtmlFile(laterLocal).readText(),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun onHtmlChunk_boundsUnseenSlotWritesAndEvictsDisplacedTentativeFile() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_bounded_stream_slots").toFile()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount("fb_bound")
            // Config maxHtmlDocs = 3:
            // Chunk 1 delivers 4 newer unseen items (ts 4000, 3000, 2000, 5000): first 3 fill heap (2000, 3000, 4000), 5000 is skipped BEFORE disk write!
            // Chunk 2 delivers an OLDER unseen item (ts 1000): evicts tentative ts=4000 from disk & writes ts=1000!
            val chunk1 = listOf(4000L, 3000L, 2000L, 5000L).map { ts ->
                testNormalizedDocument(
                    remoteId = "doc_$ts",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    htmlContent = "<p>Body $ts</p>",
                    isFullTextContent = false,
                    publishedAtMs = now + ts,
                    addedAtMs = now + ts,
                )
            }
            val chunk2 = listOf(
                testNormalizedDocument(
                    remoteId = "doc_1000",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    htmlContent = "<p>Body 1000</p>",
                    isFullTextContent = false,
                    publishedAtMs = now + 1000L,
                    addedAtMs = now + 1000L,
                ),
            )
            val streamingBackend = object : FakeFeedBackend() {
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
                    onHtmlChunk: (suspend (List<NormalizedDocument>) -> Unit)?,
                ): BackendSyncResult<NormalizedDocument> {
                    onHtmlChunk?.invoke(chunk1)
                    // Immediately verify 5000 was skipped before write!
                    val id5000 = buildLocalDocId(account, "doc_5000")
                    assertFalse("5000 should never touch disk", java.io.File(tempDir, "files/articles/$id5000.html").exists())
                    onHtmlChunk?.invoke(chunk2)
                    return BackendSyncResult(
                        items = (chunk1 + chunk2).map { it.copy(htmlContent = null) },
                        authoritativeLocations = setOf(NormalizedArticleLocation.FEED),
                    )
                }
            }
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(acc),
                        tabBindings = mapOf(TabSlot.FEED to acc.id),
                    ),
                ),
                feedBackend = streamingBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(streamingBackend))),
                nowMs = { now },
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 3,
                    htmlLowWater = 2,
                    maxImageDocs = 2,
                    imageLowWater = 1,
                ),
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED, forceFullSync = true))
            assertTrue(harness.downloadManager.articleHtmlFile(buildLocalDocId(acc, "doc_1000")).exists())
            assertTrue(harness.downloadManager.articleHtmlFile(buildLocalDocId(acc, "doc_2000")).exists())
            assertTrue(harness.downloadManager.articleHtmlFile(buildLocalDocId(acc, "doc_3000")).exists())
            assertFalse(harness.downloadManager.articleHtmlFile(buildLocalDocId(acc, "doc_4000")).exists())
            assertFalse(harness.downloadManager.articleHtmlFile(buildLocalDocId(acc, "doc_5000")).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backfill_coalescesRapidThresholdTriggers() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_coalesce").toFile()
        val bgScope = this + SupervisorJob()
        try {
            val fakeNow = 1_760_500_000_000L
            val acc = feedbinAccount("fb_coalesce")
            val docDao = InMemoryReaderDocumentDao(
                (1..3).map { idx ->
                    ReaderDocumentEntity(
                        id = buildLocalDocId(acc, "d_$idx"),
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.FEEDBIN.id,
                        accountId = acc.id.value,
                        remoteId = "d_$idx",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Doc $idx",
                        isSeen = false,
                        isDownloaded = false,
                        feedPublishedAtMs = fakeNow + idx * 1_000L,
                    )
                },
            )
            val gateEntered = CompletableDeferred<Unit>()
            val releaseGate = CompletableDeferred<Unit>()
            var fetchCalls = 0
            val gatingBackend = object : FakeFeedBackend() {
                override suspend fun fetchArticlesHtmlByIds(
                    account: AccountRecord,
                    remoteIds: List<String>,
                ): List<NormalizedDocument> {
                    fetchCalls++
                    if (fetchCalls == 1) {
                        gateEntered.complete(Unit)
                        releaseGate.await()
                    }
                    return remoteIds.map { rid ->
                        testNormalizedDocument(
                            remoteId = rid,
                            tabSlot = TabSlot.FEED,
                            location = NormalizedArticleLocation.FEED,
                            htmlContent = "<p>Fetched $rid</p>",
                        )
                    }
                }
            }
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false)),
                feedBackend = gatingBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(gatingBackend))),
                nowMs = { fakeNow },
                prefetchScope = bgScope,
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 3,
                    htmlLowWater = 2,
                    maxImageDocs = 3,
                    imageLowWater = 2,
                ),
            )

            repeat(5) { harness.syncCoordinator.onFeedUnseenConsumed() }
            runCurrent()
            gateEntered.await()
            repeat(5) { harness.syncCoordinator.onFeedUnseenConsumed() }
            releaseGate.complete(Unit)
            advanceUntilIdle()
            assertTrue("Expected coalesced fetchCalls <= 2, got $fetchCalls", fetchCalls <= 2)
        } finally {
            bgScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backfill_stageAUnauthorizedMarksNeedsReauthUnlessCredentialsChanged() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_reauth_401").toFile()
        try {
            val acc = feedbinAccount("fb_401")
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val netMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))

            // 1. Valid account with unchanged credentials marks needsReauth = true on Stage A Unauthorized
            val immediateUnauthBackend = object : FakeFeedBackend() {
                override suspend fun fetchArticlesHtmlByIds(
                    account: AccountRecord,
                    remoteIds: List<String>,
                ): List<NormalizedDocument> {
                    throw BackendException.Unauthorized(401, "Session expired")
                }
            }
            val store1 = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED)
            val harness1 = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = store1,
                documentDao = InMemoryReaderDocumentDao(
                    listOf(
                        ReaderDocumentEntity(
                            id = buildLocalDocId(acc, "u_1"),
                            tabSlot = TabSlot.FEED.name,
                            providerId = ProviderType.FEEDBIN.id,
                            accountId = acc.id.value,
                            remoteId = "u_1",
                            kind = DocumentKinds.ARTICLE,
                            location = DocumentLocations.FEED,
                            title = "U1",
                            isSeen = false,
                            isDownloaded = false,
                        ),
                    ),
                ),
                preferences = prefs,
                networkMonitor = netMonitor,
                feedBackend = immediateUnauthBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(immediateUnauthBackend))),
            )
            harness1.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertTrue(store1.accountFor(acc.id)!!.needsReauth)

            // 2. Stage A Unauthorized must NOT set needsReauth if account was reauthenticated with new credentials
            val reauthGate = CompletableDeferred<Unit>()
            val reauthRelease = CompletableDeferred<Unit>()
            val delayedUnauthBackend = object : FakeFeedBackend() {
                override suspend fun fetchArticlesHtmlByIds(
                    account: AccountRecord,
                    remoteIds: List<String>,
                ): List<NormalizedDocument> {
                    reauthGate.complete(Unit)
                    reauthRelease.await()
                    throw BackendException.Unauthorized(401, "Old creds expired")
                }
            }
            val reauthStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED)
            val reauthHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = reauthStore,
                documentDao = InMemoryReaderDocumentDao(
                    listOf(
                        ReaderDocumentEntity(
                            id = buildLocalDocId(acc, "reauth_1"),
                            tabSlot = TabSlot.FEED.name,
                            providerId = ProviderType.FEEDBIN.id,
                            accountId = acc.id.value,
                            remoteId = "reauth_1",
                            kind = DocumentKinds.ARTICLE,
                            location = DocumentLocations.FEED,
                            title = "Reauth 1",
                            isSeen = false,
                            isDownloaded = false,
                        ),
                    ),
                ),
                preferences = prefs,
                networkMonitor = netMonitor,
                feedBackend = delayedUnauthBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(delayedUnauthBackend))),
            )
            val job = launch {
                reauthHarness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            }
            reauthGate.await()
            reauthStore.upsertAndBindAccount(
                acc.copy(credentials = AuthCredentials.FeedbinBasic("u@e.com", "new_pw"), needsReauth = false),
                bindToTab = null,
            )
            reauthHarness.syncCoordinator.onAccountReauthenticated(TabSlot.FEED, acc.id)
            reauthRelease.complete(Unit)
            job.join()
            assertFalse(reauthStore.accountFor(acc.id)!!.needsReauth)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncAllWithDeadline_stopsStageBCleanlyWhenDeadlineExpires() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_deadline").toFile()
        try {
            var fakeNow = 1_760_500_000_000L
            val imgUrl = "https://cdn.test/deadline.png"
            val png = ReaderTestFixtures.makeValidPngHeader(800, 600)
            var imgFetches = 0
            val deadlineDownloader = object : FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to png)) {
                override suspend fun <T> streamRemoteAsset(
                    url: String,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                    acceptHeader: String?,
                    block: (java.io.InputStream) -> T,
                ): T {
                    imgFetches++
                    fakeNow += 10_000L
                    return super.streamRemoteAsset(url, account, includeAccountAuthIfSameOrigin, acceptHeader, block)
                }
            }
            val dlAcc = feedbinAccount("fb_deadline")
            val dlDocs = (1..3).map { idx ->
                val id = buildLocalDocId(dlAcc, "dl_$idx")
                val f = java.io.File(tempDir, "files/articles/$id.html").apply {
                    parentFile?.mkdirs()
                    writeText("""<img src="$imgUrl">""")
                }
                ReaderDocumentEntity(
                    id = id,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = dlAcc.id.value,
                    remoteId = "dl_$idx",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "DL $idx",
                    isSeen = false,
                    isDownloaded = true,
                    localContentPath = f.absolutePath,
                )
            }
            val feedBackend = FakeFeedBackend(authoritativeFeedInResult = false)
            val dlHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(dlAcc, TabSlot.FEED),
                documentDao = InMemoryReaderDocumentDao(dlDocs),
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                assetDownloader = deadlineDownloader,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                nowMs = { fakeNow },
            )
            val outcome = dlHarness.syncCoordinator.syncAllWithDeadline(
                forceFullSync = false,
                awaitFeedPrefetch = true,
                deadlineEpochMs = fakeNow + 5_000L,
            )
            assertTrue(outcome.allTabsSucceeded)
            assertFalse("Expired deadline must signal completedWithinDeadline = false", outcome.completedWithinDeadline)
            assertTrue(imgFetches >= 1)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backfill_stageBThresholdOnWifiSkipsAtImageLowWaterAndTopsUpBelowLowWater() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_stage_b_threshold").toFile()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount("fb_img_thresh")
            val imgUrl = "https://cdn.test/thresh.png"
            val png = ReaderTestFixtures.makeValidPngHeader(400, 300)
            val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to png))
            val docDao = InMemoryReaderDocumentDao()
            val feedBackend = FakeFeedBackend()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = true, nonEInkMode = false),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                assetDownloader = assetDownloader,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                nowMs = { now },
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 10,
                    htmlLowWater = 8,
                    maxImageDocs = 5,
                    imageLowWater = 3,
                ),
            )
            val seeded = (1..6).map { idx ->
                val id = buildLocalDocId(acc, "t_$idx")
                val f = harness.downloadManager.articleHtmlFile(id).apply {
                    parentFile?.mkdirs()
                    writeText("""<img src="$imgUrl" width="400" height="300">""")
                }
                if (idx <= 3) {
                    harness.downloadManager.feedImagePrefetchMarkerFile(id, colorMode = false).apply {
                        parentFile?.mkdirs()
                        writeText("1")
                    }
                }
                ReaderDocumentEntity(
                    id = id,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "t_$idx",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "T $idx",
                    isSeen = false,
                    isDownloaded = true,
                    localContentPath = f.absolutePath,
                    feedPublishedAtMs = now - (100 - idx) * 1_000L,
                    addedAtMs = now - (100 - idx) * 1_000L,
                )
            }
            docDao.upsertAll(seeded)

            // 1. 3 of top 5 have image markers (>= imageLowWater 3): THRESHOLD skips Stage B
            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertTrue(assetDownloader.streamedBytesReadByUrl.isEmpty())
            assertFalse(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "t_4"), colorMode = false))

            // 2. Mark t_1 seen -> only 2 unseen prefetched (< imageLowWater 3) -> THRESHOLD tops up t_4, t_5, t_6!
            docDao.updateSeenState(listOf(buildLocalDocId(acc, "t_1")), isSeen = true, seenAtMs = now)
            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertFalse(assetDownloader.streamedBytesReadByUrl.isEmpty())
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "t_4"), colorMode = false))
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "t_5"), colorMode = false))
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "t_6"), colorMode = false))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backfill_stageARejectedToDeleteCleansOrphanedHtmlOnArchiveOrDeleteRace() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_stage_a_reject_del").toFile()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount("fb_reject")
            val delId = buildLocalDocId(acc, "race_del")
            val archId = buildLocalDocId(acc, "race_arch")
            var raceInjected = false
            val racingDao = object : InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = delId,
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.FEEDBIN.id,
                        accountId = acc.id.value,
                        remoteId = "race_del",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Race Delete",
                        isSeen = false,
                        isDownloaded = false,
                        feedPublishedAtMs = now - 2_000L,
                    ),
                    ReaderDocumentEntity(
                        id = archId,
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.FEEDBIN.id,
                        accountId = acc.id.value,
                        remoteId = "race_arch",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Race Archive",
                        isSeen = false,
                        isDownloaded = false,
                        feedPublishedAtMs = now - 1_000L,
                    ),
                ),
            ) {
                override suspend fun getByIdsBatch(ids: List<String>): List<ReaderDocumentEntity> {
                    if (!raceInjected && ids.containsAll(listOf(delId, archId))) {
                        raceInjected = true
                        // Simulate concurrent delete & archive right before commitPreparedInlineHtmlBatch reads live rows
                        deleteByIds(listOf(delId))
                        upsert(getById(archId)!!.copy(location = DocumentLocations.ARCHIVE))
                    }
                    return super.getByIdsBatch(ids)
                }
            }
            val feedBackend = FakeFeedBackend(
                docById = mutableMapOf(
                    "race_del" to testNormalizedDocument(
                        remoteId = "race_del",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        htmlContent = "<p>Orphan deleted</p>",
                    ),
                    "race_arch" to testNormalizedDocument(
                        remoteId = "race_arch",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        htmlContent = "<p>Orphan archived</p>",
                    ),
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = racingDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false)),
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                nowMs = { now },
            )

            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertTrue(raceInjected)
            assertFalse("Deleted row orphan HTML must be rolled back", harness.downloadManager.articleHtmlFile(delId).exists())
            assertFalse("Archived row orphan HTML must be rolled back", harness.downloadManager.articleHtmlFile(archId).exists())
            assertNull(racingDao.getById(delId))
            assertFalse(racingDao.getById(archId)!!.isDownloaded)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun markArticlesSeen_andMoveArticleToLater_triggerOnFeedUnseenConsumedBackfill() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_unseen_consumed_triggers").toFile()
        val bgScope = this + SupervisorJob()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount("fb_consume")
            val rwAcc = InMemoryAccountStore.readwiseLegacyRecord()
            val remoteDocs = (1..8).associate { idx ->
                "c_$idx" to testNormalizedDocument(
                    remoteId = "c_$idx",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    htmlContent = "<p>Body $idx</p>",
                )
            }.toMutableMap()
            val feedBackend = FakeFeedBackend(docById = remoteDocs)
            val laterBackend = com.epod.reader.testutil.FakeLaterBackend()
            val rwProvider = FakeBackendRegistry.readwiseOnly(
                FakeFeedBackend(),
                laterBackend,
                com.epod.reader.testutil.FakeBooksBackend(),
            ).providerFor(ProviderType.READWISE)
            val docDao = InMemoryReaderDocumentDao()
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(acc, rwAcc),
                        tabBindings = mapOf(
                            TabSlot.FEED to acc.id,
                            TabSlot.LATER to rwAcc.id,
                        ),
                    ),
                ),
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false)),
                feedBackend = feedBackend,
                laterBackend = laterBackend,
                backendRegistry = FakeBackendRegistry(
                    listOf(
                        feedbinProvider(feedBackend),
                        FakeBackendProvider(
                            descriptor = rwProvider.descriptor,
                            feed = FakeFeedBackend(),
                            later = laterBackend,
                            books = com.epod.reader.testutil.FakeBooksBackend(),
                        ),
                    ),
                ),
                nowMs = { now },
                prefetchScope = bgScope,
                rssCacheConfig = RssOfflineCacheConfig(
                    maxHtmlDocs = 6,
                    htmlLowWater = 5,
                    maxImageDocs = 3,
                    imageLowWater = 2,
                ),
            )
            // Seed 8 unseen docs: 1..5 downloaded (== htmlLowWater 5), 6..8 metadata-only
            val seeded = (1..8).map { idx ->
                val id = buildLocalDocId(acc, "c_$idx")
                val path = if (idx <= 5) {
                    harness.downloadManager.articleHtmlFile(id).apply {
                        parentFile?.mkdirs()
                        writeText("<p>Seed $idx</p>")
                    }.absolutePath
                } else {
                    null
                }
                ReaderDocumentEntity(
                    id = id,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = "c_$idx",
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "C $idx",
                    isSeen = false,
                    isDownloaded = path != null,
                    localContentPath = path,
                    feedPublishedAtMs = now - (100 - idx) * 1_000L,
                    addedAtMs = now - (100 - idx) * 1_000L,
                )
            }
            docDao.upsertAll(seeded)

            // 1. markArticlesSeen drops unseen HTML to 4 (<5) -> triggers onFeedUnseenConsumed -> tops up to 6 (c_6, c_7)!
            harness.syncCoordinator.markArticlesSeen(listOf(buildLocalDocId(acc, "c_1")), flushImmediately = false)
            advanceUntilIdle()
            assertTrue(docDao.getById(buildLocalDocId(acc, "c_6"))!!.isDownloaded)
            assertTrue(docDao.getById(buildLocalDocId(acc, "c_7"))!!.isDownloaded)
            assertFalse(docDao.getById(buildLocalDocId(acc, "c_8"))!!.isDownloaded)

            // 2. Consume 2 more unseen docs via markArticlesSeen + moveArticleToLater so unseen HTML drops below 5 -> tops up c_8!
            harness.syncCoordinator.markArticlesSeen(listOf(buildLocalDocId(acc, "c_2")), flushImmediately = false)
            harness.syncCoordinator.moveArticleToLater(buildLocalDocId(acc, "c_3"))
            advanceUntilIdle()
            assertTrue(docDao.getById(buildLocalDocId(acc, "c_8"))!!.isDownloaded)
        } finally {
            bgScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rssBackfill_invalidatedMidChunk_deletesRejectedUncommittedHtmlFilesFromDisk() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_backfill_rollback_test").toFile()
        val bgScope = this + SupervisorJob()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount("fb_rollback")
            val docId = buildLocalDocId(acc, "rb_1")
            val docDao = InMemoryReaderDocumentDao(
                listOf(
                    ReaderDocumentEntity(
                        id = docId,
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.FEEDBIN.id,
                        accountId = acc.id.value,
                        remoteId = "rb_1",
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Rollback Doc",
                        isSeen = false,
                        isDownloaded = false,
                        feedPublishedAtMs = now - 1_000L,
                        addedAtMs = now - 1_000L,
                    ),
                ),
            )
            val chunkEntered = CompletableDeferred<Unit>()
            val releaseChunk = CompletableDeferred<Unit>()
            val feedBackend = object : FakeFeedBackend(
                capabilities = TEST_READWISE_FEED_CAPS.copy(
                    supportsManualFullTextFetch = true,
                    supportsRemoteProgressSync = false,
                ),
            ) {
                override suspend fun fetchArticlesHtmlByIds(
                    account: AccountRecord,
                    remoteIds: List<String>,
                ): List<NormalizedDocument> {
                    chunkEntered.complete(Unit)
                    releaseChunk.await()
                    return remoteIds.map { rid ->
                        testNormalizedDocument(
                            remoteId = rid,
                            tabSlot = TabSlot.FEED,
                            location = NormalizedArticleLocation.FEED,
                            title = "Rollback Doc",
                            htmlContent = "<p>Orphan candidate body</p>",
                            isFullTextContent = true,
                            publishedAtMs = now - 1_000L,
                            addedAtMs = now - 1_000L,
                        )
                    }
                }
            }
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore.singleAccount(acc, TabSlot.FEED),
                documentDao = docDao,
                preferences = InMemoryAppPreferences(wifiOnlyDownloads = false),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                prefetchScope = bgScope,
                nowMs = { now },
            )

            // Trigger RSS backfill; while fetchArticlesByIds is suspended, bump feedBackfillGeneration mid-chunk
            harness.syncCoordinator.onWifiReconnected()
            runCurrent()
            chunkEntered.await()
            harness.syncCoordinator.bumpFeedBackfillGenerationForTest()
            releaseChunk.complete(Unit)
            advanceUntilIdle()

            // Rejected uncommitted HTML file must be rolled back (deleted from disk) and DB row stays undownloaded
            assertFalse("Expected uncommitted HTML file to be deleted on rollback", harness.downloadManager.articleHtmlFile(docId).exists())
            assertFalse(docDao.getById(docId)!!.isDownloaded)
        } finally {
            bgScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
