package com.epod.eink.system

import android.graphics.Matrix
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.Display
import android.view.DisplayCutout
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.annotation.DoNotInline
import androidx.annotation.RequiresApi
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

enum class CutoutOverlayMode(
    val storageKey: String,
    val label: String,
) {
    OFF("OFF", "Off"),
    CUTOUT("CUTOUT", "Render Cutout"),
    DEBUG("DEBUG", "Debug Bounds");

    companion object {
        fun fromStorageKey(value: String?): CutoutOverlayMode {
            val normalized = value?.trim()?.uppercase(Locale.US) ?: return OFF
            return entries.firstOrNull {
                it.storageKey == normalized || it.name == normalized
            } ?: OFF
        }
    }
}

data class CutoutBoundsPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int
        get() = (right - left).coerceAtLeast(0)

    val height: Int
        get() = (bottom - top).coerceAtLeast(0)

    val isEmpty: Boolean
        get() = width <= 0 || height <= 0

    fun offset(dx: Int, dy: Int): CutoutBoundsPx =
        CutoutBoundsPx(
            left = left + dx,
            top = top + dy,
            right = right + dx,
            bottom = bottom + dy,
        )

    fun clipTo(maxWidth: Int, maxHeight: Int): CutoutBoundsPx? {
        if (maxWidth <= 0 || maxHeight <= 0) return null
        val clippedLeft = left.coerceIn(0, maxWidth)
        val clippedTop = top.coerceIn(0, maxHeight)
        val clippedRight = right.coerceIn(0, maxWidth)
        val clippedBottom = bottom.coerceIn(0, maxHeight)
        if (clippedRight <= clippedLeft || clippedBottom <= clippedTop) return null
        return CutoutBoundsPx(
            left = clippedLeft,
            top = clippedTop,
            right = clippedRight,
            bottom = clippedBottom,
        )
    }
}

data class CutoutEdgeInsetsPx(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
) {
    fun maxWith(other: CutoutEdgeInsetsPx): CutoutEdgeInsetsPx =
        CutoutEdgeInsetsPx(
            left = maxOf(0, left, other.left),
            top = maxOf(0, top, other.top),
            right = maxOf(0, right, other.right),
            bottom = maxOf(0, bottom, other.bottom),
        )

    companion object {
        val ZERO = CutoutEdgeInsetsPx()
    }
}

data class DisplayCutoutSnapshot(
    val composeSafeInsets: CutoutEdgeInsetsPx,
    val ignoringVisibilityInsets: CutoutEdgeInsetsPx,
    val rootSafeInsets: CutoutEdgeInsetsPx,
    val displaySafeInsets: CutoutEdgeInsetsPx,
    val boundingRectsInWindow: List<CutoutBoundsPx>,
    val hasCutoutPath: Boolean,
    val windowWidthPx: Int,
    val windowHeightPx: Int,
    val density: Float,
    val effectiveEdgeInsets: CutoutEdgeInsetsPx,
)

data class DisplayCutoutProbeResult(
    val snapshot: DisplayCutoutSnapshot,
    val windowCutoutPaths: List<Path>,
)

fun translateDisplayCutoutRectToWindow(
    displayRect: CutoutBoundsPx,
    viewLeftOnScreenPx: Int,
    viewTopOnScreenPx: Int,
    windowWidthPx: Int,
    windowHeightPx: Int,
): CutoutBoundsPx? =
    displayRect
        .offset(-viewLeftOnScreenPx, -viewTopOnScreenPx)
        .clipTo(windowWidthPx, windowHeightPx)

