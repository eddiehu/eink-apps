package com.epod.reader

import android.content.Context
import android.os.SystemClock
import com.epod.reader.api.BooksMcpApi
import com.epod.reader.api.EncryptedPrefsAuthStore
import com.epod.reader.api.ReaderApi
import com.epod.reader.api.ReadwiseMcpClient
import com.epod.reader.api.ReadwiseReaderApiClient
import com.epod.reader.api.TokenStorage
import com.epod.eink.system.LauncherIconManager
import com.epod.reader.data.AndroidNetworkMonitor
import com.epod.reader.data.AppPreferences
import com.epod.reader.data.ContentDownloadManager
import com.epod.reader.data.FeedSyncScheduler
import com.epod.reader.data.MonochromeArtworkRepository
import com.epod.reader.data.NetworkMonitor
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val authStore: TokenStorage by lazy { EncryptedPrefsAuthStore(appContext) }
    val appPreferences: AppPreferences by lazy { SharedPrefsAppPreferences(appContext) }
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
        )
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
        AndroidStaticLayoutMeasurer(appContext)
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
        )
    }

    fun ensureBackgroundSyncScheduled() {
        FeedSyncScheduler.ensureScheduled(appContext)
    }

    fun cancelBackgroundSync() {
        FeedSyncScheduler.cancel(appContext)
    }

    /**
     * Pre-warms Keystore/Tink, Room DB, disk cache directories, and OkHttp TLS on a background IO
     * thread so Application.onCreate() returns immediately on low-end Cortex-A53 E-Ink devices.
     */
    fun prewarmAsync() {
        appScope.launch(Dispatchers.IO) {
            val authWarm = launch { authStore }
            val dbWarm = launch {
                runCatching { database.openHelper.writableDatabase }
                documentDao
                outboxDao
            }
            val httpWarm = launch { okHttpClient }
            appPreferences
            LauncherIconManager.apply(appContext, appPreferences.darkAppIconFlow.value)
            networkMonitor
            authWarm.join()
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
            syncCoordinator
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
