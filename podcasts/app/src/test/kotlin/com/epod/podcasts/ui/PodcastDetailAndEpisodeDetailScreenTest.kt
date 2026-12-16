package com.epod.podcasts.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterSource
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.ParsedShowNotes
import com.epod.podcasts.data.PodcastDetailData
import com.epod.podcasts.data.PodcastDetailEpisode
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.ShowNotesBlock
import com.epod.podcasts.data.TimestampSpan
import com.epod.podcasts.ui.screens.EpisodeDetailScreen
import com.epod.podcasts.ui.screens.PodcastDetailScreen
import com.epod.podcasts.ui.screens.computePodcastDetailTopBarTitleAlpha
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class PodcastDetailAndEpisodeDetailScreenTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    private fun samplePodcastDetail(episodeCount: Int = 8): PodcastDetailData = PodcastDetailData(
        podcastUuid = "pod-1",
        title = "The E-Ink Dispatch",
        author = "Waveform Labs",
        description = "Deep dives into calm software, display physics, and deterministic playback engines.",
        artworkUrl = null,
        sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
        episodes = (1..episodeCount).map { idx ->
            PodcastDetailEpisode(
                uuid = "ep-$idx",
                podcastUuid = "pod-1",
                podcastTitle = "The E-Ink Dispatch",
                title = "Detail Episode $idx",
                enclosureUrl = "https://cdn.example.com/ep-$idx.mp3",
                publishedIso = "2026-12-04T10:00:00Z",
                publishedEpochMs = 1_796_378_400_000L - idx * 86_400_000L,
                durationSec = 1800L,
                playedUpToMs = 0L,
                playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
                isArchived = idx == episodeCount,
            )
        },
    )

    private fun sampleQueue(): List<QueuedEpisodeEntity> = listOf(
        QueuedEpisodeEntity(
            uuid = "ep-0",
            queuePosition = 0,
            podcastUuid = "pod-0",
            podcastTitle = "Active Show",
            title = "Active Head Episode",
            durationSec = 1800L,
            downloadStatus = DownloadStatus.DOWNLOADED,
        ),
    )

    @Test
    fun `PodcastDetailScreen E-Ink mode shows hero header, hides duplicate top-bar title on page 1, flips pages, and toggles sort order`() {
        val detail = samplePodcastDetail(episodeCount = 12)
        var newestFirst by mutableStateOf(true)
        var clickedUuid: String? = null
        var playNowUuid: String? = null
        var playNextUuid: String? = null
        var sortToggles = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                PodcastDetailScreen(
                    podcastUuid = "pod-1",
                    detailState = PodcastDetailUiState(
                        podcastUuid = "pod-1",
                        detail = if (newestFirst) detail else detail.copy(episodes = detail.episodes.reversed()),
                        newestFirst = newestFirst,
                    ),
                    queue = sampleQueue(),
                    nowPlayingTitle = "Active Head Episode",
                    nowPlayingPodcastTitle = "Active Show",
                    isPlaying = false,
                    nonEInkMode = false,
                    artworkBitmap = null,
                    playbackPositionMs = 60_000L,
                    playbackDurationMs = 1_800_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onRefresh = {},
                    onEpisodeClicked = { clickedUuid = it.uuid },
                    onPlayEpisodeNow = { playNowUuid = it.uuid },
                    onPlayEpisodeNext = { playNextUuid = it.uuid },
                    onPlayEpisodeLast = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                    onToggleSortOrder = {
                        sortToggles++
                        newestFirst = !newestFirst
                    },
                )
            }
        }
        composeRule.waitForIdle()

        // Page 1 hides duplicate title in top bar ("Back" only) and renders hero header once
        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back from The E-Ink Dispatch").assertDoesNotExist()
        assertEquals(1, composeRule.onAllNodesWithText("The E-Ink Dispatch").fetchSemanticsNodes().size)
        composeRule.onNodeWithText("Waveform Labs").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Expand Now Playing").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Sorted newest first, tap for oldest first").assertIsDisplayed()

        // Tap description -> opens description sheet and closes cleanly
        composeRule.onNodeWithContentDescription("Read full show description").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Close Description").performClick()
        composeRule.waitForIdle()

        // Tap episode -> opens EpisodeDetail
        composeRule.onNodeWithText("Detail Episode 1").performClick()
        composeRule.waitForIdle()
        assertEquals("ep-1", clickedUuid)

        // Long-press episode -> 3x1 Play Now | Play Next | Play Last
        composeRule.onNodeWithText("Detail Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()
        composeRule.onNodeWithText("Play Next").assertIsDisplayed()
        composeRule.onNodeWithText("Play Last").assertIsDisplayed()
        composeRule.onNodeWithText("Play Next").performClick()
        composeRule.waitForIdle()
        assertEquals("ep-1", playNextUuid)

        // Long-press Play Now
        composeRule.onNodeWithText("Detail Episode 2").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").performClick()
        composeRule.waitForIdle()
        assertEquals("ep-2", playNowUuid)

        // Swipe left flips to Page 2 where Page 1 hero header is hidden and top-bar shows show title
        composeRule.onNodeWithText("Detail Episode 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Waveform Labs").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Back from The E-Ink Dispatch").assertIsDisplayed()
        composeRule.onNodeWithText("The E-Ink Dispatch").assertIsDisplayed()

        // Tapping sort direction resets back to Page 1 and updates sort description
        composeRule.onNodeWithContentDescription("Sorted newest first, tap for oldest first").performClick()
        composeRule.waitForIdle()
        assertEquals(1, sortToggles)
        composeRule.onNodeWithContentDescription("Sorted oldest first, tap for newest first").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed()
        composeRule.onNodeWithText("Detail Episode 12").assertIsDisplayed()
    }

    @Test
    fun `PodcastDetailScreen Non-E-Ink top-bar title starts hidden and fades in on scroll, with swipe Play Next and long-press Play Now`() {
        assertEquals(0f, computePodcastDetailTopBarTitleAlpha(0, 0, 400), 0.001f)
        assertEquals(0f, computePodcastDetailTopBarTitleAlpha(0, 200, 400), 0.001f)
        assertTrue(computePodcastDetailTopBarTitleAlpha(0, 290, 400) in 0.45f..0.55f)
        assertEquals(1f, computePodcastDetailTopBarTitleAlpha(0, 360, 400), 0.001f)
        assertEquals(1f, computePodcastDetailTopBarTitleAlpha(1, 0, 400), 0.001f)

        val detail = samplePodcastDetail(episodeCount = 16)
        var playNowUuid: String? = null
        var playNextUuid: String? = null

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastDetailScreen(
                    podcastUuid = "pod-1",
                    detailState = PodcastDetailUiState(podcastUuid = "pod-1", detail = detail),
                    queue = sampleQueue(),
                    nowPlayingTitle = "Active Head Episode",
                    nowPlayingPodcastTitle = "Active Show",
                    isPlaying = true,
                    nonEInkMode = true,
                    artworkBitmap = null,
                    playbackPositionMs = 60_000L,
                    playbackDurationMs = 1_800_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onRefresh = {},
                    onEpisodeClicked = {},
                    onPlayEpisodeNow = { playNowUuid = it.uuid },
                    onPlayEpisodeNext = { playNextUuid = it.uuid },
                    onPlayEpisodeLast = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        // At top of scroll, top-bar title alpha == 0f -> Back contentDescription is "Back"
        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back from The E-Ink Dispatch").assertDoesNotExist()

        composeRule.onNodeWithText("Detail Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals("ep-1", playNowUuid)

        composeRule.onNodeWithText("Detail Episode 2").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(175f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals("ep-2", playNextUuid)

        // Scrolling past hero header fades top-bar title to 1f
        composeRule.onRoot().performTouchInput {
            swipeUp(startY = height * 0.75f, endY = height * 0.15f)
        }
        composeRule.onRoot().performTouchInput {
            swipeUp(startY = height * 0.75f, endY = height * 0.15f)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Back from The E-Ink Dispatch").assertIsDisplayed()
    }

    @Test
    fun `EpisodeDetailScreen E-Ink mode shows hero art, icon-only Play-Pause, 3 glyph buttons, stacked Details and Chapters, and quick-jump`() {
        val heroBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565).apply { eraseColor(Color.BLACK) }
        var epState by mutableStateOf(
            EpisodeDetailUiState(
                episodeUuid = "ep-1",
                podcastUuid = "pod-1",
                podcastTitle = "The E-Ink Dispatch",
                episodeTitle = "Designing Calm Pocket Software",
                durationSec = 2400L,
                playedUpToMs = 300_000L,
                playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
                isQueued = true,
                isActiveEpisode = true,
                isPlaying = true,
                showNotes = ParsedShowNotes(
                    plainText = "Intro at 02:00",
                    blocks = listOf(
                        ShowNotesBlock(
                            text = "Intro at 02:00",
                            timestamps = listOf(TimestampSpan(9, 14, "02:00", 120_000L)),
                        ),
                    ),
                ),
                chapters = listOf(
                    ChapterEntity("ep-1", 0, 0L, 120_000L, "Opening", source = ChapterSource.PODCAST_INDEX_JSON),
                    ChapterEntity("ep-1", 1, 120_000L, 600_000L, "Deep Dive", source = ChapterSource.PODCAST_INDEX_JSON),
                ),
            ),
        )
        var openedPodcast: String? = null
        var pausedCalls = 0
        var playCalls = 0
        var removedCalls = 0
        var markPlayedCalls = 0
        var markUnplayedCalls = 0
        var seekMs: Long? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EpisodeDetailScreen(
                    episodeState = epState,
                    queue = sampleQueue(),
                    nowPlayingTitle = "Active Head Episode",
                    nowPlayingPodcastTitle = "Active Show",
                    isPlaying = true,
                    nonEInkMode = false,
                    artworkBitmap = null,
                    playbackPositionMs = 150_000L,
                    playbackDurationMs = 2_400_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onOpenPodcast = { openedPodcast = it },
                    onPlay = { playCalls++ },
                    onPause = { pausedCalls++ },
                    onPlayNext = {},
                    onPlayLast = {},
                    onRemoveFromUpNext = { removedCalls++ },
                    onMarkPlayed = { markPlayedCalls++ },
                    onMarkUnplayed = { markUnplayedCalls++ },
                    onChapterOrTimestampClick = { seekMs = it },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                    cachedArtworkLookup = { heroBmp },
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Intro at 02:00").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()

        // E-Ink mode omits PinnedNowPlayingBar on EpisodeDetailScreen and has no "Show Notes" tab
        composeRule.onNodeWithContentDescription("Expand Now Playing").assertDoesNotExist()
        assertTrue(composeRule.onAllNodesWithText("Show Notes").fetchSemanticsNodes().isEmpty())

        // Hero art + podcast link open podcast
        composeRule.onNodeWithContentDescription("Open podcast artwork: The E-Ink Dispatch").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Open podcast: The E-Ink Dispatch").performClick()
        composeRule.waitForIdle()
        assertEquals("pod-1", openedPodcast)

        // Icon-only Play/Pause button: no "Play" or "Pause" text node, semantic contentDescription present
        assertTrue(composeRule.onAllNodesWithText("Pause").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Play").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithContentDescription("Pause").performClick()
        composeRule.waitForIdle()
        assertEquals(1, pausedCalls)

        // When queued: Play Next, Play Last, Remove (no Played/Unplayed button)
        composeRule.onNodeWithText("Play Next").assertIsDisplayed()
        composeRule.onNodeWithText("Play Last").assertIsDisplayed()
        composeRule.onNodeWithText("Remove").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, removedCalls)

        // Switch state to unqueued, paused, IN_PROGRESS -> shows Play icon-only, hides Remove, shows Played
        epState = epState.copy(
            isPlaying = false,
            isActiveEpisode = false,
            isQueued = false,
            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Play").performClick()
        composeRule.onNodeWithText("Played").performClick()
        composeRule.waitForIdle()
        assertEquals(1, playCalls)
        assertEquals(1, markPlayedCalls)

        // Switch state to COMPLETED -> shows Unplayed
        epState = epState.copy(playingStatus = EpisodePlayingStatus.COMPLETED.code)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unplayed").performClick()
        composeRule.waitForIdle()
        assertEquals(1, markUnplayedCalls)

        // Details section visible on Page 1; quick-jump jumps directly to Chapters page and back
        composeRule.onNodeWithText("DETAILS").assertIsDisplayed()
        composeRule.onNodeWithText("Chapters (2) \u2192").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Deep Dive").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("CHAPTERS (2)").assertIsDisplayed()
        composeRule.onNodeWithText("Deep Dive").performClick()
        composeRule.waitForIdle()
        assertEquals(120_000L, seekMs)

        composeRule.onNodeWithText("\u2190 Details").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("DETAILS").assertIsDisplayed()
    }

    @Test
    fun `EpisodeDetailScreen Tonal mode stacks Details and Chapters with quick-jump and PinnedNowPlayingBar`() {
        var seekMs: Long? = null
        val longBlocks = (1..10).map { idx ->
            ShowNotesBlock(text = "Show notes paragraph $idx with enough detail to push Chapters below the fold.")
        }
        val epState = EpisodeDetailUiState(
            episodeUuid = "ep-1",
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            episodeTitle = "Designing Calm Pocket Software",
            durationSec = 2400L,
            isQueued = false,
            showNotes = ParsedShowNotes(
                plainText = longBlocks.joinToString("\n\n") { it.text },
                blocks = longBlocks,
            ),
            chapters = listOf(
                ChapterEntity("ep-1", 0, 0L, 120_000L, "Opening", source = ChapterSource.PODCAST_INDEX_JSON),
            ),
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EpisodeDetailScreen(
                    episodeState = epState,
                    queue = sampleQueue(),
                    nowPlayingTitle = "Active Head Episode",
                    nowPlayingPodcastTitle = "Active Show",
                    isPlaying = false,
                    nonEInkMode = true,
                    artworkBitmap = null,
                    playbackPositionMs = 60_000L,
                    playbackDurationMs = 1_800_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onOpenPodcast = {},
                    onPlay = {},
                    onPause = {},
                    onPlayNext = {},
                    onPlayLast = {},
                    onRemoveFromUpNext = {},
                    onMarkPlayed = {},
                    onMarkUnplayed = {},
                    onChapterOrTimestampClick = { seekMs = it },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Expand Now Playing").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Show Notes").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("Details").assertIsDisplayed()
        composeRule.onNodeWithText("Chapters (1)").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Opening").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("CHAPTERS (1)").assertIsDisplayed()
        composeRule.onNodeWithText("Opening").performClick()
        composeRule.waitForIdle()
        assertEquals(0L, seekMs)
    }

    @Test
    fun `PodcastDetailScreen shows offline pull-to-refresh empty state when errorMessage is set in E-Ink and Tonal modes`() {
        var nonEInkMode by mutableStateOf(false)
        val offlineDetail = PodcastDetailData(
            podcastUuid = "pod-1",
            title = "The E-Ink Dispatch",
            author = "Waveform Labs",
            description = "",
            artworkUrl = null,
            sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
            episodes = emptyList(),
            isFromOfflineFallback = true,
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                PodcastDetailScreen(
                    podcastUuid = "pod-1",
                    detailState = PodcastDetailUiState(
                        podcastUuid = "pod-1",
                        detail = offlineDetail,
                        isLoading = false,
                        errorMessage = "Unable to load podcast episodes.\nPull down to refresh.",
                    ),
                    queue = sampleQueue(),
                    nowPlayingTitle = "Active Head Episode",
                    nowPlayingPodcastTitle = "Active Show",
                    isPlaying = false,
                    nonEInkMode = nonEInkMode,
                    artworkBitmap = null,
                    playbackPositionMs = 0L,
                    playbackDurationMs = 1_800_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onRefresh = {},
                    onEpisodeClicked = {},
                    onPlayEpisodeNow = {},
                    onPlayEpisodeNext = {},
                    onPlayEpisodeLast = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unable to load podcast episodes.\nPull down to refresh.").assertIsDisplayed()

        nonEInkMode = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unable to load podcast episodes.\nPull down to refresh.").assertIsDisplayed()
    }

    @Test
    fun `PodcastDetailScreen Non-E-Ink toggles sort order via SortDirectionGlyph`() {
        val detail = samplePodcastDetail(episodeCount = 6)
        var newestFirst by mutableStateOf(true)
        var sortToggles = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                PodcastDetailScreen(
                    podcastUuid = "pod-1",
                    detailState = PodcastDetailUiState(
                        podcastUuid = "pod-1",
                        detail = if (newestFirst) detail else detail.copy(episodes = detail.episodes.reversed()),
                        newestFirst = newestFirst,
                    ),
                    queue = sampleQueue(),
                    nowPlayingTitle = "Active Head Episode",
                    nowPlayingPodcastTitle = "Active Show",
                    isPlaying = false,
                    nonEInkMode = true,
                    artworkBitmap = null,
                    playbackPositionMs = 60_000L,
                    playbackDurationMs = 1_800_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onRefresh = {},
                    onEpisodeClicked = {},
                    onPlayEpisodeNow = {},
                    onPlayEpisodeNext = {},
                    onPlayEpisodeLast = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                    onToggleSortOrder = {
                        sortToggles++
                        newestFirst = !newestFirst
                    },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Sorted newest first, tap for oldest first")
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(1, sortToggles)
        composeRule.onNodeWithContentDescription("Sorted oldest first, tap for newest first").assertIsDisplayed()
    }

    @Test
    fun `EpisodeDetailScreen E-Ink with empty show notes and chapters uses Top back-jump label and clean pagination`() {
        val epState = EpisodeDetailUiState(
            episodeUuid = "ep-no-notes",
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            episodeTitle = "Chapters Only Episode",
            durationSec = 1800L,
            playedUpToMs = 0L,
            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
            isQueued = false,
            showNotes = ParsedShowNotes(plainText = "", blocks = emptyList()),
            chapters = listOf(
                ChapterEntity("ep-no-notes", 0, 0L, 300_000L, "Part One", source = ChapterSource.PODCAST_INDEX_JSON),
                ChapterEntity("ep-no-notes", 1, 300_000L, 900_000L, "Part Two", source = ChapterSource.PODCAST_INDEX_JSON),
            ),
        )

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EpisodeDetailScreen(
                    episodeState = epState,
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    nowPlayingPodcastTitle = "",
                    isPlaying = false,
                    nonEInkMode = false,
                    artworkBitmap = null,
                    playbackPositionMs = 0L,
                    playbackDurationMs = 1_800_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onOpenPodcast = {},
                    onPlay = {},
                    onPause = {},
                    onPlayNext = {},
                    onPlayLast = {},
                    onRemoveFromUpNext = {},
                    onMarkPlayed = {},
                    onMarkUnplayed = {},
                    onChapterOrTimestampClick = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Page 1 omits DETAILS section and shows 1 / 2 pagination pill + Chapters quick-jump
        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("DETAILS").assertDoesNotExist()
        composeRule.onNodeWithText("Chapters (2) \u2192").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Part One").fetchSemanticsNodes().isNotEmpty()
        }

        // Chapters header shows "<- Top" back-jump instead of "<- Details" and returns cleanly to Page 1
        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("CHAPTERS (2)").assertIsDisplayed()
        composeRule.onNodeWithText("\u2190 Details").assertDoesNotExist()
        composeRule.onNodeWithText("\u2190 Top").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Chapters Only Episode").assertIsDisplayed()
    }
}
