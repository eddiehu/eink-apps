package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.NightEInkColors
import kotlin.math.roundToInt

const val DEFAULT_PICKER_PAGE_SIZE = 5
const val DEFAULT_GRID_PICKER_PAGE_SIZE = 6
internal const val DEFAULT_SCROLLABLE_PICKER_VISIBLE_ROWS = 7
internal const val DEFAULT_SETTING_MIN_CONTROL_WIDTH_DP = 104f
internal const val DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP = 120f
private const val SELECT_BUTTON_CHROME_WIDTH_DP = 32f

internal fun computeScrollablePickerMaxHeightDp(
    rowMinHeightDp: Float,
    visibleRows: Int = DEFAULT_SCROLLABLE_PICKER_VISIBLE_ROWS,
): Float {
    val safeRowHeight = rowMinHeightDp.takeIf { it.isFinite() && it > 0f } ?: 36f
    val safeVisibleRows = visibleRows.coerceAtLeast(1)
    return (safeVisibleRows + 0.5f) * safeRowHeight + (safeVisibleRows - 1).coerceAtLeast(0)
}

internal fun computeInitialScrollablePickerRowIndex(
    selectedIndex: Int,
    itemCount: Int,
    columns: Int = 1,
    visibleRows: Int = DEFAULT_SCROLLABLE_PICKER_VISIBLE_ROWS,
): Int {
    if (itemCount <= 0 || selectedIndex <= 0) return 0
    val safeColumns = columns.coerceIn(1, 2)
    val safeVisibleRows = visibleRows.coerceAtLeast(1)
    val totalRows = ((itemCount - 1) / safeColumns) + 1
    if (totalRows <= safeVisibleRows) return 0
    val selectedRow = selectedIndex.coerceAtMost(itemCount - 1) / safeColumns
    if (selectedRow < safeVisibleRows) return 0
    val maxFirstRow = (totalRows - safeVisibleRows).coerceAtLeast(0)
    return (selectedRow - 1).coerceIn(0, maxFirstRow)
}

fun computePickerPageCount(
    itemCount: Int,
    pageSize: Int = DEFAULT_PICKER_PAGE_SIZE,
): Int {
    val safeSize = pageSize.coerceAtLeast(1)
    if (itemCount <= safeSize) return 1
    return ((itemCount - 1) / safeSize) + 1
}

fun computeInitialPickerPage(
    selectedIndex: Int,
    itemCount: Int,
    pageSize: Int = DEFAULT_PICKER_PAGE_SIZE,
): Int {
    val safeSize = pageSize.coerceAtLeast(1)
    val pageCount = computePickerPageCount(itemCount, safeSize)
    if (itemCount <= 0 || selectedIndex <= 0) return 0
    val clampedIndex = selectedIndex.coerceAtMost(itemCount - 1)
    return (clampedIndex / safeSize).coerceIn(0, pageCount - 1)
}

fun shouldStackSettingRow(
    availableWidthDp: Float,
    fontScale: Float,
): Boolean {
    val safeWidth = availableWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    return safeWidth < 276f || (safeWidth < 360f && safeScale >= 1.35f)
}

fun computeSettingControlWidthDp(
    baseWidthDp: Float,
    fontScale: Float = 1f,
): Float {
    val safeBase = baseWidthDp.takeIf { it.isFinite() && it > 0f } ?: DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceIn(1f, 1.35f)
    if (safeScale <= 1f || safeBase <= SELECT_BUTTON_CHROME_WIDTH_DP) return safeBase
    return SELECT_BUTTON_CHROME_WIDTH_DP + (safeBase - SELECT_BUTTON_CHROME_WIDTH_DP) * safeScale
}

fun resolveLauncherIconSwatchColors(style: LauncherIconStyle): EInkColors = when (style) {
    LauncherIconStyle.WHITE -> DayEInkColors
    LauncherIconStyle.LIGHT -> LightColorTheme.LIGHT_GRAY.colors
    LauncherIconStyle.BLACK -> NightEInkColors
    LauncherIconStyle.DARK -> DarkColorTheme.DARK_GRAY.colors
    LauncherIconStyle.NAVY -> DarkColorTheme.NAVY.colors
    LauncherIconStyle.RED -> EInkColors(
        background = Color(0xFFD83529),
        ink = Color(0xFFFFFFFF),
        isNightMode = true,
    )
    LauncherIconStyle.GREEN -> EInkColors(
        background = Color(0xFF004225),
        ink = Color(0xFFEFECE4),
        isNightMode = true,
    )
    LauncherIconStyle.BLUE -> EInkColors(
        background = Color(0xFF2864AD),
        ink = Color(0xFFFFFFFF),
        isNightMode = true,
    )
}

