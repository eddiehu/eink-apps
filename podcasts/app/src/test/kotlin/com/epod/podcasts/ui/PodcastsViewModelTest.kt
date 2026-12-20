package com.epod.podcasts.ui

import android.content.ContextWrapper
import android.graphics.Bitmap
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkState
import com.epod.eink.ui.components.SETTINGS_MAX_SECTION_SPACING_DP
import com.epod.eink.ui.components.SETTINGS_MIN_SECTION_SPACING_DP
import com.epod.eink.ui.components.SETTINGS_NON_EINK_THEME_ROW_HEIGHT_DP
import com.epod.eink.ui.components.computeSettingsVerticalRhythm
import com.epod.eink.ui.font.CustomFontStore
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.font.OpenTypeTableSniffer
import com.epod.eink.ui.font.buildMinimalSfnt
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.shouldCommitAutofillOnRouteChange
import com.epod.podcasts.ui.screens.PODCASTS_SETTINGS_GAP_COUNT
import com.epod.podcasts.ui.screens.PODCASTS_SETTINGS_RESTRICTED_HEIGHT_DP
import com.epod.podcasts.ui.screens.PODCASTS_SETTINGS_UNRESTRICTED_HEIGHT_DP
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastDto
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.PlaybackSyncBridge
import com.epod.podcasts.data.PodcastCatalogEntity
import com.epod.podcasts.data.PodcastEpisodeEntity
import com.epod.podcasts.data.PodcastLocalStore
import com.epod.podcasts.data.PodcastsSortOrder
import com.epod.podcasts.data.QueueCandidate
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.StorageStats
import com.epod.podcasts.data.SubscribedPodcastEntity
import com.epod.podcasts.data.SyncCoordinator
import com.epod.podcasts.data.parsePublishedEpochMs
import com.epod.podcasts.data.toQueueCandidate
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.playback.PlayerController
import com.epod.podcasts.testutil.FakeEpisodeDownloadController
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.testutil.FakePocketCastsApi
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryAuthStore
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.allocateTestBitmap
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeFeedEpisode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private class FakePlayerController(
        private val syncCoordinator: SyncCoordinator,
        private val appPreferences: AppPreferences,
        initialState: PlaybackState = PlaybackState(),
    ) : PlayerController, PlaybackSyncBridge {
        private val _state = MutableStateFlow(initialState)
        override val playbackStateFlow: StateFlow<PlaybackState> = _state.asStateFlow()
        var playCallCount = 0
        var playFeedEpisodeCallCount = 0

        init {
            syncCoordinator.playbackBridge = this
        }

        override fun play() {
            playCallCount++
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
            val clamped = speed.coerceIn(0.5f, 3.0f)
            appPreferences.setPlaybackSpeed(clamped)
            _state.update { it.copy(playbackSpeed = clamped) }
        }

        override suspend fun readCurrentPositionMs(): Long = _state.value.positionMs

        override suspend fun playEpisode(episodeUuid: String) {
            syncCoordinator.playEpisode(episodeUuid)
        }

        override suspend fun playFeedEpisode(episode: FeedEpisodeEntity) {
            playFeedEpisodeCallCount++
            syncCoordinator.playFeedEpisode(episode)
        }

        override suspend fun playNext(episode: QueuedEpisodeEntity): Boolean =
            syncCoordinator.playNext(episode)

        override suspend fun playFeedEpisodeNext(episode: FeedEpisodeEntity): Boolean =
            syncCoordinator.playFeedEpisodeNext(episode)

        override suspend fun playLast(episode: QueuedEpisodeEntity): Boolean =
            syncCoordinator.playLast(episode)

        override suspend fun playFeedEpisodeLast(episode: FeedEpisodeEntity): Boolean =
            syncCoordinator.playFeedEpisodeLast(episode)

        override suspend fun playCandidateNow(candidate: QueueCandidate, startPositionMs: Long?): Boolean {
            playFeedEpisodeCallCount++
            return syncCoordinator.playCandidateNow(candidate, startPositionMs = startPositionMs)
        }

        override suspend fun playCandidateNext(candidate: QueueCandidate): Boolean =
            syncCoordinator.playCandidateNext(candidate)

        override suspend fun playCandidateLast(candidate: QueueCandidate): Boolean =
            syncCoordinator.playCandidateLast(candidate)

        override suspend fun markCandidatePlayed(candidate: QueueCandidate, autoPlayNext: Boolean): Boolean =
            syncCoordinator.markCandidatePlayed(candidate, autoPlayNext = autoPlayNext)

        override suspend fun markCandidateUnplayed(candidate: QueueCandidate): Boolean =
            syncCoordinator.markCandidateUnplayed(candidate)

        override suspend fun moveUpNextEpisodeBy(episodeUuid: String, delta: Int): Boolean =
            syncCoordinator.moveUpNextEpisodeBy(episodeUuid, delta)

        override suspend fun reorderUpNext(orderedTailUuids: List<String>, expectedHeadUuid: String?): Boolean =
            syncCoordinator.reorderUpNext(orderedTailUuids, expectedHeadUuid)

        override suspend fun removeFromUpNext(episodeUuid: String): Boolean =
            syncCoordinator.removeFromUpNext(episodeUuid)

        override suspend fun markCurrentPlayed(autoPlayNext: Boolean) {
            val uuid = _state.value.episodeUuid
                ?: syncCoordinator.queueFlow.value.firstOrNull()?.uuid
                ?: return
            syncCoordinator.markPlayedAndAdvance(uuid, autoPlayNext)
        }

        override fun isActivelyPlaying(episodeUuid: String): Boolean =
            _state.value.isPlaying && _state.value.episodeUuid == episodeUuid

        override suspend fun onActiveEpisodeChanged(
            episode: QueuedEpisodeEntity?,
            autoPlay: Boolean,
            flushOutgoing: Boolean,
            initialSeekPositionMs: Long?,
        ) {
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
                        positionMs = initialSeekPositionMs ?: episode.playedUpToMs,
                        durationMs = episode.durationSec * 1000L,
                    )
                }
            }
        }

        override suspend fun onRemotePositionUpdated(
            episodeUuid: String,
            positionMs: Long,
            forceWhilePlaying: Boolean,
        ) = Unit
    }

    private fun sampleEpisode(
        uuid: String,
        pos: Int,
        title: String = "Episode $pos",
        podcastUuid: String = "pod-1",
    ) = QueuedEpisodeEntity(
        uuid = uuid,
        queuePosition = pos,
        podcastUuid = podcastUuid,
        podcastTitle = "The Rest Is History",
        title = title,
        enclosureUrl = "https://cdn.example.com/$uuid.mp3",
        durationSec = 2400L,
        downloadStatus = DownloadStatus.DOWNLOADED,
    )

    private suspend fun createHarness(
        scope: TestScope,
        loggedIn: Boolean = true,
        initialQueue: List<QueuedEpisodeEntity> = emptyList(),
        cachedArtworkLookup: (String) -> Bitmap? = { null },
        artworkLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
        prefs: InMemoryAppPreferences = InMemoryAppPreferences(),
        localStore: InMemoryPodcastLocalStore = InMemoryPodcastLocalStore(),
        customFontStore: CustomFontStore? = null,
        networkMonitor: FakeNetworkMonitor = FakeNetworkMonitor(),
    ): Triple<PodcastsViewModel, FakePocketCastsApi, FakePlayerController> {
        val authStore = InMemoryAuthStore(
            if (loggedIn) AuthSession("acc", "ref", "reader@example.com", "user-1") else null,
        )
        if (initialQueue.isNotEmpty()) {
            localStore.replaceQueue(initialQueue)
        }
        val api = FakePocketCastsApi(authStore)
        val downloads = FakeEpisodeDownloadController(StorageStats(2, 4 * 1024 * 1024L))
        val syncCoordinator = SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            networkMonitor = networkMonitor,
            scope = scope.backgroundScope,
            ioDispatcher = testDispatcher,
        )
        val head = initialQueue.firstOrNull()
        val player = FakePlayerController(
            syncCoordinator = syncCoordinator,
            appPreferences = prefs,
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
            cachedArtworkLookup = cachedArtworkLookup,
            artworkLoader = artworkLoader,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
            customFontStore = customFontStore,
            networkMonitor = networkMonitor,
        )
        return Triple(vm, api, player)
    }

    @Test
    fun `bottom bar transitions Default to SpeedStrip to Default and updates speed`() = runTest(testDispatcher) {
        val (vm, _, player) = createHarness(this, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        advanceUntilIdle()

        assertEquals(NowPlayingTopBarMode.Default, vm.uiState.value.topBarMode)

        vm.onSpeedButtonClicked()
        advanceUntilIdle()
        assertEquals(NowPlayingTopBarMode.SpeedStrip, vm.uiState.value.topBarMode)

        vm.onSpeedSelected(1.5f)
        advanceUntilIdle()
        assertEquals(NowPlayingTopBarMode.Default, vm.uiState.value.topBarMode)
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
        assertEquals(NowPlayingTopBarMode.ConfirmMarkPlayed, vm.uiState.value.topBarMode)

        vm.onCancelMarkPlayed()
        advanceUntilIdle()
        assertEquals(NowPlayingTopBarMode.Default, vm.uiState.value.topBarMode)
        assertEquals(2, vm.uiState.value.queue.size)

        // Tap Played -> Confirm with Yes -> advances to ep2 and keeps playing
        vm.onMarkPlayedClicked()
        advanceUntilIdle()
        assertEquals(NowPlayingTopBarMode.ConfirmMarkPlayed, vm.uiState.value.topBarMode)

        vm.onConfirmMarkPlayed()
        advanceUntilIdle()
        assertEquals(NowPlayingTopBarMode.Default, vm.uiState.value.topBarMode)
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
        assertEquals(NowPlayingTopBarMode.SpeedStrip, vm.uiState.value.topBarMode)

        vm.onPlayQueueEpisodeNow(ep2)
        advanceUntilIdle()
        assertEquals(NowPlayingTopBarMode.Default, vm.uiState.value.topBarMode)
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
        val syncedEpisodes = listOf(
            UpNextEpisodeDto(uuid = "ep-99", title = "Synced Ep", url = "https://cdn/ep99.mp3", podcast = "pod-1"),
        )
        api.onSyncUpNext = {
            UpNextSyncResult.Success(UpNextSyncResponse(serverModified = 1000L, episodes = syncedEpisodes))
        }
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
        api.onSyncUpNext = {
            UpNextSyncResult.Success(UpNextSyncResponse(serverModified = 1000L, episodes = emptyList()))
        }

        vm.signIn("user@example.com", "secret")
        advanceUntilIdle()

        assertTrue(vm.uiState.value.isLoggedIn)
        assertEquals(AppRoute.Queue, vm.uiState.value.route)
    }

    @Test
    fun `settings night mode and wifi-only toggles update state immediately`() = runTest(testDispatcher) {
        val (vm, _, _) = createHarness(this, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        advanceUntilIdle()

        vm.collapsePlayerSheet()
        vm.openSettings()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.route is AppRoute.Settings)

        assertEquals(NightModeSetting.AUTO, vm.uiState.value.nightModeSetting)
        assertFalse(vm.uiState.value.darkAppIcon)
        assertFalse(vm.uiState.value.nonEInkMode)
        assertEquals(com.epod.eink.ui.theme.LightColorTheme.WHITE, vm.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.BLACK, vm.uiState.value.darkColorTheme)
        assertTrue(vm.uiState.value.wifiOnlyDownloads)

        vm.setNightModeSetting(NightModeSetting.ON)
        vm.setDarkAppIcon(true)
        vm.setNonEInkMode(true)
        vm.setLightColorTheme(com.epod.eink.ui.theme.LightColorTheme.SEPIA)
        vm.setDarkColorTheme(com.epod.eink.ui.theme.DarkColorTheme.NAVY)
        vm.setWifiOnlyDownloads(false)
        advanceUntilIdle()

        assertEquals(NightModeSetting.ON, vm.uiState.value.nightModeSetting)
        assertTrue(vm.uiState.value.darkAppIcon)
        assertTrue(vm.uiState.value.nonEInkMode)
        assertEquals(com.epod.eink.ui.theme.LightColorTheme.SEPIA, vm.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.NAVY, vm.uiState.value.darkColorTheme)
        assertFalse(vm.uiState.value.wifiOnlyDownloads)

        vm.setNightModeSetting(NightModeSetting.OFF)
        advanceUntilIdle()
        assertEquals(NightModeSetting.OFF, vm.uiState.value.nightModeSetting)

        vm.setNightModeSetting(NightModeSetting.AUTO)
        advanceUntilIdle()
        assertEquals(NightModeSetting.AUTO, vm.uiState.value.nightModeSetting)

        // Navigate to UiFontPicker and back to Settings -> Queue
        vm.openUiFontPicker()
        advanceUntilIdle()
        assertEquals(AppRoute.UiFontPicker(returnTo = AppRoute.Queue), vm.uiState.value.route)
        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.Queue), vm.uiState.value.route)

        // Back from Settings returns to Queue
        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.Queue, vm.uiState.value.route)

        // Dark app icon, Non E-Ink mode, and color themes survive signOut and can be toggled back
        vm.signOut()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.darkAppIcon)
        assertTrue(vm.uiState.value.nonEInkMode)
        assertEquals(com.epod.eink.ui.theme.LightColorTheme.SEPIA, vm.uiState.value.lightColorTheme)
        assertEquals(com.epod.eink.ui.theme.DarkColorTheme.NAVY, vm.uiState.value.darkColorTheme)

        vm.setDarkAppIcon(false)
        vm.setNonEInkMode(false)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.darkAppIcon)
        assertFalse(vm.uiState.value.nonEInkMode)

        vm.setLauncherIconStyle(com.epod.eink.system.LauncherIconStyle.NAVY)
        val customUiFont = EInkFontSelection("jost", EInkFontWeight.REGULAR)
        vm.setUiFontSelection(customUiFont)
        vm.setUiFontScalePercent(125)
        advanceUntilIdle()
        assertEquals(com.epod.eink.system.LauncherIconStyle.NAVY, vm.uiState.value.launcherIconStyle)
        assertEquals(customUiFont, vm.uiState.value.uiFontSelection)
        assertEquals(125, vm.uiState.value.uiFontScalePercent)
        vm.signOut()
        advanceUntilIdle()
        assertEquals(com.epod.eink.system.LauncherIconStyle.NAVY, vm.uiState.value.launcherIconStyle)
        assertEquals(customUiFont, vm.uiState.value.uiFontSelection)
        assertEquals(125, vm.uiState.value.uiFontScalePercent)

        vm.setUiFontScalePercent(300)
        advanceUntilIdle()
        assertEquals(EInkUiFontScale.MAX_PERCENT, vm.uiState.value.uiFontScalePercent)
    }

    @Test
    fun `auto-loads chapters and show notes on startup and timestamp seek returns to NowPlaying`() = runTest(testDispatcher) {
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

        // Chapters and show notes auto-load immediately on NowPlaying without opening sibling panes
        assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
        assertEquals("ep-1", vm.uiState.value.notesState.episodeUuid)
        assertEquals(2, vm.uiState.value.notesState.chapters.size)
        assertEquals(2, vm.uiState.value.notesState.showNotes.allTimestamps.size)

        vm.openDescription()
        advanceUntilIdle()
        assertEquals(AppRoute.Description("ep-1"), vm.uiState.value.route)

        vm.seekToTimestampAndReturnToPlayer(720_000L)
        advanceUntilIdle()
        assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
        assertEquals(720_000L, player.playbackStateFlow.value.positionMs)

        vm.openChapters()
        advanceUntilIdle()
        assertEquals(AppRoute.Chapters("ep-1"), vm.uiState.value.route)

        vm.seekToTimestampAndReturnToPlayer(0L)
        advanceUntilIdle()
        assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
        assertEquals(0L, player.playbackStateFlow.value.positionMs)
    }

    @Test
    fun `nowPlayingEpisode and queue head strip transient downloadProgressPct while tail items keep live progress`() =
        runTest(testDispatcher) {
            val downloadingHead = sampleEpisode("ep-1", 0).copy(
                downloadStatus = DownloadStatus.DOWNLOADING,
                downloadProgressPct = 50,
            )
            val downloadingSecond = sampleEpisode("ep-2", 1).copy(
                downloadStatus = DownloadStatus.DOWNLOADING,
                downloadProgressPct = 75,
            )
            val (vm, _, _) = createHarness(this, initialQueue = listOf(downloadingHead, downloadingSecond))
            advanceUntilIdle()

            assertEquals(0, vm.uiState.value.queue[0].downloadProgressPct)
            assertEquals(75, vm.uiState.value.queue[1].downloadProgressPct)
            assertEquals(0, vm.uiState.value.nowPlayingEpisode?.downloadProgressPct)
        }

    @Test
    fun `setKompaktPreviewMode updates uiState and appPreferences`() = runTest(testDispatcher) {
        val prefs = InMemoryAppPreferences()
        val (vm, _, _) = createHarness(
            scope = this,
            prefs = prefs,
            initialQueue = listOf(sampleEpisode("ep-1", 0)),
        )
        advanceUntilIdle()

        assertEquals(KompaktPreviewMode.OFF, vm.uiState.value.kompaktPreviewMode)

        vm.setKompaktPreviewMode(KompaktPreviewMode.PHYSICAL_4_3)
        advanceUntilIdle()
        assertEquals(KompaktPreviewMode.PHYSICAL_4_3, vm.uiState.value.kompaktPreviewMode)
        assertEquals(KompaktPreviewMode.PHYSICAL_4_3, prefs.kompaktPreviewModeFlow.value)

        vm.setKompaktPreviewMode(KompaktPreviewMode.FIT_SCREEN)
        advanceUntilIdle()
        assertEquals(KompaktPreviewMode.FIT_SCREEN, vm.uiState.value.kompaktPreviewMode)
        assertEquals(KompaktPreviewMode.FIT_SCREEN, prefs.kompaktPreviewModeFlow.value)

        vm.setKompaktPreviewMode(KompaktPreviewMode.OFF)
        advanceUntilIdle()
        assertEquals(KompaktPreviewMode.OFF, vm.uiState.value.kompaktPreviewMode)
        assertEquals(KompaktPreviewMode.OFF, prefs.kompaktPreviewModeFlow.value)
    }

    @Test
    fun `setMuditaDisplayMode defaults to Clear and updates uiState and preferences`() = runTest(testDispatcher) {
        val prefs = InMemoryAppPreferences()
        val (vm, _, _) = createHarness(
            scope = this,
            prefs = prefs,
            initialQueue = listOf(sampleEpisode("ep-1", 0)),
        )
        advanceUntilIdle()

        assertEquals(MuditaDisplayMode.CLEAR, vm.uiState.value.muditaDisplayMode)
        assertFalse(vm.uiState.value.muditaKompaktMode)

        vm.setMuditaKompaktMode(true)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.muditaKompaktMode)
        assertTrue(prefs.muditaKompaktModeFlow.value)

        vm.setMuditaKompaktMode(false)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.muditaKompaktMode)
        assertFalse(prefs.muditaKompaktModeFlow.value)

        for (mode in MuditaDisplayMode.entries) {
            vm.setMuditaDisplayMode(mode)
            advanceUntilIdle()
            assertEquals(mode, vm.uiState.value.muditaDisplayMode)
            assertEquals(mode, prefs.muditaDisplayModeFlow.value)
        }
    }

    @Test
    fun `dev settings navigation preserves returnTo through Settings and Back`() = runTest(testDispatcher) {
        val (vm, _, _) = createHarness(this, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        advanceUntilIdle()

        // Queue -> Settings -> DevSettings -> Settings -> Queue
        vm.collapsePlayerSheet()
        advanceUntilIdle()
        assertEquals(AppRoute.Queue, vm.uiState.value.route)

        vm.openSettings()
        advanceUntilIdle()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.Queue), vm.uiState.value.route)

        vm.openDevSettings()
        advanceUntilIdle()
        assertEquals(AppRoute.DevSettings(returnTo = AppRoute.Queue), vm.uiState.value.route)

        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.Queue), vm.uiState.value.route)

        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.Queue, vm.uiState.value.route)

        // NowPlaying -> Settings -> DevSettings -> Settings -> NowPlaying
        vm.openNowPlaying()
        advanceUntilIdle()
        assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

        vm.openSettings()
        advanceUntilIdle()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.NowPlaying), vm.uiState.value.route)

        vm.openDevSettings()
        advanceUntilIdle()
        assertEquals(AppRoute.DevSettings(returnTo = AppRoute.NowPlaying), vm.uiState.value.route)

        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.NowPlaying), vm.uiState.value.route)

        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

        vm.setLauncherIconStyle(com.epod.eink.system.LauncherIconStyle.BLUE)
        advanceUntilIdle()
        assertEquals(com.epod.eink.system.LauncherIconStyle.BLUE, vm.uiState.value.launcherIconStyle)
    }

    @Test
    fun `uiState isSyncing reflects SyncCoordinator syncStatusFlow during active sync`() = runTest(testDispatcher) {
        val (vm, api, _) = createHarness(this, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isSyncing)

        val syncGate = CompletableDeferred<UpNextSyncResult>()
        api.onSyncUpNext = { syncGate.await() }

        vm.syncNow()
        testScheduler.runCurrent()
        assertTrue(vm.uiState.value.isSyncing)

        syncGate.complete(UpNextSyncResult.NotModified)
        advanceUntilIdle()
        testScheduler.runCurrent()
        assertFalse("Expected isSyncing=false, state=${vm.uiState.value}", vm.uiState.value.isSyncing)
    }

    @Test
    fun `artworkBitmapFlow serves cached lookup and ignores stale rapid-switch completions`() =
        runTest(testDispatcher) {
            val bmp1 = allocateTestBitmap()
            val bmp2 = allocateTestBitmap()
            val bmp3 = allocateTestBitmap()
            val pod2Gate = CompletableDeferred<Bitmap?>()
            var loaderCalls = 0

            val ep1 = sampleEpisode("ep-1", 0, podcastUuid = "pod-1")
            val ep2 = sampleEpisode("ep-2", 1, podcastUuid = "pod-2")
            val ep3 = sampleEpisode("ep-3", 2, podcastUuid = "pod-3")

            val (vm, _, player) = createHarness(
                scope = this,
                initialQueue = listOf(ep1, ep2, ep3),
                cachedArtworkLookup = { podUuid -> if (podUuid == "pod-1") bmp1 else null },
                artworkLoader = { podUuid, _ ->
                    loaderCalls++
                    when (podUuid) {
                        "pod-2" -> pod2Gate.await()
                        "pod-3" -> bmp3
                        else -> null
                    }
                },
            )
            advanceUntilIdle()
            assertTrue(vm.artworkBitmapFlow.value === bmp1)
            assertEquals(0, loaderCalls)

            // Rapidly switch pod-1 -> pod-2 (suspends) -> pod-3 (completes)
            player.onActiveEpisodeChanged(ep2, autoPlay = true)
            testScheduler.runCurrent()
            assertNull(vm.artworkBitmapFlow.value)

            player.onActiveEpisodeChanged(ep3, autoPlay = true)
            advanceUntilIdle()
            assertTrue(vm.artworkBitmapFlow.value === bmp3)

            // Late pod-2 completion must not overwrite pod-3 artwork
            pod2Gate.complete(bmp2)
            advanceUntilIdle()
            assertTrue(vm.artworkBitmapFlow.value === bmp3)
        }

    @Test
    fun `active episode change updates Chapters, Description, and NowPlaying notesState or exits to Queue`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-1", 0, title = "Episode One")
            val ep2 = sampleEpisode("ep-2", 1, title = "Episode Two")
            val (vm, api, player) = createHarness(this, initialQueue = listOf(ep1, ep2))
            api.showNotesResponse = ShowNotesResponse(
                podcast = ShowNotesPodcastDto(
                    episodes = listOf(
                        ShowNotesEpisodeDto(
                            uuid = "ep-1",
                            showNotes = "<p>Notes One</p>",
                            chapters = listOf(PodcastIndexChapterDto(startTime = 0.0, title = "Ep1 Ch1")),
                        ),
                        ShowNotesEpisodeDto(
                            uuid = "ep-2",
                            showNotes = "<p>Notes Two</p>",
                            chapters = listOf(PodcastIndexChapterDto(startTime = 0.0, title = "Ep2 Ch1")),
                        ),
                    ),
                ),
            )
            advanceUntilIdle()

            // Staying on NowPlaying still updates notesState when episode switches
            assertEquals("Ep1 Ch1", vm.uiState.value.notesState.chapters.single().title)
            player.onActiveEpisodeChanged(ep2, autoPlay = true)
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            assertEquals("ep-2", vm.uiState.value.notesState.episodeUuid)
            assertEquals("Ep2 Ch1", vm.uiState.value.notesState.chapters.single().title)

            // Active episode switch while Description is open updates route & notes
            vm.openDescription()
            advanceUntilIdle()
            assertEquals(AppRoute.Description("ep-2"), vm.uiState.value.route)
            assertEquals("Notes Two", vm.uiState.value.notesState.showNotes.plainText)

            player.onActiveEpisodeChanged(ep1, autoPlay = true)
            advanceUntilIdle()
            assertEquals(AppRoute.Description("ep-1"), vm.uiState.value.route)
            assertEquals("ep-1", vm.uiState.value.notesState.episodeUuid)
            assertEquals("Notes One", vm.uiState.value.notesState.showNotes.plainText)

            // Active episode switch while Chapters is open updates route & chapters
            vm.openChapters()
            advanceUntilIdle()
            assertEquals(AppRoute.Chapters("ep-1"), vm.uiState.value.route)
            player.onActiveEpisodeChanged(ep2, autoPlay = true)
            advanceUntilIdle()
            assertEquals(AppRoute.Chapters("ep-2"), vm.uiState.value.route)
            assertEquals("Ep2 Ch1", vm.uiState.value.notesState.chapters.single().title)

            // Sign out clears back to Login
            player.onActiveEpisodeChanged(null, autoPlay = false)
            vm.signOut()
            advanceUntilIdle()
            assertEquals(AppRoute.Login, vm.uiState.value.route)
        }

    @Test
    fun `active episode cleared to null while Chapters or Description open exits to Queue when still logged in`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-1", 0, title = "Episode One")
            val localStore = InMemoryPodcastLocalStore()
            val (vm, _, player) = createHarness(
                scope = this,
                initialQueue = listOf(ep1),
                localStore = localStore,
            )
            advanceUntilIdle()

            vm.openChapters()
            advanceUntilIdle()
            assertEquals(AppRoute.Chapters("ep-1"), vm.uiState.value.route)

            localStore.replaceQueue(emptyList())
            player.onActiveEpisodeChanged(null, autoPlay = false)
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)
            assertNull(vm.uiState.value.notesState.episodeUuid)
        }

    @Test
    fun `collapsing Chapters or Description to Queue then reopening bottom bar always enters NowPlaying`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-1", 0)
            val (vm, _, _) = createHarness(this, initialQueue = listOf(ep1))
            advanceUntilIdle()

            // Chapters -> collapse to Queue -> reopen bottom bar -> NowPlaying
            vm.openChapters()
            advanceUntilIdle()
            assertEquals(AppRoute.Chapters("ep-1"), vm.uiState.value.route)

            vm.collapsePlayerSheet()
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)

            vm.openNowPlaying()
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

            // Description -> collapse to Queue -> reopen bottom bar -> NowPlaying
            vm.openDescription()
            advanceUntilIdle()
            assertEquals(AppRoute.Description("ep-1"), vm.uiState.value.route)

            vm.collapsePlayerSheet()
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)

            vm.openNowPlaying()
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
        }

    @Test
    fun `skipToNextChapter and skipToPreviousChapter handle 3s restart threshold and pre-roll boundaries`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-1", 0)
            val (vm, api, player) = createHarness(this, initialQueue = listOf(ep1))
            api.showNotesResponse = ShowNotesResponse(
                podcast = ShowNotesPodcastDto(
                    episodes = listOf(
                        ShowNotesEpisodeDto(
                            uuid = "ep-1",
                            chapters = listOf(
                                PodcastIndexChapterDto(startTime = 30.0, title = "Chapter 1"),
                                PodcastIndexChapterDto(startTime = 120.0, title = "Chapter 2"),
                                PodcastIndexChapterDto(startTime = 300.0, title = "Chapter 3"),
                            ),
                        ),
                    ),
                ),
            )
            advanceUntilIdle()
            assertEquals(3, vm.uiState.value.notesState.chapters.size)

            // Pre-roll at 10s (>3s before Chapter 1): previous restarts at 0s, next jumps to Chapter 1 (30s)
            player.seekTo(10_000L)
            vm.skipToPreviousChapter()
            assertEquals(0L, player.playbackStateFlow.value.positionMs)

            vm.skipToNextChapter()
            assertEquals(30_000L, player.playbackStateFlow.value.positionMs)

            // 1.5s into Chapter 1 (31.5s, <= 3s threshold): previous jumps back to 0s pre-roll
            player.seekTo(31_500L)
            vm.skipToPreviousChapter()
            assertEquals(0L, player.playbackStateFlow.value.positionMs)

            // Advance through Chapter 1 -> Chapter 2 -> Chapter 3
            vm.skipToNextChapter()
            assertEquals(30_000L, player.playbackStateFlow.value.positionMs)
            vm.skipToNextChapter()
            assertEquals(120_000L, player.playbackStateFlow.value.positionMs)
            vm.skipToNextChapter()
            assertEquals(300_000L, player.playbackStateFlow.value.positionMs)

            // On last chapter, skipToNextChapter is a no-op
            player.seekTo(315_000L)
            vm.skipToNextChapter()
            assertEquals(315_000L, player.playbackStateFlow.value.positionMs)

            // > 3s into Chapter 3 (315s): skipToPreviousChapter restarts Chapter 3 (300s)
            vm.skipToPreviousChapter()
            assertEquals(300_000L, player.playbackStateFlow.value.positionMs)

            // <= 3s into Chapter 3 (302s): skipToPreviousChapter jumps to Chapter 2 (120s)
            player.seekTo(302_000L)
            vm.skipToPreviousChapter()
            assertEquals(120_000L, player.playbackStateFlow.value.positionMs)
        }

    @Test
    fun `navigateBack full route and topBarMode matrix plus index-0 click resume`() =
        runTest(testDispatcher) {
            // 1. Login route returns false on navigateBack
            val (loggedOutVm, _, _) = createHarness(this, loggedIn = false)
            advanceUntilIdle()
            assertEquals(AppRoute.Login, loggedOutVm.uiState.value.route)
            assertFalse(loggedOutVm.navigateBack())

            // 2. Logged-in navigation matrix
            val ep1 = sampleEpisode("ep-1", 0)
            val (vm, _, player) = createHarness(this, initialQueue = listOf(ep1))
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

            // NowPlaying with SpeedStrip -> navigateBack resets topBarMode to Default and stays on NowPlaying
            vm.onSpeedButtonClicked()
            advanceUntilIdle()
            assertEquals(NowPlayingTopBarMode.SpeedStrip, vm.uiState.value.topBarMode)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(NowPlayingTopBarMode.Default, vm.uiState.value.topBarMode)
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

            // Chapters & Description -> navigateBack returns to NowPlaying
            vm.openChapters()
            advanceUntilIdle()
            assertEquals(AppRoute.Chapters("ep-1"), vm.uiState.value.route)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

            vm.openDescription()
            advanceUntilIdle()
            assertEquals(AppRoute.Description("ep-1"), vm.uiState.value.route)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

            // NowPlaying (Default) -> navigateBack goes to Queue -> navigateBack returns false
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)
            assertFalse(vm.navigateBack())

            // Pause ep-1 and play index-0 episode in Queue -> resumes playback and opens NowPlaying
            player.pause()
            advanceUntilIdle()
            assertFalse(player.playbackStateFlow.value.isPlaying)
            vm.onPlayQueueEpisodeNow(ep1)
            advanceUntilIdle()
            assertTrue(player.playbackStateFlow.value.isPlaying)
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
        }

    @Test
    fun `paused onConfirmMarkPlayed sets autoPlayNext false and clears player when last episode played`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-1", 0, "First")
            val ep2 = sampleEpisode("ep-2", 1, "Last")
            val (vm, _, player) = createHarness(this, initialQueue = listOf(ep1, ep2))
            advanceUntilIdle()

            player.pause()
            advanceUntilIdle()
            assertFalse(player.playbackStateFlow.value.isPlaying)

            // Mark ep-1 played while paused -> advances to ep-2 with isPlaying == false
            vm.onMarkPlayedClicked()
            vm.onConfirmMarkPlayed()
            advanceUntilIdle()
            assertEquals(listOf("ep-2"), vm.uiState.value.queue.map { it.uuid })
            assertEquals("ep-2", player.playbackStateFlow.value.episodeUuid)
            assertFalse(player.playbackStateFlow.value.isPlaying)

            // Mark last episode ep-2 played -> queue becomes empty and active episode clears
            vm.onMarkPlayedClicked()
            vm.onConfirmMarkPlayed()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.queue.isEmpty())
            assertNull(player.playbackStateFlow.value.episodeUuid)
            assertFalse(player.playbackStateFlow.value.isPlaying)
        }

    @Test
    fun `paused seekToTimestampAndReturnToPlayer auto-resumes playback and returns to NowPlaying`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-1", 0)
            val (vm, _, player) = createHarness(this, initialQueue = listOf(ep1))
            advanceUntilIdle()

            player.pause()
            vm.openDescription()
            advanceUntilIdle()
            assertFalse(player.playbackStateFlow.value.isPlaying)
            assertEquals(AppRoute.Description("ep-1"), vm.uiState.value.route)

            vm.seekToTimestampAndReturnToPlayer(95_000L)
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            assertEquals(95_000L, player.playbackStateFlow.value.positionMs)
            assertTrue(player.playbackStateFlow.value.isPlaying)
        }

    @Test
    fun `openChapters retries loadNotesAndChapters when previous load had transient failure`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-1", 0)
            val (vm, api, _) = createHarness(this, initialQueue = listOf(ep1))
            var shouldFailNotes = true
            api.onFetchPodcastShowNotes = {
                if (shouldFailNotes) {
                    null
                } else {
                    ShowNotesResponse(
                        podcast = ShowNotesPodcastDto(
                            episodes = listOf(
                                ShowNotesEpisodeDto(
                                    uuid = "ep-1",
                                    showNotes = "<p>Recovered notes</p>",
                                    chapters = listOf(PodcastIndexChapterDto(startTime = 0.0, title = "Recovered Ch1")),
                                ),
                            ),
                        ),
                    )
                }
            }
            advanceUntilIdle()

            assertTrue(vm.uiState.value.notesState.hasTransientFailure)
            assertTrue(vm.uiState.value.notesState.chapters.isEmpty())

            shouldFailNotes = false
            vm.openChapters()
            advanceUntilIdle()

            assertEquals(AppRoute.Chapters("ep-1"), vm.uiState.value.route)
            assertFalse(vm.uiState.value.notesState.hasTransientFailure)
            assertEquals("Recovered Ch1", vm.uiState.value.notesState.chapters.single().title)
            assertEquals("Recovered notes", vm.uiState.value.notesState.showNotes.plainText)
        }

    @Test
    fun `signIn API failure sets login errorMessage and clearLoginError clears it`() =
        runTest(testDispatcher) {
            val (vm, api, _) = createHarness(this, loggedIn = false)
            advanceUntilIdle()
            assertEquals(AppRoute.Login, vm.uiState.value.route)

            api.loginHandler = { _, _ -> throw IOException("Invalid email or password") }
            vm.signIn("reader@example.com", "wrong-pass")
            advanceUntilIdle()

            assertFalse(vm.uiState.value.isLoggedIn)
            assertFalse(vm.uiState.value.loginState.isSubmitting)
            assertEquals("Invalid email or password", vm.uiState.value.loginState.errorMessage)
            assertEquals(AppRoute.Login, vm.uiState.value.route)

            vm.clearLoginError()
            advanceUntilIdle()
            assertNull(vm.uiState.value.loginState.errorMessage)
        }

    @Test
    fun `toggling nonEInkMode reloads active podcast artwork in new mode`() = runTest(testDispatcher) {
        val ep1 = sampleEpisode("ep-1", 0, podcastUuid = "pod-color-1")
        val prefs = InMemoryAppPreferences()
        val monoBmp = allocateTestBitmap()
        val colorBmp = allocateTestBitmap()
        val loadModes = mutableListOf<Boolean>()
        val (vm, _, _) = createHarness(
            scope = this,
            initialQueue = listOf(ep1),
            prefs = prefs,
            cachedArtworkLookup = { null },
            artworkLoader = { _, _ ->
                val isColor = prefs.nonEInkModeFlow.value
                loadModes.add(isColor)
                if (isColor) colorBmp else monoBmp
            },
        )
        advanceUntilIdle()

        assertEquals(listOf(false), loadModes)
        assertTrue(vm.artworkBitmapFlow.value === monoBmp)

        vm.setNonEInkMode(true)
        advanceUntilIdle()
        assertEquals(listOf(false, true), loadModes)
        assertTrue(vm.artworkBitmapFlow.value === colorBmp)

        vm.setNonEInkMode(false)
        advanceUntilIdle()
        assertEquals(listOf(false, true, false), loadModes)
        assertTrue(vm.artworkBitmapFlow.value === monoBmp)
    }

    @Test
    fun `artwork load retries when fallbackArtUrl arrives after initial null result`() = runTest(testDispatcher) {
        val epWithoutArt = sampleEpisode("ep-art-retry", 0, podcastUuid = "pod-art-retry").copy(artworkUrl = null)
        val localStore = InMemoryPodcastLocalStore().apply { replaceQueue(listOf(epWithoutArt)) }
        val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "reader@example.com", "user-1"))
        val prefs = InMemoryAppPreferences()
        val api = FakePocketCastsApi(authStore)
        val downloads = FakeEpisodeDownloadController(StorageStats(0, 0L))
        val syncCoordinator = SyncCoordinator(
            api = api,
            authStore = authStore,
            localStore = localStore,
            appPreferences = prefs,
            downloadController = downloads,
            networkMonitor = FakeNetworkMonitor(),
            scope = backgroundScope,
            ioDispatcher = testDispatcher,
        )
        val recoveredBmp = allocateTestBitmap()
        val requestedUrls = mutableListOf<String?>()
        val vm = PodcastsViewModel(
            authStore = authStore,
            appPreferences = prefs,
            syncCoordinator = syncCoordinator,
            downloadController = downloads,
            chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
            playerController = FakePlayerController(syncCoordinator, prefs),
            cachedArtworkLookup = { null },
            artworkLoader = { _, fallbackUrl ->
                requestedUrls.add(fallbackUrl)
                if (fallbackUrl != null) recoveredBmp else null
            },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        assertEquals(listOf<String?>(null), requestedUrls)
        assertNull(vm.artworkBitmapFlow.value)

        // Fallback URL arrives via queue sync: artworkLoader must retry and succeed
        localStore.replaceQueue(listOf(epWithoutArt.copy(artworkUrl = "https://cdn.example.com/art.jpg")))
        testScheduler.runCurrent()
        advanceUntilIdle()

        assertEquals(listOf(null, "https://cdn.example.com/art.jpg"), requestedUrls)
        assertTrue(vm.artworkBitmapFlow.value === recoveredBmp)
    }

    @Test
    fun `forced 401 authStore clear resets route so subsequent signIn never flashes Settings`() =
        runTest(testDispatcher) {
            val ep = sampleEpisode("ep-401", 0, podcastUuid = "pod-401")
            val localStore = InMemoryPodcastLocalStore().apply { replaceQueue(listOf(ep)) }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "reader@example.com", "user-1"))
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController(StorageStats(0, 0L))
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = downloads,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = FakePlayerController(syncCoordinator, prefs),
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            // Navigate to Settings while logged in
            vm.openSettings()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.route is AppRoute.Settings)

            // Simulate forced 401 sign-out (authStore.clear() directly, bypassing vm.signOut())
            authStore.clear()
            advanceUntilIdle()
            assertEquals(AppRoute.Login, vm.uiState.value.route)

            // Record every route emitted during re-signIn
            val observedRoutes = mutableListOf<AppRoute>()
            val collectJob = backgroundScope.launch {
                vm.uiState.collect { observedRoutes.add(it.route) }
            }
            vm.signIn("reader@example.com", "secret")
            advanceUntilIdle()
            collectJob.cancel()

            assertTrue(
                "Re-signIn after forced 401 must never flash Settings, observed=$observedRoutes",
                observedRoutes.none { it is AppRoute.Settings },
            )
        }

    @Test
    fun `index-0 progress and download updates do not emit redundant uiState, foreground hooks sync, and pre-roll skips to prior chapter`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-guard-0", 0, podcastUuid = "pod-guard").copy(durationSec = 600L)
            val ep1 = sampleEpisode("ep-guard-1", 1, podcastUuid = "pod-guard")
            val localStore = InMemoryPodcastLocalStore().apply { replaceQueue(listOf(ep0, ep1)) }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "reader@example.com", "user-1"))
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L)
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
            }
            val downloads = FakeEpisodeDownloadController(StorageStats(0, 0L))
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val playerController = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = downloads,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = playerController,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            // 1. uiState emission-count guard on index-0 progress & download updates
            var emissions = 0
            val countJob = backgroundScope.launch {
                vm.uiState.collect { emissions++ }
            }
            testScheduler.runCurrent()
            val baselineEmissions = emissions

            localStore.upsertEpisode(
                ep0.copy(
                    playedUpToMs = 15_000L,
                    localModifiedAtMs = 999L,
                    downloadStatus = DownloadStatus.DOWNLOADING,
                    downloadProgressPct = 50,
                    localAudioPath = "/tmp/ep.audio",
                ),
            )
            advanceUntilIdle()
            assertEquals(
                "Index-0 checkpoint/download mutation must emit 0 extra uiState updates",
                baselineEmissions,
                emissions,
            )
            countJob.cancel()

            // 2. onForegroundStart & onBackgroundPollSync trigger sync when logged in
            val callsBefore = api.upNextRequests.size
            vm.onForegroundStart()
            testScheduler.runCurrent()
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertTrue(
                "Expected onForegroundStart to trigger syncUpNext (before=$callsBefore, after=${api.upNextRequests.size})",
                api.upNextRequests.size > callsBefore,
            )

            val callsAfterFg = api.upNextRequests.size
            vm.onBackgroundPollSync()
            testScheduler.runCurrent()
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertTrue(
                "Expected onBackgroundPollSync to trigger syncUpNext (before=$callsAfterFg, after=${api.upNextRequests.size})",
                api.upNextRequests.size > callsAfterFg,
            )

            // 3. <=3s pre-roll skipToPreviousChapter jumps to previous chapter; >3s restarts current chapter
            val ch1 = com.epod.podcasts.data.ChapterEntity("ep-guard-0", 0, 0L, 60_000L, "Intro", null, com.epod.podcasts.data.ChapterSource.EMBEDDED_ID3)
            val ch2 = com.epod.podcasts.data.ChapterEntity("ep-guard-0", 1, 60_000L, 180_000L, "Topic", null, com.epod.podcasts.data.ChapterSource.EMBEDDED_ID3)
            localStore.replaceChapters("ep-guard-0", listOf(ch1, ch2))
            vm.loadNotesAndChapters(ep0)
            advanceUntilIdle()

            playerController.seekTo(62_000L) // 2s into chapter 2 (<= 3s pre-roll) -> jumps to chapter 1 (0ms)
            vm.skipToPreviousChapter()
            advanceUntilIdle()
            assertEquals(0L, playerController.playbackStateFlow.value.positionMs)

            playerController.seekTo(70_000L) // 10s into chapter 2 (> 3s) -> restarts chapter 2 (60_000ms)
            vm.skipToPreviousChapter()
            advanceUntilIdle()
            assertEquals(60_000L, playerController.playbackStateFlow.value.positionMs)

            // 4. shouldPollPlaybackPosition helper checks screen interactivity and active route
            assertFalse(
                com.epod.podcasts.shouldPollPlaybackPosition(
                    isScreenInteractive = false,
                    route = AppRoute.NowPlaying,
                    hasActiveChapters = true,
                ),
            )
            assertTrue(
                com.epod.podcasts.shouldPollPlaybackPosition(
                    isScreenInteractive = true,
                    route = AppRoute.NowPlaying,
                    hasActiveChapters = false,
                ),
            )
            assertFalse(
                com.epod.podcasts.shouldPollPlaybackPosition(
                    isScreenInteractive = true,
                    route = AppRoute.Chapters("ep-guard-0"),
                    hasActiveChapters = false,
                ),
            )
            assertTrue(
                com.epod.podcasts.shouldPollPlaybackPosition(
                    isScreenInteractive = true,
                    route = AppRoute.Chapters("ep-guard-0"),
                    hasActiveChapters = true,
                ),
            )
            assertFalse(
                com.epod.podcasts.shouldPollPlaybackPosition(
                    isScreenInteractive = true,
                    route = AppRoute.Queue,
                    hasActiveChapters = true,
                ),
            )
        }

    @Test
    fun settingsVerticalRhythm_fits480x800SingleScreen() {
        val tallPhone = computeSettingsVerticalRhythm(
            availableHeightDp = 820f,
            estimatedContentHeightDp = PODCASTS_SETTINGS_UNRESTRICTED_HEIGHT_DP,
            gapCount = PODCASTS_SETTINGS_GAP_COUNT,
        )
        assertEquals(SETTINGS_MAX_SECTION_SPACING_DP, tallPhone.sectionSpacingDp, 0.001f)
        assertEquals(12f, tallPhone.verticalPaddingDp, 0.001f)

        val kompaktUnrestrictedGestureNav = computeSettingsVerticalRhythm(
            availableHeightDp = 461f,
            estimatedContentHeightDp = PODCASTS_SETTINGS_UNRESTRICTED_HEIGHT_DP,
            gapCount = PODCASTS_SETTINGS_GAP_COUNT,
        )
        assertEquals(12f, kompaktUnrestrictedGestureNav.verticalPaddingDp, 0.001f)
        val unrestrictedGestureTotalDp = kompaktUnrestrictedGestureNav.verticalPaddingDp * 2f +
            kompaktUnrestrictedGestureNav.sectionSpacingDp * PODCASTS_SETTINGS_GAP_COUNT.toFloat() +
            PODCASTS_SETTINGS_UNRESTRICTED_HEIGHT_DP
        assertTrue(
            "Expected unrestricted gesture nav total ($unrestrictedGestureTotalDp) <= 461f",
            unrestrictedGestureTotalDp <= 461.01f,
        )

        val kompaktUnrestrictedNav = computeSettingsVerticalRhythm(
            availableHeightDp = 413f,
            estimatedContentHeightDp = PODCASTS_SETTINGS_UNRESTRICTED_HEIGHT_DP,
            gapCount = PODCASTS_SETTINGS_GAP_COUNT,
        )
        assertEquals(8f, kompaktUnrestrictedNav.verticalPaddingDp, 0.001f)
        val unrestrictedNavTotalDp = kompaktUnrestrictedNav.verticalPaddingDp * 2f +
            kompaktUnrestrictedNav.sectionSpacingDp * PODCASTS_SETTINGS_GAP_COUNT.toFloat() +
            PODCASTS_SETTINGS_UNRESTRICTED_HEIGHT_DP
        assertTrue(
            "Expected unrestricted 3-button nav total ($unrestrictedNavTotalDp) <= 413f",
            unrestrictedNavTotalDp <= 413.01f,
        )

        val kompaktRestrictedNav = computeSettingsVerticalRhythm(
            availableHeightDp = 413f,
            estimatedContentHeightDp = PODCASTS_SETTINGS_RESTRICTED_HEIGHT_DP,
            gapCount = PODCASTS_SETTINGS_GAP_COUNT,
        )
        assertEquals(8f, kompaktRestrictedNav.verticalPaddingDp, 0.001f)
        val restrictedNavTotalDp = kompaktRestrictedNav.verticalPaddingDp * 2f +
            kompaktRestrictedNav.sectionSpacingDp * PODCASTS_SETTINGS_GAP_COUNT.toFloat() +
            PODCASTS_SETTINGS_RESTRICTED_HEIGHT_DP
        assertTrue(
            "Expected restricted 3-button nav total ($restrictedNavTotalDp) <= 413f",
            restrictedNavTotalDp <= 413.01f,
        )
    }

    @Test
    fun `custom font store warm, rescan failure, and clear update PodcastsUiState cleanly`() = runTest(testDispatcher) {
        val tempRoot = Files.createTempDirectory("podcasts_custom_font_test").toFile()
        try {
            val fontFile = File(tempRoot, "PodcastSans.ttf").apply {
                writeBytes(buildMinimalSfnt(family1 = "Podcast Custom Sans", subfamily2 = "Regular", usWeightClass = 400))
            }
            val sniffed = OpenTypeTableSniffer.sniff(fontFile)!!
            File(tempRoot, "manifest.tsv").writeText(
                "${sniffed.file.name}\t${sniffed.familyName}\t${sniffed.subfamilyName}\t${sniffed.category.storageKey}\t${sniffed.usWeightClass}\t${sniffed.isItalic}\t${sniffed.isVariableWght}\t\t\n",
            )
            val customPrefs = EphemeralMemorySharedPreferences().apply {
                edit()
                    .putString(CustomFontStore.KEY_FOLDER_URI, "content://tree/podcast_fonts")
                    .putString(CustomFontStore.KEY_FOLDER_NAME, "PodcastFonts")
                    .putLong(CustomFontStore.KEY_GENERATION, 2L)
                    .apply()
            }
            val store = CustomFontStore(
                context = ContextWrapper(null),
                ioDispatcher = testDispatcher,
                fontCacheDir = tempRoot,
                prefs = customPrefs,
            )
            val (vm, _, _) = createHarness(this, customFontStore = store)
            advanceUntilIdle()

            store.warmFromCache()
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.userFonts.size)
            val userFontId = vm.uiState.value.userFonts.single().id
            assertEquals("PodcastFonts", vm.uiState.value.customFontFolderName)
            assertEquals(2L, vm.uiState.value.customFontGeneration)

            vm.setUiFontSelection(EInkFontSelection(userFontId, EInkFontWeight.REGULAR))
            advanceUntilIdle()
            assertEquals(userFontId, vm.uiState.value.uiFontSelection.fontId)

            // Rescan on stub ContentResolver fails root query -> retains cached fonts & folder metadata
            vm.rescanCustomFontFolder()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isScanningCustomFonts)
            assertEquals(1, vm.uiState.value.userFonts.size)
            assertEquals("PodcastFonts", vm.uiState.value.customFontFolderName)

            // Clear empties userFonts, clears folder metadata, and bumps generation
            vm.clearCustomFontFolder()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.userFonts.isEmpty())
            assertNull(vm.uiState.value.customFontFolderName)
            assertEquals(3L, vm.uiState.value.customFontGeneration)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `shouldCommitAutofillOnRouteChange commits only on signed-in transition out of Login`() {
        assertTrue(
            shouldCommitAutofillOnRouteChange(
                previousRoute = AppRoute.Login,
                currentRoute = AppRoute.Queue,
                isLoggedIn = true,
            ),
        )
        assertTrue(
            shouldCommitAutofillOnRouteChange(
                previousRoute = AppRoute.Login,
                currentRoute = AppRoute.NowPlaying,
                isLoggedIn = true,
            ),
        )
        assertFalse(
            shouldCommitAutofillOnRouteChange(
                previousRoute = AppRoute.Login,
                currentRoute = AppRoute.Login,
                isLoggedIn = false,
            ),
        )
        assertFalse(
            shouldCommitAutofillOnRouteChange(
                previousRoute = AppRoute.Login,
                currentRoute = AppRoute.Login,
                isLoggedIn = true,
            ),
        )
        assertFalse(
            shouldCommitAutofillOnRouteChange(
                previousRoute = AppRoute.Settings(),
                currentRoute = AppRoute.Login,
                isLoggedIn = false,
            ),
        )
        assertFalse(
            shouldCommitAutofillOnRouteChange(
                previousRoute = AppRoute.Queue,
                currentRoute = AppRoute.NowPlaying,
                isLoggedIn = true,
            ),
        )
    }

    @Test
    fun `home tab lifecycle, feed and queue action mutations, actionToastEvents, and feed+queue 15s emission guard`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0)
            val ep1 = sampleEpisode("ep-1", 1)
            val feed0 = makeFeedEpisode(uuid = "ep-0", podcastUuid = "pod-1", durationSec = 2400L)
            val feedNew = makeFeedEpisode(uuid = "feed-new", podcastUuid = "pod-2", durationSec = 1500L)

            val localStore = InMemoryPodcastLocalStore().apply {
                replaceFeed(listOf(feedNew, feed0))
            }
            val (vm, api, player) = createHarness(
                scope = this,
                initialQueue = listOf(ep0, ep1),
                localStore = localStore,
            )
            api.newReleases = listOf(
                NewReleaseEpisodeDto(uuid = "feed-new", podcastUuid = "pod-2", podcastTitle = "Pod Two", title = "Feed New"),
                NewReleaseEpisodeDto(uuid = "ep-0", podcastUuid = "pod-1", podcastTitle = "Pod One", title = "Ep 0"),
            )
            advanceUntilIdle()

            // 1. Default tab is UP_NEXT; switching to FEED persists across NowPlaying/Settings round-trips
            assertEquals(PodcastsHomeTab.UP_NEXT, vm.uiState.value.selectedHomeTab)
            vm.selectHomeTab(PodcastsHomeTab.FEED)
            advanceUntilIdle()
            assertEquals(PodcastsHomeTab.FEED, vm.uiState.value.selectedHomeTab)
            assertEquals(1, api.newReleasesCallCount)

            vm.openNowPlaying()
            advanceUntilIdle()
            assertEquals(PodcastsHomeTab.FEED, vm.uiState.value.selectedHomeTab)
            vm.openSettings()
            advanceUntilIdle()
            assertEquals(PodcastsHomeTab.FEED, vm.uiState.value.selectedHomeTab)
            vm.navigateBack()
            vm.navigateBack()
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)
            assertEquals(PodcastsHomeTab.FEED, vm.uiState.value.selectedHomeTab)

            // 2. Recomposition guard: 15s checkpoint on active ep-0 present in BOTH queue and feed emits 0 extra uiState updates
            var emissions = 0
            val countJob = backgroundScope.launch {
                vm.uiState.collect { emissions++ }
            }
            testScheduler.runCurrent()
            val baseline = emissions
            localStore.recordPlaybackProgressTransaction("ep-0", positionMs = 45_000L, durationMs = 2_400_000L, modifiedAtMs = 5000L)
            advanceUntilIdle()
            assertEquals("15s checkpoint on active ep in queue + feed must emit 0 extra uiState updates", baseline, emissions)
            countJob.cancel()

            // 3. Action mutations + actionToastEvents (emits only when queue mutates)
            val toasts = mutableListOf<String>()
            val toastJob = backgroundScope.launch {
                vm.actionToastEvents.collect { toasts += it }
            }
            testScheduler.runCurrent()

            vm.onPlayUpNextNext(ep1) // already index 1 -> no-op, no toast
            advanceUntilIdle()
            assertTrue(toasts.isEmpty())

            vm.onPlayFeedNext(feedNew)
            advanceUntilIdle()
            assertEquals(listOf("ep-0", "feed-new", "ep-1"), vm.uiState.value.queue.map { it.uuid })
            assertEquals(listOf("Added to Play Next"), toasts)

            vm.onPlayUpNextLast(ep1) // already last -> no-op
            advanceUntilIdle()
            assertEquals(1, toasts.size)

            vm.onPlayFeedLast(feedNew)
            advanceUntilIdle()
            assertEquals(listOf("ep-0", "ep-1", "feed-new"), vm.uiState.value.queue.map { it.uuid })
            assertEquals(listOf("Added to Play Next", "Added to Play Last"), toasts)

            vm.onPlayUpNextNext(feedNew.let {
                vm.uiState.value.queue.first { q -> q.uuid == "feed-new" }
            })
            advanceUntilIdle()
            assertEquals(listOf("ep-0", "feed-new", "ep-1"), vm.uiState.value.queue.map { it.uuid })
            assertEquals("Moved to Play Next", toasts.last())

            vm.onRemoveFromUpNext(vm.uiState.value.queue.first { it.uuid == "feed-new" })
            advanceUntilIdle()
            assertEquals(listOf("ep-0", "ep-1"), vm.uiState.value.queue.map { it.uuid })
            assertEquals("Removed from Up Next", toasts.last())

            // onPlayFeedEpisodeNow navigates to NowPlaying and starts playback
            vm.onPlayFeedEpisodeNow(feedNew)
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            assertEquals("feed-new", vm.uiState.value.queue.first().uuid)
            assertTrue(player.playbackStateFlow.value.isPlaying)
            toastJob.cancel()

            // 4. Sign out resets selectedHomeTab back to UP_NEXT
            vm.selectHomeTab(PodcastsHomeTab.FEED)
            advanceUntilIdle()
            assertEquals(PodcastsHomeTab.FEED, vm.uiState.value.selectedHomeTab)
            vm.signOut()
            advanceUntilIdle()
            assertEquals(PodcastsHomeTab.UP_NEXT, vm.uiState.value.selectedHomeTab)
        }

    @Test
    fun `onPlayFeedEpisodeNow resumes paused head without reset, and resets head when COMPLETED`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0).copy(
                playedUpToMs = 120_000L,
                playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
            )
            val feedEp0 = makeFeedEpisode(
                uuid = "ep-0",
                podcastUuid = ep0.podcastUuid,
                durationSec = ep0.durationSec,
                playedUpToMs = 120_000L,
                playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
            )
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(ep0))
                replaceFeed(listOf(feedEp0))
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "reader@example.com", "user-1"))
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore)
            val downloads = FakeEpisodeDownloadController(StorageStats(0, 0L))
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = downloads,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(
                syncCoordinator = syncCoordinator,
                appPreferences = prefs,
                initialState = PlaybackState(
                    episodeUuid = ep0.uuid,
                    podcastUuid = ep0.podcastUuid,
                    podcastTitle = ep0.podcastTitle,
                    episodeTitle = ep0.title,
                    isPlaying = false,
                    durationMs = ep0.durationSec * 1000L,
                ),
            )
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = downloads,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            // Case 1: Episode at index 0 and paused -> resumes via playCandidateNow without resetting position
            player.playFeedEpisodeCallCount = 0
            vm.onPlayFeedEpisodeNow(feedEp0)
            advanceUntilIdle()

            assertEquals(1, player.playFeedEpisodeCallCount)
            assertTrue(player.playbackStateFlow.value.isPlaying)
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            assertEquals(120_000L, localStore.getQueue().first().playedUpToMs)

            // Case 2: Episode at index 0 with COMPLETED status -> resets progress to 0L
            val completedEp0 = ep0.copy(
                playedUpToMs = 2_400_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            val completedFeedEp0 = feedEp0.copy(
                playedUpToMs = 2_400_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            )
            localStore.replaceQueue(listOf(completedEp0))
            localStore.replaceFeed(listOf(completedFeedEp0))
            testScheduler.runCurrent()
            advanceUntilIdle()
            vm.collapsePlayerSheet()
            player.pause()
            player.playFeedEpisodeCallCount = 0

            vm.onPlayFeedEpisodeNow(completedFeedEp0)
            advanceUntilIdle()

            assertEquals(1, player.playFeedEpisodeCallCount)
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, localStore.getQueue().first().playingStatus)
            assertEquals(0L, localStore.getQueue().first().playedUpToMs)
        }

    @Test
    fun `missing artwork retries on reconnect, foreground, sync, NowPlaying, and ignores mismatched queueHead`() =
        runTest(testDispatcher) {
            val ep = sampleEpisode("ep-art-retry-full", 0, podcastUuid = "pod-talk-show")
                .copy(artworkUrl = "https://static.pocketcasts.com/discover/images/webp/480/pod-talk-show.webp")
            val network = FakeNetworkMonitor(NetworkState(isConnected = false, isUnmeteredWifi = false))
            val bmp = allocateTestBitmap()
            var returnArt = false
            var loadCount = 0
            val localStore = InMemoryPodcastLocalStore()
            val (vm, api, _) = createHarness(
                scope = this,
                initialQueue = listOf(ep),
                localStore = localStore,
                networkMonitor = network,
                artworkLoader = { _, _ ->
                    loadCount++
                    if (returnArt) bmp else null
                },
            )
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            advanceUntilIdle()
            assertEquals(1, loadCount)
            assertNull(vm.artworkBitmapFlow.value)

            // 1. Reconnect triggers retry -> still fails while returnArt=false
            network.setState(isConnected = true)
            advanceUntilIdle()
            assertTrue(loadCount >= 2)
            assertNull(vm.artworkBitmapFlow.value)

            // 2. openNowPlaying retries when still missing
            val countBeforeOpen = loadCount
            vm.openNowPlaying()
            advanceUntilIdle()
            assertEquals(countBeforeOpen + 1, loadCount)

            // 3. onForegroundStart retries when still missing
            val countBeforeFg = loadCount
            vm.onForegroundStart()
            advanceUntilIdle()
            assertTrue(loadCount > countBeforeFg)

            // 4. syncNow retries and succeeds once returnArt=true
            returnArt = true
            val countBeforeSync = loadCount
            vm.syncNow()
            advanceUntilIdle()
            assertEquals(countBeforeSync + 1, loadCount)
            assertTrue(vm.artworkBitmapFlow.value === bmp)

            // 5. Once loaded, reconnect / foreground / sync / openNowPlaying do NOT re-fetch
            val loadedCount = loadCount
            network.setState(isConnected = false)
            network.setState(isConnected = true)
            vm.onForegroundStart()
            vm.syncNow()
            vm.openNowPlaying()
            advanceUntilIdle()
            assertEquals(loadedCount, loadCount)

            // 6. Mismatched queueHead must not leak its artworkUrl onto playbackState's podcastUuid
            val recordedFallbacks = mutableListOf<String?>()
            val mismatchedStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(
                    listOf(
                        sampleEpisode("ep-other", 0, podcastUuid = "pod-other")
                            .copy(artworkUrl = "https://wrong.example.com/other.jpg"),
                    ),
                )
            }
            val authStore2 = InMemoryAuthStore(AuthSession("acc", "ref", "reader@example.com", "user-1"))
            val prefs2 = InMemoryAppPreferences()
            val api2 = FakePocketCastsApi(authStore2)
            val dl2 = FakeEpisodeDownloadController()
            val sc2 = SyncCoordinator(
                api = api2,
                authStore = authStore2,
                localStore = mismatchedStore,
                appPreferences = prefs2,
                downloadController = dl2,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player2 = FakePlayerController(
                syncCoordinator = sc2,
                appPreferences = prefs2,
                initialState = PlaybackState(
                    episodeUuid = "ep-active",
                    podcastUuid = "pod-active",
                    isPlaying = false,
                ),
            )
            PodcastsViewModel(
                authStore = authStore2,
                appPreferences = prefs2,
                syncCoordinator = sc2,
                downloadController = dl2,
                chapterExtractor = ChapterExtractor(api = api2, localStore = mismatchedStore, ioDispatcher = testDispatcher),
                playerController = player2,
                artworkLoader = { _, fallbackUrl ->
                    recordedFallbacks.add(fallbackUrl)
                    null
                },
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()
            assertEquals(listOf<String?>(null), recordedFallbacks)
        }

    @Test
    fun `missing artwork retries independently when syncCoordinator syncStatusFlow emits Synced`() =
        runTest(testDispatcher) {
            val ep = sampleEpisode("ep-art-synced", 0, podcastUuid = "pod-synced-retry")
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val bmp = allocateTestBitmap()
            var returnArt = false
            var loadCount = 0
            val localStore = InMemoryPodcastLocalStore().apply { replaceQueue(listOf(ep)) }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "reader@example.com", "user-1"))
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
            }
            val dl = FakeEpisodeDownloadController(StorageStats(0, 0L))
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(
                syncCoordinator = syncCoordinator,
                appPreferences = prefs,
                initialState = PlaybackState(
                    episodeUuid = ep.uuid,
                    podcastUuid = ep.podcastUuid,
                    podcastTitle = ep.podcastTitle,
                    episodeTitle = ep.title,
                    isPlaying = false,
                ),
            )
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                artworkLoader = { _, _ ->
                    loadCount++
                    if (returnArt) bmp else null
                },
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
                networkMonitor = network,
            )
            advanceUntilIdle()
            assertEquals(1, loadCount)
            assertNull(vm.artworkBitmapFlow.value)

            // Sync completes via SyncCoordinator directly (without vm.syncNow / vm.onForegroundStart)
            returnArt = true
            syncCoordinator.syncNow(silent = true, forceFeed = true).getOrThrow()
            advanceUntilIdle()
            assertEquals(2, loadCount)
            assertTrue(vm.artworkBitmapFlow.value === bmp)
        }

    @Test
    fun `onForegroundStart forces episode reconcile on 304 within FULL_RECONCILE_TTL_MS while onBackgroundPollSync respects TTL`() =
        runTest(testDispatcher) {
            var nowMs = 1_000_000L
            val ep0 = sampleEpisode("ep-fg-0", 0, podcastUuid = "pod-fg").copy(
                durationSec = 1800L,
                playedUpToMs = 30_000L,
            )
            val localStore = InMemoryPodcastLocalStore().apply { replaceQueue(listOf(ep0)) }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "reader@example.com", "user-1"))
            val prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "user-1")
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                userEpisodesByPodcast["pod-fg"] = listOf(
                    com.epod.podcasts.api.UserPodcastEpisodeDto(
                        uuid = "ep-fg-0",
                        duration = 1800.0,
                        playedUpTo = 30.0,
                        playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                    ),
                )
            }
            val dl = FakeEpisodeDownloadController(StorageStats(0, 0L))
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
                clockMs = { nowMs },
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            // Initial sync establishes lastFullReconcileEpochMs
            syncCoordinator.syncNow(silent = true).getOrThrow()
            advanceUntilIdle()
            val fetchesAfterInitial = api.userEpisodesCalls.size
            assertEquals(1, fetchesAfterInitial)

            // Within FULL_RECONCILE_TTL_MS (60s later): onBackgroundPollSync skips episode reconcile on 304
            nowMs += 60_000L
            api.userEpisodesByPodcast["pod-fg"] = listOf(
                com.epod.podcasts.api.UserPodcastEpisodeDto(
                    uuid = "ep-fg-0",
                    duration = 1800.0,
                    playedUpTo = 300.0,
                    playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                ),
            )
            vm.onBackgroundPollSync()
            advanceUntilIdle()
            assertEquals(fetchesAfterInitial, api.userEpisodesCalls.size)
            assertEquals(30_000L, localStore.getEpisode("ep-fg-0")?.playedUpToMs)

            // Still within FULL_RECONCILE_TTL_MS: onForegroundStart FORCES episode reconcile on 304!
            vm.onForegroundStart()
            advanceUntilIdle()
            assertEquals(fetchesAfterInitial + 1, api.userEpisodesCalls.size)
            assertEquals(300_000L, localStore.getEpisode("ep-fg-0")?.playedUpToMs)
        }

    @Test
    fun `Podcasts tab sorting ignores leading The for A-Z and ranks RECENTLY_UPDATED across feed queue and cached detail`() =
        runTest(testDispatcher) {
            val pods = listOf(
                SubscribedPodcastEntity(uuid = "pod-z", title = "Zeta Show"),
                SubscribedPodcastEntity(uuid = "pod-the-d", title = "The Daily Brief"),
                SubscribedPodcastEntity(uuid = "pod-a", title = "Alpha Cast"),
                SubscribedPodcastEntity(uuid = "pod-c", title = "Cinema Notes"),
            )
            val feed = listOf(
                makeFeedEpisode(
                    uuid = "f-a",
                    podcastUuid = "pod-a",
                    publishedIso = "2026-12-01T10:00:00Z",
                    publishedEpochMs = 1_796_119_200_000L,
                ),
            )
            val queue = listOf(
                sampleEpisode("q-c", 0, podcastUuid = "pod-c").copy(
                    publishedIso = "2026-12-03T10:00:00Z",
                ),
            )
            val detailMap = mapOf("pod-z" to 1_796_378_400_000L) // 2026-12-04T10:00:00Z

            val azSorted = sortSubscribedPodcasts(
                podcasts = pods,
                sortOrder = PodcastsSortOrder.ALPHABETICAL,
                feedEpisodes = feed,
                queue = queue,
                cachedDetailLatestEpochByPodcast = detailMap,
            )
            assertEquals(
                listOf("pod-a", "pod-c", "pod-the-d", "pod-z"),
                azSorted.map { it.uuid },
            )

            val recentSorted = sortSubscribedPodcasts(
                podcasts = pods,
                sortOrder = PodcastsSortOrder.RECENTLY_UPDATED,
                feedEpisodes = feed,
                queue = queue,
                cachedDetailLatestEpochByPodcast = detailMap,
            )
            // pod-z (detail Dec 4) -> pod-c (queue Dec 3) -> pod-a (feed Dec 1) -> pod-the-d (fallback A-Z)
            assertEquals(
                listOf("pod-z", "pod-c", "pod-a", "pod-the-d"),
                recentSorted.map { it.uuid },
            )
        }

    @Test
    fun `browseStack multi-level navigation, collapsePlayerSheet preservation, and Settings return route`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0, podcastUuid = "pod-0")
            val ep1 = sampleEpisode("ep-1", 1, podcastUuid = "pod-1")
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(ep0, ep1))
                replaceSubscribedPodcasts(
                    listOf(
                        SubscribedPodcastEntity(uuid = "pod-1", title = "Show One", author = "Host"),
                    ),
                )
            }
            val (vm, api, _) = createHarness(this, localStore = localStore)
            api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "Show One",
                author = "Host",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-1",
                        title = "Episode 1",
                        url = "https://cdn.example.com/ep-1.mp3",
                        published = "2026-12-04T10:00:00Z",
                    ),
                ),
            )
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

            vm.collapsePlayerSheet()
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)

            vm.selectHomeTab(PodcastsHomeTab.PODCASTS)
            advanceUntilIdle()
            assertEquals(PodcastsHomeTab.PODCASTS, vm.uiState.value.selectedHomeTab)

            vm.openPodcastDetail("pod-1")
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-1"), vm.uiState.value.route)
            assertEquals(listOf(AppRoute.Queue, AppRoute.PodcastDetail("pod-1")), vm.uiState.value.browseStack)

            vm.openEpisodeDetail(ep1)
            advanceUntilIdle()
            assertEquals(AppRoute.EpisodeDetail("ep-1", "pod-1"), vm.uiState.value.route)
            assertEquals(3, vm.uiState.value.browseStack.size)

            // Tapping podcast title when PodcastDetail(pod-1) is directly below pops EpisodeDetail
            vm.openPodcastDetail("pod-1")
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-1"), vm.uiState.value.route)
            assertEquals(2, vm.uiState.value.browseStack.size)

            // Push EpisodeDetail again, open Settings, navigateBack returns to EpisodeDetail
            vm.openEpisodeDetail(ep1)
            advanceUntilIdle()
            vm.openSettings()
            advanceUntilIdle()
            assertEquals(AppRoute.Settings(returnTo = AppRoute.EpisodeDetail("ep-1", "pod-1")), vm.uiState.value.route)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.EpisodeDetail("ep-1", "pod-1"), vm.uiState.value.route)

            // Play from EpisodeDetail opens NowPlaying overlay; collapsePlayerSheet returns to EpisodeDetail
            vm.onPlayCandidateNow(ep1.toQueueCandidate())
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            vm.collapsePlayerSheet()
            advanceUntilIdle()
            assertEquals(AppRoute.EpisodeDetail("ep-1", "pod-1"), vm.uiState.value.route)

            // Back pops EpisodeDetail -> PodcastDetail -> Queue
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-1"), vm.uiState.value.route)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)
            assertFalse(vm.navigateBack())
        }

    @Test
    fun `EpisodeDetail loads non-clobbering show notes and resolves active index-0 progress from playbackState`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0, podcastUuid = "pod-0").copy(
                durationSec = 1800L,
                playedUpToMs = 420_000L,
                playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
            )
            val otherEp = makeFeedEpisode(
                uuid = "ep-other",
                podcastUuid = "pod-other",
                podcastTitle = "Other Show",
                title = "Other Episode",
                durationSec = 1200L,
            )
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(ep0))
                replaceFeed(listOf(otherEp))
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "reader@example.com", "user-1"))
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore).apply {
                onFetchPodcastShowNotes = { podUuid ->
                    when (podUuid) {
                        "pod-0" -> ShowNotesResponse(
                            podcast = ShowNotesPodcastDto(
                                episodes = listOf(
                                    ShowNotesEpisodeDto(
                                        uuid = "ep-0",
                                        showNotes = "<p>Active head notes</p>",
                                        chapters = listOf(PodcastIndexChapterDto(startTime = 0.0, title = "Head Intro")),
                                    ),
                                ),
                            ),
                        )
                        "pod-other" -> ShowNotesResponse(
                            podcast = ShowNotesPodcastDto(
                                episodes = listOf(
                                    ShowNotesEpisodeDto(
                                        uuid = "ep-other",
                                        showNotes = "<p>Other episode notes at 01:30</p>",
                                        chapters = listOf(PodcastIndexChapterDto(startTime = 90.0, title = "Other Ch")),
                                    ),
                                ),
                            ),
                        )
                        else -> null
                    }
                }
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(
                syncCoordinator = syncCoordinator,
                appPreferences = prefs,
                initialState = PlaybackState(
                    episodeUuid = "ep-0",
                    podcastUuid = "pod-0",
                    podcastTitle = ep0.podcastTitle,
                    episodeTitle = ep0.title,
                    isPlaying = true,
                    positionMs = 420_000L,
                    durationMs = 1_800_000L,
                ),
            )
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            // Verify Now Playing notesState loaded ep-0 and uiState.queue[0] has normalized playedUpToMs == 0L
            assertEquals("ep-0", vm.uiState.value.notesState.episodeUuid)
            assertEquals("Active head notes", vm.uiState.value.notesState.showNotes.plainText)
            assertEquals(0L, vm.uiState.value.queue.first().playedUpToMs)

            // Open EpisodeDetail for ep-other -> notesState stays on ep-0 untouched!
            vm.openEpisodeDetail(otherEp)
            advanceUntilIdle()
            assertEquals("ep-0", vm.uiState.value.notesState.episodeUuid)
            assertEquals("Active head notes", vm.uiState.value.notesState.showNotes.plainText)
            assertEquals("ep-other", vm.uiState.value.episodeDetailState.episodeUuid)
            assertTrue(vm.uiState.value.episodeDetailState.showNotes.plainText.contains("Other episode notes"))
            assertEquals(listOf("Other Ch"), vm.uiState.value.episodeDetailState.chapters.map { it.title })

            // Open EpisodeDetail for active ep-0 -> resolves real playbackState progress (420s), NOT normalized 0L
            vm.openEpisodeDetail(ep0)
            advanceUntilIdle()
            assertEquals("ep-0", vm.uiState.value.episodeDetailState.episodeUuid)
            assertTrue(vm.uiState.value.episodeDetailState.isActiveEpisode)
            assertTrue(vm.uiState.value.episodeDetailState.isPlaying)
            assertEquals(420_000L, vm.uiState.value.episodeDetailState.playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, vm.uiState.value.episodeDetailState.playingStatus)

            // Tapping Pause pauses in place without leaving EpisodeDetail
            vm.pauseActivePlayback()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.episodeDetailState.isPlaying)
            assertEquals(AppRoute.EpisodeDetail("ep-0", "pod-0"), vm.uiState.value.route)
        }

    @Test
    fun `onMoveUpNextEpisodeBy and onReorderUpNext mutate queue cleanly`() = runTest(testDispatcher) {
        val ep0 = sampleEpisode("ep-0", 0)
        val ep1 = sampleEpisode("ep-1", 1)
        val ep2 = sampleEpisode("ep-2", 2)
        val ep3 = sampleEpisode("ep-3", 3)
        val (vm, _, _) = createHarness(this, initialQueue = listOf(ep0, ep1, ep2, ep3))
        advanceUntilIdle()

        vm.onMoveUpNextEpisodeBy(ep1, 1)
        advanceUntilIdle()
        assertEquals(listOf("ep-0", "ep-2", "ep-1", "ep-3"), vm.uiState.value.queue.map { it.uuid })

        vm.onReorderUpNext(listOf("ep-3", "ep-1", "ep-2"), expectedHeadUuid = "ep-0")
        advanceUntilIdle()
        assertEquals(listOf("ep-0", "ep-3", "ep-1", "ep-2"), vm.uiState.value.queue.map { it.uuid })
    }

    @Test
    fun `catalog-only EpisodeDetail markPlayed and markUnplayed update immediately and persist past 2m grace`() =
        runTest(testDispatcher) {
            var nowMs = 2_000_000L
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val localStore = InMemoryPodcastLocalStore()
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                podcastMetadataByUuid["pod-cat"] = PodcastCacheInfoDto(
                    uuid = "pod-cat",
                    title = "Catalog Show",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(
                            uuid = "ep-cat-1",
                            title = "Catalog Only Episode",
                            url = "https://cdn.example.com/cat1.mp3",
                            published = "2026-12-04T10:00:00Z",
                            duration = 1500.0,
                        ),
                    ),
                )
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
                clockMs = { nowMs },
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            vm.openPodcastDetail("pod-cat")
            advanceUntilIdle()
            val ep = vm.uiState.value.podcastDetailState.detail!!.episodes.single()
            vm.openEpisodeDetail(ep)
            advanceUntilIdle()
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, vm.uiState.value.episodeDetailState.playingStatus)

            // Mark played -> immediate UI update on both EpisodeDetail and PodcastDetail
            vm.onMarkCandidatePlayed(vm.uiState.value.episodeDetailState.toQueueCandidate())
            advanceUntilIdle()
            assertEquals(EpisodePlayingStatus.COMPLETED.code, vm.uiState.value.episodeDetailState.playingStatus)
            assertEquals(
                EpisodePlayingStatus.COMPLETED.code,
                vm.uiState.value.podcastDetailState.detail!!.episodes.single().playingStatus,
            )

            // Flush outbox + advance past 2m grace -> remains COMPLETED
            syncCoordinator.flushProgressOutbox()
            advanceUntilIdle()
            nowMs += 3 * 60_000L
            assertEquals(
                EpisodePlayingStatus.COMPLETED.code,
                syncCoordinator.reapplyCachedPodcastDetailOverlays("pod-cat")!!.episodes.single().playingStatus,
            )

            // Mark unplayed -> immediate UI update and persists past 2m grace
            vm.onMarkCandidateUnplayed(vm.uiState.value.episodeDetailState.toQueueCandidate())
            advanceUntilIdle()
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, vm.uiState.value.episodeDetailState.playingStatus)
            assertEquals(
                EpisodePlayingStatus.NOT_PLAYED.code,
                vm.uiState.value.podcastDetailState.detail!!.episodes.single().playingStatus,
            )
            syncCoordinator.flushProgressOutbox()
            advanceUntilIdle()
            nowMs += 3 * 60_000L
            assertEquals(
                EpisodePlayingStatus.NOT_PLAYED.code,
                syncCoordinator.reapplyCachedPodcastDetailOverlays("pod-cat")!!.episodes.single().playingStatus,
            )
        }

    @Test
    fun `popping PodcastDetail clears stale detail state and Feed EpisodeDetail reflects markPlayed`() =
        runTest(testDispatcher) {
            val feedEp = makeFeedEpisode(
                uuid = "ep-shared",
                podcastUuid = "pod-shared",
                podcastTitle = "Shared Show",
                title = "Shared Episode",
                durationSec = 1200L,
                playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
            )
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceFeed(listOf(feedEp))
            }
            val (vm, api, _) = createHarness(this, localStore = localStore)
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.podcastMetadataByUuid["pod-shared"] = PodcastCacheInfoDto(
                uuid = "pod-shared",
                title = "Shared Show",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-shared",
                        title = "Shared Episode",
                        url = "https://cdn.example.com/shared.mp3",
                        published = "2026-12-04T10:00:00Z",
                        duration = 1200.0,
                    ),
                ),
            )
            advanceUntilIdle()

            // Open PodcastDetail -> navigate back -> podcastDetailState cleared (#13)
            vm.openPodcastDetail("pod-shared")
            advanceUntilIdle()
            assertEquals("pod-shared", vm.uiState.value.podcastDetailState.detail?.podcastUuid)

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertNull(vm.uiState.value.podcastDetailState.detail)
            assertNull(vm.uiState.value.podcastDetailState.podcastUuid)

            // Open same episode from Feed and mark played -> EpisodeDetail immediately shows COMPLETED (#4)
            vm.openEpisodeDetail(feedEp)
            advanceUntilIdle()
            vm.onMarkCandidatePlayed(vm.uiState.value.episodeDetailState.toQueueCandidate())
            advanceUntilIdle()
            assertEquals(EpisodePlayingStatus.COMPLETED.code, vm.uiState.value.episodeDetailState.playingStatus)

            // Pop EpisodeDetail -> episodeDetailState cleared (#13)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertNull(vm.uiState.value.episodeDetailState.episodeUuid)
        }

    @Test
    fun `PodcastDetail overlay observer does not refetch network on 15s progress ticks after trimMemory`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0, podcastUuid = "pod-0")
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(ep0))
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore).apply {
                podcastMetadataByUuid["pod-0"] = PodcastCacheInfoDto(
                    uuid = "pod-0",
                    title = "Show 0",
                    episodes = listOf(
                        PodcastCacheEpisodeDto("ep-0", title = "Ep 0", published = "2026-12-04T10:00:00Z", duration = 2400.0),
                    ),
                )
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            vm.openPodcastDetail("pod-0")
            advanceUntilIdle()
            val metadataCallsBefore = api.metadataCalls.size
            val userCallsBefore = api.userEpisodesCalls.size

            // Trim podcastDetailLru, then emit 15s checkpoint on queueFlow -> 0 network calls!
            syncCoordinator.trimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            syncCoordinator.recordPlaybackProgress("ep-0", positionMs = 15_000L, durationMs = 2_400_000L)
            advanceUntilIdle()
            syncCoordinator.recordPlaybackProgress("ep-0", positionMs = 30_000L, durationMs = 2_400_000L)
            advanceUntilIdle()

            assertEquals("Overlay observer must never hit metadata API on LRU miss", metadataCallsBefore, api.metadataCalls.size)
            assertEquals("Overlay observer must never hit user episodes API on LRU miss", userCallsBefore, api.userEpisodesCalls.size)
        }

    @Test
    fun `direct User A to User B account switch resets browseStack, detail state, notes, and artwork`() =
        runTest(testDispatcher) {
            val authStore = InMemoryAuthStore(AuthSession("acc-a", "ref-a", "a@epod.dev", "user-a"))
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(sampleEpisode("ep-a", 0, podcastUuid = "pod-a")))
            }
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore).apply {
                podcastMetadataByUuid["pod-a"] = PodcastCacheInfoDto(
                    uuid = "pod-a",
                    title = "User A Show",
                    episodes = listOf(PodcastCacheEpisodeDto("ep-a", title = "Ep A", published = "2026-12-04T10:00:00Z")),
                )
            }
            val artBmp = allocateTestBitmap()
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                artworkLoader = { podUuid, _ -> if (podUuid == "pod-a") artBmp else null },
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            advanceUntilIdle()

            vm.openPodcastDetail("pod-a")
            advanceUntilIdle()
            vm.openEpisodeDetail(localStore.getQueue().single())
            advanceUntilIdle()
            assertEquals(3, vm.uiState.value.browseStack.size)
            assertEquals("pod-a", vm.uiState.value.podcastDetailState.podcastUuid)
            assertEquals("ep-a", vm.uiState.value.episodeDetailState.episodeUuid)

            // Switch authStore directly to User B (isLoggedIn stays true!)
            authStore.saveSession(AuthSession("acc-b", "ref-b", "b@epod.dev", "user-b"))
            advanceUntilIdle()

            assertEquals(listOf(AppRoute.Queue), vm.uiState.value.browseStack)
            assertNull(vm.uiState.value.podcastDetailState.detail)
            assertNull(vm.uiState.value.episodeDetailState.episodeUuid)
            assertNull(vm.uiState.value.notesState.episodeUuid)
            assertNull(vm.artworkBitmapFlow.value)
        }

    @Test
    fun `ALPHABETICAL podcasts library mode ignores queueFlow progress updates without re-emitting`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0, podcastUuid = "pod-a")
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(ep0))
                replaceSubscribedPodcasts(
                    listOf(
                        SubscribedPodcastEntity("pod-b", "Beta Show", "B"),
                        SubscribedPodcastEntity("pod-a", "Alpha Show", "A"),
                    ),
                )
            }
            val prefs = InMemoryAppPreferences()
            prefs.setPodcastsSortOrder(PodcastsSortOrder.ALPHABETICAL)
            val (vm, _, _) = createHarness(this, prefs = prefs, localStore = localStore)
            advanceUntilIdle()

            val initialList = vm.uiState.value.subscribedPodcasts
            assertEquals(listOf("pod-a", "pod-b"), initialList.map { it.uuid })

            val emissions = mutableListOf<List<SubscribedPodcastEntity>>()
            val collectJob = launch(testDispatcher) {
                vm.uiState.collect { st ->
                    emissions += st.subscribedPodcasts
                }
            }
            advanceUntilIdle()
            val countBefore = emissions.size

            // Emit multiple 15s progress checkpoints on queueFlow
            localStore.recordPlaybackProgressTransaction("ep-0", 15_000L, 2_400_000L, 1_000L)
            advanceUntilIdle()
            localStore.recordPlaybackProgressTransaction("ep-0", 30_000L, 2_400_000L, 2_000L)
            advanceUntilIdle()

            assertEquals("ALPHABETICAL mode must not re-emit uiState on queueFlow progress updates", countBefore, emissions.size)
            assertTrue(
                "subscribedPodcasts list reference should remain identical",
                vm.uiState.value.subscribedPodcasts === initialList,
            )
            collectJob.cancel()
        }

    @Test
    fun `openPodcastDetail sets pull-to-refresh errorMessage when offline subscribed show has 0 cached episodes`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(
                        SubscribedPodcastEntity("pod-offline", "Offline Show", "Host"),
                    ),
                )
            }
            val (vm, api, _) = createHarness(this, localStore = localStore)
            api.onFetchPodcastMetadata = { _, _ -> throw java.io.IOException("offline") }
            advanceUntilIdle()

            vm.openPodcastDetail("pod-offline")
            advanceUntilIdle()

            val detailState = vm.uiState.value.podcastDetailState
            assertFalse(detailState.isLoading)
            assertEquals("Offline Show", detailState.detail?.title)
            assertTrue(detailState.detail?.episodes?.isEmpty() == true)
            assertEquals("Unable to load podcast episodes.\nPull down to refresh.", detailState.errorMessage)
        }

    @Test
    fun `feed backfill merges into uiState, propagates loading and error, and opens EpisodeDetail cleanly`() =
        runTest(testDispatcher) {
            val roomFeedEp = makeFeedEpisode(
                uuid = "ep-room-1",
                podcastUuid = "pod-1",
                podcastTitle = "Show One",
                title = "Room Episode 1",
                publishedIso = "2026-12-04T12:00:00Z",
                publishedEpochMs = 1_796_385_600_000L,
                durationSec = 1800L,
            )
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-1", "Show One", "Host One")),
                )
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val prefs = InMemoryAppPreferences()
            val api = FakePocketCastsApi(authStore).apply {
                newReleases = listOf(
                    NewReleaseEpisodeDto(
                        uuid = "ep-room-1",
                        podcastUuid = "pod-1",
                        podcastTitle = "Show One",
                        title = "Room Episode 1",
                        published = "2026-12-04T12:00:00Z",
                        duration = 1800.0,
                    ),
                )
            }
            val gate = CompletableDeferred<Unit>()
            var shouldFailFetch = true
            api.onFetchPodcastMetadata = { podUuid, _ ->
                gate.await()
                if (shouldFailFetch) {
                    throw IOException("CDN unavailable")
                }
                if (podUuid == "pod-1") {
                    PodcastCacheInfoDto(
                        uuid = "pod-1",
                        title = "Show One",
                        episodes = listOf(
                            PodcastCacheEpisodeDto(
                                uuid = "ep-cdn-1",
                                title = "CDN Backfill Episode 1",
                                url = "https://cdn.example.com/cdn-1.mp3",
                                published = "2026-12-03T12:00:00Z",
                                duration = 2100.0,
                            ),
                            PodcastCacheEpisodeDto(
                                uuid = "ep-cdn-2",
                                title = "CDN Backfill Episode 2",
                                url = "https://cdn.example.com/cdn-2.mp3",
                                published = "2026-12-02T12:00:00Z",
                                duration = 1500.0,
                            ),
                        ),
                    )
                } else {
                    null
                }
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = FakeNetworkMonitor(),
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
                feedBackfillPageSize = 1,
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            )
            drainTasks()

            // Empty feed cannot load more even though backfill hasMore == true initially
            assertTrue(vm.uiState.value.feedEpisodes.isEmpty())
            assertFalse(vm.uiState.value.canLoadMoreFeed)
            assertFalse(vm.uiState.value.isFeedLoadingMore)
            assertNull(vm.uiState.value.feedBackfillError)

            // Populate Room feed -> canLoadMoreFeed becomes true
            localStore.replaceFeed(listOf(roomFeedEp))
            drainTasks()
            assertEquals(listOf("ep-room-1"), vm.uiState.value.feedEpisodes.map { it.uuid })
            assertTrue(vm.uiState.value.canLoadMoreFeed)

            // Trigger loadMoreFeedEpisodes while CDN gate is suspended -> isFeedLoadingMore == true
            vm.loadMoreFeedEpisodes()
            testScheduler.runCurrent()
            assertTrue(vm.uiState.value.isFeedLoadingMore)

            // Release gate with failure -> errorMessage propagates, isFeedLoadingMore resets
            gate.complete(Unit)
            drainTasks()
            assertFalse(vm.uiState.value.isFeedLoadingMore)
            assertNotNull(vm.uiState.value.feedBackfillError)
            assertEquals(listOf("ep-room-1"), vm.uiState.value.feedEpisodes.map { it.uuid })

            // Non-retry loadMore while errored is ignored; retry = true recovers and reveals page 1
            vm.loadMoreFeedEpisodes(retry = false)
            drainTasks()
            assertNotNull(vm.uiState.value.feedBackfillError)

            shouldFailFetch = false
            vm.loadMoreFeedEpisodes(retry = true)
            drainTasks()
            assertNull(vm.uiState.value.feedBackfillError)
            assertFalse(vm.uiState.value.isFeedLoadingMore)
            assertTrue(vm.uiState.value.canLoadMoreFeed)
            assertEquals(listOf("ep-room-1", "ep-cdn-1"), vm.uiState.value.feedEpisodes.map { it.uuid })

            // Tapping the CDN-backfilled episode opens EpisodeDetailUiState cleanly
            val backfilledEp = vm.uiState.value.feedEpisodes.first { it.uuid == "ep-cdn-1" }
            vm.onFeedEpisodeClicked(backfilledEp)
            drainTasks()
            val detail = vm.uiState.value.episodeDetailState
            assertEquals("ep-cdn-1", detail.episodeUuid)
            assertEquals("pod-1", detail.podcastUuid)
            assertEquals("CDN Backfill Episode 1", detail.episodeTitle)
            assertEquals("Show One", detail.podcastTitle)
            assertEquals(2100L, detail.durationSec)

            // Marking backfilled episode played updates EpisodeDetailUiState from merged feed/backfill state
            vm.onMarkCandidatePlayed(detail.toQueueCandidate())
            drainTasks()
            assertEquals(EpisodePlayingStatus.COMPLETED.code, vm.uiState.value.episodeDetailState.playingStatus)

            // Load final backfill page -> canLoadMoreFeed becomes false once pool is exhausted
            vm.loadMoreFeedEpisodes(retry = false)
            drainTasks()
            assertFalse(vm.uiState.value.canLoadMoreFeed)
            assertEquals(listOf("ep-room-1", "ep-cdn-1", "ep-cdn-2"), vm.uiState.value.feedEpisodes.map { it.uuid })
        }

    @Test
    fun `PodcastDetail to EpisodeDetail to Back offline or after metadata failure preserves full catalog with zero redundant network calls`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-full", "Full Catalog Show", "Host")),
                )
                // Only 3 local episodes exist in Room feed (the classic 3-episode fallback trap)
                replaceFeed(
                    listOf(
                        makeFeedEpisode("ep-10", podcastUuid = "pod-full", publishedIso = "2026-12-10T10:00:00Z"),
                        makeFeedEpisode("ep-9", podcastUuid = "pod-full", publishedIso = "2026-12-09T10:00:00Z"),
                        makeFeedEpisode("ep-8", podcastUuid = "pod-full", publishedIso = "2026-12-08T10:00:00Z"),
                    ),
                )
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val prefs = InMemoryAppPreferences()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            var failMetadata = false
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                onFetchPodcastMetadata = { podUuid, _ ->
                    if (failMetadata) {
                        throw IOException("CDN 503")
                    }
                    PodcastCacheInfoDto(
                        uuid = podUuid,
                        title = "Full Catalog Show",
                        author = "Host",
                        episodes = (1..12).map { idx ->
                            PodcastCacheEpisodeDto(
                                uuid = "ep-$idx",
                                title = "Episode $idx",
                                url = "https://cdn.example.com/ep-$idx.mp3",
                                published = "2026-12-${idx.toString().padStart(2, '0')}T10:00:00Z",
                                duration = 1800.0,
                            )
                        },
                    )
                }
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
                networkMonitor = network,
            )
            advanceUntilIdle()

            // Load full 12-episode catalog
            vm.openPodcastDetail("pod-full")
            advanceUntilIdle()
            assertEquals(12, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
            assertFalse(vm.uiState.value.podcastDetailState.detail!!.isFromOfflineFallback)
            val metaCallsAfterInitial = api.metadataCalls.size
            val userCallsAfterInitial = api.userEpisodesCalls.size

            // Open EpisodeDetail -> go offline + clear LRU + fail metadata -> navigateBack()
            val ep10 = vm.uiState.value.podcastDetailState.detail!!.episodes.first { it.uuid == "ep-10" }
            vm.openEpisodeDetail(ep10)
            advanceUntilIdle()
            network.setState(isConnected = false, isUnmeteredWifi = false)
            failMetadata = true
            syncCoordinator.clearPodcastDetailCache()

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-full"), vm.uiState.value.route)
            assertEquals(
                "Back navigation must preserve full 12-episode catalog",
                12,
                vm.uiState.value.podcastDetailState.detail?.episodes?.size,
            )
            assertFalse(vm.uiState.value.podcastDetailState.detail!!.isFromOfflineFallback)
            assertEquals("Back navigation must avoid redundant CDN call", metaCallsAfterInitial, api.metadataCalls.size)
            assertEquals("Back navigation must avoid redundant user-state call", userCallsAfterInitial, api.userEpisodesCalls.size)

            // Same check when tapping podcast title from EpisodeDetail (openPodcastDetail pops directly to PodcastDetail)
            vm.openEpisodeDetail(ep10)
            advanceUntilIdle()
            vm.openPodcastDetail("pod-full")
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-full"), vm.uiState.value.route)
            assertEquals(12, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
            assertEquals(metaCallsAfterInitial, api.metadataCalls.size)

            // Explicit pull-to-refresh while CDN fails/offline must NOT overwrite full 12-episode catalog with 3-episode fallback & must emit toast
            val toasts = mutableListOf<String>()
            val toastJob = launch(testDispatcher) { vm.actionToastEvents.collect { toasts += it } }
            vm.refreshPodcastDetail("pod-full")
            advanceUntilIdle()
            assertEquals(12, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
            assertFalse(vm.uiState.value.podcastDetailState.isLoading)
            assertNull(vm.uiState.value.podcastDetailState.errorMessage)
            assertTrue("Expected failure toast on failed forceRefresh", "Couldn't refresh episodes." in toasts)
            toastJob.cancel()
        }

    @Test
    fun `togglePodcastDetailSortOrder defaults to newest-first, flips to oldest-first and back, preserves across overlays, and resets on signOut`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-sort", "Sort Show", "Host")),
                )
            }
            val (vm, api, _) = createHarness(this, localStore = localStore)
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            api.podcastMetadataByUuid["pod-sort"] = PodcastCacheInfoDto(
                uuid = "pod-sort",
                title = "Sort Show",
                author = "Host",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-mid", title = "Mid", url = "https://cdn/mid.mp3", published = "2026-12-02T10:00:00Z", duration = 1200.0),
                    PodcastCacheEpisodeDto("ep-old", title = "Old", url = "https://cdn/old.mp3", published = "2026-12-01T10:00:00Z", duration = 1200.0),
                    PodcastCacheEpisodeDto("ep-new-b", title = "New B", url = "https://cdn/newb.mp3", published = "2026-12-03T10:00:00Z", duration = 1200.0),
                    PodcastCacheEpisodeDto("ep-new-a", title = "New A", url = "https://cdn/newa.mp3", published = "2026-12-03T10:00:00Z", duration = 1200.0),
                ),
            )
            // Even if server claims DATE_OLDEST, default must be newest-first!
            api.userEpisodesResponseByPodcast["pod-sort"] = com.epod.podcasts.api.PodcastEpisodesResponse(
                episodesSortOrder = com.epod.podcasts.api.PodcastEpisodesSortOrder.DATE_OLDEST.code,
            )
            advanceUntilIdle()

            vm.openPodcastDetail("pod-sort")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.podcastDetailState.newestFirst)
            assertEquals(
                listOf("ep-new-a", "ep-new-b", "ep-mid", "ep-old"),
                vm.uiState.value.podcastDetailState.detail!!.episodes.map { it.uuid },
            )

            // Flip to oldest-first (deterministic uuid tie-breaker on same timestamp)
            vm.togglePodcastDetailSortOrder()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.newestFirst)
            assertEquals(
                listOf("ep-old", "ep-mid", "ep-new-a", "ep-new-b"),
                vm.uiState.value.podcastDetailState.detail!!.episodes.map { it.uuid },
            )

            // Overlay refresh (marking episode played) MUST preserve oldest-first sort order!
            val oldestEp = vm.uiState.value.podcastDetailState.detail!!.episodes.first()
            vm.onMarkCandidatePlayed(oldestEp.toQueueCandidate())
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.newestFirst)
            assertEquals(
                listOf("ep-old", "ep-mid", "ep-new-a", "ep-new-b"),
                vm.uiState.value.podcastDetailState.detail!!.episodes.map { it.uuid },
            )
            assertEquals(
                EpisodePlayingStatus.COMPLETED.code,
                vm.uiState.value.podcastDetailState.detail!!.episodes.first().playingStatus,
            )

            // Navigating EpisodeDetail -> Back preserves oldest-first sort order
            vm.openEpisodeDetail(oldestEp)
            advanceUntilIdle()
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.newestFirst)
            assertEquals(
                listOf("ep-old", "ep-mid", "ep-new-a", "ep-new-b"),
                vm.uiState.value.podcastDetailState.detail!!.episodes.map { it.uuid },
            )

            // Flip back to newest-first
            vm.togglePodcastDetailSortOrder()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.podcastDetailState.newestFirst)
            assertEquals(
                listOf("ep-new-a", "ep-new-b", "ep-mid", "ep-old"),
                vm.uiState.value.podcastDetailState.detail!!.episodes.map { it.uuid },
            )

            // Toggle to oldest-first then signOut -> clears per-podcast sort override
            vm.togglePodcastDetailSortOrder()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.newestFirst)
            vm.signOut()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.podcastDetailState.newestFirst)
        }

    @Test
    fun `PodcastDetail reflects markPlayed from EpisodeDetail after clearPodcastDetailCache while keeping full episode catalog`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-cache-clear", "Cache Clear Show", "Host")),
                )
                // Only 2 episodes in Room feed so offline fallback would drop the rest
                replaceFeed(
                    listOf(
                        makeFeedEpisode("ep-8", podcastUuid = "pod-cache-clear", publishedIso = "2026-12-08T10:00:00Z"),
                        makeFeedEpisode("ep-7", podcastUuid = "pod-cache-clear", publishedIso = "2026-12-07T10:00:00Z"),
                    ),
                )
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val prefs = InMemoryAppPreferences()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                podcastMetadataByUuid["pod-cache-clear"] = PodcastCacheInfoDto(
                    uuid = "pod-cache-clear",
                    title = "Cache Clear Show",
                    author = "Host",
                    episodes = (1..8).map { idx ->
                        PodcastCacheEpisodeDto(
                            uuid = "ep-$idx",
                            title = "Episode $idx",
                            url = "https://cdn.example.com/ep-$idx.mp3",
                            published = "2026-12-${idx.toString().padStart(2, '0')}T10:00:00Z",
                            duration = 1800.0,
                        )
                    },
                )
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
                networkMonitor = network,
            )
            advanceUntilIdle()

            // 1. Open PodcastDetail with full 8-episode catalog
            vm.openPodcastDetail("pod-cache-clear")
            advanceUntilIdle()
            assertEquals(8, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
            val ep3 = vm.uiState.value.podcastDetailState.detail!!.episodes.first { it.uuid == "ep-3" }
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, ep3.playingStatus)
            val metaCallsAfterOpen = api.metadataCalls.size
            val userCallsAfterOpen = api.userEpisodesCalls.size

            // 2. Open EpisodeDetail -> clearPodcastDetailCache() -> mark episode Played -> navigateBack()
            vm.openEpisodeDetail(ep3)
            advanceUntilIdle()
            syncCoordinator.clearPodcastDetailCache()
            vm.onMarkCandidatePlayed(ep3.toQueueCandidate())
            advanceUntilIdle()

            assertTrue(vm.navigateBack())
            advanceUntilIdle()

            val detailAfterBack = vm.uiState.value.podcastDetailState.detail!!
            assertEquals(AppRoute.PodcastDetail("pod-cache-clear"), vm.uiState.value.route)
            assertEquals("Must preserve all 8 catalog episodes after cache clear", 8, detailAfterBack.episodes.size)
            assertFalse(detailAfterBack.isFromOfflineFallback)
            val updatedEp3 = detailAfterBack.episodes.first { it.uuid == "ep-3" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, updatedEp3.playingStatus)
            assertEquals(1_800_000L, updatedEp3.playedUpToMs)
            assertEquals("Overlay fallback must not hit metadata API", metaCallsAfterOpen, api.metadataCalls.size)
            assertEquals("Overlay fallback must not hit user-episodes API", userCallsAfterOpen, api.userEpisodesCalls.size)

            // 3. Live overlay collector directly on PodcastDetail also still updates after cache clear
            val ep2 = detailAfterBack.episodes.first { it.uuid == "ep-2" }
            vm.onMarkCandidatePlayed(ep2.toQueueCandidate())
            advanceUntilIdle()
            val updatedEp2 = vm.uiState.value.podcastDetailState.detail!!.episodes.first { it.uuid == "ep-2" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, updatedEp2.playingStatus)
            assertEquals(metaCallsAfterOpen, api.metadataCalls.size)
        }

    @Test
    fun `navigateBack from EpisodeDetail during in-flight refreshPodcastDetail clears isLoading to false`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-refresh-back", "Refresh Show", "Host")),
                )
            }
            val (vm, api, _) = createHarness(this, localStore = localStore)
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            val catalog = PodcastCacheInfoDto(
                uuid = "pod-refresh-back",
                title = "Refresh Show",
                author = "Host",
                episodes = (1..4).map { idx ->
                    PodcastCacheEpisodeDto(
                        uuid = "ep-r-$idx",
                        title = "Refresh Ep $idx",
                        url = "https://cdn.example.com/r-$idx.mp3",
                        published = "2026-12-${idx.toString().padStart(2, '0')}T10:00:00Z",
                        duration = 1200.0,
                    )
                },
            )
            var gateNextMetadata: kotlinx.coroutines.CompletableDeferred<PodcastCacheInfoDto?>? = null
            api.onFetchPodcastMetadata = { _, _ ->
                gateNextMetadata?.await() ?: catalog
            }
            advanceUntilIdle()

            // Initial load completes cleanly
            vm.openPodcastDetail("pod-refresh-back")
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.isLoading)
            assertEquals(4, vm.uiState.value.podcastDetailState.detail?.episodes?.size)

            // Start refreshPodcastDetail while network is suspended (isLoading = true)
            val refreshGate = kotlinx.coroutines.CompletableDeferred<PodcastCacheInfoDto?>()
            gateNextMetadata = refreshGate
            vm.refreshPodcastDetail("pod-refresh-back")
            testScheduler.runCurrent()
            assertTrue(
                "Expected isLoading = true while forceRefresh is suspended",
                vm.uiState.value.podcastDetailState.isLoading,
            )

            // Open EpisodeDetail before refresh completes, then immediately navigateBack()
            val ep1 = vm.uiState.value.podcastDetailState.detail!!.episodes.first()
            vm.openEpisodeDetail(ep1)
            testScheduler.runCurrent()
            assertTrue(vm.navigateBack())
            advanceUntilIdle()

            // isLoading must be cleared to false (never stuck true!) and catalog preserved
            assertEquals(AppRoute.PodcastDetail("pod-refresh-back"), vm.uiState.value.route)
            assertFalse(
                "isLoading must clear to false after returning from EpisodeDetail",
                vm.uiState.value.podcastDetailState.isLoading,
            )
            assertEquals(4, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
        }

    @Test
    fun `navigateBack resolves revealed EpisodeDetail candidate before clearing PodcastDetail state`() =
        runTest {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-a", "Show A", "Host A")),
                )
            }
            val (vm, api, _) = createHarness(this, localStore = localStore)
            api.onSyncUpNext = { UpNextSyncResult.NotModified }
            val catalog = PodcastCacheInfoDto(
                uuid = "pod-a",
                title = "Show A",
                author = "Host A",
                episodes = listOf(
                    PodcastCacheEpisodeDto(
                        uuid = "ep-1",
                        title = "Episode One",
                        url = "https://cdn.example.com/ep-1.mp3",
                        published = "2026-12-01T10:00:00Z",
                        duration = 1200.0,
                    ),
                    PodcastCacheEpisodeDto(
                        uuid = "ep-2",
                        title = "Episode Two",
                        url = "https://cdn.example.com/ep-2.mp3",
                        published = "2026-12-02T10:00:00Z",
                        duration = 1500.0,
                    ),
                ),
            )
            api.onFetchPodcastMetadata = { _, _ -> catalog }
            advanceUntilIdle()

            // Navigate: Queue -> EpisodeDetail(ep-1, pod-a) -> PodcastDetail(pod-a) -> EpisodeDetail(ep-2, pod-a)
            // Note: ep-1 is NOT in queue or feed — only in PodcastDetail(pod-a) once PodcastDetail loads.
            val ep1Candidate = QueueCandidate(
                uuid = "ep-1",
                podcastUuid = "pod-a",
                podcastTitle = "Show A",
                title = "Episode One",
                enclosureUrl = "https://cdn.example.com/ep-1.mp3",
                publishedIso = "2026-12-01T10:00:00Z",
                durationSec = 1200L,
            )
            vm.openEpisodeDetail(ep1Candidate)
            advanceUntilIdle()
            assertEquals("ep-1", vm.uiState.value.episodeDetailState?.episodeUuid)

            vm.openPodcastDetail("pod-a")
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-a"), vm.uiState.value.route)

            val ep2 = vm.uiState.value.podcastDetailState.detail!!.episodes.first { it.uuid == "ep-2" }
            vm.openEpisodeDetail(ep2)
            advanceUntilIdle()
            assertEquals("ep-2", vm.uiState.value.episodeDetailState?.episodeUuid)

            // Back #1: EpisodeDetail(ep-2) -> PodcastDetail(pod-a)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-a"), vm.uiState.value.route)

            // Back #2: PodcastDetail(pod-a) -> EpisodeDetail(ep-1); must resolve ep-1 before clearing PodcastDetail
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.EpisodeDetail("ep-1", "pod-a"), vm.uiState.value.route)
            assertEquals("ep-1", vm.uiState.value.episodeDetailState?.episodeUuid)
            assertEquals("Episode One", vm.uiState.value.episodeDetailState?.episodeTitle)
        }

    @Test
    fun `openPodcastDetail renders persisted SQLite catalog immediately without loading flash and applies silent SWR when stale`() =
        runTest(testDispatcher) {
            var nowMs = 10_000L
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-swr-vm", "Subscribed Title", "Host")),
                )
                replacePodcastCatalog(
                    catalog = PodcastCatalogEntity(
                        podcastUuid = "pod-swr-vm",
                        title = "Cached Show",
                        author = "Cached Host",
                        description = "Persisted description",
                        artworkUrl = "https://cdn.example.com/pod-swr-vm.jpg",
                        latestEpisodeEpochMs = 2_000L,
                        catalogEtag = "\"v1\"",
                        catalogFetchedAtMs = nowMs,
                        userStateFetchedAtMs = nowMs,
                        isDirty = false,
                    ),
                    episodes = listOf(
                        PodcastEpisodeEntity(
                            uuid = "ep-1",
                            podcastUuid = "pod-swr-vm",
                            title = "Episode One",
                            enclosureUrl = "https://cdn.example.com/1.mp3",
                            publishedIso = "2026-12-01T10:00:00Z",
                            publishedEpochMs = 1_000L,
                            durationSec = 1200L,
                        ),
                        PodcastEpisodeEntity(
                            uuid = "ep-2",
                            podcastUuid = "pod-swr-vm",
                            title = "Episode Two",
                            enclosureUrl = "https://cdn.example.com/2.mp3",
                            publishedIso = "2026-12-02T10:00:00Z",
                            publishedEpochMs = 2_000L,
                            durationSec = 1500L,
                        ),
                    ),
                )
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val prefs = InMemoryAppPreferences()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            var conditionalMetadataGate: CompletableDeferred<ConditionalFetchResult<PodcastCacheInfoDto>>? = null
            var nextUserResponse: PodcastEpisodesResponse? = PodcastEpisodesResponse()
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                onFetchPodcastMetadataConditional = { _, _, _ ->
                    conditionalMetadataGate?.await()
                }
                onFetchUserPodcastEpisodesResponse = { nextUserResponse }
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
                clockMs = { nowMs },
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val revalidatorCalls = mutableListOf<Triple<String, String?, Boolean>>()
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
                networkMonitor = network,
                artworkRevalidator = { podUuid, fallbackUrl, force ->
                    revalidatorCalls += Triple(podUuid, fallbackUrl, force)
                    false
                },
            )
            advanceUntilIdle()

            // Track every isLoading transition to prove cached open NEVER flashes isLoading = true
            val loadingObservations = mutableListOf<Boolean>()
            val loadingJob = launch(testDispatcher) {
                vm.uiState.collect { st ->
                    if (st.podcastDetailState.podcastUuid == "pod-swr-vm") {
                        loadingObservations += st.podcastDetailState.isLoading
                    }
                }
            }

            // 1. Fresh persisted SQLite show -> renders immediately with 0 network calls and never flashes loading
            nowMs += 60_000L
            vm.openPodcastDetail("pod-swr-vm")
            testScheduler.runCurrent()
            assertFalse(vm.uiState.value.podcastDetailState.isLoading)
            assertEquals("Cached Show", vm.uiState.value.podcastDetailState.detail?.title)
            assertEquals(listOf("ep-2", "ep-1"), vm.uiState.value.podcastDetailState.detail?.episodes?.map { it.uuid })
            advanceUntilIdle()
            assertTrue("Cached show open must never emit isLoading = true", loadingObservations.none { it })
            assertEquals(0, api.conditionalMetadataCalls.size)
            assertEquals(0, api.userEpisodesCalls.size)
            assertEquals(
                listOf(Triple("pod-swr-vm", "https://cdn.example.com/pod-swr-vm.jpg", false)),
                revalidatorCalls,
            )

            // 2. Navigate back, advance clock past 24h catalog SWR window, clear RAM hot cache, and gate network
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            syncCoordinator.clearPodcastDetailCache()
            nowMs += SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS + 1_000L
            val swrGate = CompletableDeferred<ConditionalFetchResult<PodcastCacheInfoDto>>()
            conditionalMetadataGate = swrGate
            nextUserResponse = PodcastEpisodesResponse(
                episodes = listOf(
                    UserPodcastEpisodeDto("ep-1", duration = 1200.0, playedUpTo = 600.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
                ),
            )
            loadingObservations.clear()

            vm.openPodcastDetail("pod-swr-vm")
            testScheduler.runCurrent()

            // Immediately rendered from SQLite with isLoading = false while SWR network call is still suspended
            assertFalse("Stale cached show must render immediately without spinner", vm.uiState.value.podcastDetailState.isLoading)
            assertEquals("Cached Show", vm.uiState.value.podcastDetailState.detail?.title)
            assertEquals(2, vm.uiState.value.podcastDetailState.detail?.episodes?.size)

            // Release SWR conditional response -> smoothly updates detail without flashing spinner
            swrGate.complete(
                ConditionalFetchResult.Modified(
                    value = PodcastCacheInfoDto(
                        uuid = "pod-swr-vm",
                        title = "Updated Show",
                        author = "Updated Host",
                        episodes = listOf(
                            PodcastCacheEpisodeDto("ep-1", title = "Episode One", url = "https://cdn.example.com/1.mp3", published = "2026-12-01T10:00:00Z", duration = 1200.0),
                            PodcastCacheEpisodeDto("ep-2", title = "Episode Two", url = "https://cdn.example.com/2.mp3", published = "2026-12-02T10:00:00Z", duration = 1500.0),
                            PodcastCacheEpisodeDto("ep-3", title = "Episode Three", url = "https://cdn.example.com/3.mp3", published = "2026-12-03T10:00:00Z", duration = 1800.0),
                        ),
                    ),
                    etag = "\"v2\"",
                ),
            )
            advanceUntilIdle()

            assertTrue("Silent SWR must never emit isLoading = true", loadingObservations.none { it })
            assertEquals("Updated Show", vm.uiState.value.podcastDetailState.detail?.title)
            assertEquals(
                listOf("ep-3", "ep-2", "ep-1"),
                vm.uiState.value.podcastDetailState.detail?.episodes?.map { it.uuid },
            )
            assertEquals(
                EpisodePlayingStatus.IN_PROGRESS.code,
                vm.uiState.value.podcastDetailState.detail?.episodes?.first { it.uuid == "ep-1" }?.playingStatus,
            )
            assertEquals(1, api.conditionalMetadataCalls.size)
            assertEquals("\"v1\"", api.conditionalMetadataCalls.single().second)
            assertEquals(1, api.userEpisodesCalls.size)

            // 3. Advance clock past 20m user-state SWR (< 24h catalog) -> only user-state refreshes silently
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            nowMs += SyncCoordinator.DISK_USER_EPISODE_STATE_SWR_MS + 1_000L
            nextUserResponse = PodcastEpisodesResponse(
                episodes = listOf(
                    UserPodcastEpisodeDto("ep-1", duration = 1200.0, playedUpTo = 1200.0, playingStatus = EpisodePlayingStatus.COMPLETED.code),
                ),
            )
            vm.openPodcastDetail("pod-swr-vm")
            advanceUntilIdle()

            assertEquals("Catalog must stay fresh (<24h) on 20m user-state SWR", 1, api.conditionalMetadataCalls.size)
            assertEquals(2, api.userEpisodesCalls.size)
            assertEquals(
                EpisodePlayingStatus.COMPLETED.code,
                vm.uiState.value.podcastDetailState.detail?.episodes?.first { it.uuid == "ep-1" }?.playingStatus,
            )
            loadingJob.cancel()
        }

    @Test
    fun `refreshPodcastDetail triggers forced artworkRevalidator alongside episode refresh`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(
                        SubscribedPodcastEntity(
                            uuid = "pod-refresh-art",
                            title = "Refresh Art Show",
                            author = "Host",
                            thumbnailUrl = "https://cdn.example.com/pod-refresh-art.jpg",
                        ),
                    ),
                )
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val prefs = InMemoryAppPreferences()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                podcastMetadataByUuid["pod-refresh-art"] = PodcastCacheInfoDto(
                    uuid = "pod-refresh-art",
                    title = "Refresh Art Show",
                    author = "Host",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(
                            uuid = "ep-ra-1",
                            title = "Episode 1",
                            url = "https://cdn.example.com/ra1.mp3",
                            published = "2026-12-01T10:00:00Z",
                            duration = 1200.0,
                        ),
                    ),
                )
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val revalidatorCalls = mutableListOf<Triple<String, String?, Boolean>>()
            val artworkVersionFlow = MutableStateFlow(0L)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
                networkMonitor = network,
                artworkVersionFlow = artworkVersionFlow,
                artworkRevalidator = { podUuid, fallbackUrl, force ->
                    revalidatorCalls += Triple(podUuid, fallbackUrl, force)
                    if (force) {
                        artworkVersionFlow.update { it + 1L }
                        true
                    } else {
                        false
                    }
                },
            )
            advanceUntilIdle()

            vm.openPodcastDetail("pod-refresh-art")
            advanceUntilIdle()
            revalidatorCalls.clear()

            vm.refreshPodcastDetail("pod-refresh-art")
            advanceUntilIdle()

            assertFalse(vm.uiState.value.podcastDetailState.isLoading)
            assertEquals(1, revalidatorCalls.size)
            assertEquals("pod-refresh-art", revalidatorCalls.single().first)
            assertTrue("Expected force = true on refreshPodcastDetail", revalidatorCalls.single().third)
            assertEquals(1L, vm.uiState.value.artworkVersion)
        }

    @Test
    fun `artworkVersionFlow increments update uiState artworkVersion and reload NowPlaying artwork without revalidation loop`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-np-1", 0, podcastUuid = "pod-np-1")
                .copy(artworkUrl = "https://cdn.example.com/pod-np-1.jpg")
            val ep2 = sampleEpisode("ep-np-2", 1, podcastUuid = "pod-np-2")
                .copy(artworkUrl = "https://cdn.example.com/pod-np-2.jpg")
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(ep1, ep2))
            }
            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val prefs = InMemoryAppPreferences()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakePocketCastsApi(authStore)
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = localStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
            )
            val player = FakePlayerController(
                syncCoordinator = syncCoordinator,
                appPreferences = prefs,
                initialState = PlaybackState(
                    episodeUuid = ep1.uuid,
                    podcastUuid = ep1.podcastUuid,
                    podcastTitle = ep1.podcastTitle,
                    episodeTitle = ep1.title,
                    isPlaying = true,
                    durationMs = ep1.durationSec * 1000L,
                ),
            )

            val bmp1 = allocateTestBitmap()
            val bmp1Updated = allocateTestBitmap()
            val bmp2 = allocateTestBitmap()
            var cachedLookupReturnsBmp1 = true
            var loaderReturnsUpdated = false
            val artworkVersionFlow = MutableStateFlow(0L)
            val revalidatorCalls = mutableListOf<Triple<String, String?, Boolean>>()

            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = localStore, ioDispatcher = testDispatcher),
                playerController = player,
                cachedArtworkLookup = { podUuid ->
                    if (podUuid == "pod-np-1" && cachedLookupReturnsBmp1) bmp1 else null
                },
                artworkLoader = { podUuid, _ ->
                    when (podUuid) {
                        "pod-np-1" -> if (loaderReturnsUpdated) bmp1Updated else bmp1
                        "pod-np-2" -> bmp2
                        else -> null
                    }
                },
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
                networkMonitor = network,
                artworkVersionFlow = artworkVersionFlow,
                artworkRevalidator = { podUuid, fallbackUrl, force ->
                    revalidatorCalls += Triple(podUuid, fallbackUrl, force)
                    false
                },
            )
            advanceUntilIdle()

            assertEquals(0L, vm.uiState.value.artworkVersion)
            assertTrue(vm.artworkBitmapFlow.value === bmp1)
            assertEquals(
                listOf(Triple("pod-np-1", "https://cdn.example.com/pod-np-1.jpg", false)),
                revalidatorCalls,
            )

            // Simulate disk artwork replacement (RAM evicted + version incremented)
            cachedLookupReturnsBmp1 = false
            loaderReturnsUpdated = true
            artworkVersionFlow.value = 1L
            advanceUntilIdle()

            assertEquals(1L, vm.uiState.value.artworkVersion)
            assertTrue("Expected NowPlaying artwork bitmap to reload after version tick", vm.artworkBitmapFlow.value === bmp1Updated)
            assertEquals(
                "Same podcastUuid must not re-trigger NowPlaying revalidation loop after reload",
                1,
                revalidatorCalls.size,
            )

            // Switching active episode to a different podcast triggers revalidation for the new show
            vm.onPlayQueueEpisodeNow(ep2)
            advanceUntilIdle()
            assertTrue(vm.artworkBitmapFlow.value === bmp2)
            assertEquals(2, revalidatorCalls.size)
            assertEquals("pod-np-2", revalidatorCalls[1].first)
            assertFalse(revalidatorCalls[1].third)
        }

    @Test
    fun `openPodcastDetail never emits false empty state while getCachedPodcastDetailInstant is pending for cached or uncached shows`() =
        runTest(testDispatcher) {
            val baseStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(
                        SubscribedPodcastEntity("pod-cached", "Cached Show", "Host A"),
                        SubscribedPodcastEntity("pod-uncached", "Uncached Show", "Host B"),
                    ),
                )
                replacePodcastCatalog(
                    catalog = PodcastCatalogEntity(
                        podcastUuid = "pod-cached",
                        title = "Cached Show",
                        author = "Host A",
                        catalogFetchedAtMs = 1_000_000L,
                        userStateFetchedAtMs = 1_000_000L,
                    ),
                    episodes = listOf(
                        PodcastEpisodeEntity(
                            uuid = "ep-c1",
                            podcastUuid = "pod-cached",
                            title = "Cached Ep 1",
                            publishedIso = "2026-12-01T10:00:00Z",
                            publishedEpochMs = parsePublishedEpochMs("2026-12-01T10:00:00Z"),
                            durationSec = 1200L,
                        ),
                    ),
                )
            }
            var catalogReadGate: CompletableDeferred<Unit>? = null
            val gatedStore = object : PodcastLocalStore by baseStore {
                override suspend fun getPodcastCatalog(podcastUuid: String): PodcastCatalogEntity? {
                    catalogReadGate?.await()
                    return baseStore.getPodcastCatalog(podcastUuid)
                }
            }

            val authStore = InMemoryAuthStore(AuthSession("acc", "ref", "u@epod.dev", "user-1"))
            val prefs = InMemoryAppPreferences()
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val api = FakePocketCastsApi(authStore).apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
                podcastMetadataByUuid["pod-uncached"] = PodcastCacheInfoDto(
                    uuid = "pod-uncached",
                    title = "Uncached Show",
                    author = "Host B",
                    episodes = listOf(
                        PodcastCacheEpisodeDto(
                            uuid = "ep-u1",
                            title = "Uncached Ep 1",
                            url = "https://cdn.example.com/u1.mp3",
                            published = "2026-12-02T10:00:00Z",
                            duration = 1500.0,
                        ),
                    ),
                )
            }
            val dl = FakeEpisodeDownloadController()
            val syncCoordinator = SyncCoordinator(
                api = api,
                authStore = authStore,
                localStore = gatedStore,
                appPreferences = prefs,
                downloadController = dl,
                networkMonitor = network,
                scope = backgroundScope,
                ioDispatcher = testDispatcher,
                clockMs = { 1_000_500L },
            )
            val player = FakePlayerController(syncCoordinator, prefs)
            val vm = PodcastsViewModel(
                authStore = authStore,
                appPreferences = prefs,
                syncCoordinator = syncCoordinator,
                downloadController = dl,
                chapterExtractor = ChapterExtractor(api = api, localStore = gatedStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
                networkMonitor = network,
            )
            advanceUntilIdle()

            val observedDetailStates = mutableListOf<PodcastDetailUiState>()
            val collectJob = launch(testDispatcher) {
                vm.uiState.collect { st ->
                    observedDetailStates += st.podcastDetailState
                }
            }
            runCurrent()

            // 1. Open CACHED show while getCachedPodcastDetailInstant is suspended
            val cachedGate = CompletableDeferred<Unit>()
            catalogReadGate = cachedGate
            vm.openPodcastDetail("pod-cached")
            runCurrent()

            val pendingCachedState = vm.uiState.value.podcastDetailState
            assertEquals("pod-cached", pendingCachedState.podcastUuid)
            assertFalse("Cached show must not flash spinner while resolving SQLite", pendingCachedState.isLoading)
            assertTrue("isResolvingInitialDetail must suppress false empty-state flash", pendingCachedState.isResolvingInitialDetail)

            cachedGate.complete(Unit)
            advanceUntilIdle()
            val finalCachedState = vm.uiState.value.podcastDetailState
            assertFalse(finalCachedState.isResolvingInitialDetail)
            assertFalse(finalCachedState.isLoading)
            assertEquals(listOf("ep-c1"), finalCachedState.detail?.episodes?.map { it.uuid })

            // 2. Open UNCACHED show while getCachedPodcastDetailInstant is suspended
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            val uncachedGate = CompletableDeferred<Unit>()
            catalogReadGate = uncachedGate
            vm.openPodcastDetail("pod-uncached")
            runCurrent()

            val pendingUncachedState = vm.uiState.value.podcastDetailState
            assertEquals("pod-uncached", pendingUncachedState.podcastUuid)
            assertTrue(pendingUncachedState.isResolvingInitialDetail)
            assertFalse(pendingUncachedState.isLoading)

            uncachedGate.complete(Unit)
            advanceUntilIdle()
            val finalUncachedState = vm.uiState.value.podcastDetailState
            assertFalse(finalUncachedState.isResolvingInitialDetail)
            assertFalse(finalUncachedState.isLoading)
            assertEquals(listOf("ep-u1"), finalUncachedState.detail?.episodes?.map { it.uuid })

            // Assert ZERO emissions ever showed the false "No episodes found." state
            val falseEmptyStates = observedDetailStates.filter { st ->
                st.podcastUuid != null &&
                    st.detail?.episodes.isNullOrEmpty() &&
                    !st.isLoading &&
                    !st.isResolvingInitialDetail &&
                    st.errorMessage == null
            }
            assertTrue(
                "Must never emit false empty state while resolving detail, saw: $falseEmptyStates",
                falseEmptyStates.isEmpty(),
            )
            collectJob.cancel()
        }
}
