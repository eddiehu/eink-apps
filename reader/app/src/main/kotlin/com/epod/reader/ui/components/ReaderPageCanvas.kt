package com.epod.reader.ui.components

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.EmbedCardMetrics
import com.epod.reader.engine.EmbedKind
import com.epod.reader.engine.PageSlice
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.RenderedPage
import com.epod.reader.engine.TextSliceRole
import com.epod.reader.engine.computePageQuoteBarRuns
import com.epod.reader.engine.resolveExternalHttpUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

internal data class ReaderDrawPaints(
    val inkArgb: Int,
    val secondaryInkArgb: Int,
    val accentArgb: Int,
    val badgeTextPaint: Paint,
    val fallbackTextPaint: TextPaint,
    val embedMetrics: EmbedCardMetrics,
    val embedProviderPaint: TextPaint,
    val embedTitlePaint: TextPaint,
    val embedUrlPaint: TextPaint,
    val embedMetaPaint: TextPaint,
    val embedBodyFallbackPaint: TextPaint,
)

@Composable
internal fun rememberReaderDrawPaints(
    inkArgb: Int,
    secondaryInkArgb: Int,
    accentArgb: Int,
    formatting: ReaderFormatting,
): ReaderDrawPaints {
    val density = LocalDensity.current
    val badgeTextPaint = remember(secondaryInkArgb, density.density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryInkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = with(density) { 10.sp.toPx() }
        }
    }
    val fallbackTextPaint = remember(secondaryInkArgb, density.density) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryInkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = with(density) { 12.sp.toPx() }
        }
    }
    val bodyTextSizePx = (formatting.fontSizeSp * density.fontScale * density.density)
        .coerceAtLeast(10f)
    val embedMetrics = remember(bodyTextSizePx, density.density) {
        EmbedCardMetrics.from(bodyTextSizePx, density.density)
    }
    val embedProviderPaint = remember(inkArgb, embedMetrics.smallTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = embedMetrics.smallTextSizePx
        }
    }
    val embedTitlePaint = remember(inkArgb, embedMetrics.titleTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = embedMetrics.titleTextSizePx
        }
    }
    val embedUrlPaint = remember(secondaryInkArgb, embedMetrics.smallTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryInkArgb
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textSize = embedMetrics.smallTextSizePx
        }
    }
    val embedMetaPaint = remember(secondaryInkArgb, embedMetrics.smallTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryInkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            textSize = embedMetrics.smallTextSizePx
        }
    }
    val embedBodyFallbackPaint = remember(inkArgb, bodyTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            textSize = (bodyTextSizePx * 0.94f).coerceAtLeast(10f)
        }
    }
    return remember(
        inkArgb,
        secondaryInkArgb,
        accentArgb,
        badgeTextPaint,
        fallbackTextPaint,
        embedMetrics,
        embedProviderPaint,
        embedTitlePaint,
        embedUrlPaint,
        embedMetaPaint,
        embedBodyFallbackPaint,
    ) {
        ReaderDrawPaints(
            inkArgb = inkArgb,
            secondaryInkArgb = secondaryInkArgb,
            accentArgb = accentArgb,
            badgeTextPaint = badgeTextPaint,
            fallbackTextPaint = fallbackTextPaint,
            embedMetrics = embedMetrics,
            embedProviderPaint = embedProviderPaint,
            embedTitlePaint = embedTitlePaint,
            embedUrlPaint = embedUrlPaint,
            embedMetaPaint = embedMetaPaint,
            embedBodyFallbackPaint = embedBodyFallbackPaint,
        )
    }
}

internal fun resolveTextSliceColorArgb(
    role: TextSliceRole,
    inkArgb: Int,
    secondaryInkArgb: Int,
): Int = when (role) {
    TextSliceRole.META,
    TextSliceRole.CAPTION,
    -> secondaryInkArgb
    TextSliceRole.BODY,
    TextSliceRole.HEADING,
    TextSliceRole.BLOCKQUOTE,
    TextSliceRole.CODE_BLOCK,
    -> inkArgb
}

