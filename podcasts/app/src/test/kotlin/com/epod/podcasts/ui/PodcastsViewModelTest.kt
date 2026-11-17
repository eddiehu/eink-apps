package com.epod.podcasts.ui

import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.EpisodeSyncRequest
import com.epod.podcasts.api.InMemoryAuthStore
import com.epod.podcasts.api.PocketCastsApi
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncRequest
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.EpisodeDownloadController
import com.epod.podcasts.data.FakeNetworkMonitor
import com.epod.podcasts.data.InMemoryAppPreferences
import com.epod.podcasts.data.InMemoryPodcastLocalStore
import com.epod.podcasts.data.PlaybackSyncBridge
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.StorageStats
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.playback.PlayerController
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PodcastsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeApi(
        private val authStore: InMemoryAuthStore,
    ) : PocketCastsApi {
        var failLogin = false
        var upNextEpisodes: List<UpNextEpisodeDto> = emptyList()
        var showNotesResponse: ShowNotesResponse? = null

        override suspend fun login(email: String, password: String): AuthSession {
            if (failLogin) throw IllegalStateException("Invalid credentials")
            val session = AuthSession("acc", "ref", email, "user-1")
            authStore.saveSession(session)
            return session
        }

        override suspend fun syncUpNext(request: UpNextSyncRequest): UpNextSyncResult {
            return UpNextSyncResult.Success(
                UpNextSyncResponse(
                    serverModified = 1000L,
                    episodes = upNextEpisodes,
                ),
            )
        }

        override suspend fun updateEpisodeProgress(request: EpisodeSyncRequest) = Unit

        override suspend fun fetchUserPodcastEpisodes(podcastUuid: String): List<UserPodcastEpisodeDto> = emptyList()

        override suspend fun fetchPodcastMetadata(podcastUuid: String, episodeUuid: String?): PodcastCacheInfoDto? = null

        override suspend fun fetchPodcastShowNotes(podcastUuid: String): ShowNotesResponse? = showNotesResponse

        override suspend fun fetchChaptersJson(chaptersUrl: String): List<PodcastIndexChapterDto> = emptyList()

        override suspend fun fetchRawBytes(url: String): ByteArray = ByteArray(0)

        override fun podcastArtworkUrl(podcastUuid: String, size: Int): String =
            "https://static.pocketcasts.com/discover/images/webp/$size/$podcastUuid.webp"
    }

    private class FakeDownloads : EpisodeDownloadController {
        private val _stats = MutableStateFlow(StorageStats(2, 4 * 1024 * 1024L))
        override val storageStatsFlow: StateFlow<StorageStats> = _stats.asStateFlow()
        val deletedUuids = mutableListOf<String>()

        override suspend fun reconcileWithQueue(queue: List<QueuedEpisodeEntity>) = Unit

        override suspend fun deleteEpisodeFiles(episodeUuid: String) {
            deletedUuids.add(episodeUuid)
        }

        override suspend fun deleteAllDownloads() {
            _stats.value = StorageStats(0, 0L)
        }

        override fun getLocalAudioFileIfReady(episodeUuid: String): File? = null

        override fun refreshStorageStats(): StorageStats = _stats.value
    }

    private class FakePlayerController(
        private val syncCoordinator: SyncCoordinator,
        initialState: PlaybackState = PlaybackState(),
    ) : PlayerController, PlaybackSyncBridge {
        private val _state = MutableStateFlow(initialState)
        override val playbackStateFlow: StateFlow<PlaybackState> = _state.asStateFlow()

        init {
            syncCoordinator.playbackBridge = this
        }

        override fun play() {
            _state.update { it.copy(isPlaying = true) }
        }

        override fun pause() {
            _state.update { it.copy(isPlaying = false) }
        }

        override fun togglePlayPause() {
            _state.update { it.copy(isPlaying = !it.isPlaying) }
        }

        override fun seekTo(positionMs: Long) {
            _state.update { it.copy(positionMs = positionMs.coerceAtLeast(0L)) }
        }

        override fun seekRelative(deltaMs: Long) {
            _state.update { it.copy(positionMs = (it.positionMs + deltaMs).coerceAtLeast(0L)) }
        }

        override fun setPlaybackSpeed(speed: Float) {
            _state.update { it.copy(playbackSpeed = speed) }
        }

        override suspend fun readCurrentPositionMs(): Long = _state.value.positionMs

        override suspend fun playEpisode(episodeUuid: String) {
            syncCoordinator.playEpisode(episodeUuid)
        }

        override suspend fun markCurrentPlayed(autoPlayNext: Boolean) {
            val uuid = _state.value.episodeUuid ?: return
            syncCoordinator.markPlayedAndAdvance(uuid, autoPlayNext)
        }

        override fun isActivelyPlaying(episodeUuid: String): Boolean =
            _state.value.isPlaying && _state.value.episodeUuid == episodeUuid

        override suspend fun onActiveEpisodeChanged(episode: QueuedEpisodeEntity?, autoPlay: Boolean) {
            if (episode == null) {
                _state.value = PlaybackState()
            } else {
                _state.update {
                    it.copy(
                        episodeUuid = episode.uuid,
                        podcastUuid = episode.podcastUuid,
                        podcastTitle = episode.podcastTitle,
                        episodeTitle = episode.title,
                        isPlaying = autoPlay,
                        positionMs = episode.playedUpToMs,
                        durationMs = episode.durationSec * 1000L,
                    )
                }
            }
        }

        override suspend fun onRemotePositionUpdated(episodeUuid: String, positionMs: Long) = Unit
    }

    private fun sampleEpisode(uuid: String, pos: Int, title: String = "Episode $pos") = QueuedEpisodeEntity(
        uuid = uuid,
        queuePosition = pos,
        podcastUuid = "pod-1",
        podcastTitle = "The Rest Is History",
        title = title,
        enclosureUrl = "https://cdn.example.com/$uuid.mp3",
        durationSec = 2400L,
        downloadStatus = DownloadStatus.DOWNLOADED,
    )

    private fun createHarness(
        scope: TestScope,
        loggedIn: Boolean = true,
        initialQueue: List<QueuedEpisodeEntity> = emptyList(),
    ): Triple<PodcastsViewModel, FakeApi, FakePlayerController> {
        val authStore = InMemoryAuthStore(
            if (loggedIn) AuthSession("acc", "ref", "reader@example.com", "user-1") else null,
        )
        val prefs = InMemoryAppPreferences()
        val localStore = InMemoryPodcastLocalStore()
        kotlinx.coroutines.runBlocking {
            if (initialQueue.isNotEmpty()) {
                localStore.replaceQueue(initialQueue)
            }
        }
        val api = FakeApi(authStore)
        val downloads = FakeDownloads()
        val network = FakeNetworkMonitor()
        val syncCoordinator = SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            networkMonitor = network,
            scope = scope.backgroundScope,
            ioDispatcher = testDispatcher,
        )
        val head = initialQueue.firstOrNull()
        val player = FakePlayerController(
            syncCoordinator = syncCoordinator,
            initialState = if (head != null) {
                PlaybackState(
                    episodeUuid = head.uuid,
                    podcastUuid = head.podcastUuid,
                    podcastTitle = head.podcastTitle,
                    episodeTitle = head.title,
                    isPlaying = true,
                    durationMs = head.durationSec * 1000L,
                )
            } else {
                PlaybackState()
            },
        )
        val chapters = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher)
        val vm = PodcastsViewModel(
            authStore = authStore,
            appPreferences = prefs,
            syncCoordinator = syncCoordinator,
            downloadController = downloads,
            chapterExtractor = chapters,
            playerController = player,
        )
        return Triple(vm, api, player)
    }

    @Test
    fun `bottom bar transitions Default to SpeedStrip to Default and updates speed`() = runTest(testDispatcher) {
        val (vm, _, player) = createHarness(this, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        advanceUntilIdle()

        assertEquals(NowPlayingBottomBarMode.Default, vm.uiState.value.bottomBarMode)

        vm.onSpeedButtonClicked()
        advanceUntilIdle()
        assertEquals(NowPlayingBottomBarMode.SpeedStrip, vm.uiState.value.bottomBarMode)

        vm.onSpeedSelected(1.5f)
        advanceUntilIdle()
        assertEquals(NowPlayingBottomBarMode.Default, vm.uiState.value.bottomBarMode)
        assertEquals(1.5f, vm.uiState.value.playbackSpeed, 0.001f)
        assertEquals(1.5f, player.playbackStateFlow.value.playbackSpeed, 0.001f)
    }

    @Test
    fun `bottom bar transitions Default to ConfirmMarkPlayed and handles No vs Yes`() = runTest(testDispatcher) {
        val ep1 = sampleEpisode("ep-1", 0, "First Episode")
        val ep2 = sampleEpisode("ep-2", 1, "Second Episode")
        val (vm, _, player) = createHarness(this, initialQueue = listOf(ep1, ep2))
        advanceUntilIdle()

        // Tap Played -> Cancel with No
        vm.onMarkPlayedClicked()
        advanceUntilIdle()
        assertEquals(NowPlayingBottomBarMode.ConfirmMarkPlayed, vm.uiState.value.bottomBarMode)

        vm.onCancelMarkPlayed()
        advanceUntilIdle()
        assertEquals(NowPlayingBottomBarMode.Default, vm.uiState.value.bottomBarMode)
        assertEquals(2, vm.uiState.value.queue.size)

        // Tap Played -> Confirm with Yes -> advances to ep2 and keeps playing
        vm.onMarkPlayedClicked()
        advanceUntilIdle()
        assertEquals(NowPlayingBottomBarMode.ConfirmMarkPlayed, vm.uiState.value.bottomBarMode)

        vm.onConfirmMarkPlayed()
        advanceUntilIdle()
        assertEquals(NowPlayingBottomBarMode.Default, vm.uiState.value.bottomBarMode)
        assertEquals(listOf("ep-2"), vm.uiState.value.queue.map { it.uuid })
        assertEquals("ep-2", player.playbackStateFlow.value.episodeUuid)
        assertTrue(player.playbackStateFlow.value.isPlaying)
    }

    @Test
    fun `bottom bar mode resets to Default when active episode changes`() = runTest(testDispatcher) {
        val ep1 = sampleEpisode("ep-1", 0)
        val ep2 = sampleEpisode("ep-2", 1)
        val (vm, _, _) = createHarness(this, initialQueue = listOf(ep1, ep2))
        advanceUntilIdle()

        vm.onSpeedButtonClicked()
        advanceUntilIdle()
        assertEquals(NowPlayingBottomBarMode.SpeedStrip, vm.uiState.value.bottomBarMode)

        vm.onQueueEpisodeClicked(ep2)
        advanceUntilIdle()
        assertEquals(NowPlayingBottomBarMode.Default, vm.uiState.value.bottomBarMode)
        assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
        assertEquals("ep-2", vm.uiState.value.queue.first().uuid)
    }

    @Test
    fun `login routing enters Login when logged out then NowPlaying or Queue after signIn`() = runTest(testDispatcher) {
        val (vm, api, _) = createHarness(this, loggedIn = false)
        advanceUntilIdle()
        assertEquals(AppRoute.Login, vm.uiState.value.route)

        // Empty credentials fail locally
        vm.signIn("", "")
        advanceUntilIdle()
        assertFalse(vm.uiState.value.loginState.errorMessage.isNullOrBlank())

        // Sign in with non-empty Up Next routes directly to NowPlaying
        api.upNextEpisodes = listOf(
            UpNextEpisodeDto(uuid = "ep-99", title = "Synced Ep", url = "https://cdn/ep99.mp3", podcast = "pod-1"),
        )
        vm.signIn("user@example.com", "secret")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isLoggedIn)
        assertNull(vm.uiState.value.loginState.errorMessage)
        assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

        // Sign out clears back to Login
        vm.signOut()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isLoggedIn)
        assertEquals(AppRoute.Login, vm.uiState.value.route)
    }

    @Test
    fun `login with empty queue routes to QueueScreen`() = runTest(testDispatcher) {
        val (vm, api, _) = createHarness(this, loggedIn = false)
        advanceUntilIdle()
        api.upNextEpisodes = emptyList()

        vm.signIn("user@example.com", "secret")
        advanceUntilIdle()

        assertTrue(vm.uiState.value.isLoggedIn)
        assertEquals(AppRoute.Queue, vm.uiState.value.route)
    }

    @Test
    fun `settings night mode and wifi-only toggles update state immediately`() = runTest(testDispatcher) {
        val (vm, _, _) = createHarness(this, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        advanceUntilIdle()

        vm.openQueue()
        vm.openSettings()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.route is AppRoute.Settings)

        assertFalse(vm.uiState.value.nightMode)
        assertTrue(vm.uiState.value.wifiOnlyDownloads)

        vm.setNightMode(true)
        vm.setWifiOnlyDownloads(false)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.nightMode)
        assertFalse(vm.uiState.value.wifiOnlyDownloads)

        // Back from Settings returns to Queue
        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.Queue, vm.uiState.value.route)
    }

    @Test
    fun `notes and chapters loading plus timestamp seek returns to NowPlaying`() = runTest(testDispatcher) {
        val ep1 = sampleEpisode("ep-1", 0)
        val (vm, api, player) = createHarness(this, initialQueue = listOf(ep1))
        api.showNotesResponse = ShowNotesResponse(
            podcast = ShowNotesPodcastDto(
                episodes = listOf(
                    ShowNotesEpisodeDto(
                        uuid = "ep-1",
                        showNotes = "<p>Intro at 01:30 and main topic at 12:00</p>",
                        chapters = listOf(
                            PodcastIndexChapterDto(startTime = 0.0, title = "Intro"),
                            PodcastIndexChapterDto(startTime = 720.0, title = "Main Topic"),
                        ),
                    ),
                ),
            ),
        )
        advanceUntilIdle()

        vm.openNotesChapters(NotesTab.NOTES)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.route is AppRoute.NotesChapters)
        assertEquals(2, vm.uiState.value.notesState.chapters.size)
        assertEquals(2, vm.uiState.value.notesState.showNotes.allTimestamps.size)

        vm.seekToTimestampAndReturnToPlayer(720_000L)
        advanceUntilIdle()
        assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
        assertEquals(720_000L, player.playbackStateFlow.value.positionMs)
    }
}
