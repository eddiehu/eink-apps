package com.epod.reader.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun CloudDownloadGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(14.dp) else modifier) {
        val stroke = 1.6.dp.toPx()
        val cx = size.width * 0.5f
        val topY = size.height * 0.14f
        val shaftBottom = size.height * 0.68f
        val headWing = size.width * 0.22f

        // Down arrow
        drawLine(
            color = color,
            start = Offset(cx, topY),
            end = Offset(cx, shaftBottom),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(cx - headWing, shaftBottom - headWing),
            end = Offset(cx, shaftBottom),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(cx + headWing, shaftBottom - headWing),
            end = Offset(cx, shaftBottom),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        // Base tray
        val trayY = size.height * 0.86f
        drawLine(
            color = color,
            start = Offset(size.width * 0.16f, trayY),
            end = Offset(size.width * 0.84f, trayY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun HeartGlyph(
    filled: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val baseModifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier
    val semanticsModifier = if (contentDescription != null) {
        baseModifier.semantics { this.contentDescription = contentDescription }
    } else {
        baseModifier
    }
    Canvas(modifier = semanticsModifier) {
        val w = size.width
        val h = size.height
        val stroke = (size.minDimension * 0.115f).coerceAtLeast(1.3.dp.toPx())
        val inset = if (filled) size.minDimension * 0.06f else stroke * 0.65f
        val left = inset
        val right = w - inset
        val top = inset + h * 0.04f
        val bottom = h - inset
        val cx = w * 0.5f
        val drawW = right - left
        val drawH = bottom - top

        val notchY = top + drawH * 0.28f
        val sideY = top + drawH * 0.34f

        val path = Path().apply {
            moveTo(cx, notchY)
            cubicTo(
                cx - drawW * 0.08f, top,
                left, top,
                left, sideY,
            )
            cubicTo(
                left, top + drawH * 0.56f,
                cx - drawW * 0.30f, top + drawH * 0.74f,
                cx, bottom,
            )
            cubicTo(
                cx + drawW * 0.30f, top + drawH * 0.74f,
                right, top + drawH * 0.56f,
                right, sideY,
            )
            cubicTo(
                right, top,
                cx + drawW * 0.08f, top,
                cx, notchY,
            )
            close()
        }

        if (filled) {
            drawPath(path = path, color = color)
        } else {
            drawPath(
                path = path,
                color = color,
                style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

@Composable
fun TocListGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.11f).coerceAtLeast(1.4.dp.toPx())
        val bulletRadius = (stroke * 0.65f).coerceAtLeast(1.1.dp.toPx())
        val bulletX = size.width * 0.18f
        val lineStartX = size.width * 0.36f
        val lineEndX = size.width * 0.88f
        val rowFractions = floatArrayOf(0.24f, 0.50f, 0.76f)
        for (fraction in rowFractions) {
            val y = size.height * fraction
            drawCircle(
                color = color,
                radius = bulletRadius,
                center = Offset(bulletX, y),
            )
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
fun BookmarkGlyph(
    color: Color,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.115f).coerceAtLeast(1.3.dp.toPx())
        val inset = if (filled) size.minDimension * 0.06f else stroke * 0.65f
        val left = (size.width * 0.22f).coerceAtLeast(inset)
        val right = (size.width * 0.78f).coerceAtMost(size.width - inset)
        val top = inset + size.height * 0.02f
        val bottom = size.height - inset
        val cx = size.width * 0.5f
        val notchY = bottom - (bottom - top) * 0.28f

        val path = Path().apply {
            moveTo(left, top)
            lineTo(right, top)
            lineTo(right, bottom)
            lineTo(cx, notchY)
            lineTo(left, bottom)
            close()
        }
        if (filled) {
            drawPath(path = path, color = color)
        } else {
            drawPath(
                path = path,
                color = color,
                style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

@Composable
fun ShareGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.11f).coerceAtLeast(1.3.dp.toPx())
        val inset = stroke * 0.65f
        val cx = size.width * 0.5f
        val arrowTop = inset + size.height * 0.02f
        val arrowShaftBottom = size.height * 0.66f
        val headWing = size.width * 0.19f

        // Upward arrow rising from inside the box
        drawLine(
            color = color,
            start = Offset(cx, arrowShaftBottom),
            end = Offset(cx, arrowTop),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        val headPath = Path().apply {
            moveTo(cx - headWing, arrowTop + headWing)
            lineTo(cx, arrowTop)
            lineTo(cx + headWing, arrowTop + headWing)
        }
        drawPath(
            path = headPath,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Open-top box at the bottom
        val boxLeft = (size.width * 0.17f).coerceAtLeast(inset)
        val boxRight = (size.width * 0.83f).coerceAtMost(size.width - inset)
        val boxTop = size.height * 0.45f
        val boxBottom = size.height - inset
        val topLipLeftEnd = size.width * 0.28f
        val topLipRightStart = size.width * 0.72f
        val boxPath = Path().apply {
            moveTo(topLipLeftEnd, boxTop)
            lineTo(boxLeft, boxTop)
            lineTo(boxLeft, boxBottom)
            lineTo(boxRight, boxBottom)
            lineTo(boxRight, boxTop)
            lineTo(topLipRightStart, boxTop)
        }
        drawPath(
            path = boxPath,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
fun EyeGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        drawEyeGlyph(color = color, withSlash = false)
    }
}

@Composable
fun EyeOffGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        drawEyeGlyph(color = color, withSlash = true)
    }
}

private fun DrawScope.drawEyeGlyph(
    color: Color,
    withSlash: Boolean,
) {
    val stroke = (size.minDimension * 0.105f).coerceAtLeast(1.3.dp.toPx())
    val cx = size.width * 0.5f
    val cy = size.height * 0.5f
    val leftX = size.width * 0.08f
    val rightX = size.width * 0.92f
    val eyePath = Path().apply {
        moveTo(leftX, cy)
        quadraticTo(cx, -size.height * 0.14f, rightX, cy)
        quadraticTo(cx, size.height * 1.14f, leftX, cy)
        close()
    }
    drawPath(
        path = eyePath,
        color = color,
        style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
    drawCircle(
        color = color,
        radius = size.minDimension * 0.13f,
        center = Offset(cx, cy),
    )
    if (withSlash) {
        drawLine(
            color = color,
            start = Offset(size.width * 0.16f, size.height * 0.16f),
            end = Offset(size.width * 0.84f, size.height * 0.84f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun BookCoverFallback(
    title: String,
    author: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surface)
            .padding(
                horizontal = if (compact) 5.dp else 8.dp,
                vertical = if (compact) 6.dp else 10.dp,
            ),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(
            text = title.ifBlank { "Untitled" },
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontWeight = FontWeight.Bold,
                fontSize = if (compact) 11.sp else 13.sp,
                lineHeight = if (compact) 14.sp else 16.sp,
                textAlign = TextAlign.Center,
            ),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (author.isNotBlank()) {
            Spacer(modifier = Modifier.height(if (compact) 4.dp else 6.dp))
            BasicText(
                text = author,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontWeight = FontWeight.Medium,
                    fontSize = if (compact) 10.sp else 11.sp,
                    lineHeight = if (compact) 13.sp else 14.sp,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun AlignLeftGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    HorizontalLinesGlyph(
        color = color,
        endFractions = floatArrayOf(0.88f, 0.60f, 0.88f, 0.52f),
        modifier = modifier,
    )
}

@Composable
fun AlignJustifyGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    HorizontalLinesGlyph(
        color = color,
        endFractions = floatArrayOf(0.88f, 0.88f, 0.88f, 0.88f),
        modifier = modifier,
    )
}

@Composable
private fun HorizontalLinesGlyph(
    color: Color,
    endFractions: FloatArray,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(15.dp) else modifier) {
        val stroke = 1.5.dp.toPx()
        val startX = 0.12f * size.width
        val yFractions = floatArrayOf(0.18f, 0.39f, 0.61f, 0.82f)
        for (i in yFractions.indices) {
            val y = yFractions[i] * size.height
            drawLine(
                color = color,
                start = Offset(startX, y),
                end = Offset(endFractions[i] * size.width, y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
fun ThemeAutoGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(15.dp) else modifier) {
        val stroke = 1.5.dp.toPx()
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val r = size.minDimension * 0.42f
        drawCircle(
            color = color,
            radius = r,
            center = Offset(cx, cy),
            style = Stroke(width = stroke),
        )
        drawArc(
            color = color,
            startAngle = 90f,
            sweepAngle = 180f,
            useCenter = true,
            topLeft = Offset(cx - r, cy - r),
            size = Size(r * 2f, r * 2f),
        )
    }
}

@Composable
fun ThemeDaySunGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(15.dp) else modifier) {
        val stroke = 1.5.dp.toPx()
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val innerR = size.minDimension * 0.31f
        val outerR = size.minDimension * 0.45f
        drawCircle(
            color = color,
            radius = size.minDimension * 0.20f,
            center = Offset(cx, cy),
            style = Stroke(width = stroke),
        )
        for (step in 0 until 8) {
            val angleRad = (step * 45.0) * (PI / 180.0)
            val cosA = cos(angleRad).toFloat()
            val sinA = sin(angleRad).toFloat()
            drawLine(
                color = color,
                start = Offset(cx + innerR * cosA, cy + innerR * sinA),
                end = Offset(cx + outerR * cosA, cy + outerR * sinA),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
fun ThemeNightMoonGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(15.dp) else modifier) {
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val r = size.minDimension * 0.42f
        val innerR = size.minDimension * 0.36f
        val innerCx = cx + r * 0.48f
        val innerCy = cy - r * 0.32f
        val outerCircle = Path().apply {
            addOval(Rect(cx - r, cy - r, cx + r, cy + r))
        }
        val innerCircle = Path().apply {
            addOval(Rect(innerCx - innerR, innerCy - innerR, innerCx + innerR, innerCy + innerR))
        }
        val crescentPath = Path().apply {
            op(outerCircle, innerCircle, PathOperation.Difference)
        }
        drawPath(path = crescentPath, color = color)
    }
}

@Composable
fun SingleColumnGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(15.dp) else modifier) {
        drawRect(
            color = color,
            topLeft = Offset(size.width * 0.26f, size.height * 0.14f),
            size = Size(size.width * 0.48f, size.height * 0.72f),
            style = Stroke(width = 1.5.dp.toPx(), join = StrokeJoin.Miter),
        )
    }
}

@Composable
fun DualColumnGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(15.dp) else modifier) {
        val stroke = Stroke(width = 1.5.dp.toPx(), join = StrokeJoin.Miter)
        val top = size.height * 0.14f
        val pageHeight = size.height * 0.72f
        val pageWidth = size.width * 0.36f
        drawRect(
            color = color,
            topLeft = Offset(size.width * 0.10f, top),
            size = Size(pageWidth, pageHeight),
            style = stroke,
        )
        drawRect(
            color = color,
            topLeft = Offset(size.width * 0.54f, top),
            size = Size(pageWidth, pageHeight),
            style = stroke,
        )
    }
}

@Composable
fun CompactGridViewGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val inset = size.minDimension * 0.08f
        val gap = size.minDimension * 0.10f
        val cell = (size.minDimension - inset * 2f - gap * 2f) / 3f
        val corner = CornerRadius(0.8.dp.toPx(), 0.8.dp.toPx())
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(
                        x = inset + col * (cell + gap),
                        y = inset + row * (cell + gap),
                    ),
                    size = Size(cell, cell),
                    cornerRadius = corner,
                )
            }
        }
    }
}

@Composable
fun LargeGridViewGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val inset = size.minDimension * 0.08f
        val gap = size.minDimension * 0.14f
        val cell = (size.minDimension - inset * 2f - gap) / 2f
        val corner = CornerRadius(1.2.dp.toPx(), 1.2.dp.toPx())
        for (row in 0 until 2) {
            for (col in 0 until 2) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(
                        x = inset + col * (cell + gap),
                        y = inset + row * (cell + gap),
                    ),
                    size = Size(cell, cell),
                    cornerRadius = corner,
                )
            }
        }
    }
}

@Composable
fun ListViewGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val inset = size.minDimension * 0.08f
        val rowHeight = size.height * 0.16f
        val bulletWidth = size.width * 0.16f
        val barStart = inset + bulletWidth + size.width * 0.10f
        val barWidth = (size.width - inset - barStart).coerceAtLeast(0f)
        val corner = CornerRadius(0.9.dp.toPx(), 0.9.dp.toPx())
        val rowCenters = floatArrayOf(0.20f, 0.50f, 0.80f)
        for (cyFraction in rowCenters) {
            val top = size.height * cyFraction - rowHeight * 0.5f
            drawRoundRect(
                color = color,
                topLeft = Offset(inset, top),
                size = Size(bulletWidth, rowHeight),
                cornerRadius = corner,
            )
            drawRoundRect(
                color = color,
                topLeft = Offset(barStart, top),
                size = Size(barWidth, rowHeight),
                cornerRadius = corner,
            )
        }
    }
}

