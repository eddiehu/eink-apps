package com.epod.podcasts.playback

import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.testutil.FakeEpisodeDownloadController
import com.epod.podcasts.testutil.FakeMediaPlayerAdapter
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryAuthStore
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.createSyncCoordinatorHarness
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeQueuedEpisode
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.sync.SyncCoordinator

@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerResumptionAndSyncTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = tempFolder.newFolder("epod-player-test")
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
        val api = FakePocketCastsApi(authStore)
        val artworkDir = File(tempDir, "artwork").apply { mkdirs() }
        val artworkRepo = MonochromeArtworkRepository(
            artworkDir = artworkDir,
            api = api,
            ioDispatcher = dispatcher,
            imageTranscoder = { it },
        )
        var clock = initialClockMs
        val syncHarness = createSyncCoordinatorHarness(
            authStore = authStore,
            api = api,
            localStore = localStore,
            artworkRepository = artworkRepo,
            dispatcher = dispatcher,
            attachBridge = false,
            clockMs = { clock },
        )
        val adapter = FakeMediaPlayerAdapter()
        lateinit var harness: PlayerHarness
        val controller = AudioPlayerController(
            appContext = null,
            localStore = localStore,
            appPreferences = syncHarness.prefs,
            downloadController = syncHarness.downloads,
            artworkRepository = artworkRepo,
            syncCoordinator = syncHarness.coordinator,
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
            prefs = syncHarness.prefs,
            downloads = syncHarness.downloads,
            artworkRepo = artworkRepo,
            syncCoordinator = syncHarness.coordinator,
            nowMs = initialClockMs,
        )
        return harness
    }

    @Test
    fun `play and seekTo handle concurrent prepare completion, pause cancellation, and failed prepare safely`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backingStore = InMemoryPodcastLocalStore()
            var queueReadGate: CompletableDeferred<Unit>? = null
            val gatedStore = object : com.epod.podcasts.data.db.PodcastLocalStore by backingStore {
                override suspend fun getQueue(): List<QueuedEpisodeEntity> {
                    queueReadGate?.await()
                    return backingStore.getQueue()
                }
            }
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val api = FakePocketCastsApi(authStore)
            val artworkDir = File(tempDir, "artwork-race").apply { mkdirs() }
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = artworkDir,
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            )
            val h = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = backingStore,
                localStoreForCoordinator = gatedStore,
                artworkRepository = artworkRepo,
                dispatcher = dispatcher,
                attachBridge = false,
            )
            val prefs = h.prefs
            val downloads = h.downloads
            val syncCoordinator = h.coordinator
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
        val ep = makeQueuedEpisode("ep-auth", 0, durationSec = 1800L, playedUpToMs = 30_000L)
        val h = createSyncCoordinatorHarness(attachBridge = false)
        val dispatcher = h.dispatcher
        val localStore = h.localStore.apply { replaceQueue(listOf(ep)) }
        val prefs = h.prefs
        val api = h.api
        val downloads = h.downloads
        val syncCoordinator = h.coordinator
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
            val recordingStore = object : com.epod.podcasts.data.db.PodcastLocalStore by backingStore {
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
            val h = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = backingStore,
                localStoreForCoordinator = recordingStore,
                dispatcher = dispatcher,
                attachBridge = false,
            )
            val prefs = h.prefs
            val downloads = h.downloads
            val syncCoordinator = h.coordinator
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
            val api = FakePocketCastsApi(authStore)
            val artworkDir = File(tempDir, "resumption-art").apply { mkdirs() }
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = artworkDir,
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            )
            val h = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                artworkRepository = artworkRepo,
                dispatcher = dispatcher,
                attachBridge = false,
            )
            val localStore = h.localStore
            val prefs = h.prefs
            val downloads = h.downloads
            val syncCoordinator = h.coordinator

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
            val api = FakePocketCastsApi(authStore)
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = File(tempDir, "race-resumption-art").apply { mkdirs() },
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            )
            val h = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                artworkRepository = artworkRepo,
                dispatcher = dispatcher,
                attachBridge = false,
            )
            val localStore = h.localStore
            val prefs = h.prefs
            val downloads = h.downloads
            val syncCoordinator = h.coordinator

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
            val candidate = com.epod.podcasts.data.db.QueueCandidate(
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
            val h = createSyncCoordinatorHarness(
                session = null,
                dispatcher = unconfined,
                attachBridge = false,
            )
            val localStore = h.localStore
            val prefs = h.prefs
            val api = h.api
            val downloads = h.downloads
            val syncCoordinator = h.coordinator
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
