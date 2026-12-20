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
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayRecapSnapshot
import com.epod.reader.ui.XRayRecapMode
import com.epod.reader.ui.XRayUiState
import com.epod.reader.ui.components.EInkFormatters
import kotlin.math.roundToInt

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
        val isCurrentChapterAction: Boolean,
    ) : RecapBlockItem
}

@Composable
internal fun XRayRecapTabContent(
    xrayState: XRayUiState,
    snapshot: XRayRecapSnapshot?,
    status: XRayBookIndexStatus,
    isOnline: Boolean,
    canRefineOnline: Boolean,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    onSelectRecapMode: (XRayRecapMode) -> Unit,
    onStepRecentBlock: (Int) -> Unit,
    onRecapPageChange: (Int) -> Unit,
    onRecapTotalPagesChange: (Int) -> Unit,
    onRefineCurrentChapter: () -> Unit,
    onRefineExactSession: () -> Unit,
) {
    val colors = EInkTheme.colors
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 128)

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EInkSegmentedToggle(
                options = XRayRecapMode.entries.map { it.label },
                selectedIndex = XRayRecapMode.entries.indexOf(xrayState.recapMode).coerceAtLeast(0),
                onSelect = { idx ->
                    XRayRecapMode.entries.getOrNull(idx)?.let(onSelectRecapMode)
                },
                minHeight = 36.dp,
                horizontalPadding = 4.dp,
                maxLines = 2,
                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.fillMaxWidth(),
            )

            if (xrayState.recapMode == XRayRecapMode.RECENT &&
                snapshot != null &&
                snapshot.recentBlocks.isNotEmpty()
            ) {
                val recentBlocks = snapshot.recentBlocks
                val currentIdx = xrayState.selectedRecentBlockIndex?.let { sel ->
                    recentBlocks.indexOfFirst { it.blockIndex == sel }
                }?.takeIf { it >= 0 } ?: recentBlocks.lastIndex
                Row(
                    modifier = Modifier.fillMaxWidth(),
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
        }

        val items = remember(xrayState, snapshot, status, isOnline, canRefineOnline) {
            buildRecapItems(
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
                    top = 4.dp,
                    bottom = 14.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(items.size) { idx ->
                    RecapBlockItemView(
                        item = items[idx],
                        onRefineCurrentChapter = onRefineCurrentChapter,
                        onRefineExactSession = onRefineExactSession,
                    )
                }
            }
        } else {
            val bodyStyle = EInkTypography.body
            val headingStyle = EInkTypography.rowTitle.copy(fontWeight = FontWeight.Bold)
            val captionStyle = EInkTypography.caption
            EInkPagedContainer(
                currentPage = xrayState.recapPage,
                onPageChange = onRecapPageChange,
                contentKey = Triple(items, horizontalPadding, density.fontScale),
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
                    val buttonHeightPx = with(density) { 46.dp.roundToPx() }

                    val splitItems = splitRecapSectionItemsForPagination(
                        items = items,
                        innerWidthPx = innerWidthPx,
                        safePageHeightPx = safeAvailableHeightPx,
                        gapPx = gapPx,
                        headingGapPx = headingGapPx,
                        bodyStyle = bodyStyle,
                        headingStyle = headingStyle,
                        textMeasurer = textMeasurer,
                    )

                    paginateItemsByHeight(
                        items = splitItems,
                        availableHeightPx = safeAvailableHeightPx,
                    ) { item ->
                        when (item) {
                            is RecapBlockItem.SectionText -> {
                                val hH = item.heading?.takeIf { it.isNotBlank() }?.let { hdr ->
                                    textMeasurer.measure(
                                        text = AnnotatedString(hdr),
                                        style = headingStyle,
                                        constraints = Constraints(maxWidth = innerWidthPx),
                                    ).size.height + headingGapPx
                                } ?: 0
                                val bH = textMeasurer.measure(
                                    text = AnnotatedString(item.body),
                                    style = bodyStyle,
                                    constraints = Constraints(maxWidth = innerWidthPx),
                                ).size.height
                                hH + bH + gapPx
                            }
                            is RecapBlockItem.OnlineAction -> {
                                val extraText = item.error ?: item.hint
                                val hintH = extraText?.let { msg ->
                                    textMeasurer.measure(
                                        text = AnnotatedString(msg),
                                        style = captionStyle,
                                        constraints = Constraints(maxWidth = innerWidthPx),
                                    ).size.height + headingGapPx
                                } ?: 0
                                buttonHeightPx + hintH + gapPx
                            }
                        }
                    }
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
                            onRefineExactSession = onRefineExactSession,
                        )
                    }
                }
            }
        }
    }
}

