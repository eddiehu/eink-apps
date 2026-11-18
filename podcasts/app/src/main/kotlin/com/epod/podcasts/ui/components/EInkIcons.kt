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
            val strokeWidth = 1.9.dp.toPx()
            val radius = size.minDimension * 0.33f
            val startAngle = 45f
            val sweepAngle = 262f

            drawArc(
                color = color,
                startAngle = startAngle,
                sweepAngle = sweepAngle,
                useCenter = false,
                topLeft = Offset(cx - radius, cy - radius),
                size = Size(radius * 2f, radius * 2f),
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )

            // Symmetric isosceles arrowhead centered squarely on the circle ring at 305°
            val baseRad = Math.toRadians(305.0)
            val rx = cos(baseRad).toFloat()
            val ry = sin(baseRad).toFloat()
            val tx = -ry
            val ty = rx
            val baseX = cx + rx * radius
            val baseY = cy + ry * radius
            val wingHalf = strokeWidth * 1.45f
            val headLength = strokeWidth * 2.35f

            val arrowPath = Path().apply {
                moveTo(baseX + rx * wingHalf, baseY + ry * wingHalf)
                lineTo(baseX - rx * wingHalf, baseY - ry * wingHalf)
                lineTo(baseX + tx * headLength, baseY + ty * headLength)
                close()
            }
            drawPath(path = arrowPath, color = color)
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

@Composable
fun NotesGlyph(
    color: Color,
    modifier: Modifier = Modifier.size(16.dp),
) {
    Canvas(modifier = modifier) {
        val stroke = 2.dp.toPx()
        val leftX = size.width * 0.14f
        val fullRightX = size.width * 0.86f
        val shortRightX = size.width * 0.60f

        drawLine(
            color = color,
            start = Offset(leftX, size.height * 0.24f),
            end = Offset(fullRightX, size.height * 0.24f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(leftX, size.height * 0.50f),
            end = Offset(fullRightX, size.height * 0.50f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(leftX, size.height * 0.76f),
            end = Offset(shortRightX, size.height * 0.76f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun VerticalChevronGlyph(
    color: Color,
    directionDown: Boolean,
    modifier: Modifier = Modifier.size(16.dp),
) {
    Canvas(modifier = modifier) {
        val strokeWidth = 2.dp.toPx()
        val path = Path().apply {
            if (directionDown) {
                moveTo(size.width * 0.18f, size.height * 0.34f)
                lineTo(size.width * 0.50f, size.height * 0.68f)
                lineTo(size.width * 0.82f, size.height * 0.34f)
            } else {
                moveTo(size.width * 0.18f, size.height * 0.66f)
                lineTo(size.width * 0.50f, size.height * 0.32f)
                lineTo(size.width * 0.82f, size.height * 0.66f)
            }
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}
