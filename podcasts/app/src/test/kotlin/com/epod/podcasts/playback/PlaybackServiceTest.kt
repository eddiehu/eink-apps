package com.epod.podcasts.playback

import android.app.Application
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaButtonReceiver
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.AuthStore
import com.epod.podcasts.data.MonochromeArtworkRepository
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.testutil.FakeEpisodeDownloadController
import com.epod.podcasts.testutil.FakeMediaPlayerAdapter
import com.epod.podcasts.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryAuthStore
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeQueuedEpisode
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class PlaybackServiceTest {

    private val myAppUid = 10188
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("epod-playback-service-test").toFile()
    }

    @After
    fun tearDown() {
        PlaybackService.testDependenciesProvider = null
        tempDir.deleteRecursively()
    }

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

        // Media3 fallback media-button caller using own package name or MediaSessionService.SERVICE_INTERFACE
        assertTrue(
            PlaybackService.isAllowedController(
                controllerUid = -1,
                packageName = "com.epod.podcasts",
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
                myPackageName = "com.epod.podcasts",
            ),
        )
        assertTrue(
            PlaybackService.isAllowedController(
                controllerUid = -1,
                packageName = MediaSessionService.SERVICE_INTERFACE,
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
                myPackageName = "com.epod.podcasts",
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
                myPackageName = "com.epod.podcasts",
            ),
        )

        assertFalse(
            PlaybackService.isAllowedController(
                controllerUid = -1,
                packageName = "",
                isTrusted = false,
                isNotificationController = false,
                myUid = myAppUid,
                myPackageName = "",
            ),
        )
    }

    @Test
    fun `shouldHoldForegroundDuringPause enforces 10-minute grace window and loaded paused state`() {
        val graceMs = PlaybackService.PAUSE_FOREGROUND_GRACE_MS
        assertEquals(10 * 60_000L, graceMs)

        // First pause transition (deadline == 0) while already foreground -> holds foreground
        assertTrue(
            PlaybackService.shouldHoldForegroundDuringPause(
                startInForegroundRequired = false,
                isPlaybackOngoing = true,
                hasLoadedPausedItem = true,
                nowUptimeMs = 5_000L,
                pauseGraceDeadlineUptimeMs = 0L,
            ),
        )

        // Within 10-minute grace window -> holds foreground
        assertTrue(
            PlaybackService.shouldHoldForegroundDuringPause(
                startInForegroundRequired = false,
                isPlaybackOngoing = true,
                hasLoadedPausedItem = true,
                nowUptimeMs = 5_000L + graceMs - 1L,
                pauseGraceDeadlineUptimeMs = 5_000L + graceMs,
            ),
        )

        // Grace window expired -> detaches foreground
        assertFalse(
            PlaybackService.shouldHoldForegroundDuringPause(
                startInForegroundRequired = false,
                isPlaybackOngoing = true,
                hasLoadedPausedItem = true,
                nowUptimeMs = 5_000L + graceMs,
                pauseGraceDeadlineUptimeMs = 5_000L + graceMs,
            ),
        )

        // Cold start (not already foreground) -> never attempts cold foreground start on pause
        assertFalse(
            PlaybackService.shouldHoldForegroundDuringPause(
                startInForegroundRequired = true,
                isPlaybackOngoing = true,
                hasLoadedPausedItem = true,
                nowUptimeMs = 5_000L,
                pauseGraceDeadlineUptimeMs = 0L,
            ),
        )
        assertFalse(
            PlaybackService.shouldHoldForegroundDuringPause(
                startInForegroundRequired = false,
                isPlaybackOngoing = false,
                hasLoadedPausedItem = true,
                nowUptimeMs = 5_000L,
                pauseGraceDeadlineUptimeMs = 0L,
            ),
        )

        // Empty / IDLE / ENDED player -> detaches foreground immediately
        assertFalse(
            PlaybackService.shouldHoldForegroundDuringPause(
                startInForegroundRequired = false,
                isPlaybackOngoing = true,
                hasLoadedPausedItem = false,
                nowUptimeMs = 5_000L,
                pauseGraceDeadlineUptimeMs = 0L,
            ),
        )
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `SkipToSeekForwardingPlayer routes synchronous fast-path play vs async recovery and pause`() {
        val fake = FakeProxyPlayerState()
        var isPreparingFlag = false
        var beforeDirectPlayCalls = 0
        var asyncPlayCalls = 0
        var pauseCalls = 0

        val sessionPlayer = SkipToSeekForwardingPlayer(
            player = fake.proxy,
            onSkipBack = {},
            onSkipForward = {},
            isPreparing = { isPreparingFlag },
            onBeforeDirectPlay = { beforeDirectPlayCalls++ },
            onPlayAsync = { asyncPlayCalls++ },
            onPause = { pauseCalls++ },
        )

        // 1. Loaded + STATE_READY + not preparing -> synchronous direct play fast-path
        fake.mediaItemCount = 1
        fake.playbackState = Player.STATE_READY
        sessionPlayer.play()
        assertEquals(1, beforeDirectPlayCalls)
        assertEquals(0, asyncPlayCalls)
        assertEquals(listOf("play"), fake.invokedMethods)

        // 2. Loaded + STATE_IDLE -> async recovery path
        fake.invokedMethods.clear()
        fake.playbackState = Player.STATE_IDLE
        sessionPlayer.play()
        assertEquals(1, beforeDirectPlayCalls)
        assertEquals(1, asyncPlayCalls)
        assertTrue(fake.invokedMethods.isEmpty())

        // 3. Loaded + STATE_ENDED -> async recovery path
        fake.playbackState = Player.STATE_ENDED
        sessionPlayer.play()
        assertEquals(2, asyncPlayCalls)

        // 4. Empty queue -> async reload path
        fake.mediaItemCount = 0
        fake.playbackState = Player.STATE_READY
        sessionPlayer.play()
        assertEquals(3, asyncPlayCalls)

        // 5. Currently preparing -> async path
        fake.mediaItemCount = 1
        isPreparingFlag = true
        sessionPlayer.play()
        assertEquals(4, asyncPlayCalls)

        // 6. setPlayWhenReady(true/false) and pause() route through play()/onPause
        isPreparingFlag = false
        sessionPlayer.setPlayWhenReady(true)
        assertEquals(2, beforeDirectPlayCalls)
        assertEquals(listOf("play"), fake.invokedMethods)

        sessionPlayer.pause()
        sessionPlayer.setPlayWhenReady(false)
        assertEquals(2, pauseCalls)

        // 7. shouldSuppressPlay suppresses play() and setPlayWhenReady(true) without touching wrapped player or async play
        var suppressed = false
        val suppressedPlayer = SkipToSeekForwardingPlayer(
            player = fake.proxy,
            onSkipBack = {},
            onSkipForward = {},
            isPreparing = { false },
            shouldSuppressPlay = { suppressed },
            onBeforeDirectPlay = { beforeDirectPlayCalls++ },
            onPlayAsync = { asyncPlayCalls++ },
            onPause = { pauseCalls++ },
        )
        fake.invokedMethods.clear()
        val beforeSuppressedDirect = beforeDirectPlayCalls
        val beforeSuppressedAsync = asyncPlayCalls
        suppressed = true
        suppressedPlayer.prepare()
        suppressedPlayer.seekToDefaultPosition()
        suppressedPlayer.seekToDefaultPosition(0)
        suppressedPlayer.play()
        suppressedPlayer.setPlayWhenReady(true)
        assertEquals(beforeSuppressedDirect, beforeDirectPlayCalls)
        assertEquals(beforeSuppressedAsync, asyncPlayCalls)
        assertTrue(fake.invokedMethods.isEmpty())
    }

    @Test
    fun `manifest declares MediaButtonReceiver and PlaybackService handles MEDIA_BUTTON`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager

        val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(context.packageName)
        val receivers = pm.queryBroadcastReceivers(mediaButtonIntent, 0)
        assertTrue(
            "Expected MediaButtonReceiver registered for ACTION_MEDIA_BUTTON, got $receivers",
            receivers.any { it.activityInfo.name == MediaButtonReceiver::class.java.name },
        )

        val serviceIntent = Intent(MediaSessionService.SERVICE_INTERFACE).setPackage(context.packageName)
        val services = pm.queryIntentServices(serviceIntent, 0)
        assertTrue(
            "Expected PlaybackService registered for MediaSessionService, got $services",
            services.any { it.serviceInfo.name == PlaybackService::class.java.name },
        )
    }

    @Test
    fun `disallowedExternalPlayerCommands strips URI injection commands while preserving AVRCP transport and skip commands`() {
        val stripped = PlaybackService.disallowedExternalPlayerCommands()
        assertTrue(Player.COMMAND_SET_MEDIA_ITEM in stripped)
        assertTrue(Player.COMMAND_CHANGE_MEDIA_ITEMS in stripped)
        assertFalse(Player.COMMAND_PLAY_PAUSE in stripped)
        assertFalse(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM in stripped)
        assertFalse(Player.COMMAND_SEEK_BACK in stripped)
        assertFalse(Player.COMMAND_SEEK_FORWARD in stripped)
        assertFalse(Player.COMMAND_SEEK_TO_PREVIOUS in stripped)
        assertFalse(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM in stripped)
        assertFalse(Player.COMMAND_SEEK_TO_NEXT in stripped)
        assertFalse(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM in stripped)

        val externalCommands = PlaybackService.buildPlayerCommandsForController(
            isOwnOrNotificationController = false,
        )
        assertFalse(externalCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))
        assertFalse(externalCommands.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
        assertTrue(externalCommands.contains(Player.COMMAND_PLAY_PAUSE))
        assertTrue(externalCommands.contains(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
        assertTrue(externalCommands.contains(Player.COMMAND_SEEK_BACK))
        assertTrue(externalCommands.contains(Player.COMMAND_SEEK_FORWARD))
        assertTrue(externalCommands.contains(Player.COMMAND_SEEK_TO_PREVIOUS))
        assertTrue(externalCommands.contains(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
        assertTrue(externalCommands.contains(Player.COMMAND_SEEK_TO_NEXT))
        assertTrue(externalCommands.contains(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
    }

    @Suppress("DEPRECATION")
    @OptIn(UnstableApi::class)
    @Test
    fun `SkipToSeekForwardingPlayer remaps all prev and next actions to skip callbacks and preserves transport`() {
        val fake = FakeProxyPlayerState()
        var backCalls = 0
        var forwardCalls = 0
        val player = SkipToSeekForwardingPlayer(
            player = fake.proxy,
            onSkipBack = { backCalls++ },
            onSkipForward = { forwardCalls++ },
        )

        assertEquals(15_000L, player.seekBackIncrement)
        assertEquals(30_000L, player.seekForwardIncrement)

        player.seekToPrevious()
        player.seekToPreviousMediaItem()
        player.seekToPreviousWindow()
        player.previous()
        player.seekBack()
        assertEquals(5, backCalls)
        assertEquals(0, forwardCalls)

        player.seekToNext()
        player.seekToNextMediaItem()
        player.seekToNextWindow()
        player.next()
        player.seekForward()
        assertEquals(5, backCalls)
        assertEquals(5, forwardCalls)

        // Wrapped player never receives any skip/seek-increment invocations
        assertTrue(fake.invokedMethods.isEmpty())

        // Non-remapped transport actions delegate normally
        player.play()
        player.pause()
        player.seekTo(42_000L)
        assertEquals(listOf("play", "pause", "seekTo"), fake.invokedMethods)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `SkipToSeekForwardingPlayer advertises skip and seek commands consistently with loaded state`() {
        val fake = FakeProxyPlayerState()
        val forwarding = SkipToSeekForwardingPlayer(
            player = fake.proxy,
            onSkipBack = {},
            onSkipForward = {},
        )
        val allSkipSeekCommands = listOf(
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        )
        val checkedCommands = allSkipSeekCommands + listOf(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        )

        fun assertCommandsConsistent() {
            val advertised = forwarding.availableCommands
            for (cmd in checkedCommands) {
                assertEquals(
                    "isCommandAvailable($cmd) diverged from availableCommands",
                    advertised.contains(cmd),
                    forwarding.isCommandAvailable(cmd),
                )
            }
        }

        // 1. Empty queue -> adds nothing
        fake.mediaItemCount = 0
        fake.isPlayingAd = false
        fake.availableCommands = Player.Commands.Builder()
            .add(Player.COMMAND_PLAY_PAUSE)
            .build()
        assertCommandsConsistent()
        for (cmd in allSkipSeekCommands) {
            assertFalse("Empty queue must not add command $cmd", forwarding.isCommandAvailable(cmd))
        }

        // 2. Loaded episode (including cold-start STATE_IDLE missing seek/next) -> exposes all 6
        fake.mediaItemCount = 1
        fake.isPlayingAd = false
        fake.availableCommands = Player.Commands.Builder()
            .add(Player.COMMAND_PLAY_PAUSE)
            .build()
        assertCommandsConsistent()
        for (cmd in allSkipSeekCommands) {
            assertTrue("Loaded episode must expose command $cmd", forwarding.isCommandAvailable(cmd))
        }

        // 3. Ad playback -> does not augment commands
        fake.mediaItemCount = 1
        fake.isPlayingAd = true
        fake.availableCommands = Player.Commands.Builder()
            .add(Player.COMMAND_PLAY_PAUSE)
            .build()
        assertCommandsConsistent()
        for (cmd in allSkipSeekCommands) {
            assertFalse("Ad playback must not expose command $cmd", forwarding.isCommandAvailable(cmd))
        }

        // 4. Base commands with COMMAND_SEEK_BACK only (mediaItemCount = 0) -> only back/prev added
        fake.mediaItemCount = 0
        fake.isPlayingAd = false
        fake.availableCommands = Player.Commands.Builder()
            .add(Player.COMMAND_SEEK_BACK)
            .build()
        assertCommandsConsistent()
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_SEEK_BACK))
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS))
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_FORWARD))
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))

        // 5. Base commands with COMMAND_SEEK_FORWARD only (mediaItemCount = 0) -> only forward/next added
        fake.availableCommands = Player.Commands.Builder()
            .add(Player.COMMAND_SEEK_FORWARD)
            .build()
        assertCommandsConsistent()
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_BACK))
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS))
        assertFalse(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_SEEK_FORWARD))
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        assertTrue(forwarding.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `SkipToSeekForwardingPlayer augments onAvailableCommandsChanged and cleans up listener on remove`() {
        val fake = FakeProxyPlayerState()
        val forwarding = SkipToSeekForwardingPlayer(
            player = fake.proxy,
            onSkipBack = {},
            onSkipForward = {},
        )
        val receivedCommands = mutableListOf<Player.Commands>()
        val listener = object : Player.Listener {
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                receivedCommands.add(availableCommands)
            }
        }

        forwarding.addListener(listener)
        assertEquals(1, fake.listeners.size)

        val baseWithoutSeek = Player.Commands.Builder()
            .add(Player.COMMAND_PLAY_PAUSE)
            .build()

        // Loaded item -> listener receives augmented commands
        fake.mediaItemCount = 1
        fake.notifyAvailableCommandsChanged(baseWithoutSeek)
        assertEquals(1, receivedCommands.size)
        assertTrue(receivedCommands[0].contains(Player.COMMAND_SEEK_TO_NEXT))
        assertTrue(receivedCommands[0].contains(Player.COMMAND_SEEK_TO_PREVIOUS))
        assertTrue(receivedCommands[0].contains(Player.COMMAND_SEEK_BACK))
        assertTrue(receivedCommands[0].contains(Player.COMMAND_SEEK_FORWARD))

        // Unloaded item -> listener receives unaugmented commands
        fake.mediaItemCount = 0
        fake.notifyAvailableCommandsChanged(baseWithoutSeek)
        assertEquals(2, receivedCommands.size)
        assertFalse(receivedCommands[1].contains(Player.COMMAND_SEEK_TO_NEXT))
        assertFalse(receivedCommands[1].contains(Player.COMMAND_SEEK_TO_PREVIOUS))

        // removeListener removes the exact wrapped listener cleanly
        forwarding.removeListener(listener)
        assertEquals(0, fake.listeners.size)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `SkipToSeekForwardingPlayer forwards playbackState, playWhenReady, isPlaying, timeline, metadata, and events`() {
        val fake = FakeProxyPlayerState()
        val forwarding = SkipToSeekForwardingPlayer(
            player = fake.proxy,
            onSkipBack = {},
            onSkipForward = {},
        )
        var observedState = -1
        var observedPlayWhenReady: Boolean? = null
        var observedPlayWhenReadyReason = -1
        var observedIsPlaying: Boolean? = null
        var observedTimelineCount = 0
        var observedMetadataTitle: String? = null
        var observedEventsCount = 0

        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                observedState = playbackState
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                observedPlayWhenReady = playWhenReady
                observedPlayWhenReadyReason = reason
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                observedIsPlaying = isPlaying
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                observedTimelineCount++
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                observedMetadataTitle = mediaMetadata.title?.toString()
            }

            override fun onEvents(player: Player, events: Player.Events) {
                observedEventsCount += events.size()
            }
        }

        forwarding.addListener(listener)
        assertEquals(1, fake.listeners.size)

        val events = Player.Events(
            FlagSet.Builder().add(Player.EVENT_PLAYBACK_STATE_CHANGED).build(),
        )
        val metadata = MediaMetadata.Builder().setTitle("The Talk Show").build()
        for (registered in fake.listeners.toList()) {
            registered.onPlaybackStateChanged(Player.STATE_READY)
            registered.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            registered.onIsPlayingChanged(true)
            registered.onTimelineChanged(Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
            registered.onMediaMetadataChanged(metadata)
            registered.onEvents(forwarding, events)
        }

        assertEquals(Player.STATE_READY, observedState)
        assertEquals(true, observedPlayWhenReady)
        assertEquals(Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST, observedPlayWhenReadyReason)
        assertEquals(true, observedIsPlaying)
        assertEquals(1, observedTimelineCount)
        assertEquals("The Talk Show", observedMetadataTitle)
        assertEquals(1, observedEventsCount)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `SkipToSeekForwardingPlayer wired to AudioPlayerController seeks -15s and +30s instead of switching episodes`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val ep1 = makeQueuedEpisode("ep-1", 0, durationSec = 1800L, playedUpToMs = 120_000L)
            val ep2 = makeQueuedEpisode("ep-2", 1, durationSec = 1800L, playedUpToMs = 0L)
            localStore.replaceQueue(listOf(ep1, ep2))
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = File(tempDir, "artwork"),
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            )
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                artworkRepository = artworkRepo,
                ioDispatcher = dispatcher,
            )
            val adapter = FakeMediaPlayerAdapter()
            val controller = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = artworkRepo,
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                playerFactory = { adapter },
                serviceStarter = {},
            )
            drainTasks()

            controller.play()
            drainTasks()
            assertEquals("ep-1", controller.playbackStateFlow.value.episodeUuid)
            assertEquals(120_000L, controller.playbackStateFlow.value.positionMs)

            val fakeProxy = FakeProxyPlayerState(mediaItemCount = 1)
            val sessionPlayer = SkipToSeekForwardingPlayer(
                player = fakeProxy.proxy,
                onSkipBack = controller::skipBack15s,
                onSkipForward = controller::skipForward30s,
            )

            // Previous track -> rewinds 15s on ep-1 (120s -> 105s), never restarts to 0
            sessionPlayer.seekToPrevious()
            drainTasks()
            assertEquals("ep-1", controller.playbackStateFlow.value.episodeUuid)
            assertEquals(105_000L, controller.playbackStateFlow.value.positionMs)
            assertEquals(105_000L, localStore.getEpisode("ep-1")?.playedUpToMs)

            // Next track -> fast-forwards 30s on ep-1 (105s -> 135s), never advances to ep-2
            sessionPlayer.seekToNext()
            drainTasks()
            assertEquals("ep-1", controller.playbackStateFlow.value.episodeUuid)
            assertEquals(135_000L, controller.playbackStateFlow.value.positionMs)
            assertEquals(135_000L, localStore.getEpisode("ep-1")?.playedUpToMs)

            // Legacy/media-item skip & seekBack/seekForward actions apply -15s / +30s
            sessionPlayer.seekToPreviousMediaItem()
            drainTasks()
            assertEquals(120_000L, controller.playbackStateFlow.value.positionMs)

            sessionPlayer.seekToNextMediaItem()
            drainTasks()
            assertEquals(150_000L, controller.playbackStateFlow.value.positionMs)

            sessionPlayer.seekBack()
            drainTasks()
            assertEquals(135_000L, controller.playbackStateFlow.value.positionMs)

            sessionPlayer.seekForward()
            drainTasks()
            assertEquals("ep-1", controller.playbackStateFlow.value.episodeUuid)
            assertEquals(165_000L, controller.playbackStateFlow.value.positionMs)
            assertEquals(165_000L, localStore.getEpisode("ep-1")?.playedUpToMs)

            controller.pause()
            drainTasks()
        }

    @Test
    @OptIn(UnstableApi::class)
    fun `resolvePlaybackResumptionTarget populates file and https MediaItem URIs under Robolectric`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = File(tempDir, "resumption-art"),
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            )
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                artworkRepository = artworkRepo,
                ioDispatcher = dispatcher,
            )
            val ep = makeQueuedEpisode(
                uuid = "ep-robo-1",
                pos = 0,
                podcastUuid = "pod-robo",
                enclosureUrl = "https://cdn.example.com/robo.mp3",
                durationSec = 1200L,
                playedUpToMs = 90_000L,
            )
            localStore.replaceQueue(listOf(ep))
            val localFile = File(tempDir, "ep-robo-1.audio").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            downloads.localFilesByUuid["ep-robo-1"] = localFile

            val controller = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = artworkRepo,
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                playerFactory = { FakeMediaPlayerAdapter() },
                serviceStarter = {},
            )
            drainTasks()

            val localResumption = controller.resolvePlaybackResumptionTarget()
            drainTasks()
            val localUri = localResumption?.mediaItems?.firstOrNull()?.localConfiguration?.uri?.toString()
            assertTrue("Expected file URI, got $localUri", localUri?.startsWith("file:") == true)
            assertEquals(90_000L, localResumption?.startPositionMs)

            downloads.localFilesByUuid.clear()
            val remoteResumption = controller.resolvePlaybackResumptionTarget()
            drainTasks()
            assertEquals(
                "https://cdn.example.com/robo.mp3",
                remoteResumption?.mediaItems?.firstOrNull()?.localConfiguration?.uri?.toString(),
            )
        }

    @Test
    @OptIn(UnstableApi::class)
    fun `PauseGraceMediaNotificationProvider reroutes async bitmap callback during pause grace with reentrancy guard`() {
        var capturedCallback: MediaNotification.Provider.Callback? = null
        val delegate = object : MediaNotification.Provider {
            override fun createNotification(
                mediaSession: MediaSession,
                customLayout: ImmutableList<CommandButton>,
                actionFactory: MediaNotification.ActionFactory,
                onNotificationChangedCallback: MediaNotification.Provider.Callback,
            ): MediaNotification {
                capturedCallback = onNotificationChangedCallback
                return MediaNotification(1001, Notification())
            }

            override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle): Boolean = true
        }

        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val realPlayer = ExoPlayer.Builder(appContext).build()
        val session = MediaSession.Builder(appContext, realPlayer)
            .setId("pause-grace-provider-test")
            .build()
        try {
            var holdingGrace = true
            var graceUpdates = 0
            var forwardedUpdates = 0
            lateinit var provider: PauseGraceMediaNotificationProvider
            provider = PauseGraceMediaNotificationProvider(
                delegate = delegate,
                isHoldingPauseGrace = { holdingGrace },
                onGraceNotificationUpdate = {
                    graceUpdates++
                    // Reentrant invocation while already dispatching grace update falls back cleanly
                    if (graceUpdates == 1) {
                        capturedCallback!!.onNotificationChanged(MediaNotification(1001, Notification()))
                    }
                },
            )

            val factory = Proxy.newProxyInstance(
                MediaNotification.ActionFactory::class.java.classLoader,
                arrayOf(MediaNotification.ActionFactory::class.java),
            ) { _, method, _ ->
                when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            } as MediaNotification.ActionFactory

            val outerCallback = MediaNotification.Provider.Callback { forwardedUpdates++ }
            provider.createNotification(session, ImmutableList.of(), factory, outerCallback)
            assertNotNull(capturedCallback)

            // Holding grace: outer async callback triggers onGraceNotificationUpdate; reentrant inner forwards to outerCallback
            capturedCallback!!.onNotificationChanged(MediaNotification(1001, Notification()))
            assertEquals(1, graceUpdates)
            assertEquals(1, forwardedUpdates)

            // Outside pause grace: forwards directly to outerCallback without calling onGraceNotificationUpdate
            holdingGrace = false
            capturedCallback!!.onNotificationChanged(MediaNotification(1001, Notification()))
            assertEquals(1, graceUpdates)
            assertEquals(2, forwardedUpdates)
        } finally {
            session.release()
            realPlayer.release()
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `PlaybackService promotes placeholder foreground for logged-out MEDIA_BUTTON then stops cleanly`() {
        val fakePlayer = FakeServicePlayer()
        val authStore = InMemoryAuthStore()
        val testScope = TestScope(StandardTestDispatcher())
        PlaybackService.testDependenciesProvider = {
            fakeServiceDependencies(authStore = authStore, appScope = testScope, player = fakePlayer)
        }
        val serviceController = Robolectric.buildService(PlaybackService::class.java).create()
        val service = serviceController.get()
        try {
            assertFalse(authStore.isLoggedIn)
            service.onStartCommand(Intent(Intent.ACTION_MEDIA_BUTTON), 0, 1)
            assertNotNull(shadowOf(service).lastForegroundNotification)
            assertFalse(shadowOf(service).isForegroundStopped)

            ShadowLooper.idleMainLooper()
            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
            serviceController.destroy()

            // Back-to-back logged-out MEDIA_BUTTON starts both flush cleanly on Main looper without stranding foreground
            val sc2 = Robolectric.buildService(PlaybackService::class.java).create()
            val svc2 = sc2.get()
            try {
                svc2.onStartCommand(Intent(Intent.ACTION_MEDIA_BUTTON), 0, 1)
                svc2.onStartCommand(Intent(Intent.ACTION_MEDIA_BUTTON), 0, 2)
                assertNotNull(shadowOf(svc2).lastForegroundNotification)
                assertFalse(shadowOf(svc2).isForegroundStopped)

                ShadowLooper.idleMainLooper()
                assertTrue(shadowOf(svc2).isForegroundStopped)
                assertTrue(shadowOf(svc2).isStoppedBySelf)
            } finally {
                runCatching { sc2.destroy() }
            }
        } finally {
            runCatching { serviceController.destroy() }
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `PlaybackService holds foreground during 10-minute pause grace timer and honors onTaskRemoved`() {
        val fakePlayer = FakeServicePlayer(
            hasMediaItem = true,
            playbackStateValue = Player.STATE_READY,
            playWhenReadyValue = true,
        )
        val testScope = TestScope(StandardTestDispatcher())
        PlaybackService.testDependenciesProvider = {
            fakeServiceDependencies(
                authStore = InMemoryAuthStore(),
                appScope = testScope,
                player = fakePlayer,
            )
        }
        val serviceController = Robolectric.buildService(PlaybackService::class.java).create()
        val service = serviceController.get()
        try {
            ShadowLooper.idleMainLooper()
            val session = service.sessions.single()

            service.onUpdateNotification(session, /* startInForegroundRequired = */ true)
            ShadowLooper.idleMainLooper()
            assertTrue("Expected PlaybackService in foreground", service.isPlaybackOngoing)

            // Transition to pause -> keeps foreground during 10-minute uptimeMillis grace window
            fakePlayer.updatePlayback(playWhenReady = false, playbackState = Player.STATE_READY)
            service.onUpdateNotification(session, /* startInForegroundRequired = */ false)
            ShadowLooper.idleMainLooper()
            assertTrue(service.isPlaybackOngoing)
            assertFalse(shadowOf(service).isForegroundStopped)

            ShadowLooper.idleMainLooper(5 * 60_000L, TimeUnit.MILLISECONDS)
            assertTrue(service.isPlaybackOngoing)
            assertFalse(shadowOf(service).isForegroundStopped)

            // After 10 minutes uptimeMillis, pauseGraceDetachRunnable detaches foreground
            ShadowLooper.idleMainLooper(5 * 60_000L, TimeUnit.MILLISECONDS)
            assertFalse(service.isPlaybackOngoing)
            assertTrue(shadowOf(service).isForegroundStopped)

            // onTaskRemoved keeps service alive while playing, stops self when paused
            fakePlayer.updatePlayback(playWhenReady = true, playbackState = Player.STATE_READY)
            service.onTaskRemoved(Intent())
            assertFalse(shadowOf(service).isStoppedBySelf)

            fakePlayer.updatePlayback(playWhenReady = false, playbackState = Player.STATE_READY)
            service.onTaskRemoved(Intent())
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            runCatching { serviceController.destroy() }
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `PlaybackService logged-in empty-queue MEDIA_BUTTON resumption abort and onDestroy never start playback`() {
        val fakePlayer = FakeServicePlayer()
        val authStore = InMemoryAuthStore().apply {
            saveSession(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
        }
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val resumptionStarted = CountDownLatch(1)
        val resumptionDone = CompletableDeferred<Unit>()
        PlaybackService.testDependenciesProvider = {
            fakeServiceDependencies(
                authStore = authStore,
                appScope = testScope,
                resumptionDispatcher = dispatcher,
                player = fakePlayer,
                onResolveResumption = {
                    resumptionStarted.countDown()
                    resumptionDone.complete(Unit)
                    null
                },
            )
        }
        val serviceController = Robolectric.buildService(PlaybackService::class.java).create()
        val service = serviceController.get()
        try {
            ShadowLooper.idleMainLooper()
            val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY),
            )
            service.onStartCommand(mediaButtonIntent, 0, 1)
            assertNotNull(shadowOf(service).lastForegroundNotification)

            ShadowLooper.idleMainLooper()
            testScope.testScheduler.advanceUntilIdle()
            assertTrue(resumptionStarted.await(1, TimeUnit.SECONDS))
            assertTrue(resumptionDone.isCompleted)
            ShadowLooper.idleMainLooper()

            assertTrue(shadowOf(service).isForegroundStopped)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(fakePlayer.playWhenReady)

            serviceController.destroy()
            ShadowLooper.idleMainLooper()
            assertFalse(fakePlayer.playWhenReady)
        } finally {
            runCatching { serviceController.destroy() }
        }
    }

    @OptIn(UnstableApi::class)
    private class FakeServicePlayer(
        private var hasMediaItem: Boolean = false,
        private var playbackStateValue: Int = STATE_IDLE,
        private var playWhenReadyValue: Boolean = false,
    ) : SimpleBasePlayer(Looper.getMainLooper()) {

        fun updatePlayback(
            playWhenReady: Boolean = this.playWhenReadyValue,
            playbackState: Int = this.playbackStateValue,
            hasMediaItem: Boolean = this.hasMediaItem,
        ) {
            this.playWhenReadyValue = playWhenReady
            this.playbackStateValue = playbackState
            this.hasMediaItem = hasMediaItem
            invalidateState()
        }

        override fun getState(): State {
            val builder = State.Builder()
                .setAvailableCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                .setPlayWhenReady(playWhenReadyValue, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(playbackStateValue)
            if (hasMediaItem) {
                builder.setPlaylist(
                    listOf(
                        MediaItemData.Builder("ep-1")
                            .setMediaItem(
                                MediaItem.Builder()
                                    .setMediaId("ep-1")
                                    .setUri("https://cdn.example.com/ep-1.mp3")
                                    .build(),
                            )
                            .setDurationUs(60_000_000L)
                            .build(),
                    ),
                )
            }
            return builder.build()
        }

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            playWhenReadyValue = playWhenReady
            return Futures.immediateVoidFuture()
        }
    }

    @OptIn(UnstableApi::class)
    private fun fakeServiceDependencies(
        authStore: AuthStore,
        appScope: CoroutineScope,
        player: Player,
        resumptionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        onResolveResumption: suspend () -> MediaSession.MediaItemsWithStartPosition? = { null },
    ): PlaybackServiceDependencies = object : PlaybackServiceDependencies {
        override val authStore: AuthStore = authStore
        override val appScope: CoroutineScope = appScope
        override val resumptionDispatcher: CoroutineDispatcher = resumptionDispatcher
        override fun getOrCreatePlayer(): Player = player
        override fun skipBack15s() = Unit
        override fun skipForward30s() = Unit
        override fun isPreparingEpisode(): Boolean = false
        override fun isPreparingWithAutoPlay(): Boolean = false
        override fun onDirectSessionPlayStarting() = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override suspend fun resolvePlaybackResumptionTarget(): MediaSession.MediaItemsWithStartPosition? =
            onResolveResumption()
    }

    private class FakeProxyPlayerState(
        var mediaItemCount: Int = 0,
        var playbackState: Int = Player.STATE_IDLE,
        var isPlayingAd: Boolean = false,
        var availableCommands: Player.Commands = Player.Commands.EMPTY,
    ) {
        val listeners = mutableListOf<Player.Listener>()
        val invokedMethods = mutableListOf<String>()

        val proxy: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { self, method, args ->
            when (method.name) {
                "equals" -> args?.getOrNull(0) === self
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "FakeProxyPlayer"
                "getMediaItemCount" -> mediaItemCount
                "getPlaybackState" -> playbackState
                "isPlayingAd" -> isPlayingAd
                "getAvailableCommands" -> availableCommands
                "isCommandAvailable" -> availableCommands.contains(args[0] as Int)
                "addListener" -> {
                    listeners.add(args[0] as Player.Listener)
                    null
                }
                "removeListener" -> {
                    listeners.remove(args[0] as Player.Listener)
                    null
                }
                "getApplicationLooper" -> Looper.getMainLooper()
                else -> {
                    invokedMethods.add(method.name)
                    when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        java.lang.Float.TYPE -> 0f
                        java.lang.Double.TYPE -> 0.0
                        else -> null
                    }
                }
            }
        } as Player

        fun notifyAvailableCommandsChanged(commands: Player.Commands) {
            for (listener in listeners.toList()) {
                listener.onAvailableCommandsChanged(commands)
            }
        }
    }
}
