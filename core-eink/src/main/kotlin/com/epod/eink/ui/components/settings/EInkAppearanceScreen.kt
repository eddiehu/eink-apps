package com.epod.eink.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting

fun formatAppearanceSummary(
    nightModeSetting: NightModeSetting,
    nonEInkMode: Boolean?,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    isSystemInDarkTheme: Boolean = false,
): String {
    if (nonEInkMode != true) {
        return when (nightModeSetting) {
            NightModeSetting.AUTO -> "Auto"
            NightModeSetting.OFF -> "Off"
            NightModeSetting.ON -> "On"
        }
    }
    val activeThemeLabel = if (nightModeSetting.resolveNightMode(isSystemInDarkTheme)) {
        darkColorTheme.label
    } else {
        lightColorTheme.label
    }
    return when (nightModeSetting) {
        NightModeSetting.AUTO -> "Auto \u00B7 $activeThemeLabel"
        NightModeSetting.OFF -> lightColorTheme.label
        NightModeSetting.ON -> darkColorTheme.label
    }
}

private val DARK_MODE_OPTIONS = listOf(
    NightModeSetting.AUTO to "Auto",
    NightModeSetting.OFF to "Off",
    NightModeSetting.ON to "On",
)

private val COMPACT_EINK_ICON_STYLES = listOf(
    LauncherIconStyle.WHITE,
    LauncherIconStyle.BLACK,
)

/**
 * Shared visual Appearance subpage (`Settings -> Appearance`) with inline Dark Mode segmented
 * control, conditional Mudita Display Mode selector, 3-column mini-page Light/Dark theme preview
 * cards in Non-E-Ink mode, and visual App Icon preview tiles.
 */
