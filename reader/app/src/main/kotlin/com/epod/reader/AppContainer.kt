package com.epod.reader

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.room.withTransaction
import com.epod.eink.system.AndroidNetworkMonitor
import com.epod.eink.system.EInkBootstrapAppearanceHolder
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.system.syncBootstrapAndPrewarmUiFont
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.prewarmComposeFontFamily
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.api.AccountCredentialsUpdater
import com.epod.reader.backends.api.AssetDownloader
import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.DefaultBackendRegistry
import com.epod.reader.backends.api.OkHttpAssetDownloader
import com.epod.reader.backends.api.StrictTransportGuardInterceptor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.auth.DefaultAccountStore
import com.epod.reader.data.prefs.AndroidCredentialKeyValueStore
import com.epod.reader.data.prefs.AndroidLegacyReadwiseMigrationSource
import com.epod.reader.data.xray.AndroidXRayCredentialStore
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.favicon.FaviconCacheRepository
import com.epod.reader.data.db.FeedDirectoryDao
import com.epod.reader.data.sync.FeedSyncScheduler
import com.epod.reader.data.xray.GeminiXRayLlmClient
import com.epod.reader.data.prefs.HomeTabKey
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.db.OutboxDao
import com.epod.reader.data.sync.OutboxFlushScheduler
import com.epod.reader.data.db.ReaderDatabase
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.prefs.ReadingPaceTracker
import com.epod.reader.data.db.ReadingSessionHistoryDao
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.content.ResolvedTabBackend
import com.epod.reader.data.prefs.SessionCheckpointStore
import com.epod.reader.data.prefs.SharedPrefsAppPreferences
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.data.db.XRayDao
import com.epod.reader.data.xray.XRayIndexRepository
import com.epod.reader.data.xray.XRayIndexScheduler
import com.epod.reader.data.xray.XRayLlmClient
import com.epod.reader.data.content.readDeviceScreenMetricsPx
import com.epod.reader.engine.layout.AndroidImageGutterResolver
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.layout.PageLayoutEngine
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val prewarmStarted = AtomicBoolean(false)
    val bootstrap = EInkBootstrapAppearanceHolder()
    val isCoreReadyFlow: StateFlow<Boolean> = bootstrap.isCoreReadyFlow
    val bootstrapNightModeFlow: StateFlow<NightModeSetting> = bootstrap.bootstrapNightModeFlow
    val bootstrapNonEInkModeFlow: StateFlow<Boolean> = bootstrap.bootstrapNonEInkModeFlow
    val bootstrapMuditaDisplayModeFlow: StateFlow<MuditaDisplayMode> =
        bootstrap.bootstrapMuditaDisplayModeFlow
    val bootstrapMuditaKompaktModeFlow: StateFlow<Boolean> =
        bootstrap.bootstrapMuditaKompaktModeFlow
    val bootstrapLightColorThemeFlow: StateFlow<LightColorTheme> = bootstrap.bootstrapLightColorThemeFlow
    val bootstrapDarkColorThemeFlow: StateFlow<DarkColorTheme> = bootstrap.bootstrapDarkColorThemeFlow

    val appPreferences: AppPreferences by lazy { SharedPrefsAppPreferences(appContext) }
    val customFontStore: CustomFontStore by lazy { CustomFontStore(appContext) }
    val networkMonitor: NetworkMonitor by lazy { AndroidNetworkMonitor(appContext) }

    val credentialStore: AndroidCredentialKeyValueStore by lazy {
        AndroidCredentialKeyValueStore(appContext)
    }
    val accountStore: AccountStore by lazy {
        DefaultAccountStore(credentialStore = credentialStore)
    }

    val database: ReaderDatabase by lazy { ReaderDatabase.build(appContext) }
    val documentDao: ReaderDocumentDao by lazy { database.documentDao() }
    val outboxDao: OutboxDao by lazy { database.outboxDao() }
    val feedDirectoryDao: FeedDirectoryDao by lazy { database.feedDirectoryDao() }
    val xrayDao: XRayDao by lazy { database.xrayDao() }
    val readingSessionHistoryDao: ReadingSessionHistoryDao by lazy { database.readingSessionHistoryDao() }

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addNetworkInterceptor(
                StrictTransportGuardInterceptor(
                    isLocalCleartextOriginAllowed = accountStore::isLocalOriginAllowed,
                    allowLoopbackHttpForTest = false,
                ),
            )
            .build()
    }

    private val lazyCallFactory: Call.Factory = Call.Factory { request ->
        okHttpClient.newCall(request)
    }

    val backendRegistry: BackendRegistry by lazy {
        DefaultBackendRegistry(
            callFactory = lazyCallFactory,
            credentialsUpdater = AccountCredentialsUpdater { accountId, expectedPreviousCredentials, newCredentials ->
                accountStore.updateRefreshedCredentials(accountId, expectedPreviousCredentials, newCredentials)
            },
            accountExtrasStore = accountStore,
            deviceModel = Build.MODEL?.trim()?.takeIf { it.isNotEmpty() },
            deviceVendor = Build.MANUFACTURER?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    val assetDownloader: AssetDownloader by lazy {
        OkHttpAssetDownloader(
            callFactory = lazyCallFactory,
        )
    }

    val artworkRepository: MonochromeArtworkRepository by lazy {
        MonochromeArtworkRepository(
            coversDir = File(appContext.filesDir, "covers"),
            assetDownloader = assetDownloader,
            colorModeProvider = { appPreferences.nonEInkModeFlow.value },
        )
    }

    val faviconCacheRepository: FaviconCacheRepository by lazy {
        FaviconCacheRepository(
            faviconsDir = File(appContext.filesDir, "favicons"),
            assetDownloader = assetDownloader,
            accountStore = accountStore,
            appPreferences = appPreferences,
            networkMonitor = networkMonitor,
            scope = appScope,
            ioDispatcher = Dispatchers.IO,
            colorModeProvider = { appPreferences.nonEInkModeFlow.value },
        )
    }

    val contentDownloadManager: ContentDownloadManager by lazy {
        ContentDownloadManager(
            filesRootDir = appContext.filesDir,
            cacheRootDir = appContext.cacheDir,
            assetDownloader = assetDownloader,
            resolveBackend = { _, accountId ->
                val account = accountStore.accountFor(accountId) ?: return@ContentDownloadManager null
                val provider = runCatching { backendRegistry.providerFor(account.provider) }.getOrNull()
                    ?: return@ContentDownloadManager null
                ResolvedTabBackend(
                    account = account,
                    feedBackend = provider.feedBackend(),
                    laterBackend = provider.laterBackend(),
                    booksBackend = provider.booksBackend(),
                )
            },
            documentDao = documentDao,
            artworkRepository = artworkRepository,
            canAutoBackfill = {
                val net = networkMonitor.networkStateFlow.value
                net.isConnected && (!appPreferences.wifiOnlyDownloadsFlow.value || net.isUnmeteredWifi)
            },
            faviconCacheRepository = faviconCacheRepository,
            screenMetricsProvider = { deviceScreenMetrics },
            canUpgradeFeedImagesOnWifi = {
                val net = networkMonitor.networkStateFlow.value
                net.isConnected && net.isUnmeteredWifi
            },
        )
    }

    private val deviceScreenMetrics by lazy(LazyThreadSafetyMode.PUBLICATION) {
        readDeviceScreenMetricsPx(appContext)
    }

    val layoutMeasurer: AndroidStaticLayoutMeasurer by lazy {
        AndroidStaticLayoutMeasurer(
            context = appContext,
            userFontsProvider = { customFontStore.state.value.userFonts },
        )
    }

    val pageLayoutEngine: PageLayoutEngine by lazy {
        PageLayoutEngine(
            measurer = layoutMeasurer,
            imageGutterResolver = AndroidImageGutterResolver(),
        )
    }

    val sessionTracker: ReadingSessionTracker by lazy {
        ReadingSessionTracker(
            checkpointStore = SessionCheckpointStore.fromPreferences(appPreferences),
            onSessionCompleted = { completed ->
                appScope.launch(Dispatchers.IO) {
                    runCatching {
                        xrayIndexRepository.persistCompletedBookSessionIfPresent(completed)
                    }
                }
            },
        )
    }

    val readingPaceTracker: ReadingPaceTracker by lazy {
        ReadingPaceTracker(nowMs = SystemClock::elapsedRealtime)
    }

    // Strictly lazy: never initialized before _isCoreReadyFlow = true or on Main thread.
    val xrayCredentialStore: AndroidXRayCredentialStore by lazy {
        AndroidXRayCredentialStore(appContext)
    }

    val xrayLlmClient: XRayLlmClient by lazy {
        GeminiXRayLlmClient(baseHttpClient = okHttpClient)
    }

    val xrayIndexRepository: XRayIndexRepository by lazy {
        XRayIndexRepository(
            documentDao = documentDao,
            xrayDao = xrayDao,
            sessionHistoryDao = readingSessionHistoryDao,
            credentialStore = xrayCredentialStore,
            preferences = appPreferences,
            llmClient = xrayLlmClient,
            contentDownloadManager = contentDownloadManager,
            networkMonitor = networkMonitor,
            scheduler = XRayIndexScheduler.forContext(appContext),
        )
    }

    val syncCoordinator: SyncCoordinator by lazy {
        SyncCoordinator(
            accountStore = accountStore,
            backendRegistry = backendRegistry,
            tabSyncStateStore = appPreferences,
            documentDao = documentDao,
            outboxDao = outboxDao,
            feedDirectoryDao = feedDirectoryDao,
            downloadManager = contentDownloadManager,
            artworkRepository = artworkRepository,
            preferences = appPreferences,
            networkMonitor = networkMonitor,
            sessionTracker = sessionTracker,
            onAllTabsDisconnected = ::cancelBackgroundSync,
            runInTransaction = { block -> database.withTransaction { block() } },
            orphanCleanupScope = appScope,
            faviconCacheRepository = faviconCacheRepository,
            prefetchScope = appScope,
            onOutboxPending = { minLatencyMs ->
                OutboxFlushScheduler.schedule(appContext, minLatencyMs = minLatencyMs)
            },
            onOutboxEmpty = {
                OutboxFlushScheduler.cancel(appContext)
            },
            onBooksDisconnected = {
                xrayIndexRepository.cancelAndClearForBooksDisconnect()
            },
            onBookPurged = { docId ->
                xrayIndexRepository.cancelAndClearDoc(docId)
            },
            onPruneOrphanedBooks = { validBookIds ->
                xrayIndexRepository.pruneOrphanedBooks(validBookIds)
            },
            hasOrphanedBookSideData = {
                xrayDao.hasAnyBookState() || readingSessionHistoryDao.hasAnySessions()
            },
        )
    }

    fun cancelBackgroundSync() {
        FeedSyncScheduler.cancel(appContext)
        OutboxFlushScheduler.cancel(appContext, force = true)
        XRayIndexScheduler.cancel(appContext, force = true)
    }

    fun trimMemory(level: Int) {
        if (!isCoreReadyFlow.value) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            artworkRepository.trimMemory(level)
            faviconCacheRepository.trimMemory(level)
            pageLayoutEngine.clearCache()
            contentDownloadManager.trimMemory(level)
        }
    }

    internal fun markCoreReadyForTest() {
        bootstrap.markCoreReady()
    }

    /**
     * Pre-warms encrypted account storage + legacy v7 migration, Room DB, disk cache directories,
     * and OkHttp TLS on a background IO thread so Application.onCreate() and Frame 1 never block Main.
     */
    fun prewarmAsync() {
        if (!prewarmStarted.compareAndSet(false, true)) return
        appScope.launch(Dispatchers.IO) {
            try {
                val accountWarm = launch {
                    val legacySource = AndroidLegacyReadwiseMigrationSource(
                        context = appContext,
                        tabSyncStateStore = appPreferences,
                    )
                    accountStore.initializeAndMigrate(legacySource)
                }
                val fontsWarm = launch { customFontStore.warmFromCache() }
                val dbWarm = launch {
                    runCatching { database.openHelper.writableDatabase }
                    documentDao
                    outboxDao
                }
                val httpWarm = launch { okHttpClient }
                appPreferences
                networkMonitor
                syncBootstrapAndPrewarmUiFont(
                    bootstrap = bootstrap,
                    prefs = appPreferences,
                    customFontStore = customFontStore,
                    appContext = appContext,
                    fontsWarm = fontsWarm,
                    beforeUiFontPrewarm = { accountWarm.join() },
                )
                val userFonts = customFontStore.state.value.userFonts
                val activeTabKey = appPreferences.selectedHomeTabFlow.value
                val activeReadingSel = appPreferences.readingFontSelectionFor(activeTabKey)
                val activeReadingFamily = EInkFontCatalog.resolveSelectableOrFallback(
                    fontId = activeReadingSel.fontId,
                    userFonts = userFonts,
                    fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                )
                prewarmComposeFontFamily(
                    family = activeReadingFamily,
                    preferredWeight = activeReadingSel.weight,
                    context = appContext,
                    preferredWidthPercent = activeReadingSel.widthPercent,
                )
                launch {
                    accountStore.stateFlow.collect { snapshot ->
                        if (snapshot.tabBindings.values.any { it != null }) {
                            FeedSyncScheduler.ensureScheduled(appContext)
                        } else {
                            cancelBackgroundSync()
                        }
                    }
                }
                dbWarm.join()
                httpWarm.join()
                backendRegistry
                assetDownloader
                artworkRepository
                contentDownloadManager
                runCatching {
                    File(appContext.filesDir, "covers").mkdirs()
                    File(appContext.filesDir, "favicons").mkdirs()
                    contentDownloadManager.articlesDir.mkdirs()
                    contentDownloadManager.articleImagesRootDir.mkdirs()
                    contentDownloadManager.booksDir.mkdirs()
                    contentDownloadManager.epubAssetsCacheDir.mkdirs()
                }
                layoutMeasurer
                pageLayoutEngine
                sessionTracker
                readingPaceTracker
                syncCoordinator
                runCatching { syncCoordinator.ensureIntegrity() }
                runCatching { appPreferences.warmForStartup() }
            } finally {
                bootstrap.markCoreReady()
            }
            val userFonts = customFontStore.state.value.userFonts
            for (tabKey in HomeTabKey.entries) {
                val sel = appPreferences.readingFontSelectionFor(tabKey)
                val family = EInkFontCatalog.resolveSelectableOrFallback(
                    fontId = sel.fontId,
                    userFonts = userFonts,
                    fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                )
                prewarmComposeFontFamily(
                    family = family,
                    preferredWeight = sel.weight,
                    context = appContext,
                    preferredWidthPercent = sel.widthPercent,
                )
            }
            val topBookIds = runCatching {
                documentDao.getTopBookIds(4)
            }.getOrDefault(emptyList())
            for (bookId in topBookIds) {
                artworkRepository.warmDiskCachedBitmapIfPresent(bookId)
            }
        }
    }
}
