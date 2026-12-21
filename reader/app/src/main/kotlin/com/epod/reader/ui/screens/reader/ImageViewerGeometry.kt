package com.epod.reader.ui.screens

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class ImageViewerZoomMode(val label: String) {
    FIT("Fit"),
    FIT_WIDTH("Width"),
    ZOOM_2X("2\u00D7"),
}

internal data class ImageTileSpec(
    val rowIndex: Int,
    val colIndex: Int,
    val srcLeft: Int,
    val srcTop: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val hasOverlapFromPrevious: Boolean = false,
    val overlapFractionFromPrevious: Float = 0f,
)

internal data class ImageViewerTileGrid(
    val zoomMode: ImageViewerZoomMode,
    val rotated90: Boolean,
    val rowCount: Int,
    val colCount: Int,
    val tiles: List<List<ImageTileSpec>>,
    val availableModes: List<ImageViewerZoomMode>,
)

internal const val IMAGE_VIEWER_TALL_ASPECT_THRESHOLD = 1.8f
internal const val IMAGE_VIEWER_MAX_ROWS = 60
internal const val IMAGE_VIEWER_MAX_COLS = 16
internal const val IMAGE_VIEWER_OVERLAP_FRACTION = 0.10f
internal const val IMAGE_VIEWER_GUTTER_SEARCH_START_FRACTION = 0.82f

internal fun resolveDefaultZoomMode(
    intrinsicWidth: Int,
    intrinsicHeight: Int,
    rotated90: Boolean,
): ImageViewerZoomMode {
    if (intrinsicWidth <= 0 || intrinsicHeight <= 0) return ImageViewerZoomMode.FIT
    val effW = if (rotated90) intrinsicHeight else intrinsicWidth
    val effH = if (rotated90) intrinsicWidth else intrinsicHeight
    return if (effH.toFloat() / effW.toFloat() >= IMAGE_VIEWER_TALL_ASPECT_THRESHOLD) {
        ImageViewerZoomMode.FIT_WIDTH
    } else {
        ImageViewerZoomMode.FIT
    }
}

