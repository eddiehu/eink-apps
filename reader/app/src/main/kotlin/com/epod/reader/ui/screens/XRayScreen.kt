package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkBackButton
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkPagedContainer
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSheetHandle
import com.epod.eink.ui.components.EInkTextField
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.paginateItemsByHeight
import com.epod.eink.ui.components.rememberResponsiveScreenPadding
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.XRayBookStateEntity
import com.epod.reader.engine.XRayBlockSummary
import com.epod.reader.engine.XRayBookIndexStatus
import com.epod.reader.engine.XRayEntityCard
import com.epod.reader.engine.XRayEntityCategory
import com.epod.reader.engine.XRayEntityTimelineEntry
import com.epod.reader.engine.XRayIndexingEstimate
import com.epod.reader.engine.XRayRecapSnapshot
import com.epod.reader.engine.XRaySessionRecapRange
import com.epod.reader.ui.XRayEntityFilter
import com.epod.reader.ui.XRayRecapMode
import com.epod.reader.ui.XRayTab
import com.epod.reader.ui.XRayUiState
import com.epod.reader.ui.components.EInkFormatters
import java.util.Locale
import kotlinx.coroutines.flow.drop

internal fun formatXRayHeaderBadge(
    snapshot: XRayRecapSnapshot?,
    bookState: XRayBookStateEntity?,
): String {
    val status = when {
        snapshot?.isStale == true -> XRayBookIndexStatus.STALE
        snapshot != null -> snapshot.status
        else -> bookState?.resolvedStatus ?: XRayBookIndexStatus.NOT_INDEXED
    }
    val completed = snapshot?.completedBlocks ?: bookState?.completedBlocks ?: 0
    val total = snapshot?.totalBlocks ?: bookState?.totalBlocks ?: 0
    val effectiveCutoff = snapshot?.effectiveCutoff ?: 0
    return when (status) {
        XRayBookIndexStatus.STALE -> "Book updated \u2014 re-index"
        XRayBookIndexStatus.NOT_INDEXED -> "Not Indexed"
        XRayBookIndexStatus.QUEUED,
        XRayBookIndexStatus.INDEXING,
        -> if (effectiveCutoff > 0 && total > 0) {
            "Indexed through Ch. $effectiveCutoff of $total"
        } else if (total > 0) {
            "Indexing $completed/$total"
        } else {
            "Indexing…"
        }
        XRayBookIndexStatus.PAUSED -> if (total > 0) {
            "Paused ($completed/$total)"
        } else {
            "Paused"
        }
        XRayBookIndexStatus.FAILED -> if (total > 0) {
            "Failed ($completed/$total)"
        } else {
            "Indexing failed"
        }
        XRayBookIndexStatus.READY -> if (effectiveCutoff > 0) {
            if (total > 0 && effectiveCutoff < total) {
                "Through Ch. $effectiveCutoff of $total"
            } else {
                "Through Ch. $effectiveCutoff"
            }
        } else {
            "Ready ($total sections)"
        }
    }
}

internal fun filterXRayEntities(
    entities: List<XRayEntityCard>,
    filter: XRayEntityFilter,
    query: String,
): List<XRayEntityCard> {
    val cat = filter.category
    val needle = query.trim().lowercase(Locale.US)
    return entities.filter { card ->
        if (cat != null && card.category != cat) return@filter false
        if (needle.isEmpty()) return@filter true
        card.canonicalName.lowercase(Locale.US).contains(needle) ||
            card.aliases.any { it.lowercase(Locale.US).contains(needle) } ||
            card.latestBio.lowercase(Locale.US).contains(needle)
    }
}

