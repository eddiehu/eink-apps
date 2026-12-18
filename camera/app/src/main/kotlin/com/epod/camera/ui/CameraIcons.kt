package com.epod.camera.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.epod.camera.model.FlashMode
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.TrashGlyph

/**
 * Custom Canvas vector glyphs for Camera UI so no emoji or font-fallback glyphs are used.
 */
@Composable
fun CameraLensGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val w = size.width
        val h = size.height
        val bodyPath = Path().apply {
            moveTo(w * 0.14f, h * 0.30f)
            lineTo(w * 0.32f, h * 0.30f)
            lineTo(w * 0.38f, h * 0.18f)
            lineTo(w * 0.62f, h * 0.18f)
            lineTo(w * 0.68f, h * 0.30f)
            lineTo(w * 0.86f, h * 0.30f)
            lineTo(w * 0.86f, h * 0.80f)
            lineTo(w * 0.14f, h * 0.80f)
            close()
        }
        drawPath(
            path = bodyPath,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        drawCircle(
            color = color,
            radius = size.minDimension * 0.17f,
            center = Offset(w * 0.50f, h * 0.55f),
            style = Stroke(width = stroke),
        )
    }
}

@Composable
fun ShutterButtonGlyph(
    ringColor: Color,
    fillColor: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(56.dp) else modifier) {
        val outerStroke = 2.5.dp.toPx()
        val radius = size.minDimension / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        drawCircle(
            color = ringColor,
            radius = radius - outerStroke / 2f,
            center = center,
            style = Stroke(width = outerStroke),
        )
        val innerRadius = (radius - outerStroke - 4.dp.toPx()).coerceAtLeast(4.dp.toPx())
        if (enabled) {
            drawCircle(
                color = fillColor,
                radius = innerRadius,
                center = center,
            )
        } else {
            drawCircle(
                color = ringColor,
                radius = innerRadius,
                center = center,
                style = Stroke(width = 1.5.dp.toPx()),
            )
        }
    }
}

