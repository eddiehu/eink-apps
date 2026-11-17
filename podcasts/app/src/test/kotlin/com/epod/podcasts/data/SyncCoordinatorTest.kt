package com.epod.podcasts.data

import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.InMemoryAuthStore
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PocketCastsConstants
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncCoordinatorTest {

    private class FakePocketCastsApi : PocketCastsApi {
        val upNextRequests = mutableListOf<UpNextSyncRequest>()
        val episodeProgressRequests = mutableListOf<EpisodeSyncRequest>()

        var nextUpNextResult: (UpNextSyncRequest) -> UpNextSyncResult = {
            UpNextSyncResult.NotModified
        }
        var userEpisodesByPodcast: MutableMap<String, List<UserPodcastEpisodeDto>> = mutableMapOf()
        var podcastMetadataByUuid: MutableMap<String, PodcastCacheInfoDto> = mutableMapOf()

        override suspend fun login(email: String, password: String): AuthSession {
            return AuthSession("token", "refresh", email, "user-1")
        }

        override suspend fun syncUpNext(request: UpNextSyncRequest): UpNextSyncResult {
            upNextRequests.add(request)
            return nextUpNextResult(request)
        }

        override suspend fun updateEpisodeProgress(request: EpisodeSyncRequest) {
            episodeProgressRequests.add(request)
        }

        override suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto> {
            return userEpisodesByPodcast[podcastUuid].orEmpty()
        }

        override suspend fun fetchPodcastMetadata(
            podcastUuid: String,
            episodeUuid: String?,
        ): PodcastCacheInfoDto? = podcastMetadataByUuid[podcastUuid]

        override suspend fun fetchPodcastShowNotes(podcastUuid: String): ShowNotesResponse? = null

        override suspend fun fetchChaptersJson(chaptersUrl: String): List<PodcastIndexChapterDto> = emptyList()

        override suspend fun fetchRawBytes(url: String): ByteArray = ByteArray(0)

        override fun podcastArtworkUrl(podcastUuid: String, size: Int): String =
            "https://static.pocketcasts.com/discover/images/webp/$size/$podcastUuid.webp"
    }

    private class FakeDownloadController : EpisodeDownloadController {
        override val storageStatsFlow: StateFlow<StorageStats> =
            MutableStateFlow(StorageStats(0, 0L))

        val deletedEpisodeUuids = mutableListOf<String>()
        val reconciledQueues = mutableListOf<List<String>>()

        override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) {
            reconciledQueues.add(queue.map { it.uuid })
        }

        override suspend fun deleteEpisodeFiles(episodeUuid: String) {
            deletedEpisodeUuids.add(episodeUuid)
        }

        override suspend fun deleteAllDownloads() {
            deletedEpisodeUuids.add("*ALL*")
        }

        override fun getLocalAudioFileIfReady(episodeUuid: String): File? = null

        override fun refreshStorageStats(): StorageStats = StorageStats(0, 0L)
    }

    private class RecordingPlaybackBridge : PlaybackSyncBridge {
        var activelyPlayingUuid: String? = null
        val activeChanges = mutableListOf<Pair<String?, Boolean>>()
        val remoteSeeks = mutableListOf<Pair<String, Long>>()

        override fun isActivelyPlaying(episodeUuid: String): Boolean =
            activelyPlayingUuid == episodeUuid

        override suspend fun onActiveEpisodeChanged(episode: QueuedEpisodeEntity?, autoPlay: Boolean) {
            activeChanges.add(episode?.uuid to autoPlay)
        }

        override suspend fun onRemotePositionUpdated(episodeUuid: String, positionMs: Long) {
            remoteSeeks.add(episodeUuid to positionMs)
        }
    }

    private fun episode(uuid: String, pos: Int, podcastUuid: String = "pod-1") = QueuedEpisodeEntity(
        uuid = uuid,
        queuePosition = pos,
        podcastUuid = podcastUuid,
        podcastTitle = "History Pod",
        title = "Episode $uuid",
        enclosureUrl = "https://cdn.example.com/$uuid.mp3",
        publishedIso = "2026-01-01T00:00:00Z",
        durationSec = 1800L,
    )

    @Test
    fun `playEpisode bumps tapped episode C to index 0 and shifts A to index 1`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val api = FakePocketCastsApi()
        val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
        val localStore = InMemoryPodcastLocalStore()
        val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
        val downloads = FakeDownloadController()
        val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
        val bridge = RecordingPlaybackBridge()

        localStore.replaceQueue(
            listOf(
                episode("A", 0),
                episode("B", 1),
                episode("C", 2),
                episode("D", 3),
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
            scope = scope,
            ioDispatcher = dispatcher,
            clockMs = { now++ },
        )
        coordinator.playbackBridge = bridge

        coordinator.playEpisode("C")
        val immediateQueue = localStore.getQueue().map { it.uuid }
        assertEquals(listOf("C", "A", "B", "D"), immediateQueue)
        assertEquals(listOf("C" to true), bridge.activeChanges)

        advanceUntilIdle()

        // Verify UP_NEXT_ACTION_PLAY_NOW (action = 1) was sent to /up_next/sync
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
            val scope = TestScope(dispatcher)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
            val downloads = FakeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    episode("C", 0),
                    episode("A", 1),
                    episode("B", 2),
                    episode("D", 3),
                ),
            )

            val coordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = network,
                scope = scope,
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

            // Verify EpisodeSyncRequest(status = COMPLETED = 3) AND UpNext REMOVE (action = 4) flushed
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
            val scope = TestScope(dispatcher)
            val api = FakePocketCastsApi()
            val authStore = InMemoryAuthStore(AuthSession("tok", "ref", "a@b.c", "u1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences(upNextServerModified = 0L)
            val downloads = FakeDownloadController()
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val bridge = RecordingPlaybackBridge()

            localStore.replaceQueue(
                listOf(
                    episode("A", 0, podcastUuid = "pod-1").copy(podcastTitle = "", durationSec = 0L),
                    episode("B", 1, podcastUuid = "pod-1"),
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
                scope = scope,
                ioDispatcher = dispatcher,
                clockMs = { clock++ },
            )
            coordinator.playbackBridge = bridge

            // Listen offline on episode B at 7m00s (420_000 ms)
            coordinator.recordPlaybackProgress(uuid = "B", positionMs = 420_000L, durationMs = 2_400_000L, flushRemote = true)
            advanceUntilIdle()
            assertEquals(0, api.episodeProgressRequests.size)
            assertEquals(1, localStore.getOutboxEntries().size)

            // Server has episode A at 5m30s (330s) and missing metadata available on cache service
            api.nextUpNextResult = {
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
                // Server thinks B is at 420s AFTER our outbox flushes
                UserPodcastEpisodeDto(uuid = "B", playedUpTo = 420L, playingStatus = 2, duration = 2400L),
            )

            // Toggle Mudita Offline+ switch OFF -> network reconnects and flushes outbox!
            network.setState(isConnected = true, isUnmeteredWifi = true)
            advanceUntilIdle()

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
}
