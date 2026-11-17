package com.epod.podcasts.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.podcasts.ui.theme.EInkTheme
import com.epod.podcasts.ui.theme.EInkTypography

/**
 * Zero-ripple, zero-animation clickable modifier for E-Ink screens.
 */
@Composable
fun Modifier.eInkClickable(
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return this.clickable(
        interactionSource = interactionSource,
        indication = null,
        enabled = enabled,
        onClick = onClick,
    )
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
            .background(colors.ink),
    )
}

@Composable
fun EInkButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    enabled: Boolean = true,
    minHeight: Dp = 48.dp,
    borderWidth: Dp = 2.dp,
    textStyle: TextStyle = EInkTypography.button,
) {
    val colors = EInkTheme.colors
    val bgColor = when {
        !enabled -> colors.background
        filled -> colors.ink
        else -> colors.background
    }
    val fgColor = when {
        !enabled -> colors.ink.copy(alpha = 0.45f)
        filled -> colors.background
        else -> colors.ink
    }
    val borderColor = if (enabled) colors.ink else colors.ink.copy(alpha = 0.45f)

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .background(bgColor)
            .border(width = borderWidth, color = borderColor)
            .eInkClickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = textStyle.copy(color = fgColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun EInkTopBar(
    modifier: Modifier = Modifier,
    leftContent: @Composable RowScope.() -> Unit,
    rightContent: @Composable RowScope.() -> Unit,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .background(colors.background)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            content = leftContent,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            content = rightContent,
        )
    }
    EInkDivider(thickness = 2.dp)
}

@Composable
fun EInkSegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 44.dp,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = modifier.border(width = 2.dp, color = colors.ink),
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = minHeight)
                    .background(if (selected) colors.ink else colors.background)
                    .eInkClickable { onSelect(index) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    style = EInkTypography.button.copy(
                        color = if (selected) colors.background else colors.ink,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun EInkPagerBar(
    currentPage: Int,
    totalPages: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val safeTotal = totalPages.coerceAtLeast(1)
    val safePage = currentPage.coerceIn(0, safeTotal - 1)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        EInkButton(
            text = "◀ Prev",
            onClick = onPrev,
            enabled = safePage > 0,
            minHeight = 44.dp,
            borderWidth = 1.5.dp,
        )
        BasicText(
            text = "${safePage + 1} / $safeTotal",
            style = EInkTypography.button.copy(color = colors.ink),
            maxLines = 1,
        )
        EInkButton(
            text = "Next ▶",
            onClick = onNext,
            enabled = safePage < safeTotal - 1,
            minHeight = 44.dp,
            borderWidth = 1.5.dp,
        )
    }
}

/**
 * High-contrast E-Ink seek bar supporting both tap-to-seek and horizontal drag-to-seek.
 * Draws a 6dp outlined/filled bar and a 16dp solid thumb with zero animation.
 */
@Composable
fun EInkSeekBar(
    positionMs: Long,
    durationMs: Long,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = durationMs > 0L,
) {
    val colors = EInkTheme.colors
    var dragFraction by remember(durationMs) { mutableStateOf<Float?>(null) }

    val committedFraction = if (durationMs > 0L) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val activeFraction = dragFraction ?: committedFraction

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
            .pointerInput(durationMs, enabled) {
                if (!enabled || durationMs <= 0L) return@pointerInput
                detectTapGestures { offset ->
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    val fraction = (offset.x / width).coerceIn(0f, 1f)
                    onSeekTo((fraction * durationMs).toLong())
                }
            }
            .pointerInput(durationMs, enabled) {
                if (!enabled || durationMs <= 0L) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        dragFraction = (offset.x / width).coerceIn(0f, 1f)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        dragFraction = (change.position.x / width).coerceIn(0f, 1f)
                    },
                    onDragEnd = {
                        val finalFrac = dragFraction
                        dragFraction = null
                        if (finalFrac != null) {
                            onSeekTo((finalFrac * durationMs).toLong())
                        }
                    },
                    onDragCancel = {
                        dragFraction = null
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp),
        ) {
            val trackHeight = 6.dp.toPx()
            val thumbRadius = 8.dp.toPx()
            val usableWidth = (size.width - thumbRadius * 2f).coerceAtLeast(1f)
            val trackTop = (size.height - trackHeight) / 2f
            val thumbX = thumbRadius + activeFraction * usableWidth

            // Unfilled track background + crisp border
            drawRect(
                color = colors.background,
                topLeft = Offset(thumbRadius, trackTop),
                size = Size(usableWidth, trackHeight),
            )
            drawRect(
                color = colors.ink,
                topLeft = Offset(thumbRadius, trackTop),
                size = Size(usableWidth, trackHeight),
                style = Stroke(width = 1.5.dp.toPx()),
            )

            // Filled progress bar
            val fillWidth = (thumbX - thumbRadius).coerceAtLeast(0f)
            if (fillWidth > 0f) {
                drawRect(
                    color = colors.ink,
                    topLeft = Offset(thumbRadius, trackTop),
                    size = Size(fillWidth, trackHeight),
                )
            }

            // Solid high-contrast thumb with thin contrast ring so it stays visible over solid fill
            drawCircle(
                color = colors.background,
                radius = thumbRadius + 1.5.dp.toPx(),
                center = Offset(thumbX, size.height / 2f),
            )
            drawCircle(
                color = colors.ink,
                radius = thumbRadius,
                center = Offset(thumbX, size.height / 2f),
            )
        }
    }
}

/**
 * Container that flips pages instantly when a horizontal swipe exceeds 64.dp on release.
 * Zero drag offset or scroll animation is rendered.
 */
@Composable
fun InstantPageFlipContainer(
    onNextPage: () -> Unit,
    onPrevPage: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.pointerInput(onNextPage, onPrevPage) {
            var totalDragX = 0f
            val thresholdPx = 64.dp.toPx()
            detectHorizontalDragGestures(
                onDragStart = { totalDragX = 0f },
                onHorizontalDrag = { _, dragAmount ->
                    totalDragX += dragAmount
                },
                onDragEnd = {
                    if (totalDragX <= -thresholdPx) {
                        onNextPage()
                    } else if (totalDragX >= thresholdPx) {
                        onPrevPage()
                    }
                    totalDragX = 0f
                },
                onDragCancel = { totalDragX = 0f },
            )
        },
        content = content,
    )
}
