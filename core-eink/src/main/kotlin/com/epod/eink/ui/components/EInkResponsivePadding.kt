package com.epod.eink.ui.components

import com.epod.eink.system.CutoutEdgeInsetsPx

const val EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP = 600f
const val EINK_EXPANDED_MIN_EDGE_GUTTER_DP = 36f

data class NonImmersiveCutoutInsetsPx(
    val horizontalPx: Int,
    val topPx: Int,
    val bottomPx: Int,
)

/**
 * Computes symmetric horizontal and non-zero top/bottom cutout paddings with a safety buffer for
 * non-immersive top-level app shells.
 */
fun computeNonImmersiveCutoutInsetsPx(
    effectiveEdgeInsets: CutoutEdgeInsetsPx,
    bufferPx: Int,
): NonImmersiveCutoutInsetsPx {
    val safeBuffer = bufferPx.coerceAtLeast(0)
    val maxHoriz = maxOf(effectiveEdgeInsets.left, effectiveEdgeInsets.right).coerceAtLeast(0)
    val top = effectiveEdgeInsets.top.coerceAtLeast(0)
    val bottom = effectiveEdgeInsets.bottom.coerceAtLeast(0)
    return NonImmersiveCutoutInsetsPx(
        horizontalPx = if (maxHoriz > 0) maxHoriz + safeBuffer else 0,
        topPx = if (top > 0) top + safeBuffer else 0,
        bottomPx = if (bottom > 0) bottom + safeBuffer else 0,
    )
}

/**
 * Computes the extra outer horizontal gutter for expanded screens (`smallestScreenWidthDp >= 600dp`),
 * subtracting any symmetric cutout padding already absorbed by the activity window shell.
 */
fun computeExpandedOuterHorizontalPaddingDp(
    smallestScreenWidthDp: Float,
    appliedHorizontalCutoutDp: Float = 0f,
    isKompaktPreview: Boolean = false,
    expandedMinSmallestWidthDp: Float = EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP,
): Float {
    if (isKompaktPreview || !smallestScreenWidthDp.isFinite()) return 0f
    val safeThreshold = expandedMinSmallestWidthDp.takeIf { it.isFinite() && it > 0f }
        ?: EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP
    if (smallestScreenWidthDp < safeThreshold) return 0f
    val safeCutout = (appliedHorizontalCutoutDp.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f)
    return (EINK_EXPANDED_MIN_EDGE_GUTTER_DP - safeCutout).coerceAtLeast(0f)
}

fun computeResponsiveRowHorizontalPaddingDp(
    smallestScreenWidthDp: Float,
    appliedHorizontalCutoutDp: Float = 0f,
    isKompaktPreview: Boolean = false,
    baseRowPaddingDp: Float = 12f,
    expandedMinSmallestWidthDp: Float = EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP,
): Float {
    val safeBase = (baseRowPaddingDp.takeIf { it.isFinite() } ?: 12f).coerceAtLeast(0f)
    return safeBase + computeExpandedOuterHorizontalPaddingDp(
        smallestScreenWidthDp = smallestScreenWidthDp,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        isKompaktPreview = isKompaktPreview,
        expandedMinSmallestWidthDp = expandedMinSmallestWidthDp,
    )
}

fun computeResponsiveTopBarHorizontalPaddingDp(
    viewportWidthDp: Float,
    smallestScreenWidthDp: Float,
    appliedHorizontalCutoutDp: Float = 0f,
    isKompaktPreview: Boolean = false,
    expandedMinSmallestWidthDp: Float = EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP,
): Float {
    val safeViewportW = viewportWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val baseDp = if (isKompaktPreview || safeViewportW < 360f) 10f else 12f
    return baseDp + computeExpandedOuterHorizontalPaddingDp(
        smallestScreenWidthDp = smallestScreenWidthDp,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        isKompaktPreview = isKompaktPreview,
        expandedMinSmallestWidthDp = expandedMinSmallestWidthDp,
    )
}
