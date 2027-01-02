package com.epod.podcasts.data

import com.epod.eink.system.NetworkState
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.UserPodcastDto
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.testutil.FakeEpisodeDownloadController
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryAuthStore
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.createSyncCoordinatorHarness
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeFeedEpisode
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.OutboxActionType
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastEpisodeEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs
import com.epod.podcasts.data.db.toQueueCandidate
import com.epod.podcasts.data.sync.FeedBackfillHelper
import com.epod.podcasts.data.sync.FeedBackfillState
import com.epod.podcasts.data.sync.SyncCoordinator
import com.epod.podcasts.data.sync.mergeFeedWithBackfill

@OptIn(ExperimentalCoroutinesApi::class)
class FeedBackfillSwrAndSessionTest {

    private fun isoAtDayOffset(baseEpochSec: Long, offsetSeconds: Long): String =
        Instant.ofEpochSecond(baseEpochSec + offsetSeconds).toString()

    @Test
    fun `backfill populates shared podcastCatalogCache so subsequent fetchPodcastDetail makes 0 metadata calls`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 5_000_000L
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-shared-a", title = "Show A", author = "Host A"),
                    SubscribedPodcastEntity(uuid = "pod-shared-b", title = "Show B", author = "Host B"),
                ),
            )
            api.podcastMetadataByUuid["pod-shared-a"] = PodcastCacheInfoDto(
                uuid = "pod-shared-a",
                title = "Show A",
                author = "Host A",
                description = "Description A",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-a-1",
                        title = "A1",
                        url = "https://cdn/a1.mp3",
                        duration = 1200.0,
                        published = "2026-03-02T12:00:00Z",
                    ),
                    PodcastCacheEpisodeDto(
                        uuid = "ep-a-2",
                        title = "A2",
                        url = "https://cdn/a2.mp3",
                        duration = 1500.0,
                        published = "2026-03-01T12:00:00Z",
                    ),
                ),
            )
            api.podcastMetadataByUuid["pod-shared-b"] = PodcastCacheInfoDto(
                uuid = "pod-shared-b",
                title = "Show B",
                author = "Host B",
                description = "Description B",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-b-1",
                        title = "B1",
                        url = "https://cdn/b1.mp3",
                        duration = 900.0,
                        published = "2026-02-01T12:00:00Z",
                    ),
                ),
            )
            api.userEpisodesResponseByPodcast["pod-shared-a"] = PodcastEpisodesResponse(
                episodes = listOf(
                    UserPodcastEpisodeDto(
                        uuid = "ep-a-1",
                        duration = 1200.0,
                        playedUpTo = 1200.0,
                        playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    ),
                ),
            )
            api.userEpisodesResponseByPodcast["pod-shared-b"] = PodcastEpisodesResponse(
                episodes = listOf(
                    UserPodcastEpisodeDto(
                        uuid = "ep-b-1",
                        duration = 900.0,
                        playedUpTo = 300.0,
                        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    ),
                ),
            )

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
                clockMs = { nowMs },
                feedBackfillPageSize = 2,
            ).coordinator
            drainTasks()

            // Page 1 reveals only ep-a-1 & ep-a-2 (pod-shared-a); pod-shared-b catalog IS cached in podcastCatalogCache
            coordinator.loadMoreFeedEpisodes()
            drainTasks()

            assertEquals(2, api.metadataCalls.size)
            assertEquals(listOf("pod-shared-a"), api.userEpisodesCalls)
            assertTrue(coordinator.latestCachedEpisodeEpochMsByPodcast().containsKey("pod-shared-a"))
            assertTrue(coordinator.latestCachedEpisodeEpochMsByPodcast().containsKey("pod-shared-b"))

            // Opening PodcastDetail for pod-shared-a makes 0 metadata AND 0 user-episode calls (both cached!)
            val detailA = coordinator.fetchPodcastDetail("pod-shared-a")!!
            assertEquals(2, api.metadataCalls.size)
            assertEquals(1, api.userEpisodesCalls.size)
            assertEquals("Description A", detailA.description)
            assertEquals(
                EpisodePlayingStatus.COMPLETED.code,
                detailA.episodes.first { it.uuid == "ep-a-1" }.playingStatus,
            )

            // Opening PodcastDetail for pod-shared-b makes 0 metadata calls (reuses catalog from backfill)
            // and only 1 user-episode call!
            val detailB = coordinator.fetchPodcastDetail("pod-shared-b")!!
            assertEquals(2, api.metadataCalls.size)
            assertEquals(listOf("pod-shared-a", "pod-shared-b"), api.userEpisodesCalls)
            assertEquals("Description B", detailB.description)
            assertEquals(300_000L, detailB.episodes.single().playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, detailB.episodes.single().playingStatus)
        }

    @Test
    fun `lazy feed backfill hydrates user play status only for revealed slice shows, caches per show, and degrades gracefully on failure`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 7_000_000L
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-1", title = "Show 1"),
                    SubscribedPodcastEntity(uuid = "pod-2", title = "Show 2"),
                    SubscribedPodcastEntity(uuid = "pod-3", title = "Show 3"),
                ),
            )
            // Slice 1 (size 2): pod-1 (ep-1a), pod-2 (ep-2a - user-state fails)
            // Slice 2 (size 2): pod-1 (ep-1b - already cached), pod-3 (ep-3a - lazily hydrated on slice 2!)
            api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "Show 1",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-1a", title = "1A", url = "https://cdn/1a.mp3", duration = 1200.0, published = "2026-03-04T12:00:00Z"),
                    PodcastCacheEpisodeDto("ep-1b", title = "1B", url = "https://cdn/1b.mp3", duration = 1800.0, published = "2026-03-02T12:00:00Z"),
                ),
            )
            api.podcastMetadataByUuid["pod-2"] = PodcastCacheInfoDto(
                uuid = "pod-2",
                title = "Show 2",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-2a", title = "2A", url = "https://cdn/2a.mp3", duration = 900.0, published = "2026-03-03T12:00:00Z"),
                ),
            )
            api.podcastMetadataByUuid["pod-3"] = PodcastCacheInfoDto(
                uuid = "pod-3",
                title = "Show 3",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-3a", title = "3A", url = "https://cdn/3a.mp3", duration = 2400.0, published = "2026-03-01T12:00:00Z"),
                ),
            )

            val slice1HydrateGate = CompletableDeferred<Unit>()
            val slice1HydrateEntered = CompletableDeferred<Unit>()
            api.onFetchUserPodcastEpisodesResponse = { podUuid ->
                when (podUuid) {
                    "pod-1" -> {
                        slice1HydrateEntered.complete(Unit)
                        slice1HydrateGate.await()
                        PodcastEpisodesResponse(
                            episodes = listOf(
                                UserPodcastEpisodeDto("ep-1a", duration = 1200.0, playedUpTo = 1200.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
                                UserPodcastEpisodeDto("ep-1b", duration = 1800.0, playedUpTo = 450.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                            ),
                        )
                    }
                    "pod-2" -> throw IOException("Transient user-state 503 for pod-2")
                    "pod-3" -> PodcastEpisodesResponse(
                        episodes = listOf(
                            UserPodcastEpisodeDto("ep-3a", duration = 2400.0, playedUpTo = 600.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                        ),
                    )
                    else -> null
                }
            }

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
                clockMs = { nowMs },
                feedBackfillPageSize = 2,
            ).coordinator
            drainTasks()

            // Start page 1 -> stays isLoading = true with empty revealedEpisodes until slice hydration finishes
            coordinator.loadMoreFeedEpisodes()
            slice1HydrateEntered.await()
            assertTrue(coordinator.feedBackfillStateFlow.value.isLoading)
            assertTrue(
                "Must not publish unhydrated episodes before hydration finishes",
                coordinator.feedBackfillStateFlow.value.revealedEpisodes.isEmpty(),
            )
            // pod-3 is NOT in slice 1 so it must NOT have been hydrated yet!
            assertFalse("pod-3 must not be hydrated during slice 1", "pod-3" in api.userEpisodesCalls)

            slice1HydrateGate.complete(Unit)
            drainTasks()

            val page1 = coordinator.feedBackfillStateFlow.value
            assertFalse(page1.isLoading)
            assertTrue(page1.hasMore)
            assertNull(page1.errorMessage)
            assertEquals(listOf("ep-1a", "ep-2a"), page1.revealedEpisodes.map { it.uuid })
            // pod-1 hydrated BEFORE commit
            val ep1a = page1.revealedEpisodes.first { it.uuid == "ep-1a" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, ep1a.playingStatus)
            assertEquals(1_200_000L, ep1a.playedUpToMs)
            // pod-2 degraded gracefully to CDN-only without failing the slice
            val ep2a = page1.revealedEpisodes.first { it.uuid == "ep-2a" }
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, ep2a.playingStatus)
            assertEquals(0L, ep2a.playedUpToMs)
            assertEquals(setOf("pod-1", "pod-2"), api.userEpisodesCalls.toSet())

            // Slice 2 reveals ep-1b (pod-1 already cached -> 0 repeat calls!) and ep-3a (pod-3 newly hydrated!)
            val userCallsBeforePage2 = api.userEpisodesCalls.size
            coordinator.loadMoreFeedEpisodes()
            drainTasks()

            val page2 = coordinator.feedBackfillStateFlow.value
            assertFalse(page2.isLoading)
            assertFalse(page2.hasMore)
            assertNull(page2.errorMessage)
            assertEquals(listOf("ep-1a", "ep-2a", "ep-1b", "ep-3a"), page2.revealedEpisodes.map { it.uuid })
            // Only pod-3 was called on slice 2 (pod-1 reused cache!)
            assertEquals(userCallsBeforePage2 + 1, api.userEpisodesCalls.size)
            assertEquals("pod-3", api.userEpisodesCalls.last())
            val ep1b = page2.revealedEpisodes.first { it.uuid == "ep-1b" }
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, ep1b.playingStatus)
            assertEquals(450_000L, ep1b.playedUpToMs)
            val ep3a = page2.revealedEpisodes.first { it.uuid == "ep-3a" }
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, ep3a.playingStatus)
            assertEquals(600_000L, ep3a.playedUpToMs)
        }

    @Test
    fun `mid-flight signOut during slice 2 runSliceHydration does not pollute userEpisodeStateCache and keeps FeedBackfillState reset`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 8_000_000L
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok-a", "ref-a", "a@test", "user-a"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-a")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-1", title = "Show 1"),
                    SubscribedPodcastEntity(uuid = "pod-2", title = "Show 2"),
                ),
            )
            api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "Show 1",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-1a", title = "1A", url = "https://cdn/1a.mp3", duration = 1200.0, published = "2026-03-04T12:00:00Z"),
                ),
            )
            api.podcastMetadataByUuid["pod-2"] = PodcastCacheInfoDto(
                uuid = "pod-2",
                title = "Show 2",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-2a", title = "2A", url = "https://cdn/2a.mp3", duration = 1800.0, published = "2026-03-01T12:00:00Z"),
                ),
            )

            val slice2Entered = CompletableDeferred<Unit>()
            val slice2Release = CompletableDeferred<PodcastEpisodesResponse?>()
            var blockPod2 = true
            api.onFetchUserPodcastEpisodesResponse = { podUuid ->
                when (podUuid) {
                    "pod-1" -> PodcastEpisodesResponse(
                        episodes = listOf(
                            UserPodcastEpisodeDto("ep-1a", duration = 1200.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                        ),
                    )
                    "pod-2" -> if (blockPod2) {
                        slice2Entered.complete(Unit)
                        slice2Release.await()
                    } else {
                        PodcastEpisodesResponse(
                            episodes = listOf(
                                UserPodcastEpisodeDto("ep-2a", duration = 1800.0, playedUpTo = 0.0, playingStatus = EpisodePlayingStatus.NOT_PLAYED.code),
                            ),
                        )
                    }
                    else -> null
                }
            }

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
                clockMs = { nowMs },
                feedBackfillPageSize = 1,
            ).coordinator
            drainTasks()

            // Slice 1 completes for pod-1
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            assertEquals(listOf("ep-1a"), coordinator.feedBackfillStateFlow.value.revealedEpisodes.map { it.uuid })
            assertTrue(coordinator.feedBackfillStateFlow.value.hasMore)

            // Start Slice 2 -> suspends inside runSliceHydration for pod-2
            coordinator.loadMoreFeedEpisodes()
            slice2Entered.await()
            assertTrue(coordinator.feedBackfillStateFlow.value.isLoading)

            // Sign out mid-flight while Slice 2 hydration is in progress
            coordinator.signOut()
            assertEquals(FeedBackfillState(), coordinator.feedBackfillStateFlow.value)

            // Switch to user-b and resolve user-a's in-flight Slice 2 response with sensitive progress
            authStore.saveSession(AuthSession("tok-b", "ref-b", "b@test", "user-b"))
            drainTasks()
            slice2Release.complete(
                PodcastEpisodesResponse(
                    episodes = listOf(
                        UserPodcastEpisodeDto(
                            uuid = "ep-2a",
                            duration = 1800.0,
                            playedUpTo = 900.0,
                            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                        ),
                    ),
                ),
            )
            drainTasks()

            // FeedBackfillState must stay reset (no leaked ep-2a)
            assertEquals(FeedBackfillState(), coordinator.feedBackfillStateFlow.value)
            // userEpisodeStateCache must NOT contain user-a's response for pod-2
            assertNull(coordinator.reapplyCachedPodcastDetailOverlays("pod-2"))
            val userCallsBeforeUserBFetch = api.userEpisodesCalls.size
            blockPod2 = false
            val userBDetail = coordinator.fetchPodcastDetail("pod-2")!!
            assertEquals(
                "user-b must fetch fresh user state rather than hitting polluted cache from user-a",
                userCallsBeforeUserBFetch + 1,
                api.userEpisodesCalls.size,
            )
            val userBEp = userBDetail.episodes.single()
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, userBEp.playingStatus)
            assertEquals(0L, userBEp.playedUpToMs)
        }

    @Test
    fun `pre-backfill local playback patch does not revert newer remote COMPLETED state on backfill or slice hydration`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 9_000_000L
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-1", title = "Show 1"),
                    SubscribedPodcastEntity(uuid = "pod-2", title = "Show 2"),
                ),
            )
            api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "Show 1",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-1", title = "Ep 1", url = "https://cdn/1.mp3", duration = 1800.0, published = "2026-03-04T12:00:00Z"),
                ),
            )
            api.podcastMetadataByUuid["pod-2"] = PodcastCacheInfoDto(
                uuid = "pod-2",
                title = "Show 2",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-2", title = "Ep 2", url = "https://cdn/2.mp3", duration = 1200.0, published = "2026-03-02T12:00:00Z"),
                ),
            )

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
                clockMs = { nowMs },
                feedBackfillPageSize = 1,
            ).coordinator
            drainTasks()

            // Pre-backfill local playback progress updates (e.g. from earlier playback before backfill ever ran)
            coordinator.recordPlaybackProgress(uuid = "ep-1", positionMs = 300_000L, durationMs = 1_800_000L, flushRemote = false)
            coordinator.recordPlaybackProgress(uuid = "ep-2", positionMs = 240_000L, durationMs = 1_200_000L, flushRemote = false)
            // Simulate those progress entries already flushed/synced and episodes finished on another device
            localStore.deleteOutboxForEpisode("ep-1", OutboxActionType.entries)
            localStore.deleteOutboxForEpisode("ep-2", OutboxActionType.entries)

            api.userEpisodesResponseByPodcast["pod-1"] = PodcastEpisodesResponse(
                episodes = listOf(
                    UserPodcastEpisodeDto(
                        uuid = "ep-1",
                        duration = 1800.0,
                        playedUpTo = 1800.0,
                        playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    ),
                ),
            )
            api.userEpisodesResponseByPodcast["pod-2"] = PodcastEpisodesResponse(
                episodes = listOf(
                    UserPodcastEpisodeDto(
                        uuid = "ep-2",
                        duration = 1200.0,
                        playedUpTo = 1200.0,
                        playingStatus = EpisodePlayingStatus.COMPLETED.code,
                    ),
                ),
            )

            // Slice 1 backfill fetch: remote COMPLETED must win (NOT reverted to stale IN_PROGRESS 300s)
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            val ep1 = coordinator.feedBackfillStateFlow.value.revealedEpisodes.single()
            assertEquals("ep-1", ep1.uuid)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, ep1.playingStatus)
            assertEquals(1_800_000L, ep1.playedUpToMs)

            // Slice 2 hydration: remote COMPLETED must win (NOT reverted to stale IN_PROGRESS 240s)
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            val ep2 = coordinator.feedBackfillStateFlow.value.revealedEpisodes.first { it.uuid == "ep-2" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, ep2.playingStatus)
            assertEquals(1_200_000L, ep2.playedUpToMs)
        }

    @Test
    fun `SQLite backfill fetches only missing shows, serves persisted shows offline, and does instant reveal plus background SWR for stale shows`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 20_000_000L
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-fresh", title = "Fresh Show"),
                    SubscribedPodcastEntity(uuid = "pod-stale", title = "Stale Show"),
                    SubscribedPodcastEntity(uuid = "pod-missing", title = "Missing Show"),
                ),
            )
            // Pre-persist pod-fresh (userStateFetchedAtMs fresh) and pod-stale (userStateFetchedAtMs > 20m ago)
            localStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity(
                    podcastUuid = "pod-fresh",
                    title = "Fresh Show",
                    catalogFetchedAtMs = nowMs - 1_000L,
                    userStateFetchedAtMs = nowMs - 60_000L,
                ),
                episodes = listOf(
                    PodcastEpisodeEntity(
                        uuid = "ep-fresh-1",
                        podcastUuid = "pod-fresh",
                        title = "Fresh Ep",
                        publishedIso = "2026-03-05T12:00:00Z",
                        publishedEpochMs = parsePublishedEpochMs("2026-03-05T12:00:00Z"),
                        durationSec = 1200L,
                        playedUpToMs = 300_000L,
                        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    ),
                ),
            )
            localStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity(
                    podcastUuid = "pod-stale",
                    title = "Stale Show",
                    catalogFetchedAtMs = nowMs - 1_000L,
                    userStateFetchedAtMs = nowMs - SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS - 1_000L,
                ),
                episodes = listOf(
                    PodcastEpisodeEntity(
                        uuid = "ep-stale-1",
                        podcastUuid = "pod-stale",
                        title = "Stale Ep",
                        publishedIso = "2026-03-04T12:00:00Z",
                        publishedEpochMs = parsePublishedEpochMs("2026-03-04T12:00:00Z"),
                        durationSec = 1800L,
                        playedUpToMs = 0L,
                        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                    ),
                ),
            )
            api.podcastMetadataByUuid["pod-missing"] = PodcastCacheInfoDto(
                uuid = "pod-missing",
                title = "Missing Show",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-missing-1",
                        title = "Missing Ep",
                        url = "https://cdn/m1.mp3",
                        duration = 900.0,
                        published = "2026-03-03T12:00:00Z",
                    ),
                ),
            )

            val staleSwrEntered = CompletableDeferred<Unit>()
            val staleSwrRelease = CompletableDeferred<PodcastEpisodesResponse?>()
            api.onFetchUserPodcastEpisodesResponse = { podUuid ->
                when (podUuid) {
                    "pod-stale" -> {
                        staleSwrEntered.complete(Unit)
                        staleSwrRelease.await()
                    }
                    "pod-missing" -> PodcastEpisodesResponse(
                        episodes = listOf(
                            UserPodcastEpisodeDto(
                                uuid = "ep-missing-1",
                                duration = 900.0,
                                playedUpTo = 900.0,
                                playingStatus = EpisodePlayingStatus.COMPLETED.code,
                            ),
                        ),
                    )
                    else -> error("Fresh show $podUuid must not fetch user state!")
                }
            }

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
                clockMs = { nowMs },
                feedBackfillPageSize = 5,
            ).coordinator
            drainTasks()

            // 1. Load online: fetches ONLY pod-missing from CDN (0 CDN calls for pod-fresh & pod-stale!),
            //    hydrates pod-missing pre-reveal, reveals immediately BEFORE pod-stale SWR resolves,
            //    and makes 0 user-state calls for pod-fresh!
            coordinator.loadMoreFeedEpisodes()
            staleSwrEntered.await()

            assertEquals(listOf("pod-missing"), api.metadataCalls.map { it.first })
            val immediateState = coordinator.feedBackfillStateFlow.value
            assertFalse("Slice must be revealed immediately while stale SWR runs in background", immediateState.isLoading)
            assertEquals(listOf("ep-fresh-1", "ep-stale-1", "ep-missing-1"), immediateState.revealedEpisodes.map { it.uuid })
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, immediateState.revealedEpisodes[0].playingStatus)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, immediateState.revealedEpisodes[1].playingStatus)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, immediateState.revealedEpisodes[2].playingStatus)

            // 2. When background SWR for pod-stale resolves with changed state, revealed slice patches in place!
            staleSwrRelease.complete(
                PodcastEpisodesResponse(
                    episodes = listOf(
                        UserPodcastEpisodeDto(
                            uuid = "ep-stale-1",
                            duration = 1800.0,
                            playedUpTo = 1800.0,
                            playingStatus = EpisodePlayingStatus.COMPLETED.code,
                        ),
                    ),
                ),
            )
            drainTasks()
            val afterSwr = coordinator.feedBackfillStateFlow.value
            assertEquals(EpisodePlayingStatus.COMPLETED.code, afterSwr.revealedEpisodes.first { it.uuid == "ep-stale-1" }.playingStatus)
            assertFalse("pod-fresh must never trigger user-state fetch", "pod-fresh" in api.userEpisodesCalls)

            // 3. Offline infinite Feed: reset and load while offline -> serves persisted SQLite shows with 0 network calls!
            coordinator.resetFeedBackfill()
            network.setState(isConnected = false)
            val metaCallsBeforeOffline = api.metadataCalls.size
            val userCallsBeforeOffline = api.userEpisodesCalls.size
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            val offlineState = coordinator.feedBackfillStateFlow.value
            assertFalse(offlineState.isLoading)
            assertNull(offlineState.errorMessage)
            assertEquals(listOf("ep-fresh-1", "ep-stale-1", "ep-missing-1"), offlineState.revealedEpisodes.map { it.uuid })
            assertEquals(metaCallsBeforeOffline, api.metadataCalls.size)
            assertEquals(userCallsBeforeOffline, api.userEpisodesCalls.size)
        }

    @Test
    fun `page 1 stale-show background SWR completes and patches revealed episodes even after page 2 loadMore runs concurrently`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowMs = 30_000_000L
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-stale", title = "Stale Show"),
                    SubscribedPodcastEntity(uuid = "pod-fresh", title = "Fresh Show"),
                ),
            )
            localStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity(
                    podcastUuid = "pod-stale",
                    title = "Stale Show",
                    catalogFetchedAtMs = nowMs - 1_000L,
                    userStateFetchedAtMs = nowMs - SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS - 1_000L,
                ),
                episodes = listOf(
                    PodcastEpisodeEntity(
                        uuid = "ep-stale-p1",
                        podcastUuid = "pod-stale",
                        title = "Page 1 Stale Ep",
                        publishedIso = "2026-03-10T12:00:00Z",
                        publishedEpochMs = parsePublishedEpochMs("2026-03-10T12:00:00Z"),
                        durationSec = 1800L,
                        playedUpToMs = 0L,
                        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                    ),
                ),
            )
            localStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity(
                    podcastUuid = "pod-fresh",
                    title = "Fresh Show",
                    catalogFetchedAtMs = nowMs - 1_000L,
                    userStateFetchedAtMs = nowMs - 60_000L,
                ),
                episodes = listOf(
                    PodcastEpisodeEntity(
                        uuid = "ep-fresh-p2",
                        podcastUuid = "pod-fresh",
                        title = "Page 2 Fresh Ep",
                        publishedIso = "2026-03-09T12:00:00Z",
                        publishedEpochMs = parsePublishedEpochMs("2026-03-09T12:00:00Z"),
                        durationSec = 1200L,
                        playedUpToMs = 0L,
                        playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                    ),
                ),
            )

            val staleSwrEntered = CompletableDeferred<Unit>()
            val staleSwrRelease = CompletableDeferred<PodcastEpisodesResponse?>()
            api.onFetchUserPodcastEpisodesResponse = { podUuid ->
                if (podUuid == "pod-stale") {
                    staleSwrEntered.complete(Unit)
                    staleSwrRelease.await()
                } else {
                    error("Unexpected user state fetch for $podUuid")
                }
            }

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
                clockMs = { nowMs },
                feedBackfillPageSize = 1,
            ).coordinator
            drainTasks()

            // Page 1 reveals ep-stale-p1 immediately and launches background SWR for pod-stale
            coordinator.loadMoreFeedEpisodes()
            staleSwrEntered.await()
            assertEquals(listOf("ep-stale-p1"), coordinator.feedBackfillStateFlow.value.revealedEpisodes.map { it.uuid })
            assertEquals(
                EpisodePlayingStatus.NOT_PLAYED.code,
                coordinator.feedBackfillStateFlow.value.revealedEpisodes.single().playingStatus,
            )

            // User scrolls to Page 2 BEFORE Page 1's background SWR resolves!
            coordinator.loadMoreFeedEpisodes()
            runCurrent()
            assertEquals(
                listOf("ep-stale-p1", "ep-fresh-p2"),
                coordinator.feedBackfillStateFlow.value.revealedEpisodes.map { it.uuid },
            )
            assertFalse(coordinator.feedBackfillStateFlow.value.isLoading)

            // Page 1's background SWR resolves now -> MUST still patch ep-stale-p1 in revealedEpisodes!
            staleSwrRelease.complete(
                PodcastEpisodesResponse(
                    episodes = listOf(
                        UserPodcastEpisodeDto(
                            uuid = "ep-stale-p1",
                            duration = 1800.0,
                            playedUpTo = 1800.0,
                            playingStatus = EpisodePlayingStatus.COMPLETED.code,
                        ),
                    ),
                ),
            )
            drainTasks()

            val afterSwr = coordinator.feedBackfillStateFlow.value
            assertEquals(listOf("ep-stale-p1", "ep-fresh-p2"), afterSwr.revealedEpisodes.map { it.uuid })
            val patchedP1 = afterSwr.revealedEpisodes.first { it.uuid == "ep-stale-p1" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, patchedP1.playingStatus)
            assertEquals(1_800_000L, patchedP1.playedUpToMs)
        }

    @Test
    fun `missing-show CDN fetch failure surfaces retryable error instead of false exhaustion when podcast_catalogs has unsubscribed or exhausted shows`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val nowMs = 40_000_000L
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-1")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))

            // Case 1: podcast_catalogs contains only an UNSUBSCRIBED show; subscribed show pod-sub is missing.
            localStore.replacePodcastCatalog(
                catalog = PodcastCatalogEntity(
                    podcastUuid = "pod-unsub",
                    title = "Unsubscribed Show",
                    catalogFetchedAtMs = nowMs - 1_000L,
                    userStateFetchedAtMs = nowMs - 1_000L,
                ),
                episodes = listOf(
                    PodcastEpisodeEntity(
                        uuid = "ep-unsub-1",
                        podcastUuid = "pod-unsub",
                        title = "Unsub Ep",
                        publishedIso = "2026-03-01T12:00:00Z",
                        publishedEpochMs = parsePublishedEpochMs("2026-03-01T12:00:00Z"),
                    ),
                ),
            )
            localStore.replaceSubscribedPodcasts(
                listOf(SubscribedPodcastEntity(uuid = "pod-sub", title = "Subscribed Show")),
            )

            var failCdn = true
            api.onFetchPodcastMetadata = { podUuid, _ ->
                if (failCdn) {
                    throw IOException("CDN timeout")
                } else {
                    PodcastCacheInfoDto(
                        uuid = podUuid,
                        title = "Show $podUuid",
                        episodes = listOf(
                            PodcastCacheEpisodeDto(
                                uuid = "ep-$podUuid-1",
                                title = "Recovered $podUuid",
                                url = "https://cdn/$podUuid.mp3",
                                duration = 1200.0,
                                published = "2026-02-15T12:00:00Z",
                            ),
                        ),
                    )
                }
            }

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
                clockMs = { nowMs },
            ).coordinator
            drainTasks()

            // Offline with only unsubscribed catalog -> retryable error (NOT false hasMore = false)
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            val offlineUnsubState = coordinator.feedBackfillStateFlow.value
            assertEquals(FeedBackfillHelper.ERROR_LOAD_FAILED, offlineUnsubState.errorMessage)
            assertTrue(offlineUnsubState.hasMore)

            // Online, missing subscribed show CDN fails -> retryable error
            network.setState(isConnected = true)
            coordinator.loadMoreFeedEpisodes(retry = true)
            drainTasks()
            val failedUnsubState = coordinator.feedBackfillStateFlow.value
            assertEquals(FeedBackfillHelper.ERROR_LOAD_FAILED, failedUnsubState.errorMessage)
            assertTrue(failedUnsubState.hasMore)

            // Retry once CDN recovers -> loads pod-sub!
            failCdn = false
            coordinator.loadMoreFeedEpisodes(retry = true)
            drainTasks()
            val recoveredCase1 = coordinator.feedBackfillStateFlow.value
            assertNull(recoveredCase1.errorMessage)
            assertEquals(listOf("ep-pod-sub-1"), recoveredCase1.revealedEpisodes.map { it.uuid })

            // Case 2: podcast_catalogs has 1 subscribed show (pod-exhausted) whose only episode is already in feed_episodes,
            // plus a second missing subscribed show (pod-missing-2) whose CDN fetch fails transiently.
            coordinator.resetFeedBackfill()
            localStore.replaceFeed(
                listOf(
                    makeFeedEpisode(
                        uuid = "ep-pod-sub-1",
                        podcastUuid = "pod-sub",
                        podcastTitle = "Subscribed Show",
                        title = "Already In Feed",
                        publishedIso = "2026-02-15T12:00:00Z",
                    ),
                ),
            )
            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-sub", title = "Subscribed Show"),
                    SubscribedPodcastEntity(uuid = "pod-missing-2", title = "Missing Show 2"),
                ),
            )
            failCdn = true
            coordinator.loadMoreFeedEpisodes()
            drainTasks()

            val failedCase2 = coordinator.feedBackfillStateFlow.value
            assertEquals(
                "Failed missing show with 0 remaining cached episodes must surface error instead of latching hasMore=false",
                FeedBackfillHelper.ERROR_LOAD_FAILED,
                failedCase2.errorMessage,
            )
            assertTrue(failedCase2.hasMore)
            assertTrue(failedCase2.revealedEpisodes.isEmpty())

            // Retry after CDN recovers re-attempts pod-missing-2 and reveals its episode
            failCdn = false
            coordinator.loadMoreFeedEpisodes(retry = true)
            drainTasks()
            val recoveredCase2 = coordinator.feedBackfillStateFlow.value
            assertNull(recoveredCase2.errorMessage)
            assertEquals(listOf("ep-pod-missing-2-1"), recoveredCase2.revealedEpisodes.map { it.uuid })
        }
}
