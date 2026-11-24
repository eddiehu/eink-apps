package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.DayEInkColors
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightEInkColors

const val DEFAULT_PICKER_PAGE_SIZE = 5
const val DEFAULT_GRID_PICKER_PAGE_SIZE = 6
internal const val DEFAULT_SETTING_MIN_CONTROL_WIDTH_DP = 76f
internal const val DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP = 84f
private const val SELECT_BUTTON_CHROME_WIDTH_DP = 32f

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

data class EInkSwitchMetrics(
    val trackWidthDp: Float,
    val trackHeightDp: Float,
    val borderWidthDp: Float,
    val thumbRadiusDp: Float,
    val thumbCenterXDp: Float,
)

fun computeEInkSwitchMetrics(
    checked: Boolean,
    enabled: Boolean = true,
    minHeightDp: Float = 36f,
    trackWidthDp: Float? = null,
    trackHeightDp: Float? = null,
): EInkSwitchMetrics {
    val safeMinHeight = minHeightDp.takeIf { it.isFinite() && it > 0f } ?: 36f
    val defaultTrackHeight = if (safeMinHeight <= 32f) 24f else 28f
    val defaultTrackWidth = if (safeMinHeight <= 32f) 44f else 52f
    val resolvedHeight = (trackHeightDp?.takeIf { it.isFinite() && it > 0f } ?: defaultTrackHeight)
        .coerceAtLeast(16f)
    val resolvedWidth = (trackWidthDp?.takeIf { it.isFinite() && it > 0f } ?: defaultTrackWidth)
        .coerceAtLeast(resolvedHeight * 1.5f)
    val borderWidth = if (enabled) 2f else 1f
    val thumbRadius = ((resolvedHeight / 2f) - 2f - 4f).coerceAtLeast(3f)
    val endcapCenter = resolvedHeight / 2f
    val thumbCenterX = if (checked) resolvedWidth - endcapCenter else endcapCenter
    return EInkSwitchMetrics(
        trackWidthDp = resolvedWidth,
        trackHeightDp = resolvedHeight,
        borderWidthDp = borderWidth,
        thumbRadiusDp = thumbRadius,
        thumbCenterXDp = thumbCenterX,
    )
}

fun shouldStackSwitchSettingRow(availableWidthDp: Float): Boolean {
    val safeWidth = availableWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    return safeWidth < 200f
}

fun resolveLauncherIconSwatchColors(style: LauncherIconStyle): EInkColors = when (style) {
    LauncherIconStyle.WHITE -> DayEInkColors
    LauncherIconStyle.LIGHT -> LightColorTheme.LIGHT_GRAY.colors
    LauncherIconStyle.SEPIA -> LightColorTheme.SEPIA.colors
    LauncherIconStyle.BLACK -> NightEInkColors
    LauncherIconStyle.DARK -> DarkColorTheme.DARK_GRAY.colors
    LauncherIconStyle.NAVY -> DarkColorTheme.NAVY.colors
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
    val onSelectIndex: (Int) -> Unit,
)

@Stable
class EInkPickerState {
    var activePicker by mutableStateOf<EInkActivePicker?>(null)
        private set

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
fun EInkSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    minHeight: Dp = 36.dp,
    trackWidth: Dp? = null,
    trackHeight: Dp? = null,
    contentDescription: String? = null,
) {
    val colors = EInkTheme.colors
    val metrics = computeEInkSwitchMetrics(
        checked = checked,
        enabled = enabled,
        minHeightDp = minHeight.value,
        trackWidthDp = trackWidth?.value,
        trackHeightDp = trackHeight?.value,
    )
    val interactionSource = remember { MutableInteractionSource() }
    val semanticsModifier = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .defaultMinSize(
                minWidth = metrics.trackWidthDp.dp,
                minHeight = maxOf(minHeight, metrics.trackHeightDp.dp),
            )
            .then(semanticsModifier)
            .toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier.size(
                width = metrics.trackWidthDp.dp,
                height = metrics.trackHeightDp.dp,
            ),
        ) {
            val rOuter = size.height / 2f
            val strokePx = metrics.borderWidthDp.dp.toPx()
            val halfStroke = strokePx / 2f
            val thumbRadiusPx = metrics.thumbRadiusDp.dp.toPx()
            val thumbCenterXPx = metrics.thumbCenterXDp.dp.toPx()
            val thumbCenter = Offset(thumbCenterXPx, rOuter)

            if (checked && enabled) {
                drawRoundRect(
                    color = colors.ink,
                    cornerRadius = CornerRadius(rOuter, rOuter),
                )
                drawCircle(
                    color = colors.background,
                    radius = thumbRadiusPx,
                    center = thumbCenter,
                )
            } else {
                val innerRadius = (rOuter - halfStroke).coerceAtLeast(0f)
                val innerSize = Size(size.width - strokePx, size.height - strokePx)
                drawRoundRect(
                    color = colors.background,
                    topLeft = Offset(halfStroke, halfStroke),
                    size = innerSize,
                    cornerRadius = CornerRadius(innerRadius, innerRadius),
                )
                drawRoundRect(
                    color = colors.ink,
                    topLeft = Offset(halfStroke, halfStroke),
                    size = innerSize,
                    cornerRadius = CornerRadius(innerRadius, innerRadius),
                    style = Stroke(width = strokePx),
                )
                if (enabled) {
                    drawCircle(
                        color = colors.ink,
                        radius = thumbRadiusPx,
                        center = thumbCenter,
                    )
                } else {
                    drawCircle(
                        color = colors.ink,
                        radius = (thumbRadiusPx - halfStroke).coerceAtLeast(1f),
                        center = thumbCenter,
                        style = Stroke(width = strokePx),
                    )
                }
            }
        }
    }
}

