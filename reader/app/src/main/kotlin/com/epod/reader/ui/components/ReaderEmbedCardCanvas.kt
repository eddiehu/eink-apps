package com.epod.reader.ui.components

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.EmbedCardMetrics
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import java.util.Locale
import kotlin.math.roundToInt

private val VIDEO_EMBED_KINDS = setOf(
    EmbedKind.YOUTUBE,
    EmbedKind.VIMEO,
    EmbedKind.VIDEO,
)

internal fun DrawScope.drawEmbedSlice(
    slice: PageSlice.EmbedSlice,
    thumbnail: ImageBitmap?,
    metrics: EmbedCardMetrics,
    canOpenExternalUrls: Boolean,
    surfaceColor: Color,
    borderColor: Color,
    dividerColor: Color,
    accentColor: Color,
    inkColor: Color,
    inkArgb: Int,
    accentArgb: Int,
    borderWidth: Dp,
    providerPaint: TextPaint,
    titlePaint: TextPaint,
    urlPaint: TextPaint,
    metaPaint: TextPaint,
    bodyFallbackPaint: TextPaint,
    primaryPath: Path,
    secondaryPath: Path,
    cachedTitleLayout: StaticLayout? = null,
    cachedFallbackBodyLayout: StaticLayout? = null,
) {
    val cardLeft = slice.xPx.toFloat()
    val cardTop = slice.yPx.toFloat()
    val cardWidth = slice.widthPx.toFloat().coerceAtLeast(1f)
    val cardHeight = slice.heightPx.toFloat().coerceAtLeast(1f)
    val nativeCanvas = drawContext.canvas.nativeCanvas

    drawRect(
        color = surfaceColor,
        topLeft = Offset(cardLeft, cardTop),
        size = Size(cardWidth, cardHeight),
    )

    if (slice.thumbnailHeightPx > 0) {
        val dstW = slice.widthPx.coerceAtLeast(1)
        val dstH = slice.thumbnailHeightPx.coerceAtLeast(1)
        if (thumbnail != null && thumbnail.width > 0 && thumbnail.height > 0) {
            val srcW = thumbnail.width
            val srcH = thumbnail.height
            val dstAspect = dstW.toFloat() / dstH.toFloat()
            val srcAspect = srcW.toFloat() / srcH.toFloat()
            val cropW: Int
            val cropH: Int
            val cropX: Int
            val cropY: Int
            if (srcAspect > dstAspect) {
                cropH = srcH
                cropW = (srcH * dstAspect).roundToInt().coerceIn(1, srcW)
                cropX = ((srcW - cropW) / 2).coerceAtLeast(0)
                cropY = 0
            } else {
                cropW = srcW
                cropH = (srcW / dstAspect).roundToInt().coerceIn(1, srcH)
                cropX = 0
                cropY = ((srcH - cropH) / 2).coerceAtLeast(0)
            }
            drawImage(
                image = thumbnail,
                srcOffset = IntOffset(cropX, cropY),
                srcSize = IntSize(cropW, cropH),
                dstOffset = IntOffset(slice.xPx, slice.yPx),
                dstSize = IntSize(dstW, dstH),
            )
        }

        if (slice.kind in VIDEO_EMBED_KINDS) {
            val cx = cardLeft + cardWidth * 0.5f
            val cy = cardTop + dstH * 0.5f
            val radiusPx = 20.dp.toPx().coerceAtMost(minOf(dstW, dstH) * 0.38f)
            if (radiusPx >= 6f) {
                drawCircle(
                    color = surfaceColor,
                    radius = radiusPx,
                    center = Offset(cx, cy),
                )
                drawCircle(
                    color = inkColor,
                    radius = radiusPx,
                    center = Offset(cx, cy),
                    style = Stroke(width = 2.dp.toPx()),
                )
                val triR = radiusPx * 0.44f
                val shiftX = radiusPx * 0.08f
                primaryPath.rewind()
                primaryPath.apply {
                    moveTo(cx - triR * 0.65f + shiftX, cy - triR * 0.85f)
                    lineTo(cx + triR + shiftX, cy)
                    lineTo(cx - triR * 0.65f + shiftX, cy + triR * 0.85f)
                    close()
                }
                drawPath(path = primaryPath, color = inkColor)
            }
        }

        val dividerY = (slice.yPx + slice.thumbnailHeightPx).toFloat()
        drawLine(
            color = dividerColor,
            start = Offset(cardLeft, dividerY),
            end = Offset(cardLeft + cardWidth, dividerY),
            strokeWidth = 1.dp.toPx(),
        )
    }

    val textBandTop = slice.yPx + slice.thumbnailHeightPx
    val textBandBottom = slice.yPx + slice.heightPx
    if (textBandBottom > textBandTop) {
        val pad = slice.paddingPx.coerceAtLeast(1)
        val innerW = (slice.widthPx - pad * 2).coerceAtLeast(24)
        val innerLeft = slice.xPx + pad
        var rowY = textBandTop + pad

        nativeCanvas.save()
        nativeCanvas.clipRect(slice.xPx, textBandTop, slice.xPx + slice.widthPx, textBandBottom)

        // Row 1: Provider header + optional kind glyph + external-link arrow
        val row1MidY = rowY + metrics.smallLinePx * 0.5f
        var iconAdvance = 0f
        when (slice.kind) {
            EmbedKind.YOUTUBE,
            EmbedKind.VIMEO,
            EmbedKind.VIDEO,
            -> {
                val iconH = metrics.smallTextSizePx * 0.72f
                val iconW = iconH * 0.85f
                val halfH = iconH * 0.5f
                val leftX = innerLeft.toFloat()
                primaryPath.rewind()
                primaryPath.apply {
                    moveTo(leftX, row1MidY - halfH)
                    lineTo(leftX + iconW, row1MidY)
                    lineTo(leftX, row1MidY + halfH)
                    close()
                }
                drawPath(path = primaryPath, color = inkColor)
                iconAdvance = iconW + 4.dp.toPx()
            }

            EmbedKind.SPOTIFY,
            EmbedKind.AUDIO,
            -> {
                val barW = 1.5.dp.toPx()
                val barGap = 1.5.dp.toPx()
                val maxBarH = metrics.smallTextSizePx * 0.78f
                val heights = floatArrayOf(0.45f, 0.88f, 0.62f)
                var bx = innerLeft.toFloat()
                for (ratio in heights) {
                    val bh = (maxBarH * ratio).coerceAtLeast(2f)
                    drawRect(
                        color = inkColor,
                        topLeft = Offset(bx, row1MidY - bh * 0.5f),
                        size = Size(barW, bh),
                    )
                    bx += barW + barGap
                }
                iconAdvance = heights.size * barW + (heights.size - 1) * barGap + 4.dp.toPx()
            }

            EmbedKind.TWITTER -> {
                val iconH = metrics.smallTextSizePx * 0.86f
                val iconW = iconH * 0.98f
                val leftX = innerLeft.toFloat()
                val topY = row1MidY - iconH * 0.5f
                val outlinePx = (iconH * 0.095f).coerceAtLeast(1.1.dp.toPx())
                primaryPath.rewind()
                primaryPath.apply {
                    moveTo(leftX + iconW * 0.82f, topY)
                    lineTo(leftX + iconW * 0.96f, topY)
                    lineTo(leftX + iconW * 0.16f, topY + iconH)
                    lineTo(leftX + iconW * 0.02f, topY + iconH)
                    close()
                }
                drawPath(path = primaryPath, color = inkColor)

                val halfStroke = outlinePx * 0.5f
                val ribbonTop = topY + halfStroke
                val ribbonBottom = topY + iconH - halfStroke
                secondaryPath.rewind()
                secondaryPath.apply {
                    moveTo(leftX + halfStroke, ribbonTop)
                    lineTo(leftX + iconW * 0.34f, ribbonTop)
                    lineTo(leftX + iconW - halfStroke, ribbonBottom)
                    lineTo(leftX + iconW * 0.66f, ribbonBottom)
                    close()
                }
                drawPath(path = secondaryPath, color = surfaceColor)
                drawPath(
                    path = secondaryPath,
                    color = inkColor,
                    style = Stroke(width = outlinePx, join = StrokeJoin.Miter),
                )
                iconAdvance = iconW + 4.dp.toPx()
            }

            EmbedKind.SOCIAL -> {
                val iconS = metrics.smallTextSizePx * 0.72f
                val leftX = innerLeft.toFloat()
                val topY = row1MidY - iconS * 0.5f
                val barStroke = 1.75.dp.toPx()
                val slant = iconS * 0.16f
                val yTop = topY + iconS * 0.14f
                val yBot = topY + iconS * 0.86f
                val x1 = leftX + iconS * 0.28f
                val x2 = leftX + iconS * 0.72f
                drawLine(
                    color = inkColor,
                    start = Offset(x1 + slant, yTop),
                    end = Offset(x1 - slant, yBot),
                    strokeWidth = barStroke,
                    cap = StrokeCap.Butt,
                )
                drawLine(
                    color = inkColor,
                    start = Offset(x2 + slant, yTop),
                    end = Offset(x2 - slant, yBot),
                    strokeWidth = barStroke,
                    cap = StrokeCap.Butt,
                )
                iconAdvance = iconS + 4.dp.toPx()
            }

            EmbedKind.GENERIC -> Unit
        }

        val arrowReserve = if (canOpenExternalUrls) 14.dp.toPx() else 0f
        if (canOpenExternalUrls) {
            val arrowSize = 10.dp.toPx()
            val strokePx = 1.5.dp.toPx()
            val arrowRight = (slice.xPx + slice.widthPx - pad).toFloat()
            val arrowLeft = arrowRight - arrowSize
            val arrowTop = row1MidY - arrowSize * 0.5f
            val arrowBottom = arrowTop + arrowSize
            drawLine(
                color = accentColor,
                start = Offset(arrowLeft + 1.dp.toPx(), arrowBottom - 1.dp.toPx()),
                end = Offset(arrowRight, arrowTop),
                strokeWidth = strokePx,
                cap = StrokeCap.Square,
            )
            drawLine(
                color = accentColor,
                start = Offset(arrowRight - arrowSize * 0.58f, arrowTop),
                end = Offset(arrowRight, arrowTop),
                strokeWidth = strokePx,
                cap = StrokeCap.Square,
            )
            drawLine(
                color = accentColor,
                start = Offset(arrowRight, arrowTop),
                end = Offset(arrowRight, arrowTop + arrowSize * 0.58f),
                strokeWidth = strokePx,
                cap = StrokeCap.Square,
            )
        }

        val headerText = buildEmbedHeaderText(
            kind = slice.kind,
            providerLabel = slice.providerLabel,
            authorLabel = slice.authorLabel,
        )
        if (headerText.isNotEmpty()) {
            val providerAvailW = (innerW.toFloat() - iconAdvance - arrowReserve).coerceAtLeast(12f)
            val providerLabel = TextUtils.ellipsize(
                headerText,
                providerPaint,
                providerAvailW,
                TextUtils.TruncateAt.END,
            )
            val pFm = providerPaint.fontMetrics
            val pBaseline = rowY + (metrics.smallLinePx - (pFm.descent - pFm.ascent)) * 0.5f - pFm.ascent
            nativeCanvas.drawText(
                providerLabel,
                0,
                providerLabel.length,
                innerLeft + iconAdvance,
                pBaseline,
                providerPaint,
            )
        }
        rowY += metrics.smallLinePx

        // Row 2: Rich social quote body OR optional bold title
        val titleText = slice.title?.trim()
        val measuredBody = slice.measuredBody
        val bodyPlainText = slice.bodyPlainText
        if (slice.bodyHeightPx > 0 && (measuredBody != null || !bodyPlainText.isNullOrEmpty())) {
            val bodyTopY = slice.yPx + slice.bodyTopOffsetPx
            if (measuredBody != null && measuredBody.renderHandle is StaticLayout) {
                AndroidStaticLayoutMeasurer.drawMeasuredLines(
                    canvas = nativeCanvas,
                    measuredParagraph = measuredBody,
                    firstLine = slice.bodyFirstLine,
                    xPx = innerLeft,
                    yPx = bodyTopY,
                    widthPx = innerW,
                    heightPx = slice.bodyHeightPx,
                    textColorArgb = inkArgb,
                    linkColorArgb = accentArgb,
                )
            } else if (!bodyPlainText.isNullOrEmpty()) {
                val fallbackBodyLayout = cachedFallbackBodyLayout ?: StaticLayout.Builder
                    .obtain(bodyPlainText, 0, bodyPlainText.length, bodyFallbackPaint, innerW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1.25f)
                    .setIncludePad(false)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build()
                nativeCanvas.save()
                nativeCanvas.clipRect(innerLeft, bodyTopY, innerLeft + innerW, bodyTopY + slice.bodyHeightPx)
                nativeCanvas.translate(innerLeft.toFloat(), bodyTopY.toFloat())
                fallbackBodyLayout.draw(nativeCanvas)
                nativeCanvas.restore()
            }
            rowY = bodyTopY + slice.bodyHeightPx + metrics.bodyGapPx
        } else if (!titleText.isNullOrEmpty() && slice.titleMaxLines > 0) {
            val titleLayout = cachedTitleLayout ?: StaticLayout.Builder
                .obtain(titleText, 0, titleText.length, titlePaint, innerW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setMaxLines(slice.titleMaxLines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setIncludePad(false)
                .build()
            nativeCanvas.save()
            nativeCanvas.translate(innerLeft.toFloat(), rowY.toFloat())
            titleLayout.draw(nativeCanvas)
            nativeCanvas.restore()
            rowY += slice.titleMaxLines * metrics.titleLinePx
        } else if (slice.authorLabel != null || slice.footerMeta != null) {
            rowY += metrics.bodyGapPx
        }

        // Row 3: Footer metadata + display URL (or display URL alone)
        val footerMeta = slice.footerMeta?.trim()?.takeIf { it.isNotEmpty() }
        val footerPaint = if (footerMeta != null) metaPaint else urlPaint
        val footerRawText = if (footerMeta != null) {
            "$footerMeta \u00B7 ${slice.displayUrl}"
        } else {
            slice.displayUrl
        }
        val footerLabel = TextUtils.ellipsize(
            footerRawText,
            footerPaint,
            innerW.toFloat(),
            TextUtils.TruncateAt.END,
        )
        val fFm = footerPaint.fontMetrics
        val fBaseline = rowY + (metrics.smallLinePx - (fFm.descent - fFm.ascent)) * 0.5f - fFm.ascent
        nativeCanvas.drawText(
            footerLabel,
            0,
            footerLabel.length,
            innerLeft.toFloat(),
            fBaseline,
            footerPaint,
        )

        nativeCanvas.restore()
    }

    val borderPx = borderWidth.toPx()
    val halfBorder = borderPx * 0.5f
    drawRect(
        color = borderColor,
        topLeft = Offset(cardLeft + halfBorder, cardTop + halfBorder),
        size = Size(
            (cardWidth - borderPx).coerceAtLeast(1f),
            (cardHeight - borderPx).coerceAtLeast(1f),
        ),
        style = Stroke(width = borderPx),
    )
}

internal fun buildEmbedHeaderText(
    kind: EmbedKind,
    providerLabel: String,
    authorLabel: String?,
): String {
    val authorText = authorLabel?.trim()?.takeIf { it.isNotEmpty() }
    val trimmedProvider = providerLabel.trim()
    val omitDuplicateX = kind == EmbedKind.TWITTER && trimmedProvider.equals("X", ignoreCase = true)
    return when {
        omitDuplicateX && authorText != null -> "\u00B7 $authorText"
        omitDuplicateX -> ""
        authorText != null -> "${trimmedProvider.uppercase(Locale.US)} \u00B7 $authorText"
        else -> trimmedProvider.uppercase(Locale.US)
    }
}

internal fun canResolveHttpViewIntent(context: Context): Boolean = runCatching {
    val probeUri = Uri.parse("https://example.com")
    val browsableProbe = Intent(Intent.ACTION_VIEW, probeUri).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
    }
    if (queryViewActivities(context, browsableProbe).isNotEmpty()) {
        return@runCatching true
    }
    val broadProbe = Intent(Intent.ACTION_VIEW, probeUri)
    queryViewActivities(context, broadProbe).isNotEmpty()
}.getOrDefault(false)

internal fun launchExternalHttpUrl(
    rawUrl: String,
    launchBrowsable: (String) -> Unit,
    launchFallback: (String) -> Unit,
): Boolean {
    val normalized = resolveExternalHttpUrl(rawUrl) ?: return false
    return try {
        launchBrowsable(normalized)
        true
    } catch (_: ActivityNotFoundException) {
        runCatching {
            launchFallback(normalized)
            true
        }.getOrDefault(false)
    } catch (_: SecurityException) {
        runCatching {
            launchFallback(normalized)
            true
        }.getOrDefault(false)
    } catch (_: Throwable) {
        false
    }
}

internal fun tryOpenExternalUrl(context: Context, rawUrl: String): Boolean =
    launchExternalHttpUrl(
        rawUrl = rawUrl,
        launchBrowsable = { normalized ->
            startExternalViewIntent(context, normalized, addBrowsableCategory = true)
        },
        launchFallback = { normalized ->
            startExternalViewIntent(context, normalized, addBrowsableCategory = false)
        },
    )

internal fun tryShareArticleUrl(
    context: Context,
    title: String,
    rawUrl: String,
): Boolean {
    val normalized = resolveExternalHttpUrl(rawUrl) ?: return false
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, normalized)
        val trimmedTitle = title.trim()
        if (trimmedTitle.isNotEmpty()) {
            putExtra(Intent.EXTRA_SUBJECT, trimmedTitle)
        }
    }
    if (queryViewActivities(context, shareIntent).isEmpty()) return false
    val chooserIntent = Intent.createChooser(shareIntent, "Share article").apply {
        if (!hasActivityContext(context)) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    return runCatching {
        context.startActivity(chooserIntent)
        true
    }.getOrDefault(false)
}

