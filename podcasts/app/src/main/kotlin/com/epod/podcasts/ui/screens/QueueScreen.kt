package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.SyncStatus
import com.epod.podcasts.ui.components.EInkButton
import com.epod.podcasts.ui.components.EInkDivider
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.components.EInkPagedContainer
import com.epod.podcasts.ui.components.EInkTopBar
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
    val fontScale = LocalDensity.current.fontScale
    var currentPage by remember { mutableIntStateOf(0) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkTopBar(
            leftContent = {
                BasicText(
                    text = "UP NEXT (${queue.size})",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                )
            },
            rightContent = {
                val syncIcon = if (syncStatus is SyncStatus.Syncing) "…" else "↻"
                EInkButton(
                    text = syncIcon,
                    onClick = onSyncNow,
                    minHeight = 48.dp,
                    borderWidth = 1.5.dp,
                    contentDescription = "Sync queue",
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp),
                )
                EInkButton(
                    text = "⚙",
                    onClick = onOpenSettings,
                    minHeight = 48.dp,
                    borderWidth = 1.5.dp,
                    contentDescription = "Settings",
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp),
                )
            },
        )

        if (queue.isEmpty()) {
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
                    )
                }
            }
        } else {
            EInkPagedContainer(
                currentPage = currentPage,
                onPageChange = { currentPage = it },
                paginate = { _, availableHeight ->
                    val rowsPerPage = EInkFormatters.calculateQueueRowsPerPage(
                        availableHeightDp = availableHeight.value,
                        fontScale = fontScale,
                    )
                    queue.chunked(rowsPerPage)
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { pageItems, _, _ ->
                Column(modifier = Modifier.fillMaxSize()) {
                    pageItems.forEach { episode ->
                        QueueEpisodeRow(
                            episode = episode,
                            onClick = { onEpisodeClicked(episode) },
                        )
                        EInkDivider(thickness = 1.dp)
                    }
                }
            }

            val nowPlaying = queue.first()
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
    onClick: () -> Unit,
) {
    val colors = EInkTheme.colors
    val isNowPlayingRow = episode.queuePosition == 0
    val podcastLabel = episode.podcastTitle.ifBlank { "Podcast" }
    val headerLine = if (isNowPlayingRow) {
        "▶ Now · $podcastLabel"
    } else {
        "${episode.queuePosition}. $podcastLabel"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .eInkClickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isNowPlayingRow) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .fillMaxHeight()
                    .background(colors.ink),
            )
            Spacer(modifier = Modifier.width(10.dp))
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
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
            .defaultMinSize(minHeight = 60.dp)
            .background(colors.background)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 48.dp)
                .eInkClickable(onClick = onOpenNowPlaying),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicText(
                text = "Now: $episodeTitle",
                style = EInkTypography.rowTitle.copy(color = colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Box(
            modifier = Modifier
                .size(width = 52.dp, height = 48.dp)
                .background(colors.ink)
                .border(width = 2.dp, color = colors.ink)
                .eInkClickable(
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    onClick = onTogglePlayPause,
                ),
            contentAlignment = Alignment.Center,
        ) {
            PlayPauseGlyph(
                isPlaying = isPlaying,
                color = colors.background,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
