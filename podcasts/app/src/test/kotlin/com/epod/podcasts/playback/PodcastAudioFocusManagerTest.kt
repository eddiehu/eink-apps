package com.epod.podcasts.playback

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PodcastAudioFocusManagerTest {

    private class FakeAudioFocusBackend(
        var nextRequestResult: Int = AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
    ) : AudioFocusBackend {
        var requestCount: Int = 0
        var abandonCount: Int = 0
        var latestListener: ((Int) -> Unit)? = null

        override fun requestFocus(listener: (Int) -> Unit): Int {
            requestCount++
            latestListener = listener
            return nextRequestResult
        }

        override fun abandonFocus() {
            abandonCount++
        }

        fun dispatchFocusChange(focusChange: Int) {
            latestListener?.invoke(focusChange)
        }
    }

    private class FakePlayer {
        var playWhenReady: Boolean = false
        var playbackState: Int = Player.STATE_IDLE
        var volume: Float = 1.0f
        var playCalls: Int = 0
        var pauseCalls: Int = 0
        var setVolumeCalls: Int = 0
        val listeners = mutableListOf<Player.Listener>()

        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    val listener = args?.firstOrNull() as? Player.Listener
                    if (listener != null && !listeners.contains(listener)) {
                        listeners.add(listener)
                    }
                    null
                }
                "removeListener" -> {
                    val listener = args?.firstOrNull() as? Player.Listener
                    if (listener != null) {
                        listeners.remove(listener)
                    }
                    null
                }
                "getPlayWhenReady" -> playWhenReady
                "getPlaybackState" -> playbackState
                "getVolume" -> volume
                "setVolume" -> {
                    setVolumeCalls++
                    volume = (args?.firstOrNull() as? Float) ?: volume
                    null
                }
                "play" -> {
                    playCalls++
                    setPlayWhenReadyInternal(true)
                    null
                }
                "pause" -> {
                    pauseCalls++
                    setPlayWhenReadyInternal(false)
                    null
                }
                "setPlayWhenReady" -> {
                    val value = (args?.firstOrNull() as? Boolean) ?: false
                    setPlayWhenReadyInternal(value)
                    null
                }
                "prepare" -> {
                    setPlaybackStateInternal(Player.STATE_BUFFERING)
                    null
                }
                "stop" -> {
                    setPlayWhenReadyInternal(false)
                    setPlaybackStateInternal(Player.STATE_IDLE)
                    null
                }
                "isPlaying" -> playWhenReady && playbackState == Player.STATE_READY
                "toString" -> "FakePlayer"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> args?.firstOrNull() === this
                else -> defaultReturnValue(method.returnType)
            }
        } as Player

        fun setPlayWhenReadyInternal(
            value: Boolean,
            reason: Int = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
        ) {
            if (playWhenReady == value) return
            playWhenReady = value
            listeners.toList().forEach { it.onPlayWhenReadyChanged(value, reason) }
        }

        fun setPlaybackStateInternal(state: Int) {
            if (playbackState == state) return
            playbackState = state
            listeners.toList().forEach { it.onPlaybackStateChanged(state) }
        }

        private fun defaultReturnValue(returnType: Class<*>): Any? = when (returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            else -> null
        }
    }

    private fun startActivePlayback(
        player: FakePlayer,
        backend: FakeAudioFocusBackend,
    ): PodcastAudioFocusManager {
        val manager = PodcastAudioFocusManager(player.proxy, backend)
        player.setPlaybackStateInternal(Player.STATE_READY)
        player.proxy.play()
        assertEquals(1, backend.requestCount)
        assertTrue(manager.hasAudioFocus)
        return manager
    }

    @Test
    fun `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK does not pause, alter volume, or abandon focus`() {
        val player = FakePlayer()
        val backend = FakeAudioFocusBackend()
        val manager = startActivePlayback(player, backend)
        val initialPauseCalls = player.pauseCalls

        backend.dispatchFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertTrue(player.playWhenReady)
        assertEquals(initialPauseCalls, player.pauseCalls)
        assertEquals(1.0f, player.volume, 0.0f)
        assertEquals(0, player.setVolumeCalls)
        assertEquals(0, backend.abandonCount)
        assertTrue(manager.hasAudioFocus)
        assertFalse(manager.resumeOnFocusGain)
    }

    @Test
    fun `AUDIOFOCUS_LOSS_TRANSIENT while playing pauses without abandoning focus and AUDIOFOCUS_GAIN resumes`() {
        val player = FakePlayer()
        val backend = FakeAudioFocusBackend()
        val manager = startActivePlayback(player, backend)

        backend.dispatchFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)

        assertFalse(player.playWhenReady)
        assertEquals(1, player.pauseCalls)
        assertEquals(0, backend.abandonCount)
        assertFalse(manager.hasAudioFocus)
        assertTrue(manager.resumeOnFocusGain)

        val playCallsBeforeGain = player.playCalls
        backend.dispatchFocusChange(AudioManager.AUDIOFOCUS_GAIN)

        assertTrue(player.playWhenReady)
        assertEquals(playCallsBeforeGain + 1, player.playCalls)
        assertTrue(manager.hasAudioFocus)
        assertFalse(manager.resumeOnFocusGain)
        assertEquals(1, backend.requestCount)
    }

    @Test
    fun `AUDIOFOCUS_LOSS_TRANSIENT while already paused does not resume on AUDIOFOCUS_GAIN`() {
        val player = FakePlayer()
        val backend = FakeAudioFocusBackend()
        val manager = PodcastAudioFocusManager(player.proxy, backend)
        player.setPlaybackStateInternal(Player.STATE_READY)

        // Even if transient loss is delivered while paused (no playback active), gain must not start playback.
        manager.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(player.playWhenReady)
        assertFalse(manager.resumeOnFocusGain)

        manager.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(player.playWhenReady)
        assertEquals(0, player.playCalls)
    }

    @Test
    fun `onExplicitPause during transient loss clears resumeOnFocusGain and abandons focus`() {
        val player = FakePlayer()
        val backend = FakeAudioFocusBackend()
        val manager = startActivePlayback(player, backend)

        backend.dispatchFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(player.playWhenReady)
        assertTrue(manager.resumeOnFocusGain)
        assertEquals(0, backend.abandonCount)

        manager.onExplicitPause()

        assertFalse(manager.resumeOnFocusGain)
        assertFalse(manager.hasAudioFocus)
        assertEquals(1, backend.abandonCount)

        // Subsequent stale AUDIOFOCUS_GAIN must not resume playback.
        val playCallsBeforeGain = player.playCalls
        backend.dispatchFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(player.playWhenReady)
        assertEquals(playCallsBeforeGain, player.playCalls)
    }

    @Test
    fun `AUDIOFOCUS_LOSS pauses, abandons focus, and subsequent AUDIOFOCUS_GAIN does not resume`() {
        val player = FakePlayer()
        val backend = FakeAudioFocusBackend()
        val manager = startActivePlayback(player, backend)

        backend.dispatchFocusChange(AudioManager.AUDIOFOCUS_LOSS)

        assertFalse(player.playWhenReady)
        assertEquals(1, player.pauseCalls)
        assertEquals(1, backend.abandonCount)
        assertFalse(manager.hasAudioFocus)
        assertFalse(manager.resumeOnFocusGain)

        val playCallsBeforeGain = player.playCalls
        backend.dispatchFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(player.playWhenReady)
        assertEquals(playCallsBeforeGain, player.playCalls)
    }

    @Test
    fun `play before prepare requests focus when entering STATE_BUFFERING`() {
        val player = FakePlayer()
        val backend = FakeAudioFocusBackend()
        val manager = PodcastAudioFocusManager(player.proxy, backend)

        // AudioPlayerController calls play() before prepare() while player is STATE_IDLE.
        player.proxy.play()
        assertEquals(0, backend.requestCount)
        assertFalse(manager.hasAudioFocus)

        // Transitioning to STATE_BUFFERING via prepare() must request focus immediately.
        player.proxy.prepare()
        assertEquals(1, backend.requestCount)
        assertTrue(manager.hasAudioFocus)
        assertTrue(player.playWhenReady)
    }

    @Test
    fun `AUDIOFOCUS_REQUEST_FAILED pauses player without calling abandonFocus`() {
        val player = FakePlayer()
        val backend = FakeAudioFocusBackend(nextRequestResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val manager = PodcastAudioFocusManager(player.proxy, backend)

        player.setPlaybackStateInternal(Player.STATE_READY)
        player.proxy.play()

        assertEquals(1, backend.requestCount)
        assertEquals(1, player.pauseCalls)
        assertFalse(player.playWhenReady)
        assertFalse(manager.hasAudioFocus)
        assertEquals(0, backend.abandonCount)
    }

    @Test
    fun `user pause, STATE_ENDED, STATE_IDLE, and release abandon focus`() {
        // User pause abandons focus
        run {
            val player = FakePlayer()
            val backend = FakeAudioFocusBackend()
            val manager = startActivePlayback(player, backend)
            player.proxy.pause()
            assertEquals(1, backend.abandonCount)
            assertFalse(manager.hasAudioFocus)
        }

        // STATE_ENDED abandons focus
        run {
            val player = FakePlayer()
            val backend = FakeAudioFocusBackend()
            val manager = startActivePlayback(player, backend)
            player.setPlaybackStateInternal(Player.STATE_ENDED)
            assertEquals(1, backend.abandonCount)
            assertFalse(manager.hasAudioFocus)
        }

        // STATE_IDLE abandons focus
        run {
            val player = FakePlayer()
            val backend = FakeAudioFocusBackend()
            val manager = startActivePlayback(player, backend)
            player.setPlaybackStateInternal(Player.STATE_IDLE)
            assertEquals(1, backend.abandonCount)
            assertFalse(manager.hasAudioFocus)
        }

        // release() abandons focus, removes listener, and ignores subsequent focus changes
        run {
            val player = FakePlayer()
            val backend = FakeAudioFocusBackend()
            val manager = startActivePlayback(player, backend)
            assertEquals(1, player.listeners.size)

            manager.release()
            assertEquals(1, backend.abandonCount)
            assertFalse(manager.hasAudioFocus)
            assertEquals(0, player.listeners.size)

            // Idempotent release and ignored focus events
            manager.release()
            assertEquals(1, backend.abandonCount)
            backend.dispatchFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertEquals(0, player.pauseCalls)
        }
    }

    @Test
    fun `AndroidAudioFocusBackend builds AudioFocusRequest with willPauseWhenDucked and speech media attributes`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val backend = AndroidAudioFocusBackend(context)
        val receivedEvents = mutableListOf<Int>()

        val request = backend.buildAudioFocusRequest { receivedEvents.add(it) }

        assertEquals(AudioManager.AUDIOFOCUS_GAIN, request.focusGain)
        assertTrue(request.willPauseWhenDucked())
        assertFalse(request.acceptsDelayedFocusGain())
        assertEquals(AudioAttributes.USAGE_MEDIA, request.audioAttributes.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, request.audioAttributes.contentType)

        // Verify requestFocus / abandonFocus round-trip and listener forwarding via ShadowAudioManager
        val audioManager = context.getSystemService(AudioManager::class.java)
        val shadowAudioManager = shadowOf(audioManager)
        val result = backend.requestFocus { receivedEvents.add(it) }
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, result)
        val lastRequest = shadowAudioManager.lastAudioFocusRequest
        assertNotNull(lastRequest)
        val frameworkRequest = lastRequest.audioFocusRequest
        assertNotNull(frameworkRequest)
        assertTrue(frameworkRequest!!.willPauseWhenDucked())
        lastRequest.listener?.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(listOf(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK), receivedEvents)

        backend.abandonFocus()
        assertNotNull(shadowAudioManager.lastAbandonedAudioFocusRequest)
    }
}
