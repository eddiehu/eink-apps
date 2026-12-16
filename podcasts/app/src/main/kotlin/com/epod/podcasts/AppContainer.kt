package com.epod.podcasts

import android.app.ActivityManager
import android.content.Context
import com.epod.eink.artwork.MonochromeArtworkCache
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
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EncryptedPrefsAuthStore
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsApiClient
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.ArtworkCacheMetaEntity
import com.epod.podcasts.data.ArtworkCacheMetadataStore
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.EpisodeDownloadManager
import com.epod.podcasts.data.MonochromeArtworkRepository
import com.epod.podcasts.data.PodcastLocalStore
import com.epod.podcasts.data.PodcastsDatabase
import com.epod.podcasts.data.RoomPodcastLocalStore
import com.epod.podcasts.data.SharedPrefsAppPreferences
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.playback.AudioPlayerController
import com.epod.podcasts.playback.PlayerController
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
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
        _isCoreReadyFlow.value = true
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
                bootstrapAppearance.syncFrom(appPreferences)
                LauncherIconManager.reconcileOnStartup(appContext, appPreferences.launcherIconStyleFlow.value)
                networkMonitor
                authWarm.join()
                fontsWarm.join()
                val uiSel = appPreferences.uiFontSelectionFlow.value
                val uiFamily = EInkFontCatalog.resolveOrFallback(
                    fontId = uiSel.fontId,
                    userFonts = customFontStore.state.value.userFonts,
                    fallbackId = EInkFontCatalog.DEFAULT_UI_FONT_ID,
                )
                prewarmComposeFontFamily(
                    family = uiFamily,
                    preferredWeight = EInkFontWeight.REGULAR,
                    context = appContext,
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
                _isCoreReadyFlow.value = true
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