@Composable
fun SortArrowsGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.11f).coerceAtLeast(1.4.dp.toPx())
        val w = size.width
        val h = size.height
        val topY = h * 0.16f
        val bottomY = h * 0.84f
        val wingX = w * 0.16f
        val wingY = h * 0.18f

        // Left arrow pointing up
        val upX = w * 0.32f
        val upPath = Path().apply {
            moveTo(upX, bottomY)
            lineTo(upX, topY)
            moveTo(upX - wingX, topY + wingY)
            lineTo(upX, topY)
            lineTo(upX + wingX, topY + wingY)
        }
        drawPath(
            path = upPath,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Right arrow pointing down
        val downX = w * 0.68f
        val downPath = Path().apply {
            moveTo(downX, topY)
            lineTo(downX, bottomY)
            moveTo(downX - wingX, bottomY - wingY)
            lineTo(downX, bottomY)
            lineTo(downX + wingX, bottomY - wingY)
        }
        drawPath(
            path = downPath,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
fun MoreHorizontalGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val dotRadius = (size.minDimension * 0.095f).coerceAtLeast(1.3.dp.toPx())
        val cy = size.height * 0.5f
        val xFractions = floatArrayOf(0.22f, 0.50f, 0.78f)
        for (fraction in xFractions) {
            drawCircle(
                color = color,
                radius = dotRadius,
                center = Offset(size.width * fraction, cy),
            )
        }
    }
}

