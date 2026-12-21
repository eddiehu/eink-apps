package com.epod.eink.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import androidx.compose.foundation.interaction.MutableInteractionSource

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
    val style = EInkTheme.style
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
            val strokePx = (if (enabled) style.controlBorderWidth else 1.dp).toPx()
            val halfStroke = strokePx / 2f
            val thumbRadiusPx = metrics.thumbRadiusDp.dp.toPx()
            val thumbCenterXPx = metrics.thumbCenterXDp.dp.toPx()
            val thumbCenter = Offset(thumbCenterXPx, rOuter)

            if (checked && enabled) {
                drawRoundRect(
                    color = colors.accent,
                    cornerRadius = CornerRadius(rOuter, rOuter),
                )
                if (style.isTonal) {
                    drawCircle(
                        color = Color.Black.copy(alpha = 0.14f),
                        radius = thumbRadiusPx,
                        center = thumbCenter + Offset(0f, 1.dp.toPx()),
                    )
                }
                drawCircle(
                    color = colors.onAccent,
                    radius = thumbRadiusPx,
                    center = thumbCenter,
                )
            } else {
                val innerRadius = (rOuter - halfStroke).coerceAtLeast(0f)
                val innerSize = Size(size.width - strokePx, size.height - strokePx)
                val borderColor = if (enabled) colors.border else colors.borderDisabled
                val trackFillColor = if (style.isTonal) colors.trackUnfilled else colors.background
                drawRoundRect(
                    color = trackFillColor,
                    topLeft = Offset(halfStroke, halfStroke),
                    size = innerSize,
                    cornerRadius = CornerRadius(innerRadius, innerRadius),
                )
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(halfStroke, halfStroke),
                    size = innerSize,
                    cornerRadius = CornerRadius(innerRadius, innerRadius),
                    style = Stroke(width = strokePx),
                )
                if (enabled) {
                    if (style.isTonal) {
                        val thumbStrokePx = 1.dp.toPx()
                        val thumbHalfStroke = thumbStrokePx / 2f
                        drawCircle(
                            color = colors.surfaceElevated,
                            radius = thumbRadiusPx,
                            center = thumbCenter,
                        )
                        drawCircle(
                            color = colors.border,
                            radius = (thumbRadiusPx - thumbHalfStroke).coerceAtLeast(1f),
                            center = thumbCenter,
                            style = Stroke(width = thumbStrokePx),
                        )
                    } else {
                        drawCircle(
                            color = colors.inkSecondary,
                            radius = thumbRadiusPx,
                            center = thumbCenter,
                        )
                    }
                } else if (style.isTonal) {
                    drawCircle(
                        color = colors.inkDisabled,
                        radius = thumbRadiusPx,
                        center = thumbCenter,
                    )
                } else {
                    drawCircle(
                        color = colors.inkDisabled,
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
    val labelColor = if (enabled) colors.ink else colors.inkDisabled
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
                    style = EInkTypography.sectionLabel.copy(color = labelColor),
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
                    style = EInkTypography.sectionLabel.copy(color = labelColor),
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
