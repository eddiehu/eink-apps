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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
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
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.QueueLastGlyph
import com.epod.eink.ui.components.QueueNextGlyph
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.TrashGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.api.EpisodePlayingStatus
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.QueuedEpisodeEntity
import com.epod.podcasts.data.ShowNotesBlock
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

private sealed interface EpisodeDetailPageContent {
    data class HeaderAndDetailsPage(
        val showHeader: Boolean,
        val showDetailsHeader: Boolean,
        val detailsBlocks: List<ShowNotesBlock>,
        val detailsEmptyMessage: String? = null,
    ) : EpisodeDetailPageContent

    data class ChaptersPage(
        val chapters: List<IndexedValue<ChapterEntity>>,
        val showChaptersHeader: Boolean,
    ) : EpisodeDetailPageContent
}

private data class EpisodeDetailPaginationResult(
    val pages: List<EpisodeDetailPageContent>,
    val firstDetailsPage: Int,
    val firstChaptersPage: Int,
)

@Composable
private fun EpisodeDetailPagedBody(
    episodeState: EpisodeDetailUiState,
    nowEpochMs: Long,
    activeChapterIndex: Int,
    rowHorizPadDp: Dp,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onTotalPagesChanged: (Int) -> Unit,
    cachedArtworkLookup: (String) -> Bitmap?,
    artworkLoader: suspend (String, String?) -> Bitmap?,
    artworkVersion: Long = 0L,
    onOpenPodcast: (podcastUuid: String) -> Unit,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onPlayNext: () -> Unit,
    onPlayLast: () -> Unit,
    onRemoveFromUpNext: () -> Unit,
    onMarkPlayed: () -> Unit,
    onMarkUnplayed: () -> Unit,
    onChapterOrTimestampClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val sectionLabelStyle = EInkTypography.sectionLabel
    val episodeTitleStyle = EInkTypography.episodeTitle
    val captionStyle = EInkTypography.caption
    val headingStyle = EInkTypography.heading.copy(color = colors.ink)
    val bodyStyle = EInkTypography.body.copy(color = colors.ink)
    val rowTitleStyle = EInkTypography.rowTitle

    val podcastLabel = episodeState.podcastTitle.ifBlank { "Podcast" }
    val episodeTitle = episodeState.episodeTitle.ifBlank { "Untitled Episode" }
    val metaText = remember(
        episodeState.publishedEpochMs,
        episodeState.durationSec,
        episodeState.playedUpToMs,
        episodeState.playingStatus,
        nowEpochMs,
        episodeState.isActiveEpisode,
        episodeState.isQueued,
    ) {
        EInkFormatters.formatEpisodeMetaLine(
            publishedEpochMs = episodeState.publishedEpochMs,
            durationSec = episodeState.durationSec,
            playedUpToMs = episodeState.playedUpToMs,
            playingStatus = episodeState.playingStatus,
            nowEpochMs = nowEpochMs,
            isNowPlaying = episodeState.isActiveEpisode,
            isQueued = episodeState.isQueued,
            showRemainingWhenNowPlaying = true,
        )
    }

    val blocks = episodeState.showNotes.blocks
    val chapters = episodeState.chapters

    BoxWithConstraints(modifier = modifier) {
        val totalWidthPx = constraints.maxWidth
        val totalHeightPx = constraints.maxHeight
        val innerWidthDp = (maxWidth - rowHorizPadDp * 2).coerceAtMost(680.dp).coerceAtLeast(1.dp)
        val innerWidthPx = with(density) { innerWidthDp.roundToPx() }

        val plan = remember(
            episodeState.episodeUuid,
            podcastLabel,
            episodeTitle,
            metaText,
            episodeState.isLoadingNotes,
            blocks,
            chapters,
            totalWidthPx,
            totalHeightPx,
            density.density,
            density.fontScale,
            rowHorizPadDp,
            sectionLabelStyle,
            episodeTitleStyle,
            captionStyle,
            headingStyle,
            bodyStyle,
            rowTitleStyle,
        ) {
            val innerConstraints = Constraints(maxWidth = innerWidthPx)
            val podcastMaxWidthPx = (innerWidthPx - with(density) { 14.dp.roundToPx() }).coerceAtLeast(40)
            val captionBoldStyle = captionStyle.copy(fontWeight = FontWeight.Bold)
            val captionBoldOneLineH = textMeasurer.measure(
                text = AnnotatedString("Play Next"),
                style = captionBoldStyle,
                maxLines = 1,
            ).size.height

            val headerPadVertPx = with(density) { 16.dp.roundToPx() }
            val coverPx = with(density) { 80.dp.roundToPx() }
            val headerGapPx = with(density) { 4.dp.roundToPx() }
            val podcastH = textMeasurer.measure(
                text = AnnotatedString(podcastLabel.uppercase()),
                style = sectionLabelStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = podcastMaxWidthPx),
            ).size.height
            val epTitleH = textMeasurer.measure(
                text = AnnotatedString(episodeTitle),
                style = episodeTitleStyle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                constraints = innerConstraints,
            ).size.height
            val metaH = textMeasurer.measure(
                text = AnnotatedString(metaText),
                style = captionStyle.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = innerConstraints,
            ).size.height
            val headerBlockH = coverPx + headerGapPx + podcastH + headerGapPx + epTitleH + headerGapPx + metaH

            val actionGapPx = with(density) { 8.dp.roundToPx() }
            val primaryBtnH = with(density) { 40.dp.roundToPx() }
            val btnRowGapPx = with(density) { 6.dp.roundToPx() }
            val secondaryBtnH = maxOf(
                with(density) { 48.dp.roundToPx() },
                with(density) { (12.dp + 16.dp + 3.dp).roundToPx() } + captionBoldOneLineH,
            )
            val jumpBtnH = if (chapters.isNotEmpty()) {
                btnRowGapPx + maxOf(
                    with(density) { 32.dp.roundToPx() },
                    with(density) { 8.dp.roundToPx() } + captionBoldOneLineH,
                )
            } else {
                0
            }
            val dividerPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }

            val headerHeightPx = headerPadVertPx +
                headerBlockH +
                actionGapPx +
                primaryBtnH +
                btnRowGapPx +
                secondaryBtnH +
                jumpBtnH +
                dividerPx

            val sectionLabelH = textMeasurer.measure(
                text = AnnotatedString("DETAILS"),
                style = sectionLabelStyle,
                maxLines = 1,
            ).size.height
            val topInsetPx = with(density) { 8.dp.roundToPx() }
            val bottomInsetPx = with(density) { 8.dp.roundToPx() }
            val blockSpacingPx = with(density) { 10.dp.roundToPx() }
            val minBodyLinePx = textMeasurer.measure(
                text = AnnotatedString("Ag"),
                style = bodyStyle,
                maxLines = 1,
            ).size.height.coerceAtLeast(1)

            val maxDetailsHeightPx = (totalHeightPx - topInsetPx - bottomInsetPx).coerceAtLeast(minBodyLinePx)
            val remainingPage1Px = totalHeightPx - headerHeightPx - bottomInsetPx

            val pages = mutableListOf<EpisodeDetailPageContent>()
            var firstDetailsPage = 0

            if (blocks.isNotEmpty()) {
                val firstBlockStyle = if (blocks[0].isHeading) headingStyle else bodyStyle
                val firstBlockLayout = textMeasurer.measure(
                    text = buildShowNotesAnnotatedString(blocks[0]),
                    style = firstBlockStyle,
                    constraints = innerConstraints,
                )
                val firstLineH = if (firstBlockLayout.lineCount > 1) {
                    kotlin.math.ceil(firstBlockLayout.getLineBottom(0).toDouble()).toInt().coerceAtLeast(1)
                } else {
                    firstBlockLayout.size.height.coerceAtLeast(1)
                }
                val page1DetailsHeaderPx = topInsetPx + sectionLabelH
                val canFitDetailsOnPage1 =
                    remainingPage1Px >= page1DetailsHeaderPx + blockSpacingPx + firstLineH

                if (canFitDetailsOnPage1) {
                    val firstPageUsedPx = (headerHeightPx - topInsetPx + page1DetailsHeaderPx).coerceAtLeast(0)
                    val detailPages = paginateShowNotesBlocks(
                        blocks = blocks,
                        textMeasurer = textMeasurer,
                        maxWidthPx = innerWidthPx,
                        maxHeightPx = maxDetailsHeightPx,
                        blockSpacingPx = blockSpacingPx,
                        headingStyle = headingStyle,
                        bodyStyle = bodyStyle,
                        firstPageHeaderHeightPx = firstPageUsedPx,
                    )
                    detailPages.forEachIndexed { idx, blockSlice ->
                        pages += EpisodeDetailPageContent.HeaderAndDetailsPage(
                            showHeader = idx == 0,
                            showDetailsHeader = idx == 0,
                            detailsBlocks = blockSlice,
                        )
                    }
                    firstDetailsPage = 0
                } else {
                    pages += EpisodeDetailPageContent.HeaderAndDetailsPage(
                        showHeader = true,
                        showDetailsHeader = false,
                        detailsBlocks = emptyList(),
                    )
                    val detailPages = paginateShowNotesBlocks(
                        blocks = blocks,
                        textMeasurer = textMeasurer,
                        maxWidthPx = innerWidthPx,
                        maxHeightPx = maxDetailsHeightPx,
                        blockSpacingPx = blockSpacingPx,
                        headingStyle = headingStyle,
                        bodyStyle = bodyStyle,
                        firstPageHeaderHeightPx = sectionLabelH,
                    )
                    firstDetailsPage = pages.size
                    detailPages.forEachIndexed { idx, blockSlice ->
                        pages += EpisodeDetailPageContent.HeaderAndDetailsPage(
                            showHeader = false,
                            showDetailsHeader = idx == 0,
                            detailsBlocks = blockSlice,
                        )
                    }
                }
            } else if (chapters.isEmpty()) {
                val emptyMsg = if (episodeState.isLoadingNotes) {
                    "Loading details…"
                } else {
                    "No details available for this episode."
                }
                val page1DetailsHeaderPx = topInsetPx + sectionLabelH
                if (remainingPage1Px >= page1DetailsHeaderPx + blockSpacingPx + minBodyLinePx) {
                    pages += EpisodeDetailPageContent.HeaderAndDetailsPage(
                        showHeader = true,
                        showDetailsHeader = true,
                        detailsBlocks = emptyList(),
                        detailsEmptyMessage = emptyMsg,
                    )
                    firstDetailsPage = 0
                } else {
                    pages += EpisodeDetailPageContent.HeaderAndDetailsPage(
                        showHeader = true,
                        showDetailsHeader = false,
                        detailsBlocks = emptyList(),
                    )
                    firstDetailsPage = pages.size
                    pages += EpisodeDetailPageContent.HeaderAndDetailsPage(
                        showHeader = false,
                        showDetailsHeader = true,
                        detailsBlocks = emptyList(),
                        detailsEmptyMessage = emptyMsg,
                    )
                }
            } else {
                pages += EpisodeDetailPageContent.HeaderAndDetailsPage(
                    showHeader = true,
                    showDetailsHeader = false,
                    detailsBlocks = emptyList(),
                )
                firstDetailsPage = 0
            }

            val firstChaptersPage = if (chapters.isNotEmpty()) {
                val idx = pages.size
                val chaptersHeaderPadPx = with(density) { 12.dp.roundToPx() }
                val jumpBackBtnH = maxOf(
                    with(density) { 32.dp.roundToPx() },
                    with(density) { 8.dp.roundToPx() } + captionBoldOneLineH,
                )
                val chaptersHeaderHeightPx = chaptersHeaderPadPx + maxOf(sectionLabelH, jumpBackBtnH) + dividerPx

                val gapPx = with(density) { 10.dp.roundToPx() }
                val minTitleWidthPx = with(density) { 60.dp.roundToPx() }
                val verticalPaddingPx = with(density) { 2 * 10.dp.roundToPx() }
                val minRowHeightPx = with(density) { 48.dp.roundToPx() }
                val activeIconReservePx = with(density) { (10.dp + 4.dp).roundToPx() }
                val timeStyle = captionStyle.copy(fontFeatureSettings = "tnum")

                val indexedChapters = chapters.withIndex().toList()
                val chapterHeights = IntArray(indexedChapters.size) { i ->
                    val chapter = indexedChapters[i].value
                    val timeLabel = EInkFormatters.formatClockTime(chapter.startTimeMs)
                    val timeSize = textMeasurer.measure(
                        text = AnnotatedString(timeLabel),
                        style = timeStyle,
                        maxLines = 1,
                    ).size
                    val timeWidthWithIconPx = timeSize.width + activeIconReservePx
                    val titleWidthPx = (innerWidthPx - gapPx - timeWidthWithIconPx)
                        .coerceAtLeast(minTitleWidthPx)
                    val titleHeight = textMeasurer.measure(
                        text = AnnotatedString(chapter.title),
                        style = rowTitleStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        constraints = Constraints(maxWidth = titleWidthPx),
                    ).size.height
                    maxOf(minRowHeightPx, verticalPaddingPx + maxOf(timeSize.height, titleHeight)) + dividerPx
                }

                val firstPageAvailPx = (totalHeightPx - chaptersHeaderHeightPx).coerceAtLeast(1)
                val firstPageChapters = mutableListOf<IndexedValue<ChapterEntity>>()
                var usedFirstPx = 0
                for (i in indexedChapters.indices) {
                    val h = chapterHeights[i]
                    if (firstPageChapters.isNotEmpty() && usedFirstPx + h > firstPageAvailPx) {
                        break
                    }
                    firstPageChapters += indexedChapters[i]
                    usedFirstPx += h
                }
                pages += EpisodeDetailPageContent.ChaptersPage(
                    chapters = firstPageChapters,
                    showChaptersHeader = true,
                )

                val remainingChapters = indexedChapters.drop(firstPageChapters.size)
                if (remainingChapters.isNotEmpty()) {
                    val trailingPages = paginateItemsByHeight(
                        items = remainingChapters,
                        availableHeightPx = totalHeightPx,
                    ) { item ->
                        chapterHeights[item.index]
                    }
                    trailingPages.forEach { slice ->
                        pages += EpisodeDetailPageContent.ChaptersPage(
                            chapters = slice,
                            showChaptersHeader = false,
                        )
                    }
                }
                idx
            } else {
                0
            }

            EpisodeDetailPaginationResult(
                pages = pages.ifEmpty {
                    listOf(
                        EpisodeDetailPageContent.HeaderAndDetailsPage(
                            showHeader = true,
                            showDetailsHeader = false,
                            detailsBlocks = emptyList(),
                        ),
                    )
                },
                firstDetailsPage = firstDetailsPage,
                firstChaptersPage = firstChaptersPage,
            )
        }

        val totalPages = plan.pages.size.coerceAtLeast(1)
        LaunchedEffect(episodeState.episodeUuid, totalPages) {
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
            when (val page = plan.pages[clampedPage]) {
                is EpisodeDetailPageContent.HeaderAndDetailsPage -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (page.showHeader) {
                            Column(
                                modifier = Modifier
                                    .padding(horizontal = rowHorizPadDp, vertical = 8.dp)
                                    .widthIn(max = 680.dp)
                                    .fillMaxWidth(),
                            ) {
                                EpisodeDetailHeaderBlock(
                                    episodeState = episodeState,
                                    nowEpochMs = nowEpochMs,
                                    nonEInkMode = false,
                                    compactHeader = true,
                                    cachedArtworkLookup = cachedArtworkLookup,
                                    artworkLoader = artworkLoader,
                                    artworkVersion = artworkVersion,
                                    onOpenPodcast = onOpenPodcast,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                EpisodeDetailActionStrip(
                                    episodeState = episodeState,
                                    nonEInkMode = false,
                                    onPlay = onPlay,
                                    onPause = onPause,
                                    onPlayNext = onPlayNext,
                                    onPlayLast = onPlayLast,
                                    onRemoveFromUpNext = onRemoveFromUpNext,
                                    onMarkPlayed = onMarkPlayed,
                                    onMarkUnplayed = onMarkUnplayed,
                                )
                                if (chapters.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    EInkButton(
                                        text = "Chapters (${chapters.size}) \u2192",
                                        onClick = { onPageChange(plan.firstChaptersPage) },
                                        tone = EInkButtonTone.NEUTRAL,
                                        minHeight = 32.dp,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        textStyle = EInkTypography.caption.copy(
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                            EInkDivider(thickness = 1.dp)
                        }

                        if (page.showDetailsHeader || page.detailsBlocks.isNotEmpty() || page.detailsEmptyMessage != null) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = rowHorizPadDp)
                                    .padding(
                                        top = if (page.showHeader) 0.dp else 8.dp,
                                        bottom = 8.dp,
                                    )
                                    .widthIn(max = 680.dp)
                                    .fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (page.showDetailsHeader) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = if (page.showHeader) 8.dp else 0.dp),
                                    ) {
                                        BasicText(
                                            text = "DETAILS",
                                            style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                                        )
                                    }
                                }
                                if (page.detailsEmptyMessage != null) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BasicText(
                                            text = page.detailsEmptyMessage,
                                            style = EInkTypography.body.copy(
                                                color = colors.inkSecondary,
                                                textAlign = TextAlign.Center,
                                            ),
                                        )
                                    }
                                } else {
                                    page.detailsBlocks.forEach { block ->
                                        ShowNotesBlockText(
                                            block = block,
                                            style = if (block.isHeading) headingStyle else bodyStyle,
                                            onTimestampClick = onChapterOrTimestampClick,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                is EpisodeDetailPageContent.ChaptersPage -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (page.showChaptersHeader) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = rowHorizPadDp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .widthIn(max = 680.dp)
                                        .fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    BasicText(
                                        text = "CHAPTERS (${chapters.size})",
                                        style = EInkTypography.sectionLabel.copy(
                                            color = colors.inkSecondary,
                                            fontFeatureSettings = "tnum",
                                        ),
                                    )
                                    EInkButton(
                                        text = if (blocks.isEmpty()) "\u2190 Top" else "\u2190 Details",
                                        onClick = { onPageChange(plan.firstDetailsPage) },
                                        tone = EInkButtonTone.NEUTRAL,
                                        minHeight = 32.dp,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                    )
                                }
                            }
                            EInkDivider(thickness = 1.dp)
                        }
                        page.chapters.forEach { indexedChapter ->
                            val isActive = indexedChapter.index == activeChapterIndex
                            val chapter = indexedChapter.value
                            ChapterRow(
                                chapter = chapter,
                                isActive = isActive,
                                horizontalPadding = rowHorizPadDp,
                                onClick = { onChapterOrTimestampClick(chapter.startTimeMs) },
                            )
                            EInkDivider(thickness = 1.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodeDetailHeaderBlock(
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
private fun EpisodeDetailActionStrip(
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
