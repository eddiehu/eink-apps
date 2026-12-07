package com.epod.podcasts.ui

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.PodcastsAnimatedShellRoute
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterSource
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.ParsedShowNotes
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.ShowNotesBlock
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.resolveAnimatedShellParent
import com.epod.podcasts.toAnimatedShellRoute
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.screens.ChaptersScreen
import com.epod.podcasts.ui.screens.DescriptionScreen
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
    fun `3-pane HorizontalPager swipes between Chapters NowPlaying and Description and dot indicator switches panes`() {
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
        composeRule.onNodeWithContentDescription("Player page 2 of 3").assertIsDisplayed()

        // Swipe right -> Chapters (page 0)
        composeRule.onNodeWithText("SP").performTouchInput {
            swipeRight(startX = centerX - 180f, endX = centerX + 180f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Chapters("ep-0"), route)
        composeRule.onNodeWithContentDescription("Player page 1 of 3").assertIsDisplayed()

        // Tap Description dot -> smoothly animates to Description (page 2)
        composeRule.onNodeWithContentDescription("Description").performClick()
        composeRule.waitForIdle()
        assertEquals(AppRoute.Description("ep-0"), route)
        composeRule.onNodeWithContentDescription("Player page 3 of 3").assertIsDisplayed()

        // Swipe right -> back to NowPlaying (page 1)
        composeRule.onNodeWithText("Episode Overview").performTouchInput { swipeRight() }
        composeRule.waitForIdle()
        assertEquals(AppRoute.NowPlaying, route)
        composeRule.onNodeWithContentDescription("Player page 2 of 3").assertIsDisplayed()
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
        composeRule.onNodeWithContentDescription("Player page 2 of 3").assertIsDisplayed()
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
        composeRule.onNodeWithContentDescription("Player page 2 of 3").assertIsDisplayed()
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
    fun `E-Ink mode disables LocalEInkAnimationsEnabled so zero sheet or background QueueScreen overhead`() {
        var animationsEnabled: Boolean? = null

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                animationsEnabled = LocalEInkAnimationsEnabled.current
                BasicText("E-Ink Direct", modifier = Modifier.fillMaxSize())
            }
        }
        composeRule.waitForIdle()
        assertEquals(false, animationsEnabled)
    }
}
