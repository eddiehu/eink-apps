package com.epod.podcasts.ui

import android.app.Application
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.cancel
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.PodcastsAnimatedShellRoute
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterSource
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.ParsedShowNotes
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.ShowNotesBlock
import com.epod.podcasts.data.TimestampSpan
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.resolveAnimatedShellParent
import com.epod.podcasts.toAnimatedShellRoute
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.screens.ChaptersScreen
import com.epod.podcasts.ui.screens.DescriptionScreen
import com.epod.podcasts.ui.screens.EInkPlayerHost
import com.epod.podcasts.ui.screens.NowPlayingScreen
import com.epod.podcasts.ui.screens.ShowNotesBlockText
import com.epod.podcasts.ui.screens.PLAYER_PAGE_CHAPTERS
import com.epod.podcasts.ui.screens.PLAYER_PAGE_DESCRIPTION
import com.epod.podcasts.ui.screens.PLAYER_PAGE_NOW_PLAYING
import com.epod.podcasts.ui.screens.PodcastPlayerSheetHost
import com.epod.podcasts.ui.screens.QueueScreen
import com.epod.podcasts.ui.screens.isPlayerPagerScrollEnabled
import com.epod.podcasts.ui.screens.isPlayerSheetRoute
import com.epod.podcasts.ui.screens.resolveEffectivePlayerRoute
import com.epod.podcasts.ui.screens.routeToPlayerPage
import com.epod.podcasts.ui.screens.shouldCommitSheetCollapse
import com.epod.podcasts.ui.screens.shouldCommitSheetExpand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class PodcastPlayerSheetTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    private fun sampleEpisode(uuid: String = "ep-0"): QueuedEpisodeEntity = QueuedEpisodeEntity(
        uuid = uuid,
        queuePosition = 0,
        podcastUuid = "pod-0",
        podcastTitle = "Sample Podcast",
        title = "Sample Episode Title",
        durationSec = 1800L,
        downloadStatus = DownloadStatus.DOWNLOADED,
    )

    private fun sampleQueue(): List<QueuedEpisodeEntity> = listOf(
        sampleEpisode("ep-0"),
        QueuedEpisodeEntity(
            uuid = "ep-1",
            queuePosition = 1,
            podcastUuid = "pod-1",
            podcastTitle = "Next Podcast",
            title = "Up Next Episode 1",
            durationSec = 1200L,
            downloadStatus = DownloadStatus.DOWNLOADED,
        ),
    )

    private fun samplePlaybackState(episodeUuid: String? = "ep-0"): PlaybackState = PlaybackState(
        episodeUuid = episodeUuid,
        podcastUuid = if (episodeUuid != null) "pod-0" else "",
        podcastTitle = if (episodeUuid != null) "Sample Podcast" else "",
        episodeTitle = if (episodeUuid != null) "Sample Episode Title" else "",
        positionMs = 120_000L,
        durationMs = 1_800_000L,
        isPlaying = false,
    )

    private fun sampleChapters(count: Int = 12): List<ChapterEntity> =
        (0 until count).map { idx ->
            ChapterEntity(
                episodeUuid = "ep-0",
                chapterIndex = idx,
                title = "Chapter ${idx + 1}: Topic Overview",
                startTimeMs = idx * 120_000L,
                source = ChapterSource.PODCAST_INDEX_JSON,
            )
        }

    private fun sampleNotes(
        episodeUuid: String = "ep-0",
        chapters: List<ChapterEntity> = sampleChapters(4),
        blocks: List<ShowNotesBlock> = listOf(
            ShowNotesBlock(text = "Episode Overview", isHeading = true),
            ShowNotesBlock(text = "Detailed show notes body paragraph for this episode."),
        ),
    ): NotesChaptersUiState = NotesChaptersUiState(
        episodeUuid = episodeUuid,
        podcastTitle = "Sample Podcast",
        episodeTitle = "Sample Episode Title",
        isLoading = false,
        showNotes = ParsedShowNotes(plainText = "Notes", blocks = blocks),
        chapters = chapters,
    )

    @Test
    fun `route to player page and shell route mapping invariants`() {
        assertEquals(PLAYER_PAGE_CHAPTERS, routeToPlayerPage(AppRoute.Chapters("ep-0")))
        assertEquals(PLAYER_PAGE_NOW_PLAYING, routeToPlayerPage(AppRoute.NowPlaying))
        assertEquals(PLAYER_PAGE_DESCRIPTION, routeToPlayerPage(AppRoute.Description("ep-0")))
        assertEquals(PLAYER_PAGE_NOW_PLAYING, routeToPlayerPage(AppRoute.Queue))

        assertTrue(isPlayerSheetRoute(AppRoute.NowPlaying))
        assertTrue(isPlayerSheetRoute(AppRoute.Chapters("ep-0")))
        assertTrue(isPlayerSheetRoute(AppRoute.Description("ep-0")))
        assertFalse(isPlayerSheetRoute(AppRoute.Queue))
        assertFalse(isPlayerSheetRoute(AppRoute.Login))

        assertEquals(AppRoute.NowPlaying, resolveEffectivePlayerRoute(AppRoute.Settings(AppRoute.NowPlaying)))
        assertEquals(AppRoute.Queue, resolveEffectivePlayerRoute(AppRoute.Settings(AppRoute.Login)))

        assertEquals(PodcastsAnimatedShellRoute.Main, toAnimatedShellRoute(AppRoute.Queue))
        assertEquals(PodcastsAnimatedShellRoute.Main, toAnimatedShellRoute(AppRoute.NowPlaying))
        assertEquals(PodcastsAnimatedShellRoute.Main, toAnimatedShellRoute(AppRoute.Chapters("ep-0")))
        assertEquals(PodcastsAnimatedShellRoute.Main, toAnimatedShellRoute(AppRoute.Description("ep-0")))
        assertNull(resolveAnimatedShellParent(PodcastsAnimatedShellRoute.Main))
        assertEquals(
            PodcastsAnimatedShellRoute.Main,
            resolveAnimatedShellParent(PodcastsAnimatedShellRoute.Settings(AppRoute.Queue)),
        )
        assertEquals(
            PodcastsAnimatedShellRoute.Settings(AppRoute.NowPlaying),
            resolveAnimatedShellParent(PodcastsAnimatedShellRoute.DevSettings(AppRoute.NowPlaying)),
        )
    }

    @Test
    fun `pager scroll lockout respects hasEpisode topBarMode and seek interaction`() {
        assertTrue(isPlayerPagerScrollEnabled(true, NowPlayingTopBarMode.Default, false))
        assertFalse(isPlayerPagerScrollEnabled(false, NowPlayingTopBarMode.Default, false))
        assertFalse(isPlayerPagerScrollEnabled(true, NowPlayingTopBarMode.SpeedStrip, false))
        assertFalse(isPlayerPagerScrollEnabled(true, NowPlayingTopBarMode.ConfirmMarkPlayed, false))
        assertFalse(isPlayerPagerScrollEnabled(true, NowPlayingTopBarMode.Default, true))
    }

    @Test
    fun `sheet expand and collapse commit thresholds`() {
        assertTrue(shouldCommitSheetExpand(progress = 0.30f, velocityY = 0f, flingVelocityPx = 600f, cancelVelocityPx = 300f))
        assertFalse(shouldCommitSheetExpand(progress = 0.10f, velocityY = 0f, flingVelocityPx = 600f, cancelVelocityPx = 300f))
        assertTrue(shouldCommitSheetExpand(progress = 0.08f, velocityY = -700f, flingVelocityPx = 600f, cancelVelocityPx = 300f))
        assertFalse(shouldCommitSheetExpand(progress = 0.35f, velocityY = 400f, flingVelocityPx = 600f, cancelVelocityPx = 300f))

        assertTrue(shouldCommitSheetCollapse(progress = 0.70f, velocityY = 0f, flingVelocityPx = 600f, cancelVelocityPx = 300f))
        assertFalse(shouldCommitSheetCollapse(progress = 0.90f, velocityY = 0f, flingVelocityPx = 600f, cancelVelocityPx = 300f))
        assertTrue(shouldCommitSheetCollapse(progress = 0.90f, velocityY = 700f, flingVelocityPx = 600f, cancelVelocityPx = 300f))
        assertFalse(shouldCommitSheetCollapse(progress = 0.65f, velocityY = -400f, flingVelocityPx = 600f, cancelVelocityPx = 300f))
    }

    @Test
    fun `dragging up on PinnedNowPlayingBar expands player sheet and preloads notes`() {
        var route by mutableStateOf<AppRoute>(AppRoute.Queue)
        var preloadCount by mutableIntStateOf(0)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
                    onPreloadNotesAndChapters = { preloadCount++ },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)

        composeRule.onNodeWithContentDescription("Expand Now Playing").performTouchInput {
            swipeUp(startY = centerY, endY = centerY - 500f, durationMillis = 120)
        }
        composeRule.waitForIdle()

        assertEquals(AppRoute.NowPlaying, route)
        assertTrue(preloadCount >= 1)
        composeRule.onNodeWithText("Now Playing").assertIsDisplayed()
    }

    @Test
    fun `cold start on NowPlaying starts settled expanded and drag down collapses to Queue resetting topBarMode`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        var topBarMode by mutableStateOf(NowPlayingTopBarMode.SpeedStrip)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = topBarMode,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
                    onPreloadNotesAndChapters = {},
                    onResetTopBarMode = { topBarMode = NowPlayingTopBarMode.Default },
                    onChapterOrTimestampClick = {},
                    onTogglePlayPause = {},
                    onSkipBack15s = {},
                    onSkipForward30s = {},
                    onPreviousChapter = {},
                    onNextChapter = {},
                    onSeekTo = {},
                    onSpeedButtonClicked = { topBarMode = NowPlayingTopBarMode.SpeedStrip },
                    onSpeedSelected = { topBarMode = NowPlayingTopBarMode.Default },
                    onMarkPlayedClicked = { topBarMode = NowPlayingTopBarMode.ConfirmMarkPlayed },
                    onConfirmMarkPlayed = { topBarMode = NowPlayingTopBarMode.Default },
                    onCancelMarkPlayed = { topBarMode = NowPlayingTopBarMode.Default },
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        // Settled expanded on Frame 1 with SpeedStrip open
        composeRule.onNodeWithText(EInkFormatters.formatPlaybackSpeed(1.5f)).assertIsDisplayed()

        // Drag down on artwork/metadata area collapses sheet and resets topBarMode
        composeRule.onNodeWithText("SP").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 500f, durationMillis = 120)
        }
        composeRule.waitForIdle()

        assertEquals(AppRoute.Queue, route)
        assertEquals(NowPlayingTopBarMode.Default, topBarMode)
        composeRule.onNodeWithText("Up Next Episode 1").assertIsDisplayed()
    }

    @Test
    fun `empty Chapters and empty Description drag down collapses player sheet to Queue`() {
        var route by mutableStateOf<AppRoute>(AppRoute.Chapters("ep-0"))
        val queue = sampleQueue()
        val emptyNotes = NotesChaptersUiState(
            episodeUuid = "ep-0",
            podcastTitle = "Sample Podcast",
            episodeTitle = "Sample Episode Title",
            isLoading = false,
            showNotes = ParsedShowNotes("", emptyList()),
            chapters = emptyList(),
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = emptyNotes,
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No chapters found for this episode.").assertIsDisplayed()

        composeRule.onNodeWithText("No chapters found for this episode.").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 500f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)

        // Now open Description empty state and drag down to collapse
        route = AppRoute.Description("ep-0")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No description available for this episode.").assertIsDisplayed()

        composeRule.onNodeWithText("No description available for this episode.").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 500f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)
    }

    @Test
    fun `3-pane HorizontalPager swipes between Chapters NowPlaying and Description`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.NowPlaying, route)

        // Swipe right -> Chapters (page 0)
        composeRule.onNodeWithText("SP").performTouchInput {
            swipeRight(startX = centerX - 180f, endX = centerX + 180f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Chapters("ep-0"), route)

        // Route change to Description -> smoothly animates to Description (page 2)
        route = AppRoute.Description("ep-0")
        composeRule.waitForIdle()
        assertEquals(AppRoute.Description("ep-0"), route)

        // Swipe right -> back to NowPlaying (page 1)
        composeRule.onNodeWithText("Episode Overview").performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertEquals(AppRoute.NowPlaying, route)
    }

    @Test
    fun `seek bar horizontal drag seeks playback without swiping HorizontalPager`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        var lastSeekMs by mutableStateOf<Long?>(null)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
                    onPreloadNotesAndChapters = {},
                    onResetTopBarMode = {},
                    onChapterOrTimestampClick = {},
                    onTogglePlayPause = {},
                    onSkipBack15s = {},
                    onSkipForward30s = {},
                    onPreviousChapter = {},
                    onNextChapter = {},
                    onSeekTo = { lastSeekMs = it },
                    onSpeedButtonClicked = {},
                    onSpeedSelected = {},
                    onMarkPlayedClicked = {},
                    onConfirmMarkPlayed = {},
                    onCancelMarkPlayed = {},
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Drag horizontally across EInkSeekBar
        composeRule.onNodeWithContentDescription("Playback position").performTouchInput {
            down(Offset(width * 0.2f, centerY))
            moveTo(Offset(width * 0.8f, centerY))
            up()
        }
        composeRule.waitForIdle()

        assertTrue("Expected seek callback on drag", lastSeekMs != null && lastSeekMs!! > 0L)
        assertEquals(AppRoute.NowPlaying, route)
        composeRule.onNodeWithContentDescription("Playback position").assertIsDisplayed()
    }

    @Test
    fun `topBarMode SpeedStrip locks out HorizontalPager horizontal swipe`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.SpeedStrip,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("SP").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(AppRoute.NowPlaying, route)
        composeRule.onNodeWithContentDescription("Playback position").assertIsDisplayed()
    }

    @Test
    fun `ChaptersScreen renders scrollable LazyColumn in nonEInkMode without EInkPagerBar`() {
        val manyChapters = sampleChapters(count = 20)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ChaptersScreen(
                    chapters = manyChapters,
                    episodeUuid = "ep-0",
                    isLoading = false,
                    activeChapterIndex = 0,
                    onCollapseToQueue = {},
                    onSwipeToNowPlaying = {},
                    onChapterClick = {},
                    nonEInkMode = true,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Chapter 1: Topic Overview").assertIsDisplayed()
        composeRule.onNodeWithText("Next").assertDoesNotExist()
        composeRule.onNodeWithText("1 / 2").assertDoesNotExist()
    }

    @Test
    fun `DescriptionScreen renders scrollable LazyColumn in nonEInkMode without EInkPagerBar`() {
        val manyBlocks = (1..20).map { idx ->
            ShowNotesBlock(text = "Paragraph $idx: Long show notes text block for scrolling verification.")
        }
        val descNotes = sampleNotes(blocks = manyBlocks)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                DescriptionScreen(
                    notesState = descNotes,
                    fallbackPodcastTitle = "Sample Podcast",
                    fallbackEpisodeTitle = "Sample Episode Title",
                    onCollapseToQueue = {},
                    onSwipeToNowPlaying = {},
                    onTimestampClick = {},
                    nonEInkMode = true,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Paragraph 1: Long show notes text block for scrolling verification.").assertIsDisplayed()
        composeRule.onNodeWithText("Next").assertDoesNotExist()
    }

    @Test
    fun `E-Ink branch on NowPlaying has zero QueueScreen compositions and no HorizontalPager`() {
        var animationsEnabled: Boolean? = null
        var queueCompositions = 0
        var chaptersCompositions = 0
        var descriptionCompositions = 0
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                animationsEnabled = LocalEInkAnimationsEnabled.current
                EInkPushNavigationHost(
                    currentKey = AppRoute.NowPlaying,
                    parentKey = ::resolvePodcastsPushParent,
                    isRootKey = ::isPodcastsRootRoute,
                    onBack = {},
                    modifier = Modifier.fillMaxSize(),
                ) { activeRoute ->
                    when (activeRoute) {
                        AppRoute.Queue -> {
                            queueCompositions++
                            QueueScreen(
                                queue = queue,
                                nowPlayingTitle = queue.first().title,
                                isPlaying = false,
                                nonEInkMode = false,
                                onSyncNow = {},
                                onOpenSettings = {},
                                onEpisodeClicked = {},
                                onOpenNowPlaying = {},
                                onTogglePlayPause = {},
                            )
                        }
                        is AppRoute.Chapters -> {
                            chaptersCompositions++
                            BasicText("Chapters")
                        }
                        is AppRoute.Description -> {
                            descriptionCompositions++
                            BasicText("Description")
                        }
                        AppRoute.NowPlaying -> {
                            NowPlayingScreen(
                                playbackState = samplePlaybackState(),
                                nowPlayingEpisode = queue.first(),
                                chapters = emptyList(),
                                playbackSpeed = 1.0f,
                                topBarMode = NowPlayingTopBarMode.Default,
                                artworkBitmap = null,
                                onOpenQueue = {},
                                onOpenChapters = {},
                                onOpenDescription = {},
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
                            )
                        }
                        else -> BasicText("Other")
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(false, animationsEnabled)
        assertEquals(0, queueCompositions)
        assertEquals(0, chaptersCompositions)
        assertEquals(0, descriptionCompositions)
        composeRule.onNodeWithText("Sample Episode Title").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Player page 2 of 3").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Chapters").assertDoesNotExist()
    }

    @Test
    fun `3-tier BackHandler precedence resets topBarMode then returns sibling pane to NowPlaying then collapses to Queue`() {
        var route by mutableStateOf<AppRoute>(AppRoute.Chapters("ep-0"))
        var topBarMode by mutableStateOf(NowPlayingTopBarMode.SpeedStrip)
        val queue = sampleQueue()
        var backDispatcher: androidx.activity.OnBackPressedDispatcher? = null

        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = topBarMode,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
                    onPreloadNotesAndChapters = {},
                    onResetTopBarMode = { topBarMode = NowPlayingTopBarMode.Default },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Tier 1: SpeedStrip -> Default while remaining on Chapters
        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(NowPlayingTopBarMode.Default, topBarMode)
        assertEquals(AppRoute.Chapters("ep-0"), route)

        // Tier 2: Chapters -> NowPlaying
        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(AppRoute.NowPlaying, route)

        // Tier 3: NowPlaying -> Queue
        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)
    }

    @Test
    fun `populated Chapters and Description scroll inner LazyColumn before top-of-scroll nested-scroll collapses sheet`() {
        var route by mutableStateOf<AppRoute>(AppRoute.Chapters("ep-0"))
        val queue = sampleQueue()
        val manyChapters = sampleChapters(count = 24)
        val manyBlocks = (1..24).map { idx ->
            ShowNotesBlock(text = "Paragraph $idx: Long show notes body text for nested scroll testing.")
        }
        val richNotes = sampleNotes(chapters = manyChapters, blocks = manyBlocks)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = richNotes,
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // QueueScreen underneath expanded sheet is hidden from TalkBack (#15)
        composeRule.onNodeWithText("Up Next Episode 1").assert(
            SemanticsMatcher("in invisible subtree") { node ->
                var cur: androidx.compose.ui.semantics.SemanticsNode? = node
                var found = false
                while (cur != null) {
                    if (SemanticsProperties.InvisibleToUser in cur.config) {
                        found = true
                        break
                    }
                    cur = cur.parent
                }
                found
            },
        )

        // Chapters: scroll inner LazyColumn down, then swipe down scrolls list back up without collapsing
        composeRule.onRoot().performTouchInput {
            swipeUp(startY = height * 0.7f, endY = height * 0.45f, durationMillis = 350)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Chapter 1: Topic Overview").assertDoesNotExist()

        composeRule.onRoot().performTouchInput {
            swipeDown(startY = height * 0.35f, endY = height * 0.65f, durationMillis = 350)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Chapters("ep-0"), route)

        // Once back at top of Chapters, swipe down collapses sheet to Queue
        composeRule.onNodeWithText("Chapter 1: Topic Overview").assertIsDisplayed()
        composeRule.onNodeWithText("Chapter 1: Topic Overview").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 380f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)

        // Now test populated Description inner scroll vs top-of-scroll collapse
        route = AppRoute.Description("ep-0")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Paragraph 1: Long show notes body text for nested scroll testing.").assertIsDisplayed()
        repeat(2) {
            composeRule.onRoot().performTouchInput {
                down(Offset(centerX, height * 0.75f))
                moveTo(Offset(centerX, height * 0.35f))
                advanceEventTime(300L)
                up()
            }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText("Paragraph 1: Long show notes body text for nested scroll testing.").assertDoesNotExist()

        composeRule.onRoot().performTouchInput {
            down(Offset(centerX, height * 0.35f))
            moveTo(Offset(centerX, height * 0.65f))
            advanceEventTime(300L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Description("ep-0"), route)

        repeat(2) {
            composeRule.onRoot().performTouchInput {
                down(Offset(centerX, height * 0.35f))
                moveTo(Offset(centerX, height * 0.65f))
                advanceEventTime(300L)
                up()
            }
            composeRule.waitForIdle()
        }
        assertEquals(AppRoute.Description("ep-0"), route)
        composeRule.onNodeWithText("Paragraph 1: Long show notes body text for nested scroll testing.").assertIsDisplayed()
        composeRule.onNodeWithText("Paragraph 1: Long show notes body text for nested scroll testing.").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 380f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)
    }

    @Test
    fun `below-threshold drag snaps back and hasEpisode false locks out expand drag`() {
        var route by mutableStateOf<AppRoute>(AppRoute.Queue)
        var hasEp by mutableStateOf(true)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(if (hasEp) "ep-0" else null),
                    nowPlayingEpisode = if (hasEp) queue.first() else null,
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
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
                ) { miniPlayerDragModifier ->
                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .then(miniPlayerDragModifier),
                        ) {
                            BasicText("Mini Drag Target")
                        }
                        QueueScreen(
                            queue = if (hasEp) queue else emptyList(),
                            nowPlayingTitle = if (hasEp) queue.first().title else "",
                            isPlaying = false,
                            nonEInkMode = true,
                            onSyncNow = {},
                            onOpenSettings = {},
                            onEpisodeClicked = {},
                            onOpenNowPlaying = { route = AppRoute.NowPlaying },
                            onTogglePlayPause = {},
                            pinnedBarModifier = miniPlayerDragModifier,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Below-threshold expand drag snaps back to Queue
        composeRule.onNodeWithContentDescription("Expand Now Playing").performTouchInput {
            swipeUp(startY = centerY, endY = centerY - 45f, durationMillis = 300)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)
        composeRule.onNodeWithContentDescription("Playback position").assertDoesNotExist()

        // Below-threshold collapse drag snaps back to NowPlaying
        route = AppRoute.NowPlaying
        composeRule.waitForIdle()
        composeRule.onNodeWithText("SP").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 45f, durationMillis = 300)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.NowPlaying, route)
        composeRule.onNodeWithContentDescription("Playback position").assertIsDisplayed()

        // hasEpisode == false locks out expand drag from miniPlayerDragModifier
        route = AppRoute.Queue
        hasEp = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mini Drag Target").performTouchInput {
            swipeUp(startY = centerY, endY = centerY - 500f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)
        composeRule.onNodeWithContentDescription("Playback position").assertDoesNotExist()
    }

    @Test
    fun `multi-step incremental collapse drag advances monotonically and mid-drag cancel settles cleanly`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val spBounds = composeRule.onNodeWithText("SP").getUnclippedBoundsInRoot()
        val centerX = with(composeRule.density) { ((spBounds.left + spBounds.right) / 2f).toPx() }
        val startY = with(composeRule.density) { ((spBounds.top + spBounds.bottom) / 2f).toPx() }

        // 1. Mid-drag cancel restores settled NowPlaying sheet cleanly
        composeRule.onRoot().performTouchInput {
            down(Offset(centerX, startY))
            moveTo(Offset(centerX, startY + 180f))
            cancel()
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.NowPlaying, route)
        assertEquals(spBounds.top, composeRule.onNodeWithText("SP").getUnclippedBoundsInRoot().top)

        // 2. Multi-step incremental collapse drag with waitForIdle() between moves advances smoothly
        composeRule.onRoot().performTouchInput {
            down(Offset(centerX, startY))
            moveTo(Offset(centerX, startY + 55f))
        }
        composeRule.waitForIdle()
        val top1 = composeRule.onNodeWithText("SP").getUnclippedBoundsInRoot().top
        assertTrue("Expected sheet to translate down after lock ($top1 > ${spBounds.top})", top1 > spBounds.top + 10.dp)

        composeRule.onRoot().performTouchInput {
            moveTo(Offset(centerX, startY + 160f))
        }
        composeRule.waitForIdle()
        val top2 = composeRule.onNodeWithText("SP").getUnclippedBoundsInRoot().top
        assertTrue("Expected monotonic downward collapse drag ($top2 > $top1)", top2 > top1 + 30.dp)

        composeRule.onRoot().performTouchInput {
            moveTo(Offset(centerX, startY + 320f))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Queue, route)
        composeRule.onNodeWithText("Up Next Episode 1").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w412dp-h860dp-xhdpi")
    fun `wide sheet pins PlayerSheetPagerPill below HorizontalPager and routes clicks across panes`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        var chaptersClicks = 0
        var playerClicks = 0
        var detailsClicks = 0
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = true, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = {
                        playerClicks++
                        route = AppRoute.NowPlaying
                    },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = {
                        chaptersClicks++
                        route = AppRoute.Chapters("ep-0")
                    },
                    onOpenDescription = {
                        detailsClicks++
                        route = AppRoute.Description("ep-0")
                    },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val initialPillBounds = composeRule.onNodeWithContentDescription("Open Player").getUnclippedBoundsInRoot()
        composeRule.onNodeWithContentDescription("Open Chapters").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, chaptersClicks)
        assertTrue(route is AppRoute.Chapters)
        assertEquals(
            initialPillBounds,
            composeRule.onNodeWithContentDescription("Open Player").getUnclippedBoundsInRoot(),
        )

        composeRule.onNodeWithContentDescription("Open Details").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, detailsClicks)
        assertTrue(route is AppRoute.Description)
        assertEquals(
            initialPillBounds,
            composeRule.onNodeWithContentDescription("Open Player").getUnclippedBoundsInRoot(),
        )

        composeRule.onNodeWithContentDescription("Open Player").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, playerClicks)
        assertEquals(AppRoute.NowPlaying, route)
        assertEquals(
            initialPillBounds,
            composeRule.onNodeWithContentDescription("Open Player").getUnclippedBoundsInRoot(),
        )
    }

    @Test
    fun `kompakt sheet hides pinned PlayerSheetPagerPill`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = { route = AppRoute.NowPlaying },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Open Chapters").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open Player").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open Details").assertDoesNotExist()
        composeRule.onNodeWithText("-15s").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w412dp-h860dp-xhdpi")
    fun `wide sheet pinned PlayerSheetPagerPill ignores Chapters and Details when no episode while Player stays clickable`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        var chaptersClicks = 0
        var playerClicks = 0
        var detailsClicks = 0
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = true, nonEInkMode = true) {
                PodcastPlayerSheetHost(
                    route = route,
                    playbackState = samplePlaybackState(episodeUuid = null),
                    nowPlayingEpisode = null,
                    notesState = NotesChaptersUiState(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onExpandToNowPlaying = {
                        playerClicks++
                        route = AppRoute.NowPlaying
                    },
                    onCollapseToQueue = { route = AppRoute.Queue },
                    onOpenChapters = {
                        chaptersClicks++
                        route = AppRoute.Chapters("ep-0")
                    },
                    onOpenDescription = {
                        detailsClicks++
                        route = AppRoute.Description("ep-0")
                    },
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
                ) { miniPlayerDragModifier ->
                    QueueScreen(
                        queue = queue,
                        nowPlayingTitle = "",
                        isPlaying = false,
                        nonEInkMode = true,
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = { route = AppRoute.NowPlaying },
                        onTogglePlayPause = {},
                        pinnedBarModifier = miniPlayerDragModifier,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Open Chapters")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .performClick()
        composeRule.onNodeWithContentDescription("Open Details")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .performClick()
        composeRule.onNodeWithContentDescription("Open Player")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(0, chaptersClicks)
        assertEquals(0, detailsClicks)
        assertEquals(1, playerClicks)
        assertEquals(AppRoute.NowPlaying, route)
    }

    @Test
    @Config(qualifiers = "w360dp-h600dp-hdpi")
    fun `EInkPlayerHost hides PlayerSheetPagerPill on compact E-Ink across all 3 panes`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        val queue = sampleQueue()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                EInkPlayerHost(
                    route = route,
                    playbackState = samplePlaybackState(),
                    nowPlayingEpisode = queue.first(),
                    notesState = sampleNotes(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onOpenQueue = { route = AppRoute.Queue },
                    onOpenNowPlaying = { route = AppRoute.NowPlaying },
                    onOpenChapters = { route = AppRoute.Chapters("ep-0") },
                    onOpenDescription = { route = AppRoute.Description("ep-0") },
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
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Open Chapters").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open Player").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open Details").assertDoesNotExist()
        composeRule.onNodeWithText("-15s").assertIsDisplayed()

        route = AppRoute.Chapters("ep-0")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Chapters").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Open Chapters").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open Player").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open Details").assertDoesNotExist()

        route = AppRoute.Description("ep-0")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Details").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Open Chapters").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open Player").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open Details").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w412dp-h824dp-xhdpi")
    fun `EInkPlayerHost pins PlayerSheetPagerPill at exact same Y across panes and avoids EInkPagerBar overlap`() {
        var route by mutableStateOf<AppRoute>(AppRoute.NowPlaying)
        var hasEp by mutableStateOf(true)
        var chaptersClicks = 0
        var playerClicks = 0
        var detailsClicks = 0
        val queue = sampleQueue()
        val manyChapters = sampleChapters(count = 24)
        val manyBlocks = listOf(ShowNotesBlock(text = "Episode Overview", isHeading = true)) +
            (1..50).map { idx ->
                ShowNotesBlock(
                    text = "Paragraph $idx: Long show notes body text verifying pagination above the pinned pill in E-Ink mode.",
                )
            }
        val multiPageNotes = sampleNotes(chapters = manyChapters, blocks = manyBlocks)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                EInkPlayerHost(
                    route = route,
                    playbackState = samplePlaybackState(if (hasEp) "ep-0" else null),
                    nowPlayingEpisode = if (hasEp) queue.first() else null,
                    notesState = if (hasEp) multiPageNotes else NotesChaptersUiState(),
                    isLoggedIn = true,
                    playbackSpeed = 1.0f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
                    onOpenQueue = { route = AppRoute.Queue },
                    onOpenNowPlaying = {
                        playerClicks++
                        route = AppRoute.NowPlaying
                    },
                    onOpenChapters = {
                        chaptersClicks++
                        route = AppRoute.Chapters("ep-0")
                    },
                    onOpenDescription = {
                        detailsClicks++
                        route = AppRoute.Description("ep-0")
                    },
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
                )
            }
        }
        composeRule.waitForIdle()

        val nowPlayingPillBounds = composeRule.onNodeWithContentDescription("Open Player")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()

        // Navigate to multi-page Chapters via pill
        composeRule.onNodeWithContentDescription("Open Chapters").assertIsDisplayed().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        assertEquals(1, chaptersClicks)
        assertTrue(route is AppRoute.Chapters)

        val chaptersPillBounds = composeRule.onNodeWithContentDescription("Open Player")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertEquals(nowPlayingPillBounds.top, chaptersPillBounds.top)
        assertEquals(nowPlayingPillBounds.bottom, chaptersPillBounds.bottom)

        val chaptersPagerNextBounds = composeRule.onNodeWithText("Next")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Chapters EInkPagerBar (${chaptersPagerNextBounds.bottom}) strictly above pinned pill (${chaptersPillBounds.top})",
            chaptersPagerNextBounds.bottom <= chaptersPillBounds.top,
        )

        // Navigate to multi-page Description via pill
        composeRule.onNodeWithContentDescription("Open Details").assertIsDisplayed().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        assertEquals(1, detailsClicks)
        assertTrue(route is AppRoute.Description)

        val descriptionPillBounds = composeRule.onNodeWithContentDescription("Open Player")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertEquals(nowPlayingPillBounds.top, descriptionPillBounds.top)
        assertEquals(nowPlayingPillBounds.bottom, descriptionPillBounds.bottom)

        val descriptionPagerNextBounds = composeRule.onNodeWithText("Next")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Description EInkPagerBar (${descriptionPagerNextBounds.bottom}) strictly above pinned pill (${descriptionPillBounds.top})",
            descriptionPagerNextBounds.bottom <= descriptionPillBounds.top,
        )

        // Return to NowPlaying via pill
        composeRule.onNodeWithContentDescription("Open Player").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, playerClicks)
        assertEquals(AppRoute.NowPlaying, route)

        // hasEpisode = false disables Chapters and Details while keeping Player clickable
        hasEp = false
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Open Chapters")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .performClick()
        composeRule.onNodeWithContentDescription("Open Details")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .performClick()
        composeRule.onNodeWithContentDescription("Open Player")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(1, chaptersClicks)
        assertEquals(1, detailsClicks)
        assertEquals(2, playerClicks)
    }

    @Test
    fun `ShowNotesBlockText invokes updated onTimestampClick across recomposition when block timestamps are unchanged`() {
        val block = ShowNotesBlock(
            text = "01:15",
            timestamps = listOf(
                TimestampSpan(
                    startIndex = 0,
                    endIndex = 5,
                    label = "01:15",
                    positionMs = 75_000L,
                ),
            ),
        )
        val firstCalls = mutableListOf<Long>()
        val secondCalls = mutableListOf<Long>()
        var currentCallback by mutableStateOf<(Long) -> Unit>({ pos -> firstCalls += pos })

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ShowNotesBlockText(
                    block = block,
                    style = com.epod.eink.ui.theme.EInkTypography.body,
                    onTimestampClick = currentCallback,
                )
            }
        }
        composeRule.waitForIdle()

        // Recompose with a new callback while block.timestamps stays identical
        currentCallback = { pos -> secondCalls += pos }
        composeRule.waitForIdle()

        // Trigger via accessibility customAction
        val node = composeRule.onNodeWithText("01:15").fetchSemanticsNode()
        val actions = node.config[SemanticsActions.CustomActions]
        val seekAction = actions.first { it.label == "Seek to 01:15" }
        assertTrue(seekAction.action())
        assertTrue(firstCalls.isEmpty())
        assertEquals(listOf(75_000L), secondCalls)

        // Trigger via tap at start of timestamp text (indices 0 until 5)
        composeRule.onNodeWithText("01:15").performTouchInput { click(Offset(1f, 1f)) }
        composeRule.waitForIdle()
        assertTrue(firstCalls.isEmpty())
        assertEquals(listOf(75_000L, 75_000L), secondCalls)
    }
}
