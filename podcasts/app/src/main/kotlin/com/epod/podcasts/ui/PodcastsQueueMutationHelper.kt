package com.epod.podcasts.ui

import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.data.sync.SyncCoordinator
import com.epod.podcasts.playback.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal class PodcastsQueueMutationHelper(
    private val syncCoordinator: SyncCoordinator,
    private val playerController: PlayerController,
    private val detailController: PodcastDetailController,
    private val navigation: PodcastsNavigationCoordinator,
    private val notesStateFlow: StateFlow<NotesChaptersUiState>,
    private val scope: CoroutineScope,
    private val onShowToast: (String) -> Unit,
) {
    fun skipToNextChapter() {
        val initialUuid = playerController.playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.nowPlayingFlow.value?.uuid
            ?: return
        val initialNotes = notesStateFlow.value
        if (initialNotes.episodeUuid != initialUuid || initialNotes.chapters.isEmpty()) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val livePosMs = playerController.readCurrentPositionMs().coerceAtLeast(0L)
            val activeUuid = playerController.playbackStateFlow.value.episodeUuid
                ?: syncCoordinator.nowPlayingFlow.value?.uuid
                ?: return@launch
            val notes = notesStateFlow.value
            if (notes.episodeUuid != activeUuid || notes.chapters.isEmpty()) return@launch
            val targetMs = ChapterExtractor.nextChapterStartMs(notes.chapters, livePosMs) ?: return@launch
            playerController.seekTo(targetMs)
        }
    }

    fun skipToPreviousChapter() {
        val initialUuid = playerController.playbackStateFlow.value.episodeUuid
            ?: syncCoordinator.nowPlayingFlow.value?.uuid
            ?: return
        val initialNotes = notesStateFlow.value
        if (initialNotes.episodeUuid != initialUuid || initialNotes.chapters.isEmpty()) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val livePosMs = playerController.readCurrentPositionMs().coerceAtLeast(0L)
            val activeUuid = playerController.playbackStateFlow.value.episodeUuid
                ?: syncCoordinator.nowPlayingFlow.value?.uuid
                ?: return@launch
            val notes = notesStateFlow.value
            if (notes.episodeUuid != activeUuid || notes.chapters.isEmpty()) return@launch
            val targetMs = ChapterExtractor.previousChapterTargetMs(notes.chapters, livePosMs)
                ?: if (livePosMs > 0L) 0L else return@launch
            playerController.seekTo(targetMs)
        }
    }

    fun onPlayCandidateNow(
        candidate: QueueCandidate,
        startPositionMs: Long? = null,
    ) {
        if (candidate.uuid.isBlank()) return
        navigation.openNowPlayingForPlaybackStart()
        scope.launch {
            playerController.playCandidateNow(candidate, startPositionMs = startPositionMs)
        }
    }

    private inline fun runQueueMutation(
        toastText: String,
        crossinline block: suspend () -> Boolean,
    ) {
        scope.launch {
            if (block()) {
                onShowToast(toastText)
            }
        }
    }

    fun onPlayFeedNext(episode: FeedEpisodeEntity) =
        runQueueMutation("Added to Play Next") { playerController.playFeedEpisodeNext(episode) }

    fun onPlayFeedLast(episode: FeedEpisodeEntity) =
        runQueueMutation("Added to Play Last") { playerController.playFeedEpisodeLast(episode) }

    fun onPlayUpNextNext(episode: QueuedEpisodeEntity) =
        runQueueMutation("Moved to Play Next") { playerController.playNext(episode) }

    fun onPlayUpNextLast(episode: QueuedEpisodeEntity) =
        runQueueMutation("Moved to Play Last") { playerController.playLast(episode) }

    fun onRemoveFromUpNext(episode: QueuedEpisodeEntity) =
        runQueueMutation("Removed from Up Next") { playerController.removeFromUpNext(episode.uuid) }

    fun onMoveUpNextEpisodeBy(episode: QueuedEpisodeEntity, delta: Int) {
        if (delta == 0) return
        scope.launch {
            playerController.moveUpNextEpisodeBy(episode.uuid, delta)
        }
    }

    fun onReorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String?) {
        scope.launch {
            playerController.reorderUpNext(orderedTailUuids, expectedHeadUuid)
        }
    }

    fun onPlayCandidateNext(candidate: QueueCandidate, alreadyQueued: Boolean = false) =
        runQueueMutation(if (alreadyQueued) "Moved to Play Next" else "Added to Play Next") {
            playerController.playCandidateNext(candidate)
        }

    fun onPlayCandidateLast(candidate: QueueCandidate, alreadyQueued: Boolean = false) =
        runQueueMutation(if (alreadyQueued) "Moved to Play Last" else "Added to Play Last") {
            playerController.playCandidateLast(candidate)
        }

    fun onRemoveCandidateFromUpNext(episodeUuid: String) =
        runQueueMutation("Removed from Up Next") { playerController.removeFromUpNext(episodeUuid) }

    fun onMarkCandidatePlayed(candidate: QueueCandidate) {
        val pb = playerController.playbackStateFlow.value
        val autoPlayNext = (pb.isPlaying || pb.isBuffering) && pb.episodeUuid == candidate.uuid
        runQueueMutation("Marked as played") {
            val succeeded = playerController.markCandidatePlayed(candidate, autoPlayNext = autoPlayNext)
            if (succeeded) {
                detailController.onMarkCandidatePlayedSucceeded(candidate)
            }
            succeeded
        }
    }

    fun onMarkCandidateUnplayed(candidate: QueueCandidate) =
        runQueueMutation("Marked as unplayed") {
            val succeeded = playerController.markCandidateUnplayed(candidate)
            if (succeeded) {
                detailController.onMarkCandidateUnplayedSucceeded(candidate)
            }
            succeeded
        }

    fun onConfirmMarkPlayed() {
        navigation.setTopBarMode(NowPlayingTopBarMode.Default)
        val pb = playerController.playbackStateFlow.value
        val autoPlayNext = pb.isPlaying || pb.isBuffering
        scope.launch {
            playerController.markCurrentPlayed(autoPlayNext = autoPlayNext)
        }
    }

    fun seekToTimestampAndReturnToPlayer(positionMs: Long) {
        playerController.seekTo(positionMs)
        val pb = playerController.playbackStateFlow.value
        if (!pb.isPlaying && !pb.isBuffering) {
            playerController.play()
        }
        navigation.openNowPlaying(retryArtwork = false)
    }
}

