package com.epod.reader.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkPagedContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayRecapSnapshot
import com.epod.reader.ui.XRayTab
import com.epod.reader.ui.XRayUiState
import kotlin.math.ceil

private val PARAGRAPH_BREAK_REGEX = Regex("\\r?\\n\\s*\\r?\\n")

internal sealed interface RecapBlockItem {
    data class SectionText(
        val heading: String?,
        val body: String,
        val isSecondary: Boolean = false,
    ) : RecapBlockItem

    data class OnlineAction(
        val label: String,
        val enabled: Boolean,
        val hint: String?,
        val error: String?,
    ) : RecapBlockItem
}

@Composable
internal fun XRayRecapTabContent(
    activeTab: XRayTab,
    xrayState: XRayUiState,
    snapshot: XRayRecapSnapshot?,
    status: XRayBookIndexStatus,
    isOnline: Boolean,
    canRefineOnline: Boolean,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    onStepRecentBlock: (Int) -> Unit,
    onRecapPageChange: (Int) -> Unit,
    onRecapTotalPagesChange: (Int) -> Unit,
    onRefineCurrentChapter: () -> Unit,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 128)

    Column(modifier = Modifier.fillMaxSize()) {
        if (activeTab == XRayTab.CHAPTERS &&
            status != XRayBookIndexStatus.STALE &&
            status != XRayBookIndexStatus.NOT_INDEXED &&
            snapshot != null &&
            snapshot.recentBlocks.isNotEmpty()
        ) {
            val recentBlocks = snapshot.recentBlocks
            val currentIdx = xrayState.selectedRecentBlockIndex?.let { sel ->
                recentBlocks.indexOfFirst { it.blockIndex == sel }
            }?.takeIf { it >= 0 } ?: recentBlocks.lastIndex
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPadding, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EInkButton(
                    text = "Prev",
                    onClick = { onStepRecentBlock(-1) },
                    enabled = currentIdx > 0,
                    minHeight = 32.dp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    leadingIcon = { fg ->
                        ChevronGlyph(color = fg, directionLeft = true, modifier = Modifier.size(11.dp))
                    },
                )
                BasicText(
                    text = "${currentIdx + 1} / ${recentBlocks.size}",
                    style = EInkTypography.caption.copy(
                        color = colors.ink,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        textAlign = TextAlign.Center,
                    ),
                    modifier = Modifier.weight(1f),
                )
                EInkButton(
                    text = "Next",
                    onClick = { onStepRecentBlock(+1) },
                    enabled = currentIdx < recentBlocks.lastIndex,
                    minHeight = 32.dp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    trailingIcon = { fg ->
                        ChevronGlyph(color = fg, directionLeft = false, modifier = Modifier.size(11.dp))
                    },
                )
            }
        }

        val items = remember(activeTab, xrayState, snapshot, status, isOnline, canRefineOnline) {
            buildRecapItems(
                activeTab = activeTab,
                xrayState = xrayState,
                snapshot = snapshot,
                status = status,
                isOnline = isOnline,
                canRefineOnline = canRefineOnline,
            )
        }

        if (nonEInkMode) {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = 8.dp,
                    bottom = 14.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(items.size) { idx ->
                    RecapBlockItemView(
                        item = items[idx],
                        onRefineCurrentChapter = onRefineCurrentChapter,
                    )
                }
            }
        } else {
            val bodyStyle = EInkTypography.body
            val headingStyle = EInkTypography.rowTitle.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            )
            val captionStyle = EInkTypography.caption
            val buttonStyle = EInkTypography.button
            EInkPagedContainer(
                currentPage = xrayState.recapPage,
                onPageChange = onRecapPageChange,
                contentKey = listOf(items, horizontalPadding, density.fontScale, bodyStyle),
                showPagerBar = true,
                onTotalPagesChanged = onRecapTotalPagesChange,
                paginate = { availableWidth, availableHeight ->
                    val innerWidthPx = with(density) {
                        (availableWidth - horizontalPadding * 2).coerceAtLeast(80.dp).roundToPx()
                    }
                    val heightPx = with(density) { availableHeight.roundToPx() }
                    val safeAvailableHeightPx = (heightPx - with(density) { 12.dp.roundToPx() }).coerceAtLeast(60)
                    val gapPx = with(density) { 10.dp.roundToPx() }
                    val headingGapPx = with(density) { 4.dp.roundToPx() }
                    val buttonMinHeightPx = with(density) { 40.dp.roundToPx() }
                    val buttonPadPx = with(density) { 16.dp.roundToPx() }
                    val buttonHorizPadPx = with(density) { 20.dp.roundToPx() }

                    paginateRecapItems(
                        items = items,
                        innerWidthPx = innerWidthPx,
                        safePageHeightPx = safeAvailableHeightPx,
                        gapPx = gapPx,
                        headingGapPx = headingGapPx,
                        buttonMinHeightPx = buttonMinHeightPx,
                        buttonPadPx = buttonPadPx,
                        bodyStyle = bodyStyle,
                        headingStyle = headingStyle,
                        captionStyle = captionStyle,
                        buttonStyle = buttonStyle,
                        textMeasurer = textMeasurer,
                        buttonHorizPadPx = buttonHorizPadPx,
                    )
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { pageItems, _, _ ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = horizontalPadding, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    pageItems.forEach { item ->
                        RecapBlockItemView(
                            item = item,
                            onRefineCurrentChapter = onRefineCurrentChapter,
                        )
                    }
                }
            }
        }
    }
}