private fun splitRecapSectionItemsForPagination(
    items: List<RecapBlockItem>,
    innerWidthPx: Int,
    safePageHeightPx: Int,
    gapPx: Int,
    headingGapPx: Int,
    bodyStyle: TextStyle,
    headingStyle: TextStyle,
    textMeasurer: TextMeasurer,
): List<RecapBlockItem> {
    val result = ArrayList<RecapBlockItem>(items.size)
    for (item in items) {
        if (item !is RecapBlockItem.SectionText) {
            result.add(item)
            continue
        }
        val paragraphs = item.body
            .split(PARAGRAPH_BREAK_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(item.body.trim()) }

        for (pIdx in paragraphs.indices) {
            val para = paragraphs[pIdx]
            val chunkHeading = if (pIdx == 0) item.heading else null
            val headingHeight = chunkHeading?.takeIf { it.isNotBlank() }?.let { hdr ->
                textMeasurer.measure(
                    text = AnnotatedString(hdr),
                    style = headingStyle,
                    constraints = Constraints(maxWidth = innerWidthPx),
                ).size.height + headingGapPx
            } ?: 0

            val layout = textMeasurer.measure(
                text = AnnotatedString(para),
                style = bodyStyle,
                constraints = Constraints(maxWidth = innerWidthPx),
            )
            if (headingHeight + layout.size.height + gapPx <= safePageHeightPx) {
                result.add(
                    RecapBlockItem.SectionText(
                        heading = chunkHeading,
                        body = para,
                        isSecondary = item.isSecondary,
                    ),
                )
                continue
            }

            val lineCount = layout.lineCount.coerceAtLeast(1)
            var firstLine = 0
            while (firstLine < lineCount) {
                val activeHeading = if (firstLine == 0) chunkHeading else null
                val activeHeadingH = if (firstLine == 0) headingHeight else 0
                val lineTop = layout.getLineTop(firstLine)
                val firstLineH = (layout.getLineBottom(firstLine) - lineTop).coerceAtLeast(1f)
                val chunkBudget = (safePageHeightPx - activeHeadingH - gapPx)
                    .coerceAtLeast(firstLineH.roundToInt())

                var lastLine = firstLine
                while (lastLine + 1 < lineCount) {
                    val nextH = layout.getLineBottom(lastLine + 1) - lineTop
                    if (nextH <= chunkBudget) {
                        lastLine++
                    } else {
                        break
                    }
                }

                val startChar = layout.getLineStart(firstLine).coerceIn(0, para.length)
                val endChar = if (lastLine == lineCount - 1) {
                    para.length
                } else {
                    layout.getLineEnd(lastLine).coerceIn(startChar, para.length)
                }
                val chunkText = para.substring(startChar, endChar).trim()
                if (chunkText.isNotEmpty()) {
                    result.add(
                        RecapBlockItem.SectionText(
                            heading = activeHeading,
                            body = chunkText,
                            isSecondary = item.isSecondary,
                        ),
                    )
                }
                firstLine = lastLine + 1
            }
        }
    }
    return result
}

internal fun buildRecapItems(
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
                "Prepare X-Ray above to generate spoiler-free chapter and session recaps."
            else ->
                "Recap will appear as soon as chapters before your current page finish indexing."
        }
        return listOf(RecapBlockItem.SectionText(heading = null, body = msg, isSecondary = true))
    }

    val result = ArrayList<RecapBlockItem>()
    when (xrayState.recapMode) {
        XRayRecapMode.LAST_SESSION -> {
            val session = snapshot.lastSession
            val summaries = snapshot.lastSessionSummaries
            if (session == null || summaries.isEmpty()) {
                result.add(
                    RecapBlockItem.SectionText(
                        heading = null,
                        body = if (snapshot.effectiveCutoff <= 0) {
                            "No indexed chapters precede your current page yet."
                        } else {
                            "No completed reading session recorded for this book yet."
                        },
                        isSecondary = true,
                    ),
                )
            } else {
                val mins = (session.durationSeconds / 60).coerceAtLeast(1)
                val startPct = EInkFormatters.formatProgressPercent(session.startProgress)
                val endPct = EInkFormatters.formatProgressPercent(session.endProgress)
                result.add(
                    RecapBlockItem.SectionText(
                        heading = "Last session \u00B7 ${mins}m \u00B7 $startPct% \u2192 $endPct%",
                        body = summaries.joinToString("\n\n") { blk ->
                            "${blk.title}: ${blk.blockSummary.orEmpty()}"
                        },
                    ),
                )
                val refined = xrayState.exactSessionRefinedText?.takeIf {
                    xrayState.exactSessionRefinedDocId == snapshot.docId &&
                        xrayState.exactSessionRefinedSessionId == session.sessionId
                }
                if (!refined.isNullOrBlank()) {
                    result.add(
                        RecapBlockItem.SectionText(
                            heading = "EXACT SESSION RECAP",
                            body = refined,
                        ),
                    )
                } else {
                    val hint = when {
                        !xrayState.hasApiKey -> "Add Gemini API key in Settings to refine online."
                        !isOnline -> "Offline \u2014 online refinement unavailable."
                        else -> null
                    }
                    result.add(
                        RecapBlockItem.OnlineAction(
                            label = if (xrayState.isRefiningExactSession) "Refining…" else "Refine exact session",
                            enabled = isOnline &&
                                xrayState.hasApiKey &&
                                canRefineOnline &&
                                !xrayState.isRefiningExactSession,
                            hint = hint,
                            error = xrayState.exactSessionRefineError,
                            isCurrentChapterAction = false,
                        ),
                    )
                }
            }
        }
        XRayRecapMode.RECENT -> {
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
        XRayRecapMode.STORY_SO_FAR -> {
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
            isCurrentChapterAction = true,
        ),
    )
}

@Composable
private fun RecapBlockItemView(
    item: RecapBlockItem,
    onRefineCurrentChapter: () -> Unit,
    onRefineExactSession: () -> Unit,
) {
    val colors = EInkTheme.colors
    when (item) {
        is RecapBlockItem.SectionText -> {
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
        is RecapBlockItem.OnlineAction -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                EInkButton(
                    text = item.label,
                    onClick = if (item.isCurrentChapterAction) {
                        onRefineCurrentChapter
                    } else {
                        onRefineExactSession
                    },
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