@Composable
fun ExternalLinkGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(12.dp) else modifier) {
        val stroke = (size.minDimension * 0.13f).coerceAtLeast(1.5.dp.toPx())
        val pad = stroke * 0.5f
        val left = pad
        val right = size.width - pad
        val top = pad
        val bottom = size.height - pad
        val headLen = (right - left) * 0.56f

        drawLine(
            color = color,
            start = Offset(left + stroke * 0.35f, bottom - stroke * 0.35f),
            end = Offset(right, top),
            strokeWidth = stroke,
            cap = StrokeCap.Square,
        )
        drawLine(
            color = color,
            start = Offset(right - headLen, top),
            end = Offset(right, top),
            strokeWidth = stroke,
            cap = StrokeCap.Square,
        )
        drawLine(
            color = color,
            start = Offset(right, top),
            end = Offset(right, top + headLen),
            strokeWidth = stroke,
            cap = StrokeCap.Square,
        )
    }
}

@Composable
fun RestartGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.115f).coerceAtLeast(1.4.dp.toPx())
        val strokeStyle = Stroke(
            width = stroke,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val cx = size.width * 0.5f
        val cy = size.height * 0.54f
        val radius = size.minDimension * 0.34f
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 270f,
            useCenter = false,
            topLeft = Offset(cx - radius, cy - radius),
            size = Size(radius * 2f, radius * 2f),
            style = strokeStyle,
        )
        val tipX = cx - stroke * 0.25f
        val tipY = cy - radius
        val wingX = size.width * 0.17f
        val wingY = size.height * 0.13f
        val arrowPath = Path().apply {
            moveTo(tipX + wingX, tipY - wingY)
            lineTo(tipX, tipY)
            lineTo(tipX + wingX, tipY + wingY)
        }
        drawPath(
            path = arrowPath,
            color = color,
            style = strokeStyle,
        )
    }
}

