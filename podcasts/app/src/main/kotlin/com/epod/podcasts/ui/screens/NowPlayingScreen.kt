package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkCollapseTitle
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkSeekBar
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkDirectionalSwipe
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.data.AppPreferences
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.NowPlayingTopBarMode
import com.epod.podcasts.ui.components.EInkFormatters
import kotlin.math.abs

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
private fun NowPlayingTransportRow(
    isPlaying: Boolean,
    hasEpisode: Boolean,
    metrics: NowPlayingLayoutMetrics,
    expandedOuterPadDp: Dp,
    onSkipBack15s: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipForward30s: () -> Unit,
) {
    if (!metrics.isCompact) {
        val skipSize = metrics.skipButtonSizeDp.dp
        val skipFontSize = metrics.skipFontSizeSp.sp
        val playSize = metrics.playButtonSizeDp.dp
        val glyphSize = metrics.playGlyphSizeDp.dp
        val spacing = metrics.transportSpacingDp.dp

        Row(
            modifier = Modifier
                .padding(horizontal = expandedOuterPadDp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(spacing, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularSkipTransportButton(
                text = "-15s",
                enabled = hasEpisode,
                onClick = onSkipBack15s,
                size = skipSize,
                fontSize = skipFontSize,
            )

            PlayPauseTransportButton(
                isPlaying = isPlaying,
                enabled = hasEpisode,
                onClick = onTogglePlayPause,
                minHeight = playSize,
                glyphSize = glyphSize,
                shape = CircleShape,
                modifier = Modifier.size(playSize),
            )

            CircularSkipTransportButton(
                text = "+30s",
                enabled = hasEpisode,
                onClick = onSkipForward30s,
                size = skipSize,
                fontSize = skipFontSize,
            )
        }
    } else {
        Row(
            modifier = Modifier
                .padding(horizontal = expandedOuterPadDp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EInkButton(
                text = "-15s",
                onClick = onSkipBack15s,
                enabled = hasEpisode,
                minHeight = 44.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f),
            )

            PlayPauseTransportButton(
                isPlaying = isPlaying,
                enabled = hasEpisode,
                onClick = onTogglePlayPause,
                minHeight = 44.dp,
                glyphSize = 18.dp,
                modifier = Modifier.weight(1f),
            )

            EInkButton(
                text = "+30s",
                onClick = onSkipForward30s,
                enabled = hasEpisode,
                minHeight = 44.dp,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CircularSkipTransportButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    size: Dp,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val fillColor = if (style.isTonal && enabled) colors.surfaceElevated else Color.Transparent
    val textColor = if (enabled) colors.ink else colors.inkDisabled
    val borderWidth = if (enabled) style.controlBorderWidth else 1.dp
    val borderColor = if (enabled) colors.border else colors.borderDisabled

    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(fillColor, CircleShape)
            .border(width = borderWidth, color = borderColor, shape = CircleShape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = text,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = EInkTypography.button.copy(
                color = textColor,
                fontSize = fontSize,
                lineHeight = (fontSize.value + 4f).sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun NowPlayingSeekRow(
    positionMs: Long,
    durationMs: Long,
    leftSlotWidthDp: Dp,
    rightSlotWidthDp: Dp,
    enabled: Boolean,
    onSeekTo: (Long) -> Unit,
    onSeekInteractionChanged: ((Boolean) -> Unit)? = null,
    horizontalPadding: Dp = 8.dp,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val captionStyle = EInkTypography.caption
    val timestampBaseStyle = remember(colors.inkSecondary, captionStyle) {
        captionStyle.copy(
            color = colors.inkSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
        )
    }
    val latestOnSeekInteractionChanged by rememberUpdatedState(onSeekInteractionChanged)
    val pagerLockoutModifier = if (onSeekInteractionChanged != null) {
        Modifier
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    latestOnSeekInteractionChanged?.invoke(true)
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.none { it.pressed }) break
                        }
                    } finally {
                        latestOnSeekInteractionChanged?.invoke(false)
                    }
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) break
                        val delta = change.positionChange()
                        if (!change.isConsumed && abs(delta.x) > abs(delta.y)) {
                            change.consume()
                        }
                    }
                }
            }
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(pagerLockoutModifier)
            .padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        BasicText(
            text = EInkFormatters.formatClockTime(positionMs),
            style = timestampBaseStyle.copy(textAlign = TextAlign.Start),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(leftSlotWidthDp),
        )
        EInkSeekBar(
            positionMs = positionMs,
            durationMs = durationMs,
            onSeekTo = onSeekTo,
            enabled = enabled,
            touchHeight = 26.dp,
            modifier = Modifier.weight(1f),
        )
        BasicText(
            text = EInkFormatters.formatRemainingClockTime(positionMs, durationMs),
            style = timestampBaseStyle.copy(textAlign = TextAlign.End),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(rightSlotWidthDp),
        )
    }
}

@Composable
private fun NowPlayingTopBar(
    mode: NowPlayingTopBarMode,
    playbackSpeed: Float,
    hasEpisode: Boolean,
    horizontalPadding: Dp = 10.dp,
    onOpenQueue: () -> Unit,
    onOpenChapters: () -> Unit,
    onOpenDescription: () -> Unit,
    onSpeedButtonClicked: () -> Unit,
    onSpeedSelected: (Float) -> Unit,
    onMarkPlayedClicked: () -> Unit,
    onConfirmMarkPlayed: () -> Unit,
    onCancelMarkPlayed: () -> Unit,
    enableDiscreteSwipes: Boolean = true,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val barBackground = if (style.isTonal) colors.surface else colors.background
    val shadowTint = colors.shadowTint()
    val barShadowModifier = if (style.barShadowElevation > 0.dp) {
        Modifier
            .zIndex(1f)
            .shadow(
                elevation = style.barShadowElevation,
                shape = RectangleShape,
                clip = false,
                ambientColor = shadowTint,
                spotColor = shadowTint,
            )
    } else {
        Modifier
    }
    val compactLabelStyle = EInkTypography.caption.copy(
        fontWeight = FontWeight.Bold,
        fontFeatureSettings = "tnum",
    )
    val isDefaultMode = mode == NowPlayingTopBarMode.Default
    val fontScale = LocalDensity.current.fontScale
    val safeHorizPad = (horizontalPadding.value.takeIf { it.isFinite() } ?: 10f).coerceAtLeast(0f).dp

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(barShadowModifier)
            .background(barBackground),
    ) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .background(barBackground)
            .then(
                if (enableDiscreteSwipes) {
                    Modifier.eInkDirectionalSwipe(
                        verticalThreshold = 36.dp,
                        onSwipeDown = if (isDefaultMode) onOpenQueue else null,
                        onSwipeLeft = if (isDefaultMode && hasEpisode) onOpenDescription else null,
                        onSwipeRight = if (isDefaultMode && hasEpisode) onOpenChapters else null,
                    )
                } else {
                    Modifier
                },
            ),
    ) {
        val wrapSpeedStrip = shouldWrapSpeedStrip(
            maxWidthDp = maxWidth.value,
            fontScale = fontScale,
        )
        if (mode == NowPlayingTopBarMode.SpeedStrip && wrapSpeedStrip) {
            val presets = AppPreferences.SPEED_PRESETS
            val firstRow = presets.take(3)
            val secondRow = presets.drop(3)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = safeHorizPad, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    firstRow.forEach { preset ->
                        val isSelected = abs(preset - playbackSpeed) < 0.05f
                        EInkButton(
                            text = EInkFormatters.formatPlaybackSpeed(preset),
                            onClick = { onSpeedSelected(preset) },
                            filled = isSelected,
                            minHeight = 32.dp,
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                            textStyle = compactLabelStyle,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    secondRow.forEach { preset ->
                        val isSelected = abs(preset - playbackSpeed) < 0.05f
                        EInkButton(
                            text = EInkFormatters.formatPlaybackSpeed(preset),
                            onClick = { onSpeedSelected(preset) },
                            filled = isSelected,
                            minHeight = 32.dp,
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                            textStyle = compactLabelStyle,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 46.dp)
                    .padding(horizontal = safeHorizPad, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = when (mode) {
                    NowPlayingTopBarMode.Default -> Arrangement.SpaceBetween
                    NowPlayingTopBarMode.SpeedStrip -> Arrangement.spacedBy(6.dp)
                    NowPlayingTopBarMode.ConfirmMarkPlayed -> Arrangement.spacedBy(8.dp)
                },
            ) {
                when (mode) {
                    NowPlayingTopBarMode.Default -> {
                        EInkCollapseTitle(
                            title = "Now Playing",
                            collapseContentDescription = "Collapse Now Playing to Up Next",
                            onCollapse = onOpenQueue,
                            modifier = Modifier.weight(1f),
                        )

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            EInkButton(
                                text = EInkFormatters.formatPlaybackSpeed(playbackSpeed),
                                onClick = onSpeedButtonClicked,
                                enabled = hasEpisode,
                                minHeight = 32.dp,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                contentDescription = "Playback speed ${EInkFormatters.formatPlaybackSpeed(playbackSpeed)}",
                                textStyle = compactLabelStyle,
                            )
                            EInkIconButton(
                                contentDescription = "Mark episode played",
                                onClick = onMarkPlayedClicked,
                                enabled = hasEpisode,
                                buttonSize = 32.dp,
                                modifier = Modifier.size(32.dp),
                            ) { fgColor ->
                                CheckmarkGlyph(
                                    color = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }

                    NowPlayingTopBarMode.SpeedStrip -> {
                        AppPreferences.SPEED_PRESETS.forEach { preset ->
                            val isSelected = abs(preset - playbackSpeed) < 0.05f
                            EInkButton(
                                text = EInkFormatters.formatPlaybackSpeed(preset),
                                onClick = { onSpeedSelected(preset) },
                                filled = isSelected,
                                minHeight = 32.dp,
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                                textStyle = compactLabelStyle,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    NowPlayingTopBarMode.ConfirmMarkPlayed -> {
                        BasicText(
                            text = "Mark Played?",
                            style = EInkTypography.headerTitle.copy(color = colors.ink),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 2.dp),
                        )
                        EInkButton(
                            text = "Yes",
                            onClick = onConfirmMarkPlayed,
                            filled = true,
                            minHeight = 32.dp,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            textStyle = compactLabelStyle,
                            modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                        )
                        EInkButton(
                            text = "No",
                            onClick = onCancelMarkPlayed,
                            filled = false,
                            minHeight = 32.dp,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            textStyle = compactLabelStyle,
                            modifier = Modifier.defaultMinSize(minWidth = 56.dp),
                        )
                    }
                }
            }
        }
    }
    EInkDivider(thickness = style.barDividerWidth)
    }
}

internal fun shouldWrapSpeedStrip(
    maxWidthDp: Float,
    fontScale: Float,
): Boolean {
    val safeWidth = maxWidthDp.takeIf { it.isFinite() && it > 0f } ?: 320f
    val safeScale = (fontScale.takeIf { it.isFinite() } ?: 1f).coerceAtLeast(1f)
    return safeWidth < 360f && safeScale >= 1.4f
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

@Composable
private fun PlayPauseTransportButton(
    isPlaying: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 40.dp,
    glyphSize: Dp = 18.dp,
    shape: Shape = EInkButtonShape,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val fill = if (enabled) colors.accent else Color.Transparent
    val glyphColor = if (enabled) colors.onAccent else colors.inkDisabled
    val borderWidth = if (enabled) style.controlBorderWidth else 1.dp
    val borderColor = if (enabled) colors.accent else colors.borderDisabled
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (style.isTonal && enabled) {
        Modifier.shadow(
            elevation = 3.dp,
            shape = shape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .then(shadowModifier)
            .clip(shape)
            .background(fill, shape)
            .border(width = borderWidth, color = borderColor, shape = shape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = if (isPlaying) "Pause" else "Play",
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        PlayPauseGlyph(
            isPlaying = isPlaying,
            color = glyphColor,
            modifier = Modifier.size(glyphSize),
        )
    }
}

@Composable
internal fun PlayerSheetPagerPill(
    selectedPage: Int,
    hasEpisode: Boolean,
    onSelectChapters: () -> Unit,
    onSelectPlayer: () -> Unit,
    onSelectDetails: () -> Unit,
    modifier: Modifier = Modifier,
    activePositionProvider: (() -> Float)? = null,
    topPaddingDp: Dp = 6.dp,
    bottomPaddingDp: Dp = 14.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val pillShape = RoundedCornerShape(50)
    val pillBackground = if (style.isTonal) colors.surfaceElevated else colors.background
    val pillBorder = if (style.isTonal) colors.border.copy(alpha = 0.65f) else colors.border
    val shadowTint = colors.shadowTint()
    val pillShadowModifier = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = pillShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = topPaddingDp, bottom = bottomPaddingDp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .widthIn(min = 248.dp, max = 276.dp)
                .height(38.dp)
                .then(pillShadowModifier)
                .clip(pillShape)
                .background(pillBackground, pillShape)
                .border(1.dp, pillBorder, pillShape)
                .drawBehind {
                    val trackPadPx = 4.dp.toPx()
                    val innerWidth = (size.width - 2f * trackPadPx).coerceAtLeast(0f)
                    val segmentWidth = innerWidth / 3f
                    val capsuleHeight = (size.height - 2f * trackPadPx).coerceAtLeast(0f)
                    if (segmentWidth > 0f && capsuleHeight > 0f) {
                        val fallbackPos = selectedPage.toFloat().takeIf { it.isFinite() }?.coerceIn(0f, 2f) ?: 1f
                        val activePos = activePositionProvider?.invoke()
                            ?.takeIf { it.isFinite() }
                            ?.coerceIn(0f, 2f)
                            ?: fallbackPos
                        val visualPos = if (layoutDirection == LayoutDirection.Rtl) 2f - activePos else activePos
                        val capsuleLeft = trackPadPx + visualPos * segmentWidth
                        val cornerRadius = CornerRadius(capsuleHeight / 2f, capsuleHeight / 2f)
                        if (style.isTonal) {
                            drawRoundRect(
                                color = colors.accent.copy(alpha = 0.20f),
                                topLeft = Offset(capsuleLeft, trackPadPx),
                                size = Size(segmentWidth, capsuleHeight),
                                cornerRadius = cornerRadius,
                            )
                            val strokeWidthPx = 1.dp.toPx()
                            val halfStroke = strokeWidthPx / 2f
                            drawRoundRect(
                                color = colors.accent.copy(alpha = 0.40f),
                                topLeft = Offset(capsuleLeft + halfStroke, trackPadPx + halfStroke),
                                size = Size(
                                    (segmentWidth - strokeWidthPx).coerceAtLeast(0f),
                                    (capsuleHeight - strokeWidthPx).coerceAtLeast(0f),
                                ),
                                cornerRadius = CornerRadius(
                                    (capsuleHeight / 2f - halfStroke).coerceAtLeast(0f),
                                    (capsuleHeight / 2f - halfStroke).coerceAtLeast(0f),
                                ),
                                style = Stroke(width = strokeWidthPx),
                            )
                        } else {
                            drawRoundRect(
                                color = colors.ink,
                                topLeft = Offset(capsuleLeft, trackPadPx),
                                size = Size(segmentWidth, capsuleHeight),
                                cornerRadius = cornerRadius,
                            )
                        }
                    }
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PagerPillSegment(
                    label = "Chapters",
                    isSelected = selectedPage == PLAYER_PAGE_CHAPTERS,
                    enabled = hasEpisode,
                    contentDescription = "Open Chapters",
                    onClick = onSelectChapters,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                PagerPillSegment(
                    label = "Player",
                    isSelected = selectedPage == PLAYER_PAGE_NOW_PLAYING,
                    enabled = true,
                    contentDescription = "Open Player",
                    onClick = onSelectPlayer,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                PagerPillSegment(
                    label = "Details",
                    isSelected = selectedPage == PLAYER_PAGE_DESCRIPTION,
                    enabled = hasEpisode,
                    contentDescription = "Open Details",
                    onClick = onSelectDetails,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun PagerPillSegment(
    label: String,
    isSelected: Boolean,
    enabled: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val textColor = when {
        !enabled -> colors.inkDisabled
        isSelected && style.isTonal -> colors.ink
        isSelected -> colors.background
        style.isTonal -> colors.inkSecondary
        else -> colors.ink
    }
    val fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
    val textStyle = EInkTypography.caption.copy(
        color = textColor,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = fontWeight,
    )

    Box(
        modifier = modifier
            .eInkClickable(
                enabled = enabled,
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = label,
            style = textStyle,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
