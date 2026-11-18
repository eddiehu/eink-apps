package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.epod.podcasts.data.ChapterEntity
import com.epod.podcasts.data.ChapterExtractor
import com.epod.podcasts.data.ShowNotesBlock
import com.epod.podcasts.data.TimestampSpan
import com.epod.podcasts.playback.PlaybackState
import com.epod.podcasts.ui.NotesChaptersUiState
import com.epod.podcasts.ui.NotesTab
import com.epod.podcasts.ui.components.EInkDivider
import com.epod.podcasts.ui.components.EInkFormatters
import com.epod.podcasts.ui.components.EInkPagedContainer
import com.epod.podcasts.ui.components.EInkSegmentedToggle
import com.epod.podcasts.ui.components.VerticalChevronGlyph
import com.epod.podcasts.ui.components.eInkClickable
import com.epod.podcasts.ui.components.eInkHorizontalSwipe
import com.epod.podcasts.ui.components.eInkVerticalSwipe
import com.epod.podcasts.ui.theme.EInkTheme
import com.epod.podcasts.ui.theme.EInkTypography

@Composable
fun NotesChaptersScreen(
    notesState: NotesChaptersUiState,
    playbackState: PlaybackState,
    initialTab: NotesTab,
    onBackToPlayer: () -> Unit,
    onSeekAndReturnToPlayer: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    var selectedTab by remember(notesState.episodeUuid, initialTab) { mutableStateOf(initialTab) }
    var notesPage by remember(notesState.episodeUuid) { mutableIntStateOf(0) }
    var chaptersPage by remember(notesState.episodeUuid) { mutableIntStateOf(0) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 46.dp)
                .background(colors.background)
                .eInkVerticalSwipe(onSwipeDown = onBackToPlayer)
                .padding(start = 10.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 32.dp)
                    .eInkClickable(
                        contentDescription = "Collapse details to Now Playing",
                        onClick = onBackToPlayer,
                    )
                    .padding(start = 2.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VerticalChevronGlyph(
                    color = colors.ink,
                    directionDown = true,
                    modifier = Modifier.size(16.dp),
                )
                BasicText(
                    text = "Details",
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            EInkSegmentedToggle(
                options = listOf("Description", "Chapters (${notesState.chapters.size})"),
                selectedIndex = if (selectedTab == NotesTab.NOTES) 0 else 1,
                onSelect = { idx ->
                    selectedTab = if (idx == 0) NotesTab.NOTES else NotesTab.CHAPTERS
                },
                minHeight = 32.dp,
                horizontalPadding = 4.dp,
                useEqualWeights = true,
                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.width(200.dp),
            )
        }
        EInkDivider(thickness = 2.dp)

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .eInkVerticalSwipe(onSwipeDown = onBackToPlayer),
        ) {
            when (selectedTab) {
                NotesTab.NOTES -> {
                    NotesTabContent(
                        notesState = notesState,
                        currentPage = notesPage,
                        onPageChange = { notesPage = it },
                        onSwipeToChapters = {
                            chaptersPage = 0
                            selectedTab = NotesTab.CHAPTERS
                        },
                        onTimestampClick = onSeekAndReturnToPlayer,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                NotesTab.CHAPTERS -> {
                    ChaptersTabContent(
                        chapters = notesState.chapters,
                        positionMs = playbackState.positionMs,
                        currentPage = chaptersPage,
                        onPageChange = { chaptersPage = it },
                        onSwipeToDescription = { selectedTab = NotesTab.NOTES },
                        onChapterClick = onSeekAndReturnToPlayer,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun NotesTabContent(
    notesState: NotesChaptersUiState,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onSwipeToChapters: () -> Unit,
    onTimestampClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val blocks = notesState.showNotes.blocks

    if (notesState.isLoading && blocks.isEmpty()) {
        Box(
            modifier = modifier.eInkHorizontalSwipe(onSwipeLeft = onSwipeToChapters),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "Loading description…",
                style = EInkTypography.body.copy(color = colors.ink),
            )
        }
        return
    }

    if (blocks.isEmpty()) {
        Box(
            modifier = modifier
                .eInkHorizontalSwipe(onSwipeLeft = onSwipeToChapters)
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "No description available for this episode.",
                style = EInkTypography.body.copy(color = colors.ink),
            )
        }
        return
    }

    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val density = LocalDensity.current
    val headingStyle = EInkTypography.heading.copy(color = colors.ink)
    val bodyStyle = EInkTypography.body.copy(color = colors.ink)

    EInkPagedContainer(
        currentPage = currentPage,
        onPageChange = onPageChange,
        onSwipePastEnd = onSwipeToChapters,
        paginate = { availableWidth, availableHeight ->
            val widthPx = with(density) { (availableWidth - 28.dp).coerceAtLeast(1.dp).roundToPx() }
            val heightPx = with(density) { (availableHeight - 20.dp).coerceAtLeast(1.dp).roundToPx() }
            val blockSpacingPx = with(density) { 10.dp.roundToPx() }
            remember(blocks, widthPx, heightPx, density.fontScale, colors.ink) {
                paginateShowNotesBlocks(
                    blocks = blocks,
                    textMeasurer = textMeasurer,
                    maxWidthPx = widthPx,
                    maxHeightPx = heightPx,
                    blockSpacingPx = blockSpacingPx,
                    headingStyle = headingStyle,
                    bodyStyle = bodyStyle,
                )
            }
        },
        modifier = modifier,
    ) { pageBlocks, _, _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            pageBlocks.forEach { block ->
                ShowNotesBlockText(
                    block = block,
                    style = if (block.isHeading) headingStyle else bodyStyle,
                    onTimestampClick = onTimestampClick,
                )
            }
        }
    }
}

internal fun buildShowNotesAnnotatedString(block: ShowNotesBlock): AnnotatedString =
    buildAnnotatedString {
        append(block.text)
        for (span in block.timestamps) {
            if (span.startIndex in 0 until span.endIndex && span.endIndex <= block.text.length) {
                addStyle(
                    style = SpanStyle(
                        fontWeight = FontWeight.Bold,
                        textDecoration = TextDecoration.Underline,
                    ),
                    start = span.startIndex,
                    end = span.endIndex,
                )
            }
        }
    }

@Composable
private fun ShowNotesBlockText(
    block: ShowNotesBlock,
    style: TextStyle,
    onTimestampClick: (Long) -> Unit,
) {
    val annotated = remember(block) { buildShowNotesAnnotatedString(block) }

    var layoutResult by remember(annotated) { mutableStateOf<TextLayoutResult?>(null) }

    val gestureModifier = if (block.timestamps.isNotEmpty()) {
        Modifier
            .semantics {
                customActions = block.timestamps.map { span ->
                    CustomAccessibilityAction("Seek to ${span.label}") {
                        onTimestampClick(span.positionMs)
                        true
                    }
                }
            }
            .pointerInput(block.timestamps) {
                detectTapGestures { offset ->
                    val layout = layoutResult ?: return@detectTapGestures
                    val charIndex = layout.getOffsetForPosition(offset)
                    val hit = block.timestamps.firstOrNull { charIndex in it.startIndex until it.endIndex }
                    if (hit != null) {
                        onTimestampClick(hit.positionMs)
                    }
                }
            }
    } else {
        Modifier
    }

    BasicText(
        text = annotated,
        style = style,
        onTextLayout = { layoutResult = it },
        modifier = Modifier
            .fillMaxWidth()
            .then(gestureModifier),
    )
}

@Composable
private fun ChaptersTabContent(
    chapters: List<ChapterEntity>,
    positionMs: Long,
    currentPage: Int,
    onPageChange: (Int) -> Unit,
    onSwipeToDescription: () -> Unit,
    onChapterClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors

    if (chapters.isEmpty()) {
        Box(
            modifier = modifier
                .eInkHorizontalSwipe(onSwipeRight = onSwipeToDescription)
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = "No chapters found for this episode.",
                style = EInkTypography.body.copy(color = colors.ink),
            )
        }
        return
    }

    val activeIdx = ChapterExtractor.activeChapterIndexAt(chapters, positionMs)
    val density = LocalDensity.current
    val fontScale = density.fontScale
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)

    EInkPagedContainer(
        currentPage = currentPage,
        onPageChange = onPageChange,
        onSwipePastStart = onSwipeToDescription,
        paginate = { availableWidth, availableHeight ->
            val widthPx = with(density) { availableWidth.roundToPx() }
            val heightPx = with(density) { availableHeight.roundToPx() }
            val horizPaddingPx = with(density) { 2 * 16.dp.roundToPx() }
            val gapPx = with(density) { 10.dp.roundToPx() }
            val minTitleWidthPx = with(density) { 60.dp.roundToPx() }
            val verticalPaddingPx = with(density) { 2 * 10.dp.roundToPx() }
            val minRowHeightPx = with(density) { 48.dp.roundToPx() }
            val dividerPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }

            remember(chapters, activeIdx, widthPx, heightPx, fontScale) {
                EInkFormatters.paginateItemsByHeight(
                    items = chapters.withIndex().toList(),
                    availableHeightPx = heightPx,
                ) { indexedChapter ->
                    val isActive = indexedChapter.index == activeIdx
                    val chapter = indexedChapter.value
                    val timeLabel = if (isActive) {
                        "▶ ${EInkFormatters.formatClockTime(chapter.startTimeMs)}"
                    } else {
                        EInkFormatters.formatClockTime(chapter.startTimeMs)
                    }
                    val timeSize = textMeasurer.measure(
                        text = AnnotatedString(timeLabel),
                        style = EInkTypography.caption,
                        maxLines = 1,
                    ).size
                    val titleWidthPx = (widthPx - horizPaddingPx - gapPx - timeSize.width)
                        .coerceAtLeast(minTitleWidthPx)
                    val titleHeight = textMeasurer.measure(
                        text = AnnotatedString(chapter.title),
                        style = EInkTypography.rowTitle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        constraints = Constraints(maxWidth = titleWidthPx),
                    ).size.height

                    val rowBoxPx = maxOf(
                        minRowHeightPx,
                        verticalPaddingPx + maxOf(timeSize.height, titleHeight),
                    )
                    rowBoxPx + dividerPx
                }
            }
        },
        modifier = modifier,
    ) { pageItems, _, _ ->
        Column(modifier = Modifier.fillMaxSize()) {
            pageItems.forEach { indexedChapter ->
                val isActive = indexedChapter.index == activeIdx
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
    val rowBg = if (isActive) colors.ink else colors.background
    val rowFg = if (isActive) colors.background else colors.ink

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
        BasicText(
            text = if (isActive) "▶ ${EInkFormatters.formatClockTime(chapter.startTimeMs)}" else EInkFormatters.formatClockTime(chapter.startTimeMs),
            style = EInkTypography.caption.copy(color = rowFg),
            maxLines = 1,
        )
        BasicText(
            text = chapter.title,
            style = EInkTypography.rowTitle.copy(color = rowFg),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

private data class MeasuredNotesBlock(
    val block: ShowNotesBlock,
    val heightPx: Int,
)

internal fun sliceBlockRangeWithTimestamps(
    block: ShowNotesBlock,
    charStart: Int,
    charEnd: Int,
    isFirstLineOfBlock: Boolean,
): ShowNotesBlock? {
    val safeStart = charStart.coerceIn(0, block.text.length)
    val safeEnd = charEnd.coerceIn(safeStart, block.text.length)
    val sliceText = block.text.substring(safeStart, safeEnd).trimEnd()
    if (sliceText.isEmpty()) return null
    val sliceTimestamps = block.timestamps.mapNotNull { span ->
        if (span.startIndex >= safeStart && span.endIndex <= safeStart + sliceText.length) {
            TimestampSpan(
                startIndex = span.startIndex - safeStart,
                endIndex = span.endIndex - safeStart,
                label = span.label,
                positionMs = span.positionMs,
            )
        } else {
            null
        }
    }
    return ShowNotesBlock(
        text = sliceText,
        isHeading = block.isHeading,
        isBullet = block.isBullet && isFirstLineOfBlock,
        timestamps = sliceTimestamps,
    )
}

private fun paginateShowNotesBlocks(
    blocks: List<ShowNotesBlock>,
    textMeasurer: TextMeasurer,
    maxWidthPx: Int,
    maxHeightPx: Int,
    blockSpacingPx: Int,
    headingStyle: TextStyle,
    bodyStyle: TextStyle,
): List<List<ShowNotesBlock>> {
    val measuredBlocks = mutableListOf<MeasuredNotesBlock>()
    val constraints = Constraints(maxWidth = maxWidthPx)

    // Split oversized paragraphs across lines so zero text ever clips off the bottom
    for (block in blocks) {
        val style = if (block.isHeading) headingStyle else bodyStyle
        val annotated = buildShowNotesAnnotatedString(block)
        val measured = textMeasurer.measure(annotated, style = style, constraints = constraints)
        if (measured.size.height <= maxHeightPx || measured.lineCount <= 1) {
            measuredBlocks.add(MeasuredNotesBlock(block, measured.size.height))
        } else {
            var lineStartIdx = 0
            while (lineStartIdx < measured.lineCount) {
                var lineEndIdx = lineStartIdx
                val baseTop = measured.getLineTop(lineStartIdx)
                while (lineEndIdx + 1 < measured.lineCount &&
                    (measured.getLineBottom(lineEndIdx + 1) - baseTop) <= maxHeightPx
                ) {
                    lineEndIdx++
                }
                val charStart = measured.getLineStart(lineStartIdx)
                val charEnd = measured.getLineEnd(lineEndIdx, visibleEnd = true).coerceAtLeast(charStart)
                val sliced = sliceBlockRangeWithTimestamps(
                    block = block,
                    charStart = charStart,
                    charEnd = charEnd,
                    isFirstLineOfBlock = lineStartIdx == 0,
                )
                if (sliced != null) {
                    val sliceHeight = textMeasurer.measure(
                        buildShowNotesAnnotatedString(sliced),
                        style = style,
                        constraints = constraints,
                    ).size.height
                    measuredBlocks.add(MeasuredNotesBlock(sliced, sliceHeight))
                }
                lineStartIdx = lineEndIdx + 1
            }
        }
    }

    val pages = mutableListOf<List<ShowNotesBlock>>()
    var currentPage = mutableListOf<ShowNotesBlock>()
    var usedHeight = 0

    for (measuredBlock in measuredBlocks) {
        val blockHeight = measuredBlock.heightPx
        val addition = if (currentPage.isEmpty()) blockHeight else blockSpacingPx + blockHeight

        if (currentPage.isNotEmpty() && usedHeight + addition > maxHeightPx) {
            pages.add(currentPage)
            currentPage = mutableListOf(measuredBlock.block)
            usedHeight = blockHeight
        } else {
            currentPage.add(measuredBlock.block)
            usedHeight += addition
        }
    }
    if (currentPage.isNotEmpty()) {
        pages.add(currentPage)
    }
    return pages.ifEmpty { listOf(emptyList()) }
}