internal fun paginateRecapItems(
    items: List<RecapBlockItem>,
    innerWidthPx: Int,
    safePageHeightPx: Int,
    gapPx: Int,
    headingGapPx: Int,
    buttonMinHeightPx: Int,
    buttonPadPx: Int,
    bodyStyle: TextStyle,
    headingStyle: TextStyle,
    captionStyle: TextStyle,
    buttonStyle: TextStyle,
    textMeasurer: TextMeasurer,
    buttonHorizPadPx: Int = 0,
): List<List<RecapBlockItem>> {
    if (items.isEmpty()) return listOf(emptyList())
    val safeWidth = innerWidthPx.coerceAtLeast(32)
    val safeHeight = safePageHeightPx.coerceAtLeast(1)
    val safeGap = gapPx.coerceAtLeast(0)
    val safeHeadingGap = headingGapPx.coerceAtLeast(0)
    val labelMaxWidth = (safeWidth - buttonHorizPadPx.coerceAtLeast(0)).coerceAtLeast(1)

    val pages = ArrayList<List<RecapBlockItem>>()
    var currentPage = ArrayList<RecapBlockItem>()
    var usedHeightPx = 0

    fun finishPage() {
        if (currentPage.isNotEmpty()) {
            pages.add(currentPage)
            currentPage = ArrayList()
            usedHeightPx = 0
        }
    }

    for (item in items) {
        when (item) {
            is RecapBlockItem.SectionText -> {
                val paragraphs = item.body
                    .split(PARAGRAPH_BREAK_REGEX)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .ifEmpty { listOf(item.body.trim()) }

                for (pIdx in paragraphs.indices) {
                    val para = paragraphs[pIdx]
                    val chunkHeading = if (pIdx == 0) item.heading?.takeIf { it.isNotBlank() } else null
                    val headingHeight = chunkHeading?.let { hdr ->
                        ceil(
                            textMeasurer.measure(
                                text = AnnotatedString(hdr),
                                style = headingStyle,
                                constraints = Constraints(maxWidth = safeWidth),
                            ).size.height.toFloat(),
                        ).toInt() + safeHeadingGap
                    } ?: 0

                    val layout = textMeasurer.measure(
                        text = AnnotatedString(para),
                        style = bodyStyle,
                        constraints = Constraints(maxWidth = safeWidth),
                    )
                    val lineCount = layout.lineCount.coerceAtLeast(1)
                    var firstLine = 0

                    while (firstLine < lineCount) {
                        val gap = if (currentPage.isEmpty()) 0 else safeGap
                        val activeHeading = if (firstLine == 0) chunkHeading else null
                        val activeHeadingH = if (firstLine == 0) headingHeight else 0
                        val lineTop = layout.getLineTop(firstLine)
                        val firstLineH = ceil(layout.getLineBottom(firstLine) - lineTop).toInt().coerceAtLeast(1)

                        if (currentPage.isNotEmpty() && usedHeightPx + gap + activeHeadingH + firstLineH > safeHeight) {
                            finishPage()
                            continue
                        }

                        val sliceBudget = (safeHeight - (usedHeightPx + gap) - activeHeadingH)
                            .coerceAtLeast(firstLineH)
                        var lastLine = firstLine
                        while (lastLine + 1 < lineCount) {
                            val candH = ceil(layout.getLineBottom(lastLine + 1) - lineTop).toInt()
                            if (candH <= sliceBudget) {
                                lastLine++
                            } else {
                                break
                            }
                        }

                        val startChar = layout.getLineStart(firstLine).coerceIn(0, para.length)
                        val rawEndChar = if (lastLine == lineCount - 1) {
                            para.length
                        } else {
                            layout.getLineEnd(lastLine).coerceIn(startChar, para.length)
                        }
                        var trimStart = startChar
                        var trimEnd = rawEndChar
                        while (trimStart < trimEnd && (para[trimStart] == '\n' || para[trimStart] == '\r')) {
                            trimStart++
                        }
                        while (trimEnd > trimStart && (para[trimEnd - 1] == '\n' || para[trimEnd - 1] == '\r' || para[trimEnd - 1] == ' ')) {
                            trimEnd--
                        }
                        val chunkText = para.substring(trimStart, trimEnd)
                        if (chunkText.isNotEmpty() || activeHeading != null) {
                            currentPage.add(
                                RecapBlockItem.SectionText(
                                    heading = activeHeading,
                                    body = chunkText,
                                    isSecondary = item.isSecondary,
                                ),
                            )
                            val sliceH = ceil(layout.getLineBottom(lastLine) - lineTop).toInt().coerceAtLeast(1)
                            usedHeightPx += gap + activeHeadingH + sliceH
                        }

                        firstLine = lastLine + 1
                        if (firstLine < lineCount) {
                            finishPage()
                        }
                    }
                }
            }

            is RecapBlockItem.OnlineAction -> {
                val labelH = ceil(
                    textMeasurer.measure(
                        text = AnnotatedString(item.label),
                        style = buttonStyle,
                        maxLines = 1,
                        constraints = Constraints(maxWidth = labelMaxWidth),
                    ).size.height.toFloat(),
                ).toInt()
                val buttonH = maxOf(buttonMinHeightPx, labelH + buttonPadPx)
                val extraMsg = item.error?.takeIf { it.isNotBlank() } ?: item.hint?.takeIf { it.isNotBlank() }
                val extraH = extraMsg?.let { msg ->
                    val msgStyle = if (!item.error.isNullOrBlank()) {
                        captionStyle.copy(fontWeight = FontWeight.Bold)
                    } else {
                        captionStyle
                    }
                    ceil(
                        textMeasurer.measure(
                            text = AnnotatedString(msg),
                            style = msgStyle,
                            constraints = Constraints(maxWidth = safeWidth),
                        ).size.height.toFloat(),
                    ).toInt() + safeHeadingGap
                } ?: 0
                val actionH = buttonH + extraH

                val gap = if (currentPage.isEmpty()) 0 else safeGap
                if (currentPage.isNotEmpty() && usedHeightPx + gap + actionH > safeHeight) {
                    finishPage()
                }
                val finalGap = if (currentPage.isEmpty()) 0 else safeGap
                currentPage.add(item)
                usedHeightPx += finalGap + actionH
            }
        }
    }
    finishPage()
    return pages.ifEmpty { listOf(emptyList()) }
}