internal data class PageLinkHit(
    val url: String,
    val isArticleTitleLink: Boolean = false,
)

internal fun findPageLinkOrEmbedUrl(
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
): String? = findPageLinkOrEmbedHit(
    page = page,
    tapX = tapX,
    tapY = tapY,
    horizontalSlopPx = horizontalSlopPx,
    verticalSlopPx = verticalSlopPx,
)?.url

internal fun findPageLinkOrEmbedHit(
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
): PageLinkHit? {
    val embedHit = page.items
        .filterIsInstance<PageSlice.EmbedSlice>()
        .firstOrNull { slice ->
            tapX >= slice.xPx &&
                tapX <= slice.xPx + slice.widthPx &&
                tapY >= slice.yPx &&
                tapY <= slice.yPx + slice.heightPx
        }
    if (embedHit != null) {
        if (embedHit.measuredBody != null && embedHit.bodyLinks.isNotEmpty() && embedHit.bodyHeightPx > 0) {
            val innerW = (embedHit.widthPx - embedHit.paddingPx * 2).coerceAtLeast(24)
            val bodyMatch = AndroidStaticLayoutMeasurer.findLinkMatchAt(
                measuredParagraph = embedHit.measuredBody,
                firstLine = embedHit.bodyFirstLine,
                lastLine = embedHit.bodyLastLine,
                xPx = embedHit.xPx + embedHit.paddingPx,
                yPx = embedHit.yPx + embedHit.bodyTopOffsetPx,
                widthPx = innerW,
                heightPx = embedHit.bodyHeightPx,
                links = embedHit.bodyLinks,
                blockLinkUrl = null,
                tapX = tapX,
                tapY = tapY,
                horizontalSlopPx = 1f,
                verticalSlopPx = 0f,
            )
            if (bodyMatch != null) {
                return PageLinkHit(url = bodyMatch.url, isArticleTitleLink = false)
            }
        }
        return PageLinkHit(url = embedHit.url, isArticleTitleLink = false)
    }
    val imageHit = page.items
        .filterIsInstance<PageSlice.ImageSlice>()
        .firstOrNull { slice ->
            slice.linkUrl != null &&
                tapX >= slice.xPx &&
                tapX <= slice.xPx + slice.widthPx &&
                tapY >= slice.yPx &&
                tapY <= slice.yPx + slice.heightPx
        }
    val imageUrl = imageHit?.linkUrl
    if (imageUrl != null) {
        return PageLinkHit(url = imageUrl, isArticleTitleLink = false)
    }
    val textSlices = page.items.filterIsInstance<PageSlice.TextSlice>()
    val exactMatch = textSlices.mapNotNull { slice ->
        AndroidStaticLayoutMeasurer.findLinkMatchAt(
            slice = slice,
            tapX = tapX,
            tapY = tapY,
            horizontalSlopPx = 1f,
            verticalSlopPx = 0f,
        )
    }.minByOrNull { it.distanceSq }
    if (exactMatch != null) {
        return PageLinkHit(url = exactMatch.url, isArticleTitleLink = exactMatch.isBlockLink)
    }
    if (horizontalSlopPx > 1f || verticalSlopPx > 0f) {
        val sloppyMatch = textSlices.mapNotNull { slice ->
            AndroidStaticLayoutMeasurer.findLinkMatchAt(
                slice = slice,
                tapX = tapX,
                tapY = tapY,
                horizontalSlopPx = maxOf(1f, horizontalSlopPx),
                verticalSlopPx = maxOf(0f, verticalSlopPx),
            )
        }.minByOrNull { it.distanceSq }
        if (sloppyMatch != null) {
            return PageLinkHit(url = sloppyMatch.url, isArticleTitleLink = sloppyMatch.isBlockLink)
        }
    }
    return null
}

internal fun tryHandlePageLinkOrEmbedTap(
    context: Context,
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
    showOverlay: Boolean,
    canOpenExternalUrls: Boolean,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
): Boolean {
    if (showOverlay || !canOpenExternalUrls) return false
    val url = findPageLinkOrEmbedUrl(
        page = page,
        tapX = tapX,
        tapY = tapY,
        horizontalSlopPx = horizontalSlopPx,
        verticalSlopPx = verticalSlopPx,
    ) ?: return false
    return tryOpenExternalUrl(context, url)
}

