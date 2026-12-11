package com.epod.podcasts.ui

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.screens.NowPlayingScreen
import com.epod.podcasts.ui.screens.PLAYER_PAGE_NOW_PLAYING
import com.epod.podcasts.ui.screens.PlayerSheetPagerPill
import com.epod.podcasts.ui.screens.computeNowPlayingLayoutMetrics
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class NowPlayingScreenTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun computeNowPlayingLayoutMetrics_switchesCompactAt336dp() {
        assertTrue(computeNowPlayingLayoutMetrics(320f, 533f).isCompact)
        assertTrue(computeNowPlayingLayoutMetrics(335.9f, 800f).isCompact)
        assertFalse(computeNowPlayingLayoutMetrics(336f, 580f).isCompact)
        assertFalse(computeNowPlayingLayoutMetrics(348f, 580f).isCompact)
        assertFalse(computeNowPlayingLayoutMetrics(360f, 650f).isCompact)
        assertFalse(computeNowPlayingLayoutMetrics(412f, 860f).isCompact)
        assertFalse(computeNowPlayingLayoutMetrics(800f, 1000f).isCompact)
    }

    @Test
    fun computeNowPlayingLayoutMetrics_einkRequiresBothWidth380AndHeight680() {
        assertTrue(computeNowPlayingLayoutMetrics(320f, 533f, isTonal = false).isCompact)
        assertTrue(computeNowPlayingLayoutMetrics(360f, 600f, isTonal = false).isCompact)
        assertTrue(computeNowPlayingLayoutMetrics(384f, 640f, isTonal = false).isCompact)
        assertTrue(computeNowPlayingLayoutMetrics(379f, 800f, isTonal = false).isCompact)
        assertTrue(computeNowPlayingLayoutMetrics(412f, 679f, isTonal = false).isCompact)

        assertFalse(computeNowPlayingLayoutMetrics(380f, 680f, isTonal = false).isCompact)
        assertFalse(computeNowPlayingLayoutMetrics(412f, 824f, isTonal = false).isCompact)
        assertFalse(computeNowPlayingLayoutMetrics(536f, 724f, isTonal = false).isCompact)
    }

    @Test
    fun computeNowPlayingLayoutMetrics_interpolatesContinuouslyBetween650And860() {
        val low = computeNowPlayingLayoutMetrics(412f, 650f)
        assertEquals(0f, low.heightT, 0.0001f)
        assertEquals(64f, low.skipButtonSizeDp, 0.001f)
        assertEquals(74f, low.playButtonSizeDp, 0.001f)
        assertEquals(26f, low.playGlyphSizeDp, 0.001f)
        assertEquals(14f, low.skipFontSizeSp, 0.001f)
        assertEquals(20f, low.transportSpacingDp, 0.001f)
        assertEquals(16f, low.seekToTransportGapDp, 0.001f)
        assertEquals(18f, low.titleFontSizeSp, 0.001f)
        assertEquals(23f, low.titleLineHeightSp, 0.001f)
        assertEquals(16f, low.artToMetaGapDp, 0.001f)
        assertEquals(324f, low.maxArtSideDp, 0.001f)
        assertEquals(14f, low.bottomFooterPaddingDp, 0.001f)
        assertEquals(20f, low.sideInsetDp, 0.001f)
        assertEquals(18f, low.seekHorizontalPaddingDp, 0.001f)

        val mid = computeNowPlayingLayoutMetrics(412f, 755f)
        assertEquals(0.5f, mid.heightT, 0.0001f)
        assertEquals(68f, mid.skipButtonSizeDp, 0.001f)
        assertEquals(79f, mid.playButtonSizeDp, 0.001f)
        assertEquals(28f, mid.playGlyphSizeDp, 0.001f)
        assertEquals(14.5f, mid.skipFontSizeSp, 0.001f)
        assertEquals(22f, mid.transportSpacingDp, 0.001f)
        assertEquals(21f, mid.seekToTransportGapDp, 0.001f)
        assertEquals(19f, mid.titleFontSizeSp, 0.001f)
        assertEquals(24f, mid.titleLineHeightSp, 0.001f)
        assertEquals(22f, mid.artToMetaGapDp, 0.001f)
        assertEquals(348f, mid.maxArtSideDp, 0.001f)
        assertEquals(17f, mid.bottomFooterPaddingDp, 0.001f)

        val high = computeNowPlayingLayoutMetrics(412f, 860f)
        assertEquals(1f, high.heightT, 0.0001f)
        assertEquals(72f, high.skipButtonSizeDp, 0.001f)
        assertEquals(84f, high.playButtonSizeDp, 0.001f)
        assertEquals(30f, high.playGlyphSizeDp, 0.001f)
        assertEquals(15f, high.skipFontSizeSp, 0.001f)
        assertEquals(24f, high.transportSpacingDp, 0.001f)
        assertEquals(26f, high.seekToTransportGapDp, 0.001f)
        assertEquals(20f, high.titleFontSizeSp, 0.001f)
        assertEquals(25f, high.titleLineHeightSp, 0.001f)
        assertEquals(28f, high.artToMetaGapDp, 0.001f)
        assertEquals(372f, high.maxArtSideDp, 0.001f)
        assertEquals(20f, high.bottomFooterPaddingDp, 0.001f)
    }

    @Test
    fun computeNowPlayingLayoutMetrics_clampsAndGuardsNonFiniteInputs() {
        val belowMin = computeNowPlayingLayoutMetrics(412f, 500f)
        val atMin = computeNowPlayingLayoutMetrics(412f, 650f)
        assertEquals(atMin, belowMin)

        val aboveMax = computeNowPlayingLayoutMetrics(412f, 1100f)
        val atMax = computeNowPlayingLayoutMetrics(412f, 860f)
        assertEquals(atMax, aboveMax)

        val fallback = computeNowPlayingLayoutMetrics(320f, 533f)
        assertEquals(fallback, computeNowPlayingLayoutMetrics(Float.NaN, Float.NaN))
        assertEquals(fallback, computeNowPlayingLayoutMetrics(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY))
        assertEquals(fallback, computeNowPlayingLayoutMetrics(0f, -100f))
    }

    @Test
    @Config(qualifiers = "w412dp-h860dp-xhdpi")
    fun wideScreen_pagerFooterAndCircularControls_invokeCallbacksWhenEpisodePresent() {
        var chaptersClicks = 0
        var detailsClicks = 0
        var backClicks = 0
        var playPauseClicks = 0
        var forwardClicks = 0

        composeRule.setContent {
            SampleWideNowPlaying(
                hasEpisode = true,
                onOpenChapters = { chaptersClicks++ },
                onOpenDescription = { detailsClicks++ },
                onSkipBack15s = { backClicks++ },
                onTogglePlayPause = { playPauseClicks++ },
                onSkipForward30s = { forwardClicks++ },
            )
        }

        composeRule.onNodeWithText("Chapters").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Player").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Details").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("-15s").assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription("Pause").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("+30s").assertIsDisplayed().performClick()

        assertEquals(1, chaptersClicks)
        assertEquals(1, detailsClicks)
        assertEquals(1, backClicks)
        assertEquals(1, playPauseClicks)
        assertEquals(1, forwardClicks)
    }

    @Test
    @Config(qualifiers = "w348dp-h580dp-xhdpi")
    fun narrowCoverScreen_pagerFooterAndCircularControls_invokeCallbacksWhenEpisodePresent() {
        var chaptersClicks = 0
        var detailsClicks = 0
        var backClicks = 0
        var playPauseClicks = 0
        var forwardClicks = 0

        composeRule.setContent {
            SampleWideNowPlaying(
                hasEpisode = true,
                onOpenChapters = { chaptersClicks++ },
                onOpenDescription = { detailsClicks++ },
                onSkipBack15s = { backClicks++ },
                onTogglePlayPause = { playPauseClicks++ },
                onSkipForward30s = { forwardClicks++ },
            )
        }

        composeRule.onNodeWithText("Chapters").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Player").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Details").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("-15s").assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription("Pause").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("+30s").assertIsDisplayed().performClick()

        assertEquals(1, chaptersClicks)
        assertEquals(1, detailsClicks)
        assertEquals(1, backClicks)
        assertEquals(1, playPauseClicks)
        assertEquals(1, forwardClicks)
    }

    @Test
    @Config(qualifiers = "w412dp-h650dp-xhdpi")
    fun wideScreen_pagerFooter_ignoresTapsWhenNoEpisode() {
        var chaptersClicks = 0
        var detailsClicks = 0

        composeRule.setContent {
            SampleWideNowPlaying(
                hasEpisode = false,
                onOpenChapters = { chaptersClicks++ },
                onOpenDescription = { detailsClicks++ },
            )
        }

        composeRule.onNodeWithText("Chapters").assertIsDisplayed().assertIsNotEnabled().performClick()
        composeRule.onNodeWithText("Player").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.onNodeWithText("Details").assertIsDisplayed().assertIsNotEnabled().performClick()

        assertEquals(0, chaptersClicks)
        assertEquals(0, detailsClicks)
    }

    @Test
    @Config(qualifiers = "w412dp-h860dp-xhdpi")
    fun wideScreen_showBottomPagerFooterFalse_omitsInlinePagerPill() {
        composeRule.setContent {
            SampleWideNowPlaying(
                hasEpisode = true,
                showBottomPagerFooter = false,
            )
        }

        composeRule.onNodeWithText("Chapters").assertDoesNotExist()
        composeRule.onNodeWithText("Player").assertDoesNotExist()
        composeRule.onNodeWithText("Details").assertDoesNotExist()
        composeRule.onNodeWithText("-15s").assertIsDisplayed()
        composeRule.onNodeWithText("+30s").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h533dp-hdpi")
    fun compactScreen_hidesWidePagerFooter() {
        composeRule.setContent {
            SampleWideNowPlaying(hasEpisode = true)
        }

        composeRule.onNodeWithText("Chapters").assertDoesNotExist()
        composeRule.onNodeWithText("Player").assertDoesNotExist()
        composeRule.onNodeWithText("Details").assertDoesNotExist()
        composeRule.onNodeWithText("-15s").assertIsDisplayed()
        composeRule.onNodeWithText("+30s").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w360dp-h600dp-hdpi")
    fun einkKompaktWideDpi_usesCompactRectangularControlsAndHidesPagerPill() {
        composeRule.setContent {
            SampleEInkNowPlaying(hasEpisode = true)
        }

        composeRule.onNodeWithText("Chapters").assertDoesNotExist()
        composeRule.onNodeWithText("Player").assertDoesNotExist()
        composeRule.onNodeWithText("Details").assertDoesNotExist()

        val skipBackBounds = composeRule.onNodeWithText("-15s").assertIsDisplayed().getUnclippedBoundsInRoot()
        val skipBackWidth = skipBackBounds.right - skipBackBounds.left
        val skipBackHeight = skipBackBounds.bottom - skipBackBounds.top
        assertTrue(
            "Expected rectangular compact -15s button (width=$skipBackWidth > height=$skipBackHeight)",
            skipBackWidth > skipBackHeight + 10.dp,
        )
        composeRule.onNodeWithText("+30s").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w412dp-h824dp-xhdpi")
    fun einkLargeScreen_usesCircularControlsAndPagerPill() {
        var chaptersClicks = 0
        var detailsClicks = 0
        var backClicks = 0
        var playPauseClicks = 0
        var forwardClicks = 0

        composeRule.setContent {
            SampleEInkNowPlaying(
                hasEpisode = true,
                onOpenChapters = { chaptersClicks++ },
                onOpenDescription = { detailsClicks++ },
                onSkipBack15s = { backClicks++ },
                onTogglePlayPause = { playPauseClicks++ },
                onSkipForward30s = { forwardClicks++ },
            )
        }

        val skipBackBounds = composeRule.onNodeWithText("-15s").assertIsDisplayed().getUnclippedBoundsInRoot()
        val skipBackWidth = skipBackBounds.right - skipBackBounds.left
        val skipBackHeight = skipBackBounds.bottom - skipBackBounds.top
        assertTrue(
            "Expected circular -15s button with square bounds (width=$skipBackWidth, height=$skipBackHeight)",
            abs(skipBackWidth.value - skipBackHeight.value) < 1f,
        )

        composeRule.onNodeWithText("Chapters").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Player").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Details").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("-15s").performClick()
        composeRule.onNodeWithContentDescription("Pause").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("+30s").assertIsDisplayed().performClick()

        assertEquals(1, chaptersClicks)
        assertEquals(1, detailsClicks)
        assertEquals(1, backClicks)
        assertEquals(1, playPauseClicks)
        assertEquals(1, forwardClicks)
    }

    @Test
    @Config(qualifiers = "w412dp-h860dp-xhdpi")
    fun pagerPill_handlesNonFinitePositionAndRtlDirection() {
        var chaptersClicks = 0
        var playerClicks = 0
        var detailsClicks = 0

        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                EInkTheme(
                    nightMode = true,
                    nonEInkMode = true,
                    darkColorTheme = DarkColorTheme.NAVY,
                ) {
                    PlayerSheetPagerPill(
                        selectedPage = PLAYER_PAGE_NOW_PLAYING,
                        hasEpisode = true,
                        activePositionProvider = { Float.NaN },
                        onSelectChapters = { chaptersClicks++ },
                        onSelectPlayer = { playerClicks++ },
                        onSelectDetails = { detailsClicks++ },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val chaptersBounds = composeRule.onNodeWithContentDescription("Open Chapters")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val playerBounds = composeRule.onNodeWithContentDescription("Open Player")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val detailsBounds = composeRule.onNodeWithContentDescription("Open Details")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()

        assertTrue(
            "Expected Chapters ($chaptersBounds) to the right of Player ($playerBounds) in RTL",
            chaptersBounds.left >= playerBounds.right,
        )
        assertTrue(
            "Expected Player ($playerBounds) to the right of Details ($detailsBounds) in RTL",
            playerBounds.left >= detailsBounds.right,
        )

        composeRule.onNodeWithContentDescription("Open Chapters").performClick()
        composeRule.onNodeWithContentDescription("Open Player").performClick()
        composeRule.onNodeWithContentDescription("Open Details").performClick()

        assertEquals(1, chaptersClicks)
        assertEquals(1, playerClicks)
        assertEquals(1, detailsClicks)
    }

    @Composable
    private fun SampleWideNowPlaying(
        hasEpisode: Boolean,
        showBottomPagerFooter: Boolean = true,
        onOpenChapters: () -> Unit = {},
        onOpenDescription: () -> Unit = {},
        onSkipBack15s: () -> Unit = {},
        onTogglePlayPause: () -> Unit = {},
        onSkipForward30s: () -> Unit = {},
    ) {
        EInkTheme(
            nightMode = true,
            nonEInkMode = true,
            darkColorTheme = DarkColorTheme.NAVY,
        ) {
            NowPlayingScreen(
                playbackState = if (hasEpisode) {
                    PlaybackState(
                        episodeUuid = "ep-1",
                        podcastUuid = "pod-1",
                        podcastTitle = "Waveform",
                        episodeTitle = "Wide Layout Verification",
                        isPlaying = true,
                        positionMs = 120_000L,
                        durationMs = 1_800_000L,
                        playbackSpeed = 1.5f,
                    )
                } else {
                    PlaybackState()
                },
                nowPlayingEpisode = null,
                chapters = emptyList(),
                playbackSpeed = 1.5f,
                topBarMode = NowPlayingTopBarMode.Default,
                artworkBitmap = null,
                onOpenQueue = {},
                onOpenChapters = onOpenChapters,
                onOpenDescription = onOpenDescription,
                onTogglePlayPause = onTogglePlayPause,
                onSkipBack15s = onSkipBack15s,
                onSkipForward30s = onSkipForward30s,
                onPreviousChapter = {},
                onNextChapter = {},
                onSeekTo = {},
                onSpeedButtonClicked = {},
                onSpeedSelected = {},
                onMarkPlayedClicked = {},
                onConfirmMarkPlayed = {},
                onCancelMarkPlayed = {},
                showBottomPagerFooter = showBottomPagerFooter,
            )
        }
    }

    @Composable
    private fun SampleEInkNowPlaying(
        hasEpisode: Boolean,
        showBottomPagerFooter: Boolean = true,
        onOpenChapters: () -> Unit = {},
        onOpenDescription: () -> Unit = {},
        onSkipBack15s: () -> Unit = {},
        onTogglePlayPause: () -> Unit = {},
        onSkipForward30s: () -> Unit = {},
    ) {
        EInkTheme(
            nightMode = false,
            nonEInkMode = false,
        ) {
            NowPlayingScreen(
                playbackState = if (hasEpisode) {
                    PlaybackState(
                        episodeUuid = "ep-1",
                        podcastUuid = "pod-1",
                        podcastTitle = "The E-Ink Dispatch",
                        episodeTitle = "E-Ink Layout Verification",
                        isPlaying = true,
                        positionMs = 120_000L,
                        durationMs = 1_800_000L,
                        playbackSpeed = 1.0f,
                    )
                } else {
                    PlaybackState()
                },
                nowPlayingEpisode = null,
                chapters = emptyList(),
                playbackSpeed = 1.0f,
                topBarMode = NowPlayingTopBarMode.Default,
                artworkBitmap = null,
                onOpenQueue = {},
                onOpenChapters = onOpenChapters,
                onOpenDescription = onOpenDescription,
                onTogglePlayPause = onTogglePlayPause,
                onSkipBack15s = onSkipBack15s,
                onSkipForward30s = onSkipForward30s,
                onPreviousChapter = {},
                onNextChapter = {},
                onSeekTo = {},
                onSpeedButtonClicked = {},
                onSpeedSelected = {},
                onMarkPlayedClicked = {},
                onConfirmMarkPlayed = {},
                onCancelMarkPlayed = {},
                showBottomPagerFooter = showBottomPagerFooter,
            )
        }
    }
}