internal fun buildRecapItems(
    activeTab: XRayTab,
    xrayState: XRayUiState,
    snapshot: XRayRecapSnapshot?,
    status: XRayBookIndexStatus,
    isOnline: Boolean,
    canRefineOnline: Boolean,
): List<RecapBlockItem> {
    if (snapshot == null ||
        status == XRayBookIndexStatus.STALE ||
        status == XRayBookIndexStatus.NOT_INDEXED
    ) {
        val msg = when {
            status == XRayBookIndexStatus.STALE ->
                "This book changed since it was last indexed. Re-index to view recaps."
            status == XRayBookIndexStatus.NOT_INDEXED ->
                "Prepare X-Ray above to generate spoiler-free chapter summaries and story recaps."
            else ->
                "Recap will appear as soon as chapters before your current page finish indexing."
        }
        return listOf(RecapBlockItem.SectionText(heading = null, body = msg, isSecondary = true))
    }

    val result = ArrayList<RecapBlockItem>()
    when (activeTab) {
        XRayTab.CHAPTERS -> {
            val recentBlocks = snapshot.recentBlocks
            if (recentBlocks.isEmpty()) {
                result.add(
                    RecapBlockItem.SectionText(
                        heading = null,
                        body = "No chapters before your current reading position are indexed yet.",
                        isSecondary = true,
                    ),
                )
            } else {
                val selected = recentBlocks.firstOrNull { it.blockIndex == xrayState.selectedRecentBlockIndex }
                    ?: recentBlocks.last()
                result.add(
                    RecapBlockItem.SectionText(
                        heading = selected.title,
                        body = selected.blockSummary.orEmpty().ifBlank { "Summary unavailable." },
                    ),
                )
            }
            appendCurrentChapterRefineAction(
                result = result,
                xrayState = xrayState,
                snapshot = snapshot,
                isOnline = isOnline,
                canRefineOnline = canRefineOnline,
            )
        }
        XRayTab.RECAP -> {
            val story = snapshot.storySoFar
            if (story.isNullOrBlank()) {
                result.add(
                    RecapBlockItem.SectionText(
                        heading = null,
                        body = "Story summary up to your current page will appear once prior chapters are indexed.",
                        isSecondary = true,
                    ),
                )
            } else {
                result.add(
                    RecapBlockItem.SectionText(
                        heading = snapshot.lastCompletedBlockTitle?.let { "Up through $it" },
                        body = story,
                    ),
                )
            }
            appendCurrentChapterRefineAction(
                result = result,
                xrayState = xrayState,
                snapshot = snapshot,
                isOnline = isOnline,
                canRefineOnline = canRefineOnline,
            )
        }
        XRayTab.INDEX -> Unit
    }
    return result
}

