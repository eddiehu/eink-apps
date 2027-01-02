package com.epod.podcasts.playback

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import com.epod.common.isLocalOrPrivateHost
import com.epod.common.isLoopbackHost
import com.epod.podcasts.api.PocketCastsApiClient
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.sync.PlaybackSyncBridge
import com.epod.podcasts.data.sync.SyncCoordinator
import kotlin.math.abs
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
    private var playActionGeneration: Long = 0L
    private var lastRemoteFlushEpochMs: Long = 0L
    private var suppressPausePersistence: Boolean = false
    private val pendingPersistJobs = java.util.concurrent.CopyOnWriteArraySet<Job>()

    private val _playbackStateFlow = MutableStateFlow(
        PlaybackState(playbackSpeed = appPreferences.playbackSpeedFlow.value),
    )
    override val playbackStateFlow: StateFlow<PlaybackState> = _playbackStateFlow.asStateFlow()

    private val mediaPrep = PlaybackMediaPreparationHelper(
        localStore = localStore,
        appPreferences = appPreferences,
        downloadController = downloadController,
        artworkRepository = artworkRepository,
        syncCoordinator = syncCoordinator,
        appScope = appScope,
        mainDispatcher = mainDispatcher,
        ioDispatcher = ioDispatcher,
        isLoggedInProvider = isLoggedInProvider,
        playbackStateFlow = _playbackStateFlow,
        currentPlayer = { mediaPlayer },
        getOrCreatePlayer = ::getOrCreatePlayer,
        playActionGenerationProvider = { playActionGeneration },
        effectiveDurationMs = ::effectiveDurationMs,
        isPlayerActiveOrBuffering = ::isPlayerActiveOrBuffering,
        syncSnapshotFromPlayer = { player, overridePos -> syncSnapshotFromPlayer(player, overridePos) },
        stopCheckpointLoop = ::stopCheckpointLoop,
        launchPersistProgress = ::launchPersistProgress,
        withSuppressPausePersistence = ::withSuppressPausePersistence,
        invokeServiceStarter = ::invokeServiceStarter,
    )

    private val adapterListener = object : MediaPlayerAdapter.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val player = mediaPlayer ?: return
            syncSnapshotFromPlayer(player)
            if (isPlaying) {
                startCheckpointLoop()
            } else {
                stopCheckpointLoop()
                if (!suppressPausePersistence && !player.playWhenReady && player.playbackState != Player.STATE_ENDED) {
                    val snapshotUuid = mediaPrep.loadedEpisodeUuid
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
                val finishedUuid = mediaPrep.loadedEpisodeUuid ?: return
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
                val snapshotUuid = mediaPrep.loadedEpisodeUuid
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
            val uuid = mediaPrep.loadedEpisodeUuid
            val wasUsingLocal = prevState.isUsingLocalFile
            val shouldResumePlay = mediaPrep.pendingAutoPlay ||
                prevState.isPlaying ||
                prevState.isBuffering ||
                (player?.playWhenReady == true)
            val resumePosMs = prevState.positionMs.coerceAtLeast(0L)
            _playbackStateFlow.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    errorMessage = message,
                )
            }
            if (player != null && uuid != null) {
                if (wasUsingLocal && mediaPrep.corruptLocalFallbackAttemptedForUuid != uuid) {
                    mediaPrep.corruptLocalFallbackAttemptedForUuid = uuid
                    appScope.launch(mainDispatcher) {
                        mediaPrep.recoverFromCorruptLocalFile(
                            player = player,
                            episodeUuid = uuid,
                            resumePosMs = resumePosMs,
                            shouldAutoPlay = shouldResumePlay,
                        )
                    }
                } else if (!wasUsingLocal) {
                    appScope.launch(mainDispatcher) {
                        mediaPrep.maybeUpgradeToLocalFile(player, targetPositionMs = null)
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
                    mediaPrep.loadedEpisodeUuid == null &&
                    !mediaPrep.isPreparingEpisode() &&
                    isLoggedInProvider()
                ) {
                    mediaPrep.startEpisodePrepareOnMain(
                        episode = initialHead,
                        autoPlay = mediaPrep.pendingAutoPlay,
                        initialSeekPositionMs = mediaPrep.pendingSeekPositionMs,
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

    internal fun isPreparingEpisode(): Boolean = mediaPrep.isPreparingEpisode()

    internal fun isPreparingWithAutoPlay(): Boolean = mediaPrep.isPreparingWithAutoPlay()

    internal fun onDirectSessionPlayStarting() {
        mediaPrep.pendingAutoPlay = true
        _playbackStateFlow.update { it.copy(errorMessage = null) }
        invokeServiceStarter()
        syncCoordinator.onPlaybackResumeRequested(mediaPrep.loadedEpisodeUuid)
    }

    @OptIn(UnstableApi::class)
    internal suspend fun resolvePlaybackResumptionTarget(): MediaSession.MediaItemsWithStartPosition? =
        mediaPrep.resolvePlaybackResumptionTarget()

    override fun play() {
        appScope.launch(mainDispatcher) {
            if (!isLoggedInProvider()) return@launch
            val playGenAtStart = playActionGeneration
            if (mediaPrep.isPreparingEpisode() && mediaPrep.loadedEpisodeUuid != null) {
                mediaPrep.pendingAutoPlay = true
                _playbackStateFlow.update { it.copy(isBuffering = true, errorMessage = null) }
                syncCoordinator.onPlaybackResumeRequested(mediaPrep.loadedEpisodeUuid)
                return@launch
            }

            val player = getOrCreatePlayer()
            if (player.mediaItemCount == 0) {
                mediaPrep.pendingAutoPlay = true
                val head = withContext(ioDispatcher) {
                    if (!isLoggedInProvider()) return@withContext null
                    val currentUuid = mediaPrep.loadedEpisodeUuid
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
                    mediaPrep.pendingAutoPlay = false
                    return@launch
                }
                if (mediaPrep.isPreparingEpisode() && mediaPrep.loadedEpisodeUuid != null) {
                    if (mediaPrep.pendingAutoPlay) {
                        _playbackStateFlow.update { it.copy(isBuffering = true, errorMessage = null) }
                    }
                    return@launch
                }
                val resumedPlayer = mediaPlayer ?: player
                if (resumedPlayer.mediaItemCount == 0) {
                    if (head != null) {
                        mediaPrep.startEpisodePrepareOnMain(
                            episode = head,
                            autoPlay = mediaPrep.pendingAutoPlay,
                            initialSeekPositionMs = mediaPrep.pendingSeekPositionMs,
                        )
                        syncCoordinator.onPlaybackResumeRequested(head.uuid)
                    } else {
                        mediaPrep.pendingAutoPlay = false
                    }
                    return@launch
                }
            }

            val activePlayer = mediaPlayer ?: player
            val tokenAtStart = mediaPrep.prepareToken
            val uuidAtStart = mediaPrep.loadedEpisodeUuid
            val upgraded = mediaPrep.maybeUpgradeToLocalFile(activePlayer, targetPositionMs = null)
            if (!isLoggedInProvider() ||
                tokenAtStart != mediaPrep.prepareToken ||
                mediaPrep.loadedEpisodeUuid != uuidAtStart ||
                activePlayer !== mediaPlayer ||
                playGenAtStart != playActionGeneration
            ) {
                return@launch
            }
            if (!upgraded && activePlayer.playbackState == Player.STATE_IDLE) {
                val fallbackPos = _playbackStateFlow.value.positionMs.coerceAtLeast(0L)
                if (abs(activePlayer.currentPositionMs - fallbackPos) > 1_000L) {
                    activePlayer.seekTo(fallbackPos)
                }
                _playbackStateFlow.update { it.copy(errorMessage = null) }
                activePlayer.prepare()
            }

            invokeServiceStarter()
            activePlayer.play()
            syncSnapshotFromPlayer(activePlayer)
            syncCoordinator.onPlaybackResumeRequested(mediaPrep.loadedEpisodeUuid)
        }
    }

    override fun pause() {
        appScope.launch(mainDispatcher) {
            playActionGeneration++
            mediaPrep.pendingAutoPlay = false
            audioFocusManager?.onExplicitPause()
            if (isLoggedInProvider()) {
                syncCoordinator.recordLocalInteraction()
            }
            if (mediaPrep.isPreparingEpisode()) {
                _playbackStateFlow.update { it.copy(isPlaying = false, isBuffering = false) }
            }
            val player = mediaPlayer ?: return@launch
            player.pause()
            if (!mediaPrep.isPreparingEpisode()) {
                syncSnapshotFromPlayer(player)
            }
        }
    }

    override fun togglePlayPause() {
        appScope.launch(mainDispatcher) {
            val player = getOrCreatePlayer()
            val preparingToPlay = mediaPrep.isPreparingWithAutoPlay() ||
                (player.mediaItemCount == 0 && mediaPrep.pendingAutoPlay)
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
                mediaPrep.isPreparingEpisode() && mediaPrep.pendingSeekPositionMs != null ->
                    mediaPrep.pendingSeekPositionMs!!.coerceAtLeast(0L)
                player.mediaItemCount > 0 && !mediaPrep.isPreparingEpisode() ->
                    player.currentPositionMs.coerceAtLeast(0L)
                _playbackStateFlow.value.positionMs > 0L || mediaPrep.loadedEpisodeUuid != null ->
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
        val activeUuid = mediaPrep.loadedEpisodeUuid
        if (mediaPrep.isPreparingEpisode() && activeUuid != null) {
            val duration = _playbackStateFlow.value.durationMs
            val target = if (duration > 0L) {
                positionMs.coerceIn(0L, duration)
            } else {
                positionMs.coerceAtLeast(0L)
            }
            mediaPrep.pendingSeekPositionMs = target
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
        if (player.mediaItemCount == 0 && mediaPrep.loadedEpisodeUuid == null) {
            val tokenAtStart = mediaPrep.prepareToken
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
            if (mediaPrep.isPreparingEpisode() && mediaPrep.loadedEpisodeUuid != null) {
                val currentUuid = mediaPrep.loadedEpisodeUuid!!
                val dur = _playbackStateFlow.value.durationMs.takeIf { it > 0L } ?: fallbackDurMs
                val clampedTarget = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
                mediaPrep.pendingSeekPositionMs = clampedTarget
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
            if (tokenAtStart != mediaPrep.prepareToken && mediaPrep.loadedEpisodeUuid == null && player.mediaItemCount == 0) {
                return
            }
            if (player.mediaItemCount == 0 && mediaPrep.loadedEpisodeUuid == null) {
                mediaPrep.startEpisodePrepareOnMain(
                    episode = head.copy(playedUpToMs = fallbackTarget),
                    autoPlay = mediaPrep.pendingAutoPlay,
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

        val tokenAtStart = mediaPrep.prepareToken
        val uuidAtStart = mediaPrep.loadedEpisodeUuid
        if (player.mediaItemCount > 0) {
            val upgraded = mediaPrep.maybeUpgradeToLocalFile(player, targetPositionMs = target)
            if (!isLoggedInProvider() ||
                tokenAtStart != mediaPrep.prepareToken ||
                mediaPrep.loadedEpisodeUuid != uuidAtStart ||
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
            uuid = mediaPrep.loadedEpisodeUuid,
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

    override suspend fun playEpisode(episodeUuid: String) = syncCoordinator.playEpisode(episodeUuid)
    override suspend fun playFeedEpisode(episode: FeedEpisodeEntity) = syncCoordinator.playFeedEpisode(episode)
    override suspend fun playNext(episode: QueuedEpisodeEntity): Boolean = syncCoordinator.playNext(episode)
    override suspend fun playFeedEpisodeNext(episode: FeedEpisodeEntity): Boolean =
        syncCoordinator.playFeedEpisodeNext(episode)

    override suspend fun playLast(episode: QueuedEpisodeEntity): Boolean = syncCoordinator.playLast(episode)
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
            if (mediaPrep.loadedEpisodeUuid != episodeUuid || _playbackStateFlow.value.isUsingLocalFile) return@launch
            if (mediaPrep.isPreparingEpisode()) return@launch
            val player = mediaPlayer ?: return@launch
            if (player.mediaItemCount == 0 || isPlayerActiveOrBuffering(player)) return@launch
            mediaPrep.maybeUpgradeToLocalFile(player, targetPositionMs = null)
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
            val uuid = mediaPrep.loadedEpisodeUuid ?: return@withContext
            if (onlyIfLoadedUuid != null && uuid != onlyIfLoadedUuid) return@withContext
            val player = mediaPlayer
            val (posMs, durMs) = when {
                mediaPrep.isPreparingEpisode() -> {
                    val pendingPos = mediaPrep.pendingSeekPositionMs ?: _playbackStateFlow.value.positionMs
                    pendingPos.coerceAtLeast(0L) to _playbackStateFlow.value.durationMs
                }
                player != null && player.mediaItemCount > 0 -> {
                    player.currentPositionMs.coerceAtLeast(0L) to effectiveDurationMs(player)
                }
                else -> return@withContext
            }
            mediaPrep.lastFlushedOutgoingSnapshot = Triple(uuid, posMs, durMs)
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
                mediaPrep.resetOnClearOrRelease(clearLoadedUuid = false)
                stopCheckpointLoop()
                cancelPendingPersistJobs()
                withSuppressPausePersistence {
                    mediaPlayer?.stop()
                    mediaPlayer?.clearMediaItems()
                }
                mediaPrep.loadedEpisodeUuid = null
                _playbackStateFlow.value = PlaybackState(
                    playbackSpeed = appPreferences.playbackSpeedFlow.value,
                )
                return@withContext
            }
            if (!isLoggedInProvider()) return@withContext
            mediaPrep.startEpisodePrepareOnMain(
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
            val canSeek = mediaPrep.loadedEpisodeUuid == episodeUuid &&
                (forceWhilePlaying || player?.let(::isPlayerActiveOrBuffering) != true)
            if (canSeek) {
                val clamped = positionMs.coerceAtLeast(0L)
                if (mediaPrep.isPreparingEpisode()) {
                    mediaPrep.pendingSeekPositionMs = clamped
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
        playActionGeneration++
        mediaPrep.resetOnClearOrRelease(clearLoadedUuid = false)
        stopCheckpointLoop()
        cancelPendingPersistJobs()
        audioFocusManager?.release()
        audioFocusManager = null
        mediaPlayer?.release()
        mediaPlayer = null
        exoPlayer = null
    }

    private fun withSuppressPausePersistence(block: () -> Unit) {
        suppressPausePersistence = true
        try {
            block()
        } finally {
            suppressPausePersistence = false
        }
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
                val uuid = mediaPrep.loadedEpisodeUuid ?: break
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

    internal fun pendingPersistJobCountForTest(): Int = pendingPersistJobs.size

    internal fun launchPersistProgress(
        uuid: String?,
        posMs: Long,
        durMs: Long,
        flushRemote: Boolean,
    ) {
        if (uuid == null || !isLoggedInProvider()) return
        val job = appScope.launch(mainDispatcher) {
            persistProgressForUuid(
                uuid = uuid,
                posMs = posMs,
                durMs = durMs,
                flushRemote = flushRemote,
            )
        }
        pendingPersistJobs.add(job)
        job.invokeOnCompletion { pendingPersistJobs.remove(job) }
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
