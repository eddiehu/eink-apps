package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkToastHost
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.QueueLastGlyph
import com.epod.eink.ui.components.QueueNextGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.TrashGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.data.db.QueuedEpisodeEntity
import com.epod.podcasts.data.media.ChapterExtractor
import com.epod.podcasts.ui.EpisodeDetailUiState
import com.epod.podcasts.ui.components.EInkFormatters
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

@Composable
fun EpisodeDetailScreen(
    episodeState: EpisodeDetailUiState,
    queue: List<QueuedEpisodeEntity>,
    nowPlayingTitle: String,
    nowPlayingPodcastTitle: String,
    isPlaying: Boolean,
    nonEInkMode: Boolean,
    artworkBitmap: Bitmap?,
    playbackPositionMs: Long,
    playbackDurationMs: Long,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPodcast: (podcastUuid: String) -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onPlayNext: () -> Unit,
    onPlayLast: () -> Unit,
    onRemoveFromUpNext: () -> Unit,
    onMarkPlayed: () -> Unit,
    onMarkUnplayed: () -> Unit,
    onChapterOrTimestampClick: (Long) -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    cachedArtworkLookup: (String) -> Bitmap? = { null },
    artworkLoader: suspend (String, String?) -> Bitmap? = { _, _ -> null },
    artworkVersion: Long = 0L,
    actionToastEvents: Flow<String> = emptyFlow(),
    nowEpochMsOverride: Long? = null,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    pinnedBarModifier: Modifier = Modifier,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val episodeUuid = episodeState.episodeUuid.orEmpty()
    val nowPlaying = queue.firstOrNull()
    val nowEpochMs = currentMinuteBucketEpochMs(nowEpochMsOverride)

    var currentPage by remember(episodeUuid) { mutableIntStateOf(0) }
    var totalPages by remember(episodeUuid) { mutableIntStateOf(1) }
    val toastState = rememberActionToastMessage(actionToastEvents)

    val activeChapterIndex = if (episodeState.isActiveEpisode) {
        ChapterExtractor.activeChapterIndexAt(episodeState.chapters, playbackPositionMs)
    } else {
        -1
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val viewportWidth = maxWidth
        val isKompaktPreview = LocalKompaktViewportSpec.current?.isActive == true
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = viewportWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val rowHorizPadDp = screenPadding.rowHorizontalDp
        val expandedMiniPlayerBar = shouldUseExpandedMiniPlayerBar(
            maxWidthDp = viewportWidth.value,
            maxHeightDp = maxHeight.value,
            isKompaktPreview = isKompaktPreview,
        )
        val floatingPinnedBar = style.isTonal && nowPlaying != null
        val safePage = currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))

        Column(modifier = Modifier.fillMaxSize()) {
            EInkTopBar(
                horizontalPadding = topBarHorizPadDp,
                leftContent = {
                    EInkBackButton(
                        label = "Episode",
                        onClick = onBack,
                    )
                },
                rightContent = {
                    if (!nonEInkMode && totalPages > 1) {
                        EInkButton(
                            text = "${safePage + 1} / $totalPages",
                            onClick = {
                                if (currentPage > 0) currentPage = 0
                            },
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

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (nonEInkMode) {
                    val listState = rememberLazyListState()
                    val coroutineScope = rememberCoroutineScope()
                    LaunchedEffect(episodeUuid) {
                        listState.scrollToItem(0)
                    }
                    val bottomSpacerDp = if (floatingPinnedBar) {
                        if (expandedMiniPlayerBar) 88.dp else 72.dp
                    } else {
                        16.dp
                    }
                    val headingStyle = EInkTypography.heading.copy(color = colors.ink)
                    val bodyStyle = EInkTypography.body.copy(color = colors.ink)
                    val blocks = episodeState.showNotes.blocks
                    val chapters = episodeState.chapters
                    val showDetailsSection = blocks.isNotEmpty() || chapters.isEmpty()
                    val showQuickJump = blocks.isNotEmpty() && chapters.isNotEmpty()
                    val detailsSectionIndex = 1
                    val chaptersSectionIndex = if (showDetailsSection) {
                        1 + 1 + blocks.size.coerceAtLeast(1)
                    } else {
                        1
                    }

                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(bottom = bottomSpacerDp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        item(key = "__ep_detail_header__") {
                            Column(
                                modifier = Modifier
                                    .padding(horizontal = rowHorizPadDp)
                                    .padding(top = 12.dp, bottom = 4.dp)
                                    .widthIn(max = 680.dp)
                                    .fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                EpisodeDetailHeaderBlock(
                                    episodeState = episodeState,
                                    nowEpochMs = nowEpochMs,
                                    nonEInkMode = true,
                                    compactHeader = false,
                                    cachedArtworkLookup = cachedArtworkLookup,
                                    artworkLoader = artworkLoader,
                                    artworkVersion = artworkVersion,
                                    onOpenPodcast = onOpenPodcast,
                                )
                                EpisodeDetailActionStrip(
                                    episodeState = episodeState,
                                    nonEInkMode = true,
                                    onPlay = onPlay,
                                    onPause = onPause,
                                    onPlayNext = onPlayNext,
                                    onPlayLast = onPlayLast,
                                    onRemoveFromUpNext = onRemoveFromUpNext,
                                    onMarkPlayed = onMarkPlayed,
                                    onMarkUnplayed = onMarkUnplayed,
                                )
                                if (showQuickJump) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        val jumpTextStyle = EInkTypography.caption.copy(
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                        )
                                        EInkButton(
                                            text = "Details",
                                            onClick = {
                                                coroutineScope.launch {
                                                    listState.animateScrollToItem(detailsSectionIndex)
                                                }
                                            },
                                            tone = EInkButtonTone.NEUTRAL,
                                            minHeight = 32.dp,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            textStyle = jumpTextStyle,
                                            modifier = Modifier.weight(1f),
                                        )
                                        EInkButton(
                                            text = "Chapters (${chapters.size})",
                                            onClick = {
                                                coroutineScope.launch {
                                                    listState.animateScrollToItem(chaptersSectionIndex)
                                                }
                                            },
                                            tone = EInkButtonTone.NEUTRAL,
                                            minHeight = 32.dp,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                            textStyle = jumpTextStyle,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }

                        if (showDetailsSection) {
                            item(key = "__ep_detail_details_header__") {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    EInkDivider(thickness = 1.dp)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = rowHorizPadDp)
                                            .padding(top = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BasicText(
                                            text = "DETAILS",
                                            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                            modifier = Modifier
                                                .widthIn(max = 680.dp)
                                                .fillMaxWidth(),
                                        )
                                    }
                                }
                            }

                            if (blocks.isEmpty()) {
                                item(key = "__ep_detail_notes_empty__") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = rowHorizPadDp, vertical = 28.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val msg = if (episodeState.isLoadingNotes) {
                                            "Loading details…"
                                        } else {
                                            "No details available for this episode."
                                        }
                                        BasicText(
                                            text = msg,
                                            style = EInkTypography.body.copy(
                                                color = colors.inkSecondary,
                                                textAlign = TextAlign.Center,
                                            ),
                                        )
                                    }
                                }
                            } else {
                                emitShowNotesBlocks(
                                    blocks = blocks,
                                    headingStyle = headingStyle,
                                    bodyStyle = bodyStyle,
                                    horizontalPadding = rowHorizPadDp,
                                    onTimestampClick = onChapterOrTimestampClick,
                                    keyPrefix = "__ep_detail_note_",
                                )
                            }
                        }

                        if (chapters.isNotEmpty()) {
                            item(key = "__ep_detail_chapters_header__") {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    EInkDivider(thickness = 1.dp)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = rowHorizPadDp)
                                            .padding(top = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BasicText(
                                            text = "CHAPTERS (${chapters.size})",
                                            style = EInkTypography.sectionLabel.copy(
                                                color = colors.inkSecondary,
                                                fontFeatureSettings = "tnum",
                                            ),
                                            modifier = Modifier
                                                .widthIn(max = 680.dp)
                                                .fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                            emitChapterRows(
                                chapters = chapters,
                                activeChapterIndex = activeChapterIndex,
                                horizontalPadding = rowHorizPadDp,
                                onChapterClick = onChapterOrTimestampClick,
                                keyPrefix = "__ep_detail_chapter_",
                            )
                        }
                    }
                } else {
                    EpisodeDetailPagedBody(
                        episodeState = episodeState,
                        nowEpochMs = nowEpochMs,
                        activeChapterIndex = activeChapterIndex,
                        rowHorizPadDp = rowHorizPadDp,
                        currentPage = currentPage,
                        onPageChange = { currentPage = it },
                        onTotalPagesChanged = { totalPages = it },
                        cachedArtworkLookup = cachedArtworkLookup,
                        artworkLoader = artworkLoader,
                        artworkVersion = artworkVersion,
                        onOpenPodcast = onOpenPodcast,
                        onPlay = onPlay,
                        onPause = onPause,
                        onPlayNext = onPlayNext,
                        onPlayLast = onPlayLast,
                        onRemoveFromUpNext = onRemoveFromUpNext,
                        onMarkPlayed = onMarkPlayed,
                        onMarkUnplayed = onMarkUnplayed,
                        onChapterOrTimestampClick = onChapterOrTimestampClick,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                if (floatingPinnedBar && nowPlaying != null) {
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
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .then(pinnedBarModifier),
                    )
                }

                val toastBottomPadding = if (floatingPinnedBar) {
                    if (expandedMiniPlayerBar) 92.dp else 74.dp
                } else {
                    12.dp
                }
                EInkToastHost(
                    message = toastState.message,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = toastBottomPadding),
                )
            }
        }
    }
}

@Composable
internal fun EpisodeDetailHeaderBlock(
    episodeState: EpisodeDetailUiState,
    nowEpochMs: Long,
    nonEInkMode: Boolean,
    compactHeader: Boolean,
    cachedArtworkLookup: (String) -> Bitmap?,
    artworkLoader: suspend (String, String?) -> Bitmap?,
    artworkVersion: Long = 0L,
    onOpenPodcast: (podcastUuid: String) -> Unit,
) {
    val colors = EInkTheme.colors
    val podcastLabel = episodeState.podcastTitle.ifBlank { "Podcast" }
    val episodeTitle = episodeState.episodeTitle.ifBlank { "Untitled Episode" }
    val hasPodcastTarget = episodeState.podcastUuid.isNotBlank()
    val podcastColor = if (nonEInkMode && hasPodcastTarget) colors.accent else colors.inkSecondary
    val coverSize = if (nonEInkMode) 160.dp else 80.dp
    val cornerRadius = if (nonEInkMode) 12.dp else 6.dp

    val metaText = EInkFormatters.formatEpisodeMetaLine(
        publishedEpochMs = episodeState.publishedEpochMs,
        durationSec = episodeState.durationSec,
        playedUpToMs = episodeState.playedUpToMs,
        playingStatus = episodeState.playingStatus,
        nowEpochMs = nowEpochMs,
        isNowPlaying = episodeState.isActiveEpisode,
        isQueued = episodeState.isQueued,
        showRemainingWhenNowPlaying = true,
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        PodcastCoverThumbnail(
            podcastUuid = episodeState.podcastUuid,
            podcastTitle = podcastLabel,
            fallbackUrl = episodeState.artworkUrl,
            nonEInkMode = nonEInkMode,
            cachedThumbnailLookup = cachedArtworkLookup,
            thumbnailLoader = artworkLoader,
            cornerRadius = cornerRadius,
            preferLoaderUpgrade = true,
            artworkVersion = artworkVersion,
            modifier = Modifier.size(coverSize),
            // Applied after PodcastCoverThumbnail's clip(shape) so Non-E-Ink TonalPressIndication
            // clips cleanly to rounded corners without double-clipping the outer border.
            afterClipModifier = if (hasPodcastTarget) {
                Modifier.eInkClickable(
                    role = Role.Button,
                    contentDescription = "Open podcast artwork: $podcastLabel",
                    onClick = { onOpenPodcast(episodeState.podcastUuid) },
                )
            } else {
                Modifier
            },
        )
        if (nonEInkMode) {
            Spacer(modifier = Modifier.height(2.dp))
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (hasPodcastTarget) {
                        Modifier.eInkClickable(
                            role = Role.Button,
                            contentDescription = "Open podcast: $podcastLabel",
                            onClick = { onOpenPodcast(episodeState.podcastUuid) },
                        )
                    } else {
                        Modifier
                    },
                ),
        ) {
            BasicText(
                text = podcastLabel.uppercase(),
                style = EInkTypography.sectionLabel.copy(
                    color = podcastColor,
                    textAlign = TextAlign.Center,
                ),
                maxLines = if (compactHeader) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (hasPodcastTarget) {
                ChevronGlyph(
                    color = podcastColor,
                    directionLeft = false,
                    modifier = Modifier.size(10.dp),
                )
            }
        }
        BasicText(
            text = episodeTitle,
            style = EInkTypography.episodeTitle.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
            maxLines = if (compactHeader) 2 else 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        BasicText(
            text = metaText,
            style = EInkTypography.caption.copy(
                color = colors.inkSecondary,
                fontFeatureSettings = "tnum",
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun EpisodeDetailActionStrip(
    episodeState: EpisodeDetailUiState,
    nonEInkMode: Boolean,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onPlayNext: () -> Unit,
    onPlayLast: () -> Unit,
    onRemoveFromUpNext: () -> Unit,
    onMarkPlayed: () -> Unit,
    onMarkUnplayed: () -> Unit,
) {
    val isActivelyPlaying = episodeState.isActiveEpisode && episodeState.isPlaying
    val isCompleted = episodeState.playingStatus == EpisodePlayingStatus.COMPLETED.code
    val primaryMinHeight = if (nonEInkMode) 44.dp else 40.dp
    val secondaryMinHeight = if (nonEInkMode) 52.dp else 48.dp

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        EInkIconButton(
            contentDescription = if (isActivelyPlaying) "Pause" else "Play",
            onClick = if (isActivelyPlaying) onPause else onPlay,
            filled = true,
            buttonSize = primaryMinHeight,
            modifier = Modifier.fillMaxWidth(),
        ) { fg ->
            PlayPauseGlyph(
                isPlaying = isActivelyPlaying,
                color = fg,
                modifier = Modifier.size(20.dp),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EpisodeDetailGlyphButton(
                label = "Play Next",
                onClick = onPlayNext,
                enabled = !episodeState.isActiveEpisode,
                minHeight = secondaryMinHeight,
                icon = { fg ->
                    QueueNextGlyph(
                        color = fg,
                        modifier = Modifier.size(16.dp),
                    )
                },
                modifier = Modifier.weight(1f),
            )
            EpisodeDetailGlyphButton(
                label = "Play Last",
                onClick = onPlayLast,
                enabled = !episodeState.isActiveEpisode,
                minHeight = secondaryMinHeight,
                icon = { fg ->
                    QueueLastGlyph(
                        color = fg,
                        modifier = Modifier.size(16.dp),
                    )
                },
                modifier = Modifier.weight(1f),
            )
            if (episodeState.isQueued) {
                EpisodeDetailGlyphButton(
                    label = "Remove",
                    onClick = onRemoveFromUpNext,
                    tone = EInkButtonTone.DESTRUCTIVE,
                    contentDescription = "Remove from Up Next",
                    minHeight = secondaryMinHeight,
                    icon = { fg ->
                        TrashGlyph(
                            color = fg,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            } else {
                EpisodeDetailGlyphButton(
                    label = if (isCompleted) "Unplayed" else "Played",
                    onClick = if (isCompleted) onMarkUnplayed else onMarkPlayed,
                    contentDescription = if (isCompleted) "Mark Unplayed" else "Mark Played",
                    minHeight = secondaryMinHeight,
                    icon = { fg ->
                        CheckmarkGlyph(
                            color = fg,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun EpisodeDetailGlyphButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: EInkButtonTone = EInkButtonTone.NEUTRAL,
    contentDescription: String? = null,
    minHeight: Dp = 48.dp,
    icon: @Composable (Color) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val bg = when {
        !enabled -> Color.Transparent
        style.isTonal -> colors.surfaceElevated
        else -> Color.Transparent
    }
    val fg = when {
        !enabled -> colors.inkDisabled
        tone == EInkButtonTone.DESTRUCTIVE -> colors.danger
        else -> colors.ink
    }
    val borderColor = when {
        !enabled -> colors.borderDisabled
        tone == EInkButtonTone.DESTRUCTIVE -> colors.danger
        else -> colors.border
    }
    val borderWidth = if (enabled) style.controlBorderWidth else 1.dp
    val shadowTint = colors.shadowTint()
    val shadowModifier = if (enabled && style.buttonShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.buttonShadowElevation,
            shape = EInkButtonShape,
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
            .clip(EInkButtonShape)
            .background(bg, EInkButtonShape)
            .border(width = borderWidth, color = borderColor, shape = EInkButtonShape)
            .eInkClickable(
                enabled = enabled,
                contentDescription = contentDescription,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
        ) {
            icon(fg)
            BasicText(
                text = label,
                style = EInkTypography.caption.copy(
                    color = fg,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
