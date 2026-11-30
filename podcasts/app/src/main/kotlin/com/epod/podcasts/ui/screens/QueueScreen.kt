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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.DownloadArrowGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkCollapsibleChromeLayout
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.EInkToastBanner
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.EInkTopRefreshBar
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.PendingCircleGlyph
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.VerticalChevronGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.isExposingTopContentPadding
import com.epod.eink.ui.components.rememberEInkScrollBarCollapseState
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.DownloadStatus
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.ui.components.EInkFormatters
import kotlinx.coroutines.delay

internal fun shouldUseExpandedMiniPlayerBar(
    maxWidthDp: Float,
    maxHeightDp: Float,
    isKompaktPreview: Boolean,
): Boolean {
    if (isKompaktPreview) return false
    val safeW = maxWidthDp.takeIf { it.isFinite() && it > 0f } ?: 0f
    val safeH = maxHeightDp.takeIf { it.isFinite() && it > 0f } ?: 0f
    return safeW >= 420f || safeH >= 700f
}

@Composable
fun QueueScreen(
    queue: List<QueuedEpisodeEntity>,
    nowPlayingTitle: String,
    isPlaying: Boolean,
    nonEInkMode: Boolean = false,
    isSyncing: Boolean = false,
    artworkBitmap: Bitmap? = null,
    nowPlayingPodcastTitle: String = "",
    playbackPositionMs: Long = 0L,
    playbackDurationMs: Long = 0L,
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onEpisodeClicked: (QueuedEpisodeEntity) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    var currentPage by remember { mutableIntStateOf(0) }
    var totalPages by remember { mutableIntStateOf(1) }
    var refreshToastTrigger by remember { mutableIntStateOf(0) }
    var showRefreshingToast by remember { mutableStateOf(false) }

    val nowPlaying = queue.firstOrNull()
    val upNextEpisodes = if (queue.size > 1) queue.drop(1) else emptyList()

    LaunchedEffect(upNextEpisodes.isEmpty()) {
        if (upNextEpisodes.isEmpty()) {
            totalPages = 1
            currentPage = 0
        }
    }

    LaunchedEffect(refreshToastTrigger) {
        if (refreshToastTrigger == 0) return@LaunchedEffect
        showRefreshingToast = true
        delay(1_400L)
        showRefreshingToast = false
    }

    val useScrollableList = nonEInkMode && nowPlaying != null && upNextEpisodes.isNotEmpty()
    val queueListState = rememberLazyListState()
    val canScroll = remember(queueListState, useScrollableList) {
        derivedStateOf {
            useScrollableList && (queueListState.canScrollForward || queueListState.canScrollBackward)
        }
    }.value
    val queueIsNearTopState = remember(queueListState, useScrollableList) {
        derivedStateOf {
            !useScrollableList || queueListState.isExposingTopContentPadding()
        }
    }
    val barCollapseState = rememberEInkScrollBarCollapseState(
        enabled = useScrollableList,
        canScroll = canScroll,
        isNearTop = { queueIsNearTopState.value },
        resetKey = upNextEpisodes.isEmpty(),
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val rowHorizPadDp = screenPadding.rowHorizontalDp
        val expandedMiniPlayerBar = shouldUseExpandedMiniPlayerBar(
            maxWidthDp = maxWidth.value,
            maxHeightDp = maxHeight.value,
            isKompaktPreview = isKompaktPreview,
        )

        Column(
            modifier = Modifier.fillMaxSize(),
        ) {
            EInkCollapsibleChromeLayout(
                overlayBars = useScrollableList,
                collapseFraction = { barCollapseState.collapseFraction },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(barCollapseState.nestedScrollConnection),
                topBar = {
                    EInkTopBar(
                        horizontalPadding = topBarHorizPadDp,
                        leftContent = {
                            BasicText(
                                text = "Up Next (${upNextEpisodes.size})",
                                style = EInkTypography.headerTitle.copy(
                                    color = colors.ink,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 2.dp),
                            )
                        },
                        rightContent = {
                            if (!nonEInkMode && upNextEpisodes.isNotEmpty() && totalPages > 1) {
                                val safePage = currentPage.coerceIn(0, totalPages - 1)
                                EInkButton(
                                    text = "${safePage + 1} / $totalPages",
                                    onClick = { if (currentPage > 0) currentPage = 0 },
                                    minHeight = 32.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    contentDescription = if (safePage > 0) {
                                        "Page ${safePage + 1} of $totalPages, tap to return to page 1"
                                    } else {
                                        "Page 1 of $totalPages"
                                    },
                                    textStyle = EInkTypography.caption.copy(
                                        fontWeight = FontWeight.Bold,
                                        fontFeatureSettings = "tnum",
                                    ),
                                )
                            }
                            EInkIconButton(
                                contentDescription = "Settings",
                                onClick = onOpenSettings,
                                buttonSize = 32.dp,
                                modifier = Modifier.size(32.dp),
                            ) { fgColor ->
                                SettingsGearGlyph(
                                    color = fgColor,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        },
                    )
                },
            ) { chromePadding, visibleTopBarBottomPx ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (useScrollableList) {
                                Modifier
                            } else {
                                Modifier.eInkVerticalSwipe(
                                    onSwipeUp = if (nowPlaying != null) onOpenNowPlaying else null,
                                    onSwipeDown = {
                                        if (!nonEInkMode) {
                                            refreshToastTrigger++
                                        }
                                        onSyncNow()
                                    },
                                )
                            },
                        ),
                ) {
                    if (nowPlaying == null) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "Your Up Next queue is empty.",
                                style = EInkTypography.body.copy(
                                    color = colors.inkSecondary,
                                    textAlign = TextAlign.Center,
                                ),
                            )
                        }
                    } else if (upNextEpisodes.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "No more episodes up next.",
                                style = EInkTypography.body.copy(
                                    color = colors.inkSecondary,
                                    textAlign = TextAlign.Center,
                                ),
                            )
                        }
                    } else if (nonEInkMode) {
                        EInkScrollableList(
                            items = upNextEpisodes,
                            state = queueListState,
                            contentPadding = chromePadding,
                            key = { _, ep -> ep.uuid },
                            onPullToRefresh = onSyncNow,
                            isRefreshing = isSyncing,
                            refreshBarTopOffsetPx = visibleTopBarBottomPx,
                            modifier = Modifier.fillMaxSize(),
                        ) { index, episode ->
                            val displayPosition = episode.queuePosition.takeIf { it > 0 } ?: (index + 1)
                            QueueEpisodeRow(
                                episode = episode,
                                displayPosition = displayPosition,
                                titleMaxLines = 2,
                                verticalPadding = 10.dp,
                                rowGap = 3.dp,
                                horizontalPadding = rowHorizPadDp,
                                onClick = { onEpisodeClicked(episode) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else {
                        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                            val minCellHeightDp = with(density) { 57.sp.toDp() } + 10.5.dp
                            val minCellHeightPx = with(density) { minCellHeightDp.roundToPx() }.coerceAtLeast(1)
                            val dividerPx = with(density) { 1.dp.roundToPx() }.coerceAtLeast(1)
                            val rowsPerPage = EInkFormatters.computeQueueRowsPerPage(
                                availableHeightPx = constraints.maxHeight,
                                minCellHeightPx = minCellHeightPx,
                                dividerPx = dividerPx,
                            )
                            val computedTotalPages = EInkFormatters.computeUniformPageCount(
                                itemCount = upNextEpisodes.size,
                                rowsPerPage = rowsPerPage,
                            )

                            LaunchedEffect(computedTotalPages) {
                                totalPages = computedTotalPages
                            }
                            val clampedPage = currentPage.coerceIn(0, computedTotalPages - 1)
                            LaunchedEffect(currentPage, computedTotalPages) {
                                if (clampedPage != currentPage) {
                                    currentPage = clampedPage
                                }
                            }

                            val slotHeight = (maxHeight - (rowsPerPage - 1).dp) / rowsPerPage
                            val textBlockHeight = with(density) { 58.sp.toDp() }
                            val spareHeight = slotHeight - textBlockHeight
                            val titleMaxLines = if (rowsPerPage == 1 && spareHeight < 10.dp) 1 else 2
                            val verticalPadding = when {
                                spareHeight >= 15.dp -> 6.dp
                                spareHeight >= 12.dp -> 5.dp
                                else -> 4.dp
                            }
                            val rowGap = if (spareHeight >= 15.dp) 3.dp else 2.dp

                            InstantPageFlipContainer(
                                currentPage = clampedPage,
                                totalPages = computedTotalPages,
                                onPageChange = { currentPage = it },
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                val startIdx = clampedPage * rowsPerPage
                                val pageItems = upNextEpisodes.subList(
                                    startIdx,
                                    minOf(startIdx + rowsPerPage, upNextEpisodes.size),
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
                                        val episode = pageItems.getOrNull(slot)
                                        if (episode != null) {
                                            val globalIdx = startIdx + slot
                                            val displayPosition = episode.queuePosition.takeIf { it > 0 } ?: (globalIdx + 1)
                                            QueueEpisodeRow(
                                                episode = episode,
                                                displayPosition = displayPosition,
                                                titleMaxLines = titleMaxLines,
                                                verticalPadding = verticalPadding,
                                                rowGap = rowGap,
                                                horizontalPadding = rowHorizPadDp,
                                                onClick = { onEpisodeClicked(episode) },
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

                    if (nonEInkMode && !useScrollableList && isSyncing) {
                        EInkTopRefreshBar(
                            pullProgress = 0f,
                            isRefreshing = true,
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                    }

                    if (!nonEInkMode && showRefreshingToast) {
                        EInkToastBanner(
                            text = "Refreshing…",
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 12.dp),
                        )
                    }
                }
            }

            if (nowPlaying != null) {
                PinnedNowPlayingBar(
                    episodeTitle = nowPlayingTitle.ifBlank { nowPlaying.title },
                    podcastTitle = nowPlayingPodcastTitle.ifBlank { nowPlaying.podcastTitle },
                    artworkBitmap = artworkBitmap,
                    playbackPositionMs = playbackPositionMs,
                    playbackDurationMs = playbackDurationMs,
                    isPlaying = isPlaying,
                    expanded = expandedMiniPlayerBar,
                    horizontalPadding = rowHorizPadDp,
                    onOpenNowPlaying = onOpenNowPlaying,
                    onTogglePlayPause = onTogglePlayPause,
                )
            }
        }
    }
}

@Composable
private fun QueueEpisodeRow(
    episode: QueuedEpisodeEntity,
    displayPosition: Int,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
) {
    val colors = EInkTheme.colors
    val podcastLabel = episode.podcastTitle.ifBlank { "Podcast" }
    val sourceLine = "$displayPosition. $podcastLabel"

    Box(
        modifier = modifier
            .eInkClickable(onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
        ) {
            BasicText(
                text = episode.title.ifBlank { "Untitled Episode" },
                style = EInkTypography.rowTitle.copy(color = colors.ink),
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicText(
                    text = sourceLine,
                    style = EInkTypography.caption.copy(
                        color = colors.inkSecondary,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BasicText(
                        text = EInkFormatters.formatQueueEpisodeMeta(episode),
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                    )
                    when (episode.downloadStatus) {
                        DownloadStatus.DOWNLOADED -> CheckmarkGlyph(
                            color = colors.accent,
                            modifier = Modifier.size(11.dp),
                        )
                        DownloadStatus.DOWNLOADING -> DownloadArrowGlyph(
                            color = colors.inkSecondary,
                            modifier = Modifier.size(11.dp),
                        )
                        DownloadStatus.PENDING -> PendingCircleGlyph(
                            color = colors.inkSecondary,
                            modifier = Modifier.size(10.dp),
                        )
                        DownloadStatus.FAILED -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun PinnedNowPlayingBar(
    episodeTitle: String,
    podcastTitle: String,
    artworkBitmap: Bitmap?,
    playbackPositionMs: Long,
    playbackDurationMs: Long,
    isPlaying: Boolean,
    expanded: Boolean,
    horizontalPadding: Dp = 12.dp,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .eInkVerticalSwipe(
                threshold = 36.dp,
                onSwipeUp = onOpenNowPlaying,
            ),
    ) {
        EInkDivider(thickness = style.barDividerWidth)
        if (!expanded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 46.dp)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 32.dp)
                        .eInkClickable(
                            contentDescription = "Expand Now Playing",
                            onClick = onOpenNowPlaying,
                        )
                        .padding(start = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    VerticalChevronGlyph(
                        color = colors.ink,
                        directionDown = false,
                        modifier = Modifier.size(16.dp),
                    )
                    BasicText(
                        text = "Now: $episodeTitle",
                        style = EInkTypography.rowTitle.copy(color = colors.ink),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                EInkIconButton(
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    onClick = onTogglePlayPause,
                    filled = true,
                    buttonSize = 32.dp,
                    modifier = Modifier.size(width = 36.dp, height = 32.dp),
                ) { fgColor ->
                    PlayPauseGlyph(
                        isPlaying = isPlaying,
                        color = fgColor,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        } else {
            val progressFraction = if (playbackDurationMs > 0L) {
                (playbackPositionMs.toFloat() / playbackDurationMs.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            if (!style.isTonal) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(colors.background),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(colors.trackUnfilled),
            ) {
                if (progressFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fraction = progressFraction)
                            .fillMaxHeight()
                            .background(colors.accent),
                    )
                }
            }

            val artworkImageBitmap = remember(artworkBitmap) { artworkBitmap?.asImageBitmap() }
            val artworkShape = RoundedCornerShape(6.dp)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 72.dp)
                    .padding(horizontal = maxOf(14.dp, horizontalPadding), vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .eInkClickable(
                                contentDescription = "Expand Now Playing",
                                onClick = onOpenNowPlaying,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (artworkImageBitmap != null) {
                            Image(
                                bitmap = artworkImageBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(artworkShape)
                                    .border(1.dp, colors.border, artworkShape),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(artworkShape)
                                    .background(colors.surfaceSubtle, artworkShape)
                                    .border(1.dp, colors.border, artworkShape),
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

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            BasicText(
                                text = episodeTitle.ifBlank { "Now Playing" },
                                style = EInkTypography.rowTitle.copy(color = colors.ink),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            BasicText(
                                text = podcastTitle.ifBlank { "Now Playing" },
                                style = EInkTypography.caption.copy(color = colors.inkSecondary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    EInkIconButton(
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        onClick = onTogglePlayPause,
                        filled = true,
                        buttonSize = 44.dp,
                        modifier = Modifier.size(44.dp),
                    ) { fgColor ->
                        PlayPauseGlyph(
                            isPlaying = isPlaying,
                            color = fgColor,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}
