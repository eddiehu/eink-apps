package com.epod.eink.ui.components

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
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
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi")
class EInkInlineActionRowTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun `computeInlineActionGridSpec chooses single row or 2x2 across Kompakt font scales and wide tablets`() {
        // Kompakt 320dp: 3 short-word actions stay 3x1 across 85%, 100%, and 140%
        for (scale in listOf(0.85f, 1.0f, 1.4f)) {
            assertEquals(
                InlineActionGridSpec(columns = 3, rows = 1),
                computeInlineActionGridSpec(
                    actionCount = 3,
                    availableWidthDp = 320f,
                    fontScale = scale,
                    longestWordChars = 4,
                ),
            )
        }

        // Kompakt 320dp: 4 actions switch to 2x2 across all font scales
        for (scale in listOf(0.85f, 1.0f, 1.4f)) {
            assertEquals(
                InlineActionGridSpec(columns = 2, rows = 2),
                computeInlineActionGridSpec(
                    actionCount = 4,
                    availableWidthDp = 320f,
                    fontScale = scale,
                    longestWordChars = 6,
                ),
            )
        }

        // Kompakt 320dp: 3 actions with a long word ("Download", 8 chars) at 140% switch to 2x2
        assertEquals(
            InlineActionGridSpec(columns = 2, rows = 2),
            computeInlineActionGridSpec(
                actionCount = 3,
                availableWidthDp = 320f,
                fontScale = 1.4f,
                longestWordChars = 8,
            ),
        )

        // Wide tablet (>= 600dp, 96dp horizontal padding -> 463dp usable >= 380dp): 4 actions stay 4x1
        assertEquals(
            InlineActionGridSpec(columns = 4, rows = 1),
            computeInlineActionGridSpec(
                actionCount = 4,
                availableWidthDp = 600f,
                fontScale = 1.0f,
                longestWordChars = 6,
                stripHorizontalPaddingDp = 96f,
            ),
        )

