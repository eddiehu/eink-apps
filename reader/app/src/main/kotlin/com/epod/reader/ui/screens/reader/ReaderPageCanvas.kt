package com.epod.reader.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.epod.eink.artwork.MonochromeLuminanceConverter
import com.epod.eink.ui.theme.EInkTheme
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.EmbedCardMetrics
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.PageSlice
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RenderedPage
import com.epod.reader.engine.model.TableRenderMode
import com.epod.reader.engine.model.TextSliceRole
import com.epod.reader.engine.layout.computePageQuoteBarRuns
import com.epod.reader.engine.model.resolveImageAltDisplay
import com.epod.reader.ui.ReaderImageLoadContext
import com.epod.reader.ui.screens.DecodedBitmapState
import com.epod.reader.ui.screens.resolveImagePlaceholderText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

internal data class ReaderDrawPaints(
    val inkArgb: Int,
    val secondaryInkArgb: Int,
    val accentArgb: Int,
    val footnotePillColors: AndroidStaticLayoutMeasurer.FootnotePillColors,
    val badgeTextPaint: Paint,
    val fallbackTextPaint: TextPaint,
    val embedMetrics: EmbedCardMetrics,
    val embedProviderPaint: TextPaint,
    val embedTitlePaint: TextPaint,
    val embedUrlPaint: TextPaint,
    val embedMetaPaint: TextPaint,
    val embedBodyFallbackPaint: TextPaint,
    val tableMetaPaint: TextPaint,
    val tableExpandButtonPaint: TextPaint,
    val tableFallbackCellPaint: TextPaint,
    val tableFallbackHeaderPaint: TextPaint,
    val tableFallbackCaptionPaint: TextPaint,
    val scratchFillPath: Path = Path(),
    val scratchStrokePath: Path = Path(),
    val embedPrimaryPath: Path = Path(),
    val embedSecondaryPath: Path = Path(),
)