@Composable
fun FlashGlyph(
    mode: FlashMode,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(16.dp) else modifier) {
        val stroke = 1.6.dp.toPx()
        val w = size.width
        val h = size.height
        val bolt = Path().apply {
            moveTo(w * 0.56f, h * 0.12f)
            lineTo(w * 0.24f, h * 0.54f)
            lineTo(w * 0.48f, h * 0.54f)
            lineTo(w * 0.40f, h * 0.88f)
            lineTo(w * 0.76f, h * 0.44f)
            lineTo(w * 0.52f, h * 0.44f)
            close()
        }
        if (mode == FlashMode.ON) {
            drawPath(path = bolt, color = color)
        } else {
            drawPath(
                path = bolt,
                color = color,
                style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
        when (mode) {
            FlashMode.OFF -> {
                drawLine(
                    color = color,
                    start = Offset(w * 0.14f, h * 0.16f),
                    end = Offset(w * 0.86f, h * 0.84f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
            FlashMode.AUTO -> {
                // Crisp mini "A" indicator in bottom-right
                val ax1 = w * 0.72f
                val ax2 = w * 0.82f
                val ax3 = w * 0.92f
                val ayTop = h * 0.62f
                val ayBot = h * 0.90f
                val aPath = Path().apply {
                    moveTo(ax1, ayBot)
                    lineTo(ax2, ayTop)
                    lineTo(ax3, ayBot)
                    moveTo(w * 0.75f, h * 0.80f)
                    lineTo(w * 0.89f, h * 0.80f)
                }
                drawPath(
                    path = aPath,
                    color = color,
                    style = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            FlashMode.ON -> Unit
        }
    }
}

@Composable
fun FilmRollCanisterGlyph(
    strokeColor: Color,
    fillColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(48.dp, 46.dp) else modifier) {
        val stroke = 1.6.dp.toPx()
        val w = size.width
        val h = size.height

        val bodyLeft = w * 0.10f
        val bodyRight = w * 0.78f
        val bodyTop = h * 0.24f
        val bodyBottom = h * 0.86f
        val bodyCenterX = (bodyLeft + bodyRight) * 0.5f

        val capLeft = w * 0.06f
        val capRight = w * 0.82f
        val topCapTop = h * 0.16f
        val botCapBottom = h * 0.94f

        val spoolWidth = w * 0.22f
        val spoolLeft = bodyCenterX - spoolWidth * 0.5f
        val spoolTop = h * 0.06f

        val tongueRight = w * 0.94f
        val tonguePath = Path().apply {
            moveTo(bodyRight, h * 0.44f)
            lineTo(tongueRight, h * 0.55f)
            lineTo(tongueRight, h * 0.78f)
            lineTo(bodyRight, h * 0.78f)
            close()
        }

        // Protruding film leader tongue on the right side
        drawPath(path = tonguePath, color = fillColor)
        drawPath(
            path = tonguePath,
            color = strokeColor,
            style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )

        // Centered top spool knob
        drawRoundRect(
            color = fillColor,
            topLeft = Offset(spoolLeft, spoolTop),
            size = Size(spoolWidth, topCapTop - spoolTop),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
        )
        drawRoundRect(
            color = strokeColor,
            topLeft = Offset(spoolLeft, spoolTop),
            size = Size(spoolWidth, topCapTop - spoolTop),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
            style = Stroke(width = stroke),
        )

        // Main canister body box for the stock code label
        drawRect(
            color = fillColor,
            topLeft = Offset(bodyLeft, bodyTop),
            size = Size(bodyRight - bodyLeft, bodyBottom - bodyTop),
        )
        drawRect(
            color = strokeColor,
            topLeft = Offset(bodyLeft, bodyTop),
            size = Size(bodyRight - bodyLeft, bodyBottom - bodyTop),
            style = Stroke(width = stroke),
        )

        // Top & bottom horizontal rim caps
        val capRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
        drawRoundRect(
            color = fillColor,
            topLeft = Offset(capLeft, topCapTop),
            size = Size(capRight - capLeft, bodyTop - topCapTop),
            cornerRadius = capRadius,
        )
        drawRoundRect(
            color = strokeColor,
            topLeft = Offset(capLeft, topCapTop),
            size = Size(capRight - capLeft, bodyTop - topCapTop),
            cornerRadius = capRadius,
            style = Stroke(width = stroke),
        )

        drawRoundRect(
            color = fillColor,
            topLeft = Offset(capLeft, bodyBottom),
            size = Size(capRight - capLeft, botCapBottom - bodyBottom),
            cornerRadius = capRadius,
        )
        drawRoundRect(
            color = strokeColor,
            topLeft = Offset(capLeft, bodyBottom),
            size = Size(capRight - capLeft, botCapBottom - bodyBottom),
            cornerRadius = capRadius,
            style = Stroke(width = stroke),
        )
    }
}

@Composable
fun GalleryGridGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = if (modifier === Modifier) Modifier.size(20.dp) else modifier) {
        val stroke = 1.8.dp.toPx()
        val pad = size.minDimension * 0.14f
        val gap = size.minDimension * 0.12f
        val cell = ((size.minDimension - pad * 2f - gap) / 2f).coerceAtLeast(2f)
        val radius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
        for (row in 0..1) {
            for (col in 0..1) {
                val left = pad + col * (cell + gap)
                val top = pad + row * (cell + gap)
                drawRoundRect(
                    color = color,
                    topLeft = Offset(left, top),
                    size = Size(cell, cell),
                    cornerRadius = radius,
                    style = Stroke(width = stroke),
                )
            }
        }
    }
}

@Composable
fun GearGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    SettingsGearGlyph(color = color, modifier = modifier)
}

@Composable
fun CheckmarkIcon(
    color: Color,
    modifier: Modifier = Modifier,
) {
    CheckmarkGlyph(color = color, modifier = modifier)
}

@Composable
fun TrashIcon(
    color: Color,
    modifier: Modifier = Modifier,
) {
    TrashGlyph(color = color, modifier = modifier)
}

@Composable
fun CloseIcon(
    color: Color,
    modifier: Modifier = Modifier,
) {
    CloseCrossGlyph(color = color, modifier = modifier)
}
