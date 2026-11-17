package com.epod.podcasts.playback

import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackServiceTest {

    private val myAppUid = 10188

    @Test
    fun `isAllowedController allows own UID, system, Bluetooth AVRCP, trusted, notification, and Media3 legacy stub`() {
        // Own app UID
        assertTrue(
            PlaybackService.isAllowedController(
                controllerUid = myAppUid,
                packageName = "com.epod.podcasts",
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
            ),
        )

        // Android System UI / system server (UID 1000)
        assertTrue(
            PlaybackService.isAllowedController(
                controllerUid = Process.SYSTEM_UID,
                packageName = "com.android.systemui",
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
            ),
        )

        // MuditaOS K / Android 12 Bluetooth AVRCP headset stack (UID 1002)
        assertTrue(
            PlaybackService.isAllowedController(
                controllerUid = Process.BLUETOOTH_UID,
                packageName = "com.android.bluetooth",
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
            ),
        )

        // MediaSessionManager-trusted controller
        assertTrue(
            PlaybackService.isAllowedController(
                controllerUid = 10055,
                packageName = "com.mudita.launcher",
                isTrusted = true,
                isNotificationController = false,
                myUid = myAppUid,
            ),
        )

        // Media3 notification controller
        assertTrue(
            PlaybackService.isAllowedController(
                controllerUid = 10056,
                packageName = "com.epod.podcasts",
                isTrusted = false,
                isNotificationController = true,
                myUid = myAppUid,
            ),
        )

        // Media3 legacy media-button / notification intent stub (uid == -1)
        assertTrue(
            PlaybackService.isAllowedController(
                controllerUid = -1,
                packageName = "android.media.session.MediaController",
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
            ),
        )
    }

    @Test
    fun `isAllowedController rejects untrusted third-party apps and mismatched uid -1 callers`() {
        assertFalse(
            PlaybackService.isAllowedController(
                controllerUid = 10234,
                packageName = "com.thirdparty.snooper",
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
            ),
        )

        assertFalse(
            PlaybackService.isAllowedController(
                controllerUid = -1,
                packageName = "com.thirdparty.snooper",
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
            ),
        )
    }

    @Test
    fun `disallowedExternalPlayerCommands strips URI injection commands while preserving AVRCP transport commands`() {
        val stripped = PlaybackService.disallowedExternalPlayerCommands()
        assertTrue(Player.COMMAND_SET_MEDIA_ITEM in stripped)
        assertTrue(Player.COMMAND_CHANGE_MEDIA_ITEMS in stripped)
        assertFalse(Player.COMMAND_PLAY_PAUSE in stripped)
        assertFalse(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM in stripped)
        assertFalse(Player.COMMAND_SEEK_BACK in stripped)
        assertFalse(Player.COMMAND_SEEK_FORWARD in stripped)
    }
}