        // Non-finite and boundary inputs fail safely
        assertEquals(
            InlineActionGridSpec(columns = 1, rows = 1),
            computeInlineActionGridSpec(
                actionCount = 0,
                availableWidthDp = Float.NaN,
                fontScale = Float.POSITIVE_INFINITY,
                longestWordChars = 0,
            ),
        )
        assertEquals(
            InlineActionGridSpec(columns = 3, rows = 1),
            computeInlineActionGridSpec(
                actionCount = 3,
                availableWidthDp = Float.NaN,
                fontScale = Float.NaN,
                longestWordChars = -3,
                stripHorizontalPaddingDp = Float.NEGATIVE_INFINITY,
                frameOverheadDp = Float.NaN,
            ),
        )
    }

    @Test
    fun `long press opens strip with haptic feedback, executes action, and dismisses`() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val recordingHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }
        var menuOpenedCount = 0
        var playNextCount = 0
        var rowClickCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                CompositionLocalProvider(LocalHapticFeedback provides recordingHaptic) {
                    val state = rememberEInkInlineActionState()
                    Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                        EInkInlineActionRow(
                            itemKey = "ep-1",
                            state = state,
                            actions = listOf(
                                EInkInlineAction("now", "Play Now", tone = EInkButtonTone.PRIMARY) {},
                                EInkInlineAction("next", "Play Next", tone = EInkButtonTone.NEUTRAL) { playNextCount++ },
                                EInkInlineAction("last", "Play Last", tone = EInkButtonTone.NEUTRAL) {},
                            ),
                            onClick = { rowClickCount++ },
                            onMenuOpened = { menuOpenedCount++ },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            BasicText("Episode One", modifier = Modifier.padding(12.dp))
                        }
                    }
                }
            }
        }

        composeRule.onNodeWithText("Episode One").performTouchInput { longClick() }
        composeRule.waitForIdle()

        assertEquals(listOf(HapticFeedbackType.LongPress), haptics)
        assertEquals(1, menuOpenedCount)
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()
        composeRule.onNodeWithText("Play Next").assertIsDisplayed()
        composeRule.onNodeWithText("Play Last").assertIsDisplayed()

        composeRule.onNodeWithText("Play Next").performClick()
        composeRule.waitForIdle()

        assertEquals(1, playNextCount)
        assertEquals(0, rowClickCount)
        composeRule.onNodeWithText("Play Next").assertDoesNotExist()
        composeRule.onNodeWithText("Episode One").assertIsDisplayed()
    }

    @Test
    fun `close button and tapping second row dismiss active menu without triggering callbacks`() {
        var row1Clicks = 0
        var row2Clicks = 0
        var actionClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                val state = rememberEInkInlineActionState()
                Column(modifier = Modifier.fillMaxWidth()) {
                    Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                        EInkInlineActionRow(
                            itemKey = "ep-1",
                            state = state,
                            actions = listOf(
                                EInkInlineAction("now", "Play Now") { actionClicks++ },
                                EInkInlineAction("next", "Play Next") { actionClicks++ },
                                EInkInlineAction("last", "Play Last") { actionClicks++ },
                                EInkInlineAction("rm", "Remove", tone = EInkButtonTone.DESTRUCTIVE) { actionClicks++ },
                            ),
                            onClick = { row1Clicks++ },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            BasicText("Episode One", modifier = Modifier.padding(12.dp))
                        }
                    }
                    Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                        EInkInlineActionRow(
                            itemKey = "ep-2",
                            state = state,
                            actions = listOf(
                                EInkInlineAction("now", "Play Now") { actionClicks++ },
                            ),
                            onClick = { row2Clicks++ },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            BasicText("Episode Two", modifier = Modifier.padding(12.dp))
                        }
                    }
                }
            }
        }

        // Open row 1 and close via CloseCrossGlyph button
        composeRule.onNodeWithText("Episode One").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Close actions").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Episode One").assertIsDisplayed()
        assertEquals(0, actionClicks)

        // Open row 1 again, then tap row 2 -> consumes tap to dismiss row 1 without firing row 2 click
        composeRule.onNodeWithText("Episode One").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").assertIsDisplayed()

        composeRule.onNodeWithText("Episode Two").performClick()
        composeRule.waitForIdle()
        assertEquals(0, row2Clicks)
        assertEquals(0, row1Clicks)
        composeRule.onNodeWithText("Remove").assertDoesNotExist()
        composeRule.onNodeWithText("Episode One").assertIsDisplayed()

        // Now tapping row 2 fires its onClick normally
        composeRule.onNodeWithText("Episode Two").performClick()
        composeRule.waitForIdle()
        assertEquals(1, row2Clicks)
    }

    @Test
    fun `system back press dismisses open inline action strip`() {
        var backDispatcher: OnBackPressedDispatcher? = null

        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            EInkTheme(nightMode = false) {
                val state = rememberEInkInlineActionState()
                Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                    EInkInlineActionRow(
                        itemKey = "ep-back",
                        state = state,
                        actions = listOf(
                            EInkInlineAction("now", "Play Now") {},
                            EInkInlineAction("next", "Play Next") {},
                            EInkInlineAction("last", "Play Last") {},
                        ),
                        onClick = {},
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        BasicText("Back Row", modifier = Modifier.padding(12.dp))
                    }
                }
            }
        }

        composeRule.onNodeWithText("Back Row").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()

        composeRule.runOnUiThread {
            backDispatcher!!.onBackPressed()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").assertDoesNotExist()
        composeRule.onNodeWithText("Back Row").assertIsDisplayed()
    }

    @Test
    fun `unbounded LazyColumn mode expands and invokes actions without clipping or crashing`() {
        var removedCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                val state = rememberEInkInlineActionState()
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    item(key = "lazy-1") {
                        EInkInlineActionRow(
                            itemKey = "lazy-1",
                            state = state,
                            actions = listOf(
                                EInkInlineAction("now", "Play Now", tone = EInkButtonTone.PRIMARY) {},
                                EInkInlineAction("next", "Play Next", tone = EInkButtonTone.NEUTRAL) {},
                                EInkInlineAction("last", "Play Last", tone = EInkButtonTone.NEUTRAL) {},
                                EInkInlineAction("rm", "Remove", tone = EInkButtonTone.DESTRUCTIVE) { removedCount++ },
                            ),
                            onClick = {},
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            BasicText(
                                text = "Unbounded Lazy Row",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 18.dp),
                            )
                        }
                    }
                }
            }
        }

        composeRule.onNodeWithText("Unbounded Lazy Row").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        assertEquals(1, removedCount)
        composeRule.onNodeWithText("Unbounded Lazy Row").assertIsDisplayed()
    }

    @Test
    fun `EInkBottomTabBar exposes Role Tab, selected semantics, and selection callback`() {
        val selectedTabs = mutableListOf<String>()
        val isTabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkBottomTabBar(
                    tabs = listOf(
                        EInkBottomTabItem("feed", "Feed"),
                        EInkBottomTabItem("up_next", "Up Next"),
                    ),
                    selectedKey = "up_next",
                    onSelectTab = { selectedTabs += it },
                )
            }
        }

        composeRule.onNodeWithText("Feed")
            .assert(isTabRole)
            .assertIsNotSelected()
        composeRule.onNodeWithText("Up Next")
            .assert(isTabRole)
            .assertIsSelected()

        composeRule.onNodeWithText("Feed").performClick()
        composeRule.waitForIdle()
        assertTrue(selectedTabs == listOf("feed"))
    }

    @Test
    fun `shouldUseFloatingBottomNavPill requires tonal non-Kompakt viewport at least 600dp`() {
        assertFalse(shouldUseFloatingBottomNavPill(viewportWidthDp = 800f, isTonal = false, isKompaktPreview = false))
        assertFalse(shouldUseFloatingBottomNavPill(viewportWidthDp = 800f, isTonal = true, isKompaktPreview = true))
        assertFalse(shouldUseFloatingBottomNavPill(viewportWidthDp = 599f, isTonal = true, isKompaktPreview = false))
        assertFalse(shouldUseFloatingBottomNavPill(viewportWidthDp = Float.NaN, isTonal = true, isKompaktPreview = false))
        assertFalse(shouldUseFloatingBottomNavPill(viewportWidthDp = Float.POSITIVE_INFINITY, isTonal = true, isKompaktPreview = false))
        assertTrue(shouldUseFloatingBottomNavPill(viewportWidthDp = 600f, isTonal = true, isKompaktPreview = false))
        assertTrue(shouldUseFloatingBottomNavPill(viewportWidthDp = 840f, isTonal = true, isKompaktPreview = false))
    }

    @Test
    fun `EInkBottomTabBar renders docked 64dp mobile bar in tonal narrow viewport`() {
        val selectedTabs = mutableListOf<String>()
        val isTabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkBottomTabBar(
                    tabs = listOf(
                        EInkBottomTabItem("feed", "Feed", icon = { c, m -> FeedGlyph(c, m) }),
                        EInkBottomTabItem("later", "Later", icon = { c, m -> LaterBookmarkGlyph(c, m) }),
                        EInkBottomTabItem("books", "Books", icon = { c, m -> BooksGlyph(c, m) }),
                    ),
                    selectedKey = "later",
                    onSelectTab = { selectedTabs += it },
                    modifier = Modifier.testTag("bottom_bar"),
                )
            }
        }

        val barBounds = composeRule.onNodeWithTag("bottom_bar").getUnclippedBoundsInRoot()
        assertTrue("Expected >= 64.dp docked bar height, got ${barBounds.bottom - barBounds.top}", (barBounds.bottom - barBounds.top) >= 64.dp)
        composeRule.onNodeWithText("Later").assert(isTabRole).assertIsSelected()
        composeRule.onNodeWithText("Feed").assert(isTabRole).assertIsNotSelected().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("feed"), selectedTabs)
    }

    @Test
    @Config(qualifiers = "w640dp-h800dp-hdpi")
    fun `EInkBottomTabBar switches to centered floating pill at 640dp and reverts under KompaktPreview`() {
        val selectedTabs = mutableListOf<String>()
        val isTabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    EInkBottomTabBar(
                        tabs = listOf(
                            EInkBottomTabItem("feed", "Feed", icon = { c, m -> FeedGlyph(c, m) }),
                            EInkBottomTabItem("up_next", "Up Next", icon = { c, m -> UpNextQueueGlyph(c, m) }),
                        ),
                        selectedKey = "feed",
                        onSelectTab = { selectedTabs += it },
                        modifier = Modifier.testTag("wide_bar"),
                    )
                    KompaktPreviewContainer(
                        mode = KompaktPreviewMode.FIT_SCREEN,
                        onExitPreview = {},
                        modifier = Modifier.weight(1f),
                    ) {
                        EInkBottomTabBar(
                            tabs = listOf(
                                EInkBottomTabItem("feed", "Kompakt Feed"),
                                EInkBottomTabItem("up_next", "Kompakt Queue"),
                            ),
                            selectedKey = "feed",
                            onSelectTab = {},
                            viewportWidthDp = 640.dp,
                            modifier = Modifier.testTag("kompakt_bar"),
                        )
                    }
                }
            }
        }

        val feedBounds = composeRule.onNodeWithText("Feed").getUnclippedBoundsInRoot()
        val upNextBounds = composeRule.onNodeWithText("Up Next").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected centered floating pill tabs well inside 640dp viewport, feed.left=${feedBounds.left}, upNext.right=${upNextBounds.right}",
            feedBounds.left > 100.dp && upNextBounds.right < 540.dp,
        )
        composeRule.onNodeWithText("Feed").assert(isTabRole).assertIsSelected()
        composeRule.onNodeWithText("Up Next").assert(isTabRole).assertIsNotSelected().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("up_next"), selectedTabs)

        // Kompakt preview suppresses floating pill even on wide viewportWidthDp (renders docked >= 64.dp)
        val kompaktBarBounds = composeRule.onNodeWithTag("kompakt_bar").getUnclippedBoundsInRoot()
        assertTrue((kompaktBarBounds.bottom - kompaktBarBounds.top) >= 64.dp)
        assertTrue((kompaktBarBounds.bottom - kompaktBarBounds.top) < 70.dp)
    }

    @Test
    @Config(qualifiers = "w640dp-h800dp-hdpi")
    fun `EInkBottomTabBar floating pill stays unclipped and clickable at 140pct font scale`() {
        val selectedKey = androidx.compose.runtime.mutableStateOf("feed")
        val isTabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true, uiFontScalePercent = 140) {
                EInkBottomTabBar(
                    tabs = listOf(
                        EInkBottomTabItem("feed", "Feed", icon = { c, m -> FeedGlyph(c, m) }),
                        EInkBottomTabItem("later", "Later", icon = { c, m -> LaterBookmarkGlyph(c, m) }),
                        EInkBottomTabItem("books", "Books", icon = { c, m -> BooksGlyph(c, m) }),
                    ),
                    selectedKey = selectedKey.value,
                    onSelectTab = { selectedKey.value = it },
                )
            }
        }
        composeRule.waitForIdle()

        val booksNode = composeRule.onNodeWithText("Books")
        booksNode.assertIsDisplayed().assert(isTabRole)
        val booksBounds = booksNode.getUnclippedBoundsInRoot()
        assertTrue("Expected unclipped touch height >= 44.dp at 140%, got ${booksBounds.bottom - booksBounds.top}", (booksBounds.bottom - booksBounds.top) >= 44.dp)

        booksNode.performClick()
        composeRule.waitForIdle()
        assertEquals("books", selectedKey.value)
        composeRule.onNodeWithText("Books").assertIsSelected()
    }

    @Test
    fun `disabled inline action and disabled row respect enabled flag while still dismissing active strips`() {
        var enabledActionCount = 0
        var disabledActionCount = 0
        var disabledRowClicks = 0
        var disabledRowMenuOpened = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                val state = rememberEInkInlineActionState()
                Column(modifier = Modifier.fillMaxWidth()) {
                    Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                        EInkInlineActionRow(
                            itemKey = "ep-1",
                            state = state,
                            actions = listOf(
                                EInkInlineAction("now", "Play Now", enabled = true) { enabledActionCount++ },
                                EInkInlineAction("rm", "Disabled Action", enabled = false) { disabledActionCount++ },
                            ),
                            onClick = {},
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            BasicText("Active Row", modifier = Modifier.padding(12.dp))
                        }
                    }
                    Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                        EInkInlineActionRow(
                            itemKey = "ep-disabled",
                            state = state,
                            enabled = false,
                            actions = listOf(
                                EInkInlineAction("now", "Should Not Open") {},
                            ),
                            onClick = { disabledRowClicks++ },
                            onMenuOpened = { disabledRowMenuOpened++ },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            BasicText("Disabled Row", modifier = Modifier.padding(12.dp))
                        }
                    }
                }
            }
        }

        // Disabled row ignores long-press and click when idle
        composeRule.onNodeWithText("Disabled Row").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Should Not Open").assertDoesNotExist()
        assertEquals(0, disabledRowMenuOpened)

        composeRule.onNodeWithText("Disabled Row").performClick()
        composeRule.waitForIdle()
        assertEquals(0, disabledRowClicks)

        // Open row 1; tapping disabled action neither fires nor dismisses strip
        composeRule.onNodeWithText("Active Row").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Disabled Action").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(0, disabledActionCount)
        composeRule.onNodeWithText("Disabled Action").assertIsDisplayed()
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()

        // Tapping disabled row while another strip is active dismisses the strip without firing row click
        composeRule.onNodeWithText("Disabled Row").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").assertDoesNotExist()
        assertEquals(0, disabledRowClicks)
        assertEquals(0, enabledActionCount)
    }

    @Test
    fun `inline action icons render in both single-row and multi-row grids and remain clickable`() {
        var playNowClicks = 0
        var removeClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                val singleState = rememberEInkInlineActionState().apply { open("single") }
                val multiState = rememberEInkInlineActionState().apply { open("multi") }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                        EInkInlineActionRow(
                            itemKey = "single",
                            state = singleState,
                            actions = listOf(
                                EInkInlineAction(
                                    id = "now",
                                    label = "Play Now",
                                    contentDescription = "Single Play Now",
                                    icon = { color, mod ->
                                        PlayPauseGlyph(isPlaying = false, color = color, modifier = mod.testTag("single-icon-now"))
                                    },
                                ) { playNowClicks++ },
                                EInkInlineAction(
                                    id = "next",
                                    label = "Play Next",
                                    icon = { color, mod ->
                                        QueueNextGlyph(color = color, modifier = mod.testTag("single-icon-next"))
                                    },
                                ) {},
                                EInkInlineAction(
                                    id = "last",
                                    label = "Play Last",
                                    icon = { color, mod ->
                                        QueueLastGlyph(color = color, modifier = mod.testTag("single-icon-last"))
                                    },
                                ) {},
                            ),
                            onClick = {},
                            modifier = Modifier.fillMaxSize(),
                        ) {}
                    }
                    Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                        EInkInlineActionRow(
                            itemKey = "multi",
                            state = multiState,
                            actions = listOf(
                                EInkInlineAction("now4", "Play Now", icon = { c, m -> PlayPauseGlyph(false, c, m.testTag("multi-icon-now")) }) {},
                                EInkInlineAction("next4", "Play Next", icon = { c, m -> QueueNextGlyph(c, m.testTag("multi-icon-next")) }) {},
                                EInkInlineAction("last4", "Play Last", icon = { c, m -> QueueLastGlyph(c, m.testTag("multi-icon-last")) }) {},
                                EInkInlineAction("rm4", "Remove", icon = { c, m -> TrashGlyph(c, m.testTag("multi-icon-rm")) }) { removeClicks++ },
                            ),
                            onClick = {},
                            modifier = Modifier.fillMaxSize(),
                        ) {}
                    }
                }
            }
        }

        composeRule.onNodeWithTag("single-icon-now", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("single-icon-next", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("single-icon-last", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("multi-icon-now", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("multi-icon-rm", useUnmergedTree = true).assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Single Play Now").performClick()
        composeRule.waitForIdle()
        assertEquals(1, playNowClicks)
        assertEquals(0, removeClicks)

        composeRule.onNodeWithContentDescription("Remove").performClick()
        composeRule.waitForIdle()
        assertEquals(1, removeClicks)
        assertEquals(1, playNowClicks)
    }

    @Test
    fun `leadingStrip adds frameOverheadDp keeping 2x1 at 140pct, tap keeps open, long-press dismisses, disabled ends ignored`() {
        // 320dp with 41f right + 41f leading = 82f overhead keeps "Play Now" | "Remove" 2x1 at 140% scale
        assertEquals(
            InlineActionGridSpec(columns = 2, rows = 1),
            computeInlineActionGridSpec(
                actionCount = 2,
                availableWidthDp = 320f,
                fontScale = 1.4f,
                longestWordChars = 6,
                frameOverheadDp = 82f,
            ),
        )

        var moveUpClicks = 0
        var moveDownClicks = 0
        var moveTopLongClicks = 0
        var canMoveUp = false
        var canMoveDown = true

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                val state = rememberEInkInlineActionState()
                Box(modifier = Modifier.fillMaxWidth().height(77.dp)) {
                    EInkInlineActionRow(
                        itemKey = "ep-reorder",
                        state = state,
                        actions = listOf(
                            EInkInlineAction("now", "Play Now") {},
                            EInkInlineAction("rm", "Remove", tone = EInkButtonTone.DESTRUCTIVE) {},
                        ),
                        onClick = {},
                        leadingStripWidthDp = 40f,
                        leadingStrip = {
                            Column(modifier = Modifier.fillMaxSize()) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .eInkCombinedClickable(
                                            enabled = canMoveUp,
                                            contentDescription = "Move up",
                                            onClick = { moveUpClicks++ },
                                            onLongClick = {
                                                moveTopLongClicks++
                                                state.dismiss()
                                            },
                                        ),
                                )
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .eInkCombinedClickable(
                                            enabled = canMoveDown,
                                            contentDescription = "Move down",
                                            onClick = { moveDownClicks++ },
                                            onLongClick = {
                                                moveTopLongClicks++
                                                state.dismiss()
                                            },
                                        ),
                                )
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        BasicText("Reorderable Episode", modifier = Modifier.padding(12.dp))
                    }
                }
            }
        }

        // Open strip via long press
        composeRule.onNodeWithText("Reorderable Episode").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()
        composeRule.onNodeWithText("Remove").assertIsDisplayed()

        // Verify Play Now and Remove sit side-by-side (2x1 single row) at 140% scale on 320dp
        val playNowBounds = composeRule.onNodeWithText("Play Now").getUnclippedBoundsInRoot()
        val removeBounds = composeRule.onNodeWithText("Remove").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Play Now left of Remove in 2x1 layout, got playNow=$playNowBounds remove=$removeBounds",
            playNowBounds.right <= removeBounds.left + 16.dp,
        )

        // Disabled top end ("Move up") ignores tap and long-press while keeping strip open
        composeRule.onNodeWithContentDescription("Move up").performClick()
        composeRule.onNodeWithContentDescription("Move up").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(0, moveUpClicks)
        assertEquals(0, moveTopLongClicks)
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()

        // Enabled "Move down" tap invokes move callback and KEEPS strip open
        composeRule.onNodeWithContentDescription("Move down").performClick()
        composeRule.waitForIdle()
        assertEquals(1, moveDownClicks)
        composeRule.onNodeWithText("Play Now").assertIsDisplayed()

        // Enabled "Move down" long-press invokes callback and dismisses strip
        composeRule.onNodeWithContentDescription("Move down").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(1, moveTopLongClicks)
        composeRule.onNodeWithText("Play Now").assertDoesNotExist()
        composeRule.onNodeWithText("Reorderable Episode").assertIsDisplayed()
    }
}
