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
    fun `stepBarCollapsePx advances on user scroll deltas, clamps bounds, and resets when disabled or locked`() {
        var collapse = stepBarCollapsePx(0f, scrollDeltaY = -24f, maxCollapsePx = 100f, enabled = true, lockExpanded = false)
        assertEquals(24f, collapse, 0.001f)

        collapse = stepBarCollapsePx(collapse, scrollDeltaY = -120f, maxCollapsePx = 100f, enabled = true, lockExpanded = false)
        assertEquals(100f, collapse, 0.001f)

        collapse = stepBarCollapsePx(collapse, scrollDeltaY = 35f, maxCollapsePx = 100f, enabled = true, lockExpanded = false)
        assertEquals(65f, collapse, 0.001f)

        collapse = stepBarCollapsePx(collapse, scrollDeltaY = 90f, maxCollapsePx = 100f, enabled = true, lockExpanded = false)
        assertEquals(0f, collapse, 0.001f)

        assertEquals(0f, stepBarCollapsePx(50f, scrollDeltaY = -10f, maxCollapsePx = 100f, enabled = false, lockExpanded = false), 0.001f)
        assertEquals(0f, stepBarCollapsePx(50f, scrollDeltaY = -10f, maxCollapsePx = 100f, enabled = true, lockExpanded = true), 0.001f)
        assertEquals(0f, stepBarCollapsePx(50f, scrollDeltaY = -10f, maxCollapsePx = 0f, enabled = true, lockExpanded = false), 0.001f)
        assertEquals(0f, stepBarCollapsePx(50f, scrollDeltaY = -10f, maxCollapsePx = Float.NaN, enabled = true, lockExpanded = false), 0.001f)
        assertEquals(42f, stepBarCollapsePx(42f, scrollDeltaY = Float.NaN, maxCollapsePx = 100f, enabled = true, lockExpanded = false), 0.001f)
    }

    @Test
    fun `snapBarCollapsePx snaps cleanly by velocity and halfway threshold`() {
        // Strong velocity overrides halfway threshold
        assertEquals(100f, snapBarCollapsePx(currentPx = 10f, maxCollapsePx = 100f, velocityY = -500f), 0.001f)
        assertEquals(0f, snapBarCollapsePx(currentPx = 90f, maxCollapsePx = 100f, velocityY = 500f), 0.001f)

        // Low/zero velocity uses 50% halfway threshold
        assertEquals(0f, snapBarCollapsePx(currentPx = 49.9f, maxCollapsePx = 100f, velocityY = 0f), 0.001f)
        assertEquals(100f, snapBarCollapsePx(currentPx = 50f, maxCollapsePx = 100f, velocityY = 0f), 0.001f)
        assertEquals(0f, snapBarCollapsePx(currentPx = 30f, maxCollapsePx = 100f, velocityY = -40f), 0.001f)

        // Invalid / non-finite handling
        assertEquals(0f, snapBarCollapsePx(currentPx = 50f, maxCollapsePx = 0f, velocityY = -500f), 0.001f)
        assertEquals(100f, snapBarCollapsePx(currentPx = 60f, maxCollapsePx = 100f, velocityY = Float.NaN), 0.001f)
        assertEquals(0f, snapBarCollapsePx(currentPx = Float.NaN, maxCollapsePx = 100f, velocityY = 0f), 0.001f)
    }

    @Test
    fun `computeCollapsibleBarMetrics slides top bar up and bottom bar down cleanly`() {
        val expanded = computeCollapsibleBarMetrics(fullHeightPx = 100, collapseFraction = 0f, collapseTowardTop = true)
        assertEquals(100, expanded.visibleHeightPx)
        assertEquals(0, expanded.offsetYPx)

        val topHalf = computeCollapsibleBarMetrics(fullHeightPx = 100, collapseFraction = 0.25f, collapseTowardTop = true)
        assertEquals(75, topHalf.visibleHeightPx)
        assertEquals(-25, topHalf.offsetYPx)

        val bottomHalf = computeCollapsibleBarMetrics(fullHeightPx = 100, collapseFraction = 0.25f, collapseTowardTop = false)
        assertEquals(75, bottomHalf.visibleHeightPx)
        assertEquals(0, bottomHalf.offsetYPx)

        val collapsed = computeCollapsibleBarMetrics(fullHeightPx = 100, collapseFraction = 1f, collapseTowardTop = true)
        assertEquals(0, collapsed.visibleHeightPx)
    }

    @Test
    fun `EInkScrollBarCollapseState updates fraction without consuming scroll, snaps on post-fling, and expands on guard`() = runBlocking {
        val state = EInkScrollBarCollapseState(
            maxCollapsePx = 100f,
            enabled = true,
            lockExpanded = false,
            canScroll = true,
        )
        assertEquals(0f, state.collapseFraction, 0.001f)

        // Non-user input does not collapse
        val sideEffectConsumed = state.nestedScrollConnection.onPreScroll(
            available = Offset(0f, -40f),
            source = NestedScrollSource.SideEffect,
        )
        assertEquals(Offset.Zero, sideEffectConsumed)
        assertEquals(0f, state.collapseFraction, 0.001f)

        // User scroll updates collapseFraction and consumes zero offset
        val userConsumed = state.nestedScrollConnection.onPreScroll(
            available = Offset(0f, -60f),
            source = NestedScrollSource.UserInput,
        )
        assertEquals(Offset.Zero, userConsumed)
        assertEquals(0.6f, state.collapseFraction, 0.001f)

        // Post-fling snaps to full collapse
        state.nestedScrollConnection.onPostFling(
            consumed = Velocity(0f, 0f),
            available = Velocity(0f, 0f),
        )
        assertEquals(1f, state.collapseFraction, 0.001f)

        // expand() resets immediately
        state.expand()
        assertEquals(0f, state.collapseFraction, 0.001f)

        // Condition guard resets and blocks collapse when !canScroll or lockExpanded
        state.nestedScrollConnection.onPreScroll(Offset(0f, -80f), NestedScrollSource.UserInput)
        assertEquals(0.8f, state.collapseFraction, 0.001f)
        state.updateConditions(enabled = true, lockExpanded = false, canScroll = false)
        assertEquals(0f, state.collapseFraction, 0.001f)
        state.nestedScrollConnection.onPreScroll(Offset(0f, -50f), NestedScrollSource.UserInput)
        assertEquals(0f, state.collapseFraction, 0.001f)
    }

    @Test
    fun `EInkScrollBarCollapseState preserves active collapse on short overflow while still honoring disable and lock`() = runBlocking {
        val state = EInkScrollBarCollapseState(
            maxCollapsePx = 100f,
            enabled = true,
            lockExpanded = false,
            canScroll = true,
        )
        // User begins collapsing while list can scroll
        state.nestedScrollConnection.onPreScroll(Offset(0f, -60f), NestedScrollSource.UserInput)
        assertEquals(0.6f, state.collapseFraction, 0.001f)

        // Bar collapse grows the list viewport so content now fits (canScroll = false);
        // with preserveCollapseWhenContentFits = true, collapse stays latched without snap oscillation
        state.updateConditions(
            enabled = true,
            lockExpanded = false,
            canScroll = false,
            preserveCollapseWhenContentFits = true,
        )
        assertEquals(0.6f, state.collapseFraction, 0.001f)

        // User can fling-complete or drag back up to expand while latched
        state.nestedScrollConnection.onPreScroll(Offset(0f, 60f), NestedScrollSource.UserInput)
        assertEquals(0f, state.collapseFraction, 0.001f)

        // Once expanded back to 0f with canScroll = false, downward scroll cannot collapse
        state.nestedScrollConnection.onPreScroll(Offset(0f, -40f), NestedScrollSource.UserInput)
        assertEquals(0f, state.collapseFraction, 0.001f)

        // Explicit lockExpanded or disabled still expands an actively latched bar cleanly
        state.updateConditions(enabled = true, lockExpanded = false, canScroll = true, preserveCollapseWhenContentFits = true)
        state.nestedScrollConnection.onPreScroll(Offset(0f, -70f), NestedScrollSource.UserInput)
        state.updateConditions(enabled = true, lockExpanded = false, canScroll = false, preserveCollapseWhenContentFits = true)
        assertEquals(0.7f, state.collapseFraction, 0.001f)

        state.updateConditions(enabled = true, lockExpanded = true, canScroll = false, preserveCollapseWhenContentFits = true)
        assertEquals(0f, state.collapseFraction, 0.001f)

        state.updateConditions(enabled = true, lockExpanded = false, canScroll = true, preserveCollapseWhenContentFits = true)
        state.nestedScrollConnection.onPreScroll(Offset(0f, -50f), NestedScrollSource.UserInput)
        assertEquals(0.5f, state.collapseFraction, 0.001f)
        state.updateConditions(enabled = false, lockExpanded = false, canScroll = true, preserveCollapseWhenContentFits = true)
        assertEquals(0f, state.collapseFraction, 0.001f)
    }

    @Test
    fun `clampCollapseFraction clamps bounds and handles non-finite inputs`() {
        assertEquals(0f, clampCollapseFraction(-0.5f), 0.001f)
        assertEquals(0.4f, clampCollapseFraction(0.4f), 0.001f)
        assertEquals(1f, clampCollapseFraction(2.5f), 0.001f)
        assertEquals(0f, clampCollapseFraction(Float.NaN), 0.001f)
        assertEquals(0f, clampCollapseFraction(Float.POSITIVE_INFINITY), 0.001f)
    }
}