@Composable
fun SeriesStackGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val strokeWidth = (size.minDimension * 0.11f).coerceIn(1.1.dp.toPx(), 1.4.dp.toPx())
        val frontStroke = Stroke(width = strokeWidth, cap = StrokeCap.Square, join = StrokeJoin.Miter)
        val backStroke = Stroke(width = strokeWidth, cap = StrokeCap.Butt, join = StrokeJoin.Miter)
        val pad = strokeWidth * 0.6f
        val usableW = (size.width - pad * 2f).coerceAtLeast(1f)
        val usableH = (size.height - pad * 2f).coerceAtLeast(1f)
        val stepX = usableW * 0.24f
        val stepY = usableH * 0.24f

        val frontLeft = pad
        val frontTop = pad + stepY
        val frontWidth = usableW - stepX
        val frontHeight = usableH - stepY
        drawRect(
            color = color,
            topLeft = Offset(frontLeft, frontTop),
            size = Size(frontWidth, frontHeight),
            style = frontStroke,
        )

        val backLeft = frontLeft + stepX
        val backTop = pad
        val backRight = size.width - pad
        val backBottom = frontTop + frontHeight - stepY
        val backPath = Path().apply {
            moveTo(backLeft, frontTop)
            lineTo(backLeft, backTop)
            lineTo(backRight, backTop)
            lineTo(backRight, backBottom)
            lineTo(frontLeft + frontWidth, backBottom)
        }
        drawPath(
            path = backPath,
            color = color,
            style = backStroke,
        )
    }
}