@Composable
internal fun rememberReaderDrawPaints(
    inkArgb: Int,
    secondaryInkArgb: Int,
    accentArgb: Int,
    formatting: ReaderFormatting,
): ReaderDrawPaints {
    val density = LocalDensity.current
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pillBackgroundArgb = colors.background.toArgb()
    val pillSurfaceSubtleArgb = colors.surfaceSubtle.toArgb()
    val pillAccentBorderArgb = colors.accent.copy(alpha = 0.55f).toArgb()
    val footnotePillColors = remember(
        style.isTonal,
        inkArgb,
        accentArgb,
        pillBackgroundArgb,
        pillSurfaceSubtleArgb,
        pillAccentBorderArgb,
        density.density,
    ) {
        AndroidStaticLayoutMeasurer.FootnotePillColors(
            isTonal = style.isTonal,
            textColorArgb = if (style.isTonal) accentArgb else inkArgb,
            fillColorArgb = if (style.isTonal) pillSurfaceSubtleArgb else pillBackgroundArgb,
            borderColorArgb = if (style.isTonal) pillAccentBorderArgb else inkArgb,
            strokeWidthPx = with(density) { (if (style.isTonal) 1.dp else 1.25.dp).toPx() },
        )
    }
    val badgeTextPaint = remember(secondaryInkArgb, density.density, density.fontScale) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryInkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            textSize = with(density) { 10.sp.toPx() }
        }
    }
    val fallbackTextPaint = remember(secondaryInkArgb, density.density, density.fontScale) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryInkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = with(density) { 12.sp.toPx() }
        }
    }
    val readingFontScale = EInkTheme.systemFontScale
    val bodyTextSizePx = (formatting.fontSizeSp * readingFontScale * density.density)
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
    val tableTextSizePx = (bodyTextSizePx * 0.85f).coerceAtLeast(10f)
    val tableMetaPaint = remember(secondaryInkArgb, embedMetrics.smallTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryInkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            textSize = embedMetrics.smallTextSizePx
        }
    }
    val tableExpandButtonPaint = remember(inkArgb, bodyTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            textSize = (bodyTextSizePx * 0.78f).coerceAtLeast(10f)
        }
    }
    val tableFallbackCellPaint = remember(inkArgb, tableTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            textSize = tableTextSizePx
        }
    }
    val tableFallbackHeaderPaint = remember(inkArgb, tableTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            textSize = tableTextSizePx
        }
    }
    val tableFallbackCaptionPaint = remember(secondaryInkArgb, tableTextSizePx) {
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryInkArgb
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            textSize = tableTextSizePx
        }
    }
    return remember(
        inkArgb,
        secondaryInkArgb,
        accentArgb,
        footnotePillColors,
        badgeTextPaint,
        fallbackTextPaint,
        embedMetrics,
        embedProviderPaint,
        embedTitlePaint,
        embedUrlPaint,
        embedMetaPaint,
        embedBodyFallbackPaint,
        tableMetaPaint,
        tableExpandButtonPaint,
        tableFallbackCellPaint,
        tableFallbackHeaderPaint,
        tableFallbackCaptionPaint,
    ) {
        ReaderDrawPaints(
            inkArgb = inkArgb,
            secondaryInkArgb = secondaryInkArgb,
            accentArgb = accentArgb,
            footnotePillColors = footnotePillColors,
            badgeTextPaint = badgeTextPaint,
            fallbackTextPaint = fallbackTextPaint,
            embedMetrics = embedMetrics,
            embedProviderPaint = embedProviderPaint,
            embedTitlePaint = embedTitlePaint,
            embedUrlPaint = embedUrlPaint,
            embedMetaPaint = embedMetaPaint,
            embedBodyFallbackPaint = embedBodyFallbackPaint,
            tableMetaPaint = tableMetaPaint,
            tableExpandButtonPaint = tableExpandButtonPaint,
            tableFallbackCellPaint = tableFallbackCellPaint,
            tableFallbackHeaderPaint = tableFallbackHeaderPaint,
            tableFallbackCaptionPaint = tableFallbackCaptionPaint,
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

internal sealed interface PageTapHit {
    data class ExternalLink(
        val url: String,
        val isArticleTitleLink: Boolean = false,
    ) : PageTapHit

    data class Footnote(
        val footnoteId: String,
    ) : PageTapHit

    data class Backlink(
        val targetBlockIndex: Int,
        val targetCharOffset: Int,
    ) : PageTapHit

    data class TableViewer(
        val blockIndex: Int,
    ) : PageTapHit

    data class ImageViewer(
        val blockIndex: Int,
    ) : PageTapHit
}

internal fun findPageLinkOrEmbedHit(
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
): PageLinkHit? {
    val hit = findPageTapHit(
        page = page,
        tapX = tapX,
        tapY = tapY,
        horizontalSlopPx = horizontalSlopPx,
        verticalSlopPx = verticalSlopPx,
        includeFootnotesAndBacklinks = false,
        includeExternalLinks = true,
        includeTableViewer = false,
    ) as? PageTapHit.ExternalLink ?: return null
    return PageLinkHit(url = hit.url, isArticleTitleLink = hit.isArticleTitleLink)
}

internal fun findPageTapHit(
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
    horizontalSlopPx: Float = 0f,
    verticalSlopPx: Float = 0f,
    footnoteHorizontalSlopPx: Float = horizontalSlopPx,
    footnoteVerticalSlopPx: Float = verticalSlopPx,
    includeFootnotesAndBacklinks: Boolean = true,
    includeExternalLinks: Boolean = true,
    includeTableViewer: Boolean = true,
    includeImageViewer: Boolean = false,
    density: Float = 1.5f,
): PageTapHit? {
    if (includeExternalLinks) {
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
                    xPx = embedEmbedX(embedHit),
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
                    return PageTapHit.ExternalLink(url = bodyMatch.url, isArticleTitleLink = false)
                }
            }
            return PageTapHit.ExternalLink(url = embedHit.url, isArticleTitleLink = false)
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
            return PageTapHit.ExternalLink(url = imageUrl, isArticleTitleLink = false)
        }
    }

    val tableSlices = page.items.filterIsInstance<PageSlice.TableSlice>()
    if (includeTableViewer && tableSlices.isNotEmpty()) {
        for (slice in tableSlices) {
            val viewerHit = findTableSliceTapHit(
                slice = slice,
                tapX = tapX,
                tapY = tapY,
                includeFootnotesAndBacklinks = false,
                includeExternalLinks = false,
                includeTableViewer = true,
                density = density,
            )
            if (viewerHit is PageTapHit.TableViewer) {
                return viewerHit
            }
        }
    }

    val textSlices = page.items.filterIsInstance<PageSlice.TextSlice>()
    if (textSlices.isNotEmpty() || tableSlices.isNotEmpty()) {
        fun bestTextOrTableHit(
            fnHSlop: Float,
            fnVSlop: Float,
            linkHSlop: Float,
            linkVSlop: Float,
        ): PageTapHit? {
            var bestHit: PageTapHit? = null
            var bestDist = Float.POSITIVE_INFINITY
            var bestPriority = Int.MAX_VALUE // 0 = footnote, 1 = backlink, 2 = link

            fun consider(hit: PageTapHit, distSq: Float, priority: Int) {
                if (distSq < bestDist || (distSq == bestDist && priority < bestPriority)) {
                    bestDist = distSq
                    bestHit = hit
                    bestPriority = priority
                }
            }

            if (includeFootnotesAndBacklinks) {
                for (slice in textSlices) {
                    AndroidStaticLayoutMeasurer.findFootnoteMatchAt(
                        slice = slice,
                        tapX = tapX,
                        tapY = tapY,
                        horizontalSlopPx = fnHSlop,
                        verticalSlopPx = fnVSlop,
                    )?.let { consider(PageTapHit.Footnote(it.footnoteId), it.distanceSq, 0) }
                    AndroidStaticLayoutMeasurer.findBacklinkMatchAt(
                        slice = slice,
                        tapX = tapX,
                        tapY = tapY,
                        horizontalSlopPx = fnHSlop,
                        verticalSlopPx = fnVSlop,
                    )?.let {
                        consider(
                            PageTapHit.Backlink(it.targetBlockIndex, it.targetCharOffset),
                            it.distanceSq,
                            1,
                        )
                    }
                }
            }
            if (includeExternalLinks) {
                for (slice in textSlices) {
                    AndroidStaticLayoutMeasurer.findLinkMatchAt(
                        slice = slice,
                        tapX = tapX,
                        tapY = tapY,
                        horizontalSlopPx = linkHSlop,
                        verticalSlopPx = linkVSlop,
                    )?.let {
                        consider(
                            PageTapHit.ExternalLink(it.url, it.isBlockLink),
                            it.distanceSq,
                            2,
                        )
                    }
                }
            }
            for (slice in tableSlices) {
                findTableSliceTapHit(
                    slice = slice,
                    tapX = tapX,
                    tapY = tapY,
                    horizontalSlopPx = linkHSlop,
                    verticalSlopPx = linkVSlop,
                    footnoteHorizontalSlopPx = fnHSlop,
                    footnoteVerticalSlopPx = fnVSlop,
                    includeFootnotesAndBacklinks = includeFootnotesAndBacklinks,
                    includeExternalLinks = includeExternalLinks,
                    includeTableViewer = false,
                    density = density,
                )?.let { tableHit ->
                    val prio = when (tableHit) {
                        is PageTapHit.Footnote -> 0
                        is PageTapHit.Backlink -> 1
                        is PageTapHit.ExternalLink -> 2
                        is PageTapHit.TableViewer,
                        is PageTapHit.ImageViewer,
                        -> -1
                    }
                    if (bestHit == null || prio < bestPriority) {
                        bestHit = tableHit
                        bestPriority = prio
                    }
                }
            }
            return bestHit
        }

        bestTextOrTableHit(fnHSlop = 1f, fnVSlop = 0f, linkHSlop = 1f, linkVSlop = 0f)?.let { return it }

        val hasSlop = horizontalSlopPx > 1f ||
            verticalSlopPx > 0f ||
            footnoteHorizontalSlopPx > 1f ||
            footnoteVerticalSlopPx > 0f
        if (hasSlop) {
            bestTextOrTableHit(
                fnHSlop = maxOf(1f, footnoteHorizontalSlopPx),
                fnVSlop = maxOf(0f, footnoteVerticalSlopPx),
                linkHSlop = maxOf(1f, horizontalSlopPx),
                linkVSlop = maxOf(0f, verticalSlopPx),
            )?.let { return it }
        }
    }

    if (includeImageViewer) {
        val viewerImage = page.items
            .filterIsInstance<PageSlice.ImageSlice>()
            .firstOrNull { slice ->
                slice.linkUrl == null &&
                    slice.widthPx >= 48 &&
                    slice.heightPx >= 48 &&
                    (!slice.localPath.isNullOrBlank() || slice.intrinsicWidthPx >= 48) &&
                    tapX >= slice.xPx &&
                    tapX <= slice.xPx + slice.widthPx &&
                    tapY >= slice.yPx &&
                    tapY <= slice.yPx + slice.heightPx
            }
        if (viewerImage != null) {
            return PageTapHit.ImageViewer(blockIndex = viewerImage.blockIndex)
        }
    }
    return null
}

