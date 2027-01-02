package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkDirectionalSwipe
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.NowPlayingTopBarMode
import com.epod.podcasts.ui.components.EInkFormatters

@Composable
fun NowPlayingScreen(
    playbackState: PlaybackState,
    nowPlayingEpisode: QueuedEpisodeEntity?,
    chapters: List<ChapterEntity>,
    playbackSpeed: Float,
    topBarMode: NowPlayingTopBarMode,
    artworkBitmap: Bitmap?,
    onOpenQueue: () -> Unit,
    onOpenChapters: () -> Unit,
    onOpenDescription: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipBack15s: () -> Unit,
    onSkipForward30s: () -> Unit,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSpeedButtonClicked: () -> Unit,
    onSpeedSelected: (Float) -> Unit,
    onMarkPlayedClicked: () -> Unit,
    onConfirmMarkPlayed: () -> Unit,
    onCancelMarkPlayed: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    enableDiscreteSwipes: Boolean = !LocalEInkAnimationsEnabled.current,
    onSeekInteractionChanged: ((Boolean) -> Unit)? = null,
    showBottomPagerFooter: Boolean = true,
) {
    val colors = EInkTheme.colors

    val episodeTitle = playbackState.episodeTitle
        .ifBlank { nowPlayingEpisode?.title.orEmpty() }
        .ifBlank { "No Episode Selected" }
    val podcastTitle = playbackState.podcastTitle
        .ifBlank { nowPlayingEpisode?.podcastTitle.orEmpty() }
        .ifBlank { "UP NEXT" }
    val durationMs = playbackState.durationMs.takeIf { it > 0L }
        ?: ((nowPlayingEpisode?.durationSec ?: 0L) * 1000L)
    val positionMs = playbackState.positionMs.coerceAtLeast(0L)
    val hasEpisode = (playbackState.episodeUuid ?: nowPlayingEpisode?.uuid) != null
    val imageBitmap = remember(artworkBitmap) { artworkBitmap?.asImageBitmap() }

    val hasChapters = chapters.isNotEmpty()
    val activeChapterIdx = if (hasChapters) {
        ChapterExtractor.activeChapterIndexAt(chapters, positionMs)
    } else {
        -1
    }
    val displayTitle = if (hasChapters) {
        chapters.getOrNull(activeChapterIdx)?.title ?: episodeTitle
    } else {
        episodeTitle
    }
    val canPrevChapter = hasChapters && ChapterExtractor.previousChapterTargetMs(chapters, positionMs) != null
    val canNextChapter = hasChapters && ChapterExtractor.nextChapterStartMs(chapters, positionMs) != null

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val expandedOuterPadDp = screenPadding.expandedOuterHorizontalDp
        val isTonal = EInkTheme.style.isTonal
        val metrics = remember(maxWidth, maxHeight, isTonal) {
            computeNowPlayingLayoutMetrics(
                viewportWidthDp = maxWidth.value,
                viewportHeightDp = maxHeight.value,
                isTonal = isTonal,
            )
        }

        Column(modifier = Modifier.fillMaxSize()) {
            NowPlayingTopBar(
                mode = topBarMode,
                playbackSpeed = playbackSpeed,
                hasEpisode = hasEpisode,
                horizontalPadding = topBarHorizPadDp,
                onOpenQueue = onOpenQueue,
                onOpenChapters = onOpenChapters,
                onOpenDescription = onOpenDescription,
                onSpeedButtonClicked = onSpeedButtonClicked,
                onSpeedSelected = onSpeedSelected,
                onMarkPlayedClicked = onMarkPlayedClicked,
                onConfirmMarkPlayed = onConfirmMarkPlayed,
                onCancelMarkPlayed = onCancelMarkPlayed,
                enableDiscreteSwipes = enableDiscreteSwipes,
            )

            val statusOverride = when {
                !playbackState.errorMessage.isNullOrBlank() -> playbackState.errorMessage
                playbackState.isBuffering -> "BUFFERING…"
                else -> null
            }

            val density = LocalDensity.current
            val textMeasurer = rememberTextMeasurer(cacheSize = 8)
            val tier = EInkFormatters.timestampDurationTier(durationMs = durationMs, positionMs = positionMs)
            val (leftTemplates, rightTemplates) = remember(tier) {
                EInkFormatters.timestampTemplatesForTier(tier)
            }
            val captionMeasureBaseStyle = EInkTypography.caption
            val referenceMeasureStyle = remember(captionMeasureBaseStyle) {
                captionMeasureBaseStyle.copy(
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontFeatureSettings = "tnum",
                )
            }
            val (leftSlotWidthDp, rightSlotWidthDp) = remember(
                textMeasurer,
                leftTemplates,
                rightTemplates,
                referenceMeasureStyle,
                density.density,
                density.fontScale,
            ) {
                val leftMaxPx = leftTemplates.maxOf { template ->
                    textMeasurer.measure(template, style = referenceMeasureStyle, maxLines = 1, softWrap = false).size.width
                }
                val rightMaxPx = rightTemplates.maxOf { template ->
                    textMeasurer.measure(template, style = referenceMeasureStyle, maxLines = 1, softWrap = false).size.width
                }
                with(density) { (leftMaxPx.toDp() + 1.dp) to (rightMaxPx.toDp() + 1.dp) }
            }

            // Main non-scrolling artwork + metadata + playback controls
            if (metrics.isCompact) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    ArtworkAndMetadataSection(
                        podcastTitle = podcastTitle,
                        displayTitle = displayTitle,
                        statusOverride = statusOverride,
                        isErrorStatus = !playbackState.errorMessage.isNullOrBlank(),
                        hasChapters = hasChapters,
                        canPrevChapter = canPrevChapter,
                        canNextChapter = canNextChapter,
                        imageBitmap = imageBitmap,
                        hasEpisode = hasEpisode,
                        metrics = metrics,
                        expandedOuterPadDp = expandedOuterPadDp,
                        onOpenQueue = onOpenQueue,
                        onOpenChapters = onOpenChapters,
                        onOpenDescription = onOpenDescription,
                        onPreviousChapter = onPreviousChapter,
                        onNextChapter = onNextChapter,
                        enableDiscreteSwipes = enableDiscreteSwipes,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )

                    // 1. Inline Playback Bar: isolated composable so 5s ticks skip artwork, metadata, and transport rows
                    NowPlayingSeekRow(
                        positionMs = positionMs,
                        durationMs = durationMs,
                        leftSlotWidthDp = leftSlotWidthDp,
                        rightSlotWidthDp = rightSlotWidthDp,
                        enabled = hasEpisode && durationMs > 0L,
                        onSeekTo = onSeekTo,
                        onSeekInteractionChanged = onSeekInteractionChanged,
                        horizontalPadding = 8.dp,
                        modifier = Modifier
                            .padding(horizontal = expandedOuterPadDp)
                            .widthIn(max = 520.dp),
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // 2. Primary Transport Row (-15s, Play/Pause, +30s) with bottom breathing room
                    NowPlayingTransportRow(
                        isPlaying = playbackState.isPlaying || playbackState.isBuffering,
                        hasEpisode = hasEpisode,
                        metrics = metrics,
                        expandedOuterPadDp = expandedOuterPadDp,
                        onSkipBack15s = onSkipBack15s,
                        onTogglePlayPause = onTogglePlayPause,
                        onSkipForward30s = onSkipForward30s,
                    )

                    Spacer(modifier = Modifier.height(10.dp))
                }
            } else {
                ExpandedNowPlayingBody(
                    podcastTitle = podcastTitle,
                    displayTitle = displayTitle,
                    statusOverride = statusOverride,
                    isErrorStatus = !playbackState.errorMessage.isNullOrBlank(),
                    hasChapters = hasChapters,
                    canPrevChapter = canPrevChapter,
                    canNextChapter = canNextChapter,
                    imageBitmap = imageBitmap,
                    hasEpisode = hasEpisode,
                    isPlaying = playbackState.isPlaying || playbackState.isBuffering,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    leftSlotWidthDp = leftSlotWidthDp,
                    rightSlotWidthDp = rightSlotWidthDp,
                    metrics = metrics,
                    expandedOuterPadDp = expandedOuterPadDp,
                    onOpenQueue = onOpenQueue,
                    onOpenChapters = onOpenChapters,
                    onOpenDescription = onOpenDescription,
                    onPreviousChapter = onPreviousChapter,
                    onNextChapter = onNextChapter,
                    onSeekTo = onSeekTo,
                    onSeekInteractionChanged = onSeekInteractionChanged,
                    onSkipBack15s = onSkipBack15s,
                    onTogglePlayPause = onTogglePlayPause,
                    onSkipForward30s = onSkipForward30s,
                    enableDiscreteSwipes = enableDiscreteSwipes,
                    showBottomPagerFooter = showBottomPagerFooter,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
            }
        }
    }
}

