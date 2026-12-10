package com.epod.podcasts.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import androidx.media3.common.Player

internal interface AudioFocusBackend {
    fun requestFocus(listener: (Int) -> Unit): Int
    fun abandonFocus()
}

internal class AndroidAudioFocusBackend(
    context: Context,
) : AudioFocusBackend {

    private val audioManager: AudioManager? =
        (context.applicationContext ?: context).getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentFocusRequest: AudioFocusRequest? = null

    override fun requestFocus(listener: (Int) -> Unit): Int {
        val manager = audioManager ?: return AudioManager.AUDIOFOCUS_REQUEST_FAILED
        currentFocusRequest?.let { previous ->
            currentFocusRequest = null
            manager.abandonAudioFocusRequest(previous)
        }
        val request = buildAudioFocusRequest(listener)
        val result = manager.requestAudioFocus(request)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            currentFocusRequest = request
        }
        return result
    }

    override fun abandonFocus() {
        val request = currentFocusRequest ?: return
        currentFocusRequest = null
        audioManager?.abandonAudioFocusRequest(request)
    }

    @VisibleForTesting
    internal fun buildAudioFocusRequest(listener: (Int) -> Unit): AudioFocusRequest {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        return AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            // Opt out of Android 8+ automatic stream ducking in AudioService so notifications
            // deliver AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK to our listener (where we ignore it)
            // instead of lowering podcast volume in the mixer.
            .setWillPauseWhenDucked(true)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ focusChange -> listener(focusChange) }, mainHandler)
            .build()
    }
}

/**
 * Manages Android audio focus for podcast playback so transient ducking requests
 * (such as incoming notification sounds) neither pause nor duck podcast audio, while
 * phone calls, alarms, and competing media apps continue to pause/resume normally.
 */
class PodcastAudioFocusManager internal constructor(
    private val player: Player,
    private val backend: AudioFocusBackend,
) {

    constructor(context: Context, player: Player) : this(
        player = player,
        backend = AndroidAudioFocusBackend(context),
    )

    internal var hasAudioFocus: Boolean = false
        private set
    internal var hasRequestedFocus: Boolean = false
        private set
    internal var resumeOnFocusGain: Boolean = false
        private set
    private var isHandlingTransientPause: Boolean = false
    private var isReleased: Boolean = false

    private val playerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            syncFocusForPlayerState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            syncFocusForPlayerState()
        }
    }

    init {
        player.addListener(playerListener)
    }

    private fun syncFocusForPlayerState() {
        if (isReleased) return
        val isActiveState = isActivePlaybackState(player.playbackState)
        if (player.playWhenReady && isActiveState) {
            resumeOnFocusGain = false
            if (!hasAudioFocus) {
                val result = backend.requestFocus(::onAudioFocusChange)
                if (isReleased) {
                    if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        backend.abandonFocus()
                    }
                    return
                }
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    hasAudioFocus = true
                    hasRequestedFocus = true
                } else {
                    player.pause()
                }
            }
        } else if (!isActiveState) {
            resumeOnFocusGain = false
            abandonFocusIfNeeded()
        } else if (!isHandlingTransientPause) {
            resumeOnFocusGain = false
            abandonFocusIfNeeded()
        }
    }

    internal fun onAudioFocusChange(focusChange: Int) {
        if (isReleased) return
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Intentionally ignore ducking requests (notifications): do not pause,
                // lower volume, abandon focus, or modify resumeOnFocusGain.
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                if (player.playWhenReady && isActivePlaybackState(player.playbackState)) {
                    resumeOnFocusGain = true
                    isHandlingTransientPause = true
                    try {
                        player.pause()
                    } finally {
                        isHandlingTransientPause = false
                    }
                }
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                abandonFocusIfNeeded()
                if (player.playWhenReady) {
                    player.pause()
                }
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                if (!hasRequestedFocus) return
                hasAudioFocus = true
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    if (isActivePlaybackState(player.playbackState)) {
                        player.play()
                    }
                }
            }
        }
    }

    fun onExplicitPause() {
        if (isReleased) return
        resumeOnFocusGain = false
        abandonFocusIfNeeded()
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        resumeOnFocusGain = false
        player.removeListener(playerListener)
        abandonFocusIfNeeded()
    }

    private fun abandonFocusIfNeeded() {
        hasAudioFocus = false
        if (hasRequestedFocus) {
            hasRequestedFocus = false
            backend.abandonFocus()
        }
    }

    private fun isActivePlaybackState(playbackState: Int): Boolean =
        playbackState != Player.STATE_IDLE && playbackState != Player.STATE_ENDED
}
