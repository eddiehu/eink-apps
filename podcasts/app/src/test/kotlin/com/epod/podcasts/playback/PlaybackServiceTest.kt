package com.epod.podcasts.playback

import android.app.Application
import android.os.Looper
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.AuthSession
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
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

    private class FakeProxyPlayerState(
        var mediaItemCount: Int = 0,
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
