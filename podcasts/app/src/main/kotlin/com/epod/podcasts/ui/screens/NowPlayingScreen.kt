package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
                    modifier = Modifier
                        .padding(horizontal = expandedOuterPadDp)
                        .widthIn(max = 520.dp),
                )

                Spacer(modifier = Modifier.height(8.dp))

                // 2. Primary Transport Row (-15s, Play/Pause, +30s) with bottom breathing room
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
                        isPlaying = playbackState.isPlaying || playbackState.isBuffering,
                        enabled = hasEpisode,
                        onClick = onTogglePlayPause,
                        minHeight = 44.dp,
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

                Spacer(modifier = Modifier.height(10.dp))
            }
        }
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
            .padding(horizontal = 8.dp),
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
    val compactLabelStyle = EInkTypography.caption.copy(
        fontWeight = FontWeight.Bold,
        fontFeatureSettings = "tnum",
    )
    val isDefaultMode = mode == NowPlayingTopBarMode.Default
    val fontScale = LocalDensity.current.fontScale
    val safeHorizPad = (horizontalPadding.value.takeIf { it.isFinite() } ?: 10f).coerceAtLeast(0f).dp

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.background)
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
    EInkDivider(thickness = EInkTheme.style.barDividerWidth)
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
                    Spacer(modifier = Modifier.height(2.dp))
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
                                style = EInkTypography.rowTitle.copy(
                                    color = colors.ink,
                                    textAlign = TextAlign.Center,
                                ),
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
                            style = EInkTypography.rowTitle.copy(
                                color = colors.ink,
                                textAlign = TextAlign.Center,
                            ),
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
            Box(modifier = Modifier.background(colors.border))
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
        val isEdgeToEdge = totalW <= maxArtSidePx && remainingForArt >= totalW + strokePx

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
            val insetPadPx = 4.dp.roundToPx()
            val outerSide = minOf(
                maxArtSidePx,
                (remainingForArt - insetPadPx * 2).coerceAtLeast(0),
            )
            val innerSide = (outerSide - strokePx * 2).coerceAtLeast(0)
            val framePlaceable = measurables[3].measure(Constraints.fixed(outerSide, outerSide))
            val artPlaceable = measurables[1].measure(Constraints.fixed(innerSide, innerSide))

            val spareH = (totalH - outerSide - metaPlaceable.height).coerceAtLeast(0)
            val artX = (totalW - outerSide) / 2
            val artY = (spareH * 0.4f).toInt()
            val metaY = artY + outerSide + ((spareH - artY) / 2)

            layout(totalW, totalH) {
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
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val fill = if (enabled) colors.accent else Color.Transparent
    val glyphColor = if (enabled) colors.onAccent else colors.inkDisabled
    val borderWidth = if (enabled) style.controlBorderWidth else 1.dp
    val borderColor = if (enabled) colors.accent else colors.borderDisabled

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .clip(EInkButtonShape)
            .background(fill, EInkButtonShape)
            .border(width = borderWidth, color = borderColor, shape = EInkButtonShape)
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
            modifier = Modifier.size(18.dp),
        )
    }
}
