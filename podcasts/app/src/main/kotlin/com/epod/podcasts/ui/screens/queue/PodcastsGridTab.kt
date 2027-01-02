package com.epod.podcasts.ui.screens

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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkScrollableGrid
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.SubscribedPodcastEntity

internal data class PodcastsGridPageSpec(
    val columns: Int,
    val rows: Int,
    val coverSizeDp: Float,
    val itemsPerPage: Int,
)

internal fun computePodcastsGridPageSpec(
    availableWidthDp: Float,
    availableHeightDp: Float,
    columns: Int,
    showTitles: Boolean,
    fontScale: Float,
    horizontalPaddingDp: Float = 12f,
    colGapDp: Float = 10f,
    rowGapDp: Float = 10f,
    verticalPaddingDp: Float = 10f,
): PodcastsGridPageSpec {
    val safeCols = columns.coerceIn(1, 4)
    val safeW = (availableWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f).coerceAtMost(680f)
    val safeH = availableHeightDp.takeIf { it.isFinite() && it > 0f } ?: 392f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    val innerW = (safeW - horizontalPaddingDp * 2f).coerceAtLeast(80f)
    val usableH = (safeH - verticalPaddingDp * 2f).coerceAtLeast(60f)

    val maxCoverByWidth = ((innerW - colGapDp * (safeCols - 1)) / safeCols.toFloat()).coerceAtLeast(36f)
    // Caption lineHeight is 17sp; 2 lines + 4dp gap.
    val titleReserveDp = if (showTitles) (34f * safeScale + 5f) else 0f
    val preferredMaxRows = when (safeCols) {
        3 -> 3
        2 -> 2
        else -> 3
    }
    val minAcceptableCoverDp = when (safeCols) {
        3 -> 68f
        2 -> 84f
        else -> 68f
    }

    for (rows in preferredMaxRows downTo 1) {
        val cellHeight = (usableH - rowGapDp * (rows - 1)) / rows.toFloat()
        val maxCoverByHeight = cellHeight - titleReserveDp
        val cover = minOf(maxCoverByWidth, maxCoverByHeight)
        if (cover >= minAcceptableCoverDp || rows == 1) {
            val clampedCover = cover.coerceIn(40f, maxCoverByWidth)
            return PodcastsGridPageSpec(
                columns = safeCols,
                rows = rows,
                coverSizeDp = clampedCover,
                itemsPerPage = safeCols * rows,
            )
        }
    }

    return PodcastsGridPageSpec(
        columns = safeCols,
        rows = 1,
        coverSizeDp = maxCoverByWidth,
        itemsPerPage = safeCols,
    )
}