fun computeEffectiveCutoutEdgeInsets(
    composeSafeInsets: CutoutEdgeInsetsPx,
    ignoringVisibilityInsets: CutoutEdgeInsetsPx,
    rootSafeInsets: CutoutEdgeInsetsPx,
    displaySafeInsets: CutoutEdgeInsetsPx,
    boundingRectsInWindow: List<CutoutBoundsPx>,
    windowWidthPx: Int,
    windowHeightPx: Int,
    density: Float,
): CutoutEdgeInsetsPx {
    var left = maxOf(
        0,
        composeSafeInsets.left,
        ignoringVisibilityInsets.left,
        rootSafeInsets.left,
        displaySafeInsets.left,
    )
    var top = maxOf(
        0,
        composeSafeInsets.top,
        ignoringVisibilityInsets.top,
        rootSafeInsets.top,
        displaySafeInsets.top,
    )
    var right = maxOf(
        0,
        composeSafeInsets.right,
        ignoringVisibilityInsets.right,
        rootSafeInsets.right,
        displaySafeInsets.right,
    )
    var bottom = maxOf(
        0,
        composeSafeInsets.bottom,
        ignoringVisibilityInsets.bottom,
        rootSafeInsets.bottom,
        displaySafeInsets.bottom,
    )

    if (windowWidthPx > 0 && windowHeightPx > 0) {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val maxEdgeAttachmentPx = minOf(
            (96f * safeDensity).roundToInt(),
            (minOf(windowWidthPx, windowHeightPx) * 0.18f).roundToInt(),
        ).coerceAtLeast(1)

        for (rawRect in boundingRectsInWindow) {
            val rect = rawRect.clipTo(windowWidthPx, windowHeightPx) ?: continue
            if (rect.width > windowWidthPx * 0.25f || rect.height > windowHeightPx * 0.25f) {
                continue
            }
            val distLeft = rect.left
            val distTop = rect.top
            val distRight = windowWidthPx - rect.right
            val distBottom = windowHeightPx - rect.bottom
            val minDist = minOf(distLeft, distTop, distRight, distBottom)
            if (minDist <= maxEdgeAttachmentPx) {
                when {
                    minDist == distTop -> top = maxOf(top, rect.bottom)
                    minDist == distBottom -> bottom = maxOf(bottom, windowHeightPx - rect.top)
                    minDist == distLeft -> left = maxOf(left, rect.right)
                    else -> right = maxOf(right, windowWidthPx - rect.left)
                }
            }
        }
    }

    return CutoutEdgeInsetsPx(
        left = left,
        top = top,
        right = right,
        bottom = bottom,
    )
}

fun mergeHighWaterCutoutSnapshot(
    current: DisplayCutoutSnapshot,
    cached: DisplayCutoutSnapshot?,
): DisplayCutoutSnapshot {
    if (cached == null) return current
    val dimensionsMatch = cached.windowWidthPx == current.windowWidthPx &&
        cached.windowHeightPx == current.windowHeightPx
    if (!dimensionsMatch) return current

    val mergedEffective = current.effectiveEdgeInsets.maxWith(cached.effectiveEdgeInsets)
    val mergedRects = current.boundingRectsInWindow.ifEmpty { cached.boundingRectsInWindow }
    val mergedHasPath = current.hasCutoutPath || cached.hasCutoutPath

    return current.copy(
        boundingRectsInWindow = mergedRects,
        hasCutoutPath = mergedHasPath,
        effectiveEdgeInsets = mergedEffective,
    )
}

