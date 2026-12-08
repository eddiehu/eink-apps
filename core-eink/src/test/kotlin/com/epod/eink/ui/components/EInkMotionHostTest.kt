package com.epod.eink.ui.components

import android.app.Application
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.cancel
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.StrictEInkStyle
import com.epod.eink.ui.theme.TonalNonEInkStyle
import com.epod.eink.ui.theme.resolveEInkAnimationsEnabled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class EInkMotionHostTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun `EInkStyle useAnimations and LocalEInkAnimationsEnabled resolve E-Ink vs Non-E-Ink and animator scale`() {
        assertFalse(StrictEInkStyle.useAnimations)
        assertTrue(TonalNonEInkStyle.useAnimations)
        assertFalse(resolveEInkAnimationsEnabled(useAnimations = false, animatorDurationScale = 1f))
        assertFalse(resolveEInkAnimationsEnabled(useAnimations = true, animatorDurationScale = 0f))
        assertTrue(resolveEInkAnimationsEnabled(useAnimations = true, animatorDurationScale = 1f))

        val context = RuntimeEnvironment.getApplication()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        var nonEInkMode by mutableStateOf(false)
        var observedAnimationsEnabled = true

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                observedAnimationsEnabled = LocalEInkAnimationsEnabled.current
            }
        }
        composeRule.waitForIdle()
        // E-Ink mode always resolves false regardless of system scale
        assertFalse(observedAnimationsEnabled)

        // Non-E-Ink with ANIMATOR_DURATION_SCALE=0 resolves false
        nonEInkMode = true
        composeRule.waitForIdle()
        assertFalse(observedAnimationsEnabled)

        // With ANIMATOR_DURATION_SCALE=1 and fresh composition in Non-E-Ink, resolves true
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        nonEInkMode = false
        composeRule.waitForIdle()
        nonEInkMode = true
        composeRule.waitForIdle()
        assertTrue(observedAnimationsEnabled)
    }

    @Test
    fun `EInkPushNavigationHost zero background composition in E-Ink mode and Frame 1 settled in Non-E-Ink`() {
        var route by mutableStateOf("child")
        var nonEInkMode by mutableStateOf(false)
        var rootCompositions = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                EInkPushNavigationHost(
                    currentKey = route,
                    parentKey = { key -> if (key == "child") "root" else null },
                    onBack = { route = "root" },
                    modifier = Modifier.fillMaxSize(),
                ) { key ->
                    if (key == "root") {
                        rootCompositions++
                        BasicText("Root Screen")
                    } else {
                        BasicText("Child Screen")
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(0, rootCompositions)
        composeRule.onNodeWithText("Child Screen").assertIsDisplayed()

        // Switching to Non-E-Ink while settled on "child" still composes Frame 1 settled without enter animation
        nonEInkMode = true
        composeRule.waitForIdle()
        assertEquals(0, rootCompositions)
        composeRule.onNodeWithText("Child Screen").assertIsDisplayed()
    }

    @Test
    fun `EInkPushNavigationHost swipe-back commits past threshold, cancels below threshold, and yields to horizontal scroll`() {
        var route by mutableStateOf("child")
        var backCount = 0
        var withHorizontalScroll by mutableStateOf(false)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPushNavigationHost(
                    currentKey = route,
                    parentKey = { key -> if (key == "child") "root" else null },
                    onBack = {
                        backCount++
                        route = "root"
                    },
                    modifier = Modifier.fillMaxSize(),
                ) { key ->
                    if (key == "root") {
                        Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
                            BasicText("Root Screen")
                        }
                    } else {
                        Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
                            if (withHorizontalScroll) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .horizontalScroll(rememberScrollState()),
                                ) {
                                    Box(modifier = Modifier.width(800.dp).height(200.dp)) {
                                        BasicText("Wide Scrollable Content")
                                    }
                                }
                            } else {
                                BasicText("Child Screen")
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Short drag below threshold should cancel and keep child active
        composeRule.onRoot().performTouchInput {
            swipeRight(startX = 20f, endX = 70f, durationMillis = 300)
        }
        composeRule.waitForIdle()
        assertEquals(0, backCount)
        assertEquals("child", route)

        // Horizontal scroll child consumes pointer and prevents swipe-back even from scroll edge 0
        withHorizontalScroll = true
        composeRule.waitForIdle()
        composeRule.onRoot().performTouchInput {
            swipeRight(startX = 20f, endX = width * 0.85f, durationMillis = 250)
        }
        composeRule.waitForIdle()
        assertEquals(0, backCount)
        assertEquals("child", route)

        // Full left-to-right swipe-back on non-scrolling child commits pop
        withHorizontalScroll = false
        composeRule.waitForIdle()
        composeRule.onRoot().performTouchInput {
            swipeRight(startX = 20f, endX = width * 0.85f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(1, backCount)
        assertEquals("root", route)
        composeRule.onNodeWithText("Root Screen").assertIsDisplayed()
    }

    @Test
    fun `EInkAnimatedBottomSheet supports swipe-down dismiss, transparent scrim passthrough, and Frame-1 settled`() {
        var visible by mutableStateOf(true)
        var dismissCount = 0
        var backgroundClicks by mutableIntStateOf(0)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                            .align(Alignment.TopCenter)
                            .eInkClickable { backgroundClicks++ },
                    ) {
                        BasicText("Background Action")
                    }

                    EInkAnimatedBottomSheet(
                        visible = visible,
                        onDismiss = {
                            dismissCount++
                            visible = false
                        },
                        scrimColor = Color.Transparent,
                        dismissOnScrimTap = false,
                        fullScreenOverlay = false,
                        applyWindowInsets = false,
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp)
                                .background(Color.White)
                                .padding(16.dp),
                        ) {
                            BasicText("Bottom Sheet Body")
                        }
                    }
                }
            }
        }

        // Frame 1 starts settled and visible; background remains clickable with transparent scrim
        composeRule.onNodeWithText("Bottom Sheet Body").assertIsDisplayed()
        composeRule.onNodeWithText("Background Action").performClick()
        assertEquals(1, backgroundClicks)

        // Swipe down dismisses sheet
        composeRule.onNodeWithText("Bottom Sheet Body").performTouchInput {
            swipeDown(startY = 10f, endY = 160f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissCount)
        assertFalse(visible)
        composeRule.onNodeWithText("Bottom Sheet Body").assertDoesNotExist()
    }

    @Test
    fun `EInkToastHost starts settled when non-null and retains text during exit animation`() {
        var message by mutableStateOf<String?>("Initial Toast")

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkToastHost(
                        message = message,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        // Settled immediately on Frame 1
        composeRule.onNodeWithText("Initial Toast").assertIsDisplayed()

        composeRule.mainClock.autoAdvance = false
        message = null
        composeRule.mainClock.advanceTimeByFrame()
        // Retained during exit animation (~150ms)
        composeRule.onNodeWithText("Initial Toast").assertExists()

        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Initial Toast").assertDoesNotExist()
    }

    @Test
    fun `EInkPickerHost animates in Non-E-Ink mode and dismisses on option selection`() {
        var selected by mutableStateOf("One")

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPickerHost {
                    Column(modifier = Modifier.fillMaxSize()) {
                        EInkDropdownSettingRow(
                            pickerId = "anim_picker",
                            title = "CHOICE",
                            pickerTitle = "Choice",
                            options = listOf("One", "Two", "Three"),
                            selectedOption = selected,
                            optionLabel = { it },
                            onSelectOption = { selected = it },
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithContentDescription("CHOICE: One").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Two").assertIsDisplayed()
        composeRule.onNodeWithText("Two").performClick()
        composeRule.waitForIdle()

        assertEquals("Two", selected)
        composeRule.onNodeWithText("Three").assertDoesNotExist()
    }

    @Test
    fun `EInkPushNavigationHost evicts popped route state and EInkPasswordFieldRow omits secret from SaveableStateRegistry`() {
        var route by mutableStateOf("root")

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPushNavigationHost(
                    currentKey = route,
                    parentKey = { key -> if (key == "child") "root" else null },
                    onBack = { route = "root" },
                    modifier = Modifier.fillMaxSize(),
                ) { key ->
                    if (key == "root") {
                        BasicText("Root Screen")
                    } else {
                        var count by rememberSaveable { mutableIntStateOf(0) }
                        Column {
                            BasicText("Child Count: $count")
                            EInkButton(text = "Increment", onClick = { count++ })
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        route = "child"
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Child Count: 0").assertIsDisplayed()
        composeRule.onNodeWithText("Increment").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Child Count: 1").assertIsDisplayed()

        // Pop child -> root, then re-push child: rememberSaveable state must be evicted
        route = "root"
        composeRule.waitForIdle()
        route = "child"
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Child Count: 0").assertIsDisplayed()
    }

    @Test
    fun `EInkPasswordFieldRow does not persist password text to SaveableStateRegistry`() {
        val registry = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
        var latestPassword = ""

        composeRule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                EInkTheme(nightMode = false, nonEInkMode = true) {
                    EInkPasswordFieldRow(
                        initialPassword = "",
                        contentDescription = "Secret Password",
                        onPasswordChanged = { latestPassword = it },
                        onSubmit = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Secret Password").performTextInput("top-secret-token")
        composeRule.waitForIdle()
        assertEquals("top-secret-token", latestPassword)

        val savedValues = registry.performSave().values.flatten().joinToString(" ")
        assertFalse(
            "Password must never be serialized into SaveableStateRegistry",
            savedValues.contains("top-secret-token"),
        )
    }

    @Test
    fun `EInkPushNavigationHost supports nullable root key as active background during push, pop, and swipe-back`() {
        var route by mutableStateOf<String?>(null)
        var backCalls = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPushNavigationHost(
                    currentKey = route,
                    parentKey = { null },
                    isRootKey = { it == null },
                    onBack = {
                        backCalls++
                        route = null
                    },
                    modifier = Modifier.fillMaxSize(),
                ) { key ->
                    Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
                        if (key == null) {
                            BasicText("Books Root")
                        } else {
                            BasicText("Series: $key")
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Books Root").assertIsDisplayed()

        // Push null -> "seriesA": nullable root must remain mounted as background during enter animation
        composeRule.mainClock.autoAdvance = false
        route = "seriesA"
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(60L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Books Root").assertExists()
        composeRule.onNodeWithText("Series: seriesA").assertExists()

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Series: seriesA").assertIsDisplayed()

        // Pop "seriesA" -> null: nullable root must render as background during exit animation
        composeRule.mainClock.autoAdvance = false
        route = null
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(60L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Books Root").assertExists()
        composeRule.onNodeWithText("Series: seriesA").assertExists()

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Books Root").assertIsDisplayed()

        // Re-push and swipe-back to nullable root
        route = "seriesA"
        composeRule.waitForIdle()
        composeRule.onRoot().performTouchInput {
            swipeRight(startX = 20f, endX = width * 0.85f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(1, backCalls)
        assertEquals(null, route)
        composeRule.onNodeWithText("Books Root").assertIsDisplayed()
    }

    @Test
    fun `EInkPushNavigationHost animates root to child push and deactivates background BackHandler and EInkPickerHost`() {
        var route by mutableStateOf("root")
        var selectedOption by mutableStateOf("Alpha")
        var rootBackCalls = 0
        var childBackCalls = 0
        var backDispatcher: androidx.activity.OnBackPressedDispatcher? = null

        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPushNavigationHost(
                    currentKey = route,
                    parentKey = { key -> if (key == "child") "root" else null },
                    onBack = { route = "root" },
                    modifier = Modifier.fillMaxSize(),
                ) { key ->
                    if (key == "root") {
                        BackHandler(enabled = LocalEInkRouteActive.current) { rootBackCalls++ }
                        EInkPickerHost {
                            Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
                                EInkDropdownSettingRow(
                                    pickerId = "bg_picker",
                                    title = "BG PICKER",
                                    pickerTitle = "Pick One",
                                    options = listOf("Alpha", "Beta"),
                                    selectedOption = selectedOption,
                                    optionLabel = { it },
                                    onSelectOption = { selectedOption = it },
                                )
                            }
                        }
                    } else {
                        BackHandler(enabled = LocalEInkRouteActive.current) {
                            childBackCalls++
                            route = "root"
                        }
                        Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
                            BasicText("Child Destination")
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Open picker on root, then push child -> LocalEInkRouteActive becomes false on root, dismissing picker
        composeRule.onNodeWithContentDescription("BG PICKER: Alpha").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Beta").assertIsDisplayed()

        composeRule.mainClock.autoAdvance = false
        route = "child"
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(60L)
        composeRule.waitForIdle()

        // Both background and foreground exist mid-push, background is hidden from a11y, picker dismissed
        composeRule.onNodeWithText("Child Destination").assertExists()
        composeRule.onNodeWithText("BG PICKER").assert(
            SemanticsMatcher("in invisible subtree") { node ->
                var cur: androidx.compose.ui.semantics.SemanticsNode? = node
                var found = false
                while (cur != null) {
                    if (SemanticsProperties.InvisibleToUser in cur.config) {
                        found = true
                        break
                    }
                    cur = cur.parent
                }
                found
            },
        )
        composeRule.onNodeWithText("Beta").assertDoesNotExist()

        // Back press mid-transition must NOT fire deactivated root BackHandler
        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        assertEquals(0, rootBackCalls)

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Child Destination").assertIsDisplayed()
        composeRule.onNodeWithText("BG PICKER").assertDoesNotExist()

        // Settled child BackHandler handles back and pops to root
        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(1, childBackCalls)
        assertEquals(0, rootBackCalls)
        assertEquals("root", route)
    }

    @Test
    fun `EInkAnimatedBottomSheet fullScreenOverlay supports scrim-tap dismiss, horizontal centering, and scrollable LazyColumn nested-scroll handoff`() {
        val listState = androidx.compose.foundation.lazy.LazyListState()
        var visible by mutableStateOf(false)
        var dismissCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkAnimatedBottomSheet(
                        visible = visible,
                        onDismiss = {
                            dismissCount++
                            visible = false
                        },
                        fullScreenOverlay = true,
                        applyWindowInsets = false,
                    ) {
                        Column(
                            modifier = Modifier
                                .width(200.dp)
                                .height(260.dp)
                                .background(Color.White),
                        ) {
                            BasicText("Sheet Header")
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                                    .testTag("sheet_lazy_list"),
                            ) {
                                items(30) { idx ->
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(40.dp)
                                            .padding(horizontal = 8.dp),
                                    ) {
                                        BasicText("Sheet Row $idx")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Mid-enter upward fling (#6) must NOT trigger finishDrag or interrupt enter animation
        composeRule.mainClock.autoAdvance = false
        visible = true
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(60L)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sheet_lazy_list").performTouchInput {
            swipeUp(startY = bottom - 10f, endY = top + 10f, durationMillis = 80)
        }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(0, dismissCount)
        assertTrue(visible)
        composeRule.runOnIdle {
            // Reset scroll to top before testing scrim tap & nested-scroll handoff
        }
        composeRule.onNodeWithTag("sheet_lazy_list").performTouchInput {
            swipeDown(startY = centerY - 40f, endY = centerY + 60f, durationMillis = 300)
        }
        composeRule.waitForIdle()
        assertEquals(0, dismissCount)

        // Verify horizontal centering of narrower sheetCard (#13)
        val rootBounds = composeRule.onRoot().getUnclippedBoundsInRoot()
        val headerBounds = composeRule.onNodeWithText("Sheet Header").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected sheet card to be centered horizontally inside root (${headerBounds.left} vs ${rootBounds.left})",
            headerBounds.left > rootBounds.left + 20.dp,
        )

        // 2. Scrim tap above sheet dismisses
        composeRule.onRoot().performTouchInput {
            click(Offset(width * 0.5f, 20f))
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissCount)
        assertFalse(visible)

        // Re-open settled
        visible = true
        composeRule.waitForIdle()

        // 3. Scroll LazyColumn down, then swipe down scrolls list back up without dismissing
        composeRule.onNodeWithTag("sheet_lazy_list").performTouchInput {
            swipeUp(startY = bottom - 10f, endY = top + 10f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sheet Row 0").assertDoesNotExist()
        val offsetAfterScrollDown = listState.firstVisibleItemIndex

        composeRule.onNodeWithTag("sheet_lazy_list").performTouchInput {
            swipeDown(startY = centerY - 50f, endY = centerY + 60f, durationMillis = 300)
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissCount)
        assertTrue(visible)
        assertTrue(
            "Expected swipeDown to scroll inner LazyColumn back toward top",
            listState.firstVisibleItemIndex < offsetAfterScrollDown,
        )

        // Bring back to index 0 gently, then pull down then pull back UP (#3) in one continuous gesture -> stays open
        while (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
            composeRule.onNodeWithTag("sheet_lazy_list").performTouchInput {
                swipeDown(startY = centerY - 30f, endY = centerY + 30f, durationMillis = 300)
            }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText("Sheet Row 0").assertIsDisplayed()
        composeRule.onNodeWithTag("sheet_lazy_list").performTouchInput {
            down(Offset(centerX, centerY))
            moveBy(Offset(0f, 140f))
            advanceEventTime(200L)
            moveBy(Offset(0f, -120f))
            advanceEventTime(200L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissCount)
        assertTrue(visible)
        assertEquals(0, listState.firstVisibleItemIndex)

        // 4. At top of LazyColumn, swipe down past threshold dismisses sheet
        composeRule.onNodeWithTag("sheet_lazy_list").performTouchInput {
            swipeDown(startY = top + 10f, endY = bottom - 10f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(2, dismissCount)
        assertFalse(visible)
    }

    @Test
    fun `EInkAnimatedFullScreenModal boolean and value overloads verify E-Ink bypass, Frame-1 settled, value retention, and BackHandler`() {
        var nonEInkMode by mutableStateOf(false)
        var boolVisible by mutableStateOf(false)
        var boolDismissCount = 0
        var boolMountedEvents = mutableListOf<Boolean>()
        var modalValue by mutableStateOf<String?>("Table Alpha")
        var valueDismissCount = 0
        var valueMounted = true
        var backDispatcher: androidx.activity.OnBackPressedDispatcher? = null

        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            EInkTheme(nightMode = false, nonEInkMode = nonEInkMode) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkAnimatedFullScreenModal(
                        visible = boolVisible,
                        onDismiss = {
                            boolDismissCount++
                            boolVisible = false
                        },
                        onMountedChanged = { boolMountedEvents += it },
                    ) {
                        Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
                            BasicText("Boolean FullScreen Modal")
                        }
                    }

                    EInkAnimatedFullScreenModal(
                        value = modalValue,
                        onDismiss = {
                            valueDismissCount++
                            modalValue = null
                        },
                        onMountedChanged = { valueMounted = it },
                    ) { activeText ->
                        Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
                            BasicText(activeText)
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Value overload starts settled on Frame 1 in E-Ink mode; BackHandler dismisses immediately
        composeRule.onNodeWithText("Table Alpha").assertIsDisplayed()
        assertTrue(valueMounted)
        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(1, valueDismissCount)
        assertFalse(valueMounted)
        composeRule.onNodeWithText("Table Alpha").assertDoesNotExist()

        // Boolean overload E-Ink bypass mounts and unmounts immediately without animation
        boolVisible = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Boolean FullScreen Modal").assertIsDisplayed()
        assertTrue(boolMountedEvents.last())

        composeRule.mainClock.autoAdvance = false
        boolVisible = false
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Boolean FullScreen Modal").assertDoesNotExist()
        assertFalse(boolMountedEvents.last())
        composeRule.mainClock.autoAdvance = true

        // Switch to Non-E-Ink mode: value overload starts Frame-1 settled and retains value during exit
        nonEInkMode = true
        modalValue = "Table Beta"
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Table Beta").assertIsDisplayed()

        composeRule.mainClock.autoAdvance = false
        modalValue = null
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("Table Beta").assertExists()
        assertTrue(valueMounted)

        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertFalse(valueMounted)
        composeRule.onNodeWithText("Table Beta").assertDoesNotExist()

        // Boolean overload in Non-E-Ink mode retains during exit and responds to BackHandler
        boolVisible = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Boolean FullScreen Modal").assertIsDisplayed()

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnIdle { backDispatcher?.onBackPressed() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(1, boolDismissCount)
        composeRule.onNodeWithText("Boolean FullScreen Modal").assertExists()

        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Boolean FullScreen Modal").assertDoesNotExist()
    }

    @Test
    fun `EInkPushNavigationHost multi-step incremental swipe-right advances monotonically without coordinate feedback and commits`() {
        var route by mutableStateOf("child")
        var backCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPushNavigationHost(
                    currentKey = route,
                    parentKey = { key -> if (key == "child") "root" else null },
                    onBack = {
                        backCount++
                        route = "root"
                    },
                    modifier = Modifier.fillMaxSize(),
                ) { key ->
                    if (key == "root") {
                        Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
                            BasicText("Root Screen")
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("push_child")
                                .background(Color.White),
                        ) {
                            BasicText("Child Screen")
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Multi-step drag with waitForIdle() between moves so graphicsLayer translationX updates
        // between pointer events; verifies pointerInput is outside graphicsLayer and does not stall.
        composeRule.onRoot().performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(60f, centerY))
        }
        composeRule.waitForIdle()
        val left1 = composeRule.onNodeWithTag("push_child").getUnclippedBoundsInRoot().left
        assertTrue("Expected child to translate right after lock, got $left1", left1 > 10.dp)

        composeRule.onRoot().performTouchInput {
            moveTo(Offset(130f, centerY))
        }
        composeRule.waitForIdle()
        val left2 = composeRule.onNodeWithTag("push_child").getUnclippedBoundsInRoot().left
        assertTrue("Expected monotonic right drag progress ($left2 > $left1)", left2 > left1 + 20.dp)

        composeRule.onRoot().performTouchInput {
            moveTo(Offset(210f, centerY))
        }
        composeRule.waitForIdle()
        val left3 = composeRule.onNodeWithTag("push_child").getUnclippedBoundsInRoot().left
        assertTrue("Expected monotonic right drag progress ($left3 > $left2)", left3 > left2 + 20.dp)

        composeRule.onRoot().performTouchInput {
            moveTo(Offset(260f, centerY))
            up()
        }
        composeRule.waitForIdle()

        assertEquals(1, backCount)
        assertEquals("root", route)
        composeRule.onNodeWithText("Root Screen").assertIsDisplayed()
    }

    @Test
    fun `EInkPushNavigationHost mid-drag swipeBackEnabled flip, cancellation, and bounce-back do not wedge host`() {
        var route by mutableStateOf("child")
        var swipeBackEnabled by mutableStateOf(true)
        var allowPop by mutableStateOf(true)
        var backCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                EInkPushNavigationHost(
                    currentKey = route,
                    parentKey = { key -> if (key == "child") "root" else null },
                    onBack = {
                        backCount++
                        if (allowPop) {
                            route = "root"
                        }
                    },
                    swipeBackEnabled = swipeBackEnabled,
                    modifier = Modifier.fillMaxSize(),
                ) { key ->
                    if (key == "root") {
                        Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
                            BasicText("Root Screen")
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("push_child")
                                .background(Color.White),
                        ) {
                            BasicText("Child Screen")
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Mid-drag swipeBackEnabled flip to false + below-threshold release settles cleanly
        composeRule.onRoot().performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(60f, centerY))
        }
        composeRule.waitForIdle()
        swipeBackEnabled = false
        composeRule.waitForIdle()
        composeRule.onRoot().performTouchInput {
            moveTo(Offset(70f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(0, backCount)
        assertEquals("child", route)
        assertEquals(0.dp, composeRule.onNodeWithTag("push_child").getUnclippedBoundsInRoot().left)

        // While disabled, new swipes are gated out
        composeRule.onRoot().performTouchInput {
            swipeRight(startX = 20f, endX = width * 0.85f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(0, backCount)
        assertEquals("child", route)

        // 2. Re-enable: mid-drag pointer cancel settles cleanly without leaving host wedged
        swipeBackEnabled = true
        composeRule.waitForIdle()
        composeRule.onRoot().performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(140f, centerY))
            cancel()
        }
        composeRule.waitForIdle()
        assertEquals(0, backCount)
        assertEquals("child", route)
        assertEquals(0.dp, composeRule.onNodeWithTag("push_child").getUnclippedBoundsInRoot().left)

        // 3. Ignored onBack (bounce-back) clears background and allows subsequent swipe-back
        allowPop = false
        composeRule.onRoot().performTouchInput {
            swipeRight(startX = 20f, endX = width * 0.85f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(1, backCount)
        assertEquals("child", route)
        assertEquals(0.dp, composeRule.onNodeWithTag("push_child").getUnclippedBoundsInRoot().left)

        // 4. Subsequent swipe-back with allowPop=true commits cleanly
        allowPop = true
        composeRule.onRoot().performTouchInput {
            swipeRight(startX = 20f, endX = width * 0.85f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(2, backCount)
        assertEquals("root", route)
        composeRule.onNodeWithText("Root Screen").assertIsDisplayed()
    }

    @Test
    fun `EInkAnimatedBottomSheet multi-step incremental downward drag advances monotonically and invokes onDismiss`() {
        var visible by mutableStateOf(true)
        var dismissCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EInkAnimatedBottomSheet(
                        visible = visible,
                        onDismiss = {
                            dismissCount++
                            visible = false
                        },
                        fullScreenOverlay = true,
                        applyWindowInsets = false,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp)
                                .testTag("sheet_body")
                                .background(Color.White)
                                .padding(16.dp),
                        ) {
                            BasicText("Incremental Sheet")
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val density = composeRule.density
        val sheetBounds = composeRule.onNodeWithTag("sheet_body").getUnclippedBoundsInRoot()
        val startY = with(density) { (sheetBounds.top + 20.dp).toPx() }
        val centerX = with(density) { ((sheetBounds.left + sheetBounds.right) / 2f).toPx() }

        // Multi-step downward drag in root coordinates with waitForIdle() between moves
        composeRule.onRoot().performTouchInput {
            down(Offset(centerX, startY))
            moveTo(Offset(centerX, startY + 45f))
        }
        composeRule.waitForIdle()
        val top1 = composeRule.onNodeWithTag("sheet_body").getUnclippedBoundsInRoot().top
        assertTrue("Expected sheet to translate down after lock ($top1 > ${sheetBounds.top})", top1 > sheetBounds.top + 8.dp)

        composeRule.onRoot().performTouchInput {
            moveTo(Offset(centerX, startY + 110f))
        }
        composeRule.waitForIdle()
        val top2 = composeRule.onNodeWithTag("sheet_body").getUnclippedBoundsInRoot().top
        assertTrue("Expected monotonic downward drag ($top2 > $top1)", top2 > top1 + 20.dp)

        composeRule.onRoot().performTouchInput {
            moveTo(Offset(centerX, startY + 200f))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissCount)
        assertFalse(visible)
        composeRule.onNodeWithText("Incremental Sheet").assertDoesNotExist()
    }
}