@Immutable
internal data class NowPlayingLayoutMetrics(
    val isCompact: Boolean,
    val heightT: Float,
    val skipButtonSizeDp: Float,
    val playButtonSizeDp: Float,
    val playGlyphSizeDp: Float,
    val skipFontSizeSp: Float,
    val transportSpacingDp: Float,
    val seekToTransportGapDp: Float,
    val titleFontSizeSp: Float,
    val titleLineHeightSp: Float,
    val artToMetaGapDp: Float,
    val maxArtSideDp: Float,
    val bottomFooterPaddingDp: Float,
    val sideInsetDp: Float,
    val seekHorizontalPaddingDp: Float,
)

internal fun computeNowPlayingLayoutMetrics(
    viewportWidthDp: Float,
    viewportHeightDp: Float,
    isTonal: Boolean = true,
): NowPlayingLayoutMetrics {
    val safeW = viewportWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeH = viewportHeightDp.takeIf { it.isFinite() && it > 0f } ?: 533f
    val isCompact = if (isTonal) safeW < 336f else safeW < 380f || safeH < 680f
    val heightT = if (isCompact) {
        0f
    } else {
        ((safeH - 650f) / (860f - 650f)).coerceIn(0f, 1f)
    }
    return NowPlayingLayoutMetrics(
        isCompact = isCompact,
        heightT = heightT,
        skipButtonSizeDp = lerpMetric(64f, 72f, heightT),
        playButtonSizeDp = lerpMetric(74f, 84f, heightT),
        playGlyphSizeDp = lerpMetric(26f, 30f, heightT),
        skipFontSizeSp = lerpMetric(14f, 15f, heightT),
        transportSpacingDp = lerpMetric(20f, 24f, heightT),
        seekToTransportGapDp = lerpMetric(16f, 26f, heightT),
        titleFontSizeSp = lerpMetric(18f, 20f, heightT),
        titleLineHeightSp = lerpMetric(23f, 25f, heightT),
        artToMetaGapDp = lerpMetric(16f, 28f, heightT),
        maxArtSideDp = lerpMetric(324f, 372f, heightT),
        bottomFooterPaddingDp = lerpMetric(14f, 20f, heightT),
        sideInsetDp = 20f,
        seekHorizontalPaddingDp = 18f,
    )
}

