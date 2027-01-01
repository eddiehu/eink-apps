package com.epod.eink.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.CutoutEdgeInsetsPx

const val EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP = 600f
const val EINK_EXPANDED_MIN_EDGE_GUTTER_DP = 36f
const val EINK_EXPANDED_SHEET_HORIZONTAL_PADDING_DP = 28f
const val EINK_EXPANDED_SHEET_VERTICAL_PADDING_DP = 16f
const val EINK_EXPANDED_BUTTON_SPACING_DP = 12f
const val EINK_EXPANDED_SECTION_SPACING_DP = 14f
const val EINK_EXPANDED_COLUMN_GAP_DP = 28f
const val EINK_EXPANDED_BAR_VERTICAL_PADDING_DP = 10f
const val EINK_EXPANDED_BAR_MIN_HEIGHT_DP = 52f

fun isExpandedEInkViewport(
    smallestScreenWidthDp: Float,
    viewportWidthDp: Float = smallestScreenWidthDp,
    isKompaktPreview: Boolean = false,
    expandedMinSmallestWidthDp: Float = EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP,
): Boolean {
    if (isKompaktPreview || !smallestScreenWidthDp.isFinite() || !viewportWidthDp.isFinite()) return false
    val safeThreshold = expandedMinSmallestWidthDp.takeIf { it.isFinite() && it > 0f }
        ?: EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP
    return smallestScreenWidthDp >= safeThreshold && viewportWidthDp >= safeThreshold
}

@Immutable
data class ResponsiveUiSpacing(
    val isExpanded: Boolean,
    val barHorizontalPaddingDp: Dp,
    val barVerticalPaddingDp: Dp,
    val barMinHeightDp: Dp,
    val buttonSpacingDp: Dp,
    val sheetHorizontalPaddingDp: Dp,
    val sheetVerticalPaddingDp: Dp,
    val sectionSpacingDp: Dp,
    val columnGapDp: Dp,
)

fun computeResponsiveUiSpacing(
    smallestScreenWidthDp: Float,
    viewportWidthDp: Float = smallestScreenWidthDp,
    isKompaktPreview: Boolean = false,
    expandedMinSmallestWidthDp: Float = EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP,
): ResponsiveUiSpacing {
    val expanded = isExpandedEInkViewport(
        smallestScreenWidthDp = smallestScreenWidthDp,
        viewportWidthDp = viewportWidthDp,
        isKompaktPreview = isKompaktPreview,
        expandedMinSmallestWidthDp = expandedMinSmallestWidthDp,
    )
    return if (expanded) {
        ResponsiveUiSpacing(
            isExpanded = true,
            barHorizontalPaddingDp = EINK_EXPANDED_SHEET_HORIZONTAL_PADDING_DP.dp,
            barVerticalPaddingDp = EINK_EXPANDED_BAR_VERTICAL_PADDING_DP.dp,
            barMinHeightDp = EINK_EXPANDED_BAR_MIN_HEIGHT_DP.dp,
            buttonSpacingDp = EINK_EXPANDED_BUTTON_SPACING_DP.dp,
            sheetHorizontalPaddingDp = EINK_EXPANDED_SHEET_HORIZONTAL_PADDING_DP.dp,
            sheetVerticalPaddingDp = EINK_EXPANDED_SHEET_VERTICAL_PADDING_DP.dp,
            sectionSpacingDp = EINK_EXPANDED_SECTION_SPACING_DP.dp,
            columnGapDp = EINK_EXPANDED_COLUMN_GAP_DP.dp,
        )
    } else {
        ResponsiveUiSpacing(
            isExpanded = false,
            barHorizontalPaddingDp = 10.dp,
            barVerticalPaddingDp = 7.dp,
            barMinHeightDp = 46.dp,
            buttonSpacingDp = 8.dp,
            sheetHorizontalPaddingDp = 12.dp,
            sheetVerticalPaddingDp = 10.dp,
            sectionSpacingDp = 10.dp,
            columnGapDp = 14.dp,
        )
    }
}

