package com.epod.eink.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayCutoutDetectorTest {

    @Test
    fun `CutoutOverlayMode fromStorageKey parses case-insensitive trimmed values and falls back to OFF`() {
        assertEquals(CutoutOverlayMode.OFF, CutoutOverlayMode.fromStorageKey(null))
        assertEquals(CutoutOverlayMode.OFF, CutoutOverlayMode.fromStorageKey(""))
        assertEquals(CutoutOverlayMode.OFF, CutoutOverlayMode.fromStorageKey("unknown"))
        assertEquals(CutoutOverlayMode.OFF, CutoutOverlayMode.fromStorageKey(" off "))
        assertEquals(CutoutOverlayMode.CUTOUT, CutoutOverlayMode.fromStorageKey("cutout"))
        assertEquals(CutoutOverlayMode.CUTOUT, CutoutOverlayMode.fromStorageKey("  CUTOUT "))
        assertEquals(CutoutOverlayMode.DEBUG, CutoutOverlayMode.fromStorageKey("debug"))
        assertEquals(CutoutOverlayMode.DEBUG, CutoutOverlayMode.fromStorageKey(" Debug "))
    }

    @Test
    fun `CutoutBoundsPx offset and clipTo handle partial and out-of-bounds rects`() {
        val rect = CutoutBoundsPx(left = 100, top = 20, right = 180, bottom = 90)
        assertEquals(80, rect.width)
        assertEquals(70, rect.height)
        assertFalse(rect.isEmpty)

        assertTrue(CutoutBoundsPx(10, 10, 10, 20).isEmpty)
        assertTrue(CutoutBoundsPx(10, 20, 20, 15).isEmpty)

        assertEquals(
            CutoutBoundsPx(left = 90, top = 10, right = 170, bottom = 80),
            rect.offset(-10, -10),
        )
        assertEquals(
            CutoutBoundsPx(left = 0, top = 0, right = 180, bottom = 90),
            CutoutBoundsPx(-20, -10, 180, 90).clipTo(500, 500),
        )
        assertEquals(
            CutoutBoundsPx(left = 400, top = 420, right = 500, bottom = 500),
            CutoutBoundsPx(400, 420, 550, 560).clipTo(500, 500),
        )
        assertNull(CutoutBoundsPx(-100, 10, -10, 80).clipTo(500, 500))
        assertNull(CutoutBoundsPx(500, 10, 550, 80).clipTo(500, 500))
        assertNull(rect.clipTo(0, 500))
        assertNull(rect.clipTo(500, 0))
    }

    @Test
    fun `translateDisplayCutoutRectToWindow translates split-screen right pane and excludes left-pane cutout`() {
        // Z Fold8 unfolded display: 1968x2184, cutout at top-right of right display half
        val displayCutout = CutoutBoundsPx(left = 1480, top = 24, right = 1560, bottom = 104)

        // App in right split-screen pane starting at x=984, width=984, height=2184
        val inRightPane = translateDisplayCutoutRectToWindow(
            displayRect = displayCutout,
            viewLeftOnScreenPx = 984,
            viewTopOnScreenPx = 0,
            windowWidthPx = 984,
            windowHeightPx = 2184,
        )
        assertEquals(CutoutBoundsPx(left = 496, top = 24, right = 576, bottom = 104), inRightPane)

        // App in left split-screen pane (0..984): cutout is completely outside
        val inLeftPane = translateDisplayCutoutRectToWindow(
            displayRect = displayCutout,
            viewLeftOnScreenPx = 0,
            viewTopOnScreenPx = 0,
            windowWidthPx = 984,
            windowHeightPx = 2184,
        )
        assertNull(inLeftPane)

        // App in bottom split-screen pane starting at y=1100: top cutout is outside
        val inBottomPane = translateDisplayCutoutRectToWindow(
            displayRect = displayCutout,
            viewLeftOnScreenPx = 0,
            viewTopOnScreenPx = 1100,
            windowWidthPx = 1968,
            windowHeightPx = 1084,
        )
        assertNull(inBottomPane)
    }

    @Test
    fun `filterDisplaySafeInsetsToWindow suppresses Display cutout safe insets on cutout-free split-screen panes`() {
        val rawDisplaySafe = CutoutEdgeInsetsPx(left = 0, top = 104, right = 0, bottom = 0)
        val topRightCutout = CutoutBoundsPx(left = 1480, top = 24, right = 1560, bottom = 104)

        // Left pane (0..984, 0..2184) touches top display edge but has zero intersecting cutout rects -> ZERO
        assertEquals(
            CutoutEdgeInsetsPx.ZERO,
            filterDisplaySafeInsetsToWindow(
                rawSafeInsets = rawDisplaySafe,
                windowClippedRectsFromDisplay = emptyList(),
                viewLeftOnScreenPx = 0,
                viewTopOnScreenPx = 0,
                windowWidthPx = 984,
                windowHeightPx = 2184,
                displayLeftPx = 0,
                displayTopPx = 0,
                displayRightPx = 1968,
                displayBottomPx = 2184,
            ),
        )

        // Right pane (984..1968, 0..2184) intersects top cutout -> retains top=104
        val rightPaneClipped = translateDisplayCutoutRectToWindow(
            displayRect = topRightCutout,
            viewLeftOnScreenPx = 984,
            viewTopOnScreenPx = 0,
            windowWidthPx = 984,
            windowHeightPx = 2184,
        )!!
        assertEquals(
            CutoutEdgeInsetsPx(top = 104),
            filterDisplaySafeInsetsToWindow(
                rawSafeInsets = rawDisplaySafe,
                windowClippedRectsFromDisplay = listOf(rightPaneClipped),
                viewLeftOnScreenPx = 984,
                viewTopOnScreenPx = 0,
                windowWidthPx = 984,
                windowHeightPx = 2184,
                displayLeftPx = 0,
                displayTopPx = 0,
                displayRightPx = 1968,
                displayBottomPx = 2184,
            ),
        )

        // Multi-cutout display: left pane touches top & bottom, but only bottom-left cutout intersects left pane
        val bottomLeftClipped = CutoutBoundsPx(left = 40, top = 2080, right = 120, bottom = 2160)
        assertEquals(
            CutoutEdgeInsetsPx(bottom = 104),
            filterDisplaySafeInsetsToWindow(
                rawSafeInsets = CutoutEdgeInsetsPx(top = 104, bottom = 104),
                windowClippedRectsFromDisplay = listOf(bottomLeftClipped),
                viewLeftOnScreenPx = 0,
                viewTopOnScreenPx = 0,
                windowWidthPx = 984,
                windowHeightPx = 2184,
                displayLeftPx = 0,
                displayTopPx = 0,
                displayRightPx = 1968,
                displayBottomPx = 2184,
            ),
        )
    }

    @Test
    fun `computeEffectiveCutoutEdgeInsets takes component-wise max and derives floating hole-punch closest edge`() {
        // 1) Component-wise max of all 4 sources with negative clamping
        val maxOnly = computeEffectiveCutoutEdgeInsets(
            composeSafeInsets = CutoutEdgeInsetsPx(left = -5, top = 40, right = 0, bottom = 0),
            ignoringVisibilityInsets = CutoutEdgeInsetsPx(left = 12, top = 96, right = 0, bottom = 0),
            rootSafeInsets = CutoutEdgeInsetsPx(left = 0, top = 80, right = 24, bottom = 0),
            displaySafeInsets = CutoutEdgeInsetsPx(left = 0, top = 64, right = 10, bottom = 32),
            boundingRectsInWindow = emptyList(),
            windowWidthPx = 1968,
            windowHeightPx = 2184,
            density = 3f,
        )
        assertEquals(CutoutEdgeInsetsPx(left = 12, top = 96, right = 24, bottom = 32), maxOnly)

        // 2) Floating hole-punch near top edge (zero safe insets reported by OS) -> attaches to top
        val floatingTop = computeEffectiveCutoutEdgeInsets(
            composeSafeInsets = CutoutEdgeInsetsPx.ZERO,
            ignoringVisibilityInsets = CutoutEdgeInsetsPx.ZERO,
            rootSafeInsets = CutoutEdgeInsetsPx.ZERO,
            displaySafeInsets = CutoutEdgeInsetsPx.ZERO,
            boundingRectsInWindow = listOf(CutoutBoundsPx(left = 1400, top = 36, right = 1480, bottom = 116)),
            windowWidthPx = 1968,
            windowHeightPx = 2184,
            density = 3f,
        )
        assertEquals(CutoutEdgeInsetsPx(left = 0, top = 116, right = 0, bottom = 0), floatingTop)

        // 3) Top-right corner tie-breaker: distTop == distRight -> top wins over right
        val cornerTie = computeEffectiveCutoutEdgeInsets(
            composeSafeInsets = CutoutEdgeInsetsPx.ZERO,
            ignoringVisibilityInsets = CutoutEdgeInsetsPx.ZERO,
            rootSafeInsets = CutoutEdgeInsetsPx.ZERO,
            displaySafeInsets = CutoutEdgeInsetsPx.ZERO,
            boundingRectsInWindow = listOf(CutoutBoundsPx(left = 900, top = 40, right = 960, bottom = 100)),
            windowWidthPx = 1000,
            windowHeightPx = 1800,
            density = 2f,
        )
        assertEquals(CutoutEdgeInsetsPx(left = 0, top = 100, right = 0, bottom = 0), cornerTie)

        // 4) Left-edge landscape hole-punch -> attaches to left
        val leftPunch = computeEffectiveCutoutEdgeInsets(
            composeSafeInsets = CutoutEdgeInsetsPx.ZERO,
            ignoringVisibilityInsets = CutoutEdgeInsetsPx.ZERO,
            rootSafeInsets = CutoutEdgeInsetsPx.ZERO,
            displaySafeInsets = CutoutEdgeInsetsPx.ZERO,
            boundingRectsInWindow = listOf(CutoutBoundsPx(left = 30, top = 400, right = 100, bottom = 470)),
            windowWidthPx = 2184,
            windowHeightPx = 1968,
            density = 3f,
        )
        assertEquals(CutoutEdgeInsetsPx(left = 100, top = 0, right = 0, bottom = 0), leftPunch)

        // 5) Right-edge & bottom-edge hole-punches
        val rightAndBottom = computeEffectiveCutoutEdgeInsets(
            composeSafeInsets = CutoutEdgeInsetsPx.ZERO,
            ignoringVisibilityInsets = CutoutEdgeInsetsPx.ZERO,
            rootSafeInsets = CutoutEdgeInsetsPx.ZERO,
            displaySafeInsets = CutoutEdgeInsetsPx.ZERO,
            boundingRectsInWindow = listOf(
                CutoutBoundsPx(left = 1900, top = 500, right = 1950, bottom = 550),
                CutoutBoundsPx(left = 900, top = 2100, right = 950, bottom = 2150),
            ),
            windowWidthPx = 2000,
            windowHeightPx = 2200,
            density = 3f,
        )
        assertEquals(CutoutEdgeInsetsPx(left = 0, top = 0, right = 100, bottom = 100), rightAndBottom)

        // 6) Oversized rect (>25% width or height) and deep interior rect (>maxEdgeAttachmentPx) are ignored
        val ignoredRects = computeEffectiveCutoutEdgeInsets(
            composeSafeInsets = CutoutEdgeInsetsPx.ZERO,
            ignoringVisibilityInsets = CutoutEdgeInsetsPx.ZERO,
            rootSafeInsets = CutoutEdgeInsetsPx.ZERO,
            displaySafeInsets = CutoutEdgeInsetsPx.ZERO,
            boundingRectsInWindow = listOf(
                CutoutBoundsPx(left = 10, top = 10, right = 400, bottom = 80), // width 390 > 25% of 1000
                CutoutBoundsPx(left = 400, top = 400, right = 460, bottom = 460), // too far from all edges
            ),
            windowWidthPx = 1000,
            windowHeightPx = 1000,
            density = 2f,
        )
        assertEquals(CutoutEdgeInsetsPx.ZERO, ignoredRects)
    }

    @Test
    fun `mergeHighWaterCutoutSnapshot retains insets, rects, and path flag across transient drops at same size`() {
        val rect = CutoutBoundsPx(1400, 24, 1480, 104)
        val cached = DisplayCutoutSnapshot(
            composeSafeInsets = CutoutEdgeInsetsPx(top = 104),
            ignoringVisibilityInsets = CutoutEdgeInsetsPx(top = 104),
            rootSafeInsets = CutoutEdgeInsetsPx(top = 104),
            displaySafeInsets = CutoutEdgeInsetsPx.ZERO,
            boundingRectsInWindow = listOf(rect),
            hasCutoutPath = true,
            windowWidthPx = 1968,
            windowHeightPx = 2184,
            density = 3f,
            effectiveEdgeInsets = CutoutEdgeInsetsPx(top = 104, right = 20),
        )
        val transientEmpty = DisplayCutoutSnapshot(
            composeSafeInsets = CutoutEdgeInsetsPx.ZERO,
            ignoringVisibilityInsets = CutoutEdgeInsetsPx.ZERO,
            rootSafeInsets = CutoutEdgeInsetsPx.ZERO,
            displaySafeInsets = CutoutEdgeInsetsPx.ZERO,
            boundingRectsInWindow = emptyList(),
            hasCutoutPath = false,
            windowWidthPx = 1968,
            windowHeightPx = 2184,
            density = 3f,
            effectiveEdgeInsets = CutoutEdgeInsetsPx(left = 10, top = 0, right = 0, bottom = 0),
        )

        val merged = mergeHighWaterCutoutSnapshot(transientEmpty, cached)
        assertEquals(CutoutEdgeInsetsPx(left = 10, top = 104, right = 20, bottom = 0), merged.effectiveEdgeInsets)
        assertEquals(listOf(rect), merged.boundingRectsInWindow)
        assertTrue(merged.hasCutoutPath)

        // Different window dimensions do not reuse cached rects or insets
        val resized = transientEmpty.copy(windowWidthPx = 984, windowHeightPx = 2184)
        val afterResize = mergeHighWaterCutoutSnapshot(resized, cached)
        assertEquals(resized, afterResize)
    }

    @Test
    fun `formatCutoutDiagnosticsSummary renders all required fields in Locale US`() {
        val snapshot = DisplayCutoutSnapshot(
            composeSafeInsets = CutoutEdgeInsetsPx(0, 104, 0, 0),
            ignoringVisibilityInsets = CutoutEdgeInsetsPx(0, 104, 0, 0),
            rootSafeInsets = CutoutEdgeInsetsPx(0, 104, 0, 0),
            displaySafeInsets = CutoutEdgeInsetsPx.ZERO,
            boundingRectsInWindow = listOf(CutoutBoundsPx(1400, 24, 1480, 104)),
            hasCutoutPath = true,
            windowWidthPx = 1968,
            windowHeightPx = 2184,
            density = 3.0f,
            effectiveEdgeInsets = CutoutEdgeInsetsPx(0, 104, 0, 0),
        )

        val summary = formatCutoutDiagnosticsSummary(snapshot)
        assertTrue(summary.contains("Window: 656\u00D7728 dp (1968\u00D72184 px @ 3.00x)"))
        assertTrue(summary.contains("Compose: 0,104,0,0 px | InsetsIgnoringVisibility: 0,104,0,0 px"))
        assertTrue(summary.contains("Root: 0,104,0,0 px | Display: 0,0,0,0 px"))
        assertTrue(summary.contains("cutoutPath: yes"))
        assertTrue(summary.contains("Effective: 0,35,0,0 dp (0,104,0,0 px)"))
    }
}
