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
}
