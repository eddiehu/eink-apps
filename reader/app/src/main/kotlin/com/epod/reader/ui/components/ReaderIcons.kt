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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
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
fun EyeGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    val baseModifier = if (modifier === Modifier) Modifier.size(14.dp) else modifier
    Canvas(
        modifier = baseModifier.semantics { contentDescription = "Seen" },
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
fun BookCoverFallback(
    title: String,
    author: String,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(
            text = title.ifBlank { "Untitled" },
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                textAlign = TextAlign.Center,
            ),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (author.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            BasicText(
                text = author,
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontWeight = FontWeight.Medium,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
