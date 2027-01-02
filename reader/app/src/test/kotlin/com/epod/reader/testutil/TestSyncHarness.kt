package com.epod.reader.testutil

import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.data.content.DeviceScreenMetricsPx
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.sync.RssOfflineCacheConfig
import com.epod.reader.data.sync.SyncCoordinator
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

internal class TestSyncHarness(
    tempDir: File,
    ioDispatcher: CoroutineDispatcher,
    val accountStore: InMemoryAccountStore = InMemoryAccountStore.readwiseLegacy("valid_token"),
    val documentDao: InMemoryReaderDocumentDao = InMemoryReaderDocumentDao(),
    val outboxDao: InMemoryOutboxDao = InMemoryOutboxDao(),
    val feedDirectoryDao: InMemoryFeedDirectoryDao = InMemoryFeedDirectoryDao(),
    val preferences: InMemoryAppPreferences = InMemoryAppPreferences(),
    val networkMonitor: FakeNetworkMonitor = FakeNetworkMonitor(
        NetworkState(isConnected = true, isUnmeteredWifi = true),
    ),
    val assetDownloader: FakeAssetDownloader = FakeAssetDownloader(),
    val feedBackend: FakeFeedBackend = FakeFeedBackend(),
    val laterBackend: FakeLaterBackend = FakeLaterBackend(docById = feedBackend.docById),
    val booksBackend: FakeBooksBackend = FakeBooksBackend(docById = feedBackend.docById),
    val backendRegistry: BackendRegistry = FakeBackendRegistry.readwiseOnly(
        feedBackend = feedBackend,
        laterBackend = laterBackend,
        booksBackend = booksBackend,
    ),
    val nowMs: () -> Long = { DEFAULT_TEST_NOW_MS },
    val sessionTracker: ReadingSessionTracker = ReadingSessionTracker(nowMs = nowMs),
    onAllTabsDisconnected: (() -> Unit)? = null,
    onFeedDisconnected: (() -> Unit)? = null,
    orphanCleanupScope: CoroutineScope? = null,
    val faviconCacheRepository: FaviconCacheRepository? = null,
    prefetchScope: CoroutineScope? = null,
    screenMetricsProvider: () -> DeviceScreenMetricsPx = { DeviceScreenMetricsPx.KOMPAKT_DEFAULT },
    canUpgradeFeedImagesOnWifi: () -> Boolean = {
        networkMonitor.networkStateFlow.value.let { it.isConnected && it.isUnmeteredWifi }
    },
    rssCacheConfig: RssOfflineCacheConfig = RssOfflineCacheConfig.DEFAULT,
    onOutboxPending: ((minLatencyMs: Long) -> Unit)? = null,
    onOutboxEmpty: (() -> Unit)? = null,
    onBooksDisconnected: (suspend () -> Unit)? = null,
    onBookPurged: (suspend (String) -> Unit)? = null,
    onPruneOrphanedBooks: (suspend (Set<String>) -> Unit)? = null,
    hasOrphanedBookSideData: (suspend () -> Boolean)? = null,
) {
    val filesDir: File = File(tempDir, "files").apply { mkdirs() }
    val cacheDir: File = File(tempDir, "cache").apply { mkdirs() }
    val coversDir: File = File(filesDir, "covers").apply { mkdirs() }

    val artworkRepository = MonochromeArtworkRepository(
        coversDir = coversDir,
        assetDownloader = assetDownloader,
        ioDispatcher = ioDispatcher,
        colorModeProvider = { preferences.nonEInkModeFlow.value },
    )
    val downloadManager = ContentDownloadManager(
        filesRootDir = filesDir,
        cacheRootDir = cacheDir,
        assetDownloader = assetDownloader,
        resolveBackend = { tab, accountId ->
            val account = accountStore.accountFor(accountId) ?: return@ContentDownloadManager null
            val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                ?: return@ContentDownloadManager null
            ResolvedTabBackend(
                account = account,
                feedBackend = if (tab == TabSlot.FEED) provider.feedBackend() else null,
                laterBackend = if (tab == TabSlot.LATER) provider.laterBackend() else null,
                booksBackend = if (tab == TabSlot.BOOKS) provider.booksBackend() else null,
            )
        },
        documentDao = documentDao,
        artworkRepository = artworkRepository,
        ioDispatcher = ioDispatcher,
        nowMs = nowMs,
        faviconCacheRepository = faviconCacheRepository,
        screenMetricsProvider = screenMetricsProvider,
        canUpgradeFeedImagesOnWifi = canUpgradeFeedImagesOnWifi,
    )
    val syncCoordinator = SyncCoordinator(
        accountStore = accountStore,
        backendRegistry = backendRegistry,
        tabSyncStateStore = preferences,
        documentDao = documentDao,
        outboxDao = outboxDao,
        downloadManager = downloadManager,
        artworkRepository = artworkRepository,
        preferences = preferences,
        networkMonitor = networkMonitor,
        sessionTracker = sessionTracker,
        ioDispatcher = ioDispatcher,
        nowMs = nowMs,
        onAllTabsDisconnected = onAllTabsDisconnected,
        onFeedDisconnected = onFeedDisconnected,
        orphanCleanupScope = orphanCleanupScope,
        faviconCacheRepository = faviconCacheRepository,
        prefetchScope = prefetchScope,
        rssCacheConfig = rssCacheConfig,
        onOutboxPending = onOutboxPending,
        onOutboxEmpty = onOutboxEmpty,
        onBooksDisconnected = onBooksDisconnected,
        onBookPurged = onBookPurged,
        onPruneOrphanedBooks = onPruneOrphanedBooks,
        hasOrphanedBookSideData = hasOrphanedBookSideData,
        feedDirectoryDao = feedDirectoryDao,
    )
}

