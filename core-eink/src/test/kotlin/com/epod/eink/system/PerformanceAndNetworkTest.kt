package com.epod.eink.system

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceAndNetworkTest {

    @Test
    fun `ColdStartTracker measures from process start within 60s window and latches first frame`() {
        val tracker = ColdStartTracker(initialProcessStartRealtimeMs = 1_000L)
        assertNull(tracker.coldStartFullyDrawnMs)

        tracker.recordFullyDrawn(activityStartRealtimeMs = 1_120L, nowRealtimeMs = 1_340L)
        assertEquals(340L, tracker.coldStartFullyDrawnMs)

        // Subsequent calls are ignored (one-shot cold start metric)
        tracker.recordFullyDrawn(activityStartRealtimeMs = 2_000L, nowRealtimeMs = 5_000L)
        assertEquals(340L, tracker.coldStartFullyDrawnMs)
    }

    @Test
    fun `ColdStartTracker falls back to activityStartRealtimeMs when process start exceeds 60s warm launch`() {
        val tracker = ColdStartTracker(initialProcessStartRealtimeMs = 1_000L)
        tracker.recordFullyDrawn(activityStartRealtimeMs = 90_000L, nowRealtimeMs = 90_180L)
        assertEquals(180L, tracker.coldStartFullyDrawnMs)
    }

    @Test
    fun `NetworkMonitor canDownload enforces wifiOnly and connectivity`() {
        val stateFlow = MutableStateFlow(NetworkState(isConnected = false, isUnmeteredWifi = false))
        val monitor = object : NetworkMonitor {
            override val networkStateFlow: StateFlow<NetworkState> = stateFlow
        }

        assertFalse(monitor.isOnline)
        assertFalse(monitor.canDownload(wifiOnly = false))
        assertFalse(monitor.canDownload(wifiOnly = true))

        stateFlow.value = NetworkState(isConnected = true, isUnmeteredWifi = false)
        assertTrue(monitor.isOnline)
        assertTrue(monitor.canDownload(wifiOnly = false))
        assertFalse(monitor.canDownload(wifiOnly = true))

        stateFlow.value = NetworkState(isConnected = true, isUnmeteredWifi = true)
        assertTrue(monitor.canDownload(wifiOnly = true))
    }
}
