package com.epod.podcasts.playback

import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import kotlinx.coroutines.flow.StateFlow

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
