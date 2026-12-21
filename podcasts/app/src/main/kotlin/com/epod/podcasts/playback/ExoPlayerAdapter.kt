package com.epod.podcasts.playback

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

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