internal fun buildImageViewerTileGrid(
    intrinsicWidth: Int,
    intrinsicHeight: Int,
    viewportWidthPx: Int,
    viewportHeightPx: Int,
    zoomMode: ImageViewerZoomMode,
    rotated90: Boolean,
    gutterLookup: ((minSrcY: Int, maxSrcY: Int, preferredSrcY: Int) -> Int?)? = null,
): ImageViewerTileGrid {
    val safeW = intrinsicWidth.coerceAtLeast(1)
    val safeH = intrinsicHeight.coerceAtLeast(1)
    val vpW = viewportWidthPx.coerceAtLeast(1)
    val vpH = viewportHeightPx.coerceAtLeast(1)
    val effW = if (rotated90) safeH else safeW
    val effH = if (rotated90) safeW else safeH

    val fitScale = minOf(vpW.toFloat() / effW.toFloat(), vpH.toFloat() / effH.toFloat())
    val fitWidthScale = vpW.toFloat() / effW.toFloat()
    val isTall = effH.toFloat() / effW.toFloat() >= IMAGE_VIEWER_TALL_ASPECT_THRESHOLD
    val hasDistinctFitWidth = isTall || fitWidthScale > fitScale * 1.05f
    val availableModes = if (hasDistinctFitWidth) {
        listOf(ImageViewerZoomMode.FIT, ImageViewerZoomMode.FIT_WIDTH, ImageViewerZoomMode.ZOOM_2X)
    } else {
        listOf(ImageViewerZoomMode.FIT, ImageViewerZoomMode.ZOOM_2X)
    }

    if (zoomMode == ImageViewerZoomMode.FIT) {
        val tile = ImageTileSpec(
            rowIndex = 0,
            colIndex = 0,
            srcLeft = 0,
            srcTop = 0,
            srcWidth = safeW,
            srcHeight = safeH,
            hasOverlapFromPrevious = false,
        )
        return ImageViewerTileGrid(
            zoomMode = zoomMode,
            rotated90 = rotated90,
            rowCount = 1,
            colCount = 1,
            tiles = listOf(listOf(tile)),
            availableModes = availableModes,
        )
    }

    if (zoomMode == ImageViewerZoomMode.FIT_WIDTH) {
        val pixelsPerOrientedPx = vpW.toFloat() / effW.toFloat()
        val idealSpanY = floor(vpH.toFloat() / pixelsPerOrientedPx).toInt().coerceAtLeast(1)
        if (idealSpanY >= effH) {
            val single = ImageTileSpec(
                rowIndex = 0,
                colIndex = 0,
                srcLeft = 0,
                srcTop = 0,
                srcWidth = safeW,
                srcHeight = safeH,
                hasOverlapFromPrevious = false,
            )
            return ImageViewerTileGrid(
                zoomMode = zoomMode,
                rotated90 = rotated90,
                rowCount = 1,
                colCount = 1,
                tiles = listOf(listOf(single)),
                availableModes = availableModes,
            )
        }

        data class OrientedYBand(
            val top: Int,
            val bottom: Int,
            val hasOverlap: Boolean,
            val overlapFraction: Float,
        )
        val yBands = ArrayList<OrientedYBand>()
        var oyStart = 0
        var prevOyEnd = 0
        var prevOverlapped = false
        fun computeOverlapFraction(curStart: Int, curEnd: Int): Float =
            if (prevOverlapped && curEnd > curStart && prevOyEnd > curStart) {
                ((prevOyEnd - curStart).toFloat() / (curEnd - curStart).toFloat()).coerceIn(0f, 0.9f)
            } else {
                0f
            }
        while (oyStart < effH) {
            val remaining = effH - oyStart
            if (remaining <= idealSpanY || yBands.size == IMAGE_VIEWER_MAX_ROWS - 1) {
                yBands.add(
                    OrientedYBand(
                        top = oyStart,
                        bottom = effH,
                        hasOverlap = prevOverlapped,
                        overlapFraction = computeOverlapFraction(oyStart, effH),
                    ),
                )
                break
            }
            val idealEnd = (oyStart + idealSpanY).coerceAtMost(effH)
            val gutterY = if (!rotated90 && gutterLookup != null) {
                val minSearchY = (oyStart + (idealSpanY * IMAGE_VIEWER_GUTTER_SEARCH_START_FRACTION).roundToInt())
                    .coerceIn(oyStart + 1, idealEnd)
                if (minSearchY < idealEnd) {
                    gutterLookup(minSearchY, idealEnd, idealEnd)
                        ?.takeIf { it in (oyStart + 1)..idealEnd }
                } else {
                    null
                }
            } else {
                null
            }
            if (gutterY != null) {
                yBands.add(
                    OrientedYBand(
                        top = oyStart,
                        bottom = gutterY,
                        hasOverlap = prevOverlapped,
                        overlapFraction = computeOverlapFraction(oyStart, gutterY),
                    ),
                )
                prevOyEnd = gutterY
                oyStart = gutterY
                prevOverlapped = false
            } else {
                yBands.add(
                    OrientedYBand(
                        top = oyStart,
                        bottom = idealEnd,
                        hasOverlap = prevOverlapped,
                        overlapFraction = computeOverlapFraction(oyStart, idealEnd),
                    ),
                )
                prevOyEnd = idealEnd
                val overlap = (idealSpanY * IMAGE_VIEWER_OVERLAP_FRACTION).roundToInt().coerceAtLeast(1)
                oyStart = (idealEnd - overlap).coerceAtLeast(oyStart + 1)
                prevOverlapped = true
            }
        }

        val tiles = yBands.mapIndexed { rowIdx, band ->
            listOf(
                mapOrientedRectToSourceTile(
                    rowIndex = rowIdx,
                    colIndex = 0,
                    oxLeft = 0,
                    oxRight = effW,
                    oyTop = band.top,
                    oyBottom = band.bottom,
                    srcImgW = safeW,
                    srcImgH = safeH,
                    rotated90 = rotated90,
                    hasOverlapFromPrevious = band.hasOverlap,
                    overlapFractionFromPrevious = band.overlapFraction,
                ),
            )
        }
        return ImageViewerTileGrid(
            zoomMode = zoomMode,
            rotated90 = rotated90,
            rowCount = tiles.size,
            colCount = 1,
            tiles = tiles,
            availableModes = availableModes,
        )
    }

    // ZOOM_2X: 2x relative to fit-width (for tall images) or fit-viewport (otherwise).
    val baseScale = if (isTall) fitWidthScale else fitScale
    val zoomScale = (baseScale * 2f).coerceAtLeast(0.0001f)
    val tileSpanX = floor(vpW.toFloat() / zoomScale).toInt().coerceAtLeast(1)
    val tileSpanY = floor(vpH.toFloat() / zoomScale).toInt().coerceAtLeast(1)

    val xSegments = partitionAxisWithOverlap(
        totalLen = effW,
        desiredSpan = tileSpanX,
        maxSegments = IMAGE_VIEWER_MAX_COLS,
        overlapFraction = IMAGE_VIEWER_OVERLAP_FRACTION,
    )
    val ySegments = partitionAxisWithOverlap(
        totalLen = effH,
        desiredSpan = tileSpanY,
        maxSegments = IMAGE_VIEWER_MAX_ROWS,
        overlapFraction = IMAGE_VIEWER_OVERLAP_FRACTION,
    )

    val tiles = ySegments.mapIndexed { rowIdx, (oyTop, oyBottom) ->
        val prevEnd = if (rowIdx > 0) ySegments[rowIdx - 1].second else 0
        val hasOverlap = rowIdx > 0 && prevEnd > oyTop
        val overlapFrac = if (hasOverlap && oyBottom > oyTop) {
            ((prevEnd - oyTop).toFloat() / (oyBottom - oyTop).toFloat()).coerceIn(0f, 0.9f)
        } else {
            0f
        }
        xSegments.mapIndexed { colIdx, (oxLeft, oxRight) ->
            mapOrientedRectToSourceTile(
                rowIndex = rowIdx,
                colIndex = colIdx,
                oxLeft = oxLeft,
                oxRight = oxRight,
                oyTop = oyTop,
                oyBottom = oyBottom,
                srcImgW = safeW,
                srcImgH = safeH,
                rotated90 = rotated90,
                hasOverlapFromPrevious = hasOverlap,
                overlapFractionFromPrevious = overlapFrac,
            )
        }
    }

    return ImageViewerTileGrid(
        zoomMode = zoomMode,
        rotated90 = rotated90,
        rowCount = tiles.size,
        colCount = xSegments.size,
        tiles = tiles,
        availableModes = availableModes,
    )
}