@Composable
internal fun ReaderPageView(
    page: RenderedPage,
    trimTopPx: Int,
    nonEInkMode: Boolean,
    shouldPlayAnimation: Boolean,
    canOpenExternalUrls: Boolean,
    paints: ReaderDrawPaints,
    peekInlineImageBitmap: (String) -> Bitmap?,
    loadInlineImageBitmap: suspend (String) -> Bitmap?,
    loadAnimatedMediaFile: suspend (String, String?) -> File?,
    modifier: Modifier = Modifier,
    isScrollableMode: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pageImagePaths = remember(page) {
        page.items
            .mapNotNull { slice ->
                when (slice) {
                    is PageSlice.ImageSlice -> slice.localPath
                    is PageSlice.EmbedSlice -> slice.thumbnailLocalPath
                    else -> null
                }
            }
            .distinct()
    }

    val warmBitmaps = remember(pageImagePaths, nonEInkMode) {
        buildMap {
            for (path in pageImagePaths) {
                peekInlineImageBitmap(path)?.let { bmp ->
                    put(path, bmp.asImageBitmap())
                }
            }
        }
    }

    val decodedImages by produceState<Map<String, ImageBitmap>>(
        initialValue = warmBitmaps,
        key1 = pageImagePaths,
        key2 = nonEInkMode,
    ) {
        if (pageImagePaths.isEmpty()) {
            value = emptyMap()
        } else {
            val missingPaths = pageImagePaths.filterNot { it in warmBitmaps }
            if (missingPaths.isEmpty()) {
                value = warmBitmaps
            } else {
                val loadedMissing = withContext(Dispatchers.IO) {
                    buildMap {
                        for (path in missingPaths) {
                            loadInlineImageBitmap(path)?.let { bmp ->
                                put(path, bmp.asImageBitmap())
                            }
                        }
                    }
                }
                value = warmBitmaps + loadedMissing
            }
        }
    }

    val pageAccessibilitySummary = remember(page) {
        page.items
            .mapNotNull { slice ->
                when (slice) {
                    is PageSlice.TextSlice -> slice.plainTextSlice.trim().takeIf { it.isNotEmpty() }
                    is PageSlice.ImageSlice -> slice.alt?.trim()?.takeIf { it.isNotEmpty() }
                    is PageSlice.RuleSlice -> null
                    is PageSlice.EmbedSlice -> listOfNotNull(
                        slice.providerLabel.trim().takeIf { it.isNotEmpty() },
                        slice.authorLabel?.trim()?.takeIf { it.isNotEmpty() },
                        (slice.bodyPlainText ?: slice.title)?.trim()?.takeIf { it.isNotEmpty() },
                        slice.footerMeta?.trim()?.takeIf { it.isNotEmpty() },
                        slice.displayUrl.trim().takeIf { it.isNotEmpty() },
                    ).joinToString(": ")
                }
            }
            .joinToString("\n")
            .ifBlank { "Empty page" }
    }

    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .semantics { contentDescription = pageAccessibilitySummary },
        ) {
            translate(left = 0f, top = -trimTopPx.toFloat()) {
                for (run in computePageQuoteBarRuns(page.items)) {
                    drawRect(
                        color = colors.border,
                        topLeft = Offset(run.xPx.toFloat(), run.topPx.toFloat()),
                        size = Size(run.widthPx.toFloat(), (run.bottomPx - run.topPx).toFloat()),
                    )
                }
                val nativeCanvas = drawContext.canvas.nativeCanvas
                for (slice in page.items) {
                    when (slice) {
                        is PageSlice.TextSlice -> {
                            if (style.isTonal && slice.role == TextSliceRole.CODE_BLOCK) {
                                drawTonalCodeBlockBackground(
                                    slice = slice,
                                    pageIndex = page.pageIndex,
                                    trimTopPx = trimTopPx,
                                    isScrollableMode = isScrollableMode,
                                    surfaceColor = colors.surfaceSubtle,
                                    strokeColor = colors.divider,
                                )
                            }
                            val textColorArgb = resolveTextSliceColorArgb(
                                role = slice.role,
                                inkArgb = paints.inkArgb,
                                secondaryInkArgb = paints.secondaryInkArgb,
                            )
                            AndroidStaticLayoutMeasurer.drawTextSlice(
                                canvas = nativeCanvas,
                                slice = slice,
                                textColorArgb = textColorArgb,
                                linkColorArgb = paints.accentArgb,
                            )
                        }

                        is PageSlice.RuleSlice -> {
                            val midY = slice.yPx + slice.heightPx * 0.5f
                            drawLine(
                                color = colors.divider,
                                start = Offset(slice.xPx.toFloat(), midY),
                                end = Offset((slice.xPx + slice.widthPx).toFloat(), midY),
                                strokeWidth = slice.heightPx.toFloat().coerceAtLeast(1f),
                            )
                        }

                        is PageSlice.ImageSlice -> {
                            val img = slice.localPath?.let { decodedImages[it] }
                            if (img != null) {
                                drawImage(
                                    image = img,
                                    dstOffset = IntOffset(slice.xPx, slice.yPx),
                                    dstSize = IntSize(slice.widthPx, slice.heightPx),
                                )
                                if (slice.isAnimated && !nonEInkMode && slice.widthPx >= 64 && slice.heightPx >= 40) {
                                    val insetPx = 6.dp.toPx()
                                    val borderPx = 1.dp.toPx()
                                    val hPadPx = 5.dp.toPx()
                                    val vPadPx = 3.dp.toPx()
                                    val textWidth = paints.badgeTextPaint.measureText("GIF")
                                    val fm = paints.badgeTextPaint.fontMetrics
                                    val textHeight = fm.descent - fm.ascent
                                    val badgeW = (textWidth + hPadPx * 2f)
                                        .coerceAtMost((slice.widthPx - insetPx * 2f).coerceAtLeast(1f))
                                    val badgeH = (textHeight + vPadPx * 2f)
                                        .coerceAtMost((slice.heightPx - insetPx * 2f).coerceAtLeast(1f))
                                    val left = slice.xPx + slice.widthPx - insetPx - badgeW
                                    val top = slice.yPx + slice.heightPx - insetPx - badgeH
                                    drawRect(
                                        color = colors.surfaceSubtle,
                                        topLeft = Offset(left, top),
                                        size = Size(badgeW, badgeH),
                                    )
                                    drawRect(
                                        color = colors.border,
                                        topLeft = Offset(left, top),
                                        size = Size(badgeW, badgeH),
                                        style = Stroke(width = borderPx),
                                    )
                                    val textX = left + (badgeW - textWidth) * 0.5f
                                    val textY = top + (badgeH - textHeight) * 0.5f - fm.ascent
                                    nativeCanvas.drawText("GIF", textX, textY, paints.badgeTextPaint)
                                }
                            } else {
                                drawRect(
                                    color = colors.surfaceSubtle,
                                    topLeft = Offset(slice.xPx.toFloat(), slice.yPx.toFloat()),
                                    size = Size(slice.widthPx.toFloat(), slice.heightPx.toFloat()),
                                )
                                val strokePx = 1.dp.toPx()
                                val halfStroke = strokePx * 0.5f
                                val rectW = (slice.widthPx.toFloat() - strokePx).coerceAtLeast(1f)
                                val rectH = (slice.heightPx.toFloat() - strokePx).coerceAtLeast(1f)
                                drawRect(
                                    color = colors.border,
                                    topLeft = Offset(slice.xPx + halfStroke, slice.yPx + halfStroke),
                                    size = Size(rectW, rectH),
                                    style = Stroke(width = strokePx),
                                )
                                val label = slice.alt?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: if (slice.isAnimated) "GIF unavailable offline" else "Image unavailable offline"
                                val padPx = 8.dp.toPx().toInt()
                                val availW = (slice.widthPx - padPx * 2).coerceAtLeast(0)
                                val availH = (slice.heightPx - padPx * 2).coerceAtLeast(0)
                                if (availW >= 16 && availH >= 14) {
                                    val lineHeight = (
                                        paints.fallbackTextPaint.fontMetrics.descent -
                                            paints.fallbackTextPaint.fontMetrics.ascent
                                        ).coerceAtLeast(1f)
                                    val maxLines = (availH / lineHeight).toInt().coerceIn(1, 4)
                                    val layout = StaticLayout.Builder
                                        .obtain(label, 0, label.length, paints.fallbackTextPaint, availW)
                                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                                        .setMaxLines(maxLines)
                                        .setEllipsize(TextUtils.TruncateAt.END)
                                        .build()
                                    val textTop = slice.yPx + ((slice.heightPx - layout.height) * 0.5f)
                                        .coerceAtLeast(padPx.toFloat())
                                    nativeCanvas.save()
                                    nativeCanvas.clipRect(
                                        slice.xPx + padPx,
                                        slice.yPx + padPx,
                                        slice.xPx + slice.widthPx - padPx,
                                        slice.yPx + slice.heightPx - padPx,
                                    )
                                    nativeCanvas.translate((slice.xPx + padPx).toFloat(), textTop)
                                    layout.draw(nativeCanvas)
                                    nativeCanvas.restore()
                                }
                            }
                        }

                        is PageSlice.EmbedSlice -> {
                            drawEmbedSlice(
                                slice = slice,
                                thumbnail = slice.thumbnailLocalPath?.let { decodedImages[it] },
                                metrics = paints.embedMetrics,
                                canOpenExternalUrls = canOpenExternalUrls,
                                surfaceColor = colors.surface,
                                borderColor = colors.border,
                                dividerColor = colors.divider,
                                accentColor = colors.accent,
                                inkColor = colors.ink,
                                inkArgb = paints.inkArgb,
                                accentArgb = paints.accentArgb,
                                borderWidth = if (style.isTonal) style.controlBorderWidth else 1.5.dp,
                                providerPaint = paints.embedProviderPaint,
                                titlePaint = paints.embedTitlePaint,
                                urlPaint = paints.embedUrlPaint,
                                metaPaint = paints.embedMetaPaint,
                                bodyFallbackPaint = paints.embedBodyFallbackPaint,
                            )
                        }
                    }
                }
            }
        }

        if (nonEInkMode) {
            val animatedSlices = page.items
                .filterIsInstance<PageSlice.ImageSlice>()
                .filter { it.isAnimated }
            for (slice in animatedSlices) {
                key(slice.blockIndex, slice.src) {
                    AnimatedGifSliceOverlay(
                        slice = slice,
                        yOffsetPx = -trimTopPx,
                        shouldPlay = shouldPlayAnimation,
                        loadAnimatedMediaFile = loadAnimatedMediaFile,
                    )
                }
            }
        }
    }
}

