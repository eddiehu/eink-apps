package com.epod.podcasts.screenshot

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.AppRoute
import com.epod.podcasts.ui.EpisodeDetailUiState
import com.epod.podcasts.ui.LoginUiState
import com.epod.podcasts.ui.NotesChaptersUiState
import com.epod.podcasts.ui.NowPlayingTopBarMode
import com.epod.podcasts.ui.PodcastDetailUiState
import com.epod.podcasts.ui.PodcastsHomeTab
import com.epod.podcasts.ui.screens.ChaptersScreen
import com.epod.podcasts.ui.screens.DescriptionScreen
import com.epod.podcasts.ui.screens.EInkPlayerHost
import com.epod.podcasts.ui.screens.EpisodeDetailScreen
import com.epod.podcasts.ui.screens.LoginScreen
import com.epod.podcasts.ui.screens.NowPlayingScreen
import com.epod.podcasts.ui.screens.PLAYER_PAGE_NOW_PLAYING
import com.epod.podcasts.ui.screens.PlayerSheetPagerPill
import com.epod.podcasts.ui.screens.PodcastDetailScreen
import com.epod.podcasts.ui.screens.QueueScreen
import com.epod.podcasts.ui.screens.QueueScreenActions
import com.epod.podcasts.ui.screens.QueueScreenState
import com.epod.podcasts.ui.screens.SettingsScreen
import com.epod.podcasts.ui.screens.computeNowPlayingLayoutMetrics
import com.github.takahirom.roborazzi.captureRoboImage
import java.time.Instant
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.ChapterSource
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailData
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.db.SubscribedPodcastEntity
import com.epod.podcasts.data.media.ParsedShowNotes
import com.epod.podcasts.data.media.ShowNotesBlock
import com.epod.podcasts.data.media.TimestampSpan

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class PodcastsKompaktScreenshotTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true, fixedLocaleUtc = true)

    @Test
    fun loginScreen_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                LoginScreen(
                    loginState = LoginUiState(),
                    onSignIn = { _, _ -> },
                    onInputChanged = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun queueScreen_einkDay() {
        val queue = sampleQueue()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        nonEInkMode = false,
                        isSyncing = false,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun queueScreen_einkNight() {
        val queue = sampleQueue()
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        nonEInkMode = false,
                        isSyncing = false,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun nowPlayingScreen_einkDay() {
        val queue = sampleQueue()
        val nowPlaying = queue.first()
        val artwork = createDeterministicArtworkBitmap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                NowPlayingScreen(
                    playbackState = PlaybackState(
                        episodeUuid = nowPlaying.uuid,
                        podcastUuid = nowPlaying.podcastUuid,
                        podcastTitle = nowPlaying.podcastTitle,
                        episodeTitle = nowPlaying.title,
                        isPlaying = true,
                        isBuffering = false,
                        positionMs = 18 * 60_000L + 24_000L,
                        durationMs = 47 * 60_000L,
                        playbackSpeed = 1.2f,
                    ),
                    nowPlayingEpisode = nowPlaying,
                    chapters = sampleChapters(),
                    playbackSpeed = 1.2f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = artwork,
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
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun nowPlayingScreen_einkNight() {
        val queue = sampleQueue()
        val nowPlaying = queue.first()
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                NowPlayingScreen(
                    playbackState = PlaybackState(
                        episodeUuid = nowPlaying.uuid,
                        podcastUuid = nowPlaying.podcastUuid,
                        podcastTitle = nowPlaying.podcastTitle,
                        episodeTitle = nowPlaying.title,
                        isPlaying = false,
                        isBuffering = false,
                        positionMs = 18 * 60_000L + 24_000L,
                        durationMs = 47 * 60_000L,
                        playbackSpeed = 1.0f,
                    ),
                    nowPlayingEpisode = nowPlaying,
                    chapters = sampleChapters(),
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
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun chaptersScreen_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                ChaptersScreen(
                    chapters = sampleChapters(),
                    episodeUuid = "ep-1",
                    isLoading = false,
                    activeChapterIndex = 1,
                    onCollapseToQueue = {},
                    onSwipeToNowPlaying = {},
                    onChapterClick = {},
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Introduction").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun descriptionScreen_einkDay() {
        val blocks = listOf(
            ShowNotesBlock(text = "Overview", isHeading = true),
            ShowNotesBlock(
                text = "At 04:15 we examine waveform tuning for Carta 1300 panels and why zero-animation transitions avoid ghosting.",
                timestamps = listOf(
                    TimestampSpan(
                        startIndex = 3,
                        endIndex = 8,
                        label = "04:15",
                        positionMs = 255_000L,
                    ),
                ),
            ),
            ShowNotesBlock(
                text = "At 16:30 we cover 0 Hz screen-off lifecycle gating and offline chapter extraction from ID3 and MP4 atoms.",
                timestamps = listOf(
                    TimestampSpan(
                        startIndex = 3,
                        endIndex = 8,
                        label = "16:30",
                        positionMs = 990_000L,
                    ),
                ),
            ),
        )
        val notesState = NotesChaptersUiState(
            episodeUuid = "ep-1",
            podcastTitle = "The E-Ink Dispatch",
            episodeTitle = "Designing Calm Pocket Software",
            isLoading = false,
            showNotes = ParsedShowNotes(
                plainText = blocks.joinToString("\n\n") { it.text },
                blocks = blocks,
            ),
            chapters = sampleChapters(),
        )
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                DescriptionScreen(
                    notesState = notesState,
                    fallbackPodcastTitle = "The E-Ink Dispatch",
                    fallbackEpisodeTitle = "Designing Calm Pocket Software",
                    onCollapseToQueue = {},
                    onSwipeToNowPlaying = {},
                    onTimestampClick = {},
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Overview").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settingsScreen_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                SettingsScreen(
                    nightModeSetting = NightModeSetting.OFF,
                    wifiOnlyDownloads = true,
                    accountEmail = "listener@example.com",
                    nonEInkMode = false,
                    onBack = {},
                    onSetWifiOnlyDownloads = {},
                    onSetNonEInkMode = {},
                    onOpenAppearance = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun feedScreen_einkDay() {
        val queue = sampleQueue()
        val feed = sampleFeedEpisodes()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        selectedTab = PodcastsHomeTab.FEED,
                        feedEpisodes = feed,
                        nonEInkMode = false,
                        isSyncing = false,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                        nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun queueScreen_longPressMenu_einkDay() {
        val queue = sampleQueue()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        selectedTab = PodcastsHomeTab.UP_NEXT,
                        nonEInkMode = false,
                        isSyncing = false,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                        nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.onNodeWithText("Why Deterministic State Machines Age Well")
            .performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun queueScreen_nonEInkTonal_swipeAction() {
        val queue = sampleQueue()
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        selectedTab = PodcastsHomeTab.UP_NEXT,
                        nonEInkMode = true,
                        isSyncing = false,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                        nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.onNodeWithText("Why Deterministic State Machines Age Well")
            .performTouchInput {
                down(Offset(width * 0.65f, centerY))
                moveTo(Offset(width * 0.10f, centerY))
            }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h800dp-xhdpi", application = Application::class)
    fun queueScreen_phone_nonEInkTonal() {
        capturePhoneTintedQueue(
            artwork = createDeterministicArtworkBitmap(),
            nightMode = false,
            lightTheme = LightColorTheme.LIGHT_GRAY,
        )
    }

    private fun capturePhoneTintedQueue(
        artwork: Bitmap,
        nightMode: Boolean,
        lightTheme: LightColorTheme = LightColorTheme.LIGHT_GRAY,
        darkTheme: DarkColorTheme = DarkColorTheme.DARK_GRAY,
    ) {
        val queue = sampleQueue()
        composeRule.setContent {
            EInkTheme(
                nightMode = nightMode,
                nonEInkMode = true,
                lightColorTheme = lightTheme,
                darkColorTheme = darkTheme,
            ) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        selectedTab = PodcastsHomeTab.UP_NEXT,
                        nonEInkMode = true,
                        isSyncing = false,
                        artworkBitmap = artwork,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                        nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun feedScreen_largeScale_einkDay() {
        val queue = sampleQueue()
        val feed = sampleFeedEpisodes()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        selectedTab = PodcastsHomeTab.FEED,
                        feedEpisodes = feed,
                        nonEInkMode = false,
                        isSyncing = false,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                        nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun queueScreen_largeScale_longPressMenu_einkDay() {
        val queue = sampleQueue()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        selectedTab = PodcastsHomeTab.UP_NEXT,
                        nonEInkMode = false,
                        isSyncing = false,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                        nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.onNodeWithText("Why Deterministic State Machines Age Well")
            .performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun nowPlayingScreen_largeScale_einkDay() {
        val queue = sampleQueue()
        val nowPlaying = queue.first()
        val artwork = createDeterministicArtworkBitmap()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                NowPlayingScreen(
                    playbackState = PlaybackState(
                        episodeUuid = nowPlaying.uuid,
                        podcastUuid = nowPlaying.podcastUuid,
                        podcastTitle = nowPlaying.podcastTitle,
                        episodeTitle = nowPlaying.title,
                        isPlaying = true,
                        isBuffering = false,
                        positionMs = 18 * 60_000L + 24_000L,
                        durationMs = 47 * 60_000L,
                        playbackSpeed = 1.2f,
                    ),
                    nowPlayingEpisode = nowPlaying,
                    chapters = sampleChapters(),
                    playbackSpeed = 1.2f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = artwork,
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
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    @Config(qualifiers = "w412dp-h860dp-xhdpi")
    fun nowPlayingScreen_slabPhone_tonalDark() {
        captureWaveformWideNowPlayingTonalDark()
    }

    @Test
    @Config(qualifiers = "w360dp-h600dp-hdpi")
    fun nowPlayingScreen_kompaktWideDpi_einkDay() {
        val queue = sampleQueue()
        val nowPlaying = queue.first()
        val artwork = createDeterministicArtworkBitmap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                NowPlayingScreen(
                    playbackState = PlaybackState(
                        episodeUuid = nowPlaying.uuid,
                        podcastUuid = nowPlaying.podcastUuid,
                        podcastTitle = nowPlaying.podcastTitle,
                        episodeTitle = nowPlaying.title,
                        isPlaying = true,
                        isBuffering = false,
                        positionMs = 18 * 60_000L + 24_000L,
                        durationMs = 47 * 60_000L,
                        playbackSpeed = 1.2f,
                    ),
                    nowPlayingEpisode = nowPlaying,
                    chapters = sampleChapters(),
                    playbackSpeed = 1.2f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = artwork,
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
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    @Config(qualifiers = "w412dp-h824dp-xhdpi")
    fun einkPlayerHost_largeEink_nowPlaying_day() {
        val queue = sampleQueue()
        val nowPlaying = queue.first()
        val artwork = createDeterministicArtworkBitmap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkPlayerHost(
                    route = AppRoute.NowPlaying,
                    playbackState = PlaybackState(
                        episodeUuid = nowPlaying.uuid,
                        podcastUuid = nowPlaying.podcastUuid,
                        podcastTitle = nowPlaying.podcastTitle,
                        episodeTitle = nowPlaying.title,
                        isPlaying = true,
                        isBuffering = false,
                        positionMs = 18 * 60_000L + 24_000L,
                        durationMs = 47 * 60_000L,
                        playbackSpeed = 1.2f,
                    ),
                    nowPlayingEpisode = nowPlaying,
                    notesState = sampleMultiPageNotesState(),
                    isLoggedIn = true,
                    playbackSpeed = 1.2f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = artwork,
                    onOpenQueue = {},
                    onOpenNowPlaying = {},
                    onOpenChapters = {},
                    onOpenDescription = {},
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
        composeRule.onRoot().captureRoboImage()
    }

    private fun captureWaveformWideNowPlayingTonalDark() {
        val artwork = createWaveformArtworkBitmap()
        composeRule.setContent {
            EInkTheme(
                nightMode = true,
                nonEInkMode = true,
                darkColorTheme = DarkColorTheme.NAVY,
            ) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(EInkTheme.colors.background),
                ) {
                    val metrics = computeNowPlayingLayoutMetrics(
                        viewportWidthDp = maxWidth.value,
                        viewportHeightDp = maxHeight.value,
                    )
                    Column(modifier = Modifier.fillMaxSize()) {
                        NowPlayingScreen(
                            playbackState = PlaybackState(
                                episodeUuid = "ep-wide-1",
                                podcastUuid = "pod-waveform",
                                podcastTitle = "WAVEFORM: THE MKBHD PODCAST",
                                episodeTitle = "Cybertruck Ending Production Next Year!",
                                isPlaying = true,
                                isBuffering = false,
                                positionMs = (58 * 60 + 13) * 1000L,
                                durationMs = ((58 + 43) * 60 + 50) * 1000L,
                                playbackSpeed = 2.0f,
                            ),
                            nowPlayingEpisode = null,
                            chapters = emptyList(),
                            playbackSpeed = 2.0f,
                            topBarMode = NowPlayingTopBarMode.Default,
                            artworkBitmap = artwork,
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
                            showBottomPagerFooter = false,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                        PlayerSheetPagerPill(
                            selectedPage = PLAYER_PAGE_NOW_PLAYING,
                            hasEpisode = true,
                            onSelectChapters = {},
                            onSelectPlayer = {},
                            onSelectDetails = {},
                            bottomPaddingDp = metrics.bottomFooterPaddingDp.dp,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settingsScreen_nonEInkTonal() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                SettingsScreen(
                    nightModeSetting = NightModeSetting.OFF,
                    wifiOnlyDownloads = true,
                    accountEmail = "listener@example.com",
                    nonEInkMode = true,
                    lightColorTheme = LightColorTheme.SEPIA,
                    onBack = {},
                    onSetWifiOnlyDownloads = {},
                    onSetNonEInkMode = {},
                    onOpenAppearance = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun settingsScreen_largeScale_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                SettingsScreen(
                    nightModeSetting = NightModeSetting.OFF,
                    wifiOnlyDownloads = true,
                    accountEmail = "listener@example.com",
                    nonEInkMode = false,
                    onBack = {},
                    onSetWifiOnlyDownloads = {},
                    onSetNonEInkMode = {},
                    onOpenAppearance = {},
                    uiFontSummary = "Lato \u00B7 140%",
                    onOpenUiFontPicker = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun queueScreen_kompakt_nonEInkTonal_140Scale() {
        val queue = sampleQueue()
        val artwork = createColoredArtworkBitmap(
            primaryRgb = Color.rgb(104, 48, 176),
            accentRgb = Color.rgb(220, 236, 62),
        )
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.LIGHT_GRAY,
                uiFontScalePercent = 140,
            ) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        selectedTab = PodcastsHomeTab.UP_NEXT,
                        nonEInkMode = true,
                        isSyncing = false,
                        artworkBitmap = artwork,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                        nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    ),
                    actions = QueueScreenActions(
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun loginScreen_largeScale_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                LoginScreen(
                    loginState = LoginUiState(),
                    onSignIn = { _, _ -> },
                    onInputChanged = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun chaptersScreen_largeScale_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                ChaptersScreen(
                    chapters = sampleChapters(),
                    episodeUuid = "ep-1",
                    isLoading = false,
                    activeChapterIndex = 1,
                    onCollapseToQueue = {},
                    onSwipeToNowPlaying = {},
                    onChapterClick = {},
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Introduction").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun descriptionScreen_largeScale_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                DescriptionScreen(
                    notesState = sampleNotesState(),
                    fallbackPodcastTitle = "The E-Ink Dispatch",
                    fallbackEpisodeTitle = "Designing Calm Pocket Software",
                    onCollapseToQueue = {},
                    onSwipeToNowPlaying = {},
                    onTimestampClick = {},
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Overview").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastsTab_grid3_einkDay() {
        val queue = sampleQueue()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        selectedTab = PodcastsHomeTab.PODCASTS,
                        subscribedPodcasts = sampleSubscribedPodcasts(),
                        podcastsLayoutMode = PodcastsLayoutMode.GRID_3,
                        podcastsShowTitles = true,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                    ),
                    actions = QueueScreenActions(
                        cachedThumbnailLookup = { thumbs[it] },
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastsTab_grid2_140Scale_einkDay() {
        val queue = sampleQueue()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        selectedTab = PodcastsHomeTab.PODCASTS,
                        subscribedPodcasts = sampleSubscribedPodcasts(),
                        podcastsLayoutMode = PodcastsLayoutMode.GRID_2,
                        podcastsShowTitles = true,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                    ),
                    actions = QueueScreenActions(
                        cachedThumbnailLookup = { thumbs[it] },
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastsTab_list_nonEInkTonal() {
        val queue = sampleQueue()
        val thumbs = sampleThumbnailMap()
        val headArt = createColoredArtworkBitmap(Color.rgb(20, 110, 120), Color.WHITE)
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true, lightColorTheme = LightColorTheme.SEPIA) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = true,
                        selectedTab = PodcastsHomeTab.PODCASTS,
                        subscribedPodcasts = sampleSubscribedPodcasts(),
                        podcastsLayoutMode = PodcastsLayoutMode.LIST,
                        podcastsShowTitles = true,
                        nonEInkMode = true,
                        artworkBitmap = headArt,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                    ),
                    actions = QueueScreenActions(
                        cachedThumbnailLookup = { thumbs[it] },
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastsSortAndViewSheet_140Scale_einkDay() {
        val queue = sampleQueue()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                QueueScreen(
                    state = QueueScreenState(
                        queue = queue,
                        nowPlayingTitle = queue.first().title,
                        isPlaying = false,
                        selectedTab = PodcastsHomeTab.PODCASTS,
                        subscribedPodcasts = sampleSubscribedPodcasts(),
                        podcastsLayoutMode = PodcastsLayoutMode.GRID_3,
                        podcastsSortOrder = PodcastsSortOrder.RECENTLY_UPDATED,
                        podcastsShowTitles = true,
                        nowPlayingPodcastTitle = queue.first().podcastTitle,
                        playbackPositionMs = 18 * 60_000L,
                        playbackDurationMs = 47 * 60_000L,
                    ),
                    actions = QueueScreenActions(
                        cachedThumbnailLookup = { thumbs[it] },
                        onSyncNow = {},
                        onOpenSettings = {},
                        onEpisodeClicked = {},
                        onOpenNowPlaying = {},
                        onTogglePlayPause = {},
                    ),
                )
            }
        }
        composeRule.onNodeWithContentDescription("Podcasts View & Sort").performClick()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastDetailScreen_einkDay() {
        val queue = sampleQueue()
        val detail = samplePodcastDetailData()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                PodcastDetailScreen(
                    podcastUuid = detail.podcastUuid,
                    detailState = PodcastDetailUiState(podcastUuid = detail.podcastUuid, detail = detail),
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    isPlaying = true,
                    nonEInkMode = false,
                    artworkBitmap = thumbs[detail.podcastUuid],
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onRefresh = {},
                    onEpisodeClicked = {},
                    onPlayEpisodeNow = {},
                    onPlayEpisodeNext = {},
                    onPlayEpisodeLast = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                    cachedThumbnailLookup = { thumbs[it] },
                    cachedArtworkLookup = { thumbs[it] },
                    nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastDetailScreen_140Scale_einkDay() {
        val queue = sampleQueue()
        val detail = samplePodcastDetailData()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                PodcastDetailScreen(
                    podcastUuid = detail.podcastUuid,
                    detailState = PodcastDetailUiState(podcastUuid = detail.podcastUuid, detail = detail),
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    isPlaying = true,
                    nonEInkMode = false,
                    artworkBitmap = thumbs[detail.podcastUuid],
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onBack = {},
                    onOpenSettings = {},
                    onRefresh = {},
                    onEpisodeClicked = {},
                    onPlayEpisodeNow = {},
                    onPlayEpisodeNext = {},
                    onPlayEpisodeLast = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                    cachedThumbnailLookup = { thumbs[it] },
                    cachedArtworkLookup = { thumbs[it] },
                    nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun episodeDetailScreen_showNotes_einkDay() {
        val queue = sampleQueue()
        val epState = sampleEpisodeDetailState()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EpisodeDetailScreen(
                    episodeState = epState,
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    isPlaying = false,
                    nonEInkMode = false,
                    artworkBitmap = thumbs[epState.podcastUuid],
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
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
                    cachedArtworkLookup = { thumbs[it] },
                    nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Overview").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun episodeDetailScreen_chapters_140Scale_einkDay() {
        val queue = sampleQueue()
        val epState = sampleEpisodeDetailState()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                EpisodeDetailScreen(
                    episodeState = epState,
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    isPlaying = false,
                    nonEInkMode = false,
                    artworkBitmap = thumbs[epState.podcastUuid],
                    playbackPositionMs = 300_000L,
                    playbackDurationMs = 47 * 60_000L,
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
                    cachedArtworkLookup = { thumbs[it] },
                    nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                )
            }
        }
        composeRule.onNodeWithText("Chapters (5) \u2192").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Introduction").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }
}