@Composable
fun XRayGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val w = size.width
        val h = size.height
        val mainCx = w * 0.44f
        val mainCy = h * 0.54f
        val rx = w * 0.36f
        val ry = h * 0.38f
        val mainPath = Path().apply {
            moveTo(mainCx, mainCy - ry)
            quadraticTo(mainCx + rx * 0.14f, mainCy - ry * 0.14f, mainCx + rx, mainCy)
            quadraticTo(mainCx + rx * 0.14f, mainCy + ry * 0.14f, mainCx, mainCy + ry)
            quadraticTo(mainCx - rx * 0.14f, mainCy + ry * 0.14f, mainCx - rx, mainCy)
            quadraticTo(mainCx - rx * 0.14f, mainCy - ry * 0.14f, mainCx, mainCy - ry)
            close()
        }
        drawPath(path = mainPath, color = color)

        val smallCx = w * 0.80f
        val smallCy = h * 0.22f
        val srx = w * 0.15f
        val sry = h * 0.16f
        val smallPath = Path().apply {
            moveTo(smallCx, smallCy - sry)
            quadraticTo(smallCx + srx * 0.18f, smallCy - sry * 0.18f, smallCx + srx, smallCy)
            quadraticTo(smallCx + srx * 0.18f, smallCy + sry * 0.18f, smallCx, smallCy + sry)
            quadraticTo(smallCx - srx * 0.18f, smallCy + sry * 0.18f, smallCx - srx, smallCy)
            quadraticTo(smallCx - srx * 0.18f, smallCy - sry * 0.18f, smallCx, smallCy - sry)
            close()
        }
        drawPath(path = smallPath, color = color)
    }
}

