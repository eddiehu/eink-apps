package com.epod.podcasts.ui

import android.graphics.Bitmap
import com.epod.eink.system.NetworkState
import com.epod.eink.test.allocateTestBitmap
import com.epod.eink.testutil.FakeNetworkMonitor
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.NewReleaseEpisodeDto
import com.epod.podcasts.api.PodcastIndexChapterDto
import com.epod.podcasts.api.ShowNotesEpisodeDto
import com.epod.podcasts.api.ShowNotesPodcastDto
import com.epod.podcasts.api.ShowNotesResponse
import com.epod.podcasts.api.UpNextSyncResult
import com.epod.podcasts.api.UserPodcastEpisodeDto
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.shouldPollPlaybackPosition
import com.epod.podcasts.testutil.InMemoryAppPreferences
import com.epod.podcasts.testutil.InMemoryPodcastLocalStore
import com.epod.podcasts.testutil.createPodcastsViewModelHarness
import com.epod.podcasts.testutil.drainTasks
import com.epod.podcasts.testutil.makeFeedEpisode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.QueuedEpisodeEntity

@OptIn(ExperimentalCoroutinesApi::class)
class PodcastsViewModelQueueAndPlaybackTest {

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
    fun `bottom bar transitions Default to SpeedStrip to Default and updates speed`() = runTest(testDispatcher) {
        val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        val vm = h.vm
        val player = h.player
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
        val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1, ep2))
        val vm = h.vm
        val player = h.player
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
        val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1, ep2))
        val vm = h.vm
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
    fun `auto-loads chapters and show notes on startup and timestamp seek returns to NowPlaying`() = runTest(testDispatcher) {
        val ep1 = sampleEpisode("ep-1", 0)
        val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1))
        val vm = h.vm
        val api = h.api
        val player = h.player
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
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(downloadingHead, downloadingSecond))
            val vm = h.vm
            advanceUntilIdle()

            assertEquals(0, vm.uiState.value.queue[0].downloadProgressPct)
            assertEquals(75, vm.uiState.value.queue[1].downloadProgressPct)
            assertEquals(0, vm.uiState.value.nowPlayingEpisode?.downloadProgressPct)
        }

    @Test
    fun `uiState isSyncing reflects SyncCoordinator syncStatusFlow during active sync`() = runTest(testDispatcher) {
        val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(sampleEpisode("ep-1", 0)))
        val vm = h.vm
        val api = h.api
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

            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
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
            val vm = h.vm
            val player = h.player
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
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1, ep2))
            val vm = h.vm
            val api = h.api
            val player = h.player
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

            assertEquals("Ep1 Ch1", vm.uiState.value.notesState.chapters.single().title)
            player.onActiveEpisodeChanged(ep2, autoPlay = true)
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            assertEquals("ep-2", vm.uiState.value.notesState.episodeUuid)
            assertEquals("Ep2 Ch1", vm.uiState.value.notesState.chapters.single().title)

            vm.openDescription()
            advanceUntilIdle()
            assertEquals(AppRoute.Description("ep-2"), vm.uiState.value.route)
            assertEquals("Notes Two", vm.uiState.value.notesState.showNotes.plainText)

            player.onActiveEpisodeChanged(ep1, autoPlay = true)
            advanceUntilIdle()
            assertEquals(AppRoute.Description("ep-1"), vm.uiState.value.route)
            assertEquals("ep-1", vm.uiState.value.notesState.episodeUuid)
            assertEquals("Notes One", vm.uiState.value.notesState.showNotes.plainText)

            vm.openChapters()
            advanceUntilIdle()
            assertEquals(AppRoute.Chapters("ep-1"), vm.uiState.value.route)
            player.onActiveEpisodeChanged(ep2, autoPlay = true)
            advanceUntilIdle()
            assertEquals(AppRoute.Chapters("ep-2"), vm.uiState.value.route)
            assertEquals("Ep2 Ch1", vm.uiState.value.notesState.chapters.single().title)

            player.onActiveEpisodeChanged(null, autoPlay = false)
            vm.signOut()
            advanceUntilIdle()
            assertEquals(AppRoute.Login, vm.uiState.value.route)
        }

    @Test
    fun `active episode cleared to null while Chapters or Description open exits to Queue when still logged in`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-1", 0, title = "Episode One")
            val localStore = com.epod.podcasts.testutil.InMemoryPodcastLocalStore()
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep1),
                localStore = localStore,
            )
            val vm = h.vm
            val player = h.player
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
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1))
            val vm = h.vm
            advanceUntilIdle()

            vm.openChapters()
            advanceUntilIdle()
            assertEquals(AppRoute.Chapters("ep-1"), vm.uiState.value.route)

            vm.collapsePlayerSheet()
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)

            vm.openNowPlaying()
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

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
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1))
            val vm = h.vm
            val api = h.api
            val player = h.player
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

            player.seekTo(10_000L)
            vm.skipToPreviousChapter()
            assertEquals(0L, player.playbackStateFlow.value.positionMs)

            vm.skipToNextChapter()
            assertEquals(30_000L, player.playbackStateFlow.value.positionMs)

            player.seekTo(31_500L)
            vm.skipToPreviousChapter()
            assertEquals(0L, player.playbackStateFlow.value.positionMs)

            vm.skipToNextChapter()
            assertEquals(30_000L, player.playbackStateFlow.value.positionMs)
            vm.skipToNextChapter()
            assertEquals(120_000L, player.playbackStateFlow.value.positionMs)
            vm.skipToNextChapter()
            assertEquals(300_000L, player.playbackStateFlow.value.positionMs)

            player.seekTo(315_000L)
            vm.skipToNextChapter()
            assertEquals(315_000L, player.playbackStateFlow.value.positionMs)

            vm.skipToPreviousChapter()
            assertEquals(300_000L, player.playbackStateFlow.value.positionMs)

            player.seekTo(302_000L)
            vm.skipToPreviousChapter()
            assertEquals(120_000L, player.playbackStateFlow.value.positionMs)
        }

    @Test
    fun `navigateBack full route and topBarMode matrix plus index-0 click resume`() =
        runTest(testDispatcher) {
            val loggedOutH = createPodcastsViewModelHarness(testDispatcher, loggedIn = false)
            advanceUntilIdle()
            assertEquals(AppRoute.Login, loggedOutH.vm.uiState.value.route)
            assertFalse(loggedOutH.vm.navigateBack())

            val ep1 = sampleEpisode("ep-1", 0)
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1))
            val vm = h.vm
            val player = h.player
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

            vm.onSpeedButtonClicked()
            advanceUntilIdle()
            assertEquals(NowPlayingTopBarMode.SpeedStrip, vm.uiState.value.topBarMode)
            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(NowPlayingTopBarMode.Default, vm.uiState.value.topBarMode)
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)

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

            assertTrue(vm.navigateBack())
            advanceUntilIdle()
            assertEquals(AppRoute.Queue, vm.uiState.value.route)
            assertFalse(vm.navigateBack())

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
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1, ep2))
            val vm = h.vm
            val player = h.player
            advanceUntilIdle()

            player.pause()
            advanceUntilIdle()
            assertFalse(player.playbackStateFlow.value.isPlaying)

            vm.onMarkPlayedClicked()
            vm.onConfirmMarkPlayed()
            advanceUntilIdle()
            assertEquals(listOf("ep-2"), vm.uiState.value.queue.map { it.uuid })
            assertEquals("ep-2", player.playbackStateFlow.value.episodeUuid)
            assertFalse(player.playbackStateFlow.value.isPlaying)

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
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1))
            val vm = h.vm
            val player = h.player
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
            val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep1))
            val vm = h.vm
            val api = h.api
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
    fun `toggling nonEInkMode reloads active podcast artwork in new mode`() = runTest(testDispatcher) {
        val ep1 = sampleEpisode("ep-1", 0, podcastUuid = "pod-color-1")
        val prefs = InMemoryAppPreferences()
        val monoBmp = allocateTestBitmap()
        val colorBmp = allocateTestBitmap()
        val loadModes = mutableListOf<Boolean>()
        val h = createPodcastsViewModelHarness(
            dispatcher = testDispatcher,
            initialQueue = listOf(ep1),
            prefs = prefs,
            cachedArtworkLookup = { null },
            artworkLoader = { _, _ ->
                val isColor = prefs.nonEInkModeFlow.value
                loadModes.add(isColor)
                if (isColor) colorBmp else monoBmp
            },
        )
        val vm = h.vm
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
        val recoveredBmp = allocateTestBitmap()
        val requestedUrls = mutableListOf<String?>()
        val h = createPodcastsViewModelHarness(
            dispatcher = testDispatcher,
            initialQueue = listOf(epWithoutArt),
            artworkLoader = { _, fallbackUrl ->
                requestedUrls.add(fallbackUrl)
                if (fallbackUrl != null) recoveredBmp else null
            },
        )
        val vm = h.vm
        advanceUntilIdle()

        assertEquals(listOf<String?>(null), requestedUrls)
        assertNull(vm.artworkBitmapFlow.value)

        h.localStore.replaceQueue(listOf(epWithoutArt.copy(artworkUrl = "https://cdn.example.com/art.jpg")))
        testScheduler.runCurrent()
        advanceUntilIdle()

        assertEquals(listOf(null, "https://cdn.example.com/art.jpg"), requestedUrls)
        assertTrue(vm.artworkBitmapFlow.value === recoveredBmp)
    }

    @Test
    fun `index-0 progress and download updates do not emit redundant uiState, foreground hooks sync, and pre-roll skips to prior chapter`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-guard-0", 0, podcastUuid = "pod-guard").copy(durationSec = 600L)
            val ep1 = sampleEpisode("ep-guard-1", 1, podcastUuid = "pod-guard")
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep0, ep1),
                prefs = InMemoryAppPreferences(upNextServerModified = 100L),
            )
            val vm = h.vm
            val api = h.api.apply {
                onSyncUpNext = { UpNextSyncResult.NotModified }
            }
            val localStore = h.localStore
            val playerController = h.player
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
            assertEquals("Index-0 checkpoint/download mutation must emit 0 extra uiState updates", baselineEmissions, emissions)
            countJob.cancel()

            // 2. onForegroundStart & onBackgroundPollSync trigger sync when logged in
            val callsBefore = api.upNextRequests.size
            vm.onForegroundStart()
            testScheduler.runCurrent()
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertTrue("Expected onForegroundStart to trigger syncUpNext", api.upNextRequests.size > callsBefore)

            val callsAfterFg = api.upNextRequests.size
            vm.onBackgroundPollSync()
            testScheduler.runCurrent()
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertTrue("Expected onBackgroundPollSync to trigger syncUpNext", api.upNextRequests.size > callsAfterFg)

            // 3. <=3s pre-roll skipToPreviousChapter jumps to previous chapter; >3s restarts current chapter
            val ch1 = ChapterEntity("ep-guard-0", 0, 0L, 60_000L, "Intro", null, ChapterSource.EMBEDDED_ID3)
            val ch2 = ChapterEntity("ep-guard-0", 1, 60_000L, 180_000L, "Topic", null, ChapterSource.EMBEDDED_ID3)
            localStore.replaceChapters("ep-guard-0", listOf(ch1, ch2))
            vm.loadNotesAndChapters(ep0)
            advanceUntilIdle()

            playerController.seekTo(62_000L)
            vm.skipToPreviousChapter()
            advanceUntilIdle()
            assertEquals(0L, playerController.playbackStateFlow.value.positionMs)

            playerController.seekTo(70_000L)
            vm.skipToPreviousChapter()
            advanceUntilIdle()
            assertEquals(60_000L, playerController.playbackStateFlow.value.positionMs)

            // 4. shouldPollPlaybackPosition helper checks screen interactivity and active route
            assertFalse(shouldPollPlaybackPosition(isScreenInteractive = false, route = AppRoute.NowPlaying, hasActiveChapters = true))
            assertTrue(shouldPollPlaybackPosition(isScreenInteractive = true, route = AppRoute.NowPlaying, hasActiveChapters = false))
            assertFalse(shouldPollPlaybackPosition(isScreenInteractive = true, route = AppRoute.Chapters("ep-guard-0"), hasActiveChapters = false))
            assertTrue(shouldPollPlaybackPosition(isScreenInteractive = true, route = AppRoute.Chapters("ep-guard-0"), hasActiveChapters = true))
            assertFalse(shouldPollPlaybackPosition(isScreenInteractive = true, route = AppRoute.Queue, hasActiveChapters = true))
        }

    @Test
    fun `home tab lifecycle, feed and queue action mutations, actionToastEvents, and feed+queue 15s emission guard`() =
        runTest(testDispatcher) {
            val ep0 = sampleEpisode("ep-0", 0)
            val ep1 = sampleEpisode("ep-1", 1)
            val feed0 = makeFeedEpisode(uuid = "ep-0", podcastUuid = "pod-1", durationSec = 2400L)
            val feedNew = makeFeedEpisode(uuid = "feed-new", podcastUuid = "pod-2", durationSec = 1500L)

            val localStore = com.epod.podcasts.testutil.InMemoryPodcastLocalStore().apply {
                replaceFeed(listOf(feedNew, feed0))
            }
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep0, ep1),
                localStore = localStore,
            )
            val vm = h.vm
            val api = h.api
            val player = h.player
            api.newReleases = listOf(
                NewReleaseEpisodeDto(uuid = "feed-new", podcastUuid = "pod-2", podcastTitle = "Pod Two", title = "Feed New"),
                NewReleaseEpisodeDto(uuid = "ep-0", podcastUuid = "pod-1", podcastTitle = "Pod One", title = "Ep 0"),
            )
            advanceUntilIdle()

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

            val toasts = mutableListOf<String>()
            val toastJob = backgroundScope.launch {
                vm.actionToastEvents.collect { toasts += it }
            }
            testScheduler.runCurrent()

            vm.onPlayUpNextNext(ep1)
            advanceUntilIdle()
            assertTrue(toasts.isEmpty())

            vm.onPlayFeedNext(feedNew)
            advanceUntilIdle()
            assertEquals(listOf("ep-0", "feed-new", "ep-1"), vm.uiState.value.queue.map { it.uuid })
            assertEquals(listOf("Added to Play Next"), toasts)

            vm.onPlayUpNextLast(ep1)
            advanceUntilIdle()
            assertEquals(1, toasts.size)

            vm.onPlayFeedLast(feedNew)
            advanceUntilIdle()
            assertEquals(listOf("ep-0", "ep-1", "feed-new"), vm.uiState.value.queue.map { it.uuid })
            assertEquals(listOf("Added to Play Next", "Added to Play Last"), toasts)

            vm.onPlayUpNextNext(vm.uiState.value.queue.first { q -> q.uuid == "feed-new" })
            advanceUntilIdle()
            assertEquals(listOf("ep-0", "feed-new", "ep-1"), vm.uiState.value.queue.map { it.uuid })
            assertEquals("Moved to Play Next", toasts.last())

            vm.onRemoveFromUpNext(vm.uiState.value.queue.first { it.uuid == "feed-new" })
            advanceUntilIdle()
            assertEquals(listOf("ep-0", "ep-1"), vm.uiState.value.queue.map { it.uuid })
            assertEquals("Removed from Up Next", toasts.last())

            vm.onPlayFeedEpisodeNow(feedNew)
            advanceUntilIdle()
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            assertEquals("feed-new", vm.uiState.value.queue.first().uuid)
            assertTrue(player.playbackStateFlow.value.isPlaying)
            toastJob.cancel()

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
            val localStore = com.epod.podcasts.testutil.InMemoryPodcastLocalStore().apply {
                replaceQueue(listOf(ep0))
                replaceFeed(listOf(feedEp0))
            }
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep0),
                localStore = localStore,
            )
            val vm = h.vm
            val player = h.player
            player.pause()
            advanceUntilIdle()

            player.playFeedEpisodeCallCount = 0
            vm.onPlayFeedEpisodeNow(feedEp0)
            advanceUntilIdle()

            assertEquals(1, player.playFeedEpisodeCallCount)
            assertTrue(player.playbackStateFlow.value.isPlaying)
            assertEquals(AppRoute.NowPlaying, vm.uiState.value.route)
            assertEquals(120_000L, localStore.getQueue().first().playedUpToMs)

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
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep),
                networkMonitor = network,
                artworkLoader = { _, _ ->
                    loadCount++
                    if (returnArt) bmp else null
                },
            )
            val vm = h.vm
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            advanceUntilIdle()
            assertEquals(1, loadCount)
            assertNull(vm.artworkBitmapFlow.value)

            network.setState(isConnected = true)
            advanceUntilIdle()
            assertTrue(loadCount >= 2)
            assertNull(vm.artworkBitmapFlow.value)

            val countBeforeOpen = loadCount
            vm.openNowPlaying()
            advanceUntilIdle()
            assertEquals(countBeforeOpen + 1, loadCount)

            val countBeforeFg = loadCount
            vm.onForegroundStart()
            advanceUntilIdle()
            assertTrue(loadCount > countBeforeFg)

            returnArt = true
            val countBeforeSync = loadCount
            vm.syncNow()
            advanceUntilIdle()
            assertEquals(countBeforeSync + 1, loadCount)
            assertTrue(vm.artworkBitmapFlow.value === bmp)

            val loadedCount = loadCount
            network.setState(isConnected = false)
            network.setState(isConnected = true)
            vm.onForegroundStart()
            vm.syncNow()
            vm.openNowPlaying()
            advanceUntilIdle()
            assertEquals(loadedCount, loadCount)

            // Mismatched queueHead must not leak its artworkUrl onto playbackState's podcastUuid
            val recordedFallbacks = mutableListOf<String?>()
            val mismatchedStore = com.epod.podcasts.testutil.InMemoryPodcastLocalStore().apply {
                replaceQueue(
                    listOf(
                        sampleEpisode("ep-other", 0, podcastUuid = "pod-other")
                            .copy(artworkUrl = "https://wrong.example.com/other.jpg"),
                    ),
                )
            }
            val h2 = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                localStore = mismatchedStore,
                artworkLoader = { _, fallbackUrl ->
                    recordedFallbacks.add(fallbackUrl)
                    null
                },
            )
            h2.player.onActiveEpisodeChanged(
                sampleEpisode("ep-active", 0, podcastUuid = "pod-active"),
                autoPlay = false,
            )
            advanceUntilIdle()
            // Initial load (before onActiveEpisodeChanged) used pod-other's fallback, then pod-active receives null
            assertEquals(null, recordedFallbacks.last())
        }

    @Test
    fun `missing artwork retries independently when syncCoordinator syncStatusFlow emits Synced`() =
        runTest(testDispatcher) {
            val ep = sampleEpisode("ep-art-synced", 0, podcastUuid = "pod-synced-retry")
            val bmp = allocateTestBitmap()
            var returnArt = false
            var loadCount = 0
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
                artworkLoader = { _, _ ->
                    loadCount++
                    if (returnArt) bmp else null
                },
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            advanceUntilIdle()
            assertEquals(1, loadCount)
            assertNull(h.vm.artworkBitmapFlow.value)

            returnArt = true
            h.syncCoordinator.syncNow(silent = true, forceFeed = true).getOrThrow()
            advanceUntilIdle()
            assertEquals(2, loadCount)
            assertTrue(h.vm.artworkBitmapFlow.value === bmp)
        }

    @Test
    fun `onForegroundStart forces episode reconcile on 304 within TTL while onBackgroundPollSync skips it`() =
        runTest(testDispatcher) {
            var nowMs = 1_000_000L
            val ep0 = sampleEpisode("ep-fg-0", 0, podcastUuid = "pod-fg")
            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep0),
                prefs = InMemoryAppPreferences(upNextServerModified = 100L, sessionOwnerUserUuid = "user-1"),
                clockMs = { nowMs },
            )
            h.api.onSyncUpNext = { UpNextSyncResult.NotModified }
            h.api.userEpisodesByPodcast["pod-fg"] = listOf(
                UserPodcastEpisodeDto("ep-fg-0", duration = 1800.0, playedUpTo = 30.0, playingStatus = EpisodePlayingStatus.IN_PROGRESS.code),
            )
            advanceUntilIdle()

            h.syncCoordinator.syncNow(silent = true).getOrThrow()
            advanceUntilIdle()
            val fetchesAfterInitial = h.api.userEpisodesCalls.size

            nowMs += 60_000L
            h.vm.onBackgroundPollSync()
            advanceUntilIdle()
            assertEquals(fetchesAfterInitial, h.api.userEpisodesCalls.size)

            h.vm.onForegroundStart()
            advanceUntilIdle()
            assertEquals(fetchesAfterInitial + 1, h.api.userEpisodesCalls.size)
        }

    @Test
    fun `onMoveUpNextEpisodeBy and onReorderUpNext mutate queue cleanly`() = runTest(testDispatcher) {
        val ep0 = sampleEpisode("ep-0", 0)
        val ep1 = sampleEpisode("ep-1", 1)
        val ep2 = sampleEpisode("ep-2", 2)
        val ep3 = sampleEpisode("ep-3", 3)
        val h = createPodcastsViewModelHarness(testDispatcher, initialQueue = listOf(ep0, ep1, ep2, ep3))
        val vm = h.vm
        advanceUntilIdle()

        vm.onMoveUpNextEpisodeBy(ep1, 1)
        advanceUntilIdle()
        assertEquals(listOf("ep-0", "ep-2", "ep-1", "ep-3"), vm.uiState.value.queue.map { it.uuid })

        vm.onReorderUpNext(listOf("ep-3", "ep-1", "ep-2"), expectedHeadUuid = "ep-0")
        advanceUntilIdle()
        assertEquals(listOf("ep-0", "ep-3", "ep-1", "ep-2"), vm.uiState.value.queue.map { it.uuid })
    }

    @Test
    fun `artworkVersionFlow increments update uiState artworkVersion and reload NowPlaying artwork without revalidation loop`() =
        runTest(testDispatcher) {
            val ep1 = sampleEpisode("ep-np-1", 0, podcastUuid = "pod-np-1")
                .copy(artworkUrl = "https://cdn.example.com/pod-np-1.jpg")
            val ep2 = sampleEpisode("ep-np-2", 1, podcastUuid = "pod-np-2")
                .copy(artworkUrl = "https://cdn.example.com/pod-np-2.jpg")
            val bmp1 = allocateTestBitmap()
            val bmp1Updated = allocateTestBitmap()
            val bmp2 = allocateTestBitmap()
            var cachedLookupReturnsBmp1 = true
            var loaderReturnsUpdated = false
            val artworkVersionFlow = MutableStateFlow(0L)
            val revalidatorCalls = mutableListOf<Triple<String, String?, Boolean>>()

            val h = createPodcastsViewModelHarness(
                dispatcher = testDispatcher,
                initialQueue = listOf(ep1, ep2),
                networkMonitor = FakeNetworkMonitor(NetworkState(isConnected = true, isUnmeteredWifi = true)),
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
                artworkVersionFlow = artworkVersionFlow,
                artworkRevalidator = { podUuid, fallbackUrl, force ->
                    revalidatorCalls += Triple(podUuid, fallbackUrl, force)
                    false
                },
            )
            val vm = h.vm
            advanceUntilIdle()

            assertEquals(0L, vm.uiState.value.artworkVersion)
            assertTrue(vm.artworkBitmapFlow.value === bmp1)
            assertEquals(
                listOf(Triple("pod-np-1", "https://cdn.example.com/pod-np-1.jpg", false)),
                revalidatorCalls,
            )

            cachedLookupReturnsBmp1 = false
            loaderReturnsUpdated = true
            artworkVersionFlow.value = 1L
            advanceUntilIdle()

            assertEquals(1L, vm.uiState.value.artworkVersion)
            assertTrue("Expected NowPlaying artwork bitmap to reload after version tick", vm.artworkBitmapFlow.value === bmp1Updated)
            assertEquals("Same podcastUuid must not re-trigger NowPlaying revalidation loop after reload", 1, revalidatorCalls.size)

            vm.onPlayQueueEpisodeNow(ep2)
            advanceUntilIdle()
            assertTrue(vm.artworkBitmapFlow.value === bmp2)
            assertEquals(2, revalidatorCalls.size)
            assertEquals("pod-np-2", revalidatorCalls[1].first)
            assertFalse(revalidatorCalls[1].third)
        }
}