@Composable
fun EInkSwitchSettingRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    minHeight: Dp = 36.dp,
    contentDescription: String = title,
) {
    val colors = EInkTheme.colors
    BoxWithConstraints(modifier = modifier) {
        val isStacked = shouldStackSwitchSettingRow(availableWidthDp = maxWidth.value)
        if (!isStacked) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BasicText(
                    text = title,
                    style = EInkTypography.sectionLabel.copy(color = colors.ink),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                EInkSwitch(
                    checked = checked,
                    onCheckedChange = onCheckedChange,
                    enabled = enabled,
                    minHeight = minHeight,
                    contentDescription = contentDescription,
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicText(
                    text = title,
                    style = EInkTypography.sectionLabel.copy(color = colors.ink),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    EInkSwitch(
                        checked = checked,
                        onCheckedChange = onCheckedChange,
                        enabled = enabled,
                        minHeight = minHeight,
                        contentDescription = contentDescription,
                    )
                }
            }
        }
    }
}

@Composable
fun EInkSelectButton(
    selectedLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isOpen: Boolean = false,
    minHeight: Dp = 36.dp,
    textStyle: TextStyle = EInkTypography.button,
    leadingContent: (@Composable (Color) -> Unit)? = null,
    contentDescription: String? = null,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .clip(EInkButtonShape)
            .background(colors.background, EInkButtonShape)
            .border(width = 2.dp, color = colors.ink, shape = EInkButtonShape)
            .eInkClickable(
                role = Role.Button,
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 5.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 4.dp),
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
            VerticalChevronGlyph(
                color = colors.ink,
                directionDown = !isOpen,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
fun EInkSettingRow(
    title: String,
    modifier: Modifier = Modifier.fillMaxWidth(),
    minControlWidth: Dp = DEFAULT_SETTING_MIN_CONTROL_WIDTH_DP.dp,
    maxControlWidth: Dp = DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP.dp,
    control: @Composable (isStacked: Boolean) -> Unit,
) {
    val colors = EInkTheme.colors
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
                    style = EInkTypography.sectionLabel.copy(color = colors.ink),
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
                    style = EInkTypography.sectionLabel.copy(color = colors.ink),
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
    val safeColumns = columns.coerceIn(1, 2)
    val safePageSize = pageSize.coerceAtLeast(1)
    val totalPages = computePickerPageCount(items.size, safePageSize)
    val itemKeys = remember(items) { items.map { it.key } }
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
                            .background(colors.ink),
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
                            .background(colors.ink),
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
                            .background(colors.ink),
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
                                .fillMaxHeight()
                                .background(colors.background),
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
                    .background(colors.ink),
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
    val baseStyle = item.textStyleOverride ?: EInkTypography.button
    val weight = if (isSelected) FontWeight.Bold else FontWeight.Medium
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .background(colors.background)
            .semantics { selected = isSelected }
            .eInkClickable(
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (isSelected) {
            CheckmarkGlyph(
                color = colors.ink,
                modifier = Modifier.size(16.dp),
            )
        } else {
            Spacer(modifier = Modifier.size(16.dp))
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
                    color = colors.ink,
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
    CompositionLocalProvider(LocalEInkPickerState provides pickerState) {
        Box(modifier = modifier.fillMaxSize()) {
            content()
            if (activePicker != null) {
                BackHandler(enabled = true) {
                    pickerState.dismiss()
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(activePicker.id) {
                            detectTapGestures { pickerState.dismiss() }
                        },
                )
                EInkBottomSheetPicker(
                    picker = activePicker,
                    onDismiss = pickerState::dismiss,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }
}

@Composable
fun EInkBottomSheetPicker(
    picker: EInkActivePicker,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = modifier
            .widthIn(max = 600.dp)
            .fillMaxWidth()
            .background(colors.background)
            .pointerInput(Unit) {
                detectTapGestures { /* Consume taps inside picker sheet */ }
            },
    ) {
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(colors.background),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(width = 2.dp, color = colors.ink)
                .background(colors.background),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 42.dp)
                    .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    text = picker.title,
                    style = EInkTypography.sectionLabel.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 36.dp, minHeight = 36.dp)
                        .eInkClickable(
                            contentDescription = "Close ${picker.title}",
                            onClick = onDismiss,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    CloseGlyph(
                        color = colors.ink,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.5.dp)
                    .background(colors.ink),
            )
            EInkPickerBody(
                items = picker.items,
                selectedIndex = picker.selectedIndex,
                onSelectIndex = { idx ->
                    picker.onSelectIndex(idx)
                    onDismiss()
                },
                columns = picker.columns,
                pageSize = picker.pageSize,
            )
        }
    }
}
