package com.epod.podcasts.ui

import android.app.Application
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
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
import org.junit.Assert.assertEquals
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
    fun `PodcastDetailScreen E-Ink mode shows header, description sheet, 3x1 long-press, page flip, and PinnedNowPlayingBar`() {
        val detail = samplePodcastDetail(episodeCount = 12)
        var clickedUuid: String? = null
        var playNowUuid: String? = null
        var playNextUuid: String? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                PodcastDetailScreen(
                    podcastUuid = "pod-1",
                    detailState = PodcastDetailUiState(podcastUuid = "pod-1", detail = detail),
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
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Waveform Labs").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Expand Now Playing").assertIsDisplayed()
        composeRule.onNodeWithText("1 / 3").assertIsDisplayed()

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

        // Swipe left flips to Page 2 where Page 1 header is hidden
        composeRule.onNodeWithText("Detail Episode 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 / 3").assertIsDisplayed()
        composeRule.onNodeWithText("Waveform Labs").assertDoesNotExist()
    }

    @Test
    fun `PodcastDetailScreen Tonal mode supports swipe Play Next and long-press Play Now`() {
        val detail = samplePodcastDetail(episodeCount = 3)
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
    }

    @Test
    fun `EpisodeDetailScreen handles Play-Pause, Remove visibility, Mark Played-Unplayed, Podcast click, and Show Notes vs Chapters`() {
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
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Intro at 02:00").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()

        // E-Ink mode omits PinnedNowPlayingBar on EpisodeDetailScreen
        composeRule.onNodeWithContentDescription("Expand Now Playing").assertDoesNotExist()

        // Tapping Podcast title opens podcast
        composeRule.onNodeWithContentDescription("Open podcast: The E-Ink Dispatch").performClick()
        composeRule.waitForIdle()
        assertEquals("pod-1", openedPodcast)

        // Pause when active & playing
        composeRule.onNodeWithText("Pause").performClick()
        composeRule.waitForIdle()
        assertEquals(1, pausedCalls)

        // Remove & Mark Played
        composeRule.onNodeWithText("Remove").performClick()
        composeRule.onNodeWithText("Mark Played").performClick()
        composeRule.waitForIdle()
        assertEquals(1, removedCalls)
        assertEquals(1, markPlayedCalls)

        // Switch state to unqueued, paused, COMPLETED -> shows Play, hides Remove, shows Mark Unplayed
        epState = epState.copy(
            isPlaying = false,
            isActiveEpisode = false,
            isQueued = false,
            playingStatus = EpisodePlayingStatus.COMPLETED.code,
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").assertDoesNotExist()
        composeRule.onNodeWithText("Play").performClick()
        composeRule.onNodeWithText("Mark Unplayed").performClick()
        composeRule.waitForIdle()
        assertEquals(1, playCalls)
        assertEquals(1, markUnplayedCalls)

        // Switch to Chapters (2) tab and tap a chapter
        composeRule.onNodeWithText("Chapters (2)").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Deep Dive").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Deep Dive").performClick()
        composeRule.waitForIdle()
        assertEquals(120_000L, seekMs)
    }

    @Test
    fun `EpisodeDetailScreen Tonal mode renders unified LazyColumn with Chapters and PinnedNowPlayingBar`() {
        var seekMs: Long? = null
        val epState = EpisodeDetailUiState(
            episodeUuid = "ep-1",
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            episodeTitle = "Designing Calm Pocket Software",
            durationSec = 2400L,
            isQueued = false,
            showNotes = ParsedShowNotes(
                plainText = "Body",
                blocks = listOf(ShowNotesBlock(text = "Show notes paragraph one.")),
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
        composeRule.onNodeWithText("Show notes paragraph one.").assertIsDisplayed()
        composeRule.onNodeWithText("Chapters (1)").performClick()
        composeRule.waitForIdle()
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
}
