package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.DownloadArrowGlyph
import com.epod.eink.ui.components.PendingCircleGlyph
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.data.db.DownloadStatus
import com.epod.podcasts.data.db.FeedEpisodeEntity
import com.epod.podcasts.data.db.PodcastDetailEpisode
import com.epod.podcasts.data.db.QueuedEpisodeEntity

internal data class EpisodeQueuedDisplayState<T>(
    val effectiveEpisode: T,
    val isNowPlaying: Boolean,
    val isQueued: Boolean,
)

internal inline fun <T> T.applyQueuedOverlay(
    uuid: String,
    nowPlayingUuid: String?,
    queuedByUuid: Map<String, QueuedEpisodeEntity>,
    overlay: T.(QueuedEpisodeEntity) -> T,
): EpisodeQueuedDisplayState<T> {
    val isNowPlaying = nowPlayingUuid == uuid
    val queuedMatch = queuedByUuid[uuid]?.takeIf { !isNowPlaying }
    return EpisodeQueuedDisplayState(
        effectiveEpisode = if (queuedMatch != null) overlay(queuedMatch) else this,
        isNowPlaying = isNowPlaying,
        isQueued = queuedMatch != null,
    )
}

internal fun FeedEpisodeEntity.withQueuedOverlay(
    nowPlayingUuid: String?,
    queuedByUuid: Map<String, QueuedEpisodeEntity>,
): EpisodeQueuedDisplayState<FeedEpisodeEntity> = applyQueuedOverlay(
    uuid = uuid,
    nowPlayingUuid = nowPlayingUuid,
    queuedByUuid = queuedByUuid,
) { queuedMatch ->
    copy(
        playedUpToMs = queuedMatch.playedUpToMs,
        durationSec = queuedMatch.durationSec.takeIf { it > 0L } ?: durationSec,
        playingStatus = queuedMatch.playingStatus,
    )
}

internal fun PodcastDetailEpisode.withQueuedOverlay(
    nowPlayingUuid: String?,
    queuedByUuid: Map<String, QueuedEpisodeEntity>,
): EpisodeQueuedDisplayState<PodcastDetailEpisode> = applyQueuedOverlay(
    uuid = uuid,
    nowPlayingUuid = nowPlayingUuid,
    queuedByUuid = queuedByUuid,
) { queuedMatch ->
    copy(
        playedUpToMs = queuedMatch.playedUpToMs,
        durationSec = queuedMatch.durationSec.takeIf { it > 0L } ?: durationSec,
        playingStatus = queuedMatch.playingStatus,
    )
}

