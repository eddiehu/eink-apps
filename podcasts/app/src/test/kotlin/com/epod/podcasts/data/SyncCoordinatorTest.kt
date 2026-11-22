package com.epod.podcasts.data

import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PocketCastsApiException
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.testutil.FakeEpisodeDownloadController
import com.epod.podcasts.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryAuthStore
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.RecordingPlaybackBridge
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeQueuedEpisode
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorTest {

    @Test
    fun `playEpisode bumps tapped episode C to index 0 and shifts A to index 1`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakePocketCastsApi()
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
        val downloads = FakeEpisodeDownloadController()
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val bridge = RecordingPlaybackBridge()

        localStore.replaceQueue(
            listOf(
                makeQueuedEpisode("A", 0),
                makeQueuedEpisode("B", 1),
                makeQueuedEpisode("C", 2),
                makeQueuedEpisode("D", 3),
            ),
        )

        var now = 5_000L
        val coordinator = SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            networkMonitor = network,
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            clockMs = { now++ },
        )
        coordinator.playbackBridge = bridge

        coordinator.playEpisode("C")
        val immediateQueue = localStore.getQueue().map { it.uuid }
        assertEquals(listOf("C", "A", "B", "D"), immediateQueue)
        assertEquals(listOf("C" to true), bridge.activeChanges)

        advanceUntilIdle()

        assertEquals(1, api.upNextRequests.size)
        val sentChanges = api.upNextRequests.single().upNext.changes
        assertEquals(1, sentChanges.size)
        assertEquals(PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW, sentChanges.single().action)
        assertEquals("C", sentChanges.single().uuid)
    }

    @Test
    fun `markPlayedAndAdvance removes C, deletes file immediately, advances to A, and syncs played + remove`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("C", 0),
                    makeQueuedEpisode("A", 1),
                    makeQueuedEpisode("B", 2),
                    makeQueuedEpisode("D", 3),
                ),
            )

            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { 10_000L },
            )
            coordinator.playbackBridge = bridge

            val nextUp = coordinator.markPlayedAndAdvance("C", autoPlayNext = true)
            assertEquals("A", nextUp?.uuid)
            assertEquals(listOf("A", "B", "D"), localStore.getQueue().map { it.uuid })
            assertTrue("C" in downloads.deletedEpisodeUuids)
            assertEquals(listOf("A" to true), bridge.activeChanges)

            advanceUntilIdle()

            assertEquals(1, api.episodeProgressRequests.size)
            val epSync = api.episodeProgressRequests.single()
            assertEquals("C", epSync.uuid)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, epSync.status)
            assertEquals(1800L, epSync.position)

            assertEquals(1, api.upNextRequests.size)
            val upNextChange = api.upNextRequests.single().upNext.changes.single()
            assertEquals(PocketCastsConstants.UP_NEXT_ACTION_REMOVE, upNextChange.action)
            assertEquals("C", upNextChange.uuid)
            assertTrue(localStore.getOutboxEntries().isEmpty())
        }

    @Test
    fun `offline mutations queue in outbox and flush automatically when network reconnects, resolving conflicts`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 0L)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("A", 0, podcastUuid = "pod-1", podcastTitle = "", durationSec = 0L),
                    makeQueuedEpisode("B", 1, podcastUuid = "pod-1"),
                ),
            )

            var clock = 20_000L
            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { clock++ },
            )
            coordinator.playbackBridge = bridge

            // Listen offline on episode B at 7m00s (420_000 ms)
            coordinator.recordPlaybackProgress(uuid = "B", positionMs = 420_000L, durationMs = 2_400_000L, flushRemote = true)
            drainTasks()
            assertEquals(0, api.episodeProgressRequests.size)
            assertEquals(1, localStore.getOutboxEntries().size)

            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 999L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "A", title = "Episode A", url = "https://cdn/A.mp3", podcast = "pod-1"),
                            UpNextEpisodeDto(uuid = "B", title = "Episode B", url = "https://cdn/B.mp3", podcast = "pod-1"),
                        ),
                    ),
                )
            }
            api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "The Rest Is History",
                episodes = listOf(
                    PodcastCacheEpisodeDto(uuid = "A", duration = 3600.0, url = "https://cdn/A.mp3"),
                ),
            )
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "A", playedUpTo = 330L, playingStatus = 2, duration = 3600L),
                UserPodcastEpisodeDto(uuid = "B", playedUpTo = 420L, playingStatus = 2, duration = 2400L),
            )

            // Toggle Mudita Offline+ switch OFF -> network reconnects and flushes outbox!
            network.setState(isConnected = true, isUnmeteredWifi = true)
            drainTasks()

            assertEquals(1, api.episodeProgressRequests.size)
            assertEquals("B", api.episodeProgressRequests.single().uuid)
            assertEquals(420L, api.episodeProgressRequests.single().position)
            assertTrue(localStore.getOutboxEntries().isEmpty())

            val syncedQueue = localStore.getQueue()
            val syncedA = syncedQueue.first { it.uuid == "A" }
            assertEquals("The Rest Is History", syncedA.podcastTitle)
            assertEquals(3600L, syncedA.durationSec)
            assertEquals(330_000L, syncedA.playedUpToMs)
            assertEquals(listOf("A" to 330_000L), bridge.remoteSeeks)
        }

    @Test
    fun `concurrent markPlayedAndAdvance and playEpisode during suspended sync never resurrect or pause new active episode`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("D", 0),
                    makeQueuedEpisode("A", 1),
                    makeQueuedEpisode("B", 2),
                    makeQueuedEpisode("C", 3),
                ),
            )

            val episodeFetchGate = CompletableDeferred<List<UserPodcastEpisodeDto>>()
            val serverUpNext = mutableListOf(
                UpNextEpisodeDto(uuid = "D", title = "Episode D", url = "https://cdn/D.mp3", podcast = "pod-1"),
                UpNextEpisodeDto(uuid = "A", title = "Episode A", url = "https://cdn/A.mp3", podcast = "pod-1"),
                UpNextEpisodeDto(uuid = "B", title = "Episode B", url = "https://cdn/B.mp3", podcast = "pod-1"),
                UpNextEpisodeDto(uuid = "C", title = "Episode C", url = "https://cdn/C.mp3", podcast = "pod-1"),
            )
            var serverMod = 101L
            api.onSyncUpNext = { req ->
                for (change in req.upNext.changes) {
                    when (change.action) {
                        PocketCastsConstants.UP_NEXT_ACTION_REMOVE -> {
                            serverUpNext.removeAll { it.uuid == change.uuid }
                        }
                        PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW -> {
                            val existing = serverUpNext.firstOrNull { it.uuid == change.uuid }
                                ?: UpNextEpisodeDto(
                                    uuid = change.uuid.orEmpty(),
                                    title = change.title,
                                    url = change.url,
                                    podcast = change.podcast,
                                )
                            serverUpNext.removeAll { it.uuid == existing.uuid }
                            serverUpNext.add(0, existing)
                        }
                    }
                }
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = serverMod++,
                        episodes = serverUpNext.toList(),
                    ),
                )
            }
            var shouldSuspendEpisodeFetch = true
            api.onFetchUserPodcastEpisodes = {
                if (shouldSuspendEpisodeFetch) {
                    shouldSuspendEpisodeFetch = false
                    episodeFetchGate.await()
                } else {
                    emptyList()
                }
            }

            var clock = 50_000L
            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { clock++ },
            )
            coordinator.playbackBridge = bridge

            // Start syncNow() in background -> suspends inside fetchUserPodcastEpisodes
            val syncJob = launch(dispatcher) { coordinator.syncNow() }
            runCurrent()
            assertEquals(1, api.userEpisodesCalls.size)

            // While syncNow() is suspended: mark D played (advancing to A, paused) AND tap C to play now!
            coordinator.markPlayedAndAdvance("D", autoPlayNext = false)
            coordinator.playEpisode("C")
            runCurrent()

            assertEquals(listOf("C", "A", "B"), localStore.getQueue().map { it.uuid })
            assertEquals("C", bridge.activelyPlayingUuid)
            val changesBeforeResume = bridge.activeChanges.toList()

            // Unblock in-flight syncNow()
            episodeFetchGate.complete(
                listOf(
                    UserPodcastEpisodeDto(uuid = "D", playedUpTo = 100L, playingStatus = 2),
                    UserPodcastEpisodeDto(uuid = "A", playedUpTo = 0L, playingStatus = 1),
                    UserPodcastEpisodeDto(uuid = "B", playedUpTo = 0L, playingStatus = 1),
                    UserPodcastEpisodeDto(uuid = "C", playedUpTo = 0L, playingStatus = 1),
                ),
            )
            syncJob.join()
            // Verify immediately after in-flight sync finishes AND after follow-up outbox sync drains
            assertEquals(listOf("C", "A", "B"), localStore.getQueue().map { it.uuid })
            assertEquals("C", bridge.activelyPlayingUuid)
            drainTasks()

            // D was NEVER resurrected, [C, A, B] order survived, and active playback of C was NEVER stopped!
            assertEquals(listOf("C", "A", "B"), localStore.getQueue().map { it.uuid })
            assertEquals("C", bridge.activelyPlayingUuid)
            assertEquals(changesBeforeResume, bridge.activeChanges)
        }

    @Test
    fun `refresh token session clear stops playback and wipes User A outbox, queue, and artwork before User B signs in`() =
        runTest {
            val tempDir = Files.createTempDirectory("epod-sync-art").toFile()
            try {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val authStore = InMemoryAuthStore(AuthSession("tok-a", "ref-a", "a@epod.dev", "user-A"))
                val api = FakePocketCastsApi(authStore)
                val localStore = InMemoryPodcastLocalStore()
                val prefs = InMemoryAppPreferences(upNextServerModified = 777L, lastSyncEpochMs = 5_000L)
                val downloads = FakeEpisodeDownloadController()
                val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                val bridge = RecordingPlaybackBridge().apply { activelyPlayingUuid = "userA-ep" }
                val artworkRepo = MonochromeArtworkRepository(
                    artworkDir = tempDir,
                    api = api,
                    ioDispatcher = dispatcher,
                    imageTranscoder = { it },
                )

                // Seed User A data: queue, outbox, chapters, show notes, and cached artwork file
                localStore.replaceQueue(listOf(makeQueuedEpisode("userA-ep", 0, podcastUuid = "pod-A")))
                localStore.saveShowNotes(mapOf("userA-ep" to "<p>Private notes</p>"))
                localStore.replaceChapters(
                    "userA-ep",
                    listOf(ChapterEntity("userA-ep", 0, 0L, 10_000L, "Ch 1", null, ChapterSource.PODCAST_INDEX_JSON)),
                )
                localStore.addOutboxEntry(
                    SyncOutboxEntity(
                        type = OutboxActionType.EPISODE_PROGRESS,
                        episodeUuid = "userA-ep",
                        podcastUuid = "pod-A",
                        positionSec = 300L,
                        durationSec = 1800L,
                        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                        clientModifiedMs = 9_000L,
                    ),
                )
                val artFile = artworkRepo.cachedFileFor("pod-A").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                assertTrue(artFile.exists())

                val coordinator = SyncCoordinator(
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
                coordinator.playbackBridge = bridge
                drainTasks()

                // Simulate TokenRefreshAuthenticator clearing authStore on 401 refresh rejection
                authStore.clear()
                drainTasks()

                // Playback stopped, DB/outbox/notes/chapters wiped, downloads & artwork deleted
                assertNull(bridge.activelyPlayingUuid)
                assertTrue((null to false) in bridge.activeChanges)
                assertTrue(localStore.getQueue().isEmpty())
                assertTrue(localStore.getOutboxEntries().isEmpty())
                assertNull(localStore.getShowNotes("userA-ep"))
                assertTrue(localStore.getChapters("userA-ep").isEmpty())
                assertEquals(1, downloads.deleteAllCalls)
                assertFalse(artFile.exists())
                assertEquals(SyncStatus.Idle, coordinator.syncStatusFlow.value)

                // Now User B signs in -> zero User A mutations are flushed!
                api.loginHandler = { email, _ ->
                    AuthSession("tok-b", "ref-b", email, "user-B").also(authStore::saveSession)
                }
                api.onSyncUpNext = {
                    UpNextSyncResult.Success(
                        UpNextSyncResponse(
                            serverModified = 2000L,
                            episodes = listOf(
                                UpNextEpisodeDto(uuid = "userB-ep", title = "User B Ep", url = "https://cdn/b.mp3", podcast = "pod-B"),
                            ),
                        ),
                    )
                }

                val loginRes = coordinator.signIn("b@epod.dev", "pass")
                assertTrue(loginRes.isSuccess)
                drainTasks()

                assertTrue(api.episodeProgressRequests.isEmpty())
                assertTrue(api.upNextRequests.single().upNext.changes.isEmpty())
                assertEquals(listOf("userB-ep"), localStore.getQueue().map { it.uuid })
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `sibling episodes E1 and E2 of same podcast both resolve durationSec via full catalog fallback`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
        val api = FakePocketCastsApi(authStore)
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences()
        val downloads = FakeEpisodeDownloadController()
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

        localStore.replaceQueue(
            listOf(
                makeQueuedEpisode("E1", 0, podcastUuid = "pod-same", podcastTitle = "", durationSec = 0L),
                makeQueuedEpisode("E2", 1, podcastUuid = "pod-same", podcastTitle = "", durationSec = 0L),
            ),
        )

        // /findbyepisode/pod-same/E1 returns ONLY E1; /full/pod-same returns both E1 and E2!
        api.onFetchPodcastMetadata = { podcastUuid, episodeUuid ->
            if (episodeUuid != null) {
                PodcastCacheInfoDto(
                    uuid = podcastUuid,
                    title = "Empire",
                    episodes = listOf(PodcastCacheEpisodeDto(uuid = "E1", duration = 2700.0, url = "https://cdn/E1.mp3")),
                )
            } else {
                PodcastCacheInfoDto(
                    uuid = podcastUuid,
                    title = "Empire",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(uuid = "E1", duration = 2700.0, url = "https://cdn/E1.mp3"),
                        PodcastCacheEpisodeDto(uuid = "E2", duration = 3150.0, url = "https://cdn/E2.mp3"),
                    ),
                )
            }
        }

        val coordinator = SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            networkMonitor = network,
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )

        coordinator.syncNow().getOrThrow()

        val synced = localStore.getQueue()
        assertEquals(2700L, synced[0].durationSec)
        assertEquals(3150L, synced[1].durationSec)
        assertEquals("Empire", synced[0].podcastTitle)
        assertEquals("Empire", synced[1].podcastTitle)
    }

    @Test
    fun `silent sync keeps Synced status without Syncing flash and skips episode fan-out on 304 within TTL`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 500L)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceQueue(listOf(makeQueuedEpisode("E1", 0, podcastUuid = "pod-1")))
            api.onSyncUpNext = { UpNextSyncResult.NotModified }

            var nowMs = 1_000_000L
            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
            )

            // Initial non-silent sync establishes Synced status and lastFullReconcileEpochMs
            coordinator.syncNow(silent = false).getOrThrow()
            assertEquals(1, api.userEpisodesCalls.size)
            assertTrue(coordinator.syncStatusFlow.value is SyncStatus.Synced)

            val observedStatuses = mutableListOf<SyncStatus>()
            backgroundScope.launch(dispatcher) {
                coordinator.syncStatusFlow.collect { observedStatuses.add(it) }
            }
            runCurrent()
            observedStatuses.clear()

            // 60s later: silent background poll gets 304 Not Modified -> skips /user/podcast/episodes & never emits Syncing!
            nowMs += 60_000L
            coordinator.syncNow(silent = true).getOrThrow()
            runCurrent()

            assertEquals(1, api.userEpisodesCalls.size) // Still 1!
            assertTrue(observedStatuses.none { it is SyncStatus.Syncing })
            assertTrue(coordinator.syncStatusFlow.value is SyncStatus.Synced)

            // 5 minutes later: TTL expires -> silent sync refreshes episode states while still avoiding Syncing flash
            nowMs += SyncCoordinator.FULL_RECONCILE_TTL_MS
            coordinator.syncNow(silent = true).getOrThrow()
            runCurrent()

            assertEquals(2, api.userEpisodesCalls.size)
            assertTrue(observedStatuses.none { it is SyncStatus.Syncing })
        }

    @Test
    fun `reconciles diverging local vs remote playedUpTo, removes remotely COMPLETED episodes, prunes orphans, and preserves outbox on error`() =
        runTest {
            val tempDir = Files.createTempDirectory("epod-prune-test").toFile()
            try {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
                val api = FakePocketCastsApi(authStore)
                val localStore = InMemoryPodcastLocalStore()
                val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
                val downloads = FakeEpisodeDownloadController()
                val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                val bridge = RecordingPlaybackBridge()
                val artworkRepo = MonochromeArtworkRepository(
                    artworkDir = tempDir,
                    api = api,
                    ioDispatcher = dispatcher,
                    imageTranscoder = { it },
                )

                // Seed orphan metadata & artwork alongside active queue [oldLocal, newLocal, remoteDone]
                localStore.saveShowNotes(mapOf("orphan-ep" to "<p>Orphan</p>", "oldLocal" to "<p>Keep</p>"))
                localStore.replaceChapters(
                    "orphan-ep",
                    listOf(ChapterEntity("orphan-ep", 0, 0L, 1000L, "Orphan", null, ChapterSource.EMBEDDED_ID3)),
                )
                val orphanArt = artworkRepo.cachedFileFor("orphan-pod").apply { writeBytes(byteArrayOf(5, 5)) }
                val keepArt = artworkRepo.cachedFileFor("pod-1").apply { writeBytes(byteArrayOf(6, 6)) }

                localStore.replaceQueue(
                    listOf(
                        makeQueuedEpisode("oldLocal", 0, podcastUuid = "pod-1", playedUpToMs = 10_000L)
                            .copy(localModifiedAtMs = 0L),
                        makeQueuedEpisode("newLocal", 1, podcastUuid = "pod-1", playedUpToMs = 500_000L)
                            .copy(localModifiedAtMs = 999_999L),
                        makeQueuedEpisode("remoteDone", 2, podcastUuid = "pod-1", playedUpToMs = 20_000L)
                            .copy(localModifiedAtMs = 0L),
                    ),
                )

                api.onSyncUpNext = { UpNextSyncResult.NotModified }
                api.userEpisodesByPodcast["pod-1"] = listOf(
                    // Remote ahead on paused index-0 episode -> adopts 90s and seeks paused player
                    UserPodcastEpisodeDto(uuid = "oldLocal", playedUpTo = 90L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                    // Remote stale on newLocal -> fresher localModifiedAtMs (500s) wins!
                    UserPodcastEpisodeDto(uuid = "newLocal", playedUpTo = 120L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                    // Remote COMPLETED -> removed from queue & local audio file deleted!
                    UserPodcastEpisodeDto(uuid = "remoteDone", playedUpTo = 1800L, playingStatus = EpisodePlayingStatus.COMPLETED.code),
                )

                var clock = 100_000L
                val coordinator = SyncCoordinator(
                    api = api,
                    authStore = authStore,
                    localStore = localStore,
                    appPreferences = prefs,
                    downloadController = downloads,
                    networkMonitor = network,
                    scope = backgroundScope,
                    artworkRepository = artworkRepo,
                    ioDispatcher = dispatcher,
                    clockMs = { clock++ },
                )
                coordinator.playbackBridge = bridge

                coordinator.syncNow().getOrThrow()

                val reconciled = localStore.getQueue()
                assertEquals(listOf("oldLocal", "newLocal"), reconciled.map { it.uuid })
                assertEquals(90_000L, reconciled[0].playedUpToMs)
                assertEquals(500_000L, reconciled[1].playedUpToMs)
                assertEquals(listOf("oldLocal" to 90_000L), bridge.remoteSeeks)
                assertTrue("remoteDone" in downloads.deletedEpisodeUuids)

                // Orphaned chapters, show notes, and artwork were pruned; active pod-1 / oldLocal preserved!
                assertNull(localStore.getShowNotes("orphan-ep"))
                assertEquals("<p>Keep</p>", localStore.getShowNotes("oldLocal"))
                assertTrue(localStore.getChapters("orphan-ep").isEmpty())
                assertFalse(orphanArt.exists())
                assertTrue(keepArt.exists())

                // Now record progress and simulate API 500 error -> outbox preserved and SyncStatus.Error emitted
                api.onUpdateEpisodeProgress = { throw PocketCastsApiException(500, "Server down") }
                coordinator.recordPlaybackProgress("oldLocal", positionMs = 120_000L, flushRemote = false)
                val failedResult = coordinator.syncNow(silent = false)
                assertTrue(failedResult.isFailure)
                assertEquals(1, localStore.getOutboxEntries().size)
                assertTrue(coordinator.syncStatusFlow.value is SyncStatus.Error)

                // Explicit signOut wipes everything cleanly
                coordinator.signOut()
                assertTrue(localStore.getQueue().isEmpty())
                assertTrue(localStore.getOutboxEntries().isEmpty())
                assertFalse(keepArt.exists())
                assertEquals(SyncStatus.Idle, coordinator.syncStatusFlow.value)
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `signIn succeeds even when initial up_next sync fails transiently`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val authStore = InMemoryAuthStore()
        val api = FakePocketCastsApi(authStore).apply {
            onSyncUpNext = { throw PocketCastsApiException(503, "Service Unavailable") }
        }
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences()
        val downloads = FakeEpisodeDownloadController()
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

        val coordinator = SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            networkMonitor = network,
            scope = backgroundScope,
            ioDispatcher = dispatcher,
        )

        val result = coordinator.signIn("listener@example.com", "secret")
        assertTrue(result.isSuccess)
        assertTrue(authStore.isLoggedIn)
        assertEquals("listener@example.com", result.getOrNull()?.email)
        assertTrue(coordinator.syncStatusFlow.value is SyncStatus.Error)
    }

    @Test
    fun `persisted sessionOwnerUserUuid purges orphan User A outbox on cold-start mismatch before User B syncs`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            // Simulate cold launch after Keystore wipe: authStore is empty, but SQLite + AppPreferences still hold User A's state
            val authStore = InMemoryAuthStore(null)
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(
                upNextServerModified = 500L,
                sessionOwnerUserUuid = "user-A",
            )
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceQueue(listOf(makeQueuedEpisode("userA-ep", 0, podcastUuid = "pod-A")))
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = "userA-ep",
                    podcastUuid = "pod-A",
                    positionSec = 600L,
                    durationSec = 1800L,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    clientModifiedMs = 12_000L,
                ),
            )

            api.loginHandler = { email, _ ->
                AuthSession("tok-b", "ref-b", email, "user-B").also(authStore::saveSession)
            }
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 900L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "userB-ep", title = "B Ep", url = "https://cdn/b.mp3", podcast = "pod-B"),
                        ),
                    ),
                )
            }

            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )

            // Sign in as User B BEFORE draining init coroutine -> User A's outbox must still NEVER be flushed!
            val signInRes = coordinator.signIn("b@epod.dev", "secret")
            assertTrue(signInRes.isSuccess)
            drainTasks()

            assertTrue(api.episodeProgressRequests.isEmpty())
            assertTrue(api.upNextRequests.single().upNext.changes.isEmpty())
            assertEquals(listOf("userB-ep"), localStore.getQueue().map { it.uuid })
            assertEquals("user-B", prefs.getSessionOwnerUserUuid())
        }

    @Test
    fun `transient null metadata lookup retries on next sync and pushes enriched head metadata when paused`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode(
                        uuid = "E1",
                        pos = 0,
                        podcastUuid = "pod-retry",
                        podcastTitle = "",
                        enclosureUrl = "",
                        durationSec = 0L,
                    ),
                ),
            )
            api.onSyncUpNext = { UpNextSyncResult.NotModified }

            // Sync 1: transient failure -> fetchPodcastMetadata returns null
            var failMetadata = true
            api.onFetchPodcastMetadata = { podUuid, _ ->
                if (failMetadata) {
                    null
                } else {
                    PodcastCacheInfoDto(
                        uuid = podUuid,
                        title = "Recovered Show",
                        episodes = listOf(
                            PodcastCacheEpisodeDto(
                                uuid = "E1",
                                duration = 1500.0,
                                url = "https://cdn.example.com/E1-recovered.mp3",
                            ),
                        ),
                    )
                }
            }

            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )
            coordinator.playbackBridge = bridge

            coordinator.syncNow().getOrThrow()
            assertEquals("", localStore.getEpisode("E1")?.enclosureUrl)
            assertTrue(bridge.activeChanges.isEmpty())

            // Sync 2: metadata recovers -> E1 is NOT blacklisted and paused player receives enriched E1!
            failMetadata = false
            coordinator.syncNow().getOrThrow()

            val enriched = localStore.getEpisode("E1")!!
            assertEquals("Recovered Show", enriched.podcastTitle)
            assertEquals(1500L, enriched.durationSec)
            assertEquals("https://cdn.example.com/E1-recovered.mp3", enriched.enclosureUrl)
            assertEquals(listOf("E1" to false), bridge.activeChanges)
        }

    @Test
    fun `direct user switch wipes prior user data, active playback pins index 0, offline emits Offline, and 304 respects TTL`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 1_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok-A", "ref-A", "a@epod.dev", "user-A"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(
                upNextServerModified = 100L,
                sessionOwnerUserUuid = "user-A",
            )
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
            )
            coordinator.playbackBridge = bridge

            // 1. Offline sync with pending outbox emits SyncStatus.Offline(pendingCount)
            val epA = makeQueuedEpisode("ep-A", 0, podcastUuid = "pod-A")
            val epB = makeQueuedEpisode("ep-B", 1, podcastUuid = "pod-B")
            localStore.replaceQueue(listOf(epA, epB))
            localStore.recordPlaybackProgressTransaction("ep-A", 45_000L, 1800_000L, nowMs)
            network.setState(isConnected = false, isUnmeteredWifi = false)
            val offlineResult = coordinator.syncNow()
            assertTrue(offlineResult.isSuccess)
            assertEquals(SyncStatus.Offline(1), coordinator.syncStatusFlow.value)

            // 2. Online sync while ep-A is actively playing pins ep-A at index 0 even if server returns [ep-B, ep-A]
            network.setState(isConnected = true, isUnmeteredWifi = true)
            bridge.activelyPlayingUuid = "ep-A"
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 200L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-B", title = "Episode B"),
                            UpNextEpisodeDto(uuid = "ep-A", podcast = "pod-A", title = "Episode A"),
                        ),
                    ),
                )
            }
            api.podcastMetadataByUuid["pod-A"] = PodcastCacheInfoDto(
                uuid = "pod-A",
                title = "Pod A",
                episodes = listOf(PodcastCacheEpisodeDto(uuid = "ep-A", duration = 1800.0, url = "https://cdn.example.com/ep-A.mp3")),
            )
            api.podcastMetadataByUuid["pod-B"] = PodcastCacheInfoDto(
                uuid = "pod-B",
                title = "Pod B",
                episodes = listOf(PodcastCacheEpisodeDto(uuid = "ep-B", duration = 1800.0, url = "https://cdn.example.com/ep-B.mp3")),
            )

            coordinator.syncNow().getOrThrow()
            drainTasks()
            assertEquals(listOf("ep-A", "ep-B"), localStore.getQueue().map { it.uuid })

            // Flush the queued UP_NEXT_PLAY_NOW re-pin so outbox is empty before testing 304 TTL behavior
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 201L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "ep-A", podcast = "pod-A", title = "Episode A"),
                            UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-B", title = "Episode B"),
                        ),
                    ),
                )
            }
            coordinator.syncNow().getOrThrow()
            assertTrue(localStore.getOutboxEntries().isEmpty())

            // 3. 304 NotModified skips episode reconcile when silent within TTL,
            //    does NOT skip when non-silent within TTL, and runs when past TTL
            api.userEpisodesCalls.clear()
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            nowMs += 60_000L // 1 minute < 5 minute FULL_RECONCILE_TTL_MS
            coordinator.syncNow(silent = true).getOrThrow()
            assertTrue("Silent 304 within TTL must skip userEpisodesCalls", api.userEpisodesCalls.isEmpty())

            coordinator.syncNow(silent = false).getOrThrow()
            assertTrue("Non-silent 304 within TTL must NOT skip userEpisodesCalls", api.userEpisodesCalls.isNotEmpty())

            api.userEpisodesCalls.clear()
            nowMs += SyncCoordinator.FULL_RECONCILE_TTL_MS + 1_000L
            coordinator.syncNow(silent = true).getOrThrow()
            assertTrue("304 past TTL must NOT skip episode reconcile", api.userEpisodesCalls.isNotEmpty())

            // 4. Direct User A -> User B switch without explicit signOut wipes User A queue/files/owner
            bridge.activelyPlayingUuid = null
            api.loginHandler = { email, _ ->
                AuthSession("tok-B", "ref-B", email, "user-B").also { authStore.saveSession(it) }
            }
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 300L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "userB-ep", podcast = "pod-B", title = "User B Ep")),
                    ),
                )
            }
            coordinator.signIn("b@epod.dev", "pw").getOrThrow()
            drainTasks()

            assertEquals("user-B", prefs.getSessionOwnerUserUuid())
            assertEquals(listOf("userB-ep"), localStore.getQueue().map { it.uuid })
            assertTrue(downloads.deleteAllCalls >= 1)
        }
}