@Composable
fun rememberResponsiveUiSpacing(
    viewportWidthDp: Dp = Dp.Unspecified,
    expandedMinSmallestWidthDp: Float = EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP,
): ResponsiveUiSpacing {
    val configuration = LocalConfiguration.current
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val smallestScreenWidthDp = minOf(configuration.screenWidthDp, configuration.screenHeightDp).toFloat()
    val safeViewportWidthDp = if (viewportWidthDp != Dp.Unspecified && viewportWidthDp.value.isFinite() && viewportWidthDp.value > 0f) {
        viewportWidthDp.value
    } else {
        configuration.screenWidthDp.toFloat()
    }
    return remember(
        smallestScreenWidthDp,
        safeViewportWidthDp,
        isKompaktPreview,
        expandedMinSmallestWidthDp,
    ) {
        computeResponsiveUiSpacing(
            smallestScreenWidthDp = smallestScreenWidthDp,
            viewportWidthDp = safeViewportWidthDp,
            isKompaktPreview = isKompaktPreview,
            expandedMinSmallestWidthDp = expandedMinSmallestWidthDp,
        )
    }
}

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

@Immutable
data class ResponsiveScreenPadding(
    val topBarHorizontalDp: Dp,
    val rowHorizontalDp: Dp,
    val expandedOuterHorizontalDp: Dp = 0.dp,
)

fun computeResponsiveScreenPadding(
    viewportWidthDp: Float,
    smallestScreenWidthDp: Float,
    appliedHorizontalCutoutDp: Float = 0f,
    isKompaktPreview: Boolean = false,
    baseRowPaddingDp: Float = 12f,
    expandedMinSmallestWidthDp: Float = EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP,
): ResponsiveScreenPadding {
    val expandedOuterDp = computeExpandedOuterHorizontalPaddingDp(
        smallestScreenWidthDp = smallestScreenWidthDp,
        appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        isKompaktPreview = isKompaktPreview,
        expandedMinSmallestWidthDp = expandedMinSmallestWidthDp,
    )
    return ResponsiveScreenPadding(
        topBarHorizontalDp = computeResponsiveTopBarHorizontalPaddingDp(
            viewportWidthDp = viewportWidthDp,
            smallestScreenWidthDp = smallestScreenWidthDp,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            isKompaktPreview = isKompaktPreview,
            expandedMinSmallestWidthDp = expandedMinSmallestWidthDp,
        ).dp,
        rowHorizontalDp = computeResponsiveRowHorizontalPaddingDp(
            smallestScreenWidthDp = smallestScreenWidthDp,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            isKompaktPreview = isKompaktPreview,
            baseRowPaddingDp = baseRowPaddingDp,
            expandedMinSmallestWidthDp = expandedMinSmallestWidthDp,
        ).dp,
        expandedOuterHorizontalDp = expandedOuterDp.dp,
    )
}

@Composable
fun rememberResponsiveScreenPadding(
    viewportWidthDp: Dp,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    baseRowPaddingDp: Dp = 12.dp,
    expandedMinSmallestWidthDp: Float = EINK_EXPANDED_MIN_SMALLEST_WIDTH_DP,
): ResponsiveScreenPadding {
    val configuration = LocalConfiguration.current
    val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
    val smallestScreenWidthDp = minOf(configuration.screenWidthDp, configuration.screenHeightDp).toFloat()
    val safeViewportWidthDp = viewportWidthDp.value.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeCutoutDp = appliedHorizontalCutoutDp.value.takeIf { it.isFinite() } ?: 0f
    val safeBaseRowDp = baseRowPaddingDp.value.takeIf { it.isFinite() } ?: 12f
    return remember(
        safeViewportWidthDp,
        smallestScreenWidthDp,
        safeCutoutDp,
        isKompaktPreview,
        safeBaseRowDp,
        expandedMinSmallestWidthDp,
    ) {
        computeResponsiveScreenPadding(
            viewportWidthDp = safeViewportWidthDp,
            smallestScreenWidthDp = smallestScreenWidthDp,
            appliedHorizontalCutoutDp = safeCutoutDp,
            isKompaktPreview = isKompaktPreview,
            baseRowPaddingDp = safeBaseRowDp,
            expandedMinSmallestWidthDp = expandedMinSmallestWidthDp,
        )
    }
}