private fun lerpMetric(start: Float, stop: Float, fraction: Float): Float =
    start + (stop - start) * fraction

@Composable
private fun ExpandedNowPlayingBody(
    podcastTitle: String,
    displayTitle: String,
    statusOverride: String?,
    isErrorStatus: Boolean,
    hasChapters: Boolean,
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    imageBitmap: ImageBitmap?,
    hasEpisode: Boolean,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    leftSlotWidthDp: Dp,
    rightSlotWidthDp: Dp,
    metrics: NowPlayingLayoutMetrics,
    expandedOuterPadDp: Dp,
    onOpenQueue: () -> Unit,
    onOpenChapters: () -> Unit,
    onOpenDescription: () -> Unit,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekInteractionChanged: ((Boolean) -> Unit)?,
    onSkipBack15s: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipForward30s: () -> Unit,
    enableDiscreteSwipes: Boolean,
    showBottomPagerFooter: Boolean,
    modifier: Modifier = Modifier,
) {
    Layout(
        modifier = modifier,
        content = {
            // Child 0: Artwork + Metadata with swipe gesture zone
            ArtworkAndMetadataSection(
                podcastTitle = podcastTitle,
                displayTitle = displayTitle,
                statusOverride = statusOverride,
                isErrorStatus = isErrorStatus,
                hasChapters = hasChapters,
                canPrevChapter = canPrevChapter,
                canNextChapter = canNextChapter,
                imageBitmap = imageBitmap,
                hasEpisode = hasEpisode,
                metrics = metrics,
                expandedOuterPadDp = expandedOuterPadDp,
                onOpenQueue = onOpenQueue,
                onOpenChapters = onOpenChapters,
                onOpenDescription = onOpenDescription,
                onPreviousChapter = onPreviousChapter,
                onNextChapter = onNextChapter,
                enableDiscreteSwipes = enableDiscreteSwipes,
                modifier = Modifier.fillMaxWidth(),
            )

            // Child 1: Isolated Seek Row (5s position ticks recompose only this child)
            NowPlayingSeekRow(
                positionMs = positionMs,
                durationMs = durationMs,
                leftSlotWidthDp = leftSlotWidthDp,
                rightSlotWidthDp = rightSlotWidthDp,
                enabled = hasEpisode && durationMs > 0L,
                onSeekTo = onSeekTo,
                onSeekInteractionChanged = onSeekInteractionChanged,
                horizontalPadding = metrics.seekHorizontalPaddingDp.dp,
                modifier = Modifier
                    .padding(horizontal = expandedOuterPadDp)
                    .widthIn(max = 520.dp),
            )

            // Child 2: Circular Transport Row
            NowPlayingTransportRow(
                isPlaying = isPlaying,
                hasEpisode = hasEpisode,
                metrics = metrics,
                expandedOuterPadDp = expandedOuterPadDp,
                onSkipBack15s = onSkipBack15s,
                onTogglePlayPause = onTogglePlayPause,
                onSkipForward30s = onSkipForward30s,
            )

            // Child 3: Optional Bottom Pager Footer (omitted when PodcastPlayerSheet pins PlayerSheetPagerPill below HorizontalPager)
            if (showBottomPagerFooter) {
                PlayerSheetPagerPill(
                    selectedPage = PLAYER_PAGE_NOW_PLAYING,
                    hasEpisode = hasEpisode,
                    onSelectChapters = onOpenChapters,
                    onSelectPlayer = {},
                    onSelectDetails = onOpenDescription,
                    bottomPaddingDp = metrics.bottomFooterPaddingDp.dp,
                    modifier = Modifier
                        .padding(horizontal = expandedOuterPadDp)
                        .widthIn(max = 520.dp),
                )
            }
        },
    ) { measurables, constraints ->
        val totalW = constraints.maxWidth
        val availableBodyH = constraints.maxHeight
        val childConstraints = constraints.copy(minWidth = 0, maxWidth = totalW, minHeight = 0, maxHeight = availableBodyH)

        val seekPlaceable = measurables[1].measure(childConstraints)
        val transportPlaceable = measurables[2].measure(childConstraints)
        val footerPlaceable = measurables.getOrNull(3)?.measure(childConstraints)

        val seekToTransportGapPx = metrics.seekToTransportGapDp.dp.roundToPx()
        val controlsH = seekPlaceable.height + seekToTransportGapPx + transportPlaceable.height
        val footerH = footerPlaceable?.height ?: 0
        val minSlackPx = minOf(36.dp.roundToPx(), (availableBodyH - controlsH - footerH).coerceAtLeast(0) / 4)
        val maxArtMetaH = (availableBodyH - controlsH - footerH - minSlackPx).coerceAtLeast(0)

        val artMetaPlaceable = measurables[0].measure(
            constraints.copy(minWidth = totalW, maxWidth = totalW, minHeight = 0, maxHeight = maxArtMetaH),
        )

        val slack = (availableBodyH - artMetaPlaceable.height - controlsH - footerH).coerceAtLeast(0)
        val topGap = (slack * 0.30f).toInt()
        val midGap = (slack * 0.37f).toInt()
        val bottomGap = (slack - topGap - midGap).coerceAtLeast(0)

        val artMetaY = topGap
        val seekY = artMetaY + artMetaPlaceable.height + midGap
        val transportY = seekY + seekPlaceable.height + seekToTransportGapPx
        val footerY = transportY + transportPlaceable.height + bottomGap

        layout(totalW, availableBodyH) {
            artMetaPlaceable.placeRelative(0, artMetaY)
            seekPlaceable.placeRelative((totalW - seekPlaceable.width) / 2, seekY)
            transportPlaceable.placeRelative((totalW - transportPlaceable.width) / 2, transportY)
            footerPlaceable?.placeRelative((totalW - footerPlaceable.width) / 2, footerY)
        }
    }
}

