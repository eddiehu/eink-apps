package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastAny
import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.CloseCrossGlyph
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkDirectionalSwipe
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.MonochromeArtworkRepository
import com.epod.reader.data.ViewerHighResImage
import com.epod.reader.engine.AndroidImageGutterResolver
import com.epod.reader.engine.DocBlock
import com.epod.reader.engine.ImageAltText
import com.epod.reader.engine.ImageGutterResolver
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.engine.resolveImageAltDisplay
import com.epod.reader.ui.ReaderImageLoadContext
import com.epod.reader.ui.components.RotateRightGlyph
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ZoomDetailTile(
    val localPath: String,
    val rotated90: Boolean,
    val srcLeft: Int,
    val srcTop: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val bitmap: ImageBitmap,
)

@Composable
internal fun ReaderImageViewerSheet(
    image: DocBlock.ImageBlock,
    titleLabel: String?,
    colPage: Int,
    rowPage: Int,
    nonEInkMode: Boolean,
    horizontalCutoutInset: Dp,
    onColPageChange: (Int) -> Unit,
    onRowPageChange: (Int) -> Unit,
    onReportPageBounds: (colPages: Int, rowPages: Int) -> Unit,
    peekInlineImageBitmap: (String) -> Bitmap? = { null },
    loadInlineImageBitmap: suspend (String) -> Bitmap? = { null },
    peekInlineImageRegionBitmap: (
        filePath: String,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxOutWidthPx: Int,
        maxOutHeightPx: Int,
        expectedSrcWidthPx: Int,
        expectedSrcHeightPx: Int,
    ) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    loadInlineImageRegionBitmap: suspend (
        filePath: String,
        srcLeft: Int,
        srcTop: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxOutWidthPx: Int,
        maxOutHeightPx: Int,
        expectedSrcWidthPx: Int,
        expectedSrcHeightPx: Int,
    ) -> Bitmap? = { _, _, _, _, _, _, _, _, _ -> null },
    peekViewerImageBitmap: (String) -> Bitmap? = peekInlineImageBitmap,
    loadViewerImageBitmap: suspend (String) -> Bitmap? = loadInlineImageBitmap,
    loadViewerHighResImage: suspend (DocBlock.ImageBlock) -> ViewerHighResImage? = { null },
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    topCutoutInset: Dp = 0.dp,
    bottomCutoutInset: Dp = 0.dp,
    hostedInModal: Boolean = false,
    computeLayoutAsync: Boolean = hostedInModal,
    gutterResolver: ImageGutterResolver? = null,
    formatting: ReaderFormatting = ReaderFormatting(),
    readingFontSelection: EInkFontSelection = EInkFontSelection(
        fontId = formatting.fontId,
        weight = formatting.fontWeight,
    ),
    userFonts: List<EInkFontFamily> = emptyList(),
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style

    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestOnColPageChange by rememberUpdatedState(onColPageChange)
    val latestOnRowPageChange by rememberUpdatedState(onRowPageChange)
    val latestOnReportBounds by rememberUpdatedState(onReportPageBounds)

    if (!hostedInModal) {
        BackHandler(enabled = true) {
            latestOnDismiss()
        }
    }

    val altDisplay = remember(image.alt, image.title) {
        resolveImageAltDisplay(image.alt, image.title)
    }
    val resolvedTitle = remember(titleLabel, altDisplay) {
        titleLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: altDisplay?.primary
            ?: altDisplay?.secondary
            ?: "Image"
    }

    var rotated90 by remember(image.src, image.localPath) { mutableStateOf(false) }
    var showAltCard by remember(image.src, image.localPath) { mutableStateOf(false) }

    val resolvedIntrinsicDims: Pair<Int, Int>? = if (image.intrinsicWidth > 0 && image.intrinsicHeight > 0) {
        image.intrinsicWidth to image.intrinsicHeight
    } else if (!image.localPath.isNullOrBlank()) {
        if (computeLayoutAsync) {
            produceState<Pair<Int, Int>?>(
                initialValue = peekInlineImageBitmap(image.localPath)?.let { it.width to it.height },
                image.localPath,
                nonEInkMode,
            ) {
                value = withContext(Dispatchers.IO) {
                    val file = MonochromeArtworkRepository.resolveExistingImageFile(
                        filePath = image.localPath,
                        colorMode = nonEInkMode,
                    )
                    file?.let { ImageHeaderSniffer.sniffFile(it) }
                        ?: loadInlineImageBitmap(image.localPath)?.let { it.width to it.height }
                }
            }.value
        } else {
            remember(image.localPath, nonEInkMode) {
                peekInlineImageBitmap(image.localPath)?.let { it.width to it.height }
                    ?: MonochromeArtworkRepository.resolveExistingImageFile(
                        filePath = image.localPath,
                        colorMode = nonEInkMode,
                    )?.let { ImageHeaderSniffer.sniffFile(it) }
            }
        }
    } else {
        null
    }

    val latestLoadViewerHighResImage by rememberUpdatedState(loadViewerHighResImage)
    var upgradedImage by remember(image.src, image.localPath, nonEInkMode) {
        mutableStateOf<ViewerHighResImage?>(null)
    }
    LaunchedEffect(image.src, image.localPath, nonEInkMode) {
        val upgraded = try {
            withContext(Dispatchers.IO) { latestLoadViewerHighResImage(image) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (upgraded != null && upgraded.localPath.isNotBlank() && upgraded.widthPx > 0 && upgraded.heightPx > 0) {
            upgradedImage = upgraded
        }
    }
    val effectiveLocalPath = upgradedImage?.localPath ?: image.localPath
    val effectiveIntrinsicDims: Pair<Int, Int>? =
        upgradedImage?.let { it.widthPx to it.heightPx } ?: resolvedIntrinsicDims

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { /* Consume background taps cleanly. */ }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ -> change.consume() }
            },
    ) {
        if (!nonEInkMode || !style.isTonal) {
            EInkImageViewerBody(
                image = image,
                effectiveLocalPath = effectiveLocalPath,
                title = resolvedTitle,
                intrinsicDims = effectiveIntrinsicDims,
                altDisplay = altDisplay,
                showAltCard = showAltCard,
                rotated90 = rotated90,
                colPage = colPage,
                rowPage = rowPage,
                topCutoutInset = topCutoutInset,
                horizontalCutoutInset = horizontalCutoutInset,
                bottomCutoutInset = bottomCutoutInset,
                computeLayoutAsync = computeLayoutAsync,
                gutterResolver = gutterResolver,
                formatting = formatting,
                readingFontSelection = readingFontSelection,
                userFonts = userFonts,
                imageLoadContext = imageLoadContext,
                peekViewerImageBitmap = peekViewerImageBitmap,
                loadViewerImageBitmap = loadViewerImageBitmap,
                peekInlineImageRegionBitmap = peekInlineImageRegionBitmap,
                loadInlineImageRegionBitmap = loadInlineImageRegionBitmap,
                onToggleRotate = {
                    rotated90 = !rotated90
                    latestOnColPageChange(0)
                    latestOnRowPageChange(0)
                },
                onToggleAlt = { showAltCard = !showAltCard },
                onColPageChange = latestOnColPageChange,
                onRowPageChange = latestOnRowPageChange,
                onReportPageBounds = latestOnReportBounds,
                onDismiss = latestOnDismiss,
            )
        } else {
            NonEInkImageViewerBody(
                image = image,
                effectiveLocalPath = effectiveLocalPath,
                title = resolvedTitle,
                intrinsicDims = effectiveIntrinsicDims,
                altDisplay = altDisplay,
                showAltCard = showAltCard,
                rotated90 = rotated90,
                topCutoutInset = topCutoutInset,
                horizontalCutoutInset = horizontalCutoutInset,
                bottomCutoutInset = bottomCutoutInset,
                formatting = formatting,
                readingFontSelection = readingFontSelection,
                userFonts = userFonts,
                imageLoadContext = imageLoadContext,
                peekViewerImageBitmap = peekViewerImageBitmap,
                loadViewerImageBitmap = loadViewerImageBitmap,
                peekInlineImageRegionBitmap = peekInlineImageRegionBitmap,
                loadInlineImageRegionBitmap = loadInlineImageRegionBitmap,
                onToggleRotate = { rotated90 = !rotated90 },
                onToggleAlt = { showAltCard = !showAltCard },
                onReportPageBounds = latestOnReportBounds,
                onDismiss = latestOnDismiss,
            )
        }
    }
}