data class EInkPickerItem(
    val key: String,
    val label: String,
    val textStyleOverride: TextStyle? = null,
    val leadingContent: (@Composable (Color) -> Unit)? = null,
    val trailingSampleText: String? = null,
)

data class EInkActivePicker(
    val id: String,
    val title: String,
    val items: List<EInkPickerItem>,
    val selectedIndex: Int,
    val columns: Int = 1,
    val pageSize: Int = if (columns > 1) DEFAULT_GRID_PICKER_PAGE_SIZE else DEFAULT_PICKER_PAGE_SIZE,
    val minWidthDp: Float? = null,
    val onSelectIndex: (Int) -> Unit,
)

data class EInkAnchorRectPx(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

data class AnchoredDropdownPlacementPx(
    val xPx: Int,
    val yPx: Int,
    val opensUpward: Boolean,
)

private fun Float.finiteOrZero(): Float = if (isFinite()) coerceAtLeast(0f) else 0f

fun computeMinimumDropdownInkWidthDp(
    anchorWidthDp: Float,
    columns: Int = 1,
    hasTrailingSample: Boolean = false,
    minWidthDp: Float? = null,
): Float {
    val safeAnchor = anchorWidthDp.takeIf { it.isFinite() && it > 0f } ?: DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP
    val safeMinWidth = minWidthDp?.takeIf { it.isFinite() && it > 0f } ?: 0f
    val floorDp = when {
        columns > 1 -> 248f
        hasTrailingSample -> 180f
        else -> 128f
    }
    return maxOf(safeAnchor, floorDp, safeMinWidth)
}

internal fun computeDropdownOuterWidthPx(
    hostWidthPx: Int,
    targetInkWidthDp: Float,
    density: Float,
    haloPx: Float,
    edgeMarginPx: Float,
): Int {
    val safeHostWidth = hostWidthPx.coerceAtLeast(1)
    val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
    val safeInkDp = targetInkWidthDp.takeIf { it.isFinite() && it > 0f } ?: DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP
    val safeHalo = haloPx.finiteOrZero()
    val safeMargin = edgeMarginPx.finiteOrZero()
    val maxAllowedOuterWidthPx = (
        safeHostWidth - (2f * safeMargin - 2f * safeHalo).coerceAtLeast(0f)
        ).roundToInt().coerceIn(1, safeHostWidth)
    return (safeInkDp * safeDensity + 2f * safeHalo)
        .roundToInt()
        .coerceIn(1, maxAllowedOuterWidthPx)
}

fun computeAnchoredDropdownPlacement(
    hostWidthPx: Float,
    hostHeightPx: Float,
    anchor: EInkAnchorRectPx?,
    outerMenuWidthPx: Float,
    outerMenuHeightPx: Float,
    haloPx: Float,
    verticalGapPx: Float,
    edgeMarginPx: Float,
): AnchoredDropdownPlacementPx {
    val safeHostW = hostWidthPx.finiteOrZero()
    val safeHostH = hostHeightPx.finiteOrZero()
    val safeOuterW = outerMenuWidthPx.finiteOrZero()
    val safeOuterH = outerMenuHeightPx.finiteOrZero()
    val safeHalo = haloPx.finiteOrZero()
    val safeGap = verticalGapPx.finiteOrZero()
    val safeMargin = edgeMarginPx.finiteOrZero()

    val validAnchor = anchor?.takeIf {
        it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite()
    }
    if (validAnchor == null) {
        val maxX = (safeHostW - safeOuterW).coerceAtLeast(0f)
        val x = ((safeHostW - safeOuterW) / 2f).coerceIn(0f, maxX).roundToInt()
        val maxY = (safeHostH - safeOuterH).coerceAtLeast(0f)
        val minY = safeMargin.coerceAtMost(maxY)
        val y = (safeHostH - safeMargin - safeOuterH).coerceIn(minY, maxY).roundToInt()
        return AnchoredDropdownPlacementPx(xPx = x, yPx = y, opensUpward = false)
    }

    val inkMenuWidth = (safeOuterW - 2f * safeHalo).coerceAtLeast(0f)
    val inkMenuHeight = (safeOuterH - 2f * safeHalo).coerceAtLeast(0f)

    val rawInkLeft = validAnchor.right - inkMenuWidth
    val minInkLeft = safeMargin
    val maxInkLeft = (safeHostW - safeMargin - inkMenuWidth).coerceAtLeast(minInkLeft)
    val clampedInkLeft = rawInkLeft.coerceIn(minInkLeft, maxInkLeft)
    val outerX = (clampedInkLeft - safeHalo).roundToInt()

    val belowInkTop = validAnchor.bottom + safeGap
    val aboveInkTop = validAnchor.top - safeGap - inkMenuHeight
    val spaceBelow = (safeHostH - safeMargin) - belowInkTop
    val spaceAbove = (validAnchor.top - safeGap) - safeMargin
    val opensUpward = spaceBelow < inkMenuHeight && spaceAbove > spaceBelow
    val rawInkTop = if (opensUpward) aboveInkTop else belowInkTop
    val minInkTop = safeMargin
    val maxInkTop = (safeHostH - safeMargin - inkMenuHeight).coerceAtLeast(minInkTop)
    val clampedInkTop = rawInkTop.coerceIn(minInkTop, maxInkTop)
    val outerY = (clampedInkTop - safeHalo).roundToInt()

    return AnchoredDropdownPlacementPx(
        xPx = outerX,
        yPx = outerY,
        opensUpward = opensUpward,
    )
}

@Stable
class EInkPickerState {
    var activePicker by mutableStateOf<EInkActivePicker?>(null)
        private set

    private var hostCoordinates: LayoutCoordinates? = null
    private val anchorCoordinates = mutableMapOf<String, LayoutCoordinates>()

    internal fun updateHostCoordinates(coords: LayoutCoordinates) {
        hostCoordinates = coords
    }

    internal fun registerAnchor(pickerId: String, coords: LayoutCoordinates) {
        anchorCoordinates[pickerId] = coords
    }

    internal fun unregisterAnchor(pickerId: String, coords: LayoutCoordinates) {
        if (anchorCoordinates[pickerId] === coords) {
            anchorCoordinates.remove(pickerId)
        }
    }

    internal fun resolveAnchorRectInHostPx(pickerId: String): EInkAnchorRectPx? {
        val host = hostCoordinates?.takeIf { it.isAttached } ?: return null
        val anchor = anchorCoordinates[pickerId]?.takeIf { it.isAttached } ?: return null
        val topLeft = host.localPositionOf(anchor, Offset.Zero)
        return EInkAnchorRectPx(
            left = topLeft.x,
            top = topLeft.y,
            right = topLeft.x + anchor.size.width,
            bottom = topLeft.y + anchor.size.height,
        )
    }

    fun open(picker: EInkActivePicker) {
        activePicker = picker
    }

    fun toggle(picker: EInkActivePicker) {
        if (activePicker?.id == picker.id) {
            activePicker = null
        } else {
            activePicker = picker
        }
    }

    fun dismiss() {
        activePicker = null
    }
}

@Composable
fun rememberEInkPickerState(): EInkPickerState = remember { EInkPickerState() }

val LocalEInkPickerState = compositionLocalOf<EInkPickerState?> { null }

@Composable
fun ThemeColorSwatch(
    swatchColors: EInkColors,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val shape = RoundedCornerShape(3.dp)
    Box(
        modifier = (if (modifier === Modifier) Modifier.size(14.dp) else modifier)
            .clip(shape)
            .background(swatchColors.background, shape)
            .border(width = 1.5.dp, color = colors.ink, shape = shape),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(4.dp)
                .background(swatchColors.ink),
        )
    }
}

