package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.artwork.ImageHeaderSniffer
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.LocalEInkRouteActive
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.rememberResolvedComposeFontFamily
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.data.content.MonochromeArtworkRepository
import com.epod.reader.data.content.ViewerHighResImage
import com.epod.reader.engine.layout.ImageGutterResolver
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.resolveImageAltDisplay
import com.epod.reader.ui.state.ReaderImageLoadContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
        widthPercent = formatting.fontWidthPercent,
    ),
    userFonts: List<EInkFontFamily> = emptyList(),
    imageLoadContext: ReaderImageLoadContext = ReaderImageLoadContext(),
) {
    val style = EInkTheme.style

    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestOnColPageChange by rememberUpdatedState(onColPageChange)
    val latestOnRowPageChange by rememberUpdatedState(onRowPageChange)
    val latestOnReportBounds by rememberUpdatedState(onReportPageBounds)

    if (!hostedInModal) {
        BackHandler(enabled = LocalEInkRouteActive.current) {
            latestOnDismiss()
        }
    }

    val altDisplay = remember(image.alt, image.title) {
        resolveImageAltDisplay(image.alt, image.title)
    }
    val resolvedTitle = remember(titleLabel, image.title) {
        titleLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: image.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Image"
    }
    val bottomAltDisplay = remember(altDisplay, resolvedTitle) {
        when {
            altDisplay == null -> null
            altDisplay.secondary != null && altDisplay.primary.equals(resolvedTitle, ignoreCase = true) ->
                ImageAltText(primary = altDisplay.secondary)
            else -> altDisplay
        }
    }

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

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { /* Consume background taps cleanly. */ }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ -> change.consume() }
            },
    ) {
        val effectiveViewportWidth = (maxWidth - horizontalCutoutInset * 2).coerceAtLeast(0.dp)
        val isExpanded = rememberResponsiveUiSpacing(viewportWidthDp = effectiveViewportWidth).isExpanded
        if (!nonEInkMode || !style.isTonal) {
            EInkImageViewerBody(
                image = image,
                effectiveLocalPath = effectiveLocalPath,
                title = resolvedTitle,
                intrinsicDims = effectiveIntrinsicDims,
                altDisplay = bottomAltDisplay,
                colPage = colPage,
                rowPage = rowPage,
                topCutoutInset = topCutoutInset,
                horizontalCutoutInset = horizontalCutoutInset,
                bottomCutoutInset = bottomCutoutInset,
                isExpanded = isExpanded,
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
                altDisplay = bottomAltDisplay,
                topCutoutInset = topCutoutInset,
                horizontalCutoutInset = horizontalCutoutInset,
                bottomCutoutInset = bottomCutoutInset,
                isExpanded = isExpanded,
                formatting = formatting,
                readingFontSelection = readingFontSelection,
                userFonts = userFonts,
                imageLoadContext = imageLoadContext,
                peekViewerImageBitmap = peekViewerImageBitmap,
                loadViewerImageBitmap = loadViewerImageBitmap,
                peekInlineImageRegionBitmap = peekInlineImageRegionBitmap,
                loadInlineImageRegionBitmap = loadInlineImageRegionBitmap,
                onReportPageBounds = latestOnReportBounds,
                onDismiss = latestOnDismiss,
            )
        }
    }
}

@Composable
internal fun ImageViewerHeaderBar(
    title: String,
    isTonal: Boolean,
    topCutoutInset: Dp,
    horizontalCutoutInset: Dp,
    isExpanded: Boolean,
    onDismiss: () -> Unit,
    headerModifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val headerBg = if (isTonal) colors.surfaceSubtle else colors.background
    val controlShape = if (isTonal) RoundedCornerShape(6.dp) else RoundedCornerShape(0.dp)
    val headerHorizPad = if (isExpanded) 24.dp else 8.dp
    val headerVertPad = if (isExpanded) 8.dp else 6.dp
    val headerGap = if (isExpanded) 10.dp else 6.dp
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
                .padding(horizontal = headerHorizPad, vertical = headerVertPad),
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
                    .padding(end = headerGap)
                    .testTag("image_viewer_header_title"),
            )

            EInkIconButton(
                contentDescription = "Close image viewer",
                onClick = onDismiss,
                buttonSize = 36.dp,
                borderWidth = 1.dp,
                shape = controlShape,
            ) {
                VerticalChevronGlyph(
                    color = colors.ink,
                    directionDown = true,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
    EInkDivider(thickness = 1.dp)
}

@Composable
internal fun ImageViewerAltCard(
    imageKey: Any?,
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
        EInkFontCatalog.resolveSelectableOrFallback(
            fontId = readingFontSelection.fontId,
            userFonts = userFonts,
            fallbackId = EInkFontCatalog.DEFAULT_READING_FONT_ID,
        )
    }
    val bodyFontFamily = rememberResolvedComposeFontFamily(
        family = resolvedReadingFont,
        preferredWeight = readingFontSelection.weight,
        preferredWidthPercent = readingFontSelection.widthPercent,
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
    var isAltExpanded by remember(imageKey) { mutableStateOf(false) }
    var primaryOverflows by remember(
        imageAlt.primary,
        formatting,
        readingFontSelection,
        readingDensity,
    ) {
        mutableStateOf(false)
    }
    val canToggleExpand = isAltExpanded || primaryOverflows || imageAlt.secondary != null
    val scrollState = rememberScrollState()
    LaunchedEffect(isAltExpanded) {
        if (!isAltExpanded) {
            scrollState.scrollTo(0)
        }
    }

    EInkDivider(thickness = 1.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 172.dp + bottomCutoutInset)
            .background(if (isTonal) colors.surfaceElevated else colors.background)
            .testTag("image_viewer_alt_card")
            .eInkClickable(
                enabled = canToggleExpand,
                contentDescription = if (isAltExpanded) "Collapse alt text" else "Expand alt text",
                onClick = { isAltExpanded = !isAltExpanded },
            )
            .verticalScroll(scrollState, enabled = isAltExpanded)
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
                maxLines = if (isAltExpanded) Int.MAX_VALUE else 2,
                overflow = if (isAltExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                onTextLayout = { result ->
                    if (!isAltExpanded) {
                        primaryOverflows = result.hasVisualOverflow
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (isAltExpanded) {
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
}
