package com.epod.eink.ui.components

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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Optically matched high-contrast vector glyphs drawn with crisp 2.dp strokes
 * so E-Ink buttons never rely on misaligned font-fallback Unicode symbols.
 */
@Composable
fun SettingsGearGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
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
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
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
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(14.dp) else modifier) {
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
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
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
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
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
fun VerticalChevronGlyph(
    color: Color,
    directionDown: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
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

@Composable
fun DownloadArrowGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(12.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val cx = size.width / 2f
        val topY = size.height * 0.14f
        val tipY = size.height * 0.82f
        val headArm = size.width * 0.28f

        drawLine(
            color = color,
            start = Offset(cx, topY),
            end = Offset(cx, tipY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(cx - headArm, tipY - headArm),
            end = Offset(cx, tipY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(cx + headArm, tipY - headArm),
            end = Offset(cx, tipY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun PendingCircleGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(11.dp) else modifier) {
        val stroke = 1.6.dp.toPx()
        drawCircle(
            color = color,
            radius = (size.minDimension - stroke) * 0.36f,
            center = Offset(size.width / 2f, size.height / 2f),
            style = Stroke(width = stroke),
        )
    }
}

@Composable
fun CloseCrossGlyph(
    color: Color,
    modifier: Modifier = Modifier,
    strokeWidth: Dp? = 2.dp,
    insetFraction: Float = 0.22f,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val strokePx = strokeWidth?.toPx()
            ?: (size.minDimension * 0.14f).coerceAtLeast(1.6.dp.toPx())
        val clampedInset = insetFraction.coerceIn(0f, 0.45f)
        val insetX = size.width * clampedInset
        val insetY = size.height * clampedInset
        val endX = size.width - insetX
        val endY = size.height - insetY
        drawLine(
            color = color,
            start = Offset(insetX, insetY),
            end = Offset(endX, endY),
            strokeWidth = strokePx,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(endX, insetY),
            end = Offset(insetX, endY),
            strokeWidth = strokePx,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun PlusGlyph(
    color: Color,
    modifier: Modifier = Modifier,
    strokeWidth: Dp? = 2.dp,
    insetFraction: Float = 0.20f,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val strokePx = strokeWidth?.toPx()
            ?: (size.minDimension * 0.14f).coerceAtLeast(1.6.dp.toPx())
        val clampedInset = insetFraction.coerceIn(0f, 0.45f)
        val insetX = size.width * clampedInset
        val insetY = size.height * clampedInset
        val cx = size.width / 2f
        val cy = size.height / 2f
        drawLine(
            color = color,
            start = Offset(insetX, cy),
            end = Offset(size.width - insetX, cy),
            strokeWidth = strokePx,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(cx, insetY),
            end = Offset(cx, size.height - insetY),
            strokeWidth = strokePx,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun QueueNextGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    QueueLinesWithArrowGlyph(
        color = color,
        arrowUp = true,
        modifier = modifier,
    )
}

@Composable
fun QueueLastGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    QueueLinesWithArrowGlyph(
        color = color,
        arrowUp = false,
        modifier = modifier,
    )
}

@Composable
private fun QueueLinesWithArrowGlyph(
    color: Color,
    arrowUp: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(18.dp) else modifier) {
        val stroke = (size.minDimension * 0.105f).coerceAtLeast(1.5.dp.toPx())
        val strokeStyle = Stroke(
            width = stroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val w = size.width
        val h = size.height
        val arrowCx = w * 0.24f
        val topY = h * 0.22f
        val bottomY = h * 0.78f
        val wingX = w * 0.13f
        val wingY = h * 0.18f

        val arrowPath = Path().apply {
            if (arrowUp) {
                moveTo(arrowCx, bottomY)
                lineTo(arrowCx, topY)
                moveTo(arrowCx - wingX, topY + wingY)
                lineTo(arrowCx, topY)
                lineTo(arrowCx + wingX, topY + wingY)
            } else {
                moveTo(arrowCx, topY)
                lineTo(arrowCx, bottomY)
                moveTo(arrowCx - wingX, bottomY - wingY)
                lineTo(arrowCx, bottomY)
                lineTo(arrowCx + wingX, bottomY - wingY)
            }
        }
        drawPath(path = arrowPath, color = color, style = strokeStyle)

        val lineStartX = w * 0.48f
        val lineEndX = w * 0.88f
        for (yFrac in floatArrayOf(0.25f, 0.50f, 0.75f)) {
            val y = h * yFrac
            drawLine(
                color = color,
                start = Offset(lineStartX, y),
                end = Offset(lineEndX, y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
fun TrashGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(18.dp) else modifier) {
        val stroke = (size.minDimension * 0.10f).coerceAtLeast(1.5.dp.toPx())
        val strokeStyle = Stroke(
            width = stroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val w = size.width
        val h = size.height
        val lidY = h * 0.26f

        val handlePath = Path().apply {
            moveTo(w * 0.37f, lidY)
            lineTo(w * 0.37f, h * 0.14f)
            lineTo(w * 0.63f, h * 0.14f)
            lineTo(w * 0.63f, lidY)
        }
        drawPath(path = handlePath, color = color, style = strokeStyle)

        drawLine(
            color = color,
            start = Offset(w * 0.16f, lidY),
            end = Offset(w * 0.84f, lidY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )

        val binPath = Path().apply {
            moveTo(w * 0.24f, lidY)
            lineTo(w * 0.29f, h * 0.86f)
            lineTo(w * 0.71f, h * 0.86f)
            lineTo(w * 0.76f, lidY)
        }
        drawPath(path = binPath, color = color, style = strokeStyle)

        for (xFrac in floatArrayOf(0.42f, 0.58f)) {
            val x = w * xFrac
            drawLine(
                color = color,
                start = Offset(x, h * 0.42f),
                end = Offset(x, h * 0.71f),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
fun FeedGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val strokeStyle = Stroke(
            width = stroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val w = size.width
        val h = size.height
        val originX = w * 0.22f
        val originY = h * 0.78f

        drawCircle(
            color = color,
            radius = (stroke * 0.85f).coerceAtLeast(1.4.dp.toPx()),
            center = Offset(originX + stroke * 0.2f, originY - stroke * 0.2f),
        )

        val innerR = size.minDimension * 0.30f
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(originX - innerR, originY - innerR),
            size = Size(innerR * 2f, innerR * 2f),
            style = strokeStyle,
        )

        val outerR = size.minDimension * 0.58f
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(originX - outerR, originY - outerR),
            size = Size(outerR * 2f, outerR * 2f),
            style = strokeStyle,
        )
    }
}

@Composable
fun LaterBookmarkGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.26f, h * 0.16f)
            lineTo(w * 0.74f, h * 0.16f)
            lineTo(w * 0.74f, h * 0.84f)
            lineTo(w * 0.50f, h * 0.66f)
            lineTo(w * 0.26f, h * 0.84f)
            close()
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
fun BooksGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val strokeStyle = Stroke(
            width = stroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val w = size.width
        val h = size.height
        val spineTopY = h * 0.27f
        val spineBottomY = h * 0.81f
        val outerTopY = h * 0.20f
        val outerBottomY = h * 0.74f

        val pagesPath = Path().apply {
            moveTo(w * 0.50f, spineTopY)
            lineTo(w * 0.14f, outerTopY)
            lineTo(w * 0.14f, outerBottomY)
            lineTo(w * 0.50f, spineBottomY)
            lineTo(w * 0.86f, outerBottomY)
            lineTo(w * 0.86f, outerTopY)
            close()
        }
        drawPath(path = pagesPath, color = color, style = strokeStyle)
        drawLine(
            color = color,
            start = Offset(w * 0.50f, spineTopY),
            end = Offset(w * 0.50f, spineBottomY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun UpNextQueueGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val strokeStyle = Stroke(
            width = stroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val w = size.width
        val h = size.height
        val playPath = Path().apply {
            moveTo(w * 0.16f, h * 0.21f)
            lineTo(w * 0.33f, h * 0.31f)
            lineTo(w * 0.16f, h * 0.41f)
            close()
        }
        drawPath(path = playPath, color = color, style = strokeStyle)

        drawLine(
            color = color,
            start = Offset(w * 0.45f, h * 0.31f),
            end = Offset(w * 0.84f, h * 0.31f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(w * 0.16f, h * 0.54f),
            end = Offset(w * 0.84f, h * 0.54f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(w * 0.16f, h * 0.77f),
            end = Offset(w * 0.84f, h * 0.77f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun PodcastsGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val strokeStyle = Stroke(
            width = stroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val cx = size.width * 0.50f
        val cy = size.height * 0.44f
        val d = size.minDimension

        // Center broadcast dot
        drawCircle(
            color = color,
            radius = (stroke * 0.95f).coerceAtLeast(1.6.dp.toPx()),
            center = Offset(cx, cy),
        )

        // Inner left & right broadcast arcs
        val innerR = d * 0.22f
        drawArc(
            color = color,
            startAngle = 140f,
            sweepAngle = 80f,
            useCenter = false,
            topLeft = Offset(cx - innerR, cy - innerR),
            size = Size(innerR * 2f, innerR * 2f),
            style = strokeStyle,
        )
        drawArc(
            color = color,
            startAngle = -40f,
            sweepAngle = 80f,
            useCenter = false,
            topLeft = Offset(cx - innerR, cy - innerR),
            size = Size(innerR * 2f, innerR * 2f),
            style = strokeStyle,
        )

        // Outer left & right broadcast arcs
        val outerR = d * 0.39f
        drawArc(
            color = color,
            startAngle = 135f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(cx - outerR, cy - outerR),
            size = Size(outerR * 2f, outerR * 2f),
            style = strokeStyle,
        )
        drawArc(
            color = color,
            startAngle = -45f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(cx - outerR, cy - outerR),
            size = Size(outerR * 2f, outerR * 2f),
            style = strokeStyle,
        )

        // Stem beneath center dot
        drawLine(
            color = color,
            start = Offset(cx, cy + d * 0.14f),
            end = Offset(cx, size.height * 0.86f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(cx - d * 0.14f, size.height * 0.86f),
            end = Offset(cx + d * 0.14f, size.height * 0.86f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun SlidersGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val w = size.width
        val h = size.height
        val knobR = (size.minDimension * 0.095f).coerceAtLeast(1.8.dp.toPx())
        val leftX = w * 0.15f
        val rightX = w * 0.85f
        val rows = arrayOf(
            0.25f to 0.34f,
            0.50f to 0.66f,
            0.75f to 0.42f,
        )
        for ((yFrac, knobXFrac) in rows) {
            val y = h * yFrac
            val kx = w * knobXFrac
            if (kx - knobR > leftX) {
                drawLine(
                    color = color,
                    start = Offset(leftX, y),
                    end = Offset(kx - knobR, y),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
            if (kx + knobR < rightX) {
                drawLine(
                    color = color,
                    start = Offset(kx + knobR, y),
                    end = Offset(rightX, y),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
            drawCircle(
                color = color,
                radius = knobR,
                center = Offset(kx, y),
                style = Stroke(width = stroke),
            )
        }
    }
}

@Composable
fun DragHandleGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(18.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val startX = size.width * 0.18f
        val endX = size.width * 0.82f
        for (yFrac in floatArrayOf(0.28f, 0.50f, 0.72f)) {
            val y = size.height * yFrac
            drawLine(
                color = color,
                start = Offset(startX, y),
                end = Offset(endX, y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
fun SortDirectionGlyph(
    newestFirst: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(18.dp) else modifier) {
        val stroke = (size.minDimension * 0.105f).coerceAtLeast(1.5.dp.toPx())
        val strokeStyle = Stroke(
            width = stroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val w = size.width
        val h = size.height
        val arrowCx = w * 0.24f
        val topY = h * 0.20f
        val bottomY = h * 0.80f
        val wingX = w * 0.13f
        val wingY = h * 0.18f

        val arrowPath = Path().apply {
            if (newestFirst) {
                moveTo(arrowCx, topY)
                lineTo(arrowCx, bottomY)
                moveTo(arrowCx - wingX, bottomY - wingY)
                lineTo(arrowCx, bottomY)
                lineTo(arrowCx + wingX, bottomY - wingY)
            } else {
                moveTo(arrowCx, bottomY)
                lineTo(arrowCx, topY)
                moveTo(arrowCx - wingX, topY + wingY)
                lineTo(arrowCx, topY)
                lineTo(arrowCx + wingX, topY + wingY)
            }
        }
        drawPath(path = arrowPath, color = color, style = strokeStyle)

        val lineStartX = w * 0.48f
        val lineEndFracs = if (newestFirst) {
            floatArrayOf(0.88f, 0.74f, 0.60f)
        } else {
            floatArrayOf(0.60f, 0.74f, 0.88f)
        }
        val yFracs = floatArrayOf(0.24f, 0.50f, 0.76f)
        for (i in 0..2) {
            val y = h * yFracs[i]
            drawLine(
                color = color,
                start = Offset(lineStartX, y),
                end = Offset(w * lineEndFracs[i], y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}
