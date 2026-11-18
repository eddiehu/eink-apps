package com.epod.podcasts.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Optically matched high-contrast vector glyphs drawn with crisp 2.dp strokes
 * on 20.dp viewports so E-Ink buttons never rely on misaligned font-fallback Unicode symbols.
 */
@Composable
fun SyncGlyph(
    color: Color,
    isSyncing: Boolean,
    modifier: Modifier = Modifier.size(20.dp),
) {
    Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        if (isSyncing) {
            val dotRadius = 2.dp.toPx()
            val spacing = size.width * 0.28f
            drawCircle(color = color, radius = dotRadius, center = Offset(cx - spacing, cy))
            drawCircle(color = color, radius = dotRadius, center = Offset(cx, cy))
            drawCircle(color = color, radius = dotRadius, center = Offset(cx + spacing, cy))
        } else {
            val strokeWidth = 2.dp.toPx()
            val radius = size.minDimension * 0.36f
            val startAngle = -55f
            val sweepAngle = 285f

            drawArc(
                color = color,
                startAngle = startAngle,
                sweepAngle = sweepAngle,
                useCenter = false,
                topLeft = Offset(cx - radius, cy - radius),
                size = Size(radius * 2f, radius * 2f),
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )

            // Directional arrowhead at the clockwise end of the 285° arc
            val endRad = (startAngle + sweepAngle) * (PI / 180.0)
            val rx = cos(endRad).toFloat()
            val ry = sin(endRad).toFloat()
            val tx = -sin(endRad).toFloat()
            val ty = cos(endRad).toFloat()
            val tip = Offset(cx + radius * rx, cy + radius * ry)
            val wingLen = size.minDimension * 0.19f
            val wingCos = 0.72f
            val wingSin = 0.69f

            val wingOuter = Offset(
                x = tip.x + (-tx * wingCos + rx * wingSin) * wingLen,
                y = tip.y + (-ty * wingCos + ry * wingSin) * wingLen,
            )
            val wingInner = Offset(
                x = tip.x + (-tx * wingCos - rx * wingSin) * wingLen,
                y = tip.y + (-ty * wingCos - ry * wingSin) * wingLen,
            )

            val arrowPath = Path().apply {
                moveTo(wingOuter.x, wingOuter.y)
                lineTo(tip.x, tip.y)
                lineTo(wingInner.x, wingInner.y)
            }
            drawPath(
                path = arrowPath,
                color = color,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

@Composable
fun SettingsGearGlyph(
    color: Color,
    modifier: Modifier = Modifier.size(20.dp),
) {
    Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val ringRadius = size.minDimension * 0.28f
        val toothInner = size.minDimension * 0.28f
        val toothOuter = size.minDimension * 0.43f
        val ringStroke = 2.dp.toPx()
        val toothStroke = 2.2.dp.toPx()

        drawCircle(
            color = color,
            radius = ringRadius,
            center = Offset(cx, cy),
            style = Stroke(width = ringStroke),
        )

        for (i in 0 until 8) {
            val angleRad = i * (PI / 4.0)
            val dx = cos(angleRad).toFloat()
            val dy = sin(angleRad).toFloat()
            drawLine(
                color = color,
                start = Offset(cx + dx * toothInner, cy + dy * toothInner),
                end = Offset(cx + dx * toothOuter, cy + dy * toothOuter),
                strokeWidth = toothStroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
fun CheckmarkGlyph(
    color: Color,
    modifier: Modifier = Modifier.size(16.dp),
) {
    Canvas(modifier = modifier) {
        val strokeWidth = 2.dp.toPx()
        val path = Path().apply {
            moveTo(size.width * 0.15f, size.height * 0.54f)
            lineTo(size.width * 0.40f, size.height * 0.78f)
            lineTo(size.width * 0.86f, size.height * 0.24f)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
fun ChevronGlyph(
    color: Color,
    directionLeft: Boolean,
    modifier: Modifier = Modifier.size(14.dp),
) {
    Canvas(modifier = modifier) {
        val strokeWidth = 2.dp.toPx()
        val path = Path().apply {
            if (directionLeft) {
                moveTo(size.width * 0.68f, size.height * 0.18f)
                lineTo(size.width * 0.28f, size.height * 0.50f)
                lineTo(size.width * 0.68f, size.height * 0.82f)
            } else {
                moveTo(size.width * 0.32f, size.height * 0.18f)
                lineTo(size.width * 0.72f, size.height * 0.50f)
                lineTo(size.width * 0.32f, size.height * 0.82f)
            }
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
fun PlayPauseGlyph(
    isPlaying: Boolean,
    color: Color,
    modifier: Modifier = Modifier.size(20.dp),
) {
    Canvas(modifier = modifier) {
        if (isPlaying) {
            val barWidth = size.width * 0.26f
            val gap = size.width * 0.22f
            val totalWidth = barWidth * 2f + gap
            val startX = (size.width - totalWidth) / 2f
            val topY = size.height * 0.1f
            val barHeight = size.height * 0.8f
            drawRect(
                color = color,
                topLeft = Offset(startX, topY),
                size = Size(barWidth, barHeight),
            )
            drawRect(
                color = color,
                topLeft = Offset(startX + barWidth + gap, topY),
                size = Size(barWidth, barHeight),
            )
        } else {
            val path = Path().apply {
                moveTo(size.width * 0.2f, size.height * 0.1f)
                lineTo(size.width * 0.88f, size.height * 0.5f)
                lineTo(size.width * 0.2f, size.height * 0.9f)
                close()
            }
            drawPath(path = path, color = color)
        }
    }
}

@Composable
fun BackArrowGlyph(
    color: Color,
    modifier: Modifier = Modifier.size(16.dp),
) {
    Canvas(modifier = modifier) {
        val stroke = 2.dp.toPx()
        val cy = size.height / 2f
        val leftX = stroke * 0.75f
        val rightX = size.width - stroke * 0.5f
        val headArm = size.height * 0.34f

        drawLine(
            color = color,
            start = Offset(leftX, cy),
            end = Offset(rightX, cy),
            strokeWidth = stroke,
            cap = StrokeCap.Square,
        )
        drawLine(
            color = color,
            start = Offset(leftX, cy),
            end = Offset(leftX + headArm, cy - headArm),
            strokeWidth = stroke,
            cap = StrokeCap.Square,
        )
        drawLine(
            color = color,
            start = Offset(leftX, cy),
            end = Offset(leftX + headArm, cy + headArm),
            strokeWidth = stroke,
            cap = StrokeCap.Square,
        )
    }
}