@Composable
internal fun CenteredBodyMessage(text: String) {
    val colors = EInkTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = EInkTypography.body.copy(
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

@Composable
internal fun QueueEpisodeRow(
    episode: QueuedEpisodeEntity,
    displayPosition: Int,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
    dragHandleContent: (@Composable () -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val podcastLabel = episode.podcastTitle.ifBlank { "Podcast" }
    val sourceLine = "$displayPosition. $podcastLabel"

    Box(
        modifier = modifier
            .padding(
                start = horizontalPadding,
                end = if (dragHandleContent != null) (horizontalPadding - 4.dp).coerceAtLeast(4.dp) else horizontalPadding,
                top = verticalPadding,
                bottom = verticalPadding,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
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
            dragHandleContent?.invoke()
        }
    }
}

@Composable
internal fun PodcastDetailEpisodeRow(
    episode: PodcastDetailEpisode,
    nowEpochMs: Long,
    isNowPlaying: Boolean,
    isQueued: Boolean,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
) {
    val colors = EInkTheme.colors
    val metaText = EInkFormatters.formatPodcastDetailEpisodeMeta(
        episode = episode,
        nowEpochMs = nowEpochMs,
        isNowPlaying = isNowPlaying,
        isQueued = isQueued,
    )
    Box(
        modifier = modifier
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
            BasicText(
                text = metaText,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun FeedEpisodeRow(
    episode: FeedEpisodeEntity,
    nowEpochMs: Long,
    isNowPlaying: Boolean,
    isQueued: Boolean,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
    nonEInkMode: Boolean = false,
    cachedThumbnailLookup: (String) -> Bitmap? = { null },
    thumbnailLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
    artworkVersion: Long = 0L,
) {
    val colors = EInkTheme.colors
    val podcastLabel = episode.podcastTitle.ifBlank { "Podcast" }
    val metaText = EInkFormatters.formatFeedEpisodeMeta(
        episode = episode,
        nowEpochMs = nowEpochMs,
        isNowPlaying = isNowPlaying,
        isQueued = isQueued,
    )
    val metaStyle = EInkTypography.caption.copy(
        color = colors.inkSecondary,
        fontFeatureSettings = "tnum",
    )

    Box(
        modifier = modifier
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        if (nonEInkMode) {
            Row(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PodcastCoverThumbnail(
                    podcastUuid = episode.podcastUuid,
                    podcastTitle = podcastLabel,
                    fallbackUrl = episode.artworkUrl,
                    nonEInkMode = true,
                    cachedThumbnailLookup = cachedThumbnailLookup,
                    thumbnailLoader = thumbnailLoader,
                    cornerRadius = 6.dp,
                    artworkVersion = artworkVersion,
                    modifier = Modifier
                        .size(44.dp)
                        .testTag("feed_episode_artwork_${episode.uuid}"),
                )
                FeedEpisodeTextColumn(
                    episodeTitle = episode.title,
                    titleMaxLines = titleMaxLines,
                    rowGap = rowGap,
                    podcastLabel = podcastLabel,
                    metaText = metaText,
                    metaStyle = metaStyle,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            FeedEpisodeTextColumn(
                episodeTitle = episode.title,
                titleMaxLines = titleMaxLines,
                rowGap = rowGap,
                podcastLabel = podcastLabel,
                metaText = metaText,
                metaStyle = metaStyle,
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun FeedEpisodeTextColumn(
    episodeTitle: String,
    titleMaxLines: Int,
    rowGap: Dp,
    podcastLabel: String,
    metaText: String,
    metaStyle: TextStyle,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
    ) {
        BasicText(
            text = episodeTitle.ifBlank { "Untitled Episode" },
            style = EInkTypography.rowTitle.copy(color = colors.ink),
            maxLines = titleMaxLines,
            overflow = TextOverflow.Ellipsis,
        )
        SourceAndMetaRow(
            source = podcastLabel,
            meta = metaText,
            style = metaStyle,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun SourceAndMetaRow(
    source: String,
    meta: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val gapPx = with(LocalDensity.current) { 8.dp.roundToPx() }
    Layout(
        modifier = modifier,
        content = {
            BasicText(
                text = source,
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = meta,
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    ) { measurables, constraints ->
        val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        val sourceMeasurable = measurables[0]
        val detailMeasurable = measurables[1]
        val detailMaxWidth = if (maxWidth == Int.MAX_VALUE) {
            Int.MAX_VALUE
        } else {
            val desiredSource = sourceMeasurable.maxIntrinsicWidth(constraints.maxHeight)
            val desiredDetail = detailMeasurable.maxIntrinsicWidth(constraints.maxHeight)
            if (desiredSource.toLong() + gapPx.toLong() + desiredDetail.toLong() <= maxWidth.toLong()) {
                (maxWidth - gapPx).coerceAtLeast(0)
            } else {
                val minSourceShare = minOf(desiredSource, (maxWidth * 0.42f).toInt())
                (maxWidth - minSourceShare - gapPx).coerceAtLeast(0)
            }
        }
        val detailPlaceable = detailMeasurable.measure(
            constraints.copy(minWidth = 0, maxWidth = detailMaxWidth),
        )
        val sourceMaxWidth = if (maxWidth == Int.MAX_VALUE) {
            Int.MAX_VALUE
        } else {
            (maxWidth - detailPlaceable.width - gapPx).coerceAtLeast(0)
        }
        val sourcePlaceable = sourceMeasurable.measure(
            constraints.copy(minWidth = 0, maxWidth = sourceMaxWidth),
        )
        val width = if (maxWidth == Int.MAX_VALUE) {
            (sourcePlaceable.width + gapPx + detailPlaceable.width).coerceAtLeast(constraints.minWidth)
        } else {
            maxWidth.coerceIn(constraints.minWidth, maxWidth)
        }
        val height = maxOf(sourcePlaceable.height, detailPlaceable.height).coerceIn(
            constraints.minHeight,
            constraints.maxHeight,
        )
        layout(width, height) {
            sourcePlaceable.placeRelative(0, (height - sourcePlaceable.height) / 2)
            val detailX = (width - detailPlaceable.width).coerceAtLeast(sourcePlaceable.width + gapPx)
            detailPlaceable.placeRelative(detailX, (height - detailPlaceable.height) / 2)
        }
    }
}
