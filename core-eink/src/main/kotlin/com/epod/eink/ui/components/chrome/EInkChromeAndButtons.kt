package com.epod.eink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.epod.eink.ui.theme.EInkColors
import com.epod.eink.ui.theme.EInkStyle
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography

/**
 * Shared 8.dp rounded corner shape for interactive buttons, toggles, and input boxes,
 * contrasting against sharp 0.dp structural dividers and framed artwork.
 */
val EInkButtonShape = RoundedCornerShape(8.dp)

enum class EInkButtonTone {
    PRIMARY,
    NEUTRAL,
    DESTRUCTIVE,
}

internal data class EInkButtonVisuals(
    val background: Color,
    val foreground: Color,
    val border: Color,
)

internal fun resolveEInkButtonVisuals(
    colors: EInkColors,
    filled: Boolean,
    enabled: Boolean,
    tone: EInkButtonTone,
    isTonal: Boolean = false,
): EInkButtonVisuals = when {
    !enabled -> EInkButtonVisuals(
        background = Color.Transparent,
        foreground = colors.inkDisabled,
        border = colors.borderDisabled,
    )
    filled -> when (tone) {
        EInkButtonTone.PRIMARY -> EInkButtonVisuals(
            background = colors.accent,
            foreground = colors.onAccent,
            border = colors.accent,
        )
        EInkButtonTone.NEUTRAL -> EInkButtonVisuals(
            background = colors.ink,
            foreground = colors.background,
            border = colors.ink,
        )
        EInkButtonTone.DESTRUCTIVE -> EInkButtonVisuals(
            background = colors.danger,
            foreground = colors.onDanger,
            border = colors.danger,
        )
    }
    else -> {
        val bg = if (isTonal) colors.surfaceElevated else Color.Transparent
        when (tone) {
            EInkButtonTone.PRIMARY, EInkButtonTone.NEUTRAL -> EInkButtonVisuals(
                background = bg,
                foreground = colors.ink,
                border = colors.border,
            )
            EInkButtonTone.DESTRUCTIVE -> EInkButtonVisuals(
                background = bg,
                foreground = colors.danger,
                border = colors.danger,
            )
        }
    }
}

@Composable
fun EInkSheetHandle(modifier: Modifier = Modifier) {
    if (!EInkTheme.style.isTonal) return
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 32.dp, height = 4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(colors.divider),
        )
    }
}

@Composable
fun EInkDivider(
    modifier: Modifier = Modifier,
    thickness: Dp = 1.dp,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(thickness)
            .background(colors.divider),
    )
}

data class EInkSelectionRowColors(
    val background: Color,
    val foreground: Color,
    val secondaryForeground: Color,
)

fun resolveEInkSelectionRowColors(
    selected: Boolean,
    colors: EInkColors,
    style: EInkStyle,
): EInkSelectionRowColors = when {
    !selected -> EInkSelectionRowColors(
        background = Color.Transparent,
        foreground = colors.ink,
        secondaryForeground = colors.inkSecondary,
    )
    style.isTonal -> EInkSelectionRowColors(
        background = colors.surfaceSubtle,
        foreground = colors.accent,
        secondaryForeground = colors.inkSecondary,
    )
    else -> EInkSelectionRowColors(
        background = colors.ink,
        foreground = colors.background,
        secondaryForeground = colors.background,
    )
}

@Composable
fun rememberEInkSelectionRowColors(selected: Boolean): EInkSelectionRowColors =
    resolveEInkSelectionRowColors(
        selected = selected,
        colors = EInkTheme.colors,
        style = EInkTheme.style,
    )

