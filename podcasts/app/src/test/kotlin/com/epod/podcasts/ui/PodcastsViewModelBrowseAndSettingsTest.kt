package com.epod.podcasts.ui

import android.content.ComponentCallbacks2
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.system.NetworkState
import com.epod.eink.test.allocateTestBitmap
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.api.AuthSession
import com.epod.podcasts.api.ConditionalFetchResult
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PodcastCacheEpisodeDto
import com.epod.podcasts.api.PodcastCacheInfoDto
import com.epod.podcasts.api.PodcastEpisodesResponse
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextEpisodeDto
import com.epod.podcasts.api.UpNextSyncResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.shouldCommitAutofillOnRouteChange
import com.epod.podcasts.testutil.FakePlayerController
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.createPodcastsViewModelHarness
import com.epod.podcasts.testutil.createSyncCoordinatorHarness
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeFeedEpisode
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.PodcastCatalogEntity
import com.epod.podcasts.data.db.PodcastEpisodeEntity
import com.epod.podcasts.data.db.PodcastLocalStore
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.QueueCandidate
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.db.parsePublishedEpochMs
import com.epod.podcasts.data.db.toQueueCandidate
import com.epod.podcasts.data.sync.SyncCoordinator

@OptIn(ExperimentalCoroutinesApi::class)
class PodcastsViewModelBrowseAndSettingsTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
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

    @Test
    fun `login routing enters Login when logged out then NowPlaying or Queue after signIn`() = runTest(testDispatcher) {
        val h = createPodcastsViewModelHarness(testDispatcher, loggedIn = false)
        val vm = h.vm
        val api = h.api
        advanceUntilIdle()
        assertEquals(AppRoute.Login, vm.uiState.value.route)

        vm.signIn("", "")
        advanceUntilIdle()
        assertFalse(vm.uiState.value.loginState.errorMessage.isNullOrBlank())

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

        vm.signOut()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isLoggedIn)
        assertEquals(AppRoute.Login, vm.uiState.value.route)
    }

    @Test
    fun `login with empty queue routes to QueueScreen`() = runTest(testDispatcher) {
        val h = createPodcastsViewModelHarness(testDispatcher, loggedIn = false)
        advanceUntilIdle()
        h.api.onSyncUpNext = {
            UpNextSyncResult.Success(UpNextSyncResponse(serverModified = 1000L, episodes = emptyList()))
        }

        h.vm.signIn("user@example.com", "secret")
        advanceUntilIdle()

        assertTrue(h.vm.uiState.value.isLoggedIn)
        assertEquals(AppRoute.Queue, h.vm.uiState.value.route)
    }

    @Test
    fun `settings night mode and wifi-only toggles update state immediately`() = runTest(testDispatcher) {
        val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        val vm = h.vm
        advanceUntilIdle()

        vm.collapsePlayerSheet()
        vm.openSettings()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.route is AppRoute.Settings)

        assertEquals(NightModeSetting.AUTO, vm.uiState.value.nightModeSetting)
        assertFalse(vm.uiState.value.darkAppIcon)
        assertFalse(vm.uiState.value.nonEInkMode)
        assertEquals(LightColorTheme.WHITE, vm.uiState.value.lightColorTheme)
        assertEquals(DarkColorTheme.BLACK, vm.uiState.value.darkColorTheme)
        assertTrue(vm.uiState.value.wifiOnlyDownloads)

        vm.setNightModeSetting(NightModeSetting.ON)
        vm.setDarkAppIcon(true)
        vm.setNonEInkMode(true)
        vm.setLightColorTheme(LightColorTheme.SEPIA)
        vm.setDarkColorTheme(DarkColorTheme.NAVY)
        vm.setWifiOnlyDownloads(false)
        advanceUntilIdle()

        assertEquals(NightModeSetting.ON, vm.uiState.value.nightModeSetting)
        assertTrue(vm.uiState.value.darkAppIcon)
        assertTrue(vm.uiState.value.nonEInkMode)
        assertEquals(LightColorTheme.SEPIA, vm.uiState.value.lightColorTheme)
        assertEquals(DarkColorTheme.NAVY, vm.uiState.value.darkColorTheme)
        assertFalse(vm.uiState.value.wifiOnlyDownloads)

        vm.openUiFontPicker()
        advanceUntilIdle()
        assertEquals(AppRoute.UiFontPicker(returnTo = AppRoute.Queue), vm.uiState.value.route)
        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.Queue), vm.uiState.value.route)

        assertTrue(vm.navigateBack())
        advanceUntilIdle()
        assertEquals(AppRoute.Queue, vm.uiState.value.route)

        vm.setLauncherIconStyle(LauncherIconStyle.NAVY)
        val customUiFont = EInkFontSelection("jost", EInkFontWeight.REGULAR)
        vm.setUiFontSelection(customUiFont)
        vm.setUiFontScalePercent(125)
        advanceUntilIdle()
        assertEquals(LauncherIconStyle.NAVY, vm.uiState.value.launcherIconStyle)
        assertEquals(customUiFont, vm.uiState.value.uiFontSelection)
        assertEquals(125, vm.uiState.value.uiFontScalePercent)

        vm.signOut()
        advanceUntilIdle()
        assertEquals(LauncherIconStyle.NAVY, vm.uiState.value.launcherIconStyle)
        assertEquals(customUiFont, vm.uiState.value.uiFontSelection)
        assertEquals(125, vm.uiState.value.uiFontScalePercent)

        vm.setUiFontScalePercent(300)
        advanceUntilIdle()
        assertEquals(EInkUiFontScale.MAX_PERCENT, vm.uiState.value.uiFontScalePercent)
    }

    @Test
    fun `setKompaktPreviewMode updates uiState and appPreferences`() = runTest(testDispatcher) {
        val prefs = InMemoryAppPreferences()
        val h = createPodcastsViewModelHarness(
            dispatcher = testDispatcher,
            prefs = prefs,
            initialQueue = listOf(sampleEpisode("ep-1", 0)),
        )
        val vm = h.vm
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
        val h = createPodcastsViewModelHarness(
            dispatcher = testDispatcher,
            prefs = prefs,
            initialQueue = listOf(sampleEpisode("ep-1", 0)),
        )
        val vm = h.vm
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
        val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        val vm = h.vm
        advanceUntilIdle()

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

        vm.setLauncherIconStyle(LauncherIconStyle.BLUE)
        advanceUntilIdle()
        assertEquals(LauncherIconStyle.BLUE, vm.uiState.value.launcherIconStyle)
    }

    @Test
    fun `signIn API failure sets login errorMessage and clearLoginError clears it`() =
        runTest(testDispatcher) {
            val h = createPodcastsViewModelHarness(testDispatcher, loggedIn = false)
            val vm = h.vm
            val api = h.api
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
    fun `forced 401 authStore clear resets route so subsequent signIn never flashes Settings`() =
        runTest(testDispatcher) {
            val ep = sampleEpisode("ep-401", 0, podcastUuid = "pod-401")
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep))
            val vm = h.vm
            advanceUntilIdle()

            vm.openSettings()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.route is AppRoute.Settings)

            h.authStore.clear()
            advanceUntilIdle()
            assertEquals(AppRoute.Login, vm.uiState.value.route)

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
    fun `shouldCommitAutofillOnRouteChange commits only on signed-in transition out of Login`() {
        assertTrue(shouldCommitAutofillOnRouteChange(AppRoute.Login, AppRoute.Queue, isLoggedIn = true))
        assertTrue(shouldCommitAutofillOnRouteChange(AppRoute.Login, AppRoute.NowPlaying, isLoggedIn = true))
        assertFalse(shouldCommitAutofillOnRouteChange(AppRoute.Login, AppRoute.Login, isLoggedIn = false))
        assertFalse(shouldCommitAutofillOnRouteChange(AppRoute.Login, AppRoute.Login, isLoggedIn = true))
        assertFalse(shouldCommitAutofillOnRouteChange(AppRoute.Settings(), AppRoute.Login, isLoggedIn = false))
        assertFalse(shouldCommitAutofillOnRouteChange(AppRoute.Queue, AppRoute.NowPlaying, isLoggedIn = true))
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
                sampleEpisode("q-c", 0, podcastUuid = "pod-c").copy(publishedIso = "2026-12-03T10:00:00Z"),
            )
            val detailMap = mapOf("pod-z" to 1_796_378_400_000L)

            val azSorted = sortSubscribedPodcasts(pods, PodcastsSortOrder.ALPHABETICAL, feed, queue, detailMap)
            assertEquals(listOf("pod-a", "pod-c", "pod-the-d", "pod-z"), azSorted.map { it.uuid })

            val recentSorted = sortSubscribedPodcasts(pods, PodcastsSortOrder.RECENTLY_UPDATED, feed, queue, detailMap)
            assertEquals(listOf("pod-z", "pod-c", "pod-a", "pod-the-d"), recentSorted.map { it.uuid })
        }

    @Test
    fun `browseStack multi-level navigation, collapsePlayerSheet preservation, and Settings return route`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0, podcastUuid = "pod-0")
            val ep1 = sampleEpisode("ep-1", 1, podcastUuid = "pod-1")
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(ep0, ep1))
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity(uuid = "pod-1", title = "Show One", author = "Host")),
                )
            }
            val h = createPodcastsViewModelHarness(testDispatcher, localStore = localStore)
            val vm = h.vm
            h.api.podcastMetadataByUuid["pod-1"] = PodcastCacheInfoDto(
                uuid = "pod-1",
                title = "Show One",
                author = "Host",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-1", title = "Episode 1", url = "https://cdn.example.com/ep-1.mp3", published = "2026-12-04T10:00:00Z"),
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

            vm.openPodcastDetail("pod-1")
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-1"), vm.uiState.value.route)
            assertEquals(2, vm.uiState.value.browseStack.size)

            vm.openEpisodeDetail(ep1)
            advanceUntilIdle()
            vm.openSettings()
            advanceUntilIdle()
            assertEquals(AppRoute.Settings(returnTo = AppRoute.EpisodeDetail("ep-1", "pod-1")), vm.uiState.value.route)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.EpisodeDetail("ep-1", "pod-1"), vm.uiState.value.route)

            vm.onPlayCandidateNow(ep1.toQueueCandidate())
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            vm.collapsePlayerSheet()
            advanceUntilIdle()
            assertEquals(AppRoute.EpisodeDetail("ep-1", "pod-1"), vm.uiState.value.route)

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
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep0),
                localStore = localStore,
            )
            h.player.seekTo(420_000L)
            h.api.onFetchPodcastShowNotes = { podUuid ->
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
            val vm = h.vm
            advanceUntilIdle()

            assertEquals("ep-0", vm.uiState.value.notesState.episodeUuid)
            assertEquals("Active head notes", vm.uiState.value.notesState.showNotes.plainText)
            assertEquals(0L, vm.uiState.value.queue.first().playedUpToMs)

            vm.openEpisodeDetail(otherEp)
            advanceUntilIdle()
            assertEquals("ep-0", vm.uiState.value.notesState.episodeUuid)
            assertEquals("Active head notes", vm.uiState.value.notesState.showNotes.plainText)
            assertEquals("ep-other", vm.uiState.value.episodeDetailState.episodeUuid)
            assertTrue(vm.uiState.value.episodeDetailState.showNotes.plainText.contains("Other episode notes"))
            assertEquals(listOf("Other Ch"), vm.uiState.value.episodeDetailState.chapters.map { it.title })

            vm.openEpisodeDetail(ep0)
            advanceUntilIdle()
            assertEquals("ep-0", vm.uiState.value.episodeDetailState.episodeUuid)
            assertTrue(vm.uiState.value.episodeDetailState.isActiveEpisode)
            assertTrue(vm.uiState.value.episodeDetailState.isPlaying)
            assertEquals(420_000L, vm.uiState.value.episodeDetailState.playedUpToMs)
            assertEquals(EpisodePlayingStatus.IN_PROGRESS.code, vm.uiState.value.episodeDetailState.playingStatus)

            vm.pauseActivePlayback()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.episodeDetailState.isPlaying)
            assertEquals(AppRoute.EpisodeDetail("ep-0", "pod-0"), vm.uiState.value.route)
        }

    @Test
    fun `popping PodcastDetail clears stale detail state and Feed EpisodeDetail reflects markPlayed and markUnplayed`() =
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
            val h = createPodcastsViewModelHarness(testDispatcher, localStore = localStore)
            val vm = h.vm
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.podcastMetadataByUuid["pod-shared"] = PodcastCacheInfoDto(
                uuid = "pod-shared",
                title = "Shared Show",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-shared", title = "Shared Episode", url = "https://cdn.example.com/shared.mp3", published = "2026-12-04T10:00:00Z", duration = 1200.0),
                ),
            )
            advanceUntilIdle()

            vm.openPodcastDetail("pod-shared")
            advanceUntilIdle()
            assertEquals("pod-shared", vm.uiState.value.podcastDetailState.detail?.podcastUuid)

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertNull(vm.uiState.value.podcastDetailState.detail)
            assertNull(vm.uiState.value.podcastDetailState.podcastUuid)

            vm.openEpisodeDetail(feedEp)
            advanceUntilIdle()
            vm.onMarkCandidatePlayed(vm.uiState.value.episodeDetailState.toQueueCandidate())
            advanceUntilIdle()
            assertEquals(EpisodePlayingStatus.COMPLETED.code, vm.uiState.value.episodeDetailState.playingStatus)

            vm.onMarkCandidateUnplayed(vm.uiState.value.episodeDetailState.toQueueCandidate())
            advanceUntilIdle()
            assertEquals(EpisodePlayingStatus.NOT_PLAYED.code, vm.uiState.value.episodeDetailState.playingStatus)

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertNull(vm.uiState.value.episodeDetailState.episodeUuid)
        }

    @Test
    fun `PodcastDetail overlay observer does not refetch network on 15s progress ticks after trimMemory`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0, podcastUuid = "pod-0")
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep0))
            h.api.podcastMetadataByUuid["pod-0"] = PodcastCacheInfoDto(
                uuid = "pod-0",
                title = "Show 0",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-0", title = "Ep 0", published = "2026-12-04T10:00:00Z", duration = 2400.0),
                ),
            )
            advanceUntilIdle()

            h.vm.openPodcastDetail("pod-0")
            advanceUntilIdle()
            val metadataCallsBefore = h.api.metadataCalls.size
            val userCallsBefore = h.api.userEpisodesCalls.size

            h.syncCoordinator.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            h.syncCoordinator.recordPlaybackProgress("ep-0", positionMs = 15_000L, durationMs = 2_400_000L)
            advanceUntilIdle()
            h.syncCoordinator.recordPlaybackProgress("ep-0", positionMs = 30_000L, durationMs = 2_400_000L)
            advanceUntilIdle()

            assertEquals("Overlay observer must never hit metadata API on LRU miss", metadataCallsBefore, h.api.metadataCalls.size)
            assertEquals("Overlay observer must never hit user episodes API on LRU miss", userCallsBefore, h.api.userEpisodesCalls.size)
        }

    @Test
    fun `direct User A to User B account switch resets browseStack, detail state, notes, and artwork`() =
        runTest(testDispatcher) {
            val artBmp = allocateTestBitmap()
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                session = AuthSession("acc-a", "ref-a", "a@epod.dev", "user-a"),
                initialQueue = listOf(sampleEpisode("ep-a", 0, podcastUuid = "pod-a")),
                artworkLoader = { podUuid, _ -> if (podUuid == "pod-a") artBmp else null },
            )
            h.api.podcastMetadataByUuid["pod-a"] = PodcastCacheInfoDto(
                uuid = "pod-a",
                title = "User A Show",
                episodes = listOf(PodcastCacheEpisodeDto("ep-a", title = "Ep A", published = "2026-12-04T10:00:00Z")),
            )
            val vm = h.vm
            advanceUntilIdle()

            vm.openPodcastDetail("pod-a")
            advanceUntilIdle()
            vm.openEpisodeDetail(h.localStore.getQueue().single())
            advanceUntilIdle()
            assertEquals(3, vm.uiState.value.browseStack.size)
            assertEquals("pod-a", vm.uiState.value.podcastDetailState.podcastUuid)
            assertEquals("ep-a", vm.uiState.value.episodeDetailState.episodeUuid)

            h.authStore.saveSession(AuthSession("acc-b", "ref-b", "b@epod.dev", "user-b"))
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
            val prefs = InMemoryAppPreferences().apply { setPodcastsSortOrder(PodcastsSortOrder.ALPHABETICAL) }
            val h = createPodcastsViewModelHarness(testDispatcher, prefs = prefs, localStore = localStore)
            val vm = h.vm
            advanceUntilIdle()

            val initialList = vm.uiState.value.subscribedPodcasts
            assertEquals(listOf("pod-a", "pod-b"), initialList.map { it.uuid })

            val emissions = mutableListOf<List<SubscribedPodcastEntity>>()
            val collectJob = launch(testDispatcher) {
                vm.uiState.collect { emissions += it.subscribedPodcasts }
            }
            advanceUntilIdle()
            val countBefore = emissions.size

            localStore.recordPlaybackProgressTransaction("ep-0", 15_000L, 2_400_000L, 1_000L)
            advanceUntilIdle()
            localStore.recordPlaybackProgressTransaction("ep-0", 30_000L, 2_400_000L, 2_000L)
            advanceUntilIdle()

            assertEquals("ALPHABETICAL mode must not re-emit uiState on queueFlow progress updates", countBefore, emissions.size)
            assertTrue("subscribedPodcasts list reference should remain identical", vm.uiState.value.subscribedPodcasts === initialList)
            collectJob.cancel()
        }

    @Test
    fun `openPodcastDetail sets pull-to-refresh errorMessage when offline subscribed show has 0 cached episodes`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-offline", "Offline Show", "Host")))
            }
            val h = createPodcastsViewModelHarness(testDispatcher, localStore = localStore)
            h.api.onFetchPodcastMetadata = { _, _ -> throw IOException("offline") }
            advanceUntilIdle()

            h.vm.openPodcastDetail("pod-offline")
            advanceUntilIdle()

            val detailState = h.vm.uiState.value.podcastDetailState
            assertFalse(detailState.isLoading)
            assertEquals("Offline Show", detailState.detail?.title)
            assertTrue(detailState.detail?.episodes?.isEmpty() == true)
            assertEquals("Unable to load podcast episodes.\nPull down to refresh.", detailState.errorMessage)
        }

    @Test
    fun `feed backfill wires loading, error retry, merged feedEpisodes, and EpisodeDetail open into uiState`() =
        runTest(testDispatcher) {
            val roomFeedEp = makeFeedEpisode(
                uuid = "ep-room-1",
                podcastUuid = "pod-1",
                podcastTitle = "Show One",
                title = "Room Episode 1",
                publishedIso = "2026-12-04T12:00:00Z",
                publishedEpochMs = 1_796_385_600_000L,
            )
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-1", "Show One", "Host One")))
                replaceFeed(listOf(roomFeedEp))
            }
            val gate = CompletableDeferred<Unit>()
            var shouldFailFetch = true
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                localStore = localStore,
                feedBackfillPageSize = 1,
            )
            h.api.onFetchPodcastMetadata = { _, _ ->
                gate.await()
                if (shouldFailFetch) throw IOException("CDN unavailable")
                PodcastCacheInfoDto(
                    uuid = "pod-1",
                    title = "Show One",
                    episodes = listOf(
                        PodcastCacheEpisodeDto("ep-cdn-1", title = "CDN Ep 1", url = "https://cdn.example.com/1.mp3", published = "2026-12-03T12:00:00Z", duration = 2100.0),
                    ),
                )
            }
            val vm = h.vm
            drainTasks()

            assertTrue(vm.uiState.value.canLoadMoreFeed)
            vm.loadMoreFeedEpisodes()
            testScheduler.runCurrent()
            assertTrue(vm.uiState.value.isFeedLoadingMore)

            gate.complete(Unit)
            drainTasks()
            assertFalse(vm.uiState.value.isFeedLoadingMore)
            assertNotNull(vm.uiState.value.feedBackfillError)

            shouldFailFetch = false
            vm.loadMoreFeedEpisodes(retry = true)
            drainTasks()
            assertNull(vm.uiState.value.feedBackfillError)
            assertFalse(vm.uiState.value.canLoadMoreFeed)
            assertEquals(listOf("ep-room-1", "ep-cdn-1"), vm.uiState.value.feedEpisodes.map { it.uuid })

            val backfilledEp = vm.uiState.value.feedEpisodes.first { it.uuid == "ep-cdn-1" }
            vm.onFeedEpisodeClicked(backfilledEp)
            drainTasks()
            assertEquals("ep-cdn-1", vm.uiState.value.episodeDetailState.episodeUuid)
        }

    @Test
    fun `PodcastDetail to EpisodeDetail to Back offline or after metadata failure preserves full catalog with zero redundant network calls`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-full", "Full Catalog Show", "Host")))
                replaceFeed(
                    listOf(
                        makeFeedEpisode("ep-10", podcastUuid = "pod-full", publishedIso = "2026-12-10T10:00:00Z"),
                        makeFeedEpisode("ep-9", podcastUuid = "pod-full", publishedIso = "2026-12-09T10:00:00Z"),
                        makeFeedEpisode("ep-8", podcastUuid = "pod-full", publishedIso = "2026-12-08T10:00:00Z"),
                    ),
                )
            }
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                localStore = localStore,
                networkMonitor = network,
            )
            var failMetadata = false
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.onFetchPodcastMetadata = { podUuid, _ ->
                if (failMetadata) throw IOException("CDN 503")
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
            val vm = h.vm
            advanceUntilIdle()

            vm.openPodcastDetail("pod-full")
            advanceUntilIdle()
            assertEquals(12, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
            assertFalse(vm.uiState.value.podcastDetailState.detail!!.isFromOfflineFallback)
            val metaCallsAfterInitial = h.api.metadataCalls.size
            val userCallsAfterInitial = h.api.userEpisodesCalls.size

            val ep10 = vm.uiState.value.podcastDetailState.detail!!.episodes.first { it.uuid == "ep-10" }
            vm.openEpisodeDetail(ep10)
            advanceUntilIdle()
            network.setState(isConnected = false, isUnmeteredWifi = false)
            failMetadata = true
            h.syncCoordinator.clearPodcastDetailCache()

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-full"), vm.uiState.value.route)
            assertEquals(12, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
            assertEquals(metaCallsAfterInitial, h.api.metadataCalls.size)
            assertEquals(userCallsAfterInitial, h.api.userEpisodesCalls.size)

            vm.openEpisodeDetail(ep10)
            advanceUntilIdle()
            vm.openPodcastDetail("pod-full")
            advanceUntilIdle()
            assertEquals(12, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
            assertEquals(metaCallsAfterInitial, h.api.metadataCalls.size)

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
                replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-sort", "Sort Show", "Host")))
            }
            val h = createPodcastsViewModelHarness(testDispatcher, localStore = localStore)
            val vm = h.vm
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.podcastMetadataByUuid["pod-sort"] = PodcastCacheInfoDto(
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
            h.api.userEpisodesResponseByPodcast["pod-sort"] = PodcastEpisodesResponse(
                episodesSortOrder = PodcastEpisodesSortOrder.DATE_OLDEST.code,
            )
            advanceUntilIdle()

            vm.openPodcastDetail("pod-sort")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.podcastDetailState.newestFirst)
            assertEquals(listOf("ep-new-a", "ep-new-b", "ep-mid", "ep-old"), vm.uiState.value.podcastDetailState.detail!!.episodes.map { it.uuid })

            vm.togglePodcastDetailSortOrder()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.newestFirst)
            assertEquals(listOf("ep-old", "ep-mid", "ep-new-a", "ep-new-b"), vm.uiState.value.podcastDetailState.detail!!.episodes.map { it.uuid })

            val oldestEp = vm.uiState.value.podcastDetailState.detail!!.episodes.first()
            vm.onMarkCandidatePlayed(oldestEp.toQueueCandidate())
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.newestFirst)
            assertEquals(EpisodePlayingStatus.COMPLETED.code, vm.uiState.value.podcastDetailState.detail!!.episodes.first().playingStatus)

            vm.openEpisodeDetail(oldestEp)
            advanceUntilIdle()
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.newestFirst)

            vm.togglePodcastDetailSortOrder()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.podcastDetailState.newestFirst)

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
                replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-cache-clear", "Cache Clear Show", "Host")))
                replaceFeed(
                    listOf(
                        makeFeedEpisode("ep-8", podcastUuid = "pod-cache-clear", publishedIso = "2026-12-08T10:00:00Z"),
                        makeFeedEpisode("ep-7", podcastUuid = "pod-cache-clear", publishedIso = "2026-12-07T10:00:00Z"),
                    ),
                )
            }
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                localStore = localStore,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.podcastMetadataByUuid["pod-cache-clear"] = PodcastCacheInfoDto(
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
            val vm = h.vm
            advanceUntilIdle()

            vm.openPodcastDetail("pod-cache-clear")
            advanceUntilIdle()
            assertEquals(8, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
            val ep3 = vm.uiState.value.podcastDetailState.detail!!.episodes.first { it.uuid == "ep-3" }
            val metaCallsAfterOpen = h.api.metadataCalls.size
            val userCallsAfterOpen = h.api.userEpisodesCalls.size

            vm.openEpisodeDetail(ep3)
            advanceUntilIdle()
            h.syncCoordinator.clearPodcastDetailCache()
            vm.onMarkCandidatePlayed(ep3.toQueueCandidate())
            advanceUntilIdle()

            assertTrue(vm.navigateBack())
            advanceUntilIdle()

            val detailAfterBack = vm.uiState.value.podcastDetailState.detail!!
            assertEquals(AppRoute.PodcastDetail("pod-cache-clear"), vm.uiState.value.route)
            assertEquals(8, detailAfterBack.episodes.size)
            assertFalse(detailAfterBack.isFromOfflineFallback)
            val updatedEp3 = detailAfterBack.episodes.first { it.uuid == "ep-3" }
            assertEquals(EpisodePlayingStatus.COMPLETED.code, updatedEp3.playingStatus)
            assertEquals(1_800_000L, updatedEp3.playedUpToMs)
            assertEquals(metaCallsAfterOpen, h.api.metadataCalls.size)
            assertEquals(userCallsAfterOpen, h.api.userEpisodesCalls.size)

            val ep2 = detailAfterBack.episodes.first { it.uuid == "ep-2" }
            vm.onMarkCandidatePlayed(ep2.toQueueCandidate())
            advanceUntilIdle()
            assertEquals(EpisodePlayingStatus.COMPLETED.code, vm.uiState.value.podcastDetailState.detail!!.episodes.first { it.uuid == "ep-2" }.playingStatus)
            assertEquals(metaCallsAfterOpen, h.api.metadataCalls.size)
        }

    @Test
    fun `navigateBack from EpisodeDetail during in-flight refreshPodcastDetail clears isLoading to false`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-refresh-back", "Refresh Show", "Host")))
            }
            val h = createPodcastsViewModelHarness(testDispatcher, localStore = localStore)
            val vm = h.vm
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            val catalog = PodcastCacheInfoDto(
                uuid = "pod-refresh-back",
                title = "Refresh Show",
                author = "Host",
                episodes = (1..4).map { idx ->
                    PodcastCacheEpisodeDto("ep-r-$idx", title = "Refresh Ep $idx", url = "https://cdn.example.com/r-$idx.mp3", published = "2026-12-0${idx}T10:00:00Z", duration = 1200.0)
                },
            )
            var gateNextMetadata: CompletableDeferred<PodcastCacheInfoDto?>? = null
            h.api.onFetchPodcastMetadata = { _, _ -> gateNextMetadata?.await() ?: catalog }
            advanceUntilIdle()

            vm.openPodcastDetail("pod-refresh-back")
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.isLoading)
            assertEquals(4, vm.uiState.value.podcastDetailState.detail?.episodes?.size)

            val refreshGate = CompletableDeferred<PodcastCacheInfoDto?>()
            gateNextMetadata = refreshGate
            vm.refreshPodcastDetail("pod-refresh-back")
            testScheduler.runCurrent()
            assertTrue(vm.uiState.value.podcastDetailState.isLoading)

            val ep1 = vm.uiState.value.podcastDetailState.detail!!.episodes.first()
            vm.openEpisodeDetail(ep1)
            testScheduler.runCurrent()
            assertTrue(vm.navigateBack())
            advanceUntilIdle()

            assertEquals(AppRoute.PodcastDetail("pod-refresh-back"), vm.uiState.value.route)
            assertFalse(vm.uiState.value.podcastDetailState.isLoading)
            assertEquals(4, vm.uiState.value.podcastDetailState.detail?.episodes?.size)
        }

    @Test
    fun `navigateBack resolves revealed EpisodeDetail candidate before clearing PodcastDetail state`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-a", "Show A", "Host A")))
            }
            val h = createPodcastsViewModelHarness(testDispatcher, localStore = localStore)
            val vm = h.vm
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.onFetchPodcastMetadata = { _, _ ->
                PodcastCacheInfoDto(
                    uuid = "pod-a",
                    title = "Show A",
                    author = "Host A",
                    episodes = listOf(
                        PodcastCacheEpisodeDto("ep-1", title = "Episode One", url = "https://cdn.example.com/ep-1.mp3", published = "2026-12-01T10:00:00Z", duration = 1200.0),
                        PodcastCacheEpisodeDto("ep-2", title = "Episode Two", url = "https://cdn.example.com/ep-2.mp3", published = "2026-12-02T10:00:00Z", duration = 1500.0),
                    ),
                )
            }
            advanceUntilIdle()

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
            assertEquals("ep-1", vm.uiState.value.episodeDetailState.episodeUuid)

            vm.openPodcastDetail("pod-a")
            advanceUntilIdle()
            val ep2 = vm.uiState.value.podcastDetailState.detail!!.episodes.first { it.uuid == "ep-2" }
            vm.openEpisodeDetail(ep2)
            advanceUntilIdle()
            assertEquals("ep-2", vm.uiState.value.episodeDetailState.episodeUuid)

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.PodcastDetail("pod-a"), vm.uiState.value.route)

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.EpisodeDetail("ep-1", "pod-a"), vm.uiState.value.route)
            assertEquals("ep-1", vm.uiState.value.episodeDetailState.episodeUuid)
            assertEquals("Episode One", vm.uiState.value.episodeDetailState.episodeTitle)
        }

    @Test
    fun `openPodcastDetail renders cached SQLite catalog without isLoading flash, invokes artworkRevalidator, and updates on SWR`() =
        runTest(testDispatcher) {
            var nowMs = 10_000L
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(listOf(SubscribedPodcastEntity("pod-swr-vm", "Subscribed Title", "Host")))
                replacePodcastCatalog(
                    catalog = PodcastCatalogEntity(
                        podcastUuid = "pod-swr-vm",
                        title = "Cached Show",
                        author = "Cached Host",
                        artworkUrl = "https://cdn.example.com/pod-swr-vm.jpg",
                        latestEpisodeEpochMs = 2_000L,
                        catalogEtag = "\"v1\"",
                        catalogFetchedAtMs = nowMs,
                        userStateFetchedAtMs = nowMs,
                    ),
                    episodes = listOf(
                        PodcastEpisodeEntity("ep-1", "pod-swr-vm", "Episode One", "https://cdn.example.com/1.mp3", "2026-12-01T10:00:00Z", 1_000L, 1200L),
                    ),
                )
            }
            val swrGate = CompletableDeferred<ConditionalFetchResult<PodcastCacheInfoDto>>()
            val revalidatorCalls = mutableListOf<Triple<String, String?, Boolean>>()
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                localStore = localStore,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                clockMs = { nowMs },
                artworkRevalidator = { podUuid, fallbackUrl, force ->
                    revalidatorCalls += Triple(podUuid, fallbackUrl, force)
                    false
                },
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.onFetchPodcastMetadataConditional = { _, _, _ -> swrGate.await() }
            val vm = h.vm
            advanceUntilIdle()

            val loadingObservations = mutableListOf<Boolean>()
            val loadingJob = launch(testDispatcher) {
                vm.uiState.collect { st ->
                    if (st.podcastDetailState.podcastUuid == "pod-swr-vm") {
                        loadingObservations += st.podcastDetailState.isLoading
                    }
                }
            }

            nowMs += SyncCoordinator.DISK_PODCAST_CATALOG_SWR_MS + 1_000L
            vm.openPodcastDetail("pod-swr-vm")
            testScheduler.runCurrent()
            assertFalse("Cached show must render immediately without spinner", vm.uiState.value.podcastDetailState.isLoading)
            assertEquals("Cached Show", vm.uiState.value.podcastDetailState.detail?.title)
            assertEquals(listOf(Triple("pod-swr-vm", "https://cdn.example.com/pod-swr-vm.jpg", false)), revalidatorCalls)

            swrGate.complete(
                ConditionalFetchResult.Modified(
                    value = PodcastCacheInfoDto(
                        uuid = "pod-swr-vm",
                        title = "Updated Show",
                        episodes = listOf(
                            PodcastCacheEpisodeDto("ep-1", title = "Episode One", url = "https://cdn.example.com/1.mp3", published = "2026-12-01T10:00:00Z", duration = 1200.0),
                            PodcastCacheEpisodeDto("ep-2", title = "Episode Two", url = "https://cdn.example.com/2.mp3", published = "2026-12-02T10:00:00Z", duration = 1500.0),
                        ),
                    ),
                    etag = "\"v2\"",
                ),
            )
            advanceUntilIdle()

            assertTrue("Silent SWR must never emit isLoading = true", loadingObservations.none { it })
            assertEquals("Updated Show", vm.uiState.value.podcastDetailState.detail?.title)
            assertEquals(listOf("ep-2", "ep-1"), vm.uiState.value.podcastDetailState.detail?.episodes?.map { it.uuid })
            loadingJob.cancel()
        }

    @Test
    fun `refreshPodcastDetail triggers forced artworkRevalidator alongside episode refresh`() =
        runTest(testDispatcher) {
            val localStore = InMemoryPodcastLocalStore().apply {
                replaceSubscribedPodcasts(
                    listOf(SubscribedPodcastEntity("pod-refresh-art", "Refresh Art Show", "Host", thumbnailUrl = "https://cdn.example.com/pod-refresh-art.jpg")),
                )
            }
            val revalidatorCalls = mutableListOf<Triple<String, String?, Boolean>>()
            lateinit var h: com.epod.podcasts.testutil.PodcastsViewModelHarness
            h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                localStore = localStore,
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                artworkRevalidator = { podUuid, fallbackUrl, force ->
                    revalidatorCalls += Triple(podUuid, fallbackUrl, force)
                    if (force) {
                        h.artworkVersionFlow.update { it + 1L }
                        true
                    } else {
                        false
                    }
                },
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.podcastMetadataByUuid["pod-refresh-art"] = PodcastCacheInfoDto(
                uuid = "pod-refresh-art",
                title = "Refresh Art Show",
                author = "Host",
                episodes = listOf(PodcastCacheEpisodeDto("ep-ra-1", title = "Episode 1", url = "https://cdn.example.com/ra1.mp3", published = "2026-12-01T10:00:00Z", duration = 1200.0)),
            )
            val vm = h.vm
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
                        PodcastEpisodeEntity("ep-c1", "pod-cached", "Cached Ep 1", "", "2026-12-01T10:00:00Z", parsePublishedEpochMs("2026-12-01T10:00:00Z"), 1200L),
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
            val network = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true))
            val syncHarness = createSyncCoordinatorHarness(
                dispatcher = testDispatcher,
                localStore = baseStore,
                localStoreForCoordinator = gatedStore,
                network = network,
                clockMs = { 1_000_500L },
                attachBridge = false,
            )
            syncHarness.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            syncHarness.api.podcastMetadataByUuid["pod-uncached"] = PodcastCacheInfoDto(
                uuid = "pod-uncached",
                title = "Uncached Show",
                author = "Host B",
                episodes = listOf(
                    PodcastCacheEpisodeDto("ep-u1", title = "Uncached Ep 1", url = "https://cdn.example.com/u1.mp3", published = "2026-12-02T10:00:00Z", duration = 1500.0),
                ),
            )
            val player = FakePlayerController(syncHarness.coordinator, syncHarness.prefs)
            val vm = PodcastsViewModel(
                authStore = syncHarness.authStore,
                appPreferences = syncHarness.prefs,
                syncCoordinator = syncHarness.coordinator,
                downloadController = syncHarness.downloads,
                chapterExtractor = com.epod.podcasts.data.media.ChapterExtractor(api = syncHarness.api, localStore = gatedStore, ioDispatcher = testDispatcher),
                playerController = player,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
                networkMonitor = network,
            )
            advanceUntilIdle()

            val observedDetailStates = mutableListOf<PodcastDetailUiState>()
            val collectJob = launch(testDispatcher) {
                vm.uiState.collect { observedDetailStates += it.podcastDetailState }
            }
            runCurrent()

            val cachedGate = CompletableDeferred<Unit>()
            catalogReadGate = cachedGate
            vm.openPodcastDetail("pod-cached")
            runCurrent()

            val pendingCachedState = vm.uiState.value.podcastDetailState
            assertEquals("pod-cached", pendingCachedState.podcastUuid)
            assertFalse(pendingCachedState.isLoading)
            assertTrue(pendingCachedState.isResolvingInitialDetail)

            cachedGate.complete(Unit)
            advanceUntilIdle()
            assertFalse(vm.uiState.value.podcastDetailState.isResolvingInitialDetail)
            assertEquals(listOf("ep-c1"), vm.uiState.value.podcastDetailState.detail?.episodes?.map { it.uuid })

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            val uncachedGate = CompletableDeferred<Unit>()
            catalogReadGate = uncachedGate
            vm.openPodcastDetail("pod-uncached")
            runCurrent()

            assertTrue(vm.uiState.value.podcastDetailState.isResolvingInitialDetail)
            assertFalse(vm.uiState.value.podcastDetailState.isLoading)

            uncachedGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("ep-u1"), vm.uiState.value.podcastDetailState.detail?.episodes?.map { it.uuid })

            val falseEmptyStates = observedDetailStates.filter { st ->
                st.podcastUuid != null &&
                    st.detail?.episodes.isNullOrEmpty() &&
                    !st.isLoading &&
                    !st.isResolvingInitialDetail &&
                    st.errorMessage == null
            }
            assertTrue("Must never emit false empty state while resolving detail", falseEmptyStates.isEmpty())
            collectJob.cancel()
        }
}
