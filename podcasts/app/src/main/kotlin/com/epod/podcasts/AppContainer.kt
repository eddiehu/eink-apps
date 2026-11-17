package com.epod.podcasts

import android.content.Context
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

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val authStore: AuthStore = EncryptedPrefsAuthStore(appContext)
    val appPreferences: AppPreferences = SharedPrefsAppPreferences(appContext)
    val networkMonitor: NetworkMonitor = AndroidNetworkMonitor(appContext)

    val database: PodcastsDatabase = PodcastsDatabase.build(appContext)
    val localStore: PodcastLocalStore = RoomPodcastLocalStore(database)

    private val apiClient = PocketCastsApiClient(authStore = authStore)
    val api: PocketCastsApi = apiClient

    val chapterExtractor = ChapterExtractor(
        api = api,
        localStore = localStore,
    )

    val downloadManager = EpisodeDownloadManager(
        episodesDir = File(appContext.filesDir, "episodes"),
        localStore = localStore,
        appPreferences = appPreferences,
        networkMonitor = networkMonitor,
        httpClient = PocketCastsApiClient.defaultBaseHttpClient(),
        scope = appScope,
        onEpisodeDownloaded = { episodeUuid, audioFile ->
            chapterExtractor.extractEmbeddedFromAudioFile(episodeUuid, audioFile)
        },
    )
    val downloadController: EpisodeDownloadController = downloadManager

    val artworkRepository = MonochromeArtworkRepository(
        artworkDir = File(appContext.filesDir, "artwork"),
        api = api,
    )

    val syncCoordinator = SyncCoordinator(
        api = api,
        authStore = authStore,
        localStore = localStore,
        appPreferences = appPreferences,
        downloadController = downloadController,
        networkMonitor = networkMonitor,
        scope = appScope,
        artworkRepository = artworkRepository,
    )

    val audioPlayerController = AudioPlayerController(
        appContext = appContext,
        localStore = localStore,
        appPreferences = appPreferences,
        downloadController = downloadController,
        artworkRepository = artworkRepository,
        syncCoordinator = syncCoordinator,
        appScope = appScope,
    )
    val playerController: PlayerController = audioPlayerController
}
