package com.epod.podcasts.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.MonochromeArtworkRepository
import com.epod.podcasts.data.PlaybackSyncBridge
import com.epod.podcasts.data.PodcastLocalStore
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncCoordinator
import java.io.File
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
    fun skipBack15s() = seekRelative(-15_000L)
    fun skipForward30s() = seekRelative(30_000L)
    fun setPlaybackSpeed(speed: Float)

    suspend fun readCurrentPositionMs(): Long
    suspend fun playEpisode(episodeUuid: String)
    suspend fun markCurrentPlayed(autoPlayNext: Boolean = true)
}

class AudioPlayerController(
    private val appContext: Context,
    private val localStore: PodcastLocalStore,
    private val appPreferences: AppPreferences,
    private val downloadController: EpisodeDownloadController,
    private val artworkRepository: MonochromeArtworkRepository,
    private val syncCoordinator: SyncCoordinator,
    private val appScope: CoroutineScope,
) : PlayerController, PlaybackSyncBridge {

    private var exoPlayer: ExoPlayer? = null
    private var checkpointJob: Job? = null
    private var lastRemoteFlushEpochMs: Long = 0L
    private var loadedEpisodeUuid: String? = null

    private val _playbackStateFlow = MutableStateFlow(
        PlaybackState(playbackSpeed = appPreferences.playbackSpeedFlow.value),
    )
    override val playbackStateFlow: StateFlow<PlaybackState> = _playbackStateFlow.asStateFlow()

    init {
        syncCoordinator.playbackBridge = this

        // Hydrate initial index-0 episode metadata from local DB on launch without auto-playing.
        appScope.launch(Dispatchers.Main.immediate) {
            val initialHead = withContext(Dispatchers.IO) {
                localStore.getQueue().firstOrNull()
            }
            if (initialHead != null && loadedEpisodeUuid == null) {
                prepareEpisodeInternal(initialHead, autoPlay = false)
            }
        }
    }

    fun getOrCreateExoPlayer(): ExoPlayer {
        exoPlayer?.let { return it }

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val created = ExoPlayer.Builder(appContext)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        created.playbackParameters = PlaybackParameters(appPreferences.playbackSpeedFlow.value)
        created.addListener(playerListener)
        exoPlayer = created
        return created
    }

    override fun play() {
        appScope.launch(Dispatchers.Main.immediate) {
            val player = getOrCreateExoPlayer()
            if (player.mediaItemCount == 0) {
                val head = withContext(Dispatchers.IO) { localStore.getQueue().firstOrNull() }
                if (head != null) {
                    prepareEpisodeInternal(head, autoPlay = true)
                    return@launch
                }
            }
            ensurePlaybackServiceStarted()
            player.play()
            syncSnapshotFromPlayer(player)
        }
    }

    override fun pause() {
        appScope.launch(Dispatchers.Main.immediate) {
            val player = exoPlayer ?: return@launch
            player.pause()
            syncSnapshotFromPlayer(player)
            persistProgressSnapshot(player, flushRemote = true)
        }
    }

    override fun togglePlayPause() {
        appScope.launch(Dispatchers.Main.immediate) {
            val player = getOrCreateExoPlayer()
            if (player.isPlaying) {
                pause()
            } else {
                play()
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        appScope.launch(Dispatchers.Main.immediate) {
            val player = getOrCreateExoPlayer()
            val duration = effectiveDurationMs(player)
            val target = if (duration > 0L) {
                positionMs.coerceIn(0L, duration)
            } else {
                positionMs.coerceAtLeast(0L)
            }
            player.seekTo(target)
            syncSnapshotFromPlayer(player, overridePositionMs = target)
            persistProgressSnapshot(player, flushRemote = true, overridePositionMs = target)
        }
    }

    override fun seekRelative(deltaMs: Long) {
        appScope.launch(Dispatchers.Main.immediate) {
            val player = getOrCreateExoPlayer()
            val basePos = player.currentPosition.coerceAtLeast(0L)
            seekTo(basePos + deltaMs)
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 3.0f)
        appPreferences.setPlaybackSpeed(clamped)
        appScope.launch(Dispatchers.Main.immediate) {
            exoPlayer?.playbackParameters = PlaybackParameters(clamped)
            _playbackStateFlow.update { it.copy(playbackSpeed = clamped) }
        }
    }

    override suspend fun readCurrentPositionMs(): Long = withContext(Dispatchers.Main.immediate) {
        val player = exoPlayer ?: return@withContext _playbackStateFlow.value.positionMs
        val pos = player.currentPosition.coerceAtLeast(0L)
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

    override suspend fun markCurrentPlayed(autoPlayNext: Boolean) {
        val currentUuid = _playbackStateFlow.value.episodeUuid
            ?: localStore.getQueue().firstOrNull()?.uuid
            ?: return
        syncCoordinator.markPlayedAndAdvance(currentUuid, autoPlayNext = autoPlayNext)
    }

    // =========================================================================
    // PlaybackSyncBridge Implementation
    // =========================================================================

    override fun isActivelyPlaying(episodeUuid: String): Boolean {
        val state = _playbackStateFlow.value
        return state.isPlaying && state.episodeUuid == episodeUuid
    }

    override suspend fun onActiveEpisodeChanged(episode: QueuedEpisodeEntity?, autoPlay: Boolean) {
        withContext(Dispatchers.Main.immediate) {
            if (episode == null) {
                stopCheckpointLoop()
                exoPlayer?.stop()
                exoPlayer?.clearMediaItems()
                loadedEpisodeUuid = null
                _playbackStateFlow.value = PlaybackState(
                    playbackSpeed = appPreferences.playbackSpeedFlow.value,
                )
                return@withContext
            }
            prepareEpisodeInternal(episode, autoPlay = autoPlay)
        }
    }

    override suspend fun onRemotePositionUpdated(episodeUuid: String, positionMs: Long) {
        withContext(Dispatchers.Main.immediate) {
            if (loadedEpisodeUuid == episodeUuid && exoPlayer?.isPlaying != true) {
                exoPlayer?.seekTo(positionMs.coerceAtLeast(0L))
                _playbackStateFlow.update { it.copy(positionMs = positionMs.coerceAtLeast(0L)) }
            }
        }
    }

    fun release() {
        stopCheckpointLoop()
        exoPlayer?.removeListener(playerListener)
        exoPlayer?.release()
        exoPlayer = null
    }

    // =========================================================================
    // Internal Media3 Wiring
    // =========================================================================

    private suspend fun prepareEpisodeInternal(
        episode: QueuedEpisodeEntity,
        autoPlay: Boolean,
    ) {
        val player = getOrCreateExoPlayer()

        // Save outgoing episode position if switching mid-session
        val previousUuid = loadedEpisodeUuid
        if (previousUuid != null && previousUuid != episode.uuid) {
            persistProgressSnapshot(player, flushRemote = true)
        }

        val localFile: File? = withContext(Dispatchers.IO) {
            downloadController.getLocalAudioFileIfReady(episode.uuid)
                ?: episode.localAudioPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        }
        val usingLocal = localFile != null
        val playbackUri: Uri? = when {
            localFile != null -> Uri.fromFile(localFile)
            episode.enclosureUrl.isNotBlank() -> Uri.parse(episode.enclosureUrl)
            else -> null
        }

        loadedEpisodeUuid = episode.uuid
        val fallbackDurationMs = episode.durationSec.coerceAtLeast(0L) * 1000L
        val resumePosMs = episode.playedUpToMs.coerceAtLeast(0L)

        _playbackStateFlow.value = PlaybackState(
            episodeUuid = episode.uuid,
            podcastUuid = episode.podcastUuid,
            podcastTitle = episode.podcastTitle,
            episodeTitle = episode.title,
            isPlaying = autoPlay,
            isBuffering = autoPlay && !usingLocal,
            positionMs = resumePosMs,
            durationMs = fallbackDurationMs,
            playbackSpeed = appPreferences.playbackSpeedFlow.value,
            isUsingLocalFile = usingLocal,
            errorMessage = null,
        )

        if (playbackUri == null) {
            _playbackStateFlow.update {
                it.copy(isPlaying = false, isBuffering = false, errorMessage = "Missing episode audio URL")
            }
            return
        }

        val artworkBytes = withContext(Dispatchers.IO) {
            runCatching {
                artworkRepository.getArtworkPngBytes(episode.podcastUuid, episode.artworkUrl)
            }.getOrNull()
        }

        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(episode.title)
            .setArtist(episode.podcastTitle)
            .setAlbumTitle(episode.podcastTitle)
        if (artworkBytes != null && artworkBytes.isNotEmpty()) {
            metadataBuilder.setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }

        val mediaItem = MediaItem.Builder()
            .setMediaId(episode.uuid)
            .setUri(playbackUri)
            .setMediaMetadata(metadataBuilder.build())
            .build()

        player.playbackParameters = PlaybackParameters(appPreferences.playbackSpeedFlow.value)
        player.setMediaItem(mediaItem, resumePosMs)
        player.prepare()

        if (autoPlay) {
            ensurePlaybackServiceStarted()
            player.play()
        } else {
            player.pause()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val player = exoPlayer ?: return
            syncSnapshotFromPlayer(player)
            if (isPlaying) {
                startCheckpointLoop()
            } else {
                stopCheckpointLoop()
                if (player.playbackState != Player.STATE_ENDED) {
                    appScope.launch(Dispatchers.Main.immediate) {
                        persistProgressSnapshot(player, flushRemote = true)
                    }
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val player = exoPlayer ?: return
            syncSnapshotFromPlayer(player)
            if (playbackState == Player.STATE_ENDED) {
                val finishedUuid = loadedEpisodeUuid ?: return
                stopCheckpointLoop()
                appScope.launch {
                    syncCoordinator.markPlayedAndAdvance(finishedUuid, autoPlayNext = true)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            stopCheckpointLoop()
            _playbackStateFlow.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    errorMessage = error.localizedMessage ?: "Playback error",
                )
            }
        }
    }

    private fun startCheckpointLoop() {
        if (checkpointJob?.isActive == true) return
        checkpointJob = appScope.launch(Dispatchers.Main.immediate) {
            while (isActive) {
                delay(LOCAL_CHECKPOINT_INTERVAL_MS)
                val player = exoPlayer ?: break
                if (!player.isPlaying) break
                val now = System.currentTimeMillis()
                val shouldFlushRemote = (now - lastRemoteFlushEpochMs) >= REMOTE_CHECKPOINT_INTERVAL_MS
                if (shouldFlushRemote) {
                    lastRemoteFlushEpochMs = now
                }
                syncSnapshotFromPlayer(player)
                persistProgressSnapshot(player, flushRemote = shouldFlushRemote)
            }
        }
    }

    private fun stopCheckpointLoop() {
        checkpointJob?.cancel()
        checkpointJob = null
    }

    private suspend fun persistProgressSnapshot(
        player: ExoPlayer,
        flushRemote: Boolean,
        overridePositionMs: Long? = null,
    ) {
        val uuid = loadedEpisodeUuid ?: return
        val posMs = (overridePositionMs ?: player.currentPosition).coerceAtLeast(0L)
        val durMs = effectiveDurationMs(player)
        if (flushRemote) {
            lastRemoteFlushEpochMs = System.currentTimeMillis()
        }
        syncCoordinator.recordPlaybackProgress(
            uuid = uuid,
            positionMs = posMs,
            durationMs = durMs,
            flushRemote = flushRemote,
        )
    }

    private fun syncSnapshotFromPlayer(
        player: ExoPlayer,
        overridePositionMs: Long? = null,
    ) {
        val posMs = (overridePositionMs ?: player.currentPosition).coerceAtLeast(0L)
        val durMs = effectiveDurationMs(player)
        _playbackStateFlow.update { prev ->
            prev.copy(
                isPlaying = player.isPlaying,
                isBuffering = player.playbackState == Player.STATE_BUFFERING,
                positionMs = posMs,
                durationMs = durMs,
                playbackSpeed = player.playbackParameters.speed,
            )
        }
    }

    private fun effectiveDurationMs(player: ExoPlayer): Long {
        val raw = player.duration
        return if (raw != C.TIME_UNSET && raw > 0L) {
            raw
        } else {
            _playbackStateFlow.value.durationMs
        }
    }

    private fun ensurePlaybackServiceStarted() {
        runCatching {
            val intent = Intent(appContext, PlaybackService::class.java)
            appContext.startService(intent)
        }
    }

    companion object {
        private const val LOCAL_CHECKPOINT_INTERVAL_MS = 5_000L
        private const val REMOTE_CHECKPOINT_INTERVAL_MS = 30_000L
    }
}