@Composable
fun EInkAppearanceScreen(
    nightModeSetting: NightModeSetting,
    onBack: () -> Unit,
    onSetNightModeSetting: (NightModeSetting) -> Unit,
    darkAppIcon: Boolean = false,
    onSetDarkAppIcon: (Boolean) -> Unit = {},
    launcherIconStyle: LauncherIconStyle = if (darkAppIcon) LauncherIconStyle.BLACK else LauncherIconStyle.WHITE,
    onSetLauncherIconStyle: ((LauncherIconStyle) -> Unit)? = null,
    nonEInkMode: Boolean = false,
    muditaDisplayMode: MuditaDisplayMode? = null,
    onSetMuditaDisplayMode: ((MuditaDisplayMode) -> Unit)? = null,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    onSetLightColorTheme: ((LightColorTheme) -> Unit)? = null,
    darkColorTheme: DarkColorTheme = DarkColorTheme.BLACK,
    onSetDarkColorTheme: ((DarkColorTheme) -> Unit)? = null,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    BackHandler(enabled = LocalEInkRouteActive.current, onBack = onBack)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            baseRowPaddingDp = 14.dp,
        )

        Column(modifier = Modifier.fillMaxSize()) {
            EInkTopBar(
                horizontalPadding = screenPadding.topBarHorizontalDp,
                leftContent = {
                    EInkBackButton(
                        label = "Appearance",
                        onClick = onBack,
                        textStyle = EInkTypography.headerTitle,
                        contentDescription = "Back to Settings",
                    )
                },
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 600.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = screenPadding.rowHorizontalDp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    EInkSettingSection(title = "DARK MODE", labelGap = 6.dp) {
                        val selectedIdx = DARK_MODE_OPTIONS
                            .indexOfFirst { it.first == nightModeSetting }
                            .coerceAtLeast(0)
                        AppearanceSegmentedStrip(
                            options = DARK_MODE_OPTIONS.map { it.second },
                            selectedIndex = selectedIdx,
                            contentDescriptionPrefix = "Dark Mode",
                            onSelect = { idx ->
                                DARK_MODE_OPTIONS.getOrNull(idx)?.first?.let(onSetNightModeSetting)
                            },
                        )
                    }

                    if (
                        shouldShowMuditaDisplayModeSetting(
                            nonEInkMode = nonEInkMode,
                            muditaDisplayMode = muditaDisplayMode,
                            hasCallback = onSetMuditaDisplayMode != null,
                        )
                    ) {
                        EInkSettingSection(title = "DISPLAY MODE", labelGap = 6.dp) {
                            MuditaDisplayModeGrid(
                                selectedMode = muditaDisplayMode!!,
                                onSelectMode = onSetMuditaDisplayMode!!,
                            )
                        }
                    }

                    if (
                        shouldShowLightThemeSetting(nonEInkMode = nonEInkMode, nightModeSetting = nightModeSetting) &&
                        onSetLightColorTheme != null
                    ) {
                        EInkSettingSection(title = "LIGHT THEME", labelGap = 6.dp) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                LightColorTheme.entries.forEach { theme ->
                                    ThemeMiniPageCard(
                                        label = theme.label,
                                        previewColors = theme.colors,
                                        isSelected = theme == lightColorTheme,
                                        contentDescription = "Light Theme: ${theme.label}",
                                        onClick = { onSetLightColorTheme(theme) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    if (
                        shouldShowDarkThemeSetting(nonEInkMode = nonEInkMode, nightModeSetting = nightModeSetting) &&
                        onSetDarkColorTheme != null
                    ) {
                        EInkSettingSection(title = "DARK THEME", labelGap = 6.dp) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                DarkColorTheme.entries.forEach { theme ->
                                    ThemeMiniPageCard(
                                        label = theme.label,
                                        previewColors = theme.colors,
                                        isSelected = theme == darkColorTheme,
                                        contentDescription = "Dark Theme: ${theme.label}",
                                        onClick = { onSetDarkColorTheme(theme) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    EInkSettingSection(title = "APP ICON", labelGap = 6.dp) {
                        val showExpanded = shouldShowExpandedAppIconPicker(
                            nonEInkMode = nonEInkMode,
                            hasStyleCallback = onSetLauncherIconStyle != null,
                        )
                        if (showExpanded) {
                            val rows = NON_EINK_LAUNCHER_ICON_STYLES.chunked(3)
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                rows.forEach { rowStyles ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        rowStyles.forEach { styleOption ->
                                            val label = formatLauncherIconOptionLabel(styleOption, nonEInkMode = true)
                                            AppIconPreviewTile(
                                                styleOption = styleOption,
                                                label = label,
                                                isSelected = styleOption == launcherIconStyle,
                                                onClick = { onSetLauncherIconStyle?.invoke(styleOption) },
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                        repeat(3 - rowStyles.size) {
                                            Spacer(modifier = Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                        } else {
                            val activeCompactStyle = if (onSetLauncherIconStyle != null) {
                                launcherIconStyle
                            } else if (darkAppIcon) {
                                LauncherIconStyle.BLACK
                            } else {
                                LauncherIconStyle.WHITE
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                COMPACT_EINK_ICON_STYLES.forEach { styleOption ->
                                    AppIconPreviewTile(
                                        styleOption = styleOption,
                                        label = styleOption.label,
                                        isSelected = styleOption == activeCompactStyle,
                                        onClick = {
                                            if (onSetLauncherIconStyle != null) {
                                                onSetLauncherIconStyle(styleOption)
                                            } else {
                                                onSetDarkAppIcon(styleOption == LauncherIconStyle.BLACK)
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppearanceSegmentedStrip(
    options: List<String>,
    selectedIndex: Int,
    contentDescriptionPrefix: String,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    if (!style.isTonal) {
        EInkSegmentedToggle(
            options = options,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            minHeight = 38.dp,
            horizontalPadding = 8.dp,
            maxLines = 1,
            textStyle = EInkTypography.button,
            modifier = modifier.fillMaxWidth(),
        )
        return
    }

    val containerShape = RoundedCornerShape(10.dp)
    val segmentShape = RoundedCornerShape(7.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(containerShape)
            .background(colors.surfaceSubtle, containerShape)
            .border(width = 1.dp, color = colors.divider, shape = containerShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEachIndexed { index, label ->
            val isSelected = index == selectedIndex
            val segBg = if (isSelected) colors.surfaceElevated else Color.Transparent
            val segBorderModifier = if (isSelected) {
                Modifier.border(width = 1.5.dp, color = colors.accent, shape = segmentShape)
            } else {
                Modifier
            }
            val fgColor = if (isSelected) colors.ink else colors.inkSecondary
            val fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .defaultMinSize(minHeight = 36.dp)
                    .clip(segmentShape)
                    .background(segBg, segmentShape)
                    .then(segBorderModifier)
                    .semantics { selected = isSelected }
                    .eInkClickable(
                        role = Role.Tab,
                        contentDescription = "$contentDescriptionPrefix: $label",
                        onClick = { onSelect(index) },
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    style = EInkTypography.caption.copy(
                        color = fgColor,
                        fontWeight = fontWeight,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun MuditaDisplayModeGrid(
    selectedMode: MuditaDisplayMode,
    onSelectMode: (MuditaDisplayMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = listOf(
        listOf(MuditaDisplayMode.AUTO, MuditaDisplayMode.CONTRAST, MuditaDisplayMode.SPEED),
        listOf(MuditaDisplayMode.CLEAR, MuditaDisplayMode.QUALITY),
    )
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        rows.forEach { rowModes ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowModes.forEach { mode ->
                    val isSelected = mode == selectedMode
                    EInkButton(
                        text = mode.label,
                        onClick = { onSelectMode(mode) },
                        filled = isSelected,
                        minHeight = 36.dp,
                        textStyle = EInkTypography.caption.copy(
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                        ),
                        contentDescription = "Display Mode: ${mode.label}",
                        modifier = Modifier
                            .weight(1f)
                            .semantics { selected = isSelected },
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemeMiniPageCard(
    label: String,
    previewColors: EInkColors,
    isSelected: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hostColors = EInkTheme.colors
    val cardShape = RoundedCornerShape(10.dp)
    val borderWidth = if (isSelected) 2.dp else 1.dp
    val borderColor = if (isSelected) hostColors.accent else hostColors.border

    Column(
        modifier = modifier
            .clip(cardShape)
            .semantics { selected = isSelected }
            .eInkClickable(
                role = Role.RadioButton,
                contentDescription = contentDescription,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(previewColors.background, cardShape)
                .border(width = borderWidth, color = borderColor, shape = cardShape),
        ) {
            // Top mini app bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(16.dp)
                    .background(previewColors.surface)
                    .padding(horizontal = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    modifier = Modifier
                        .width(22.dp)
                        .height(3.5.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(previewColors.inkSecondary),
                )
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(previewColors.accent),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(previewColors.divider),
            )

            // Mini page content preview ("Aa" + text lines + accent pill)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicText(
                    text = "Aa",
                    style = EInkTypography.button.copy(
                        color = previewColors.ink,
                        fontSize = 15.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.84f)
                        .height(3.dp)
                        .clip(RoundedCornerShape(1.5.dp))
                        .background(previewColors.inkSecondary.copy(alpha = 0.50f)),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.55f)
                            .height(3.dp)
                            .clip(RoundedCornerShape(1.5.dp))
                            .background(previewColors.inkSecondary.copy(alpha = 0.32f)),
                    )
                    Box(
                        modifier = Modifier
                            .width(14.dp)
                            .height(5.dp)
                            .clip(RoundedCornerShape(2.5.dp))
                            .background(previewColors.accent),
                    )
                }
            }
        }

        BasicText(
            text = label,
            style = EInkTypography.caption.copy(
                color = if (isSelected) hostColors.accent else hostColors.ink,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AppIconPreviewTile(
    styleOption: LauncherIconStyle,
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hostColors = EInkTheme.colors
    val hostStyle = EInkTheme.style
    val swatchColors = resolveLauncherIconSwatchColors(styleOption)
    val tileShape = RoundedCornerShape(10.dp)
    val tileBg = when {
        !hostStyle.isTonal -> if (isSelected) hostColors.ink else hostColors.background
        isSelected -> hostColors.surfaceSubtle
        else -> hostColors.surface
    }
    val tileBorderWidth = if (isSelected) 2.dp else hostStyle.subtleBorderWidth
    val tileBorderColor = when {
        !hostStyle.isTonal -> hostColors.ink
        isSelected -> hostColors.accent
        else -> hostColors.border
    }
    val labelColor = when {
        !hostStyle.isTonal -> if (isSelected) hostColors.background else hostColors.ink
        isSelected -> hostColors.accent
        else -> hostColors.ink
    }

    Column(
        modifier = modifier
            .clip(tileShape)
            .background(tileBg, tileShape)
            .border(width = tileBorderWidth, color = tileBorderColor, shape = tileShape)
            .semantics { selected = isSelected }
            .eInkClickable(
                role = Role.RadioButton,
                contentDescription = "App Icon: $label",
                onClick = onClick,
            )
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        LauncherIconPreviewBadge(
            swatchColors = swatchColors,
            outlineColor = if (!hostStyle.isTonal && isSelected) hostColors.background else hostColors.border,
            modifier = Modifier.size(34.dp),
        )
        BasicText(
            text = label,
            style = EInkTypography.caption.copy(
                color = labelColor,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LauncherIconPreviewBadge(
    swatchColors: EInkColors,
    outlineColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val corner = CornerRadius(size.minDimension * 0.26f, size.minDimension * 0.26f)
        val strokePx = 1.25.dp.toPx()
        val halfStroke = strokePx / 2f
        val insetSize = Size(size.width - strokePx, size.height - strokePx)
        drawRoundRect(
            color = swatchColors.background,
            topLeft = Offset(halfStroke, halfStroke),
            size = insetSize,
            cornerRadius = corner,
        )
        drawRoundRect(
            color = outlineColor,
            topLeft = Offset(halfStroke, halfStroke),
            size = insetSize,
            cornerRadius = corner,
            style = Stroke(width = strokePx),
        )
        // Minimal geometric e-pod emblem inside the icon tile
        val cx = size.width / 2f
        val cy = size.height / 2f
        val ringR = size.minDimension * 0.24f
        drawCircle(
            color = swatchColors.ink,
            radius = ringR,
            center = Offset(cx, cy),
            style = Stroke(width = 1.8.dp.toPx()),
        )
        drawCircle(
            color = swatchColors.ink,
            radius = size.minDimension * 0.08f,
            center = Offset(cx, cy),
        )
    }
}
