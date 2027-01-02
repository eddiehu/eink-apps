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
class FeedBackfillTest {

    private fun isoAtDayOffset(baseEpochSec: Long, offsetSeconds: Long): String =
        Instant.ofEpochSecond(baseEpochSec + offsetSeconds).toString()

    @Test
    fun `initial loadMore fetches CDN catalogs, persists to podcast_episodes while keeping feed_episodes clean, sorts reverse-chrono, and pages from SQLite`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val baseSec = 1_760_000_000L
            // Seed Room feed with 2 recent episodes (one will also appear in CDN catalog as a duplicate)
            val roomRecent = makeFeedEpisode(
                uuid = "ep-room-1",
                podcastUuid = "pod-a",
                podcastTitle = "Show A",
                title = "Room Authoritative",
                publishedIso = isoAtDayOffset(baseSec, 200_000L),
                playedUpToMs = 600_000L,
                playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                isArchived = false,
            )
            val roomOther = makeFeedEpisode(
                uuid = "ep-room-2",
                podcastUuid = "pod-b",
                podcastTitle = "Show B",
                title = "Room Show B",
                publishedIso = isoAtDayOffset(baseSec, 190_000L),
            )
            localStore.replaceFeed(listOf(roomRecent, roomOther))
            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-a", title = "Show A"),
                    SubscribedPodcastEntity(uuid = "pod-b", title = ""),
                ),
            )

            // 60 historical episodes on pod-a (including duplicate ep-room-1) + 55 on pod-b = 115 unique backfill items
            api.podcastMetadataByUuid["pod-a"] = PodcastCacheInfoDto(
                uuid = "pod-a",
                title = "Show A CDN",
                episodes = buildList {
                    add(
                        PodcastCacheEpisodeDto(
                            uuid = "ep-room-1",
                            title = "Stale CDN Title",
                            url = "https://cdn/room1.mp3",
                            duration = 1200.0,
                            published = isoAtDayOffset(baseSec, 200_000L),
                        ),
                    )
                    for (i in 1..60) {
                        add(
                            PodcastCacheEpisodeDto(
                                uuid = "pod-a-ep-$i",
                                title = "A Ep $i",
                                url = "https://cdn/a-$i.mp3",
                                duration = 1800.0,
                                published = isoAtDayOffset(baseSec, i * 2_000L),
                            ),
                        )
                    }
                },
            )
            api.podcastMetadataByUuid["pod-b"] = PodcastCacheInfoDto(
                uuid = "pod-b",
                title = "Show B From CDN",
                episodes = (1..55).map { i ->
                    PodcastCacheEpisodeDto(
                        uuid = "pod-b-ep-$i",
                        title = "B Ep $i",
                        url = "https://cdn/b-$i.mp3",
                        duration = 900.0,
                        published = isoAtDayOffset(baseSec, i * 2_000L + 1_000L),
                    )
                },
            )

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
            ).coordinator
            drainTasks()

            assertEquals(FeedBackfillState(), coordinator.feedBackfillStateFlow.value)

            coordinator.loadMoreFeedEpisodes()
            drainTasks()

            val page1 = coordinator.feedBackfillStateFlow.value
            assertFalse(page1.isLoading)
            assertTrue(page1.hasMore)
            assertNull(page1.errorMessage)
            assertEquals(SyncCoordinator.FEED_BACKFILL_PAGE_SIZE, page1.revealedEpisodes.size)
            assertEquals(setOf("pod-a", "pod-b"), api.metadataCalls.map { it.first }.toSet())
            assertTrue(api.metadataCalls.all { it.second == null })
            // Duplicate Room episode is excluded from backfill pool
            assertTrue(page1.revealedEpisodes.none { it.uuid == "ep-room-1" })
            // Room SQLite table remains untouched (zero SQLite bloat)
            assertEquals(listOf("ep-room-1", "ep-room-2"), localStore.getFeed().map { it.uuid })
            // Strictly sorted reverse-chronologically
            val epochs = page1.revealedEpisodes.map { it.publishedEpochMs }
            assertEquals(epochs.sortedDescending(), epochs)
            // Fallback title from CDN when subscribed title was blank
            val sampleB = page1.revealedEpisodes.first { it.podcastUuid == "pod-b" }
            assertEquals("Show B From CDN", sampleB.podcastTitle)
            assertEquals(api.podcastArtworkUrl("pod-b"), sampleB.artworkUrl)

            // Page 2 slices next 50 from SQLite with ZERO additional network calls
            val metadataCallsAfterPage1 = api.metadataCalls.size
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            val page2 = coordinator.feedBackfillStateFlow.value
            assertFalse(page2.isLoading)
            assertTrue(page2.hasMore)
            assertNull(page2.errorMessage)
            assertEquals(100, page2.revealedEpisodes.size)
            assertEquals(metadataCallsAfterPage1, api.metadataCalls.size)

            // Page 3 exhausts remaining 15 items and sets hasMore = false
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            val page3 = coordinator.feedBackfillStateFlow.value
            assertFalse(page3.isLoading)
            assertFalse(page3.hasMore)
            assertNull(page3.errorMessage)
            assertEquals(115, page3.revealedEpisodes.size)
            assertEquals(metadataCallsAfterPage1, api.metadataCalls.size)

            // Further calls (including retry = true when exhausted) stay no-op with zero network calls
            coordinator.loadMoreFeedEpisodes()
            coordinator.loadMoreFeedEpisodes(retry = true)
            drainTasks()
            assertEquals(115, coordinator.feedBackfillStateFlow.value.revealedEpisodes.size)
            assertEquals(metadataCallsAfterPage1, api.metadataCalls.size)

            // Verify pure mergeFeedWithBackfill prefers Room on UUID collision and preserves reverse-chrono order
            val collidingBackfill = listOf(
                makeFeedEpisode(
                    uuid = "ep-room-1",
                    podcastUuid = "pod-a",
                    title = "Backfill Duplicate",
                    publishedIso = isoAtDayOffset(baseSec, 200_000L),
                    playedUpToMs = 0L,
                    playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                ),
            ) + page1.revealedEpisodes
            val merged = SyncCoordinator.mergeFeedWithBackfill(localStore.getFeed(), collidingBackfill)
            assertEquals(2 + page1.revealedEpisodes.size, merged.size)
            val mergedRoom1 = merged.first { it.uuid == "ep-room-1" }
            assertEquals("Room Authoritative", mergedRoom1.title)
            assertEquals(600_000L, mergedRoom1.playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, mergedRoom1.playingStatus)
            val mergedEpochs = merged.map { it.publishedEpochMs }
            assertEquals(mergedEpochs.sortedDescending(), mergedEpochs)
        }

    @Test
    fun `SQLite backfill bounds CDN concurrency and streams newest episodes across shows`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            val showCount = 10
            val baseSec = 1_760_000_000L
            localStore.replaceSubscribedPodcasts(
                (1..showCount).map { idx ->
                    SubscribedPodcastEntity(uuid = "pod-$idx", title = "Show $idx")
                },
            )

            val inFlight = AtomicInteger(0)
            val maxObservedConcurrency = AtomicInteger(0)
            val waveEntered = CompletableDeferred<Unit>()
            val releaseGate = CompletableDeferred<Unit>()
            api.onFetchPodcastMetadata = { podUuid, _ ->
                val current = inFlight.incrementAndGet()
                maxObservedConcurrency.accumulateAndGet(current, ::maxOf)
                if (current >= SyncCoordinator.FEED_BACKFILL_CONCURRENCY) {
                    waveEntered.complete(Unit)
                }
                try {
                    releaseGate.await()
                    val showNum = podUuid.removePrefix("pod-").toInt()
                    PodcastCacheInfoDto(
                        uuid = podUuid,
                        title = "Show $showNum",
                        episodes = (1..4).map { epNum ->
                            // Global rank = epNum * 100 + showNum
                            val offsetSec = (epNum * 100 + showNum) * 1_000L
                            PodcastCacheEpisodeDto(
                                uuid = "$podUuid-ep-$epNum",
                                title = "Ep $showNum-$epNum",
                                url = "https://cdn/$podUuid-$epNum.mp3",
                                duration = 600.0,
                                published = isoAtDayOffset(baseSec, offsetSec),
                            )
                        },
                    )
                } finally {
                    inFlight.decrementAndGet()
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
                feedBackfillPageSize = 5,
            ).coordinator
            drainTasks()

            // Concurrent loadMore calls while in-flight are single-flight guarded
            coordinator.loadMoreFeedEpisodes()
            coordinator.loadMoreFeedEpisodes()
            runCurrent()
            assertTrue(coordinator.feedBackfillStateFlow.value.isLoading)

            waveEntered.await()
            assertEquals(SyncCoordinator.FEED_BACKFILL_CONCURRENCY, maxObservedConcurrency.get())
            assertEquals(SyncCoordinator.FEED_BACKFILL_CONCURRENCY, inFlight.get())

            releaseGate.complete(Unit)
            drainTasks()

            val state = coordinator.feedBackfillStateFlow.value
            assertFalse(state.isLoading)
            assertTrue(state.hasMore)
            assertNull(state.errorMessage)
            // Top 5 newest across 40 total episodes: ep-4 of shows 10, 9, 8, 7, 6
            assertEquals(
                listOf("pod-10-ep-4", "pod-9-ep-4", "pod-8-ep-4", "pod-7-ep-4", "pod-6-ep-4"),
                state.revealedEpisodes.map { it.uuid },
            )
            assertEquals(showCount, api.metadataCalls.size)
        }

    @Test
    fun `all-fail and offline latch error against auto-triggers until manual retry succeeds`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(
                    SubscribedPodcastEntity(uuid = "pod-1", title = "Show 1"),
                    SubscribedPodcastEntity(uuid = "pod-2", title = "Show 2"),
                ),
            )

            var failAll = true
            api.onFetchPodcastMetadata = { podUuid, _ ->
                if (failAll) {
                    if (podUuid == "pod-1") throw IOException("CDN timeout") else null
                } else {
                    PodcastCacheInfoDto(
                        uuid = podUuid,
                        title = "Recovered $podUuid",
                        episodes = listOf(
                            PodcastCacheEpisodeDto(
                                uuid = "$podUuid-old-1",
                                title = "Older Ep",
                                url = "https://cdn/$podUuid-old-1.mp3",
                                duration = 1200.0,
                                published = "2026-01-10T10:00:00Z",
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
            ).coordinator
            drainTasks()

            // First attempt fails for all shows -> error latched
            coordinator.loadMoreFeedEpisodes()
            drainTasks()

            val failed = coordinator.feedBackfillStateFlow.value
            assertFalse(failed.isLoading)
            assertTrue(failed.hasMore)
            assertNotNull(failed.errorMessage)
            assertTrue(failed.revealedEpisodes.isEmpty())
            val callsAfterFirstFail = api.metadataCalls.size
            assertEquals(2, callsAfterFirstFail)

            // Repeated auto-trigger calls (retry = false) must NEVER spin in a retry loop
            coordinator.loadMoreFeedEpisodes(retry = false)
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            assertEquals(callsAfterFirstFail, api.metadataCalls.size)

            // Manual retry while offline fails fast with zero network calls
            network.setState(isConnected = false)
            coordinator.loadMoreFeedEpisodes(retry = true)
            drainTasks()
            assertEquals(callsAfterFirstFail, api.metadataCalls.size)
            assertNotNull(coordinator.feedBackfillStateFlow.value.errorMessage)

            // Manual retry once back online succeeds
            network.setState(isConnected = true)
            failAll = false
            coordinator.loadMoreFeedEpisodes(retry = true)
            drainTasks()

            val recovered = coordinator.feedBackfillStateFlow.value
            assertFalse(recovered.isLoading)
            assertFalse(recovered.hasMore)
            assertNull(recovered.errorMessage)
            assertEquals(2, recovered.revealedEpisodes.size)
        }

    @Test
    fun `partial failure still publishes succeeded show episodes cleanly without error`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakePocketCastsApi()
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences()
        val downloads = FakeEpisodeDownloadController()
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

        localStore.replaceSubscribedPodcasts(
            listOf(
                SubscribedPodcastEntity(uuid = "pod-fail", title = "Broken Show"),
                SubscribedPodcastEntity(uuid = "pod-ok", title = "Healthy Show"),
            ),
        )
        api.onFetchPodcastMetadata = { podUuid, _ ->
            if (podUuid == "pod-fail") {
                throw IOException("HTTP 503")
            } else {
                PodcastCacheInfoDto(
                    uuid = podUuid,
                    title = "Healthy Show",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(
                            uuid = "ep-healthy-1",
                            title = "Healthy Older",
                            url = "https://cdn/healthy.mp3",
                            duration = 1500.0,
                            published = "2026-02-01T12:00:00Z",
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
        ).coordinator
        drainTasks()

        coordinator.loadMoreFeedEpisodes()
        drainTasks()

        val state = coordinator.feedBackfillStateFlow.value
        assertFalse(state.isLoading)
        assertFalse(state.hasMore)
        assertNull(state.errorMessage)
        assertEquals(listOf("ep-healthy-1"), state.revealedEpisodes.map { it.uuid })
    }

    @Test
    fun `signOut cancels in-flight backfill and never publishes stale results into cleared or new session`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok-a", "ref-a", "a@test", "user-a"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(sessionOwnerUserUuid = "user-a")
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(SubscribedPodcastEntity(uuid = "pod-a", title = "User A Show")),
            )

            val fetchStarted = CompletableDeferred<Unit>()
            val fetchRelease = CompletableDeferred<PodcastCacheInfoDto?>()
            api.onFetchPodcastMetadata = { _, _ ->
                fetchStarted.complete(Unit)
                fetchRelease.await()
            }

            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
            ).coordinator
            drainTasks()

            coordinator.loadMoreFeedEpisodes()
            fetchStarted.await()
            assertTrue(coordinator.feedBackfillStateFlow.value.isLoading)

            // Sign out while CDN request is suspended
            coordinator.signOut()
            assertEquals(FeedBackfillState(), coordinator.feedBackfillStateFlow.value)

            // Even if the old CDN deferred resolves afterward (and even if another user signs in),
            // stale user-a results must never be published
            authStore.saveSession(AuthSession("tok-b", "ref-b", "b@test", "user-b"))
            fetchRelease.complete(
                PodcastCacheInfoDto(
                    uuid = "pod-a",
                    title = "User A Show",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(
                            uuid = "ep-user-a-leak",
                            title = "Leaked Episode",
                            url = "https://cdn/leak.mp3",
                            published = "2026-02-01T12:00:00Z",
                        ),
                    ),
                ),
            )
            drainTasks()

            assertEquals(FeedBackfillState(), coordinator.feedBackfillStateFlow.value)
        }

    @Test
    fun `explicit forceFeed pull-to-refresh resets backfill while silent sync preserves it`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(SubscribedPodcastEntity(uuid = "pod-1", title = "Show 1")),
            )
            api.newReleases = listOf(
                NewReleaseEpisodeDto(
                    uuid = "ep-new-1",
                    podcastUuid = "pod-1",
                    podcastTitle = "Show 1",
                    title = "Newest",
                    url = "https://cdn/new.mp3",
                    published = "2026-03-01T12:00:00Z",
                    duration = 1800.0,
                ),
            )
            api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "Show 1",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-old-1",
                        title = "Older 1",
                        url = "https://cdn/old1.mp3",
                        duration = 1200.0,
                        published = "2026-01-15T12:00:00Z",
                    ),
                ),
            )

            var clock = 100_000L
            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = localStore,
                prefs = prefs,
                downloads = downloads,
                network = network,
                dispatcher = dispatcher,
                clockMs = { clock },
            ).coordinator
            drainTasks()

            // Load backfill
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            assertEquals(listOf("ep-old-1"), coordinator.feedBackfillStateFlow.value.revealedEpisodes.map { it.uuid })

            // Silent background TTL sync (forceFeed = false) MUST preserve backfill
            clock += SyncCoordinator.FEED_SYNC_TTL_MS + 1_000L
            coordinator.syncNow(silent = true, includeFeed = true, forceFeed = false)
            drainTasks()
            assertEquals(listOf("ep-old-1"), coordinator.feedBackfillStateFlow.value.revealedEpisodes.map { it.uuid })

            // Explicit pull-to-refresh (forceFeed = true) resets backfill cursor without wiping persistent SQLite catalogs
            clock += 1_000L
            val metadataCallsBeforePull = api.metadataCalls.size
            coordinator.syncNow(silent = false, includeFeed = true, forceFeed = true)
            drainTasks()
            assertEquals(FeedBackfillState(), coordinator.feedBackfillStateFlow.value)
            assertNotNull("Persistent SQLite catalog must survive forceFeed pull-to-refresh", localStore.getPodcastCatalog("pod-1"))

            // Next bottom scroll serves directly from persisted SQLite with 0 redundant CDN fan-out
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            assertEquals(metadataCallsBeforePull, api.metadataCalls.size)
            assertEquals(
                listOf("ep-old-1"),
                coordinator.feedBackfillStateFlow.value.revealedEpisodes.map { it.uuid },
            )
        }

    @Test
    fun `markCandidatePlayed and markCandidateUnplayed patch revealed and unrevealed backfill episodes in memory`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val downloads = FakeEpisodeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

            localStore.replaceSubscribedPodcasts(
                listOf(SubscribedPodcastEntity(uuid = "pod-1", title = "Show 1")),
            )
            api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "Show 1",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-bf-1",
                        title = "Backfill 1",
                        url = "https://cdn/bf1.mp3",
                        duration = 1800.0,
                        published = "2026-02-10T12:00:00Z",
                    ),
                    PodcastCacheEpisodeDto(
                        uuid = "ep-bf-2",
                        title = "Backfill 2",
                        url = "https://cdn/bf2.mp3",
                        duration = 2400.0,
                        published = "2026-02-09T12:00:00Z",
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
                feedBackfillPageSize = 1,
            ).coordinator
            drainTasks()

            // Page 1 reveals only ep-bf-1; ep-bf-2 stays in unrevealed pool
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            assertEquals(listOf("ep-bf-1"), coordinator.feedBackfillStateFlow.value.revealedEpisodes.map { it.uuid })

            val initialDetailMutationVersion = coordinator.detailMutationVersionFlow.value
            val ep1 = coordinator.feedBackfillStateFlow.value.revealedEpisodes.single()
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, ep1.playingStatus)

            // Mark revealed episode played -> updates in-memory revealed episode immediately
            assertTrue(coordinator.markCandidatePlayed(ep1.toQueueCandidate()))
            val afterPlayed = coordinator.feedBackfillStateFlow.value.revealedEpisodes.single()
            assertEquals(EpisodePlayingStatus.COMPLETED.code, afterPlayed.playingStatus)
            assertEquals(1_800_000L, afterPlayed.playedUpToMs)
            assertTrue(coordinator.detailMutationVersionFlow.value > initialDetailMutationVersion)

            // Mark revealed episode unplayed -> resets status & position immediately
            assertTrue(coordinator.markCandidateUnplayed(afterPlayed.toQueueCandidate()))
            val afterUnplayed = coordinator.feedBackfillStateFlow.value.revealedEpisodes.single()
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, afterUnplayed.playingStatus)
            assertEquals(0L, afterUnplayed.playedUpToMs)

            // Mark unrevealed episode ep-bf-2 played, then reveal page 2 -> patched state is present!
            assertTrue(
                coordinator.markCandidatePlayed(
                    QueueCandidate(
                        uuid = "ep-bf-2",
                        podcastUuid = "pod-1",
                        podcastTitle = "Show 1",
                        title = "Backfill 2",
                        enclosureUrl = "https://cdn/bf2.mp3",
                        publishedIso = "2026-02-09T12:00:00Z",
                        durationSec = 2400L,
                    ),
                ),
            )
            coordinator.loadMoreFeedEpisodes()
            drainTasks()
            val revealedEp2 = coordinator.feedBackfillStateFlow.value.revealedEpisodes.first { it.uuid == "ep-bf-2" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, revealedEp2.playingStatus)
            assertEquals(2_400_000L, revealedEp2.playedUpToMs)
        }

    @Test
    fun `loadMore syncs subscribed podcasts first when local list is empty`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakePocketCastsApi()
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences()
        val downloads = FakeEpisodeDownloadController()
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))

        api.subscribedPodcasts = listOf(
            UserPodcastDto(uuid = "pod-synced", title = "Synced Show"),
        )
        api.podcastMetadataByUuid["pod-synced"] = PodcastCacheInfoDto(
            uuid = "pod-synced",
            title = "Synced Show",
            episodes = listOf(
                PodcastCacheEpisodeDto(
                    uuid = "ep-from-synced",
                    title = "Old Ep",
                    url = "https://cdn/synced.mp3",
                    duration = 1000.0,
                    published = "2026-01-05T08:00:00Z",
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
            clockMs = { 50_000L },
        ).coordinator
        drainTasks()

        assertTrue(localStore.getSubscribedPodcasts().isEmpty())

        coordinator.loadMoreFeedEpisodes()
        drainTasks()

        assertEquals(1, api.subscribedPodcastsCallCount)
        val state = coordinator.feedBackfillStateFlow.value
        assertFalse(state.isLoading)
        assertFalse(state.hasMore)
        assertNull(state.errorMessage)
        assertEquals(listOf("ep-from-synced"), state.revealedEpisodes.map { it.uuid })
    }

    @Test
    fun `non-cancellation exception from localStore or syncSubscribedPodcasts sets errorMessage instead of crashing`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "u@test", "user-1"))
            val baseStore = InMemoryPodcastLocalStore()
            baseStore.replaceSubscribedPodcasts(
                listOf(SubscribedPodcastEntity(uuid = "pod-1", title = "Show 1")),
            )
            var failGetFeed = true
            val throwingStore = object : PodcastLocalStore by baseStore {
                override suspend fun getFeed(): List<FeedEpisodeEntity> {
                    if (failGetFeed) throw IllegalStateException("Simulated SQLite failure")
                    return baseStore.getFeed()
                }
            }
            val coordinator = createSyncCoordinatorHarness(
                authStore = authStore,
                api = api,
                localStore = baseStore,
                localStoreForCoordinator = throwingStore,
                dispatcher = dispatcher,
            ).coordinator
            drainTasks()

            coordinator.loadMoreFeedEpisodes()
            drainTasks()

            val failedState = coordinator.feedBackfillStateFlow.value
            assertFalse(failedState.isLoading)
            assertTrue(failedState.hasMore)
            assertEquals(FeedBackfillHelper.ERROR_LOAD_FAILED, failedState.errorMessage)

            // Also verify exception thrown by syncSubscribedPodcastsIfEmpty is caught cleanly
            failGetFeed = false
            val helper = FeedBackfillHelper(
                api = api,
                authStore = authStore,
                localStore = InMemoryPodcastLocalStore(),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                currentSubscribedPodcasts = { emptyList() },
                syncSubscribedPodcastsIfEmpty = { throw IllegalStateException("Sync failure") },
                currentSessionEpoch = { 1L },
                isSessionValid = { _, _ -> true },
                activeRecentlyCompleted = { _, _ -> null },
                clockMs = { 50_000L },
            )
            helper.loadMore()
            drainTasks()

            val helperFailed = helper.stateFlow.value
            assertFalse(helperFailed.isLoading)
            assertTrue(helperFailed.hasMore)
            assertEquals(FeedBackfillHelper.ERROR_LOAD_FAILED, helperFailed.errorMessage)
        }

    @Test
    fun `loadMore re-checks session validity inside stateLock so concurrent sign-out or account switch cannot mutate or block new session`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok-a", "ref-a", "a@test", "user-a"))
            val localStore = InMemoryPodcastLocalStore()
            val podcasts = listOf(SubscribedPodcastEntity(uuid = "pod-b", title = "Show B"))
            localStore.replaceSubscribedPodcasts(podcasts)
            api.podcastMetadataByUuid["pod-b"] = PodcastCacheInfoDto(
                uuid = "pod-b",
                title = "Show B",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-b-1",
                        title = "User B Episode",
                        url = "https://cdn/b1.mp3",
                        duration = 900.0,
                        published = "2026-02-01T12:00:00Z",
                    ),
                ),
            )

            var sessionEpoch = 1L
            var simulateSwitchBetweenCaptureAndLock = true
            lateinit var helper: FeedBackfillHelper
            helper = FeedBackfillHelper(
                api = api,
                authStore = authStore,
                localStore = localStore,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                scope = backgroundScope,
                ioDispatcher = dispatcher,
                currentSubscribedPodcasts = { podcasts },
                syncSubscribedPodcastsIfEmpty = { Result.success(emptyList()) },
                currentSessionEpoch = {
                    val captured = sessionEpoch
                    if (simulateSwitchBetweenCaptureAndLock) {
                        simulateSwitchBetweenCaptureAndLock = false
                        // Simulate account switch finishing before stateLock is acquired
                        sessionEpoch = 2L
                        authStore.saveSession(AuthSession("tok-b", "ref-b", "b@test", "user-b"))
                        helper.reset()
                    }
                    captured
                },
                isSessionValid = { expectedEpoch, expectedUuid ->
                    expectedEpoch == sessionEpoch && authStore.currentSession?.uuid == expectedUuid
                },
                activeRecentlyCompleted = { _, _ -> null },
                clockMs = { 50_000L },
            )

            // Stale loadMore captured user-a/epoch-1, then session switched to user-b/epoch-2 before stateLock
            helper.loadMore()

            // Must NOT flip isLoading = true or schedule a doomed job on the new session
            assertEquals(FeedBackfillState(), helper.stateFlow.value)

            // New session's legitimate loadMore must NOT be blocked and must succeed cleanly
            helper.loadMore()
            drainTasks()

            val state = helper.stateFlow.value
            assertFalse(state.isLoading)
            assertFalse(state.hasMore)
            assertNull(state.errorMessage)
            assertEquals(listOf("ep-b-1"), state.revealedEpisodes.map { it.uuid })
        }

}
