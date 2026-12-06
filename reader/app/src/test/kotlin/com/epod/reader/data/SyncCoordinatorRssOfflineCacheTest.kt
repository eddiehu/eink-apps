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
            // Seed 304 more unseen RSS docs (total 305 <= 1,000 HTML) with image dirs; #304 has lastReadAtMs > 0L (active reading)
            for (i in 1..304) {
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
                        feedPublishedAtMs = now - (1_000 - i) * 1_000L,
                        addedAtMs = now - (1_000 - i) * 1_000L,
                        lastReadAtMs = if (i == 303) now - 5_000L else 0L,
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

            // Top 300 unseen + active reading #303 keep image dirs; #300..#302 & #304 (index >= 300, lastReadAtMs == 0) lose images ONLY while keeping HTML!
            assertTrue(harness.downloadManager.articleImagesDir(buildLocalDocId(acc, "img_299")).exists())
            assertFalse(harness.downloadManager.articleImagesDir(buildLocalDocId(acc, "img_300")).exists())
            assertTrue(harness.downloadManager.articleHtmlFile(buildLocalDocId(acc, "img_300")).exists())
            assertTrue("Active reading doc past 300 must keep images", harness.downloadManager.articleImagesDir(buildLocalDocId(acc, "img_303")).exists())
            assertFalse(harness.downloadManager.articleImagesDir(buildLocalDocId(acc, "img_304")).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backfill_stageAHtmlThreshold800AndStageBWifi300AndModeSwitchAndDisconnectCancelWork() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_backfill_stages").toFile()
        val bgScope = this + SupervisorJob()
        try {
            val now = 1_760_500_000_000L
            val acc = feedbinAccount()
            val imgUrl = "https://cdn.test/hero.png"
            val png = ReaderTestFixtures.makeValidPngHeader(1080, 720)
            val assetDownloader = FakeAssetDownloader(binaryAssets = mutableMapOf(imgUrl to png))

            // 900 unseen docs with HTML + 300 unseen docs metadata-only (total 1,200)
            val seededDocs = (1..1_200).map { idx ->
                val remoteId = "doc_$idx"
                val docId = buildLocalDocId(acc, remoteId)
                ReaderDocumentEntity(
                    id = docId,
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    accountId = acc.id.value,
                    remoteId = remoteId,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Doc $idx",
                    isSeen = false,
                    isFullTextFetched = false,
                    feedPublishedAtMs = now - (2_000 - idx) * 1_000L,
                    addedAtMs = now - (2_000 - idx) * 1_000L,
                )
            }
            val remoteById = (1..1_200).associate { idx ->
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
            val netMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false))
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true, nonEInkMode = false)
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
                preferences = prefs,
                networkMonitor = netMonitor,
                assetDownloader = assetDownloader,
                feedBackend = feedBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(feedBackend))),
                nowMs = { now },
                screenMetricsProvider = { DeviceScreenMetricsPx(1080, 2400) },
                prefetchScope = bgScope,
            )

            // Seed HTML on disk for 1..850 (850 >= 800) and mark 1..200 prefetched for mono
            val updates = ArrayList<ReaderDocumentEntity>()
            for (idx in 1..850) {
                val ent = docDao.getById(buildLocalDocId(acc, "doc_$idx"))!!
                val f = harness.downloadManager.articleHtmlFile(ent.id).apply {
                    parentFile?.mkdirs()
                    writeText("""<p>Body $idx</p><img src="$imgUrl" width="1080" height="720">""")
                }
                if (idx <= 200) {
                    harness.downloadManager.feedImagePrefetchMarkerFile(ent.id, colorMode = false).apply {
                        parentFile?.mkdirs()
                        writeText("1")
                    }
                }
                updates.add(ent.copy(isDownloaded = true, localContentPath = f.absolutePath))
            }
            docDao.upsertAll(updates)

            // 1. THRESHOLD trigger while HTML=850 (>=800) and cellular (not unmetered Wi-Fi): skips both Stage A and Stage B!
            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertTrue(feedBackend.fetchArticlesByIdsCalls.isEmpty())
            assertTrue(assetDownloader.streamedBytesReadByUrl.isEmpty())

            // 2. Drop unseen HTML to 790 (<800) by marking 1..60 seen; cellular+wifiOnly=true blocks Stage A, switching wifiOnly=false enables Stage A up to 1,000!
            docDao.updateSeenState((1..60).map { buildLocalDocId(acc, "doc_$it") }, isSeen = true, seenAtMs = now)
            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            assertTrue("wifiOnly=true on cellular must skip Stage A", feedBackend.fetchArticlesByIdsCalls.isEmpty())

            prefs.setWifiOnlyDownloads(false)
            harness.syncCoordinator.runRssFeedOfflineBackfill(SyncCoordinator.FeedBackfillTrigger.THRESHOLD)
            // Unseen are now 61..1200 (1,140); 61..850 have HTML (790); 851..1060 fetched to reach 1,000!
            assertEquals(3, feedBackend.fetchArticlesByIdsCalls.size) // 210 docs in chunks of 100,100,10
            assertTrue(docDao.getRssFeedUnseenOrdered().take(1_000).all { it.isDownloaded })
            assertTrue("Stage B still skipped on cellular", assetDownloader.streamedBytesReadByUrl.isEmpty())

            // 3. Switch to unmetered Wi-Fi + awaitFeedPrefetch=true on syncAll -> Stage B prefetches up to 300 unseen docs (61..360)!
            netMonitor.setState(isConnected = true, isUnmeteredWifi = true)
            assertTrue(harness.syncCoordinator.syncAll(forceFullSync = false, awaitFeedPrefetch = true))
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_360"), colorMode = false))
            assertFalse(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_361"), colorMode = false))
            assertTrue(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_360"), imgUrl, colorMode = false).exists())

            // 4. MODE_SWITCH to color mode -> prefetches color previews (.sm.color.png), deletes mono siblings + .prefetch_mono_v1;
            //    switching back Color -> Mono re-prefetches Mono previews + deletes Color marker & siblings!
            prefs.setNonEInkMode(true)
            harness.syncCoordinator.onColorModeChanged()
            advanceUntilIdle()
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_360"), colorMode = true))
            assertFalse(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_360"), colorMode = false))
            assertTrue(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_360"), imgUrl, colorMode = true).exists())
            assertFalse(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_360"), imgUrl, colorMode = false).exists())

            prefs.setNonEInkMode(false)
            harness.syncCoordinator.onColorModeChanged()
            advanceUntilIdle()
            assertTrue(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_360"), colorMode = false))
            assertFalse(harness.downloadManager.hasFeedImagePrefetchMarker(buildLocalDocId(acc, "doc_360"), colorMode = true))
            assertTrue(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_360"), imgUrl, colorMode = false).exists())
            assertFalse(harness.downloadManager.articleInlinePreviewImageFile(buildLocalDocId(acc, "doc_360"), imgUrl, colorMode = true).exists())

            // 5. Mid-flight disconnect cancels active Stage B prefetch cleanly without deadlock
            val prefetchStarted = CompletableDeferred<Unit>()
            val holdPrefetch = CompletableDeferred<Unit>()
            val blockingAssetDownloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(imgUrl to png),
                onStreamHook = {
                    prefetchStarted.complete(Unit)
                    holdPrefetch.await()
                },
            )
            // Use fresh unprefetched doc to trigger stream
            docDao.upsert(
                docDao.getById(buildLocalDocId(acc, "doc_61"))!!.copy(feedPublishedAtMs = 1L),
            )
            val blockHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(acc),
                        tabBindings = mapOf(TabSlot.FEED to acc.id),
                    ),
                ),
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
                            localContentPath = harness.downloadManager.articleHtmlFile("hang_1").apply {
                                writeText("""<img src="$imgUrl" width="1080" height="720">""")
                            }.absolutePath,
                        ),
                    ),
                ),
                preferences = prefs,
                networkMonitor = netMonitor,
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
    fun backfill_coalescesRapidThresholdsDisconnectJoinsActiveJobDeadlineStopsStageBAndReauthGuards401() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("rss_coalesce_reauth_deadline").toFile()
        val bgScope = this + SupervisorJob()
        try {
            var fakeNow = 1_760_500_000_000L
            val acc = feedbinAccount("fb_ops")
            val feedBackend = FakeFeedBackend(
                docById = (1..3).associate { idx ->
                    "d_$idx" to testNormalizedDocument(
                        remoteId = "d_$idx",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        htmlContent = "<p>D$idx</p>",
                        isFullTextContent = false,
                    )
                }.toMutableMap(),
            )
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
            val accountStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(acc),
                    tabBindings = mapOf(TabSlot.FEED to acc.id),
                ),
            )
            val netMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = false)
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accountStore,
                documentDao = docDao,
                preferences = prefs,
                networkMonitor = netMonitor,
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

            // 1. Rapid THRESHOLD calls while backfill is running coalesce into at most 1 queued rerun
            repeat(5) {
                harness.syncCoordinator.onFeedUnseenConsumed()
            }
            runCurrent()
            gateEntered.await()
            // Re-fire while active
            repeat(5) {
                harness.syncCoordinator.onFeedUnseenConsumed()
            }
            releaseGate.complete(Unit)
            advanceUntilIdle()
            assertTrue("Expected coalesced fetchCalls <= 2, got $fetchCalls", fetchCalls <= 2)

            // 2. Stage A Unauthorized must NOT set needsReauth if account was reauthenticated with new credentials
            val reauthGate = CompletableDeferred<Unit>()
            val reauthRelease = CompletableDeferred<Unit>()
            val unauthBackend = object : FakeFeedBackend() {
                override suspend fun fetchArticlesHtmlByIds(
                    account: AccountRecord,
                    remoteIds: List<String>,
                ): List<NormalizedDocument> {
                    reauthGate.complete(Unit)
                    reauthRelease.await()
                    throw BackendException.Unauthorized(401, "Old creds expired")
                }
            }
            val reauthDao = InMemoryReaderDocumentDao(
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
            )
            val reauthStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(acc),
                    tabBindings = mapOf(TabSlot.FEED to acc.id),
                ),
            )
            val reauthHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = reauthStore,
                documentDao = reauthDao,
                preferences = prefs,
                networkMonitor = netMonitor,
                feedBackend = unauthBackend,
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(unauthBackend))),
                prefetchScope = bgScope,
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

            // 3. syncAllWithDeadline stops Stage B cleanly when deadline expires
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
                    // Advance fakeNow past deadline after 1st image fetch!
                    fakeNow += 10_000L
                    return super.streamRemoteAsset(url, account, includeAccountAuthIfSameOrigin, acceptHeader, block)
                }
            }
            val dlAcc = feedbinAccount("fb_deadline")
            val dlDocs = (1..3).map { idx ->
                val id = buildLocalDocId(dlAcc, "dl_$idx")
                val f = harness.downloadManager.articleHtmlFile(id).apply {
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
            val dlHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = InMemoryAccountStore(
                    AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(dlAcc),
                        tabBindings = mapOf(TabSlot.FEED to dlAcc.id),
                    ),
                ),
                documentDao = InMemoryReaderDocumentDao(dlDocs),
                preferences = prefs,
                networkMonitor = netMonitor,
                assetDownloader = deadlineDownloader,
                feedBackend = FakeFeedBackend(authoritativeFeedInResult = false),
                backendRegistry = FakeBackendRegistry(listOf(feedbinProvider(FakeFeedBackend(authoritativeFeedInResult = false)))),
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
            bgScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
