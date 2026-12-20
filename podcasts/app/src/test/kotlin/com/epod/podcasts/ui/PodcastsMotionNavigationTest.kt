package com.epod.podcasts.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.podcasts.PodcastsAnimatedShellRoute
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.resolveAnimatedShellParent
import com.epod.podcasts.toAnimatedShellRoute
import com.epod.podcasts.ui.screens.EInkPlayerHost
import com.epod.podcasts.ui.screens.PodcastPlayerSheetHost
import com.epod.podcasts.ui.screens.QueueScreen
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class PodcastsMotionNavigationTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun `resolvePodcastsPushParent isolates Login and resolves Settings return routes`() {
        assertTrue(isPodcastsRootRoute(AppRoute.Login))
        assertTrue(isPodcastsRootRoute(AppRoute.Queue))
        assertTrue(isPodcastsRootRoute(AppRoute.NowPlaying))
        assertNull(resolvePodcastsPushParent(AppRoute.Login))
        assertNull(resolvePodcastsPushParent(AppRoute.Queue))

        assertEquals(
            AppRoute.Queue,
            resolvePodcastsPushParent(AppRoute.Settings(returnTo = AppRoute.Queue)),
        )
        assertEquals(
            AppRoute.NowPlaying,
            resolvePodcastsPushParent(AppRoute.Settings(returnTo = AppRoute.NowPlaying)),
        )
        assertEquals(
            AppRoute.Queue,
            resolvePodcastsPushParent(AppRoute.Settings(returnTo = AppRoute.Login)),
        )
        assertEquals(
            AppRoute.Settings(returnTo = AppRoute.NowPlaying),
            resolvePodcastsPushParent(AppRoute.AppearanceSettings(returnTo = AppRoute.NowPlaying)),
        )
        assertEquals(
            AppRoute.Settings(returnTo = AppRoute.NowPlaying),
            resolvePodcastsPushParent(AppRoute.UiFontPicker(returnTo = AppRoute.NowPlaying)),
        )
        assertEquals(
            AppRoute.Settings(returnTo = AppRoute.Queue),
            resolvePodcastsPushParent(AppRoute.DevSettings(returnTo = AppRoute.Login)),
        )
        assertEquals(
            AppRoute.Queue,
            resolvePodcastsPushParent(AppRoute.PodcastDetail("pod-1")),
        )
        assertEquals(
            AppRoute.PodcastDetail("pod-1"),
            resolvePodcastsPushParent(AppRoute.EpisodeDetail("ep-1", "pod-1")),
        )
        assertFalse(isPodcastsRootRoute(AppRoute.PodcastDetail("pod-1")))
        assertFalse(isPodcastsRootRoute(AppRoute.EpisodeDetail("ep-1", "pod-1")))
        assertEquals(
            AppRoute.PodcastDetail("pod-1"),
            sanitizePodcastsReturnRoute(AppRoute.PodcastDetail("pod-1")),
        )
        assertEquals(
            AppRoute.EpisodeDetail("ep-1", "pod-1"),
            sanitizePodcastsReturnRoute(AppRoute.EpisodeDetail("ep-1", "pod-1")),
        )
        assertEquals(
            PodcastsAnimatedShellRoute.Main,
            toAnimatedShellRoute(AppRoute.PodcastDetail("pod-1")),
        )
        assertEquals(
            PodcastsAnimatedShellRoute.Main,
            toAnimatedShellRoute(AppRoute.EpisodeDetail("ep-1", "pod-1")),
        )
    }

    private fun assertFalse(condition: Boolean) = org.junit.Assert.assertFalse(condition)

    @Test
    fun `signOut from Settings snaps directly to Login without mounting Queue behind Login`() {
        var route by mutableStateOf<AppRoute>(AppRoute.Settings(returnTo = AppRoute.Queue))
        var queueCompositions = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                if (route == AppRoute.Login) {
                    BasicText("Login Screen")
                } else {
                    EInkPushNavigationHost(
                        currentKey = toAnimatedShellRoute(route),
                        parentKey = ::resolveAnimatedShellParent,
                        isRootKey = { it == PodcastsAnimatedShellRoute.Main },
                        onBack = {},
                        modifier = Modifier.fillMaxSize(),
                    ) { shellRoute ->
                        when (shellRoute) {
                            PodcastsAnimatedShellRoute.Main -> {
                                queueCompositions++
                                BasicText("Queue Screen")
                            }
                            is PodcastsAnimatedShellRoute.Settings -> BasicText("Settings Screen")
                            else -> Box(Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(0, queueCompositions)

        // Sign out transitions Settings -> Login without popping to Queue
        route = AppRoute.Login
        composeRule.waitForIdle()
        assertEquals(0, queueCompositions)
        composeRule.onNodeWithText("Login Screen").assertIsDisplayed()
    }

    @Test
    fun `QueueScreen EInkToastHost animates toast in Non-E-Ink mode and retains text during exit`() {
        val toastFlow = MutableSharedFlow<String>(extraBufferCapacity = 4)
        val queue = listOf(
            QueuedEpisodeEntity(
                uuid = "ep-0",
                queuePosition = 0,
                podcastUuid = "pod-0",
                podcastTitle = "Head Podcast",
                title = "Active Head Episode",
                durationSec = 1800L,
                downloadStatus = DownloadStatus.DOWNLOADED,
            ),
            QueuedEpisodeEntity(
                uuid = "ep-1",
                queuePosition = 1,
                podcastUuid = "pod-1",
                podcastTitle = "Podcast 1",
                title = "Queue Episode 1",
                durationSec = 1800L,
                downloadStatus = DownloadStatus.DOWNLOADED,
            ),
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = "Active Head Episode",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    nonEInkMode = true,
                    actionToastEvents = toastFlow,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onPlayUpNextNext = { toastFlow.tryEmit("Moved to Play Next") },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText("Queue Episode 1").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(175f, centerY))
            up()
        }
        composeRule.waitForIdle()
        // Allow 180ms enter animation to settle while tracking exact 1,400ms auto-dismiss timer
        composeRule.mainClock.advanceTimeBy(200L)
        composeRule.onNodeWithText("Moved to Play Next").assertIsDisplayed()

        // Step across the 1,400ms boundary into the 150ms exit window (total 1,450ms) -> stays mounted
        composeRule.mainClock.advanceTimeBy(1_250L)
        composeRule.onNodeWithText("Moved to Play Next").assertExists()

        // Finish exit animation (total 1,700ms) -> unmounted
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Moved to Play Next").assertDoesNotExist()
    }

    @Test
    fun `PodcastPlayerSheetHost preserves multi-level browseStack across expand and collapse`() {
        var browseStack by mutableStateOf<List<BrowseRoute>>(
            listOf(
                AppRoute.Queue,
                AppRoute.PodcastDetail("pod-1"),
                AppRoute.EpisodeDetail("ep-1", "pod-1"),
            ),
        )
        var overlay by mutableStateOf<AppRoute?>(null)
        val effectiveRoute = overlay ?: browseStack.last()

        val ep = QueuedEpisodeEntity(
            uuid = "ep-1",
            queuePosition = 0,
            podcastUuid = "pod-1",
            podcastTitle = "Show 1",
            title = "Episode 1",
            durationSec = 1200L,
            downloadStatus = DownloadStatus.DOWNLOADED,
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = overlay ?: browseStack.last(),
                    playbackState = PlaybackState(
                        episodeUuid = "ep-1",
                        podcastUuid = "pod-1",
                        podcastTitle = "Show 1",
                        episodeTitle = "Episode 1",
                        durationMs = 1_200_000L,
                    ),
                    nowPlayingEpisode = ep,
                    notesState = NotesChaptersUiState(episodeUuid = "ep-1"),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { overlay = AppRoute.NowPlaying },
                    onCollapseToQueue = { overlay = null },
                    onOpenChapters = {},
                    onOpenDescription = {},
                    onPreloadNotesAndChapters = {},
                    onResetTopBarMode = {},
                    onChapterOrTimestampClick = {},
                    onTogglePlayPause = {},
                    onSkipBack15s = {},
                    onSkipForward30s = {},
                    onPreviousChapter = {},
                    onNextChapter = {},
                    onSeekTo = {},
                    onSpeedButtonClicked = {},
                    onSpeedSelected = {},
                    onMarkPlayedClicked = {},
                    onConfirmMarkPlayed = {},
                    onCancelMarkPlayed = {},
                    nonEInkMode = true,
                ) { _ ->
                    EInkPushNavigationHost(
                        currentKey = browseStack,
                        parentKey = { s -> if (s.size > 1) s.dropLast(1) else null },
                        isRootKey = { it.size <= 1 },
                        onBack = { if (browseStack.size > 1) browseStack = browseStack.dropLast(1) },
                        modifier = Modifier.fillMaxSize(),
                    ) { stack ->
                        when (val top = stack.last()) {
                            AppRoute.Queue -> BasicText("Browse Queue")
                            is AppRoute.PodcastDetail -> BasicText("Browse Podcast ${top.podcastUuid}")
                            is AppRoute.EpisodeDetail -> BasicText("Browse Episode ${top.episodeUuid}")
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.EpisodeDetail("ep-1", "pod-1"), effectiveRoute)
        composeRule.onNodeWithText("Browse Episode ep-1").assertIsDisplayed()

        // Expand sheet to NowPlaying, then collapse -> lands back on EpisodeDetail
        overlay = AppRoute.NowPlaying
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1.0×").assertIsDisplayed()

        composeRule.onNodeWithText("Now Playing").performClick()
        composeRule.waitForIdle()
        assertNull(overlay)
        assertEquals(3, browseStack.size)
        composeRule.onNodeWithText("Browse Episode ep-1").assertIsDisplayed()
    }

    @Test
    fun `Strict E-Ink EInkPlayerHost collapse returns to EpisodeDetail without wiping browseStack`() {
        var browseStack by mutableStateOf<List<BrowseRoute>>(listOf(AppRoute.Queue))
        var overlay by mutableStateOf<AppRoute?>(null)
        val ep = QueuedEpisodeEntity(
            uuid = "ep-1",
            queuePosition = 0,
            podcastUuid = "pod-1",
            podcastTitle = "Show 1",
            title = "Episode 1",
            durationSec = 1200L,
            downloadStatus = DownloadStatus.DOWNLOADED,
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                val route = overlay ?: browseStack.last()
                EInkPushNavigationHost(
                    currentKey = route,
                    parentKey = ::resolvePodcastsPushParent,
                    isRootKey = ::isPodcastsRootRoute,
                    onBack = {
                        if (overlay != null) {
                            overlay = null
                        } else if (browseStack.size > 1) {
                            browseStack = browseStack.dropLast(1)
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                ) { activeRoute ->
                    when (activeRoute) {
                        is AppRoute.Chapters,
                        AppRoute.NowPlaying,
                        is AppRoute.Description -> {
                            EInkPlayerHost(
                                route = activeRoute,
                                playbackState = PlaybackState(
                                    episodeUuid = "ep-1",
                                    podcastUuid = "pod-1",
                                    podcastTitle = "Show 1",
                                    episodeTitle = "Episode 1",
                                    durationMs = 1_200_000L,
                                ),
                                nowPlayingEpisode = ep,
                                notesState = NotesChaptersUiState(episodeUuid = "ep-1"),
                                isLoggedIn = true,
                                playbackSpeed = 1.0f,
                                topBarMode = NowPlayingTopBarMode.Default,
                                artworkBitmap = null,
                                onOpenQueue = { overlay = null },
                                onOpenNowPlaying = { overlay = AppRoute.NowPlaying },
                                onOpenChapters = { overlay = AppRoute.Chapters("ep-1") },
                                onOpenDescription = { overlay = AppRoute.Description("ep-1") },
                                onChapterOrTimestampClick = {},
                                onTogglePlayPause = {},
                                onSkipBack15s = {},
                                onSkipForward30s = {},
                                onPreviousChapter = {},
                                onNextChapter = {},
                                onSeekTo = {},
                                onSpeedButtonClicked = {},
                                onSpeedSelected = {},
                                onMarkPlayedClicked = {},
                                onConfirmMarkPlayed = {},
                                onCancelMarkPlayed = {},
                                nonEInkMode = false,
                            )
                        }
                        AppRoute.Queue -> BasicText("Browse Queue")
                        is AppRoute.PodcastDetail -> BasicText("Browse Podcast ${activeRoute.podcastUuid}")
                        is AppRoute.EpisodeDetail -> BasicText("Browse Episode ${activeRoute.episodeUuid}")
                        AppRoute.Login,
                        is AppRoute.Settings,
                        is AppRoute.AppearanceSettings,
                        is AppRoute.UiFontPicker,
                        is AppRoute.DevSettings -> Box(Modifier.fillMaxSize())
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Browse Queue").assertIsDisplayed()

        // Navigate Queue -> PodcastDetail -> EpisodeDetail -> NowPlaying
        browseStack = browseStack + AppRoute.PodcastDetail("pod-1")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Browse Podcast pod-1").assertIsDisplayed()

        browseStack = browseStack + AppRoute.EpisodeDetail("ep-1", "pod-1")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Browse Episode ep-1").assertIsDisplayed()

        overlay = AppRoute.NowPlaying
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1.0×").assertIsDisplayed()

        // Collapse via EInkPlayerHost -> returns to EpisodeDetail (not Queue)
        composeRule.onNodeWithContentDescription("Collapse Now Playing to Up Next").performClick()
        composeRule.waitForIdle()

        assertNull(overlay)
        assertEquals(
            listOf(
                AppRoute.Queue,
                AppRoute.PodcastDetail("pod-1"),
                AppRoute.EpisodeDetail("ep-1", "pod-1"),
            ),
            browseStack,
        )
        composeRule.onNodeWithText("Browse Episode ep-1").assertIsDisplayed()
    }
}
