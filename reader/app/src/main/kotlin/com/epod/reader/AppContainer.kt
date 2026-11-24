package com.epod.reader

import android.content.Context
import android.os.SystemClock
import androidx.room.withTransaction
import com.epod.eink.system.AndroidNetworkMonitor
import com.epod.eink.system.LauncherIconManager
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.prewarmComposeFontFamily
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.EncryptedPrefsAuthStore
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReadwiseMcpClient
import com.epod.reader.api.ReadwiseReaderApiClient
import com.epod.reader.api.TokenStorage
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.ContentDownloadManager
import com.epod.reader.data.FeedSyncScheduler
import com.epod.reader.data.HomeTabKey
import com.epod.reader.data.MonochromeArtworkRepository
import com.epod.reader.data.OutboxDao
import com.epod.reader.data.ReaderDatabase
import com.epod.reader.data.ReaderDocumentDao
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.ReadingSessionTracker
import com.epod.reader.data.SessionCheckpointStore
import com.epod.reader.data.SharedPrefsAppPreferences
import com.epod.reader.data.SyncCoordinator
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

    @Volatile
    private var isMcpClientCreated: Boolean = false

    val authStore: TokenStorage by lazy { EncryptedPrefsAuthStore(appContext) }
    val appPreferences: AppPreferences by lazy { SharedPrefsAppPreferences(appContext) }
    val customFontStore: CustomFontStore by lazy { CustomFontStore(appContext) }
    val networkMonitor: NetworkMonitor by lazy { AndroidNetworkMonitor(appContext) }

    val database: ReaderDatabase by lazy { ReaderDatabase.build(appContext) }
    val documentDao: ReaderDocumentDao by lazy { database.documentDao() }
    val outboxDao: OutboxDao by lazy { database.outboxDao() }

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val lazyCallFactory: Call.Factory = Call.Factory { request ->
        okHttpClient.newCall(request)
    }

    private val readerApiClient: ReadwiseReaderApiClient by lazy {
        ReadwiseReaderApiClient(
            callFactory = lazyCallFactory,
            authStore = authStore,
        )
    }
    val readerApi: ReaderApi
        get() = readerApiClient

    private val mcpClient: ReadwiseMcpClient by lazy {
        ReadwiseMcpClient(
            callFactory = lazyCallFactory,
            authStore = authStore,
        ).also {
            isMcpClientCreated = true
        }
    }
    val booksMcpApi: BooksMcpApi
        get() = mcpClient

    val artworkRepository: MonochromeArtworkRepository by lazy {
        MonochromeArtworkRepository(
            coversDir = File(appContext.filesDir, "covers"),
            readerApi = readerApi,
            colorModeProvider = { appPreferences.nonEInkModeFlow.value },
        )
    }

    val contentDownloadManager: ContentDownloadManager by lazy {
        ContentDownloadManager(
            filesRootDir = appContext.filesDir,
            cacheRootDir = appContext.cacheDir,
            readerApi = readerApi,
            documentDao = documentDao,
            artworkRepository = artworkRepository,
            canAutoBackfill = {
                val net = networkMonitor.networkStateFlow.value
                net.isConnected && (!appPreferences.wifiOnlyDownloadsFlow.value || net.isUnmeteredWifi)
            },
        )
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
        )
    }

    val readingPaceTracker: ReadingPaceTracker by lazy {
        ReadingPaceTracker(nowMs = SystemClock::elapsedRealtime)
    }

    val syncCoordinator: SyncCoordinator by lazy {
        SyncCoordinator(
            authStore = authStore,
            readerApi = readerApi,
            booksMcpApi = booksMcpApi,
            documentDao = documentDao,
            outboxDao = outboxDao,
            downloadManager = contentDownloadManager,
            artworkRepository = artworkRepository,
            preferences = appPreferences,
            networkMonitor = networkMonitor,
            sessionTracker = sessionTracker,
            onSignOutCallback = ::cancelBackgroundSync,
            runInTransaction = { block -> database.withTransaction { block() } },
        )
    }

    fun cancelBackgroundSync() {
        if (isMcpClientCreated) {
            mcpClient.clearSession()
        }
        FeedSyncScheduler.cancel(appContext)
    }

    internal fun markCoreReadyForTest() {
        _isCoreReadyFlow.value = true
    }

    /**
     * Pre-warms Keystore/Tink, Room DB, disk cache directories, and OkHttp TLS on a background IO
     * thread so Application.onCreate() and MainActivity Frame 1 never block on Main.
     */
    fun prewarmAsync() {
        if (!prewarmStarted.compareAndSet(false, true)) return
        appScope.launch(Dispatchers.IO) {
            try {
                val authWarm = launch { authStore }
                val fontsWarm = launch { customFontStore.warmFromCache() }
                val dbWarm = launch {
                    runCatching { database.openHelper.writableDatabase }
                    documentDao
                    outboxDao
                }
                val httpWarm = launch { okHttpClient }
                appPreferences
                LauncherIconManager.reconcileOnStartup(appContext, appPreferences.launcherIconStyleFlow.value)
                networkMonitor
                authWarm.join()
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
                    authStore.tokenFlow.collect { token ->
                        if (!token.isNullOrBlank()) {
                            FeedSyncScheduler.ensureScheduled(appContext)
                        } else {
                            FeedSyncScheduler.cancel(appContext)
                        }
                    }
                }
                dbWarm.join()
                httpWarm.join()
                readerApi
                booksMcpApi
                artworkRepository
                contentDownloadManager
                runCatching {
                    File(appContext.filesDir, "covers").mkdirs()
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
                runCatching { syncCoordinator.ensureSessionOwnerIntegrity() }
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
            // Pre-warm monochrome cover bitmaps for the first page of active books
            val topBookIds = runCatching {
                documentDao.getTopActiveBookIds(4)
            }.getOrDefault(emptyList())
            for (bookId in topBookIds) {
                artworkRepository.warmDiskCachedBitmapIfPresent(bookId)
            }
        }
    }
}
