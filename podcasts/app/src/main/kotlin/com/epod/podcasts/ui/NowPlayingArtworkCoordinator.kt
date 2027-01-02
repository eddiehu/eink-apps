package com.epod.podcasts.ui

import android.graphics.Bitmap
import com.epod.eink.system.NetworkMonitor
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.playback.PlayerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.sync.SyncCoordinator
import com.epod.podcasts.data.sync.SyncStatus

/**
 * Owns Now Playing cover bitmap loading, disk-cache version reloads, network/sync retries,
 * and 7-day background artwork revalidation for [PodcastsViewModel].
 */
internal class NowPlayingArtworkCoordinator(
    private val authStore: AuthStore,
    private val appPreferences: AppPreferences,
    private val syncCoordinator: SyncCoordinator,
    private val playerController: PlayerController,
    private val cachedArtworkLookup: (podcastUuid: String) -> Bitmap?,
    private val artworkLoader: suspend (podcastUuid: String, fallbackUrl: String?) -> Bitmap?,
    private val cachedThumbnailLookup: (podcastUuid: String) -> Bitmap?,
    private val thumbnailLoader: suspend (podcastUuid: String, fallbackUrl: String?) -> Bitmap?,
    private val artworkVersionFlow: StateFlow<Long>,
    private val artworkRevalidator: suspend (podcastUuid: String, fallbackUrl: String?, force: Boolean) -> Boolean,
    private val networkMonitor: NetworkMonitor?,
    private val scope: CoroutineScope,
) {
    private data class ArtworkLoadKey(
        val podcastUuid: String,
        val fallbackArtUrl: String?,
        val nonEInkMode: Boolean,
        val retryNonce: Long,
    )

    private data class ActiveArtworkRequest(
        val podcastUuid: String,
        val fallbackArtUrl: String?,
        val isLoggedIn: Boolean,
        val nonEInkMode: Boolean,
        val retryNonce: Long,
    )

    private val initialPodcastUuid: String =
        playerController.playbackStateFlow.value.podcastUuid
            .ifBlank { syncCoordinator.nowPlayingFlow.value?.podcastUuid.orEmpty() }
    private val initialArtworkBitmap: Bitmap? =
        if (initialPodcastUuid.isNotBlank()) cachedArtworkLookup(initialPodcastUuid) else null

    private val _artworkBitmap = MutableStateFlow<Pair<String, Bitmap?>>(
        initialPodcastUuid to initialArtworkBitmap,
    )
    val artworkBitmapFlow: StateFlow<Bitmap?> = _artworkBitmap
        .map { it.second }
        .stateIn(scope, SharingStarted.Eagerly, initialArtworkBitmap)

    private val _artworkRetryNonce = MutableStateFlow(0L)
    private var loadedArtworkPodcastUuid: String? =
        if (initialArtworkBitmap != null) initialPodcastUuid else null
    private var loadedArtworkColorMode: Boolean = appPreferences.nonEInkModeFlow.value
    private var inFlightArtworkKey: ArtworkLoadKey? = null
    private var artworkLoadJob: Job? = null
    private var artworkRevalidateJob: Job? = null
    private var lastRevalidatedNowPlayingPodcastUuid: String? = null

    fun start() {
        scope.launch {
            combine(
                playerController.playbackStateFlow,
                syncCoordinator.nowPlayingFlow,
                authStore.sessionFlow,
                appPreferences.nonEInkModeFlow,
                _artworkRetryNonce,
            ) { playback, queueHead, session, nonEInkMode, retryNonce ->
                val podcastUuid = playback.podcastUuid.ifBlank { queueHead?.podcastUuid.orEmpty() }
                val fallbackArtUrl = queueHead?.takeIf { it.podcastUuid == podcastUuid }?.artworkUrl
                ActiveArtworkRequest(
                    podcastUuid = podcastUuid,
                    fallbackArtUrl = fallbackArtUrl,
                    isLoggedIn = session != null,
                    nonEInkMode = nonEInkMode,
                    retryNonce = retryNonce,
                )
            }.distinctUntilChanged().collect { req ->
                if (!req.isLoggedIn || req.podcastUuid.isBlank()) {
                    reset()
                    return@collect
                }
                val podcastUuid = req.podcastUuid
                val fallbackArtUrl = req.fallbackArtUrl
                val nonEInkMode = req.nonEInkMode
                val retryNonce = req.retryNonce

                if (lastRevalidatedNowPlayingPodcastUuid != null &&
                    lastRevalidatedNowPlayingPodcastUuid != podcastUuid
                ) {
                    artworkRevalidateJob?.cancel()
                    artworkRevalidateJob = null
                    lastRevalidatedNowPlayingPodcastUuid = null
                }
                val alreadyLoaded = podcastUuid == loadedArtworkPodcastUuid && nonEInkMode == loadedArtworkColorMode
                if (!alreadyLoaded) {
                    val requestKey = ArtworkLoadKey(
                        podcastUuid = podcastUuid,
                        fallbackArtUrl = fallbackArtUrl,
                        nonEInkMode = nonEInkMode,
                        retryNonce = retryNonce,
                    )
                    if (requestKey != inFlightArtworkKey || artworkLoadJob?.isActive != true) {
                        artworkLoadJob?.cancel()
                        inFlightArtworkKey = requestKey
                        val cachedBmp = cachedArtworkLookup(podcastUuid)
                        if (cachedBmp != null) {
                            inFlightArtworkKey = null
                            loadedArtworkPodcastUuid = podcastUuid
                            loadedArtworkColorMode = nonEInkMode
                            _artworkBitmap.value = podcastUuid to cachedBmp
                            scheduleNowPlayingArtworkRevalidation(podcastUuid, fallbackArtUrl)
                        } else {
                            loadedArtworkPodcastUuid = null
                            _artworkBitmap.value = podcastUuid to null
                            artworkLoadJob = scope.launch {
                                val bmp = runCatchingNonCancellable {
                                    artworkLoader(podcastUuid, fallbackArtUrl)
                                }.getOrNull()
                                if (inFlightArtworkKey == requestKey) {
                                    inFlightArtworkKey = null
                                    if (bmp != null) {
                                        loadedArtworkPodcastUuid = podcastUuid
                                        loadedArtworkColorMode = nonEInkMode
                                        scheduleNowPlayingArtworkRevalidation(podcastUuid, fallbackArtUrl)
                                    } else {
                                        loadedArtworkPodcastUuid = null
                                    }
                                    _artworkBitmap.value = podcastUuid to bmp
                                }
                            }
                        }
                    }
                } else {
                    scheduleNowPlayingArtworkRevalidation(podcastUuid, fallbackArtUrl)
                }
            }
        }

        // Reload Now Playing cover bitmap whenever an existing disk entry is replaced by modified bytes.
        scope.launch {
            artworkVersionFlow.drop(1).collect {
                if (authStore.isLoggedIn) {
                    loadedArtworkPodcastUuid = null
                    _artworkRetryNonce.update { it + 1L }
                }
            }
        }

        // Retry missing artwork automatically when connectivity recovers or sync succeeds.
        networkMonitor?.let { monitor ->
            scope.launch {
                monitor.networkStateFlow.drop(1).collect { state ->
                    if (state.isConnected) {
                        retryMissingArtworkIfNeeded()
                    }
                }
            }
        }

        scope.launch {
            syncCoordinator.syncStatusFlow.drop(1).collect { status ->
                if (status is SyncStatus.Synced) {
                    retryMissingArtworkIfNeeded()
                }
            }
        }
    }

    fun reset() {
        artworkLoadJob?.cancel()
        artworkLoadJob = null
        artworkRevalidateJob?.cancel()
        artworkRevalidateJob = null
        lastRevalidatedNowPlayingPodcastUuid = null
        inFlightArtworkKey = null
        loadedArtworkPodcastUuid = null
        _artworkBitmap.value = "" to null
    }

    fun retryMissingArtworkIfNeeded() {
        if (!authStore.isLoggedIn || artworkLoadJob?.isActive == true) return
        val playback = playerController.playbackStateFlow.value
        val queueHead = syncCoordinator.nowPlayingFlow.value
        val podcastUuid = playback.podcastUuid.ifBlank { queueHead?.podcastUuid.orEmpty() }
        if (podcastUuid.isBlank()) return
        val currentColorMode = appPreferences.nonEInkModeFlow.value
        val alreadyLoaded = podcastUuid == loadedArtworkPodcastUuid &&
            currentColorMode == loadedArtworkColorMode
        if (!alreadyLoaded) {
            _artworkRetryNonce.update { it + 1L }
        }
    }

    fun peekCachedThumbnailOrNull(podcastUuid: String): Bitmap? =
        if (authStore.isLoggedIn) cachedThumbnailLookup(podcastUuid) else null

    fun peekCachedArtwork(podcastUuid: String): Bitmap? =
        if (authStore.isLoggedIn) cachedArtworkLookup(podcastUuid) ?: cachedThumbnailLookup(podcastUuid) else null

    suspend fun loadThumbnailBitmap(podcastUuid: String, fallbackUrl: String?): Bitmap? {
        if (!authStore.isLoggedIn) return null
        return thumbnailLoader(podcastUuid, fallbackUrl)
    }

    suspend fun loadArtworkBitmap(podcastUuid: String, fallbackUrl: String?): Bitmap? {
        if (!authStore.isLoggedIn) return null
        return artworkLoader(podcastUuid, fallbackUrl)
    }

    private fun scheduleNowPlayingArtworkRevalidation(
        podcastUuid: String,
        fallbackArtUrl: String?,
    ) {
        if (!authStore.isLoggedIn || podcastUuid.isBlank()) return
        if (podcastUuid == lastRevalidatedNowPlayingPodcastUuid) return
        lastRevalidatedNowPlayingPodcastUuid = podcastUuid
        artworkRevalidateJob?.cancel()
        artworkRevalidateJob = scope.launch {
            runCatchingNonCancellable {
                artworkRevalidator(podcastUuid, fallbackArtUrl, false)
            }
        }
    }

    private inline fun <T> runCatchingNonCancellable(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }
}
