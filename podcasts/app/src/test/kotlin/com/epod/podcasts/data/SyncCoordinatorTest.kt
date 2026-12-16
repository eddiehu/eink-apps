package com.epod.podcasts.data

import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApiException
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextChangeDto
import com.epod.podcasts.api.UpNextChangeEpisodeDto
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastDto
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.testutil.FakeEpisodeDownloadController
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryAuthStore
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.RecordingPlaybackBridge
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeFeedEpisode
import com.epod.podcasts.testutil.makeQueuedEpisode
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
                UserPodcastEpisodeDto(uuid = "A", playedUpTo = 330.0, playingStatus = 2, duration = 3600.0),
                UserPodcastEpisodeDto(uuid = "B", playedUpTo = 420.0, playingStatus = 2, duration = 2400.0),
            )

            // Toggle Mudita Offline+ switch OFF -> network reconnects and flushes outbox after debounce!
            network.setState(isConnected = true, isUnmeteredWifi = true)
            runCurrent()
            advanceTimeBy(SyncCoordinator.RECONNECT_SYNC_DEBOUNCE_MS + 1L)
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
                    UserPodcastEpisodeDto(uuid = "D", playedUpTo = 100.0, playingStatus = 2),
                    UserPodcastEpisodeDto(uuid = "A", playedUpTo = 0.0, playingStatus = 1),
                    UserPodcastEpisodeDto(uuid = "B", playedUpTo = 0.0, playingStatus = 1),
                    UserPodcastEpisodeDto(uuid = "C", playedUpTo = 0.0, playingStatus = 1),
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
                assertTrue(downloads.deleteAllCalls >= 1)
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
                    UserPodcastEpisodeDto(uuid = "oldLocal", playedUpTo = 90.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                    // Remote stale on newLocal -> fresher localModifiedAtMs (500s) wins!
                    UserPodcastEpisodeDto(uuid = "newLocal", playedUpTo = 120.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                    // Remote COMPLETED -> removed from queue & local audio file deleted!
                    UserPodcastEpisodeDto(uuid = "remoteDone", playedUpTo = 1800.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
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
            coordinator.recordLocalInteraction(nowMs)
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

    @Test
    fun `feed sync resolves titles lazily, obeys TTL, tolerates transient 500s, and wipes on 401 or logout`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 2_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1")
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
                clockMs = { nowMs },
            )

            api.newReleases = listOf(
                NewReleaseEpisodeDto(
                    uuid = "f-1",
                    podcastUuid = "pod-1",
                    podcastTitle = "Direct Title Show",
                    title = "Newest Release",
                    published = "2026-12-03T12:00:00Z",
                    duration = 1800.0,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
                NewReleaseEpisodeDto(
                    uuid = "f-2",
                    podcast = "pod-2",
                    title = "Archived Completed",
                    published = "2026-12-02T12:00:00Z",
                    duration = 900.0,
                    playedUpTo = 900.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    archived = true,
                ),
                NewReleaseEpisodeDto(
                    uuid = "f-deleted",
                    podcastUuid = "pod-3",
                    title = "Deleted Should Filter",
                    published = "2026-12-04T00:00:00Z",
                    isDeleted = true,
                ),
            )
            api.subscribedPodcasts = listOf(
                UserPodcastDto(uuid = "pod-2", title = "Subscribed Lookup Show"),
            )

            // 1. Cold empty feed populates even on silent 304 Up Next sync and fetches podcast list once
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            coordinator.syncNow(silent = true).getOrThrow()

            val feed = localStore.getFeed()
            assertEquals(listOf("f-1", "f-2"), feed.map { it.uuid })
            assertEquals("Direct Title Show", feed[0].podcastTitle)
            assertEquals("Subscribed Lookup Show", feed[1].podcastTitle)
            assertTrue(feed[1].isArchived)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, feed[1].playingStatus)
            assertEquals(1, api.newReleasesCallCount)
            assertEquals(1, api.subscribedPodcastsCallCount)
            assertTrue(downloads.reconciledQueues.last().isEmpty())

            // 2. Subsequent refreshFeedIfStaleAsync within TTL skips network; past TTL uses cached podcast titles
            nowMs += 60_000L
            coordinator.refreshFeedIfStaleAsync().join()
            assertEquals(1, api.newReleasesCallCount)

            nowMs += SyncCoordinator.FEED_SYNC_TTL_MS + 1_000L
            coordinator.refreshFeedIfStaleAsync().join()
            assertEquals(2, api.newReleasesCallCount)
            assertEquals(1, api.subscribedPodcastsCallCount)

            // 3. Transient 500 on /user/new_releases does NOT fail Up Next sync and preserves cached feed
            api.onFetchNewReleases = { throw PocketCastsApiException(500, "Feed down") }
            val res = coordinator.syncNow(silent = false, forceFeed = true)
            assertTrue(res.isSuccess)
            assertEquals(3, api.newReleasesCallCount)
            assertEquals(listOf("f-1", "f-2"), localStore.getFeed().map { it.uuid })

            // 4. 401 session revocation wipes feed_episodes
            api.onSyncUpNext = {
                authStore.clear()
                throw PocketCastsApiException(401, "Revoked")
            }
            coordinator.syncNow(silent = false)
            drainTasks()
            assertTrue(localStore.getFeed().isEmpty())
        }

    @Test
    fun `playFeedEpisode, playNext, playLast, removeFromUpNext, completed replay, and outbox replay invariants`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 3_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 50L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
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
                clockMs = { nowMs++ },
            )
            coordinator.playbackBridge = bridge

            // Start with [A, B, C] where A is playing
            val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-A")
            val epB = makeQueuedEpisode("B", 1, podcastUuid = "pod-B")
            val epC = makeQueuedEpisode("C", 2, podcastUuid = "pod-C")
            localStore.replaceQueue(listOf(epA, epB, epC))
            bridge.activelyPlayingUuid = "A"

            // 1. playNext(A) is a no-op (never demotes Now Playing); playNext(B) is a no-op (already index 1)
            assertFalse(coordinator.playNext(epA))
            assertFalse(coordinator.playNext(epB))

            // 2. playNext(C) -> [A, C, B] without interrupting A
            assertTrue(coordinator.playNext(epC))
            assertEquals(listOf("A", "C", "B"), localStore.getQueue().map { it.uuid })
            assertTrue(bridge.activeChanges.isEmpty())

            // 3. playLast(A) while A is at index 0 -> flushes A progress, moves A to tail, promotes C with autoPlay=true
            assertTrue(coordinator.playLast(epA))
            assertEquals(listOf("C", "B", "A"), localStore.getQueue().map { it.uuid })
            assertEquals(listOf("A"), bridge.flushedForUuid)
            assertEquals(listOf("C" to true), bridge.activeChanges)

            // 4. playLast(A) again is a no-op (already last)
            assertFalse(coordinator.playLast(epA))

            // 5. removeFromUpNext(B) deletes download files, enqueues UP_NEXT_REMOVE without EPISODE_MARK_PLAYED
            assertTrue(coordinator.removeFromUpNext("B"))
            assertFalse(coordinator.removeFromUpNext("B"))
            assertEquals(listOf("C", "A"), localStore.getQueue().map { it.uuid })
            assertTrue("B" in downloads.deletedEpisodeUuids)
            assertFalse(
                localStore.getOutboxEntries().any {
                    it.episodeUuid == "B" && it.type == OutboxActionType.EPISODE_MARK_PLAYED
                },
            )
            assertTrue(
                localStore.getOutboxEntries().any {
                    it.episodeUuid == "B" && it.type == OutboxActionType.UP_NEXT_REMOVE
                },
            )

            // 6. Remove index 0 (C) stops/advances playback to A with autoPlay = false
            assertTrue(coordinator.removeFromUpNext("C"))
            assertEquals(listOf("A"), localStore.getQueue().map { it.uuid })
            assertEquals("A" to false, bridge.activeChanges.last())
            assertFalse(coordinator.playLast(epA)) // size == 1 -> no-op

            // 7. Replaying COMPLETED Feed episode via Play Now resets playedUpToMs=0, NOT_PLAYED, and survives remote COMPLETED reconcile
            val completedFeed = makeFeedEpisode(
                uuid = "feed-done",
                podcastUuid = "pod-feed",
                durationSec = 1200L,
                playedUpToMs = 1_200_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            localStore.replaceFeed(listOf(completedFeed))
            coordinator.playFeedEpisode(completedFeed)
            assertEquals(listOf("feed-done", "A"), localStore.getQueue().map { it.uuid })
            val queuedReset = localStore.getEpisode("feed-done")!!
            assertEquals(0L, queuedReset.playedUpToMs)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, queuedReset.playingStatus)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, localStore.getFeedEpisode("feed-done")!!.playingStatus)

            // Reconcile online when server still reports feed-done as COMPLETED and /up_next/sync returns stale [A]
            val feedNext = makeFeedEpisode(uuid = "feed-next", podcastUuid = "pod-feed2")
            val feedLast = makeFeedEpisode(uuid = "feed-last", podcastUuid = "pod-feed3")
            localStore.replaceFeed(listOf(completedFeed, feedNext, feedLast))
            assertTrue(coordinator.playFeedEpisodeNext(feedNext))
            assertTrue(coordinator.playFeedEpisodeLast(feedLast))
            assertEquals(listOf("feed-done", "feed-next", "A", "feed-last"), localStore.getQueue().map { it.uuid })

            // Verify online sync sends PLAY_NOW, PLAY_NEXT (2), PLAY_LAST (3) and keeps replayed completed episode!
            val sentUpNextChanges = mutableListOf<UpNextChangeDto>()
            api.onSyncUpNext = { req ->
                sentUpNextChanges.addAll(req.upNext.changes)
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 200L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "feed-done", podcast = "pod-feed"),
                            UpNextEpisodeDto(uuid = "feed-next", podcast = "pod-feed2"),
                            UpNextEpisodeDto(uuid = "A", podcast = "pod-A"),
                            UpNextEpisodeDto(uuid = "feed-last", podcast = "pod-feed3"),
                        ),
                    ),
                )
            }
            api.userEpisodesByPodcast["pod-feed"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "feed-done",
                    duration = 1200.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    playedUpTo = 1200.0,
                ),
            )
            network.setState(isConnected = true, isUnmeteredWifi = true)
            coordinator.syncNow(silent = false).getOrThrow()
            drainTasks()
            assertTrue(sentUpNextChanges.any { it.uuid == "feed-done" && it.action == PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW })
            assertTrue(sentUpNextChanges.any { it.uuid == "feed-next" && it.action == PocketCastsConstants.UP_NEXT_ACTION_PLAY_NEXT })
            assertTrue(sentUpNextChanges.any { it.uuid == "feed-last" && it.action == PocketCastsConstants.UP_NEXT_ACTION_PLAY_LAST })
            assertEquals(listOf("feed-done", "feed-next", "A", "feed-last"), localStore.getQueue().map { it.uuid })
        }

    @Test
    fun `active-head pinning does not revert demoted head during in-flight up_next sync`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 4_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-A")
            val epB = makeQueuedEpisode("B", 1, podcastUuid = "pod-B")
            localStore.replaceQueue(listOf(epA, epB))
            bridge.activelyPlayingUuid = "A"

            val syncGate = CompletableDeferred<Unit>()
            api.onSyncUpNext = {
                syncGate.await()
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 20L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "B", podcast = "pod-B"),
                            UpNextEpisodeDto(uuid = "A", podcast = "pod-A"),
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
                clockMs = { nowMs++ },
            )
            coordinator.playbackBridge = bridge

            // Start in-flight sync while A is playing, then demote A -> [B, A] and simulate bridge still briefly reporting A playing
            val syncJob = launch { coordinator.syncNow() }
            runCurrent()
            localStore.replaceQueue(listOf(epB.copy(queuePosition = 0), epA.copy(queuePosition = 1)))
            syncGate.complete(Unit)
            syncJob.join()

            // A must NOT be yanked back to index 0 since localStore head is already B
            assertEquals(listOf("B", "A"), localStore.getQueue().map { it.uuid })
        }

    @Test
    fun `playFeedEpisodeNext and playFeedEpisodeLast on COMPLETED episodes survive immediate lagging syncNow`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 5_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1")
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
                clockMs = { nowMs++ },
            )
            coordinator.playbackBridge = bridge

            val epHead = makeQueuedEpisode("ep-head", 0, podcastUuid = "pod-head")
            val completedNext = makeFeedEpisode(
                uuid = "feed-done-next",
                podcastUuid = "pod-fn",
                durationSec = 1200L,
                playedUpToMs = 1_200_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            val completedLast = makeFeedEpisode(
                uuid = "feed-done-last",
                podcastUuid = "pod-fl",
                durationSec = 900L,
                playedUpToMs = 900_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            localStore.replaceQueue(listOf(epHead))
            localStore.replaceFeed(listOf(completedNext, completedLast))

            // Backend still lags and reports both episodes as COMPLETED on /user/podcast/episodes and /user/new_releases
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 20L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "ep-head", podcast = "pod-head"),
                            UpNextEpisodeDto(uuid = "feed-done-next", podcast = "pod-fn"),
                            UpNextEpisodeDto(uuid = "feed-done-last", podcast = "pod-fl"),
                        ),
                    ),
                )
            }
            api.userEpisodesByPodcast["pod-fn"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "feed-done-next",
                    duration = 1200.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    playedUpTo = 1200.0,
                ),
            )
            api.userEpisodesByPodcast["pod-fl"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "feed-done-last",
                    duration = 900.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    playedUpTo = 900.0,
                ),
            )
            api.newReleases = listOf(
                NewReleaseEpisodeDto(
                    uuid = "feed-done-next",
                    podcastUuid = "pod-fn",
                    podcastTitle = "Pod FN",
                    published = "2026-12-04T10:00:00Z",
                    duration = 1200.0,
                    playedUpTo = 1200.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                ),
                NewReleaseEpisodeDto(
                    uuid = "feed-done-last",
                    podcastUuid = "pod-fl",
                    podcastTitle = "Pod FL",
                    published = "2026-12-03T10:00:00Z",
                    duration = 900.0,
                    playedUpTo = 900.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                ),
            )

            assertTrue(coordinator.playFeedEpisodeNext(completedNext))
            assertTrue(coordinator.playFeedEpisodeLast(completedLast))
            drainTasks()

            // Neither episode is evicted from queued_episodes nor reverted to COMPLETED in feed_episodes
            assertEquals(
                listOf("ep-head", "feed-done-next", "feed-done-last"),
                localStore.getQueue().map { it.uuid },
            )
            assertEquals(
                EpisodePlayingStatus.NOT_PLAYED.code,
                localStore.getEpisode("feed-done-next")!!.playingStatus,
            )
            assertEquals(
                EpisodePlayingStatus.NOT_PLAYED.code,
                localStore.getEpisode("feed-done-last")!!.playingStatus,
            )
            assertEquals(
                EpisodePlayingStatus.NOT_PLAYED.code,
                localStore.getFeedEpisode("feed-done-next")!!.playingStatus,
            )
            assertEquals(
                EpisodePlayingStatus.NOT_PLAYED.code,
                localStore.getFeedEpisode("feed-done-last")!!.playingStatus,
            )
            assertEquals(0L, localStore.getFeedEpisode("feed-done-next")!!.playedUpToMs)
            assertEquals(0L, localStore.getFeedEpisode("feed-done-last")!!.playedUpToMs)
        }

    @Test
    fun `playNext and playLast on QueuedEpisodeEntity do not resurrect an episode absent from queue`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))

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

            val epHead = makeQueuedEpisode("ep-head", 0, podcastUuid = "pod-head")
            val epRemoved = makeQueuedEpisode("ep-removed", 1, podcastUuid = "pod-removed")
            localStore.replaceQueue(listOf(epHead))

            assertFalse(coordinator.playNext(epRemoved))
            assertFalse(coordinator.playLast(epRemoved))
            assertEquals(listOf("ep-head"), localStore.getQueue().map { it.uuid })
            assertTrue(localStore.getOutboxEntries().isEmpty())
        }

    @Test
    fun `concurrent queue mutations racing with signOut or account switch never resurrect data or start playback`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok-a", "ref-a", "a@epod.dev", "user-A"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "user-A")
            var deleteFilesGate: CompletableDeferred<Unit>? = null
            val downloads = object : EpisodeDownloadController {
                private val delegate = FakeEpisodeDownloadController()
                override val storageStatsFlow = delegate.storageStatsFlow
                val reconciledQueues get() = delegate.reconciledQueues
                override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) {
                    delegate.reconcileWithQueue(queue)
                }
                override suspend fun deleteEpisodeFiles(episodeUuid: String) {
                    deleteFilesGate?.await()
                    delegate.deleteEpisodeFiles(episodeUuid)
                }
                override suspend fun deleteAllDownloads() {
                    delegate.deleteAllDownloads()
                }
                override fun getLocalAudioFileIfReady(episodeUuid: String) =
                    delegate.getLocalAudioFileIfReady(episodeUuid)
                override fun refreshStorageStats() = delegate.refreshStorageStats()
            }
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            var flushGate: CompletableDeferred<Unit>? = null
            val activeChanges = mutableListOf<Pair<String?, Boolean>>()
            val bridge = object : PlaybackSyncBridge {
                override fun isActivelyPlaying(episodeUuid: String): Boolean = false
                override suspend fun flushActiveEpisodeProgress(onlyIfLoadedUuid: String?) {
                    flushGate?.await()
                }
                override suspend fun onActiveEpisodeChanged(
                    episode: QueuedEpisodeEntity?,
                    autoPlay: Boolean,
                    flushOutgoing: Boolean,
                    initialSeekPositionMs: Long?,
                ) {
                    activeChanges.add(episode?.uuid to autoPlay)
                }
                override suspend fun onRemotePositionUpdated(
                    episodeUuid: String,
                    positionMs: Long,
                    forceWhilePlaying: Boolean,
                ) {}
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

            // 1. Pre-lock flush suspension racing with signOut()
            val epA = makeQueuedEpisode("ep-A", 0, podcastUuid = "pod-A")
            val feedA = makeFeedEpisode("feed-A", podcastUuid = "pod-A")
            localStore.replaceQueue(listOf(epA))
            localStore.replaceFeed(listOf(feedA))

            val gate1 = CompletableDeferred<Unit>()
            flushGate = gate1
            val playFeedJob = launch(dispatcher) { coordinator.playFeedEpisode(feedA) }
            val removeJob = launch(dispatcher) { coordinator.removeFromUpNext("ep-A") }
            runCurrent()

            coordinator.signOut()
            gate1.complete(Unit)
            playFeedJob.join()
            removeJob.join()
            drainTasks()

            assertTrue(localStore.getQueue().isEmpty())
            assertTrue(localStore.getFeed().isEmpty())
            assertTrue(localStore.getOutboxEntries().isEmpty())
            assertTrue(activeChanges.none { it.first != null })
            assertTrue(downloads.reconciledQueues.isEmpty())
            assertNull(coordinator.markPlayedAndAdvance("ep-A", autoPlayNext = true))
            assertTrue(localStore.getOutboxEntries().isEmpty())

            // 2. Pre-lock flush suspension racing with signIn() User A -> User B switch
            authStore.saveSession(AuthSession("tok-a", "ref-a", "a@epod.dev", "user-A"))
            prefs.setSessionOwnerUserUuid("user-A")
            localStore.replaceQueue(listOf(epA))
            localStore.replaceFeed(listOf(feedA))
            drainTasks()
            activeChanges.clear()

            api.loginHandler = { email, _ ->
                AuthSession("tok-b", "ref-b", email, "user-B").also(authStore::saveSession)
            }
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 200L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-B", title = "Ep B")),
                    ),
                )
            }

            val gate2 = CompletableDeferred<Unit>()
            flushGate = gate2
            val playFeedSwitchJob = launch(dispatcher) { coordinator.playFeedEpisode(feedA) }
            val removeSwitchJob = launch(dispatcher) { coordinator.removeFromUpNext("ep-A") }
            runCurrent()

            coordinator.signIn("b@epod.dev", "pw").getOrThrow()
            gate2.complete(Unit)
            playFeedSwitchJob.join()
            removeSwitchJob.join()
            drainTasks()

            assertEquals(listOf("ep-B"), localStore.getQueue().map { it.uuid })
            assertTrue(localStore.getOutboxEntries().isEmpty())
            assertTrue(activeChanges.none { it.first == "feed-A" })

            // 3. Post-lock markPlayedAndAdvance racing with signOut() before onActiveEpisodeChanged/triggerSyncAsync
            flushGate = null
            activeChanges.clear()
            api.upNextRequests.clear()
            val epB0 = makeQueuedEpisode("ep-B0", 0, podcastUuid = "pod-B")
            val epB1 = makeQueuedEpisode("ep-B1", 1, podcastUuid = "pod-B")
            localStore.replaceQueue(listOf(epB0, epB1))

            val gate3 = CompletableDeferred<Unit>()
            deleteFilesGate = gate3
            var markReturn: QueuedEpisodeEntity? = epB1
            val markJob = launch(dispatcher) {
                markReturn = coordinator.markPlayedAndAdvance("ep-B0", autoPlayNext = true)
            }
            runCurrent()

            coordinator.signOut()
            deleteFilesGate = null
            gate3.complete(Unit)
            markJob.join()
            drainTasks()

            assertNull(markReturn)
            assertTrue(localStore.getQueue().isEmpty())
            assertTrue(localStore.getOutboxEntries().isEmpty())
            assertTrue(activeChanges.none { it.first == "ep-B1" })
            assertEquals(null to false, activeChanges.last())
            assertTrue(api.upNextRequests.isEmpty())

            // 4. Post-lock markPlayedAndAdvance / removeFromUpNext racing with signOut() + signIn(User C) does not prune User C's downloads or metadata
            authStore.saveSession(AuthSession("tok-b2", "ref-b2", "b@epod.dev", "user-B"))
            prefs.setSessionOwnerUserUuid("user-B")
            localStore.replaceQueue(listOf(epB0, epB1))
            drainTasks()
            downloads.reconciledQueues.clear()
            api.upNextRequests.clear()

            val gate4 = CompletableDeferred<Unit>()
            deleteFilesGate = gate4
            val removeCJob = launch(dispatcher) {
                coordinator.removeFromUpNext("ep-B1")
            }
            val markCJob = launch(dispatcher) {
                coordinator.markPlayedAndAdvance("ep-B0", autoPlayNext = true)
            }
            runCurrent()

            api.loginHandler = { email, _ ->
                AuthSession("tok-c", "ref-c", email, "user-C").also(authStore::saveSession)
            }
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 300L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "ep-C", podcast = "pod-C", title = "Ep C")),
                    ),
                )
            }
            deleteFilesGate = null
            coordinator.signOut()
            coordinator.signIn("c@epod.dev", "pw").getOrThrow()
            localStore.saveShowNotes(mapOf("ep-C" to "<p>C notes</p>"), fetchedAtMs = 1L)
            downloads.reconciledQueues.clear()
            activeChanges.clear()
            api.upNextRequests.clear()

            gate4.complete(Unit)
            removeCJob.join()
            markCJob.join()
            drainTasks()

            assertEquals(listOf("ep-C"), localStore.getQueue().map { it.uuid })
            assertEquals("<p>C notes</p>", localStore.getShowNotes("ep-C"))
            assertTrue(downloads.reconciledQueues.isEmpty())
            assertTrue(activeChanges.isEmpty())
            assertTrue(api.upNextRequests.isEmpty())
        }

    @Test
    fun `markPlayedAndAdvance and removeFromUpNext preserve local feed status and progress across lagging new_releases`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 6_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1")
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

            val epDone = makeQueuedEpisode("ep-done", 0, podcastUuid = "pod-1", durationSec = 1800L)
            val epRem = makeQueuedEpisode("ep-rem", 1, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 300_000L)
            val epKeep = makeQueuedEpisode("ep-keep", 2, podcastUuid = "pod-1", durationSec = 1200L)
            localStore.replaceQueue(listOf(epDone, epRem, epKeep))
            localStore.replaceFeed(
                listOf(
                    makeFeedEpisode("ep-done", podcastUuid = "pod-1", durationSec = 1800L),
                    makeFeedEpisode("ep-rem", podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 300_000L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                    makeFeedEpisode("ep-keep", podcastUuid = "pod-1", durationSec = 1200L),
                ),
            )
            localStore.recordPlaybackProgressTransaction("ep-rem", 300_000L, 1_800_000L, nowMs)

            // Server /user/new_releases lags and still returns NOT_PLAYED / 0.0 for both
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.newReleases = listOf(
                NewReleaseEpisodeDto(
                    uuid = "ep-done",
                    podcastUuid = "pod-1",
                    podcastTitle = "History Pod",
                    published = "2026-12-04T10:00:00Z",
                    duration = 1800.0,
                    playedUpTo = 0.0,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
                NewReleaseEpisodeDto(
                    uuid = "ep-rem",
                    podcastUuid = "pod-1",
                    podcastTitle = "History Pod",
                    published = "2026-12-03T10:00:00Z",
                    duration = 1800.0,
                    playedUpTo = 0.0,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
                NewReleaseEpisodeDto(
                    uuid = "ep-keep",
                    podcastUuid = "pod-1",
                    podcastTitle = "History Pod",
                    published = "2026-12-02T10:00:00Z",
                    duration = 1200.0,
                    playedUpTo = 0.0,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
            )

            coordinator.markPlayedAndAdvance("ep-done", autoPlayNext = false)
            assertTrue(coordinator.removeFromUpNext("ep-rem"))
            drainTasks()

            assertEquals(EpisodePlayingStatus.COMPLETED.code, localStore.getFeedEpisode("ep-done")!!.playingStatus)
            assertEquals(1_800_000L, localStore.getFeedEpisode("ep-done")!!.playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, localStore.getFeedEpisode("ep-rem")!!.playingStatus)
            assertEquals(300_000L, localStore.getFeedEpisode("ep-rem")!!.playedUpToMs)

            // Subsequent forced PTR within REPLAY_RECONCILE_GRACE_MS (now with empty outbox) still preserves COMPLETED
            nowMs += 30_000L
            coordinator.syncNow(silent = false, forceFeed = true).getOrThrow()
            assertEquals(EpisodePlayingStatus.COMPLETED.code, localStore.getFeedEpisode("ep-done")!!.playingStatus)
            assertEquals(1_800_000L, localStore.getFeedEpisode("ep-done")!!.playedUpToMs)
        }

    @Test
    fun `feed TTL skips empty feed polls and queue mutations, avoids getFeed reads, and forceFeed bypasses TTL`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 7_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val backingStore = InMemoryPodcastLocalStore()
            var getFeedCalls = 0
            val countingStore = object : PodcastLocalStore by backingStore {
                override suspend fun getFeed(): List<FeedEpisodeEntity> {
                    getFeedCalls++
                    return backingStore.getFeed()
                }
            }
            val prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = countingStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
            )
            coordinator.playbackBridge = bridge

            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.newReleases = emptyList()

            // Cold empty [] feed fetches once and sets lastFeedSyncEpochMs
            coordinator.syncNow(silent = true).getOrThrow()
            assertEquals(1, api.newReleasesCallCount)

            val feedSyncingEmissions = mutableListOf<Boolean>()
            backgroundScope.launch(dispatcher) {
                coordinator.isFeedSyncingFlow.collect { feedSyncingEmissions.add(it) }
            }
            runCurrent()
            feedSyncingEmissions.clear()
            getFeedCalls = 0

            // 60s & 120s silent/non-forced polls on empty [] feed obey 5m TTL and avoid getFeed() reads
            nowMs += 60_000L
            coordinator.syncNow(silent = true).getOrThrow()
            coordinator.refreshFeedIfStaleAsync().join()
            coordinator.syncNow(silent = false, forceFeed = false).getOrThrow()
            nowMs += 60_000L
            coordinator.syncNow(silent = true).getOrThrow()
            runCurrent()

            assertEquals(1, api.newReleasesCallCount)
            assertEquals(0, getFeedCalls)
            assertTrue(feedSyncingEmissions.none { it })

            // Queue mutations within TTL trigger syncNow(silent=false, forceFeed=false) and skip /user/new_releases
            val ep1 = makeQueuedEpisode("ep-1", 0)
            val ep2 = makeQueuedEpisode("ep-2", 1)
            val feed3 = makeFeedEpisode("feed-3")
            backingStore.replaceQueue(listOf(ep1, ep2))
            backingStore.replaceFeed(listOf(feed3))

            coordinator.playFeedEpisode(feed3)
            assertTrue(coordinator.playNext(ep2))
            assertTrue(coordinator.removeFromUpNext("ep-2"))
            coordinator.markPlayedAndAdvance("feed-3", autoPlayNext = false)
            drainTasks()

            assertEquals(1, api.newReleasesCallCount)

            // PTR (forceFeed = true) within TTL DOES fetch /user/new_releases
            val getFeedCallsBeforePtr = getFeedCalls
            coordinator.syncNow(silent = false, forceFeed = true).getOrThrow()
            assertEquals(2, api.newReleasesCallCount)
            assertTrue(getFeedCalls > getFeedCallsBeforePtr)

            // Past TTL: refreshFeedIfStaleAsync fetches again
            val getFeedCallsBeforeTtl = getFeedCalls
            nowMs += SyncCoordinator.FEED_SYNC_TTL_MS
            coordinator.refreshFeedIfStaleAsync().join()
            assertEquals(3, api.newReleasesCallCount)
            assertEquals(getFeedCallsBeforeTtl + 1, getFeedCalls)
        }

    @Test
    fun `markPlayedAndAdvance and remote COMPLETED reconcile update feed, paused index-0 playLast sets autoPlay false, and refreshFeedIfStaleAsync honors pending outbox`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 8_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1")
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

            val epA = makeQueuedEpisode("ep-a", 0, podcastUuid = "pod-1", durationSec = 1800L)
            val epB = makeQueuedEpisode("ep-b", 1, podcastUuid = "pod-1", durationSec = 1200L)
            localStore.replaceQueue(listOf(epA, epB))
            localStore.replaceFeed(
                listOf(
                    makeFeedEpisode("ep-a", podcastUuid = "pod-1", durationSec = 1800L),
                    makeFeedEpisode("ep-b", podcastUuid = "pod-1", durationSec = 1200L),
                ),
            )
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.newReleases = listOf(
                NewReleaseEpisodeDto(
                    uuid = "ep-a",
                    podcastUuid = "pod-1",
                    podcastTitle = "History Pod",
                    published = "2026-12-04T10:00:00Z",
                    duration = 1800.0,
                    playedUpTo = 0.0,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
                NewReleaseEpisodeDto(
                    uuid = "ep-b",
                    podcastUuid = "pod-1",
                    podcastTitle = "History Pod",
                    published = "2026-12-03T10:00:00Z",
                    duration = 1200.0,
                    playedUpTo = 0.0,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
            )

            // 1. Paused index-0 playLast emits autoPlay = false
            bridge.activelyPlayingUuid = null
            assertTrue(coordinator.playLast(epA))
            assertEquals(listOf("ep-b", "ep-a"), localStore.getQueue().map { it.uuid })
            assertEquals("ep-b" to false, bridge.activeChanges.last())

            // 2. markPlayedAndAdvance updates feed_episodes immediately to COMPLETED
            coordinator.markPlayedAndAdvance("ep-b", autoPlayNext = false)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, localStore.getFeedEpisode("ep-b")!!.playingStatus)
            assertEquals(1_200_000L, localStore.getFeedEpisode("ep-b")!!.playedUpToMs)

            // 3. Remote COMPLETED reconciliation updates feed_episodes to COMPLETED
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "ep-a",
                    playedUpTo = 1800.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    duration = 1800.0,
                ),
            )
            coordinator.syncNow(silent = false).getOrThrow()
            drainTasks()
            assertTrue(localStore.getQueue().isEmpty())
            assertEquals(EpisodePlayingStatus.COMPLETED.code, localStore.getFeedEpisode("ep-a")!!.playingStatus)
            assertEquals(1_800_000L, localStore.getFeedEpisode("ep-a")!!.playedUpToMs)

            // 4. refreshFeedIfStaleAsync honors pending EPISODE_MARK_PLAYED & EPISODE_PROGRESS outbox entries
            nowMs += SyncCoordinator.FEED_SYNC_TTL_MS + 1_000L
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_MARK_PLAYED,
                    episodeUuid = "ep-done-pending",
                    podcastUuid = "pod-1",
                    positionSec = 1500L,
                    durationSec = 1500L,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    clientModifiedMs = nowMs,
                ),
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = "ep-prog-pending",
                    podcastUuid = "pod-1",
                    positionSec = 420L,
                    durationSec = 1000L,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    clientModifiedMs = nowMs,
                ),
            )
            api.newReleases = listOf(
                NewReleaseEpisodeDto(
                    uuid = "ep-done-pending",
                    podcastUuid = "pod-1",
                    podcastTitle = "History Pod",
                    published = "2026-12-04T12:00:00Z",
                    duration = 0.0,
                    playedUpTo = 0.0,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
                NewReleaseEpisodeDto(
                    uuid = "ep-prog-pending",
                    podcastUuid = "pod-1",
                    podcastTitle = "History Pod",
                    published = "2026-12-04T11:00:00Z",
                    duration = 0.0,
                    playedUpTo = 0.0,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
            )

            coordinator.refreshFeedIfStaleAsync().join()

            val doneFeed = localStore.getFeedEpisode("ep-done-pending")!!
            assertEquals(EpisodePlayingStatus.COMPLETED.code, doneFeed.playingStatus)
            assertEquals(1_500_000L, doneFeed.playedUpToMs)
            assertEquals(1500L, doneFeed.durationSec)

            val progFeed = localStore.getFeedEpisode("ep-prog-pending")!!
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, progFeed.playingStatus)
            assertEquals(420_000L, progFeed.playedUpToMs)
            assertEquals(1000L, progFeed.durationSec)
        }

    @Test
    fun `syncNow prefetches missing artwork for queued episodes, skips cached ones, and preserves non-blank podcastUuid`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val artworkDir = Files.createTempDirectory("sync-art-prefetch").toFile()
            try {
                val artworkRepo = MonochromeArtworkRepository(
                    artworkDir = artworkDir,
                    api = api,
                    ioDispatcher = dispatcher,
                    imageTranscoder = { it },
                )

                // Seed cached artwork for pod-cached; pod-uncached-1 and pod-uncached-2 are missing
                artworkRepo.cachedFileFor("pod-cached").writeBytes(byteArrayOf(1, 2, 3))
                localStore.replaceQueue(
                    listOf(
                        makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-cached"),
                        makeQueuedEpisode("ep-2", 1, podcastUuid = "pod-uncached-1"),
                        makeQueuedEpisode("ep-3", 2, podcastUuid = "pod-uncached-2"),
                    ),
                )
                // Remote /up_next/sync returns blank podcast "" for ep-1; must preserve existing "pod-cached"
                api.onSyncUpNext = {
                    UpNextSyncResult.Success(
                        UpNextSyncResponse(
                            serverModified = 100L,
                            episodes = listOf(
                                UpNextEpisodeDto(uuid = "ep-1", title = "Ep 1", url = "https://cdn/1.mp3", podcast = "  "),
                                UpNextEpisodeDto(uuid = "ep-2", title = "Ep 2", url = "https://cdn/2.mp3", podcast = "pod-uncached-1"),
                                UpNextEpisodeDto(uuid = "ep-3", title = "Ep 3", url = "https://cdn/3.mp3", podcast = "pod-uncached-2"),
                            ),
                        ),
                    )
                }
                val fetchedUrls = mutableListOf<String>()
                api.onFetchRawBytes = { url ->
                    fetchedUrls.add(url)
                    byteArrayOf(9, 8, 7)
                }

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

                // 1. Offline: syncNow is a no-op and fetches zero artwork
                network.setState(isConnected = false)
                coordinator.syncNow(silent = false).getOrThrow()
                drainTasks()
                assertTrue(fetchedUrls.isEmpty())

                // 2. Online: syncNow preserves "pod-cached" and prefetches only missing pods
                network.setState(isConnected = true)
                coordinator.syncNow(silent = false).getOrThrow()
                drainTasks()

                assertEquals("pod-cached", localStore.getEpisode("ep-1")?.podcastUuid)
                assertTrue(artworkRepo.hasCachedArtworkForCurrentMode("pod-uncached-1"))
                assertTrue(artworkRepo.hasCachedArtworkForCurrentMode("pod-uncached-2"))
                assertTrue(fetchedUrls.none { "pod-cached" in it })
                assertEquals(2, fetchedUrls.size)

                // 3. Subsequent TTL-skipped sync does not re-fetch already-cached artwork
                val callsAfterFirst = fetchedUrls.size
                coordinator.syncNow(silent = true).getOrThrow()
                drainTasks()
                assertEquals(callsAfterFirst, fetchedUrls.size)

                // 4. signOut() cancels active gated artworkPrefetchJob and prevents post-wipe resurrection
                localStore.replaceQueue(
                    listOf(
                        makeQueuedEpisode("ep-cancel-1", 0, podcastUuid = "pod-cancel-1"),
                        makeQueuedEpisode("ep-cancel-2", 1, podcastUuid = "pod-cancel-2"),
                    ),
                )
                val firstPrefetchStarted = CompletableDeferred<Unit>()
                val unblockPrefetch = CompletableDeferred<Unit>()
                api.onSyncUpNext = { UpNextSyncResult.NotModified }
                api.onFetchRawBytes = { _ ->
                    firstPrefetchStarted.complete(Unit)
                    unblockPrefetch.await()
                    byteArrayOf(4, 5, 6)
                }

                coordinator.syncNow(silent = false, forceFeed = true).getOrThrow()
                runCurrent()
                firstPrefetchStarted.await()

                coordinator.signOut()
                unblockPrefetch.complete(Unit)
                drainTasks()

                assertFalse(artworkRepo.hasCachedArtworkForCurrentMode("pod-cancel-1"))
                assertFalse(artworkRepo.hasCachedArtworkForCurrentMode("pod-cancel-2"))
            } finally {
                artworkDir.deleteRecursively()
            }
        }

    @Test
    fun `remote COMPLETED stops actively playing episode, removes it from Up Next, deletes audio, and switches to next head paused`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 1_700_000_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(
                upNextServerModified = 1_699_999_000_000L,
                lastLocalInteractionEpochMs = 1_699_999_500_000L,
                sessionOwnerUserUuid = "u1",
            )
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-A", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 600_000L),
                    makeQueuedEpisode("ep-B", 1, podcastUuid = "pod-1", durationSec = 1200L, playedUpToMs = 0L),
                ),
            )
            bridge.activelyPlayingUuid = "ep-A"

            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "ep-A",
                    playedUpTo = 1800.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    duration = 1800.0,
                ),
                UserPodcastEpisodeDto(
                    uuid = "ep-B",
                    playedUpTo = 45.5,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    duration = 1200.0,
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
                clockMs = { nowMs++ },
            )
            coordinator.playbackBridge = bridge

            coordinator.syncNow(silent = true, forceEpisodeReconcile = true).getOrThrow()
            drainTasks()

            assertEquals(listOf("ep-B"), localStore.getQueue().map { it.uuid })
            assertEquals(45_500L, localStore.getEpisode("ep-B")?.playedUpToMs)
            assertTrue("ep-A" in downloads.deletedEpisodeUuids)
            assertEquals(listOf("ep-B" to false), bridge.activeChanges)
            assertNull(bridge.activelyPlayingUuid)
        }

    @Test
    fun `remote Up Next with serverModified newer than lastLocalInteractionEpochMs overrides active playback while older serverModified pins active episode`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 1_700_000_100_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(
                upNextServerModified = 1_700_000_000_000L,
                lastLocalInteractionEpochMs = 1_700_000_050_000L,
                sessionOwnerUserUuid = "u1",
            )
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-A", 0, podcastUuid = "pod-1"),
                    makeQueuedEpisode("ep-B", 1, podcastUuid = "pod-1"),
                ),
            )
            bridge.activelyPlayingUuid = "ep-A"

            // 1. Remote serverModified (10-digit epoch seconds -> 1_700_000_090_000 ms) > lastLocalInteractionEpochMs
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 1_700_000_090L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-1"),
                            UpNextEpisodeDto(uuid = "ep-A", podcast = "pod-1"),
                        ),
                    ),
                )
            }
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-B", playedUpTo = 10.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-A", playedUpTo = 30.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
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
                clockMs = { nowMs++ },
            )
            coordinator.playbackBridge = bridge

            coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()

            // Must NOT re-pin ep-A or enqueue UP_NEXT_PLAY_NOW; must stop ep-A and switch to ep-B paused
            assertEquals(listOf("ep-B", "ep-A"), localStore.getQueue().map { it.uuid })
            assertTrue(localStore.getOutboxEntries().none { it.type == OutboxActionType.UP_NEXT_PLAY_NOW })
            assertEquals(listOf("ep-B" to false), bridge.activeChanges)
            assertNull(bridge.activelyPlayingUuid)

            // 2. Regression: when serverModified <= lastLocalInteractionEpochMs, active playback STILL pins head!
            bridge.activeChanges.clear()
            bridge.activelyPlayingUuid = "ep-B"
            prefs.lastLocalInteractionEpochMs = 1_700_000_200_000L
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 1_700_000_150_000L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "ep-A", podcast = "pod-1"),
                            UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-1"),
                        ),
                    ),
                )
            }

            coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()

            assertEquals(listOf("ep-B", "ep-A"), localStore.getQueue().map { it.uuid })
            assertTrue(
                "Expected UP_NEXT_PLAY_NOW outbox entry to pin active ep-B",
                localStore.getOutboxEntries().any { it.type == OutboxActionType.UP_NEXT_PLAY_NOW && it.episodeUuid == "ep-B" },
            )
            assertTrue(bridge.activeChanges.isEmpty())
            assertEquals("ep-B", bridge.activelyPlayingUuid)
        }

    @Test
    fun `stale offline EPISODE_PROGRESS is dropped instead of clobbering remote COMPLETED while fresh explicit replay still flushes`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 2_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val bridge = RecordingPlaybackBridge()

            val epStale = makeQueuedEpisode("ep-stale", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 300_000L)
            val epReplay = makeFeedEpisode(
                uuid = "ep-replay",
                podcastUuid = "pod-2",
                durationSec = 1200L,
                playedUpToMs = 1_200_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            localStore.replaceQueue(listOf(epStale))
            localStore.replaceFeed(listOf(epReplay))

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

            // Record offline progress on ep-stale at t = 2_000_000
            coordinator.recordPlaybackProgress("ep-stale", positionMs = 320_000L, durationMs = 1_800_000L, flushRemote = false)
            drainTasks()
            assertEquals(1, localStore.getOutboxEntries().size)

            // Advance clock by 10s (>= STALE_OUTBOX_CHECK_AGE_MS), then user explicitly replays ep-replay
            nowMs += 10_000L
            coordinator.playFeedEpisode(epReplay)
            drainTasks()

            // Remote says BOTH ep-stale and ep-replay are COMPLETED
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "ep-stale",
                    duration = 1800.0,
                    playedUpTo = 1800.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                ),
            )
            api.userEpisodesByPodcast["pod-2"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "ep-replay",
                    duration = 1200.0,
                    playedUpTo = 1200.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                ),
            )

            // Reconnect and sync (after reconnect debounce)
            network.setState(isConnected = true, isUnmeteredWifi = true)
            runCurrent()
            advanceTimeBy(SyncCoordinator.RECONNECT_SYNC_DEBOUNCE_MS + 1L)
            drainTasks()

            // Stale ep-stale progress was DROPPED (never POSTed) and ep-stale removed; fresh ep-replay progress FLUSHED and survived!
            assertTrue(api.episodeProgressRequests.none { it.uuid == "ep-stale" })
            assertTrue(
                api.episodeProgressRequests.any {
                    it.uuid == "ep-replay" && it.status == EpisodePlayingStatus.NOT_PLAYED.code
                },
            )
            assertEquals(listOf("ep-replay"), localStore.getQueue().map { it.uuid })
            // pod-1 was prefetched during flushEpisodeOutbox and reused by enrichAndReconcileEpisodes (no duplicate fetch)
            assertEquals(1, api.userEpisodesCalls.count { it == "pod-1" })
        }

    @Test
    fun `onPlaybackResumeRequested reconciles stale resume by force-seeking active player, stopping if completed, and cancelling on explicit seek`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 3_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 60_000L),
                    makeQueuedEpisode("ep-2", 1, podcastUuid = "pod-1", durationSec = 1200L, playedUpToMs = 0L),
                ),
            )
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 60.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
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
                clockMs = { nowMs },
            )
            coordinator.playbackBridge = bridge

            // Initial sync sets lastFullReconcileEpochMs = 3_000_000L
            coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()
            bridge.remoteSeeks.clear()
            bridge.remoteSeeksWithForce.clear()

            // 1. Stale resume (>= 10s later): remote advanced to 420.5s -> force-seeks actively playing ep-1!
            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 1_000L
            bridge.activelyPlayingUuid = "ep-1"
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 420.5, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()

            assertEquals(420_500L, localStore.getEpisode("ep-1")?.playedUpToMs)
            assertEquals(listOf(Triple("ep-1", 420_500L, true)), bridge.remoteSeeksWithForce)
            // Survived and still actively playing -> lastLocalInteractionEpochMs advanced
            assertEquals(nowMs, prefs.lastLocalInteractionEpochMs)

            // 2. Explicit user seek while stale resume sync is in flight cancels resume-reconcile
            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 1_000L
            val fetchGate = CompletableDeferred<List<UserPodcastEpisodeDto>>()
            api.onFetchUserPodcastEpisodes = { fetchGate.await() }
            bridge.remoteSeeksWithForce.clear()

            coordinator.onPlaybackResumeRequested("ep-1")
            runCurrent()
            // User explicitly seeks -> recordLocalInteraction() clears awaitingResumeReconcileForUuid
            coordinator.recordLocalInteraction(nowMs)
            fetchGate.complete(
                listOf(
                    UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                    UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                ),
            )
            drainTasks()

            assertTrue(
                "Expected explicit user seek to cancel force-seek on active playback",
                bridge.remoteSeeksWithForce.isEmpty(),
            )

            // 3. Stale resume when episode was remotely COMPLETED -> stops active ep-1 and loads ep-2 paused
            api.onFetchUserPodcastEpisodes = null
            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 1_000L
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 1800.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()

            assertEquals(listOf("ep-2"), localStore.getQueue().map { it.uuid })
            assertEquals(listOf("ep-2" to false), bridge.activeChanges)
            assertNull(bridge.activelyPlayingUuid)
        }

    @Test
    fun `syncNow failure and offline early-return clear awaitingResumeReconcileForUuid, and fresh or offline resume records local interaction`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 4_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 60_000L),
                    makeQueuedEpisode("ep-2", 1, podcastUuid = "pod-1", durationSec = 1200L, playedUpToMs = 0L),
                ),
            )
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 60.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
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
                clockMs = { nowMs },
            )
            coordinator.playbackBridge = bridge

            // Initial sync establishes lastFullReconcileEpochMs = 4_000_000L
            coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()
            assertEquals(0L, prefs.lastLocalInteractionEpochMs)

            // 1. Fresh (< 10s) onPlaybackResumeRequested advances lastLocalInteractionEpochMs without triggering sync
            nowMs += 3_000L
            val upNextCallsBeforeFresh = api.upNextRequests.size
            coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()
            assertEquals(nowMs, prefs.lastLocalInteractionEpochMs)
            assertEquals(upNextCallsBeforeFresh, api.upNextRequests.size)

            // 2. Offline onPlaybackResumeRequested (even if stale >= 10s) advances lastLocalInteractionEpochMs
            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 5_000L
            network.setState(isConnected = false, isUnmeteredWifi = false)
            coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()
            assertEquals(nowMs, prefs.lastLocalInteractionEpochMs)

            // 3. Stale online resume whose syncNow fails must clear awaitingResumeReconcileForUuid
            //    so a subsequent sync does NOT force-seek actively playing ep-1!
            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 5_000L
            bridge.activelyPlayingUuid = "ep-1"
            bridge.remoteSeeksWithForce.clear()
            api.onSyncUpNext = { throw java.io.IOException("Transient failure") }
            network.setState(isConnected = true, isUnmeteredWifi = true)
            drainTasks() // reconnect triggers syncNow which fails
            coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks() // fails and must clear awaitingResumeReconcileForUuid

            // Now remote recovers with a different position; normal syncNow must NOT force-seek active ep-1
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 500.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )
            coordinator.syncNow(silent = false).getOrThrow()
            drainTasks()
            assertTrue(
                "Expected failed syncNow to clear awaitingResumeReconcileForUuid so subsequent sync does not force-seek",
                bridge.remoteSeeksWithForce.isEmpty(),
            )

            // 4. Stale online resume followed by network drop before syncNow executes (offline early-return)
            //    must also clear awaitingResumeReconcileForUuid!
            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 5_000L
            coordinator.onPlaybackResumeRequested("ep-1") // queues syncNow on dispatcher
            network.setState(isConnected = false, isUnmeteredWifi = false) // offline before syncNow runs
            drainTasks() // hits offline early-return -> clears awaitingResumeReconcileForUuid

            bridge.remoteSeeksWithForce.clear()
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )
            network.setState(isConnected = true, isUnmeteredWifi = true)
            drainTasks()
            assertTrue(
                "Expected offline early-return to clear awaitingResumeReconcileForUuid",
                bridge.remoteSeeksWithForce.isEmpty(),
            )
        }

    @Test
    fun `UpNextReconciler dedupes failing podcast metadata lookups within single pass and retries on next sync`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakePocketCastsApi(authStore).apply {
                onFetchPodcastMetadata = { _, _ -> null }
                onSyncUpNext = {
                    UpNextSyncResult.Success(
                        UpNextSyncResponse(
                            serverModified = 100L,
                            episodes = listOf(
                                UpNextEpisodeDto(uuid = "ep-1", podcast = "pod-fail", title = "Ep 1"),
                                UpNextEpisodeDto(uuid = "ep-2", podcast = "pod-fail", title = "Ep 2"),
                                UpNextEpisodeDto(uuid = "ep-3", podcast = "pod-fail", title = "Ep 3"),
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

            // Pass 1: only ep-1 attempts single + full catalog lookup; ep-2 and ep-3 skip redundant calls in same pass
            coordinator.syncNow(silent = false, includeFeed = false).getOrThrow()
            assertEquals(
                listOf("pod-fail" to "ep-1", "pod-fail" to null),
                api.metadataCalls,
            )

            // Pass 2: long-lived fullCatalogFetchedPodcasts was NOT poisoned, so next sync retries cleanly
            api.metadataCalls.clear()
            coordinator.syncNow(silent = false, includeFeed = false, forceEpisodeReconcile = true).getOrThrow()
            assertEquals(
                listOf("pod-fail" to "ep-1", "pod-fail" to null),
                api.metadataCalls,
            )
        }

    @Test
    fun `stale offline progress skips push on prefetch failure and drops stale IN_PROGRESS predating last sync`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(lastSyncEpochMs = 500_000L)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            var nowMs = 600_000L
            var failPrefetch = true
            val api = FakePocketCastsApi(authStore).apply {
                onFetchUserPodcastEpisodes = {
                    if (failPrefetch) {
                        throw java.io.IOException("Transient network error")
                    } else {
                        listOf(
                            UserPodcastEpisodeDto(
                                uuid = "ep-1",
                                duration = 1800.0,
                                playedUpTo = 900.0,
                                playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                            ),
                        )
                    }
                }
            }
            localStore.replaceQueue(listOf(makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", playedUpToMs = 120_000L)))
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = "ep-1",
                    podcastUuid = "pod-1",
                    positionSec = 120L,
                    durationSec = 1800L,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    clientModifiedMs = 450_000L, // predates lastSyncEpochMs (500_000L) and age >= 5s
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
                clockMs = { nowMs },
            )

            // 1. Prefetch fails -> do NOT push stale progress; retain outbox entry for safe retry
            coordinator.flushProgressOutbox()
            assertTrue(api.episodeProgressRequests.isEmpty())
            assertEquals(1, localStore.getOutboxEntries().size)

            // 2. Prefetch succeeds with newer remote IN_PROGRESS (900s vs local 120s) -> drop stale entry without pushing
            failPrefetch = false
            coordinator.syncNow(silent = false, includeFeed = false).getOrThrow()
            assertTrue(api.episodeProgressRequests.isEmpty())
            assertTrue(localStore.getOutboxEntries().isEmpty())
            assertEquals(900_000L, localStore.getEpisode("ep-1")?.playedUpToMs)
        }

    @Test
    fun `poison 4xx outbox entry is quarantined without blocking valid entries, blank podcastUuid is retained, and Up Next outbox survives missing episodes`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakePocketCastsApi(authStore).apply {
                onUpdateEpisodeProgress = { req ->
                    if (req.uuid == "ep-poison") {
                        throw com.epod.podcasts.api.PocketCastsApiException(400, "Bad episode")
                    }
                }
                onSyncUpNext = {
                    UpNextSyncResult.Success(UpNextSyncResponse(serverModified = 999L, episodes = null))
                }
            }

            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = "ep-blank-pod",
                    podcastUuid = "",
                    positionSec = 10L,
                    durationSec = 100L,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    clientModifiedMs = 1_000L,
                ),
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = "ep-poison",
                    podcastUuid = "pod-1",
                    positionSec = 20L,
                    durationSec = 100L,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    clientModifiedMs = 2_000L,
                ),
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = "ep-good",
                    podcastUuid = "pod-1",
                    positionSec = 30L,
                    durationSec = 100L,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    clientModifiedMs = 3_000L,
                ),
            )
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_PLAY_NOW,
                    episodeUuid = "ep-good",
                    podcastUuid = "pod-1",
                    clientModifiedMs = 4_000L,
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
                clockMs = { 5_000L },
            )

            val res = coordinator.syncNow(silent = false, includeFeed = false)
            assertTrue("Missing episodes in UpNextSyncResponse must fail sync", res.isFailure)

            // ep-poison was quarantined and ep-good succeeded!
            assertEquals(listOf("ep-poison", "ep-good"), api.episodeProgressRequests.map { it.uuid })
            val remaining = localStore.getOutboxEntries()
            assertTrue("Blank podcastUuid outbox row must be retained", remaining.any { it.episodeUuid == "ep-blank-pod" })
            assertTrue("Up Next outbox row must NOT be deleted when server response is invalid", remaining.any { it.type == OutboxActionType.UP_NEXT_PLAY_NOW })
            assertFalse("Poison 400 entry must be quarantined/deleted", remaining.any { it.episodeUuid == "ep-poison" })
            assertFalse("Valid entry must be deleted after push", remaining.any { it.episodeUuid == "ep-good" && it.type == OutboxActionType.EPISODE_PROGRESS })
        }

    @Test
    fun `local PLAY_NOW during feed fetch is not pruned or stomped by sync tail`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences()
        val downloads = FakeEpisodeDownloadController()
        val bridge = RecordingPlaybackBridge()
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val feedGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val feedStarted = kotlinx.coroutines.CompletableDeferred<Unit>()

        val api = FakePocketCastsApi(authStore).apply {
            onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 100L,
                        episodes = listOf(
                            UpNextEpisodeDto(uuid = "ep-a", podcast = "pod-1", title = "Ep A", url = "https://cdn.example.com/a.mp3"),
                        ),
                    ),
                )
            }
            onFetchNewReleases = {
                feedStarted.complete(Unit)
                feedGate.await()
                emptyList()
            }
        }

        val epA = makeQueuedEpisode("ep-a", 0, podcastUuid = "pod-1")
        val epNew = makeFeedEpisode("ep-new", podcastUuid = "pod-2")
        localStore.replaceQueue(listOf(epA))
        localStore.replaceFeed(listOf(epNew))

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

        val syncJob = launch { coordinator.syncNow(silent = false, includeFeed = true, forceFeed = true) }
        feedStarted.await()

        // User taps PLAY_NOW on ep-new while feed sync is in flight!
        coordinator.playFeedEpisode(epNew)
        assertEquals(listOf("ep-new", "ep-a"), localStore.getQueue().map { it.uuid })
        val activeChangesAfterTap = bridge.activeChanges.size

        feedGate.complete(Unit)
        syncJob.join()

        // Sync tail re-read the queue: downloads reconciled WITH ep-new, and playback was NOT stomped!
        assertEquals(listOf("ep-new", "ep-a"), downloads.reconciledQueues.last())
        assertEquals(activeChangesAfterTap, bridge.activeChanges.size)
        assertEquals("ep-new", bridge.activelyPlayingUuid)
    }

    @Test
    fun `nullable remote playingStatus or playedUpTo does not reset local progress to 0 and partial fetch failure does not stamp TTL`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            var nowMs = 1_000_000L
            var failPod2 = true
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                onFetchUserPodcastEpisodes = { podId ->
                    if (podId == "pod-2" && failPod2) {
                        throw java.io.IOException("pod-2 transient 500")
                    }
                    listOf(
                        UserPodcastEpisodeDto(
                            uuid = "ep-null-status",
                            duration = 1800.0,
                            playingStatus = null,
                            playedUpTo = null,
                        ),
                        UserPodcastEpisodeDto(
                            uuid = "ep-null-pos",
                            duration = 1800.0,
                            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                            playedUpTo = null,
                        ),
                    )
                }
            }
            localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-null-status", 0, podcastUuid = "pod-1", playedUpToMs = 240_000L),
                    makeQueuedEpisode("ep-null-pos", 1, podcastUuid = "pod-1", playedUpToMs = 360_000L),
                    makeQueuedEpisode("ep-pod2", 2, podcastUuid = "pod-2", playedUpToMs = 100_000L),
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
                clockMs = { nowMs },
            )

            coordinator.syncNow(silent = false, includeFeed = false).getOrThrow()
            assertEquals(240_000L, localStore.getEpisode("ep-null-status")?.playedUpToMs)
            assertEquals(360_000L, localStore.getEpisode("ep-null-pos")?.playedUpToMs)

            // Because pod-2 failed, lastFullReconcileEpochMs must NOT be stamped -> silent poll retries pod-2!
            failPod2 = false
            api.userEpisodesCalls.clear()
            nowMs += 60_000L
            coordinator.syncNow(silent = true, includeFeed = false).getOrThrow()
            assertTrue("Expected silent poll to re-reconcile after partial fetch failure", "pod-2" in api.userEpisodesCalls)
        }

    @Test
    fun `own EPISODE_PROGRESS outbox does not defeat 5m TTL on silent poll, fast-path skips artwork prefetch, and triggerSyncAsync coalesces`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val artDir = java.nio.file.Files.createTempDirectory("epod-sync-art-test").toFile()
            var nowMs = 1_000_000L
            val syncGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            var gateFirstCall = false

            try {
                val api = FakePocketCastsApi(authStore).apply {
                    onSyncUpNext = {
                        if (gateFirstCall) {
                            gateFirstCall = false
                            syncGate.await()
                        }
                        UpNextSyncResult.NotModified
                    }
                    onFetchRawBytes = { throw java.io.IOException("HTTP 404") }
                }
                val artworkRepo = MonochromeArtworkRepository(
                    artworkDir = artDir,
                    api = api,
                    ioDispatcher = dispatcher,
                    clockMs = { nowMs },
                )
                localStore.replaceQueue(listOf(makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1")))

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
                    clockMs = { nowMs },
                )

                // Initial full sync establishes TTL and attempts artwork once
                coordinator.syncNow(silent = false, includeFeed = false).getOrThrow()
                drainTasks()
                val artCallsAfterFirst = api.rawBytesCallCount
                assertTrue(artCallsAfterFirst > 0)
                api.userEpisodesCalls.clear()

                // Record local EPISODE_PROGRESS outbox entry, then run silent 60s poll within 5m TTL
                nowMs += 60_000L
                coordinator.recordPlaybackProgress("ep-1", 120_000L, 1_800_000L, flushRemote = false)
                coordinator.syncNow(silent = true, includeFeed = false).getOrThrow()
                drainTasks()

                assertEquals(1, api.episodeProgressRequests.size)
                assertTrue(
                    "Own EPISODE_PROGRESS outbox must not defeat 5m full reconcile TTL on silent poll",
                    api.userEpisodesCalls.isEmpty(),
                )
                assertEquals(
                    "Fast-path silent poll must not re-fetch failing artwork when no new uncached shows appeared",
                    artCallsAfterFirst,
                    api.rawBytesCallCount,
                )

                // Single-flight triggerSyncAsync coalescing: 5 rapid triggers while 1 is in-flight coalesce to 2 total syncs
                api.upNextRequests.clear()
                gateFirstCall = true
                val firstJob = coordinator.triggerSyncAsync(silent = true)
                runCurrent()
                repeat(5) {
                    coordinator.triggerSyncAsync(silent = false, forceEpisodeReconcile = true)
                }
                syncGate.complete(Unit)
                firstJob.join()
                drainTasks()
                assertEquals(2, api.upNextRequests.size)

                // Reconnect debounce & silent=true: rapid Wi-Fi flaps coalesce to 1 silent sync (respecting 5m TTL)
                api.upNextRequests.clear()
                api.userEpisodesCalls.clear()
                network.setState(isConnected = false, isUnmeteredWifi = false)
                runCurrent()
                network.setState(isConnected = true, isUnmeteredWifi = true)
                runCurrent()
                advanceTimeBy(500L)
                network.setState(isConnected = false, isUnmeteredWifi = false)
                runCurrent()
                network.setState(isConnected = true, isUnmeteredWifi = true)
                runCurrent()
                assertEquals(0, api.upNextRequests.size)
                advanceTimeBy(SyncCoordinator.RECONNECT_SYNC_DEBOUNCE_MS + 1L)
                drainTasks()
                assertEquals(1, api.upNextRequests.size)
                assertTrue(
                    "Debounced reconnect sync must use silent=true and respect 5m reconcile TTL",
                    api.userEpisodesCalls.isEmpty(),
                )
            } finally {
                artDir.deleteRecursively()
            }
        }

    @Test
    fun `moveUpNextEpisodeBy and reorderUpNext preserve index 0, coalesce UP_NEXT_REPLACE action 5, reject diverged state, and replay chronologically`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 5_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val bridge = RecordingPlaybackBridge()

            val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-a")
            val epB = makeQueuedEpisode("B", 1, podcastUuid = "pod-b")
            val epC = makeQueuedEpisode("C", 2, podcastUuid = "pod-c")
            val epD = makeQueuedEpisode("D", 3, podcastUuid = "pod-d")
            localStore.replaceQueue(listOf(epA, epB, epC, epD))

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

            // Seed prior UP_NEXT_PLAY_LAST outbox entry so we verify UP_NEXT_REPLACE coalesces all UP_NEXT_* entries
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_PLAY_LAST,
                    episodeUuid = "D",
                    podcastUuid = "pod-d",
                    clientModifiedMs = nowMs - 100L,
                ),
            )

            // 1. Index 0 guard & boundary guards
            assertFalse(coordinator.moveUpNextEpisodeBy("A", +1))
            assertFalse(coordinator.moveUpNextEpisodeBy("B", -1))
            assertFalse(coordinator.moveUpNextEpisodeBy("D", +1))
            assertFalse(coordinator.moveUpNextEpisodeBy("missing", +1))

            // 2. Valid moveUpNextEpisodeBy moves C up by 1 -> [A, C, B, D], coalesces UP_NEXT_*, reconciles downloads
            nowMs += 1_000L
            assertTrue(coordinator.moveUpNextEpisodeBy("C", -1))
            drainTasks()
            assertEquals(listOf("A", "C", "B", "D"), localStore.getQueue().map { it.uuid })
            assertEquals(listOf("A", "C", "B", "D"), downloads.reconciledQueues.last())
            val outboxAfterMove = localStore.getOutboxEntries()
            assertEquals(1, outboxAfterMove.size)
            assertEquals(OutboxActionType.UP_NEXT_REPLACE, outboxAfterMove[0].type)

            // 3. reorderUpNext aborts cleanly on diverged head, diverged tail set, duplicates, or no-op
            assertFalse(coordinator.reorderUpNext(listOf("D", "B", "C"), expectedHeadUuid = "WRONG"))
            assertFalse(coordinator.reorderUpNext(listOf("D", "B"), expectedHeadUuid = "A"))
            assertFalse(coordinator.reorderUpNext(listOf("D", "B", "B"), expectedHeadUuid = "A"))
            assertFalse(coordinator.reorderUpNext(listOf("A", "B", "C"), expectedHeadUuid = "A"))
            assertFalse(coordinator.reorderUpNext(listOf("C", "B", "D"), expectedHeadUuid = "A")) // no-op

            // 4. Valid reorderUpNext commits [A, D, B, C] and emits action=5 with uuid=null on sync
            nowMs += 1_000L
            assertTrue(coordinator.reorderUpNext(listOf("D", "B", "C"), expectedHeadUuid = "A"))
            drainTasks()
            assertEquals(listOf("A", "D", "B", "C"), localStore.getQueue().map { it.uuid })

            api.onSyncUpNext = { req ->
                val replaceChange = req.upNext.changes.single()
                assertEquals(PocketCastsConstants.UP_NEXT_ACTION_REPLACE, replaceChange.action)
                assertNull(replaceChange.uuid)
                assertEquals(listOf("A", "D", "B", "C"), replaceChange.episodes?.map { it.uuid })
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 200L,
                        episodes = listOf("A", "D", "B", "C").map { UpNextEpisodeDto(uuid = it, podcast = "pod-${it.lowercase()}") },
                    ),
                )
            }
            network.setState(isConnected = true, isUnmeteredWifi = true)
            coordinator.syncNow(silent = false, includeFeed = false)
            drainTasks()
            assertEquals(1, api.upNextRequests.size)
            assertTrue(localStore.getOutboxEntries().isEmpty())

            // 5. Empty UP_NEXT_REPLACE snapshot is skipped cleanly when building request changes
            localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_REPLACE,
                    episodeUuid = "",
                    podcastUuid = "",
                    clientModifiedMs = nowMs + 100L,
                    payloadJson = "[]",
                ),
            )
            api.upNextRequests.clear()
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            coordinator.syncNow(silent = false, includeFeed = false)
            drainTasks()
            assertTrue(api.upNextRequests.single().upNext.changes.isEmpty())

            // 6. Chronological replay during in-flight /up_next/sync: UP_NEXT_REPLACE -> UP_NEXT_REMOVE -> UP_NEXT_PLAY_NOW
            val syncGate = CompletableDeferred<Unit>()
            var replaySyncCalls = 0
            api.onSyncUpNext = {
                replaySyncCalls++
                if (replaySyncCalls == 1) {
                    syncGate.await()
                    UpNextSyncResult.Success(
                        UpNextSyncResponse(
                            serverModified = 300L,
                            episodes = listOf(
                                UpNextEpisodeDto(uuid = "A", podcast = "pod-a"),
                                UpNextEpisodeDto(uuid = "B", podcast = "pod-b"),
                                UpNextEpisodeDto(uuid = "C", podcast = "pod-c"),
                                UpNextEpisodeDto(uuid = "D", podcast = "pod-d"),
                            ),
                        ),
                    )
                } else {
                    UpNextSyncResult.NotModified
                }
            }
            val syncJob = launch { coordinator.syncNow(silent = false, includeFeed = false) }
            runCurrent()

            // While sync is suspended: reorder -> [A, C, D, B], then remove D, then play B now -> [B, A, C]
            nowMs += 1_000L
            assertTrue(coordinator.reorderUpNext(listOf("C", "D", "B"), expectedHeadUuid = "A"))
            nowMs += 1_000L
            assertTrue(coordinator.removeFromUpNext("D"))
            nowMs += 1_000L
            coordinator.playEpisode("B")

            syncGate.complete(Unit)
            syncJob.join()
            drainTasks()
            assertEquals(listOf("B", "A", "C"), localStore.getQueue().map { it.uuid })
        }

    @Test
    fun `EPISODE_MARK_UNPLAYED bypasses stale remote COMPLETED discard and markCandidatePlayed splits cleanly on queue membership`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 3_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val bridge = RecordingPlaybackBridge()

            val epQ0 = makeQueuedEpisode("ep-q0", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 600_000L)
            val epQ1 = makeQueuedEpisode("ep-q1", 1, podcastUuid = "pod-1", durationSec = 1200L)
            val epFeedOnly = makeFeedEpisode(
                uuid = "ep-feed-only",
                podcastUuid = "pod-2",
                durationSec = 900L,
                playedUpToMs = 900_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            localStore.replaceQueue(listOf(epQ0, epQ1))
            localStore.replaceFeed(listOf(epFeedOnly))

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

            // 1. Blank podcastUuid is guarded
            assertFalse(coordinator.markCandidatePlayed(QueueCandidate(uuid = "ep-x", podcastUuid = "")))
            assertFalse(coordinator.markCandidateUnplayed(QueueCandidate(uuid = "ep-x", podcastUuid = "  ")))

            // 2. markCandidateUnplayed on index-0 seeks active player to 0L and updates queue
            assertTrue(coordinator.markCandidateUnplayed(epQ0.toQueueCandidate()))
            drainTasks()
            assertEquals(0L, localStore.getEpisode("ep-q0")?.playedUpToMs)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, localStore.getEpisode("ep-q0")?.playingStatus)
            assertEquals(Triple("ep-q0", 0L, true), bridge.remoteSeeksWithForce.last())

            // 3. markCandidateUnplayed on completed feed-only episode offline, wait > STALE_OUTBOX_CHECK_AGE_MS + grace -> STILL pushes NOT_PLAYED!
            assertTrue(coordinator.markCandidateUnplayed(epFeedOnly.toQueueCandidate()))
            drainTasks()
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, localStore.getFeedEpisode("ep-feed-only")?.playingStatus)
            assertEquals(0L, localStore.getFeedEpisode("ep-feed-only")?.playedUpToMs)

            nowMs += 3 * 60_000L // Past both STALE_OUTBOX_CHECK_AGE_MS (5s) and REPLAY_RECONCILE_GRACE_MS (2m)!
            api.userEpisodesByPodcast["pod-2"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "ep-feed-only",
                    duration = 900.0,
                    playedUpTo = 900.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                ),
            )
            network.setState(isConnected = true, isUnmeteredWifi = true)
            coordinator.syncNow(silent = false, includeFeed = false)
            drainTasks()
            assertTrue(
                "EPISODE_MARK_UNPLAYED must bypass stale remote-COMPLETED discard",
                api.episodeProgressRequests.any {
                    it.uuid == "ep-feed-only" &&
                        it.status == EpisodePlayingStatus.NOT_PLAYED.code &&
                        it.position == 0L
                },
            )

            // 4. markCandidatePlayed on non-queued episode writes EPISODE_MARK_PLAYED ONLY (no UP_NEXT_REMOVE, queue untouched)
            network.setState(isConnected = false, isUnmeteredWifi = false)
            assertTrue(coordinator.markCandidatePlayed(epFeedOnly.toQueueCandidate()))
            drainTasks()
            assertEquals(listOf("ep-q0", "ep-q1"), localStore.getQueue().map { it.uuid })
            assertEquals(EpisodePlayingStatus.COMPLETED.code, localStore.getFeedEpisode("ep-feed-only")?.playingStatus)
            val nonQueuedOutbox = localStore.getOutboxEntries()
            assertEquals(1, nonQueuedOutbox.size)
            assertEquals(OutboxActionType.EPISODE_MARK_PLAYED, nonQueuedOutbox[0].type)

            // 5. markCandidatePlayed on queued index-0 episode removes it, deletes audio, advances Now Playing, enqueues PLAYED+REMOVE
            assertTrue(coordinator.markCandidatePlayed(epQ0.toQueueCandidate(), autoPlayNext = true))
            drainTasks()
            assertEquals(listOf("ep-q1"), localStore.getQueue().map { it.uuid })
            assertTrue("ep-q0" in downloads.deletedEpisodeUuids)
            assertEquals("ep-q1" to true, bridge.activeChanges.last())
            val queuedTypes = localStore.getOutboxEntries().filter { it.episodeUuid == "ep-q0" }.map { it.type }
            assertEquals(listOf(OutboxActionType.EPISODE_MARK_PLAYED, OutboxActionType.UP_NEXT_REMOVE), queuedTypes)
        }

    @Test
    fun `playCandidateNow with startPositionMs handles index-0, completed episodes, clamping, and prevents sync snap-back`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 4_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val bridge = RecordingPlaybackBridge()

            val epHead = makeQueuedEpisode("ep-head", 0, podcastUuid = "pod-1", durationSec = 1000L, playedUpToMs = 100_000L)
            val epCompleted = makeFeedEpisode(
                uuid = "ep-done",
                podcastUuid = "pod-2",
                durationSec = 600L,
                playedUpToMs = 600_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            localStore.replaceQueue(listOf(epHead))
            localStore.replaceFeed(listOf(epCompleted))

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

            // 1. Already-index-0 paused with startPositionMs == null resumes cleanly with 0 redundant UP_NEXT_PLAY_NOW
            assertTrue(coordinator.playCandidateNow(epHead.toQueueCandidate(), startPositionMs = null))
            drainTasks()
            assertEquals(Triple("ep-head", true, null), bridge.activeChangesWithSeek.last())
            assertTrue(localStore.getOutboxEntries().isEmpty())

            // 2. Already-index-0 with startPositionMs clamps to duration, writes EPISODE_PROGRESS + queue, forwards initialSeekPositionMs
            nowMs += 1_000L
            assertTrue(coordinator.playCandidateNow(epHead.toQueueCandidate(), startPositionMs = 2_500_000L))
            drainTasks()
            assertEquals(1_000_000L, localStore.getEpisode("ep-head")?.playedUpToMs)
            assertEquals(Triple("ep-head", true, 1_000_000L), bridge.activeChangesWithSeek.last())
            assertTrue(localStore.getOutboxEntries().none { it.type == OutboxActionType.UP_NEXT_PLAY_NOW })
            assertTrue(localStore.getOutboxEntries().any { it.type == OutboxActionType.EPISODE_PROGRESS && it.positionSec == 1000L })

            // 3. Completed feed episode with startPositionMs = 120_000L sets IN_PROGRESS, updates feed, records recentlyReplayed, and resists sync snap-back!
            nowMs += 1_000L
            assertTrue(coordinator.playCandidateNow(epCompleted.toQueueCandidate(), startPositionMs = 120_000L))
            drainTasks()
            assertEquals("ep-done", localStore.getQueue().first().uuid)
            assertEquals(120_000L, localStore.getQueue().first().playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, localStore.getQueue().first().playingStatus)
            assertEquals(120_000L, localStore.getFeedEpisode("ep-done")?.playedUpToMs)
            assertEquals(Triple("ep-done", true, 120_000L), bridge.activeChangesWithSeek.last())

            // Sync with stale remote saying ep-done is COMPLETED at 600s -> must NOT snap back or remove ep-done!
            bridge.activelyPlayingUuid = null // even when paused
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.userEpisodesByPodcast["pod-2"] = listOf(
                UserPodcastEpisodeDto(
                    uuid = "ep-done",
                    duration = 600.0,
                    playedUpTo = 600.0,
                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                ),
            )
            network.setState(isConnected = true, isUnmeteredWifi = true)
            coordinator.syncNow(silent = false, includeFeed = false)
            drainTasks()
            assertEquals("ep-done", localStore.getQueue().first().uuid)
            assertEquals(120_000L, localStore.getQueue().first().playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, localStore.getQueue().first().playingStatus)
        }

    @Test
    fun `fetchPodcastDetail left-joins catalog including archived, defaults to DATE_NEWEST, persists to SQLite with 20m user and 24h catalog SWR, and falls back offline`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 6_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "Tech Show",
                author = "Host A",
                description = "Deep dives",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-b", title = "Beta", url = "https://cdn/b.mp3", duration = 900.0, published = "2026-01-02T00:00:00Z"),
                    PodcastCacheEpisodeDto("ep-a", title = "Alpha", url = "https://cdn/a.mp3", duration = 300.0, published = "2026-01-01T00:00:00Z"),
                    PodcastCacheEpisodeDto("ep-c", title = "Gamma", url = "https://cdn/c.mp3", duration = 1800.0, published = "2026-01-03T00:00:00Z"),
                ),
            )
            api.userEpisodesResponseByPodcast["pod-1"] = PodcastEpisodesResponse(
                episodesSortOrder = PodcastEpisodesSortOrder.DATE_OLDEST.code,
                episodes = listOf(
                    UserPodcastEpisodeDto("ep-a", duration = 300.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, playedUpTo = 300.0, isDeleted = true),
                    UserPodcastEpisodeDto("ep-b", duration = 900.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code, playedUpTo = 120.0, isDeleted = false),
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
                clockMs = { nowMs },
            )

            // 1. Left-join keeps archived ep-a, includes catalog-only ep-c, and defaults to DATE_NEWEST regardless of server sort order
            val detail1 = coordinator.fetchPodcastDetail("pod-1")!!
            assertEquals("Tech Show", detail1.title)
            assertEquals("Host A", detail1.author)
            assertEquals(PodcastEpisodesSortOrder.DATE_NEWEST, detail1.sortOrder)
            assertEquals(listOf("ep-c", "ep-b", "ep-a"), detail1.episodes.map { it.uuid })
            val epA = detail1.episodes.first { it.uuid == "ep-a" }
            val epB = detail1.episodes.first { it.uuid == "ep-b" }
            val epC = detail1.episodes.first { it.uuid == "ep-c" }
            assertTrue("Archived episode must be kept by default", epA.isArchived)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, epA.playingStatus)
            assertEquals(120_000L, epB.playedUpToMs)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, epC.playingStatus)
            assertFalse(detail1.isFromOfflineFallback)

            // 2. Cached SQLite/RAM hit (0 extra API calls) still re-applies live local overlays (markCandidateUnplayed / progress)
            val callsBeforeCacheRead = api.metadataCalls.size
            val userCallsBeforeCacheRead = api.userEpisodesCalls.size
            assertTrue(coordinator.markCandidateUnplayed(epA.toQueueCandidate()))
            drainTasks()
            val overlaid = coordinator.fetchPodcastDetail("pod-1", forceRefresh = false)!!
            assertEquals(callsBeforeCacheRead, api.metadataCalls.size)
            assertEquals(userCallsBeforeCacheRead, api.userEpisodesCalls.size)
            val epAAfter = overlaid.episodes.first { it.uuid == "ep-a" }
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, epAAfter.playingStatus)
            assertEquals(0L, epAAfter.playedUpToMs)

            // 3. Disk SWR expiry: after 20m user-state refreshes with 0 CDN calls; after 24h CDN catalog refreshes too
            nowMs += SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS
            val callsBeforeUserTtl = api.metadataCalls.size
            val userCallsBeforeUserTtl = api.userEpisodesCalls.size
            coordinator.fetchPodcastDetail("pod-1", forceRefresh = false)!!
            assertEquals("Catalog still fresh at 20m", callsBeforeUserTtl, api.metadataCalls.size)
            assertEquals("User state expired at 20m", userCallsBeforeUserTtl + 1, api.userEpisodesCalls.size)

            nowMs += (SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS - SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS)
            val callsBeforeCatalogTtl = api.metadataCalls.size
            coordinator.fetchPodcastDetail("pod-1", forceRefresh = false)!!
            assertEquals("Catalog expired at 24h", callsBeforeCatalogTtl + 1, api.metadataCalls.size)

            // 4. Aggressive RAM eviction (>8 shows) evicts RAM hot cache, but SQLite still serves pod-1 with 0 CDN calls!
            for (i in 2..(SyncCoordinator.MAX_RAM_PODCAST_CATALOG_ENTRIES + 2)) {
                api.podcastMetadataByUuid["pod-$i"] = PodcastCacheInfoDto(
                    uuid = "pod-$i",
                    title = "Show $i",
                    episodes = listOf(PodcastCacheEpisodeDto("ep-$i", title = "Ep $i", published = "2026-01-01T00:00:00Z")),
                )
                coordinator.fetchPodcastDetail("pod-$i")
            }
            assertEquals(
                SyncCoordinator.MAX_RAM_PODCAST_CATALOG_ENTRIES + 2,
                coordinator.latestCachedEpisodeEpochMsByPodcast().size,
            )
            val callsBeforeSqliteReload = api.metadataCalls.size
            val reloadedFromSqlite = coordinator.fetchPodcastDetail("pod-1")!!
            assertEquals("SQLite persisted pod-1 must serve with 0 CDN calls after RAM eviction", callsBeforeSqliteReload, api.metadataCalls.size)
            assertEquals(3, reloadedFromSqlite.episodes.size)

            // 5. Offline fallback from queue + feed + subscribed_podcasts when never persisted
            network.setState(isConnected = false, isUnmeteredWifi = false)
            localStore.replaceSubscribedPodcasts(
                listOf(SubscribedPodcastEntity("pod-offline", "Offline Show", "Offline Host", syncedAtMs = nowMs)),
            )
            localStore.replaceQueue(listOf(makeQueuedEpisode("off-q", 0, podcastUuid = "pod-offline", title = "Queued Ep")))
            localStore.replaceFeed(listOf(makeFeedEpisode("off-f", podcastUuid = "pod-offline", title = "Feed Ep")))
            val offlineDetail = coordinator.fetchPodcastDetail("pod-offline")!!
            assertTrue(offlineDetail.isFromOfflineFallback)
            assertEquals("Offline Show", offlineDetail.title)
            assertEquals("Offline Host", offlineDetail.author)
            assertEquals(setOf("off-q", "off-f"), offlineDetail.episodes.map { it.uuid }.toSet())
        }

    @Test
    fun `shared subscribed_podcasts 5m TTL, pruneOrphanedCaches retention, trimMemory, and sign-out wipe work end-to-end`() =
        runTest {
            val artDir = Files.createTempDirectory("epod-sync-phase1-art").toFile()
            try {
                val dispatcher = StandardTestDispatcher(testScheduler)
                var nowMs = 10_000_000L
                val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
                val api = FakePocketCastsApi(authStore).apply {
                    onFetchRawBytes = { byteArrayOf(1, 2, 3, 4) }
                }
                val localStore = InMemoryPodcastLocalStore()
                val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1")
                val downloads = FakeEpisodeDownloadController()
                val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
                val artworkRepo = MonochromeArtworkRepository(
                    artworkDir = artDir,
                    api = api,
                    ioDispatcher = dispatcher,
                    imageTranscoder = { it },
                    thumbnailImageTranscoder = { it },
                )
                val chapterExtractor = ChapterExtractor(
                    api = api,
                    localStore = localStore,
                    ioDispatcher = dispatcher,
                )

                val coordinator = SyncCoordinator(
                    api = api,
                    authStore = authStore,
                    localStore = localStore,
                    appPreferences = prefs,
                    downloadController = downloads,
                    networkMonitor = network,
                    scope = backgroundScope,
                    artworkRepository = artworkRepo,
                    chapterExtractor = chapterExtractor,
                    ioDispatcher = dispatcher,
                    clockMs = { nowMs },
                )

                // 1. Empty subscribed_podcasts response still updates shared 5m TTL (0 repeat fetches within 5m)
                api.subscribedPodcasts = emptyList()
                coordinator.refreshSubscribedPodcasts(force = false)
                assertEquals(1, api.subscribedPodcastsCallCount)
                nowMs += 60_000L
                coordinator.refreshSubscribedPodcasts(force = false)
                assertEquals("Empty subscribed_podcasts must honor 5m TTL", 1, api.subscribedPodcastsCallCount)

                // 2. After 5m TTL expires, force=false refreshes and shares TTL with PodcastFeedSyncHelper
                nowMs += SyncCoordinator.SUBSCRIBED_PODCASTS_TTL_MS
                api.subscribedPodcasts = listOf(
                    UserPodcastDto(uuid = "pod-sub", title = "Subscribed Show", author = "Host"),
                )
                coordinator.refreshSubscribedPodcasts(force = false)
                assertEquals(2, api.subscribedPodcastsCallCount)
                assertEquals(listOf("pod-sub"), localStore.getSubscribedPodcasts().map { it.uuid })

                // Feed sync needing title lookup within 5m TTL reuses shared TTL (0 extra subscribed_podcasts fetch)
                api.newReleases = listOf(
                    NewReleaseEpisodeDto(uuid = "feed-1", podcastUuid = "pod-unknown", title = "Ep"),
                )
                coordinator.syncNow(silent = false, includeFeed = true, forceFeed = true)
                drainTasks()
                assertEquals(2, api.subscribedPodcastsCallCount)

                // 3. pruneOrphanedCaches retains queue U feed U subscribed_podcasts U activeDetailPodcastUuid artwork & protected metadata
                val podQueueFile = artworkRepo.cachedFileFor("pod-q").apply { writeBytes(byteArrayOf(1)) }
                val podFeedFile = artworkRepo.cachedFileFor("pod-f").apply { writeBytes(byteArrayOf(1)) }
                val podSubThumb = artworkRepo.cachedFileFor("pod-sub", isPreview = true).apply { writeBytes(byteArrayOf(1)) }
                val podActiveDetail = artworkRepo.cachedFileFor("pod-detail").apply { writeBytes(byteArrayOf(1)) }
                val podOrphan = artworkRepo.cachedFileFor("pod-orphan").apply { writeBytes(byteArrayOf(1)) }
                localStore.replaceQueue(listOf(makeQueuedEpisode("ep-q", 0, podcastUuid = "pod-q")))
                localStore.replaceFeed(listOf(makeFeedEpisode("ep-f", podcastUuid = "pod-f")))
                localStore.saveShowNotes(mapOf("ep-q" to "<p>Q</p>", "ep-protected" to "<p>P</p>", "ep-orphan" to "<p>O</p>"))
                coordinator.setActiveDetailPodcastUuid("pod-detail")
                coordinator.setProtectedDetailEpisodeUuids(setOf("ep-protected"))

                api.onSyncUpNext = { UpNextSyncResult.NotModified }
                coordinator.syncNow(silent = false, includeFeed = false, forceEpisodeReconcile = true)
                drainTasks()

                assertTrue(podQueueFile.exists())
                assertTrue(podFeedFile.exists())
                assertTrue(podSubThumb.exists())
                assertTrue(podActiveDetail.exists())
                assertFalse(podOrphan.exists())
                assertEquals("<p>Q</p>", localStore.getShowNotes("ep-q"))
                assertEquals("<p>P</p>", localStore.getShowNotes("ep-protected"))
                assertNull(localStore.getShowNotes("ep-orphan"))

                // 4. trimMemory clears both podcast-detail LRU and show-notes LRU
                api.podcastMetadataByUuid["pod-sub"] = PodcastCacheInfoDto(
                    uuid = "pod-sub",
                    title = "Subscribed Show",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(
                            uuid = "ep-sub-1",
                            title = "Ep 1",
                            published = "2026-12-04T10:00:00Z",
                        ),
                    ),
                )
                api.showNotesResponse = ShowNotesResponse(
                    podcast = ShowNotesPodcastDto(
                        uuid = "pod-sub",
                        episodes = listOf(ShowNotesEpisodeDto("ep-sub-1", showNotes = "<p>Hi</p>")),
                    ),
                )
                coordinator.fetchPodcastDetail("pod-sub")
                chapterExtractor.loadNotesAndChapters(EpisodeNotesTarget("ep-sub-1", "pod-sub"))
                assertEquals(1, chapterExtractor.cachedShowNotesPodcastCount())
                assertTrue(coordinator.latestCachedEpisodeEpochMsByPodcast().containsKey("pod-sub"))

                coordinator.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
                assertEquals(0, chapterExtractor.cachedShowNotesPodcastCount())
                // Persisted SQLite catalog survives trimMemory, keeps latest episode timestamp, and serves offline with 0 CDN calls!
                assertTrue(coordinator.latestCachedEpisodeEpochMsByPodcast().containsKey("pod-sub"))
                val callsAfterTrim = api.metadataCalls.size
                val afterTrimDetail = coordinator.fetchPodcastDetail("pod-sub")!!
                assertEquals("Persisted SQLite catalog must serve with 0 CDN calls after trimMemory", callsAfterTrim, api.metadataCalls.size)
                assertEquals(listOf("ep-sub-1"), afterTrimDetail.episodes.map { it.uuid })

                // 5. signOut wipes subscribed_podcasts, podcast_catalogs/episodes, show-notes LRU, and artwork
                chapterExtractor.loadNotesAndChapters(EpisodeNotesTarget("ep-sub-1", "pod-sub"), forceRefreshRemote = true)
                assertEquals(1, chapterExtractor.cachedShowNotesPodcastCount())
                coordinator.signOut()
                drainTasks()
                assertTrue(localStore.getSubscribedPodcasts().isEmpty())
                assertTrue(localStore.getAllPodcastCatalogs().isEmpty())
                assertTrue(localStore.getPodcastEpisodes("pod-sub").isEmpty())
                assertEquals(0, chapterExtractor.cachedShowNotesPodcastCount())
                assertFalse(podSubThumb.exists())
            } finally {
                artDir.deleteRecursively()
            }
        }

    @Test
    fun `401 during subscribed podcast title resolution aborts feed write and sync tail without resurrecting signed-out data`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "u-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                onFetchNewReleases = {
                    listOf(
                        NewReleaseEpisodeDto(
                            uuid = "ep-nr-1",
                            podcastUuid = "pod-missing-title",
                            podcastTitle = "",
                            title = "New Release",
                            url = "https://cdn.example.com/nr1.mp3",
                            published = "2026-12-05T10:00:00Z",
                            duration = 1200.0,
                        ),
                    )
                }
                onFetchSubscribedPodcasts = {
                    authStore.clear()
                    throw PocketCastsApiException(401, "Session expired")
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

            coordinator.syncNow(silent = false, includeFeed = true, forceFeed = true)
            drainTasks()

            assertFalse(authStore.isLoggedIn)
            assertTrue("feed_episodes must stay empty after 401 auth loss", localStore.getFeed().isEmpty())
            assertNull("lastSyncEpochMs must remain null after 401 auth loss", prefs.lastSyncEpochMsFlow.value)
            assertFalse(
                "syncStatusFlow must not report Synced after 401 auth loss",
                coordinator.syncStatusFlow.value is SyncStatus.Synced,
            )
        }

    @Test
    fun `catalog-only markCandidatePlayed and markCandidateUnplayed patch podcastDetailLru past 2m grace and feed overlays apply`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 1_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "u-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                podcastMetadataByUuid["pod-cat"] = PodcastCacheInfoDto(
                    uuid = "pod-cat",
                    title = "Catalog Show",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(
                            uuid = "ep-cat-only",
                            title = "Catalog Episode",
                            url = "https://cdn.example.com/cat.mp3",
                            published = "2026-12-04T10:00:00Z",
                            duration = 1800.0,
                        ),
                        PodcastCacheEpisodeDto(
                            uuid = "ep-feed-ov",
                            title = "Feed Overlaid Episode",
                            url = "https://cdn.example.com/feed.mp3",
                            published = "2026-12-03T10:00:00Z",
                            duration = 1200.0,
                        ),
                    ),
                )
                userEpisodesResponseByPodcast["pod-cat"] = PodcastEpisodesResponse(
                    episodes = listOf(
                        UserPodcastEpisodeDto(
                            uuid = "ep-cat-only",
                            duration = 1800.0,
                            playedUpTo = 0.0,
                            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                        ),
                    ),
                )
            }
            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = FakeEpisodeDownloadController(),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
            )

            val initial = coordinator.fetchPodcastDetail("pod-cat")!!
            val catEp = initial.episodes.first { it.uuid == "ep-cat-only" }
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, catEp.playingStatus)
            val versionBefore = coordinator.detailMutationVersionFlow.value

            // 1. Mark catalog-only episode played -> patches LRU & bumps detailMutationVersionFlow
            assertTrue(coordinator.markCandidatePlayed(catEp.toQueueCandidate()))
            assertTrue(coordinator.detailMutationVersionFlow.value > versionBefore)
            // Flush outbox and advance clock > 2m grace window
            coordinator.flushProgressOutbox()
            drainTasks()
            assertTrue(localStore.getOutboxEntries().isEmpty())
            nowMs += 3 * 60_000L

            val afterGracePlayed = coordinator.reapplyCachedPodcastDetailOverlays("pod-cat")!!
            val playedEp = afterGracePlayed.episodes.first { it.uuid == "ep-cat-only" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, playedEp.playingStatus)
            assertEquals(1_800_000L, playedEp.playedUpToMs)

            // 2. Mark catalog-only episode unplayed -> patches LRU & persists past 2m grace
            val versionBeforeUnplayed = coordinator.detailMutationVersionFlow.value
            assertTrue(coordinator.markCandidateUnplayed(playedEp.toQueueCandidate()))
            assertTrue(coordinator.detailMutationVersionFlow.value > versionBeforeUnplayed)
            coordinator.flushProgressOutbox()
            drainTasks()
            nowMs += 3 * 60_000L

            val afterGraceUnplayed = coordinator.reapplyCachedPodcastDetailOverlays("pod-cat")!!
            val unplayedEp = afterGraceUnplayed.episodes.first { it.uuid == "ep-cat-only" }
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, unplayedEp.playingStatus)
            assertEquals(0L, unplayedEp.playedUpToMs)

            // 3. Live feed_episodes state overlays non-queued snapshot outside grace
            localStore.replaceFeed(
                listOf(
                    makeFeedEpisode(
                        uuid = "ep-feed-ov",
                        podcastUuid = "pod-cat",
                        durationSec = 1200L,
                        playedUpToMs = 450_000L,
                        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    ),
                ),
            )
            val withFeedOverlay = coordinator.reapplyCachedPodcastDetailOverlays("pod-cat")!!
            val feedEp = withFeedOverlay.episodes.first { it.uuid == "ep-feed-ov" }
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, feedEp.playingStatus)
            assertEquals(450_000L, feedEp.playedUpToMs)
        }

    @Test
    fun `fetchPodcastDetail caches full CDN catalog even when user episodes endpoint fails and recovers user state without re-fetching CDN`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "u-1"))
            val localStore = InMemoryPodcastLocalStore()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            var failUserResp = true
            val api = FakePocketCastsApi(authStore).apply {
                podcastMetadataByUuid["pod-partial"] = PodcastCacheInfoDto(
                    uuid = "pod-partial",
                    title = "Partial Show",
                    episodes = (1..10).map { idx ->
                        PodcastCacheEpisodeDto(
                            uuid = "ep-p$idx",
                            title = "Ep $idx",
                            published = "2026-12-${idx.toString().padStart(2, '0')}T10:00:00Z",
                            duration = 900.0,
                        )
                    },
                )
                onFetchUserPodcastEpisodesResponse = {
                    if (failUserResp) {
                        throw java.io.IOException("Transient 503")
                    } else {
                        PodcastEpisodesResponse(
                            episodes = listOf(
                                UserPodcastEpisodeDto(
                                    uuid = "ep-p10",
                                    duration = 900.0,
                                    playedUpTo = 900.0,
                                    playingStatus = EpisodePlayingStatus.COMPLETED.code,
                                    isDeleted = true,
                                ),
                            ),
                        )
                    }
                }
            }
            // Seed only 1 feed episode (ep-p1) so offline fallback would drop to 1 episode if catalog wasn't cached
            localStore.replaceFeed(listOf(makeFeedEpisode("ep-p1", podcastUuid = "pod-partial")))
            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = InMemoryAppPreferences(),
                downloadController = FakeEpisodeDownloadController(),
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )

            // Call 1: user endpoint fails -> STILL caches full 10-episode CDN catalog in podcastCatalogCache (not userEpisodeStateCache)
            val first = coordinator.fetchPodcastDetail("pod-partial")!!
            assertFalse(first.isFromOfflineFallback)
            assertEquals(10, first.episodes.size)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, first.episodes.first { it.uuid == "ep-p10" }.playingStatus)

            // Offline read immediately after userResp == null MUST return full 10-episode catalog (never 1-episode fallback!)
            network.setState(isConnected = false, isUnmeteredWifi = false)
            val offlineRead = coordinator.fetchPodcastDetail("pod-partial")!!
            assertFalse("Cached full catalog must prevent offline fallback", offlineRead.isFromOfflineFallback)
            assertEquals(10, offlineRead.episodes.size)
            assertEquals(10, coordinator.reapplyCachedPodcastDetailOverlays("pod-partial")!!.episodes.size)

            // Call 2 (back online): user endpoint succeeds -> 0 repeat CDN metadata calls, fetches ONLY user state!
            network.setState(isConnected = true, isUnmeteredWifi = true)
            failUserResp = false
            val second = coordinator.fetchPodcastDetail("pod-partial")!!
            assertEquals("CDN catalog must be reused without redundant fetch", 1, api.metadataCalls.size)
            assertEquals("User state was uncached so it must fetch on recovery", 2, api.userEpisodesCalls.size)
            val ep10 = second.episodes.first { it.uuid == "ep-p10" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, ep10.playingStatus)
            assertTrue(ep10.isArchived)
            assertEquals(
                EpisodePlayingStatus.COMPLETED.code,
                coordinator.reapplyCachedPodcastDetailOverlays("pod-partial")!!.episodes.first { it.uuid == "ep-p10" }.playingStatus,
            )
        }

    @Test
    fun `sessionEpoch races on refreshSubscribedPodcasts and fetchPodcastDetail plus orphan subscribed_podcasts wipe on signIn`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok-a", "ref-a", "a@epod.dev", "user-a"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val subEntered = CompletableDeferred<Unit>()
            val subRelease = CompletableDeferred<List<UserPodcastDto>>()
            val detailEntered = CompletableDeferred<Unit>()
            val detailRelease = CompletableDeferred<PodcastCacheInfoDto?>()

            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                onFetchSubscribedPodcasts = {
                    subEntered.complete(Unit)
                    subRelease.await()
                }
                onFetchPodcastMetadata = { _, _ ->
                    detailEntered.complete(Unit)
                    detailRelease.await()
                }
            }
            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = FakeEpisodeDownloadController(),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
            )

            // 1. Mid-flight signOut during fetchPodcastDetail must return null and leave LRU empty
            val detailJob = launch(dispatcher) {
                val res = coordinator.fetchPodcastDetail("pod-race")
                assertNull("Mid-flight signOut must abort fetchPodcastDetail", res)
            }
            detailEntered.await()
            coordinator.signOut()
            detailRelease.complete(
                PodcastCacheInfoDto(
                    uuid = "pod-race",
                    title = "User A Show",
                    episodes = listOf(PodcastCacheEpisodeDto("ep-a", title = "Ep A", published = "2026-12-04T10:00:00Z")),
                ),
            )
            detailJob.join()
            assertTrue(coordinator.latestCachedEpisodeEpochMsByPodcast().isEmpty())

            // 2. Orphan subscribed_podcasts row while logged out must be wiped on signIn via hasPersistedUserDataLocked()
            localStore.replaceSubscribedPodcasts(
                listOf(SubscribedPodcastEntity("pod-orphan", "Orphan Show", "Ghost", syncedAtMs = 100L)),
            )
            assertEquals(1, localStore.getSubscribedPodcasts().size)
            api.loginHandler = { _, _ ->
                AuthSession("tok-b", "ref-b", "b@epod.dev", "user-b").also { authStore.saveSession(it) }
            }
            api.onFetchSubscribedPodcasts = { emptyList() }
            val loginRes = coordinator.signIn("b@epod.dev", "secret")
            assertTrue(loginRes.isSuccess)
            drainTasks()
            assertTrue("Orphan subscribed_podcasts must be wiped on signIn", localStore.getSubscribedPodcasts().isEmpty())

            // 3. Mid-flight account switch during refreshSubscribedPodcasts must abort write
            val subGateEntered = CompletableDeferred<Unit>()
            val subGateRelease = CompletableDeferred<List<UserPodcastDto>>()
            api.onFetchSubscribedPodcasts = {
                subGateEntered.complete(Unit)
                subGateRelease.await()
            }
            val subJob = launch(dispatcher) {
                coordinator.refreshSubscribedPodcasts(force = true)
            }
            subGateEntered.await()
            // Invalidate session while refreshSubscribedPodcasts holds syncMutex (authStore cleared -> session check fails under localMutationMutex)
            authStore.clear()
            subGateRelease.complete(listOf(UserPodcastDto(uuid = "pod-stale", title = "Stale Show")))
            subJob.join()
            drainTasks()
            assertTrue("Mid-flight session loss must block subscribed_podcasts commit", localStore.getSubscribedPodcasts().isEmpty())
        }

    @Test
    fun `enrichAndReconcileEpisodes preserves non-idempotent offline PLAY_NEXT plus REMOVE order without double replay`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 8_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))

            val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-a", durationSec = 600L)
            val epB = makeQueuedEpisode("B", 1, podcastUuid = "pod-b", durationSec = 600L)
            val epC = makeQueuedEpisode("C", 2, podcastUuid = "pod-c", durationSec = 600L)
            localStore.replaceQueue(listOf(epA, epB, epC))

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

            // Apply non-idempotent sequence offline: PLAY_NEXT(C) -> [A, C, B], then REMOVE(A) -> [C, B]
            nowMs += 1_000L
            assertTrue(coordinator.playNext(epC))
            nowMs += 1_000L
            assertTrue(coordinator.removeFromUpNext("A"))
            drainTasks()
            assertEquals(listOf("C", "B"), localStore.getQueue().map { it.uuid })

            val beforeTxCount = localStore.transactionCount
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.userEpisodesByPodcast["pod-c"] = listOf(
                UserPodcastEpisodeDto(uuid = "C", duration = 600.0, playedUpTo = 120.0, playingStatus = 2),
            )
            // Reset queue to [A, B, C] and clear outbox, then run syncNow where user mutates during fetchUserPodcastEpisodes:
            localStore.replaceQueue(listOf(epA, epB, epC))
            localStore.deleteOutboxEntries(localStore.getOutboxEntries().map { it.id })
            localStore.replaceFeed(
                listOf(
                    makeFeedEpisode("C", podcastUuid = "pod-c", durationSec = 600L, playedUpToMs = 0L),
                ),
            )
            var mutatedDuringEnrich = false
            val baseApi = object : com.epod.podcasts.api.PocketCastsApi by api {
                override suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto> {
                    if (!mutatedDuringEnrich) {
                        mutatedDuringEnrich = true
                        nowMs += 1_000L
                        coordinator.playNext(epC)
                        nowMs += 1_000L
                        coordinator.removeFromUpNext("A")
                    }
                    return api.fetchUserPodcastEpisodes(podcastUuid)
                }
            }
            val coordinator2 = SyncCoordinator(
                api = baseApi,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
            )
            network.setState(isConnected = true, isUnmeteredWifi = true)
            val syncRes = coordinator2.syncNow(silent = false, includeFeed = false, forceEpisodeReconcile = true)
            assertTrue(syncRes.isSuccess)
            drainTasks()

            assertTrue("Expected offline mutations to run during enrich phase", mutatedDuringEnrich)
            assertEquals(
                "enrichAndReconcileEpisodes must preserve [C, B] without replaying pending Up Next mutations twice",
                listOf("C", "B"),
                localStore.getQueue().map { it.uuid },
            )
            assertTrue(
                "enrichAndReconcileEpisodes must batch queue + feed updates in localStore.withTransaction",
                localStore.transactionCount > beforeTxCount,
            )
        }

    @Test
    fun `recordPlaybackProgress rejects signed-out state and stale session epoch without mutating local store`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 9_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore)
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceQueue(listOf(makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", playedUpToMs = 10_000L)))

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

            // Stale expectedSessionEpoch must be rejected without touching DB or outbox
            coordinator.recordPlaybackProgress(
                uuid = "ep-1",
                positionMs = 99_000L,
                durationMs = 600_000L,
                flushRemote = true,
                expectedSessionEpoch = 999L,
            )
            drainTasks()
            assertEquals(10_000L, localStore.getEpisode("ep-1")?.playedUpToMs)
            assertTrue(localStore.getOutboxEntries().isEmpty())

            // Signed-out state must be rejected without touching DB, interaction timestamp, or outbox
            authStore.clear()
            drainTasks()
            localStore.replaceQueue(listOf(makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", playedUpToMs = 10_000L)))
            val interactionBefore = prefs.lastLocalInteractionEpochMs
            coordinator.recordPlaybackProgress(
                uuid = "ep-1",
                positionMs = 123_000L,
                durationMs = 600_000L,
                flushRemote = true,
            )
            drainTasks()
            assertEquals(10_000L, localStore.getEpisode("ep-1")?.playedUpToMs)
            assertEquals(interactionBefore, prefs.lastLocalInteractionEpochMs)
            assertTrue(localStore.getOutboxEntries().isEmpty())
        }

    @Test
    fun `SWR revalidatePodcastDetailIfStale handles 304 vs 200, feed isDirty invalidation, offline after trimMemory, never downgrades on forceRefresh error, and blocks sign-out races`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 50_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "u1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            var nextCatalogConditional: ConditionalFetchResult<PodcastCacheInfoDto>? = ConditionalFetchResult.Modified(
                value = PodcastCacheInfoDto(
                    uuid = "pod-swr",
                    title = "SWR Show",
                    author = "Host",
                    episodes = listOf(
                        PodcastCacheEpisodeDto("ep-1", title = "Ep 1", url = "https://cdn/1.mp3", duration = 1200.0, published = "2026-12-01T10:00:00Z"),
                        PodcastCacheEpisodeDto("ep-2", title = "Ep 2", url = "https://cdn/2.mp3", duration = 1800.0, published = "2026-12-02T10:00:00Z"),
                    ),
                ),
                etag = "\"cat-v1\"",
                lastModified = "Wed, 02 Dec 2026 10:00:00 GMT",
            )
            var nextUserResponse: PodcastEpisodesResponse? = PodcastEpisodesResponse(
                episodes = listOf(
                    UserPodcastEpisodeDto("ep-1", duration = 1200.0, playedUpTo = 600.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                ),
            )
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                onFetchPodcastMetadataConditional = { _, _, _ -> nextCatalogConditional }
                onFetchUserPodcastEpisodesResponse = { nextUserResponse }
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
                clockMs = { nowMs },
            )
            drainTasks()

            // 1. Cold open: getCachedPodcastDetailInstant returns null; revalidatePodcastDetailIfStale fetches & persists to SQLite
            assertNull(coordinator.getCachedPodcastDetailInstant("pod-swr"))
            val initial = coordinator.revalidatePodcastDetailIfStale("pod-swr")!!
            assertEquals(listOf("ep-2", "ep-1"), initial.episodes.map { it.uuid })
            assertEquals(600_000L, initial.episodes.first { it.uuid == "ep-1" }.playedUpToMs)
            assertEquals("\"cat-v1\"", localStore.getPodcastCatalog("pod-swr")?.catalogEtag)

            // 2. Fresh show: revalidatePodcastDetailIfStale returns null with 0 network calls
            val metaCallsAfterInit = api.metadataCalls.size
            val userCallsAfterInit = api.userEpisodesCalls.size
            assertNull(coordinator.revalidatePodcastDetailIfStale("pod-swr"))
            assertEquals(metaCallsAfterInit, api.metadataCalls.size)
            assertEquals(userCallsAfterInit, api.userEpisodesCalls.size)

            // 3. Feed sync sees a brand-new episode for pod-swr -> upserts episode & marks catalog isDirty = true
            api.newReleases = listOf(
                NewReleaseEpisodeDto(
                    uuid = "ep-3-new",
                    podcastUuid = "pod-swr",
                    podcastTitle = "SWR Show",
                    title = "Ep 3 New",
                    url = "https://cdn/3.mp3",
                    published = "2026-12-05T10:00:00Z",
                    duration = 1500.0,
                ),
            )
            nowMs += 60_000L
            coordinator.syncNow(silent = false, includeFeed = true, forceFeed = false)
            drainTasks()
            assertTrue("Feed release must mark cached catalog isDirty", localStore.getPodcastCatalog("pod-swr")!!.isDirty)
            val instantWithFeedRelease = coordinator.getCachedPodcastDetailInstant("pod-swr")!!
            assertTrue(instantWithFeedRelease.episodes.any { it.uuid == "ep-3-new" })

            // 4. Revalidate dirty show -> sends If-None-Match & If-Modified-Since; 304 clears isDirty without changing episodes
            nextCatalogConditional = ConditionalFetchResult.NotModified(etag = "\"cat-v1\"")
            val detailVersionBefore304 = coordinator.detailMutationVersionFlow.value
            val swr304Result = coordinator.revalidatePodcastDetailIfStale("pod-swr")
            assertNull("304 NotModified with fresh user state must return null (no UI redraw)", swr304Result)
            assertEquals(detailVersionBefore304, coordinator.detailMutationVersionFlow.value)
            assertEquals("\"cat-v1\"", api.conditionalMetadataCalls.last().second)
            assertEquals("Wed, 02 Dec 2026 10:00:00 GMT", api.conditionalMetadataCalls.last().third)
            assertFalse("304 must clear isDirty", localStore.getPodcastCatalog("pod-swr")!!.isDirty)

            // 5. After 24h, 200 Modified replaces catalog while preserving ep-1 user state, bumps detailMutationVersionFlow
            nowMs += SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS + 1_000L
            nextCatalogConditional = ConditionalFetchResult.Modified(
                value = PodcastCacheInfoDto(
                    uuid = "pod-swr",
                    title = "SWR Show v2",
                    author = "Host",
                    episodes = listOf(
                        PodcastCacheEpisodeDto("ep-1", title = "Ep 1", url = "https://cdn/1.mp3", duration = 1200.0, published = "2026-12-01T10:00:00Z"),
                        PodcastCacheEpisodeDto("ep-2", title = "Ep 2", url = "https://cdn/2.mp3", duration = 1800.0, published = "2026-12-02T10:00:00Z"),
                        PodcastCacheEpisodeDto("ep-3-new", title = "Ep 3 Full", url = "https://cdn/3.mp3", duration = 1500.0, published = "2026-12-05T10:00:00Z"),
                    ),
                ),
                etag = "\"cat-v2\"",
            )
            nextUserResponse = PodcastEpisodesResponse(
                episodes = listOf(
                    UserPodcastEpisodeDto("ep-1", duration = 1200.0, playedUpTo = 1200.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
                ),
            )
            val versionBefore200 = coordinator.detailMutationVersionFlow.value
            val swr200Result = coordinator.revalidatePodcastDetailIfStale("pod-swr")!!
            assertEquals("SWR Show v2", swr200Result.title)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, swr200Result.episodes.first { it.uuid == "ep-1" }.playingStatus)
            assertTrue(coordinator.detailMutationVersionFlow.value > versionBefore200)
            assertEquals("\"cat-v2\"", localStore.getPodcastCatalog("pod-swr")?.catalogEtag)

            // 6. trimMemory clears RAM, then offline getCachedPodcastDetailInstant STILL returns full persisted catalog!
            coordinator.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            network.setState(isConnected = false)
            val offlineInstant = coordinator.getCachedPodcastDetailInstant("pod-swr")!!
            assertFalse(offlineInstant.isFromOfflineFallback)
            assertEquals(3, offlineInstant.episodes.size)

            // 7. forceRefresh transient network failure reports null (for failure toast) and NEVER downgrades persisted full catalog!
            network.setState(isConnected = true)
            nextCatalogConditional = null
            nextUserResponse = null
            assertNull(coordinator.fetchPodcastDetail("pod-swr", forceRefresh = true))
            val persistedAfterForceFail = coordinator.getCachedPodcastDetailInstant("pod-swr")!!
            assertFalse("Persisted catalog must never downgrade to offline fallback on error", persistedAfterForceFail.isFromOfflineFallback)
            assertEquals(3, persistedAfterForceFail.episodes.size)
            // And stale non-forced fetchPodcastDetail on transient error returns persisted catalog directly (never fallback)
            nowMs += SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS + 1_000L
            val staleErrorRead = coordinator.fetchPodcastDetail("pod-swr", forceRefresh = false)!!
            assertFalse(staleErrorRead.isFromOfflineFallback)
            assertEquals(3, staleErrorRead.episodes.size)

            // 8. Mid-flight signOut during revalidatePodcastDetailIfStale aborts cleanly without writing to SQLite
            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<ConditionalFetchResult<PodcastCacheInfoDto>?>()
            api.onFetchPodcastMetadataConditional = { _, _, _ ->
                gateEntered.complete(Unit)
                gateRelease.await()
            }
            val raceJob = launch(dispatcher) {
                assertNull(coordinator.revalidatePodcastDetailIfStale("pod-race-swr"))
            }
            gateEntered.await()
            coordinator.signOut()
            gateRelease.complete(
                ConditionalFetchResult.Modified(
                    PodcastCacheInfoDto(
                        uuid = "pod-race-swr",
                        title = "Leaked",
                        episodes = listOf(PodcastCacheEpisodeDto("ep-leak", title = "Leak", published = "2026-12-01T00:00:00Z")),
                    ),
                ),
            )
            raceJob.join()
            assertNull(localStore.getPodcastCatalog("pod-race-swr"))
            assertTrue(localStore.getAllPodcastCatalogs().isEmpty())
        }

    @Test
    fun `pruneOrphanedCaches and persistedLatestEpisodeEpochByPodcast respect session-epoch isolation across account switches`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val sharedLocalMutationMutex = kotlinx.coroutines.sync.Mutex()
            val authStore = InMemoryAuthStore(AuthSession("tok-a", "ref-a", "a@epod.dev", "user-a"))
            val baseStore = InMemoryPodcastLocalStore()
            var pruneMetadataCalls = 0
            var pruneCatalogCalls = 0
            val trackingStore = object : PodcastLocalStore by baseStore {
                override suspend fun pruneOrphanedMetadata(activeEpisodeUuids: Set<String>) {
                    pruneMetadataCalls++
                    baseStore.pruneOrphanedMetadata(activeEpisodeUuids)
                }

                override suspend fun pruneOrphanedPodcastCatalogs(activePodcastUuids: Set<String>) {
                    pruneCatalogCalls++
                    baseStore.pruneOrphanedPodcastCatalogs(activePodcastUuids)
                }
            }
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-a")
            val baseDownloads = FakeEpisodeDownloadController()
            val mutexAcquired = CompletableDeferred<Unit>()
            val mutexRelease = CompletableDeferred<Unit>()
            var holdMutexOnReconcile = true
            val gatedDownloads = object : EpisodeDownloadController by baseDownloads {
                override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) {
                    baseDownloads.reconcileWithQueue(queue)
                    if (holdMutexOnReconcile) {
                        holdMutexOnReconcile = false
                        // Park a waiter on sharedLocalMutationMutex BEFORE returning so removeFromUpNext
                        // passes abortIfSessionInvalidated and blocks inside pruneOrphanedCaches's lock.
                        backgroundScope.launch(dispatcher) {
                            sharedLocalMutationMutex.lock()
                            mutexAcquired.complete(Unit)
                            try {
                                mutexRelease.await()
                            } finally {
                                sharedLocalMutationMutex.unlock()
                            }
                        }
                        mutexAcquired.await()
                    }
                }
            }
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakePocketCastsApi(authStore)

            baseStore.replaceQueue(listOf(makeQueuedEpisode("ep-a", 0, podcastUuid = "pod-a")))
            baseStore.replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-a", "User A Show")))
            baseStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity(
                    podcastUuid = "pod-a",
                    title = "User A Show",
                    latestEpisodeEpochMs = 1_700_000_000_000L,
                    catalogFetchedAtMs = 1_000L,
                ),
                episodes = emptyList(),
            )

            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = trackingStore,
                appPreferences = prefs,
                downloadController = gatedDownloads,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                localMutationMutex = sharedLocalMutationMutex,
            )
            drainTasks()
            assertEquals(1_700_000_000_000L, coordinator.latestCachedEpisodeEpochMsByPodcast()["pod-a"])

            // Start User A removeFromUpNext -> suspends at pruneOrphanedCaches's localMutationMutex.withLock
            val removeJob = launch(dispatcher) {
                coordinator.removeFromUpNext("ep-a")
            }
            mutexAcquired.await()
            runCurrent()

            // Switch session to User B and seed User B's catalog while User A's pruneOrphanedCaches is waiting on mutex
            authStore.saveSession(AuthSession("tok-b", "ref-b", "b@epod.dev", "user-b"))
            prefs.setSessionOwnerUserUuid("user-b")
            baseStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity(
                    podcastUuid = "pod-user-b",
                    title = "User B Show",
                    latestEpisodeEpochMs = 1_800_000_000_000L,
                    catalogFetchedAtMs = 2_000L,
                ),
                episodes = emptyList(),
            )
            pruneMetadataCalls = 0
            pruneCatalogCalls = 0

            // Release mutex: User A's stale pruneOrphanedCaches MUST abort on session-epoch/user check
            // and MUST NOT wipe User B's catalog!
            mutexRelease.complete(Unit)
            removeJob.join()

            assertEquals("Stale session pruneOrphanedCaches must not call pruneOrphanedMetadata", 0, pruneMetadataCalls)
            assertEquals("Stale session pruneOrphanedCaches must not call pruneOrphanedPodcastCatalogs", 0, pruneCatalogCalls)
            assertNotNull(
                "User B's persisted catalog must survive stale User A pruneOrphanedCaches",
                baseStore.getPodcastCatalog("pod-user-b"),
            )

            // Sign out clears persistedLatestEpisodeEpochByPodcast cleanly
            coordinator.signOut()
            drainTasks()
            assertTrue(
                "signOut must clear persistedLatestEpisodeEpochByPodcast completely",
                coordinator.latestCachedEpisodeEpochMsByPodcast().isEmpty(),
            )
        }
}
