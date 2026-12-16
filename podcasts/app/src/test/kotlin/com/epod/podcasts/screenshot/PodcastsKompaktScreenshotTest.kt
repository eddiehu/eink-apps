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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.testutil.prewarmBundledEInkFontsOnce
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.api.PodcastEpisodesSortOrder
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterSource
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.ParsedShowNotes
import com.epod.podcasts.data.PodcastDetailData
import com.epod.podcasts.data.PodcastDetailEpisode
import com.epod.podcasts.data.PodcastsLayoutMode
import com.epod.podcasts.data.PodcastsSortOrder
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.ShowNotesBlock
import com.epod.podcasts.data.SubscribedPodcastEntity
import com.epod.podcasts.data.TimestampSpan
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
import com.epod.podcasts.ui.screens.SettingsScreen
import com.epod.podcasts.ui.screens.computeNowPlayingLayoutMetrics
import com.github.takahirom.roborazzi.captureRoboImage
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class PodcastsKompaktScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var previousLocale: Locale
    private lateinit var previousTimeZone: TimeZone

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        previousTimeZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        prewarmBundledEInkFontsOnce()
    }

    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
        TimeZone.setDefault(previousTimeZone)
    }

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
    fun loginScreen_error_einkDay() {
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                LoginScreen(
                    loginState = LoginUiState(
                        isSubmitting = false,
                        errorMessage = "Invalid email or password. Please try again.",
                    ),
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
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = true,
                    nonEInkMode = false,
                    isSyncing = false,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    nonEInkMode = false,
                    isSyncing = false,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    onSetNightModeSetting = {},
                    onSetWifiOnlyDownloads = {},
                    onSetNonEInkMode = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    darkAppIcon = false,
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    onSetLauncherIconStyle = {},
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
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun feedScreen_einkNight() {
        val queue = sampleQueue()
        val feed = sampleFeedEpisodes()
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    nonEInkMode = false,
                    isSyncing = false,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun feedScreen_longPressMenu_einkDay() {
        val queue = sampleQueue()
        val feed = sampleFeedEpisodes()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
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
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.onNodeWithText("Why Deterministic State Machines Age Well")
            .performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun queueScreen_longPressMenu_einkDay() {
        val queue = sampleQueue()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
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
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h800dp-xhdpi", application = Application::class)
    fun queueScreen_phone_nonEInkTonal_purpleArt() {
        capturePhoneTintedQueue(
            artwork = createColoredArtworkBitmap(
                primaryRgb = Color.rgb(104, 48, 176),
                accentRgb = Color.rgb(220, 236, 62),
            ),
            nightMode = false,
            lightTheme = LightColorTheme.LIGHT_GRAY,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h800dp-xhdpi", application = Application::class)
    fun queueScreen_phone_nonEInkTonal_tealArt() {
        capturePhoneTintedQueue(
            artwork = createColoredArtworkBitmap(
                primaryRgb = Color.rgb(16, 132, 138),
                accentRgb = Color.rgb(240, 248, 248),
            ),
            nightMode = false,
            lightTheme = LightColorTheme.WHITE,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h800dp-xhdpi", application = Application::class)
    fun queueScreen_phone_nonEInkTonal_goldArt() {
        capturePhoneTintedQueue(
            artwork = createColoredArtworkBitmap(
                primaryRgb = Color.rgb(228, 168, 32),
                accentRgb = Color.rgb(52, 34, 14),
            ),
            nightMode = false,
            lightTheme = LightColorTheme.SEPIA,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h800dp-xhdpi", application = Application::class)
    fun queueScreen_phone_nonEInkTonal_darkGreenArt() {
        capturePhoneTintedQueue(
            artwork = createColoredArtworkBitmap(
                primaryRgb = Color.rgb(26, 142, 86),
                accentRgb = Color.rgb(230, 248, 238),
            ),
            nightMode = true,
            darkTheme = DarkColorTheme.DARK_GRAY,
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
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.onNodeWithText("Why Deterministic State Machines Age Well")
            .performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun nowPlayingScreen_nonEInkTonal() {
        val queue = sampleQueue()
        val nowPlaying = queue.first()
        val artwork = createDeterministicArtworkBitmap()
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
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
    @Config(qualifiers = "w348dp-h580dp-xhdpi")
    fun nowPlayingScreen_narrowCoverScreen_tonalDark() {
        captureWaveformWideNowPlayingTonalDark()
    }

    @Test
    @Config(qualifiers = "w412dp-h650dp-xhdpi")
    fun nowPlayingScreen_wideCoverScreen_tonalDark() {
        captureWaveformWideNowPlayingTonalDark()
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

    @Test
    @Config(qualifiers = "w412dp-h824dp-xhdpi")
    fun einkPlayerHost_largeEink_chaptersMultiPage_day() {
        val queue = sampleQueue()
        val nowPlaying = queue.first()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkPlayerHost(
                    route = AppRoute.Chapters(nowPlaying.uuid),
                    playbackState = PlaybackState(
                        episodeUuid = nowPlaying.uuid,
                        podcastUuid = nowPlaying.podcastUuid,
                        podcastTitle = nowPlaying.podcastTitle,
                        episodeTitle = nowPlaying.title,
                        isPlaying = true,
                        isBuffering = false,
                        positionMs = 260_000L,
                        durationMs = 47 * 60_000L,
                        playbackSpeed = 1.2f,
                    ),
                    nowPlayingEpisode = nowPlaying,
                    notesState = sampleMultiPageNotesState(),
                    isLoggedIn = true,
                    playbackSpeed = 1.2f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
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
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Introduction").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    @Config(qualifiers = "w412dp-h824dp-xhdpi")
    fun einkPlayerHost_largeEink_descriptionMultiPage_day() {
        val queue = sampleQueue()
        val nowPlaying = queue.first()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkPlayerHost(
                    route = AppRoute.Description(nowPlaying.uuid),
                    playbackState = PlaybackState(
                        episodeUuid = nowPlaying.uuid,
                        podcastUuid = nowPlaying.podcastUuid,
                        podcastTitle = nowPlaying.podcastTitle,
                        episodeTitle = nowPlaying.title,
                        isPlaying = true,
                        isBuffering = false,
                        positionMs = 260_000L,
                        durationMs = 47 * 60_000L,
                        playbackSpeed = 1.2f,
                    ),
                    nowPlayingEpisode = nowPlaying,
                    notesState = sampleMultiPageNotesState(),
                    isLoggedIn = true,
                    playbackSpeed = 1.2f,
                    topBarMode = NowPlayingTopBarMode.Default,
                    artworkBitmap = null,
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
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Overview").fetchSemanticsNodes().isNotEmpty() &&
                composeRule.onAllNodesWithText("Next").fetchSemanticsNodes().isNotEmpty()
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
    fun feedScreen_nonEInkTonal() {
        val queue = sampleQueue()
        val feed = sampleFeedEpisodes()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = true,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    nonEInkMode = true,
                    isSyncing = false,
                    cachedThumbnailLookup = { thumbs[it] },
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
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
                    onSetNightModeSetting = {},
                    onSetWifiOnlyDownloads = {},
                    onSetNonEInkMode = {},
                    onSetLightColorTheme = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    darkAppIcon = false,
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.BLUE,
                    onSetLauncherIconStyle = {},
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
                    onSetNightModeSetting = {},
                    onSetWifiOnlyDownloads = {},
                    onSetNonEInkMode = {},
                    uiFontSummary = "Lato \u00B7 140%",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    darkAppIcon = false,
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    onSetLauncherIconStyle = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun queueScreen_kompakt_nonEInkTonal() {
        val queue = sampleQueue()
        val artwork = createColoredArtworkBitmap(
            primaryRgb = Color.rgb(16, 132, 138),
            accentRgb = Color.rgb(240, 248, 248),
        )
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = true,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    nonEInkMode = true,
                    isSyncing = false,
                    artworkBitmap = artwork,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun loginScreen_einkNight() {
        composeRule.setContent {
            EInkTheme(nightMode = true) {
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
    fun loginScreen_nonEInkTonal() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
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
    fun chaptersScreen_einkNight() {
        composeRule.setContent {
            EInkTheme(nightMode = true) {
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
    fun chaptersScreen_nonEInkTonal() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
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

    private fun sampleNotesState(): NotesChaptersUiState {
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
        return NotesChaptersUiState(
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
    }

    private fun sampleMultiPageNotesState(): NotesChaptersUiState {
        val base = sampleNotesState()
        val extraBlocks = (1..18).map { idx ->
            ShowNotesBlock(
                text = "Section $idx: Detailed discussion of E-Ink waveform refresh discipline, battery-preserving background sync, and deterministic offline pagination across compact and large displays.",
            )
        }
        val allBlocks = base.showNotes.blocks + extraBlocks
        val extraChapters = (5..21).map { idx ->
            ChapterEntity(
                episodeUuid = "ep-1",
                chapterIndex = idx,
                startTimeMs = idx * 180_000L,
                endTimeMs = (idx + 1) * 180_000L,
                title = "Topic ${idx + 1}: Hardware & Display Architecture",
                source = ChapterSource.PODCAST_INDEX_JSON,
            )
        }
        return base.copy(
            showNotes = ParsedShowNotes(
                plainText = allBlocks.joinToString("\n\n") { it.text },
                blocks = allBlocks,
            ),
            chapters = base.chapters + extraChapters,
        )
    }

    @Test
    fun descriptionScreen_einkNight() {
        composeRule.setContent {
            EInkTheme(nightMode = true) {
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
    fun descriptionScreen_nonEInkTonal() {
        composeRule.setContent {
            EInkTheme(
                nightMode = false,
                nonEInkMode = true,
                lightColorTheme = LightColorTheme.SEPIA,
            ) {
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
    fun settingsScreen_einkNight() {
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                SettingsScreen(
                    nightModeSetting = NightModeSetting.ON,
                    wifiOnlyDownloads = true,
                    accountEmail = "listener@example.com",
                    nonEInkMode = false,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetWifiOnlyDownloads = {},
                    onSetNonEInkMode = {},
                    uiFontSummary = "Lato",
                    onOpenUiFontPicker = {},
                    customFontFolderLabel = "Fonts \u00B7 3 fonts",
                    onPickFontFolder = {},
                    onRescanFontFolder = {},
                    onClearFontFolder = {},
                    onOpenDevSettings = {},
                    onSignOut = {},
                    darkAppIcon = true,
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.BLACK,
                    onSetLauncherIconStyle = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    private fun sampleQueue(): List<QueuedEpisodeEntity> = listOf(
        QueuedEpisodeEntity(
            uuid = "ep-1",
            queuePosition = 0,
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            title = "Designing Calm Pocket Software",
            durationSec = 47 * 60L,
            playedUpToMs = 18 * 60_000L,
            downloadStatus = DownloadStatus.DOWNLOADED,
        ),
        QueuedEpisodeEntity(
            uuid = "ep-2",
            queuePosition = 1,
            podcastUuid = "pod-2",
            podcastTitle = "Systems & Silicon",
            title = "Why Deterministic State Machines Age Well",
            durationSec = 38 * 60L,
            playedUpToMs = 0L,
            downloadStatus = DownloadStatus.DOWNLOADED,
        ),
        QueuedEpisodeEntity(
            uuid = "ep-3",
            queuePosition = 2,
            podcastUuid = "pod-3",
            podcastTitle = "Field Notes",
            title = "Static Layout Engines on Low-Power Hardware",
            durationSec = 64 * 60L,
            playedUpToMs = 12 * 60_000L,
            downloadStatus = DownloadStatus.DOWNLOADING,
            downloadProgressPct = 62,
        ),
        QueuedEpisodeEntity(
            uuid = "ep-4",
            queuePosition = 3,
            podcastUuid = "pod-4",
            podcastTitle = "Bookworm Weekly",
            title = "Reading Without Notifications or Infinite Feeds",
            durationSec = 29 * 60L,
            playedUpToMs = 0L,
            downloadStatus = DownloadStatus.PENDING,
        ),
        QueuedEpisodeEntity(
            uuid = "ep-5",
            queuePosition = 4,
            podcastUuid = "pod-5",
            podcastTitle = "Hardware Lab",
            title = "Carta 1300 Contrast and Frontlight Curves",
            durationSec = 52 * 60L,
            playedUpToMs = 0L,
            downloadStatus = DownloadStatus.FAILED,
        ),
        QueuedEpisodeEntity(
            uuid = "ep-6",
            queuePosition = 5,
            podcastUuid = "pod-6",
            podcastTitle = "Compiler Craft",
            title = "Zero-Allocation Parsers for Embedded Audio",
            durationSec = 41 * 60L,
            playedUpToMs = 0L,
            downloadStatus = DownloadStatus.PENDING,
        ),
    )

    private fun sampleFeedEpisodes(): List<FeedEpisodeEntity> = listOf(
        FeedEpisodeEntity(
            uuid = "ep-new-today",
            podcastUuid = "pod-7",
            podcastTitle = "Embedded Daily",
            title = "Low-Power Audio Decoding on Cortex-A53",
            publishedIso = "2026-12-04T12:00:00Z",
            publishedEpochMs = Instant.parse("2026-12-04T12:00:00Z").toEpochMilli(),
            durationSec = 42 * 60L,
            playedUpToMs = 0L,
            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
        ),
        FeedEpisodeEntity(
            uuid = "ep-2",
            podcastUuid = "pod-2",
            podcastTitle = "Systems & Silicon",
            title = "Why Deterministic State Machines Age Well",
            publishedIso = "2026-12-03T15:00:00Z",
            publishedEpochMs = Instant.parse("2026-12-03T15:00:00Z").toEpochMilli(),
            durationSec = 38 * 60L,
            playedUpToMs = 0L,
            playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
        ),
        FeedEpisodeEntity(
            uuid = "ep-1",
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            title = "Designing Calm Pocket Software",
            publishedIso = "2026-12-02T09:00:00Z",
            publishedEpochMs = Instant.parse("2026-12-02T09:00:00Z").toEpochMilli(),
            durationSec = 47 * 60L,
            playedUpToMs = 18 * 60_000L,
            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
        ),
        FeedEpisodeEntity(
            uuid = "ep-played",
            podcastUuid = "pod-8",
            podcastTitle = "Typography Journal",
            title = "Hinting Sans and Serif Faces for 217 PPI",
            publishedIso = "2026-11-28T10:00:00Z",
            publishedEpochMs = Instant.parse("2026-11-28T10:00:00Z").toEpochMilli(),
            durationSec = 31 * 60L,
            playedUpToMs = 31 * 60_000L,
            playingStatus = EpisodePlayingStatus.COMPLETED.code,
        ),
        FeedEpisodeEntity(
            uuid = "ep-partial",
            podcastUuid = "pod-9",
            podcastTitle = "Field Notes",
            title = "Offline Queue Synchronization Patterns",
            publishedIso = "2026-11-24T08:00:00Z",
            publishedEpochMs = Instant.parse("2026-11-24T08:00:00Z").toEpochMilli(),
            durationSec = 50 * 60L,
            playedUpToMs = 15 * 60_000L,
            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
        ),
    )

    private companion object {
        val SAMPLE_NOW_EPOCH_MS: Long = Instant.parse("2026-12-04T18:00:00Z").toEpochMilli()
    }

    private fun sampleChapters(): List<ChapterEntity> = listOf(
        ChapterEntity(
            episodeUuid = "ep-1",
            chapterIndex = 0,
            startTimeMs = 0L,
            endTimeMs = 255_000L,
            title = "Introduction",
            source = ChapterSource.PODCAST_INDEX_JSON,
        ),
        ChapterEntity(
            episodeUuid = "ep-1",
            chapterIndex = 1,
            startTimeMs = 255_000L,
            endTimeMs = 990_000L,
            title = "Waveform Tuning on Carta 1300",
            source = ChapterSource.PODCAST_INDEX_JSON,
        ),
        ChapterEntity(
            episodeUuid = "ep-1",
            chapterIndex = 2,
            startTimeMs = 990_000L,
            endTimeMs = 1_680_000L,
            title = "Zero-Hz Screen-Off Discipline",
            source = ChapterSource.PODCAST_INDEX_JSON,
        ),
        ChapterEntity(
            episodeUuid = "ep-1",
            chapterIndex = 3,
            startTimeMs = 1_680_000L,
            endTimeMs = 2_340_000L,
            title = "Offline Chapter Parsing",
            source = ChapterSource.PODCAST_INDEX_JSON,
        ),
        ChapterEntity(
            episodeUuid = "ep-1",
            chapterIndex = 4,
            startTimeMs = 2_340_000L,
            endTimeMs = 2_820_000L,
            title = "Listener Q&A",
            source = ChapterSource.PODCAST_INDEX_JSON,
        ),
    )

    private fun createDeterministicArtworkBitmap(): Bitmap =
        Bitmap.createBitmap(128, 128, Bitmap.Config.RGB_565).apply {
            eraseColor(Color.WHITE)
            for (y in 16 until 112) {
                for (x in 16 until 112) {
                    val isBorder = x < 24 || x >= 104 || y < 24 || y >= 104
                    val isDiagonal = kotlin.math.abs(x - y) <= 6
                    if (isBorder || isDiagonal) {
                        setPixel(x, y, Color.BLACK)
                    }
                }
            }
        }

    private fun createColoredArtworkBitmap(primaryRgb: Int, accentRgb: Int): Bitmap =
        Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
            eraseColor(primaryRgb)
            for (y in 28 until 100) {
                for (x in 28 until 100) {
                    val isRing = x < 38 || x >= 90 || y < 38 || y >= 90
                    val isDiag = kotlin.math.abs(x - y) <= 7
                    if (isRing || isDiag) {
                        setPixel(x, y, accentRgb)
                    }
                }
            }
        }

    private fun createWaveformArtworkBitmap(): Bitmap =
        Bitmap.createBitmap(480, 480, Bitmap.Config.ARGB_8888).apply {
            val canvas = android.graphics.Canvas(this)
            canvas.drawColor(Color.rgb(212, 30, 30))

            val blackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(18, 18, 18)
                style = android.graphics.Paint.Style.FILL
            }
            val whitePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = android.graphics.Paint.Style.FILL
            }

            // Bold black circle badge with white geometric waveform bars in the center
            canvas.drawCircle(240f, 240f, 136f, blackPaint)
            val barWidth = 22f
            val barGap = 16f
            val barHeights = floatArrayOf(72f, 124f, 172f, 124f, 72f)
            val totalSpan = barHeights.size * barWidth + (barHeights.size - 1) * barGap
            val startX = 240f - totalSpan / 2f
            barHeights.forEachIndexed { index, height ->
                val left = startX + index * (barWidth + barGap)
                val top = 240f - height / 2f
                canvas.drawRoundRect(
                    left,
                    top,
                    left + barWidth,
                    top + height,
                    barWidth / 2f,
                    barWidth / 2f,
                    whitePaint,
                )
            }
        }

    private fun sampleSubscribedPodcasts(): List<SubscribedPodcastEntity> = listOf(
        SubscribedPodcastEntity("pod-1", "The E-Ink Dispatch", "Waveform Labs"),
        SubscribedPodcastEntity("pod-2", "Systems & Silicon", "Hardware Guild"),
        SubscribedPodcastEntity("pod-3", "Embedded Daily", "Kernel Press"),
        SubscribedPodcastEntity("pod-4", "Typography Journal", "Type Foundry"),
        SubscribedPodcastEntity("pod-5", "Field Notes", "Studio North"),
        SubscribedPodcastEntity("pod-6", "Calm Software", "Minimalist Audio"),
        SubscribedPodcastEntity("pod-7", "Carta Stories", "E-Paper Weekly"),
        SubscribedPodcastEntity("pod-8", "Offline Sync", "Local-First FM"),
        SubscribedPodcastEntity("pod-9", "Pocket Sound", "Audio Craft"),
    )

    private fun sampleThumbnailMap(): Map<String, Bitmap> = mapOf(
        "pod-1" to createDeterministicArtworkBitmap(),
        "pod-2" to createColoredArtworkBitmap(Color.rgb(20, 110, 120), Color.WHITE),
        "pod-3" to createColoredArtworkBitmap(Color.rgb(160, 50, 40), Color.WHITE),
        "pod-4" to createDeterministicArtworkBitmap(),
        "pod-5" to createColoredArtworkBitmap(Color.rgb(40, 90, 60), Color.WHITE),
        "pod-6" to createColoredArtworkBitmap(Color.rgb(60, 50, 130), Color.WHITE),
    )

    private fun samplePodcastDetailData(): PodcastDetailData = PodcastDetailData(
        podcastUuid = "pod-1",
        title = "The E-Ink Dispatch",
        author = "Waveform Labs",
        description = "Deep dives into calm pocket software, Carta 1300 display physics, and deterministic offline playback.",
        artworkUrl = null,
        sortOrder = PodcastEpisodesSortOrder.DATE_NEWEST,
        episodes = listOf(
            PodcastDetailEpisode(
                uuid = "ep-1",
                podcastUuid = "pod-1",
                podcastTitle = "The E-Ink Dispatch",
                title = "Designing Calm Pocket Software",
                enclosureUrl = "",
                publishedIso = "2026-12-04T10:00:00Z",
                publishedEpochMs = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli(),
                durationSec = 47 * 60L,
                playedUpToMs = 18 * 60_000L,
                playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
            ),
            PodcastDetailEpisode(
                uuid = "ep-2",
                podcastUuid = "pod-1",
                podcastTitle = "The E-Ink Dispatch",
                title = "Why Deterministic State Machines Age Well",
                enclosureUrl = "",
                publishedIso = "2026-12-02T10:00:00Z",
                publishedEpochMs = Instant.parse("2026-12-02T10:00:00Z").toEpochMilli(),
                durationSec = 38 * 60L,
                playedUpToMs = 0L,
                playingStatus = EpisodePlayingStatus.NOT_PLAYED.code,
            ),
            PodcastDetailEpisode(
                uuid = "ep-3",
                podcastUuid = "pod-1",
                podcastTitle = "The E-Ink Dispatch",
                title = "Zero-Hz Screen-Off Discipline",
                enclosureUrl = "",
                publishedIso = "2026-11-28T10:00:00Z",
                publishedEpochMs = Instant.parse("2026-11-28T10:00:00Z").toEpochMilli(),
                durationSec = 31 * 60L,
                playedUpToMs = 31 * 60_000L,
                playingStatus = EpisodePlayingStatus.COMPLETED.code,
            ),
        ),
    )

    private fun sampleEpisodeDetailState(): EpisodeDetailUiState {
        val blocks = listOf(
            ShowNotesBlock(text = "Overview", isHeading = true),
            ShowNotesBlock(
                text = "At 04:15 we examine waveform tuning for Carta 1300 panels and why zero-animation transitions avoid ghosting.",
                timestamps = listOf(TimestampSpan(3, 8, "04:15", 255_000L)),
            ),
        )
        return EpisodeDetailUiState(
            episodeUuid = "ep-1",
            podcastUuid = "pod-1",
            podcastTitle = "The E-Ink Dispatch",
            episodeTitle = "Designing Calm Pocket Software",
            publishedIso = "2026-12-04T10:00:00Z",
            publishedEpochMs = Instant.parse("2026-12-04T10:00:00Z").toEpochMilli(),
            durationSec = 47 * 60L,
            playedUpToMs = 18 * 60_000L,
            playingStatus = EpisodePlayingStatus.IN_PROGRESS.code,
            isQueued = true,
            isActiveEpisode = true,
            isPlaying = false,
            showNotes = ParsedShowNotes(plainText = "Overview", blocks = blocks),
            chapters = sampleChapters(),
        )
    }

    @Test
    fun podcastsTab_grid3_einkDay() {
        val queue = sampleQueue()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = true,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = sampleSubscribedPodcasts(),
                    podcastsLayoutMode = PodcastsLayoutMode.GRID_3,
                    podcastsShowTitles = true,
                    cachedThumbnailLookup = { thumbs[it] },
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastsTab_grid3_einkNight() {
        val queue = sampleQueue()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = sampleSubscribedPodcasts(),
                    podcastsLayoutMode = PodcastsLayoutMode.GRID_3,
                    podcastsShowTitles = true,
                    cachedThumbnailLookup = { thumbs[it] },
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastsTab_grid3_noTitles_einkDay() {
        val queue = sampleQueue()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = true,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = sampleSubscribedPodcasts(),
                    podcastsLayoutMode = PodcastsLayoutMode.GRID_3,
                    podcastsShowTitles = false,
                    cachedThumbnailLookup = { thumbs[it] },
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = true,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = sampleSubscribedPodcasts(),
                    podcastsLayoutMode = PodcastsLayoutMode.GRID_2,
                    podcastsShowTitles = true,
                    cachedThumbnailLookup = { thumbs[it] },
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = true,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = sampleSubscribedPodcasts(),
                    podcastsLayoutMode = PodcastsLayoutMode.LIST,
                    podcastsShowTitles = true,
                    nonEInkMode = true,
                    artworkBitmap = headArt,
                    cachedThumbnailLookup = { thumbs[it] },
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = sampleSubscribedPodcasts(),
                    podcastsLayoutMode = PodcastsLayoutMode.GRID_3,
                    podcastsSortOrder = PodcastsSortOrder.RECENTLY_UPDATED,
                    podcastsShowTitles = true,
                    cachedThumbnailLookup = { thumbs[it] },
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription("Podcasts View & Sort").performClick()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun podcastsSortAndViewSheet_125Scale_einkDay() {
        val queue = sampleQueue()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 125) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = sampleSubscribedPodcasts(),
                    podcastsLayoutMode = PodcastsLayoutMode.GRID_3,
                    podcastsSortOrder = PodcastsSortOrder.RECENTLY_UPDATED,
                    podcastsShowTitles = true,
                    cachedThumbnailLookup = { thumbs[it] },
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 18 * 60_000L,
                    playbackDurationMs = 47 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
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
    fun podcastDetailScreen_einkNight() {
        val queue = sampleQueue()
        val detail = samplePodcastDetailData()
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = true) {
                PodcastDetailScreen(
                    podcastUuid = detail.podcastUuid,
                    detailState = PodcastDetailUiState(podcastUuid = detail.podcastUuid, detail = detail, newestFirst = false),
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    isPlaying = false,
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
    fun podcastDetailScreen_nonEInkTonal() {
        val queue = sampleQueue()
        val detail = samplePodcastDetailData()
        val headArt = createColoredArtworkBitmap(Color.rgb(20, 110, 120), Color.WHITE)
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true, lightColorTheme = LightColorTheme.LIGHT_GRAY) {
                PodcastDetailScreen(
                    podcastUuid = detail.podcastUuid,
                    detailState = PodcastDetailUiState(podcastUuid = detail.podcastUuid, detail = detail),
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    isPlaying = true,
                    nonEInkMode = true,
                    artworkBitmap = headArt,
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
                    cachedThumbnailLookup = { headArt },
                    cachedArtworkLookup = { headArt },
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
    fun episodeDetailScreen_einkNight() {
        val queue = sampleQueue()
        val epState = sampleEpisodeDetailState().copy(isQueued = false)
        val thumbs = sampleThumbnailMap()
        composeRule.setContent {
            EInkTheme(nightMode = true) {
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
    fun episodeDetailScreen_page1_140Scale_einkDay() {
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
            composeRule.onAllNodesWithText("Designing Calm Pocket Software").fetchSemanticsNodes().isNotEmpty()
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

    @Test
    fun episodeDetailScreen_nonEInkTonal() {
        val queue = sampleQueue()
        val epState = sampleEpisodeDetailState().copy(isPlaying = true)
        val headArt = createColoredArtworkBitmap(Color.rgb(20, 110, 120), Color.WHITE)
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true, lightColorTheme = LightColorTheme.SEPIA) {
                EpisodeDetailScreen(
                    episodeState = epState,
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    isPlaying = true,
                    nonEInkMode = true,
                    artworkBitmap = headArt,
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
                    cachedArtworkLookup = { headArt },
                    nowEpochMsOverride = SAMPLE_NOW_EPOCH_MS,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }
}
