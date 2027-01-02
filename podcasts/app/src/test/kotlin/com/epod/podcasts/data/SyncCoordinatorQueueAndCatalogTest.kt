package com.epod.podcasts.data

import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApiException
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.UpNextChangeDto
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastDto
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.testutil.FakeEpisodeDownloadController
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.createSyncCoordinatorHarness
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeFeedEpisode
import com.epod.podcasts.testutil.makeQueuedEpisode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.SyncOutboxEntity
import com.epod.podcasts.data.media.EpisodeDownloadController
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.sync.PlaybackSyncBridge
import com.epod.podcasts.data.sync.SyncStatus
import com.epod.podcasts.data.sync.UpNextReconciler

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorQueueAndCatalogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `playEpisode bumps tapped episode C to index 0 and shifts A to index 1`() = runTest {
        var now = 5_000L
        val h = createSyncCoordinatorHarness(
            prefs = InMemoryAppPreferences(upNextServerModified = 100L),
            clockMs = { now++ },
        )
        h.localStore.replaceQueue(
            listOf(
                makeQueuedEpisode("A", 0),
                makeQueuedEpisode("B", 1),
                makeQueuedEpisode("C", 2),
                makeQueuedEpisode("D", 3),
            ),
        )

        h.coordinator.playEpisode("C")
        val immediateQueue = h.localStore.getQueue().map { it.uuid }
        assertEquals(listOf("C", "A", "B", "D"), immediateQueue)
        assertEquals(listOf("C" to true), h.bridge.activeChanges)

        advanceUntilIdle()

        assertEquals(1, h.api.upNextRequests.size)
        val sentChanges = h.api.upNextRequests.single().upNext.changes
        assertEquals(1, sentChanges.size)
        assertEquals(PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW, sentChanges.single().action)
        assertEquals("C", sentChanges.single().uuid)
    }

    @Test
    fun `markPlayedAndAdvance removes C, deletes file immediately, advances to A, and syncs played + remove`() =
        runTest {
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L),
                clockMs = { 10_000L },
            )
            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("C", 0),
                    makeQueuedEpisode("A", 1),
                    makeQueuedEpisode("B", 2),
                    makeQueuedEpisode("D", 3),
                ),
            )

            val nextUp = h.coordinator.markPlayedAndAdvance("C", autoPlayNext = true)
            assertEquals("A", nextUp?.uuid)
            assertEquals(listOf("A", "B", "D"), h.localStore.getQueue().map { it.uuid })
            assertTrue("C" in h.downloads.deletedEpisodeUuids)
            assertEquals(listOf("A" to true), h.bridge.activeChanges)

            advanceUntilIdle()

            assertEquals(1, h.api.episodeProgressRequests.size)
            val epSync = h.api.episodeProgressRequests.single()
            assertEquals("C", epSync.uuid)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, epSync.status)
            assertEquals(1800L, epSync.position)

            assertEquals(1, h.api.upNextRequests.size)
            val upNextChange = h.api.upNextRequests.single().upNext.changes.single()
            assertEquals(PocketCastsConstants.UP_NEXT_ACTION_REMOVE, upNextChange.action)
            assertEquals("C", upNextChange.uuid)
            assertTrue(h.localStore.getOutboxEntries().isEmpty())
        }

    @Test
    fun `refresh token session clear stops playback and wipes User A outbox, queue, and artwork before User B signs in`() =
        runTest {
            val tempDir = tempFolder.newFolder("epod-sync-art")
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = com.epod.podcasts.testutil.InMemoryAuthStore(AuthSession("tok-a", "ref-a", "a@epod.dev", "user-A"))
            val api = com.epod.podcasts.testutil.FakePocketCastsApi(authStore)
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            )
            val h = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                prefs = InMemoryAppPreferences(upNextServerModified = 777L, lastSyncEpochMs = 5_000L),
                artworkRepository = artworkRepo,
                dispatcher = dispatcher,
            )
            h.bridge.activelyPlayingUuid = "userA-ep"

            h.localStore.replaceQueue(listOf(makeQueuedEpisode("userA-ep", 0, podcastUuid = "pod-A")))
            h.localStore.saveShowNotes(mapOf("userA-ep" to "<p>Private notes</p>"))
            h.localStore.replaceChapters(
                "userA-ep",
                listOf(ChapterEntity("userA-ep", 0, 0L, 10_000L, "Ch 1", null, ChapterSource.PODCAST_INDEX_JSON)),
            )
            h.localStore.addOutboxEntry(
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
            drainTasks()

            authStore.clear()
            drainTasks()

            assertNull(h.bridge.activelyPlayingUuid)
            assertTrue((null to false) in h.bridge.activeChanges)
            assertTrue(h.localStore.getQueue().isEmpty())
            assertTrue(h.localStore.getOutboxEntries().isEmpty())
            assertNull(h.localStore.getShowNotes("userA-ep"))
            assertTrue(h.localStore.getChapters("userA-ep").isEmpty())
            assertTrue(h.downloads.deleteAllCalls >= 1)
            assertFalse(artFile.exists())
            assertEquals(SyncStatus.Idle, h.coordinator.syncStatusFlow.value)

            api.loginHandler = { email, _ ->
                AuthSession("tok-b", "ref-b", email, "user-B").also(authStore::saveSession)
            }
            api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 2000L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "userB-ep", title = "User B Ep", url = "https://cdn/b.mp3", podcast = "pod-B")),
                    ),
                )
            }

            val loginRes = h.coordinator.signIn("b@epod.dev", "pass")
            assertTrue(loginRes.isSuccess)
            drainTasks()

            assertTrue(api.episodeProgressRequests.isEmpty())
            assertTrue(api.upNextRequests.single().upNext.changes.isEmpty())
            assertEquals(listOf("userB-ep"), h.localStore.getQueue().map { it.uuid })
        }

    @Test
    fun `sibling episodes E1 and E2 of same podcast both resolve durationSec via full catalog fallback`() = runTest {
        val h = createSyncCoordinatorHarness(attachBridge = false)
        h.localStore.replaceQueue(
            listOf(
                makeQueuedEpisode("E1", 0, podcastUuid = "pod-same", podcastTitle = "", durationSec = 0L),
                makeQueuedEpisode("E2", 1, podcastUuid = "pod-same", podcastTitle = "", durationSec = 0L),
            ),
        )

        h.api.onFetchPodcastMetadata = { podcastUuid, episodeUuid ->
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

        h.coordinator.syncNow().getOrThrow()

        val synced = h.localStore.getQueue()
        assertEquals(2700L, synced[0].durationSec)
        assertEquals(3150L, synced[1].durationSec)
        assertEquals("Empire", synced[0].podcastTitle)
        assertEquals("Empire", synced[1].podcastTitle)
    }

    @Test
    fun `signIn succeeds even when initial up_next sync fails transiently`() = runTest {
        val h = createSyncCoordinatorHarness(session = null, attachBridge = false)
        h.api.onSyncUpNext = { throw PocketCastsApiException(503, "Service Unavailable") }

        val result = h.coordinator.signIn("listener@example.com", "secret")
        assertTrue(result.isSuccess)
        assertTrue(h.authStore.isLoggedIn)
        assertEquals("listener@example.com", result.getOrNull()?.email)
        assertTrue(h.coordinator.syncStatusFlow.value is SyncStatus.Error)
    }

    @Test
    fun `transient null metadata lookup retries on next sync and pushes enriched head metadata when paused`() =
        runTest {
            val h = createSyncCoordinatorHarness(prefs = InMemoryAppPreferences(upNextServerModified = 100L))
            h.localStore.replaceQueue(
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
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }

            var failMetadata = true
            h.api.onFetchPodcastMetadata = { podUuid, _ ->
                if (failMetadata) {
                    null
                } else {
                    PodcastCacheInfoDto(
                        uuid = podUuid,
                        title = "Recovered Show",
                        episodes = listOf(
                            PodcastCacheEpisodeDto(uuid = "E1", duration = 1500.0, url = "https://cdn.example.com/E1-recovered.mp3"),
                        ),
                    )
                }
            }

            h.coordinator.syncNow().getOrThrow()
            assertEquals("", h.localStore.getEpisode("E1")?.enclosureUrl)
            assertTrue(h.bridge.activeChanges.isEmpty())

            failMetadata = false
            h.coordinator.syncNow().getOrThrow()

            val enriched = h.localStore.getEpisode("E1")!!
            assertEquals("Recovered Show", enriched.podcastTitle)
            assertEquals(1500L, enriched.durationSec)
            assertEquals("https://cdn.example.com/E1-recovered.mp3", enriched.enclosureUrl)
            assertEquals(listOf("E1" to false), h.bridge.activeChanges)
        }

    @Test
    fun `playFeedEpisode, playNext, playLast, removeFromUpNext, completed replay, and outbox replay invariants`() =
        runTest {
            var nowMs = 3_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 50L, sessionOwnerUserUuid = "u1"),
                network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                clockMs = { nowMs++ },
            )
            val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-A")
            val epB = makeQueuedEpisode("B", 1, podcastUuid = "pod-B")
            val epC = makeQueuedEpisode("C", 2, podcastUuid = "pod-C")
            h.localStore.replaceQueue(listOf(epA, epB, epC))
            h.bridge.activelyPlayingUuid = "A"

            assertFalse(h.coordinator.playNext(epA))
            assertFalse(h.coordinator.playNext(epB))

            assertTrue(h.coordinator.playNext(epC))
            assertEquals(listOf("A", "C", "B"), h.localStore.getQueue().map { it.uuid })
            assertTrue(h.bridge.activeChanges.isEmpty())

            assertTrue(h.coordinator.playLast(epA))
            assertEquals(listOf("C", "B", "A"), h.localStore.getQueue().map { it.uuid })
            assertEquals(listOf("A"), h.bridge.flushedForUuid)
            assertEquals(listOf("C" to true), h.bridge.activeChanges)
            assertFalse(h.coordinator.playLast(epA))

            assertTrue(h.coordinator.removeFromUpNext("B"))
            assertFalse(h.coordinator.removeFromUpNext("B"))
            assertEquals(listOf("C", "A"), h.localStore.getQueue().map { it.uuid })
            assertTrue("B" in h.downloads.deletedEpisodeUuids)
            assertFalse(h.localStore.getOutboxEntries().any { it.episodeUuid == "B" && it.type == OutboxActionType.EPISODE_MARK_PLAYED })
            assertTrue(h.localStore.getOutboxEntries().any { it.episodeUuid == "B" && it.type == OutboxActionType.UP_NEXT_REMOVE })

            assertTrue(h.coordinator.removeFromUpNext("C"))
            assertEquals(listOf("A"), h.localStore.getQueue().map { it.uuid })
            assertEquals("A" to false, h.bridge.activeChanges.last())
            assertFalse(h.coordinator.playLast(epA))

            val completedFeed = makeFeedEpisode(
                uuid = "feed-done",
                podcastUuid = "pod-feed",
                durationSec = 1200L,
                playedUpToMs = 1_200_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            val feedNext = makeFeedEpisode(uuid = "feed-next", podcastUuid = "pod-feed2")
            val feedLast = makeFeedEpisode(uuid = "feed-last", podcastUuid = "pod-feed3")
            h.localStore.replaceFeed(listOf(completedFeed, feedNext, feedLast))
            h.coordinator.playFeedEpisode(completedFeed)
            assertEquals(listOf("feed-done", "A"), h.localStore.getQueue().map { it.uuid })
            assertEquals(0L, h.localStore.getEpisode("feed-done")!!.playedUpToMs)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, h.localStore.getEpisode("feed-done")!!.playingStatus)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, h.localStore.getFeedEpisode("feed-done")!!.playingStatus)

            assertTrue(h.coordinator.playFeedEpisodeNext(feedNext))
            assertTrue(h.coordinator.playFeedEpisodeLast(feedLast))
            assertEquals(listOf("feed-done", "feed-next", "A", "feed-last"), h.localStore.getQueue().map { it.uuid })

            val sentUpNextChanges = mutableListOf<UpNextChangeDto>()
            h.api.onSyncUpNext = { req ->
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
            h.api.userEpisodesByPodcast["pod-feed"] = listOf(
                UserPodcastEpisodeDto(uuid = "feed-done", duration = 1200.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, playedUpTo = 1200.0),
            )
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            h.coordinator.syncNow(silent = false).getOrThrow()
            drainTasks()
            assertTrue(sentUpNextChanges.any { it.uuid == "feed-done" && it.action == PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW })
            assertTrue(sentUpNextChanges.any { it.uuid == "feed-next" && it.action == PocketCastsConstants.UP_NEXT_ACTION_PLAY_NEXT })
            assertTrue(sentUpNextChanges.any { it.uuid == "feed-last" && it.action == PocketCastsConstants.UP_NEXT_ACTION_PLAY_LAST })
            assertEquals(listOf("feed-done", "feed-next", "A", "feed-last"), h.localStore.getQueue().map { it.uuid })
        }

    @Test
    fun `playNext and playLast on QueuedEpisodeEntity do not resurrect an episode absent from queue`() =
        runTest {
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1"),
                network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                attachBridge = false,
            )
            val epHead = makeQueuedEpisode("ep-head", 0, podcastUuid = "pod-head")
            val epRemoved = makeQueuedEpisode("ep-removed", 1, podcastUuid = "pod-removed")
            h.localStore.replaceQueue(listOf(epHead))

            assertFalse(h.coordinator.playNext(epRemoved))
            assertFalse(h.coordinator.playLast(epRemoved))
            assertEquals(listOf("ep-head"), h.localStore.getQueue().map { it.uuid })
            assertTrue(h.localStore.getOutboxEntries().isEmpty())
        }

    @Test
    fun `concurrent queue mutations racing with signOut or account switch never resurrect data or start playback`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var deleteFilesGate: CompletableDeferred<Unit>? = null
            val baseDownloads = FakeEpisodeDownloadController()
            val gatedDownloads = object : EpisodeDownloadController {
                override val storageStatsFlow = baseDownloads.storageStatsFlow
                val reconciledQueues get() = baseDownloads.reconciledQueues
                override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) = baseDownloads.reconcileWithQueue(queue)
                override suspend fun deleteEpisodeFiles(episodeUuid: String) {
                    deleteFilesGate?.await()
                    baseDownloads.deleteEpisodeFiles(episodeUuid)
                }
                override suspend fun deleteAllDownloads() = baseDownloads.deleteAllDownloads()
                override fun getLocalAudioFileIfReady(episodeUuid: String) = baseDownloads.getLocalAudioFileIfReady(episodeUuid)
                override fun refreshStorageStats() = baseDownloads.refreshStorageStats()
            }
            var flushGate: CompletableDeferred<Unit>? = null
            val activeChanges = mutableListOf<Pair<String?, Boolean>>()
            val customBridge = object : PlaybackSyncBridge {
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
                override suspend fun onRemotePositionUpdated(episodeUuid: String, positionMs: Long, forceWhilePlaying: Boolean) {}
            }
            val h = createSyncCoordinatorHarness(
                session = AuthSession("tok-a", "ref-a", "a@epod.dev", "user-A"),
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "user-A"),
                downloads = baseDownloads,
                downloadsForCoordinator = gatedDownloads,
                attachBridge = false,
                dispatcher = dispatcher,
            )
            val coordinator = h.coordinator.apply { playbackBridge = customBridge }
            val localStore = h.localStore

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
            assertTrue(gatedDownloads.reconciledQueues.isEmpty())
            assertNull(coordinator.markPlayedAndAdvance("ep-A", autoPlayNext = true))
            assertTrue(localStore.getOutboxEntries().isEmpty())

            // 2. Pre-lock flush suspension racing with signIn() User A -> User B switch
            h.authStore.saveSession(AuthSession("tok-a", "ref-a", "a@epod.dev", "user-A"))
            h.prefs.setSessionOwnerUserUuid("user-A")
            localStore.replaceQueue(listOf(epA))
            localStore.replaceFeed(listOf(feedA))
            drainTasks()
            activeChanges.clear()

            h.api.loginHandler = { email, _ -> AuthSession("tok-b", "ref-b", email, "user-B").also(h.authStore::saveSession) }
            h.api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(serverModified = 200L, episodes = listOf(UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-B", title = "Ep B"))),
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

            // 3. Post-lock markPlayedAndAdvance racing with signOut()
            flushGate = null
            activeChanges.clear()
            h.api.upNextRequests.clear()
            val epB0 = makeQueuedEpisode("ep-B0", 0, podcastUuid = "pod-B")
            val epB1 = makeQueuedEpisode("ep-B1", 1, podcastUuid = "pod-B")
            localStore.replaceQueue(listOf(epB0, epB1))

            val gate3 = CompletableDeferred<Unit>()
            deleteFilesGate = gate3
            var markReturn: QueuedEpisodeEntity? = epB1
            val markJob = launch(dispatcher) { markReturn = coordinator.markPlayedAndAdvance("ep-B0", autoPlayNext = true) }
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
            assertTrue(h.api.upNextRequests.isEmpty())

            // 4. Post-lock racing with signOut() + signIn(User C) does not prune User C's downloads or metadata
            h.authStore.saveSession(AuthSession("tok-b2", "ref-b2", "b@epod.dev", "user-B"))
            h.prefs.setSessionOwnerUserUuid("user-B")
            localStore.replaceQueue(listOf(epB0, epB1))
            drainTasks()
            baseDownloads.reconciledQueues.clear()
            h.api.upNextRequests.clear()

            val gate4 = CompletableDeferred<Unit>()
            deleteFilesGate = gate4
            val removeCJob = launch(dispatcher) { coordinator.removeFromUpNext("ep-B1") }
            val markCJob = launch(dispatcher) { coordinator.markPlayedAndAdvance("ep-B0", autoPlayNext = true) }
            runCurrent()

            h.api.loginHandler = { email, _ -> AuthSession("tok-c", "ref-c", email, "user-C").also(h.authStore::saveSession) }
            h.api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(serverModified = 300L, episodes = listOf(UpNextEpisodeDto(uuid = "ep-C", podcast = "pod-C", title = "Ep C"))),
                )
            }
            deleteFilesGate = null
            coordinator.signOut()
            coordinator.signIn("c@epod.dev", "pw").getOrThrow()
            localStore.saveShowNotes(mapOf("ep-C" to "<p>C notes</p>"), fetchedAtMs = 1L)
            baseDownloads.reconciledQueues.clear()
            activeChanges.clear()
            h.api.upNextRequests.clear()

            gate4.complete(Unit)
            removeCJob.join()
            markCJob.join()
            drainTasks()

            assertEquals(listOf("ep-C"), localStore.getQueue().map { it.uuid })
            assertEquals("<p>C notes</p>", localStore.getShowNotes("ep-C"))
            assertTrue(gatedDownloads.reconciledQueues.isEmpty())
            assertTrue(activeChanges.isEmpty())
            assertTrue(h.api.upNextRequests.isEmpty())
        }

    @Test
    fun `syncNow prefetches missing artwork for queued episodes, skips cached ones, and preserves non-blank podcastUuid`() =
        runTest {
            val artworkDir = tempFolder.newFolder("sync-art-prefetch")
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = com.epod.podcasts.testutil.InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val api = com.epod.podcasts.testutil.FakePocketCastsApi(authStore)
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

            artworkRepo.cachedFileFor("pod-cached").writeBytes(byteArrayOf(1, 2, 3))
            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-cached"),
                    makeQueuedEpisode("ep-2", 1, podcastUuid = "pod-uncached-1"),
                    makeQueuedEpisode("ep-3", 2, podcastUuid = "pod-uncached-2"),
                ),
            )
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

            h.network.setState(isConnected = false)
            h.coordinator.syncNow(silent = false).getOrThrow()
            drainTasks()
            assertTrue(fetchedUrls.isEmpty())

            h.network.setState(isConnected = true)
            h.coordinator.syncNow(silent = false).getOrThrow()
            drainTasks()

            assertEquals("pod-cached", h.localStore.getEpisode("ep-1")?.podcastUuid)
            assertTrue(artworkRepo.hasCachedArtworkForCurrentMode("pod-uncached-1"))
            assertTrue(artworkRepo.hasCachedArtworkForCurrentMode("pod-uncached-2"))
            assertTrue(fetchedUrls.none { "pod-cached" in it })
            assertEquals(2, fetchedUrls.size)

            val callsAfterFirst = fetchedUrls.size
            h.coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()
            assertEquals(callsAfterFirst, fetchedUrls.size)

            h.localStore.replaceQueue(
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

            h.coordinator.syncNow(silent = false, forceFeed = true).getOrThrow()
            runCurrent()
            firstPrefetchStarted.await()

            h.coordinator.signOut()
            unblockPrefetch.complete(Unit)
            drainTasks()

            assertFalse(artworkRepo.hasCachedArtworkForCurrentMode("pod-cancel-1"))
            assertFalse(artworkRepo.hasCachedArtworkForCurrentMode("pod-cancel-2"))
        }

    @Test
    fun `UpNextReconciler dedupes failing podcast metadata lookups within single pass and retries on next sync`() =
        runTest {
            val h = createSyncCoordinatorHarness(attachBridge = false)
            h.api.onFetchPodcastMetadata = { _, _ -> null }
            h.api.onSyncUpNext = {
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

            h.coordinator.syncNow(silent = false, includeFeed = false).getOrThrow()
            assertEquals(listOf("pod-fail" to "ep-1", "pod-fail" to null), h.api.metadataCalls)

            h.api.metadataCalls.clear()
            h.coordinator.syncNow(silent = false, includeFeed = false, forceEpisodeReconcile = true).getOrThrow()
            assertEquals(listOf("pod-fail" to "ep-1", "pod-fail" to null), h.api.metadataCalls)
        }

    @Test
    fun `moveUpNextEpisodeBy and reorderUpNext preserve index 0, coalesce UP_NEXT_REPLACE action 5, reject diverged state, and replay chronologically`() =
        runTest {
            var nowMs = 5_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1"),
                network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                clockMs = { nowMs },
            )
            val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-a")
            val epB = makeQueuedEpisode("B", 1, podcastUuid = "pod-b")
            val epC = makeQueuedEpisode("C", 2, podcastUuid = "pod-c")
            val epD = makeQueuedEpisode("D", 3, podcastUuid = "pod-d")
            h.localStore.replaceQueue(listOf(epA, epB, epC, epD))

            h.localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_PLAY_LAST,
                    episodeUuid = "D",
                    podcastUuid = "pod-d",
                    clientModifiedMs = nowMs - 100L,
                ),
            )

            assertFalse(h.coordinator.moveUpNextEpisodeBy("A", +1))
            assertFalse(h.coordinator.moveUpNextEpisodeBy("B", -1))
            assertFalse(h.coordinator.moveUpNextEpisodeBy("D", +1))
            assertFalse(h.coordinator.moveUpNextEpisodeBy("missing", +1))

            nowMs += 1_000L
            assertTrue(h.coordinator.moveUpNextEpisodeBy("C", -1))
            drainTasks()
            assertEquals(listOf("A", "C", "B", "D"), h.localStore.getQueue().map { it.uuid })
            assertEquals(listOf("A", "C", "B", "D"), h.downloads.reconciledQueues.last())
            val outboxAfterMove = h.localStore.getOutboxEntries()
            assertEquals(1, outboxAfterMove.size)
            assertEquals(OutboxActionType.UP_NEXT_REPLACE, outboxAfterMove[0].type)

            assertFalse(h.coordinator.reorderUpNext(listOf("D", "B", "C"), expectedHeadUuid = "WRONG"))
            assertFalse(h.coordinator.reorderUpNext(listOf("D", "B"), expectedHeadUuid = "A"))
            assertFalse(h.coordinator.reorderUpNext(listOf("D", "B", "B"), expectedHeadUuid = "A"))
            assertFalse(h.coordinator.reorderUpNext(listOf("A", "B", "C"), expectedHeadUuid = "A"))
            assertFalse(h.coordinator.reorderUpNext(listOf("C", "B", "D"), expectedHeadUuid = "A"))

            nowMs += 1_000L
            assertTrue(h.coordinator.reorderUpNext(listOf("D", "B", "C"), expectedHeadUuid = "A"))
            drainTasks()
            assertEquals(listOf("A", "D", "B", "C"), h.localStore.getQueue().map { it.uuid })

            h.api.onSyncUpNext = { req ->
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
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            h.coordinator.syncNow(silent = false, includeFeed = false)
            drainTasks()
            assertEquals(1, h.api.upNextRequests.size)
            assertTrue(h.localStore.getOutboxEntries().isEmpty())

            h.localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.UP_NEXT_REPLACE,
                    episodeUuid = "",
                    podcastUuid = "",
                    clientModifiedMs = nowMs + 100L,
                    payloadJson = "[]",
                ),
            )
            h.api.upNextRequests.clear()
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.coordinator.syncNow(silent = false, includeFeed = false)
            drainTasks()
            assertTrue(h.api.upNextRequests.single().upNext.changes.isEmpty())

            val syncGate = CompletableDeferred<Unit>()
            var replaySyncCalls = 0
            h.api.onSyncUpNext = {
                replaySyncCalls++
                if (replaySyncCalls == 1) {
                    syncGate.await()
                    UpNextSyncResult.Success(
                        UpNextSyncResponse(
                            serverModified = 300L,
                            episodes = listOf("A", "B", "C", "D").map { UpNextEpisodeDto(uuid = it, podcast = "pod-${it.lowercase()}") },
                        ),
                    )
                } else {
                    UpNextSyncResult.NotModified
                }
            }
            val syncJob = launch { h.coordinator.syncNow(silent = false, includeFeed = false) }
            runCurrent()

            nowMs += 1_000L
            assertTrue(h.coordinator.reorderUpNext(listOf("C", "D", "B"), expectedHeadUuid = "A"))
            nowMs += 1_000L
            assertTrue(h.coordinator.removeFromUpNext("D"))
            nowMs += 1_000L
            h.coordinator.playEpisode("B")

            syncGate.complete(Unit)
            syncJob.join()
            drainTasks()
            assertEquals(listOf("B", "A", "C"), h.localStore.getQueue().map { it.uuid })
        }

    @Test
    fun `401 during subscribed podcast title resolution aborts feed write and sync tail without resurrecting signed-out data`() =
        runTest {
            val h = createSyncCoordinatorHarness(attachBridge = false)
            h.api.apply {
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
                    h.authStore.clear()
                    throw PocketCastsApiException(401, "Session expired")
                }
            }

            h.coordinator.syncNow(silent = false, includeFeed = true, forceFeed = true)
            drainTasks()

            assertFalse(h.authStore.isLoggedIn)
            assertTrue("feed_episodes must stay empty after 401 auth loss", h.localStore.getFeed().isEmpty())
            assertNull("lastSyncEpochMs must remain null after 401 auth loss", h.prefs.lastSyncEpochMsFlow.value)
            assertFalse("syncStatusFlow must not report Synced after 401 auth loss", h.coordinator.syncStatusFlow.value is SyncStatus.Synced)
        }

    @Test
    fun `sessionEpoch races on refreshSubscribedPodcasts and fetchPodcastDetail plus orphan subscribed_podcasts wipe on signIn`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val subEntered = CompletableDeferred<Unit>()
            val subRelease = CompletableDeferred<List<UserPodcastDto>>()
            val detailEntered = CompletableDeferred<Unit>()
            val detailRelease = CompletableDeferred<PodcastCacheInfoDto?>()

            val h = createSyncCoordinatorHarness(
                session = AuthSession("tok-a", "ref-a", "a@epod.dev", "user-a"),
                dispatcher = dispatcher,
                attachBridge = false,
            )
            h.api.apply {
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

            val detailJob = launch(dispatcher) {
                val res = h.coordinator.fetchPodcastDetail("pod-race")
                assertNull("Mid-flight signOut must abort fetchPodcastDetail", res)
            }
            detailEntered.await()
            h.coordinator.signOut()
            detailRelease.complete(
                PodcastCacheInfoDto(
                    uuid = "pod-race",
                    title = "User A Show",
                    episodes = listOf(PodcastCacheEpisodeDto("ep-a", title = "Ep A", published = "2026-12-04T10:00:00Z")),
                ),
            )
            detailJob.join()
            assertTrue(h.coordinator.latestCachedEpisodeEpochMsByPodcast().isEmpty())

            h.localStore.replaceSubscribedPodcasts(
                listOf(SubscribedPodcastEntity("pod-orphan", "Orphan Show", "Ghost", syncedAtMs = 100L)),
            )
            assertEquals(1, h.localStore.getSubscribedPodcasts().size)
            h.api.loginHandler = { _, _ -> AuthSession("tok-b", "ref-b", "b@epod.dev", "user-b").also { h.authStore.saveSession(it) } }
            h.api.onFetchSubscribedPodcasts = { emptyList() }
            val loginRes = h.coordinator.signIn("b@epod.dev", "secret")
            assertTrue(loginRes.isSuccess)
            drainTasks()
            assertTrue("Orphan subscribed_podcasts must be wiped on signIn", h.localStore.getSubscribedPodcasts().isEmpty())

            val subGateEntered = CompletableDeferred<Unit>()
            val subGateRelease = CompletableDeferred<List<UserPodcastDto>>()
            h.api.onFetchSubscribedPodcasts = {
                subGateEntered.complete(Unit)
                subGateRelease.await()
            }
            val subJob = launch(dispatcher) { h.coordinator.refreshSubscribedPodcasts(force = true) }
            subGateEntered.await()
            h.authStore.clear()
            subGateRelease.complete(listOf(UserPodcastDto(uuid = "pod-stale", title = "Stale Show")))
            subJob.join()
            drainTasks()
            assertTrue("Mid-flight session loss must block subscribed_podcasts commit", h.localStore.getSubscribedPodcasts().isEmpty())
        }

    @Test
    fun `pruneOrphanedCaches and persistedLatestEpisodeEpochByPodcast respect session-epoch isolation across account switches`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val sharedLocalMutationMutex = Mutex()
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
            val baseDownloads = FakeEpisodeDownloadController()
            val mutexAcquired = CompletableDeferred<Unit>()
            val mutexRelease = CompletableDeferred<Unit>()
            var holdMutexOnReconcile = true
            val gatedDownloads = object : EpisodeDownloadController by baseDownloads {
                override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) {
                    baseDownloads.reconcileWithQueue(queue)
                    if (holdMutexOnReconcile) {
                        holdMutexOnReconcile = false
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

            baseStore.replaceQueue(listOf(makeQueuedEpisode("ep-a", 0, podcastUuid = "pod-a")))
            baseStore.replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-a", "User A Show")))
            baseStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity("pod-a", "User A Show", latestEpisodeEpochMs = 1_700_000_000_000L, catalogFetchedAtMs = 1_000L),
                episodes = emptyList(),
            )

            val h = createSyncCoordinatorHarness(
                session = AuthSession("tok-a", "ref-a", "a@epod.dev", "user-a"),
                localStore = baseStore,
                localStoreForCoordinator = trackingStore,
                prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-a"),
                downloads = baseDownloads,
                downloadsForCoordinator = gatedDownloads,
                dispatcher = dispatcher,
                localMutationMutex = sharedLocalMutationMutex,
                attachBridge = false,
            )
            drainTasks()
            assertEquals(1_700_000_000_000L, h.coordinator.latestCachedEpisodeEpochMsByPodcast()["pod-a"])

            val removeJob = launch(dispatcher) { h.coordinator.removeFromUpNext("ep-a") }
            mutexAcquired.await()
            runCurrent()

            h.authStore.saveSession(AuthSession("tok-b", "ref-b", "b@epod.dev", "user-b"))
            h.prefs.setSessionOwnerUserUuid("user-b")
            baseStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity("pod-user-b", "User B Show", latestEpisodeEpochMs = 1_800_000_000_000L, catalogFetchedAtMs = 2_000L),
                episodes = emptyList(),
            )
            pruneMetadataCalls = 0
            pruneCatalogCalls = 0

            mutexRelease.complete(Unit)
            removeJob.join()

            assertEquals(0, pruneMetadataCalls)
            assertEquals(0, pruneCatalogCalls)
            assertNotNull(baseStore.getPodcastCatalog("pod-user-b"))

            h.coordinator.signOut()
            drainTasks()
            assertTrue(h.coordinator.latestCachedEpisodeEpochMsByPodcast().isEmpty())
        }
}
