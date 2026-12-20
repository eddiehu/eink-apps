package com.epod.reader

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.room.withTransaction
import com.epod.eink.storage.EInkBootstrapAppearance
import com.epod.eink.system.AndroidNetworkMonitor
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkMonitor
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
import com.epod.reader.data.AndroidCredentialKeyValueStore
import com.epod.reader.data.AndroidLegacyReadwiseMigrationSource
import com.epod.reader.data.AndroidXRayCredentialStore
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.ContentDownloadManager
import com.epod.reader.data.FaviconCacheRepository
import com.epod.reader.data.FeedSyncScheduler
import com.epod.reader.data.GeminiXRayLlmClient
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.MonochromeArtworkRepository
import com.epod.reader.data.OutboxDao
import com.epod.reader.data.OutboxFlushScheduler
import com.epod.reader.data.ReaderDatabase
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionHistoryDao
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.ResolvedTabBackend
import com.epod.reader.data.SessionCheckpointStore
import com.epod.reader.data.SharedPrefsAppPreferences
import com.epod.reader.data.SyncCoordinator
import com.epod.reader.data.XRayDao
import com.epod.reader.data.XRayIndexRepository
import com.epod.reader.data.XRayIndexScheduler
import com.epod.reader.data.XRayLlmClient
import com.epod.reader.data.persistCompletedBookSessionHistory
import com.epod.reader.data.readDeviceScreenMetricsPx
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.PageLayoutEngine
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val prewarmStarted = AtomicBoolean(false)
    private val _isCoreReadyFlow = MutableStateFlow(false)
    val isCoreReadyFlow: StateFlow<Boolean> = _isCoreReadyFlow.asStateFlow()

    private val bootstrapAppearance = EInkBootstrapAppearance()
    val bootstrapNightModeFlow: StateFlow<NightModeSetting> = bootstrapAppearance.nightModeFlow
    val bootstrapNonEInkModeFlow: StateFlow<Boolean> = bootstrapAppearance.nonEInkModeFlow
    val bootstrapMuditaDisplayModeFlow: StateFlow<MuditaDisplayMode> =
        bootstrapAppearance.muditaDisplayModeFlow
    val bootstrapMuditaKompaktModeFlow: StateFlow<Boolean> =
        bootstrapAppearance.muditaKompaktModeFlow
    val bootstrapLightColorThemeFlow: StateFlow<LightColorTheme> = bootstrapAppearance.lightColorThemeFlow
    val bootstrapDarkColorThemeFlow: StateFlow<DarkColorTheme> = bootstrapAppearance.darkColorThemeFlow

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
        PageLayoutEngine(measurer = layoutMeasurer)
    }

    val sessionTracker: ReadingSessionTracker by lazy {
        ReadingSessionTracker(
            checkpointStore = SessionCheckpointStore.fromPreferences(appPreferences),
            onSessionCompleted = { completed ->
                appScope.launch(Dispatchers.IO) {
                    runCatching {
                        persistCompletedBookSessionHistory(readingSessionHistoryDao, completed)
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
        _isCoreReadyFlow.value = true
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
                bootstrapAppearance.syncFrom(appPreferences)
                LauncherIconManager.reconcileOnStartup(appContext, appPreferences.launcherIconStyleFlow.value)
                networkMonitor
                accountWarm.join()
                fontsWarm.join()
                val userFonts = customFontStore.state.value.userFonts
                val uiSel = appPreferences.uiFontSelectionFlow.value
                val uiFamily = EInkFontCatalog.resolveOrFallback(
                    fontId = uiSel.fontId,
                    userFonts = userFonts,
                    fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                )
                prewarmComposeFontFamily(
                    family = uiFamily,
                    preferredWeight = EInkFontWeight.REGULAR,
                    context = appContext,
                )
                val activeTabKey = appPreferences.selectedHomeTabFlow.value
                val activeReadingSel = appPreferences.readingFontSelectionFor(activeTabKey)
                val activeReadingFamily = EInkFontCatalog.resolveOrFallback(
                    fontId = activeReadingSel.fontId,
                    userFonts = userFonts,
                    fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                )
                prewarmComposeFontFamily(
                    family = activeReadingFamily,
                    preferredWeight = activeReadingSel.weight,
                    context = appContext,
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
                _isCoreReadyFlow.value = true
            }
            val userFonts = customFontStore.state.value.userFonts
            for (tabKey in HomeTabKey.entries) {
                val sel = appPreferences.readingFontSelectionFor(tabKey)
                val family = EInkFontCatalog.resolveOrFallback(
                    fontId = sel.fontId,
                    userFonts = userFonts,
                    fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
                )
                prewarmComposeFontFamily(
                    family = family,
                    preferredWeight = sel.weight,
                    context = appContext,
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