private sealed interface RecapBlockItem {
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
fun XRayScreen(
    bookId: String,
    bookTitle: String,
    xrayState: XRayUiState,
    isOnline: Boolean,
    canRefineOnline: Boolean,
    onBack: () -> Unit,
    onOpenConfig: () -> Unit,
    onSelectTab: (XRayTab) -> Unit,
    onSelectRecapMode: (XRayRecapMode) -> Unit,
    onStepRecentBlock: (Int) -> Unit,
    onRecapPageChange: (Int) -> Unit,
    onRecapTotalPagesChange: (Int) -> Unit,
    onSelectEntityFilter: (XRayEntityFilter) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onIndexPageChange: (Int) -> Unit,
    onIndexTotalPagesChange: (Int) -> Unit,
    onOpenEntityCard: (XRayEntityCard) -> Unit,
    onDismissEntityCard: () -> Unit,
    onPrepareOrResume: (String) -> Unit,
    onPauseIndexing: (String) -> Unit,
    onClearBookXRay: (String) -> Unit,
    onConfirmCellular: (Boolean) -> Unit,
    onDismissCellularConfirm: () -> Unit,
    onRefineCurrentChapter: () -> Unit,
    onRefineExactSession: () -> Unit,
    modifier: Modifier = Modifier,
    appliedHorizontalCutoutDp: Dp = 0.dp,
    nonEInkMode: Boolean = EInkTheme.style.isTonal,
    hostedInSheet: Boolean = false,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val bookState = xrayState.bookStatesByDocId[bookId]
    val snapshot = xrayState.recapSnapshot?.takeIf { it.docId == bookId }
    val status = when {
        snapshot?.isStale == true -> XRayBookIndexStatus.STALE
        snapshot != null -> snapshot.status
        else -> bookState?.resolvedStatus ?: XRayBookIndexStatus.NOT_INDEXED
    }
    var confirmClearBook by remember(bookId) { mutableStateOf(false) }

    val rootModifier = if (hostedInSheet) {
        modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .fillMaxHeight(0.90f)
    } else {
        modifier
            .fillMaxSize()
            .background(colors.background)
    }

    BoxWithConstraints(modifier = rootModifier) {
        val screenPadding = rememberResponsiveScreenPadding(
            viewportWidthDp = maxWidth,
            appliedHorizontalCutoutDp = appliedHorizontalCutoutDp,
            baseRowPaddingDp = 14.dp,
        )
        val topBarHorizPadDp = screenPadding.topBarHorizontalDp
        val contentHorizPadDp = screenPadding.rowHorizontalDp

        val columnModifier = if (hostedInSheet) {
            val sheetShape = if (style.isTonal) {
                RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            } else {
                RectangleShape
            }
            val sheetBg = if (style.isTonal) colors.surfaceElevated else colors.background
            val shadowTint = colors.shadowTint()
            val sheetShadowModifier = if (style.overlayShadowElevation > 0.dp) {
                Modifier.shadow(
                    elevation = style.overlayShadowElevation,
                    shape = sheetShape,
                    clip = false,
                    ambientColor = shadowTint,
                    spotColor = shadowTint,
                )
            } else {
                Modifier
            }
            Modifier
                .fillMaxSize()
                .then(sheetShadowModifier)
                .background(sheetBg, sheetShape)
        } else {
            Modifier.fillMaxSize()
        }

        Column(
            modifier = columnModifier.imePadding(),
        ) {
            if (hostedInSheet) {
                if (style.isTonal) {
                    EInkSheetHandle()
                } else {
                    EInkDivider(thickness = style.barDividerWidth)
                }
            }

            val isTonalSheet = hostedInSheet && style.isTonal
            val activePagerPage = if (xrayState.activeTab == XRayTab.RECAP) {
                xrayState.recapPage
            } else {
                xrayState.indexPage
            }
            val activeTotalPages = if (xrayState.activeTab == XRayTab.RECAP) {
                xrayState.recapTotalPages
            } else {
                xrayState.indexTotalPages
            }

            EInkTopBar(
                horizontalPadding = topBarHorizPadDp,
                backgroundColor = if (isTonalSheet) Color.Transparent else null,
                showElevationShadow = !isTonalSheet,
                leftContent = {
                    EInkBackButton(
                        label = bookTitle.ifBlank { "X-Ray" },
                        onClick = onBack,
                        textStyle = EInkTypography.headerTitle,
                    )
                },
                rightContent = {
                    if (!nonEInkMode && activeTotalPages > 1) {
                        val safePage = activePagerPage.coerceIn(0, activeTotalPages - 1)
                        EInkButton(
                            text = "${safePage + 1} / $activeTotalPages",
                            onClick = {
                                if (safePage > 0) {
                                    if (xrayState.activeTab == XRayTab.RECAP) {
                                        onRecapPageChange(0)
                                    } else {
                                        onIndexPageChange(0)
                                    }
                                }
                            },
                            minHeight = 32.dp,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            textStyle = EInkTypography.caption.copy(
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                            ),
                        )
                    }
                },
            )

            // Status & Action Header
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = contentHorizPadDp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val badgeText = formatXRayHeaderBadge(snapshot, bookState)
                val completed = snapshot?.completedBlocks ?: bookState?.completedBlocks ?: 0
                val total = snapshot?.totalBlocks ?: bookState?.totalBlocks ?: 0
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        BasicText(
                            text = badgeText,
                            style = EInkTypography.caption.copy(
                                color = colors.ink,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (status == XRayBookIndexStatus.NOT_INDEXED) {
                            xrayState.indexingEstimate?.let { est ->
                                val tokLabel = if (est.estimatedTotalTokens >= 1000) {
                                    "~${est.estimatedTotalTokens / 1000}k tokens"
                                } else {
                                    "~${est.estimatedTotalTokens} tokens"
                                }
                                BasicText(
                                    text = "${est.blockCount} sections \u00B7 $tokLabel",
                                    style = EInkTypography.caption.copy(
                                        color = colors.inkSecondary,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    when (status) {
                        XRayBookIndexStatus.QUEUED,
                        XRayBookIndexStatus.INDEXING,
                        -> {
                            val label = if (total > 0) "Indexing $completed/$total \u00B7 Pause" else "Pause"
                            EInkButton(
                                text = label,
                                onClick = { onPauseIndexing(bookId) },
                                filled = false,
                                minHeight = 36.dp,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                textStyle = EInkTypography.caption.copy(
                                    fontWeight = FontWeight.Bold,
                                    fontFeatureSettings = "tnum",
                                ),
                            )
                        }
                        XRayBookIndexStatus.PAUSED -> {
                            EInkButton(
                                text = "Resume",
                                onClick = { onPrepareOrResume(bookId) },
                                filled = true,
                                minHeight = 36.dp,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                            )
                            EInkButton(
                                text = "Clear",
                                onClick = { confirmClearBook = true },
                                filled = false,
                                tone = EInkButtonTone.DESTRUCTIVE,
                                minHeight = 36.dp,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                            )
                        }
                        XRayBookIndexStatus.READY -> {
                            if (!confirmClearBook) {
                                EInkButton(
                                    text = "Clear",
                                    onClick = { confirmClearBook = true },
                                    filled = false,
                                    tone = EInkButtonTone.DESTRUCTIVE,
                                    minHeight = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                )
                            } else {
                                EInkButton(
                                    text = "Yes",
                                    onClick = {
                                        confirmClearBook = false
                                        onClearBookXRay(bookId)
                                    },
                                    filled = true,
                                    tone = EInkButtonTone.DESTRUCTIVE,
                                    minHeight = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                )
                                EInkButton(
                                    text = "No",
                                    onClick = { confirmClearBook = false },
                                    filled = false,
                                    minHeight = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                )
                            }
                        }
                        XRayBookIndexStatus.NOT_INDEXED,
                        XRayBookIndexStatus.FAILED,
                        XRayBookIndexStatus.STALE,
                        -> {
                            if (!xrayState.hasApiKey) {
                                EInkButton(
                                    text = "Set API Key",
                                    onClick = onOpenConfig,
                                    filled = true,
                                    minHeight = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                )
                            } else {
                                val cta = when (status) {
                                    XRayBookIndexStatus.STALE -> "Re-index"
                                    XRayBookIndexStatus.FAILED -> "Retry"
                                    else -> "Prepare X-Ray"
                                }
                                EInkButton(
                                    text = cta,
                                    onClick = { onPrepareOrResume(bookId) },
                                    filled = true,
                                    minHeight = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                                )
                            }
                        }
                    }
                }

                if (confirmClearBook && status == XRayBookIndexStatus.PAUSED) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BasicText(
                            text = "Clear book X-Ray cache?",
                            style = EInkTypography.caption.copy(
                                color = colors.ink,
                                fontWeight = FontWeight.Bold,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        EInkButton(
                            text = "Yes",
                            onClick = {
                                confirmClearBook = false
                                onClearBookXRay(bookId)
                            },
                            filled = true,
                            tone = EInkButtonTone.DESTRUCTIVE,
                            minHeight = 34.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        )
                        EInkButton(
                            text = "No",
                            onClick = { confirmClearBook = false },
                            filled = false,
                            minHeight = 34.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        )
                    }
                }

                val errMsg = snapshot?.lastError ?: bookState?.lastError
                if (!errMsg.isNullOrBlank() &&
                    (status == XRayBookIndexStatus.FAILED || status == XRayBookIndexStatus.PAUSED)
                ) {
                    BasicText(
                        text = errMsg,
                        style = EInkTypography.caption.copy(color = colors.danger),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // 2-token Recap | Index tabs
                EInkSegmentedToggle(
                    options = listOf("Recap", "Index"),
                    selectedIndex = if (xrayState.activeTab == XRayTab.RECAP) 0 else 1,
                    onSelect = { idx ->
                        onSelectTab(if (idx == 0) XRayTab.RECAP else XRayTab.INDEX)
                    },
                    minHeight = 38.dp,
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EInkDivider(thickness = 1.dp)

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when (xrayState.activeTab) {
                    XRayTab.RECAP -> XRayRecapTabContent(
                        xrayState = xrayState,
                        snapshot = snapshot,
                        status = status,
                        isOnline = isOnline,
                        canRefineOnline = canRefineOnline,
                        horizontalPadding = contentHorizPadDp,
                        nonEInkMode = nonEInkMode,
                        onSelectRecapMode = onSelectRecapMode,
                        onStepRecentBlock = onStepRecentBlock,
                        onRecapPageChange = onRecapPageChange,
                        onRecapTotalPagesChange = onRecapTotalPagesChange,
                        onRefineCurrentChapter = onRefineCurrentChapter,
                        onRefineExactSession = onRefineExactSession,
                    )
                    XRayTab.INDEX -> XRayIndexTabContent(
                        xrayState = xrayState,
                        status = status,
                        horizontalPadding = contentHorizPadDp,
                        nonEInkMode = nonEInkMode,
                        onSelectEntityFilter = onSelectEntityFilter,
                        onSearchQueryChanged = onSearchQueryChanged,
                        onIndexPageChange = onIndexPageChange,
                        onIndexTotalPagesChange = onIndexTotalPagesChange,
                        onOpenEntityCard = onOpenEntityCard,
                    )
                }
            }
        }

        if (xrayState.cellularConfirmDocId == bookId) {
            XRayCellularConfirmDialog(
                onUseCellular = { onConfirmCellular(true) },
                onQueueWifiOnly = { onConfirmCellular(false) },
                onCancel = onDismissCellularConfirm,
            )
        }

        xrayState.selectedEntityCard?.let { card ->
            XRayEntityCardSheet(
                card = card,
                onDismiss = onDismissEntityCard,
                horizontalCutoutInset = (contentHorizPadDp - 14.dp).coerceAtLeast(0.dp),
            )
        }
    }
}

@Composable
private fun XRayRecapTabContent(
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
                    val gapPx = with(density) { 10.dp.roundToPx() }
                    val buttonHeightPx = with(density) { 46.dp.roundToPx() }
                    paginateItemsByHeight(
                        items = items,
                        availableHeightPx = (heightPx - with(density) { 12.dp.roundToPx() }).coerceAtLeast(60),
                    ) { item ->
                        when (item) {
                            is RecapBlockItem.SectionText -> {
                                val hH = item.heading?.let { hdr ->
                                    textMeasurer.measure(
                                        text = AnnotatedString(hdr),
                                        style = headingStyle,
                                        constraints = Constraints(maxWidth = innerWidthPx),
                                    ).size.height + with(density) { 4.dp.roundToPx() }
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
                                    ).size.height + with(density) { 4.dp.roundToPx() }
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

private fun buildRecapItems(
    xrayState: XRayUiState,
    snapshot: XRayRecapSnapshot?,
    status: XRayBookIndexStatus,
    isOnline: Boolean,
    canRefineOnline: Boolean,
): List<RecapBlockItem> {
    if (snapshot == null || status == XRayBookIndexStatus.STALE) {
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
                val refined = xrayState.exactSessionRefinedText
                    ?.takeIf { xrayState.exactSessionRefinedSessionId == session.sessionId }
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
    val refined = xrayState.currentChapterRefinedText
        ?.takeIf { xrayState.currentChapterRefinedCutoff == snapshot.effectiveCutoff }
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
    val completedMeetsCutoff = snapshot.completedBlocks >= snapshot.cutoffBlockExclusive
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun XRayIndexTabContent(
    xrayState: XRayUiState,
    status: XRayBookIndexStatus,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    onSelectEntityFilter: (XRayEntityFilter) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onIndexPageChange: (Int) -> Unit,
    onIndexTotalPagesChange: (Int) -> Unit,
    onOpenEntityCard: (XRayEntityCard) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)

    val searchState = remember { TextFieldState(initialText = xrayState.entitySearchQuery) }
    LaunchedEffect(xrayState.entitySearchQuery) {
        if (searchState.text.toString() != xrayState.entitySearchQuery) {
            searchState.setTextAndPlaceCursorAtEnd(xrayState.entitySearchQuery)
        }
    }
    LaunchedEffect(searchState) {
        snapshotFlow { searchState.text.toString() }
            .drop(1)
            .collect { onSearchQueryChanged(it) }
    }

    val filtered = remember(
        xrayState.visibleEntities,
        xrayState.entityFilter,
        xrayState.entitySearchQuery,
    ) {
        filterXRayEntities(
            entities = xrayState.visibleEntities,
            filter = xrayState.entityFilter,
            query = xrayState.entitySearchQuery,
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (xrayState.onThisPageEntities.isNotEmpty()) {
                BasicText(
                    text = "ON THIS PAGE",
                    style = EInkTypography.sectionLabel.copy(color = colors.inkSecondary),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    xrayState.onThisPageEntities.forEach { card ->
                        Box(
                            modifier = Modifier
                                .clip(EInkButtonShape)
                                .background(colors.surface, EInkButtonShape)
                                .border(style.controlBorderWidth, colors.border, EInkButtonShape)
                                .eInkClickable(
                                    contentDescription = "X-Ray entry: ${card.canonicalName}",
                                    onClick = { onOpenEntityCard(card) },
                                )
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                        ) {
                            BasicText(
                                text = card.canonicalName,
                                style = EInkTypography.caption.copy(
                                    color = colors.ink,
                                    fontWeight = FontWeight.Bold,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Box(contentAlignment = Alignment.CenterStart) {
                EInkTextField(
                    state = searchState,
                    contentDescription = "Search X-Ray index",
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Search,
                    ),
                    autofillTypes = emptyList(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (searchState.text.isEmpty()) {
                    BasicText(
                        text = "Search people, lore, places…",
                        style = EInkTypography.body.copy(color = colors.inkSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 13.dp),
                    )
                }
            }

            EInkSegmentedToggle(
                options = XRayEntityFilter.entries.map { it.label },
                selectedIndex = XRayEntityFilter.entries.indexOf(xrayState.entityFilter).coerceAtLeast(0),
                onSelect = { idx ->
                    XRayEntityFilter.entries.getOrNull(idx)?.let(onSelectEntityFilter)
                },
                minHeight = 34.dp,
                horizontalPadding = 4.dp,
                maxLines = 1,
                textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        EInkDivider(thickness = 1.dp)

        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                val emptyMessage = when {
                    status == XRayBookIndexStatus.STALE ->
                        "Book updated \u2014 re-index to browse entries."
                    xrayState.visibleEntities.isEmpty() ->
                        "No entries before your current page yet."
                    else ->
                        "No matching X-Ray entries."
                }
                BasicText(
                    text = emptyMessage,
                    style = EInkTypography.body.copy(
                        color = colors.inkSecondary,
                        textAlign = TextAlign.Center,
                    ),
                )
            }
        } else if (nonEInkMode) {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                items(
                    items = filtered,
                    key = { it.entityId },
                ) { card ->
                    XRayEntityRow(
                        card = card,
                        horizontalPadding = horizontalPadding,
                        onClick = { onOpenEntityCard(card) },
                    )
                    EInkDivider(thickness = 1.dp)
                }
            }
        } else {
            val titleStyle = EInkTypography.rowTitle.copy(fontWeight = FontWeight.Bold)
            val captionStyle = EInkTypography.caption
            EInkPagedContainer(
                currentPage = xrayState.indexPage,
                onPageChange = onIndexPageChange,
                contentKey = Triple(filtered, horizontalPadding, density.fontScale),
                showPagerBar = true,
                onTotalPagesChanged = onIndexTotalPagesChange,
                paginate = { availableWidth, availableHeight ->
                    val innerWidthPx = with(density) {
                        (availableWidth - horizontalPadding * 2).coerceAtLeast(80.dp).roundToPx()
                    }
                    val heightPx = with(density) { availableHeight.roundToPx() }
                    val vPadPx = with(density) { 18.dp.roundToPx() }
                    val dividerPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }
                    paginateItemsByHeight(
                        items = filtered,
                        availableHeightPx = heightPx,
                    ) { card ->
                        val titleH = textMeasurer.measure(
                            text = AnnotatedString("${card.canonicalName} · ${card.category.displayLabel}"),
                            style = titleStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            constraints = Constraints(maxWidth = innerWidthPx),
                        ).size.height
                        val bioH = if (card.latestBio.isNotBlank()) {
                            textMeasurer.measure(
                                text = AnnotatedString(card.latestBio),
                                style = captionStyle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                constraints = Constraints(maxWidth = innerWidthPx),
                            ).size.height + with(density) { 3.dp.roundToPx() }
                        } else {
                            0
                        }
                        vPadPx + titleH + bioH + dividerPx
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { pageItems, _, _ ->
                Column(modifier = Modifier.fillMaxSize()) {
                    pageItems.forEach { card ->
                        XRayEntityRow(
                            card = card,
                            horizontalPadding = horizontalPadding,
                            onClick = { onOpenEntityCard(card) },
                        )
                        EInkDivider(thickness = 1.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun XRayEntityRow(
    card: XRayEntityCard,
    horizontalPadding: Dp,
    onClick: () -> Unit,
) {
    val colors = EInkTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .eInkClickable(onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(
                text = card.canonicalName,
                style = EInkTypography.rowTitle.copy(
                    color = colors.ink,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            XRayCategoryBadge(label = card.category.displayLabel)
        }
        if (card.latestBio.isNotBlank()) {
            BasicText(
                text = card.latestBio,
                style = EInkTypography.caption.copy(color = colors.inkSecondary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Preview(name = "XRay Recap · Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun XRayScreenRecapKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        XRayScreen(
            bookId = "book_1",
            bookTitle = "The Way of Kings",
            xrayState = previewSampleXRayState(XRayTab.RECAP),
            isOnline = true,
            canRefineOnline = true,
            onBack = {},
            onOpenConfig = {},
            onSelectTab = {},
            onSelectRecapMode = {},
            onStepRecentBlock = {},
            onRecapPageChange = {},
            onRecapTotalPagesChange = {},
            onSelectEntityFilter = {},
            onSearchQueryChanged = {},
            onIndexPageChange = {},
            onIndexTotalPagesChange = {},
            onOpenEntityCard = {},
            onDismissEntityCard = {},
            onPrepareOrResume = {},
            onPauseIndexing = {},
            onClearBookXRay = {},
            onConfirmCellular = {},
            onDismissCellularConfirm = {},
            onRefineCurrentChapter = {},
            onRefineExactSession = {},
        )
    }
}

@Preview(name = "XRay Index · Tonal Light", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun XRayScreenIndexTonalKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        nonEInkMode = true,
        lightColorTheme = LightColorTheme.SEPIA,
    ) {
        XRayScreen(
            bookId = "book_1",
            bookTitle = "The Way of Kings",
            xrayState = previewSampleXRayState(XRayTab.INDEX),
            isOnline = true,
            canRefineOnline = true,
            onBack = {},
            onOpenConfig = {},
            onSelectTab = {},
            onSelectRecapMode = {},
            onStepRecentBlock = {},
            onRecapPageChange = {},
            onRecapTotalPagesChange = {},
            onSelectEntityFilter = {},
            onSearchQueryChanged = {},
            onIndexPageChange = {},
            onIndexTotalPagesChange = {},
            onOpenEntityCard = {},
            onDismissEntityCard = {},
            onPrepareOrResume = {},
            onPauseIndexing = {},
            onClearBookXRay = {},
            onConfirmCellular = {},
            onDismissCellularConfirm = {},
            onRefineCurrentChapter = {},
            onRefineExactSession = {},
            nonEInkMode = true,
        )
    }
}

internal fun previewSampleXRayState(tab: XRayTab): XRayUiState {
    val entities = listOf(
        XRayEntityCard(
            entityId = "kaladin",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Kaladin",
            aliases = listOf("Bridgeboy"),
            firstBlockIndex = 0,
            latestBio = "Slave assigned to Bridge Four on the Shattered Plains; fiercely protective of his squad.",
            timeline = listOf(
                XRayEntityTimelineEntry(
                    blockIndex = 1,
                    blockTitle = "Chapter 2: Honor Is Dead",
                    bioSnapshot = "",
                    eventInBlock = "Survived the chasm run and rallied Bridge Four.",
                ),
            ),
            lastSeenBlockIndex = 1,
        ),
        XRayEntityCard(
            entityId = "shattered_plains",
            category = XRayEntityCategory.PLACE,
            canonicalName = "Shattered Plains",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "Vast fractured plateau network where Alethi highprinces wage war against the Parshendi.",
            timeline = emptyList(),
            lastSeenBlockIndex = 1,
        ),
        XRayEntityCard(
            entityId = "stormlight",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Stormlight",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "Luminous energy infused into spheres during highstorms; powers fabrials and Surgebinding.",
            timeline = emptyList(),
            lastSeenBlockIndex = 1,
        ),
    )
    val recentBlocks = listOf(
        XRayBlockSummary(
            blockIndex = 0,
            title = "Chapter 1: Stormblessed",
            startCharOffset = 0,
            endCharOffset = 12_000,
            blockSummary = "Kaladin is transported in a slave wagon across Roshar toward the Shattered Plains while reflecting on his squad.",
            storySoFar = "Kaladin has arrived at the Alethi warcamps.",
        ),
        XRayBlockSummary(
            blockIndex = 1,
            title = "Chapter 2: Honor Is Dead",
            startCharOffset = 12_000,
            endCharOffset = 25_000,
            blockSummary = "Assigned to Bridge Four under Gaz, Kaladin endures a deadly bridge run and begins rallying the demoralized bridgemen.",
            storySoFar = "Kaladin survived his first bridge run and took command of Bridge Four's morale.",
        ),
    )
    return XRayUiState(
        hasApiKey = true,
        activeTab = tab,
        recapMode = XRayRecapMode.LAST_SESSION,
        selectedRecentBlockIndex = 1,
        bookStatesByDocId = mapOf(
            "book_1" to XRayBookStateEntity(
                docId = "book_1",
                contentHash = "abc",
                modelId = "gemini-2.5-flash",
                status = XRayBookIndexStatus.READY.name,
                totalBlocks = 12,
                completedBlocks = 12,
                estimatedTokens = 90_000,
                updatedAtMs = 1_000L,
            ),
        ),
        recapSnapshot = XRayRecapSnapshot(
            docId = "book_1",
            status = XRayBookIndexStatus.READY,
            totalBlocks = 12,
            completedBlocks = 12,
            cutoffBlockExclusive = 2,
            effectiveCutoff = 2,
            currentChapterTitle = "Chapter 3: City of Bells",
            lastCompletedBlockTitle = "Chapter 2: Honor Is Dead",
            isStale = false,
            lastSession = XRaySessionRecapRange(
                sessionId = 1L,
                startTimeMs = 1_000L,
                endTimeMs = 901_000L,
                durationSeconds = 900,
                startProgress = 0.08f,
                endProgress = 0.17f,
                startCharOffset = 12_000,
                endCharOffset = 24_500,
                startBlockIndex = 1,
                endBlockIndexExclusive = 2,
            ),
            lastSessionSummaries = listOf(recentBlocks[1]),
            recentBlocks = recentBlocks,
            storySoFar = "Kaladin arrived at the Shattered Plains, survived his first bridge run, and began rallying Bridge Four.",
        ),
        visibleEntities = entities,
        onThisPageEntities = listOf(entities[0], entities[2]),
        indexingEstimate = XRayIndexingEstimate(12, 60_000, 75_000, 12_000, 87_000, 12),
    )
}
