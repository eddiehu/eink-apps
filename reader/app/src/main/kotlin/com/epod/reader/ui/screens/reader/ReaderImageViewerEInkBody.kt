package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkDirectionalSwipe
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.engine.layout.AndroidImageGutterResolver
import com.epod.reader.engine.layout.ImageGutterResolver
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.ui.state.ReaderImageLoadContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun EInkImageViewerBody(
    image: DocBlock.ImageBlock,
    effectiveLocalPath: String?,
    title: String,
    intrinsicDims: Pair<Int, Int>?,
    altDisplay: ImageAltText?,
    colPage: Int,
    rowPage: Int,
    topCutoutInset: Dp,
    horizontalCutoutInset: Dp,
    bottomCutoutInset: Dp,
    isExpanded: Boolean,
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
    onColPageChange: (Int) -> Unit,
    onRowPageChange: (Int) -> Unit,
    onReportPageBounds: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val density = LocalDensity.current
    val colors = EInkTheme.colors
    var zoomMode by remember(image.src, image.localPath) {
        mutableStateOf(
            intrinsicDims?.let { (w, h) ->
                resolveDefaultZoomMode(w, h, rotated90 = false)
            } ?: ImageViewerZoomMode.FIT,
        )
    }
    var hasInitialZoomDims by remember(image.src, image.localPath) {
        mutableStateOf(intrinsicDims != null)
    }
    var userSelectedZoomMode by remember(image.src, image.localPath) {
        mutableStateOf(false)
    }
    LaunchedEffect(image.src, image.localPath, intrinsicDims) {
        if (!hasInitialZoomDims && !userSelectedZoomMode && intrinsicDims != null) {
            hasInitialZoomDims = true
            zoomMode = resolveDefaultZoomMode(intrinsicDims.first, intrinsicDims.second, rotated90 = false)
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
            isTonal = false,
            topCutoutInset = topCutoutInset,
            horizontalCutoutInset = horizontalCutoutInset,
            isExpanded = isExpanded,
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
            val pagerReservePx = with(density) { (if (isExpanded) 50.dp else 44.dp).roundToPx() }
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
                    effectiveLocalPath,
                ) {
                    asyncGrid = withContext(Dispatchers.IO) {
                        val path = effectiveLocalPath
                        val lookup: ((Int, Int, Int) -> Int?)? =
                            if (!path.isNullOrBlank() && zoomMode == ImageViewerZoomMode.FIT_WIDTH) {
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
                            rotated90 = false,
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
                ) {
                    buildImageViewerTileGrid(
                        intrinsicWidth = srcW,
                        intrinsicHeight = srcH,
                        viewportWidthPx = viewportWidthPx,
                        viewportHeightPx = viewportHeightPx,
                        zoomMode = zoomMode,
                        rotated90 = false,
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

            LaunchedEffect(grid.colCount, grid.rowCount) {
                onReportPageBounds(grid.colCount, grid.rowCount)
            }

            val localPath = effectiveLocalPath
            val isFullImageTile = activeTile.srcLeft == 0 &&
                activeTile.srcTop == 0 &&
                activeTile.srcWidth == srcW &&
                activeTile.srcHeight == srcH
            val maxOutW = minOf(activeTile.srcWidth, viewportWidthPx).coerceIn(64, 2048)
            val maxOutH = minOf(activeTile.srcHeight, viewportHeightPx).coerceIn(64, 2048)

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

            val tileDescription = remember(safeRow, safeCol, grid.rowCount, grid.colCount, zoomMode) {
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
                            val tileEffW = activeTile.srcWidth
                            val tileEffH = activeTile.srcHeight
                            val scale = minOf(
                                size.width / tileEffW.toFloat().coerceAtLeast(1f),
                                size.height / tileEffH.toFloat().coerceAtLeast(1f),
                            )
                            val dstEffW = (tileEffW * scale).coerceAtLeast(1f)
                            val dstEffH = (tileEffH * scale).coerceAtLeast(1f)
                            val cx = size.width * 0.5f
                            val cy = size.height * 0.5f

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

                if (altDisplay != null) {
                    ImageViewerAltCard(
                        imageKey = image.src to image.localPath,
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
                        isExpanded = isExpanded,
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
                        isExpanded = isExpanded,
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
                        isExpanded = isExpanded,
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
    isExpanded: Boolean,
) {
    val colors = EInkTheme.colors
    val isTonal = EInkTheme.style.isTonal
    val buttonShape = if (isTonal) RoundedCornerShape(6.dp) else RectangleShape
    val rowHorizPad = if (isExpanded) 24.dp else 8.dp
    val buttonGap = if (isExpanded) 10.dp else 6.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (isExpanded) 44.dp else 38.dp)
            .padding(horizontal = rowHorizPad + horizontalCutoutInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(buttonGap),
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