private fun startExternalViewIntent(
    context: Context,
    normalizedUrl: String,
    addBrowsableCategory: Boolean,
) {
    val uri = Uri.parse(normalizedUrl)
    val scheme = uri?.scheme?.lowercase(Locale.US)
    if (uri == null || (scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
        throw IllegalArgumentException("Invalid external URL")
    }
    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
        if (addBrowsableCategory) {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        if (!hasActivityContext(context)) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    context.startActivity(intent)
}

private fun hasActivityContext(context: Context): Boolean =
    generateSequence(context) { (it as? ContextWrapper)?.baseContext }.any { it is Activity }

private fun queryViewActivities(
    context: Context,
    intent: Intent,
): List<ResolveInfo> {
    val pm = context.packageManager ?: return emptyList()
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.queryIntentActivities(
            intent,
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
        )
    } else {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    }
}

@Preview(name = "Social Embed Card · Mudita Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderSocialEmbedCardKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            val density = LocalDensity.current
            val formatting = ReaderFormatting()
            val paints = rememberReaderDrawPaints(
                inkArgb = EInkTheme.colors.ink.toArgb(),
                secondaryInkArgb = EInkTheme.colors.inkSecondary.toArgb(),
                accentArgb = EInkTheme.colors.accent.toArgb(),
                formatting = formatting,
            )
            val metrics = paints.embedMetrics
            val xPx = with(density) { 14.dp.roundToPx() }
            val cardW = with(density) { 292.dp.roundToPx() }
            val topMargin = with(density) { 16.dp.roundToPx() }
            val cardGap = with(density) { 16.dp.roundToPx() }
            val tweetBodyH = with(density) { 72.dp.roundToPx() }
            val tweetH = metrics.socialTextAreaHeightPx(tweetBodyH)
            val tweetBodyTopOffset = metrics.paddingPx + metrics.smallLinePx + metrics.bodyGapPx
            val tweetSlice = PageSlice.EmbedSlice(
                blockIndex = 0,
                xPx = xPx,
                yPx = topMargin,
                widthPx = cardW,
                heightPx = tweetH,
                kind = EmbedKind.TWITTER,
                url = "https://x.com/NBA/status/1857251200000000000",
                title = null,
                providerLabel = "X",
                displayUrl = "x.com/NBA/status/1857251200000000000",
                thumbnailLocalPath = null,
                thumbnailHeightPx = 0,
                titleMaxLines = 0,
                paddingPx = metrics.paddingPx,
                authorLabel = "@NBA",
                footerMeta = "Nov 14, 2024",
                bodyTopOffsetPx = tweetBodyTopOffset,
                bodyHeightPx = tweetBodyH,
                bodyPlainText = "Victor Wembanyama drops 40 points, 12 rebounds, and 4 blocks in San Antonio's win tonight.",
            )
            val ytThumbH = with(density) { 120.dp.roundToPx() }
            val ytH = ytThumbH + metrics.textAreaHeightPx(titleLines = 2)
            val ytSlice = PageSlice.EmbedSlice(
                blockIndex = 1,
                xPx = xPx,
                yPx = topMargin + tweetH + cardGap,
                widthPx = cardW,
                heightPx = ytH,
                kind = EmbedKind.YOUTUBE,
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                title = "Victor Wembanyama Full Game Highlights vs Lakers",
                providerLabel = "YouTube",
                displayUrl = "youtube.com/watch?v=dQw4w9WgXcQ",
                thumbnailLocalPath = null,
                thumbnailHeightPx = ytThumbH,
                titleMaxLines = 2,
                paddingPx = metrics.paddingPx,
            )
            val previewPage = RenderedPage(
                pageIndex = 0,
                items = listOf(tweetSlice, ytSlice),
                startCharOffset = 0,
                endCharOffset = 100,
                activeChapterTitle = null,
                isFinalPage = false,
                contentBottomPx = ytSlice.yPx + ytSlice.heightPx,
            )
            ReaderPageView(
                page = previewPage,
                trimTopPx = 0,
                nonEInkMode = false,
                shouldPlayAnimation = false,
                canOpenExternalUrls = true,
                paints = paints,
                peekInlineImageBitmap = { null },
                loadInlineImageBitmap = { null },
                loadAnimatedMediaFile = { _, _, _ -> null },
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            )
        }
    }
}
