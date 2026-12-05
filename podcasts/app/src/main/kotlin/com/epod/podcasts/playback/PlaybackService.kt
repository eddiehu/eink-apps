package com.epod.podcasts.playback

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.epod.podcasts.MainActivity
import com.epod.podcasts.PodcastsApplication
import com.epod.podcasts.R

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        ensureSilentPlaybackNotificationChannel(this)

        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId(PLAYBACK_NOTIFICATION_CHANNEL_ID)
            .setChannelName(R.string.playback_channel_name)
            .build()
            .apply {
                setSmallIcon(R.drawable.ic_notification_podcast)
            }
        setMediaNotificationProvider(notificationProvider)

        val app = application as PodcastsApplication
        val playerController = app.container.audioPlayerController
        val exoPlayer = playerController.getOrCreateExoPlayer()
        val sessionPlayer = SkipToSeekForwardingPlayer(
            player = exoPlayer,
            onSkipBack = playerController::skipBack15s,
            onSkipForward = playerController::skipForward30s,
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
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        val session = mediaSession ?: return null
        val allowed = isAllowedController(
            controllerUid = controllerInfo.uid,
            packageName = controllerInfo.packageName,
            isTrusted = controllerInfo.isTrusted,
            isNotificationController = session.isMediaNotificationController(controllerInfo),
            myUid = Process.myUid(),
        )
        return if (allowed) session else null
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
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
    }

    companion object {
        const val PLAYBACK_NOTIFICATION_CHANNEL_ID = "epod_podcasts_playback_silent"
        internal const val LEGACY_MEDIA_CONTROLLER_PACKAGE = "android.media.session.MediaController"

        /**
         * Allows our own process, Android System UI (`SYSTEM_UID`), Bluetooth AVRCP (`BLUETOOTH_UID`),
         * MediaSessionManager-trusted controllers, Media3's own notification controller, and Media3's
         * legacy media-button/notification stub (`uid == -1` & `"android.media.session.MediaController"`),
         * while rejecting untrusted third-party apps.
         */
        @SuppressLint("InlinedApi")
        internal fun isAllowedController(
            controllerUid: Int,
            packageName: String,
            isTrusted: Boolean,
            isNotificationController: Boolean,
            myUid: Int,
        ): Boolean {
            return controllerUid == myUid ||
                controllerUid == Process.SYSTEM_UID ||
                controllerUid == Process.BLUETOOTH_UID ||
                isTrusted ||
                isNotificationController ||
                (controllerUid == -1 && packageName == LEGACY_MEDIA_CONTROLLER_PACKAGE)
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
) : ForwardingPlayer(player) {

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

    private class CommandsAugmentingListener(
        private val owner: SkipToSeekForwardingPlayer,
        private val delegate: Player.Listener,
    ) : Player.Listener by delegate {

        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
            delegate.onAvailableCommandsChanged(
                augmentAvailableCommands(availableCommands, owner.hasActiveNonAdItem()),
            )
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