internal fun normalizeNowPlayingForUi(episode: QueuedEpisodeEntity?): QueuedEpisodeEntity? =
    episode?.copy(
        playingStatus = 0,
        downloadStatus = DownloadStatus.PENDING,
        downloadProgressPct = 0,
        localAudioPath = null,
        playedUpToMs = 0L,
        localModifiedAtMs = 0L,
    )

internal fun normalizeQueueForUi(queue: List<QueuedEpisodeEntity>): List<QueuedEpisodeEntity> {
    if (queue.isEmpty()) return queue
    val head = queue[0]
    val normalizedHead = normalizeNowPlayingForUi(head)!!
    return if (normalizedHead != head) {
        if (queue.size == 1) listOf(normalizedHead) else listOf(normalizedHead) + queue.drop(1)
    } else {
        queue
    }
}

internal fun normalizeFeedForUi(
    feed: List<FeedEpisodeEntity>,
    activeNowPlayingUuid: String?,
): List<FeedEpisodeEntity> {
    if (activeNowPlayingUuid == null || feed.isEmpty()) return feed
    var changed = false
    val mapped = feed.map { ep ->
        if (ep.uuid == activeNowPlayingUuid && (ep.playedUpToMs != 0L || ep.playingStatus != 0)) {
            changed = true
            ep.copy(playedUpToMs = 0L, playingStatus = 0)
        } else {
            ep
        }
    }
    return if (changed) mapped else feed
}
