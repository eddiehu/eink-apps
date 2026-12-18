package com.epod.camera.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.camera.model.GalleryItem
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPagerBar
import com.epod.eink.ui.components.EInkScrollableGrid
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import kotlin.math.min

private const val GALLERY_COLUMNS = 3
private const val GALLERY_ROWS = 4
const val GALLERY_PAGE_SIZE = GALLERY_COLUMNS * GALLERY_ROWS

/**
 * Gallery screen displaying developed `DCIM/Film/` photos and queued shots newest-first.
 *
 * - Strict E-Ink mode (`nonEInkMode = false`): paged fixed-cell `3×4` grid of `1:1` square
 *   cropped thumbnails with [InstantPageFlipContainer] + [EInkPagerBar] and clamped page state.
 * - Non-E-Ink mode (`nonEInkMode = true`): smooth [EInkScrollableGrid] of `1:1` square tiles.
 * - Never photo-inverts thumbnails in Night Mode.
 */
@Composable
fun GalleryScreen(
    items: List<GalleryItem>,
    nonEInkMode: Boolean,
    cachedThumbnailLookup: (GalleryItem) -> Bitmap?,
    thumbnailLoader: suspend (GalleryItem) -> Bitmap?,
    onBack: () -> Unit,
    onSelectItem: (GalleryItem) -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val pendingCount = remember(items) { items.count { it is GalleryItem.Queued } }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            baseRowPaddingDp = 10.dp,
        )

        Column(modifier = Modifier.fillMaxSize()) {
            EInkTopBar(
                horizontalPadding = screenPadding.topBarHorizontalDp,
                leftContent = {
                    EInkBackButton(
                        label = "Gallery",
                        onClick = onBack,
                    )
                },
                rightContent = {
                    if (pendingCount > 0) {
                        BasicText(
                            text = "$pendingCount queued",
                            style = EInkTypography.caption.copy(
                                color = colors.inkSecondary,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
            )

            if (items.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CameraLensGlyph(color = colors.inkSecondary, modifier = Modifier.size(32.dp))
                        BasicText(
                            text = "No photos yet",
                            style = EInkTypography.heading.copy(
                                color = colors.ink,
                                textAlign = TextAlign.Center,
                            ),
                        )
                        BasicText(
                            text = "Take a photo to see it in your film roll.",
                            style = EInkTypography.caption.copy(
                                color = colors.inkSecondary,
                                textAlign = TextAlign.Center,
                            ),
                        )
                    }
                }
            } else if (nonEInkMode) {
                EInkScrollableGrid(
                    items = items,
                    columns = GALLERY_COLUMNS,
                    contentPadding = PaddingValues(
                        horizontal = screenPadding.rowHorizontalDp,
                        vertical = 10.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    key = { _, item -> item.id },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) { _, item ->
                    GalleryTile(
                        item = item,
                        cachedThumbnailLookup = cachedThumbnailLookup,
                        thumbnailLoader = thumbnailLoader,
                        onClick = { onSelectItem(item) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f),
                    )
                }
            } else {
                val totalPages = (((items.size - 1) / GALLERY_PAGE_SIZE) + 1).coerceAtLeast(1)
                var currentPage by remember { mutableIntStateOf(0) }
                val clampedPage = currentPage.coerceIn(0, totalPages - 1)

                LaunchedEffect(totalPages) {
                    if (currentPage != clampedPage) {
                        currentPage = clampedPage
                    }
                }

                val startIndex = clampedPage * GALLERY_PAGE_SIZE
                val endIndex = (startIndex + GALLERY_PAGE_SIZE).coerceAtMost(items.size)
                val pageItems = remember(items, startIndex, endIndex) {
                    if (startIndex < endIndex) items.subList(startIndex, endIndex) else emptyList()
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    InstantPageFlipContainer(
                        currentPage = clampedPage,
                        totalPages = totalPages,
                        onPageChange = { next ->
                            currentPage = next.coerceIn(0, totalPages - 1)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    horizontal = screenPadding.rowHorizontalDp,
                                    vertical = 8.dp,
                                ),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            val gap = 6.dp
                            val cellByWidth = (maxWidth - gap * (GALLERY_COLUMNS - 1)) / GALLERY_COLUMNS
                            val cellByHeight = (maxHeight - gap * (GALLERY_ROWS - 1)) / GALLERY_ROWS
                            val cellSize = min(cellByWidth.value, cellByHeight.value).coerceAtLeast(24f).dp

                            Column(
                                verticalArrangement = Arrangement.spacedBy(gap),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                for (row in 0 until GALLERY_ROWS) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(gap),
                                    ) {
                                        for (col in 0 until GALLERY_COLUMNS) {
                                            val idx = row * GALLERY_COLUMNS + col
                                            val item = pageItems.getOrNull(idx)
                                            if (item != null) {
                                                key(item.id) {
                                                    GalleryTile(
                                                        item = item,
                                                        cachedThumbnailLookup = cachedThumbnailLookup,
                                                        thumbnailLoader = thumbnailLoader,
                                                        onClick = { onSelectItem(item) },
                                                        modifier = Modifier.size(cellSize),
                                                    )
                                                }
                                            } else {
                                                Spacer(modifier = Modifier.size(cellSize))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (totalPages > 1) {
                        EInkDivider(thickness = 1.dp)
                        EInkPagerBar(
                            currentPage = clampedPage,
                            totalPages = totalPages,
                            onPrev = { if (clampedPage > 0) currentPage = clampedPage - 1 },
                            onNext = { if (clampedPage < totalPages - 1) currentPage = clampedPage + 1 },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryTile(
    item: GalleryItem,
    cachedThumbnailLookup: (GalleryItem) -> Bitmap?,
    thumbnailLoader: suspend (GalleryItem) -> Bitmap?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val initialBitmap = remember(item.id) { cachedThumbnailLookup(item) }
    val bitmap by produceState(initialValue = initialBitmap, item.id) {
        val cached = cachedThumbnailLookup(item)
        value = cached
        if (cached == null) {
            value = thumbnailLoader(item)
        }
    }
    val label = item.stockLabel ?: "Photo"
    val contentDesc = if (item is GalleryItem.Queued) {
        "$label, queued"
    } else {
        label
    }

    Box(
        modifier = modifier
            .background(if (style.isTonal) colors.surfaceSubtle else colors.background)
            .border(1.dp, colors.border)
            .eInkClickable(
                role = Role.Button,
                contentDescription = contentDesc,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CameraLensGlyph(
                color = colors.inkSecondary,
                modifier = Modifier.size(20.dp),
            )
        }

        if (item is GalleryItem.Queued) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(3.dp)
                    .background(Color.Black)
                    .border(1.dp, Color.White)
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            ) {
                BasicText(
                    text = "QUEUE",
                    style = EInkTypography.caption.copy(
                        color = Color.White,
                        fontSize = 9.sp,
                        lineHeight = 11.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}