fun formatCutoutDiagnosticsSummary(snapshot: DisplayCutoutSnapshot): String {
    val safeDensity = snapshot.density.takeIf { it.isFinite() && it > 0f } ?: 1f
    val winWDp = (snapshot.windowWidthPx / safeDensity).roundToInt()
    val winHDp = (snapshot.windowHeightPx / safeDensity).roundToInt()

    fun formatInsetsPx(insets: CutoutEdgeInsetsPx): String =
        String.format(
            Locale.US,
            "%d,%d,%d,%d",
            insets.left,
            insets.top,
            insets.right,
            insets.bottom,
        )

    fun formatInsetsDp(insets: CutoutEdgeInsetsPx): String =
        String.format(
            Locale.US,
            "%d,%d,%d,%d",
            (insets.left / safeDensity).roundToInt(),
            (insets.top / safeDensity).roundToInt(),
            (insets.right / safeDensity).roundToInt(),
            (insets.bottom / safeDensity).roundToInt(),
        )

    val rectsPart = if (snapshot.boundingRectsInWindow.isEmpty()) {
        "none"
    } else {
        snapshot.boundingRectsInWindow.joinToString("; ") { r ->
            val xDp = (r.left / safeDensity).roundToInt()
            val yDp = (r.top / safeDensity).roundToInt()
            val wDp = (r.width / safeDensity).roundToInt()
            val hDp = (r.height / safeDensity).roundToInt()
            String.format(
                Locale.US,
                "%d,%d %d\u00D7%d dp (%d,%d %d\u00D7%d px)",
                xDp,
                yDp,
                wDp,
                hDp,
                r.left,
                r.top,
                r.width,
                r.height,
            )
        }
    }

    return buildString {
        append(
            String.format(
                Locale.US,
                "Window: %d\u00D7%d dp (%d\u00D7%d px @ %.2fx)",
                winWDp,
                winHDp,
                snapshot.windowWidthPx,
                snapshot.windowHeightPx,
                safeDensity,
            ),
        )
        append('\n')
        append(
            String.format(
                Locale.US,
                "Compose: %s px | InsetsIgnoringVisibility: %s px",
                formatInsetsPx(snapshot.composeSafeInsets),
                formatInsetsPx(snapshot.ignoringVisibilityInsets),
            ),
        )
        append('\n')
        append(
            String.format(
                Locale.US,
                "Root: %s px | Display: %s px",
                formatInsetsPx(snapshot.rootSafeInsets),
                formatInsetsPx(snapshot.displaySafeInsets),
            ),
        )
        append('\n')
        append(
            String.format(
                Locale.US,
                "Rects (%d, cutoutPath: %s): %s",
                snapshot.boundingRectsInWindow.size,
                if (snapshot.hasCutoutPath) "yes" else "no",
                rectsPart,
            ),
        )
        append('\n')
        append(
            String.format(
                Locale.US,
                "Effective: %s dp (%s px)",
                formatInsetsDp(snapshot.effectiveEdgeInsets),
                formatInsetsPx(snapshot.effectiveEdgeInsets),
            ),
        )
    }
}

fun filterDisplaySafeInsetsToWindow(
    rawSafeInsets: CutoutEdgeInsetsPx,
    windowClippedRectsFromDisplay: List<CutoutBoundsPx>,
    viewLeftOnScreenPx: Int,
    viewTopOnScreenPx: Int,
    windowWidthPx: Int,
    windowHeightPx: Int,
    displayLeftPx: Int,
    displayTopPx: Int,
    displayRightPx: Int,
    displayBottomPx: Int,
): CutoutEdgeInsetsPx {
    if (windowWidthPx <= 0 || windowHeightPx <= 0 || windowClippedRectsFromDisplay.isEmpty()) {
        return CutoutEdgeInsetsPx.ZERO
    }
    val safeLeft = rawSafeInsets.left.coerceAtLeast(0)
    val safeTop = rawSafeInsets.top.coerceAtLeast(0)
    val safeRight = rawSafeInsets.right.coerceAtLeast(0)
    val safeBottom = rawSafeInsets.bottom.coerceAtLeast(0)
    return CutoutEdgeInsetsPx(
        left = if (
            safeLeft > 0 &&
            abs(viewLeftOnScreenPx - displayLeftPx) <= 2 &&
            windowClippedRectsFromDisplay.any { it.left < safeLeft }
        ) {
            safeLeft
        } else {
            0
        },
        top = if (
            safeTop > 0 &&
            abs(viewTopOnScreenPx - displayTopPx) <= 2 &&
            windowClippedRectsFromDisplay.any { it.top < safeTop }
        ) {
            safeTop
        } else {
            0
        },
        right = if (
            safeRight > 0 &&
            abs((viewLeftOnScreenPx + windowWidthPx) - displayRightPx) <= 2 &&
            windowClippedRectsFromDisplay.any { it.right > windowWidthPx - safeRight }
        ) {
            safeRight
        } else {
            0
        },
        bottom = if (
            safeBottom > 0 &&
            abs((viewTopOnScreenPx + windowHeightPx) - displayBottomPx) <= 2 &&
            windowClippedRectsFromDisplay.any { it.bottom > windowHeightPx - safeBottom }
        ) {
            safeBottom
        } else {
            0
        },
    )
}

