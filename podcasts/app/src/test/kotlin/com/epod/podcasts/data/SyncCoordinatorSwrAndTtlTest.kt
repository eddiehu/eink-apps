package com.epod.podcasts.data

import android.content.ComponentCallbacks2
import com.epod.eink.system.NetworkState
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PocketCastsApiException
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastDto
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
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.toQueueCandidate
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.data.media.EpisodeNotesTarget
import com.epod.podcasts.data.media.MonochromeArtworkRepository
import com.epod.podcasts.data.sync.SyncCoordinator
import com.epod.podcasts.data.sync.SyncStatus

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorSwrAndTtlTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `silent sync keeps Synced status without Syncing flash, skips episode fan-out on 304 within TTL, and respects forceEpisodeReconcile`() =
        runTest {
            var nowMs = 1_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(upNextServerModified = 500L),
                clockMs = { nowMs },
                attachBridge = false,
            )
            h.localStore.replaceQueue(listOf(makeQueuedEpisode("E1", 0, podcastUuid = "pod-1")))
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }

            // Initial non-silent sync establishes Synced status and lastFullReconcileEpochMs
            h.coordinator.syncNow(silent = false).getOrThrow()
            assertEquals(1, h.api.userEpisodesCalls.size)
            assertTrue(h.coordinator.syncStatusFlow.value is SyncStatus.Synced)

            val observedStatuses = mutableListOf<SyncStatus>()
            backgroundScope.launch(h.dispatcher) {
                h.coordinator.syncStatusFlow.collect { observedStatuses.add(it) }
            }
            runCurrent()
            observedStatuses.clear()

            // 60s later: silent background poll gets 304 Not Modified -> skips /user/podcast/episodes & never emits Syncing!
            nowMs += 60_000L
            h.coordinator.syncNow(silent = true).getOrThrow()
            runCurrent()

            assertEquals(1, h.api.userEpisodesCalls.size)
            assertTrue(observedStatuses.none { it is SyncStatus.Syncing })
            assertTrue(h.coordinator.syncStatusFlow.value is SyncStatus.Synced)

            // Still within TTL: forceEpisodeReconcile = true overrides 304 TTL even when silent = true
            h.coordinator.syncNow(silent = true, forceEpisodeReconcile = true).getOrThrow()
            runCurrent()
            assertEquals(2, h.api.userEpisodesCalls.size)
            assertTrue(observedStatuses.none { it is SyncStatus.Syncing })

            // 5 minutes later: TTL expires -> silent sync refreshes episode states while still avoiding Syncing flash
            nowMs += SyncCoordinator.FULL_RECONCILE_TTL_MS
            h.coordinator.syncNow(silent = true).getOrThrow()
            runCurrent()

            assertEquals(3, h.api.userEpisodesCalls.size)
            assertTrue(observedStatuses.none { it is SyncStatus.Syncing })
        }

    @Test
    fun `direct user switch wipes prior user data, active playback pins index 0, offline emits Offline, and 304 respects TTL`() =
        runTest {
            var nowMs = 1_000_000L
            val h = createSyncCoordinatorHarness(
                session = AuthSession("tok-A", "ref-A", "a@epod.dev", "user-A"),
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "user-A"),
                clockMs = { nowMs },
            )

            val epA = makeQueuedEpisode("ep-A", 0, podcastUuid = "pod-A")
            val epB = makeQueuedEpisode("ep-B", 1, podcastUuid = "pod-B")
            h.localStore.replaceQueue(listOf(epA, epB))
            h.localStore.recordPlaybackProgressTransaction("ep-A", 45_000L, 1800_000L, nowMs)
            h.coordinator.recordLocalInteraction(nowMs)
            h.network.setState(isConnected = false, isUnmeteredWifi = false)
            val offlineResult = h.coordinator.syncNow()
            assertTrue(offlineResult.isSuccess)
            assertEquals(SyncStatus.Offline(1), h.coordinator.syncStatusFlow.value)

            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            h.bridge.activelyPlayingUuid = "ep-A"
            h.api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 200L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-B", title = "Episode B"), UpNextEpisodeDto(uuid = "ep-A", podcast = "pod-A", title = "Episode A")),
                    ),
                )
            }
            h.api.podcastMetadataByUuid["pod-A"] = PodcastCacheInfoDto(
                uuid = "pod-A",
                title = "Pod A",
                episodes = listOf(PodcastCacheEpisodeDto(uuid = "ep-A", duration = 1800.0, url = "https://cdn.example.com/ep-A.mp3")),
            )
            h.api.podcastMetadataByUuid["pod-B"] = PodcastCacheInfoDto(
                uuid = "pod-B",
                title = "Pod B",
                episodes = listOf(PodcastCacheEpisodeDto(uuid = "ep-B", duration = 1800.0, url = "https://cdn.example.com/ep-B.mp3")),
            )

            h.coordinator.syncNow().getOrThrow()
            drainTasks()
            assertEquals(listOf("ep-A", "ep-B"), h.localStore.getQueue().map { it.uuid })

            h.api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 201L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "ep-A", podcast = "pod-A", title = "Episode A"), UpNextEpisodeDto(uuid = "ep-B", podcast = "pod-B", title = "Episode B")),
                    ),
                )
            }
            h.coordinator.syncNow().getOrThrow()
            assertTrue(h.localStore.getOutboxEntries().isEmpty())

            h.api.userEpisodesCalls.clear()
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            nowMs += 60_000L
            h.coordinator.syncNow(silent = true).getOrThrow()
            assertTrue("Silent 304 within TTL must skip userEpisodesCalls", h.api.userEpisodesCalls.isEmpty())

            h.coordinator.syncNow(silent = false).getOrThrow()
            assertTrue("Non-silent 304 within TTL must NOT skip userEpisodesCalls", h.api.userEpisodesCalls.isNotEmpty())

            h.api.userEpisodesCalls.clear()
            nowMs += SyncCoordinator.FULL_RECONCILE_TTL_MS + 1_000L
            h.coordinator.syncNow(silent = true).getOrThrow()
            assertTrue("304 past TTL must NOT skip episode reconcile", h.api.userEpisodesCalls.isNotEmpty())

            h.bridge.activelyPlayingUuid = null
            h.api.loginHandler = { email, _ -> AuthSession("tok-B", "ref-B", email, "user-B").also { h.authStore.saveSession(it) } }
            h.api.onSyncUpNext = {
                UpNextSyncResult.Success(
                    UpNextSyncResponse(
                        serverModified = 300L,
                        episodes = listOf(UpNextEpisodeDto(uuid = "userB-ep", podcast = "pod-B", title = "User B Ep")),
                    ),
                )
            }
            h.coordinator.signIn("b@epod.dev", "pw").getOrThrow()
            drainTasks()

            assertEquals("user-B", h.prefs.getSessionOwnerUserUuid())
            assertEquals(listOf("userB-ep"), h.localStore.getQueue().map { it.uuid })
            assertTrue(h.downloads.deleteAllCalls >= 1)
        }

    @Test
    fun `feed sync resolves titles lazily, obeys TTL, tolerates transient 500s, and wipes on 401 or logout`() =
        runTest {
            var nowMs = 2_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
                attachBridge = false,
            )
            h.api.newReleases = listOf(
                NewReleaseEpisodeDto(uuid = "f-1", podcastUuid = "pod-1", podcastTitle = "Direct Title Show", title = "Newest Release", published = "2026-12-03T12:00:00Z", duration = 1800.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                NewReleaseEpisodeDto(uuid = "f-2", podcast = "pod-2", title = "Archived Completed", published = "2026-12-02T12:00:00Z", duration = 900.0, playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, archived = true),
                NewReleaseEpisodeDto(uuid = "f-deleted", podcastUuid = "pod-3", title = "Deleted Should Filter", published = "2026-12-04T00:00:00Z", isDeleted = true),
            )
            h.api.subscribedPodcasts = listOf(UserPodcastDto(uuid = "pod-2", title = "Subscribed Lookup Show"))

            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.coordinator.syncNow(silent = true).getOrThrow()

            val feed = h.localStore.getFeed()
            assertEquals(listOf("f-1", "f-2"), feed.map { it.uuid })
            assertEquals("Direct Title Show", feed[0].podcastTitle)
            assertEquals("Subscribed Lookup Show", feed[1].podcastTitle)
            assertTrue(feed[1].isArchived)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, feed[1].playingStatus)
            assertEquals(1, h.api.newReleasesCallCount)
            assertEquals(1, h.api.subscribedPodcastsCallCount)
            assertTrue(h.downloads.reconciledQueues.last().isEmpty())

            nowMs += 60_000L
            h.coordinator.refreshFeedIfStaleAsync().join()
            assertEquals(1, h.api.newReleasesCallCount)

            nowMs += SyncCoordinator.FEED_SYNC_TTL_MS + 1_000L
            h.coordinator.refreshFeedIfStaleAsync().join()
            assertEquals(2, h.api.newReleasesCallCount)
            assertEquals(1, h.api.subscribedPodcastsCallCount)

            h.api.onFetchNewReleases = { throw PocketCastsApiException(500, "Feed down") }
            val res = h.coordinator.syncNow(silent = false, forceFeed = true)
            assertTrue(res.isSuccess)
            assertEquals(3, h.api.newReleasesCallCount)
            assertEquals(listOf("f-1", "f-2"), h.localStore.getFeed().map { it.uuid })

            h.api.onSyncUpNext = {
                h.authStore.clear()
                throw PocketCastsApiException(401, "Revoked")
            }
            h.coordinator.syncNow(silent = false)
            drainTasks()
            assertTrue(h.localStore.getFeed().isEmpty())
        }

    @Test
    fun `feed TTL skips empty feed polls and queue mutations, avoids getFeed reads, and forceFeed bypasses TTL`() =
        runTest {
            var nowMs = 7_000_000L
            val backingStore = InMemoryPodcastLocalStore()
            var getFeedCalls = 0
            val countingStore = object : PodcastLocalStore by backingStore {
                override suspend fun getFeed(): List<FeedEpisodeEntity> {
                    getFeedCalls++
                    return backingStore.getFeed()
                }
            }
            val h = createSyncCoordinatorHarness(
                localStore = backingStore,
                localStoreForCoordinator = countingStore,
                prefs = InMemoryAppPreferences(upNextServerModified = 10L, sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.newReleases = emptyList()

            h.coordinator.syncNow(silent = true).getOrThrow()
            assertEquals(1, h.api.newReleasesCallCount)

            val feedSyncingEmissions = mutableListOf<Boolean>()
            backgroundScope.launch(h.dispatcher) {
                h.coordinator.isFeedSyncingFlow.collect { feedSyncingEmissions.add(it) }
            }
            runCurrent()
            feedSyncingEmissions.clear()
            getFeedCalls = 0

            nowMs += 60_000L
            h.coordinator.syncNow(silent = true).getOrThrow()
            h.coordinator.refreshFeedIfStaleAsync().join()
            h.coordinator.syncNow(silent = false, forceFeed = false).getOrThrow()
            nowMs += 60_000L
            h.coordinator.syncNow(silent = true).getOrThrow()
            runCurrent()

            assertEquals(1, h.api.newReleasesCallCount)
            assertEquals(0, getFeedCalls)
            assertTrue(feedSyncingEmissions.none { it })

            val ep1 = makeQueuedEpisode("ep-1", 0)
            val ep2 = makeQueuedEpisode("ep-2", 1)
            val feed3 = makeFeedEpisode("feed-3")
            backingStore.replaceQueue(listOf(ep1, ep2))
            backingStore.replaceFeed(listOf(feed3))

            h.coordinator.playFeedEpisode(feed3)
            assertTrue(h.coordinator.playNext(ep2))
            assertTrue(h.coordinator.removeFromUpNext("ep-2"))
            h.coordinator.markPlayedAndAdvance("feed-3", autoPlayNext = false)
            drainTasks()

            assertEquals(1, h.api.newReleasesCallCount)

            val getFeedCallsBeforePtr = getFeedCalls
            h.coordinator.syncNow(silent = false, forceFeed = true).getOrThrow()
            assertEquals(2, h.api.newReleasesCallCount)
            assertTrue(getFeedCalls > getFeedCallsBeforePtr)

            val getFeedCallsBeforeTtl = getFeedCalls
            nowMs += SyncCoordinator.FEED_SYNC_TTL_MS
            h.coordinator.refreshFeedIfStaleAsync().join()
            assertEquals(3, h.api.newReleasesCallCount)
            assertEquals(getFeedCallsBeforeTtl + 1, getFeedCalls)
        }

    @Test
    fun `nullable remote playingStatus or playedUpTo does not reset local progress to 0 and partial fetch failure does not stamp TTL`() =
        runTest {
            var nowMs = 1_000_000L
            var failPod2 = true
            val h = createSyncCoordinatorHarness(clockMs = { nowMs }, attachBridge = false)
            h.api.apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                onFetchUserPodcastEpisodes = { podId ->
                    if (podId == "pod-2" && failPod2) throw IOException("pod-2 transient 500")
                    listOf(
                        UserPodcastEpisodeDto(uuid = "ep-null-status", duration = 1800.0, playingStatus = null, playedUpTo = null),
                        UserPodcastEpisodeDto(uuid = "ep-null-pos", duration = 1800.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code, playedUpTo = null),
                    )
                }
            }
            h.localStore.replaceQueue(
                listOf(
                    makeQueuedEpisode("ep-null-status", 0, podcastUuid = "pod-1", playedUpToMs = 240_000L),
                    makeQueuedEpisode("ep-null-pos", 1, podcastUuid = "pod-1", playedUpToMs = 360_000L),
                    makeQueuedEpisode("ep-pod2", 2, podcastUuid = "pod-2", playedUpToMs = 100_000L),
                ),
            )

            h.coordinator.syncNow(silent = false, includeFeed = false).getOrThrow()
            assertEquals(240_000L, h.localStore.getEpisode("ep-null-status")?.playedUpToMs)
            assertEquals(360_000L, h.localStore.getEpisode("ep-null-pos")?.playedUpToMs)

            failPod2 = false
            h.api.userEpisodesCalls.clear()
            nowMs += 60_000L
            h.coordinator.syncNow(silent = true, includeFeed = false).getOrThrow()
            assertTrue("Expected silent poll to re-reconcile after partial fetch failure", "pod-2" in h.api.userEpisodesCalls)
        }

    @Test
    fun `own EPISODE_PROGRESS outbox does not defeat 5m TTL on silent poll, fast-path skips artwork prefetch, and triggerSyncAsync coalesces`() =
        runTest {
            val artDir = tempFolder.newFolder("epod-sync-art-test")
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 1_000_000L
            val syncGate = CompletableDeferred<Unit>()
            var gateFirstCall = false
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@epod.dev", "user-1"))
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = {
                    if (gateFirstCall) {
                        gateFirstCall = false
                        syncGate.await()
                    }
                    UpNextSyncResult.NotModified
                }
                onFetchRawBytes = { throw IOException("HTTP 404") }
            }
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = artDir,
                api = api,
                ioDispatcher = dispatcher,
                clockMs = { nowMs },
            )
            val h = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                artworkRepository = artworkRepo,
                dispatcher = dispatcher,
                clockMs = { nowMs },
                attachBridge = false,
            )
            h.localStore.replaceQueue(listOf(makeQueuedEpisode("ep-1", 0, podcastUuid = "pod-1")))

            h.coordinator.syncNow(silent = false, includeFeed = false).getOrThrow()
            drainTasks()
            val artCallsAfterFirst = api.rawBytesCallCount
            assertTrue(artCallsAfterFirst > 0)
            api.userEpisodesCalls.clear()

            nowMs += 60_000L
            h.coordinator.recordPlaybackProgress("ep-1", 120_000L, 1_800_000L, flushRemote = false)
            h.coordinator.syncNow(silent = true, includeFeed = false).getOrThrow()
            drainTasks()

            assertEquals(1, api.episodeProgressRequests.size)
            assertTrue(api.userEpisodesCalls.isEmpty())
            assertEquals(artCallsAfterFirst, api.rawBytesCallCount)

            api.upNextRequests.clear()
            gateFirstCall = true
            val firstJob = h.coordinator.triggerSyncAsync(silent = true)
            runCurrent()
            repeat(5) { h.coordinator.triggerSyncAsync(silent = false, forceEpisodeReconcile = true) }
            syncGate.complete(Unit)
            firstJob.join()
            drainTasks()
            assertEquals(2, api.upNextRequests.size)

            api.upNextRequests.clear()
            api.userEpisodesCalls.clear()
            h.network.setState(isConnected = false, isUnmeteredWifi = false)
            runCurrent()
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            runCurrent()
            advanceTimeBy(500L)
            h.network.setState(isConnected = false, isUnmeteredWifi = false)
            runCurrent()
            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            runCurrent()
            assertEquals(0, api.upNextRequests.size)
            advanceTimeBy(SyncCoordinator.RECONNECT_SYNC_DEBOUNCE_MS + 1L)
            drainTasks()
            assertEquals(1, api.upNextRequests.size)
            assertTrue(api.userEpisodesCalls.isEmpty())
        }

    @Test
    fun `fetchPodcastDetail left-joins catalog including archived, defaults to DATE_NEWEST, persists to SQLite with 20m user and 24h catalog SWR, and falls back offline`() =
        runTest {
            var nowMs = 6_000_000L
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
                attachBridge = false,
            )
            h.api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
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
            h.api.userEpisodesResponseByPodcast["pod-1"] = PodcastEpisodesResponse(
                episodesSortOrder = PodcastEpisodesSortOrder.DATE_OLDEST.code,
                episodes = listOf(
                    UserPodcastEpisodeDto("ep-a", duration = 300.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, playedUpTo = 300.0, isDeleted = true),
                    UserPodcastEpisodeDto("ep-b", duration = 900.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code, playedUpTo = 120.0, isDeleted = false),
                ),
            )

            val detail1 = h.coordinator.fetchPodcastDetail("pod-1")!!
            assertEquals("Tech Show", detail1.title)
            assertEquals("Host A", detail1.author)
            assertEquals(PodcastEpisodesSortOrder.DATE_NEWEST, detail1.sortOrder)
            assertEquals(listOf("ep-c", "ep-b", "ep-a"), detail1.episodes.map { it.uuid })
            val epA = detail1.episodes.first { it.uuid == "ep-a" }
            val epB = detail1.episodes.first { it.uuid == "ep-b" }
            val epC = detail1.episodes.first { it.uuid == "ep-c" }
            assertTrue(epA.isArchived)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, epA.playingStatus)
            assertEquals(120_000L, epB.playedUpToMs)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, epC.playingStatus)
            assertFalse(detail1.isFromOfflineFallback)

            val callsBeforeCacheRead = h.api.metadataCalls.size
            val userCallsBeforeCacheRead = h.api.userEpisodesCalls.size
            assertTrue(h.coordinator.markCandidateUnplayed(epA.toQueueCandidate()))
            drainTasks()
            val overlaid = h.coordinator.fetchPodcastDetail("pod-1", forceRefresh = false)!!
            assertEquals(callsBeforeCacheRead, h.api.metadataCalls.size)
            assertEquals(userCallsBeforeCacheRead, h.api.userEpisodesCalls.size)
            val epAAfter = overlaid.episodes.first { it.uuid == "ep-a" }
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, epAAfter.playingStatus)
            assertEquals(0L, epAAfter.playedUpToMs)

            nowMs += SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS
            val callsBeforeUserTtl = h.api.metadataCalls.size
            val userCallsBeforeUserTtl = h.api.userEpisodesCalls.size
            h.coordinator.fetchPodcastDetail("pod-1", forceRefresh = false)!!
            assertEquals("Catalog still fresh at 20m", callsBeforeUserTtl, h.api.metadataCalls.size)
            assertEquals("User state expired at 20m", userCallsBeforeUserTtl + 1, h.api.userEpisodesCalls.size)

            nowMs += (SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS - SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS)
            val callsBeforeCatalogTtl = h.api.metadataCalls.size
            h.coordinator.fetchPodcastDetail("pod-1", forceRefresh = false)!!
            assertEquals("Catalog expired at 24h", callsBeforeCatalogTtl + 1, h.api.metadataCalls.size)

            for (i in 2..(SyncCoordinator.MAX_RAM_PODCAST_CATALOG_ENTRIES + 2)) {
                h.api.podcastMetadataByUuid["pod-$i"] = PodcastCacheInfoDto(
                    uuid = "pod-$i",
                    title = "Show $i",
                    episodes = listOf(PodcastCacheEpisodeDto("ep-$i", title = "Ep $i", published = "2026-01-01T00:00:00Z")),
                )
                h.coordinator.fetchPodcastDetail("pod-$i")
            }
            assertEquals(SyncCoordinator.MAX_RAM_PODCAST_CATALOG_ENTRIES + 2, h.coordinator.latestCachedEpisodeEpochMsByPodcast().size)
            val callsBeforeSqliteReload = h.api.metadataCalls.size
            val reloadedFromSqlite = h.coordinator.fetchPodcastDetail("pod-1")!!
            assertEquals(callsBeforeSqliteReload, h.api.metadataCalls.size)
            assertEquals(3, reloadedFromSqlite.episodes.size)

            h.network.setState(isConnected = false, isUnmeteredWifi = false)
            h.localStore.replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-offline", "Offline Show", "Offline Host", syncedAtMs = nowMs)))
            h.localStore.replaceQueue(listOf(makeQueuedEpisode("off-q", 0, podcastUuid = "pod-offline", title = "Queued Ep")))
            h.localStore.replaceFeed(listOf(makeFeedEpisode("off-f", podcastUuid = "pod-offline", title = "Feed Ep")))
            val offlineDetail = h.coordinator.fetchPodcastDetail("pod-offline")!!
            assertTrue(offlineDetail.isFromOfflineFallback)
            assertEquals("Offline Show", offlineDetail.title)
            assertEquals("Offline Host", offlineDetail.author)
            assertEquals(setOf("off-q", "off-f"), offlineDetail.episodes.map { it.uuid }.toSet())
        }

    @Test
    fun `shared subscribed_podcasts 5m TTL, pruneOrphanedCaches retention, trimMemory, and sign-out wipe work end-to-end`() =
        runTest {
            val artDir = tempFolder.newFolder("epod-sync-phase1-art")
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 10_000_000L
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@epod.dev", "u1"))
            val api = FakePocketCastsApi(authStore).apply { onFetchRawBytes = { byteArrayOf(1, 2, 3, 4) } }
            val localStore = InMemoryPodcastLocalStore()
            val artworkRepo = MonochromeArtworkRepository(
                artworkDir = artDir,
                api = api,
                ioDispatcher = dispatcher,
                imageTranscoder = { it },
                thumbnailImageTranscoder = { it },
            )
            val chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = dispatcher)
            val h = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1"),
                artworkRepository = artworkRepo,
                chapterExtractor = chapterExtractor,
                dispatcher = dispatcher,
                clockMs = { nowMs },
                attachBridge = false,
            )

            api.subscribedPodcasts = emptyList()
            h.coordinator.refreshSubscribedPodcasts(force = false)
            assertEquals(1, api.subscribedPodcastsCallCount)
            nowMs += 60_000L
            h.coordinator.refreshSubscribedPodcasts(force = false)
            assertEquals("Empty subscribed_podcasts must honor 5m TTL", 1, api.subscribedPodcastsCallCount)

            nowMs += SyncCoordinator.SUBSCRIBED_PODCASTS_TTL_MS
            api.subscribedPodcasts = listOf(UserPodcastDto(uuid = "pod-sub", title = "Subscribed Show", author = "Host"))
            h.coordinator.refreshSubscribedPodcasts(force = false)
            assertEquals(2, api.subscribedPodcastsCallCount)
            assertEquals(listOf("pod-sub"), localStore.getSubscribedPodcasts().map { it.uuid })

            api.newReleases = listOf(NewReleaseEpisodeDto(uuid = "feed-1", podcastUuid = "pod-unknown", title = "Ep"))
            h.coordinator.syncNow(silent = false, includeFeed = true, forceFeed = true)
            drainTasks()
            assertEquals(2, api.subscribedPodcastsCallCount)

            val podQueueFile = artworkRepo.cachedFileFor("pod-q").apply { writeBytes(byteArrayOf(1)) }
            val podFeedFile = artworkRepo.cachedFileFor("pod-f").apply { writeBytes(byteArrayOf(1)) }
            val podSubThumb = artworkRepo.cachedFileFor("pod-sub", isPreview = true).apply { writeBytes(byteArrayOf(1)) }
            val podActiveDetail = artworkRepo.cachedFileFor("pod-detail").apply { writeBytes(byteArrayOf(1)) }
            val podOrphan = artworkRepo.cachedFileFor("pod-orphan").apply { writeBytes(byteArrayOf(1)) }
            localStore.replaceQueue(listOf(makeQueuedEpisode("ep-q", 0, podcastUuid = "pod-q")))
            localStore.replaceFeed(listOf(makeFeedEpisode("ep-f", podcastUuid = "pod-f")))
            localStore.saveShowNotes(mapOf("ep-q" to "<p>Q</p>", "ep-protected" to "<p>P</p>", "ep-orphan" to "<p>O</p>"))
            h.coordinator.setActiveDetailPodcastUuid("pod-detail")
            h.coordinator.setProtectedDetailEpisodeUuids(setOf("ep-protected"))

            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.coordinator.syncNow(silent = false, includeFeed = false, forceEpisodeReconcile = true)
            drainTasks()

            assertTrue(podQueueFile.exists())
            assertTrue(podFeedFile.exists())
            assertTrue(podSubThumb.exists())
            assertTrue(podActiveDetail.exists())
            assertFalse(podOrphan.exists())
            assertEquals("<p>Q</p>", localStore.getShowNotes("ep-q"))
            assertEquals("<p>P</p>", localStore.getShowNotes("ep-protected"))
            assertNull(localStore.getShowNotes("ep-orphan"))

            api.podcastMetadataByUuid["pod-sub"] = PodcastCacheInfoDto(
                uuid = "pod-sub",
                title = "Subscribed Show",
                episodes = listOf(PodcastCacheEpisodeDto(uuid = "ep-sub-1", title = "Ep 1", published = "2026-12-04T10:00:00Z")),
            )
            api.showNotesResponse = ShowNotesResponse(
                podcast = ShowNotesPodcastDto(uuid = "pod-sub", episodes = listOf(ShowNotesEpisodeDto("ep-sub-1", showNotes = "<p>Hi</p>"))),
            )
            h.coordinator.fetchPodcastDetail("pod-sub")
            chapterExtractor.loadNotesAndChapters(EpisodeNotesTarget("ep-sub-1", "pod-sub"))
            assertEquals(1, chapterExtractor.cachedShowNotesPodcastCount())
            assertTrue(h.coordinator.latestCachedEpisodeEpochMsByPodcast().containsKey("pod-sub"))

            h.coordinator.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            assertEquals(0, chapterExtractor.cachedShowNotesPodcastCount())
            assertTrue(h.coordinator.latestCachedEpisodeEpochMsByPodcast().containsKey("pod-sub"))
            val callsAfterTrim = api.metadataCalls.size
            val afterTrimDetail = h.coordinator.fetchPodcastDetail("pod-sub")!!
            assertEquals(callsAfterTrim, api.metadataCalls.size)
            assertEquals(listOf("ep-sub-1"), afterTrimDetail.episodes.map { it.uuid })

            chapterExtractor.loadNotesAndChapters(EpisodeNotesTarget("ep-sub-1", "pod-sub"), forceRefreshRemote = true)
            assertEquals(1, chapterExtractor.cachedShowNotesPodcastCount())
            h.coordinator.signOut()
            drainTasks()
            assertTrue(localStore.getSubscribedPodcasts().isEmpty())
            assertTrue(localStore.getAllPodcastCatalogs().isEmpty())
            assertTrue(localStore.getPodcastEpisodes("pod-sub").isEmpty())
            assertEquals(0, chapterExtractor.cachedShowNotesPodcastCount())
            assertFalse(podSubThumb.exists())
        }

    @Test
    fun `catalog-only markCandidatePlayed and markCandidateUnplayed patch podcastDetailLru past 2m grace and feed overlays apply`() =
        runTest {
            var nowMs = 1_000_000L
            val h = createSyncCoordinatorHarness(clockMs = { nowMs }, attachBridge = false)
            h.api.apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                podcastMetadataByUuid["pod-cat"] = PodcastCacheInfoDto(
                    uuid = "pod-cat",
                    title = "Catalog Show",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(uuid = "ep-cat-only", title = "Catalog Episode", url = "https://cdn.example.com/cat.mp3", published = "2026-12-04T10:00:00Z", duration = 1800.0),
                        PodcastCacheEpisodeDto(uuid = "ep-feed-ov", title = "Feed Overlaid Episode", url = "https://cdn.example.com/feed.mp3", published = "2026-12-03T10:00:00Z", duration = 1200.0),
                    ),
                )
                userEpisodesResponseByPodcast["pod-cat"] = PodcastEpisodesResponse(
                    episodes = listOf(UserPodcastEpisodeDto(uuid = "ep-cat-only", duration = 1800.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code)),
                )
            }

            val initial = h.coordinator.fetchPodcastDetail("pod-cat")!!
            val catEp = initial.episodes.first { it.uuid == "ep-cat-only" }
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, catEp.playingStatus)
            val versionBefore = h.coordinator.detailMutationVersionFlow.value

            assertTrue(h.coordinator.markCandidatePlayed(catEp.toQueueCandidate()))
            assertTrue(h.coordinator.detailMutationVersionFlow.value > versionBefore)
            h.coordinator.flushProgressOutbox()
            drainTasks()
            assertTrue(h.localStore.getOutboxEntries().isEmpty())
            nowMs += 3 * 60_000L

            val afterGracePlayed = h.coordinator.reapplyCachedPodcastDetailOverlays("pod-cat")!!
            val playedEp = afterGracePlayed.episodes.first { it.uuid == "ep-cat-only" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, playedEp.playingStatus)
            assertEquals(1_800_000L, playedEp.playedUpToMs)

            val versionBeforeUnplayed = h.coordinator.detailMutationVersionFlow.value
            assertTrue(h.coordinator.markCandidateUnplayed(playedEp.toQueueCandidate()))
            assertTrue(h.coordinator.detailMutationVersionFlow.value > versionBeforeUnplayed)
            h.coordinator.flushProgressOutbox()
            drainTasks()
            nowMs += 3 * 60_000L

            val afterGraceUnplayed = h.coordinator.reapplyCachedPodcastDetailOverlays("pod-cat")!!
            val unplayedEp = afterGraceUnplayed.episodes.first { it.uuid == "ep-cat-only" }
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, unplayedEp.playingStatus)
            assertEquals(0L, unplayedEp.playedUpToMs)

            h.localStore.replaceFeed(
                listOf(makeFeedEpisode(uuid = "ep-feed-ov", podcastUuid = "pod-cat", durationSec = 1200L, playedUpToMs = 450_000L, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code)),
            )
            val withFeedOverlay = h.coordinator.reapplyCachedPodcastDetailOverlays("pod-cat")!!
            val feedEp = withFeedOverlay.episodes.first { it.uuid == "ep-feed-ov" }
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, feedEp.playingStatus)
            assertEquals(450_000L, feedEp.playedUpToMs)
        }

    @Test
    fun `fetchPodcastDetail caches full CDN catalog even when user episodes endpoint fails and recovers user state without re-fetching CDN`() =
        runTest {
            var failUserResp = true
            val h = createSyncCoordinatorHarness(attachBridge = false)
            h.api.apply {
                podcastMetadataByUuid["pod-partial"] = PodcastCacheInfoDto(
                    uuid = "pod-partial",
                    title = "Partial Show",
                    episodes = (1..10).map { idx ->
                        PodcastCacheEpisodeDto(uuid = "ep-p$idx", title = "Ep $idx", published = "2026-12-${idx.toString().padStart(2, '0')}T10:00:00Z", duration = 900.0)
                    },
                )
                onFetchUserPodcastEpisodesResponse = {
                    if (failUserResp) {
                        throw IOException("Transient 503")
                    } else {
                        PodcastEpisodesResponse(
                            episodes = listOf(UserPodcastEpisodeDto(uuid = "ep-p10", duration = 900.0, playedUpTo = 900.0, playingStatus = EpisodePlayingStatus.COMPLETED.code, isDeleted = true)),
                        )
                    }
                }
            }
            h.localStore.replaceFeed(listOf(makeFeedEpisode("ep-p1", podcastUuid = "pod-partial")))

            val first = h.coordinator.fetchPodcastDetail("pod-partial")!!
            assertFalse(first.isFromOfflineFallback)
            assertEquals(10, first.episodes.size)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, first.episodes.first { it.uuid == "ep-p10" }.playingStatus)

            h.network.setState(isConnected = false, isUnmeteredWifi = false)
            val offlineRead = h.coordinator.fetchPodcastDetail("pod-partial")!!
            assertFalse(offlineRead.isFromOfflineFallback)
            assertEquals(10, offlineRead.episodes.size)
            assertEquals(10, h.coordinator.reapplyCachedPodcastDetailOverlays("pod-partial")!!.episodes.size)

            h.network.setState(isConnected = true, isUnmeteredWifi = true)
            failUserResp = false
            val second = h.coordinator.fetchPodcastDetail("pod-partial")!!
            assertEquals(1, h.api.metadataCalls.size)
            assertEquals(2, h.api.userEpisodesCalls.size)
            val ep10 = second.episodes.first { it.uuid == "ep-p10" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, ep10.playingStatus)
            assertTrue(ep10.isArchived)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, h.coordinator.reapplyCachedPodcastDetailOverlays("pod-partial")!!.episodes.first { it.uuid == "ep-p10" }.playingStatus)
        }

    @Test
    fun `SWR revalidatePodcastDetailIfStale handles 304 vs 200, feed isDirty invalidation, offline after trimMemory, never downgrades on forceRefresh error, and blocks sign-out races`() =
        runTest {
            var nowMs = 50_000_000L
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
                episodes = listOf(UserPodcastEpisodeDto("ep-1", duration = 1200.0, playedUpTo = 600.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code)),
            )
            val h = createSyncCoordinatorHarness(
                prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "u1"),
                clockMs = { nowMs },
                attachBridge = false,
            )
            h.api.apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                onFetchPodcastMetadataConditional = { _, _, _ -> nextCatalogConditional }
                onFetchUserPodcastEpisodesResponse = { nextUserResponse }
            }
            drainTasks()

            assertNull(h.coordinator.getCachedPodcastDetailInstant("pod-swr"))
            val initial = h.coordinator.revalidatePodcastDetailIfStale("pod-swr")!!
            assertEquals(listOf("ep-2", "ep-1"), initial.episodes.map { it.uuid })
            assertEquals(600_000L, initial.episodes.first { it.uuid == "ep-1" }.playedUpToMs)
            assertEquals("\"cat-v1\"", h.localStore.getPodcastCatalog("pod-swr")?.catalogEtag)

            val metaCallsAfterInit = h.api.metadataCalls.size
            val userCallsAfterInit = h.api.userEpisodesCalls.size
            assertNull(h.coordinator.revalidatePodcastDetailIfStale("pod-swr"))
            assertEquals(metaCallsAfterInit, h.api.metadataCalls.size)
            assertEquals(userCallsAfterInit, h.api.userEpisodesCalls.size)

            h.api.newReleases = listOf(
                NewReleaseEpisodeDto(uuid = "ep-3-new", podcastUuid = "pod-swr", podcastTitle = "SWR Show", title = "Ep 3 New", url = "https://cdn/3.mp3", published = "2026-12-05T10:00:00Z", duration = 1500.0),
            )
            nowMs += 60_000L
            h.coordinator.syncNow(silent = false, includeFeed = true, forceFeed = false)
            drainTasks()
            assertTrue(h.localStore.getPodcastCatalog("pod-swr")!!.isDirty)
            assertTrue(h.coordinator.getCachedPodcastDetailInstant("pod-swr")!!.episodes.any { it.uuid == "ep-3-new" })

            nextCatalogConditional = ConditionalFetchResult.NotModified(etag = "\"cat-v1\"")
            val detailVersionBefore304 = h.coordinator.detailMutationVersionFlow.value
            assertNull(h.coordinator.revalidatePodcastDetailIfStale("pod-swr"))
            assertEquals(detailVersionBefore304, h.coordinator.detailMutationVersionFlow.value)
            assertEquals("\"cat-v1\"", h.api.conditionalMetadataCalls.last().second)
            assertEquals("Wed, 02 Dec 2026 10:00:00 GMT", h.api.conditionalMetadataCalls.last().third)
            assertFalse(h.localStore.getPodcastCatalog("pod-swr")!!.isDirty)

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
                episodes = listOf(UserPodcastEpisodeDto("ep-1", duration = 1200.0, playedUpTo = 1200.0, playingStatus = EpisodePlayingStatus.COMPLETED.code)),
            )
            val versionBefore200 = h.coordinator.detailMutationVersionFlow.value
            val swr200Result = h.coordinator.revalidatePodcastDetailIfStale("pod-swr")!!
            assertEquals("SWR Show v2", swr200Result.title)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, swr200Result.episodes.first { it.uuid == "ep-1" }.playingStatus)
            assertTrue(h.coordinator.detailMutationVersionFlow.value > versionBefore200)
            assertEquals("\"cat-v2\"", h.localStore.getPodcastCatalog("pod-swr")?.catalogEtag)

            h.coordinator.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            h.network.setState(isConnected = false)
            val offlineInstant = h.coordinator.getCachedPodcastDetailInstant("pod-swr")!!
            assertFalse(offlineInstant.isFromOfflineFallback)
            assertEquals(3, offlineInstant.episodes.size)

            h.network.setState(isConnected = true)
            nextCatalogConditional = null
            nextUserResponse = null
            assertNull(h.coordinator.fetchPodcastDetail("pod-swr", forceRefresh = true))
            val persistedAfterForceFail = h.coordinator.getCachedPodcastDetailInstant("pod-swr")!!
            assertFalse(persistedAfterForceFail.isFromOfflineFallback)
            assertEquals(3, persistedAfterForceFail.episodes.size)
            nowMs += SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS + 1_000L
            val staleErrorRead = h.coordinator.fetchPodcastDetail("pod-swr", forceRefresh = false)!!
            assertFalse(staleErrorRead.isFromOfflineFallback)
            assertEquals(3, staleErrorRead.episodes.size)

            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<ConditionalFetchResult<PodcastCacheInfoDto>?>()
            h.api.onFetchPodcastMetadataConditional = { _, _, _ ->
                gateEntered.complete(Unit)
                gateRelease.await()
            }
            val raceJob = launch(h.dispatcher) {
                assertNull(h.coordinator.revalidatePodcastDetailIfStale("pod-race-swr"))
            }
            gateEntered.await()
            h.coordinator.signOut()
            gateRelease.complete(
                ConditionalFetchResult.Modified(
                    PodcastCacheInfoDto(uuid = "pod-race-swr", title = "Leaked", episodes = listOf(PodcastCacheEpisodeDto("ep-leak", title = "Leak", published = "2026-12-01T00:00:00Z"))),
                ),
            )
            raceJob.join()
            assertNull(h.localStore.getPodcastCatalog("pod-race-swr"))
            assertTrue(h.localStore.getAllPodcastCatalogs().isEmpty())
        }
}
