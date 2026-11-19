package com.epod.podcasts

import android.content.Context
import com.epod.eink.system.LauncherIconManager
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.api.EncryptedPrefsAuthStore
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsApiClient
import com.epod.podcasts.data.AndroidNetworkMonitor
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.EpisodeDownloadManager
import com.epod.podcasts.data.MonochromeArtworkRepository
import com.epod.podcasts.data.NetworkMonitor
import com.epod.podcasts.data.PodcastLocalStore
import com.epod.podcasts.data.PodcastsDatabase
import com.epod.podcasts.data.RoomPodcastLocalStore
import com.epod.podcasts.data.SharedPrefsAppPreferences
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.playback.AudioPlayerController
import com.epod.podcasts.playback.PlayerController
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val authStore: AuthStore by lazy { EncryptedPrefsAuthStore(appContext) }
    val appPreferences: AppPreferences by lazy { SharedPrefsAppPreferences(appContext) }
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

    val chapterExtractor: ChapterExtractor by lazy {
        ChapterExtractor(
            api = api,
            localStore = localStore,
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
            },
        )
    }
    val downloadController: EpisodeDownloadController
        get() = downloadManager

    val artworkRepository: MonochromeArtworkRepository by lazy {
        MonochromeArtworkRepository(
            artworkDir = File(appContext.filesDir, "artwork"),
            api = api,
            colorModeProvider = { appPreferences.nonEInkModeFlow.value },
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
        )
    }
    val playerController: PlayerController
        get() = audioPlayerController

    /**
     * Pre-warms Keystore/Tink, Room DB, disk cache directories, and OkHttp TLS on a background IO
     * thread so Application.onCreate() returns immediately on low-end Cortex-A53 E-Ink devices.
     */
    fun prewarmAsync() {
        appScope.launch(Dispatchers.IO) {
            val authWarm = launch { authStore }
            val dbWarm = launch {
                runCatching { database.openHelper.writableDatabase }
                localStore
            }
            val httpWarm = launch { baseHttpClient }
            appPreferences
            LauncherIconManager.apply(appContext, appPreferences.darkAppIconFlow.value)
            networkMonitor
            authWarm.join()
            dbWarm.join()
            httpWarm.join()
            api
            chapterExtractor
            downloadManager
            artworkRepository
            syncCoordinator
            if (authStore.isLoggedIn) {
                val headPodcastUuid = runCatching { localStore.getQueue().firstOrNull()?.podcastUuid }.getOrNull()
                if (!headPodcastUuid.isNullOrBlank()) {
                    artworkRepository.warmDiskCachedBitmapIfPresent(headPodcastUuid)
                }
            }
            audioPlayerController
        }
    }
}