fun probeDisplayCutout(
    view: View,
    composeSafeInsets: CutoutEdgeInsetsPx,
    density: Float,
): DisplayCutoutProbeResult {
    val windowWidthPx = view.width.coerceAtLeast(0)
    val windowHeightPx = view.height.coerceAtLeast(0)
    val viewLoc = IntArray(2)
    view.getLocationOnScreen(viewLoc)
    val viewLeftOnScreenPx = viewLoc[0]
    val viewTopOnScreenPx = viewLoc[1]

    val rootLoc = IntArray(2)
    view.rootView.getLocationOnScreen(rootLoc)
    val rootToViewDx = rootLoc[0] - viewLeftOnScreenPx
    val rootToViewDy = rootLoc[1] - viewTopOnScreenPx

    val collectedRects = mutableListOf<CutoutBoundsPx>()
    val collectedPaths = mutableListOf<Path>()
    var hasCutoutPath = false

    fun collectCutoutSource(
        cutout: DisplayCutout?,
        dx: Int,
        dy: Int,
    ): List<CutoutBoundsPx> {
        if (cutout == null) return emptyList()
        val rawBoundingRects = cutout.boundingRects
        val sourceRects = mutableListOf<CutoutBoundsPx>()
        for (r in rawBoundingRects) {
            CutoutBoundsPx(r.left, r.top, r.right, r.bottom)
                .offset(dx, dy)
                .clipTo(windowWidthPx, windowHeightPx)
                ?.let { sourceRects.add(it) }
        }
        collectedRects.addAll(sourceRects)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val path = Api31CutoutPathHelper.getCutoutPath(cutout)
            if (path != null && !path.isEmpty) {
                hasCutoutPath = true
                val transformed = Path(path)
                if (dx != 0 || dy != 0) {
                    val matrix = Matrix()
                    matrix.postTranslate(dx.toFloat(), dy.toFloat())
                    transformed.transform(matrix)
                }
                val boundsF = RectF()
                transformed.computeBounds(boundsF, true)
                val pathBounds = CutoutBoundsPx(
                    left = floor(boundsF.left).toInt(),
                    top = floor(boundsF.top).toInt(),
                    right = ceil(boundsF.right).toInt(),
                    bottom = ceil(boundsF.bottom).toInt(),
                ).clipTo(windowWidthPx, windowHeightPx)
                if (pathBounds != null) {
                    if (sourceRects.isEmpty() && rawBoundingRects.isEmpty()) {
                        collectedRects.add(pathBounds)
                        sourceRects.add(pathBounds)
                    }
                    if (collectedPaths.isEmpty()) {
                        collectedPaths.add(transformed)
                    }
                }
            }
        }
        return sourceRects
    }

    // 1) Root WindowInsets DisplayCutout
    val rootCutout = view.rootWindowInsets?.displayCutout
    val rootSafeInsets = if (rootCutout != null) {
        collectCutoutSource(rootCutout, rootToViewDx, rootToViewDy)
        CutoutEdgeInsetsPx(
            left = rootCutout.safeInsetLeft.coerceAtLeast(0),
            top = rootCutout.safeInsetTop.coerceAtLeast(0),
            right = rootCutout.safeInsetRight.coerceAtLeast(0),
            bottom = rootCutout.safeInsetBottom.coerceAtLeast(0),
        )
    } else {
        CutoutEdgeInsetsPx.ZERO
    }

    // 2) API 30+ WindowMetrics.currentWindowMetrics (prefer window-scoped path before Display fallback)
    val ignoringVisibilityInsets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val metricsProbe = Api30WindowMetricsCutoutHelper.probeCurrentWindowMetrics(view)
        if (metricsProbe != null) {
            val wmDx = metricsProbe.bounds.left - viewLeftOnScreenPx
            val wmDy = metricsProbe.bounds.top - viewTopOnScreenPx
            collectCutoutSource(metricsProbe.cutout, wmDx, wmDy)
            metricsProbe.ignoringVisibilityInsets
        } else {
            CutoutEdgeInsetsPx.ZERO
        }
    } else {
        CutoutEdgeInsetsPx.ZERO
    }

    // 3) API 29+ Display.cutout (physical display cutout; filter safe insets by intersecting rects)
    val displaySafeInsets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val displayCutout = Api29DisplayCutoutHelper.getDisplayCutout(view)
        if (displayCutout != null) {
            val displayRectsInWindow = collectCutoutSource(
                cutout = displayCutout,
                dx = -viewLeftOnScreenPx,
                dy = -viewTopOnScreenPx,
            )
            val displayBounds = getDisplayBoundsPx(view)
            if (displayBounds != null) {
                filterDisplaySafeInsetsToWindow(
                    rawSafeInsets = CutoutEdgeInsetsPx(
                        left = displayCutout.safeInsetLeft,
                        top = displayCutout.safeInsetTop,
                        right = displayCutout.safeInsetRight,
                        bottom = displayCutout.safeInsetBottom,
                    ),
                    windowClippedRectsFromDisplay = displayRectsInWindow,
                    viewLeftOnScreenPx = viewLeftOnScreenPx,
                    viewTopOnScreenPx = viewTopOnScreenPx,
                    windowWidthPx = windowWidthPx,
                    windowHeightPx = windowHeightPx,
                    displayLeftPx = displayBounds.left,
                    displayTopPx = displayBounds.top,
                    displayRightPx = displayBounds.right,
                    displayBottomPx = displayBounds.bottom,
                )
            } else {
                CutoutEdgeInsetsPx.ZERO
            }
        } else {
            CutoutEdgeInsetsPx.ZERO
        }
    } else {
        CutoutEdgeInsetsPx.ZERO
    }

    val dedupedRects = collectedRects.distinct()
    val effectiveEdgeInsets = computeEffectiveCutoutEdgeInsets(
        composeSafeInsets = composeSafeInsets,
        ignoringVisibilityInsets = ignoringVisibilityInsets,
        rootSafeInsets = rootSafeInsets,
        displaySafeInsets = displaySafeInsets,
        boundingRectsInWindow = dedupedRects,
        windowWidthPx = windowWidthPx,
        windowHeightPx = windowHeightPx,
        density = density,
    )

    val snapshot = DisplayCutoutSnapshot(
        composeSafeInsets = composeSafeInsets,
        ignoringVisibilityInsets = ignoringVisibilityInsets,
        rootSafeInsets = rootSafeInsets,
        displaySafeInsets = displaySafeInsets,
        boundingRectsInWindow = dedupedRects,
        hasCutoutPath = hasCutoutPath,
        windowWidthPx = windowWidthPx,
        windowHeightPx = windowHeightPx,
        density = density,
        effectiveEdgeInsets = effectiveEdgeInsets,
    )
    return DisplayCutoutProbeResult(
        snapshot = snapshot,
        windowCutoutPaths = collectedPaths,
    )
}

