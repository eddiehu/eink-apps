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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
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
import com.epod.podcasts.data.PodcastsLayoutMode
import com.epod.podcasts.data.PodcastsSortOrder
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SubscribedPodcastEntity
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
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()

        composeRule.onNodeWithText("Queue Episode 2").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Play Now").assertDoesNotExist()
    }

    @Test
    fun `nonEInk long press triggers Play Now directly without inline strip and list scrolls cleanly`() {
        val queue = sampleQueue(upNextCount = 15)
        val playedNow = mutableListOf<String>()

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
                    onPlayQueueEpisodeNow = { playedNow += it.uuid },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(listOf("ep-1"), playedNow)
        composeRule.onNodeWithText("Play Now").assertDoesNotExist()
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

        // Swipe left -> Remove (start inside row body to avoid right-edge drag handle)
        composeRule.onNodeWithText("Queue Episode 3").performTouchInput {
            down(Offset(320f, centerY))
            moveTo(Offset(100f, centerY))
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
        var removedUuid: String? = null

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
                    onRemoveFromUpNext = { ep ->
                        removedUuid = ep.uuid
                        toastFlow.tryEmit("Removed from Up Next")
                    },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").performClick()
        composeRule.waitForIdle()

        assertEquals("ep-1", removedUuid)
        composeRule.onNodeWithText("Remove").assertDoesNotExist()
        composeRule.onNodeWithText("Removed from Up Next").assertIsDisplayed()

        composeRule.mainClock.advanceTimeBy(1_500L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Removed from Up Next").assertDoesNotExist()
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
    fun `up next single tap opens detail and long press shows Play Now, Remove, and Move Up-Down with cross-page follow`() {
        var queueState by mutableStateOf(sampleQueue(upNextCount = 8))
        var clickedUuid: String? = null
        var playNowUuid: String? = null
        var playLastUuid: String? = null
        val toastFlow = MutableSharedFlow<String>(extraBufferCapacity = 4)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queueState,
                    nowPlayingTitle = queueState.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    actionToastEvents = toastFlow,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = { clickedUuid = it.uuid },
                    onPlayQueueEpisodeNow = { playNowUuid = it.uuid },
                    onPlayUpNextLast = {
                        playLastUuid = it.uuid
                        toastFlow.tryEmit("Moved to Play Last")
                    },
                    onMoveUpNextEpisodeBy = { ep, delta ->
                        val head = queueState.first()
                        val tail = queueState.drop(1).toMutableList()
                        val idx = tail.indexOfFirst { it.uuid == ep.uuid }
                        if (idx >= 0) {
                            val target = (idx + delta).coerceIn(0, tail.lastIndex)
                            val moved = tail.removeAt(idx)
                            tail.add(target, moved)
                            queueState = (listOf(head) + tail).mapIndexed { i, q -> q.copy(queuePosition = i) }
                        }
                    },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        // Single tap opens detail (does not trigger Play Now)
        composeRule.onNodeWithText("Queue Episode 1").performClick()
        composeRule.waitForIdle()
        assertEquals("ep-1", clickedUuid)
        assertEquals(null, playNowUuid)

        // Long press first Up Next item: disabled Move Up ignores tap & long-press
        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()
        composeRule.onNodeWithText("Remove").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Move Up").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Move Down").assertIsDisplayed()
        composeRule.onNodeWithText("Play Next").assertDoesNotExist()

        composeRule.onNodeWithContentDescription("Move Up").performClick()
        composeRule.onNodeWithContentDescription("Move Up").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()

        // Move ep-1 down -> strip stays open and ep-1 is now at index 1
        composeRule.onNodeWithContentDescription("Move Down").performClick()
        composeRule.waitForIdle()
        assertEquals("ep-1", queueState[2].uuid)
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()

        // Close strip, move to bottom item on Page 1 (ep-5), open strip, Move Down -> follows onto Page 2!
        composeRule.onNodeWithContentDescription("Close actions").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Queue Episode 5").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Move Down").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()

        // Long-press Move Down -> Play Last, dismisses strip, shows toast
        composeRule.onNodeWithContentDescription("Move Down").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals("ep-5", playLastUuid)
        composeRule.onNodeWithText("Play Now").assertDoesNotExist()
        composeRule.onNodeWithText("Moved to Play Last").assertIsDisplayed()
    }

    @Test
    fun `feed single tap opens detail and long press shows 3x1 Play Now, Play Next, Play Last`() {
        val queue = sampleQueue(upNextCount = 1)
        val feed = sampleFeed(count = 2)
        var clickedUuid: String? = null
        var playNowUuid: String? = null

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
                    onPlayFeedEpisodeNow = { playNowUuid = it.uuid },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }

        composeRule.onNodeWithText("Feed Episode 1").performClick()
        composeRule.waitForIdle()
        assertEquals("feed-1", clickedUuid)
        assertEquals(null, playNowUuid)

        composeRule.onNodeWithText("Feed Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()
        composeRule.onNodeWithText("Play Next").assertIsDisplayed()
        composeRule.onNodeWithText("Play Last").assertIsDisplayed()

        composeRule.onNodeWithText("Play Now").performClick()
        composeRule.waitForIdle()
        assertEquals("feed-1", playNowUuid)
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

        val podcastsBounds = composeRule.onNodeWithText("Podcasts").getUnclippedBoundsInRoot()
        val feedBounds = composeRule.onNodeWithText("Feed").getUnclippedBoundsInRoot()
        val upNextBounds = composeRule.onNodeWithText("Up Next").getUnclippedBoundsInRoot()
        val nowPlayingBounds = composeRule.onNodeWithContentDescription("Expand Now Playing").getUnclippedBoundsInRoot()

        assertTrue(
            "Expected Podcasts left of Feed in 3-tab floating nav pill",
            podcastsBounds.right <= feedBounds.left + 8.dp,
        )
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

        val feedTabMatcher = isTabRole and hasText("Feed")
        val feedBounds = composeRule.onNode(feedTabMatcher).getUnclippedBoundsInRoot()
        val upNextBounds = composeRule.onNodeWithText("Up Next").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected centered floating pill at 640dp without Now Playing, feed.left=${feedBounds.left}, upNext.right=${upNextBounds.right}",
            feedBounds.left > 140.dp && upNextBounds.right < 500.dp,
        )

        composeRule.onNode(feedTabMatcher).assertIsSelected()
        composeRule.onNodeWithText("Up Next").assert(isTabRole).performClick()
        composeRule.waitForIdle()
        assertEquals(PodcastsHomeTab.UP_NEXT, selectedTab)
    }

    @Test
    fun `nonEInk Up Next drag handle isolates gesture and commits reorderUpNext on drop`() {
        val queue = sampleQueue(upNextCount = 3)
        var tappedCount = 0
        var longPressedCount = 0
        var swipedCount = 0
        var committedOrder: List<String>? = null
        var committedHead: String? = null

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
                    onEpisodeClicked = { tappedCount++ },
                    onPlayQueueEpisodeNow = { longPressedCount++ },
                    onPlayUpNextNext = { swipedCount++ },
                    onRemoveFromUpNext = { swipedCount++ },
                    onReorderUpNext = { order, head ->
                        committedOrder = order
                        committedHead = head
                    },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        val row1Bounds = composeRule.onNodeWithText("Queue Episode 1").getUnclippedBoundsInRoot()
        val row3Bounds = composeRule.onNodeWithText("Queue Episode 3").getUnclippedBoundsInRoot()
        val dy = with(composeRule.density) { (row3Bounds.top - row1Bounds.top).toPx() }

        composeRule.onNodeWithContentDescription("Reorder Queue Episode 1").performTouchInput {
            down(center)
            moveBy(Offset(0f, dy * 0.55f))
            moveBy(Offset(0f, dy * 0.55f))
            up()
        }
        composeRule.waitForIdle()

        assertEquals(0, tappedCount)
        assertEquals(0, longPressedCount)
        assertEquals(0, swipedCount)
        assertEquals("ep-0", committedHead)
        assertEquals(listOf("ep-2", "ep-3", "ep-1"), committedOrder)
    }

    @Test
    fun `PodcastsSortAndViewSheet works with EInkPickerHost at 140pct scale and dismisses picker on close`() {
        var layoutMode by mutableStateOf(PodcastsLayoutMode.GRID_3)
        var sortOrder by mutableStateOf(PodcastsSortOrder.ALPHABETICAL)
        var showTitles by mutableStateOf(true)
        val podcasts = (1..4).map { idx ->
            SubscribedPodcastEntity(uuid = "pod-$idx", title = "Podcast $idx", author = "Host $idx")
        }

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = podcasts,
                    podcastsLayoutMode = layoutMode,
                    podcastsSortOrder = sortOrder,
                    podcastsShowTitles = showTitles,
                    onSetPodcastsLayoutMode = { layoutMode = it },
                    onSetPodcastsSortOrder = { sortOrder = it },
                    onSetPodcastsShowTitles = { showTitles = it },
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Podcasts (4)").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Podcasts View & Sort").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("View & Sort").assertIsDisplayed()

        // Open SORT BY picker via EInkPickerHost at 140% scale and select Recently Updated
        composeRule.onNodeWithContentDescription("SORT BY: A–Z").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Recently Updated").assertIsDisplayed()
        composeRule.onNodeWithText("Recently Updated").performClick()
        composeRule.waitForIdle()
        assertEquals(PodcastsSortOrder.RECENTLY_UPDATED, sortOrder)

        // Toggle layout to 2 Cols and toggle SHOW TITLES off
        composeRule.onNodeWithText("2 Cols").performClick()
        composeRule.waitForIdle()
        assertEquals(PodcastsLayoutMode.GRID_2, layoutMode)

        composeRule.onNodeWithContentDescription("Show Titles").performClick()
        composeRule.waitForIdle()
        assertFalse(showTitles)

        // Re-open picker then tap sheet header (hits picker scrim -> dismisses picker); tap again closes sheet
        composeRule.onNodeWithContentDescription("SORT BY: Recently Updated").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("A–Z").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Close View & Sort").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("A–Z").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Close View & Sort").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("View & Sort").assertDoesNotExist()
    }

    @Test
    fun `PodcastsSortAndViewSheet stacks SORT BY and LAYOUT vertically at 125pct font scale on 320dp`() {
        val podcasts = listOf(SubscribedPodcastEntity(uuid = "pod-1", title = "Podcast 1", author = "Host 1"))

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 125) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = podcasts,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Podcasts View & Sort").performClick()
        composeRule.waitForIdle()

        val sortLabelBounds = composeRule.onNodeWithText("SORT BY").getUnclippedBoundsInRoot()
        val sortButtonBounds = composeRule.onNodeWithContentDescription("SORT BY: A–Z").getUnclippedBoundsInRoot()
        val layoutLabelBounds = composeRule.onNodeWithText("LAYOUT").getUnclippedBoundsInRoot()
        val layoutToggleBounds = composeRule.onNodeWithText("3 Cols").getUnclippedBoundsInRoot()

        assertTrue(
            "Expected SORT BY label stacked above select button (label.bottom=${sortLabelBounds.bottom}, btn.top=${sortButtonBounds.top})",
            sortLabelBounds.bottom <= sortButtonBounds.top + 2.dp,
        )
        assertTrue(
            "Expected LAYOUT label stacked above segmented toggle (label.bottom=${layoutLabelBounds.bottom}, toggle.top=${layoutToggleBounds.top})",
            layoutLabelBounds.bottom <= layoutToggleBounds.top + 2.dp,
        )
    }

    @Test
    fun `nonEInk Up Next mid-drag queue mutation aborts without committing onReorderUpNext`() {
        var queueState by mutableStateOf(sampleQueue(upNextCount = 3))
        var reorderCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = queueState,
                    nowPlayingTitle = queueState.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    nonEInkMode = true,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onReorderUpNext = { _, _ -> reorderCalls++ },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        val row1Bounds = composeRule.onNodeWithText("Queue Episode 1").getUnclippedBoundsInRoot()
        val row3Bounds = composeRule.onNodeWithText("Queue Episode 3").getUnclippedBoundsInRoot()
        val dy = with(composeRule.density) { (row3Bounds.top - row1Bounds.top).toPx() }

        composeRule.onNodeWithContentDescription("Reorder Queue Episode 1").performTouchInput {
            down(center)
            moveBy(Offset(0f, dy * 0.55f))
        }
        composeRule.waitForIdle()

        // Mutate queue mid-drag before finger lifts -> abort must block commit on release
        queueState = queueState.filterNot { it.uuid == "ep-3" }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Reorder Queue Episode 1").performTouchInput {
            up()
        }
        composeRule.waitForIdle()

        assertEquals(0, reorderCalls)
    }

    @Test
    fun `nonEInk Up Next clears optimistic order immediately on Room same-set reorder and skips commit on cancellation`() {
        var queueState by mutableStateOf(sampleQueue(upNextCount = 3))
        var nonEInkMode by mutableStateOf(true)
        val committedOrders = mutableListOf<List<String>>()

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                QueueScreen(
                    queue = queueState,
                    nowPlayingTitle = queueState.first().title,
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.UP_NEXT,
                    nonEInkMode = nonEInkMode,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onReorderUpNext = { order, _ -> committedOrders += order },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        val row1Bounds = composeRule.onNodeWithText("Queue Episode 1").getUnclippedBoundsInRoot()
        val row3Bounds = composeRule.onNodeWithText("Queue Episode 3").getUnclippedBoundsInRoot()
        val dy = with(composeRule.density) { (row3Bounds.top - row1Bounds.top).toPx() }

        // Complete a drag ep-1 -> end ([ep-2, ep-3, ep-1])
        composeRule.onNodeWithContentDescription("Reorder Queue Episode 1").performTouchInput {
            down(center)
            moveBy(Offset(0f, dy * 0.55f))
            moveBy(Offset(0f, dy * 0.55f))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf(listOf("ep-2", "ep-3", "ep-1")), committedOrders)

        // Room confirms the same-set reorder, then immediately reorders back -> must not be shadowed by stale optimistic order
        val head = queueState.first()
        val byId = queueState.drop(1).associateBy { it.uuid }
        queueState = listOf(head) + listOf("ep-2", "ep-3", "ep-1").mapIndexed { idx, id ->
            byId.getValue(id).copy(queuePosition = idx + 1)
        }
        composeRule.waitForIdle()
        queueState = listOf(head) + listOf("ep-1", "ep-2", "ep-3").mapIndexed { idx, id ->
            byId.getValue(id).copy(queuePosition = idx + 1)
        }
        composeRule.waitForIdle()

        val ep1AfterReset = composeRule.onNodeWithText("Queue Episode 1").getUnclippedBoundsInRoot()
        val ep2AfterReset = composeRule.onNodeWithText("Queue Episode 2").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected ep-1 back above ep-2 after optimistic order cleared (ep1.top=${ep1AfterReset.top}, ep2.top=${ep2AfterReset.top})",
            ep1AfterReset.top < ep2AfterReset.top,
        )

        // Start another drag and dispose/cancel mid-drag by toggling nonEInkMode = false -> must NOT commit
        composeRule.onNodeWithContentDescription("Reorder Queue Episode 1").performTouchInput {
            down(center)
            moveBy(Offset(0f, dy * 0.55f))
        }
        composeRule.waitForIdle()
        nonEInkMode = false
        composeRule.waitForIdle()
        assertEquals(1, committedOrders.size)
    }

    @Test
    fun `UpNextReorderLeadingStrip disables boundary actions while keeping middle item fully enabled`() {
        val queue = sampleQueue(upNextCount = 3)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = queue,
                    nowPlayingTitle = queue.first().title,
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
        composeRule.waitForIdle()

        // Item #1: Move Up disabled, Move Down enabled
        composeRule.onNodeWithText("Queue Episode 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Move Up").assertIsNotEnabled()
        composeRule.onNodeWithContentDescription("Move Down").assertIsEnabled()

        // Item #2 (middle): both enabled
        composeRule.onNodeWithText("Queue Episode 2").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Move Up").assertIsEnabled()
        composeRule.onNodeWithContentDescription("Move Down").assertIsEnabled()

        // Item #3 (last): Move Up enabled, Move Down disabled
        composeRule.onNodeWithText("Queue Episode 3").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Move Up").assertIsEnabled()
        composeRule.onNodeWithContentDescription("Move Down").assertIsNotEnabled()
    }

    @Test
    fun `PodcastsGridTab handles loading, empty, grid and list clicks, tab selection, and E-Ink grid paging`() {
        var selectedTab by mutableStateOf(PodcastsHomeTab.UP_NEXT)
        var podcasts by mutableStateOf<List<SubscribedPodcastEntity>>(emptyList())
        var isPodcastsSyncing by mutableStateOf(true)
        var layoutMode by mutableStateOf(PodcastsLayoutMode.GRID_3)
        val clickedPodcasts = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = selectedTab,
                    subscribedPodcasts = podcasts,
                    isPodcastsSyncing = isPodcastsSyncing,
                    podcastsLayoutMode = layoutMode,
                    onSelectTab = { selectedTab = it },
                    onPodcastClicked = { clickedPodcasts += it.uuid },
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Tap Podcasts tab -> shows loading state
        composeRule.onNodeWithText("Podcasts").performClick()
        composeRule.waitForIdle()
        assertEquals(PodcastsHomeTab.PODCASTS, selectedTab)
        composeRule.onNodeWithText("Loading podcasts…").assertIsDisplayed()

        // Sync finishes empty -> shows pull-to-refresh empty state
        isPodcastsSyncing = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No subscribed podcasts.\nPull down to refresh.").assertIsDisplayed()

        // Populate 12 podcasts -> E-Ink 3-col grid paginates (1 / 2) and supports grid & list clicks
        podcasts = (1..12).map { idx ->
            SubscribedPodcastEntity(uuid = "pod-$idx", title = "Show $idx", author = "Author $idx")
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Show 1").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("pod-1"), clickedPodcasts)

        // Swipe left to page 2 -> Show 10 appears
        composeRule.onNodeWithText("Show 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Show 10").fetchSemanticsNodes().isNotEmpty())

        // Switch to LIST layout -> clicking Show 1 invokes onPodcastClicked
        layoutMode = PodcastsLayoutMode.LIST
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Show 1").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("pod-1", "pod-1"), clickedPodcasts)
    }

    @Test
    fun `Feed shows podcast artwork in Non-E-Ink mode and omits cover slot in Strict E-Ink mode`() {
        var nonEInkMode by mutableStateOf(true)
        val feed = sampleFeed(count = 2)
        val thumbBmp = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565).apply {
            eraseColor(AndroidColor.rgb(24, 120, 130))
        }

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    nonEInkMode = nonEInkMode,
                    cachedThumbnailLookup = { uuid -> if (uuid == "pod-f-1") thumbBmp else null },
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Non-E-Ink mode renders artwork slot for cached bitmap (pod-f-1) and monogram fallback for pod-f-2 ("FP")
        composeRule.onNodeWithTag("feed_episode_artwork_feed-1", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("feed_episode_artwork_feed-2", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("FP", useUnmergedTree = true).assertIsDisplayed()
        val artworkBounds = composeRule.onNodeWithTag("feed_episode_artwork_feed-1", useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        val nonEInkTitleBounds = composeRule.onNodeWithText("Feed Episode 1", useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Feed Episode 1 title indented beside 44dp artwork (art.right=${artworkBounds.right}, title.left=${nonEInkTitleBounds.left})",
            nonEInkTitleBounds.left >= artworkBounds.right + 8.dp && nonEInkTitleBounds.left >= 54.dp,
        )

        // Strict E-Ink mode omits artwork / monogram cover slot completely
        nonEInkMode = false
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodesWithTag("feed_episode_artwork_feed-1", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag("feed_episode_artwork_feed-2", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithText("FP", useUnmergedTree = true).fetchSemanticsNodes().size)
        val einkTitleBounds = composeRule.onNodeWithText("Feed Episode 1", useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Strict E-Ink Feed Episode 1 title flush with row padding (left=${einkTitleBounds.left})",
            einkTitleBounds.left < nonEInkTitleBounds.left - 30.dp,
        )
    }

    @Test
    fun `feed header renders Feed without count in both Strict E-Ink and Non-E-Ink modes`() {
        var nonEInkMode by mutableStateOf(false)
        val feed = sampleFeed(count = 4)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    nonEInkMode = nonEInkMode,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        // In Strict E-Ink mode: header says "Feed" (tab label is also "Feed", so 2 nodes) and never "Feed (4)"
        assertEquals(0, composeRule.onAllNodesWithText("Feed (4)").fetchSemanticsNodes().size)
        assertEquals(2, composeRule.onAllNodesWithText("Feed").fetchSemanticsNodes().size)

        nonEInkMode = true
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodesWithText("Feed (4)").fetchSemanticsNodes().size)
        assertEquals(2, composeRule.onAllNodesWithText("Feed").fetchSemanticsNodes().size)
    }

    @Test
    fun `strict E-Ink multi-page Feed shows Page N pill, flips pages, and tapping Page 2 jumps to Page 1`() {
        val feed = sampleFeed(count = 8)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    nonEInkMode = false,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Page 1").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("1 / 2").fetchSemanticsNodes().size)

        composeRule.onNodeWithText("Feed Episode 2").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Page 2").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Page 2, tap to return to page 1").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Page 1").assertIsDisplayed()
        composeRule.onNodeWithText("Feed Episode 1").assertIsDisplayed()
    }

    @Test
    fun `strict E-Ink Feed does not load more on mount and triggers onLoadMoreFeed when flipping near end`() {
        val feed = sampleFeed(count = 16)
        var loadMoreCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    canLoadMoreFeed = true,
                    nonEInkMode = false,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onLoadMoreFeed = { loadMoreCalls++ },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Must not auto-load on initial mount at Page 1
        assertEquals(0, loadMoreCalls)
        composeRule.onNodeWithText("Page 1").assertIsDisplayed()

        // Flip forward toward the last 2 pages -> triggers onLoadMoreFeed
        composeRule.onNodeWithText("Feed Episode 2").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Page 2").assertIsDisplayed()
        composeRule.onNodeWithText("Feed Episode 7").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Page 3").assertIsDisplayed()

        assertTrue("Expected onLoadMoreFeed to fire when flipping forward near end", loadMoreCalls >= 1)
    }

    @Test
    fun `nonEInk Feed displays loading footer and error Retry button calling onRetryLoadMoreFeed`() {
        val feed = sampleFeed(count = 2)
        var isLoadingMore by mutableStateOf(true)
        var errorMessage by mutableStateOf<String?>(null)
        var retryCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    isFeedLoadingMore = isLoadingMore,
                    canLoadMoreFeed = true,
                    feedBackfillError = errorMessage,
                    nonEInkMode = true,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onRetryLoadMoreFeed = { retryCalls++ },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Loading older episodes…").assertIsDisplayed()

        isLoadingMore = false
        errorMessage = "Couldn't load older episodes."
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Loading older episodes…").assertDoesNotExist()
        composeRule.onNodeWithText("Couldn't load older episodes.").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, retryCalls)
    }

    @Test
    fun `strict E-Ink 1-page Feed triggers onLoadMoreFeed when swiping past end`() {
        val feed = sampleFeed(count = 2)
        var loadMoreCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    canLoadMoreFeed = true,
                    nonEInkMode = false,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onLoadMoreFeed = { loadMoreCalls++ },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        assertEquals(0, loadMoreCalls)
        // 1-page feed has no "Page N" pill
        assertEquals(0, composeRule.onAllNodesWithText("Page 1").fetchSemanticsNodes().size)

        composeRule.onNodeWithText("Feed Episode 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()

        assertEquals(1, loadMoreCalls)
    }

    @Test
    fun `strict E-Ink Feed with feedBackfillError shows toast and swiping past end triggers onRetryLoadMoreFeed`() {
        val feed = sampleFeed(count = 2)
        var isLoadingMore by mutableStateOf(false)
        var errorMessage by mutableStateOf<String?>(null)
        var loadMoreCalls = 0
        var retryCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.FEED,
                    feedEpisodes = feed,
                    isFeedLoadingMore = isLoadingMore,
                    canLoadMoreFeed = true,
                    feedBackfillError = errorMessage,
                    nonEInkMode = false,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onLoadMoreFeed = { loadMoreCalls++ },
                    onRetryLoadMoreFeed = { retryCalls++ },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        errorMessage = "Couldn't load older episodes."
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Couldn't load older episodes.").assertIsDisplayed()

        composeRule.onNodeWithText("Feed Episode 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()

        assertEquals(1, retryCalls)
        assertEquals(0, loadMoreCalls)

        // While loading, swiping past end is ignored
        isLoadingMore = true
        errorMessage = null
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Feed Episode 1").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()

        assertEquals(1, retryCalls)
        assertEquals(0, loadMoreCalls)
    }

    @Test
    fun `nonEInk Up Next drag handles expose Move Up and Move Down custom accessibility actions with boundary gating`() {
        val queue = sampleQueue(upNextCount = 3)
        val moveCalls = mutableListOf<Pair<String, Int>>()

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
                    onMoveUpNextEpisodeBy = { ep, delta -> moveCalls += ep.uuid to delta },
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()

        fun customActionLabels(desc: String): List<String> {
            val node = composeRule.onNodeWithContentDescription(desc).fetchSemanticsNode()
            return node.config[SemanticsActions.CustomActions].map { it.label }
        }

        // First Up Next item: Move Down only
        assertEquals(listOf("Move Down"), customActionLabels("Reorder Queue Episode 1"))
        // Middle Up Next item: Move Up and Move Down
        assertEquals(listOf("Move Up", "Move Down"), customActionLabels("Reorder Queue Episode 2"))
        // Last Up Next item: Move Up only
        assertEquals(listOf("Move Up"), customActionLabels("Reorder Queue Episode 3"))

        val midActions = composeRule.onNodeWithContentDescription("Reorder Queue Episode 2")
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
        assertTrue(midActions.first { it.label == "Move Up" }.action())
        assertTrue(midActions.first { it.label == "Move Down" }.action())
        assertEquals(listOf("ep-2" to -1, "ep-2" to 1), moveCalls)
    }

    @Test
    fun `PodcastsGridTab reloads thumbnail when artworkVersion increments`() {
        var artworkVersion by mutableStateOf(0L)
        var loaderCalls = 0
        val bmpV1 = Bitmap.createBitmap(48, 48, Bitmap.Config.RGB_565).apply {
            eraseColor(AndroidColor.BLACK)
        }
        val bmpV2 = Bitmap.createBitmap(48, 48, Bitmap.Config.RGB_565).apply {
            eraseColor(AndroidColor.DKGRAY)
        }
        var currentCached: Bitmap? = bmpV1

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                QueueScreen(
                    queue = emptyList(),
                    nowPlayingTitle = "",
                    isPlaying = false,
                    selectedTab = PodcastsHomeTab.PODCASTS,
                    subscribedPodcasts = listOf(
                        SubscribedPodcastEntity(uuid = "pod-art-v", title = "Art Show", author = "Host"),
                    ),
                    podcastsLayoutMode = PodcastsLayoutMode.GRID_3,
                    cachedThumbnailLookup = { uuid -> if (uuid == "pod-art-v") currentCached else null },
                    thumbnailLoader = { uuid, _ ->
                        loaderCalls++
                        if (uuid == "pod-art-v") bmpV2 else null
                    },
                    artworkVersion = artworkVersion,
                    onSyncNow = {},
                    onOpenSettings = {},
                    onEpisodeClicked = {},
                    onOpenNowPlaying = {},
                    onTogglePlayPause = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(0, loaderCalls)

        // Simulate disk replacement: RAM evicted (cached -> null) + artworkVersion incremented
        currentCached = null
        artworkVersion = 1L
        composeRule.waitForIdle()

        assertEquals(1, loaderCalls)
    }
}