@Composable
private fun AnimatedGifSliceOverlay(
    slice: PageSlice.ImageSlice,
    yOffsetPx: Int = 0,
    shouldPlay: Boolean,
    loadAnimatedMediaFile: suspend (String, String?) -> File?,
) {
    val density = LocalDensity.current
    val drawable by produceState<AnimatedImageDrawable?>(
        initialValue = null,
        slice.src,
        slice.localPath,
        slice.widthPx,
        slice.heightPx,
    ) {
        value = withContext(Dispatchers.IO) {
            val file = loadAnimatedMediaFile(slice.src, slice.localPath) ?: return@withContext null
            runCatching {
                val source = ImageDecoder.createSource(file)
                val decoded = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    val targetW = slice.widthPx.coerceAtLeast(1)
                    val targetH = slice.heightPx.coerceAtLeast(1)
                    val scaled = computeAspectPreservingGifTargetSize(
                        srcWidth = info.size.width,
                        srcHeight = info.size.height,
                        maxWidth = targetW,
                        maxHeight = targetH,
                    )
                    if (scaled != null) {
                        decoder.setTargetSize(scaled.first, scaled.second)
                    }
                }
                (decoded as? AnimatedImageDrawable)?.apply {
                    repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                }
            }.getOrNull()
        }
    }

    DisposableEffect(drawable) {
        onDispose {
            drawable?.stop()
        }
    }

    DisposableEffect(drawable, shouldPlay) {
        val current = drawable
        if (current != null) {
            if (shouldPlay) {
                current.start()
            } else {
                current.stop()
            }
        }
        onDispose {
            current?.stop()
        }
    }

    val bgArgb = EInkTheme.colors.background.toArgb()
    val activeDrawable = drawable
    if (activeDrawable != null) {
        AndroidView(
            factory = { ctx ->
                ImageView(ctx).apply {
                    setBackgroundColor(bgArgb)
                    isClickable = false
                    isLongClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    scaleType = ImageView.ScaleType.FIT_XY
                    setImageDrawable(activeDrawable)
                }
            },
            update = { view ->
                view.setBackgroundColor(bgArgb)
                if (view.drawable !== activeDrawable) {
                    view.setImageDrawable(activeDrawable)
                }
                if (shouldPlay) {
                    activeDrawable.start()
                } else {
                    activeDrawable.stop()
                }
            },
            modifier = Modifier
                .offset { IntOffset(slice.xPx, slice.yPx + yOffsetPx) }
                .size(
                    width = with(density) { slice.widthPx.toDp() },
                    height = with(density) { slice.heightPx.toDp() },
                ),
        )
    }
}