private fun appendCurrentChapterRefineAction(
    result: MutableList<RecapBlockItem>,
    xrayState: XRayUiState,
    snapshot: XRayRecapSnapshot,
    isOnline: Boolean,
    canRefineOnline: Boolean,
) {
    val refined = xrayState.currentChapterRefinedText?.takeIf {
        xrayState.currentChapterRefinedDocId == snapshot.docId &&
            xrayState.currentChapterRefinedCutoff == snapshot.effectiveCutoff &&
            xrayState.currentChapterRefinedCharOffset == snapshot.leftPageStartCharOffset
    }
    if (!refined.isNullOrBlank()) {
        result.add(
            RecapBlockItem.SectionText(
                heading = snapshot.currentChapterTitle?.let { "Current chapter: $it" }
                    ?: "CURRENT CHAPTER SO FAR",
                body = refined,
            ),
        )
        return
    }
    val completedMeetsCutoff = snapshot.totalBlocks > 0 &&
        snapshot.completedBlocks >= snapshot.cutoffBlockExclusive
    val hint = when {
        !completedMeetsCutoff -> "Wait for indexing to reach your current chapter first."
        !xrayState.hasApiKey -> "Add Gemini API key in Settings to include current chapter."
        !isOnline -> "Offline \u2014 connect to include current chapter."
        else -> null
    }
    result.add(
        RecapBlockItem.OnlineAction(
            label = if (xrayState.isRefiningCurrentChapter) "Generating…" else "Include current chapter",
            enabled = isOnline &&
                xrayState.hasApiKey &&
                canRefineOnline &&
                completedMeetsCutoff &&
                !xrayState.isRefiningCurrentChapter,
            hint = hint,
            error = xrayState.currentChapterRefineError,
        ),
    )
}

@Composable
private fun RecapBlockItemView(
    item: RecapBlockItem,
    onRefineCurrentChapter: () -> Unit,
) {
    val colors = EInkTheme.colors
    when (item) {
        is RecapBlockItem.SectionText -> {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item.heading?.takeIf { it.isNotBlank() }?.let { hdr ->
                        BasicText(
                            text = hdr,
                            style = EInkTypography.rowTitle.copy(
                                color = colors.ink,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                    }
                    BasicText(
                        text = item.body,
                        style = EInkTypography.body.copy(
                            color = if (item.isSecondary) colors.inkSecondary else colors.ink,
                        ),
                    )
                }
            }
        }
        is RecapBlockItem.OnlineAction -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                EInkButton(
                    text = item.label,
                    onClick = onRefineCurrentChapter,
                    filled = false,
                    enabled = item.enabled,
                    minHeight = 40.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                item.error?.takeIf { it.isNotBlank() }?.let { err ->
                    BasicText(
                        text = err,
                        style = EInkTypography.caption.copy(
                            color = colors.danger,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                } ?: item.hint?.takeIf { it.isNotBlank() }?.let { hint ->
                    BasicText(
                        text = hint,
                        style = EInkTypography.caption.copy(color = colors.inkSecondary),
                    )
                }
            }
        }
    }
}