internal fun buildContinuousScrollImageStrips(
    intrinsicWidth: Int,
    intrinsicHeight: Int,
    rotated90: Boolean,
    maxStripSrcPx: Int = 1600,
): List<ImageTileSpec> {
    val safeW = intrinsicWidth.coerceAtLeast(1)
    val safeH = intrinsicHeight.coerceAtLeast(1)
    val effW = if (rotated90) safeH else safeW
    val effH = if (rotated90) safeW else safeH
    val step = maxStripSrcPx.coerceAtLeast(64)

    val strips = ArrayList<ImageTileSpec>()
    var oyStart = 0
    var rowIdx = 0
    while (oyStart < effH) {
        val oyEnd = (oyStart + step).coerceAtMost(effH)
        strips.add(
            mapOrientedRectToSourceTile(
                rowIndex = rowIdx,
                colIndex = 0,
                oxLeft = 0,
                oxRight = effW,
                oyTop = oyStart,
                oyBottom = oyEnd,
                srcImgW = safeW,
                srcImgH = safeH,
                rotated90 = rotated90,
                hasOverlapFromPrevious = false,
            ),
        )
        oyStart = oyEnd
        rowIdx++
    }
    return strips
}

private fun partitionAxisWithOverlap(
    totalLen: Int,
    desiredSpan: Int,
    maxSegments: Int,
    overlapFraction: Float,
): List<Pair<Int, Int>> {
    if (totalLen <= 0) return listOf(0 to 0)
    if (desiredSpan >= totalLen || maxSegments <= 1) return listOf(0 to totalLen)

    val targetOverlap = (desiredSpan * overlapFraction).roundToInt()
        .coerceIn(1, (desiredSpan / 2).coerceAtLeast(1))
    val rawStride = (desiredSpan - targetOverlap).coerceAtLeast(1)
    val rawCount = ceil((totalLen - targetOverlap).toDouble() / rawStride.toDouble())
        .toInt()
        .coerceAtLeast(2)
    val count = rawCount.coerceAtMost(maxSegments)
    val minSpanForOverlap = ceil((totalLen + (count - 1).toLong() * targetOverlap).toDouble() / count.toDouble())
        .toInt()
    val effSpan = maxOf(desiredSpan, minSpanForOverlap).coerceAtMost(totalLen)
    if (effSpan >= totalLen) return listOf(0 to totalLen)

    return List(count) { i ->
        val start = ((i.toLong() * (totalLen - effSpan)) / (count - 1)).toInt()
        val end = (start + effSpan).coerceAtMost(totalLen)
        start to end
    }
}