private fun DrawScope.drawTonalCodeBlockBackground(
    slice: PageSlice.TextSlice,
    pageIndex: Int,
    trimTopPx: Int,
    isScrollableMode: Boolean,
    surfaceColor: Color,
    strokeColor: Color,
) {
    val hPad = 8.dp.toPx()
    val vPad = 4.dp.toPx()
    val strokePx = 1.dp.toPx()
    val cornerPx = 4.dp.toPx()
    val continuesAbove = isScrollableMode && slice.firstLine > 0
    val continuesBelow = isScrollableMode && slice.lastLine < slice.measuredParagraph.lineCount - 1
    val left = slice.xPx - hPad
    val right = slice.xPx + slice.widthPx + hPad
    val top = when {
        continuesAbove -> slice.yPx.toFloat()
        isScrollableMode && pageIndex == 0 -> maxOf(slice.yPx - vPad, trimTopPx.toFloat())
        else -> slice.yPx - vPad
    }
    val bottom = if (continuesBelow) {
        (slice.yPx + slice.heightPx).toFloat()
    } else {
        slice.yPx + slice.heightPx + vPad
    }
    val rectWidth = (right - left).coerceAtLeast(1f)
    val rectHeight = (bottom - top).coerceAtLeast(1f)

    if (!continuesAbove && !continuesBelow) {
        drawRoundRect(
            color = surfaceColor,
            topLeft = Offset(left, top),
            size = Size(rectWidth, rectHeight),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
        )
        drawRoundRect(
            color = strokeColor,
            topLeft = Offset(left, top),
            size = Size(rectWidth, rectHeight),
            cornerRadius = CornerRadius(cornerPx, cornerPx),
            style = Stroke(width = strokePx),
        )
        return
    }

    val r = cornerPx.coerceAtMost(minOf(rectWidth, rectHeight) * 0.5f)
    if (continuesAbove && continuesBelow) {
        drawRect(
            color = surfaceColor,
            topLeft = Offset(left, top),
            size = Size(rectWidth, rectHeight),
        )
        drawLine(color = strokeColor, start = Offset(left, top), end = Offset(left, bottom), strokeWidth = strokePx)
        drawLine(color = strokeColor, start = Offset(right, top), end = Offset(right, bottom), strokeWidth = strokePx)
    } else if (!continuesAbove) {
        val fillPath = Path().apply {
            moveTo(left, bottom)
            lineTo(left, top + r)
            quadraticTo(left, top, left + r, top)
            lineTo(right - r, top)
            quadraticTo(right, top, right, top + r)
            lineTo(right, bottom)
            close()
        }
        val strokePath = Path().apply {
            moveTo(left, bottom)
            lineTo(left, top + r)
            quadraticTo(left, top, left + r, top)
            lineTo(right - r, top)
            quadraticTo(right, top, right, top + r)
            lineTo(right, bottom)
        }
        drawPath(path = fillPath, color = surfaceColor)
        drawPath(path = strokePath, color = strokeColor, style = Stroke(width = strokePx))
    } else {
        val fillPath = Path().apply {
            moveTo(left, top)
            lineTo(left, bottom - r)
            quadraticTo(left, bottom, left + r, bottom)
            lineTo(right - r, bottom)
            quadraticTo(right, bottom, right, bottom - r)
            lineTo(right, top)
            close()
        }
        val strokePath = Path().apply {
            moveTo(left, top)
            lineTo(left, bottom - r)
            quadraticTo(left, bottom, left + r, bottom)
            lineTo(right - r, bottom)
            quadraticTo(right, bottom, right, bottom - r)
            lineTo(right, top)
        }
        drawPath(path = fillPath, color = surfaceColor)
        drawPath(path = strokePath, color = strokeColor, style = Stroke(width = strokePx))
    }
}

