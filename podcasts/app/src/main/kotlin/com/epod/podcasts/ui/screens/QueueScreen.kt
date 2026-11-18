package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncStatus
import com.epod.podcasts.ui.components.EInkButton
import com.epod.podcasts.ui.components.EInkDivider
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.components.EInkIconButton
import com.epod.podcasts.ui.components.EInkPagedContainer
import com.epod.podcasts.ui.components.EInkTopBar
import com.epod.podcasts.ui.components.PlayPauseGlyph
import com.epod.podcasts.ui.components.SettingsGearGlyph
import com.epod.podcasts.ui.components.SyncGlyph
import com.epod.podcasts.ui.components.VerticalChevronGlyph
import com.epod.podcasts.ui.components.eInkClickable
import com.epod.podcasts.ui.theme.EInkTheme
import com.epod.podcasts.ui.theme.EInkTypography

@Composable
fun QueueScreen(
    queue: List<QueuedEpisodeEntity>,
    nowPlayingTitle: String,
    isPlaying: Boolean,
    syncStatus: SyncStatus,
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onEpisodeClicked: (QueuedEpisodeEntity) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val fontScale = density.fontScale
    val textMeasurer = rememberTextMeasurer()
    var currentPage by remember { mutableIntStateOf(0) }
    val nowPlaying = queue.firstOrNull()
    val upNextEpisodes = if (queue.size > 1) queue.drop(1) else emptyList()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkTopBar(
            leftContent = {
                BasicText(
                    text = "Up Next (${upNextEpisodes.size})",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                    modifier = Modifier.padding(start = 2.dp),
                )
            },
            rightContent = {
                EInkIconButton(
                    contentDescription = "Sync queue",
                    onClick = onSyncNow,
                    buttonSize = 32.dp,
                    modifier = Modifier.size(32.dp),
                ) { fgColor ->
                    SyncGlyph(
                        color = fgColor,
                        isSyncing = syncStatus is SyncStatus.Syncing,
                        modifier = Modifier.size(17.dp),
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

        if (nowPlaying == null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    BasicText(
                        text = "Your Up Next queue is empty.",
                        style = EInkTypography.body.copy(
                            color = colors.ink,
                            textAlign = TextAlign.Center,
                        ),
                    )
                    EInkButton(
                        text = "Refresh Queue",
                        onClick = onSyncNow,
                        filled = true,
                        minHeight = 38.dp,
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .pointerInput(onOpenNowPlaying) {
                        var totalDragY = 0f
                        val swipeThresholdPx = 56.dp.toPx()
                        detectVerticalDragGestures(
                            onDragStart = { totalDragY = 0f },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                totalDragY += dragAmount
                            },
                            onDragCancel = { totalDragY = 0f },
                            onDragEnd = {
                                if (totalDragY <= -swipeThresholdPx) {
                                    onOpenNowPlaying()
                                }
                                totalDragY = 0f
                            },
                        )
                    },
            ) {
                if (upNextEpisodes.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = "No more episodes up next.",
                            style = EInkTypography.body.copy(
                                color = colors.ink,
                                textAlign = TextAlign.Center,
                            ),
                        )
                    }
                } else {
                    EInkPagedContainer(
                        currentPage = currentPage,
                        onPageChange = { currentPage = it },
                        paginate = { availableWidth, availableHeight ->
                            val widthPx = with(density) { availableWidth.roundToPx() }
                            val heightPx = with(density) { availableHeight.roundToPx() }
                            val horizPaddingPx = with(density) { 2 * 12.dp.roundToPx() }
                            val minTextWidthPx = with(density) { 80.dp.roundToPx() }
                            val verticalPaddingPx = with(density) { 2 * 8.dp.roundToPx() }
                            val gapsPx = with(density) { 2 * 2.dp.roundToPx() }
                            val minRowHeightPx = with(density) { 52.dp.roundToPx() }
                            val dividerPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }

                            remember(upNextEpisodes, widthPx, heightPx, fontScale) {
                                EInkFormatters.paginateItemsByHeight(
                                    items = upNextEpisodes.withIndex().toList(),
                                    availableHeightPx = heightPx,
                                ) { indexedEpisode ->
                                    val episode = indexedEpisode.value
                                    val displayPosition = episode.queuePosition.takeIf { it > 0 } ?: (indexedEpisode.index + 1)
                                    val podcastLabel = episode.podcastTitle.ifBlank { "Podcast" }
                                    val headerLine = "$displayPosition. $podcastLabel"
                                    val titleText = episode.title.ifBlank { "Untitled Episode" }
                                    val metaLine = EInkFormatters.formatQueueEpisodeMeta(episode)
                                    val textWidthPx = (widthPx - horizPaddingPx)
                                        .coerceAtLeast(minTextWidthPx)
                                    val constraints = Constraints(maxWidth = textWidthPx)

                                    val headerH = textMeasurer.measure(
                                        text = AnnotatedString(headerLine),
                                        style = EInkTypography.caption,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        constraints = constraints,
                                    ).size.height
                                    val titleH = textMeasurer.measure(
                                        text = AnnotatedString(titleText),
                                        style = EInkTypography.rowTitle,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        constraints = constraints,
                                    ).size.height
                                    val metaH = textMeasurer.measure(
                                        text = AnnotatedString(metaLine),
                                        style = EInkTypography.caption,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        constraints = constraints,
                                    ).size.height

                                    val rowBoxPx = maxOf(
                                        minRowHeightPx,
                                        verticalPaddingPx + gapsPx + headerH + titleH + metaH,
                                    )
                                    rowBoxPx + dividerPx
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    ) { pageItems, _, _ ->
                        Column(modifier = Modifier.fillMaxSize()) {
                            pageItems.forEach { indexedEpisode ->
                                val episode = indexedEpisode.value
                                val displayPosition = episode.queuePosition.takeIf { it > 0 } ?: (indexedEpisode.index + 1)
                                QueueEpisodeRow(
                                    episode = episode,
                                    displayPosition = displayPosition,
                                    onClick = { onEpisodeClicked(episode) },
                                )
                                EInkDivider(thickness = 1.dp)
                            }
                        }
                    }
                }
            }

            EInkDivider(thickness = 2.dp)
            PinnedNowPlayingBar(
                episodeTitle = nowPlayingTitle.ifBlank { nowPlaying.title },
                isPlaying = isPlaying,
                onOpenNowPlaying = onOpenNowPlaying,
                onTogglePlayPause = onTogglePlayPause,
            )
        }
    }
}

@Composable
private fun QueueEpisodeRow(
    episode: QueuedEpisodeEntity,
    displayPosition: Int,
    onClick: () -> Unit,
) {
    val colors = EInkTheme.colors
    val podcastLabel = episode.podcastTitle.ifBlank { "Podcast" }
    val headerLine = "$displayPosition. $podcastLabel"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .eInkClickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            BasicText(
                text = headerLine,
                style = EInkTypography.caption.copy(color = colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = episode.title.ifBlank { "Untitled Episode" },
                style = EInkTypography.rowTitle.copy(color = colors.ink),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = EInkFormatters.formatQueueEpisodeMeta(episode),
                style = EInkTypography.caption.copy(color = colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PinnedNowPlayingBar(
    episodeTitle: String,
    isPlaying: Boolean,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .background(colors.background)
            .pointerInput(onOpenNowPlaying) {
                var totalDragY = 0f
                val swipeThresholdPx = 36.dp.toPx()
                detectVerticalDragGestures(
                    onDragStart = { totalDragY = 0f },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        totalDragY += dragAmount
                    },
                    onDragCancel = { totalDragY = 0f },
                    onDragEnd = {
                        if (totalDragY <= -swipeThresholdPx) {
                            onOpenNowPlaying()
                        }
                        totalDragY = 0f
                    },
                )
            }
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
}
