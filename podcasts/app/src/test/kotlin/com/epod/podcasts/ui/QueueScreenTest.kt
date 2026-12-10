package com.epod.podcasts.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.FeedEpisodeEntity
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.ui.screens.QueueScreen
import com.epod.podcasts.ui.screens.shouldUseSideBySideBottomPills
import kotlinx.coroutines.flow.MutableSharedFlow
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
class QueueScreenTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    private fun sampleQueue(upNextCount: Int = 3): List<QueuedEpisodeEntity> {
        val nowPlaying = QueuedEpisodeEntity(
            uuid = "ep-0",
            queuePosition = 0,
            podcastUuid = "pod-0",
            podcastTitle = "Head Podcast",
            title = "Active Head Episode",
            durationSec = 1800L,
            downloadStatus = DownloadStatus.DOWNLOADED,
        )
        val upNext = (1..upNextCount).map { idx ->
            QueuedEpisodeEntity(
                uuid = "ep-$idx",
                queuePosition = idx,
                podcastUuid = "pod-$idx",
                podcastTitle = "Podcast $idx",
                title = "Queue Episode $idx",
                durationSec = 1800L,
                downloadStatus = DownloadStatus.DOWNLOADED,
            )
        }
        return listOf(nowPlaying) + upNext
    }

    private fun sampleFeed(count: Int = 3): List<FeedEpisodeEntity> =
        (1..count).map { idx ->
            FeedEpisodeEntity(
                uuid = "feed-$idx",
                podcastUuid = "pod-f-$idx",
                podcastTitle = "Feed Podcast $idx",
                title = "Feed Episode $idx",
                publishedIso = "2026-12-04T12:00:00Z",
                publishedEpochMs = 1_796_385_600_000L - idx * 60_000L,
                durationSec = 1500L,
            )
        }

    @Test
    fun `tab switch dismisses open inline action strip`() {
        var selectedTab by mutableStateOf(PodcastsHomeTab.UP_NEXT)
        val queue = sampleQueue(upNextCount = 2)
        val feed = sampleFeed(count = 2)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = selectedTab,
                    feedEpisodes = feed,
                    onSelectTab = { selectedTab = it },
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").assertIsDisplayed()

        composeRule.onNodeWithText("Feed").performClick()
        composeRule.waitForIdle()

        assertEquals(PodcastsHomeTab.FEED, selectedTab)
        composeRule.onNodeWithText("Remove").assertDoesNotExist()
        composeRule.onNodeWithText("Feed Episode 1").assertIsDisplayed()
    }

    @Test
    fun `eink page flip dismisses open inline action strip`() {
        val queue = sampleQueue(upNextCount = 8)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    nonEInkMode = false,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Next").assertIsDisplayed()

        composeRule.onNodeWithText("Queue Episode 2").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Play Next").assertDoesNotExist()
    }

    @Test
    fun `nonEInk long press opens no inline strip and list scrolls cleanly`() {
        val queue = sampleQueue(upNextCount = 15)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    nonEInkMode = true,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Next").assertDoesNotExist()
        composeRule.onNodeWithText("Remove").assertDoesNotExist()

        composeRule.onNodeWithText("Queue Episode 3").performTouchInput { swipeUp() }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Queue Episode 1").assertIsDisplayed()
    }

    @Test
    fun `nonEInk feed swipe right short triggers Play Next, deep triggers Play Last, and left swipe is blocked`() {
        val queue = sampleQueue(upNextCount = 1)
        val feed = sampleFeed(count = 2)
        val playNextIds = mutableListOf<String>()
        val playLastIds = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    nonEInkMode = true,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onPlayFeedNext = { playNextIds += it.uuid },
                    onPlayFeedLast = { playLastIds += it.uuid },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Short swipe right -> Play Next
        composeRule.onNodeWithText("Feed Episode 1").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(175f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed-1"), playNextIds)
        assertEquals(emptyList<String>(), playLastIds)

        // Deep swipe right -> Play Last
        composeRule.onNodeWithText("Feed Episode 2").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(175f, centerY))
            moveTo(Offset(360f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed-2"), playLastIds)

        // Swipe left has no action on Feed
        composeRule.onNodeWithText("Feed Episode 1").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(120f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed-1"), playNextIds)
        assertEquals(listOf("feed-2"), playLastIds)

        // TalkBack customActions exposes Play Next and Play Last only
        val feedActions = composeRule.onNodeWithText("Feed Episode 1")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Play Next", "Play Last"), feedActions.map { it.label })
    }

    @Test
    fun `nonEInk up next swipe right triggers Play Next or Play Last, and swipe left triggers Remove`() {
        val queue = sampleQueue(upNextCount = 3)
        val playNextIds = mutableListOf<String>()
        val playLastIds = mutableListOf<String>()
        val removedIds = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    nonEInkMode = true,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onPlayUpNextNext = { playNextIds += it.uuid },
                    onPlayUpNextLast = { playLastIds += it.uuid },
                    onRemoveFromUpNext = { removedIds += it.uuid },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Short swipe right -> Play Next
        composeRule.onNodeWithText("Queue Episode 1").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(175f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("ep-1"), playNextIds)

        // Deep swipe right -> Play Last
        composeRule.onNodeWithText("Queue Episode 2").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(175f, centerY))
            moveTo(Offset(360f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("ep-2"), playLastIds)

        // Swipe left -> Remove
        composeRule.onNodeWithText("Queue Episode 3").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("ep-3"), removedIds)

        // TalkBack customActions exposes Play Next, Play Last, Remove and invokes Remove
        val upNextActions = composeRule.onNodeWithText("Queue Episode 1")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Play Next", "Play Last", "Remove"), upNextActions.map { it.label })
        var customTriggered = false
        composeRule.runOnUiThread {
            customTriggered = upNextActions.first { it.label == "Remove" }.action()
        }
        composeRule.waitForIdle()
        assertEquals(true, customTriggered)
        assertEquals(listOf("ep-3", "ep-1"), removedIds)
    }

    @Test
    fun `removing active item from activeTabItemKeys dismisses open inline action strip`() {
        var queueState by mutableStateOf(sampleQueue(upNextCount = 3))

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queueState,
                    nowPlayingTitle = queueState.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").assertIsDisplayed()

        queueState = queueState.filterNot { it.uuid == "ep-1" }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Remove").assertDoesNotExist()
        composeRule.onNodeWithText("Queue Episode 2").assertIsDisplayed()
    }

    @Test
    fun `tapping inline action invokes callback, shows EInkToastBanner, and auto-clears after 1400ms`() {
        val queue = sampleQueue(upNextCount = 2)
        val toastFlow = MutableSharedFlow<String>(extraBufferCapacity = 4)
        var movedUuid: String? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    actionToastEvents = toastFlow,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onPlayUpNextNext = { ep ->
                        movedUuid = ep.uuid
                        toastFlow.tryEmit("Moved to Play Next")
                    },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Next").performClick()
        composeRule.waitForIdle()

        assertEquals("ep-1", movedUuid)
        composeRule.onNodeWithText("Play Next").assertDoesNotExist()
        composeRule.onNodeWithText("Moved to Play Next").assertIsDisplayed()

        composeRule.mainClock.advanceTimeBy(1_500L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Moved to Play Next").assertDoesNotExist()
    }

    @Test
    fun `feed empty state toggles between loading and pull-to-refresh message`() {
        var isFeedLoading by mutableStateOf(true)
        val queue = sampleQueue(upNextCount = 1)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = emptyList(),
                    isFeedLoading = isFeedLoading,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Loading feed…").assertIsDisplayed()

        isFeedLoading = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No recent episodes.\nPull down to refresh.").assertIsDisplayed()
    }

    @Test
    fun `up next single tap plays and long press omits play now`() {
        val queue = sampleQueue(upNextCount = 2)
        var clickedUuid: String? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = { clickedUuid = it.uuid },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Queue Episode 1").performClick()
        composeRule.waitForIdle()
        assertEquals("ep-1", clickedUuid)

        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Next").assertIsDisplayed()
        composeRule.onNodeWithText("Play Last").assertIsDisplayed()
        composeRule.onNodeWithText("Remove").assertIsDisplayed()
        composeRule.onNodeWithText("Play Now").assertDoesNotExist()
    }

    @Test
    fun `feed single tap plays and long press omits play now`() {
        val queue = sampleQueue(upNextCount = 1)
        val feed = sampleFeed(count = 2)
        var clickedUuid: String? = null

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onFeedEpisodeClicked = { clickedUuid = it.uuid },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Feed Episode 1").performClick()
        composeRule.waitForIdle()
        assertEquals("feed-1", clickedUuid)

        composeRule.onNodeWithText("Feed Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Next").assertIsDisplayed()
        composeRule.onNodeWithText("Play Last").assertIsDisplayed()
        composeRule.onNodeWithText("Play Now").assertDoesNotExist()
    }

    @Test
    fun `nonEInk floating PinnedNowPlayingBar renders artwork tint and handles Play-Pause and Expand taps`() {
        val queue = sampleQueue(upNextCount = 2)
        val artwork = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(AndroidColor.rgb(20, 128, 136))
        }
        var isPlaying by mutableStateOf(true)
        var toggleCalls = 0
        var expandCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = isPlaying,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    nonEInkMode = true,
                    artworkBitmap = artwork,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 12 * 60_000L,
                    playbackDurationMs = 30 * 60_000L,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = { expandCalls++ },
                    onTogglePlayPause = {
                        toggleCalls++
                        isPlaying = !isPlaying
                    },
                )
            }
        }

        composeRule.onNodeWithContentDescription("Pause").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, toggleCalls)
        composeRule.onNodeWithContentDescription("Play").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(2, toggleCalls)

        composeRule.onNodeWithContentDescription("Expand Now Playing").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, expandCalls)
    }

    @Test
    fun `shouldUseSideBySideBottomPills requires tonal wide screen and active now playing`() {
        assertFalse(shouldUseSideBySideBottomPills(700f, isTonal = true, isKompaktPreview = false, hasNowPlaying = false))
        assertFalse(shouldUseSideBySideBottomPills(700f, isTonal = false, isKompaktPreview = false, hasNowPlaying = true))
        assertFalse(shouldUseSideBySideBottomPills(700f, isTonal = true, isKompaktPreview = true, hasNowPlaying = true))
        assertFalse(shouldUseSideBySideBottomPills(599f, isTonal = true, isKompaktPreview = false, hasNowPlaying = true))
        assertTrue(shouldUseSideBySideBottomPills(600f, isTonal = true, isKompaktPreview = false, hasNowPlaying = true))
    }

    @Test
    @Config(qualifiers = "w640dp-h800dp-hdpi")
    fun `QueueScreen renders side-by-side nav and now playing pills on wide Non-E-Ink screen`() {
        val queue = sampleQueue(upNextCount = 3)
        var selectedTab by mutableStateOf(PodcastsHomeTab.UP_NEXT)
        var isPlaying by mutableStateOf(true)
        var expandCalls = 0
        var toggleCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
                    isPlaying = isPlaying,
                    selectedTab = selectedTab,
                    nonEInkMode = true,
                    nowPlayingPodcastTitle = queue.first().podcastTitle,
                    playbackPositionMs = 5 * 60_000L,
                    playbackDurationMs = 30 * 60_000L,
                    onSelectTab = { selectedTab = it },
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = { expandCalls++ },
                    onTogglePlayPause = {
                        toggleCalls++
                        isPlaying = !isPlaying
                    },
                )
            }
        }
        composeRule.waitForIdle()

        // Single PinnedNowPlayingBar instance (no duplicate stacked bar)
        assertEquals(1, composeRule.onAllNodesWithContentDescription("Expand Now Playing").fetchSemanticsNodes().size)

        val feedBounds = composeRule.onNodeWithText("Feed").getUnclippedBoundsInRoot()
        val upNextBounds = composeRule.onNodeWithText("Up Next").getUnclippedBoundsInRoot()
        val nowPlayingBounds = composeRule.onNodeWithContentDescription("Expand Now Playing").getUnclippedBoundsInRoot()

        assertTrue(
            "Expected nav pill left of Now Playing pill (upNext.right=${upNextBounds.right}, nowPlaying.left=${nowPlayingBounds.left})",
            upNextBounds.right < nowPlayingBounds.left,
        )
        assertTrue(
            "Expected side-by-side vertical overlap (feed=[${feedBounds.top}..${feedBounds.bottom}], nowPlaying=[${nowPlayingBounds.top}..${nowPlayingBounds.bottom}])",
            feedBounds.top < nowPlayingBounds.bottom && nowPlayingBounds.top < feedBounds.bottom,
        )

        composeRule.onNodeWithContentDescription("Pause").performClick()
        composeRule.waitForIdle()
        assertEquals(1, toggleCalls)

        composeRule.onNodeWithContentDescription("Expand Now Playing").performClick()
        composeRule.waitForIdle()
        assertEquals(1, expandCalls)

        composeRule.onNodeWithText("Feed").performClick()
        composeRule.waitForIdle()
        assertEquals(PodcastsHomeTab.FEED, selectedTab)
    }

    @Test
    @Config(qualifiers = "w640dp-h800dp-hdpi")
    fun `QueueScreen renders centered floating nav pill without Now Playing pill when queue is empty`() {
        var selectedTab by mutableStateOf(PodcastsHomeTab.FEED)
        val feed = sampleFeed(count = 2)
        val isTabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = selectedTab,
                    feedEpisodes = feed,
                    nonEInkMode = true,
                    onSelectTab = { selectedTab = it },
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        assertEquals(0, composeRule.onAllNodesWithContentDescription("Expand Now Playing").fetchSemanticsNodes().size)

        val feedBounds = composeRule.onNodeWithText("Feed").getUnclippedBoundsInRoot()
        val upNextBounds = composeRule.onNodeWithText("Up Next").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected centered floating pill at 640dp without Now Playing, feed.left=${feedBounds.left}, upNext.right=${upNextBounds.right}",
            feedBounds.left > 140.dp && upNextBounds.right < 500.dp,
        )

        composeRule.onNodeWithText("Feed").assert(isTabRole).assertIsSelected()
        composeRule.onNodeWithText("Up Next").assert(isTabRole).performClick()
        composeRule.waitForIdle()
        assertEquals(PodcastsHomeTab.UP_NEXT, selectedTab)
    }
}