private fun DrawScope.drawEmbedSlice(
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
                val playPath = Path().apply {
                    moveTo(cx - triR * 0.65f + shiftX, cy - triR * 0.85f)
                    lineTo(cx + triR + shiftX, cy)
                    lineTo(cx - triR * 0.65f + shiftX, cy + triR * 0.85f)
                    close()
                }
                drawPath(path = playPath, color = inkColor)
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
                val iconPath = Path().apply {
                    moveTo(leftX, row1MidY - halfH)
                    lineTo(leftX + iconW, row1MidY)
                    lineTo(leftX, row1MidY + halfH)
                    close()
                }
                drawPath(path = iconPath, color = inkColor)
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
                val iconS = metrics.smallTextSizePx * 0.72f
                val leftX = innerLeft.toFloat()
                val topY = row1MidY - iconS * 0.5f
                val strokePx = 1.5.dp.toPx()
                drawLine(
                    color = inkColor,
                    start = Offset(leftX, topY),
                    end = Offset(leftX + iconS, topY + iconS),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Butt,
                )
                drawLine(
                    color = inkColor,
                    start = Offset(leftX + iconS, topY),
                    end = Offset(leftX, topY + iconS),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Butt,
                )
                iconAdvance = iconS + 4.dp.toPx()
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

        val authorText = slice.authorLabel?.trim()?.takeIf { it.isNotEmpty() }
        val headerText = if (authorText != null) {
            "${slice.providerLabel.uppercase(Locale.US)} \u00B7 $authorText"
        } else {
            slice.providerLabel.uppercase(Locale.US)
        }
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
                val fallbackBodyLayout = StaticLayout.Builder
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
            val titleLayout = StaticLayout.Builder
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

private val VIDEO_EMBED_KINDS = setOf(
    EmbedKind.YOUTUBE,
    EmbedKind.VIMEO,
    EmbedKind.VIDEO,
)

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

internal fun computeAspectPreservingGifTargetSize(
    srcWidth: Int,
    srcHeight: Int,
    maxWidth: Int,
    maxHeight: Int,
): Pair<Int, Int>? {
    val safeMaxW = maxWidth.coerceAtLeast(1)
    val safeMaxH = maxHeight.coerceAtLeast(1)
    if (srcWidth <= 0 || srcHeight <= 0) return null
    if (srcWidth <= safeMaxW && srcHeight <= safeMaxH) return null
    val scale = minOf(
        safeMaxW.toFloat() / srcWidth.toFloat(),
        safeMaxH.toFloat() / srcHeight.toFloat(),
    )
    val scaledW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
    val scaledH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
    return scaledW to scaledH
}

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
private fun ReaderSocialEmbedCardKompaktPreview() {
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
                loadAnimatedMediaFile = { _, _ -> null },
                modifier = Modifier
                    .fillMaxSize()
                    .background(EInkTheme.colors.background),
            )
        }
    }
}
