package com.epod.podcasts.playback

import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.data.MonochromeArtworkRepository
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.testutil.FakeEpisodeDownloadController
import com.epod.podcasts.testutil.FakeMediaPlayerAdapter
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryAuthStore
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeQueuedEpisode
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerControllerTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("epod-player-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private inner class PlayerHarness(
        val controller: AudioPlayerController,
        val adapter: FakeMediaPlayerAdapter,
        val api: FakePocketCastsApi,
        val localStore: InMemoryPodcastLocalStore,
        val prefs: InMemoryAppPreferences,
        val downloads: FakeEpisodeDownloadController,
        val artworkRepo: MonochromeArtworkRepository,
        val syncCoordinator: SyncCoordinator,
        var nowMs: Long = 100_000L,
    ) {
        var serviceStartCount: Int = 0
    }

    private suspend fun TestScope.createPlayerHarness(
        initialQueue: List<QueuedEpisodeEntity> = emptyList(),
        initialClockMs: Long = 100_000L,
    ): PlayerHarness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
        val localStore = InMemoryPodcastLocalStore()
        if (initialQueue.isNotEmpty()) {
            localStore.replaceQueue(initialQueue)
        }
        val prefs = InMemoryAppPreferences()
        val api = FakePocketCastsApi(authStore)
        val downloads = FakeEpisodeDownloadController()
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val artworkDir = File(tempDir, "artwork").apply { mkdirs() }
        val artworkRepo = MonochromeArtworkRepository(
            artworkDir = artworkDir,
            api = api,
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
        )
        var clock = initialClockMs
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
            clockMs = { clock },
        )
        val adapter = FakeMediaPlayerAdapter()
        lateinit var harness: PlayerHarness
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
            clockMs = { harness.nowMs.also { clock = it } },
            playerFactory = { adapter },
            serviceStarter = { harness.serviceStartCount++ },
        )
        harness = PlayerHarness(
            controller = controller,
            adapter = adapter,
            api = api,
            localStore = localStore,
            prefs = prefs,
            downloads = downloads,
            artworkRepo = artworkRepo,
            syncCoordinator = syncCoordinator,
            nowMs = initialClockMs,
        )
        return harness
    }

    @Test
    fun `switching A to C while artwork suspends starts C immediately and never writes A progress onto C`() = runTest {
        val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-A", playedUpToMs = 120_000L)
        val epC = makeQueuedEpisode("C", 1, podcastUuid = "pod-C", playedUpToMs = 5_000L)
        val h = createPlayerHarness(initialQueue = listOf(epA, epC))
        drainTasks()

        // Start playing A and advance position to 180_000 ms
        h.controller.play()
        runCurrent()
        assertTrue(h.controller.playbackStateFlow.value.isPlaying)
        h.adapter.currentPositionMs = 180_000L

        // Suspend C's network artwork fetch on a CompletableDeferred
        val artworkGate = CompletableDeferred<ByteArray>()
        h.api.onFetchRawBytes = { url ->
            if ("pod-C" in url) artworkGate.await() else byteArrayOf(1, 2, 3)
        }

        // Switch to C via onActiveEpisodeChanged(autoPlay = true)
        h.controller.onActiveEpisodeChanged(epC, autoPlay = true)
        runCurrent()

        // C is ALREADY playing immediately without waiting for network artwork!
        assertEquals("C", h.controller.playbackStateFlow.value.episodeUuid)
        assertTrue(h.controller.playbackStateFlow.value.isPlaying)
        assertEquals(5_000L, h.controller.playbackStateFlow.value.positionMs)
        assertEquals("C", h.adapter.currentItem?.mediaId)
        assertNull(h.adapter.currentItem?.artworkBytes)

        // Outgoing A's 180_000ms was persisted onto A, NEVER onto C!
        assertEquals(180_000L, h.localStore.getEpisode("A")?.playedUpToMs)
        assertEquals(5_000L, h.localStore.getEpisode("C")?.playedUpToMs)

        // Complete artwork fetch -> C's MediaItem metadata updates asynchronously in place
        val expectedPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        artworkGate.complete(expectedPng)
        runCurrent()

        assertEquals(1, h.adapter.metadataUpdateCount)
        assertArrayEquals(expectedPng, h.adapter.currentItem?.artworkBytes)
        assertEquals(5_000L, h.localStore.getEpisode("C")?.playedUpToMs)

        h.controller.pause()
        runCurrent()
    }

    @Test
    fun `rapid overlapping switches C to D cancel C and prevent stale C artwork from overwriting D`() = runTest {
        val epC = makeQueuedEpisode("C", 0, podcastUuid = "pod-C", playedUpToMs = 10_000L)
        val epD = makeQueuedEpisode("D", 1, podcastUuid = "pod-D", playedUpToMs = 25_000L)
        val h = createPlayerHarness(initialQueue = listOf())
        drainTasks()

        h.localStore.replaceQueue(listOf(epC, epD))

        val cArtGate = CompletableDeferred<ByteArray>()
        h.api.onFetchRawBytes = { url ->
            if ("pod-C" in url) cArtGate.await() else byteArrayOf(9, 9, 9)
        }

        h.controller.onActiveEpisodeChanged(epC, autoPlay = true)
        h.controller.onActiveEpisodeChanged(epD, autoPlay = true)
        runCurrent()

        assertEquals("D", h.controller.playbackStateFlow.value.episodeUuid)
        assertEquals("D", h.adapter.currentItem?.mediaId)
        assertEquals(25_000L, h.controller.playbackStateFlow.value.positionMs)

        // Late completion of C's artwork must be ignored because prepareToken moved to D
        cArtGate.complete(byteArrayOf(7, 7, 7))
        runCurrent()
        assertEquals("D", h.adapter.currentItem?.mediaId)
        assertArrayEquals(byteArrayOf(9, 9, 9), h.adapter.currentItem?.artworkBytes)

        h.controller.pause()
        runCurrent()
    }

    @Test
    fun `cold seekRelative adds delta to saved playedUpToMs when mediaItemCount is 0`() = runTest {
        val epA = makeQueuedEpisode("A", 0, durationSec = 600L, playedUpToMs = 100_000L)
        val h = createPlayerHarness(initialQueue = emptyList())
        drainTasks()

        // Seed episode A in store while player still has mediaItemCount == 0
        h.localStore.replaceQueue(listOf(epA))
        assertEquals(0, h.adapter.mediaItemCount)

        h.controller.skipForward30s()
        drainTasks()

        assertEquals(130_000L, h.controller.playbackStateFlow.value.positionMs)
        assertEquals(130_000L, h.localStore.getEpisode("A")?.playedUpToMs)
    }

    @Test
    fun `play upgrades remote stream MediaItem to local audio file once downloaded and recovers from STATE_IDLE error`() =
        runTest {
            val epA = makeQueuedEpisode("A", 0, playedUpToMs = 45_000L)
            val h = createPlayerHarness(initialQueue = listOf(epA))
            drainTasks()

            // Initially prepared with remote https:// URL
            assertFalse(h.controller.playbackStateFlow.value.isUsingLocalFile)
            assertEquals("https://cdn.example.com/A.mp3", h.adapter.currentItem?.uri)

            // Simulate PlaybackException -> STATE_IDLE + errorMessage
            h.adapter.simulateError("Source error")
            assertNotNull(h.controller.playbackStateFlow.value.errorMessage)
            assertFalse(h.controller.playbackStateFlow.value.isPlaying)

            val preparesBeforeRetry = h.adapter.prepareCallCount
            h.controller.play()
            runCurrent()

            // Recovered from STATE_IDLE via prepare() + play() and cleared errorMessage!
            assertEquals(preparesBeforeRetry + 1, h.adapter.prepareCallCount)
            assertTrue(h.controller.playbackStateFlow.value.isPlaying)
            assertNull(h.controller.playbackStateFlow.value.errorMessage)

            // Pause at 90_000ms, then finish downloading local A.audio
            h.adapter.currentPositionMs = 90_000L
            h.controller.pause()
            drainTasks()

            val localAudio = File(tempDir, "A.audio").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            h.downloads.localFilesByUuid["A"] = localAudio

            // Next play() upgrades MediaItem to local file:// URI at 90_000ms!
            h.controller.play()
            runCurrent()

            assertTrue(h.controller.playbackStateFlow.value.isUsingLocalFile)
            assertTrue(h.adapter.currentItem?.uri?.startsWith("file:") == true)
            assertEquals(90_000L, h.adapter.currentPositionMs)
            assertTrue(h.controller.playbackStateFlow.value.isPlaying)

            h.controller.pause()
            runCurrent()
        }

    @Test
    fun `rejects non-http enclosure URLs without passing unsafe schemes to MediaPlayerAdapter`() = runTest {
        val fileSchemeEp = makeQueuedEpisode("evil-file", 0, enclosureUrl = "file:///etc/hosts")
        val udpSchemeEp = makeQueuedEpisode("evil-udp", 0, enclosureUrl = "udp://127.0.0.1:9000/stream")
        val h = createPlayerHarness(initialQueue = listOf(fileSchemeEp))
        drainTasks()

        assertEquals(0, h.adapter.mediaItemCount)
        assertFalse(h.controller.playbackStateFlow.value.isPlaying)
        assertEquals("Unsupported episode audio URL", h.controller.playbackStateFlow.value.errorMessage)

        h.controller.onActiveEpisodeChanged(udpSchemeEp, autoPlay = true)
        drainTasks()

        assertEquals(0, h.adapter.mediaItemCount)
        assertFalse(h.controller.playbackStateFlow.value.isPlaying)
        assertEquals("Unsupported episode audio URL", h.controller.playbackStateFlow.value.errorMessage)
    }

    @Test
    fun `STATE_ENDED marks episode played and advances to next episode, and pause deduplicates progress persistence`() =
        runTest {
            val ep1 = makeQueuedEpisode("ep-1", 0, durationSec = 600L)
            val ep2 = makeQueuedEpisode("ep-2", 1, durationSec = 900L)
            val h = createPlayerHarness(initialQueue = listOf(ep1, ep2))
            drainTasks()

            h.controller.play()
            runCurrent()
            assertEquals("ep-1", h.controller.playbackStateFlow.value.episodeUuid)

            // Pause once -> must flush progress exactly ONCE (not duplicated between pause() and onIsPlayingChanged(false))
            val upNextBeforePause = h.api.upNextRequests.size
            h.adapter.currentPositionMs = 60_000L
            h.controller.pause()
            drainTasks()
            assertEquals(1, h.api.episodeProgressRequests.size)
            assertEquals(60L, h.api.episodeProgressRequests.single().position)
            assertEquals(upNextBeforePause, h.api.upNextRequests.size) // Lightweight progress flush did NOT trigger full /up_next/sync!

            // Remote position update applies while paused, and is ignored while actively playing
            h.controller.onRemotePositionUpdated("ep-1", 150_000L)
            drainTasks()
            assertEquals(150_000L, h.controller.playbackStateFlow.value.positionMs)

            h.controller.play()
            runCurrent()
            h.controller.onRemotePositionUpdated("ep-1", 300_000L)
            runCurrent()
            assertEquals(150_000L, h.controller.playbackStateFlow.value.positionMs)

            // Simulate natural playback completion -> advances to ep-2 and auto-plays
            h.adapter.simulatePlaybackEnded()
            runCurrent()

            assertEquals(listOf("ep-2"), h.localStore.getQueue().map { it.uuid })
            assertEquals("ep-2", h.controller.playbackStateFlow.value.episodeUuid)
            assertTrue(h.controller.playbackStateFlow.value.isPlaying)

            h.controller.pause()
            runCurrent()
        }

    @Test
    fun `checkpoint loop persists at 15s local and 60s remote intervals without mutating playbackStateFlow`() = runTest {
        val ep1 = makeQueuedEpisode("ep-1", 0, durationSec = 1800L)
        val h = createPlayerHarness(initialQueue = listOf(ep1), initialClockMs = 1_000_000L)
        drainTasks()

        h.controller.play()
        runCurrent()
        assertEquals(0L, h.controller.playbackStateFlow.value.positionMs)
        assertEquals(0, h.api.episodeProgressRequests.size)

        // Advance 15s (screen-off simulation: readCurrentPositionMs() not called)
        h.adapter.currentPositionMs = 15_000L
        h.nowMs += 15_000L
        advanceTimeBy(15_000L)
        runCurrent()

        // First checkpoint since lastRemoteFlushEpochMs == 0 flushes remote & updates DB,
        // while keeping _playbackStateFlow untouched (0 screen-off UI emissions!)
        assertEquals(15_000L, h.localStore.getEpisode("ep-1")?.playedUpToMs)
        assertEquals(0L, h.controller.playbackStateFlow.value.positionMs)
        assertEquals(1, h.api.episodeProgressRequests.size)

        // Next 15s tick (only 15s since last remote flush < 60s): saves locally ONLY, no remote call!
        h.adapter.currentPositionMs = 30_000L
        h.nowMs += 15_000L
        advanceTimeBy(15_000L)
        runCurrent()

        assertEquals(30_000L, h.localStore.getEpisode("ep-1")?.playedUpToMs)
        assertEquals(1, h.api.episodeProgressRequests.size)

        // Advance another 45s (total 60s since first remote flush): flushes remote progress!
        h.adapter.currentPositionMs = 75_000L
        h.nowMs += 45_000L
        advanceTimeBy(45_000L)
        runCurrent()

        assertEquals(75_000L, h.localStore.getEpisode("ep-1")?.playedUpToMs)
        assertEquals(2, h.api.episodeProgressRequests.size)
        assertEquals(75L, h.api.episodeProgressRequests.last().position)

        h.controller.pause()
        runCurrent()
    }

    @Test
    fun `cold start paused prepare in STATE_BUFFERING never sets isBuffering true until play is pressed`() = runTest {
        val ep = makeQueuedEpisode("ep-buf", 0, playedUpToMs = 120_000L)
        val h = createPlayerHarness(initialQueue = listOf(ep))
        h.adapter.autoReadyOnPrepare = false
        drainTasks()

        // Adapter entered STATE_BUFFERING during paused cold-start prepare(), but playWhenReady is false
        assertFalse(h.adapter.playWhenReady)
        assertFalse(h.controller.playbackStateFlow.value.isBuffering)

        // Pressing Play sets playWhenReady = true while still buffering -> now isBuffering becomes true
        h.controller.play()
        drainTasks()
        assertTrue(h.adapter.playWhenReady)
        assertTrue(h.controller.playbackStateFlow.value.isBuffering)
    }

    @Test
    fun `pause while buffering cancels buffering and transient rebuffer does not flush remote progress`() = runTest {
        val ep = makeQueuedEpisode("ep-buf-2", 0, durationSec = 600L)
        val h = createPlayerHarness(initialQueue = listOf(ep))
        h.adapter.autoReadyOnPrepare = false
        drainTasks()

        // Start playback while buffering
        h.controller.play()
        runCurrent()
        assertTrue(h.controller.playbackStateFlow.value.isBuffering)
        assertTrue(h.controller.isActivelyPlaying("ep-buf-2"))

        // Tapping togglePlayPause while buffering cancels buffering instead of calling play() again
        h.controller.togglePlayPause()
        drainTasks()
        assertFalse(h.adapter.playWhenReady)
        assertFalse(h.controller.playbackStateFlow.value.isBuffering)
        assertFalse(h.controller.isActivelyPlaying("ep-buf-2"))
        assertEquals(0, h.api.episodeProgressRequests.size)

        // Transition to READY and play, then experience transient mid-stream rebuffer
        h.adapter.autoReadyOnPrepare = true
        h.controller.play()
        h.adapter.simulateReady()
        runCurrent()
        assertTrue(h.controller.playbackStateFlow.value.isPlaying)

        h.adapter.currentPositionMs = 42_000L
        h.adapter.simulateBuffering()
        drainTasks()
        assertFalse(h.controller.playbackStateFlow.value.isPlaying)
        assertTrue(h.controller.playbackStateFlow.value.isBuffering)
        assertEquals(0, h.api.episodeProgressRequests.size) // No spurious remote flush on transient rebuffer!

        h.adapter.simulateReady()
        runCurrent()
        assertTrue(h.controller.playbackStateFlow.value.isPlaying)
        assertFalse(h.controller.playbackStateFlow.value.isBuffering)

        h.controller.pause()
        runCurrent()
    }

    @Test
    fun `seekTo, setPlaybackSpeed, and onActiveEpisodeChanged null teardown update state cleanly`() = runTest {
        val ep = makeQueuedEpisode("ep-ctrl", 0, durationSec = 1200L)
        val h = createPlayerHarness(initialQueue = listOf(ep))
        drainTasks()

        h.controller.seekTo(321_000L)
        drainTasks()
        assertEquals(321_000L, h.controller.playbackStateFlow.value.positionMs)
        assertEquals(321_000L, h.adapter.currentPositionMs)
        assertEquals(321_000L, h.localStore.getEpisode("ep-ctrl")?.playedUpToMs)

        h.controller.setPlaybackSpeed(1.5f)
        runCurrent()
        assertEquals(1.5f, h.controller.playbackStateFlow.value.playbackSpeed, 0.001f)
        assertEquals(1.5f, h.adapter.playbackSpeed, 0.001f)
        assertEquals(1.5f, h.prefs.playbackSpeedFlow.value, 0.001f)

        h.controller.onActiveEpisodeChanged(null, autoPlay = false)
        drainTasks()
        assertNull(h.controller.playbackStateFlow.value.episodeUuid)
        assertFalse(h.controller.playbackStateFlow.value.isPlaying)
        assertEquals(0, h.adapter.mediaItemCount)
    }

    @Test
    fun `cold start defers ExoPlayer prepare until play, and seekTo plus play-pause during async prepare preserve pending state`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val pendingIo = ArrayDeque<Runnable>()
            var gateEnabled = false
            val gatedIo = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    if (gateEnabled) {
                        pendingIo.addLast(block)
                    } else {
                        dispatcher.dispatch(context, block)
                    }
                }
            }
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val ep = makeQueuedEpisode("ep-race", 0, durationSec = 1800L, playedUpToMs = 30_000L)
            localStore.replaceQueue(listOf(ep))
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val baseDownloads = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = baseDownloads,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )
            val adapter = FakeMediaPlayerAdapter()
            var isLoggedIn = false

            // 1. Logged-out guard (#3): skips cold-start hydration, play(), and seekTo()
            val loggedOutController = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = baseDownloads,
                artworkRepository = MonochromeArtworkRepository(
                    artworkDir = File(tempDir, "art-lo"),
                    api = api,
                    ioDispatcher = dispatcher,
                    imageTranscoder = { it },
                ),
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                playerFactory = { adapter },
                isLoggedInProvider = { isLoggedIn },
            )
            drainTasks()
            assertNull(loggedOutController.playbackStateFlow.value.episodeUuid)
            loggedOutController.play()
            loggedOutController.seekTo(60_000L)
            drainTasks()
            assertEquals(0, adapter.mediaItemCount)

            // 2. Logged-in cold start (#4): sets MediaItem for AVRCP without calling prepare() while paused
            isLoggedIn = true
            val controller = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = baseDownloads,
                artworkRepository = MonochromeArtworkRepository(
                    artworkDir = File(tempDir, "art-li"),
                    api = api,
                    ioDispatcher = dispatcher,
                    imageTranscoder = { it },
                ),
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = gatedIo,
                playerFactory = { adapter },
                serviceStarter = {},
                isLoggedInProvider = { isLoggedIn },
            )
            drainTasks()
            assertEquals(1, adapter.mediaItemCount)
            assertEquals(0, adapter.prepareCallCount)
            assertEquals(30_000L, controller.playbackStateFlow.value.positionMs)

            // 3. Async prepare race (#1): suspend IO file lookup via gatedIo while queueing seekTo/play/togglePlayPause
            val ep2 = makeQueuedEpisode("ep-race-2", 0, durationSec = 2400L, playedUpToMs = 10_000L)
            localStore.replaceQueue(listOf(ep2))
            gateEnabled = true
            controller.onActiveEpisodeChanged(ep2, autoPlay = false)
            runCurrent()
            assertTrue(pendingIo.isNotEmpty())
            // Before finishPrepareEpisodeOnMain finishes (suspended on gatedIo), issue seekTo + play + togglePlayPause
            controller.seekTo(540_000L)
            controller.play()
            runCurrent()
            // togglePlayPause while pendingAutoPlay == true cancels autoPlay
            controller.togglePlayPause()
            runCurrent()
            gateEnabled = false
            while (pendingIo.isNotEmpty()) {
                pendingIo.removeFirst().run()
            }
            drainTasks()
            assertFalse(controller.playbackStateFlow.value.isPlaying)
            assertEquals(540_000L, controller.playbackStateFlow.value.positionMs)
            assertEquals(540_000L, adapter.currentPositionMs)

            gateEnabled = true
            controller.onActiveEpisodeChanged(ep2, autoPlay = false)
            runCurrent()
            assertTrue(pendingIo.isNotEmpty())
            controller.seekTo(720_000L)
            controller.play()
            runCurrent()
            gateEnabled = false
            while (pendingIo.isNotEmpty()) {
                pendingIo.removeFirst().run()
            }
            drainTasks()
            assertTrue(controller.playbackStateFlow.value.isPlaying)
            assertEquals(720_000L, controller.playbackStateFlow.value.positionMs)
            assertEquals(720_000L, adapter.currentPositionMs)
            assertTrue(adapter.prepareCallCount >= 1)

            controller.pause()
            drainTasks()
        }

    @Test
    fun `concurrent pause, episode switch, and logout during local upgrade suspension do not start or overwrite progress`() =
        runTest {
            val mainDispatcher = StandardTestDispatcher(testScheduler)
            val pendingIo = ArrayDeque<Runnable>()
            val manualIo = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    pendingIo.addLast(block)
                }
            }
            fun drainAll() {
                repeat(12) {
                    runCurrent()
                    while (pendingIo.isNotEmpty()) {
                        pendingIo.removeFirst().run()
                    }
                    runCurrent()
                }
            }

            val epA = makeQueuedEpisode("ep-up-a", 0, durationSec = 1800L, playedUpToMs = 10_000L)
            val epB = makeQueuedEpisode("ep-up-b", 1, durationSec = 1800L, playedUpToMs = 250_000L)
            val localStore = InMemoryPodcastLocalStore().apply { replaceQueue(listOf(epA, epB)) }
            val prefs = InMemoryAppPreferences()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                scope = backgroundScope,
                ioDispatcher = mainDispatcher,
            )
            val adapter = FakeMediaPlayerAdapter()
            var isLoggedIn = true
            val controller = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = MonochromeArtworkRepository(
                    artworkDir = File(tempDir, "art-up"),
                    api = api,
                    ioDispatcher = mainDispatcher,
                    imageTranscoder = { it },
                ),
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = mainDispatcher,
                ioDispatcher = manualIo,
                playerFactory = { adapter },
                serviceStarter = {},
                isLoggedInProvider = { isLoggedIn },
            )
            drainAll()
            assertEquals(epA.uuid, controller.playbackStateFlow.value.episodeUuid)

            // 1. Concurrent pause() during play()'s maybeUpgradeToLocalFile() suspension must NOT start playback
            controller.play()
            runCurrent()
            assertTrue("Expected maybeUpgradeToLocalFile IO lookup to be suspended", pendingIo.isNotEmpty())
            controller.pause()
            runCurrent()
            drainAll()
            assertFalse("Paused during upgrade suspension must not start playing", adapter.isPlaying)
            assertFalse(controller.playbackStateFlow.value.isPlaying)

            // 2. Concurrent episode switch during seekTo()'s maybeUpgradeToLocalFile() suspension must NOT overwrite epB's progress
            controller.seekTo(999_000L)
            runCurrent()
            assertTrue("Expected seekTo maybeUpgradeToLocalFile IO lookup to be suspended", pendingIo.isNotEmpty())
            controller.onActiveEpisodeChanged(epB, autoPlay = false)
            drainAll()
            assertEquals(epB.uuid, controller.playbackStateFlow.value.episodeUuid)
            assertEquals(250_000L, controller.playbackStateFlow.value.positionMs)
            assertEquals(250_000L, localStore.getEpisode(epB.uuid)?.playedUpToMs)

            // 3. Concurrent logout during play() suspension must NOT start playback
            controller.onActiveEpisodeChanged(epA, autoPlay = false)
            drainAll()
            controller.play()
            runCurrent()
            assertTrue(pendingIo.isNotEmpty())
            isLoggedIn = false
            drainAll()
            assertFalse("Logged out during upgrade suspension must not start playing", adapter.isPlaying)
        }

    @Test
    fun `oversized artworkBytes is omitted from MediaMetadata request`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ep = makeQueuedEpisode("ep-art-cap", 0, podcastUuid = "pod-art-cap")
        val localStore = InMemoryPodcastLocalStore().apply { replaceQueue(listOf(ep)) }
        val prefs = InMemoryAppPreferences()
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
        val api = FakePocketCastsApi(authStore)
        val downloads = FakeEpisodeDownloadController()
        val syncCoordinator = SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )
        val artDir = File(tempDir, "art-cap")
        val artRepo = MonochromeArtworkRepository(
            artworkDir = artDir,
            api = api,
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
        )
        // Seed oversized (> 256 KB) cached artwork bytes on disk
        val oversizedFile = artRepo.cachedFileFor("pod-art-cap", colorMode = false)
        oversizedFile.parentFile?.mkdirs()
        oversizedFile.writeBytes(ByteArray(AudioPlayerController.MAX_MEDIA_METADATA_ARTWORK_BYTES + 1024) { 0x42 })

        val adapter = FakeMediaPlayerAdapter()
        AudioPlayerController(
            appContext = null,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            artworkRepository = artRepo,
            syncCoordinator = syncCoordinator,
            appScope = backgroundScope,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            playerFactory = { adapter },
            serviceStarter = {},
            isLoggedInProvider = { true },
        )
        repeat(8) {
            runCurrent()
        }

        assertNotNull(adapter.currentItem)
        assertNull(
            "Oversized artwork (>256KB) must be omitted from PlayerMediaRequest/MediaMetadata",
            adapter.currentItem?.artworkBytes,
        )
        assertNull(AudioPlayerController.sanitizeMediaMetadataArtworkBytes(ByteArray(AudioPlayerController.MAX_MEDIA_METADATA_ARTWORK_BYTES + 1)))
        assertNotNull(AudioPlayerController.sanitizeMediaMetadataArtworkBytes(ByteArray(AudioPlayerController.MAX_MEDIA_METADATA_ARTWORK_BYTES)))
    }

    @Test
    fun `release, markCurrentPlayed, blank URL error, seekTo local upgrade, and seekRelative during prepare`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val epBlank = makeQueuedEpisode("ep-blank", 0, enclosureUrl = "")
            val epRemote = makeQueuedEpisode("ep-remote", 0, enclosureUrl = "https://cdn.example.com/ep-remote.mp3")
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
            }
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )
            val artRepo = MonochromeArtworkRepository(
                artworkDir = File(tempDir, "art-ctrl"),
                api = api,
                ioDispatcher = dispatcher,
            )

            val pendingArt = CompletableDeferred<Unit>()
            val adapter = FakeMediaPlayerAdapter()
            val controller = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = artRepo,
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                playerFactory = { adapter },
                serviceStarter = {},
                isLoggedInProvider = { true },
            )

            // 1. Blank URL sets errorMessage cleanly without calling prepare()
            localStore.replaceQueue(listOf(epBlank))
            controller.onActiveEpisodeChanged(epBlank, autoPlay = true)
            drainTasks()
            assertNotNull(controller.playbackStateFlow.value.errorMessage)
            assertEquals(0, adapter.prepareCallCount)

            // 2. seekTo upgrades remote stream to newly-available local audio file
            localStore.replaceQueue(listOf(epRemote))
            controller.onActiveEpisodeChanged(epRemote, autoPlay = false)
            drainTasks()
            assertEquals("https://cdn.example.com/ep-remote.mp3", adapter.currentItem?.uri)

            val localAudio = File(tempDir, "ep-remote.audio").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            downloads.localFilesByUuid["ep-remote"] = localAudio
            controller.seekTo(120_000L)
            drainTasks()
            assertEquals(localAudio.toURI().toString(), adapter.currentItem?.uri)
            assertEquals(120_000L, controller.playbackStateFlow.value.positionMs)

            // 3. markCurrentPlayed advances/clears queue via syncCoordinator
            controller.markCurrentPlayed(autoPlayNext = false)
            drainTasks()
            assertTrue(localStore.getQueue().isEmpty())

            // 4. seekRelative during prepare updates pendingSeekPositionMs and applies when ready
            val epPrep = makeQueuedEpisode("ep-prep", 0, durationSec = 600L)
            localStore.replaceQueue(listOf(epPrep))
            // Suspend artwork lookup by delaying onFetchRawBytes via pendingArt
            api.onFetchRawBytes = {
                pendingArt.await()
                ByteArray(0)
            }
            // Start prepare while IO lookup is active by having localStore take a moment or running before drain
            controller.onActiveEpisodeChanged(epPrep, autoPlay = false)
            runCurrent()
            controller.seekRelative(30_000L)
            pendingArt.complete(Unit)
            drainTasks()
            assertEquals(30_000L, controller.playbackStateFlow.value.positionMs)
            assertEquals(30_000L, adapter.currentPositionMs)

            // 5. release() releases underlying MediaPlayerAdapter
            controller.release()
            assertTrue(adapter.released)
        }

    @Test
    fun `external backward seek, paused onEpisodeDownloaded upgrade, and stream error local fallback preserve position`() =
        runTest {
            val ep = makeQueuedEpisode(
                uuid = "ep-ext-seek",
                pos = 0,
                enclosureUrl = "https://cdn.example.com/ep-ext-seek.mp3",
                durationSec = 600L,
                playedUpToMs = 90_000L,
            )
            val h = createPlayerHarness(initialQueue = listOf(ep))
            drainTasks()

            assertEquals(90_000L, h.controller.playbackStateFlow.value.positionMs)
            assertFalse(h.controller.playbackStateFlow.value.isUsingLocalFile)

            // 1. External notification / Bluetooth AVRCP backward seek from 90s -> 15s updates state & DB
            h.adapter.simulateExternalSeek(15_000L)
            drainTasks()
            assertEquals(15_000L, h.controller.playbackStateFlow.value.positionMs)
            assertEquals(15_000L, h.localStore.getEpisode("ep-ext-seek")?.playedUpToMs)

            // 2. Download completes while paused -> onEpisodeDownloaded upgrades immediately at 15s (not 90s!)
            val localAudio = File(tempDir, "ep-ext-seek.audio").apply { writeBytes(byteArrayOf(7, 8, 9)) }
            h.downloads.localFilesByUuid["ep-ext-seek"] = localAudio
            h.controller.onEpisodeDownloaded("ep-ext-seek")
            drainTasks()

            assertTrue(h.controller.playbackStateFlow.value.isUsingLocalFile)
            assertEquals(localAudio.toURI().toString(), h.adapter.currentItem?.uri)
            assertEquals(15_000L, h.controller.playbackStateFlow.value.positionMs)
            assertEquals(15_000L, h.adapter.currentPositionMs)
            assertFalse("Paused episode must stay paused on download upgrade", h.adapter.isPlaying)

            // 3. Stream error automatically recovers to local .audio file when available
            val epStreamErr = makeQueuedEpisode(
                uuid = "ep-stream-err",
                pos = 0,
                enclosureUrl = "https://cdn.example.com/ep-stream-err.mp3",
                durationSec = 600L,
                playedUpToMs = 42_000L,
            )
            h.localStore.replaceQueue(listOf(epStreamErr))
            h.controller.onActiveEpisodeChanged(epStreamErr, autoPlay = false)
            drainTasks()
            assertFalse(h.controller.playbackStateFlow.value.isUsingLocalFile)

            val errLocalAudio = File(tempDir, "ep-stream-err.audio").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            h.downloads.localFilesByUuid["ep-stream-err"] = errLocalAudio
            h.adapter.simulateError("Stream dropped")
            drainTasks()

            assertTrue(h.controller.playbackStateFlow.value.isUsingLocalFile)
            assertNull(h.controller.playbackStateFlow.value.errorMessage)
            assertEquals(errLocalAudio.toURI().toString(), h.adapter.currentItem?.uri)
            assertEquals(42_000L, h.controller.playbackStateFlow.value.positionMs)
        }

    @Test
    fun `isValidStreamUrl rejects cleartext HTTP, loopback, RFC1918, link-local, CGNAT, ULA, and local domains`() {
        assertTrue(AudioPlayerController.isValidStreamUrl("https://cdn.example.com/episode.mp3"))
        assertFalse(AudioPlayerController.isValidStreamUrl("http://cdn.example.com/episode.mp3"))
        for (unsafe in listOf(
            "https://127.0.0.1/ep.mp3",
            "https://localhost/ep.mp3",
            "https://10.0.0.1/ep.mp3",
            "https://172.16.0.5/ep.mp3",
            "https://192.168.1.2/ep.mp3",
            "https://169.254.169.254/ep.mp3",
            "https://100.64.0.1/ep.mp3",
            "https://0.0.0.0/ep.mp3",
            "https://[::1]/ep.mp3",
            "https://[fe80::1]/ep.mp3",
            "https://[fc00::1]/ep.mp3",
            "https://nas.local/ep.mp3",
            "https://router.lan/ep.mp3",
            "https://box.home.arpa/ep.mp3",
        )) {
            assertFalse("Expected $unsafe to be blocked", AudioPlayerController.isValidStreamUrl(unsafe))
        }
        assertTrue(
            AudioPlayerController.isValidStreamUrl(
                "http://127.0.0.1:8080/ep.mp3",
                allowLoopbackHttpForTest = true,
            ),
        )
    }

    @Test
    fun `play and seekTo handle concurrent prepare completion, pause cancellation, and failed prepare safely`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val backingStore = InMemoryPodcastLocalStore()
            var queueReadGate: CompletableDeferred<Unit>? = null
            val gatedStore = object : com.epod.podcasts.data.PodcastLocalStore by backingStore {
                override suspend fun getQueue(): List<QueuedEpisodeEntity> {
                    queueReadGate?.await()
                    return backingStore.getQueue()
                }
            }
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val artworkDir = File(tempDir, "artwork-race").apply { mkdirs() }
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = artworkDir,
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            )
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = gatedStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                artworkRepository = artworkRepo,
                ioDispatcher = dispatcher,
            )
            val adapter = FakeMediaPlayerAdapter()
            var startEpisodeSetCount = 0
            val trackingAdapter = object : MediaPlayerAdapter by adapter {
                override fun setMediaItem(item: PlayerMediaRequest, startPositionMs: Long) {
                    startEpisodeSetCount++
                    adapter.setMediaItem(item, startPositionMs)
                }
            }
            val controller = AudioPlayerController(
                appContext = null,
                localStore = gatedStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = artworkRepo,
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                playerFactory = { trackingAdapter },
                serviceStarter = {},
            )
            drainTasks()

            // 1. play() suspends on empty player -> pause() arrives -> aborted play() must NOT load/play!
            val ep1 = makeQueuedEpisode("ep-1", 0, durationSec = 600L)
            backingStore.replaceQueue(listOf(ep1))
            val gate1 = CompletableDeferred<Unit>()
            queueReadGate = gate1
            controller.play()
            runCurrent()
            controller.pause()
            runCurrent()
            queueReadGate = null
            gate1.complete(Unit)
            drainTasks()
            assertEquals(0, adapter.mediaItemCount)
            assertEquals(0, startEpisodeSetCount)
            assertFalse(controller.playbackStateFlow.value.isPlaying)

            // 2. seekTo() suspends before any episode is loaded, meanwhile another prepare completes -> seeks loaded ep without re-preparing head
            val ep2 = makeQueuedEpisode("ep-2", 1, durationSec = 900L)
            val gate2 = CompletableDeferred<Unit>()
            queueReadGate = gate2
            controller.seekTo(45_000L)
            runCurrent()
            queueReadGate = null
            controller.onActiveEpisodeChanged(ep2, autoPlay = false)
            drainTasks()
            assertEquals(1, startEpisodeSetCount)
            gate2.complete(Unit)
            drainTasks()
            assertEquals(1, startEpisodeSetCount)
            assertEquals("ep-2", controller.playbackStateFlow.value.episodeUuid)
            assertEquals(45_000L, adapter.currentPositionMs)
            assertEquals(45_000L, controller.playbackStateFlow.value.positionMs)

            // 3. play() suspends while mediaItemCount == 0, pause resets player -> loadedEpisodeUuid=null path tested;
            // now test failed-prepare state (loadedEpisodeUuid != null && mediaItemCount == 0): seekTo updates state cleanly without re-preparing
            val badEp = makeQueuedEpisode("ep-bad", 0, enclosureUrl = "http://127.0.0.1/bad.mp3", durationSec = 300L)
            backingStore.replaceQueue(listOf(badEp))
            controller.onActiveEpisodeChanged(badEp, autoPlay = false)
            drainTasks()
            assertEquals(0, adapter.mediaItemCount)
            assertEquals("Unsupported episode audio URL", controller.playbackStateFlow.value.errorMessage)
            controller.seekTo(12_000L)
            drainTasks()
            assertEquals(12_000L, controller.playbackStateFlow.value.positionMs)
            assertEquals(12_000L, backingStore.getEpisode("ep-bad")?.playedUpToMs)
        }

    @Test
    fun `flushActiveEpisodeProgress persists live position before index-0 bump and rapid switches preserve outgoing progress`() =
        runTest {
            val epA = makeQueuedEpisode("ep-A", 0, durationSec = 1800L)
            val epB = makeQueuedEpisode("ep-B", 1, durationSec = 1800L)
            val epC = makeQueuedEpisode("ep-C", 2, durationSec = 1800L)
            val h = createPlayerHarness(initialQueue = listOf(epA, epB, epC))
            drainTasks()

            h.controller.play()
            drainTasks()
            h.adapter.currentPositionMs = 45_000L
            h.adapter.durationMs = 1_800_000L

            // 1. Mismatched onlyIfLoadedUuid is ignored
            h.controller.flushActiveEpisodeProgress(onlyIfLoadedUuid = "ep-B")
            assertEquals(0L, h.localStore.getEpisode("ep-A")?.playedUpToMs)

            // 2. playEpisode(ep-B) flushes ep-A live position (45s) before moving ep-B to index 0
            h.controller.playEpisode("ep-B")
            drainTasks()
            assertEquals(45_000L, h.localStore.getEpisode("ep-A")?.playedUpToMs)
            assertEquals("ep-B", h.controller.playbackStateFlow.value.episodeUuid)

            // 3. Rapid back-to-back switches (ep-B -> ep-C -> ep-A) never cancel persisting ep-B's outgoing progress
            h.adapter.currentPositionMs = 92_000L
            h.adapter.durationMs = 1_800_000L
            h.controller.onActiveEpisodeChanged(epC, autoPlay = true)
            h.controller.onActiveEpisodeChanged(epA, autoPlay = true)
            drainTasks()
            assertEquals(92_000L, h.localStore.getEpisode("ep-B")?.playedUpToMs)
            assertEquals("ep-A", h.controller.playbackStateFlow.value.episodeUuid)
        }

    @Test
    fun `onActiveEpisodeChanged ignores non-null episode when logged out while null teardown still runs`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ep = makeQueuedEpisode("ep-auth", 0, durationSec = 1800L, playedUpToMs = 30_000L)
        val localStore = InMemoryPodcastLocalStore().apply { replaceQueue(listOf(ep)) }
        val prefs = InMemoryAppPreferences()
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
        val api = FakePocketCastsApi(authStore)
        val downloads = FakeEpisodeDownloadController()
        val syncCoordinator = SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )
        val adapter = FakeMediaPlayerAdapter()
        var isLoggedIn = false
        var serviceStarts = 0
        val controller = AudioPlayerController(
            appContext = null,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            artworkRepository = MonochromeArtworkRepository(
                artworkDir = File(tempDir, "art-logged-out"),
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            ),
            syncCoordinator = syncCoordinator,
            appScope = backgroundScope,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            playerFactory = { adapter },
            serviceStarter = { serviceStarts++ },
            isLoggedInProvider = { isLoggedIn },
        )
        drainTasks()

        // Logged out: onActiveEpisodeChanged(ep) must be a no-op
        controller.onActiveEpisodeChanged(ep, autoPlay = true)
        drainTasks()
        assertNull(controller.playbackStateFlow.value.episodeUuid)
        assertEquals(0, adapter.mediaItemCount)
        assertEquals(0, adapter.prepareCallCount)
        assertEquals(0, serviceStarts)
        assertFalse(adapter.isPlaying)

        // Log in and start playback, then log out and verify onActiveEpisodeChanged(null) still clears state
        isLoggedIn = true
        controller.onActiveEpisodeChanged(ep, autoPlay = true)
        drainTasks()
        assertEquals(ep.uuid, controller.playbackStateFlow.value.episodeUuid)
        assertTrue(adapter.isPlaying)

        isLoggedIn = false
        controller.onActiveEpisodeChanged(null, autoPlay = false)
        drainTasks()
        assertNull(controller.playbackStateFlow.value.episodeUuid)
        assertEquals(0, adapter.mediaItemCount)
        assertFalse(adapter.isPlaying)
    }

    @Test
    fun `flushActiveEpisodeProgress during active prepare persists pendingSeekPositionMs and deduplicates outgoing switch write`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val pendingIo = ArrayDeque<Runnable>()
            var gateEnabled = false
            val gatedIo = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    if (gateEnabled) {
                        pendingIo.addLast(block)
                    } else {
                        dispatcher.dispatch(context, block)
                    }
                }
            }
            val backingStore = InMemoryPodcastLocalStore()
            val progressWrites = mutableListOf<Triple<String, Long, Long>>()
            val recordingStore = object : com.epod.podcasts.data.PodcastLocalStore by backingStore {
                override suspend fun recordPlaybackProgressTransaction(
                    uuid: String,
                    positionMs: Long,
                    durationMs: Long,
                    modifiedAtMs: Long,
                ) {
                    progressWrites.add(Triple(uuid, positionMs, durationMs))
                    backingStore.recordPlaybackProgressTransaction(uuid, positionMs, durationMs, modifiedAtMs)
                }
            }
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val api = FakePocketCastsApi(authStore)
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = recordingStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )
            val adapter = FakeMediaPlayerAdapter()
            val controller = AudioPlayerController(
                appContext = null,
                localStore = recordingStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = MonochromeArtworkRepository(
                    artworkDir = File(tempDir, "art-flush-prep"),
                    api = api,
                    ioDispatcher = dispatcher,
                    imageTranscoder = { it },
                ),
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = gatedIo,
                playerFactory = { adapter },
                serviceStarter = {},
                isLoggedInProvider = { true },
            )
            drainTasks()

            val ep1 = makeQueuedEpisode("ep-1", 0, durationSec = 1800L, playedUpToMs = 10_000L)
            val ep2 = makeQueuedEpisode("ep-2", 1, durationSec = 900L, playedUpToMs = 5_000L)
            backingStore.replaceQueue(listOf(ep1, ep2))

            // Start prepare while IO is gated so prepareJob stays active
            gateEnabled = true
            controller.onActiveEpisodeChanged(ep1, autoPlay = false)
            runCurrent()
            assertTrue(pendingIo.isNotEmpty())
            assertEquals(0, adapter.mediaItemCount)

            // seekTo sets pendingSeekPositionMs during active prepareJob
            controller.seekTo(240_000L)
            runCurrent()
            assertEquals(1, progressWrites.size)

            // flushActiveEpisodeProgress during active prepareJob persists pendingSeekPositionMs
            controller.flushActiveEpisodeProgress()
            runCurrent()
            assertEquals(2, progressWrites.size)
            assertEquals(Triple("ep-1", 240_000L, 1_800_000L), progressWrites.last())

            // Unblock prepareJob so ep-1 finishes loading at 240_000L
            gateEnabled = false
            while (pendingIo.isNotEmpty()) {
                pendingIo.removeFirst().run()
            }
            drainTasks()
            assertEquals(1, adapter.mediaItemCount)
            assertEquals(240_000L, adapter.currentPositionMs)

            // Flush loaded snapshot, then immediately switch to ep-2 -> outgoing ep-1 write must NOT duplicate
            controller.flushActiveEpisodeProgress()
            runCurrent()
            assertEquals(3, progressWrites.size)
            assertEquals(Triple("ep-1", 240_000L, 1_800_000L), progressWrites.last())

            controller.onActiveEpisodeChanged(ep2, autoPlay = true)
            drainTasks()
            assertEquals(3, progressWrites.count { it.first == "ep-1" })
            assertEquals("ep-2", controller.playbackStateFlow.value.episodeUuid)
        }

    @Test
    fun `resolvePlaybackResumptionTarget loads queue head, prefers local file, cancels cold prepare, and validates auth and url`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val artworkDir = File(tempDir, "resumption-art").apply { mkdirs() }
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = artworkDir,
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

            // Gate ioDispatcher to verify racing cold-start prepareJob cancellation
            val pendingIo = ArrayDeque<Runnable>()
            var gateIo = false
            val gatedIo = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    if (gateIo) {
                        pendingIo.addLast(block)
                    } else {
                        dispatcher.dispatch(context, block)
                    }
                }
            }
            var loggedIn = true
            val adapter = FakeMediaPlayerAdapter()
            val ep1 = makeQueuedEpisode(
                uuid = "ep-resume-1",
                pos = 0,
                podcastUuid = "pod-resume",
                podcastTitle = "The Talk Show",
                title = "458: Lick Fewer Things",
                enclosureUrl = "https://cdn.example.com/458.mp3",
                durationSec = 3600L,
                playedUpToMs = 1_234_000L,
            )
            localStore.replaceQueue(listOf(ep1))

            // 1. Seed cached local audio file -> must prefer file:// URI
            val localAudio = File(tempDir, "ep-resume-1.audio").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            downloads.localFilesByUuid["ep-resume-1"] = localAudio

            val controller = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = artworkRepo,
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = gatedIo,
                playerFactory = { adapter },
                serviceStarter = {},
                isLoggedInProvider = { loggedIn },
            )
            // Drain cold-start init into prepareJob while IO is gated
            gateIo = true
            runCurrent()
            // Unblock init's queue read so it launches prepareJob (gated on downloadController check)
            while (pendingIo.isNotEmpty()) {
                pendingIo.removeFirst().run()
            }
            runCurrent()
            assertTrue(controller.isPreparingEpisode())

            // Unblock IO for resolvePlaybackResumptionTarget and resolve
            gateIo = false
            while (pendingIo.isNotEmpty()) {
                pendingIo.removeFirst().run()
            }
            val result = controller.resolvePlaybackResumptionTarget()
            drainTasks()

            assertNotNull(result)
            assertEquals(1, result!!.mediaItems.size)
            assertEquals("ep-resume-1", result.mediaItems[0].mediaId)
            assertEquals("458: Lick Fewer Things", result.mediaItems[0].mediaMetadata.title?.toString())
            assertEquals("The Talk Show", result.mediaItems[0].mediaMetadata.artist?.toString())
            assertEquals(1_234_000L, result.startPositionMs)
            assertFalse(controller.isPreparingEpisode())
            assertEquals("ep-resume-1", controller.playbackStateFlow.value.episodeUuid)
            assertTrue(controller.playbackStateFlow.value.isUsingLocalFile)

            // 2. HTTPS fallback when local file is absent, and rejects non-HTTPS scheme
            downloads.localFilesByUuid.clear()
            val remoteEp = ep1.copy(uuid = "ep-remote-2", enclosureUrl = "https://cdn.example.com/2.mp3", playedUpToMs = 45_000L)
            localStore.replaceQueue(listOf(remoteEp))
            controller.onActiveEpisodeChanged(remoteEp, autoPlay = false)
            drainTasks()
            val remoteResult = controller.resolvePlaybackResumptionTarget()
            drainTasks()
            assertEquals("ep-remote-2", remoteResult?.mediaItems?.firstOrNull()?.mediaId)
            assertFalse(controller.playbackStateFlow.value.isUsingLocalFile)
            assertEquals(45_000L, remoteResult?.startPositionMs)

            // Unsafe URL rejected
            val badEp = ep1.copy(uuid = "ep-bad", enclosureUrl = "http://127.0.0.1/bad.mp3")
            localStore.replaceQueue(listOf(badEp))
            controller.onActiveEpisodeChanged(badEp, autoPlay = false)
            drainTasks()
            assertNull(controller.resolvePlaybackResumptionTarget())

            // Empty queue returns null
            localStore.replaceQueue(emptyList())
            controller.onActiveEpisodeChanged(null, autoPlay = false)
            drainTasks()
            assertNull(controller.resolvePlaybackResumptionTarget())

            // Logged out returns null
            localStore.replaceQueue(listOf(remoteEp))
            loggedIn = false
            assertNull(controller.resolvePlaybackResumptionTarget())
        }

    @Test
    fun `resolvePlaybackResumptionTarget returns null when pause, episode switch, or sign-out races IO suspension`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = File(tempDir, "race-resumption-art").apply { mkdirs() },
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

            val pendingIo = ArrayDeque<Runnable>()
            var gateIo = false
            val gatedIo = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    if (gateIo) {
                        pendingIo.addLast(block)
                    } else {
                        dispatcher.dispatch(context, block)
                    }
                }
            }
            var loggedIn = true
            val adapter = FakeMediaPlayerAdapter()
            val ep1 = makeQueuedEpisode("ep-race-1", 0, durationSec = 1800L, playedUpToMs = 10_000L)
            val ep2 = makeQueuedEpisode("ep-race-2", 1, durationSec = 1800L, playedUpToMs = 20_000L)
            localStore.replaceQueue(listOf(ep1, ep2))

            val controller = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = artworkRepo,
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = dispatcher,
                ioDispatcher = gatedIo,
                playerFactory = { adapter },
                serviceStarter = {},
                isLoggedInProvider = { loggedIn },
            )
            drainTasks()

            // 1. pause() during suspended IO invalidates playActionGeneration -> null, zero playback started
            gateIo = true
            val pauseRace = async { controller.resolvePlaybackResumptionTarget() }
            runCurrent()
            controller.pause()
            runCurrent()
            gateIo = false
            while (pendingIo.isNotEmpty()) {
                pendingIo.removeFirst().run()
            }
            drainTasks()
            assertNull(pauseRace.await())
            assertFalse(adapter.playWhenReady)
            assertFalse(adapter.isPlaying)

            // 2. onActiveEpisodeChanged(ep2, autoPlay = false) during suspended IO -> null, zero playback started
            gateIo = true
            val switchRace = async { controller.resolvePlaybackResumptionTarget() }
            runCurrent()
            controller.onActiveEpisodeChanged(ep2, autoPlay = false)
            runCurrent()
            gateIo = false
            while (pendingIo.isNotEmpty()) {
                pendingIo.removeFirst().run()
            }
            drainTasks()
            assertNull(switchRace.await())
            assertFalse(adapter.playWhenReady)
            assertFalse(adapter.isPlaying)

            // 3. Sign-out during suspended IO -> null
            gateIo = true
            val logoutRace = async { controller.resolvePlaybackResumptionTarget() }
            runCurrent()
            loggedIn = false
            gateIo = false
            while (pendingIo.isNotEmpty()) {
                pendingIo.removeFirst().run()
            }
            drainTasks()
            assertNull(logoutRace.await())
        }

    @Test
    fun `play from STATE_IDLE seeks to updated remote fallbackPos even when currentPositionMs is non-zero and forceWhilePlaying seeks active player`() =
        runTest {
            val ep1 = makeQueuedEpisode("ep-1", 0, durationSec = 1800L, playedUpToMs = 60_000L)
            val h = createPlayerHarness(initialQueue = listOf(ep1), initialClockMs = 5_000_000L)
            drainTasks()

            // Initial hydrated episode is in STATE_IDLE with currentPositionMs = 60_000L
            assertEquals(androidx.media3.common.Player.STATE_IDLE, h.adapter.playbackState)
            assertEquals(60_000L, h.adapter.currentPositionMs)

            // Remote update arrives while STATE_IDLE -> updates playbackStateFlow & player position
            h.controller.onRemotePositionUpdated("ep-1", 240_000L)
            runCurrent()
            assertEquals(240_000L, h.controller.playbackStateFlow.value.positionMs)

            // Even if adapter still holds a stale non-zero currentPositionMs while STATE_IDLE, play() must seek to fallbackPos!
            h.adapter.currentPositionMs = 60_000L
            h.controller.play()
            runCurrent()
            assertEquals(240_000L, h.adapter.currentPositionMs)
            assertEquals(240_000L, h.controller.playbackStateFlow.value.positionMs)
            assertTrue(h.controller.playbackStateFlow.value.isPlaying)

            // While actively playing: forceWhilePlaying = false is ignored, forceWhilePlaying = true seeks active player
            h.controller.onRemotePositionUpdated("ep-1", 500_000L, forceWhilePlaying = false)
            runCurrent()
            assertEquals(240_000L, h.adapter.currentPositionMs)

            h.controller.onRemotePositionUpdated("ep-1", 500_000L, forceWhilePlaying = true)
            runCurrent()
            assertEquals(500_000L, h.adapter.currentPositionMs)
            assertEquals(500_000L, h.controller.playbackStateFlow.value.positionMs)

            h.controller.pause()
            runCurrent()
        }

    @Test
    fun `remote onActiveEpisodeChanged with flushOutgoing false skips outgoing progress flush and maybeUpgradeToLocalFile in STATE_IDLE preserves remote position`() =
        runTest {
            val ep1 = makeQueuedEpisode("ep-1", 0, durationSec = 1800L, playedUpToMs = 60_000L)
            val ep2 = makeQueuedEpisode("ep-2", 1, durationSec = 1200L, playedUpToMs = 15_000L)
            val h = createPlayerHarness(initialQueue = listOf(ep1, ep2), initialClockMs = 6_000_000L)
            drainTasks()

            // 1. Play ep-1 so it has a non-zero player position, then simulate remote head switch (flushOutgoing = false)
            h.controller.play()
            runCurrent()
            h.adapter.currentPositionMs = 120_000L
            val interactionBefore = h.prefs.lastLocalInteractionEpochMs
            val progressReqsBefore = h.api.episodeProgressRequests.size

            h.controller.onActiveEpisodeChanged(ep2, autoPlay = false, flushOutgoing = false)
            drainTasks()

            assertEquals("ep-2", h.controller.playbackStateFlow.value.episodeUuid)
            assertFalse(h.controller.playbackStateFlow.value.isPlaying)
            assertEquals(
                "Remote head switch (flushOutgoing = false) must NOT POST stale outgoing progress",
                progressReqsBefore,
                h.api.episodeProgressRequests.size,
            )
            assertEquals(
                "Remote head switch (flushOutgoing = false) must NOT advance lastLocalInteractionEpochMs",
                interactionBefore,
                h.prefs.lastLocalInteractionEpochMs,
            )

            // 2. ep-2 is in STATE_IDLE; remote position updates to 300_000L, adapter still holds stale non-zero 15_000L,
            //    and local audio download finishes -> maybeUpgradeToLocalFile must use remote 300_000L, NOT stale 15_000L!
            assertEquals(androidx.media3.common.Player.STATE_IDLE, h.adapter.playbackState)
            h.controller.onRemotePositionUpdated("ep-2", 300_000L)
            runCurrent()
            h.adapter.currentPositionMs = 15_000L

            val localFile = File.createTempFile("ep2-upgrade", ".audio").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
                deleteOnExit()
            }
            h.downloads.localFilesByUuid["ep-2"] = localFile

            h.controller.onEpisodeDownloaded("ep-2")
            drainTasks()

            assertTrue(h.controller.playbackStateFlow.value.isUsingLocalFile)
            assertEquals(300_000L, h.adapter.currentPositionMs)
            assertEquals(300_000L, h.controller.playbackStateFlow.value.positionMs)
        }

    @Test
    fun `sets WAKE_MODE_LOCAL for downloaded files, WAKE_MODE_NETWORK for streams, and falls back once to stream on corrupt local audio error`() =
        runTest {
            val localFile = File(tempDir, "ep-corrupt.audio").apply { writeBytes(byteArrayOf(0x00, 0x01, 0x02)) }
            val ep = makeQueuedEpisode(
                uuid = "ep-corrupt",
                pos = 0,
                enclosureUrl = "https://cdn.example.com/ep-corrupt.mp3",
                playedUpToMs = 42_000L,
            )
            val h = createPlayerHarness(initialQueue = emptyList())
            h.downloads.localFilesByUuid["ep-corrupt"] = localFile
            h.localStore.replaceQueue(listOf(ep))
            h.controller.onActiveEpisodeChanged(ep, autoPlay = true)
            drainTasks()

            // Playing from local file uses WAKE_MODE_LOCAL
            assertTrue(h.controller.playbackStateFlow.value.isUsingLocalFile)
            assertEquals(androidx.media3.common.C.WAKE_MODE_LOCAL, h.adapter.wakeMode)
            assertTrue(h.controller.playbackStateFlow.value.isPlaying)

            // Simulate decoder error on corrupt local .audio -> quarantines file and falls back once to HTTPS stream with WAKE_MODE_NETWORK
            h.adapter.simulateError("Decoder error on corrupt file")
            drainTasks()

            assertEquals(listOf("ep-corrupt"), h.downloads.invalidatedCorruptUuids)
            assertFalse(localFile.exists())
            assertFalse(h.controller.playbackStateFlow.value.isUsingLocalFile)
            assertEquals("https://cdn.example.com/ep-corrupt.mp3", h.adapter.currentItem?.uri)
            assertEquals(androidx.media3.common.C.WAKE_MODE_NETWORK, h.adapter.wakeMode)
            assertEquals(42_000L, h.adapter.currentPositionMs)
            assertTrue(h.controller.playbackStateFlow.value.isPlaying)
            assertNull(h.controller.playbackStateFlow.value.errorMessage)

            h.controller.pause()
            runCurrent()
        }

    @Test
    fun `playCandidateNow with startPositionMs forwards initialSeekPositionMs to MediaPlayerAdapter and updates playbackState`() =
        runTest {
            val h = createPlayerHarness(initialQueue = emptyList())
            val candidate = com.epod.podcasts.data.QueueCandidate(
                uuid = "ep-seek-start",
                podcastUuid = "pod-1",
                podcastTitle = "Show One",
                title = "Chapter Target Episode",
                enclosureUrl = "https://cdn.example.com/ep-seek-start.mp3",
                durationSec = 1800L,
                playedUpToMs = 0L,
            )

            assertTrue(h.controller.playCandidateNow(candidate, startPositionMs = 245_000L))
            drainTasks()

            assertEquals("ep-seek-start", h.adapter.currentItem?.mediaId)
            assertEquals(245_000L, h.adapter.currentPositionMs)
            assertEquals(245_000L, h.controller.playbackStateFlow.value.positionMs)
            assertTrue(h.controller.playbackStateFlow.value.isPlaying)

            // Seeking the already-active index-0 episode via playCandidateNow(startPositionMs) also updates player position cleanly
            assertTrue(h.controller.playCandidateNow(candidate, startPositionMs = 600_000L))
            drainTasks()
            assertEquals(600_000L, h.adapter.currentPositionMs)
            assertEquals(600_000L, h.controller.playbackStateFlow.value.positionMs)
            assertTrue(h.controller.playbackStateFlow.value.isPlaying)

            h.controller.pause()
            runCurrent()
        }

    @Test
    fun `launchPersistProgress with unconfined dispatcher when isLoggedInProvider returns false does not throw UninitializedPropertyAccessException or leak jobs`() =
        runTest {
            val unconfined = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(initial = null)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                scope = backgroundScope,
                ioDispatcher = unconfined,
            )
            val adapter = FakeMediaPlayerAdapter()
            var loggedIn = false
            val controller = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = MonochromeArtworkRepository(
                    artworkDir = File(tempDir, "art-unconfined"),
                    api = api,
                    ioDispatcher = unconfined,
                    imageTranscoder = { it },
                ),
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = unconfined,
                ioDispatcher = unconfined,
                playerFactory = { adapter },
                isLoggedInProvider = { loggedIn },
            )

            // 1. Logged out from the start -> early return, zero jobs
            controller.launchPersistProgress(
                uuid = "ep-1",
                posMs = 12_000L,
                durMs = 60_000L,
                flushRemote = true,
            )
            assertEquals(0, controller.pendingPersistJobCountForTest())

            // 2. Passes outer guard (true), then flips to false inside persistProgressForUuid synchronously
            var allowNextCheck = false
            val flippingController = AudioPlayerController(
                appContext = null,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                artworkRepository = MonochromeArtworkRepository(
                    artworkDir = File(tempDir, "art-flip"),
                    api = api,
                    ioDispatcher = unconfined,
                    imageTranscoder = { it },
                ),
                syncCoordinator = syncCoordinator,
                appScope = backgroundScope,
                mainDispatcher = unconfined,
                ioDispatcher = unconfined,
                playerFactory = { adapter },
                isLoggedInProvider = {
                    val allowed = allowNextCheck
                    allowNextCheck = false
                    allowed
                },
            )
            allowNextCheck = true
            flippingController.launchPersistProgress(
                uuid = "ep-1",
                posMs = 12_000L,
                durMs = 60_000L,
                flushRemote = true,
            )
            assertFalse(allowNextCheck)
            assertEquals(0, flippingController.pendingPersistJobCountForTest())

            // 3. Stays true, authStore logged out so recordPlaybackProgress returns immediately without suspending
            loggedIn = true
            controller.launchPersistProgress(
                uuid = "ep-1",
                posMs = 15_000L,
                durMs = 60_000L,
                flushRemote = false,
            )
            assertEquals(0, controller.pendingPersistJobCountForTest())
        }
}
