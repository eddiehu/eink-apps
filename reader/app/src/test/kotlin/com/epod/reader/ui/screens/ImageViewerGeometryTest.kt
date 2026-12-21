package com.epod.reader.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageViewerGeometryTest {

    @Test
    fun resolveDefaultZoomMode_picksFitWidthForTallAndFitForNormalIncludingRotation() {
        // Standard tall comic (aspect 2.5 >= 1.8) -> FIT_WIDTH
        assertEquals(
            ImageViewerZoomMode.FIT_WIDTH,
            resolveDefaultZoomMode(intrinsicWidth = 400, intrinsicHeight = 1000, rotated90 = false),
        )
        // Normal portrait/square/landscape (< 1.8) -> FIT
        assertEquals(
            ImageViewerZoomMode.FIT,
            resolveDefaultZoomMode(intrinsicWidth = 800, intrinsicHeight = 600, rotated90 = false),
        )
        assertEquals(
            ImageViewerZoomMode.FIT,
            resolveDefaultZoomMode(intrinsicWidth = 400, intrinsicHeight = 600, rotated90 = false),
        )
        // Wide strip rotated 90 deg becomes tall (400 x 2000) -> FIT_WIDTH
        assertEquals(
            ImageViewerZoomMode.FIT_WIDTH,
            resolveDefaultZoomMode(intrinsicWidth = 2000, intrinsicHeight = 400, rotated90 = true),
        )
        // Tall strip rotated 90 deg becomes wide (1000 x 400) -> FIT
        assertEquals(
            ImageViewerZoomMode.FIT,
            resolveDefaultZoomMode(intrinsicWidth = 400, intrinsicHeight = 1000, rotated90 = true),
        )
    }

    @Test
    fun buildImageViewerTileGrid_fitModeProducesSingleFullImageTile() {
        val grid = buildImageViewerTileGrid(
            intrinsicWidth = 1200,
            intrinsicHeight = 800,
            viewportWidthPx = 460,
            viewportHeightPx = 640,
            zoomMode = ImageViewerZoomMode.FIT,
            rotated90 = false,
        )
        assertEquals(1, grid.rowCount)
        assertEquals(1, grid.colCount)
        val tile = grid.tiles[0][0]
        assertEquals(0, tile.srcLeft)
        assertEquals(0, tile.srcTop)
        assertEquals(1200, tile.srcWidth)
        assertEquals(800, tile.srcHeight)
        assertFalse(tile.hasOverlapFromPrevious)
        assertEquals(listOf(ImageViewerZoomMode.FIT, ImageViewerZoomMode.ZOOM_2X), grid.availableModes)
    }

    @Test
    fun buildImageViewerTileGrid_fitWidthHonorsGutterSnappingAndOverlapFallback() {
        // 400x2000 image in 400x600 viewport -> idealSpanY = 600
        // Gutter in bottom 18% of first strip [492..600]: say 540
        val snappedGrid = buildImageViewerTileGrid(
            intrinsicWidth = 400,
            intrinsicHeight = 2000,
            viewportWidthPx = 400,
            viewportHeightPx = 600,
            zoomMode = ImageViewerZoomMode.FIT_WIDTH,
            rotated90 = false,
            gutterLookup = { minY, maxY, _ ->
                if (540 in minY..maxY) 540 else null
            },
        )
        assertEquals(1, snappedGrid.colCount)
        assertTrue(snappedGrid.rowCount >= 4)
        assertEquals(0, snappedGrid.tiles[0][0].srcTop)
        assertEquals(540, snappedGrid.tiles[0][0].srcHeight)
        assertFalse(snappedGrid.tiles[0][0].hasOverlapFromPrevious)
        // Next tile starts cleanly at gutter 540 with no overlap
        assertEquals(540, snappedGrid.tiles[1][0].srcTop)
        assertFalse(snappedGrid.tiles[1][0].hasOverlapFromPrevious)

        // Without gutter, falls back to ~10% overlap (60px) -> strip 1 starts at 540 with overlap=true
        val overlapGrid = buildImageViewerTileGrid(
            intrinsicWidth = 400,
            intrinsicHeight = 2000,
            viewportWidthPx = 400,
            viewportHeightPx = 600,
            zoomMode = ImageViewerZoomMode.FIT_WIDTH,
            rotated90 = false,
            gutterLookup = { _, _, _ -> null },
        )
        assertEquals(1, overlapGrid.colCount)
        assertEquals(0, overlapGrid.tiles[0][0].srcTop)
        assertEquals(600, overlapGrid.tiles[0][0].srcHeight)
        assertEquals(540, overlapGrid.tiles[1][0].srcTop)
        assertTrue(overlapGrid.tiles[1][0].hasOverlapFromPrevious)
        assertEquals(60f / 600f, overlapGrid.tiles[1][0].overlapFractionFromPrevious, 1e-4f)
        // Final shorter strip computes exact overlap fraction > 0.10f (srcTop=1620, prevEnd=1680 -> overlap=60 out of 380)
        val lastOverlapTile = overlapGrid.tiles.last()[0]
        assertTrue(lastOverlapTile.hasOverlapFromPrevious)
        val prevTile = overlapGrid.tiles[overlapGrid.rowCount - 2][0]
        val expectedLastFrac = ((prevTile.srcTop + prevTile.srcHeight - lastOverlapTile.srcTop).toFloat() /
            lastOverlapTile.srcHeight.toFloat()).coerceIn(0f, 0.9f)
        assertEquals(expectedLastFrac, lastOverlapTile.overlapFractionFromPrevious, 1e-4f)
        assertTrue("Short final strip overlap fraction should exceed 0.10f", lastOverlapTile.overlapFractionFromPrevious > 0.12f)
    }

    @Test
    fun buildImageViewerTileGrid_zoom2xCoversFullAreaWithOverlapAndNoGaps() {
        val grid = buildImageViewerTileGrid(
            intrinsicWidth = 1000,
            intrinsicHeight = 1000,
            viewportWidthPx = 400,
            viewportHeightPx = 400,
            zoomMode = ImageViewerZoomMode.ZOOM_2X,
            rotated90 = false,
        )
        assertTrue(grid.rowCount >= 2)
        assertTrue(grid.colCount >= 2)

        // Check horizontal continuity & overlap across cols in row 0
        for (c in 0 until grid.colCount - 1) {
            val cur = grid.tiles[0][c]
            val next = grid.tiles[0][c + 1]
            assertTrue("Expected horizontal overlap between col $c and ${c + 1}", cur.srcLeft + cur.srcWidth > next.srcLeft)
        }
        // Check vertical continuity & overlap across rows in col 0
        for (r in 0 until grid.rowCount - 1) {
            val cur = grid.tiles[r][0]
            val next = grid.tiles[r + 1][0]
            assertTrue("Expected vertical overlap between row $r and ${r + 1}", cur.srcTop + cur.srcHeight > next.srcTop)
            assertTrue(next.hasOverlapFromPrevious)
            val expectedFrac = ((cur.srcTop + cur.srcHeight - next.srcTop).toFloat() / next.srcHeight.toFloat())
                .coerceIn(0f, 0.9f)
            assertEquals(expectedFrac, next.overlapFractionFromPrevious, 1e-4f)
        }
        assertEquals(0, grid.tiles.first().first().srcLeft)
        assertEquals(0, grid.tiles.first().first().srcTop)
        val lastTile = grid.tiles.last().last()
        assertEquals(1000, lastTile.srcLeft + lastTile.srcWidth)
        assertEquals(1000, lastTile.srcTop + lastTile.srcHeight)
    }

    @Test
    fun buildImageViewerTileGrid_rotated90CwMapsAllFourOrientedCornersAccurately() {
        // Source 1000x400 rotated 90 deg CW -> oriented 400x1000
        // For 90 deg CW:
        // - oriented top-left (0,0) <- source bottom-left (srcLeft = 0, srcBottom = 400)
        // - oriented top-right (400,0) <- source top-left (srcLeft = 0, srcTop = 0)
        // - oriented bottom-left (0,1000) <- source bottom-right (srcRight = 1000, srcBottom = 400)
        // - oriented bottom-right (400,1000) <- source top-right (srcRight = 1000, srcTop = 0)
        val grid = buildImageViewerTileGrid(
            intrinsicWidth = 1000,
            intrinsicHeight = 400,
            viewportWidthPx = 400,
            viewportHeightPx = 500,
            zoomMode = ImageViewerZoomMode.ZOOM_2X,
            rotated90 = true,
        )
        assertTrue(grid.rotated90)
        assertTrue(grid.colCount >= 2)
        assertTrue(grid.rowCount >= 2)

        val topLeft = grid.tiles.first().first()
        val topRight = grid.tiles.first().last()
        val bottomLeft = grid.tiles.last().first()
        val bottomRight = grid.tiles.last().last()

        assertEquals(0, topLeft.srcLeft)
        assertEquals(400, topLeft.srcTop + topLeft.srcHeight)

        assertEquals(0, topRight.srcLeft)
        assertEquals(0, topRight.srcTop)

        assertEquals(1000, bottomLeft.srcLeft + bottomLeft.srcWidth)
        assertEquals(400, bottomLeft.srcTop + bottomLeft.srcHeight)

        assertEquals(1000, bottomRight.srcLeft + bottomRight.srcWidth)
        assertEquals(0, bottomRight.srcTop)

        // FIT_WIDTH while rotated 90 deg on 2000x400 wide strip slices along source X (0..2000)
        val fitWidthRotated = buildImageViewerTileGrid(
            intrinsicWidth = 2000,
            intrinsicHeight = 400,
            viewportWidthPx = 400,
            viewportHeightPx = 600,
            zoomMode = ImageViewerZoomMode.FIT_WIDTH,
            rotated90 = true,
        )
        assertEquals(1, fitWidthRotated.colCount)
        assertTrue(fitWidthRotated.rowCount >= 3)
        assertEquals(0, fitWidthRotated.tiles.first()[0].srcLeft)
        assertEquals(0, fitWidthRotated.tiles.first()[0].srcTop)
        assertEquals(400, fitWidthRotated.tiles.first()[0].srcHeight)
        val lastRotatedStrip = fitWidthRotated.tiles.last()[0]
        assertEquals(2000, lastRotatedStrip.srcLeft + lastRotatedStrip.srcWidth)
        assertEquals(400, lastRotatedStrip.srcHeight)
    }

    @Test
    fun buildContinuousScrollImageStrips_slicesContiguouslyWithoutOverlap() {
        val strips = buildContinuousScrollImageStrips(
            intrinsicWidth = 800,
            intrinsicHeight = 5000,
            rotated90 = false,
            maxStripSrcPx = 1600,
        )
        assertEquals(4, strips.size)
        assertEquals(ImageTileSpec(0, 0, 0, 0, 800, 1600, false), strips[0])
        assertEquals(ImageTileSpec(1, 0, 0, 1600, 800, 1600, false), strips[1])
        assertEquals(ImageTileSpec(2, 0, 0, 3200, 800, 1600, false), strips[2])
        assertEquals(ImageTileSpec(3, 0, 0, 4800, 800, 200, false), strips[3])
    }
}