/**
 * Maps an oriented rectangle `[oxLeft, oxRight) x [oyTop, oyBottom)` back to source image
 * coordinates. For 90° clockwise rotation:
 * - oriented top (`oy = 0`) comes from source left (`sx = 0`)
 * - oriented bottom (`oy = srcImgW`) comes from source right (`sx = srcImgW`)
 * - oriented left (`ox = 0`) comes from source bottom (`sy = srcImgH`)
 * - oriented right (`ox = srcImgH`) comes from source top (`sy = 0`)
 */
private fun mapOrientedRectToSourceTile(
    rowIndex: Int,
    colIndex: Int,
    oxLeft: Int,
    oxRight: Int,
    oyTop: Int,
    oyBottom: Int,
    srcImgW: Int,
    srcImgH: Int,
    rotated90: Boolean,
    hasOverlapFromPrevious: Boolean,
    overlapFractionFromPrevious: Float = 0f,
): ImageTileSpec {
    return if (!rotated90) {
        val left = oxLeft.coerceIn(0, (srcImgW - 1).coerceAtLeast(0))
        val top = oyTop.coerceIn(0, (srcImgH - 1).coerceAtLeast(0))
        val width = (oxRight - left).coerceIn(1, (srcImgW - left).coerceAtLeast(1))
        val height = (oyBottom - top).coerceIn(1, (srcImgH - top).coerceAtLeast(1))
        ImageTileSpec(
            rowIndex = rowIndex,
            colIndex = colIndex,
            srcLeft = left,
            srcTop = top,
            srcWidth = width,
            srcHeight = height,
            hasOverlapFromPrevious = hasOverlapFromPrevious,
            overlapFractionFromPrevious = overlapFractionFromPrevious,
        )
    } else {
        val left = oyTop.coerceIn(0, (srcImgW - 1).coerceAtLeast(0))
        val right = oyBottom.coerceIn(left + 1, srcImgW)
        val top = (srcImgH - oxRight).coerceIn(0, (srcImgH - 1).coerceAtLeast(0))
        val bottom = (srcImgH - oxLeft).coerceIn(top + 1, srcImgH)
        ImageTileSpec(
            rowIndex = rowIndex,
            colIndex = colIndex,
            srcLeft = left,
            srcTop = top,
            srcWidth = (right - left).coerceAtLeast(1),
            srcHeight = (bottom - top).coerceAtLeast(1),
            hasOverlapFromPrevious = hasOverlapFromPrevious,
            overlapFractionFromPrevious = overlapFractionFromPrevious,
        )
    }
}
