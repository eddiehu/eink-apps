package com.epod.podcasts.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import com.epod.podcasts.api.PocketCastsApiClient
import com.epod.common.isLocalOrPrivateHost
import com.epod.common.isLoopbackHost
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.MonochromeArtworkRepository
import com.epod.podcasts.data.PlaybackSyncBridge
import com.epod.podcasts.data.PodcastLocalStore
import com.epod.podcasts.data.QueueCandidate
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncCoordinator
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

data class PlaybackState(
    val episodeUuid: String? = null,
    val podcastUuid: String = "",
    val podcastTitle: String = "",
    val episodeTitle: String = "",
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val isUsingLocalFile: Boolean = false,
    val errorMessage: String? = null,
)

interface PlayerController {
    val playbackStateFlow: StateFlow<PlaybackState>

    fun play()
    fun pause()
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun seekRelative(deltaMs: Long)
    fun skipBack15s() = seekRelative(-SKIP_BACK_INCREMENT_MS)
    fun skipForward30s() = seekRelative(SKIP_FORWARD_INCREMENT_MS)
    fun setPlaybackSpeed(speed: Float)

    suspend fun readCurrentPositionMs(): Long
    suspend fun playEpisode(episodeUuid: String)
    suspend fun playFeedEpisode(episode: FeedEpisodeEntity)
    suspend fun playNext(episode: QueuedEpisodeEntity): Boolean
    suspend fun playFeedEpisodeNext(episode: FeedEpisodeEntity): Boolean
    suspend fun playLast(episode: QueuedEpisodeEntity): Boolean
    suspend fun playFeedEpisodeLast(episode: FeedEpisodeEntity): Boolean
    suspend fun playCandidateNow(candidate: QueueCandidate, startPositionMs: Long? = null): Boolean = false
    suspend fun playCandidateNext(candidate: QueueCandidate): Boolean = false
    suspend fun playCandidateLast(candidate: QueueCandidate): Boolean = false
    suspend fun markCandidatePlayed(candidate: QueueCandidate, autoPlayNext: Boolean = true): Boolean = false
    suspend fun markCandidateUnplayed(candidate: QueueCandidate): Boolean = false
    suspend fun moveUpNextEpisodeBy(episodeUuid: String, delta: Int): Boolean = false
    suspend fun reorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String? = null): Boolean = false
    suspend fun removeFromUpNext(episodeUuid: String): Boolean
    suspend fun markCurrentPlayed(autoPlayNext: Boolean = true)
    fun onEpisodeDownloaded(episodeUuid: String) {}

    companion object {
        const val SKIP_BACK_INCREMENT_MS = 15_000L
        const val SKIP_FORWARD_INCREMENT_MS = 30_000L
    }
}

internal data class PlayerMediaRequest(
    val mediaId: String,
    val uri: String,
    val title: String,
    val podcastTitle: String,
    val artworkBytes: ByteArray? = null,
)

internal interface MediaPlayerAdapter {
    val isPlaying: Boolean
    val playWhenReady: Boolean
    val playbackState: Int
    val currentPositionMs: Long
    val durationMs: Long
    val playbackSpeed: Float
    val mediaItemCount: Int

    fun setListener(listener: Listener?)
    fun setPlaybackSpeed(speed: Float)
    fun setWakeMode(wakeMode: Int) {}
    fun setMediaItem(item: PlayerMediaRequest, startPositionMs: Long)
    fun updateMediaMetadata(item: PlayerMediaRequest)
    fun prepare()
    fun play()
    fun pause()
    fun stop()
    fun clearMediaItems()
    fun seekTo(positionMs: Long)
    fun release()

    interface Listener {
        fun onIsPlayingChanged(isPlaying: Boolean)
        fun onPlaybackStateChanged(playbackState: Int)
        fun onPlayerError(message: String)
        fun onExternalPositionDiscontinuity(newPositionMs: Long) {}
    }
}

internal class ExoPlayerAdapter(
    val exoPlayer: ExoPlayer,
) : MediaPlayerAdapter {

    private var listener: MediaPlayerAdapter.Listener? = null
    private var internalSeekDepth: Int = 0

    private val exoListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            listener?.onIsPlayingChanged(isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            listener?.onPlaybackStateChanged(playbackState)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK && internalSeekDepth == 0) {
                listener?.onExternalPositionDiscontinuity(newPosition.positionMs.coerceAtLeast(0L))
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            listener?.onPlayerError(error.localizedMessage ?: "Playback error")
        }
    }

    init {
        exoPlayer.addListener(exoListener)
    }

    override val isPlaying: Boolean
        get() = exoPlayer.isPlaying

    override val playWhenReady: Boolean
        get() = exoPlayer.playWhenReady

    override val playbackState: Int
        get() = exoPlayer.playbackState

    override val currentPositionMs: Long
        get() = exoPlayer.currentPosition

    override val durationMs: Long
        get() = exoPlayer.duration

    override val playbackSpeed: Float
        get() = exoPlayer.playbackParameters.speed

    override val mediaItemCount: Int
        get() = exoPlayer.mediaItemCount

    override fun setListener(listener: MediaPlayerAdapter.Listener?) {
        this.listener = listener
    }

    override fun setPlaybackSpeed(speed: Float) {
        exoPlayer.playbackParameters = PlaybackParameters(speed)
    }

    override fun setWakeMode(wakeMode: Int) {
        exoPlayer.setWakeMode(wakeMode)
    }

    override fun setMediaItem(item: PlayerMediaRequest, startPositionMs: Long) {
        internalSeekDepth++
        try {
            exoPlayer.setMediaItem(buildMediaItem(item), startPositionMs)
        } finally {
            internalSeekDepth--
        }
    }

    override fun updateMediaMetadata(item: PlayerMediaRequest) {
        if (exoPlayer.mediaItemCount == 0) return
        val current = exoPlayer.getMediaItemAt(0)
        if (current.mediaId != item.mediaId) return
        val updated = current.buildUpon()
            .setMediaMetadata(buildMediaMetadata(item))
            .build()
        exoPlayer.replaceMediaItem(0, updated)
    }

    override fun prepare() {
        exoPlayer.prepare()
    }

    override fun play() {
        exoPlayer.play()
    }

    override fun pause() {
        exoPlayer.pause()
    }

    override fun stop() {
        exoPlayer.stop()
    }

    override fun clearMediaItems() {
        exoPlayer.clearMediaItems()
    }

    override fun seekTo(positionMs: Long) {
        internalSeekDepth++
        try {
            exoPlayer.seekTo(positionMs)
        } finally {
            internalSeekDepth--
        }
    }

    override fun release() {
        listener = null
        exoPlayer.removeListener(exoListener)
        exoPlayer.release()
    }

    companion object {
        internal fun buildMediaItem(item: PlayerMediaRequest): MediaItem {
            return MediaItem.Builder()
                .setMediaId(item.mediaId)
                .setUri(Uri.parse(item.uri))
                .setMediaMetadata(buildMediaMetadata(item))
                .build()
        }

        internal fun buildMediaMetadata(item: PlayerMediaRequest): MediaMetadata {
            val builder = MediaMetadata.Builder()
                .setTitle(item.title)
                .setArtist(item.podcastTitle)
                .setAlbumTitle(item.podcastTitle)
            val safeArtwork = AudioPlayerController.sanitizeMediaMetadataArtworkBytes(item.artworkBytes)
            if (safeArtwork != null) {
                builder.setArtworkData(safeArtwork, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            }
            return builder.build()
        }
    }
}

