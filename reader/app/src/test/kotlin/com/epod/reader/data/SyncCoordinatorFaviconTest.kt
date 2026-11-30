package com.epod.reader.data

import com.epod.eink.storage.SafeKey
import com.epod.eink.system.NetworkState
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.NormalizedArticleLocation
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.backends.model.buildLocalDocId
import com.epod.reader.testutil.DEFAULT_TEST_NOW_MS
import com.epod.reader.testutil.FakeAssetDownloader
import com.epod.reader.testutil.FakeBackendProvider
import com.epod.reader.testutil.FakeBackendRegistry
import com.epod.reader.testutil.FakeBooksBackend
import com.epod.reader.testutil.FakeFeedBackend
import com.epod.reader.testutil.FakeLaterBackend
import com.epod.reader.testutil.FakeNetworkMonitor
import com.epod.reader.testutil.InMemoryAccountStore
import com.epod.reader.testutil.InMemoryAppPreferences
import com.epod.reader.testutil.InMemoryReaderDocumentDao
import com.epod.reader.testutil.ReaderTestFixtures
import com.epod.reader.testutil.TEST_READWISE_FEED_CAPS
import com.epod.reader.testutil.TestSyncHarness
import com.epod.reader.testutil.testGReaderAccount
import com.epod.reader.testutil.testNormalizedDocument
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorFaviconTest {

    private fun makeDistinctPng(seed: Int): ByteArray =
        ReaderTestFixtures.makeValidPngHeader(32, 32) + byteArrayOf(
            (seed ushr 24).toByte(),
            (seed ushr 16).toByte(),
            (seed ushr 8).toByte(),
            seed.toByte(),
        )

    @Test
    fun syncTab_prefetchesUpTo40UniqueSpecsInHomeOrderOnMeteredCellularEvenWithWifiOnlyEnabled() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_fav_prefetch").toFile()
        val testBgScope = CoroutineScope(ioDispatcher + SupervisorJob())
        try {
            val assets = HashMap<String, ByteArray>()
            assets["https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"] = makeDistinctPng(9999)
            val feedDocs = ArrayList<ReaderDocumentEntity>()
            val feedNormalized = ArrayList<com.epod.reader.backends.model.NormalizedDocument>()

            // 45 unique feeds: unread (low timestamp first) + seen (high timestamp first).
            // Unread items 0..39 should be prefetched before seen items; items 40..44 exceed maxCount=40!
            for (i in 0 until 45) {
                val host = "site$i.example.com"
                val iconUrl = "https://$host/icon.png"
                assets[iconUrl] = makeDistinctPng(i + 1)
                val isSeen = i >= 35
                val pubMs = if (isSeen) {
                    DEFAULT_TEST_NOW_MS - 1_000L - (i - 35) * 100L // i=35 highest pubMs among seen
                } else {
                    DEFAULT_TEST_NOW_MS - 10_000_000L + i * 100L // i=0..34 ascending within 30d window
                }
                feedNormalized.add(
                    testNormalizedDocument(
                        remoteId = "f_$i",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        isSeen = isSeen,
                        publishedAtMs = pubMs,
                        sourceUrl = "https://$host/post/$i",
                        sourceIconUrl = iconUrl,
                    ),
                )
            }
            // Add duplicate stableBatchKey from same feed -> should not consume a second slot in the 40 cap!
            feedNormalized.add(
                testNormalizedDocument(
                    remoteId = "f_dup_0",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    isSeen = false,
                    publishedAtMs = DEFAULT_TEST_NOW_MS - 10_000_000L + 50L,
                    sourceUrl = "https://site0.example.com/post/dup",
                    sourceIconUrl = "https://site0.example.com/icon.png",
                ),
            )

            val requestedUrls = Collections.synchronizedList(ArrayList<String>())
            val baseDownloader = FakeAssetDownloader(binaryAssets = assets)
            val trackingDownloader = object : AssetDownloader by baseDownloader {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    requestedUrls.add(url)
                    return baseDownloader.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
                }
            }

            val prefs = InMemoryAppPreferences(wifiOnlyDownloads = true)
            val net = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = false)) // metered cellular!
            val accStore = InMemoryAccountStore.readwiseLegacy()
            val favDir = File(tempDir, "files/favicons").apply { mkdirs() }
            val favRepo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = trackingDownloader,
                accountStore = accStore,
                appPreferences = prefs,
                networkMonitor = net,
                scope = testBgScope,
                ioDispatcher = ioDispatcher,
                nowMs = { DEFAULT_TEST_NOW_MS },
            )

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accStore,
                preferences = prefs,
                networkMonitor = net,
                assetDownloader = baseDownloader,
                feedBackend = FakeFeedBackend(feedDocs = feedNormalized),
                nowMs = { DEFAULT_TEST_NOW_MS },
                orphanCleanupScope = testBgScope,
                faviconCacheRepository = favRepo,
                prefetchScope = testBgScope,
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED))
            advanceUntilIdle()

            // Exactly 40 unique specs prefetched even on metered cellular with wifiOnlyDownloads = true
            assertEquals(40, requestedUrls.size)
            for (i in 0 until 40) {
                val url = "https://site$i.example.com/icon.png"
                assertTrue("Expected $url to be cached", SafeKey.resolveChildFile(favDir, "url:$url", ".mono.png").exists())
            }
            for (i in 40 until 45) {
                val url = "https://site$i.example.com/icon.png"
                assertFalse("Expected $url beyond 40 cap to remain uncached", SafeKey.resolveChildFile(favDir, "url:$url", ".mono.png").exists())
            }
            // StorageStats reflects faviconBytes
            val stats = harness.downloadManager.computeStorageStats()
            assertTrue(stats.faviconBytes > 0L)
        } finally {
            testBgScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun feedSyncClearsGReaderAuthCooldowns_andDisconnectPrunesSharedVsFeedOnlyFavicons() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_fav_greader").toFile()
        try {
            val greaderAcc = testGReaderAccount(id = "gr_1")
            val readwiseAcc = InMemoryAccountStore.readwiseLegacyRecord()
            val accStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(greaderAcc, readwiseAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to greaderAcc.id,
                        TabSlot.LATER to readwiseAcc.id,
                    ),
                ),
            )

            val greaderIcon = "https://rss.example.com/i/sub.png"
            val sharedHostUrl = "https://shared-blog.com/post1"
            val globeUrl = "https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"
            val sharedGoogleUrl = "https://www.google.com/s2/favicons?domain=shared-blog.com&sz=64"
            val feedOnlyGoogleUrl = "https://www.google.com/s2/favicons?domain=feedonly.com&sz=64"

            val downloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    globeUrl to makeDistinctPng(1),
                    sharedGoogleUrl to makeDistinctPng(2),
                    feedOnlyGoogleUrl to makeDistinctPng(3),
                    greaderIcon to makeDistinctPng(4),
                ),
            )
            // First fail GReader icon with 401 so it enters 60s transient cooldown
            downloader.failDownloadStatusByUrl[greaderIcon] = 401

            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val favDir = File(tempDir, "files/favicons").apply { mkdirs() }
            val favRepo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = accStore,
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
            )

            val feedBackend = FakeFeedBackend(
                feedDocs = listOf(
                    testNormalizedDocument(
                        remoteId = "gf_1",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        sourceUrl = "https://feedonly.com/1",
                        sourceIconUrl = greaderIcon,
                    ),
                    testNormalizedDocument(
                        remoteId = "gf_shared",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        sourceUrl = sharedHostUrl,
                    ),
                ),
            )
            val laterBackend = FakeLaterBackend(
                laterDocs = listOf(
                    testNormalizedDocument(
                        remoteId = "lat_shared",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        sourceUrl = "https://shared-blog.com/later-story",
                    ),
                ),
            )
            val booksBackend = FakeBooksBackend()
            val readwiseDesc = FakeBackendRegistry.readwiseOnly(feedBackend, laterBackend, booksBackend)
                .providerFor(ProviderType.READWISE)
            val registry = FakeBackendRegistry(
                listOf(
                    FakeBackendProvider(
                        descriptor = BackendDescriptor(
                            provider = ProviderType.GREADER,
                            displayName = ProviderType.GREADER.displayName,
                            supportedTabs = ProviderType.GREADER.supportedTabs,
                            authSpec = readwiseDesc.descriptor.authSpec,
                            capabilitiesByTab = mapOf(TabSlot.FEED to TEST_READWISE_FEED_CAPS),
                        ),
                        feed = feedBackend,
                    ),
                    readwiseDesc,
                ),
            )

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accStore,
                preferences = prefs,
                networkMonitor = net,
                assetDownloader = downloader,
                feedBackend = feedBackend,
                laterBackend = laterBackend,
                booksBackend = booksBackend,
                backendRegistry = registry,
                orphanCleanupScope = backgroundScope,
                faviconCacheRepository = favRepo,
                prefetchScope = null, // inline for deterministic post-sync check
            )

            // Sync LATER so shared-blog.com Google icon is cached
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER))
            assertTrue(SafeKey.resolveChildFile(favDir, "gfav:shared-blog.com", ".mono.png").exists())

            // Trigger GReader 401 cooldown manually before FEED sync
            val grDocPre = ReaderDocumentEntity(
                id = buildLocalDocId(greaderAcc, "gf_1"),
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.GREADER.id,
                accountId = greaderAcc.id.value,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Pre",
                sourceUrl = "https://feedonly.com/1",
                sourceIconUrl = greaderIcon,
            )
            // Falls back to feedonly.com Google icon while greaderIcon enters 60s 401 cooldown
            favRepo.getOrLoadFavicon(grDocPre)
            assertTrue(SafeKey.resolveChildFile(favDir, "gfav:feedonly.com", ".mono.png").exists())

            // Fix remote GReader icon; FEED sync clears GReader 401 cooldown and prefetches greaderIcon!
            downloader.failDownloadStatusByUrl.remove(greaderIcon)
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED))
            assertTrue(SafeKey.resolveChildFile(favDir, "greader:gr_1:$greaderIcon", ".mono.png").exists())

            // Disconnect FEED: prunes FEED-only greader & feedonly icons, PRESERVES shared-blog.com referenced by LATER!
            harness.syncCoordinator.disconnectTab(TabSlot.FEED)
            assertFalse(SafeKey.resolveChildFile(favDir, "greader:gr_1:$greaderIcon", ".mono.png").exists())
            assertFalse(SafeKey.resolveChildFile(favDir, "gfav:feedonly.com", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "gfav:shared-blog.com", ".mono.png").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun clearUnpinnedCache_purgeRemoteDeleted_andEnsureIntegrityEpochPreservation() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_fav_prune").toFile()
        val gatedBgScope = CoroutineScope(ioDispatcher + SupervisorJob())
        try {
            val accStore = InMemoryAccountStore.readwiseLegacy()
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val globeUrl = "https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"
            val feedUrl = "https://feed.example.com/i.png"
            val laterUrl = "https://later.example.com/i.png"
            val archUrl = "https://arch.example.com/i.png"
            val brokenUrl = "https://broken.example.com/404.png"

            val downloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(
                    globeUrl to makeDistinctPng(10),
                    feedUrl to makeDistinctPng(11),
                    laterUrl to makeDistinctPng(12),
                    archUrl to makeDistinctPng(13),
                ),
            )
            val favDir = File(tempDir, "files/favicons").apply { mkdirs() }
            val favRepo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = accStore,
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
                nowMs = { DEFAULT_TEST_NOW_MS },
            )

            val feedDoc = ReaderDocumentEntity(
                id = "feed_1",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Feed",
                sourceIconUrl = feedUrl,
            )
            val laterDoc = ReaderDocumentEntity(
                id = "later_1",
                tabSlot = TabSlot.LATER.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Later",
                sourceIconUrl = laterUrl,
            )
            val archDoc = ReaderDocumentEntity(
                id = "arch_1",
                tabSlot = TabSlot.LATER.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Arch",
                sourceIconUrl = archUrl,
            )
            val brokenDoc = ReaderDocumentEntity(
                id = "broken_1",
                tabSlot = TabSlot.LATER.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Broken",
                sourceIconUrl = brokenUrl,
                sourceUrl = null,
            )

            val laterBackend = FakeLaterBackend()
            val docDao = InMemoryReaderDocumentDao(listOf(feedDoc, laterDoc, archDoc, brokenDoc))
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accStore,
                documentDao = docDao,
                preferences = prefs,
                networkMonitor = net,
                assetDownloader = downloader,
                laterBackend = laterBackend,
                orphanCleanupScope = backgroundScope,
                faviconCacheRepository = favRepo,
            )

            favRepo.getOrLoadFavicon(feedDoc)
            favRepo.getOrLoadFavicon(laterDoc)
            favRepo.getOrLoadFavicon(archDoc)
            favRepo.getOrLoadFavicon(brokenDoc)

            assertTrue(SafeKey.resolveChildFile(favDir, "url:$feedUrl", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$laterUrl", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$archUrl", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$brokenUrl", ".fail").exists())

            // clearUnpinnedCache clears .fail markers and FEED/ARCHIVE icons while keeping pinned LATER icons!
            harness.syncCoordinator.clearUnpinnedCache()
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$brokenUrl", ".fail").exists())
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$feedUrl", ".mono.png").exists())
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$archUrl", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$laterUrl", ".mono.png").exists())

            // purgeRemoteDeletedDocument (triggered via BackendException.Deleted in downloadDocumentNow) prunes orphaned LATER favicon
            laterBackend.deletedRemoteIds.add(laterDoc.remoteId)
            val deleteResult = runCatching { harness.syncCoordinator.downloadDocumentNow(laterDoc.id) }
            assertTrue(deleteResult.exceptionOrNull() is com.epod.reader.backends.model.BackendException.Deleted)
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$laterUrl", ".mono.png").exists())

            // ensureIntegrity() async dispatchOrphanFileCleanup preserves concurrent favicon writes via preserveEpochAfter
            val orphanDoc = feedDoc.copy(id = "orphan_acc_doc", accountId = "missing_acc")
            docDao.upsert(orphanDoc)
            val concurrentUrl = "https://concurrent.example.com/i.png"
            downloader.binaryAssets[concurrentUrl] = makeDistinctPng(55)
            val concurrentDoc = laterDoc.copy(id = "concurrent_doc", sourceIconUrl = concurrentUrl)

            // Gate documentDao.getAll() inside dispatchOrphanFileCleanup so snapshotEpoch is captured
            // BEFORE concurrentDoc writes to faviconsDir, while remainingDocs still omits concurrentDoc!
            val getAllEntered = CompletableDeferred<Unit>()
            val allowGetAllReturn = CompletableDeferred<Unit>()
            val gatedDao = object : InMemoryReaderDocumentDao(
                listOf(orphanDoc, feedDoc),
            ) {
                override suspend fun getAll(): List<ReaderDocumentEntity> {
                    if (!getAllEntered.isCompleted) {
                        getAllEntered.complete(Unit)
                        allowGetAllReturn.await()
                    }
                    return emptyList()
                }
            }
            val gatedHarness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accStore,
                documentDao = gatedDao,
                preferences = prefs,
                networkMonitor = net,
                assetDownloader = downloader,
                orphanCleanupScope = gatedBgScope,
                faviconCacheRepository = favRepo,
            )

            // Populate feed icon so cleanup has an orphan to delete
            favRepo.getOrLoadFavicon(feedDoc)
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$feedUrl", ".mono.png").exists())

            assertTrue(gatedHarness.syncCoordinator.ensureIntegrity())
            runCurrent()
            getAllEntered.await()

            // Concurrent write occurs AFTER snapshotEpoch was captured and BEFORE getAll returns!
            favRepo.getOrLoadFavicon(concurrentDoc)
            allowGetAllReturn.complete(Unit)
            advanceUntilIdle()

            assertFalse(SafeKey.resolveChildFile(favDir, "url:$feedUrl", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$concurrentUrl", ".mono.png").exists())

            // clearAllLocalFiles wipes favicons completely
            gatedHarness.downloadManager.clearAllLocalFiles()
            assertEquals(0L, favRepo.totalDiskBytes())
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$concurrentUrl", ".mono.png").exists())
        } finally {
            gatedBgScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ensureIntegrity_legacyResidualWipeClearsAllFaviconsSynchronously() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_fav_legacy").toFile()
        try {
            val accStore = InMemoryAccountStore(
                AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    pendingLegacyResidualWipe = true,
                    accounts = emptyList(),
                    tabBindings = TabSlot.entries.associateWith { null },
                ),
            )
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val legacyUrl = "https://legacy.example.com/i.png"
            val downloader = FakeAssetDownloader(
                binaryAssets = mutableMapOf(legacyUrl to makeDistinctPng(91)),
            )
            val favDir = File(tempDir, "files/favicons").apply { mkdirs() }
            val favRepo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = downloader,
                accountStore = accStore,
                appPreferences = prefs,
                networkMonitor = net,
                scope = backgroundScope,
                ioDispatcher = ioDispatcher,
            )
            val legacyDoc = ReaderDocumentEntity(
                id = "legacy_1",
                tabSlot = TabSlot.FEED.name,
                accountId = SyncCoordinator.LEGACY_READWISE_ACCOUNT_ID,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Legacy",
                sourceIconUrl = legacyUrl,
            )
            favRepo.getOrLoadFavicon(legacyDoc)
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$legacyUrl", ".mono.png").exists())

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accStore,
                documentDao = InMemoryReaderDocumentDao(listOf(legacyDoc)),
                preferences = prefs,
                networkMonitor = net,
                assetDownloader = downloader,
                orphanCleanupScope = backgroundScope,
                faviconCacheRepository = favRepo,
            )

            assertFalse(harness.syncCoordinator.ensureIntegrity())
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$legacyUrl", ".mono.png").exists())
            assertEquals(0L, favRepo.totalDiskBytes())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun laterSync_prefetchesLaterBeforeArchiveInSortOrderAndDisconnectCancelsActivePrefetchJob() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_fav_later_cancel").toFile()
        val laterBgScope = CoroutineScope(ioDispatcher + SupervisorJob())
        try {
            val accStore = InMemoryAccountStore.readwiseLegacy()
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val laterUrls = (0 until 4).map { idx -> "https://later-$idx.example.com/i.png" }
            val archUrl = "https://arch-second.example.com/i.png"
            val allWorkersBusy = CompletableDeferred<Unit>()
            val fetchGate = CompletableDeferred<Unit>()
            val requestedUrls = Collections.synchronizedList(ArrayList<String>())

            val assets = mutableMapOf(archUrl to makeDistinctPng(32)).apply {
                laterUrls.forEachIndexed { idx, u -> put(u, makeDistinctPng(31 + idx)) }
            }
            val baseDownloader = FakeAssetDownloader(binaryAssets = assets)
            val gatingDownloader = object : AssetDownloader by baseDownloader {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    requestedUrls.add(url)
                    if (url in laterUrls) {
                        if (requestedUrls.size == laterUrls.size) {
                            allWorkersBusy.complete(Unit)
                        }
                        fetchGate.await()
                    }
                    return baseDownloader.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
                }
            }

            val favDir = File(tempDir, "files/favicons").apply { mkdirs() }
            val favRepo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = gatingDownloader,
                accountStore = accStore,
                appPreferences = prefs,
                networkMonitor = net,
                scope = laterBgScope,
                ioDispatcher = ioDispatcher,
            )

            val laterBackend = FakeLaterBackend(
                laterDocs = laterUrls.mapIndexed { idx, url ->
                    testNormalizedDocument(
                        remoteId = "lat_$idx",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.LATER,
                        addedAtMs = 100L + idx,
                        sourceIconUrl = url,
                    )
                },
                archiveDocs = listOf(
                    testNormalizedDocument(
                        remoteId = "arc_1",
                        tabSlot = TabSlot.LATER,
                        location = NormalizedArticleLocation.ARCHIVE,
                        addedAtMs = 999_999L,
                        sourceIconUrl = archUrl,
                    ),
                ),
            )

            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accStore,
                preferences = prefs,
                networkMonitor = net,
                assetDownloader = baseDownloader,
                laterBackend = laterBackend,
                orphanCleanupScope = laterBgScope,
                faviconCacheRepository = favRepo,
                prefetchScope = laterBgScope,
            )

            // Sync returns immediately (non-blocking prefetch on prefetchScope)
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.LATER))
            runCurrent()
            allWorkersBusy.await()
            assertEquals(laterUrls.toSet(), requestedUrls.toSet())
            assertFalse(archUrl in requestedUrls)

            // Disconnect cancels active prefetch job cleanly before Archive item ever starts
            harness.syncCoordinator.disconnectTab(TabSlot.LATER)
            fetchGate.complete(Unit)
            advanceUntilIdle()
            assertFalse(archUrl in requestedUrls)
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$archUrl", ".mono.png").exists())
        } finally {
            laterBgScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncTab_cancelsPriorPrefetchJobPrunesRemovedDocSynchronouslyAndPreservesQuotaAndTier2Dedup() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val tempDir = Files.createTempDirectory("sync_fav_audit11").toFile()
        val bgScope = CoroutineScope(ioDispatcher + SupervisorJob())
        try {
            val accStore = InMemoryAccountStore.readwiseLegacy()
            val prefs = InMemoryAppPreferences()
            val net = FakeNetworkMonitor()
            val globeUrl = "https://www.google.com/s2/favicons?domain=nxdomain.invalid&sz=64"

            // 1. Back-to-back syncTab cancels prior activeFaviconPrefetchJobs
            val firstBatchBlockedUrls = (0 until 4).map { "https://first-blocked-$it.com/i.png" }
            val firstBatchUnstartedUrl = "https://first-unstarted.com/i.png"
            val secondBatchUrl = "https://second-sync.com/i.png"
            val allFirstBusy = CompletableDeferred<Unit>()
            val releaseFirstGate = CompletableDeferred<Unit>()
            val requestedUrls = Collections.synchronizedList(ArrayList<String>())

            val assets = mutableMapOf(
                globeUrl to makeDistinctPng(1),
                firstBatchUnstartedUrl to makeDistinctPng(2),
                secondBatchUrl to makeDistinctPng(3),
            ).apply {
                firstBatchBlockedUrls.forEachIndexed { idx, u -> put(u, makeDistinctPng(10 + idx)) }
            }
            val baseDownloader = FakeAssetDownloader(binaryAssets = assets)
            val gatingDownloader = object : AssetDownloader by baseDownloader {
                override suspend fun fetchRawBytes(
                    url: String,
                    maxBytes: Int,
                    account: AccountRecord?,
                    includeAccountAuthIfSameOrigin: Boolean,
                ): ByteArray {
                    requestedUrls.add(url)
                    if (url in firstBatchBlockedUrls) {
                        if (firstBatchBlockedUrls.all { it in requestedUrls }) {
                            allFirstBusy.complete(Unit)
                        }
                        releaseFirstGate.await()
                    }
                    return baseDownloader.fetchRawBytes(url, maxBytes, account, includeAccountAuthIfSameOrigin)
                }
            }

            val favDir = File(tempDir, "files/favicons").apply { mkdirs() }
            val favRepo = FaviconCacheRepository(
                faviconsDir = favDir,
                assetDownloader = gatingDownloader,
                accountStore = accStore,
                appPreferences = prefs,
                networkMonitor = net,
                scope = bgScope,
                ioDispatcher = ioDispatcher,
                nowMs = { DEFAULT_TEST_NOW_MS },
            )

            val feedBackend = FakeFeedBackend(
                authoritativeFeedInResult = true,
                feedDocs = firstBatchBlockedUrls.mapIndexed { idx, url ->
                    testNormalizedDocument(
                        remoteId = "b1_$idx",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        publishedAtMs = DEFAULT_TEST_NOW_MS - 10_000L + idx * 10L,
                        sourceIconUrl = url,
                    )
                } + testNormalizedDocument(
                    remoteId = "b1_tail",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    publishedAtMs = DEFAULT_TEST_NOW_MS - 5_000L,
                    sourceIconUrl = firstBatchUnstartedUrl,
                ),
            )
            val harness = TestSyncHarness(
                tempDir = tempDir,
                ioDispatcher = ioDispatcher,
                accountStore = accStore,
                preferences = prefs,
                networkMonitor = net,
                assetDownloader = baseDownloader,
                feedBackend = feedBackend,
                nowMs = { DEFAULT_TEST_NOW_MS },
                orphanCleanupScope = bgScope,
                faviconCacheRepository = favRepo,
                prefetchScope = bgScope,
            )

            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED))
            runCurrent()
            allFirstBusy.await()
            assertFalse(firstBatchUnstartedUrl in requestedUrls)

            // Second syncTab cancels the prior FEED prefetch job before b1_tail ever starts
            feedBackend.feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = "b2_0",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    publishedAtMs = DEFAULT_TEST_NOW_MS - 1_000L,
                    sourceIconUrl = secondBatchUrl,
                ),
            )
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED))
            releaseFirstGate.complete(Unit)
            advanceUntilIdle()

            assertFalse(firstBatchUnstartedUrl in requestedUrls)
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$firstBatchUnstartedUrl", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$secondBatchUrl", ".mono.png").exists())

            // 2. Subsequent syncTab removing a doc synchronously prunes its orphaned favicon
            val removeUrl = "https://to-remove.com/i.png"
            val keepUrl = "https://to-keep.com/i.png"
            baseDownloader.binaryAssets[removeUrl] = makeDistinctPng(20)
            baseDownloader.binaryAssets[keepUrl] = makeDistinctPng(21)

            val docKeep = testNormalizedDocument(
                remoteId = "keep_1",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                publishedAtMs = DEFAULT_TEST_NOW_MS - 900L,
                sourceIconUrl = keepUrl,
            )
            val docRemove = testNormalizedDocument(
                remoteId = "rem_1",
                tabSlot = TabSlot.FEED,
                location = NormalizedArticleLocation.FEED,
                publishedAtMs = DEFAULT_TEST_NOW_MS - 800L,
                sourceIconUrl = removeUrl,
            )
            feedBackend.feedDocs = listOf(docKeep, docRemove)
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED))
            advanceUntilIdle()
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$removeUrl", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$keepUrl", ".mono.png").exists())

            // Removing docRemove in next syncTab prunes its favicon synchronously inside syncTab
            feedBackend.feedDocs = listOf(docKeep)
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED))
            assertFalse(SafeKey.resolveChildFile(favDir, "url:$removeUrl", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "url:$keepUrl", ".mono.png").exists())
            advanceUntilIdle()

            // 3. shouldPrefetchSpec skips already-cached disk icons without consuming the 40-item prefetch quota,
            //    and distinct tier2 hosts sharing a failed tier1 URL both get prefetched via stableBatchKey dedup!
            val preCachedCount = 5
            val quotaDocs = ArrayList<com.epod.reader.backends.model.NormalizedDocument>(45)
            for (i in 0 until 45) {
                val url = "https://quota-$i.com/i.png"
                baseDownloader.binaryAssets[url] = makeDistinctPng(100 + i)
                if (i < preCachedCount) {
                    favRepo.getOrLoadFavicon(
                        ReaderDocumentEntity(
                            id = "pre_$i",
                            tabSlot = TabSlot.FEED.name,
                            kind = DocumentKinds.ARTICLE,
                            location = DocumentLocations.FEED,
                            title = "Pre $i",
                            sourceIconUrl = url,
                        ),
                    )
                }
                quotaDocs.add(
                    testNormalizedDocument(
                        remoteId = "q_$i",
                        tabSlot = TabSlot.FEED,
                        location = NormalizedArticleLocation.FEED,
                        publishedAtMs = DEFAULT_TEST_NOW_MS - 20_000L + i * 10L,
                        sourceIconUrl = url,
                    ),
                )
            }
            requestedUrls.clear()
            feedBackend.feedDocs = quotaDocs
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED))
            advanceUntilIdle()
            // 5 pre-cached skipped -> all 40 remaining docs (5..44) were prefetched!
            assertEquals(40, requestedUrls.size)
            for (i in preCachedCount until 45) {
                val url = "https://quota-$i.com/i.png"
                assertTrue("Expected $url to be cached within 40 quota", SafeKey.resolveChildFile(favDir, "url:$url", ".mono.png").exists())
            }

            // Distinct tier2 hosts sharing a failed tier1 URL both get prefetched via stableBatchKey
            val sharedBrokenTier1 = "https://cdn-broken.com/404.png"
            baseDownloader.failDownloadStatusByUrl[sharedBrokenTier1] = 404
            baseDownloader.binaryAssets["https://www.google.com/s2/favicons?domain=alpha-blog.com&sz=64"] = makeDistinctPng(301)
            baseDownloader.binaryAssets["https://www.google.com/s2/favicons?domain=beta-blog.com&sz=64"] = makeDistinctPng(302)
            feedBackend.feedDocs = listOf(
                testNormalizedDocument(
                    remoteId = "t2_alpha",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    publishedAtMs = DEFAULT_TEST_NOW_MS - 500L,
                    sourceUrl = "https://alpha-blog.com/post",
                    sourceIconUrl = sharedBrokenTier1,
                ),
                testNormalizedDocument(
                    remoteId = "t2_beta",
                    tabSlot = TabSlot.FEED,
                    location = NormalizedArticleLocation.FEED,
                    publishedAtMs = DEFAULT_TEST_NOW_MS - 400L,
                    sourceUrl = "https://beta-blog.com/post",
                    sourceIconUrl = sharedBrokenTier1,
                ),
            )
            assertTrue(harness.syncCoordinator.syncTab(TabSlot.FEED))
            advanceUntilIdle()
            assertTrue(SafeKey.resolveChildFile(favDir, "gfav:alpha-blog.com", ".mono.png").exists())
            assertTrue(SafeKey.resolveChildFile(favDir, "gfav:beta-blog.com", ".mono.png").exists())
        } finally {
            bgScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