internal fun findPageImageAltAt(
    page: RenderedPage,
    tapX: Float,
    tapY: Float,
): ImageAltText? {
    if (!tapX.isFinite() || !tapY.isFinite()) return null
    for (slice in page.items) {
        if (slice !is PageSlice.ImageSlice) continue
        if (tapX >= slice.xPx &&
            tapX <= slice.xPx + slice.widthPx &&
            tapY >= slice.yPx &&
            tapY <= slice.yPx + slice.heightPx
        ) {
            resolveImageAltDisplay(slice.alt, slice.title)?.let { return it }
        }
    }
    return null
}

private fun embedEmbedX(slice: PageSlice.EmbedSlice): Int = slice.xPx + slice.paddingPx

private data class ImageDecodeRequest(
    val path: String,
    val srcLeft: Int = 0,
    val srcTop: Int = 0,
    val srcWidth: Int = 0,
    val srcHeight: Int = 0,
    val maxOutWidthPx: Int = 0,
    val maxOutHeightPx: Int = 0,
    val expectedSrcWidthPx: Int = 0,
    val expectedSrcHeightPx: Int = 0,
) {
    val isRegion: Boolean
        get() = srcWidth > 0 && srcHeight > 0
}

private fun PageSlice.ImageSlice.toDecodeRequest(): ImageDecodeRequest? {
    val path = localPath ?: return null
    return if (srcWidthPx > 0 && srcHeightPx > 0) {
        ImageDecodeRequest(
            path = path,
            srcLeft = srcLeftPx,
            srcTop = srcTopPx,
            srcWidth = srcWidthPx,
            srcHeight = srcHeightPx,
            maxOutWidthPx = widthPx.coerceIn(64, 2048),
            maxOutHeightPx = heightPx.coerceIn(64, 2048),
            expectedSrcWidthPx = intrinsicWidthPx,
            expectedSrcHeightPx = intrinsicHeightPx,
        )
    } else {
        ImageDecodeRequest(path = path)
    }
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
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
    modifier: Modifier = Modifier,
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    isScrollableMode: Boolean = false,
    wideTableScrollOffsets: SnapshotStateMap<Int, Int>? = null,
    showOverlay: Boolean = false,
    allowLinkActionSheetWithoutBrowser: Boolean = false,
    onToggleOverlay: () -> Unit = {},
    onOpenTableViewer: (Int) -> Unit = {},
    onOpenFootnote: (String) -> Unit = {},
    onJumpToBacklink: (Int, Int) -> Unit = { _, _ -> },
    onOpenLink: (String) -> Unit = {},
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pageImageRequests = remember(page) {
        page.items
            .mapNotNull { slice ->
                when (slice) {
                    is PageSlice.ImageSlice -> slice.toDecodeRequest()
                    is PageSlice.EmbedSlice -> slice.thumbnailLocalPath?.let { ImageDecodeRequest(path = it) }
                    else -> null
                }
            }
            .distinct()
    }

    val warmBitmaps = remember(pageImageRequests, nonEInkMode) {
        buildMap<ImageDecodeRequest, DecodedBitmapState> {
            for (req in pageImageRequests) {
                val bmp = if (req.isRegion) {
                    peekInlineImageRegionBitmap(
                        req.path,
                        req.srcLeft,
                        req.srcTop,
                        req.srcWidth,
                        req.srcHeight,
                        req.maxOutWidthPx,
                        req.maxOutHeightPx,
                        req.expectedSrcWidthPx,
                        req.expectedSrcHeightPx,
                    )
                } else {
                    peekInlineImageBitmap(req.path)
                }
                if (bmp != null) {
                    put(req, DecodedBitmapState.Loaded(bmp.asImageBitmap()))
                } else {
                    put(req, DecodedBitmapState.Loading)
                }
            }
        }
    }

    val decodedImagesState = remember(pageImageRequests, nonEInkMode) {
        mutableStateOf(warmBitmaps)
    }
    LaunchedEffect(pageImageRequests, nonEInkMode) {
        if (pageImageRequests.isEmpty()) {
            decodedImagesState.value = emptyMap()
        } else {
            val missingRequests = pageImageRequests.filter { warmBitmaps[it] !is DecodedBitmapState.Loaded }
            if (missingRequests.isNotEmpty()) {
                val loadedMissing = withContext(Dispatchers.IO) {
                    buildMap<ImageDecodeRequest, DecodedBitmapState> {
                        for (req in missingRequests) {
                            val bmp = if (req.isRegion) {
                                loadInlineImageRegionBitmap(
                                    req.path,
                                    req.srcLeft,
                                    req.srcTop,
                                    req.srcWidth,
                                    req.srcHeight,
                                    req.maxOutWidthPx,
                                    req.maxOutHeightPx,
                                    req.expectedSrcWidthPx,
                                    req.expectedSrcHeightPx,
                                )
                            } else {
                                loadInlineImageBitmap(req.path)
                            }
                            if (bmp != null) {
                                put(req, DecodedBitmapState.Loaded(bmp.asImageBitmap()))
                            } else {
                                put(req, DecodedBitmapState.Failed)
                            }
                        }
                    }
                }
                decodedImagesState.value = warmBitmaps + loadedMissing
            }
        }
    }
    val decodedImages = decodedImagesState.value

    val pageAccessibilitySummary = remember(page) {
        page.items
            .mapNotNull { slice ->
                when (slice) {
                    is PageSlice.TextSlice -> slice.plainTextSlice.trim().takeIf { it.isNotEmpty() }
                    is PageSlice.ImageSlice -> resolveImageAltDisplay(slice.alt, slice.title)?.let { altDisplay ->
                        if (altDisplay.secondary != null) {
                            "${altDisplay.primary} — ${altDisplay.secondary}"
                        } else {
                            altDisplay.primary
                        }
                    }
                    is PageSlice.RuleSlice -> null
                    is PageSlice.EmbedSlice -> listOfNotNull(
                        slice.providerLabel.trim().takeIf { it.isNotEmpty() },
                        slice.authorLabel?.trim()?.takeIf { it.isNotEmpty() },
                        (slice.bodyPlainText ?: slice.title)?.trim()?.takeIf { it.isNotEmpty() },
                        slice.footerMeta?.trim()?.takeIf { it.isNotEmpty() },
                        slice.displayUrl.trim().takeIf { it.isNotEmpty() },
                    ).joinToString(": ")
                    is PageSlice.TableSlice -> buildString {
                        slice.captionText?.plainText?.trim()?.takeIf { it.isNotEmpty() }?.let {
                            append(it)
                            append('\n')
                        }
                        for (row in slice.rows) {
                            val rowStr = row.cells
                                .filter { !it.isRowSpanPlaceholder && it.text.plainText.isNotBlank() }
                                .joinToString(" | ") { it.text.plainText.trim() }
                            if (rowStr.isNotEmpty()) {
                                append(rowStr)
                                append('\n')
                            }
                        }
                    }.trim().ifEmpty { "Table (${slice.columnCount} columns)" }
                }
            }
            .joinToString("\n")
            .ifBlank { "Empty page" }
    }

    val density = LocalDensity.current
    val imagePlaceholderLayouts = remember(
        page,
        decodedImages,
        imageLoadContext,
        paints.fallbackTextPaint,
        density.density,
    ) {
        val padPx = with(density) { 8.dp.toPx().toInt() }
        val lineHeight = (
            paints.fallbackTextPaint.fontMetrics.descent -
                paints.fallbackTextPaint.fontMetrics.ascent
            ).coerceAtLeast(1f)
        buildMap<Int, Pair<StaticLayout, Int>> {
            page.items.forEachIndexed { index, slice ->
                if (slice is PageSlice.ImageSlice) {
                    val req = slice.toDecodeRequest()
                    val decodeState = req?.let { decodedImages[it] }
                    if (decodeState !is DecodedBitmapState.Loaded) {
                        val availW = (slice.widthPx - padPx * 2).coerceAtLeast(0)
                        val availH = (slice.heightPx - padPx * 2).coerceAtLeast(0)
                        if (availW >= 16 && availH >= 14) {
                            val maxLines = (availH / lineHeight).toInt().coerceIn(1, 4)
                            val label = resolveImagePlaceholderText(
                                localPath = slice.localPath,
                                decodeState = decodeState,
                                unavailableReason = slice.unavailableReason,
                                isAnimated = slice.isAnimated,
                                alt = slice.alt,
                                title = slice.title,
                                loadContext = imageLoadContext,
                                allowMultiline = maxLines >= 2,
                            )
                            if (label != null) {
                                val layout = StaticLayout.Builder
                                    .obtain(label, 0, label.length, paints.fallbackTextPaint, availW)
                                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                                    .setMaxLines(maxLines)
                                    .setEllipsize(TextUtils.TruncateAt.END)
                                    .build()
                                put(index, layout to padPx)
                            }
                        }
                    }
                }
            }
        }
    }
    val embedCachedLayouts = remember(page, paints.embedTitlePaint, paints.embedBodyFallbackPaint) {
        buildMap<Int, Pair<StaticLayout?, StaticLayout?>> {
            page.items.forEachIndexed { index, slice ->
                if (slice is PageSlice.EmbedSlice) {
                    val textBandTop = slice.yPx + slice.thumbnailHeightPx
                    val textBandBottom = slice.yPx + slice.heightPx
                    if (textBandBottom > textBandTop) {
                        val pad = slice.paddingPx.coerceAtLeast(1)
                        val innerW = (slice.widthPx - pad * 2).coerceAtLeast(24)
                        val titleText = slice.title?.trim()
                        val measuredBody = slice.measuredBody
                        val bodyPlainText = slice.bodyPlainText
                        if (slice.bodyHeightPx > 0 && (measuredBody != null || !bodyPlainText.isNullOrEmpty())) {
                            if ((measuredBody == null || measuredBody.renderHandle !is StaticLayout) &&
                                !bodyPlainText.isNullOrEmpty()
                            ) {
                                val fallbackBodyLayout = StaticLayout.Builder
                                    .obtain(bodyPlainText, 0, bodyPlainText.length, paints.embedBodyFallbackPaint, innerW)
                                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                                    .setLineSpacing(0f, 1.25f)
                                    .setIncludePad(false)
                                    .setEllipsize(TextUtils.TruncateAt.END)
                                    .build()
                                put(index, null to fallbackBodyLayout)
                            }
                        } else if (!titleText.isNullOrEmpty() && slice.titleMaxLines > 0) {
                            val titleLayout = StaticLayout.Builder
                                .obtain(titleText, 0, titleText.length, paints.embedTitlePaint, innerW)
                                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                                .setMaxLines(slice.titleMaxLines)
                                .setEllipsize(TextUtils.TruncateAt.END)
                                .setIncludePad(false)
                                .build()
                            put(index, titleLayout to null)
                        }
                    }
                }
            }
        }
    }

    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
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
                page.items.forEachIndexed { sliceIndex, slice ->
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
                                    fillPath = paints.scratchFillPath,
                                    strokePath = paints.scratchStrokePath,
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
                                footnotePillColors = paints.footnotePillColors,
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
                            val img = (slice.toDecodeRequest()?.let { decodedImages[it] } as? DecodedBitmapState.Loaded)?.bitmap
                            if (img != null) {
                                drawImage(
                                    image = img,
                                    dstOffset = IntOffset(slice.xPx, slice.yPx),
                                    dstSize = IntSize(slice.widthPx, slice.heightPx),
                                )
                                if (slice.hasOverlapFromPrevious && !isScrollableMode && !nonEInkMode) {
                                    val overlapFrac = if (slice.overlapFractionFromPrevious > 0f) {
                                        slice.overlapFractionFromPrevious
                                    } else {
                                        0.10f
                                    }
                                    val overlapY = slice.yPx + slice.heightPx * overlapFrac
                                    val tickLenPx = minOf(6.dp.toPx(), slice.widthPx * 0.25f)
                                    val tickStrokePx = 1.dp.toPx()
                                    drawLine(
                                        color = colors.border,
                                        start = Offset(slice.xPx.toFloat(), overlapY),
                                        end = Offset(slice.xPx + tickLenPx, overlapY),
                                        strokeWidth = tickStrokePx,
                                    )
                                    drawLine(
                                        color = colors.border,
                                        start = Offset(slice.xPx + slice.widthPx - tickLenPx, overlapY),
                                        end = Offset((slice.xPx + slice.widthPx).toFloat(), overlapY),
                                        strokeWidth = tickStrokePx,
                                    )
                                }
                                val showGifBadge = slice.isAnimated && !nonEInkMode && slice.widthPx >= 64 && slice.heightPx >= 40
                                if (showGifBadge) {
                                    drawImageCornerBadge(
                                        label = "GIF",
                                        sliceX = slice.xPx.toFloat(),
                                        sliceY = slice.yPx.toFloat(),
                                        sliceWidth = slice.widthPx.toFloat(),
                                        sliceHeight = slice.heightPx.toFloat(),
                                        alignRight = true,
                                        surfaceColor = colors.surfaceSubtle,
                                        borderColor = colors.border,
                                        textPaint = paints.badgeTextPaint,
                                    )
                                }
                                val showStripCounterBadge = slice.stripCount > 1 &&
                                    !isScrollableMode &&
                                    slice.widthPx >= 64 &&
                                    slice.heightPx >= 40
                                val stripCounterLabel = if (showStripCounterBadge) {
                                    "${slice.stripIndex + 1}/${slice.stripCount}"
                                } else {
                                    null
                                }
                                val stripCounterOnRight = !showGifBadge
                                if (stripCounterLabel != null) {
                                    drawImageCornerBadge(
                                        label = stripCounterLabel,
                                        sliceX = slice.xPx.toFloat(),
                                        sliceY = slice.yPx.toFloat(),
                                        sliceWidth = slice.widthPx.toFloat(),
                                        sliceHeight = slice.heightPx.toFloat(),
                                        alignRight = stripCounterOnRight,
                                        surfaceColor = colors.surfaceSubtle,
                                        borderColor = colors.border,
                                        textPaint = paints.badgeTextPaint,
                                    )
                                }
                                val showAltCornerBadge = slice.showAltBadge &&
                                    slice.widthPx >= 64 &&
                                    slice.heightPx >= 40 &&
                                    (
                                        !showGifBadge ||
                                            canFitAltBadgeAlongsideGifBadge(
                                                sliceWidthPx = slice.widthPx.toFloat(),
                                                insetPx = CORNER_BADGE_INSET_DP.dp.toPx(),
                                                hPadPx = CORNER_BADGE_H_PAD_DP.dp.toPx(),
                                                minGapPx = CORNER_BADGE_MIN_GAP_DP.dp.toPx(),
                                                textPaint = paints.badgeTextPaint,
                                            )
                                        ) &&
                                    (
                                        stripCounterLabel == null ||
                                            (
                                                stripCounterOnRight &&
                                                    canFitAltBadgeAlongsideLabel(
                                                        rightLabel = stripCounterLabel,
                                                        sliceWidthPx = slice.widthPx.toFloat(),
                                                        insetPx = CORNER_BADGE_INSET_DP.dp.toPx(),
                                                        hPadPx = CORNER_BADGE_H_PAD_DP.dp.toPx(),
                                                        minGapPx = CORNER_BADGE_MIN_GAP_DP.dp.toPx(),
                                                        textPaint = paints.badgeTextPaint,
                                                    )
                                                )
                                        )
                                if (showAltCornerBadge) {
                                    drawImageCornerBadge(
                                        label = "ALT",
                                        sliceX = slice.xPx.toFloat(),
                                        sliceY = slice.yPx.toFloat(),
                                        sliceWidth = slice.widthPx.toFloat(),
                                        sliceHeight = slice.heightPx.toFloat(),
                                        alignRight = false,
                                        surfaceColor = colors.surfaceSubtle,
                                        borderColor = colors.border,
                                        textPaint = paints.badgeTextPaint,
                                    )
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
                                val cachedPlaceholder = imagePlaceholderLayouts[sliceIndex]
                                if (cachedPlaceholder != null) {
                                    val (layout, padPx) = cachedPlaceholder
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
                            val cachedEmbed = embedCachedLayouts[sliceIndex]
                            drawEmbedSlice(
                                slice = slice,
                                thumbnail = slice.thumbnailLocalPath?.let {
                                    (decodedImages[ImageDecodeRequest(path = it)] as? DecodedBitmapState.Loaded)?.bitmap
                                },
                                metrics = paints.embedMetrics,
                                canOpenExternalUrls = canOpenExternalUrls,
                                surfaceColor = colors.surface,
                                borderColor = colors.border,
                                dividerColor = colors.divider,
                                accentColor = colors.accent,
                                inkColor = colors.ink,
                                inkArgb = paints.inkArgb,
                                accentArgb = paints.accentArgb,
                                borderWidth = style.subtleBorderWidth,
                                providerPaint = paints.embedProviderPaint,
                                titlePaint = paints.embedTitlePaint,
                                urlPaint = paints.embedUrlPaint,
                                metaPaint = paints.embedMetaPaint,
                                bodyFallbackPaint = paints.embedBodyFallbackPaint,
                                primaryPath = paints.embedPrimaryPath,
                                secondaryPath = paints.embedSecondaryPath,
                                cachedTitleLayout = cachedEmbed?.first,
                                cachedFallbackBodyLayout = cachedEmbed?.second,
                            )
                        }

                        is PageSlice.TableSlice -> {
                            val useWideOverlay = isScrollableMode &&
                                nonEInkMode &&
                                slice.renderMode == TableRenderMode.WIDE_SCROLL_GRID &&
                                wideTableScrollOffsets != null
                            drawTableSlice(
                                slice = slice,
                                trimTopPx = trimTopPx,
                                isScrollableMode = isScrollableMode,
                                isTonal = style.isTonal,
                                backgroundColor = colors.background,
                                surfaceSubtleColor = colors.surfaceSubtle,
                                borderColor = colors.border,
                                dividerColor = colors.divider,
                                inkColor = colors.ink,
                                accentColor = colors.accent,
                                inkArgb = paints.inkArgb,
                                secondaryInkArgb = paints.secondaryInkArgb,
                                linkColorArgb = paints.accentArgb,
                                footnotePillColors = paints.footnotePillColors,
                                metaPaint = paints.tableMetaPaint,
                                expandButtonPaint = paints.tableExpandButtonPaint,
                                fallbackCellPaint = paints.tableFallbackCellPaint,
                                fallbackHeaderPaint = paints.tableFallbackHeaderPaint,
                                fallbackCaptionPaint = paints.tableFallbackCaptionPaint,
                                skipWideBodyAndStationaryHeader = useWideOverlay,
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
                key(slice.blockIndex, slice.src, slice.linkUrl) {
                    AnimatedGifSliceOverlay(
                        slice = slice,
                        yOffsetPx = -trimTopPx,
                        shouldPlay = shouldPlayAnimation,
                        badgeTextPaint = paints.badgeTextPaint,
                        loadAnimatedMediaFile = loadAnimatedMediaFile,
                    )
                }
            }

            if (isScrollableMode && wideTableScrollOffsets != null) {
                val wideSlices = page.items
                    .filterIsInstance<PageSlice.TableSlice>()
                    .filter { it.renderMode == TableRenderMode.WIDE_SCROLL_GRID }
                for ((idx, slice) in wideSlices.withIndex()) {
                    key(slice.blockIndex, idx) {
                        WideTableHorizontalOverlay(
                            slice = slice,
                            trimTopPx = trimTopPx,
                            isScrollableMode = true,
                            paints = paints,
                            canOpenExternalUrls = canOpenExternalUrls,
                            allowLinkActionSheetWithoutBrowser = allowLinkActionSheetWithoutBrowser,
                            showOverlay = showOverlay,
                            sharedHorizontalScrollOffsets = wideTableScrollOffsets,
                            onToggleOverlay = onToggleOverlay,
                            onOpenTableViewer = onOpenTableViewer,
                            onOpenFootnote = onOpenFootnote,
                            onJumpToBacklink = onJumpToBacklink,
                            onOpenLink = onOpenLink,
                        )
                    }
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
    badgeTextPaint: Paint,
    loadAnimatedMediaFile: suspend (String, String?, String?) -> File?,
) {
    val density = LocalDensity.current
    var loadAttempt by remember(slice.src, slice.localPath, slice.linkUrl) { mutableIntStateOf(0) }
    var lastLoadReturnedNull by remember(slice.src, slice.localPath, slice.linkUrl) { mutableStateOf(false) }
    LaunchedEffect(shouldPlay) {
        if (shouldPlay && lastLoadReturnedNull) {
            lastLoadReturnedNull = false
            loadAttempt++
        }
    }
    val drawable by produceState<AnimatedImageDrawable?>(
        initialValue = null,
        slice.src,
        slice.localPath,
        slice.linkUrl,
        slice.widthPx,
        slice.heightPx,
        loadAttempt,
    ) {
        val loaded = withContext(Dispatchers.IO) {
            val file = loadAnimatedMediaFile(slice.src, slice.localPath, slice.linkUrl)
                ?: return@withContext null
            decodeAnimatedImageDrawable(
                file = file,
                maxWidthPx = slice.widthPx.coerceAtLeast(1),
                maxHeightPx = slice.heightPx.coerceAtLeast(1),
            )
        }
        lastLoadReturnedNull = loaded == null
        value = loaded
    }

    val viewController = remember { AnimatedImageViewController() }

    DisposableEffect(viewController, drawable) {
        onDispose {
            drawable?.stop()
        }
    }

    DisposableEffect(viewController, drawable, shouldPlay) {
        val current = drawable
        viewController.shouldPlay = shouldPlay
        if (current != null) {
            viewController.syncCurrentPlayback()
        }
        onDispose {
            current?.stop()
        }
    }

    val colors = EInkTheme.colors
    val bgArgb = colors.background.toArgb()
    val activeDrawable = drawable
    if (activeDrawable != null) {
        val showOverlayAltBadge = slice.showAltBadge && slice.widthPx >= 64 && slice.heightPx >= 40
        Box(
            modifier = Modifier
                .offset { IntOffset(slice.xPx, slice.yPx + yOffsetPx) }
                .size(
                    width = with(density) { slice.widthPx.toDp() },
                    height = with(density) { slice.heightPx.toDp() },
                ),
        ) {
            AndroidView(
                factory = { ctx ->
                    ImageView(ctx).apply {
                        setBackgroundColor(bgArgb)
                        isClickable = false
                        isLongClickable = false
                        isFocusable = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        scaleType = ImageView.ScaleType.FIT_XY
                        viewController.bind(this, activeDrawable, shouldPlay)
                    }
                },
                update = { view ->
                    view.setBackgroundColor(bgArgb)
                    viewController.bind(view, activeDrawable, shouldPlay)
                },
                onRelease = {
                    viewController.release()
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (showOverlayAltBadge) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawImageCornerBadge(
                        label = "ALT",
                        sliceX = 0f,
                        sliceY = 0f,
                        sliceWidth = size.width,
                        sliceHeight = size.height,
                        alignRight = false,
                        surfaceColor = colors.surfaceSubtle,
                        borderColor = colors.border,
                        textPaint = badgeTextPaint,
                    )
                }
            }
        }
    }
}

private const val CORNER_BADGE_INSET_DP = 6
private const val CORNER_BADGE_H_PAD_DP = 5
private const val CORNER_BADGE_V_PAD_DP = 3
private const val CORNER_BADGE_MIN_GAP_DP = 4

internal fun measureCornerBadgeWidthPx(
    label: String,
    sliceWidthPx: Float,
    insetPx: Float,
    hPadPx: Float,
    textPaint: Paint,
): Float {
    val textWidth = textPaint.measureText(label)
    return (textWidth + hPadPx * 2f)
        .coerceAtMost((sliceWidthPx - insetPx * 2f).coerceAtLeast(1f))
}

internal fun canFitAltBadgeAlongsideLabel(
    rightLabel: String,
    sliceWidthPx: Float,
    insetPx: Float,
    hPadPx: Float,
    minGapPx: Float,
    textPaint: Paint,
): Boolean {
    val rightBadgeW = measureCornerBadgeWidthPx(rightLabel, sliceWidthPx, insetPx, hPadPx, textPaint)
    val altBadgeW = measureCornerBadgeWidthPx("ALT", sliceWidthPx, insetPx, hPadPx, textPaint)
    return insetPx * 2f + altBadgeW + rightBadgeW + minGapPx <= sliceWidthPx
}

internal fun canFitAltBadgeAlongsideGifBadge(
    sliceWidthPx: Float,
    insetPx: Float,
    hPadPx: Float,
    minGapPx: Float,
    textPaint: Paint,
): Boolean = canFitAltBadgeAlongsideLabel(
    rightLabel = "GIF",
    sliceWidthPx = sliceWidthPx,
    insetPx = insetPx,
    hPadPx = hPadPx,
    minGapPx = minGapPx,
    textPaint = textPaint,
)

private fun DrawScope.drawImageCornerBadge(
    label: String,
    sliceX: Float,
    sliceY: Float,
    sliceWidth: Float,
    sliceHeight: Float,
    alignRight: Boolean,
    surfaceColor: Color,
    borderColor: Color,
    textPaint: Paint,
) {
    val insetPx = CORNER_BADGE_INSET_DP.dp.toPx()
    val borderPx = 1.dp.toPx()
    val hPadPx = CORNER_BADGE_H_PAD_DP.dp.toPx()
    val vPadPx = CORNER_BADGE_V_PAD_DP.dp.toPx()
    val textWidth = textPaint.measureText(label)
    val fm = textPaint.fontMetrics
    val textHeight = fm.descent - fm.ascent
    val badgeW = measureCornerBadgeWidthPx(label, sliceWidth, insetPx, hPadPx, textPaint)
    val badgeH = (textHeight + vPadPx * 2f)
        .coerceAtMost((sliceHeight - insetPx * 2f).coerceAtLeast(1f))
    val left = if (alignRight) {
        sliceX + sliceWidth - insetPx - badgeW
    } else {
        sliceX + insetPx
    }
    val top = sliceY + sliceHeight - insetPx - badgeH
    drawRect(
        color = surfaceColor,
        topLeft = Offset(left, top),
        size = Size(badgeW, badgeH),
    )
    drawRect(
        color = borderColor,
        topLeft = Offset(left, top),
        size = Size(badgeW, badgeH),
        style = Stroke(width = borderPx),
    )
    val textX = left + (badgeW - textWidth) * 0.5f
    val textY = top + (badgeH - textHeight) * 0.5f - fm.ascent
    drawContext.canvas.nativeCanvas.drawText(label, textX, textY, textPaint)
}

private fun decodeAnimatedImageDrawable(
    file: File,
    maxWidthPx: Int,
    maxHeightPx: Int,
): AnimatedImageDrawable? {
    val resized = runCatching {
        val source = ImageDecoder.createSource(file)
        ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
            val srcW = info.size.width
            val srcH = info.size.height
            if (!MonochromeLuminanceConverter.isWithinSourcePixelLimits(
                    widthPx = srcW,
                    heightPx = srcH,
                    maxDimPx = ContentDownloadManager.MAX_ANIMATED_SOURCE_DIM_PX,
                    maxPixels = ContentDownloadManager.MAX_ANIMATED_SOURCE_PIXELS,
                )
            ) {
                throw IllegalArgumentException("Animated image dimensions exceed limit: ${srcW}x${srcH}")
            }
            val scaled = computeAspectPreservingGifTargetSize(
                srcWidth = srcW,
                srcHeight = srcH,
                maxWidth = maxWidthPx,
                maxHeight = maxHeightPx,
            )
            if (scaled != null) {
                decoder.setTargetSize(scaled.first, scaled.second)
            }
        } as? AnimatedImageDrawable
    }.getOrNull()
    return resized?.apply {
        repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
    }
}

private class AnimatedImageViewController : View.OnAttachStateChangeListener {
    var activeDrawable: AnimatedImageDrawable? = null
    var shouldPlay: Boolean = false
    private var attachedView: ImageView? = null

    fun bind(view: ImageView, drawable: AnimatedImageDrawable, play: Boolean) {
        if (attachedView !== view) {
            attachedView?.removeOnAttachStateChangeListener(this)
            attachedView = view
            view.addOnAttachStateChangeListener(this)
        }
        val prev = activeDrawable
        if (prev !== drawable) {
            prev?.stop()
            activeDrawable = drawable
        }
        shouldPlay = play
        if (view.drawable !== drawable) {
            view.setImageDrawable(drawable)
        }
        syncPlaybackOnView(view)
    }

    fun syncCurrentPlayback() {
        val view = attachedView
        if (view != null) {
            syncPlaybackOnView(view)
        } else {
            activeDrawable?.stop()
        }
    }

    private fun syncPlaybackOnView(view: ImageView) {
        val drawable = activeDrawable ?: return
        if (shouldPlay && view.isAttachedToWindow) {
            if (!drawable.isRunning) {
                drawable.start()
            }
            view.post {
                if (shouldPlay && activeDrawable === drawable && view.isAttachedToWindow && !drawable.isRunning) {
                    drawable.start()
                }
            }
        } else {
            drawable.stop()
        }
    }

    fun release() {
        shouldPlay = false
        val view = attachedView
        attachedView = null
        view?.removeOnAttachStateChangeListener(this)
        activeDrawable?.stop()
        activeDrawable = null
        view?.setImageDrawable(null)
    }

    override fun onViewAttachedToWindow(v: View) {
        val view = v as? ImageView ?: return
        syncPlaybackOnView(view)
    }

    override fun onViewDetachedFromWindow(v: View) {
        activeDrawable?.stop()
    }
}

private fun DrawScope.drawTonalCodeBlockBackground(
    slice: PageSlice.TextSlice,
    pageIndex: Int,
    trimTopPx: Int,
    isScrollableMode: Boolean,
    surfaceColor: Color,
    strokeColor: Color,
    fillPath: Path,
    strokePath: Path,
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
        fillPath.rewind()
        fillPath.apply {
            moveTo(left, bottom)
            lineTo(left, top + r)
            quadraticTo(left, top, left + r, top)
            lineTo(right - r, top)
            quadraticTo(right, top, right, top + r)
            lineTo(right, bottom)
            close()
        }
        strokePath.rewind()
        strokePath.apply {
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
        fillPath.rewind()
        fillPath.apply {
            moveTo(left, top)
            lineTo(left, bottom - r)
            quadraticTo(left, bottom, left + r, bottom)
            lineTo(right - r, bottom)
            quadraticTo(right, bottom, right, bottom - r)
            lineTo(right, top)
            close()
        }
        strokePath.rewind()
        strokePath.apply {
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
