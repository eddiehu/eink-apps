package com.epod.podcasts

import android.app.ActivityManager
import android.content.Context
import com.epod.eink.artwork.MonochromeArtworkCache
import com.epod.eink.system.AndroidNetworkMonitor
import com.epod.eink.system.EInkBootstrapAppearanceHolder
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkMonitor
import com.epod.eink.system.syncBootstrapAndPrewarmUiFont
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EncryptedPrefsAuthStore
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsApiClient
import com.epod.podcasts.playback.AudioPlayerController
import com.epod.podcasts.playback.PlayerController
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import okhttp3.OkHttpClient
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.ArtworkCacheMetaEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.PodcastsDatabase
import com.epod.podcasts.data.db.RoomPodcastLocalStore
import com.epod.podcasts.data.db.SharedPrefsAppPreferences
import com.epod.podcasts.data.media.ArtworkCacheMetadataStore
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.EpisodeDownloadManager
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.sync.SyncCoordinator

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

    @Volatile
    private var isPlayerControllerCreated: Boolean = false

    val authStore: AuthStore by lazy { EncryptedPrefsAuthStore(appContext) }
    val appPreferences: AppPreferences by lazy { SharedPrefsAppPreferences(appContext) }
    val customFontStore: CustomFontStore by lazy { CustomFontStore(appContext) }
    val networkMonitor: NetworkMonitor by lazy { AndroidNetworkMonitor(appContext) }

    val database: PodcastsDatabase by lazy { PodcastsDatabase.build(appContext) }
    val localStore: PodcastLocalStore by lazy { RoomPodcastLocalStore(database) }

    private val baseHttpClient: OkHttpClient by lazy { PocketCastsApiClient.defaultBaseHttpClient() }

    private val apiClient: PocketCastsApiClient by lazy {
        PocketCastsApiClient(
            authStore = authStore,
            baseHttpClientProvider = { baseHttpClient },
        )
    }
    val api: PocketCastsApi
        get() = apiClient

    private val localMutationMutex = Mutex()

    val chapterExtractor: ChapterExtractor by lazy {
        ChapterExtractor(
            api = api,
            localStore = localStore,
            isLoggedInProvider = { authStore.isLoggedIn },
            persistenceMutex = localMutationMutex,
        )
    }

    val downloadManager: EpisodeDownloadManager by lazy {
        EpisodeDownloadManager(
            episodesDir = File(appContext.filesDir, "episodes"),
            localStore = localStore,
            appPreferences = appPreferences,
            networkMonitor = networkMonitor,
            httpClientProvider = { baseHttpClient },
            scope = appScope,
            onEpisodeDownloaded = { episodeUuid, audioFile ->
                chapterExtractor.extractEmbeddedFromAudioFile(episodeUuid, audioFile)
                if (isPlayerControllerCreated) {
                    audioPlayerController.onEpisodeDownloaded(episodeUuid)
                }
            },
        )
    }
    val downloadController: EpisodeDownloadController
        get() = downloadManager

    val artworkRepository: MonochromeArtworkRepository by lazy {
        val displayMetrics = appContext.resources.displayMetrics
        val minDisplayDimPx = minOf(displayMetrics.widthPixels, displayMetrics.heightPixels)
        val isKompaktDisplay = minDisplayDimPx in 1..MonochromeArtworkRepository.KOMPAKT_ARTWORK_DIMENSION_PX
        val maxArtworkDimensionPx = if (isKompaktDisplay) {
            MonochromeArtworkRepository.KOMPAKT_ARTWORK_DIMENSION_PX
        } else {
            MonochromeArtworkRepository.MAX_ARTWORK_DIMENSION_PX
        }
        val thumbnailArtworkDimensionPx = if (isKompaktDisplay) {
            MonochromeArtworkRepository.THUMBNAIL_ARTWORK_DIMENSION_PX
        } else {
            MonochromeArtworkRepository.HI_DPI_THUMBNAIL_ARTWORK_DIMENSION_PX
        }
        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        val totalDeviceRamBytes = runCatching {
            activityManager?.getMemoryInfo(memoryInfo)
            memoryInfo.totalMem
        }.getOrDefault(0L)
        val isLowRamDevice = runCatching {
            activityManager?.isLowRamDevice == true
        }.getOrDefault(false)
        val maxMemoryBitmapBytes = MonochromeArtworkRepository.resolveMemoryBitmapCacheBytes(
            minDisplayDimPx = minDisplayDimPx,
            totalDeviceRamBytes = totalDeviceRamBytes,
            isLowRamDevice = isLowRamDevice,
        )
        val artworkMetadataStore = object : ArtworkCacheMetadataStore {
            override suspend fun get(podcastUuid: String): ArtworkCacheMetaEntity? =
                localStore.getArtworkCacheMeta(podcastUuid)

            override suspend fun upsert(meta: ArtworkCacheMetaEntity) {
                localStore.upsertArtworkCacheMeta(meta)
            }

            override suspend fun clear() {
                localStore.clearArtworkCacheMeta()
            }
        }
        MonochromeArtworkRepository(
            artworkDir = File(appContext.filesDir, "artwork"),
            api = api,
            colorModeProvider = { appPreferences.nonEInkModeFlow.value },
            maxArtworkDimensionPx = maxArtworkDimensionPx,
            thumbnailArtworkDimensionPx = thumbnailArtworkDimensionPx,
            maxMemoryBitmapBytes = maxMemoryBitmapBytes,
            isLoggedInProvider = { authStore.isLoggedIn },
            metadataStore = artworkMetadataStore,
            networkMonitor = networkMonitor,
        )
    }

    val syncCoordinator: SyncCoordinator by lazy {
        SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = appPreferences,
            downloadController = downloadController,
            networkMonitor = networkMonitor,
            scope = appScope,
            artworkRepository = artworkRepository,
            chapterExtractor = chapterExtractor,
            localMutationMutex = localMutationMutex,
        )
    }

    val audioPlayerController: AudioPlayerController by lazy {
        AudioPlayerController(
            appContext = appContext,
            localStore = localStore,
            appPreferences = appPreferences,
            downloadController = downloadController,
            artworkRepository = artworkRepository,
            syncCoordinator = syncCoordinator,
            appScope = appScope,
            isLoggedInProvider = { authStore.isLoggedIn },
            httpClientProvider = { baseHttpClient },
        ).also {
            isPlayerControllerCreated = true
        }
    }
    val playerController: PlayerController
        get() = audioPlayerController

    internal fun markCoreReadyForTest() {
        bootstrap.markCoreReady()
    }

    fun trimMemory(level: Int) {
        if (!isCoreReadyFlow.value) return
        artworkRepository.trimMemory(level)
        syncCoordinator.trimMemory(level)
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
                    localStore
                }
                val httpWarm = launch { baseHttpClient }
                appPreferences
                networkMonitor
                syncBootstrapAndPrewarmUiFont(
                    bootstrap = bootstrap,
                    prefs = appPreferences,
                    customFontStore = customFontStore,
                    appContext = appContext,
                    fontsWarm = fontsWarm,
                    beforeUiFontPrewarm = { authWarm.join() },
                )
                dbWarm.join()
                httpWarm.join()
                api
                chapterExtractor
                downloadManager
                artworkRepository
                syncCoordinator
                audioPlayerController
            } finally {
                bootstrap.markCoreReady()
            }
            if (authStore.isLoggedIn) {
                val headPodcastUuid = runCatching { localStore.getQueue().firstOrNull()?.podcastUuid }.getOrNull()
                if (!headPodcastUuid.isNullOrBlank()) {
                    artworkRepository.warmDiskCachedBitmapIfPresent(headPodcastUuid)
                }
            }
        }
    }
}
