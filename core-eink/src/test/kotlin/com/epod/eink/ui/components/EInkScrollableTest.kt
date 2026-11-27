package com.epod.eink.ui.components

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
}