private fun getDisplayBoundsPx(view: View): Rect? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Api30WindowMetricsCutoutHelper.getMaximumWindowBounds(view)?.let { return it }
    }
    val display: Display = view.display ?: return null
    val size = Point()
    @Suppress("DEPRECATION")
    display.getRealSize(size)
    if (size.x <= 0 || size.y <= 0) return null
    return Rect(0, 0, size.x, size.y)
}

@RequiresApi(Build.VERSION_CODES.Q)
private object Api29DisplayCutoutHelper {
    @DoNotInline
    fun getDisplayCutout(view: View): DisplayCutout? = view.display?.cutout
}

@RequiresApi(Build.VERSION_CODES.R)
private object Api30WindowMetricsCutoutHelper {
    data class MetricsProbe(
        val bounds: Rect,
        val ignoringVisibilityInsets: CutoutEdgeInsetsPx,
        val cutout: DisplayCutout?,
    )

    @DoNotInline
    fun getMaximumWindowBounds(view: View): Rect? {
        val wm = view.context.getSystemService(WindowManager::class.java) ?: return null
        val bounds = wm.maximumWindowMetrics.bounds
        return if (bounds.width() > 0 && bounds.height() > 0) bounds else null
    }

    @DoNotInline
    fun probeCurrentWindowMetrics(view: View): MetricsProbe? {
        val wm = view.context.getSystemService(WindowManager::class.java) ?: return null
        val metrics = wm.currentWindowMetrics
        val windowInsets = metrics.windowInsets
        val insets = windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
        return MetricsProbe(
            bounds = metrics.bounds,
            ignoringVisibilityInsets = CutoutEdgeInsetsPx(
                left = insets.left.coerceAtLeast(0),
                top = insets.top.coerceAtLeast(0),
                right = insets.right.coerceAtLeast(0),
                bottom = insets.bottom.coerceAtLeast(0),
            ),
            cutout = windowInsets.displayCutout,
        )
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private object Api31CutoutPathHelper {
    @DoNotInline
    fun getCutoutPath(cutout: DisplayCutout): Path? = cutout.cutoutPath
}
