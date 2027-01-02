package com.epod.podcasts.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkCollapseTopBar
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPagedContainer
import com.epod.eink.ui.components.eInkHorizontalSwipe
import com.epod.eink.ui.components.eInkVerticalSwipe
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.podcasts.ui.NotesChaptersUiState
import com.epod.podcasts.data.media.ShowNotesBlock
import com.epod.podcasts.data.media.TimestampSpan

/**
 * Right sibling pane of `NowPlayingScreen` (`Chapters <-> Now Playing <-> Description`).
 * Swiping right returns to `Now Playing`; tapping `∨ Details` or swiping down collapses straight to `Up Next`.
 */
@Composable
fun DescriptionScreen(
    notesState: NotesChaptersUiState,
    fallbackPodcastTitle: String,
    fallbackEpisodeTitle: String,
    onCollapseToQueue: () -> Unit,
    onSwipeToNowPlaying: () -> Unit,
    onTimestampClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    nonEInkMode: Boolean = false,
    enableDiscreteSwipes: Boolean = !LocalEInkAnimationsEnabled.current,
) {
    val colors = EInkTheme.colors
    var notesPage by remember(notesState.episodeUuid) { mutableIntStateOf(0) }
    val resolvedPodcastTitle = notesState.podcastTitle
        .ifBlank { fallbackPodcastTitle }
        .trim()
    val resolvedEpisodeTitle = notesState.episodeTitle
        .ifBlank { fallbackEpisodeTitle }
        .trim()

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            baseRowPaddingDp = 14.dp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val rowHorizPadDp = screenPadding.rowHorizontalDp

        Column(modifier = Modifier.fillMaxSize()) {
            EInkCollapseTopBar(
                title = "Details",
                collapseContentDescription = "Collapse Details to Up Next",
                onCollapse = onCollapseToQueue,
                onSwipeRight = if (enableDiscreteSwipes) onSwipeToNowPlaying else null,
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
                DescriptionContent(
                    notesState = notesState,
                    podcastTitle = resolvedPodcastTitle,
                    episodeTitle = resolvedEpisodeTitle,
                    currentPage = notesPage,
                    horizontalPadding = rowHorizPadDp,
                    nonEInkMode = nonEInkMode,
                    enableDiscreteSwipes = enableDiscreteSwipes,
                    onPageChange = { notesPage = it },
                    onSwipeToNowPlaying = onSwipeToNowPlaying,
                    onTimestampClick = onTimestampClick,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun DescriptionContent(
    notesState: NotesChaptersUiState,
    podcastTitle: String,
    episodeTitle: String,
    currentPage: Int,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    enableDiscreteSwipes: Boolean,
    onPageChange: (Int) -> Unit,
    onSwipeToNowPlaying: () -> Unit,
    onTimestampClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    val blocks = notesState.showNotes.blocks
    val hasEpisodeHeader = podcastTitle.isNotEmpty() || episodeTitle.isNotEmpty()

    if (blocks.isEmpty()) {
        val placeholderText = if (notesState.isLoading) {
            "Loading description…"
        } else {
            "No description available for this episode."
        }
        Box(
            modifier = modifier.then(
                if (enableDiscreteSwipes) {
                    Modifier.eInkHorizontalSwipe(onSwipeRight = onSwipeToNowPlaying)
                } else {
                    Modifier
                },
            ),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = horizontalPadding)
                    .widthIn(max = 680.dp)
                    .fillMaxSize()
                    .padding(vertical = 10.dp),
            ) {
                if (hasEpisodeHeader) {
                    DescriptionEpisodeHeader(
                        podcastTitle = podcastTitle,
                        episodeTitle = episodeTitle,
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = placeholderText,
                        style = EInkTypography.body.copy(color = colors.inkSecondary),
                    )
                }
            }
        }
        return
    }

    val headingStyle = EInkTypography.heading.copy(color = colors.ink)
    val bodyStyle = EInkTypography.body.copy(color = colors.ink)

    if (nonEInkMode) {
        val listState = rememberLazyListState()
        LaunchedEffect(notesState.episodeUuid) {
            listState.scrollToItem(0)
        }
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = modifier.fillMaxSize(),
        ) {
            if (hasEpisodeHeader) {
                item(key = "__description_header__") {
                    DescriptionEpisodeHeader(
                        podcastTitle = podcastTitle,
                        episodeTitle = episodeTitle,
                        modifier = Modifier
                            .padding(horizontal = horizontalPadding)
                            .widthIn(max = 680.dp)
                            .fillMaxWidth(),
                    )
                }
            }
            emitShowNotesBlocks(
                blocks = blocks,
                headingStyle = headingStyle,
                bodyStyle = bodyStyle,
                horizontalPadding = horizontalPadding,
                onTimestampClick = onTimestampClick,
            )
        }
        return
    }

    ShowNotesPagedBody(
        blocks = blocks,
        podcastTitle = podcastTitle,
        episodeTitle = episodeTitle,
        showEpisodeHeader = hasEpisodeHeader,
        currentPage = currentPage,
        horizontalPadding = horizontalPadding,
        headingStyle = headingStyle,
        bodyStyle = bodyStyle,
        onPageChange = onPageChange,
        onSwipePastStart = if (enableDiscreteSwipes) onSwipeToNowPlaying else null,
        onTimestampClick = onTimestampClick,
        modifier = modifier,
    )
}

internal fun LazyListScope.emitShowNotesBlocks(
    blocks: List<ShowNotesBlock>,
    headingStyle: TextStyle,
    bodyStyle: TextStyle,
    horizontalPadding: Dp,
    onTimestampClick: (Long) -> Unit,
    keyPrefix: String = "__show_notes_block_",
) {
    itemsIndexed(
        items = blocks,
        key = { idx, _ -> "$keyPrefix$idx" },
    ) { _, block ->
        Box(
            modifier = Modifier
                .padding(horizontal = horizontalPadding)
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
        ) {
            ShowNotesBlockText(
                block = block,
                style = if (block.isHeading) headingStyle else bodyStyle,
                onTimestampClick = onTimestampClick,
            )
        }
    }
}

@Composable
internal fun ShowNotesPagedBody(
    blocks: List<ShowNotesBlock>,
    currentPage: Int,
    horizontalPadding: Dp,
    onPageChange: (Int) -> Unit,
    onTimestampClick: (Long) -> Unit,
    modifier: Modifier = Modifier,
    podcastTitle: String = "",
    episodeTitle: String = "",
    showEpisodeHeader: Boolean = false,
    headingStyle: TextStyle = EInkTypography.heading.copy(color = EInkTheme.colors.ink),
    bodyStyle: TextStyle = EInkTypography.body.copy(color = EInkTheme.colors.ink),
    onSwipePastStart: (() -> Unit)? = null,
) {
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val density = LocalDensity.current
    val sectionLabelStyle = EInkTypography.sectionLabel
    val episodeTitleStyle = EInkTypography.episodeTitle
    val hasEpisodeHeader = showEpisodeHeader && (podcastTitle.isNotEmpty() || episodeTitle.isNotEmpty())

    EInkPagedContainer(
        currentPage = currentPage,
        onPageChange = onPageChange,
        swipeFlipsPages = false,
        contentKey = listOf(
            blocks,
            podcastTitle,
            episodeTitle,
            hasEpisodeHeader,
            sectionLabelStyle,
            episodeTitleStyle,
            headingStyle,
            bodyStyle,
            horizontalPadding,
        ),
        onSwipePastStart = onSwipePastStart,
        paginateWithLimit = { availableWidth, availableHeight, stopAfterPages ->
            val innerWidthDp = (availableWidth - horizontalPadding * 2)
                .coerceAtMost(680.dp)
                .coerceAtLeast(1.dp)
            val widthPx = with(density) { innerWidthDp.roundToPx() }
            val heightPx = with(density) { (availableHeight - 20.dp).coerceAtLeast(1.dp).roundToPx() }
            val blockSpacingPx = with(density) { 10.dp.roundToPx() }

            val firstPageHeaderHeightPx = if (hasEpisodeHeader) {
                val measureConstraints = Constraints(maxWidth = widthPx)
                val podcastH = if (podcastTitle.isNotEmpty()) {
                    textMeasurer.measure(
                        text = AnnotatedString(podcastTitle.uppercase()),
                        style = sectionLabelStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        constraints = measureConstraints,
                    ).size.height
                } else {
                    0
                }
                val titleGapPx = if (podcastTitle.isNotEmpty() && episodeTitle.isNotEmpty()) {
                    with(density) { 4.dp.roundToPx() }
                } else {
                    0
                }
                val episodeH = if (episodeTitle.isNotEmpty()) {
                    textMeasurer.measure(
                        text = AnnotatedString(episodeTitle),
                        style = episodeTitleStyle,
                        maxLines = DESCRIPTION_EPISODE_TITLE_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                        constraints = measureConstraints,
                    ).size.height
                } else {
                    0
                }
                val dividerAndGapPx = with(density) {
                    10.dp.roundToPx() + 1.dp.roundToPx().coerceAtLeast(1)
                }
                podcastH + titleGapPx + episodeH + dividerAndGapPx
            } else {
                0
            }

            paginateShowNotesBlocks(
                blocks = blocks,
                textMeasurer = textMeasurer,
                maxWidthPx = widthPx,
                maxHeightPx = heightPx,
                blockSpacingPx = blockSpacingPx,
                headingStyle = headingStyle,
                bodyStyle = bodyStyle,
                firstPageHeaderHeightPx = firstPageHeaderHeightPx,
                stopAfterPages = stopAfterPages,
            )
        },
        modifier = modifier,
    ) { pageBlocks, pageIndex, _ ->
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = horizontalPadding)
                    .widthIn(max = 680.dp)
                    .fillMaxSize()
                    .padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (hasEpisodeHeader && pageIndex == 0) {
                    DescriptionEpisodeHeader(
                        podcastTitle = podcastTitle,
                        episodeTitle = episodeTitle,
                    )
                }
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
}

@Composable
private fun DescriptionEpisodeHeader(
    podcastTitle: String,
    episodeTitle: String,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        if (podcastTitle.isNotEmpty()) {
            BasicText(
                text = podcastTitle.uppercase(),
                style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (podcastTitle.isNotEmpty() && episodeTitle.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
        }
        if (episodeTitle.isNotEmpty()) {
            BasicText(
                text = episodeTitle,
                style = EInkTypography.episodeTitle.copy(color = colors.ink),
                maxLines = DESCRIPTION_EPISODE_TITLE_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        EInkDivider(thickness = 1.dp)
    }
}

internal fun buildShowNotesAnnotatedString(
    block: ShowNotesBlock,
    linkColor: Color = Color.Unspecified,
): AnnotatedString =
    buildAnnotatedString {
        append(block.text)
        for (span in block.timestamps) {
            if (span.startIndex in 0 until span.endIndex && span.endIndex <= block.text.length) {
                addStyle(
                    style = SpanStyle(
                        color = linkColor,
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
internal fun ShowNotesBlockText(
    block: ShowNotesBlock,
    style: TextStyle,
    onTimestampClick: (Long) -> Unit,
) {
    val linkColor = EInkTheme.colors.accent
    val latestOnTimestampClick by rememberUpdatedState(onTimestampClick)
    val annotated = remember(block, linkColor) {
        buildShowNotesAnnotatedString(block, linkColor = linkColor)
    }

    var layoutResult by remember(annotated) { mutableStateOf<TextLayoutResult?>(null) }

    val gestureModifier = if (block.timestamps.isNotEmpty()) {
        Modifier
            .semantics {
                customActions = block.timestamps.map { span ->
                    CustomAccessibilityAction("Seek to ${span.label}") {
                        latestOnTimestampClick(span.positionMs)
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
                        latestOnTimestampClick(hit.positionMs)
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

internal interface ShowNotesLineLayout {
    val heightPx: Int
    val lineCount: Int
    fun getLineTop(lineIndex: Int): Float
    fun getLineBottom(lineIndex: Int): Float
    fun getLineStart(lineIndex: Int): Int
    fun getLineEnd(lineIndex: Int, visibleEnd: Boolean): Int
}

internal fun interface ShowNotesBlockMeasurer {
    fun measure(block: ShowNotesBlock): ShowNotesLineLayout
}

internal fun paginateShowNotesBlocks(
    blocks: List<ShowNotesBlock>,
    textMeasurer: TextMeasurer,
    maxWidthPx: Int,
    maxHeightPx: Int,
    blockSpacingPx: Int,
    headingStyle: TextStyle,
    bodyStyle: TextStyle,
    firstPageHeaderHeightPx: Int = 0,
    stopAfterPages: Int = Int.MAX_VALUE,
): List<List<ShowNotesBlock>> {
    val constraints = Constraints(maxWidth = maxWidthPx)
    val measurer = ShowNotesBlockMeasurer { block ->
        val style = if (block.isHeading) headingStyle else bodyStyle
        val result = textMeasurer.measure(
            buildShowNotesAnnotatedString(block),
            style = style,
            constraints = constraints,
        )
        object : ShowNotesLineLayout {
            override val heightPx: Int get() = result.size.height
            override val lineCount: Int get() = result.lineCount
            override fun getLineTop(lineIndex: Int): Float = result.getLineTop(lineIndex)
            override fun getLineBottom(lineIndex: Int): Float = result.getLineBottom(lineIndex)
            override fun getLineStart(lineIndex: Int): Int = result.getLineStart(lineIndex)
            override fun getLineEnd(lineIndex: Int, visibleEnd: Boolean): Int =
                result.getLineEnd(lineIndex, visibleEnd = visibleEnd)
        }
    }
    return paginateShowNotesBlocksWithMeasurer(
        blocks = blocks,
        measurer = measurer,
        maxHeightPx = maxHeightPx,
        blockSpacingPx = blockSpacingPx,
        firstPageHeaderHeightPx = firstPageHeaderHeightPx,
        stopAfterPages = stopAfterPages,
    )
}

internal fun paginateShowNotesBlocksWithMeasurer(
    blocks: List<ShowNotesBlock>,
    measurer: ShowNotesBlockMeasurer,
    maxHeightPx: Int,
    blockSpacingPx: Int,
    firstPageHeaderHeightPx: Int = 0,
    stopAfterPages: Int = Int.MAX_VALUE,
): List<List<ShowNotesBlock>> {
    val maxPages = stopAfterPages.coerceAtLeast(1)
    val hasPageLimit = stopAfterPages < Int.MAX_VALUE
    val pages = mutableListOf<List<ShowNotesBlock>>()
    var currentPage = mutableListOf<ShowNotesBlock>()
    var hasHeaderOnCurrentPage = firstPageHeaderHeightPx > 0
    var usedHeight = firstPageHeaderHeightPx.coerceAtLeast(0)

    for (blockIdx in blocks.indices) {
        val block = blocks[blockIdx]
        val measured = measurer.measure(block)
        val totalLines = measured.lineCount

        if (totalLines <= 0) {
            val spacingBefore = if (currentPage.isNotEmpty() || hasHeaderOnCurrentPage) blockSpacingPx else 0
            val availableForBlock = maxHeightPx - usedHeight - spacingBefore
            val pageIsCompletelyEmpty = currentPage.isEmpty() && !hasHeaderOnCurrentPage
            if (measured.heightPx <= availableForBlock || pageIsCompletelyEmpty) {
                currentPage.add(block)
                usedHeight += spacingBefore + measured.heightPx
            } else {
                pages.add(currentPage)
                if (hasPageLimit) {
                    if (pages.size >= maxPages) return pages
                    if (pages.size + 1 >= maxPages) {
                        pages.add(listOf(block))
                        return pages
                    }
                }
                currentPage = mutableListOf(block)
                hasHeaderOnCurrentPage = false
                usedHeight = measured.heightPx
            }
            continue
        }

        var startLine = 0
        while (startLine < totalLines) {
            val isFirstSlice = startLine == 0
            val sliceCharStart = if (isFirstSlice) 0 else measured.getLineStart(startLine)
            val remainingLines = totalLines - startLine
            val baseTop = measured.getLineTop(startLine)
            val remainingHeightPx = if (isFirstSlice) {
                measured.heightPx
            } else {
                kotlin.math.ceil((measured.getLineBottom(totalLines - 1) - baseTop).toDouble())
                    .toInt()
                    .coerceAtLeast(0)
            }
            val spacingBefore = if (currentPage.isNotEmpty() || hasHeaderOnCurrentPage) blockSpacingPx else 0
            val availableForBlock = maxHeightPx - usedHeight - spacingBefore
            val pageIsCompletelyEmpty = currentPage.isEmpty() && !hasHeaderOnCurrentPage

            if (remainingHeightPx <= availableForBlock || (pageIsCompletelyEmpty && remainingLines <= 1)) {
                val activeSlice = if (isFirstSlice) {
                    block
                } else {
                    sliceBlockRangeWithTimestamps(
                        block = block,
                        charStart = sliceCharStart,
                        charEnd = block.text.length,
                        isFirstLineOfBlock = false,
                    )
                }
                if (activeSlice != null) {
                    currentPage.add(activeSlice)
                    usedHeight += spacingBefore + remainingHeightPx
                }
                startLine = totalLines
            } else {
                var fitEndIdx = startLine - 1
                while (fitEndIdx + 1 < totalLines &&
                    (measured.getLineBottom(fitEndIdx + 1) - baseTop) <= availableForBlock
                ) {
                    fitEndIdx++
                }
                val fitLineCount = fitEndIdx - startLine + 1
                val minLinesToSplit = if (currentPage.isEmpty()) 1 else 2

                if (fitLineCount >= minLinesToSplit && fitEndIdx + 1 < totalLines) {
                    val splitCharEnd = measured.getLineEnd(fitEndIdx, visibleEnd = true).coerceAtLeast(sliceCharStart)
                    val nextLineStart = fitEndIdx + 1
                    val nextCharStart = measured.getLineStart(nextLineStart)
                    val headSlice = sliceBlockRangeWithTimestamps(
                        block = block,
                        charStart = sliceCharStart,
                        charEnd = splitCharEnd,
                        isFirstLineOfBlock = isFirstSlice,
                    )
                    if (headSlice != null) {
                        currentPage.add(headSlice)
                    }
                    if (currentPage.isNotEmpty() || hasHeaderOnCurrentPage) {
                        pages.add(currentPage)
                    }
                    if (hasPageLimit) {
                        if (pages.size >= maxPages) return pages
                        val tailPreview = sliceBlockRangeWithTimestamps(
                            block = block,
                            charStart = nextCharStart,
                            charEnd = block.text.length,
                            isFirstLineOfBlock = false,
                        )
                        if (tailPreview != null && pages.size + 1 >= maxPages) {
                            pages.add(listOf(tailPreview))
                            return pages
                        }
                    }
                    currentPage = mutableListOf()
                    hasHeaderOnCurrentPage = false
                    usedHeight = 0
                    startLine = nextLineStart
                } else if (!pageIsCompletelyEmpty) {
                    pages.add(currentPage)
                    if (hasPageLimit) {
                        if (pages.size >= maxPages) return pages
                        if (pages.size + 1 >= maxPages) {
                            val activeSlice = if (isFirstSlice) {
                                block
                            } else {
                                sliceBlockRangeWithTimestamps(
                                    block = block,
                                    charStart = sliceCharStart,
                                    charEnd = block.text.length,
                                    isFirstLineOfBlock = false,
                                )
                            }
                            if (activeSlice != null) {
                                pages.add(listOf(activeSlice))
                            }
                            return pages
                        }
                    }
                    currentPage = mutableListOf()
                    hasHeaderOnCurrentPage = false
                    usedHeight = 0
                } else {
                    // Fresh empty page where even 1 line exceeds maxHeightPx: take 1 line to guarantee forward progress
                    val firstLineEnd = measured.getLineEnd(startLine, visibleEnd = true).coerceAtLeast(sliceCharStart)
                    val nextLineStart = startLine + 1
                    val headSlice = sliceBlockRangeWithTimestamps(
                        block = block,
                        charStart = sliceCharStart,
                        charEnd = firstLineEnd,
                        isFirstLineOfBlock = isFirstSlice,
                    )
                    if (headSlice != null) {
                        pages.add(listOf(headSlice))
                    }
                    if (hasPageLimit) {
                        if (pages.size >= maxPages) return pages
                        val tailPreview = if (nextLineStart < totalLines) {
                            sliceBlockRangeWithTimestamps(
                                block = block,
                                charStart = measured.getLineStart(nextLineStart),
                                charEnd = block.text.length,
                                isFirstLineOfBlock = false,
                            )
                        } else {
                            null
                        }
                        val nextOverflowItem = tailPreview ?: blocks.getOrNull(blockIdx + 1)
                        if (nextOverflowItem != null && pages.size + 1 >= maxPages) {
                            pages.add(listOf(nextOverflowItem))
                            return pages
                        }
                    }
                    startLine = nextLineStart
                }
            }
        }
    }

    if ((currentPage.isNotEmpty() || (pages.isEmpty() && hasHeaderOnCurrentPage)) && pages.size < maxPages) {
        pages.add(currentPage)
    }
    return pages.ifEmpty { listOf(emptyList()) }
}

private const val DESCRIPTION_EPISODE_TITLE_MAX_LINES = 4