@Composable
fun LauncherIconStyleSwatch(
    style: LauncherIconStyle,
    modifier: Modifier = Modifier,
) {
    ThemeColorSwatch(
        swatchColors = resolveLauncherIconSwatchColors(style),
        modifier = modifier,
    )
}

@Composable
fun Modifier.eInkPickerAnchor(pickerId: String?): Modifier {
    if (pickerId == null) return this
    val pickerState = LocalEInkPickerState.current
    var lastCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    DisposableEffect(pickerState, pickerId) {
        onDispose {
            lastCoords?.let { pickerState?.unregisterAnchor(pickerId, it) }
        }
    }
    return this.onGloballyPositioned { coords ->
        lastCoords = coords
        pickerState?.registerAnchor(pickerId, coords)
    }
}

@Composable
fun EInkSelectButton(
    selectedLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isOpen: Boolean = false,
    trailingChevronSideways: Boolean = false,
    minHeight: Dp = 36.dp,
    textStyle: TextStyle = EInkTypography.button,
    leadingContent: (@Composable (Color) -> Unit)? = null,
    contentDescription: String? = null,
    pickerId: String? = null,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val borderColor = if (isOpen) colors.accent else colors.border
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = EInkButtonShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .eInkPickerAnchor(pickerId)
            .defaultMinSize(minHeight = minHeight)
            .then(shadowModifier)
            .clip(EInkButtonShape)
            .background(if (style.isTonal) colors.surfaceElevated else colors.surface, EInkButtonShape)
            .border(width = style.controlBorderWidth, color = borderColor, shape = EInkButtonShape)
            .eInkClickable(
                role = Role.Button,
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 5.dp),
        contentAlignment = Alignment.CenterStart,
        propagateMinConstraints = true,
    ) {
        Layout(
            content = {
                Row(
                    modifier = Modifier.padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    leadingContent?.invoke(colors.ink)
                    BasicText(
                        text = selectedLabel,
                        style = textStyle.copy(color = colors.ink),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (trailingChevronSideways) {
                    ChevronGlyph(
                        color = colors.inkSecondary,
                        directionLeft = false,
                        modifier = Modifier.size(12.dp),
                    )
                } else {
                    VerticalChevronGlyph(
                        color = colors.inkSecondary,
                        directionDown = !isOpen,
                        modifier = Modifier.size(12.dp),
                    )
                }
            },
        ) { measurables, constraints ->
            val chevronPlaceable = measurables[1].measure(constraints.copy(minWidth = 0, minHeight = 0))
            val maxLeadingWidth = if (constraints.hasBoundedWidth) {
                (constraints.maxWidth - chevronPlaceable.width).coerceAtLeast(0)
            } else {
                Constraints.Infinity
            }
            val leadingPlaceable = measurables[0].measure(
                constraints.copy(minWidth = 0, maxWidth = maxLeadingWidth, minHeight = 0),
            )
            val contentWidth = leadingPlaceable.width + chevronPlaceable.width
            val layoutWidth = contentWidth.coerceIn(
                constraints.minWidth,
                if (constraints.hasBoundedWidth) constraints.maxWidth else contentWidth,
            )
            val layoutHeight = maxOf(leadingPlaceable.height, chevronPlaceable.height, constraints.minHeight)
            layout(layoutWidth, layoutHeight) {
                val leadingY = (layoutHeight - leadingPlaceable.height) / 2
                val chevronY = (layoutHeight - chevronPlaceable.height) / 2
                leadingPlaceable.placeRelative(0, leadingY)
                chevronPlaceable.placeRelative(layoutWidth - chevronPlaceable.width, chevronY)
            }
        }
    }
}

@Composable
fun EInkSettingRow(
    title: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    minControlWidth: Dp = DEFAULT_SETTING_MIN_CONTROL_WIDTH_DP.dp,
    maxControlWidth: Dp = DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP.dp,
    control: @Composable (isStacked: Boolean) -> Unit,
) {
    val colors = EInkTheme.colors
    val labelColor = if (enabled) colors.ink else colors.inkDisabled
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = modifier) {
        val isStacked = shouldStackSettingRow(
            availableWidthDp = maxWidth.value,
            fontScale = fontScale,
        )
        if (!isStacked) {
            val effectiveMinWidth = computeSettingControlWidthDp(minControlWidth.value, fontScale).dp
            val effectiveMaxWidth = computeSettingControlWidthDp(maxControlWidth.value, fontScale).dp
                .coerceAtLeast(effectiveMinWidth)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BasicText(
                    text = title,
                    style = EInkTypography.sectionLabel.copy(color = labelColor),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier.widthIn(min = effectiveMinWidth, max = effectiveMaxWidth),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    control(false)
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicText(
                    text = title,
                    style = EInkTypography.sectionLabel.copy(color = labelColor),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(modifier = Modifier.fillMaxWidth()) {
                    control(true)
                }
            }
        }
    }
}

@Composable
fun EInkNavigationSettingRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    value: String? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
    minHeight: Dp = 36.dp,
    contentDescription: String? = null,
) {
    val colors = EInkTheme.colors
    val labelColor = if (enabled) colors.ink else colors.inkDisabled
    val secondaryColor = if (enabled) colors.inkSecondary else colors.inkDisabled
    val trimmedValue = value?.trim()?.takeIf { it.isNotEmpty() }
    val trimmedSubtitle = subtitle?.trim()?.takeIf { it.isNotEmpty() }
    val resolvedContentDescription = contentDescription?.takeIf { it.isNotBlank() }
        ?: if (trimmedValue != null) "$title: $trimmedValue" else title
    val fontScale = LocalDensity.current.fontScale

    BoxWithConstraints(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .eInkClickable(
                enabled = enabled,
                role = Role.Button,
                contentDescription = resolvedContentDescription,
                onClick = onClick,
            )
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val isStacked = shouldStackSettingRow(
            availableWidthDp = maxWidth.value,
            fontScale = fontScale,
        )
        if (!isStacked) {
            val maxValueWidth = (maxWidth * 0.56f).coerceAtLeast(80.dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    BasicText(
                        text = title,
                        style = EInkTypography.sectionLabel.copy(color = labelColor),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (trimmedSubtitle != null) {
                        BasicText(
                            text = trimmedSubtitle,
                            style = EInkTypography.caption.copy(color = secondaryColor),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    modifier = Modifier.widthIn(max = maxValueWidth),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (trimmedValue != null) {
                        BasicText(
                            text = trimmedValue,
                            style = EInkTypography.caption.copy(
                                color = secondaryColor,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    ChevronGlyph(
                        color = secondaryColor,
                        directionLeft = false,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    BasicText(
                        text = title,
                        style = EInkTypography.sectionLabel.copy(color = labelColor),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (trimmedValue != null) {
                        BasicText(
                            text = trimmedValue,
                            style = EInkTypography.caption.copy(
                                color = secondaryColor,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (trimmedSubtitle != null) {
                        BasicText(
                            text = trimmedSubtitle,
                            style = EInkTypography.caption.copy(color = secondaryColor),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                ChevronGlyph(
                    color = secondaryColor,
                    directionLeft = false,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

@Composable
fun <T> EInkDropdownSettingRow(
    pickerId: String,
    title: String,
    pickerTitle: String,
    options: List<T>,
    selectedOption: T,
    optionLabel: (T) -> String,
    onSelectOption: (T) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    minHeight: Dp = 36.dp,
    minControlWidth: Dp = DEFAULT_SETTING_MIN_CONTROL_WIDTH_DP.dp,
    maxControlWidth: Dp = DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP.dp,
    columns: Int = 1,
    pageSize: Int = if (columns > 1) DEFAULT_GRID_PICKER_PAGE_SIZE else DEFAULT_PICKER_PAGE_SIZE,
    optionKey: (T) -> String = { optionLabel(it) },
    selectedLeadingContent: (@Composable (T, Color) -> Unit)? = null,
    optionLeadingContent: (@Composable (T, Color) -> Unit)? = null,
    optionTextStyle: ((T) -> TextStyle?)? = null,
    optionTrailingSample: ((T) -> String?)? = null,
    fallbackLabel: String? = null,
) {
    val pickerState = LocalEInkPickerState.current
    val selectedIndex = options.indexOf(selectedOption)
    val selectedLabel = if (selectedIndex >= 0) {
        optionLabel(selectedOption)
    } else {
        fallbackLabel ?: optionLabel(selectedOption)
    }
    val isOpen = pickerState?.activePicker?.id == pickerId

    EInkSettingRow(
        title = title,
        modifier = modifier,
        minControlWidth = minControlWidth,
        maxControlWidth = maxControlWidth,
    ) {
        EInkSelectButton(
            selectedLabel = selectedLabel,
            isOpen = isOpen,
            minHeight = minHeight,
            pickerId = pickerId,
            leadingContent = if (selectedLeadingContent != null) {
                { fg -> selectedLeadingContent(selectedOption, fg) }
            } else {
                null
            },
            contentDescription = "$title: $selectedLabel",
            onClick = {
                val items = options.map { option ->
                    EInkPickerItem(
                        key = optionKey(option),
                        label = optionLabel(option),
                        textStyleOverride = optionTextStyle?.invoke(option),
                        leadingContent = if (optionLeadingContent != null) {
                            { fg -> optionLeadingContent(option, fg) }
                        } else {
                            null
                        },
                        trailingSampleText = optionTrailingSample?.invoke(option),
                    )
                }
                pickerState?.toggle(
                    EInkActivePicker(
                        id = pickerId,
                        title = pickerTitle,
                        items = items,
                        selectedIndex = selectedIndex,
                        columns = columns,
                        pageSize = pageSize,
                        onSelectIndex = { idx ->
                            options.getOrNull(idx)?.let(onSelectOption)
                        },
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
fun EInkPickerBody(
    items: List<EInkPickerItem>,
    selectedIndex: Int,
    onSelectIndex: (Int) -> Unit,
    columns: Int = 1,
    pageSize: Int = if (columns > 1) DEFAULT_GRID_PICKER_PAGE_SIZE else DEFAULT_PICKER_PAGE_SIZE,
    rowMinHeight: Dp = 42.dp,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val safeColumns = columns.coerceIn(1, 2)
    val itemKeys = remember(items) { items.map { it.key } }

    if (style.isTonal) {
        val maxListHeightDp = computeScrollablePickerMaxHeightDp(
            rowMinHeightDp = rowMinHeight.value,
        ).dp
        val initialRowIndex = computeInitialScrollablePickerRowIndex(
            selectedIndex = selectedIndex,
            itemCount = items.size,
            columns = safeColumns,
        )
        val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialRowIndex)
        LaunchedEffect(itemKeys, selectedIndex, safeColumns) {
            val targetRow = computeInitialScrollablePickerRowIndex(
                selectedIndex = selectedIndex,
                itemCount = items.size,
                columns = safeColumns,
            )
            listState.scrollToItem(targetRow)
        }
        if (safeColumns == 1) {
            LazyColumn(
                state = listState,
                modifier = modifier
                    .fillMaxWidth()
                    .heightIn(max = maxListHeightDp),
            ) {
                itemsIndexed(
                    items = items,
                    key = { index, item -> "${index}_${item.key}" },
                ) { index, item ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (index > 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(colors.divider),
                            )
                        }
                        EInkPickerOptionCell(
                            item = item,
                            isSelected = index == selectedIndex,
                            minHeight = rowMinHeight,
                            onClick = { onSelectIndex(index) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        } else {
            val pairedRows = remember(items) { items.chunked(2) }
            LazyColumn(
                state = listState,
                modifier = modifier
                    .fillMaxWidth()
                    .heightIn(max = maxListHeightDp),
            ) {
                itemsIndexed(
                    items = pairedRows,
                    key = { rowIdx, pair ->
                        val secondKey = pair.getOrNull(1)?.key.orEmpty()
                        "${rowIdx}_${pair[0].key}_$secondKey"
                    },
                ) { rowIdx, pair ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (rowIdx > 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(colors.divider),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min),
                        ) {
                            val leftIndex = rowIdx * 2
                            EInkPickerOptionCell(
                                item = pair[0],
                                isSelected = leftIndex == selectedIndex,
                                minHeight = rowMinHeight,
                                onClick = { onSelectIndex(leftIndex) },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .fillMaxHeight()
                                    .background(colors.divider),
                            )
                            if (pair.size > 1) {
                                val rightIndex = rowIdx * 2 + 1
                                EInkPickerOptionCell(
                                    item = pair[1],
                                    isSelected = rightIndex == selectedIndex,
                                    minHeight = rowMinHeight,
                                    onClick = { onSelectIndex(rightIndex) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                )
                            } else {
                                Spacer(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                )
                            }
                        }
                    }
                }
            }
        }
        return
    }

    val safePageSize = pageSize.coerceAtLeast(1)
    val totalPages = computePickerPageCount(items.size, safePageSize)
    var currentPage by remember(itemKeys, safePageSize) {
        mutableIntStateOf(computeInitialPickerPage(selectedIndex, items.size, safePageSize))
    }
    val clampedPage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
    val startIndex = clampedPage * safePageSize
    val endIndex = (startIndex + safePageSize).coerceAtMost(items.size)
    val itemsOnPage = if (startIndex < endIndex) items.subList(startIndex, endIndex) else emptyList()

    val swipeModifier = if (totalPages > 1) {
        Modifier.eInkHorizontalSwipe(
            threshold = 64.dp,
            onSwipeLeft = if (clampedPage < totalPages - 1) {
                { currentPage = clampedPage + 1 }
            } else {
                null
            },
            onSwipeRight = if (clampedPage > 0) {
                { currentPage = clampedPage - 1 }
            } else {
                null
            },
        )
    } else {
        Modifier
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(swipeModifier),
    ) {
        if (safeColumns == 1) {
            itemsOnPage.forEachIndexed { localIdx, item ->
                if (localIdx > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(colors.divider),
                    )
                }
                val globalIndex = startIndex + localIdx
                EInkPickerOptionCell(
                    item = item,
                    isSelected = globalIndex == selectedIndex,
                    minHeight = rowMinHeight,
                    onClick = { onSelectIndex(globalIndex) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            val pairedRows = itemsOnPage.chunked(2)
            pairedRows.forEachIndexed { rowIdx, pair ->
                if (rowIdx > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(colors.divider),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    val leftIndex = startIndex + rowIdx * 2
                    EInkPickerOptionCell(
                        item = pair[0],
                        isSelected = leftIndex == selectedIndex,
                        minHeight = rowMinHeight,
                        onClick = { onSelectIndex(leftIndex) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    )
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(colors.divider),
                    )
                    if (pair.size > 1) {
                        val rightIndex = startIndex + rowIdx * 2 + 1
                        EInkPickerOptionCell(
                            item = pair[1],
                            isSelected = rightIndex == selectedIndex,
                            minHeight = rowMinHeight,
                            onClick = { onSelectIndex(rightIndex) },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    } else {
                        Spacer(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                }
            }
        }

        if (totalPages > 1) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(colors.divider),
            )
            EInkPagerBar(
                currentPage = clampedPage,
                totalPages = totalPages,
                onPrev = { if (clampedPage > 0) currentPage = clampedPage - 1 },
                onNext = { if (clampedPage < totalPages - 1) currentPage = clampedPage + 1 },
            )
        }
    }
}

@Composable
private fun EInkPickerOptionCell(
    item: EInkPickerItem,
    isSelected: Boolean,
    minHeight: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val baseStyle = item.textStyleOverride ?: EInkTypography.button
    val weight = if (isSelected) FontWeight.Bold else FontWeight.Medium
    val cellBg = if (isSelected && style.isTonal) colors.surfaceSubtle else Color.Transparent
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .background(cellBg)
            .semantics { selected = isSelected }
            .eInkClickable(
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (isSelected) {
            CheckmarkGlyph(
                color = colors.accent,
                modifier = Modifier.size(14.dp),
            )
        } else {
            Spacer(modifier = Modifier.size(14.dp))
        }
        item.leadingContent?.invoke(colors.ink)
        BasicText(
            text = item.label,
            style = baseStyle.copy(
                color = colors.ink,
                fontWeight = weight,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (item.trailingSampleText != null) {
            BasicText(
                text = item.trailingSampleText,
                style = baseStyle.copy(
                    color = colors.inkSecondary,
                    fontWeight = weight,
                ),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
fun EInkPickerHost(
    modifier: Modifier = Modifier,
    pickerState: EInkPickerState = rememberEInkPickerState(),
    content: @Composable () -> Unit,
) {
    val activePicker = pickerState.activePicker
    val density = LocalDensity.current
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val isRouteActive = LocalEInkRouteActive.current

    LaunchedEffect(isRouteActive) {
        if (!isRouteActive) {
            pickerState.dismiss()
        }
    }
    DisposableEffect(pickerState) {
        onDispose { pickerState.dismiss() }
    }

    CompositionLocalProvider(LocalEInkPickerState provides pickerState) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .onGloballyPositioned { pickerState.updateHostCoordinates(it) },
        ) {
            content()
            if (!animationsEnabled) {
                if (activePicker != null) {
                    BackHandler(enabled = isRouteActive) {
                        pickerState.dismiss()
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(colors.scrim)
                            .pointerInput(activePicker.id) {
                                detectTapGestures { pickerState.dismiss() }
                            },
                    )
                    EInkPickerDropdownLayout(
                        activePicker = activePicker,
                        density = density,
                        style = style,
                        pickerState = pickerState,
                        onDismiss = pickerState::dismiss,
                        progressProvider = null,
                    )
                }
            } else {
                val isVisible = activePicker != null
                var retainedPicker by remember { mutableStateOf(activePicker) }
                var isMounted by remember { mutableStateOf(isVisible) }
                val progress = remember { Animatable(if (isVisible) 1f else 0f) }

                if (activePicker != null) {
                    retainedPicker = activePicker
                    isMounted = true
                }

                LaunchedEffect(isVisible) {
                    if (isVisible) {
                        progress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                        )
                    } else {
                        progress.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(durationMillis = 120, easing = FastOutLinearInEasing),
                        )
                        isMounted = false
                        retainedPicker = null
                    }
                }

                val displayPicker = activePicker ?: retainedPicker
                if (isMounted && displayPicker != null) {
                    BackHandler(enabled = isVisible && isRouteActive) {
                        pickerState.dismiss()
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = progress.value }
                            .background(colors.scrim)
                            .then(
                                if (isVisible) {
                                    Modifier.pointerInput(displayPicker.id) {
                                        detectTapGestures { pickerState.dismiss() }
                                    }
                                } else {
                                    Modifier
                                },
                            ),
                    )
                    EInkPickerDropdownLayout(
                        activePicker = displayPicker,
                        density = density,
                        style = style,
                        pickerState = pickerState,
                        onDismiss = pickerState::dismiss,
                        progressProvider = { progress.value },
                    )
                }
            }
        }
    }
}

@Composable
private fun EInkPickerDropdownLayout(
    activePicker: EInkActivePicker,
    density: androidx.compose.ui.unit.Density,
    style: com.epod.eink.ui.theme.EInkStyle,
    pickerState: EInkPickerState,
    onDismiss: () -> Unit,
    progressProvider: (() -> Float)?,
) {
    Layout(
        content = {
            EInkAnchoredDropdownMenu(
                picker = activePicker,
                onDismiss = onDismiss,
            )
        },
        modifier = Modifier.fillMaxSize(),
    ) { measurables, constraints ->
        val hostWidthPx = constraints.maxWidth.coerceAtLeast(1)
        val hostHeightPx = constraints.maxHeight.coerceAtLeast(1)
        val anchor = pickerState.resolveAnchorRectInHostPx(activePicker.id)
        val hasTrailingSample = activePicker.items.any { it.trailingSampleText != null }
        val anchorWidthDp = if (anchor != null) {
            with(density) { anchor.width.toDp().value }
        } else {
            DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP
        }
        val targetInkWidthDp = computeMinimumDropdownInkWidthDp(
            anchorWidthDp = anchorWidthDp,
            columns = activePicker.columns,
            hasTrailingSample = hasTrailingSample,
            minWidthDp = activePicker.minWidthDp,
        )
        val haloPx = with(density) { style.dropdownHaloWidth.toPx() }
        val verticalGapPx = with(density) { 2.dp.toPx() }
        val edgeMarginPx = with(density) { 8.dp.toPx() }
        val targetOuterWidthPx = computeDropdownOuterWidthPx(
            hostWidthPx = hostWidthPx,
            targetInkWidthDp = targetInkWidthDp,
            density = density.density,
            haloPx = haloPx,
            edgeMarginPx = edgeMarginPx,
        )
        val maxAllowedOuterHeightPx = (
            hostHeightPx - (2f * edgeMarginPx - 2f * haloPx).coerceAtLeast(0f)
            ).roundToInt().coerceIn(1, hostHeightPx)

        val measurable = measurables.firstOrNull()
        if (measurable == null) {
            layout(constraints.maxWidth, constraints.maxHeight) {}
        } else {
            val placeable = measurable.measure(
                Constraints(
                    minWidth = targetOuterWidthPx,
                    maxWidth = targetOuterWidthPx,
                    minHeight = 0,
                    maxHeight = maxAllowedOuterHeightPx,
                ),
            )
            val placement = computeAnchoredDropdownPlacement(
                hostWidthPx = hostWidthPx.toFloat(),
                hostHeightPx = hostHeightPx.toFloat(),
                anchor = anchor,
                outerMenuWidthPx = placeable.width.toFloat(),
                outerMenuHeightPx = placeable.height.toFloat(),
                haloPx = haloPx,
                verticalGapPx = verticalGapPx,
                edgeMarginPx = edgeMarginPx,
            )
            layout(constraints.maxWidth, constraints.maxHeight) {
                if (progressProvider == null) {
                    placeable.placeRelative(placement.xPx, placement.yPx)
                } else {
                    placeable.placeRelativeWithLayer(placement.xPx, placement.yPx) {
                        val p = progressProvider()
                        val scale = 0.92f + 0.08f * p
                        alpha = p
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = TransformOrigin(0.5f, if (placement.opensUpward) 1f else 0f)
                    }
                }
            }
        }
    }
}

@Composable
fun EInkAnchoredDropdownMenu(
    picker: EInkActivePicker,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val haloShape = RoundedCornerShape(6.dp)
    val outerModifier = if (style.dropdownHaloWidth > 0.dp) {
        modifier
            .background(colors.background, haloShape)
            .padding(style.dropdownHaloWidth)
    } else {
        modifier
    }
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = EInkButtonShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }
    Box(modifier = outerModifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(shadowModifier)
                .clip(EInkButtonShape)
                .background(if (style.isTonal) colors.surfaceElevated else colors.surface, EInkButtonShape)
                .border(width = style.controlBorderWidth, color = colors.border, shape = EInkButtonShape)
                .pointerInput(picker.id) {
                    detectTapGestures { /* Consume taps inside dropdown menu */ }
                }
                .padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            EInkPickerBody(
                items = picker.items,
                selectedIndex = picker.selectedIndex,
                onSelectIndex = { idx ->
                    picker.onSelectIndex(idx)
                    onDismiss()
                },
                columns = picker.columns,
                pageSize = picker.pageSize,
                rowMinHeight = 36.dp,
            )
        }
    }
}
