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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.components.EInkPushNavigationHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.podcasts.PodcastsAnimatedShellRoute
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.resolveAnimatedShellParent
import com.epod.podcasts.toAnimatedShellRoute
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
            resolvePodcastsPushParent(AppRoute.UiFontPicker(returnTo = AppRoute.NowPlaying)),
        )
        assertEquals(
            AppRoute.Settings(returnTo = AppRoute.Queue),
            resolvePodcastsPushParent(AppRoute.DevSettings(returnTo = AppRoute.Login)),
        )
    }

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
}
