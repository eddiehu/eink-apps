package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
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
import com.epod.eink.ui.theme.NightEInkColors

internal const val DEFAULT_SETTING_MIN_CONTROL_WIDTH_DP = 104f
internal const val DEFAULT_SETTING_MAX_CONTROL_WIDTH_DP = 120f
private const val SELECT_BUTTON_CHROME_WIDTH_DP = 32f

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