@Composable
fun EInkToastBanner(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    textAlign: TextAlign = TextAlign.Center,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val toastBg = if (style.isTonal) colors.surfaceElevated else colors.ink
    val toastFg = if (style.isTonal) colors.ink else colors.background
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
    Box(
        modifier = modifier
            .then(shadowModifier)
            .clip(EInkButtonShape)
            .background(toastBg, EInkButtonShape)
            .then(
                if (style.isTonal) {
                    Modifier.border(1.dp, colors.border, EInkButtonShape)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = EInkTypography.caption.copy(
                color = toastFg,
                fontWeight = FontWeight.Bold,
                textAlign = textAlign,
            ),
            maxLines = maxLines.coerceAtLeast(1),
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun EInkButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
    minHeight: Dp = 48.dp,
    borderWidth: Dp = EInkTheme.style.controlBorderWidth,
    shape: Shape = EInkButtonShape,
    contentPadding: PaddingValues = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    contentDescription: String? = null,
    textStyle: TextStyle = EInkTypography.button,
    leadingIcon: (@Composable (Color) -> Unit)? = null,
    trailingIcon: (@Composable (Color) -> Unit)? = null,
    tone: EInkButtonTone = EInkButtonTone.PRIMARY,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val visuals = resolveEInkButtonVisuals(
        colors = colors,
        filled = filled,
        enabled = enabled,
        tone = tone,
        isTonal = style.isTonal,
    )
    val effectiveBorderWidth = if (enabled) borderWidth else 1.dp
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (enabled && style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = shape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .then(shadowModifier)
            .clip(shape)
            .background(visuals.background, shape)
            .border(width = effectiveBorderWidth, color = visuals.border, shape = shape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(contentPadding),
        contentAlignment = Alignment.Center,
    ) {
        if (leadingIcon == null && trailingIcon == null) {
            BasicText(
                text = text,
                style = textStyle.copy(color = visuals.foreground),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                leadingIcon?.invoke(visuals.foreground)
                BasicText(
                    text = text,
                    style = textStyle.copy(color = visuals.foreground),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                trailingIcon?.invoke(visuals.foreground)
            }
        }
    }
}

@Composable
fun EInkIconButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
    buttonSize: Dp = 48.dp,
    borderWidth: Dp = EInkTheme.style.controlBorderWidth,
    shape: Shape = EInkButtonShape,
    tone: EInkButtonTone = EInkButtonTone.PRIMARY,
    icon: @Composable (Color) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val visuals = resolveEInkButtonVisuals(
        colors = colors,
        filled = filled,
        enabled = enabled,
        tone = tone,
        isTonal = style.isTonal,
    )
    val effectiveBorderWidth = if (enabled) borderWidth else 1.dp
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (enabled && style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = shape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = buttonSize, minHeight = buttonSize)
            .then(shadowModifier)
            .clip(shape)
            .background(visuals.background, shape)
            .border(width = effectiveBorderWidth, color = visuals.border, shape = shape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = contentDescription,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        icon(visuals.foreground)
    }
}

internal const val DEFAULT_BACK_BUTTON_CONTENT_DESCRIPTION = "Back"

@Composable
fun EInkBackButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = EInkTypography.headerTitle,
    contentDescription: String? = null,
    labelAlpha: Float = 1f,
    leadingIcon: @Composable (Color) -> Unit = { fg ->
        BackArrowGlyph(
            color = fg,
            modifier = Modifier.size(16.dp),
        )
    },
) {
    val colors = EInkTheme.colors
    val hasLabel = label.isNotBlank()
    val clampedAlpha = labelAlpha.coerceIn(0f, 1f)
    val resolvedContentDescription = contentDescription?.takeIf { it.isNotBlank() }
        ?: DEFAULT_BACK_BUTTON_CONTENT_DESCRIPTION
    Row(
        modifier = modifier
            .defaultMinSize(minWidth = 32.dp, minHeight = 32.dp)
            .eInkClickable(
                contentDescription = resolvedContentDescription,
                onClick = onClick,
            )
            .padding(
                start = if (hasLabel) 2.dp else 4.dp,
                end = if (hasLabel) 10.dp else 4.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (hasLabel) Arrangement.spacedBy(8.dp) else Arrangement.Center,
    ) {
        leadingIcon(colors.ink)
        if (hasLabel) {
            val labelModifier = Modifier
                .then(
                    if (clampedAlpha < 1f) {
                        Modifier.graphicsLayer { alpha = clampedAlpha }
                    } else {
                        Modifier
                    },
                )
                .then(
                    if (clampedAlpha < 0.5f) {
                        Modifier.clearAndSetSemantics {}
                    } else {
                        Modifier
                    },
                )
            BasicText(
                text = label,
                style = textStyle.copy(color = colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = labelModifier,
            )
        }
    }
}

@Composable
fun EInkTopBar(
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 10.dp,
    backgroundColor: Color? = null,
    showElevationShadow: Boolean = true,
    leftContent: @Composable RowScope.() -> Unit,
    rightContent: @Composable RowScope.() -> Unit = {},
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val barBackground = backgroundColor ?: if (style.isTonal) colors.surface else colors.background
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (showElevationShadow && style.barShadowElevation > 0.dp) {
        Modifier
            .zIndex(1f)
            .shadow(
                elevation = style.barShadowElevation,
                shape = RectangleShape,
                clip = false,
                ambientColor = shadowTint,
                spotColor = shadowTint,
            )
    } else {
        Modifier
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .then(shadowModifier)
            .background(barBackground),
    ) {
        val uiSpacing = rememberResponsiveUiSpacing(viewportWidthDp = maxWidth)
        val safeHorizPad = horizontalPadding.coerceAtLeast(0.dp)
        val actionSpacing = uiSpacing.buttonSpacingDp
        val rightMaxWidth = ((maxWidth - safeHorizPad * 2 - actionSpacing).coerceAtLeast(120.dp)) * 0.56f
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = uiSpacing.barMinHeightDp)
                    .padding(horizontal = safeHorizPad, vertical = uiSpacing.barVerticalPaddingDp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(end = actionSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                    content = leftContent,
                )
                Row(
                    modifier = Modifier.widthIn(max = rightMaxWidth),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(actionSpacing),
                    content = rightContent,
                )
            }
            EInkDivider(thickness = style.barDividerWidth)
        }
    }
}

@Composable
fun EInkCollapseTitle(
    title: String,
    collapseContentDescription: String,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 32.dp)
            .eInkClickable(
                contentDescription = collapseContentDescription,
                onClick = onCollapse,
            )
            .padding(start = 2.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        VerticalChevronGlyph(
            color = colors.ink,
            directionDown = true,
            modifier = Modifier.size(16.dp),
        )
        BasicText(
            text = title,
            style = EInkTypography.headerTitle.copy(color = colors.ink),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun EInkCollapseTopBar(
    title: String,
    collapseContentDescription: String,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
    onSwipeLeft: (() -> Unit)? = null,
    onSwipeRight: (() -> Unit)? = null,
    horizontalPadding: Dp = 10.dp,
    enableSwipeGestures: Boolean = true,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val barBackground = if (style.isTonal) colors.surface else colors.background
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.barShadowElevation > 0.dp) {
        Modifier
            .zIndex(1f)
            .shadow(
                elevation = style.barShadowElevation,
                shape = RectangleShape,
                clip = false,
                ambientColor = shadowTint,
                spotColor = shadowTint,
            )
    } else {
        Modifier
    }
    val uiSpacing = rememberResponsiveUiSpacing()
    val safeHorizPad = (horizontalPadding.value.takeIf { it.isFinite() } ?: 10f).coerceAtLeast(0f).dp
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(shadowModifier)
            .background(barBackground),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = uiSpacing.barMinHeightDp)
                .then(
                    if (enableSwipeGestures) {
                        Modifier.eInkDirectionalSwipe(
                            verticalThreshold = 36.dp,
                            onSwipeDown = onCollapse,
                            onSwipeLeft = onSwipeLeft,
                            onSwipeRight = onSwipeRight,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = safeHorizPad, vertical = uiSpacing.barVerticalPaddingDp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkCollapseTitle(
                title = title,
                collapseContentDescription = collapseContentDescription,
                onCollapse = onCollapse,
                modifier = Modifier.weight(1f),
            )
        }
        EInkDivider(thickness = style.barDividerWidth)
    }
}

@Composable
fun EInkSegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 48.dp,
    horizontalPadding: Dp = 8.dp,
    useEqualWeights: Boolean = true,
    maxLines: Int = 2,
    textStyle: TextStyle = EInkTypography.button,
    shape: Shape = EInkButtonShape,
) {
    EInkSegmentedToggleFrame(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        modifier = modifier,
        minHeight = minHeight,
        horizontalPadding = horizontalPadding,
        useEqualWeights = useEqualWeights,
        shape = shape,
    ) { label, fgColor ->
        BasicText(
            text = label,
            style = textStyle.copy(
                color = fgColor,
                textAlign = TextAlign.Center,
            ),
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

data class EInkIconSegmentedOption(
    val contentDescription: String,
    val icon: @Composable (Color) -> Unit,
)

@Composable
fun EInkIconSegmentedToggle(
    options: List<EInkIconSegmentedOption>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 48.dp,
    horizontalPadding: Dp = 4.dp,
    useEqualWeights: Boolean = true,
    shape: Shape = EInkButtonShape,
) {
    EInkSegmentedToggleFrame(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        modifier = modifier,
        minHeight = minHeight,
        horizontalPadding = horizontalPadding,
        useEqualWeights = useEqualWeights,
        shape = shape,
        contentDescriptionFor = { it.contentDescription },
    ) { option, fgColor ->
        option.icon(fgColor)
    }
}

@Composable
internal fun <T> EInkSegmentedToggleFrame(
    options: List<T>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier,
    minHeight: Dp,
    horizontalPadding: Dp,
    useEqualWeights: Boolean,
    shape: Shape,
    contentDescriptionFor: (T) -> String? = { null },
    segmentContent: @Composable (option: T, fgColor: Color) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val innerRuleWidth = style.subtleBorderWidth
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = shape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .height(IntrinsicSize.Min)
            .then(shadowModifier)
            .clip(shape)
            .background(if (style.isTonal) colors.surfaceElevated else Color.Transparent, shape)
            .border(width = style.controlBorderWidth, color = colors.border, shape = shape),
    ) {
        options.forEachIndexed { index, option ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .width(innerRuleWidth)
                        .fillMaxHeight()
                        .background(colors.divider),
                )
            }
            val isSelected = index == selectedIndex
            val widthModifier = if (useEqualWeights) Modifier.weight(1f) else Modifier
            Box(
                modifier = widthModifier
                    .defaultMinSize(minHeight = minHeight)
                    .background(if (isSelected) colors.accent else Color.Transparent)
                    .semantics { selected = isSelected }
                    .eInkClickable(
                        role = Role.Tab,
                        contentDescription = contentDescriptionFor(option),
                    ) { onSelect(index) }
                    .padding(horizontal = horizontalPadding, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                segmentContent(option, if (isSelected) colors.onAccent else colors.ink)
            }
        }
    }
}
