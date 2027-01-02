package com.epod.podcasts.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.epod.podcasts.data.db.AppPreferences
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.sync.SyncCoordinator
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates episode media resolution, local-file upgrades, corrupt-file stream recovery,
 * Media3 resumption targets, and non-blocking artwork metadata refreshes on behalf of
 * [AudioPlayerController]. All state mutations run on [mainDispatcher].
 */
internal class PlaybackMediaPreparationHelper(
    private val localStore: PodcastLocalStore,
    private val appPreferences: AppPreferences,
    private val downloadController: EpisodeDownloadController,
    private val artworkRepository: MonochromeArtworkRepository,
    private val syncCoordinator: SyncCoordinator,
    private val appScope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val isLoggedInProvider: () -> Boolean,
    private val playbackStateFlow: MutableStateFlow<PlaybackState>,
    private val currentPlayer: () -> MediaPlayerAdapter?,
    private val getOrCreatePlayer: () -> MediaPlayerAdapter,
    private val playActionGenerationProvider: () -> Long,
    private val effectiveDurationMs: (MediaPlayerAdapter) -> Long,
    private val isPlayerActiveOrBuffering: (MediaPlayerAdapter) -> Boolean,
    private val syncSnapshotFromPlayer: (MediaPlayerAdapter, Long?) -> Unit,
    private val stopCheckpointLoop: () -> Unit,
    private val launchPersistProgress: (uuid: String?, posMs: Long, durMs: Long, flushRemote: Boolean) -> Unit,
    private val withSuppressPausePersistence: (() -> Unit) -> Unit,
    private val invokeServiceStarter: () -> Unit,
) {
    var prepareJob: Job? = null
    var artworkUpdateJob: Job? = null
    var prepareToken: Long = 0L
    var loadedEpisodeUuid: String? = null
    var pendingAutoPlay: Boolean = false
    var pendingSeekPositionMs: Long? = null
    var lastFlushedOutgoingSnapshot: Triple<String, Long, Long>? = null
    var corruptLocalFallbackAttemptedForUuid: String? = null

    fun isPreparingEpisode(): Boolean = prepareJob?.isActive == true

    fun isPreparingWithAutoPlay(): Boolean = prepareJob?.isActive == true && pendingAutoPlay

    fun resetOnClearOrRelease(clearLoadedUuid: Boolean) {
        prepareToken++
        prepareJob?.cancel()
        prepareJob = null
        pendingAutoPlay = false
        pendingSeekPositionMs = null
        lastFlushedOutgoingSnapshot = null
        corruptLocalFallbackAttemptedForUuid = null
        artworkUpdateJob?.cancel()
        artworkUpdateJob = null
        if (clearLoadedUuid) {
            loadedEpisodeUuid = null
        }
    }

    @OptIn(UnstableApi::class)
    suspend fun resolvePlaybackResumptionTarget(): MediaSession.MediaItemsWithStartPosition? =
        withContext(mainDispatcher) {
            if (!isLoggedInProvider()) return@withContext null
            val playGenAtStart = playActionGenerationProvider()

            val candidateUuid = loadedEpisodeUuid
            val episode = withContext(ioDispatcher) {
                if (!isLoggedInProvider()) return@withContext null
                if (candidateUuid != null) {
                    localStore.getEpisode(candidateUuid) ?: localStore.getQueue().firstOrNull()
                } else {
                    localStore.getQueue().firstOrNull()
                }
            } ?: return@withContext null
            if (!isLoggedInProvider() || playGenAtStart != playActionGenerationProvider()) {
                return@withContext null
            }

            val localFile: File? = withContext(ioDispatcher) {
                downloadController.getLocalAudioFileIfReady(episode.uuid)
                    ?: episode.localAudioPath?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
            }
            if (!isLoggedInProvider() || playGenAtStart != playActionGenerationProvider()) {
                return@withContext null
            }

            val resolvedUri: String = when {
                localFile != null -> localFile.toURI().toString()
                episode.enclosureUrl.isBlank() -> return@withContext null
                !AudioPlayerController.isValidStreamUrl(episode.enclosureUrl) -> return@withContext null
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
            playbackStateFlow.value = PlaybackState(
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

            val cachedArtworkBytes = AudioPlayerController.sanitizeMediaMetadataArtworkBytes(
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
                launchAsyncArtworkMetadataUpdate(
                    podcastUuid = episode.podcastUuid,
                    fallbackArtworkUrl = episode.artworkUrl,
                    episodeUuid = episode.uuid,
                    token = token,
                    mediaRequest = mediaRequest,
                    requireSamePlayer = null,
                )
            }

            MediaSession.MediaItemsWithStartPosition(
                listOf(ExoPlayerAdapter.buildMediaItem(mediaRequest)),
                0,
                effectivePosMs,
            )
        }

    fun startEpisodePrepareOnMain(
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

        val existingPlayer = currentPlayer()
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
            withSuppressPausePersistence {
                existingPlayer.stop()
                existingPlayer.clearMediaItems()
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

        playbackStateFlow.value = PlaybackState(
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
                outgoingSnapshot.first,
                outgoingSnapshot.second,
                outgoingSnapshot.third,
                true,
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
        val fallbackDurationMs = playbackStateFlow.value.durationMs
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
                playbackStateFlow.update {
                    it.copy(
                        isPlaying = false,
                        isBuffering = false,
                        positionMs = effectivePosMs,
                        errorMessage = "Missing episode audio URL",
                    )
                }
                return
            }
            !AudioPlayerController.isValidStreamUrl(episode.enclosureUrl) -> {
                pendingAutoPlay = false
                playbackStateFlow.update {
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

        val cachedArtworkBytes = AudioPlayerController.sanitizeMediaMetadataArtworkBytes(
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
            withSuppressPausePersistence {
                player.pause()
            }
        }

        playbackStateFlow.update {
            it.copy(
                isUsingLocalFile = usingLocal,
                isBuffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                errorMessage = null,
            )
        }
        syncSnapshotFromPlayer(player, effectivePosMs)

        // Fetch artwork asynchronously on cache miss so playback starts immediately without waiting on network
        if (cachedArtworkBytes == null && episode.podcastUuid.isNotBlank()) {
            launchAsyncArtworkMetadataUpdate(
                podcastUuid = episode.podcastUuid,
                fallbackArtworkUrl = episode.artworkUrl,
                episodeUuid = episode.uuid,
                token = token,
                mediaRequest = mediaRequest,
                requireSamePlayer = null,
            )
        }
    }

    suspend fun maybeUpgradeToLocalFile(
        player: MediaPlayerAdapter,
        targetPositionMs: Long?,
    ): Boolean {
        val uuid = loadedEpisodeUuid ?: return false
        val state = playbackStateFlow.value
        if (state.isUsingLocalFile) return false
        val tokenAtStart = prepareToken
        val localFile = withContext(ioDispatcher) {
            downloadController.getLocalAudioFileIfReady(uuid)
        } ?: return false
        if (!isLoggedInProvider() ||
            tokenAtStart != prepareToken ||
            loadedEpisodeUuid != uuid ||
            player !== currentPlayer() ||
            playbackStateFlow.value.isUsingLocalFile
        ) {
            return false
        }

        val currentState = playbackStateFlow.value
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
        val cachedArtwork = AudioPlayerController.sanitizeMediaMetadataArtworkBytes(
            artworkRepository.getCachedPngBytesOrNull(currentState.podcastUuid),
        )
        val request = PlayerMediaRequest(
            mediaId = uuid,
            uri = localFile.toURI().toString(),
            title = currentState.episodeTitle,
            podcastTitle = currentState.podcastTitle,
            artworkBytes = cachedArtwork,
        )

        withSuppressPausePersistence {
            player.setWakeMode(C.WAKE_MODE_LOCAL)
            player.setMediaItem(request, resumePos)
            player.prepare()
            if (shouldPlay) {
                player.play()
            }
        }

        playbackStateFlow.update {
            it.copy(
                isUsingLocalFile = true,
                isBuffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                positionMs = resumePos,
                errorMessage = null,
            )
        }
        if (cachedArtwork == null && currentState.podcastUuid.isNotBlank()) {
            artworkUpdateJob?.cancel()
            launchAsyncArtworkMetadataUpdate(
                podcastUuid = currentState.podcastUuid,
                fallbackArtworkUrl = null,
                episodeUuid = uuid,
                token = tokenAtStart,
                mediaRequest = request,
                requireSamePlayer = player,
            )
        }
        return true
    }

    suspend fun recoverFromCorruptLocalFile(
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
            player !== currentPlayer()
        ) {
            return
        }

        val streamUrl = episode.enclosureUrl.trim()
        if (streamUrl.isBlank() || !AudioPlayerController.isValidStreamUrl(streamUrl)) {
            return
        }

        val cachedArtwork = AudioPlayerController.sanitizeMediaMetadataArtworkBytes(
            artworkRepository.getCachedPngBytesOrNull(episode.podcastUuid),
        )
        val request = PlayerMediaRequest(
            mediaId = episode.uuid,
            uri = streamUrl,
            title = episode.title,
            podcastTitle = episode.podcastTitle,
            artworkBytes = cachedArtwork,
        )

        withSuppressPausePersistence {
            player.setWakeMode(C.WAKE_MODE_NETWORK)
            player.setMediaItem(request, resumePosMs)
            player.prepare()
            if (shouldAutoPlay) {
                invokeServiceStarter()
                player.play()
            }
        }

        playbackStateFlow.update {
            it.copy(
                isUsingLocalFile = false,
                isBuffering = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
                positionMs = resumePosMs,
                errorMessage = null,
            )
        }
        syncSnapshotFromPlayer(player, resumePosMs)
    }

    private fun launchAsyncArtworkMetadataUpdate(
        podcastUuid: String,
        fallbackArtworkUrl: String?,
        episodeUuid: String,
        token: Long,
        mediaRequest: PlayerMediaRequest,
        requireSamePlayer: MediaPlayerAdapter?,
    ) {
        artworkUpdateJob = appScope.launch(mainDispatcher) {
            val fetchedBytes = withContext(ioDispatcher) {
                runCatching {
                    artworkRepository.getMediaMetadataArtworkBytes(podcastUuid, fallbackArtworkUrl)
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            }
            val safeFetchedBytes = AudioPlayerController.sanitizeMediaMetadataArtworkBytes(fetchedBytes)
            if (safeFetchedBytes != null &&
                token == prepareToken &&
                loadedEpisodeUuid == episodeUuid
            ) {
                val activePlayer = currentPlayer()
                val matchesPlayer = requireSamePlayer == null || activePlayer === requireSamePlayer
                if (activePlayer != null && matchesPlayer && activePlayer.mediaItemCount > 0) {
                    activePlayer.updateMediaMetadata(
                        mediaRequest.copy(artworkBytes = safeFetchedBytes),
                    )
                }
            }
        }
    }
}