@Composable
internal fun PodcastsGridTab(
    podcasts: List<SubscribedPodcastEntity>,
    layoutMode: PodcastsLayoutMode,
    showTitles: Boolean,
    nonEInkMode: Boolean,
    isRefreshing: Boolean,
    listState: LazyListState,
    gridState: LazyGridState,
    chromePadding: PaddingValues,
    visibleTopBarBottomPx: () -> Int,
    rowHorizontalPadding: Dp,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    onSyncNow: () -> Unit,
    onPodcastClicked: (SubscribedPodcastEntity) -> Unit,
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
    modifier: Modifier = Modifier,
    artworkVersion: Long = 0L,
) {
    if (podcasts.isEmpty()) {
        val emptyText = if (isRefreshing) {
            "Loading podcasts…"
        } else {
            "No subscribed podcasts.\nPull down to refresh."
        }
        CenteredBodyMessage(emptyText)
        return
    }

    if (nonEInkMode) {
        if (layoutMode == PodcastsLayoutMode.LIST) {
            EInkScrollableList(
                items = podcasts,
                state = listState,
                contentPadding = chromePadding,
                animateItems = false,
                key = { _, pod -> pod.uuid },
                onPullToRefresh = onSyncNow,
                isRefreshing = isRefreshing,
                refreshBarTopOffsetPx = visibleTopBarBottomPx,
                modifier = modifier.fillMaxSize(),
            ) { _, podcast ->
                PodcastListRow(
                    podcast = podcast,
                    nonEInkMode = true,
                    horizontalPadding = rowHorizontalPadding,
                    verticalPadding = 10.dp,
                    onClick = { onPodcastClicked(podcast) },
                    cachedThumbnailLookup = cachedThumbnailLookup,
                    thumbnailLoader = thumbnailLoader,
                    artworkVersion = artworkVersion,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            val columns = if (layoutMode == PodcastsLayoutMode.GRID_2) 2 else 3
            val topPad = chromePadding.calculateTopPadding() + 10.dp
            val bottomPad = chromePadding.calculateBottomPadding() + 10.dp
            EInkScrollableGrid(
                items = podcasts,
                columns = columns,
                state = gridState,
                contentPadding = PaddingValues(
                    start = rowHorizontalPadding,
                    end = rowHorizontalPadding,
                    top = topPad,
                    bottom = bottomPad,
                ),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                key = { _, pod -> pod.uuid },
                onPullToRefresh = onSyncNow,
                isRefreshing = isRefreshing,
                refreshBarTopOffsetPx = visibleTopBarBottomPx,
                modifier = modifier.fillMaxSize(),
            ) { _, podcast ->
                PodcastGridCell(
                    podcast = podcast,
                    showTitle = showTitles,
                    nonEInkMode = true,
                    coverSize = null,
                    onClick = { onPodcastClicked(podcast) },
                    cachedThumbnailLookup = cachedThumbnailLookup,
                    thumbnailLoader = thumbnailLoader,
                    artworkVersion = artworkVersion,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        return
    }

    if (layoutMode == PodcastsLayoutMode.LIST) {
        PagedPodcastsList(
            podcasts = podcasts,
            rowHorizontalPadding = rowHorizontalPadding,
            currentPage = currentPage,
            onPageChange = onPageChange,
            onTotalPagesChanged = onTotalPagesChanged,
            onPodcastClicked = onPodcastClicked,
            cachedThumbnailLookup = cachedThumbnailLookup,
            thumbnailLoader = thumbnailLoader,
            artworkVersion = artworkVersion,
            modifier = modifier.fillMaxSize(),
        )
    } else {
        val columns = if (layoutMode == PodcastsLayoutMode.GRID_2) 2 else 3
        PagedPodcastsGrid(
            podcasts = podcasts,
            columns = columns,
            showTitles = showTitles,
            rowHorizontalPadding = rowHorizontalPadding,
            currentPage = currentPage,
            onPageChange = onPageChange,
            onTotalPagesChanged = onTotalPagesChanged,
            onPodcastClicked = onPodcastClicked,
            cachedThumbnailLookup = cachedThumbnailLookup,
            thumbnailLoader = thumbnailLoader,
            artworkVersion = artworkVersion,
            modifier = modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun PagedPodcastsGrid(
    podcasts: List<SubscribedPodcastEntity>,
    columns: Int,
    showTitles: Boolean,
    rowHorizontalPadding: Dp,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    onPodcastClicked: (SubscribedPodcastEntity) -> Unit,
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
    modifier: Modifier = Modifier,
    artworkVersion: Long = 0L,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier) {
        val colGapDp = 10f
        val rowGapDp = 10f
        val verticalPadDp = 10f
        val gridSpec = computePodcastsGridPageSpec(
            availableWidthDp = maxWidth.value,
            availableHeightDp = maxHeight.value,
            columns = columns,
            showTitles = showTitles,
            fontScale = density.fontScale,
            horizontalPaddingDp = rowHorizontalPadding.value,
            colGapDp = colGapDp,
            rowGapDp = rowGapDp,
            verticalPaddingDp = verticalPadDp,
        )
        val totalPages = EInkFormatters.computeUniformPageCount(
            itemCount = podcasts.size,
            rowsPerPage = gridSpec.itemsPerPage,
        )
        LaunchedEffect(totalPages) {
            onTotalPagesChanged(totalPages)
        }
        val clampedPage = currentPage.coerceIn(0, totalPages - 1)
        LaunchedEffect(currentPage, totalPages) {
            if (clampedPage != currentPage) {
                onPageChange(clampedPage)
            }
        }

        InstantPageFlipContainer(
            currentPage = clampedPage,
            totalPages = totalPages,
            onPageChange = onPageChange,
            modifier = Modifier.fillMaxSize(),
        ) {
            val startIdx = clampedPage * gridSpec.itemsPerPage
            val pageItems = podcasts.subList(
                startIdx,
                minOf(startIdx + gridSpec.itemsPerPage, podcasts.size),
            )
            val rows = pageItems.chunked(gridSpec.columns)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = rowHorizontalPadding, vertical = verticalPadDp.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(rowGapDp.dp),
                ) {
                    rows.forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(colGapDp.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            for (colIdx in 0 until gridSpec.columns) {
                                val item = rowItems.getOrNull(colIdx)
                                if (item != null) {
                                    Box(
                                        modifier = Modifier.weight(1f),
                                        contentAlignment = Alignment.TopCenter,
                                    ) {
                                        PodcastGridCell(
                                            podcast = item,
                                            showTitle = showTitles,
                                            nonEInkMode = false,
                                            coverSize = gridSpec.coverSizeDp.dp,
                                            onClick = { onPodcastClicked(item) },
                                            cachedThumbnailLookup = cachedThumbnailLookup,
                                            thumbnailLoader = thumbnailLoader,
                                            artworkVersion = artworkVersion,
                                        )
                                    }
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PagedPodcastsList(
    podcasts: List<SubscribedPodcastEntity>,
    rowHorizontalPadding: Dp,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    onPodcastClicked: (SubscribedPodcastEntity) -> Unit,
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
    modifier: Modifier = Modifier,
    artworkVersion: Long = 0L,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier) {
        val cellConfig = computePagedRowCellConfig(density)
        val rowsPerPage = EInkFormatters.computeQueueRowsPerPage(
            availableHeightPx = constraints.maxHeight,
            minCellHeightPx = cellConfig.minCellHeightPx,
            dividerPx = cellConfig.dividerPx,
        )
        val totalPages = EInkFormatters.computeUniformPageCount(
            itemCount = podcasts.size,
            rowsPerPage = rowsPerPage,
        )
        LaunchedEffect(totalPages) {
            onTotalPagesChanged(totalPages)
        }
        val clampedPage = currentPage.coerceIn(0, totalPages - 1)
        LaunchedEffect(currentPage, totalPages) {
            if (clampedPage != currentPage) {
                onPageChange(clampedPage)
            }
        }

        val slotMetrics = computePagedRowSlotMetrics(
            maxHeight = maxHeight,
            rowsPerPage = rowsPerPage,
            density = density,
        )
        val verticalPadding = slotMetrics.verticalPadding

        InstantPageFlipContainer(
            currentPage = clampedPage,
            totalPages = totalPages,
            onPageChange = onPageChange,
            modifier = Modifier.fillMaxSize(),
        ) {
            val startIdx = clampedPage * rowsPerPage
            val pageItems = podcasts.subList(
                startIdx,
                minOf(startIdx + rowsPerPage, podcasts.size),
            )
            Column(modifier = Modifier.fillMaxSize()) {
                for (slot in 0 until rowsPerPage) {
                    if (slot > 0) {
                        if (slot <= pageItems.size) {
                            EInkDivider(thickness = 1.dp)
                        } else {
                            Spacer(modifier = Modifier.height(1.dp))
                        }
                    }
                    val podcast = pageItems.getOrNull(slot)
                    if (podcast != null) {
                        PodcastListRow(
                            podcast = podcast,
                            nonEInkMode = false,
                            horizontalPadding = rowHorizontalPadding,
                            verticalPadding = verticalPadding,
                            onClick = { onPodcastClicked(podcast) },
                            cachedThumbnailLookup = cachedThumbnailLookup,
                            thumbnailLoader = thumbnailLoader,
                            artworkVersion = artworkVersion,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                    } else {
                        Spacer(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PodcastGridCell(
    podcast: SubscribedPodcastEntity,
    showTitle: Boolean,
    nonEInkMode: Boolean,
    coverSize: Dp?,
    onClick: () -> Unit,
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
    modifier: Modifier = Modifier,
    artworkVersion: Long = 0L,
) {
    val colors = EInkTheme.colors
    val title = podcast.title.ifBlank { "Podcast" }
    val coverModifier = if (coverSize != null) {
        Modifier.size(coverSize)
    } else {
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
    }

    Column(
        modifier = modifier
            .eInkClickable(
                role = Role.Button,
                contentDescription = title,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        PodcastCoverThumbnail(
            podcastUuid = podcast.uuid,
            podcastTitle = title,
            fallbackUrl = podcast.thumbnailUrl,
            nonEInkMode = nonEInkMode,
            cachedThumbnailLookup = cachedThumbnailLookup,
            thumbnailLoader = thumbnailLoader,
            cornerRadius = if (EInkTheme.style.isTonal) 8.dp else 4.dp,
            artworkVersion = artworkVersion,
            modifier = coverModifier,
        )
        if (showTitle) {
            BasicText(
                text = title,
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = if (coverSize != null) Modifier.width(coverSize) else Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PodcastListRow(
    podcast: SubscribedPodcastEntity,
    nonEInkMode: Boolean,
    horizontalPadding: Dp,
    verticalPadding: Dp,
    onClick: () -> Unit,
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
    modifier: Modifier = Modifier,
    artworkVersion: Long = 0L,
) {
    val colors = EInkTheme.colors
    val title = podcast.title.ifBlank { "Podcast" }
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = 56.dp)
            .eInkClickable(
                role = Role.Button,
                contentDescription = title,
                onClick = onClick,
            )
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PodcastCoverThumbnail(
                podcastUuid = podcast.uuid,
                podcastTitle = title,
                fallbackUrl = podcast.thumbnailUrl,
                nonEInkMode = nonEInkMode,
                cachedThumbnailLookup = cachedThumbnailLookup,
                thumbnailLoader = thumbnailLoader,
                cornerRadius = 6.dp,
                artworkVersion = artworkVersion,
                modifier = Modifier.size(44.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                BasicText(
                    text = title,
                    style = EInkTypography.rowTitle.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (podcast.author.isNotBlank()) {
                    BasicText(
                        text = podcast.author,
                        style = EInkTypography.caption.copy(color = colors.inkSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PodcastCoverThumbnail(
    podcastUuid: String,
    podcastTitle: String,
    fallbackUrl: String?,
    nonEInkMode: Boolean,
    cachedThumbnailLookup: (String) -> Bitmap?,
    thumbnailLoader: suspend (String, String?) -> Bitmap?,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 6.dp,
    preferLoaderUpgrade: Boolean = false,
    afterClipModifier: Modifier = Modifier,
    artworkVersion: Long = 0L,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val borderWidth = if (style.isTonal) 0.5.dp else 1.dp
    val borderColor = if (style.isTonal) colors.divider else colors.border
    val shape = RoundedCornerShape(cornerRadius)

    var bitmap by remember(podcastUuid, nonEInkMode) {
        mutableStateOf(cachedThumbnailLookup(podcastUuid))
    }
    LaunchedEffect(podcastUuid, fallbackUrl, nonEInkMode, preferLoaderUpgrade, artworkVersion) {
        val cached = cachedThumbnailLookup(podcastUuid)
        if (cached != null) {
            bitmap = cached
        }
        if ((cached == null || preferLoaderUpgrade) && podcastUuid.isNotBlank()) {
            val loaded = runCatching { thumbnailLoader(podcastUuid, fallbackUrl) }.getOrNull()
            if (loaded != null) {
                bitmap = loaded
            }
        }
    }

    val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
    if (imageBitmap != null) {
        Image(
            bitmap = imageBitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .clip(shape)
                .then(afterClipModifier)
                .border(borderWidth, borderColor, shape),
        )
    } else {
        Box(
            modifier = modifier
                .clip(shape)
                .then(afterClipModifier)
                .background(colors.surfaceSubtle, shape)
                .border(borderWidth, borderColor, shape),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = EInkFormatters.podcastMonogram(podcastTitle),
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
            )
        }
    }
}