@Composable
private fun ImageViewerHeaderBar(
    title: String,
    rotated90: Boolean,
    hasAltText: Boolean,
    showAltCard: Boolean,
    isTonal: Boolean,
    topCutoutInset: Dp,
    horizontalCutoutInset: Dp,
    onToggleRotate: () -> Unit,
    onToggleAlt: () -> Unit,
    onDismiss: () -> Unit,
    headerModifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val headerBg = if (isTonal) colors.surfaceSubtle else colors.background
    val controlShape = if (isTonal) RoundedCornerShape(6.dp) else RoundedCornerShape(0.dp)
    Box(
        modifier = headerModifier
            .fillMaxWidth()
            .background(headerBg)
            .padding(
                top = topCutoutInset,
                start = horizontalCutoutInset,
                end = horizontalCutoutInset,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = title,
                style = EInkTypography.body.copy(
                    color = colors.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 6.dp),
            )

            val rotateBg = when {
                rotated90 && isTonal -> colors.accent
                rotated90 -> colors.ink
                else -> colors.background
            }
            val rotateFg = when {
                rotated90 && isTonal -> colors.onAccent
                rotated90 -> colors.background
                else -> colors.ink
            }
            val rotateBorder = if (rotated90 && isTonal) colors.accent else colors.border
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(controlShape)
                    .background(rotateBg)
                    .border(1.dp, rotateBorder, controlShape)
                    .eInkClickable(
                        contentDescription = if (rotated90) "Reset rotation" else "Rotate 90 degrees",
                        onClick = onToggleRotate,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                RotateRightGlyph(
                    color = rotateFg,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(modifier = Modifier.width(6.dp))

            if (hasAltText) {
                val altBg = when {
                    showAltCard && isTonal -> colors.accent
                    showAltCard -> colors.ink
                    else -> colors.background
                }
                val altFg = when {
                    showAltCard && isTonal -> colors.onAccent
                    showAltCard -> colors.background
                    else -> colors.ink
                }
                val altBorder = if (showAltCard && isTonal) colors.accent else colors.border
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 40.dp, minHeight = 36.dp)
                        .clip(controlShape)
                        .background(altBg)
                        .border(1.dp, altBorder, controlShape)
                        .eInkClickable(
                            contentDescription = if (showAltCard) "Hide alt text" else "Show alt text",
                            onClick = onToggleAlt,
                        )
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "Alt",
                        style = EInkTypography.caption.copy(
                            color = altFg,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 1,
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
            }

            EInkIconButton(
                contentDescription = "Close image viewer",
                onClick = onDismiss,
                buttonSize = 36.dp,
                borderWidth = 1.dp,
                shape = controlShape,
            ) {
                CloseCrossGlyph(
                    color = colors.ink,
                    strokeWidth = null,
                    insetFraction = 0.20f,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
    EInkDivider(thickness = 1.dp)
}

@Composable
private fun ImageViewerAltCard(
    imageAlt: ImageAltText,
    isTonal: Boolean,
    horizontalCutoutInset: Dp,
    bottomCutoutInset: Dp,
    formatting: ReaderFormatting,
    readingFontSelection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val readingFontScale = EInkTheme.systemFontScale
    val readingDensity = remember(density, readingFontScale) {
        if (readingFontScale == density.fontScale) {
            density
        } else {
            Density(density = density.density, fontScale = readingFontScale)
        }
    }
    val resolvedReadingFont = remember(readingFontSelection.fontId, userFonts) {
        EInkFontCatalog.resolveOrFallback(
            fontId = readingFontSelection.fontId,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
    }
    val bodyFontFamily = rememberResolvedComposeFontFamily(
        family = resolvedReadingFont,
        preferredWeight = readingFontSelection.weight,
        customFontGeneration = formatting.customFontGeneration,
    )
    val altFontSizeSp = (formatting.fontSizeSp * 0.90f).coerceIn(13f, 20f).sp
    val altLineHeightSp = (altFontSizeSp.value * formatting.lineHeightMultiplier.coerceIn(1.15f, 1.5f)).sp
    val baseBodyTypography = EInkTypography.body
    val bodyTextStyle = remember(baseBodyTypography, bodyFontFamily, altFontSizeSp, altLineHeightSp, colors.ink) {
        baseBodyTypography.copy(
            fontFamily = bodyFontFamily,
            fontSize = altFontSizeSp,
            lineHeight = altLineHeightSp,
            color = colors.ink,
        )
    }
    val scrollState = rememberScrollState()
    EInkDivider(thickness = 1.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 172.dp + bottomCutoutInset)
            .background(if (isTonal) colors.surfaceElevated else colors.background)
            .verticalScroll(scrollState)
            .padding(
                start = 12.dp + horizontalCutoutInset,
                end = 12.dp + horizontalCutoutInset,
                top = 8.dp,
                bottom = 8.dp + bottomCutoutInset,
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CompositionLocalProvider(LocalDensity provides readingDensity) {
            BasicText(
                text = imageAlt.primary,
                style = bodyTextStyle,
                modifier = Modifier.fillMaxWidth(),
            )
            imageAlt.secondary?.let { secondary ->
                EInkDivider(thickness = 1.dp)
                BasicText(
                    text = secondary,
                    style = bodyTextStyle.copy(color = colors.inkSecondary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun EInkImageViewerBody(
    image: DocBlock.ImageBlock,
    effectiveLocalPath: String?,
    title: String,
    intrinsicDims: Pair<Int, Int>?,
    altDisplay: ImageAltText?,
    showAltCard: Boolean,
    rotated90: Boolean,
    colPage: Int,
    rowPage: Int,
    topCutoutInset: Dp,
    horizontalCutoutInset: Dp,
    bottomCutoutInset: Dp,
    computeLayoutAsync: Boolean,
    gutterResolver: ImageGutterResolver?,
    formatting: ReaderFormatting,
    readingFontSelection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
    peekViewerImageBitmap: (String) -> Bitmap?,
    loadViewerImageBitmap: suspend (String) -> Bitmap?,
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    onToggleRotate: () -> Unit,
    onToggleAlt: () -> Unit,
    onColPageChange: (Int) -> Unit,
    onRowPageChange: (Int) -> Unit,
    onReportPageBounds: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val density = LocalDensity.current
    val colors = EInkTheme.colors
    var zoomMode by remember(image.src, image.localPath, rotated90) {
        mutableStateOf(
            intrinsicDims?.let { (w, h) ->
                resolveDefaultZoomMode(w, h, rotated90 = rotated90)
            } ?: ImageViewerZoomMode.FIT,
        )
    }
    var hasInitialZoomDims by remember(image.src, image.localPath, rotated90) {
        mutableStateOf(intrinsicDims != null)
    }
    var userSelectedZoomMode by remember(image.src, image.localPath, rotated90) {
        mutableStateOf(false)
    }
    LaunchedEffect(image.src, image.localPath, rotated90, intrinsicDims) {
        if (!hasInitialZoomDims && !userSelectedZoomMode && intrinsicDims != null) {
            hasInitialZoomDims = true
            zoomMode = resolveDefaultZoomMode(intrinsicDims.first, intrinsicDims.second, rotated90 = rotated90)
        }
    }

    val effectiveGutterResolver = remember(gutterResolver) {
        gutterResolver ?: AndroidImageGutterResolver()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(bottom = bottomCutoutInset),
    ) {
        ImageViewerHeaderBar(
            title = title,
            rotated90 = rotated90,
            hasAltText = altDisplay != null,
            showAltCard = showAltCard,
            isTonal = false,
            topCutoutInset = topCutoutInset,
            horizontalCutoutInset = horizontalCutoutInset,
            onToggleRotate = onToggleRotate,
            onToggleAlt = onToggleAlt,
            onDismiss = onDismiss,
            headerModifier = Modifier.eInkDirectionalSwipe(onSwipeDown = onDismiss),
        )

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            val hPadPx = with(density) { (4.dp + horizontalCutoutInset).roundToPx() }
            val vPadPx = with(density) { 4.dp.roundToPx() }
            val pagerReservePx = with(density) { 44.dp.roundToPx() }
            val viewportWidthPx = (constraints.maxWidth - hPadPx * 2).coerceAtLeast(120)
            val viewportHeightPx = (constraints.maxHeight - vPadPx * 2 - pagerReservePx).coerceAtLeast(120)

            val srcW = intrinsicDims?.first ?: viewportWidthPx
            val srcH = intrinsicDims?.second ?: viewportHeightPx
            val expectedSrcW = intrinsicDims?.first ?: 0
            val expectedSrcH = intrinsicDims?.second ?: 0

            var asyncGrid by remember(image.src, image.localPath) { mutableStateOf<ImageViewerTileGrid?>(null) }
            if (computeLayoutAsync) {
                LaunchedEffect(
                    srcW,
                    srcH,
                    viewportWidthPx,
                    viewportHeightPx,
                    zoomMode,
                    rotated90,
                    effectiveLocalPath,
                ) {
                    asyncGrid = withContext(Dispatchers.IO) {
                        val path = effectiveLocalPath
                        val lookup: ((Int, Int, Int) -> Int?)? =
                            if (!path.isNullOrBlank() && !rotated90 && zoomMode == ImageViewerZoomMode.FIT_WIDTH) {
                                { minY, maxY, prefY ->
                                    effectiveGutterResolver.findHorizontalGutterY(
                                        localPath = path,
                                        intrinsicWidthPx = srcW,
                                        intrinsicHeightPx = srcH,
                                        minSrcY = minY,
                                        maxSrcY = maxY,
                                        preferredSrcY = prefY,
                                    )
                                }
                            } else {
                                null
                            }
                        buildImageViewerTileGrid(
                            intrinsicWidth = srcW,
                            intrinsicHeight = srcH,
                            viewportWidthPx = viewportWidthPx,
                            viewportHeightPx = viewportHeightPx,
                            zoomMode = zoomMode,
                            rotated90 = rotated90,
                            gutterLookup = lookup,
                        )
                    }
                }
            }
            val grid: ImageViewerTileGrid? = if (computeLayoutAsync) {
                asyncGrid
            } else {
                remember(
                    srcW,
                    srcH,
                    viewportWidthPx,
                    viewportHeightPx,
                    zoomMode,
                    rotated90,
                ) {
                    buildImageViewerTileGrid(
                        intrinsicWidth = srcW,
                        intrinsicHeight = srcH,
                        viewportWidthPx = viewportWidthPx,
                        viewportHeightPx = viewportHeightPx,
                        zoomMode = zoomMode,
                        rotated90 = rotated90,
                        gutterLookup = null,
                    )
                }
            }

            if (grid == null) {
                Box(modifier = Modifier.fillMaxSize())
                return@BoxWithConstraints
            }

            val safeRow = rowPage.coerceIn(0, (grid.rowCount - 1).coerceAtLeast(0))
            val safeCol = colPage.coerceIn(0, (grid.colCount - 1).coerceAtLeast(0))
            val activeTile = grid.tiles[safeRow][safeCol]
            val drawRotated90 = grid.rotated90

            LaunchedEffect(grid.colCount, grid.rowCount) {
                onReportPageBounds(grid.colCount, grid.rowCount)
            }

            val localPath = effectiveLocalPath
            val isFullImageTile = activeTile.srcLeft == 0 &&
                activeTile.srcTop == 0 &&
                activeTile.srcWidth == srcW &&
                activeTile.srcHeight == srcH
            val maxOutW = minOf(
                activeTile.srcWidth,
                if (drawRotated90) viewportHeightPx else viewportWidthPx,
            ).coerceIn(64, 2048)
            val maxOutH = minOf(
                activeTile.srcHeight,
                if (drawRotated90) viewportWidthPx else viewportHeightPx,
            ).coerceIn(64, 2048)

            val warmTileBitmap = remember(
                localPath,
                activeTile,
                isFullImageTile,
                maxOutW,
                maxOutH,
                expectedSrcW,
                expectedSrcH,
            ) {
                if (localPath.isNullOrBlank()) {
                    null
                } else {
                    val bmp = if (isFullImageTile && srcW <= 2048 && srcH <= 2048) {
                        peekViewerImageBitmap(localPath)
                            ?: peekInlineImageRegionBitmap(
                                localPath,
                                activeTile.srcLeft,
                                activeTile.srcTop,
                                activeTile.srcWidth,
                                activeTile.srcHeight,
                                maxOutW,
                                maxOutH,
                                expectedSrcW,
                                expectedSrcH,
                            )
                    } else {
                        peekInlineImageRegionBitmap(
                            localPath,
                            activeTile.srcLeft,
                            activeTile.srcTop,
                            activeTile.srcWidth,
                            activeTile.srcHeight,
                            maxOutW,
                            maxOutH,
                            expectedSrcW,
                            expectedSrcH,
                        ) ?: if (isFullImageTile) peekViewerImageBitmap(localPath) else null
                    }
                    bmp?.let { DecodedBitmapState.Loaded(it.asImageBitmap()) } ?: DecodedBitmapState.Loading
                }
            }

            val tileBitmapState = remember(
                image.src,
                image.localPath,
                rotated90,
                zoomMode,
                safeRow,
                safeCol,
            ) {
                mutableStateOf(warmTileBitmap)
            }
            LaunchedEffect(
                localPath,
                activeTile,
                isFullImageTile,
                maxOutW,
                maxOutH,
                expectedSrcW,
                expectedSrcH,
            ) {
                if (localPath.isNullOrBlank()) {
                    tileBitmapState.value = null
                } else if (warmTileBitmap is DecodedBitmapState.Loaded) {
                    tileBitmapState.value = warmTileBitmap
                } else {
                    if (tileBitmapState.value !is DecodedBitmapState.Loaded) {
                        tileBitmapState.value = DecodedBitmapState.Loading
                    }
                    val loaded = withContext(Dispatchers.IO) {
                        val bmp = if (isFullImageTile && srcW <= 2048 && srcH <= 2048) {
                            loadViewerImageBitmap(localPath)
                                ?: loadInlineImageRegionBitmap(
                                    localPath,
                                    activeTile.srcLeft,
                                    activeTile.srcTop,
                                    activeTile.srcWidth,
                                    activeTile.srcHeight,
                                    maxOutW,
                                    maxOutH,
                                    expectedSrcW,
                                    expectedSrcH,
                                )
                        } else {
                            loadInlineImageRegionBitmap(
                                localPath,
                                activeTile.srcLeft,
                                activeTile.srcTop,
                                activeTile.srcWidth,
                                activeTile.srcHeight,
                                maxOutW,
                                maxOutH,
                                expectedSrcW,
                                expectedSrcH,
                            ) ?: if (isFullImageTile) loadViewerImageBitmap(localPath) else null
                        }
                        bmp?.let { DecodedBitmapState.Loaded(it.asImageBitmap()) }
                    }
                    if (loaded != null) {
                        tileBitmapState.value = loaded
                    } else if (tileBitmapState.value !is DecodedBitmapState.Loaded) {
                        tileBitmapState.value = DecodedBitmapState.Failed
                    }
                }
            }
            val tileBitmap = tileBitmapState.value

            val tileDescription = remember(safeRow, safeCol, grid.rowCount, grid.colCount, zoomMode, rotated90) {
                "Image view ${zoomMode.label}, tile ${safeRow + 1} of ${grid.rowCount}" +
                    if (grid.colCount > 1) ", column ${safeCol + 1} of ${grid.colCount}" else ""
            }

            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(
                            start = 4.dp + horizontalCutoutInset,
                            end = 4.dp + horizontalCutoutInset,
                            top = 4.dp,
                            bottom = 4.dp,
                        )
                        .clipToBounds()
                        .eInkDirectionalSwipe(
                            onSwipeLeft = {
                                if (grid.colCount > 1) {
                                    if (safeCol + 1 < grid.colCount) onColPageChange(safeCol + 1)
                                } else if (safeRow + 1 < grid.rowCount) {
                                    onRowPageChange(safeRow + 1)
                                }
                            },
                            onSwipeRight = {
                                if (grid.colCount > 1) {
                                    if (safeCol > 0) onColPageChange(safeCol - 1)
                                } else if (safeRow > 0) {
                                    onRowPageChange(safeRow - 1)
                                }
                            },
                            onSwipeUp = {
                                if (safeRow + 1 < grid.rowCount) onRowPageChange(safeRow + 1)
                            },
                            onSwipeDown = {
                                if (safeRow > 0) {
                                    onRowPageChange(safeRow - 1)
                                } else {
                                    onDismiss()
                                }
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    val activeBmp = (tileBitmap as? DecodedBitmapState.Loaded)?.bitmap
                    if (activeBmp != null) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .semantics { contentDescription = tileDescription },
                        ) {
                            val tileEffW = if (drawRotated90) activeTile.srcHeight else activeTile.srcWidth
                            val tileEffH = if (drawRotated90) activeTile.srcWidth else activeTile.srcHeight
                            val scale = minOf(
                                size.width / tileEffW.toFloat().coerceAtLeast(1f),
                                size.height / tileEffH.toFloat().coerceAtLeast(1f),
                            )
                            val dstEffW = (tileEffW * scale).coerceAtLeast(1f)
                            val dstEffH = (tileEffH * scale).coerceAtLeast(1f)
                            val cx = size.width * 0.5f
                            val cy = size.height * 0.5f

                            if (drawRotated90) {
                                rotate(degrees = 90f, pivot = Offset(cx, cy)) {
                                    drawImage(
                                        image = activeBmp,
                                        dstOffset = IntOffset(
                                            (cx - dstEffH * 0.5f).roundToInt(),
                                            (cy - dstEffW * 0.5f).roundToInt(),
                                        ),
                                        dstSize = IntSize(
                                            dstEffH.roundToInt().coerceAtLeast(1),
                                            dstEffW.roundToInt().coerceAtLeast(1),
                                        ),
                                    )
                                }
                            } else {
                                drawImage(
                                    image = activeBmp,
                                    dstOffset = IntOffset(
                                        (cx - dstEffW * 0.5f).roundToInt(),
                                        (cy - dstEffH * 0.5f).roundToInt(),
                                    ),
                                    dstSize = IntSize(
                                        dstEffW.roundToInt().coerceAtLeast(1),
                                        dstEffH.roundToInt().coerceAtLeast(1),
                                    ),
                                )
                            }

                            if (activeTile.hasOverlapFromPrevious) {
                                val tileLeft = cx - dstEffW * 0.5f
                                val tileRight = cx + dstEffW * 0.5f
                                val tileTop = cy - dstEffH * 0.5f
                                val overlapFrac = if (activeTile.overlapFractionFromPrevious > 0f) {
                                    activeTile.overlapFractionFromPrevious
                                } else {
                                    IMAGE_VIEWER_OVERLAP_FRACTION
                                }
                                val overlapY = tileTop + dstEffH * overlapFrac
                                val tickLen = minOf(6.dp.toPx(), dstEffW * 0.25f)
                                val strokePx = 1.dp.toPx()
                                drawLine(
                                    color = colors.border,
                                    start = Offset(tileLeft, overlapY),
                                    end = Offset(tileLeft + tickLen, overlapY),
                                    strokeWidth = strokePx,
                                )
                                drawLine(
                                    color = colors.border,
                                    start = Offset(tileRight - tickLen, overlapY),
                                    end = Offset(tileRight, overlapY),
                                    strokeWidth = strokePx,
                                )
                            }
                        }
                    } else {
                        val placeholderText = resolveImagePlaceholderText(
                            localPath = localPath,
                            decodeState = tileBitmap,
                            unavailableReason = image.unavailableReason,
                            isAnimated = image.isAnimated,
                            alt = image.alt,
                            title = image.title,
                            loadContext = imageLoadContext,
                            allowMultiline = true,
                        )
                        if (placeholderText != null) {
                            BasicText(
                                text = placeholderText,
                                style = EInkTypography.body.copy(
                                    color = colors.inkSecondary,
                                    textAlign = TextAlign.Center,
                                ),
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(16.dp),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(colors.surfaceSubtle),
                            )
                        }
                    }
                }

                if (showAltCard && altDisplay != null) {
                    ImageViewerAltCard(
                        imageAlt = altDisplay,
                        isTonal = false,
                        horizontalCutoutInset = horizontalCutoutInset,
                        bottomCutoutInset = 0.dp,
                        formatting = formatting,
                        readingFontSelection = readingFontSelection,
                        userFonts = userFonts,
                    )
                }

                EInkDivider(thickness = 1.dp)

                val cycleZoomMode = {
                    val modes = grid.availableModes
                    val curIdx = modes.indexOf(zoomMode)
                    val nextMode = if (curIdx >= 0) modes[(curIdx + 1) % modes.size] else modes.first()
                    userSelectedZoomMode = true
                    zoomMode = nextMode
                    onColPageChange(0)
                    onRowPageChange(0)
                }

                if (grid.colCount > 1 && grid.rowCount > 1) {
                    ImageViewerPagerAndZoomRow(
                        label = "Col ${safeCol + 1}/${grid.colCount}",
                        prevContentDescription = "Previous image column",
                        nextContentDescription = "Next image column",
                        canGoPrev = safeCol > 0,
                        canGoNext = safeCol + 1 < grid.colCount,
                        onPrev = { onColPageChange((safeCol - 1).coerceAtLeast(0)) },
                        onNext = { onColPageChange((safeCol + 1).coerceAtMost(grid.colCount - 1)) },
                        zoomLabel = zoomMode.label,
                        onCycleZoom = cycleZoomMode,
                        horizontalCutoutInset = horizontalCutoutInset,
                    )
                    EInkDivider(thickness = 1.dp)
                    ImageViewerPagerAndZoomRow(
                        label = "Row ${safeRow + 1}/${grid.rowCount}",
                        prevContentDescription = "Previous image row",
                        nextContentDescription = "Next image row",
                        canGoPrev = safeRow > 0,
                        canGoNext = safeRow + 1 < grid.rowCount,
                        onPrev = { onRowPageChange((safeRow - 1).coerceAtLeast(0)) },
                        onNext = { onRowPageChange((safeRow + 1).coerceAtMost(grid.rowCount - 1)) },
                        zoomLabel = null,
                        onCycleZoom = null,
                        horizontalCutoutInset = horizontalCutoutInset,
                    )
                } else {
                    val isMultiPage = grid.rowCount > 1 || grid.colCount > 1
                    val isColOnly = grid.colCount > 1 && grid.rowCount == 1
                    val activePage = if (isColOnly) safeCol else safeRow
                    val totalPages = if (isColOnly) grid.colCount else grid.rowCount
                    ImageViewerPagerAndZoomRow(
                        label = "${activePage + 1}/$totalPages",
                        prevContentDescription = "Previous image page",
                        nextContentDescription = "Next image page",
                        canGoPrev = isMultiPage && activePage > 0,
                        canGoNext = isMultiPage && activePage + 1 < totalPages,
                        onPrev = {
                            if (isColOnly) {
                                onColPageChange((safeCol - 1).coerceAtLeast(0))
                            } else {
                                onRowPageChange((safeRow - 1).coerceAtLeast(0))
                            }
                        },
                        onNext = {
                            if (isColOnly) {
                                onColPageChange((safeCol + 1).coerceAtMost(grid.colCount - 1))
                            } else {
                                onRowPageChange((safeRow + 1).coerceAtMost(grid.rowCount - 1))
                            }
                        },
                        zoomLabel = zoomMode.label,
                        onCycleZoom = cycleZoomMode,
                        horizontalCutoutInset = horizontalCutoutInset,
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageViewerPagerAndZoomRow(
    label: String,
    prevContentDescription: String,
    nextContentDescription: String,
    canGoPrev: Boolean,
    canGoNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    zoomLabel: String?,
    onCycleZoom: (() -> Unit)?,
    horizontalCutoutInset: Dp,
) {
    val colors = EInkTheme.colors
    val isTonal = EInkTheme.style.isTonal
    val buttonShape = if (isTonal) RoundedCornerShape(6.dp) else RectangleShape
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .padding(horizontal = 8.dp + horizontalCutoutInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EInkIconButton(
                contentDescription = prevContentDescription,
                onClick = onPrev,
                enabled = canGoPrev,
                buttonSize = 32.dp,
                borderWidth = 1.dp,
                shape = buttonShape,
            ) {
                ChevronGlyph(
                    color = if (canGoPrev) colors.ink else colors.inkDisabled,
                    directionLeft = true,
                    modifier = Modifier.size(12.dp),
                )
            }
            BasicText(
                text = label,
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
                modifier = Modifier.defaultMinSize(minWidth = 44.dp),
            )
            EInkIconButton(
                contentDescription = nextContentDescription,
                onClick = onNext,
                enabled = canGoNext,
                buttonSize = 32.dp,
                borderWidth = 1.dp,
                shape = buttonShape,
            ) {
                ChevronGlyph(
                    color = if (canGoNext) colors.ink else colors.inkDisabled,
                    directionLeft = false,
                    modifier = Modifier.size(12.dp),
                )
            }
        }

        if (zoomLabel != null && onCycleZoom != null) {
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 54.dp, minHeight = 32.dp)
                    .background(colors.background)
                    .border(1.dp, colors.border)
                    .eInkClickable(
                        contentDescription = "Zoom mode: $zoomLabel",
                        onClick = onCycleZoom,
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = zoomLabel,
                    style = EInkTypography.caption.copy(
                        color = colors.ink,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun NonEInkImageViewerBody(
    image: DocBlock.ImageBlock,
    effectiveLocalPath: String?,
    title: String,
    intrinsicDims: Pair<Int, Int>?,
    altDisplay: ImageAltText?,
    showAltCard: Boolean,
    rotated90: Boolean,
    topCutoutInset: Dp,
    horizontalCutoutInset: Dp,
    bottomCutoutInset: Dp,
    formatting: ReaderFormatting,
    readingFontSelection: EInkFontSelection,
    userFonts: List<EInkFontFamily>,
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
    peekViewerImageBitmap: (String) -> Bitmap?,
    loadViewerImageBitmap: suspend (String) -> Bitmap?,
    peekInlineImageRegionBitmap: (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    loadInlineImageRegionBitmap: suspend (String, Int, Int, Int, Int, Int, Int, Int, Int) -> Bitmap?,
    onToggleRotate: () -> Unit,
    onToggleAlt: () -> Unit,
    onReportPageBounds: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val animationsEnabled = LocalEInkAnimationsEnabled.current
    val scope = rememberCoroutineScope()
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestAnimationsEnabled by rememberUpdatedState(animationsEnabled)

    LaunchedEffect(image) {
        onReportPageBounds(1, 1)
    }

    var scale by remember(image.src, image.localPath, rotated90) { mutableFloatStateOf(1f) }
    var panOffset by remember(image.src, image.localPath, rotated90) { mutableStateOf(Offset.Zero) }
    val latestScale by rememberUpdatedState(scale)

    val dragOffsetY = remember(image.src, image.localPath) { Animatable(0f) }
    var isDismissing by remember(image.src, image.localPath) { mutableStateOf(false) }
    var containerHeightPx by remember { mutableIntStateOf(0) }
    var isNestedDragging by remember(image.src, image.localPath) { mutableStateOf(false) }
    var isPinchingActive by remember(image.src, image.localPath) { mutableStateOf(false) }
    val latestIsDismissing by rememberUpdatedState(isDismissing)

    val flingVelocityPx = with(density) { 420.dp.toPx() }
    val minFlingDragPx = with(density) { 24.dp.toPx() }
    val maxDismissThresholdPx = with(density) { 120.dp.toPx() }

    fun finishDismissDrag(velocityY: Float) {
        if (latestIsDismissing) return
        val effectiveHeight = containerHeightPx.toFloat().coerceAtLeast(with(density) { 240.dp.toPx() })
        val dismissThreshold = minOf(maxDismissThresholdPx, effectiveHeight * 0.20f)
        val currentOffset = dragOffsetY.value
        val committed = (currentOffset >= dismissThreshold && velocityY >= -flingVelocityPx * 0.5f) ||
            (velocityY >= flingVelocityPx && currentOffset > minFlingDragPx)
        if (committed) {
            isDismissing = true
            if (latestAnimationsEnabled) {
                scope.launch {
                    dragOffsetY.animateTo(
                        targetValue = effectiveHeight,
                        animationSpec = tween(durationMillis = 180, easing = FastOutLinearInEasing),
                    )
                    latestOnDismiss()
                }
            } else {
                latestOnDismiss()
            }
        } else {
            scope.launch {
                if (latestAnimationsEnabled) {
                    dragOffsetY.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                    )
                } else {
                    dragOffsetY.snapTo(0f)
                }
            }
        }
    }

    val nestedScrollConnection = remember(image.src, image.localPath) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || latestIsDismissing) return Offset.Zero
                if (isNestedDragging && dragOffsetY.value > 0f && available.y < 0f) {
                    val currentDrag = dragOffsetY.value
                    val nextDrag = (currentDrag + available.y).coerceAtLeast(0f)
                    val consumedY = nextDrag - currentDrag
                    if (nextDrag == 0f) {
                        isNestedDragging = false
                    }
                    scope.launch {
                        if (!latestIsDismissing) dragOffsetY.snapTo(nextDrag)
                    }
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.UserInput || latestIsDismissing || isPinchingActive) {
                    return Offset.Zero
                }
                if (latestScale <= 1.01f && available.y > 0f && consumed.y == 0f) {
                    isNestedDragging = true
                    val nextDrag = (dragOffsetY.value + available.y).coerceAtLeast(0f)
                    scope.launch {
                        if (!latestIsDismissing) dragOffsetY.snapTo(nextDrag)
                    }
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (isNestedDragging) {
                    isNestedDragging = false
                    finishDismissDrag(available.y)
                    return Velocity(0f, available.y)
                }
                return Velocity.Zero
            }
        }
    }

    val headerDragModifier = Modifier.pointerInput(image.src, image.localPath) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (latestIsDismissing) return@awaitEachGesture
            val pointerId = down.id
            var totalDx = 0f
            var totalDy = 0f
            var locked = false
            var cancelled = false
            var completedNormally = false
            var lastY = down.position.y
            var lastTimeMs = down.uptimeMillis
            var velocityY = 0f

            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == pointerId }
                    if (change == null) {
                        cancelled = true
                        break
                    }
                    if (!change.pressed) break

                    if (!locked) {
                        if (change.isConsumed || event.changes.fastAny { it.isConsumed }) {
                            cancelled = true
                            break
                        }
                        val delta = change.positionChange()
                        totalDx += delta.x
                        totalDy += delta.y
                        val absX = abs(totalDx)
                        val absY = abs(totalDy)
                        if (absX > touchSlop || absY > touchSlop) {
                            if (absX >= absY || totalDy <= 0f) {
                                cancelled = true
                                break
                            }
                            locked = true
                            change.consume()
                            lastY = change.position.y
                            lastTimeMs = change.uptimeMillis
                            val targetDrag = totalDy.coerceAtLeast(0f)
                            scope.launch {
                                if (!latestIsDismissing) dragOffsetY.snapTo(targetDrag)
                            }
                        }
                    } else {
                        val deltaY = change.positionChange().y
                        change.consume()
                        totalDy = (totalDy + deltaY).coerceAtLeast(0f)
                        if (change.position.y != lastY) {
                            val dtMs = (change.uptimeMillis - lastTimeMs).coerceAtLeast(1L)
                            velocityY = (change.position.y - lastY) / (dtMs / 1000f)
                            lastY = change.position.y
                            lastTimeMs = change.uptimeMillis
                        }
                        val targetDrag = totalDy
                        scope.launch {
                            if (!latestIsDismissing) dragOffsetY.snapTo(targetDrag)
                        }
                    }
                }
                completedNormally = true
                if (locked) {
                    if (cancelled) {
                        finishDismissDrag(0f)
                    } else {
                        finishDismissDrag(velocityY)
                    }
                }
            } finally {
                if (!completedNormally && locked && !latestIsDismissing) {
                    scope.launch {
                        if (latestAnimationsEnabled) {
                            dragOffsetY.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                            )
                        } else {
                            dragOffsetY.snapTo(0f)
                        }
                    }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerHeightPx = it.height },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val effectiveH = if (containerHeightPx > 0) {
                        containerHeightPx.toFloat()
                    } else {
                        size.height.coerceAtLeast(1f)
                    }
                    val dragFrac = (dragOffsetY.value / effectiveH).coerceIn(0f, 1f)
                    alpha = (1f - dragFrac).coerceIn(if (isDismissing) 0f else 0.15f, 1f)
                }
                .background(colors.background),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val offset = dragOffsetY.value
                    translationY = offset
                    if (offset > 0f && containerHeightPx > 0) {
                        val dragFrac = (offset / containerHeightPx.toFloat()).coerceIn(0f, 1f)
                        val subtleScale = 1f - 0.04f * dragFrac
                        scaleX = subtleScale
                        scaleY = subtleScale
                    }
                },
        ) {
            ImageViewerHeaderBar(
                title = title,
                rotated90 = rotated90,
                hasAltText = altDisplay != null,
                showAltCard = showAltCard,
                isTonal = true,
                topCutoutInset = topCutoutInset,
                horizontalCutoutInset = horizontalCutoutInset,
                onToggleRotate = onToggleRotate,
                onToggleAlt = onToggleAlt,
                onDismiss = onDismiss,
                headerModifier = headerDragModifier,
            )

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = horizontalCutoutInset)
                    .clipToBounds()
                    .testTag("image_viewer_viewport"),
            ) {
                val vpW = constraints.maxWidth.coerceAtLeast(1)
                val vpH = constraints.maxHeight.coerceAtLeast(1)
                val srcW = intrinsicDims?.first ?: vpW
                val srcH = intrinsicDims?.second ?: vpH
                val expectedSrcW = intrinsicDims?.first ?: 0
                val expectedSrcH = intrinsicDims?.second ?: 0
                val effW = if (rotated90) srcH else srcW
                val effH = if (rotated90) srcW else srcH
                val isTallStripScroll = (effH.toFloat() / effW.toFloat() >= 2.0f)
                val lazyListState = rememberLazyListState()
                val localPath = effectiveLocalPath
                val usesTallStripLazyColumn = isTallStripScroll && !localPath.isNullOrBlank()

                val curVpW by rememberUpdatedState(vpW)
                val curVpH by rememberUpdatedState(vpH)
                val curEffW by rememberUpdatedState(effW)
                val curEffH by rememberUpdatedState(effH)
                val curIsTallStripScroll by rememberUpdatedState(isTallStripScroll)
                val curUsesTallStripLazyColumn by rememberUpdatedState(usesTallStripLazyColumn)
                val curLazyListState by rememberUpdatedState(lazyListState)

                fun maxPanBounds(curScale: Float): Pair<Float, Float> {
                    if (curScale <= 1.01f) return 0f to 0f
                    val vw = curVpW.toFloat()
                    val vh = curVpH.toFloat()
                    val ew = curEffW.toFloat()
                    val eh = curEffH.toFloat()
                    val fitScale = minOf(vw / ew, vh / eh)
                    val drawnW = if (curIsTallStripScroll) vw else ew * fitScale
                    val drawnH = if (curIsTallStripScroll) vh else eh * fitScale
                    val maxPanX = ((drawnW * curScale - vw) * 0.5f).coerceAtLeast(0f)
                    val maxPanY = ((drawnH * curScale - vh) * 0.5f).coerceAtLeast(0f)
                    return maxPanX to maxPanY
                }

                val gestureModifier = Modifier
                    .fillMaxSize()
                    .pointerInput(image.src, image.localPath, rotated90) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.01f) {
                                    scale = 1f
                                    panOffset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            },
                        )
                    }
                    .pointerInput(image.src, image.localPath, rotated90) {
                        val touchSlop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            val down = awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial,
                            )
                            var cumulativePan = Offset.Zero
                            var pastTouchSlop = false
                            var wasPinching = false
                            var isViewportDragging = false
                            var dragDismissCancelled = false
                            var dragTotalDx = 0f
                            var dragTotalDy = 0f
                            var lastDragY = down.position.y
                            var lastDragTimeMs = down.uptimeMillis
                            var dragVelocityY = 0f
                            var completedNormally = false

                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val pressedCount = event.changes.count { it.pressed }
                                    if (pressedCount == 0) break

                                    if (pressedCount >= 2) {
                                        wasPinching = true
                                        isPinchingActive = true
                                        if (isViewportDragging || isNestedDragging || dragOffsetY.value > 0f) {
                                            isViewportDragging = false
                                            isNestedDragging = false
                                            scope.launch {
                                                if (!latestIsDismissing) dragOffsetY.snapTo(0f)
                                            }
                                        }
                                        val zoom = event.calculateZoom()
                                        val pan = event.calculatePan()
                                        val oldScale = scale
                                        val nextScale = (oldScale * zoom).coerceIn(1f, 4f)
                                        val scaleRatio = if (oldScale > 0f) nextScale / oldScale else 1f
                                        scale = nextScale
                                        if (nextScale <= 1.01f) {
                                            panOffset = Offset.Zero
                                        } else {
                                            val centroid = event.calculateCentroid(useCurrent = true)
                                            val centroidOffset = if (centroid.isSpecified) {
                                                centroid - Offset(curVpW * 0.5f, curVpH * 0.5f)
                                            } else {
                                                Offset.Zero
                                            }
                                            val rawPan = (panOffset - centroidOffset) * scaleRatio + centroidOffset + pan
                                            val (maxPanX, maxPanY) = maxPanBounds(nextScale)
                                            val clampedX = rawPan.x.coerceIn(-maxPanX, maxPanX)
                                            val clampedY = rawPan.y.coerceIn(-maxPanY, maxPanY)
                                            panOffset = Offset(clampedX, clampedY)
                                            val overflowY = rawPan.y - clampedY
                                            if (curIsTallStripScroll && overflowY != 0f) {
                                                curLazyListState.dispatchRawDelta(-overflowY / nextScale)
                                            }
                                        }
                                        event.changes.forEach { change ->
                                            if (change.positionChanged() || change.pressed) {
                                                change.consume()
                                            }
                                        }
                                    } else if (wasPinching) {
                                        event.changes.forEach { change ->
                                            if (change.positionChanged()) change.consume()
                                        }
                                    } else if (scale > 1.01f) {
                                        val pan = event.calculatePan()
                                        if (!pastTouchSlop) {
                                            cumulativePan += pan
                                            if (cumulativePan.getDistance() > touchSlop) {
                                                pastTouchSlop = true
                                            }
                                        }
                                        if (pastTouchSlop && pan != Offset.Zero) {
                                            val (maxPanX, maxPanY) = maxPanBounds(scale)
                                            val rawX = panOffset.x + pan.x
                                            val rawY = panOffset.y + pan.y
                                            val clampedX = rawX.coerceIn(-maxPanX, maxPanX)
                                            val clampedY = rawY.coerceIn(-maxPanY, maxPanY)
                                            panOffset = Offset(clampedX, clampedY)
                                            val overflowY = rawY - clampedY
                                            if (curIsTallStripScroll && overflowY != 0f) {
                                                curLazyListState.dispatchRawDelta(-overflowY / scale)
                                            }
                                            event.changes.forEach { change ->
                                                if (change.positionChanged()) change.consume()
                                            }
                                        }
                                    } else if (!curUsesTallStripLazyColumn && !dragDismissCancelled && !latestIsDismissing) {
                                        val change = event.changes.firstOrNull { it.id == down.id }
                                            ?: event.changes.firstOrNull()
                                        if (change != null) {
                                            val delta = change.positionChange()
                                            if (!isViewportDragging) {
                                                if (change.isConsumed) {
                                                    dragDismissCancelled = true
                                                } else {
                                                    dragTotalDx += delta.x
                                                    dragTotalDy += delta.y
                                                    val absX = abs(dragTotalDx)
                                                    val absY = abs(dragTotalDy)
                                                    if (absX > touchSlop || absY > touchSlop) {
                                                        if (absX >= absY || dragTotalDy <= 0f) {
                                                            dragDismissCancelled = true
                                                        } else {
                                                            isViewportDragging = true
                                                            change.consume()
                                                            lastDragY = change.position.y
                                                            lastDragTimeMs = change.uptimeMillis
                                                            val targetDrag = dragTotalDy.coerceAtLeast(0f)
                                                            scope.launch {
                                                                if (!latestIsDismissing) dragOffsetY.snapTo(targetDrag)
                                                            }
                                                        }
                                                    }
                                                }
                                            } else {
                                                change.consume()
                                                dragTotalDy = (dragTotalDy + delta.y).coerceAtLeast(0f)
                                                if (change.position.y != lastDragY) {
                                                    val dtMs = (change.uptimeMillis - lastDragTimeMs).coerceAtLeast(1L)
                                                    dragVelocityY = (change.position.y - lastDragY) / (dtMs / 1000f)
                                                    lastDragY = change.position.y
                                                    lastDragTimeMs = change.uptimeMillis
                                                }
                                                val targetDrag = dragTotalDy
                                                scope.launch {
                                                    if (!latestIsDismissing) dragOffsetY.snapTo(targetDrag)
                                                }
                                            }
                                        }
                                    }
                                }
                                completedNormally = true
                                isPinchingActive = false
                                if (isViewportDragging) {
                                    finishDismissDrag(dragVelocityY)
                                }
                            } finally {
                                isPinchingActive = false
                                if (!completedNormally && isViewportDragging && !latestIsDismissing) {
                                    scope.launch {
                                        if (latestAnimationsEnabled) {
                                            dragOffsetY.animateTo(
                                                targetValue = 0f,
                                                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                                            )
                                        } else {
                                            dragOffsetY.snapTo(0f)
                                        }
                                    }
                                }
                            }
                        }
                    }

                val contentBottomInset = if (showAltCard && altDisplay != null) 0.dp else bottomCutoutInset
                if (usesTallStripLazyColumn && !localPath.isNullOrBlank()) {
                    val strips = remember(srcW, srcH, rotated90) {
                        buildContinuousScrollImageStrips(
                            intrinsicWidth = srcW,
                            intrinsicHeight = srcH,
                            rotated90 = rotated90,
                            maxStripSrcPx = 1600,
                        )
                    }
                    val stripLoadResults = remember(image.src, image.localPath, rotated90) {
                        mutableStateMapOf<Int, Boolean>()
                    }
                    val allAttemptedStripsFailed = stripLoadResults.isNotEmpty() &&
                        stripLoadResults.values.none { it }
                    val itemWidthDp = with(density) { vpW.toDp() }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(nestedScrollConnection),
                    ) {
                        Box(
                            modifier = gestureModifier.graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = panOffset.x
                                translationY = panOffset.y
                            },
                        ) {
                            LazyColumn(
                                state = lazyListState,
                                userScrollEnabled = scale <= 1.01f,
                                contentPadding = PaddingValues(bottom = contentBottomInset),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                items(
                                    items = strips,
                                    key = { "strip_${rotated90}_${it.rowIndex}" },
                                ) { strip ->
                                    val stripEffW = if (rotated90) strip.srcHeight else strip.srcWidth
                                    val stripEffH = if (rotated90) strip.srcWidth else strip.srcHeight
                                    val stripHeightDp = itemWidthDp * (stripEffH.toFloat() / stripEffW.toFloat().coerceAtLeast(1f))
                                    val maxOutW: Int
                                    val maxOutH: Int
                                    if (!rotated90) {
                                        maxOutW = minOf(strip.srcWidth, vpW * 2).coerceIn(64, 2048)
                                        maxOutH = if (strip.srcWidth > 0) {
                                            ((strip.srcHeight.toDouble() * maxOutW.toDouble()) / strip.srcWidth.toDouble())
                                                .roundToInt()
                                                .coerceIn(64, 2048)
                                        } else {
                                            strip.srcHeight.coerceIn(64, 2048)
                                        }
                                    } else {
                                        maxOutH = minOf(strip.srcHeight, vpW * 2).coerceIn(64, 2048)
                                        maxOutW = if (strip.srcHeight > 0) {
                                            ((strip.srcWidth.toDouble() * maxOutH.toDouble()) / strip.srcHeight.toDouble())
                                                .roundToInt()
                                                .coerceIn(64, 2048)
                                        } else {
                                            strip.srcWidth.coerceIn(64, 2048)
                                        }
                                    }
                                    val warmStrip = remember(
                                        localPath,
                                        strip,
                                        maxOutW,
                                        maxOutH,
                                        expectedSrcW,
                                        expectedSrcH,
                                    ) {
                                        peekInlineImageRegionBitmap(
                                            localPath,
                                            strip.srcLeft,
                                            strip.srcTop,
                                            strip.srcWidth,
                                            strip.srcHeight,
                                            maxOutW,
                                            maxOutH,
                                            expectedSrcW,
                                            expectedSrcH,
                                        )?.asImageBitmap()
                                    }
                                    val stripBmpState = remember(
                                        image.src,
                                        image.localPath,
                                        rotated90,
                                        strip.rowIndex,
                                    ) {
                                        mutableStateOf(warmStrip)
                                    }
                                    LaunchedEffect(
                                        localPath,
                                        strip,
                                        maxOutW,
                                        maxOutH,
                                        expectedSrcW,
                                        expectedSrcH,
                                    ) {
                                        if (warmStrip != null) {
                                            stripLoadResults[strip.rowIndex] = true
                                            stripBmpState.value = warmStrip
                                        } else {
                                            val loaded = withContext(Dispatchers.IO) {
                                                loadInlineImageRegionBitmap(
                                                    localPath,
                                                    strip.srcLeft,
                                                    strip.srcTop,
                                                    strip.srcWidth,
                                                    strip.srcHeight,
                                                    maxOutW,
                                                    maxOutH,
                                                    expectedSrcW,
                                                    expectedSrcH,
                                                )?.asImageBitmap()
                                            }
                                            if (loaded != null) {
                                                stripLoadResults[strip.rowIndex] = true
                                                stripBmpState.value = loaded
                                            } else if (stripBmpState.value == null) {
                                                stripLoadResults[strip.rowIndex] = false
                                            }
                                        }
                                    }
                                    val stripBmp = stripBmpState.value
                                    Canvas(
                                        modifier = Modifier
                                            .width(itemWidthDp)
                                            .height(stripHeightDp),
                                    ) {
                                        val bmp = stripBmp
                                        if (bmp != null) {
                                            if (rotated90) {
                                                val cx = size.width * 0.5f
                                                val cy = size.height * 0.5f
                                                rotate(degrees = 90f, pivot = Offset(cx, cy)) {
                                                    drawImage(
                                                        image = bmp,
                                                        dstOffset = IntOffset(
                                                            (cx - size.height * 0.5f).roundToInt(),
                                                            (cy - size.width * 0.5f).roundToInt(),
                                                        ),
                                                        dstSize = IntSize(
                                                            size.height.roundToInt().coerceAtLeast(1),
                                                            size.width.roundToInt().coerceAtLeast(1),
                                                        ),
                                                    )
                                                }
                                            } else {
                                                drawImage(
                                                    image = bmp,
                                                    dstOffset = IntOffset.Zero,
                                                    dstSize = IntSize(
                                                        size.width.roundToInt().coerceAtLeast(1),
                                                        size.height.roundToInt().coerceAtLeast(1),
                                                    ),
                                                )
                                            }
                                        } else {
                                            drawRect(color = colors.surfaceSubtle)
                                        }
                                    }
                                }
                            }
                        }
                        if (allAttemptedStripsFailed) {
                            val placeholderText = resolveImagePlaceholderText(
                                localPath = localPath,
                                decodeState = DecodedBitmapState.Failed,
                                unavailableReason = image.unavailableReason,
                                isAnimated = image.isAnimated,
                                alt = image.alt,
                                title = image.title,
                                loadContext = imageLoadContext,
                                allowMultiline = true,
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(colors.background),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (placeholderText != null) {
                                    BasicText(
                                        text = placeholderText,
                                        style = EInkTypography.body.copy(
                                            color = colors.inkSecondary,
                                            textAlign = TextAlign.Center,
                                        ),
                                        maxLines = 6,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(16.dp),
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val warmFull = remember(localPath, srcW, srcH, expectedSrcW, expectedSrcH) {
                        if (localPath.isNullOrBlank()) {
                            null
                        } else {
                            val bmp = peekViewerImageBitmap(localPath)
                                ?: peekInlineImageRegionBitmap(
                                    localPath,
                                    0,
                                    0,
                                    srcW,
                                    srcH,
                                    srcW.coerceIn(64, 2048),
                                    srcH.coerceIn(64, 2048),
                                    expectedSrcW,
                                    expectedSrcH,
                                )
                            bmp?.let { DecodedBitmapState.Loaded(it.asImageBitmap()) } ?: DecodedBitmapState.Loading
                        }
                    }
                    val fullBmpState = remember(
                        image.src,
                        image.localPath,
                    ) {
                        mutableStateOf(warmFull)
                    }
                    LaunchedEffect(
                        localPath,
                        srcW,
                        srcH,
                        expectedSrcW,
                        expectedSrcH,
                    ) {
                        if (localPath.isNullOrBlank()) {
                            fullBmpState.value = null
                        } else if (warmFull is DecodedBitmapState.Loaded) {
                            fullBmpState.value = warmFull
                        } else {
                            if (fullBmpState.value !is DecodedBitmapState.Loaded) {
                                fullBmpState.value = DecodedBitmapState.Loading
                            }
                            val loaded = withContext(Dispatchers.IO) {
                                val bmp = loadViewerImageBitmap(localPath)
                                    ?: loadInlineImageRegionBitmap(
                                        localPath,
                                        0,
                                        0,
                                        srcW,
                                        srcH,
                                        srcW.coerceIn(64, 2048),
                                        srcH.coerceIn(64, 2048),
                                        expectedSrcW,
                                        expectedSrcH,
                                    )
                                bmp?.let { DecodedBitmapState.Loaded(it.asImageBitmap()) }
                            }
                            if (loaded != null) {
                                fullBmpState.value = loaded
                            } else if (fullBmpState.value !is DecodedBitmapState.Loaded) {
                                fullBmpState.value = DecodedBitmapState.Failed
                            }
                        }
                    }
                    val fullBmp = fullBmpState.value
                    val baseBmp = (fullBmp as? DecodedBitmapState.Loaded)?.bitmap
                    var detailTile by remember(image.src, image.localPath, rotated90) {
                        mutableStateOf<ZoomDetailTile?>(null)
                    }
                    LaunchedEffect(scale) {
                        if (scale <= 1.05f) {
                            detailTile = null
                        }
                    }
                    val needsZoomDetail = scale > 1.35f &&
                        !localPath.isNullOrBlank() &&
                        baseBmp != null &&
                        (srcW > baseBmp.width || srcH > baseBmp.height)
                    LaunchedEffect(
                        localPath,
                        srcW,
                        srcH,
                        rotated90,
                        vpW,
                        vpH,
                        scale,
                        panOffset,
                        needsZoomDetail,
                    ) {
                        if (!needsZoomDetail || localPath.isNullOrBlank()) {
                            return@LaunchedEffect
                        }
                        delay(120L)
                        val bmpW = baseBmp.width.coerceAtLeast(1)
                        val bmpH = baseBmp.height.coerceAtLeast(1)
                        val effBmpW = if (rotated90) bmpH else bmpW
                        val effBmpH = if (rotated90) bmpW else bmpH
                        val fitScale = minOf(
                            vpW.toFloat() / effBmpW.toFloat(),
                            vpH.toFloat() / effBmpH.toFloat(),
                        )
                        val dstEffW = (effBmpW * fitScale).coerceAtLeast(1f)
                        val dstEffH = (effBmpH * fitScale).coerceAtLeast(1f)
                        val cx = vpW * 0.5f
                        val cy = vpH * 0.5f
                        val visLocalLeft = cx + (-cx - panOffset.x) / scale
                        val visLocalRight = cx + (vpW - cx - panOffset.x) / scale
                        val visLocalTop = cy + (-cy - panOffset.y) / scale
                        val visLocalBottom = cy + (vpH - cy - panOffset.y) / scale
                        val imgLeft = cx - dstEffW * 0.5f
                        val imgTop = cy - dstEffH * 0.5f
                        val normEffLeft = ((visLocalLeft - imgLeft) / dstEffW).coerceIn(0f, 1f)
                        val normEffRight = ((visLocalRight - imgLeft) / dstEffW).coerceIn(0f, 1f)
                        val normEffTop = ((visLocalTop - imgTop) / dstEffH).coerceIn(0f, 1f)
                        val normEffBottom = ((visLocalBottom - imgTop) / dstEffH).coerceIn(0f, 1f)
                        if (normEffRight <= normEffLeft || normEffBottom <= normEffTop) {
                            return@LaunchedEffect
                        }
                        val rectLeft: Int
                        val rectTop: Int
                        val rectRight: Int
                        val rectBottom: Int
                        if (!rotated90) {
                            rectLeft = floor(normEffLeft * srcW).toInt().coerceIn(0, (srcW - 1).coerceAtLeast(0))
                            rectRight = ceil(normEffRight * srcW).toInt().coerceIn(rectLeft + 1, srcW)
                            rectTop = floor(normEffTop * srcH).toInt().coerceIn(0, (srcH - 1).coerceAtLeast(0))
                            rectBottom = ceil(normEffBottom * srcH).toInt().coerceIn(rectTop + 1, srcH)
                        } else {
                            rectLeft = floor(normEffTop * srcW).toInt().coerceIn(0, (srcW - 1).coerceAtLeast(0))
                            rectRight = ceil(normEffBottom * srcW).toInt().coerceIn(rectLeft + 1, srcW)
                            rectTop = floor((1f - normEffRight) * srcH).toInt().coerceIn(0, (srcH - 1).coerceAtLeast(0))
                            rectBottom = ceil((1f - normEffLeft) * srcH).toInt().coerceIn(rectTop + 1, srcH)
                        }
                        val rectW = (rectRight - rectLeft).coerceAtLeast(1)
                        val rectH = (rectBottom - rectTop).coerceAtLeast(1)
                        val maxOutW = rectW.coerceIn(64, 2048)
                        val maxOutH = rectH.coerceIn(64, 2048)
                        val decoded = withContext(Dispatchers.IO) {
                            loadInlineImageRegionBitmap(
                                localPath,
                                rectLeft,
                                rectTop,
                                rectW,
                                rectH,
                                maxOutW,
                                maxOutH,
                                expectedSrcW,
                                expectedSrcH,
                            )
                        }
                        if (decoded != null) {
                            detailTile = ZoomDetailTile(
                                localPath = localPath,
                                rotated90 = rotated90,
                                srcLeft = rectLeft,
                                srcTop = rectTop,
                                srcWidth = rectW,
                                srcHeight = rectH,
                                bitmap = decoded.asImageBitmap(),
                            )
                        }
                    }

                    Box(
                        modifier = gestureModifier,
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = baseBmp
                        if (bmp != null) {
                            val activeDetail = detailTile?.takeIf {
                                it.localPath == localPath &&
                                    it.rotated90 == rotated90 &&
                                    scale > 1.05f
                            }
                            Canvas(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        scaleX = scale
                                        scaleY = scale
                                        translationX = panOffset.x
                                        translationY = panOffset.y
                                    },
                            ) {
                                val bmpW = bmp.width.coerceAtLeast(1)
                                val bmpH = bmp.height.coerceAtLeast(1)
                                val effBmpW = if (rotated90) bmpH else bmpW
                                val effBmpH = if (rotated90) bmpW else bmpH
                                val fitScale = minOf(
                                    size.width / effBmpW.toFloat(),
                                    size.height / effBmpH.toFloat(),
                                )
                                val dstEffW = (effBmpW * fitScale).coerceAtLeast(1f)
                                val dstEffH = (effBmpH * fitScale).coerceAtLeast(1f)
                                val cx = size.width * 0.5f
                                val cy = size.height * 0.5f
                                val safeSrcW = srcW.toFloat().coerceAtLeast(1f)
                                val safeSrcH = srcH.toFloat().coerceAtLeast(1f)
                                fun drawLayer(imgLeft: Float, imgTop: Float, imgW: Float, imgH: Float) {
                                    drawImage(
                                        image = bmp,
                                        dstOffset = IntOffset(
                                            imgLeft.roundToInt(),
                                            imgTop.roundToInt(),
                                        ),
                                        dstSize = IntSize(
                                            imgW.roundToInt().coerceAtLeast(1),
                                            imgH.roundToInt().coerceAtLeast(1),
                                        ),
                                    )
                                    if (activeDetail != null) {
                                        val fL = (activeDetail.srcLeft / safeSrcW).coerceIn(0f, 1f)
                                        val fT = (activeDetail.srcTop / safeSrcH).coerceIn(0f, 1f)
                                        val fR = ((activeDetail.srcLeft + activeDetail.srcWidth) / safeSrcW).coerceIn(fL, 1f)
                                        val fB = ((activeDetail.srcTop + activeDetail.srcHeight) / safeSrcH).coerceIn(fT, 1f)
                                        val dL = imgLeft + fL * imgW
                                        val dT = imgTop + fT * imgH
                                        val dW = (fR - fL) * imgW
                                        val dH = (fB - fT) * imgH
                                        drawImage(
                                            image = activeDetail.bitmap,
                                            dstOffset = IntOffset(dL.roundToInt(), dT.roundToInt()),
                                            dstSize = IntSize(
                                                dW.roundToInt().coerceAtLeast(1),
                                                dH.roundToInt().coerceAtLeast(1),
                                            ),
                                        )
                                    }
                                }
                                if (rotated90) {
                                    rotate(degrees = 90f, pivot = Offset(cx, cy)) {
                                        drawLayer(
                                            imgLeft = cx - dstEffH * 0.5f,
                                            imgTop = cy - dstEffW * 0.5f,
                                            imgW = dstEffH,
                                            imgH = dstEffW,
                                        )
                                    }
                                } else {
                                    drawLayer(
                                        imgLeft = cx - dstEffW * 0.5f,
                                        imgTop = cy - dstEffH * 0.5f,
                                        imgW = dstEffW,
                                        imgH = dstEffH,
                                    )
                                }
                            }
                        } else {
                            val placeholderText = resolveImagePlaceholderText(
                                localPath = localPath,
                                decodeState = fullBmp,
                                unavailableReason = image.unavailableReason,
                                isAnimated = image.isAnimated,
                                alt = image.alt,
                                title = image.title,
                                loadContext = imageLoadContext,
                                allowMultiline = true,
                            )
                            if (placeholderText != null) {
                                BasicText(
                                    text = placeholderText,
                                    style = EInkTypography.body.copy(
                                        color = colors.inkSecondary,
                                        textAlign = TextAlign.Center,
                                    ),
                                    maxLines = 6,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(16.dp),
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(colors.surfaceSubtle),
                                )
                            }
                        }
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = scale > 1.01f,
                    enter = if (animationsEnabled) fadeIn(tween(durationMillis = 150)) else EnterTransition.None,
                    exit = if (animationsEnabled) fadeOut(tween(durationMillis = 150)) else ExitTransition.None,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(
                            start = 12.dp,
                            end = 12.dp,
                            bottom = 12.dp + contentBottomInset,
                        ),
                ) {
                    val pillShape = RoundedCornerShape(8.dp)
                    Row(
                        modifier = Modifier
                            .wrapContentWidth()
                            .clip(pillShape)
                            .background(colors.surfaceElevated)
                            .border(1.dp, colors.border, pillShape)
                            .pointerInput(Unit) {
                                detectTapGestures { /* Consume taps on zoom pill. */ }
                            }
                            .pointerInput(Unit) {
                                detectDragGestures { change, _ -> change.consume() }
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        BasicText(
                            text = "Zoom ${(scale * 100f).roundToInt()}%",
                            style = EInkTypography.caption.copy(
                                color = colors.ink,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 54.dp, minHeight = 32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(colors.background)
                                .border(1.dp, colors.border, RoundedCornerShape(6.dp))
                                .eInkClickable(
                                    contentDescription = "Reset zoom",
                                    onClick = {
                                        scale = 1f
                                        panOffset = Offset.Zero
                                    },
                                )
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "Reset",
                                style = EInkTypography.caption.copy(
                                    color = colors.ink,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                            )
                        }
                    }
                }
            }

            if (showAltCard && altDisplay != null) {
                ImageViewerAltCard(
                    imageAlt = altDisplay,
                    isTonal = true,
                    horizontalCutoutInset = horizontalCutoutInset,
                    bottomCutoutInset = bottomCutoutInset,
                    formatting = formatting,
                    readingFontSelection = readingFontSelection,
                    userFonts = userFonts,
                )
            }
        }
    }
}

internal fun createPreviewComicStripBitmap(
    width: Int = 360,
    height: Int = 1080,
): Bitmap {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
    val canvas = android.graphics.Canvas(bmp)
    canvas.drawColor(android.graphics.Color.WHITE)
    val borderPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.BLACK
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = 4f
    }
    val fillPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.rgb(220, 220, 220)
        style = android.graphics.Paint.Style.FILL
    }
    val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.BLACK
        textSize = 30f
        textAlign = android.graphics.Paint.Align.CENTER
    }
    val panelH = (height - 48) / 3
    for (i in 0 until 3) {
        val top = 16 + i * (panelH + 8)
        val bottom = top + panelH
        canvas.drawRect(16f, top.toFloat(), (width - 16).toFloat(), bottom.toFloat(), fillPaint)
        canvas.drawRect(16f, top.toFloat(), (width - 16).toFloat(), bottom.toFloat(), borderPaint)
        canvas.drawText("Panel ${i + 1}", width * 0.5f, top + panelH * 0.52f, textPaint)
    }
    return bmp
}

@Preview(name = "Image Viewer · Mudita Kompakt Day E-Ink", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderImageViewerDayEInkPreview() {
    val previewBmp = remember { createPreviewComicStripBitmap() }
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderImageViewerSheet(
                image = DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    alt = "Three-panel comic demonstrating tall strip pagination.",
                    title = "Tall Comic Strip",
                    localPath = "/preview/comic.png",
                    intrinsicWidth = previewBmp.width,
                    intrinsicHeight = previewBmp.height,
                ),
                titleLabel = "Tall Comic Strip",
                colPage = 0,
                rowPage = 0,
                nonEInkMode = false,
                horizontalCutoutInset = 0.dp,
                onColPageChange = {},
                onRowPageChange = {},
                onReportPageBounds = { _, _ -> },
                peekInlineImageBitmap = { previewBmp },
                peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                    Bitmap.createBitmap(previewBmp, srcL, srcT, srcW, srcH)
                },
                onDismiss = {},
                computeLayoutAsync = false,
            )
        }
    }
}

