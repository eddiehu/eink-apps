package com.epod.eink.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.theme.EInkTheme

/**
 * High-contrast E-Ink seek bar supporting both tap-to-seek and horizontal drag-to-seek.
 * Draws a 6dp outlined/filled bar and a 16dp solid thumb inside a configurable touch target.
 */
@Composable
fun EInkSeekBar(
    positionMs: Long,
    durationMs: Long,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = durationMs > 0L,
    touchHeight: Dp = 28.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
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
            .height(touchHeight)
            .semantics(mergeDescendants = true) {
                contentDescription = "Playback position"
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = if (durationMs > 0L) positionMs.coerceIn(0L, durationMs).toFloat() else 0f,
                    range = 0f..(durationMs.coerceAtLeast(1L).toFloat()),
                )
                if (enabled && durationMs > 0L) {
                    setProgress { targetValue ->
                        onSeekTo(targetValue.toLong().coerceIn(0L, durationMs))
                        true
                    }
                }
            }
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
            val activeColor = if (enabled) colors.accent else colors.inkDisabled
            val trackCorner = if (style.isTonal) CornerRadius(trackHeight / 2f, trackHeight / 2f) else CornerRadius.Zero

            // Unfilled track background (+ border only when trackBorderWidth > 0.dp)
            drawRoundRect(
                color = colors.trackUnfilled,
                topLeft = Offset(thumbRadius, trackTop),
                size = Size(usableWidth, trackHeight),
                cornerRadius = trackCorner,
            )
            if (style.trackBorderWidth > 0.dp) {
                drawRoundRect(
                    color = if (enabled) colors.border else colors.borderDisabled,
                    topLeft = Offset(thumbRadius, trackTop),
                    size = Size(usableWidth, trackHeight),
                    cornerRadius = trackCorner,
                    style = Stroke(width = style.trackBorderWidth.toPx()),
                )
            }

            // Filled progress bar
            val fillWidth = (thumbX - thumbRadius).coerceAtLeast(0f)
            if (fillWidth > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(thumbRadius, trackTop),
                    size = Size(fillWidth, trackHeight),
                    cornerRadius = trackCorner,
                )
            }

            val thumbCenter = Offset(thumbX, size.height / 2f)
            if (style.isTonal) {
                drawCircle(
                    color = Color.Black.copy(alpha = 0.16f),
                    radius = thumbRadius + 1.dp.toPx(),
                    center = thumbCenter + Offset(0f, 1.dp.toPx()),
                )
                drawCircle(
                    color = colors.surfaceElevated,
                    radius = thumbRadius + 1.5.dp.toPx(),
                    center = thumbCenter,
                )
            } else {
                // Contrast ring around thumb in strict E-Ink mode so it stays visible over solid ink fill
                drawCircle(
                    color = colors.background,
                    radius = thumbRadius + 1.5.dp.toPx(),
                    center = thumbCenter,
                )
            }
            drawCircle(
                color = activeColor,
                radius = thumbRadius,
                center = thumbCenter,
            )
        }
    }
}