@Composable
private fun ArtworkAndMetadataSection(
    podcastTitle: String,
    displayTitle: String,
    statusOverride: String?,
    isErrorStatus: Boolean,
    hasChapters: Boolean,
    canPrevChapter: Boolean,
    canNextChapter: Boolean,
    imageBitmap: ImageBitmap?,
    hasEpisode: Boolean,
    metrics: NowPlayingLayoutMetrics,
    expandedOuterPadDp: Dp = 0.dp,
    onOpenQueue: () -> Unit,
    onOpenChapters: () -> Unit,
    onOpenDescription: () -> Unit,
    onPreviousChapter: () -> Unit,
    onNextChapter: () -> Unit,
    enableDiscreteSwipes: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val safeExpandedOuterPadDp = (expandedOuterPadDp.value.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f).dp
    val isWideScreen = !metrics.isCompact
    val useRoundedArtwork = isWideScreen && style.isTonal

    // Instant E-Ink gesture zone: down -> Queue, right -> Chapters (left pane), left -> Description (right pane)
    Layout(
        modifier = modifier.then(
            if (enableDiscreteSwipes) {
                Modifier.eInkDirectionalSwipe(
                    onSwipeDown = onOpenQueue,
                    onSwipeLeft = if (hasEpisode) onOpenDescription else null,
                    onSwipeRight = if (hasEpisode) onOpenChapters else null,
                )
            } else {
                Modifier
            },
        ),
        content = {
            // Child 0: Metadata block (eyebrow + 1-2 line episode title or active chapter title with chevrons)
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .padding(horizontal = safeExpandedOuterPadDp)
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    BasicText(
                        text = statusOverride ?: podcastTitle.uppercase(),
                        style = EInkTypography.sectionLabel.copy(
                            color = if (isErrorStatus) colors.danger else colors.inkSecondary,
                            lineHeight = 15.sp,
                            textAlign = TextAlign.Center,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                    )
                    Spacer(modifier = Modifier.height(if (isWideScreen) 4.dp else 2.dp))
                    val titleStyle = if (isWideScreen) {
                        EInkTypography.rowTitle.copy(
                            color = colors.ink,
                            fontSize = metrics.titleFontSizeSp.sp,
                            lineHeight = metrics.titleLineHeightSp.sp,
                            textAlign = TextAlign.Center,
                        )
                    } else {
                        EInkTypography.rowTitle.copy(
                            color = colors.ink,
                            textAlign = TextAlign.Center,
                        )
                    }
                    if (hasChapters) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .then(
                                        if (canPrevChapter) {
                                            Modifier.eInkClickable(
                                                contentDescription = "Previous chapter",
                                                onClick = onPreviousChapter,
                                            )
                                        } else {
                                            Modifier
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (canPrevChapter) {
                                    ChevronGlyph(
                                        color = colors.ink,
                                        directionLeft = true,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }

                            BasicText(
                                text = displayTitle,
                                style = titleStyle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 4.dp),
                            )

                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .then(
                                        if (canNextChapter) {
                                            Modifier.eInkClickable(
                                                contentDescription = "Next chapter",
                                                onClick = onNextChapter,
                                            )
                                        } else {
                                            Modifier
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (canNextChapter) {
                                    ChevronGlyph(
                                        color = colors.ink,
                                        directionLeft = false,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        BasicText(
                            text = displayTitle,
                            style = titleStyle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                        )
                    }
                }
            }

            // Child 1: 1:1 Artwork surface (never cropped, never inverted in Night Mode)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (useRoundedArtwork) Modifier.clip(RoundedCornerShape(9.dp)) else Modifier)
                    .background(if (imageBitmap != null) colors.background else colors.surface),
                contentAlignment = Alignment.Center,
            ) {
                if (imageBitmap != null) {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = podcastTitle,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    BasicText(
                        text = EInkFormatters.podcastMonogram(podcastTitle),
                        style = EInkTypography.heroTitle.copy(color = colors.ink),
                        maxLines = 1,
                    )
                }
            }

            // Child 2: Bottom divider (edge-to-edge)
            Box(modifier = Modifier.background(colors.divider))
            // Child 3: 4-sided frame (inset)
            Box(
                modifier = Modifier
                    .then(if (useRoundedArtwork) Modifier.clip(RoundedCornerShape(10.dp)) else Modifier)
                    .background(colors.border),
            )
        },
    ) { measurables, constraints ->
        val totalW = constraints.maxWidth
        val totalH = constraints.maxHeight

        val metaPlaceable = measurables[0].measure(
            constraints.copy(minWidth = totalW, maxWidth = totalW, minHeight = 0),
        )
        val remainingForArt = (totalH - metaPlaceable.height).coerceAtLeast(0)

        val maxArtSidePx = minOf(totalW, 480.dp.roundToPx())
        val strokePx = style.barDividerWidth.roundToPx().coerceAtLeast(1)
        val isEdgeToEdge = !isWideScreen && totalW <= maxArtSidePx && remainingForArt >= totalW + strokePx

        if (isEdgeToEdge) {
            val artPlaceable = measurables[1].measure(Constraints.fixed(totalW, totalW))
            val dividerPlaceable = measurables[2].measure(Constraints.fixed(totalW, strokePx))
            val usedArtH = totalW + strokePx
            val extraMetaSpace = (remainingForArt - usedArtH).coerceAtLeast(0)
            val metaY = usedArtH + extraMetaSpace / 2

            layout(totalW, totalH) {
                artPlaceable.placeRelative(0, 0)
                dividerPlaceable.placeRelative(0, totalW)
                metaPlaceable.placeRelative(0, metaY)
            }
        } else {
            val artToMetaGapPx = metrics.artToMetaGapDp.dp.roundToPx()
            val outerSide = if (isWideScreen) {
                val sideInsetPx = metrics.sideInsetDp.dp.roundToPx() + safeExpandedOuterPadDp.roundToPx()
                minOf(
                    (totalW - sideInsetPx * 2).coerceAtLeast(0),
                    metrics.maxArtSideDp.dp.roundToPx(),
                    (remainingForArt - artToMetaGapPx).coerceAtLeast(0),
                )
            } else {
                val insetPadPx = 4.dp.roundToPx()
                minOf(
                    maxArtSidePx,
                    (remainingForArt - insetPadPx * 2).coerceAtLeast(0),
                )
            }
            val innerSide = (outerSide - strokePx * 2).coerceAtLeast(0)
            val framePlaceable = measurables[3].measure(Constraints.fixed(outerSide, outerSide))
            val artPlaceable = measurables[1].measure(Constraints.fixed(innerSide, innerSide))

            val spareH = (totalH - outerSide - metaPlaceable.height).coerceAtLeast(0)
            val artX = (totalW - outerSide) / 2
            val artY: Int
            val metaY: Int
            val layoutH: Int
            if (isWideScreen) {
                artY = 0
                metaY = outerSide + artToMetaGapPx
                layoutH = (metaY + metaPlaceable.height).coerceAtMost(totalH)
            } else {
                artY = (spareH * 0.4f).toInt()
                metaY = artY + outerSide + ((spareH - artY) / 2)
                layoutH = totalH
            }

            layout(totalW, layoutH) {
                if (outerSide > 0) {
                    framePlaceable.placeRelative(artX, artY)
                }
                if (innerSide > 0) {
                    artPlaceable.placeRelative(artX + strokePx, artY + strokePx)
                }
                metaPlaceable.placeRelative(0, metaY)
            }
        }
    }
}
