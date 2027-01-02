package com.epod.podcasts.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.db.ChapterEntity
import com.epod.podcasts.data.media.ShowNotesBlock
import com.epod.podcasts.ui.EpisodeDetailUiState
import com.epod.podcasts.ui.components.EInkFormatters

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
internal fun EpisodeDetailPagedBody(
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