@Composable
fun IndexingProgressRingGlyph(
    progress: Float,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val clampedProgress = progress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    Canvas(modifier = if (modifier === Modifier) Modifier.size(13.dp) else modifier) {
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val ringStroke = 1.2.dp.toPx()
        val r = (size.minDimension - ringStroke) * 0.5f
        drawCircle(
            color = color,
            radius = r,
            center = Offset(cx, cy),
            style = Stroke(width = ringStroke),
        )
        if (clampedProgress > 0f) {
            val pieRadius = (size.minDimension * 0.5f - 1.8.dp.toPx()).coerceAtLeast(1f)
            val sweep = if (clampedProgress >= 1f) {
                360f
            } else {
                (clampedProgress * 360f).coerceAtLeast(18f)
            }
            drawArc(
                color = color,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = true,
                topLeft = Offset(cx - pieRadius, cy - pieRadius),
                size = Size(pieRadius * 2f, pieRadius * 2f),
            )
        }
    }
}

@Composable
fun FolderGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.11f).coerceAtLeast(1.3.dp.toPx())
        val inset = stroke * 0.65f
        val left = inset
        val right = size.width - inset
        val top = inset + size.height * 0.08f
        val bottom = size.height - inset - size.height * 0.06f
        val tabRight = left + (right - left) * 0.42f
        val tabDrop = top + (bottom - top) * 0.22f
        val path = Path().apply {
            moveTo(left, top)
            lineTo(tabRight - size.width * 0.06f, top)
            lineTo(tabRight + size.width * 0.06f, tabDrop)
            lineTo(right, tabDrop)
            lineTo(right, bottom)
            lineTo(left, bottom)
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
fun PlusGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.125f).coerceAtLeast(1.5.dp.toPx())
        val pad = size.minDimension * 0.18f
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        drawLine(
            color = color,
            start = Offset(cx, pad),
            end = Offset(cx, size.height - pad),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(pad, cy),
            end = Offset(size.width - pad, cy),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun ChevronGlyph(
    expanded: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(14.dp) else modifier) {
        val stroke = (size.minDimension * 0.13f).coerceAtLeast(1.4.dp.toPx())
        val w = size.width
        val h = size.height
        val path = Path().apply {
            if (expanded) {
                moveTo(w * 0.22f, h * 0.36f)
                lineTo(w * 0.50f, h * 0.66f)
                lineTo(w * 0.78f, h * 0.36f)
            } else {
                moveTo(w * 0.36f, h * 0.22f)
                lineTo(w * 0.66f, h * 0.50f)
                lineTo(w * 0.36f, h * 0.78f)
            }
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
fun UnreadDotGlyph(
    filled: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
    showInnerDot: Boolean = true,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.12f).coerceAtLeast(1.4.dp.toPx())
        val cx = size.width * 0.5f
        val cy = size.height * 0.5f
        val outerR = (size.minDimension * 0.36f).coerceAtLeast(2f)
        if (filled) {
            drawCircle(
                color = color,
                radius = outerR,
                center = Offset(cx, cy),
            )
        } else {
            drawCircle(
                color = color,
                radius = outerR,
                center = Offset(cx, cy),
                style = Stroke(width = stroke),
            )
            if (showInnerDot) {
                // Small inner dot to indicate unread filter toggle
                drawCircle(
                    color = color,
                    radius = (outerR * 0.38f).coerceAtLeast(1.5f),
                    center = Offset(cx, cy),
                )
            }
        }
    }
}

@Composable
fun EditPencilGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = (size.minDimension * 0.11f).coerceAtLeast(1.3.dp.toPx())
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.18f, h * 0.82f)
            lineTo(w * 0.24f, h * 0.60f)
            lineTo(w * 0.68f, h * 0.16f)
            lineTo(w * 0.84f, h * 0.32f)
            lineTo(w * 0.40f, h * 0.76f)
            close()
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}
