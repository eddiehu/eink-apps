package com.epod.eink.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkScrollableTest {

    @Test
    fun `eInkPollIntervalMs selects E-Ink vs non-E-Ink interval and clamps floor`() {
        assertEquals(5_000L, eInkPollIntervalMs(nonEInkMode = false, eInkIntervalMs = 5_000L))
        assertEquals(1_000L, eInkPollIntervalMs(nonEInkMode = true, eInkIntervalMs = 5_000L))
        assertEquals(2_500L, eInkPollIntervalMs(nonEInkMode = true, eInkIntervalMs = 5_000L, nonEInkIntervalMs = 2_500L))
        assertEquals(100L, eInkPollIntervalMs(nonEInkMode = true, eInkIntervalMs = 5_000L, nonEInkIntervalMs = 10L))
        assertEquals(100L, eInkPollIntervalMs(nonEInkMode = false, eInkIntervalMs = 20L))
    }

    @Test
    fun `accumulatePullOverscroll accumulates user downward drag and decays on reverse`() {
        var overscroll = 0f
        overscroll = accumulatePullOverscroll(overscroll, availableY = 40f, isUserInput = true)
        assertEquals(40f, overscroll, 0.001f)

        // Non-user input (fling/animation) is ignored
        overscroll = accumulatePullOverscroll(overscroll, availableY = 100f, isUserInput = false)
        assertEquals(40f, overscroll, 0.001f)

        // Reverse drag decays toward zero and clamps at zero
        overscroll = accumulatePullOverscroll(overscroll, availableY = -15f, isUserInput = true)
        assertEquals(25f, overscroll, 0.001f)

        overscroll = accumulatePullOverscroll(overscroll, availableY = -50f, isUserInput = true)
        assertEquals(0f, overscroll, 0.001f)
    }

    @Test
    fun `shouldTriggerPullToRefresh requires positive threshold and reached overscroll`() {
        assertFalse(shouldTriggerPullToRefresh(overscrollPx = 55f, thresholdPx = 56f))
        assertTrue(shouldTriggerPullToRefresh(overscrollPx = 56f, thresholdPx = 56f))
        assertTrue(shouldTriggerPullToRefresh(overscrollPx = 90f, thresholdPx = 56f))
        assertFalse(shouldTriggerPullToRefresh(overscrollPx = 100f, thresholdPx = 0f))
    }

    @Test
    fun `computePullProgressFraction clamps ratio to 0f_1f and handles non-finite or zero thresholds`() {
        assertEquals(0f, computePullProgressFraction(overscrollPx = 0f, thresholdPx = 56f), 0.001f)
        assertEquals(0.5f, computePullProgressFraction(overscrollPx = 28f, thresholdPx = 56f), 0.001f)
        assertEquals(1f, computePullProgressFraction(overscrollPx = 56f, thresholdPx = 56f), 0.001f)
        assertEquals(1f, computePullProgressFraction(overscrollPx = 120f, thresholdPx = 56f), 0.001f)
        assertEquals(0f, computePullProgressFraction(overscrollPx = -10f, thresholdPx = 56f), 0.001f)
        assertEquals(0f, computePullProgressFraction(overscrollPx = 40f, thresholdPx = 0f), 0.001f)
        assertEquals(0f, computePullProgressFraction(overscrollPx = Float.NaN, thresholdPx = 56f), 0.001f)
        assertEquals(0f, computePullProgressFraction(overscrollPx = 40f, thresholdPx = Float.POSITIVE_INFINITY), 0.001f)
    }

    @Test
    fun `shouldTriggerNearEnd handles empty, threshold boundaries, and negative threshold`() {
        assertFalse(shouldTriggerNearEnd(lastVisibleItemIndex = null, itemCount = 10, nearEndThreshold = 3))
        assertFalse(shouldTriggerNearEnd(lastVisibleItemIndex = 0, itemCount = 0, nearEndThreshold = 3))

        assertFalse(shouldTriggerNearEnd(lastVisibleItemIndex = 5, itemCount = 10, nearEndThreshold = 3))
        assertTrue(shouldTriggerNearEnd(lastVisibleItemIndex = 6, itemCount = 10, nearEndThreshold = 3))
        assertTrue(shouldTriggerNearEnd(lastVisibleItemIndex = 9, itemCount = 10, nearEndThreshold = 3))

        // Negative threshold clamps to 0 (fires only on last item)
        assertFalse(shouldTriggerNearEnd(lastVisibleItemIndex = 8, itemCount = 10, nearEndThreshold = -2))
        assertTrue(shouldTriggerNearEnd(lastVisibleItemIndex = 9, itemCount = 10, nearEndThreshold = -2))
    }

    @Test
    fun `evaluateNearEndTrigger suppresses while loading, resets on scroll away, and re-arms after loading completes`() {
        // Initial scroll into near-end window fires once and latches firedForCurrentSize = true
        val first = evaluateNearEndTrigger(
            lastVisibleItemIndex = 17,
            itemCount = 20,
            nearEndThreshold = 3,
            isLoadingMore = false,
            firedForCurrentSize = false,
        )
        assertTrue(first.shouldFire)
        assertTrue(first.nextFiredForCurrentSize)

        // Staying in near-end window with same latch does not duplicate-fire
        val duplicate = evaluateNearEndTrigger(
            lastVisibleItemIndex = 19,
            itemCount = 20,
            nearEndThreshold = 3,
            isLoadingMore = false,
            firedForCurrentSize = first.nextFiredForCurrentSize,
        )
        assertFalse(duplicate.shouldFire)
        assertTrue(duplicate.nextFiredForCurrentSize)

        // Scrolling back above near-end window resets firedForCurrentSize = false even when itemCount is unchanged
        val scrolledAway = evaluateNearEndTrigger(
            lastVisibleItemIndex = 10,
            itemCount = 20,
            nearEndThreshold = 3,
            isLoadingMore = false,
            firedForCurrentSize = duplicate.nextFiredForCurrentSize,
        )
        assertFalse(scrolledAway.shouldFire)
        assertFalse(scrolledAway.nextFiredForCurrentSize)

        // Scrolling back down re-fires cleanly for the same itemCount (e.g. after transient failure)
        val refired = evaluateNearEndTrigger(
            lastVisibleItemIndex = 18,
            itemCount = 20,
            nearEndThreshold = 3,
            isLoadingMore = false,
            firedForCurrentSize = scrolledAway.nextFiredForCurrentSize,
        )
        assertTrue(refired.shouldFire)
        assertTrue(refired.nextFiredForCurrentSize)

        // While isLoadingMore == true, near-end never fires
        val whileLoading = evaluateNearEndTrigger(
            lastVisibleItemIndex = 19,
            itemCount = 20,
            nearEndThreshold = 3,
            isLoadingMore = true,
            firedForCurrentSize = false,
        )
        assertFalse(whileLoading.shouldFire)
        assertFalse(whileLoading.nextFiredForCurrentSize)

        // When isLoadingMore transitions true -> false (new LaunchedEffect key), near-end re-evaluates
        // even if itemCount stayed 20 (e.g. Feed batch added only unseen items)
        val afterLoadFinished = evaluateNearEndTrigger(
            lastVisibleItemIndex = 19,
            itemCount = 20,
            nearEndThreshold = 3,
            isLoadingMore = false,
            firedForCurrentSize = false,
        )
        assertTrue(afterLoadFinished.shouldFire)
        assertTrue(afterLoadFinished.nextFiredForCurrentSize)
    }

    @Test
    fun `unwindPullOverscrollOnPreScroll unwinds overscroll without consuming list scroll once zeroed`() {
        // No active overscroll -> passes through untouched
        val idle = unwindPullOverscrollOnPreScroll(currentOverscrollPx = 0f, availableY = -20f, isUserInput = true)
        assertEquals(0f, idle.nextOverscrollPx, 0.001f)
        assertEquals(0f, idle.consumedY, 0.001f)

        // Downward pull -> not unwound in pre-scroll
        val downward = unwindPullOverscrollOnPreScroll(currentOverscrollPx = 30f, availableY = 12f, isUserInput = true)
        assertEquals(30f, downward.nextOverscrollPx, 0.001f)
        assertEquals(0f, downward.consumedY, 0.001f)

        // Non-user input -> ignored
        val fling = unwindPullOverscrollOnPreScroll(currentOverscrollPx = 30f, availableY = -12f, isUserInput = false)
        assertEquals(30f, fling.nextOverscrollPx, 0.001f)
        assertEquals(0f, fling.consumedY, 0.001f)

        // Partial upward drag -> consumes full drag delta while unwinding overscroll
        val partial = unwindPullOverscrollOnPreScroll(currentOverscrollPx = 40f, availableY = -15f, isUserInput = true)
        assertEquals(25f, partial.nextOverscrollPx, 0.001f)
        assertEquals(-15f, partial.consumedY, 0.001f)

        // Excess upward drag -> consumes only remaining overscroll so remainder scrolls list
        val remainder = unwindPullOverscrollOnPreScroll(currentOverscrollPx = 10f, availableY = -25f, isUserInput = true)
        assertEquals(0f, remainder.nextOverscrollPx, 0.001f)
        assertEquals(-10f, remainder.consumedY, 0.001f)

        // Non-finite safety
        val nanDelta = unwindPullOverscrollOnPreScroll(currentOverscrollPx = 10f, availableY = Float.NaN, isUserInput = true)
        assertEquals(10f, nanDelta.nextOverscrollPx, 0.001f)
        assertEquals(0f, nanDelta.consumedY, 0.001f)
    }

    @Test
    fun `computePullBarVisibleFraction honors refreshing state, hold latch, and clamped progress`() {
        assertEquals(0f, computePullBarVisibleFraction(pullProgress = 0f, isRefreshing = false, holdActive = false), 0.001f)
        assertEquals(0.45f, computePullBarVisibleFraction(pullProgress = 0.45f, isRefreshing = false, holdActive = false), 0.001f)
        assertEquals(1f, computePullBarVisibleFraction(pullProgress = 1.5f, isRefreshing = false, holdActive = false), 0.001f)
        assertEquals(0f, computePullBarVisibleFraction(pullProgress = Float.NaN, isRefreshing = false, holdActive = false), 0.001f)
        assertEquals(1f, computePullBarVisibleFraction(pullProgress = 0f, isRefreshing = true, holdActive = false), 0.001f)
        assertEquals(1f, computePullBarVisibleFraction(pullProgress = 0f, isRefreshing = false, holdActive = true), 0.001f)
    }

    @Test
    fun `computeIndeterminateSweepSpan handles boundaries, mid-cycle sweep, wrap-around, and non-finite inputs`() {
        val atStart = computeIndeterminateSweepSpan(0f)
        assertEquals(0f, atStart.startFraction, 0.001f)
        assertEquals(0f, atStart.endFraction, 0.001f)

        val atTailStart = computeIndeterminateSweepSpan(0.22f)
        assertEquals(0f, atTailStart.startFraction, 0.001f)
        assertTrue(atTailStart.endFraction > 0f && atTailStart.endFraction < 1f)

        val atMid = computeIndeterminateSweepSpan(0.5f)
        assertTrue(atMid.startFraction > 0f)
        assertTrue(atMid.endFraction > atMid.startFraction)
        assertTrue(atMid.endFraction <= 1f)

        val atHeadEnd = computeIndeterminateSweepSpan(0.72f)
        assertTrue(atHeadEnd.startFraction > 0f && atHeadEnd.startFraction < 1f)
        assertEquals(1f, atHeadEnd.endFraction, 0.001f)

        val atOne = computeIndeterminateSweepSpan(1f)
        assertEquals(0f, atOne.startFraction, 0.001f)
        assertEquals(0f, atOne.endFraction, 0.001f)

        // Monotonic mid-cycle sweep check across 0.25..0.70
        var prevMid = computeIndeterminateSweepSpan(0.25f)
        for (step in 3..7) {
            val phase = step * 0.1f
            val cur = computeIndeterminateSweepSpan(phase)
            assertTrue("Expected end >= start at phase=$phase", cur.endFraction >= cur.startFraction)
            assertTrue("Expected non-empty span at phase=$phase", cur.endFraction > cur.startFraction)
            assertTrue("Expected advancing tail at phase=$phase", cur.startFraction >= prevMid.startFraction)
            assertTrue("Expected advancing head at phase=$phase", cur.endFraction >= prevMid.endFraction)
            prevMid = cur
        }

        // Wrap-around matches modulo 1
        val wrapPositive = computeIndeterminateSweepSpan(1.5f)
        assertEquals(atMid.startFraction, wrapPositive.startFraction, 0.0001f)
        assertEquals(atMid.endFraction, wrapPositive.endFraction, 0.0001f)

        val atThreeQuarters = computeIndeterminateSweepSpan(0.75f)
        val wrapNegative = computeIndeterminateSweepSpan(-0.25f)
        assertEquals(atThreeQuarters.startFraction, wrapNegative.startFraction, 0.0001f)
        assertEquals(atThreeQuarters.endFraction, wrapNegative.endFraction, 0.0001f)

        // Non-finite inputs clamp safely to zero span
        val nanSpan = computeIndeterminateSweepSpan(Float.NaN)
        assertEquals(0f, nanSpan.startFraction, 0.001f)
        assertEquals(0f, nanSpan.endFraction, 0.001f)

        val infSpan = computeIndeterminateSweepSpan(Float.POSITIVE_INFINITY)
        assertEquals(0f, infSpan.startFraction, 0.001f)
        assertEquals(0f, infSpan.endFraction, 0.001f)
    }

    @Test
    fun `isFirstItemExposingTopPadding detects top content padding across scroll offsets`() {
        assertTrue(
            isFirstItemExposingTopPadding(
                firstVisibleItemIndex = null,
                firstVisibleItemOffsetPx = 0,
                beforeContentPaddingPx = 80,
            ),
        )
        assertFalse(
            isFirstItemExposingTopPadding(
                firstVisibleItemIndex = 0,
                firstVisibleItemOffsetPx = 0,
                beforeContentPaddingPx = 0,
            ),
        )
        assertTrue(
            isFirstItemExposingTopPadding(
                firstVisibleItemIndex = 0,
                firstVisibleItemOffsetPx = 0,
                beforeContentPaddingPx = 80,
            ),
        )
        assertTrue(
            isFirstItemExposingTopPadding(
                firstVisibleItemIndex = 0,
                firstVisibleItemOffsetPx = -30,
                beforeContentPaddingPx = 80,
            ),
        )
        assertFalse(
            isFirstItemExposingTopPadding(
                firstVisibleItemIndex = 0,
                firstVisibleItemOffsetPx = -80,
                beforeContentPaddingPx = 80,
            ),
        )
        assertFalse(
            isFirstItemExposingTopPadding(
                firstVisibleItemIndex = 0,
                firstVisibleItemOffsetPx = -100,
                beforeContentPaddingPx = 80,
            ),
        )
        assertTrue(
            isFirstItemExposingTopPadding(
                firstVisibleItemIndex = 0,
                firstVisibleItemOffsetPx = -20,
                beforeContentPaddingPx = 80,
            ),
        )
        assertFalse(
            isFirstItemExposingTopPadding(
                firstVisibleItemIndex = 1,
                firstVisibleItemOffsetPx = 0,
                beforeContentPaddingPx = 80,
            ),
        )
    }

    @Test
    fun `evaluateBarCollapseScrollStep enforces thresholds, resets on sign reversal, and guards top padding`() {
        val belowHide = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = false,
            accumulatedDeltaPx = 0f,
            scrollDeltaY = -10f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(-10f, belowHide.nextAccumulatedDeltaPx, 0.001f)
        assertFalse(belowHide.nextTargetCollapsed)

        val crossedHide = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = belowHide.nextTargetCollapsed,
            accumulatedDeltaPx = belowHide.nextAccumulatedDeltaPx,
            scrollDeltaY = -14f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(0f, crossedHide.nextAccumulatedDeltaPx, 0.001f)
        assertTrue(crossedHide.nextTargetCollapsed)

        // Partial upward nudge below show threshold keeps bars hidden
        val belowShow = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = true,
            accumulatedDeltaPx = 0f,
            scrollDeltaY = 8f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(8f, belowShow.nextAccumulatedDeltaPx, 0.001f)
        assertTrue(belowShow.nextTargetCollapsed)

        // Sign reversal resets accumulator cleanly
        val reversedWhileCollapsed = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = true,
            accumulatedDeltaPx = 10f,
            scrollDeltaY = -5f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(0f, reversedWhileCollapsed.nextAccumulatedDeltaPx, 0.001f)
        assertTrue(reversedWhileCollapsed.nextTargetCollapsed)

        val reversedWhileExpanded = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = false,
            accumulatedDeltaPx = -10f,
            scrollDeltaY = 5f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(0f, reversedWhileExpanded.nextAccumulatedDeltaPx, 0.001f)
        assertFalse(reversedWhileExpanded.nextTargetCollapsed)

        val crossedShow = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = true,
            accumulatedDeltaPx = 8f,
            scrollDeltaY = 8f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(0f, crossedShow.nextAccumulatedDeltaPx, 0.001f)
        assertFalse(crossedShow.nextTargetCollapsed)

        // Near-top blocks collapse while preserving downward accumulator, and expands if already collapsed
        val nearTopStep1 = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = false,
            accumulatedDeltaPx = 0f,
            scrollDeltaY = -20f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = true,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(-20f, nearTopStep1.nextAccumulatedDeltaPx, 0.001f)
        assertFalse(nearTopStep1.nextTargetCollapsed)

        val nearTopStep2 = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = nearTopStep1.nextTargetCollapsed,
            accumulatedDeltaPx = nearTopStep1.nextAccumulatedDeltaPx,
            scrollDeltaY = -10f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = true,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(-30f, nearTopStep2.nextAccumulatedDeltaPx, 0.001f)
        assertFalse(nearTopStep2.nextTargetCollapsed)

        val nearTopExpand = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = true,
            accumulatedDeltaPx = 0f,
            scrollDeltaY = 2f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = true,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(0f, nearTopExpand.nextAccumulatedDeltaPx, 0.001f)
        assertFalse(nearTopExpand.nextTargetCollapsed)

        // Disabled, locked, and non-finite inputs
        val disabled = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = true,
            accumulatedDeltaPx = -10f,
            scrollDeltaY = -20f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = false,
            enabled = false,
            lockExpanded = false,
        )
        assertEquals(0f, disabled.nextAccumulatedDeltaPx, 0.001f)
        assertFalse(disabled.nextTargetCollapsed)

        val locked = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = true,
            accumulatedDeltaPx = -10f,
            scrollDeltaY = -20f,
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            isNearTop = false,
            enabled = true,
            lockExpanded = true,
        )
        assertEquals(0f, locked.nextAccumulatedDeltaPx, 0.001f)
        assertFalse(locked.nextTargetCollapsed)

        val nanDelta = evaluateBarCollapseScrollStep(
            currentTargetCollapsed = true,
            accumulatedDeltaPx = Float.NaN,
            scrollDeltaY = Float.NaN,
            hideThresholdPx = Float.NaN,
            showThresholdPx = Float.POSITIVE_INFINITY,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertEquals(0f, nanDelta.nextAccumulatedDeltaPx, 0.001f)
        assertTrue(nanDelta.nextTargetCollapsed)
    }

    @Test
    fun `evaluateBarCollapseFling honors velocity threshold, near-top latch, and preserves state on gentle release`() {
        val fastDownAwayFromTop = evaluateBarCollapseFling(
            currentTargetCollapsed = false,
            velocityY = -400f,
            flingVelocityThresholdPx = 250f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertTrue(fastDownAwayFromTop.nextTargetCollapsed)
        assertFalse(fastDownAwayFromTop.pendingHideAfterTopZone)

        val fastDownNearTop = evaluateBarCollapseFling(
            currentTargetCollapsed = false,
            velocityY = -400f,
            flingVelocityThresholdPx = 250f,
            isNearTop = true,
            enabled = true,
            lockExpanded = false,
        )
        assertFalse(fastDownNearTop.nextTargetCollapsed)
        assertTrue(fastDownNearTop.pendingHideAfterTopZone)

        val fastUp = evaluateBarCollapseFling(
            currentTargetCollapsed = true,
            velocityY = 400f,
            flingVelocityThresholdPx = 250f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertFalse(fastUp.nextTargetCollapsed)
        assertFalse(fastUp.pendingHideAfterTopZone)

        // Low-velocity release preserves hidden/shown state without snap-back
        val gentleWhileHidden = evaluateBarCollapseFling(
            currentTargetCollapsed = true,
            velocityY = 60f,
            flingVelocityThresholdPx = 250f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertTrue(gentleWhileHidden.nextTargetCollapsed)
        assertFalse(gentleWhileHidden.pendingHideAfterTopZone)

        val gentleWhileShown = evaluateBarCollapseFling(
            currentTargetCollapsed = false,
            velocityY = -60f,
            flingVelocityThresholdPx = 250f,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertFalse(gentleWhileShown.nextTargetCollapsed)
        assertFalse(gentleWhileShown.pendingHideAfterTopZone)

        val gentleNearTop = evaluateBarCollapseFling(
            currentTargetCollapsed = true,
            velocityY = 0f,
            flingVelocityThresholdPx = 250f,
            isNearTop = true,
            enabled = true,
            lockExpanded = false,
        )
        assertFalse(gentleNearTop.nextTargetCollapsed)
        assertFalse(gentleNearTop.pendingHideAfterTopZone)

        // Disabled, locked, and non-finite inputs
        val locked = evaluateBarCollapseFling(
            currentTargetCollapsed = true,
            velocityY = -500f,
            flingVelocityThresholdPx = 250f,
            isNearTop = false,
            enabled = true,
            lockExpanded = true,
        )
        assertFalse(locked.nextTargetCollapsed)
        assertFalse(locked.pendingHideAfterTopZone)

        val nanVel = evaluateBarCollapseFling(
            currentTargetCollapsed = true,
            velocityY = Float.NaN,
            flingVelocityThresholdPx = Float.NaN,
            isNearTop = false,
            enabled = true,
            lockExpanded = false,
        )
        assertTrue(nanVel.nextTargetCollapsed)
        assertFalse(nanVel.pendingHideAfterTopZone)
    }

    @Test
    fun `computeBarAnimationDurationMs and interpolateBarCollapseFraction handle full, partial, and edge cases`() {
        assertEquals(220L, computeBarAnimationDurationMs(0f, 1f, 220L))
        assertEquals(180L, computeBarAnimationDurationMs(1f, 0f, 180L))
        assertEquals(90L, computeBarAnimationDurationMs(0.5f, 0f, 180L))
        assertEquals(165L, computeBarAnimationDurationMs(0.25f, 1f, 220L))
        assertEquals(16L, computeBarAnimationDurationMs(0.01f, 0f, 180L))
        assertEquals(0L, computeBarAnimationDurationMs(0.5f, 0.5f, 180L))
        assertEquals(0L, computeBarAnimationDurationMs(0f, 1f, 0L))

        assertEquals(0.25f, interpolateBarCollapseFraction(0.25f, 1f, 0f), 0.001f)
        assertEquals(1f, interpolateBarCollapseFraction(0.25f, 1f, 1f), 0.001f)
        assertEquals(0.75f, interpolateBarCollapseFraction(0.75f, 0f, Float.NaN), 0.001f)
        assertEquals(0f, interpolateBarCollapseFraction(0.75f, 0f, 2f), 0.001f)

        var prevHide = interpolateBarCollapseFraction(0f, 1f, 0f)
        var prevShow = interpolateBarCollapseFraction(1f, 0f, 0f)
        for (step in 1..10) {
            val t = step / 10f
            val curHide = interpolateBarCollapseFraction(0f, 1f, t)
            val curShow = interpolateBarCollapseFraction(1f, 0f, t)
            assertTrue(curHide >= prevHide)
            assertTrue(curShow <= prevShow)
            prevHide = curHide
            prevShow = curShow
        }
        assertEquals(1f, prevHide, 0.001f)
        assertEquals(0f, prevShow, 0.001f)
    }

    @Test
    fun `computeOverlayBarOffsets translates top and bottom bars cleanly without gaps`() {
        val expanded = computeOverlayBarOffsets(topBarHeightPx = 100, bottomBarHeightPx = 60, collapseFraction = 0f)
        assertEquals(0, expanded.topOffsetYPx)
        assertEquals(0, expanded.bottomOffsetYPx)
        assertEquals(100, expanded.visibleTopBarBottomPx)
        assertTrue(expanded.showTopBar)
        assertTrue(expanded.showBottomBar)

        val halfway = computeOverlayBarOffsets(topBarHeightPx = 100, bottomBarHeightPx = 60, collapseFraction = 0.5f)
        assertEquals(-50, halfway.topOffsetYPx)
        assertEquals(30, halfway.bottomOffsetYPx)
        assertEquals(50, halfway.visibleTopBarBottomPx)
        assertTrue(halfway.showTopBar)
        assertTrue(halfway.showBottomBar)

        val collapsed = computeOverlayBarOffsets(topBarHeightPx = 100, bottomBarHeightPx = 60, collapseFraction = 1f)
        assertEquals(-100, collapsed.topOffsetYPx)
        assertEquals(60, collapsed.bottomOffsetYPx)
        assertEquals(0, collapsed.visibleTopBarBottomPx)
        assertFalse(collapsed.showTopBar)
        assertFalse(collapsed.showBottomBar)

        val noBottomBar = computeOverlayBarOffsets(topBarHeightPx = 100, bottomBarHeightPx = 0, collapseFraction = 0.5f)
        assertEquals(50, noBottomBar.visibleTopBarBottomPx)
        assertTrue(noBottomBar.showTopBar)
        assertFalse(noBottomBar.showBottomBar)

        val noTopBar = computeOverlayBarOffsets(topBarHeightPx = 0, bottomBarHeightPx = 60, collapseFraction = 0f)
        assertEquals(0, noTopBar.visibleTopBarBottomPx)
        assertFalse(noTopBar.showTopBar)
        assertTrue(noTopBar.showBottomBar)

        val independentTopOpenBottomHidden = computeOverlayBarOffsets(
            topBarHeightPx = 100,
            bottomBarHeightPx = 60,
            collapseFraction = 0f,
            bottomCollapseFraction = 1f,
        )
        assertEquals(0, independentTopOpenBottomHidden.topOffsetYPx)
        assertEquals(100, independentTopOpenBottomHidden.visibleTopBarBottomPx)
        assertTrue(independentTopOpenBottomHidden.showTopBar)
        assertEquals(60, independentTopOpenBottomHidden.bottomOffsetYPx)
        assertFalse(independentTopOpenBottomHidden.showBottomBar)

        val independentTopHiddenBottomHalf = computeOverlayBarOffsets(
            topBarHeightPx = 100,
            bottomBarHeightPx = 60,
            collapseFraction = 1f,
            bottomCollapseFraction = 0.5f,
        )
        assertEquals(-100, independentTopHiddenBottomHalf.topOffsetYPx)
        assertEquals(0, independentTopHiddenBottomHalf.visibleTopBarBottomPx)
        assertFalse(independentTopHiddenBottomHalf.showTopBar)
        assertEquals(30, independentTopHiddenBottomHalf.bottomOffsetYPx)
        assertTrue(independentTopHiddenBottomHalf.showBottomBar)

        val nonFiniteBottom = computeOverlayBarOffsets(
            topBarHeightPx = 100,
            bottomBarHeightPx = 60,
            collapseFraction = 1f,
            bottomCollapseFraction = Float.NaN,
        )
        assertFalse(nonFiniteBottom.showTopBar)
        assertEquals(0, nonFiniteBottom.bottomOffsetYPx)
        assertTrue(nonFiniteBottom.showBottomBar)
    }

    @Test
    fun `EInkScrollBarCollapseState enforces thresholds, top padding latch, non-consuming scroll, and snaps`() = runBlocking {
        var isNearTop = false
        val state = EInkScrollBarCollapseState(
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            flingVelocityThresholdPx = 250f,
            enabled = true,
            lockExpanded = false,
            canScroll = true,
            isNearTopProvider = { isNearTop },
        )
        assertFalse(state.targetCollapsed)
        assertEquals(0f, state.collapseFraction, 0.001f)

        // NestedScrollConnection never consumes scroll or fling
        val sideEffect = state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, -40f),
            available = Offset.Zero,
            source = NestedScrollSource.SideEffect,
        )
        assertEquals(Offset.Zero, sideEffect)
        assertFalse(state.targetCollapsed)

        // Dragging down past hideThreshold sets targetCollapsed = true
        val hideConsumed = state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, -24f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )
        assertEquals(Offset.Zero, hideConsumed)
        assertTrue(state.targetCollapsed)
        state.setAnimatedFraction(1f)

        // Partial upward drag below showThreshold + gentle release keeps bars hidden
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, 10f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )
        assertTrue(state.targetCollapsed)
        val preFlingRes = state.nestedScrollConnection.onPreFling(Velocity(0f, 50f))
        val postFlingRes = state.nestedScrollConnection.onPostFling(Velocity.Zero, Velocity(0f, 50f))
        assertEquals(Velocity.Zero, preFlingRes)
        assertEquals(Velocity.Zero, postFlingRes)
        assertTrue(state.targetCollapsed)

        // Deliberate upward drag past showThreshold expands immediately
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, 16f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )
        assertFalse(state.targetCollapsed)
        state.setAnimatedFraction(0f)

        // Fast downward fling from near-top latches and collapses once leaving top zone
        isNearTop = true
        state.nestedScrollConnection.onPreFling(Velocity(0f, -400f))
        assertFalse(state.targetCollapsed)
        isNearTop = false
        state.onNearTopChanged(false)
        assertTrue(state.targetCollapsed)

        // Returning to near-top expands
        isNearTop = true
        state.onNearTopChanged(true)
        assertFalse(state.targetCollapsed)

        // Downward fling from near-top also triggers via SideEffect scroll after leaving top zone
        state.nestedScrollConnection.onPreFling(Velocity(0f, -400f))
        assertFalse(state.targetCollapsed)
        isNearTop = false
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, -10f),
            available = Offset.Zero,
            source = NestedScrollSource.SideEffect,
        )
        assertTrue(state.targetCollapsed)

        // Gentle fling near top clears latch on post-fling without collapsing later
        isNearTop = true
        state.onNearTopChanged(true)
        state.nestedScrollConnection.onPreFling(Velocity(0f, -400f))
        state.nestedScrollConnection.onPostFling(Velocity.Zero, Velocity.Zero)
        isNearTop = false
        state.onNearTopChanged(false)
        assertFalse(state.targetCollapsed)

        // lockExpanded and !canScroll request smooth expand (targetCollapsed = false)
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, -30f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )
        assertTrue(state.targetCollapsed)
        state.setAnimatedFraction(0.8f)
        state.updateConditions(enabled = true, lockExpanded = true, canScroll = true)
        assertFalse(state.targetCollapsed)
        assertEquals(0.8f, state.collapseFraction, 0.001f)

        state.updateConditions(enabled = true, lockExpanded = false, canScroll = true)
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, -30f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )
        assertTrue(state.targetCollapsed)
        state.setAnimatedFraction(0.6f)
        state.updateConditions(enabled = true, lockExpanded = false, canScroll = false)
        assertFalse(state.targetCollapsed)
        assertEquals(0.6f, state.collapseFraction, 0.001f)

        // snapExpanded and enabled = false immediately zero collapseFraction and bump animationGeneration
        val genBeforeSnap = state.animationGeneration
        state.snapExpanded()
        assertEquals(0f, state.collapseFraction, 0.001f)
        assertTrue(state.animationGeneration > genBeforeSnap)

        state.updateConditions(enabled = true, lockExpanded = false, canScroll = true)
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, -30f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )
        state.setAnimatedFraction(0.5f)
        val genBeforeDisable = state.animationGeneration
        state.updateConditions(enabled = false, lockExpanded = false, canScroll = true)
        assertFalse(state.targetCollapsed)
        assertEquals(0f, state.collapseFraction, 0.001f)
        assertTrue(state.animationGeneration > genBeforeDisable)
    }

    @Test
    fun `clampCollapseFraction clamps bounds and handles non-finite inputs`() {
        assertEquals(0f, clampCollapseFraction(-0.5f), 0.001f)
        assertEquals(0.4f, clampCollapseFraction(0.4f), 0.001f)
        assertEquals(1f, clampCollapseFraction(2.5f), 0.001f)
        assertEquals(0f, clampCollapseFraction(Float.NaN), 0.001f)
        assertEquals(0f, clampCollapseFraction(Float.POSITIVE_INFINITY), 0.001f)
    }

    @Test
    fun `resolveEffectiveBarScrollDeltaY applies directional boundary overscroll only when enabled for user input`() {
        // Disabled boundary overscroll returns consumedY unchanged
        assertEquals(
            0f,
            resolveEffectiveBarScrollDeltaY(
                consumedY = 0f,
                availableY = 30f,
                currentTargetCollapsed = true,
                isUserInput = true,
                allowBoundaryOverscroll = false,
            ),
            0.001f,
        )

        // SideEffect (fling bounce) ignores boundary overscroll
        assertEquals(
            -5f,
            resolveEffectiveBarScrollDeltaY(
                consumedY = -5f,
                availableY = -40f,
                currentTargetCollapsed = false,
                isUserInput = false,
                allowBoundaryOverscroll = true,
            ),
            0.001f,
        )

        // Collapsed at top boundary: upward pull (availableY > 0) adds boundary delta
        assertEquals(
            24f,
            resolveEffectiveBarScrollDeltaY(
                consumedY = 0f,
                availableY = 24f,
                currentTargetCollapsed = true,
                isUserInput = true,
                allowBoundaryOverscroll = true,
            ),
            0.001f,
        )

        // Expanded at bottom boundary: downward push (availableY < 0) adds boundary delta
        assertEquals(
            -30f,
            resolveEffectiveBarScrollDeltaY(
                consumedY = 0f,
                availableY = -30f,
                currentTargetCollapsed = false,
                isUserInput = true,
                allowBoundaryOverscroll = true,
            ),
            0.001f,
        )

        // Pushing further into already-matching state is a no-op for availableY
        assertEquals(
            0f,
            resolveEffectiveBarScrollDeltaY(
                consumedY = 0f,
                availableY = -30f,
                currentTargetCollapsed = true,
                isUserInput = true,
                allowBoundaryOverscroll = true,
            ),
            0.001f,
        )
        assertEquals(
            0f,
            resolveEffectiveBarScrollDeltaY(
                consumedY = 0f,
                availableY = 30f,
                currentTargetCollapsed = false,
                isUserInput = true,
                allowBoundaryOverscroll = true,
            ),
            0.001f,
        )

        // Mixed frame reaching boundary combines consumed + available cleanly
        assertEquals(
            22f,
            resolveEffectiveBarScrollDeltaY(
                consumedY = 10f,
                availableY = 12f,
                currentTargetCollapsed = true,
                isUserInput = true,
                allowBoundaryOverscroll = true,
            ),
            0.001f,
        )

        // Non-finite inputs clamp safely
        assertEquals(
            0f,
            resolveEffectiveBarScrollDeltaY(
                consumedY = Float.NaN,
                availableY = Float.POSITIVE_INFINITY,
                currentTargetCollapsed = true,
                isUserInput = true,
                allowBoundaryOverscroll = true,
            ),
            0.001f,
        )
    }

    @Test
    fun `EInkScrollBarCollapseState reader overlay config supports initialCollapsed, boundary overscroll, and scroll-only callbacks`() = runBlocking {
        val scrollCallbacks = mutableListOf<Boolean>()
        val state = EInkScrollBarCollapseState(
            hideThresholdPx = 24f,
            showThresholdPx = 16f,
            flingVelocityThresholdPx = 250f,
            enabled = true,
            lockExpanded = false,
            canScroll = false,
            isNearTopProvider = { false },
            initialCollapsed = true,
            expandWhenCannotScroll = false,
            allowBoundaryOverscroll = true,
            onScrollCollapseTargetChanged = { collapsed -> scrollCallbacks.add(collapsed) },
        )

        // Starts collapsed and stays collapsed even when canScroll = false
        assertTrue(state.targetCollapsed)
        assertEquals(1f, state.collapseFraction, 0.001f)
        state.updateConditions(enabled = true, lockExpanded = false, canScroll = false)
        assertTrue(state.targetCollapsed)
        assertTrue(scrollCallbacks.isEmpty())

        // Boundary top pull (consumed = 0, available = +16) expands on short unscrollable doc and notifies callback
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(0f, 16f),
            source = NestedScrollSource.UserInput,
        )
        assertFalse(state.targetCollapsed)
        assertEquals(listOf(false), scrollCallbacks)

        // Boundary bottom push (consumed = 0, available = -24) collapses on short unscrollable doc and notifies callback
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(0f, -24f),
            source = NestedScrollSource.UserInput,
        )
        assertTrue(state.targetCollapsed)
        assertEquals(listOf(false, true), scrollCallbacks)

        // Normal upward scroll & fling when scrollable trigger callback cleanly
        state.updateConditions(enabled = true, lockExpanded = false, canScroll = true)
        state.nestedScrollConnection.onPostScroll(
            consumed = Offset(0f, 16f),
            available = Offset.Zero,
            source = NestedScrollSource.UserInput,
        )
        assertFalse(state.targetCollapsed)
        assertEquals(listOf(false, true, false), scrollCallbacks)

        state.nestedScrollConnection.onPreFling(Velocity(0f, -300f))
        assertTrue(state.targetCollapsed)
        assertEquals(listOf(false, true, false, true), scrollCallbacks)

        state.nestedScrollConnection.onPreFling(Velocity(0f, 300f))
        assertFalse(state.targetCollapsed)
        assertEquals(listOf(false, true, false, true, false), scrollCallbacks)

        // Programmatic expand/collapse/snap/lock updates NEVER invoke onScrollCollapseTargetChanged
        val countBeforeProgrammatic = scrollCallbacks.size
        state.collapse()
        assertTrue(state.targetCollapsed)
        state.expand()
        assertFalse(state.targetCollapsed)
        state.snapCollapsed()
        assertTrue(state.targetCollapsed)
        assertEquals(1f, state.collapseFraction, 0.001f)
        state.snapExpanded()
        assertFalse(state.targetCollapsed)
        assertEquals(0f, state.collapseFraction, 0.001f)
        state.updateConditions(enabled = true, lockExpanded = true, canScroll = true)
        state.collapse()
        assertFalse(state.targetCollapsed)
        state.snapCollapsed()
        assertFalse(state.targetCollapsed)
        assertEquals(countBeforeProgrammatic, scrollCallbacks.size)
    }
}
