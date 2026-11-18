package com.epod.podcasts.ui

import com.epod.podcasts.data.KompaktPreviewMode
import com.epod.podcasts.ui.components.KOMPAKT_WIDTH_INCHES
import com.epod.podcasts.ui.components.computeKompaktViewport
import com.epod.podcasts.ui.components.formatKompaktPreviewSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KompaktPreviewTest {

    @Test
    fun `fromStorageKey parses known values and falls back to OFF`() {
        assertEquals(KompaktPreviewMode.OFF, KompaktPreviewMode.fromStorageKey("OFF"))
        assertEquals(KompaktPreviewMode.PHYSICAL_4_3, KompaktPreviewMode.fromStorageKey("PHYSICAL_4_3"))
        assertEquals(KompaktPreviewMode.FIT_SCREEN, KompaktPreviewMode.fromStorageKey("FIT_SCREEN"))
        assertEquals(KompaktPreviewMode.OFF, KompaktPreviewMode.fromStorageKey(null))
        assertEquals(KompaktPreviewMode.OFF, KompaktPreviewMode.fromStorageKey("UNKNOWN"))
    }

    @Test
    fun `standard 1080p phone in PHYSICAL_4_3 targets exact 4_3 inch size and 320x533 dp`() {
        val spec = computeKompaktViewport(
            mode = KompaktPreviewMode.PHYSICAL_4_3,
            availableWidthPx = 1080,
            availableHeightPx = 2280,
            hostDensityDpi = 420,
            hostXdpi = 428f,
            hostYdpi = 428f,
        )

        assertTrue(spec.isActive)
        assertFalse(spec.isNativeKompaktScreen)
        assertEquals(428f, spec.resolvedHostPpi, 0.1f)
        assertEquals(1.0f, spec.physicalScaleRatio, 0.01f)
        assertEquals(0.6f, spec.frameWidthPx.toFloat() / spec.frameHeightPx.toFloat(), 0.005f)
        assertEquals(320f, spec.frameWidthPx / spec.simulatedDensity, 0.5f)
        assertEquals(533.33f, spec.frameHeightPx / spec.simulatedDensity, 1.0f)
    }

    @Test
    fun `QHD+ phone in PHYSICAL_4_3 uses more pixels than 1080p for identical physical inches`() {
        val spec1080 = computeKompaktViewport(
            mode = KompaktPreviewMode.PHYSICAL_4_3,
            availableWidthPx = 1080,
            availableHeightPx = 2280,
            hostDensityDpi = 420,
            hostXdpi = 428f,
            hostYdpi = 428f,
        )
        val specQhd = computeKompaktViewport(
            mode = KompaktPreviewMode.PHYSICAL_4_3,
            availableWidthPx = 1440,
            availableHeightPx = 3000,
            hostDensityDpi = 560,
            hostXdpi = 515f,
            hostYdpi = 515f,
        )

        assertTrue(specQhd.isActive)
        assertTrue(specQhd.frameWidthPx > spec1080.frameWidthPx)
        assertTrue(specQhd.frameHeightPx > spec1080.frameHeightPx)
        assertEquals(KOMPAKT_WIDTH_INCHES, specQhd.frameWidthPx / 515f, 0.01f)
        assertEquals(320f, specQhd.frameWidthPx / specQhd.simulatedDensity, 0.5f)
        assertEquals(533.33f, specQhd.frameHeightPx / specQhd.simulatedDensity, 1.0f)
    }

    @Test
    fun `constrained split-screen window clamps cleanly while preserving 3_5 ratio and dp layout`() {
        val spec = computeKompaktViewport(
            mode = KompaktPreviewMode.PHYSICAL_4_3,
            availableWidthPx = 540,
            availableHeightPx = 760,
            hostDensityDpi = 420,
            hostXdpi = 420f,
            hostYdpi = 420f,
        )

        assertTrue(spec.isActive)
        assertTrue(spec.physicalScaleRatio < 1f)
        assertTrue(spec.frameWidthPx < 540)
        assertTrue(spec.frameHeightPx < 760)
        assertEquals(0.6f, spec.frameWidthPx.toFloat() / spec.frameHeightPx.toFloat(), 0.01f)
        assertEquals(320f, spec.frameWidthPx / spec.simulatedDensity, 0.5f)
        assertEquals(533.33f, spec.frameHeightPx / spec.simulatedDensity, 1.0f)
    }

    @Test
    fun `FIT_SCREEN on 1080p phone scales past 4_3 inches while keeping 3_5 aspect and 320x533 dp`() {
        val spec = computeKompaktViewport(
            mode = KompaktPreviewMode.FIT_SCREEN,
            availableWidthPx = 1080,
            availableHeightPx = 2280,
            hostDensityDpi = 420,
            hostXdpi = 428f,
            hostYdpi = 428f,
        )

        assertTrue(spec.isActive)
        assertTrue(spec.physicalScaleRatio > 1f)
        assertTrue(spec.frameWidthPx < 1080)
        assertTrue(spec.frameHeightPx < 2280)
        assertEquals(0.6f, spec.frameWidthPx.toFloat() / spec.frameHeightPx.toFloat(), 0.005f)
        assertEquals(320f, spec.frameWidthPx / spec.simulatedDensity, 0.5f)
        assertEquals(533.33f, spec.frameHeightPx / spec.simulatedDensity, 1.0f)
    }

    @Test
    fun `bogus emulator 72 xdpi falls back to hostDensityDpi`() {
        val spec = computeKompaktViewport(
            mode = KompaktPreviewMode.PHYSICAL_4_3,
            availableWidthPx = 1080,
            availableHeightPx = 2280,
            hostDensityDpi = 420,
            hostXdpi = 72f,
            hostYdpi = 72f,
        )

        assertTrue(spec.isActive)
        assertEquals(420f, spec.resolvedHostPpi, 0.1f)
        assertEquals(1.0f, spec.physicalScaleRatio, 0.01f)
    }

    @Test
    fun `native Mudita Kompakt screen is detected and disables preview scaling`() {
        val spec = computeKompaktViewport(
            mode = KompaktPreviewMode.PHYSICAL_4_3,
            availableWidthPx = 480,
            availableHeightPx = 800,
            hostDensityDpi = 240,
            hostXdpi = 217f,
            hostYdpi = 217f,
        )

        assertTrue(spec.isNativeKompaktScreen)
        assertFalse(spec.isActive)
        assertEquals(
            "Native 480\u00D7800 display detected",
            formatKompaktPreviewSummary(
                mode = KompaktPreviewMode.PHYSICAL_4_3,
                hostWidthPx = 480,
                hostHeightPx = 800,
                hostDensityDpi = 240,
                hostXdpi = 217f,
                hostYdpi = 217f,
            ),
        )
    }

    @Test
    fun `formatKompaktPreviewSummary formats host and active frame diagnostics`() {
        val offSummary = formatKompaktPreviewSummary(
            mode = KompaktPreviewMode.OFF,
            hostWidthPx = 1080,
            hostHeightPx = 2400,
            hostDensityDpi = 420,
            hostXdpi = 428f,
            hostYdpi = 428f,
        )
        assertTrue(offSummary.contains("1080\u00D72400 px"))
        assertTrue(offSummary.contains("~428 PPI"))

        val physSummary = formatKompaktPreviewSummary(
            mode = KompaktPreviewMode.PHYSICAL_4_3,
            hostWidthPx = 1080,
            hostHeightPx = 2400,
            hostDensityDpi = 420,
            hostXdpi = 428f,
            hostYdpi = 428f,
        )
        assertTrue(physSummary.contains("320\u00D7533 dp"))
        assertTrue(physSummary.contains("100% of 4.3\""))

        val fitSummary = formatKompaktPreviewSummary(
            mode = KompaktPreviewMode.FIT_SCREEN,
            hostWidthPx = 1080,
            hostHeightPx = 2400,
            hostDensityDpi = 420,
            hostXdpi = 428f,
            hostYdpi = 428f,
        )
        assertTrue(fitSummary.contains("3:5 fit"))
    }
}
