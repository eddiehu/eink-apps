package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkCollapseTopBar
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPagedContainer
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.components.rememberEInkSelectionRowColors
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.data.db.ChapterEntity

/**
 * Left sibling pane of `NowPlayingScreen` (`Chapters <-> Now Playing <-> Description`).
 * Swiping left returns to `Now Playing`; tapping `∨ Chapters` or swiping down collapses straight to `Up Next`.
 */
@Composable
fun ChaptersScreen(
    chapters: List<ChapterEntity>,
    episodeUuid: String?,
    isLoading: Boolean,
    activeChapterIndex: Int,
    onCollapseToQueue: () -> Unit,
    onSwipeToNowPlaying: () -> Unit,
    onChapterClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    nonEInkMode: Boolean = false,
    enableDiscreteSwipes: Boolean = !LocalEInkAnimationsEnabled.current,
) {
    val colors = EInkTheme.colors
    var chaptersPage by remember(episodeUuid) { mutableIntStateOf(0) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            baseRowPaddingDp = 16.dp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val rowHorizPadDp = screenPadding.rowHorizontalDp

        Column(modifier = Modifier.fillMaxSize()) {
            EInkCollapseTopBar(
                title = "Chapters",
                collapseContentDescription = "Collapse Chapters to Up Next",
                onCollapse = onCollapseToQueue,
                onSwipeLeft = if (enableDiscreteSwipes) onSwipeToNowPlaying else null,
                horizontalPadding = topBarHorizPadDp,
                enableSwipeGestures = enableDiscreteSwipes,
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(
                        if (enableDiscreteSwipes) {
                            Modifier.eInkVerticalSwipe(onSwipeDown = onCollapseToQueue)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                ChaptersContent(
                    chapters = chapters,
                    episodeUuid = episodeUuid,
                    isLoading = isLoading,
                    activeChapterIndex = activeChapterIndex,
                    currentPage = chaptersPage,
                    rowHorizPadDp = rowHorizPadDp,
                    nonEInkMode = nonEInkMode,
                    enableDiscreteSwipes = enableDiscreteSwipes,
                    onPageChange = { chaptersPage = it },
                    onSwipeToNowPlaying = onSwipeToNowPlaying,
                    onChapterClick = onChapterClick,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun ChaptersContent(
    chapters: List<ChapterEntity>,
    episodeUuid: String?,
    isLoading: Boolean,
    activeChapterIndex: Int,
    currentPage: Int,
    rowHorizPadDp: Dp,
    nonEInkMode: Boolean,
    enableDiscreteSwipes: Boolean,
    onPageChange: (Int) -> Unit,
    onSwipeToNowPlaying: () -> Unit,
    onChapterClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors

    if (chapters.isEmpty()) {
        Box(
            modifier = modifier
                .then(
                    if (enableDiscreteSwipes) {
                        Modifier.eInkHorizontalSwipe(onSwipeLeft = onSwipeToNowPlaying)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = maxOf(24.dp, rowHorizPadDp), vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = if (isLoading) {
                    "Loading chapters…"
                } else {
                    "No chapters found for this episode."
                },
                style = EInkTypography.body.copy(color = colors.inkSecondary),
            )
        }
        return
    }

    if (nonEInkMode) {
        val listState = rememberLazyListState()
        LaunchedEffect(episodeUuid) {
            listState.scrollToItem(0)
        }
        LazyColumn(
            state = listState,
            modifier = modifier.fillMaxSize(),
        ) {
            emitChapterRows(
                chapters = chapters,
                activeChapterIndex = activeChapterIndex,
                horizontalPadding = rowHorizPadDp,
                onChapterClick = onChapterClick,
            )
        }
        return
    }

    ChaptersPagedBody(
        chapters = chapters,
        activeChapterIndex = activeChapterIndex,
        currentPage = currentPage,
        rowHorizPadDp = rowHorizPadDp,
        onPageChange = onPageChange,
        onSwipePastEnd = if (enableDiscreteSwipes) onSwipeToNowPlaying else null,
        onChapterClick = onChapterClick,
        modifier = modifier,
    )
}

internal fun LazyListScope.emitChapterRows(
    chapters: List<ChapterEntity>,
    activeChapterIndex: Int,
    horizontalPadding: Dp,
    onChapterClick: (Long) -> Unit,
    keyPrefix: String = "__chapter_",
) {
    itemsIndexed(
        items = chapters,
        key = { idx, chapter -> "$keyPrefix${chapter.startTimeMs}_$idx" },
    ) { index, chapter ->
        ChapterRow(
            chapter = chapter,
            isActive = index == activeChapterIndex,
            horizontalPadding = horizontalPadding,
            onClick = { onChapterClick(chapter.startTimeMs) },
        )
        EInkDivider(thickness = 1.dp)
    }
}

@Composable
internal fun ChaptersPagedBody(
    chapters: List<ChapterEntity>,
    activeChapterIndex: Int,
    currentPage: Int,
    rowHorizPadDp: Dp,
    onPageChange: (Int) -> Unit,
    onChapterClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onSwipePastEnd: (() -> Unit)? = null,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val captionStyle = EInkTypography.caption
    val rowTitleStyle = EInkTypography.rowTitle
    val heightCache = remember(chapters, density.density, density.fontScale, captionStyle, rowTitleStyle, rowHorizPadDp) {
        HashMap<Int, IntArray>()
    }

    EInkPagedContainer(
        currentPage = currentPage,
        onPageChange = onPageChange,
        contentKey = listOf(chapters, captionStyle, rowTitleStyle, rowHorizPadDp),
        swipeFlipsPages = false,
        onSwipePastEnd = onSwipePastEnd,
        paginateWithLimit = { availableWidth, availableHeight, stopAfterPages ->
            val widthPx = with(density) { availableWidth.roundToPx() }
            val heightPx = with(density) { availableHeight.roundToPx() }
            val innerRowWidthPx = with(density) {
                (availableWidth - rowHorizPadDp * 2).coerceAtMost(680.dp).coerceAtLeast(1.dp).roundToPx()
            }
            val gapPx = with(density) { 10.dp.roundToPx() }
            val minTitleWidthPx = with(density) { 60.dp.roundToPx() }
            val verticalPaddingPx = with(density) { 2 * 10.dp.roundToPx() }
            val minRowHeightPx = with(density) { 48.dp.roundToPx() }
            val dividerPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }

            val activeIconReservePx = with(density) { (10.dp + 4.dp).roundToPx() }
            val timeStyle = captionStyle.copy(fontFeatureSettings = "tnum")
            val cachedHeights = synchronized(heightCache) {
                heightCache.getOrPut(widthPx) { IntArray(chapters.size) { -1 } }
            }

            paginateItemsByHeight(
                items = chapters.withIndex().toList(),
                availableHeightPx = heightPx,
                stopAfterPages = stopAfterPages,
            ) { indexedChapter ->
                val idx = indexedChapter.index
                val existing = cachedHeights[idx]
                if (existing > 0) return@paginateItemsByHeight existing

                val chapter = indexedChapter.value
                val timeLabel = EInkFormatters.formatClockTime(chapter.startTimeMs)
                val timeSize = textMeasurer.measure(
                    text = AnnotatedString(timeLabel),
                    style = timeStyle,
                    maxLines = 1,
                ).size
                // Always reserve active icon gutter so chapter heights stay invariant to activeChapterIndex
                val timeWidthWithIconPx = timeSize.width + activeIconReservePx
                val titleWidthPx = (innerRowWidthPx - gapPx - timeWidthWithIconPx)
                    .coerceAtLeast(minTitleWidthPx)
                val titleHeight = textMeasurer.measure(
                    text = AnnotatedString(chapter.title),
                    style = rowTitleStyle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = titleWidthPx),
                ).size.height

                val rowBoxPx = maxOf(
                    minRowHeightPx,
                    verticalPaddingPx + maxOf(timeSize.height, titleHeight),
                )
                val totalHeight = rowBoxPx + dividerPx
                cachedHeights[idx] = totalHeight
                totalHeight
            }
        },
        modifier = modifier,
    ) { pageItems, _, _ ->
        Column(modifier = Modifier.fillMaxSize()) {
            pageItems.forEach { indexedChapter ->
                val isActive = indexedChapter.index == activeChapterIndex
                val chapter = indexedChapter.value
                ChapterRow(
                    chapter = chapter,
                    isActive = isActive,
                    horizontalPadding = rowHorizPadDp,
                    onClick = { onChapterClick(chapter.startTimeMs) },
                )
                EInkDivider(thickness = 1.dp)
            }
        }
    }
}

@Composable
internal fun ChapterRow(
    chapter: ChapterEntity,
    isActive: Boolean,
    horizontalPadding: Dp = 16.dp,
    onClick: () -> Unit,
) {
    val rowColors = rememberEInkSelectionRowColors(selected = isActive)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .background(rowColors.background)
            .semantics { selected = isActive }
            .eInkClickable(onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (isActive) {
                    PlayPauseGlyph(
                        isPlaying = false,
                        color = rowColors.foreground,
                        modifier = Modifier.size(10.dp),
                    )
                }
                BasicText(
                    text = EInkFormatters.formatClockTime(chapter.startTimeMs),
                    style = EInkTypography.caption.copy(
                        color = rowColors.secondaryForeground,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                )
            }
            BasicText(
                text = chapter.title,
                style = EInkTypography.rowTitle.copy(color = rowColors.foreground),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