class AudioPlayerController internal constructor(
    private val appContext: Context?,
    private val localStore: PodcastLocalStore,
    private val appPreferences: AppPreferences,
    private val downloadController: EpisodeDownloadController,
    private val artworkRepository: MonochromeArtworkRepository,
    private val syncCoordinator: SyncCoordinator,
    private val appScope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val playerFactory: (() -> MediaPlayerAdapter)? = null,
    private val serviceStarter: (() -> Unit)? = null,
    private val isLoggedInProvider: () -> Boolean = { true },
    private val httpClientProvider: () -> OkHttpClient = { PocketCastsApiClient.defaultBaseHttpClient() },
) : PlayerController, PlaybackSyncBridge {

    constructor(
        appContext: Context,
        localStore: PodcastLocalStore,
        appPreferences: AppPreferences,
        downloadController: EpisodeDownloadController,
        artworkRepository: MonochromeArtworkRepository,
        syncCoordinator: SyncCoordinator,
        appScope: CoroutineScope,
        isLoggedInProvider: () -> Boolean = { true },
        httpClientProvider: () -> OkHttpClient = { PocketCastsApiClient.defaultBaseHttpClient() },
    ) : this(
        appContext = appContext,
        localStore = localStore,
        appPreferences = appPreferences,
        downloadController = downloadController,
        artworkRepository = artworkRepository,
        syncCoordinator = syncCoordinator,
        appScope = appScope,
        mainDispatcher = Dispatchers.Main.immediate,
        ioDispatcher = Dispatchers.IO,
        isLoggedInProvider = isLoggedInProvider,
        httpClientProvider = httpClientProvider,
    )

    private var exoPlayer: ExoPlayer? = null
    private var mediaPlayer: MediaPlayerAdapter? = null
    private var audioFocusManager: PodcastAudioFocusManager? = null
    private var checkpointJob: Job? = null
    private var prepareJob: Job? = null
    private var artworkUpdateJob: Job? = null
    private var prepareToken: Long = 0L
    private var playActionGeneration: Long = 0L
    private var lastRemoteFlushEpochMs: Long = 0L
    private var loadedEpisodeUuid: String? = null
    private var pendingAutoPlay: Boolean = false
    private var pendingSeekPositionMs: Long? = null
    private var suppressPausePersistence: Boolean = false
    private var lastFlushedOutgoingSnapshot: Triple<String, Long, Long>? = null
    private var corruptLocalFallbackAttemptedForUuid: String? = null
    private val pendingPersistJobs = java.util.concurrent.CopyOnWriteArraySet<Job>()

    private val _playbackStateFlow = MutableStateFlow(
        PlaybackState(playbackSpeed = appPreferences.playbackSpeedFlow.value),
    )
    override val playbackStateFlow: StateFlow<PlaybackState> = _playbackStateFlow.asStateFlow()

    private val adapterListener = object : MediaPlayerAdapter.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val player = mediaPlayer ?: return
            syncSnapshotFromPlayer(player)
            if (isPlaying) {
                startCheckpointLoop()
            } else {
                stopCheckpointLoop()
                if (!suppressPausePersistence && !player.playWhenReady && player.playbackState != Player.STATE_ENDED) {
                    val snapshotUuid = loadedEpisodeUuid
                    val posMs = player.currentPositionMs.coerceAtLeast(0L)
                    val durMs = effectiveDurationMs(player)
                    launchPersistProgress(
                        uuid = snapshotUuid,
                        posMs = posMs,
                        durMs = durMs,
                        flushRemote = true,
                    )
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val player = mediaPlayer ?: return
            syncSnapshotFromPlayer(player)
            if (playbackState == Player.STATE_ENDED) {
                val finishedUuid = loadedEpisodeUuid ?: return
                stopCheckpointLoop()
                appScope.launch(mainDispatcher) {
                    syncCoordinator.markPlayedAndAdvance(finishedUuid, autoPlayNext = true)
                }
            }
        }

        override fun onExternalPositionDiscontinuity(newPositionMs: Long) {
            val player = mediaPlayer ?: return
            val clamped = newPositionMs.coerceAtLeast(0L)
            syncSnapshotFromPlayer(player, overridePositionMs = clamped)
            if (!suppressPausePersistence) {
                if (isLoggedInProvider()) {
                    syncCoordinator.recordLocalInteraction()
                }
                val snapshotUuid = loadedEpisodeUuid
                val durMs = effectiveDurationMs(player)
                launchPersistProgress(
                    uuid = snapshotUuid,
                    posMs = clamped,
                    durMs = durMs,
                    flushRemote = true,
                )
            }
        }

        override fun onPlayerError(message: String) {
            stopCheckpointLoop()
            val prevState = _playbackStateFlow.value
            val player = mediaPlayer
            val uuid = loadedEpisodeUuid
            val wasUsingLocal = prevState.isUsingLocalFile
            val shouldResumePlay = pendingAutoPlay || prevState.isPlaying || prevState.isBuffering || (player?.playWhenReady == true)
            val resumePosMs = prevState.positionMs.coerceAtLeast(0L)
            _playbackStateFlow.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    errorMessage = message,
                )
            }
            if (player != null && uuid != null) {
                if (wasUsingLocal && corruptLocalFallbackAttemptedForUuid != uuid) {
                    corruptLocalFallbackAttemptedForUuid = uuid
                    appScope.launch(mainDispatcher) {
                        recoverFromCorruptLocalFile(
                            player = player,
                            episodeUuid = uuid,
                            resumePosMs = resumePosMs,
                            shouldAutoPlay = shouldResumePlay,
                        )
                    }
                } else if (!wasUsingLocal) {
                    appScope.launch(mainDispatcher) {
                        maybeUpgradeToLocalFile(player, targetPositionMs = null)
                    }
                }
            }
        }
    }

    init {
        syncCoordinator.playbackBridge = this

        // Hydrate initial index-0 episode metadata from local DB on launch without auto-playing.
        if (isLoggedInProvider()) {
            appScope.launch(mainDispatcher) {
                if (!isLoggedInProvider()) return@launch
                val initialHead = withContext(ioDispatcher) {
                    if (!isLoggedInProvider()) null else localStore.getQueue().firstOrNull()
                }
                if (initialHead != null &&
                    loadedEpisodeUuid == null &&
                    prepareJob?.isActive != true &&
                    isLoggedInProvider()
                ) {
                    startEpisodePrepareOnMain(
                        episode = initialHead,
                        autoPlay = pendingAutoPlay,
                        initialSeekPositionMs = pendingSeekPositionMs,
                    )
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun getOrCreateExoPlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        val ctx = checkNotNull(appContext) { "Context required for ExoPlayer creation" }

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val streamDataSourceFactory = OkHttpStreamDataSource.Factory(
            callFactory = httpClientProvider(),
            userAgent = PocketCastsApiClient.USER_AGENT,
        )
        val mediaSourceFactory = DefaultMediaSourceFactory(
            DefaultDataSource.Factory(ctx, streamDataSourceFactory),
        )

        val created = ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(PlayerController.SKIP_BACK_INCREMENT_MS)
            .setSeekForwardIncrementMs(PlayerController.SKIP_FORWARD_INCREMENT_MS)
            .build()

        created.playbackParameters = PlaybackParameters(appPreferences.playbackSpeedFlow.value)
        audioFocusManager?.release()
        audioFocusManager = PodcastAudioFocusManager(ctx, created)
        exoPlayer = created
        if (mediaPlayer == null) {
            mediaPlayer = ExoPlayerAdapter(created).also { it.setListener(adapterListener) }
        }
        return created
    }

    private fun getOrCreatePlayer(): MediaPlayerAdapter {
        mediaPlayer?.let { return it }
        val created = playerFactory?.invoke()?.also {
            it.setPlaybackSpeed(appPreferences.playbackSpeedFlow.value)
        } ?: ExoPlayerAdapter(getOrCreateExoPlayer())
        created.setListener(adapterListener)
        mediaPlayer = created
        return created
    }

    internal fun isPreparingEpisode(): Boolean = prepareJob?.isActive == true

    internal fun isPreparingWithAutoPlay(): Boolean =
        prepareJob?.isActive == true && pendingAutoPlay

    internal fun onDirectSessionPlayStarting() {
        pendingAutoPlay = true
        _playbackStateFlow.update { it.copy(errorMessage = null) }
        invokeServiceStarter()
        syncCoordinator.onPlaybackResumeRequested(loadedEpisodeUuid)
    }

    @OptIn(UnstableApi::class)
    internal suspend fun resolvePlaybackResumptionTarget(): MediaSession.MediaItemsWithStartPosition? =
        withContext(mainDispatcher) {
            if (!isLoggedInProvider()) return@withContext null
            val playGenAtStart = playActionGeneration

            val candidateUuid = loadedEpisodeUuid
            val episode = withContext(ioDispatcher) {
                if (!isLoggedInProvider()) return@withContext null
                if (candidateUuid != null) {
                    localStore.getEpisode(candidateUuid) ?: localStore.getQueue().firstOrNull()
                } else {
                    localStore.getQueue().firstOrNull()
                }
            } ?: return@withContext null
            if (!isLoggedInProvider() || playGenAtStart != playActionGeneration) {
                return@withContext null
            }

            val localFile: File? = withContext(ioDispatcher) {
                downloadController.getLocalAudioFileIfReady(episode.uuid)
                    ?: episode.localAudioPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
            }
            if (!isLoggedInProvider() || playGenAtStart != playActionGeneration) {
                return@withContext null
            }

            val resolvedUri: String = when {
                localFile != null -> localFile.toURI().toString()
                episode.enclosureUrl.isBlank() -> return@withContext null
                !isValidStreamUrl(episode.enclosureUrl) -> return@withContext null
                else -> episode.enclosureUrl.trim()
            }

            val token = ++prepareToken
            prepareJob?.cancel()
            prepareJob = null
            artworkUpdateJob?.cancel()
            artworkUpdateJob = null
            stopCheckpointLoop()

            loadedEpisodeUuid = episode.uuid
            pendingAutoPlay = true
            pendingSeekPositionMs = null
            syncCoordinator.onPlaybackResumeRequested(episode.uuid)

            val fallbackDurationMs = episode.durationSec.coerceAtLeast(0L) * 1000L
            val rawPosMs = episode.playedUpToMs.coerceAtLeast(0L)
            val effectivePosMs = if (fallbackDurationMs > 0L) {
                rawPosMs.coerceIn(0L, fallbackDurationMs)
            } else {
                rawPosMs
            }

            val player = getOrCreatePlayer()
            player.setWakeMode(if (localFile != null) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
            player.setPlaybackSpeed(appPreferences.playbackSpeedFlow.value)
            _playbackStateFlow.value = PlaybackState(
                episodeUuid = episode.uuid,
                podcastUuid = episode.podcastUuid,
                podcastTitle = episode.podcastTitle,
                episodeTitle = episode.title,
                isPlaying = false,
                isBuffering = true,
                positionMs = effectivePosMs,
                durationMs = fallbackDurationMs,
                playbackSpeed = appPreferences.playbackSpeedFlow.value,
                isUsingLocalFile = localFile != null,
                errorMessage = null,
            )

            val cachedArtworkBytes = sanitizeMediaMetadataArtworkBytes(
                artworkRepository.getCachedPngBytesOrNull(episode.podcastUuid),
            )
            val mediaRequest = PlayerMediaRequest(
                mediaId = episode.uuid,
                uri = resolvedUri,
                title = episode.title,
                podcastTitle = episode.podcastTitle,
                artworkBytes = cachedArtworkBytes,
            )

            if (cachedArtworkBytes == null && episode.podcastUuid.isNotBlank()) {
                artworkUpdateJob = appScope.launch(mainDispatcher) {
                    val fetchedBytes = withContext(ioDispatcher) {
                        runCatching {
                            artworkRepository.getMediaMetadataArtworkBytes(episode.podcastUuid, episode.artworkUrl)
                        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                    }
                    val safeFetchedBytes = sanitizeMediaMetadataArtworkBytes(fetchedBytes)
                    if (safeFetchedBytes != null &&
                        token == prepareToken &&
                        loadedEpisodeUuid == episode.uuid
                    ) {
                        val currentPlayer = mediaPlayer
                        if (currentPlayer != null && currentPlayer.mediaItemCount > 0) {
                            currentPlayer.updateMediaMetadata(
                                mediaRequest.copy(artworkBytes = safeFetchedBytes),
                            )
                        }
                    }
                }
            }

            MediaSession.MediaItemsWithStartPosition(
                listOf(ExoPlayerAdapter.buildMediaItem(mediaRequest)),
                0,
                effectivePosMs,
            )
        }

    override fun play() {
        appScope.launch(mainDispatcher) {
            if (!isLoggedInProvider()) return@launch
            val playGenAtStart = playActionGeneration
            if (prepareJob?.isActive == true && loadedEpisodeUuid != null) {
                pendingAutoPlay = true
                _playbackStateFlow.update { it.copy(isBuffering = true, errorMessage = null) }
                syncCoordinator.onPlaybackResumeRequested(loadedEpisodeUuid)
                return@launch
            }

            val player = getOrCreatePlayer()
            if (player.mediaItemCount == 0) {
                pendingAutoPlay = true
                val head = withContext(ioDispatcher) {
                    if (!isLoggedInProvider()) return@withContext null
                    val currentUuid = loadedEpisodeUuid
                    if (currentUuid != null) {
                        localStore.getEpisode(currentUuid) ?: localStore.getQueue().firstOrNull()
                    } else {
                        localStore.getQueue().firstOrNull()
                    }
                }
                if (playGenAtStart != playActionGeneration) {
                    return@launch
                }
                if (!isLoggedInProvider()) {
                    pendingAutoPlay = false
                    return@launch
                }
                if (prepareJob?.isActive == true && loadedEpisodeUuid != null) {
                    if (pendingAutoPlay) {
                        _playbackStateFlow.update { it.copy(isBuffering = true, errorMessage = null) }
                    }
                    return@launch
                }
                val resumedPlayer = mediaPlayer ?: player
                if (resumedPlayer.mediaItemCount == 0) {
                    if (head != null) {
                        startEpisodePrepareOnMain(
                            episode = head,
                            autoPlay = pendingAutoPlay,
                            initialSeekPositionMs = pendingSeekPositionMs,
                        )
                        syncCoordinator.onPlaybackResumeRequested(head.uuid)
                    } else {
                        pendingAutoPlay = false
                    }
                    return@launch
                }
            }

            val activePlayer = mediaPlayer ?: player
            val tokenAtStart = prepareToken
            val uuidAtStart = loadedEpisodeUuid
            val upgraded = maybeUpgradeToLocalFile(activePlayer, targetPositionMs = null)
            if (!isLoggedInProvider() ||
                tokenAtStart != prepareToken ||
                loadedEpisodeUuid != uuidAtStart ||
                activePlayer !== mediaPlayer ||
                playGenAtStart != playActionGeneration
            ) {
                return@launch
            }
            if (!upgraded) {
                if (activePlayer.playbackState == Player.STATE_IDLE) {
                    val fallbackPos = _playbackStateFlow.value.positionMs.coerceAtLeast(0L)
                    if (abs(activePlayer.currentPositionMs - fallbackPos) > 1_000L) {
                        activePlayer.seekTo(fallbackPos)
                    }
                    _playbackStateFlow.update { it.copy(errorMessage = null) }
                    activePlayer.prepare()
                }
            }

            invokeServiceStarter()
            activePlayer.play()
            syncSnapshotFromPlayer(activePlayer)
            syncCoordinator.onPlaybackResumeRequested(loadedEpisodeUuid)
        }
    }

    override fun pause() {
        appScope.launch(mainDispatcher) {
            playActionGeneration++
            pendingAutoPlay = false
            audioFocusManager?.onExplicitPause()
            if (isLoggedInProvider()) {
                syncCoordinator.recordLocalInteraction()
            }
            if (prepareJob?.isActive == true) {
                _playbackStateFlow.update { it.copy(isPlaying = false, isBuffering = false) }
            }
            val player = mediaPlayer ?: return@launch
            player.pause()
            if (prepareJob?.isActive != true) {
                syncSnapshotFromPlayer(player)
            }
        }
    }

    override fun togglePlayPause() {
        appScope.launch(mainDispatcher) {
            val player = getOrCreatePlayer()
            val preparingToPlay = (prepareJob?.isActive == true && pendingAutoPlay) ||
                (player.mediaItemCount == 0 && pendingAutoPlay)
            if (preparingToPlay || isPlayerActiveOrBuffering(player)) {
                pause()
            } else {
                play()
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        appScope.launch(mainDispatcher) {
            if (!isLoggedInProvider()) return@launch
            seekToOnMain(positionMs)
        }
    }

    override fun seekRelative(deltaMs: Long) {
        appScope.launch(mainDispatcher) {
            if (!isLoggedInProvider()) return@launch
            val player = getOrCreatePlayer()
            val basePos = when {
                prepareJob?.isActive == true && pendingSeekPositionMs != null ->
                    pendingSeekPositionMs!!.coerceAtLeast(0L)
                player.mediaItemCount > 0 && prepareJob?.isActive != true ->
                    player.currentPositionMs.coerceAtLeast(0L)
                _playbackStateFlow.value.positionMs > 0L || loadedEpisodeUuid != null ->
                    _playbackStateFlow.value.positionMs.coerceAtLeast(0L)
                else -> {
                    val head = withContext(ioDispatcher) { localStore.getQueue().firstOrNull() }
                    head?.playedUpToMs?.coerceAtLeast(0L) ?: 0L
                }
            }
            seekToOnMain(basePos + deltaMs)
        }
    }

    private suspend fun seekToOnMain(positionMs: Long) {
        if (!isLoggedInProvider()) return
        syncCoordinator.recordLocalInteraction()
        val activeUuid = loadedEpisodeUuid
        if (prepareJob?.isActive == true && activeUuid != null) {
            val duration = _playbackStateFlow.value.durationMs
            val target = if (duration > 0L) {
                positionMs.coerceIn(0L, duration)
            } else {
                positionMs.coerceAtLeast(0L)
            }
            pendingSeekPositionMs = target
            _playbackStateFlow.update { it.copy(positionMs = target) }
            persistProgressForUuid(
                uuid = activeUuid,
                posMs = target,
                durMs = duration,
                flushRemote = true,
            )
            return
        }

        var player = getOrCreatePlayer()
        if (player.mediaItemCount == 0 && loadedEpisodeUuid == null) {
            val tokenAtStart = prepareToken
            val head = withContext(ioDispatcher) {
                if (!isLoggedInProvider()) null else localStore.getQueue().firstOrNull()
            } ?: return
            if (!isLoggedInProvider()) return
            val fallbackDurMs = head.durationSec.coerceAtLeast(0L) * 1000L
            val fallbackTarget = if (fallbackDurMs > 0L) {
                positionMs.coerceIn(0L, fallbackDurMs)
            } else {
                positionMs.coerceAtLeast(0L)
            }
            if (prepareJob?.isActive == true && loadedEpisodeUuid != null) {
                val currentUuid = loadedEpisodeUuid!!
                val dur = _playbackStateFlow.value.durationMs.takeIf { it > 0L } ?: fallbackDurMs
                val clampedTarget = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
                pendingSeekPositionMs = clampedTarget
                _playbackStateFlow.update { it.copy(positionMs = clampedTarget) }
                persistProgressForUuid(
                    uuid = currentUuid,
                    posMs = clampedTarget,
                    durMs = dur,
                    flushRemote = true,
                )
                return
            }
            player = mediaPlayer ?: player
            if (tokenAtStart != prepareToken && loadedEpisodeUuid == null && player.mediaItemCount == 0) {
                return
            }
            if (player.mediaItemCount == 0 && loadedEpisodeUuid == null) {
                startEpisodePrepareOnMain(
                    episode = head.copy(playedUpToMs = fallbackTarget),
                    autoPlay = pendingAutoPlay,
                    initialSeekPositionMs = fallbackTarget,
                )
                persistProgressForUuid(
                    uuid = head.uuid,
                    posMs = fallbackTarget,
                    durMs = fallbackDurMs,
                    flushRemote = true,
                )
                return
            }
        }

        val duration = effectiveDurationMs(player)
        val target = if (duration > 0L) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }

        val tokenAtStart = prepareToken
        val uuidAtStart = loadedEpisodeUuid
        if (player.mediaItemCount > 0) {
            val upgraded = maybeUpgradeToLocalFile(player, targetPositionMs = target)
            if (!isLoggedInProvider() ||
                tokenAtStart != prepareToken ||
                loadedEpisodeUuid != uuidAtStart ||
                player !== mediaPlayer
            ) {
                return
            }
            if (!upgraded) {
                player.seekTo(target)
            }
            syncSnapshotFromPlayer(player, overridePositionMs = target)
        } else {
            _playbackStateFlow.update { it.copy(positionMs = target) }
        }
        persistProgressForUuid(
            uuid = loadedEpisodeUuid,
            posMs = target,
            durMs = duration,
            flushRemote = true,
        )
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        appPreferences.setPlaybackSpeed(clamped)
        appScope.launch(mainDispatcher) {
            mediaPlayer?.setPlaybackSpeed(clamped)
            _playbackStateFlow.update { it.copy(playbackSpeed = clamped) }
        }
    }

    override suspend fun readCurrentPositionMs(): Long = withContext(mainDispatcher) {
        val player = mediaPlayer ?: return@withContext _playbackStateFlow.value.positionMs
        if (player.mediaItemCount == 0) {
            return@withContext _playbackStateFlow.value.positionMs
        }
        val pos = player.currentPositionMs.coerceAtLeast(0L)
        _playbackStateFlow.update {
            it.copy(
                positionMs = pos,
                durationMs = effectiveDurationMs(player),
            )
        }
        pos
    }

    override suspend fun playEpisode(episodeUuid: String) {
        syncCoordinator.playEpisode(episodeUuid)
    }

    override suspend fun playFeedEpisode(episode: FeedEpisodeEntity) {
        syncCoordinator.playFeedEpisode(episode)
    }

    override suspend fun playNext(episode: QueuedEpisodeEntity): Boolean =
        syncCoordinator.playNext(episode)

    override suspend fun playFeedEpisodeNext(episode: FeedEpisodeEntity): Boolean =
        syncCoordinator.playFeedEpisodeNext(episode)

    override suspend fun playLast(episode: QueuedEpisodeEntity): Boolean =
        syncCoordinator.playLast(episode)

    override suspend fun playFeedEpisodeLast(episode: FeedEpisodeEntity): Boolean =
        syncCoordinator.playFeedEpisodeLast(episode)

    override suspend fun playCandidateNow(candidate: QueueCandidate, startPositionMs: Long?): Boolean =
        syncCoordinator.playCandidateNow(candidate, startPositionMs = startPositionMs)

    override suspend fun playCandidateNext(candidate: QueueCandidate): Boolean =
        syncCoordinator.playCandidateNext(candidate)

    override suspend fun playCandidateLast(candidate: QueueCandidate): Boolean =
        syncCoordinator.playCandidateLast(candidate)

    override suspend fun markCandidatePlayed(candidate: QueueCandidate, autoPlayNext: Boolean): Boolean =
        syncCoordinator.markCandidatePlayed(candidate, autoPlayNext = autoPlayNext)

    override suspend fun markCandidateUnplayed(candidate: QueueCandidate): Boolean =
        syncCoordinator.markCandidateUnplayed(candidate)

    override suspend fun moveUpNextEpisodeBy(episodeUuid: String, delta: Int): Boolean =
        syncCoordinator.moveUpNextEpisodeBy(episodeUuid, delta)

    override suspend fun reorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String?): Boolean =
        syncCoordinator.reorderUpNext(orderedTailUuids, expectedHeadUuid)

    override suspend fun removeFromUpNext(episodeUuid: String): Boolean =
        syncCoordinator.removeFromUpNext(episodeUuid)

    override suspend fun markCurrentPlayed(autoPlayNext: Boolean) {
        val currentUuid = _playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.queueFlow.value.firstOrNull()?.uuid
            ?: localStore.getQueue().firstOrNull()?.uuid
            ?: return
        syncCoordinator.markPlayedAndAdvance(currentUuid, autoPlayNext = autoPlayNext)
    }

    override fun onEpisodeDownloaded(episodeUuid: String) {
        if (episodeUuid.isBlank()) return
        appScope.launch(mainDispatcher) {
            if (!isLoggedInProvider()) return@launch
            if (loadedEpisodeUuid != episodeUuid || _playbackStateFlow.value.isUsingLocalFile) return@launch
            if (prepareJob?.isActive == true) return@launch
            val player = mediaPlayer ?: return@launch
            if (player.mediaItemCount == 0 || isPlayerActiveOrBuffering(player)) return@launch
            maybeUpgradeToLocalFile(player, targetPositionMs = null)
        }
    }

    // =========================================================================
    // PlaybackSyncBridge Implementation
    // =========================================================================

    override fun isActivelyPlaying(episodeUuid: String): Boolean {
        val state = _playbackStateFlow.value
        return (state.isPlaying || state.isBuffering) && state.episodeUuid == episodeUuid
    }

    override suspend fun flushActiveEpisodeProgress(onlyIfLoadedUuid: String?) {
        withContext(mainDispatcher) {
            val uuid = loadedEpisodeUuid ?: return@withContext
            if (onlyIfLoadedUuid != null && uuid != onlyIfLoadedUuid) return@withContext
            val player = mediaPlayer
            val (posMs, durMs) = when {
                prepareJob?.isActive == true -> {
                    val pendingPos = pendingSeekPositionMs ?: _playbackStateFlow.value.positionMs
                    pendingPos.coerceAtLeast(0L) to _playbackStateFlow.value.durationMs
                }
                player != null && player.mediaItemCount > 0 -> {
                    player.currentPositionMs.coerceAtLeast(0L) to effectiveDurationMs(player)
                }
                else -> return@withContext
            }
            lastFlushedOutgoingSnapshot = Triple(uuid, posMs, durMs)
            persistProgressForUuid(
                uuid = uuid,
                posMs = posMs,
                durMs = durMs,
                flushRemote = false,
            )
        }
    }

    override suspend fun onActiveEpisodeChanged(
        episode: QueuedEpisodeEntity?,
        autoPlay: Boolean,
        flushOutgoing: Boolean,
        initialSeekPositionMs: Long?,
    ) {
        withContext(mainDispatcher) {
            playActionGeneration++
            if (episode == null) {
                prepareToken++
                prepareJob?.cancel()
                prepareJob = null
                pendingAutoPlay = false
                pendingSeekPositionMs = null
                lastFlushedOutgoingSnapshot = null
                corruptLocalFallbackAttemptedForUuid = null
                artworkUpdateJob?.cancel()
                artworkUpdateJob = null
                stopCheckpointLoop()
                cancelPendingPersistJobs()
                suppressPausePersistence = true
                try {
                    mediaPlayer?.stop()
                    mediaPlayer?.clearMediaItems()
                } finally {
                    suppressPausePersistence = false
                }
                loadedEpisodeUuid = null
                _playbackStateFlow.value = PlaybackState(
                    playbackSpeed = appPreferences.playbackSpeedFlow.value,
                )
                return@withContext
            }
            if (!isLoggedInProvider()) return@withContext
            startEpisodePrepareOnMain(
                episode = episode,
                autoPlay = autoPlay,
                initialSeekPositionMs = initialSeekPositionMs,
                flushOutgoing = flushOutgoing,
            )
        }
    }

    override suspend fun onRemotePositionUpdated(
        episodeUuid: String,
        positionMs: Long,
        forceWhilePlaying: Boolean,
    ) {
        withContext(mainDispatcher) {
            val player = mediaPlayer
            val canSeek = loadedEpisodeUuid == episodeUuid &&
                (forceWhilePlaying || player?.let(::isPlayerActiveOrBuffering) != true)
            if (canSeek) {
                val clamped = positionMs.coerceAtLeast(0L)
                if (prepareJob?.isActive == true) {
                    pendingSeekPositionMs = clamped
                }
                if (player != null && player.mediaItemCount > 0) {
                    val shouldSeekPlayer = player.playbackState == Player.STATE_IDLE ||
                        abs(player.currentPositionMs - clamped) > 1_000L
                    if (shouldSeekPlayer) {
                        player.seekTo(clamped)
                    }
                }
                _playbackStateFlow.update { it.copy(positionMs = clamped) }
            }
        }
    }

    fun release() {
        prepareToken++
        playActionGeneration++
        prepareJob?.cancel()
        prepareJob = null
        pendingAutoPlay = false
        pendingSeekPositionMs = null
        lastFlushedOutgoingSnapshot = null
        corruptLocalFallbackAttemptedForUuid = null
        artworkUpdateJob?.cancel()
        artworkUpdateJob = null
        stopCheckpointLoop()
        cancelPendingPersistJobs()
        audioFocusManager?.release()
        audioFocusManager = null
        mediaPlayer?.release()
        mediaPlayer = null
        exoPlayer = null
    }

    // =========================================================================
    // Internal Media3 Wiring
    // =========================================================================

    private fun startEpisodePrepareOnMain(
        episode: QueuedEpisodeEntity,
        autoPlay: Boolean,
        initialSeekPositionMs: Long? = null,
        flushOutgoing: Boolean = true,
    ) {
        val token = ++prepareToken
        prepareJob?.cancel()
        artworkUpdateJob?.cancel()
        artworkUpdateJob = null
        stopCheckpointLoop()

        val existingPlayer = mediaPlayer
        val outgoingUuid = loadedEpisodeUuid
        val outgoingSnapshot: Triple<String, Long, Long>? =
            if (flushOutgoing &&
                outgoingUuid != null &&
                outgoingUuid != episode.uuid &&
                existingPlayer != null &&
                existingPlayer.mediaItemCount > 0
            ) {
                Triple(
                    outgoingUuid,
                    existingPlayer.currentPositionMs.coerceAtLeast(0L),
                    effectiveDurationMs(existingPlayer),
                )
            } else {
                null
            }

        if (existingPlayer != null && outgoingUuid != episode.uuid) {
            suppressPausePersistence = true
            try {
                existingPlayer.stop()
                existingPlayer.clearMediaItems()
            } finally {
                suppressPausePersistence = false
            }
        }

        loadedEpisodeUuid = episode.uuid
        pendingAutoPlay = autoPlay
        pendingSeekPositionMs = initialSeekPositionMs
        corruptLocalFallbackAttemptedForUuid = null
        val fallbackDurationMs = episode.durationSec.coerceAtLeast(0L) * 1000L
        val rawResumePosMs = (initialSeekPositionMs ?: episode.playedUpToMs).coerceAtLeast(0L)
        val resumePosMs = if (fallbackDurationMs > 0L) {
            rawResumePosMs.coerceIn(0L, fallbackDurationMs)
        } else {
            rawResumePosMs
        }

        _playbackStateFlow.value = PlaybackState(
            episodeUuid = episode.uuid,
            podcastUuid = episode.podcastUuid,
            podcastTitle = episode.podcastTitle,
            episodeTitle = episode.title,
            isPlaying = false,
            isBuffering = autoPlay,
            positionMs = resumePosMs,
            durationMs = fallbackDurationMs,
            playbackSpeed = appPreferences.playbackSpeedFlow.value,
            isUsingLocalFile = false,
            errorMessage = null,
        )

        val alreadyFlushedOutgoing = outgoingSnapshot != null && (lastFlushedOutgoingSnapshot == outgoingSnapshot)
        lastFlushedOutgoingSnapshot = null

        if (outgoingSnapshot != null && !alreadyFlushedOutgoing) {
            launchPersistProgress(
                uuid = outgoingSnapshot.first,
                posMs = outgoingSnapshot.second,
                durMs = outgoingSnapshot.third,
                flushRemote = true,
            )
        }

        prepareJob = appScope.launch(mainDispatcher) {
            if (!isLoggedInProvider() || token != prepareToken || loadedEpisodeUuid != episode.uuid) return@launch
            finishPrepareEpisodeOnMain(episode, token = token)
        }
    }

    private suspend fun finishPrepareEpisodeOnMain(
        episode: QueuedEpisodeEntity,
        token: Long,
    ) {
        val localFile: File? = withContext(ioDispatcher) {
            downloadController.getLocalAudioFileIfReady(episode.uuid)
                ?: episode.localAudioPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        }
        if (token != prepareToken || loadedEpisodeUuid != episode.uuid) return
        if (!isLoggedInProvider()) {
            pendingAutoPlay = false
            return
        }

        val effectiveAutoPlay = pendingAutoPlay
        val fallbackDurationMs = _playbackStateFlow.value.durationMs
            .takeIf { it > 0L }
            ?: (episode.durationSec.coerceAtLeast(0L) * 1000L)
        val rawPosMs = (pendingSeekPositionMs ?: episode.playedUpToMs).coerceAtLeast(0L)
        val effectivePosMs = if (fallbackDurationMs > 0L) {
            rawPosMs.coerceIn(0L, fallbackDurationMs)
        } else {
            rawPosMs
        }
        pendingSeekPositionMs = null

        val player = getOrCreatePlayer()
        val usingLocal = localFile != null
        val resolvedUri: String = when {
            localFile != null -> localFile.toURI().toString()
            episode.enclosureUrl.isBlank() -> {
                pendingAutoPlay = false
                _playbackStateFlow.update {
                    it.copy(
                        isPlaying = false,
                        isBuffering = false,
                        positionMs = effectivePosMs,
                        errorMessage = "Missing episode audio URL",
                    )
                }
                return
            }
            !isValidStreamUrl(episode.enclosureUrl) -> {
                pendingAutoPlay = false
                _playbackStateFlow.update {
                    it.copy(
                        isPlaying = false,
                        isBuffering = false,
                        positionMs = effectivePosMs,
                        errorMessage = "Unsupported episode audio URL",
                    )
                }
                return
            }
            else -> episode.enclosureUrl.trim()
        }

        val cachedArtworkBytes = sanitizeMediaMetadataArtworkBytes(
            artworkRepository.getCachedPngBytesOrNull(episode.podcastUuid),
        )
        val mediaRequest = PlayerMediaRequest(
            mediaId = episode.uuid,
            uri = resolvedUri,
            title = episode.title,
            podcastTitle = episode.podcastTitle,
            artworkBytes = cachedArtworkBytes,
        )

        player.setWakeMode(if (usingLocal) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
        player.setPlaybackSpeed(appPreferences.playbackSpeedFlow.value)
        player.setMediaItem(mediaRequest, effectivePosMs)
        if (effectiveAutoPlay) {
            invokeServiceStarter()
            player.play()
            player.prepare()
        } else {
            suppressPausePersistence = true
            try {
                player.pause()
            } finally {
                suppressPausePersistence = false
            }
        }

        _playbackStateFlow.update {
            it.copy(
                isUsingLocalFile = usingLocal,
                isBuffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                errorMessage = null,
            )
        }
        syncSnapshotFromPlayer(player, overridePositionMs = effectivePosMs)

        // Fetch artwork asynchronously on cache miss so playback starts immediately without waiting on network
        if (cachedArtworkBytes == null && episode.podcastUuid.isNotBlank()) {
            artworkUpdateJob = appScope.launch(mainDispatcher) {
                val fetchedBytes = withContext(ioDispatcher) {
                    runCatching {
                        artworkRepository.getMediaMetadataArtworkBytes(episode.podcastUuid, episode.artworkUrl)
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                }
                val safeFetchedBytes = sanitizeMediaMetadataArtworkBytes(fetchedBytes)
                if (safeFetchedBytes != null &&
                    token == prepareToken &&
                    loadedEpisodeUuid == episode.uuid
                ) {
                    val currentPlayer = mediaPlayer
                    if (currentPlayer != null && currentPlayer.mediaItemCount > 0) {
                        currentPlayer.updateMediaMetadata(
                            mediaRequest.copy(artworkBytes = safeFetchedBytes),
                        )
                    }
                }
            }
        }
    }

    private suspend fun maybeUpgradeToLocalFile(
        player: MediaPlayerAdapter,
        targetPositionMs: Long?,
    ): Boolean {
        val uuid = loadedEpisodeUuid ?: return false
        val state = _playbackStateFlow.value
        if (state.isUsingLocalFile) return false
        val tokenAtStart = prepareToken
        val localFile = withContext(ioDispatcher) {
            downloadController.getLocalAudioFileIfReady(uuid)
        } ?: return false
        if (!isLoggedInProvider() ||
            tokenAtStart != prepareToken ||
            loadedEpisodeUuid != uuid ||
            player !== mediaPlayer ||
            _playbackStateFlow.value.isUsingLocalFile
        ) {
            return false
        }

        val currentState = _playbackStateFlow.value
        val fallbackPos = if (
            player.mediaItemCount > 0 &&
            player.playbackState != Player.STATE_IDLE
        ) {
            player.currentPositionMs
        } else {
            currentState.positionMs
        }
        val resumePos = (targetPositionMs ?: fallbackPos).coerceAtLeast(0L)
        val shouldPlay = isPlayerActiveOrBuffering(player)
        val cachedArtwork = sanitizeMediaMetadataArtworkBytes(
            artworkRepository.getCachedPngBytesOrNull(currentState.podcastUuid),
        )
        val request = PlayerMediaRequest(
            mediaId = uuid,
            uri = localFile.toURI().toString(),
            title = currentState.episodeTitle,
            podcastTitle = currentState.podcastTitle,
            artworkBytes = cachedArtwork,
        )

        suppressPausePersistence = true
        try {
            player.setWakeMode(C.WAKE_MODE_LOCAL)
            player.setMediaItem(request, resumePos)
            player.prepare()
            if (shouldPlay) {
                player.play()
            }
        } finally {
            suppressPausePersistence = false
        }

        _playbackStateFlow.update {
            it.copy(
                isUsingLocalFile = true,
                isBuffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                positionMs = resumePos,
                errorMessage = null,
            )
        }
        if (cachedArtwork == null && currentState.podcastUuid.isNotBlank()) {
            artworkUpdateJob?.cancel()
            artworkUpdateJob = appScope.launch(mainDispatcher) {
                val fetchedBytes = withContext(ioDispatcher) {
                    runCatching {
                        artworkRepository.getMediaMetadataArtworkBytes(currentState.podcastUuid, null)
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                }
                val safeFetchedBytes = sanitizeMediaMetadataArtworkBytes(fetchedBytes)
                if (safeFetchedBytes != null &&
                    tokenAtStart == prepareToken &&
                    loadedEpisodeUuid == uuid
                ) {
                    val currentPlayer = mediaPlayer
                    if (currentPlayer === player && currentPlayer.mediaItemCount > 0) {
                        currentPlayer.updateMediaMetadata(
                            request.copy(artworkBytes = safeFetchedBytes),
                        )
                    }
                }
            }
        }
        return true
    }

    private suspend fun recoverFromCorruptLocalFile(
        player: MediaPlayerAdapter,
        episodeUuid: String,
        resumePosMs: Long,
        shouldAutoPlay: Boolean,
    ) {
        val tokenAtStart = prepareToken
        val episode = withContext(ioDispatcher) {
            downloadController.invalidateCorruptLocalAudio(episodeUuid)
            localStore.getEpisode(episodeUuid)
        } ?: return

        if (!isLoggedInProvider() ||
            tokenAtStart != prepareToken ||
            loadedEpisodeUuid != episodeUuid ||
            player !== mediaPlayer
        ) {
            return
        }

        val streamUrl = episode.enclosureUrl.trim()
        if (streamUrl.isBlank() || !isValidStreamUrl(streamUrl)) {
            return
        }

        val cachedArtwork = sanitizeMediaMetadataArtworkBytes(
            artworkRepository.getCachedPngBytesOrNull(episode.podcastUuid),
        )
        val request = PlayerMediaRequest(
            mediaId = episode.uuid,
            uri = streamUrl,
            title = episode.title,
            podcastTitle = episode.podcastTitle,
            artworkBytes = cachedArtwork,
        )

        suppressPausePersistence = true
        try {
            player.setWakeMode(C.WAKE_MODE_NETWORK)
            player.setMediaItem(request, resumePosMs)
            player.prepare()
            if (shouldAutoPlay) {
                invokeServiceStarter()
                player.play()
            }
        } finally {
            suppressPausePersistence = false
        }

        _playbackStateFlow.update {
            it.copy(
                isUsingLocalFile = false,
                isBuffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                positionMs = resumePosMs,
                errorMessage = null,
            )
        }
        syncSnapshotFromPlayer(player, overridePositionMs = resumePosMs)
    }

    private fun isPlayerActiveOrBuffering(player: MediaPlayerAdapter): Boolean =
        player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)

    private fun startCheckpointLoop() {
        if (checkpointJob?.isActive == true) return
        checkpointJob = appScope.launch(mainDispatcher) {
            while (isActive) {
                delay(LOCAL_CHECKPOINT_INTERVAL_MS)
                val player = mediaPlayer ?: break
                if (!player.isPlaying) break
                val uuid = loadedEpisodeUuid ?: break
                val now = clockMs()
                val shouldFlushRemote = (now - lastRemoteFlushEpochMs) >= REMOTE_CHECKPOINT_INTERVAL_MS
                // Persist quietly without mutating _playbackStateFlow so screen-off listening causes 0 UI emissions;
                // NowPlayingScreen's 5s awake-only ticker calls readCurrentPositionMs() while visible & interactive.
                persistProgressForUuid(
                    uuid = uuid,
                    posMs = player.currentPositionMs.coerceAtLeast(0L),
                    durMs = effectiveDurationMs(player),
                    flushRemote = shouldFlushRemote,
                )
            }
        }
    }

    private fun stopCheckpointLoop() {
        checkpointJob?.cancel()
        checkpointJob = null
    }

    private fun launchPersistProgress(
        uuid: String?,
        posMs: Long,
        durMs: Long,
        flushRemote: Boolean,
    ) {
        if (uuid == null || !isLoggedInProvider()) return
        lateinit var job: Job
        job = appScope.launch(mainDispatcher) {
            try {
                persistProgressForUuid(
                    uuid = uuid,
                    posMs = posMs,
                    durMs = durMs,
                    flushRemote = flushRemote,
                )
            } finally {
                pendingPersistJobs.remove(job)
            }
        }
        pendingPersistJobs.add(job)
        if (job.isCompleted) {
            pendingPersistJobs.remove(job)
        }
    }

    private fun cancelPendingPersistJobs() {
        val snapshot = pendingPersistJobs.toList()
        pendingPersistJobs.clear()
        snapshot.forEach { it.cancel() }
    }

    private suspend fun persistProgressForUuid(
        uuid: String?,
        posMs: Long,
        durMs: Long,
        flushRemote: Boolean,
    ) {
        if (uuid == null || !isLoggedInProvider()) return
        if (flushRemote) {
            lastRemoteFlushEpochMs = clockMs()
        }
        syncCoordinator.recordPlaybackProgress(
            uuid = uuid,
            positionMs = posMs.coerceAtLeast(0L),
            durationMs = durMs,
            flushRemote = flushRemote,
        )
    }

    private fun syncSnapshotFromPlayer(
        player: MediaPlayerAdapter,
        overridePositionMs: Long? = null,
    ) {
        val posMs = (overridePositionMs ?: player.currentPositionMs).coerceAtLeast(0L)
        val durMs = effectiveDurationMs(player)
        val clearError = player.playbackState == Player.STATE_READY || player.isPlaying
        _playbackStateFlow.update { prev ->
            prev.copy(
                isPlaying = player.isPlaying,
                isBuffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                positionMs = posMs,
                durationMs = durMs,
                playbackSpeed = player.playbackSpeed,
                errorMessage = if (clearError) null else prev.errorMessage,
            )
        }
    }

    private fun effectiveDurationMs(player: MediaPlayerAdapter): Long {
        val raw = player.durationMs
        return if (raw != C.TIME_UNSET && raw > 0L) {
            raw
        } else {
            _playbackStateFlow.value.durationMs
        }
    }

    private fun invokeServiceStarter() {
        if (serviceStarter != null) {
            serviceStarter.invoke()
            return
        }
        val ctx = appContext ?: return
        runCatching {
            val intent = Intent(ctx, PlaybackService::class.java)
            ctx.startService(intent)
        }
    }

    companion object {
        internal const val LOCAL_CHECKPOINT_INTERVAL_MS = 15_000L
        internal const val REMOTE_CHECKPOINT_INTERVAL_MS = 60_000L
        internal const val MAX_MEDIA_METADATA_ARTWORK_BYTES = 256 * 1024

        internal fun sanitizeMediaMetadataArtworkBytes(bytes: ByteArray?): ByteArray? =
            bytes?.takeIf { it.isNotEmpty() && it.size <= MAX_MEDIA_METADATA_ARTWORK_BYTES }

        internal fun isValidStreamUrl(
            url: String,
            allowLoopbackHttpForTest: Boolean = false,
        ): Boolean {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return false
            val httpUrl = trimmed.toHttpUrlOrNull() ?: return false
            val scheme = httpUrl.scheme.lowercase()
            val host = httpUrl.host
            if (host.isBlank()) return false
            if (allowLoopbackHttpForTest &&
                (scheme == "https" || scheme == "http") &&
                isLoopbackHost(host)
            ) {
                return true
            }
            return scheme == "https" && !isLocalOrPrivateHost(host, failClosedOnBlank = true)
        }
    }
}
