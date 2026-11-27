package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkCollapseTopBar
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPagedContainer
import com.epod.eink.ui.components.PlayPauseGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.ui.components.EInkFormatters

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
) {
    val colors = EInkTheme.colors
    var chaptersPage by remember(episodeUuid) { mutableIntStateOf(0) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkCollapseTopBar(
            title = "Chapters",
            collapseContentDescription = "Collapse Chapters to Up Next",
            onCollapse = onCollapseToQueue,
            onSwipeLeft = onSwipeToNowPlaying,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .eInkVerticalSwipe(onSwipeDown = onCollapseToQueue),
        ) {
            ChaptersContent(
                chapters = chapters,
                isLoading = isLoading,
                activeChapterIndex = activeChapterIndex,
                currentPage = chaptersPage,
                onPageChange = { chaptersPage = it },
                onSwipeToNowPlaying = onSwipeToNowPlaying,
                onChapterClick = onChapterClick,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun ChaptersContent(
    chapters: List<ChapterEntity>,
    isLoading: Boolean,
    activeChapterIndex: Int,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onSwipeToNowPlaying: () -> Unit,
    onChapterClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors

    if (chapters.isEmpty()) {
        Box(
            modifier = modifier
                .eInkHorizontalSwipe(onSwipeLeft = onSwipeToNowPlaying)
                .padding(24.dp),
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

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val captionStyle = EInkTypography.caption
    val rowTitleStyle = EInkTypography.rowTitle
    val heightCache = remember(chapters, density.density, density.fontScale, captionStyle, rowTitleStyle) {
        HashMap<Int, IntArray>()
    }

    EInkPagedContainer(
        currentPage = currentPage,
        onPageChange = onPageChange,
        contentKey = Triple(chapters, captionStyle, rowTitleStyle),
        swipeFlipsPages = false,
        onSwipePastEnd = onSwipeToNowPlaying,
        paginateWithLimit = { availableWidth, availableHeight, stopAfterPages ->
            val widthPx = with(density) { availableWidth.roundToPx() }
            val heightPx = with(density) { availableHeight.roundToPx() }
            val horizPaddingPx = with(density) { 2 * 16.dp.roundToPx() }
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
                val titleWidthPx = (widthPx - horizPaddingPx - gapPx - timeWidthWithIconPx)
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
                    onClick = { onChapterClick(chapter.startTimeMs) },
                )
                EInkDivider(thickness = 1.dp)
            }
        }
    }
}

@Composable
private fun ChapterRow(
    chapter: ChapterEntity,
    isActive: Boolean,
    onClick: () -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val rowBg = if (isActive) {
        if (style.isTonal) colors.surfaceSubtle else colors.ink
    } else {
        colors.background
    }
    val rowTitleFg = if (isActive) {
        if (style.isTonal) colors.accent else colors.background
    } else {
        colors.ink
    }
    val rowTimeFg = if (isActive) rowTitleFg else colors.inkSecondary

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .background(rowBg)
            .semantics { selected = isActive }
            .eInkClickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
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
                    color = rowTitleFg,
                    modifier = Modifier.size(10.dp),
                )
            }
            BasicText(
                text = EInkFormatters.formatClockTime(chapter.startTimeMs),
                style = EInkTypography.caption.copy(
                    color = rowTimeFg,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
        BasicText(
            text = chapter.title,
            style = EInkTypography.rowTitle.copy(color = rowTitleFg),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
