package com.epod.eink.ui.components

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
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
class EInkSwipeActionRowTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun `computeSwipeActionThresholds clamps across phone, tablet, and invalid widths`() {
        val phone = computeSwipeActionThresholds(
            widthPx = 480f,
            minPrimaryPx = 96f,
            maxPrimaryPx = 168f,
            minSecondaryPx = 222f,
            maxSecondaryPx = 330f,
            minStageGapPx = 84f,
        )
        assertEquals(120f, phone.primaryPx, 0.01f)
        assertEquals(249.6f, phone.secondaryPx, 0.01f)

        val tablet = computeSwipeActionThresholds(
            widthPx = 1000f,
            minPrimaryPx = 96f,
            maxPrimaryPx = 168f,
            minSecondaryPx = 222f,
            maxSecondaryPx = 330f,
            minStageGapPx = 84f,
        )
        assertEquals(168f, tablet.primaryPx, 0.01f)
        assertEquals(330f, tablet.secondaryPx, 0.01f)

        val invalid = computeSwipeActionThresholds(
            widthPx = Float.NaN,
            minPrimaryPx = 96f,
            maxPrimaryPx = 168f,
            minSecondaryPx = 222f,
            maxSecondaryPx = 330f,
            minStageGapPx = 84f,
        )
        assertEquals(96f, invalid.primaryPx, 0.01f)
        assertEquals(222f, invalid.secondaryPx, 0.01f)
    }

    @Test
    fun `resolveSwipeAction handles short, deep, disabled-side, and below-threshold offsets`() {
        val thresholds = SwipeActionThresholds(primaryPx = 100f, secondaryPx = 220f)
        val startPrimary = EInkInlineAction("next", "Play Next") {}
        val startSecondary = EInkInlineAction("last", "Play Last") {}
        val endDisabled = EInkInlineAction("rm", "Remove", enabled = false) {}
        val spec = EInkSwipeActionSpec(
            startPrimary = startPrimary,
            startSecondary = startSecondary,
            endPrimary = endDisabled,
        )

        // Zero / NaN -> NONE
        val zero = resolveSwipeAction(0f, thresholds, spec)
        assertEquals(SwipeActionStage.NONE, zero.stage)
        assertNull(zero.displayAction)
        assertNull(zero.commitAction)
        assertEquals(SwipeActionStage.NONE, resolveSwipeAction(Float.NaN, thresholds, spec).stage)

        // Below primary threshold -> shows preview displayAction, but commitAction is null
        val below = resolveSwipeAction(60f, thresholds, spec)
        assertEquals(SwipeActionSide.START, below.side)
        assertEquals(SwipeActionStage.NONE, below.stage)
        assertEquals("next", below.displayAction?.id)
        assertNull(below.commitAction)

        // Short stage -> commits primary
        val shortSwipe = resolveSwipeAction(150f, thresholds, spec)
        assertEquals(SwipeActionSide.START, shortSwipe.side)
        assertEquals(SwipeActionStage.PRIMARY, shortSwipe.stage)
        assertEquals("next", shortSwipe.commitAction?.id)

        // Deep stage -> commits secondary when 2 enabled start actions exist
        val deepSwipe = resolveSwipeAction(240f, thresholds, spec)
        assertEquals(SwipeActionSide.START, deepSwipe.side)
        assertEquals(SwipeActionStage.SECONDARY, deepSwipe.stage)
        assertEquals("last", deepSwipe.commitAction?.id)

        // Single enabled action on side stays at PRIMARY even past secondaryPx
        val singleSpec = EInkSwipeActionSpec(startPrimary = startPrimary, startSecondary = endDisabled)
        val singleDeep = resolveSwipeAction(260f, thresholds, singleSpec)
        assertEquals(SwipeActionStage.PRIMARY, singleDeep.stage)
        assertEquals("next", singleDeep.commitAction?.id)

        // Disabled end side resolves NONE with null actions
        val disabledEnd = resolveSwipeAction(-180f, thresholds, spec)
        assertEquals(SwipeActionSide.NONE, disabledEnd.side)
        assertEquals(SwipeActionStage.NONE, disabledEnd.stage)
        assertNull(disabledEnd.displayAction)
        assertNull(disabledEnd.commitAction)

        // Clamping blocks dragging into disabled side
        assertEquals(
            0f,
            clampSwipeOffsetX(rawOffsetX = -150f, hasStartActions = true, hasEndActions = false, maxDragPx = 300f),
            0.01f,
        )
        assertEquals(
            200f,
            clampSwipeOffsetX(rawOffsetX = 200f, hasStartActions = true, hasEndActions = false, maxDragPx = 300f),
            0.01f,
        )

        // Promotion when primary is disabled and secondary is enabled
        val promoted = resolveEnabledSideActions(endDisabled, startSecondary)
        assertEquals("last", promoted.first?.id)
        assertNull(promoted.second)

        // collectEnabledSwipeActions omits disabled and null entries
        assertEquals(
            listOf("next", "last"),
            collectEnabledSwipeActions(spec).map { it.id },
        )
    }

    @Test
    fun `short and deep right swipe commit distinct actions with haptics, and left swipe commits end action`() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val recordingHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }
        var nextCount = 0
        var lastCount = 0
        var removeCount = 0
        var clickCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                CompositionLocalProvider(LocalHapticFeedback provides recordingHaptic) {
                    EInkSwipeActionRow(
                        actions = EInkSwipeActionSpec(
                            startPrimary = EInkInlineAction("next", "Play Next", tone = EInkButtonTone.NEUTRAL) { nextCount++ },
                            startSecondary = EInkInlineAction("last", "Play Last", tone = EInkButtonTone.NEUTRAL) { lastCount++ },
                            endPrimary = EInkInlineAction("rm", "Remove", tone = EInkButtonTone.DESTRUCTIVE) { removeCount++ },
                        ),
                        onClick = { clickCount++ },
                        contentDescription = "Episode Row",
                        modifier = Modifier.fillMaxWidth().testTag("swipe-row"),
                    ) {
                        BasicText("Episode One", modifier = Modifier.fillMaxWidth().padding(16.dp))
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Short swipe right (~150px on 480px width: crosses 120px primary, below 249.6px secondary)
        composeRule.onNodeWithTag("swipe-row").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(175f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, nextCount)
        assertEquals(0, lastCount)
        assertEquals(0, removeCount)
        assertEquals(0, clickCount)
        assertTrue(haptics.contains(HapticFeedbackType.TextHandleMove))

        // Deep swipe right (~340px on 480px width: crosses 249.6px secondary)
        haptics.clear()
        composeRule.onNodeWithTag("swipe-row").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(175f, centerY))
            moveTo(Offset(360f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, nextCount)
        assertEquals(1, lastCount)
        assertEquals(0, removeCount)
        assertEquals(0, clickCount)
        assertEquals(2, haptics.count { it == HapticFeedbackType.TextHandleMove })

        // Left swipe (~180px left) commits endPrimary
        composeRule.onNodeWithTag("swipe-row").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(240f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, removeCount)
        assertEquals(0, clickCount)

        // Normal tap still invokes onClick
        composeRule.onNodeWithText("Episode One").performClick()
        composeRule.waitForIdle()
        assertEquals(1, clickCount)
    }

    @Test
    fun `below threshold cancels, disabled side is blocked, long press shows no band, and TalkBack lists enabled actions`() {
        var startCount = 0
        var disabledEndCount = 0
        var clickCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkSwipeActionRow(
                    actions = EInkSwipeActionSpec(
                        startPrimary = EInkInlineAction(
                            id = "fav",
                            label = "Favorite",
                            contentDescription = "Add to favorites",
                        ) { startCount++ },
                        endPrimary = EInkInlineAction(
                            id = "arch",
                            label = "Archive",
                            contentDescription = "Archive article",
                            enabled = false,
                        ) { disabledEndCount++ },
                    ),
                    onClick = { clickCount++ },
                    contentDescription = "Article Row",
                    modifier = Modifier.fillMaxWidth().testTag("swipe-row"),
                ) {
                    BasicText("Swipeable Story", modifier = Modifier.fillMaxWidth().padding(16.dp))
                }
            }
        }
        composeRule.waitForIdle()

        // Drag right below threshold (50px < 120px) -> cancels without committing
        composeRule.onNodeWithTag("swipe-row").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(70f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(0, startCount)
        assertEquals(0, clickCount)

        // Dragging toward disabled end side is blocked -> backdrop never appears and nothing commits
        composeRule.onNodeWithTag("swipe-row").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(100f, centerY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Archive").assertDoesNotExist()
        composeRule.onNodeWithTag("swipe-row").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(0, disabledEndCount)

        // Long press does NOT open any inline action band
        composeRule.onNodeWithText("Swipeable Story").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Favorite").assertDoesNotExist()
        composeRule.onNodeWithText("Archive").assertDoesNotExist()

        // TalkBack customActions lists ONLY enabled actions
        val rowNode = composeRule.onNodeWithContentDescription("Article Row")
        val customActions = rowNode.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Add to favorites"), customActions.map { it.label })
        composeRule.runOnUiThread {
            assertTrue(customActions.first { it.label == "Add to favorites" }.action())
        }
        composeRule.waitForIdle()
        assertEquals(1, startCount)
        assertEquals(0, disabledEndCount)
        rowNode.assertIsDisplayed()
    }

    @Test
    fun `EInkScrollableList animateItems removes items cleanly in E-Ink and Non-E-Ink modes`() {
        var items by mutableStateOf(listOf("One", "Two", "Three"))
        var nonEInkMode by mutableStateOf(true)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkScrollableList(
                        items = items,
                        animateItems = true,
                        key = { _, item -> item },
                        modifier = Modifier.fillMaxSize(),
                    ) { _, item ->
                        BasicText(item, modifier = Modifier.fillMaxWidth().padding(16.dp))
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Two").assertIsDisplayed()

        items = listOf("One", "Three")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Two").assertDoesNotExist()
        composeRule.onNodeWithText("Three").assertIsDisplayed()

        // Also remains safe when animations are disabled in E-Ink mode
        nonEInkMode = false
        composeRule.waitForIdle()
        items = listOf("Three")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("One").assertDoesNotExist()
        composeRule.onNodeWithText("Three").assertIsDisplayed()
    }

    @Test
    fun `disabled EInkSwipeActionRow omits TalkBack customActions and mid-drag capability change resets cleanly`() {
        var rowEnabled by mutableStateOf(false)
        var endEnabled by mutableStateOf(true)
        var removeCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkSwipeActionRow(
                    actions = EInkSwipeActionSpec(
                        endPrimary = EInkInlineAction(
                            id = "rm",
                            label = "Remove",
                            contentDescription = "Remove item",
                            enabled = endEnabled,
                        ) { removeCount++ },
                    ),
                    onClick = {},
                    enabled = rowEnabled,
                    contentDescription = "Managed Row",
                    modifier = Modifier.fillMaxWidth().testTag("managed-swipe-row"),
                ) {
                    BasicText("Managed Item", modifier = Modifier.fillMaxWidth().padding(16.dp))
                }
            }
        }
        composeRule.waitForIdle()

        // When enabled == false, TalkBack customActions must NOT be exposed
        val disabledConfig = composeRule.onNodeWithContentDescription("Managed Row").fetchSemanticsNode().config
        assertFalse(SemanticsActions.CustomActions in disabledConfig)

        // Enable row and start dragging left so backdrop appears
        rowEnabled = true
        composeRule.waitForIdle()
        assertTrue(
            SemanticsActions.CustomActions in composeRule
                .onNodeWithContentDescription("Managed Row")
                .fetchSemanticsNode()
                .config,
        )

        composeRule.onNodeWithTag("managed-swipe-row").performTouchInput {
            down(Offset(420f, centerY))
            moveTo(Offset(260f, centerY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove").assertIsDisplayed()

        // Disable actions mid-drag: row must reset offset cleanly without freezing or committing
        endEnabled = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("managed-swipe-row").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(0, removeCount)
        composeRule.onNodeWithText("Remove").assertDoesNotExist()
    }

    @Test
    fun `onLongClick arbitrates strictly against mid-swipe pause and post-long-press drag`() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val recordingHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }
        var longClickCount = 0
        var clickCount = 0
        var nextCount = 0
        var removeCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                CompositionLocalProvider(LocalHapticFeedback provides recordingHaptic) {
                    EInkSwipeActionRow(
                        actions = EInkSwipeActionSpec(
                            startPrimary = EInkInlineAction("next", "Play Next") { nextCount++ },
                            endPrimary = EInkInlineAction("rm", "Remove", tone = EInkButtonTone.DESTRUCTIVE) { removeCount++ },
                        ),
                        onClick = { clickCount++ },
                        onLongClick = { longClickCount++ },
                        onLongClickLabel = "Play now",
                        contentDescription = "Swipeable Episode",
                        modifier = Modifier.fillMaxWidth().testTag("arb-swipe-row"),
                    ) {
                        BasicText("Arbitrated Episode", modifier = Modifier.fillMaxWidth().padding(16.dp))
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Stationary long-press fires onLongClick with haptic and exposes TalkBack OnLongClick without firing onClick
        val node = composeRule.onNodeWithContentDescription("Swipeable Episode")
        val onLongClickAction = node.fetchSemanticsNode().config[SemanticsActions.OnLongClick]
        assertEquals("Play now", onLongClickAction.label)

        composeRule.onNodeWithTag("arb-swipe-row").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(1, longClickCount)
        assertEquals(0, clickCount)
        assertEquals(0, nextCount)
        assertEquals(0, removeCount)
        assertTrue(haptics.contains(HapticFeedbackType.LongPress))

        // 2. Mid-swipe pause: crossing touchSlop cancels long-press even if finger holds past longPressTimeout
        haptics.clear()
        composeRule.onNodeWithTag("arb-swipe-row").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(180f, centerY))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 300L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals("Mid-swipe pause must NOT fire onLongClick", 1, longClickCount)
        assertEquals("Swipe should commit cleanly after pause", 1, nextCount)
        assertEquals(0, clickCount)

        // 3. Post-onLongClick drag: firing long-press aborts swipe tracking for the rest of the gesture
        composeRule.onNodeWithTag("arb-swipe-row").performTouchInput {
            down(Offset(20f, centerY))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100L)
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(2, longClickCount)
        assertEquals("Drag after long-press must NOT commit swipe", 1, nextCount)
        assertEquals(0, removeCount)
        assertEquals(0, clickCount)

        // 4. Subsequent normal tap AND semantic OnClick (TalkBack/keyboard) still fire onClick cleanly
        composeRule.onNodeWithContentDescription("Swipeable Episode")
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals("Semantic OnClick after long-press must fire onClick", 1, clickCount)
        assertEquals(2, longClickCount)

        // 5. Swipe followed immediately by semantic OnClick (no pointer-down) must also fire onClick
        composeRule.onNodeWithTag("arb-swipe-row").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(180f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(2, nextCount)
        assertEquals(1, clickCount)

        composeRule.onNodeWithContentDescription("Swipeable Episode")
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertEquals("Semantic OnClick after swipe must fire onClick", 2, clickCount)

        composeRule.onNodeWithText("Arbitrated Episode").performClick()
        composeRule.waitForIdle()
        assertEquals(3, clickCount)
        assertEquals(2, longClickCount)
    }

    @Test
    fun `EInkScrollableList itemModifier and suppressItemAnimationForKey customize dragged item safely`() {
        var draggedKey by mutableStateOf<Any?>("Two")
        var items by mutableStateOf(listOf("One", "Two", "Three"))

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkScrollableList(
                        items = items,
                        animateItems = true,
                        key = { _, item -> item },
                        itemModifier = { _, item ->
                            if (item == draggedKey) Modifier.testTag("dragged-item") else Modifier
                        },
                        suppressItemAnimationForKey = { it == draggedKey },
                        modifier = Modifier.fillMaxSize(),
                    ) { _, item ->
                        BasicText(item, modifier = Modifier.fillMaxWidth().padding(16.dp))
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dragged-item").assertIsDisplayed()

        items = listOf("Two", "One", "Three")
        draggedKey = null
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("dragged-item").assertDoesNotExist()
        composeRule.onNodeWithText("Two").assertIsDisplayed()
    }
}