@Preview(name = "Image Viewer · Mudita Kompakt Night E-Ink", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderImageViewerNightEInkPreview() {
    val previewBmp = remember { createPreviewComicStripBitmap() }
    EInkTheme(nightModeSetting = NightModeSetting.ON) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderImageViewerSheet(
                image = DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    alt = "Three-panel comic demonstrating tall strip pagination.",
                    title = "Tall Comic Strip",
                    localPath = "/preview/comic.png",
                    intrinsicWidth = previewBmp.width,
                    intrinsicHeight = previewBmp.height,
                ),
                titleLabel = "Tall Comic Strip",
                colPage = 0,
                rowPage = 0,
                nonEInkMode = false,
                horizontalCutoutInset = 0.dp,
                onColPageChange = {},
                onRowPageChange = {},
                onReportPageBounds = { _, _ -> },
                peekInlineImageBitmap = { previewBmp },
                peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                    Bitmap.createBitmap(previewBmp, srcL, srcT, srcW, srcH)
                },
                onDismiss = {},
                computeLayoutAsync = false,
            )
        }
    }
}

@Preview(name = "Image Viewer · Non-E-Ink Sepia", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun ReaderImageViewerTonalSepiaPreview() {
    val previewBmp = remember { createPreviewComicStripBitmap() }
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        nonEInkMode = true,
        lightColorTheme = LightColorTheme.SEPIA,
    ) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.FIT_SCREEN,
            onExitPreview = {},
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            ReaderImageViewerSheet(
                image = DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    alt = "Three-panel comic demonstrating tall strip pagination.",
                    title = "Tall Comic Strip",
                    localPath = "/preview/comic.png",
                    intrinsicWidth = previewBmp.width,
                    intrinsicHeight = previewBmp.height,
                ),
                titleLabel = "Tall Comic Strip",
                colPage = 0,
                rowPage = 0,
                nonEInkMode = true,
                horizontalCutoutInset = 0.dp,
                onColPageChange = {},
                onRowPageChange = {},
                onReportPageBounds = { _, _ -> },
                peekInlineImageBitmap = { previewBmp },
                peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                    Bitmap.createBitmap(previewBmp, srcL, srcT, srcW, srcH)
                },
                onDismiss = {},
                computeLayoutAsync = false,
            )
        }
    }
}
