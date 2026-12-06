package com.epod.podcasts.playback

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.DeviceInfo
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.epod.podcasts.MainActivity
import com.epod.podcasts.PodcastsApplication
import com.epod.podcasts.R
import com.epod.podcasts.api.AuthStore
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@UnstableApi
internal interface PlaybackServiceDependencies {
    val authStore: AuthStore
    val appScope: CoroutineScope
    val resumptionDispatcher: CoroutineDispatcher
    fun getOrCreatePlayer(): Player
    fun skipBack15s()
    fun skipForward30s()
    fun isPreparingEpisode(): Boolean
    fun isPreparingWithAutoPlay(): Boolean
    fun onDirectSessionPlayStarting()
    fun play()
    fun pause()
    suspend fun resolvePlaybackResumptionTarget(): MediaSession.MediaItemsWithStartPosition?
}

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pauseGraceDeadlineUptimeMs: Long = 0L
    private var resumptionJob: Job? = null
    private var isDestroyed = false
    private var suppressFallbackPlayDepth = 0
    @OptIn(UnstableApi::class)
    private var activeResumptionFuture: SettableFuture<MediaSession.MediaItemsWithStartPosition>? = null
    private var startedPlaceholderForegroundForMediaButton = false

    private val mediaButtonPlaceholderTimeoutRunnable = Runnable {
        clearMediaButtonPlaceholderAndStopIfIdle()
    }

    private val pauseGraceDetachRunnable = Runnable {
        pauseGraceDeadlineUptimeMs = 0L
        val session = mediaSession ?: return@Runnable
        if (!session.player.playWhenReady) {
            detachForegroundAfterPauseGrace(session)
        }
    }

    @OptIn(UnstableApi::class)
    private var cachedDependencies: PlaybackServiceDependencies? = null

    @OptIn(UnstableApi::class)
    private fun resolveDependencies(): PlaybackServiceDependencies? {
        cachedDependencies?.let { return it }
        val override = testDependenciesProvider?.invoke()
        val resolved = override ?: (application as? PodcastsApplication)?.let { app ->
            val container = app.container
            val controller = container.audioPlayerController
            object : PlaybackServiceDependencies {
                override val authStore: AuthStore get() = container.authStore
                override val appScope: CoroutineScope get() = container.appScope
                override val resumptionDispatcher: CoroutineDispatcher get() = Dispatchers.Main.immediate
                override fun getOrCreatePlayer(): Player = controller.getOrCreateExoPlayer()
                override fun skipBack15s() = controller.skipBack15s()
                override fun skipForward30s() = controller.skipForward30s()
                override fun isPreparingEpisode(): Boolean = controller.isPreparingEpisode()
                override fun isPreparingWithAutoPlay(): Boolean = controller.isPreparingWithAutoPlay()
                override fun onDirectSessionPlayStarting() = controller.onDirectSessionPlayStarting()
                override fun play() = controller.play()
                override fun pause() = controller.pause()
                override suspend fun resolvePlaybackResumptionTarget(): MediaSession.MediaItemsWithStartPosition? =
                    controller.resolvePlaybackResumptionTarget()
            }
        }
        cachedDependencies = resolved
        return resolved
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        ensureSilentPlaybackNotificationChannel(this)

        val baseNotificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId(PLAYBACK_NOTIFICATION_CHANNEL_ID)
            .setChannelName(R.string.playback_channel_name)
            .build()
            .apply {
                setSmallIcon(R.drawable.ic_notification_podcast)
            }
        val notificationProvider = PauseGraceMediaNotificationProvider(
            delegate = baseNotificationProvider,
            isHoldingPauseGrace = { session ->
                pauseGraceDeadlineUptimeMs != 0L &&
                    shouldHoldForegroundDuringPause(
                        startInForegroundRequired = false,
                        isPlaybackOngoing = isPlaybackOngoing,
                        hasLoadedPausedItem = hasLoadedPausedItem(session.player),
                        nowUptimeMs = SystemClock.uptimeMillis(),
                        pauseGraceDeadlineUptimeMs = pauseGraceDeadlineUptimeMs,
                    )
            },
            onGraceNotificationUpdate = { session ->
                onUpdateNotification(session, /* startInForegroundRequired = */ false)
            },
        )
        setMediaNotificationProvider(notificationProvider)

        val deps = requireNotNull(resolveDependencies()) {
            "PlaybackService requires PodcastsApplication or testDependenciesProvider"
        }
        val exoPlayer = deps.getOrCreatePlayer()
        val sessionPlayer = SkipToSeekForwardingPlayer(
            player = exoPlayer,
            onSkipBack = deps::skipBack15s,
            onSkipForward = deps::skipForward30s,
            isPreparing = deps::isPreparingEpisode,
            shouldSuppressPlay = { isDestroyed || suppressFallbackPlayDepth > 0 },
            onBeforeDirectPlay = deps::onDirectSessionPlayStarting,
            onPlayAsync = deps::play,
            onPause = deps::pause,
        )

        val activityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val session = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(activityIntent)
            .setCallback(SecureMediaSessionCallback())
            .build()

        mediaSession = session
        addSession(session)
    }

    @OptIn(UnstableApi::class)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON && !isPlaybackOngoing) {
            startMediaButtonPlaceholderForeground()
            val deps = resolveDependencies()
            if (deps?.authStore?.isLoggedIn == false) {
                mainHandler.post { clearMediaButtonPlaceholderAndStopIfIdle(startId) }
                return START_NOT_STICKY
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    @OptIn(UnstableApi::class)
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        val session = mediaSession ?: return null
        val allowed = isAllowedController(
            controllerUid = controllerInfo.uid,
            packageName = controllerInfo.packageName,
            isTrusted = controllerInfo.isTrusted,
            isNotificationController = session.isMediaNotificationController(controllerInfo),
            myUid = Process.myUid(),
            myPackageName = packageName,
        )
        return if (allowed) session else null
    }

    @OptIn(UnstableApi::class)
    override fun onUpdateNotification(
        session: MediaSession,
        startInForegroundRequired: Boolean,
    ) {
        if (startInForegroundRequired) {
            startedPlaceholderForegroundForMediaButton = false
            mainHandler.removeCallbacks(mediaButtonPlaceholderTimeoutRunnable)
            cancelPauseGraceTimer()
            super.onUpdateNotification(session, true)
            return
        }
        val player = session.player
        val nowUptimeMs = SystemClock.uptimeMillis()
        if (shouldHoldForegroundDuringPause(
                startInForegroundRequired = false,
                isPlaybackOngoing = isPlaybackOngoing,
                hasLoadedPausedItem = hasLoadedPausedItem(player),
                nowUptimeMs = nowUptimeMs,
                pauseGraceDeadlineUptimeMs = pauseGraceDeadlineUptimeMs,
            )
        ) {
            if (pauseGraceDeadlineUptimeMs == 0L) {
                val delayMs = PAUSE_FOREGROUND_GRACE_MS
                // Match Handler.postDelayed's uptimeMillis clock; intentionally avoid AlarmManager wakeups for 0 Hz screen-off.
                pauseGraceDeadlineUptimeMs = nowUptimeMs + delayMs
                mainHandler.removeCallbacks(pauseGraceDetachRunnable)
                mainHandler.postDelayed(pauseGraceDetachRunnable, delayMs)
            }
            try {
                super.onUpdateNotification(session, true)
                return
            } catch (_: IllegalStateException) {
                cancelPauseGraceTimer()
            }
        } else {
            cancelPauseGraceTimer()
        }
        super.onUpdateNotification(session, false)
    }

    private fun hasLoadedPausedItem(player: Player): Boolean =
        player.mediaItemCount > 0 &&
            !player.playWhenReady &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)

    @OptIn(UnstableApi::class)
    private fun startMediaButtonPlaceholderForeground() {
        ensureSilentPlaybackNotificationChannel(this)
        val notification = NotificationCompat.Builder(this, PLAYBACK_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_podcast)
            .setContentTitle(getString(R.string.app_name))
            .setSilent(true)
            .build()
        val foregroundServiceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        val started = runCatching {
            ServiceCompat.startForeground(
                this,
                DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                notification,
                foregroundServiceType,
            )
        }.isSuccess
        if (started) {
            startedPlaceholderForegroundForMediaButton = true
            mainHandler.removeCallbacks(mediaButtonPlaceholderTimeoutRunnable)
            mainHandler.postDelayed(mediaButtonPlaceholderTimeoutRunnable, MEDIA_BUTTON_PLACEHOLDER_TIMEOUT_MS)
        }
    }

    @OptIn(UnstableApi::class)
    internal fun clearMediaButtonPlaceholderAndStopIfIdle(startId: Int? = null) {
        mainHandler.removeCallbacks(mediaButtonPlaceholderTimeoutRunnable)
        val deps = resolveDependencies()
        if (isPlaybackOngoing || mediaSession?.player?.playWhenReady == true) {
            startedPlaceholderForegroundForMediaButton = false
            return
        }
        val stillPreparingPlay = activeResumptionFuture != null ||
            deps?.isPreparingWithAutoPlay() == true
        if (stillPreparingPlay) {
            if (startedPlaceholderForegroundForMediaButton) {
                mainHandler.postDelayed(
                    mediaButtonPlaceholderTimeoutRunnable,
                    MEDIA_BUTTON_PLACEHOLDER_TIMEOUT_MS,
                )
            }
            return
        }
        val wasPlaceholderStarted = startedPlaceholderForegroundForMediaButton
        startedPlaceholderForegroundForMediaButton = false
        if (wasPlaceholderStarted) {
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        }
        if (startId != null) {
            stopSelf(startId)
        } else if (wasPlaceholderStarted) {
            stopSelf()
        }
    }

    @OptIn(UnstableApi::class)
    private fun detachForegroundAfterPauseGrace(session: MediaSession) {
        super.onUpdateNotification(session, false)
    }

    private fun cancelPauseGraceTimer() {
        pauseGraceDeadlineUptimeMs = 0L
        mainHandler.removeCallbacks(pauseGraceDetachRunnable)
    }

    private inline fun runWithSuppressedPlay(block: () -> Unit) {
        suppressFallbackPlayDepth++
        try {
            block()
        } finally {
            suppressFallbackPlayDepth--
        }
    }

    @OptIn(UnstableApi::class)
    private fun cancelPendingResumption() {
        val previousFuture = activeResumptionFuture
        activeResumptionFuture = null
        resumptionJob?.cancel()
        resumptionJob = null
        if (previousFuture != null && !previousFuture.isDone) {
            runWithSuppressedPlay {
                previousFuture.cancel(false)
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            cancelPauseGraceTimer()
            clearMediaButtonPlaceholderAndStopIfIdle()
            stopSelf()
        }
    }

    override fun onDestroy() {
        isDestroyed = true
        cancelPauseGraceTimer()
        mainHandler.removeCallbacks(mediaButtonPlaceholderTimeoutRunnable)
        cancelPendingResumption()
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    @OptIn(UnstableApi::class)
    private inner class SecureMediaSessionCallback : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val myUid = Process.myUid()
            val isNotificationCtrl = session.isMediaNotificationController(controller)
            val allowed = isAllowedController(
                controllerUid = controller.uid,
                packageName = controller.packageName,
                isTrusted = controller.isTrusted,
                isNotificationController = isNotificationCtrl,
                myUid = myUid,
                myPackageName = packageName,
            )
            if (!allowed) {
                return MediaSession.ConnectionResult.reject()
            }

            val playerCommands = buildPlayerCommandsForController(
                isOwnOrNotificationController = controller.uid == myUid || isNotificationCtrl,
            )
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommands)
                .build()
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val allowed = isAllowedController(
                controllerUid = controller.uid,
                packageName = controller.packageName,
                isTrusted = controller.isTrusted,
                isNotificationController = mediaSession.isMediaNotificationController(controller),
                myUid = Process.myUid(),
                myPackageName = packageName,
            )
            if (isDestroyed || !allowed) {
                val rejected = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                mainHandler.post {
                    runWithSuppressedPlay {
                        rejected.setException(SecurityException("Controller not allowed"))
                    }
                    clearMediaButtonPlaceholderAndStopIfIdle()
                }
                return rejected
            }

            cancelPendingResumption()
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            activeResumptionFuture = future
            val deps = requireNotNull(resolveDependencies())
            resumptionJob = deps.appScope.launch(deps.resumptionDispatcher) {
                try {
                    val target = deps.resolvePlaybackResumptionTarget()
                    if (activeResumptionFuture === future) {
                        activeResumptionFuture = null
                    }
                    if (target != null && !isDestroyed) {
                        future.set(target)
                    } else {
                        runWithSuppressedPlay {
                            future.setException(UnsupportedOperationException("No resumable episode in Up Next"))
                        }
                        clearMediaButtonPlaceholderAndStopIfIdle()
                    }
                } catch (ce: CancellationException) {
                    if (activeResumptionFuture === future) {
                        activeResumptionFuture = null
                    }
                    if (!future.isDone) {
                        runWithSuppressedPlay {
                            future.cancel(false)
                        }
                    }
                    throw ce
                } catch (t: Throwable) {
                    if (activeResumptionFuture === future) {
                        activeResumptionFuture = null
                    }
                    runWithSuppressedPlay {
                        future.setException(t)
                    }
                    clearMediaButtonPlaceholderAndStopIfIdle()
                }
            }
            return future
        }
    }

    companion object {
        @VisibleForTesting
        @OptIn(UnstableApi::class)
        internal var testDependenciesProvider: (() -> PlaybackServiceDependencies)? = null

        const val PLAYBACK_NOTIFICATION_CHANNEL_ID = "epod_podcasts_playback_silent"
        internal const val LEGACY_MEDIA_CONTROLLER_PACKAGE = "android.media.session.MediaController"
        internal const val PAUSE_FOREGROUND_GRACE_MS = 10 * 60_000L
        internal const val MEDIA_BUTTON_PLACEHOLDER_TIMEOUT_MS = 3_000L

        internal fun shouldHoldForegroundDuringPause(
            startInForegroundRequired: Boolean,
            isPlaybackOngoing: Boolean,
            hasLoadedPausedItem: Boolean,
            nowUptimeMs: Long,
            pauseGraceDeadlineUptimeMs: Long,
        ): Boolean {
            if (startInForegroundRequired || !isPlaybackOngoing || !hasLoadedPausedItem) {
                return false
            }
            return pauseGraceDeadlineUptimeMs == 0L || nowUptimeMs < pauseGraceDeadlineUptimeMs
        }

        /**
         * Allows our own process, Android System UI (`SYSTEM_UID`), Bluetooth AVRCP (`BLUETOOTH_UID`),
         * MediaSessionManager-trusted controllers, Media3's own notification controller, and Media3's
         * legacy/fallback media-button callers (`uid == -1` with legacy stub, own package, or
         * `MediaSessionService.SERVICE_INTERFACE`), while rejecting untrusted third-party apps.
         */
        @SuppressLint("InlinedApi")
        internal fun isAllowedController(
            controllerUid: Int,
            packageName: String,
            isTrusted: Boolean,
            isNotificationController: Boolean,
            myUid: Int,
            myPackageName: String = "",
        ): Boolean {
            return controllerUid == myUid ||
                controllerUid == Process.SYSTEM_UID ||
                controllerUid == Process.BLUETOOTH_UID ||
                isTrusted ||
                isNotificationController ||
                (
                    controllerUid == -1 && (
                        packageName == LEGACY_MEDIA_CONTROLLER_PACKAGE ||
                            (myPackageName.isNotBlank() && packageName == myPackageName) ||
                            packageName == SERVICE_INTERFACE
                        )
                    )
        }

        internal fun disallowedExternalPlayerCommands(): Set<Int> = setOf(
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_CHANGE_MEDIA_ITEMS,
        )

        /**
         * Strips `COMMAND_SET_MEDIA_ITEM` and `COMMAND_CHANGE_MEDIA_ITEMS` for external controllers
         * so external callers cannot replace `ExoPlayer` media URIs while preserving AVRCP transport/seek.
         */
        @OptIn(UnstableApi::class)
        internal fun buildPlayerCommandsForController(isOwnOrNotificationController: Boolean): Player.Commands {
            if (isOwnOrNotificationController) {
                return MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
            }
            val builder = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
            for (cmd in disallowedExternalPlayerCommands()) {
                builder.remove(cmd)
            }
            return builder.build()
        }

        /**
         * MuditaOS K hardening: creates a strictly silent `IMPORTANCE_LOW` notification channel
         * (null sound, zero vibration, no badge) so background playback never triggers chimes.
         */
        fun ensureSilentPlaybackNotificationChannel(context: Context) {
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
            val existing = manager.getNotificationChannel(PLAYBACK_NOTIFICATION_CHANNEL_ID)
            if (existing != null) return

            val channel = NotificationChannel(
                PLAYBACK_NOTIFICATION_CHANNEL_ID,
                context.getString(R.string.playback_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.playback_channel_description)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
}

@OptIn(UnstableApi::class)
internal class PauseGraceMediaNotificationProvider(
    private val delegate: MediaNotification.Provider,
    private val isHoldingPauseGrace: (MediaSession) -> Boolean,
    private val onGraceNotificationUpdate: (MediaSession) -> Unit,
) : MediaNotification.Provider {

    private var isDispatchingGraceUpdate = false

    override fun createNotification(
        mediaSession: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        val wrappedCallback = MediaNotification.Provider.Callback { updatedNotification ->
            if (isHoldingPauseGrace(mediaSession) && !isDispatchingGraceUpdate) {
                isDispatchingGraceUpdate = true
                try {
                    onGraceNotificationUpdate(mediaSession)
                } finally {
                    isDispatchingGraceUpdate = false
                }
            } else {
                onNotificationChangedCallback.onNotificationChanged(updatedNotification)
            }
        }
        return delegate.createNotification(
            mediaSession,
            customLayout,
            actionFactory,
            wrappedCallback,
        )
    }

    override fun handleCustomCommand(
        session: MediaSession,
        action: String,
        extras: Bundle,
    ): Boolean = delegate.handleCustomCommand(session, action, extras)
}

/**
 * Remaps MediaSession/AVRCP previous- and next-track commands (earbud taps, lockscreen/notification
 * controls, wired headset buttons) as well as seek-back/seek-forward actions to the app's
 * configured -15s rewind and +30s fast-forward handlers.
 */
@OptIn(UnstableApi::class)
internal class SkipToSeekForwardingPlayer(
    player: Player,
    private val onSkipBack: () -> Unit,
    private val onSkipForward: () -> Unit,
    private val seekBackIncrementMs: Long = PlayerController.SKIP_BACK_INCREMENT_MS,
    private val seekForwardIncrementMs: Long = PlayerController.SKIP_FORWARD_INCREMENT_MS,
    private val isPreparing: () -> Boolean = { false },
    private val shouldSuppressPlay: () -> Boolean = { false },
    private val onBeforeDirectPlay: () -> Unit = {},
    private val onPlayAsync: () -> Unit = { player.play() },
    private val onPause: () -> Unit = { player.pause() },
) : ForwardingPlayer(player) {

    override fun prepare() {
        if (shouldSuppressPlay()) {
            return
        }
        super.prepare()
    }

    override fun seekToDefaultPosition() {
        if (shouldSuppressPlay()) {
            return
        }
        super.seekToDefaultPosition()
    }

    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        if (shouldSuppressPlay()) {
            return
        }
        super.seekToDefaultPosition(mediaItemIndex)
    }

    override fun play() {
        if (shouldSuppressPlay()) {
            return
        }
        if (wrappedPlayer.mediaItemCount > 0 &&
            wrappedPlayer.playbackState != Player.STATE_IDLE &&
            wrappedPlayer.playbackState != Player.STATE_ENDED &&
            !isPreparing()
        ) {
            onBeforeDirectPlay()
            super.play()
        } else {
            onPlayAsync()
        }
    }

    override fun pause() {
        onPause()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) {
            play()
        } else {
            pause()
        }
    }

    override fun getSeekBackIncrement(): Long = seekBackIncrementMs

    override fun getSeekForwardIncrement(): Long = seekForwardIncrementMs

    override fun seekBack() = onSkipBack()

    override fun seekToPrevious() = onSkipBack()

    override fun seekToPreviousMediaItem() = onSkipBack()

    @Deprecated("Deprecated in Java")
    override fun seekToPreviousWindow() = onSkipBack()

    @Deprecated("Deprecated in Java")
    override fun previous() = onSkipBack()

    override fun seekForward() = onSkipForward()

    override fun seekToNext() = onSkipForward()

    override fun seekToNextMediaItem() = onSkipForward()

    @Deprecated("Deprecated in Java")
    override fun seekToNextWindow() = onSkipForward()

    @Deprecated("Deprecated in Java")
    override fun next() = onSkipForward()

    override fun getAvailableCommands(): Player.Commands =
        augmentAvailableCommands(super.getAvailableCommands(), hasActiveNonAdItem())

    override fun isCommandAvailable(command: Int): Boolean {
        return when (command) {
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            -> super.isCommandAvailable(command) ||
                super.isCommandAvailable(Player.COMMAND_SEEK_BACK) ||
                hasActiveNonAdItem()

            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            -> super.isCommandAvailable(command) ||
                super.isCommandAvailable(Player.COMMAND_SEEK_FORWARD) ||
                hasActiveNonAdItem()

            else -> super.isCommandAvailable(command)
        }
    }

    override fun addListener(listener: Player.Listener) {
        super.addListener(CommandsAugmentingListener(this, listener))
    }

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(CommandsAugmentingListener(this, listener))
    }

    private fun hasActiveNonAdItem(): Boolean =
        wrappedPlayer.mediaItemCount > 0 && !wrappedPlayer.isPlayingAd

    /**
     * Explicit forwarding is mandatory: Kotlin `by delegate` does not forward Java interface
     * `default` methods (`KT-18324`), which causes `MediaSession`/`MediaNotificationManager` to
     * silently miss `onPlaybackStateChanged`, `onPlayWhenReadyChanged`, `onTimelineChanged`, etc.
     */
    private class CommandsAugmentingListener(
        private val owner: SkipToSeekForwardingPlayer,
        private val delegate: Player.Listener,
    ) : Player.Listener {

        override fun onEvents(player: Player, events: Player.Events) {
            delegate.onEvents(player, events)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            delegate.onTimelineChanged(timeline, reason)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            delegate.onMediaItemTransition(mediaItem, reason)
        }

        override fun onTracksChanged(tracks: Tracks) {
            delegate.onTracksChanged(tracks)
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            delegate.onMediaMetadataChanged(mediaMetadata)
        }

        override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) {
            delegate.onPlaylistMetadataChanged(mediaMetadata)
        }

        override fun onIsLoadingChanged(isLoading: Boolean) {
            delegate.onIsLoadingChanged(isLoading)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onLoadingChanged(isLoading: Boolean) {
            delegate.onLoadingChanged(isLoading)
        }

        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
            delegate.onAvailableCommandsChanged(
                augmentAvailableCommands(availableCommands, owner.hasActiveNonAdItem()),
            )
        }

        override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) {
            delegate.onTrackSelectionParametersChanged(parameters)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) {
            delegate.onPlayerStateChanged(playWhenReady, playbackState)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            delegate.onPlaybackStateChanged(playbackState)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            delegate.onPlayWhenReadyChanged(playWhenReady, reason)
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            delegate.onPlaybackSuppressionReasonChanged(playbackSuppressionReason)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            delegate.onIsPlayingChanged(isPlaying)
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            delegate.onRepeatModeChanged(repeatMode)
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            delegate.onShuffleModeEnabledChanged(shuffleModeEnabled)
        }

        override fun onPlayerError(error: PlaybackException) {
            delegate.onPlayerError(error)
        }

        override fun onPlayerErrorChanged(error: PlaybackException?) {
            delegate.onPlayerErrorChanged(error)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onPositionDiscontinuity(reason: Int) {
            delegate.onPositionDiscontinuity(reason)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            delegate.onPositionDiscontinuity(oldPosition, newPosition, reason)
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            delegate.onPlaybackParametersChanged(playbackParameters)
        }

        override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) {
            delegate.onSeekBackIncrementChanged(seekBackIncrementMs)
        }

        override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) {
            delegate.onSeekForwardIncrementChanged(seekForwardIncrementMs)
        }

        override fun onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs: Long) {
            delegate.onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs)
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            delegate.onAudioSessionIdChanged(audioSessionId)
        }

        override fun onAudioAttributesChanged(audioAttributes: AudioAttributes) {
            delegate.onAudioAttributesChanged(audioAttributes)
        }

        override fun onVolumeChanged(volume: Float) {
            delegate.onVolumeChanged(volume)
        }

        override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) {
            delegate.onSkipSilenceEnabledChanged(skipSilenceEnabled)
        }

        override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) {
            delegate.onDeviceInfoChanged(deviceInfo)
        }

        override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) {
            delegate.onDeviceVolumeChanged(volume, muted)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            delegate.onVideoSizeChanged(videoSize)
        }

        override fun onSurfaceSizeChanged(width: Int, height: Int) {
            delegate.onSurfaceSizeChanged(width, height)
        }

        override fun onRenderedFirstFrame() {
            delegate.onRenderedFirstFrame()
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCues(cues: List<Cue>) {
            delegate.onCues(cues)
        }

        override fun onCues(cueGroup: CueGroup) {
            delegate.onCues(cueGroup)
        }

        override fun onMetadata(metadata: Metadata) {
            delegate.onMetadata(metadata)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CommandsAugmentingListener) return false
            return owner === other.owner && delegate == other.delegate
        }

        override fun hashCode(): Int =
            31 * System.identityHashCode(owner) + delegate.hashCode()
    }

    companion object {
        /**
         * Single-item podcast timelines omit `COMMAND_SEEK_TO_NEXT` (and cold-start `STATE_IDLE`
         * timelines omit `COMMAND_SEEK_BACK`/`COMMAND_SEEK_FORWARD`), which causes Bluetooth AVRCP
         * and media notifications to drop Next/Prev track actions. Advertise both skip and seek
         * commands whenever seeking is possible or an episode is loaded.
         */
        internal fun augmentAvailableCommands(
            baseCommands: Player.Commands,
            hasActiveItem: Boolean,
        ): Player.Commands {
            val canSeekBack = baseCommands.contains(Player.COMMAND_SEEK_BACK) || hasActiveItem
            val canSeekForward = baseCommands.contains(Player.COMMAND_SEEK_FORWARD) || hasActiveItem
            if (!canSeekBack && !canSeekForward) {
                return baseCommands
            }
            val builder = baseCommands.buildUpon()
            if (canSeekBack) {
                builder.addAll(
                    Player.COMMAND_SEEK_BACK,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                )
            }
            if (canSeekForward) {
                builder.addAll(
                    Player.COMMAND_SEEK_FORWARD,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                )
            }
            return builder.build()
        }
    }
}
