package com.epod.podcasts.data

import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsApiException
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryAuthStore
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.createSyncCoordinatorHarness
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeFeedEpisode
import com.epod.podcasts.testutil.makeQueuedEpisode
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.SyncOutboxEntity
import com.epod.podcasts.data.db.toQueueCandidate
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.sync.SyncCoordinator
import com.epod.podcasts.data.sync.SyncStatus

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorOutboxAndProgressTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `offline mutations queue in outbox and flush automatically when network reconnects, resolving conflicts`() =
        runTest {
            var clock = 20_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 0L),
                network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                clockMs = { clock++ },
            )
            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("A", 0, podcastUuid = "pod-1", podcastTitle = "", durationSec = 0L),
                    makeQueuedEpisode("B", 1, podcastUuid = "pod-1"),
                ),
            )

            h.coordinator.recordPlaybackProgress(uuid = "B", positionMs = 420_000L, durationMs = 2_400_000L, flushRemote = true)
            drainTasks()
            assertEquals(0, h.api.episodeProgressRequests.size)
            assertEquals(1, h.localStore.getOutboxEntries().size)

            h.api.onSyncUpNext = {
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
            h.api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "The Rest Is History",
                episodes = listOf(PodcastCacheEpisodeDto(uuid = "A", duration = 3600.0, url = "https://cdn/A.mp3")),
            )
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "A", playedUpTo = 330.0, playingStatus = 2, duration = 3600.0),
                UserPodcastEpisodeDto(uuid = "B", playedUpTo = 420.0, playingStatus = 2, duration = 2400.0),
            )

            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            runCurrent()
            advanceTimeBy(SyncCoordinator.RECONNECT_SYNC_DEBOUNCE_MS + 1L)
            drainTasks()

            assertEquals(1, h.api.episodeProgressRequests.size)
            assertEquals("B", h.api.episodeProgressRequests.single().uuid)
            assertEquals(420L, h.api.episodeProgressRequests.single().position)
            assertTrue(h.localStore.getOutboxEntries().isEmpty())

            val syncedA = h.localStore.getQueue().first { it.uuid == "A" }
            assertEquals("The Rest Is History", syncedA.podcastTitle)
            assertEquals(3600L, syncedA.durationSec)
            assertEquals(330_000L, syncedA.playedUpToMs)
            assertEquals(listOf("A" to 330_000L), h.bridge.remoteSeeks)
        }

    @Test
    fun `concurrent markPlayedAndAdvance and playEpisode during suspended sync never resurrect or pause new active episode`() =
        runTest {
            var clock = 50_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L),
                clockMs = { clock++ },
            )
            h.localStore.replaceQueue(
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
            h.api.onSyncUpNext = { req ->
                for (change in req.upNext.changes) {
                    when (change.action) {
                        PocketCastsConstants.UP_NEXT_ACTION_REMOVE -> serverUpNext.removeAll { it.uuid == change.uuid }
                        PocketCastsConstants.UP_NEXT_ACTION_PLAY_NOW -> {
                            val existing = serverUpNext.firstOrNull { it.uuid == change.uuid }
                                ?: UpNextEpisodeDto(uuid = change.uuid.orEmpty(), title = change.title, url = change.url, podcast = change.podcast)
                            serverUpNext.removeAll { it.uuid == existing.uuid }
                            serverUpNext.add(0, existing)
                        }
                    }
                }
                UpNextSyncResult.Success(UpNextSyncResponse(serverModified = serverMod++, episodes = serverUpNext.toList()))
            }
            var shouldSuspendEpisodeFetch = true
            h.api.onFetchUserPodcastEpisodes = {
                if (shouldSuspendEpisodeFetch) {
                    shouldSuspendEpisodeFetch = false
                    episodeFetchGate.await()
                } else {
                    emptyList()
                }
            }

            val syncJob = launch(h.dispatcher) { h.coordinator.syncNow() }
            runCurrent()
            assertEquals(1, h.api.userEpisodesCalls.size)

            h.coordinator.markPlayedAndAdvance("D", autoPlayNext = false)
            h.coordinator.playEpisode("C")
            runCurrent()

            assertEquals(listOf("C", "A", "B"), h.localStore.getQueue().map { it.uuid })
            assertEquals("C", h.bridge.activelyPlayingUuid)
            val changesBeforeResume = h.bridge.activeChanges.toList()

            episodeFetchGate.complete(
                listOf(
                    UserPodcastEpisodeDto(uuid = "D", playedUpTo = 100.0, playingStatus = 2),
                    UserPodcastEpisodeDto(uuid = "A", playedUpTo = 0.0, playingStatus = 1),
                    UserPodcastEpisodeDto(uuid = "B", playedUpTo = 0.0, playingStatus = 1),
                    UserPodcastEpisodeDto(uuid = "C", playedUpTo = 0.0, playingStatus = 1),
                ),
            )
            syncJob.join()
            assertEquals(listOf("C", "A", "B"), h.localStore.getQueue().map { it.uuid })
            assertEquals("C", h.bridge.activelyPlayingUuid)
            drainTasks()

            assertEquals(listOf("C", "A", "B"), h.localStore.getQueue().map { it.uuid })
            assertEquals("C", h.bridge.activelyPlayingUuid)
            assertEquals(changesBeforeResume, h.bridge.activeChanges)
        }

    @Test
    fun `reconciles diverging local vs remote playedUpTo, removes remotely COMPLETED episodes, prunes orphans, and preserves outbox on error`() =
        runTest {
            val tempDir = tempFolder.newFolder("epod-prune-test")
            val dispatcher = StandardTestDispatcher(testScheduler)
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
            val api = FakePocketCastsApi(authStore)
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = tempDir,
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
            )
            var clock = 100_000L
            val h = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                prefs = InMemoryAppPreferences(upNextServerModified = 100L),
                artworkRepository = artworkRepo,
                dispatcher = dispatcher,
                clockMs = { clock++ },
            )

            h.localStore.saveShowNotes(mapOf("orphan-ep" to "<p>Orphan</p>", "oldLocal" to "<p>Keep</p>"))
            h.localStore.replaceChapters(
                "orphan-ep",
                listOf(ChapterEntity("orphan-ep", 0, 0L, 1000L, "Orphan", null, ChapterSource.EMBEDDED_ID3)),
            )
            val orphanArt = artworkRepo.cachedFileFor("orphan-pod").apply { writeBytes(byteArrayOf(5, 5)) }
            val keepArt = artworkRepo.cachedFileFor("pod-1").apply { writeBytes(byteArrayOf(6, 6)) }

            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("oldLocal", 0, podcastUuid = "pod-1", playedUpToMs = 10_000L).copy(localModifiedAtMs = 0L),
                    makeQueuedEpisode("newLocal", 1, podcastUuid = "pod-1", playedUpToMs = 500_000L).copy(localModifiedAtMs = 999_999L),
                    makeQueuedEpisode("remoteDone", 2, podcastUuid = "pod-1", playedUpToMs = 20_000L).copy(localModifiedAtMs = 0L),
                ),
            )

            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "oldLocal", playedUpTo = 90.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "newLocal", playedUpTo = 120.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "remoteDone", playedUpTo = 1800.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
            )

            h.coordinator.syncNow().getOrThrow()

            val reconciled = h.localStore.getQueue()
            assertEquals(listOf("oldLocal", "newLocal"), reconciled.map { it.uuid })
            assertEquals(90_000L, reconciled[0].playedUpToMs)
            assertEquals(500_000L, reconciled[1].playedUpToMs)
            assertEquals(listOf("oldLocal" to 90_000L), h.bridge.remoteSeeks)
            assertTrue("remoteDone" in h.downloads.deletedEpisodeUuids)

            assertNull(h.localStore.getShowNotes("orphan-ep"))
            assertEquals("<p>Keep</p>", h.localStore.getShowNotes("oldLocal"))
            assertTrue(h.localStore.getChapters("orphan-ep").isEmpty())
            assertFalse(orphanArt.exists())
            assertTrue(keepArt.exists())

            api.onUpdateEpisodeProgress = { throw PocketCastsApiException(500, "Server down") }
            h.coordinator.recordPlaybackProgress("oldLocal", positionMs = 120_000L, flushRemote = false)
            val failedResult = h.coordinator.syncNow(silent = false)
            assertTrue(failedResult.isFailure)
            assertEquals(1, h.localStore.getOutboxEntries().size)
            assertTrue(h.coordinator.syncStatusFlow.value is SyncStatus.Error)

            h.coordinator.signOut()
            assertTrue(h.localStore.getQueue().isEmpty())
            assertTrue(h.localStore.getOutboxEntries().isEmpty())
            assertFalse(keepArt.exists())
            assertEquals(SyncStatus.Idle, h.coordinator.syncStatusFlow.value)
        }

    @Test
    fun `persisted sessionOwnerUserUuid purges orphan User A outbox on cold-start mismatch before User B syncs`() =
        runTest {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(makeQueuedEpisode("userA-ep", 0, podcastUuid = "pod-A")))
                addOutboxEntry(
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
            }
            val h = createSyncCoordinatorHarness(
                session = null,
                localStore = localStore,
                prefs = InMemoryAppPreferences(upNextServerModified = 500L, sessionOwnerUserUuid = "user-A"),
                attachBridge = false,
            )
            h.api.loginHandler = { email, _ -> AuthSession("tok-b", "ref-b", email, "user-B").also(h.authStore::saveSession) }
            h.api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 900L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "userB-ep", title = "B Ep", url = "https://cdn/b.mp3", podcast = "pod-B")),
                    ),
                )
            }

            val signInRes = h.coordinator.signIn("b@epod.dev", "secret")
            assertTrue(signInRes.isSuccess)
            drainTasks()

            assertTrue(h.api.episodeProgressRequests.isEmpty())
            assertTrue(h.api.upNextRequests.single().upNext.changes.isEmpty())
            assertEquals(listOf("userB-ep"), h.localStore.getQueue().map { it.uuid })
            assertEquals("user-B", h.prefs.getSessionOwnerUserUuid())
        }

    @Test
    fun `active-head pinning does not revert demoted head during in-flight up_next sync`() =
        runTest {
            var nowMs = 4_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs++ },
            )
            val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-A")
            val epB = makeQueuedEpisode("B", 1, podcastUuid = "pod-B")
            h.localStore.replaceQueue(listOf(epA, epB))
            h.bridge.activelyPlayingUuid = "A"

            val syncGate = CompletableDeferred<Unit>()
            h.api.onSyncUpNext = {
                syncGate.await()
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 20L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "B", podcast = "pod-B"), UpNextEpisodeDto(uuid = "A", podcast = "pod-A")),
                    ),
                )
            }

            val syncJob = launch { h.coordinator.syncNow() }
            runCurrent()
            h.localStore.replaceQueue(listOf(epB.copy(queuePosition = 0), epA.copy(queuePosition = 1)))
            syncGate.complete(Unit)
            syncJob.join()

            assertEquals(listOf("B", "A"), h.localStore.getQueue().map { it.uuid })
        }

    @Test
    fun `playFeedEpisodeNext and playFeedEpisodeLast on COMPLETED episodes survive immediate lagging syncNow`() =
        runTest {
            var nowMs = 5_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs++ },
            )
            val epHead = makeQueuedEpisode("ep-head", 0, podcastUuid = "pod-head")
            val completedNext = makeFeedEpisode("feed-done-next", podcastUuid = "pod-fn", durationSec = 1200L, playedUpToMs = 1_200_000L, playingStatus = EpisodePlayingStatus.COMPLETED.code)
            val completedLast = makeFeedEpisode("feed-done-last", podcastUuid = "pod-fl", durationSec = 900L, playedUpToMs = 900_000L, playingStatus = EpisodePlayingStatus.COMPLETED.code)
            h.localStore.replaceQueue(listOf(epHead))
            h.localStore.replaceFeed(listOf(completedNext, completedLast))

            h.api.onSyncUpNext = {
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
            h.api.userEpisodesByPodcast["pod-fn"] = listOf(
                UserPodcastEpisodeDto(uuid = "feed-done-next", duration = 1200.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, playedUpTo = 1200.0),
            )
            h.api.userEpisodesByPodcast["pod-fl"] = listOf(
                UserPodcastEpisodeDto(uuid = "feed-done-last", duration = 900.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, playedUpTo = 900.0),
            )
            h.api.newReleases = listOf(
                NewReleaseEpisodeDto(uuid = "feed-done-next", podcastUuid = "pod-fn", podcastTitle = "Pod FN", published = "2026-12-04T10:00:00Z", duration = 1200.0, playedUpTo = 1200.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
                NewReleaseEpisodeDto(uuid = "feed-done-last", podcastUuid = "pod-fl", podcastTitle = "Pod FL", published = "2026-12-03T10:00:00Z", duration = 900.0, playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
            )

            assertTrue(h.coordinator.playFeedEpisodeNext(completedNext))
            assertTrue(h.coordinator.playFeedEpisodeLast(completedLast))
            drainTasks()

            assertEquals(listOf("ep-head", "feed-done-next", "feed-done-last"), h.localStore.getQueue().map { it.uuid })
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, h.localStore.getEpisode("feed-done-next")!!.playingStatus)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, h.localStore.getEpisode("feed-done-last")!!.playingStatus)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, h.localStore.getFeedEpisode("feed-done-next")!!.playingStatus)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, h.localStore.getFeedEpisode("feed-done-last")!!.playingStatus)
            assertEquals(0L, h.localStore.getFeedEpisode("feed-done-next")!!.playedUpToMs)
            assertEquals(0L, h.localStore.getFeedEpisode("feed-done-last")!!.playedUpToMs)
        }

    @Test
    fun `markPlayedAndAdvance and removeFromUpNext preserve local feed status and progress across lagging new_releases`() =
        runTest {
            var nowMs = 6_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
            )
            val epDone = makeQueuedEpisode("ep-done", 0, podcastUuid = "pod-1", durationSec = 1800L)
            val epRem = makeQueuedEpisode("ep-rem", 1, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 300_000L)
            val epKeep = makeQueuedEpisode("ep-keep", 2, podcastUuid = "pod-1", durationSec = 1200L)
            h.localStore.replaceQueue(listOf(epDone, epRem, epKeep))
            h.localStore.replaceFeed(
                listOf(
                    makeFeedEpisode("ep-done", podcastUuid = "pod-1", durationSec = 1800L),
                    makeFeedEpisode("ep-rem", podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 300_000L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                    makeFeedEpisode("ep-keep", podcastUuid = "pod-1", durationSec = 1200L),
                ),
            )
            h.localStore.recordPlaybackProgressTransaction("ep-rem", 300_000L, 1_800_000L, nowMs)

            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.newReleases = listOf(
                NewReleaseEpisodeDto(uuid = "ep-done", podcastUuid = "pod-1", podcastTitle = "History Pod", published = "2026-12-04T10:00:00Z", duration = 1800.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                NewReleaseEpisodeDto(uuid = "ep-rem", podcastUuid = "pod-1", podcastTitle = "History Pod", published = "2026-12-03T10:00:00Z", duration = 1800.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                NewReleaseEpisodeDto(uuid = "ep-keep", podcastUuid = "pod-1", podcastTitle = "History Pod", published = "2026-12-02T10:00:00Z", duration = 1200.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            h.coordinator.markPlayedAndAdvance("ep-done", autoPlayNext = false)
            assertTrue(h.coordinator.removeFromUpNext("ep-rem"))
            drainTasks()

            assertEquals(EpisodePlayingStatus.COMPLETED.code, h.localStore.getFeedEpisode("ep-done")!!.playingStatus)
            assertEquals(1_800_000L, h.localStore.getFeedEpisode("ep-done")!!.playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, h.localStore.getFeedEpisode("ep-rem")!!.playingStatus)
            assertEquals(300_000L, h.localStore.getFeedEpisode("ep-rem")!!.playedUpToMs)

            nowMs += 30_000L
            h.coordinator.syncNow(silent = false, forceFeed = true).getOrThrow()
            assertEquals(EpisodePlayingStatus.COMPLETED.code, h.localStore.getFeedEpisode("ep-done")!!.playingStatus)
            assertEquals(1_800_000L, h.localStore.getFeedEpisode("ep-done")!!.playedUpToMs)
        }

    @Test
    fun `markPlayedAndAdvance and remote COMPLETED reconcile update feed, paused index-0 playLast sets autoPlay false, and refreshFeedIfStaleAsync honors pending outbox`() =
        runTest {
            var nowMs = 8_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
            )
            val epA = makeQueuedEpisode("ep-a", 0, podcastUuid = "pod-1", durationSec = 1800L)
            val epB = makeQueuedEpisode("ep-b", 1, podcastUuid = "pod-1", durationSec = 1200L)
            h.localStore.replaceQueue(listOf(epA, epB))
            h.localStore.replaceFeed(
                listOf(
                    makeFeedEpisode("ep-a", podcastUuid = "pod-1", durationSec = 1800L),
                    makeFeedEpisode("ep-b", podcastUuid = "pod-1", durationSec = 1200L),
                ),
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.newReleases = listOf(
                NewReleaseEpisodeDto(uuid = "ep-a", podcastUuid = "pod-1", podcastTitle = "History Pod", published = "2026-12-04T10:00:00Z", duration = 1800.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                NewReleaseEpisodeDto(uuid = "ep-b", podcastUuid = "pod-1", podcastTitle = "History Pod", published = "2026-12-03T10:00:00Z", duration = 1200.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            h.bridge.activelyPlayingUuid = null
            assertTrue(h.coordinator.playLast(epA))
            assertEquals(listOf("ep-b", "ep-a"), h.localStore.getQueue().map { it.uuid })
            assertEquals("ep-b" to false, h.bridge.activeChanges.last())

            h.coordinator.markPlayedAndAdvance("ep-b", autoPlayNext = false)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, h.localStore.getFeedEpisode("ep-b")!!.playingStatus)
            assertEquals(1_200_000L, h.localStore.getFeedEpisode("ep-b")!!.playedUpToMs)

            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-a", playedUpTo = 1800.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, duration = 1800.0),
            )
            h.coordinator.syncNow(silent = false).getOrThrow()
            drainTasks()
            assertTrue(h.localStore.getQueue().isEmpty())
            assertEquals(EpisodePlayingStatus.COMPLETED.code, h.localStore.getFeedEpisode("ep-a")!!.playingStatus)
            assertEquals(1_800_000L, h.localStore.getFeedEpisode("ep-a")!!.playedUpToMs)

            nowMs += SyncCoordinator.FEED_SYNC_TTL_MS + 1_000L
            h.localStore.addOutboxEntry(
                SyncOutboxEntity(type = OutboxActionType.EPISODE_MARK_PLAYED, episodeUuid = "ep-done-pending", podcastUuid = "pod-1", positionSec = 1500L, durationSec = 1500L, playingStatus = EpisodePlayingStatus.COMPLETED.code, clientModifiedMs = nowMs),
            )
            h.localStore.addOutboxEntry(
                SyncOutboxEntity(type = OutboxActionType.EPISODE_PROGRESS, episodeUuid = "ep-prog-pending", podcastUuid = "pod-1", positionSec = 420L, durationSec = 1000L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code, clientModifiedMs = nowMs),
            )
            h.api.newReleases = listOf(
                NewReleaseEpisodeDto(uuid = "ep-done-pending", podcastUuid = "pod-1", podcastTitle = "History Pod", published = "2026-12-04T12:00:00Z", duration = 0.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                NewReleaseEpisodeDto(uuid = "ep-prog-pending", podcastUuid = "pod-1", podcastTitle = "History Pod", published = "2026-12-04T11:00:00Z", duration = 0.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            h.coordinator.refreshFeedIfStaleAsync().join()

            val doneFeed = h.localStore.getFeedEpisode("ep-done-pending")!!
            assertEquals(EpisodePlayingStatus.COMPLETED.code, doneFeed.playingStatus)
            assertEquals(1_500_000L, doneFeed.playedUpToMs)
            assertEquals(1500L, doneFeed.durationSec)

            val progFeed = h.localStore.getFeedEpisode("ep-prog-pending")!!
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, progFeed.playingStatus)
            assertEquals(420_000L, progFeed.playedUpToMs)
            assertEquals(1000L, progFeed.durationSec)
        }

    @Test
    fun `remote COMPLETED stops actively playing episode, removes it from Up Next, deletes audio, and switches to next head paused`() =
        runTest {
            var nowMs = 1_700_000_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 1_699_999_000_000L, lastLocalInteractionEpochMs = 1_699_999_500_000L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs++ },
            )
            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-A", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 600_000L),
                    makeQueuedEpisode("ep-B", 1, podcastUuid = "pod-1", durationSec = 1200L, playedUpToMs = 0L),
                ),
            )
            h.bridge.activelyPlayingUuid = "ep-A"

            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-A", playedUpTo = 1800.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, duration = 1800.0),
                UserPodcastEpisodeDto(uuid = "ep-B", playedUpTo = 45.5, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code, duration = 1200.0),
            )

            h.coordinator.syncNow(silent = true, forceEpisodeReconcile = true).getOrThrow()
            drainTasks()

            assertEquals(listOf("ep-B"), h.localStore.getQueue().map { it.uuid })
            assertEquals(45_500L, h.localStore.getEpisode("ep-B")?.playedUpToMs)
            assertTrue("ep-A" in h.downloads.deletedEpisodeUuids)
            assertEquals(listOf("ep-B" to false), h.bridge.activeChanges)
            assertNull(h.bridge.activelyPlayingUuid)
        }

    @Test
    fun `remote Up Next with serverModified newer than lastLocalInteractionEpochMs overrides active playback while older serverModified pins active episode`() =
        runTest {
            var nowMs = 1_700_000_100_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 1_700_000_000_000L, lastLocalInteractionEpochMs = 1_700_000_050_000L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs++ },
            )
            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-A", 0, podcastUuid = "pod-1"),
                    makeQueuedEpisode("ep-B", 1, podcastUuid = "pod-1"),
                ),
            )
            h.bridge.activelyPlayingUuid = "ep-A"

            h.api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 1_700_000_090L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-1"), UpNextEpisodeDto(uuid = "ep-A", podcast = "pod-1")),
                    ),
                )
            }
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-B", playedUpTo = 10.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-A", playedUpTo = 30.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
            )

            h.coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()

            assertEquals(listOf("ep-B", "ep-A"), h.localStore.getQueue().map { it.uuid })
            assertTrue(h.localStore.getOutboxEntries().none { it.type == OutboxActionType.UP_NEXT_PLAY_NOW })
            assertEquals(listOf("ep-B" to false), h.bridge.activeChanges)
            assertNull(h.bridge.activelyPlayingUuid)

            h.bridge.activeChanges.clear()
            h.bridge.activelyPlayingUuid = "ep-B"
            h.prefs.lastLocalInteractionEpochMs = 1_700_000_200_000L
            h.api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 1_700_000_150_000L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "ep-A", podcast = "pod-1"), UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-1")),
                    ),
                )
            }

            h.coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()

            assertEquals(listOf("ep-B", "ep-A"), h.localStore.getQueue().map { it.uuid })
            assertTrue(h.localStore.getOutboxEntries().any { it.type == OutboxActionType.UP_NEXT_PLAY_NOW && it.episodeUuid == "ep-B" })
            assertTrue(h.bridge.activeChanges.isEmpty())
            assertEquals("ep-B", h.bridge.activelyPlayingUuid)
        }

    @Test
    fun `stale offline EPISODE_PROGRESS is dropped instead of clobbering remote COMPLETED while fresh explicit replay still flushes`() =
        runTest {
            var nowMs = 2_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1"),
                network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                clockMs = { nowMs },
            )
            val epStale = makeQueuedEpisode("ep-stale", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 300_000L)
            val epReplay = makeFeedEpisode(uuid = "ep-replay", podcastUuid = "pod-2", durationSec = 1200L, playedUpToMs = 1_200_000L, playingStatus = EpisodePlayingStatus.COMPLETED.code)
            h.localStore.replaceQueue(listOf(epStale))
            h.localStore.replaceFeed(listOf(epReplay))

            h.coordinator.recordPlaybackProgress("ep-stale", positionMs = 320_000L, durationMs = 1_800_000L, flushRemote = false)
            drainTasks()
            assertEquals(1, h.localStore.getOutboxEntries().size)

            nowMs += 10_000L
            h.coordinator.playFeedEpisode(epReplay)
            drainTasks()

            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-stale", duration = 1800.0, playedUpTo = 1800.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
            )
            h.api.userEpisodesByPodcast["pod-2"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-replay", duration = 1200.0, playedUpTo = 1200.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
            )

            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            runCurrent()
            advanceTimeBy(SyncCoordinator.RECONNECT_SYNC_DEBOUNCE_MS + 1L)
            drainTasks()

            assertTrue(h.api.episodeProgressRequests.none { it.uuid == "ep-stale" })
            assertTrue(h.api.episodeProgressRequests.any { it.uuid == "ep-replay" && it.status == EpisodePlayingStatus.NOT_PLAYED.code })
            assertEquals(listOf("ep-replay"), h.localStore.getQueue().map { it.uuid })
            assertEquals(1, h.api.userEpisodesCalls.count { it == "pod-1" })
        }

    @Test
    fun `onPlaybackResumeRequested reconciles stale resume by force-seeking active player, stopping if completed, and cancelling on explicit seek`() =
        runTest {
            var nowMs = 3_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
            )
            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 60_000L),
                    makeQueuedEpisode("ep-2", 1, podcastUuid = "pod-1", durationSec = 1200L, playedUpToMs = 0L),
                ),
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 60.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            h.coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()
            h.bridge.remoteSeeks.clear()
            h.bridge.remoteSeeksWithForce.clear()

            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 1_000L
            h.bridge.activelyPlayingUuid = "ep-1"
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 420.5, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            h.coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()

            assertEquals(420_500L, h.localStore.getEpisode("ep-1")?.playedUpToMs)
            assertEquals(listOf(Triple("ep-1", 420_500L, true)), h.bridge.remoteSeeksWithForce)
            assertEquals(nowMs, h.prefs.lastLocalInteractionEpochMs)

            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 1_000L
            val fetchGate = CompletableDeferred<List<UserPodcastEpisodeDto>>()
            h.api.onFetchUserPodcastEpisodes = { fetchGate.await() }
            h.bridge.remoteSeeksWithForce.clear()

            h.coordinator.onPlaybackResumeRequested("ep-1")
            runCurrent()
            h.coordinator.recordLocalInteraction(nowMs)
            fetchGate.complete(
                listOf(
                    UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                    UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                ),
            )
            drainTasks()

            assertTrue("Expected explicit user seek to cancel force-seek on active playback", h.bridge.remoteSeeksWithForce.isEmpty())

            h.api.onFetchUserPodcastEpisodes = null
            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 1_000L
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 1800.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            h.coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()

            assertEquals(listOf("ep-2"), h.localStore.getQueue().map { it.uuid })
            assertEquals(listOf("ep-2" to false), h.bridge.activeChanges)
            assertNull(h.bridge.activelyPlayingUuid)
        }

    @Test
    fun `syncNow failure and offline early-return clear awaitingResumeReconcileForUuid, and fresh or offline resume records local interaction`() =
        runTest {
            var nowMs = 4_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
            )
            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 60_000L),
                    makeQueuedEpisode("ep-2", 1, podcastUuid = "pod-1", durationSec = 1200L, playedUpToMs = 0L),
                ),
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 60.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )

            h.coordinator.syncNow(silent = true).getOrThrow()
            drainTasks()
            assertEquals(0L, h.prefs.lastLocalInteractionEpochMs)

            nowMs += 3_000L
            val upNextCallsBeforeFresh = h.api.upNextRequests.size
            h.coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()
            assertEquals(nowMs, h.prefs.lastLocalInteractionEpochMs)
            assertEquals(upNextCallsBeforeFresh, h.api.upNextRequests.size)

            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 5_000L
            h.network.setState(isConnected = false, isUnmeteredWifi = false)
            h.coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()
            assertEquals(nowMs, h.prefs.lastLocalInteractionEpochMs)

            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 5_000L
            h.bridge.activelyPlayingUuid = "ep-1"
            h.bridge.remoteSeeksWithForce.clear()
            h.api.onSyncUpNext = { throw IOException("Transient failure") }
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            drainTasks()
            h.coordinator.onPlaybackResumeRequested("ep-1")
            drainTasks()

            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 500.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )
            h.coordinator.syncNow(silent = false).getOrThrow()
            drainTasks()
            assertTrue("Expected failed syncNow to clear awaitingResumeReconcileForUuid", h.bridge.remoteSeeksWithForce.isEmpty())

            nowMs += SyncCoordinator.RESUME_RECONCILE_STALE_MS + 5_000L
            h.coordinator.onPlaybackResumeRequested("ep-1")
            h.network.setState(isConnected = false, isUnmeteredWifi = false)
            drainTasks()

            h.bridge.remoteSeeksWithForce.clear()
            h.api.userEpisodesByPodcast["pod-1"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-1", playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                UserPodcastEpisodeDto(uuid = "ep-2", playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
            )
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            drainTasks()
            assertTrue("Expected offline early-return to clear awaitingResumeReconcileForUuid", h.bridge.remoteSeeksWithForce.isEmpty())
        }

    @Test
    fun `stale offline progress skips push on prefetch failure and drops stale IN_PROGRESS predating last sync`() =
        runTest {
            val nowMs = 600_000L
            var failPrefetch = true
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(lastSyncEpochMs = 500_000L),
                clockMs = { nowMs },
                attachBridge = false,
            )
            h.api.onFetchUserPodcastEpisodes = {
                if (failPrefetch) {
                    throw IOException("Transient network error")
                } else {
                    listOf(UserPodcastEpisodeDto(uuid = "ep-1", duration = 1800.0, playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code))
                }
            }
            h.localStore.replaceQueue(listOf(makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", playedUpToMs = 120_000L)))
            h.localStore.addOutboxEntry(
                SyncOutboxEntity(
                    type = OutboxActionType.EPISODE_PROGRESS,
                    episodeUuid = "ep-1",
                    podcastUuid = "pod-1",
                    positionSec = 120L,
                    durationSec = 1800L,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    clientModifiedMs = 450_000L,
                ),
            )

            h.coordinator.flushProgressOutbox()
            assertTrue(h.api.episodeProgressRequests.isEmpty())
            assertEquals(1, h.localStore.getOutboxEntries().size)

            failPrefetch = false
            h.coordinator.syncNow(silent = false, includeFeed = false).getOrThrow()
            assertTrue(h.api.episodeProgressRequests.isEmpty())
            assertTrue(h.localStore.getOutboxEntries().isEmpty())
            assertEquals(900_000L, h.localStore.getEpisode("ep-1")?.playedUpToMs)
        }

    @Test
    fun `poison 4xx outbox entry is quarantined without blocking valid entries, blank podcastUuid is retained, and Up Next outbox survives missing episodes`() =
        runTest {
            val h = createSyncCoordinatorHarness(clockMs = { 5_000L }, attachBridge = false)
            h.api.apply {
                onUpdateEpisodeProgress = { req ->
                    if (req.uuid == "ep-poison") throw PocketCastsApiException(400, "Bad episode")
                }
                onSyncUpNext = { UpNextSyncResult.Success(UpNextSyncResponse(serverModified = 999L, episodes = null)) }
            }

            h.localStore.addOutboxEntry(
                SyncOutboxEntity(type = OutboxActionType.EPISODE_PROGRESS, episodeUuid = "ep-blank-pod", podcastUuid = "", positionSec = 10L, durationSec = 100L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code, clientModifiedMs = 1_000L),
            )
            h.localStore.addOutboxEntry(
                SyncOutboxEntity(type = OutboxActionType.EPISODE_PROGRESS, episodeUuid = "ep-poison", podcastUuid = "pod-1", positionSec = 20L, durationSec = 100L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code, clientModifiedMs = 2_000L),
            )
            h.localStore.addOutboxEntry(
                SyncOutboxEntity(type = OutboxActionType.EPISODE_PROGRESS, episodeUuid = "ep-good", podcastUuid = "pod-1", positionSec = 30L, durationSec = 100L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code, clientModifiedMs = 3_000L),
            )
            h.localStore.addOutboxEntry(
                SyncOutboxEntity(type = OutboxActionType.UP_NEXT_PLAY_NOW, episodeUuid = "ep-good", podcastUuid = "pod-1", clientModifiedMs = 4_000L),
            )

            val res = h.coordinator.syncNow(silent = false, includeFeed = false)
            assertTrue("Missing episodes in UpNextSyncResponse must fail sync", res.isFailure)

            assertEquals(listOf("ep-poison", "ep-good"), h.api.episodeProgressRequests.map { it.uuid })
            val remaining = h.localStore.getOutboxEntries()
            assertTrue(remaining.any { it.episodeUuid == "ep-blank-pod" })
            assertTrue(remaining.any { it.type == OutboxActionType.UP_NEXT_PLAY_NOW })
            assertFalse(remaining.any { it.episodeUuid == "ep-poison" })
            assertFalse(remaining.any { it.episodeUuid == "ep-good" && it.type == OutboxActionType.EPISODE_PROGRESS })
        }

    @Test
    fun `local PLAY_NOW during feed fetch is not pruned or stomped by sync tail`() = runTest {
        val feedGate = CompletableDeferred<Unit>()
        val feedStarted = CompletableDeferred<Unit>()
        val h = createSyncCoordinatorHarness()
        h.api.apply {
            onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 100L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "ep-a", podcast = "pod-1", title = "Ep A", url = "https://cdn.example.com/a.mp3")),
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
        h.localStore.replaceQueue(listOf(epA))
        h.localStore.replaceFeed(listOf(epNew))

        val syncJob = launch { h.coordinator.syncNow(silent = false, includeFeed = true, forceFeed = true) }
        feedStarted.await()

        h.coordinator.playFeedEpisode(epNew)
        assertEquals(listOf("ep-new", "ep-a"), h.localStore.getQueue().map { it.uuid })
        val activeChangesAfterTap = h.bridge.activeChanges.size

        feedGate.complete(Unit)
        syncJob.join()

        assertEquals(listOf("ep-new", "ep-a"), h.downloads.reconciledQueues.last())
        assertEquals(activeChangesAfterTap, h.bridge.activeChanges.size)
        assertEquals("ep-new", h.bridge.activelyPlayingUuid)
    }

    @Test
    fun `EPISODE_MARK_UNPLAYED bypasses stale remote COMPLETED discard and markCandidatePlayed splits cleanly on queue membership`() =
        runTest {
            var nowMs = 3_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1"),
                network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                clockMs = { nowMs },
            )
            val epQ0 = makeQueuedEpisode("ep-q0", 0, podcastUuid = "pod-1", durationSec = 1800L, playedUpToMs = 600_000L)
            val epQ1 = makeQueuedEpisode("ep-q1", 1, podcastUuid = "pod-1", durationSec = 1200L)
            val epFeedOnly = makeFeedEpisode(uuid = "ep-feed-only", podcastUuid = "pod-2", durationSec = 900L, playedUpToMs = 900_000L, playingStatus = EpisodePlayingStatus.COMPLETED.code)
            h.localStore.replaceQueue(listOf(epQ0, epQ1))
            h.localStore.replaceFeed(listOf(epFeedOnly))

            assertFalse(h.coordinator.markCandidatePlayed(QueueCandidate(uuid = "ep-x", podcastUuid = "")))
            assertFalse(h.coordinator.markCandidateUnplayed(QueueCandidate(uuid = "ep-x", podcastUuid = "  ")))

            assertTrue(h.coordinator.markCandidateUnplayed(epQ0.toQueueCandidate()))
            drainTasks()
            assertEquals(0L, h.localStore.getEpisode("ep-q0")?.playedUpToMs)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, h.localStore.getEpisode("ep-q0")?.playingStatus)
            assertEquals(Triple("ep-q0", 0L, true), h.bridge.remoteSeeksWithForce.last())

            assertTrue(h.coordinator.markCandidateUnplayed(epFeedOnly.toQueueCandidate()))
            drainTasks()
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, h.localStore.getFeedEpisode("ep-feed-only")?.playingStatus)
            assertEquals(0L, h.localStore.getFeedEpisode("ep-feed-only")?.playedUpToMs)

            nowMs += 3 * 60_000L
            h.api.userEpisodesByPodcast["pod-2"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-feed-only", duration = 900.0, playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
            )
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            h.coordinator.syncNow(silent = false, includeFeed = false)
            drainTasks()
            assertTrue(
                h.api.episodeProgressRequests.any {
                    it.uuid == "ep-feed-only" && it.status == EpisodePlayingStatus.NOT_PLAYED.code && it.position == 0L
                },
            )

            h.network.setState(isConnected = false, isUnmeteredWifi = false)
            assertTrue(h.coordinator.markCandidatePlayed(epFeedOnly.toQueueCandidate()))
            drainTasks()
            assertEquals(listOf("ep-q0", "ep-q1"), h.localStore.getQueue().map { it.uuid })
            assertEquals(EpisodePlayingStatus.COMPLETED.code, h.localStore.getFeedEpisode("ep-feed-only")?.playingStatus)
            val nonQueuedOutbox = h.localStore.getOutboxEntries()
            assertEquals(1, nonQueuedOutbox.size)
            assertEquals(OutboxActionType.EPISODE_MARK_PLAYED, nonQueuedOutbox[0].type)

            assertTrue(h.coordinator.markCandidatePlayed(epQ0.toQueueCandidate(), autoPlayNext = true))
            drainTasks()
            assertEquals(listOf("ep-q1"), h.localStore.getQueue().map { it.uuid })
            assertTrue("ep-q0" in h.downloads.deletedEpisodeUuids)
            assertEquals("ep-q1" to true, h.bridge.activeChanges.last())
            val queuedTypes = h.localStore.getOutboxEntries().filter { it.episodeUuid == "ep-q0" }.map { it.type }
            assertEquals(listOf(OutboxActionType.EPISODE_MARK_PLAYED, OutboxActionType.UP_NEXT_REMOVE), queuedTypes)
        }

    @Test
    fun `playCandidateNow with startPositionMs handles index-0, completed episodes, clamping, and prevents sync snap-back`() =
        runTest {
            var nowMs = 4_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1"),
                network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                clockMs = { nowMs },
            )
            val epHead = makeQueuedEpisode("ep-head", 0, podcastUuid = "pod-1", durationSec = 1000L, playedUpToMs = 100_000L)
            val epCompleted = makeFeedEpisode(uuid = "ep-done", podcastUuid = "pod-2", durationSec = 600L, playedUpToMs = 600_000L, playingStatus = EpisodePlayingStatus.COMPLETED.code)
            h.localStore.replaceQueue(listOf(epHead))
            h.localStore.replaceFeed(listOf(epCompleted))

            assertTrue(h.coordinator.playCandidateNow(epHead.toQueueCandidate(), startPositionMs = null))
            drainTasks()
            assertEquals(Triple("ep-head", true, null), h.bridge.activeChangesWithSeek.last())
            assertTrue(h.localStore.getOutboxEntries().isEmpty())

            nowMs += 1_000L
            assertTrue(h.coordinator.playCandidateNow(epHead.toQueueCandidate(), startPositionMs = 2_500_000L))
            drainTasks()
            assertEquals(1_000_000L, h.localStore.getEpisode("ep-head")?.playedUpToMs)
            assertEquals(Triple("ep-head", true, 1_000_000L), h.bridge.activeChangesWithSeek.last())
            assertTrue(h.localStore.getOutboxEntries().none { it.type == OutboxActionType.UP_NEXT_PLAY_NOW })
            assertTrue(h.localStore.getOutboxEntries().any { it.type == OutboxActionType.EPISODE_PROGRESS && it.positionSec == 1000L })

            nowMs += 1_000L
            assertTrue(h.coordinator.playCandidateNow(epCompleted.toQueueCandidate(), startPositionMs = 120_000L))
            drainTasks()
            assertEquals("ep-done", h.localStore.getQueue().first().uuid)
            assertEquals(120_000L, h.localStore.getQueue().first().playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, h.localStore.getQueue().first().playingStatus)
            assertEquals(120_000L, h.localStore.getFeedEpisode("ep-done")?.playedUpToMs)
            assertEquals(Triple("ep-done", true, 120_000L), h.bridge.activeChangesWithSeek.last())

            h.bridge.activelyPlayingUuid = null
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.userEpisodesByPodcast["pod-2"] = listOf(
                UserPodcastEpisodeDto(uuid = "ep-done", duration = 600.0, playedUpTo = 600.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
            )
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            h.coordinator.syncNow(silent = false, includeFeed = false)
            drainTasks()
            assertEquals("ep-done", h.localStore.getQueue().first().uuid)
            assertEquals(120_000L, h.localStore.getQueue().first().playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, h.localStore.getQueue().first().playingStatus)
        }

    @Test
    fun `enrichAndReconcileEpisodes preserves non-idempotent offline PLAY_NEXT plus REMOVE order without double replay`() =
        runTest {
            var nowMs = 8_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "u1"),
                network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false)),
                clockMs = { nowMs },
                attachBridge = false,
            )
            val epA = makeQueuedEpisode("A", 0, podcastUuid = "pod-a", durationSec = 600L)
            val epB = makeQueuedEpisode("B", 1, podcastUuid = "pod-b", durationSec = 600L)
            val epC = makeQueuedEpisode("C", 2, podcastUuid = "pod-c", durationSec = 600L)
            h.localStore.replaceQueue(listOf(epA, epB, epC))

            nowMs += 1_000L
            assertTrue(h.coordinator.playNext(epC))
            nowMs += 1_000L
            assertTrue(h.coordinator.removeFromUpNext("A"))
            drainTasks()
            assertEquals(listOf("C", "B"), h.localStore.getQueue().map { it.uuid })

            val beforeTxCount = h.localStore.transactionCount
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.userEpisodesByPodcast["pod-c"] = listOf(UserPodcastEpisodeDto(uuid = "C", duration = 600.0, playedUpTo = 120.0, playingStatus = 2))
            h.localStore.replaceQueue(listOf(epA, epB, epC))
            h.localStore.deleteOutboxEntries(h.localStore.getOutboxEntries().map { it.id })
            h.localStore.replaceFeed(listOf(makeFeedEpisode("C", podcastUuid = "pod-c", durationSec = 600L, playedUpToMs = 0L)))
            var mutatedDuringEnrich = false
            val baseApi = object : PocketCastsApi by h.api {
                override suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto> {
                    if (!mutatedDuringEnrich) {
                        mutatedDuringEnrich = true
                        nowMs += 1_000L
                        h.coordinator.playNext(epC)
                        nowMs += 1_000L
                        h.coordinator.removeFromUpNext("A")
                    }
                    return h.api.fetchUserPodcastEpisodes(podcastUuid)
                }
            }
            val coordinator2 = SyncCoordinator(
                api = baseApi,
                authStore = h.authStore,
                localStore = h.localStore,
                appPreferences = h.prefs,
                downloadController = h.downloads,
                networkMonitor = h.network,
                scope = backgroundScope,
                ioDispatcher = h.dispatcher,
                clockMs = { nowMs },
            )
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            val syncRes = coordinator2.syncNow(silent = false, includeFeed = false, forceEpisodeReconcile = true)
            assertTrue(syncRes.isSuccess)
            drainTasks()

            assertTrue(mutatedDuringEnrich)
            assertEquals(listOf("C", "B"), h.localStore.getQueue().map { it.uuid })
            assertTrue(h.localStore.transactionCount > beforeTxCount)
        }

    @Test
    fun `recordPlaybackProgress rejects signed-out state and stale session epoch without mutating local store`() =
        runTest {
            val nowMs = 9_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
                attachBridge = false,
            )
            h.localStore.replaceQueue(listOf(makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", playedUpToMs = 10_000L)))

            h.coordinator.recordPlaybackProgress(
                uuid = "ep-1",
                positionMs = 99_000L,
                durationMs = 600_000L,
                flushRemote = true,
                expectedSessionEpoch = 999L,
            )
            drainTasks()
            assertEquals(10_000L, h.localStore.getEpisode("ep-1")?.playedUpToMs)
            assertTrue(h.localStore.getOutboxEntries().isEmpty())

            h.authStore.clear()
            drainTasks()
            h.localStore.replaceQueue(listOf(makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1", playedUpToMs = 10_000L)))
            val interactionBefore = h.prefs.lastLocalInteractionEpochMs
            h.coordinator.recordPlaybackProgress(
                uuid = "ep-1",
                positionMs = 123_000L,
                durationMs = 600_000L,
                flushRemote = true,
            )
            drainTasks()
            assertEquals(10_000L, h.localStore.getEpisode("ep-1")?.playedUpToMs)
            assertEquals(interactionBefore, h.prefs.lastLocalInteractionEpochMs)
            assertTrue(h.localStore.getOutboxEntries().isEmpty())
        }
}
