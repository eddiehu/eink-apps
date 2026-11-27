package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.SyncProgress
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EyeGlyph
import com.epod.reader.ui.components.HeartGlyph

@Composable
internal fun <T> HomePagedTabBody(
    items: List<T>,
    currentPage: Int,
    pageSize: Int,
    isSyncing: Boolean,
    syncProgress: SyncProgress,
    syncingMessage: String,
    emptyMessage: String,
    onPageChange: (Int) -> Unit,
    onSwipePastEnd: (() -> Unit)? = null,
    pageContent: @Composable (List<T>) -> Unit,
) {
    val totalPages = ReaderViewModel.homePageCount(items.size, pageSize)
    val activePage = currentPage.coerceIn(0, totalPages - 1)
    val pageItems = remember(items, activePage, pageSize) {
        if (items.isEmpty()) {
            emptyList()
        } else {
            val startIdx = activePage * pageSize
            items.subList(startIdx, minOf(startIdx + pageSize, items.size))
        }
    }
    InstantPageFlipContainer(
        currentPage = activePage,
        totalPages = totalPages,
        onPageChange = onPageChange,
        onSwipePastEnd = onSwipePastEnd,
        modifier = Modifier.fillMaxSize(),
    ) {
        if (items.isEmpty()) {
            HomeTabEmptyBody(
                isSyncing = isSyncing,
                syncProgress = syncProgress,
                syncingMessage = syncingMessage,
                emptyMessage = emptyMessage,
            )
        } else {
            pageContent(pageItems)
        }
    }
}

@Composable
internal fun HomeTabEmptyBody(
    isSyncing: Boolean,
    syncProgress: SyncProgress,
    syncingMessage: String,
    emptyMessage: String,
) {
    if (isSyncing || syncProgress.active) {
        HomeSyncEmptyState(
            progress = syncProgress,
            fallbackMessage = syncingMessage,
        )
    } else {
        HomeEmptyState(message = emptyMessage)
    }
}

internal const val ROUTINE_SYNC_BANNER_DELAY_MS = 1_500L
internal const val ROUTINE_SYNC_BANNER_MAX_START_FRACTION = 0.60f

internal fun shouldShowHomeSyncBanner(
    isListEmpty: Boolean,
    progress: SyncProgress,
    routineDelayElapsed: Boolean,
    routineBannerLatched: Boolean,
): Boolean {
    if (isListEmpty || !progress.active) return false
    if (progress.isInitialSync) return true
    if (progress.total <= 0) return false
    if (routineBannerLatched) return true
    if (!routineDelayElapsed) return false
    val fraction = progress.fraction ?: 0f
    return fraction < ROUTINE_SYNC_BANNER_MAX_START_FRACTION
}

@Composable
internal fun HomeSyncProgressBanner(
    progress: SyncProgress,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val label = progress.message.ifBlank { "Syncing with Readwise…" }
    val countText = formatSyncCountLabel(progress)
    val shadowMod = if (style.dropdownShadowElevation > 0.dp) {
        Modifier.shadow(4.dp, EInkButtonShape)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 8.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .then(shadowMod)
                .clip(EInkButtonShape)
                .background(colors.surface, EInkButtonShape)
                .border(width = style.subtleBorderWidth, color = colors.border, shape = EInkButtonShape)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BasicText(
                    text = label,
                    style = EInkTypography.caption.copy(
                        color = colors.ink,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(end = 8.dp),
                )
                if (countText.isNotEmpty()) {
                    BasicText(
                        text = countText,
                        style = EInkTypography.caption.copy(
                            color = colors.inkSecondary,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                    )
                }
            }
            EInkSyncProgressBar(
                fraction = progress.fraction,
                barHeight = 5.dp,
            )
        }
    }
}

@Composable
private fun HomeSyncEmptyState(
    progress: SyncProgress,
    fallbackMessage: String,
) {
    val colors = EInkTheme.colors
    val title = progress.message.ifBlank { fallbackMessage }
    val countText = formatSyncCountLabel(progress)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BasicText(
            text = title,
            style = EInkTypography.rowTitle.copy(
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        EInkSyncProgressBar(
            fraction = progress.fraction,
            barHeight = 8.dp,
        )
        if (countText.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            BasicText(
                text = countText,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontFeatureSettings = "tnum",
                    textAlign = TextAlign.Center,
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun EInkSyncProgressBar(
    fraction: Float?,
    barHeight: Dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val fillFraction = fraction?.coerceIn(0f, 1f) ?: 0.22f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(barHeight)
            .background(colors.trackUnfilled)
            .then(
                if (style.trackBorderWidth > 0.dp) {
                    Modifier.border(width = style.trackBorderWidth, color = colors.border)
                } else {
                    Modifier
                },
            ),
    ) {
        if (fillFraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fillFraction)
                    .background(colors.accent),
            )
        }
    }
}

private fun formatSyncCountLabel(progress: SyncProgress): String {
    if (progress.total > 0) {
        val pct = EInkFormatters.formatProgressPercent(
            progress.completed.toFloat() / progress.total.toFloat(),
        )
        return "${progress.completed} / ${progress.total} · $pct%"
    }
    if (progress.completed > 0) {
        return "${progress.completed} synced"
    }
    return ""
}

@Composable
private fun HomeEmptyState(message: String) {
    val colors = EInkTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = message,
            style = EInkTypography.body.copy(
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

@Composable
private fun <T> FixedSlotRowPage(
    items: List<T>,
    rowsPerPage: Int,
    rowContent: @Composable (item: T, modifier: Modifier) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        for (slot in 0 until rowsPerPage) {
            if (slot > 0) {
                EInkDivider(thickness = 1.dp)
            }
            val rowModifier = Modifier
                .weight(1f)
                .fillMaxWidth()
            val item = items.getOrNull(slot)
            if (item != null) {
                rowContent(item, rowModifier)
            } else {
                Spacer(modifier = rowModifier)
            }
        }
    }
}

@Composable
private fun HomeClickableRowShell(
    verticalPadding: Dp,
    rowGap: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
    contentDescription: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .eInkClickable(contentDescription = contentDescription, onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
            content = content,
        )
    }
}

@Composable
internal fun FeedRowPage(
    items: List<ReaderDocumentEntity>,
    rowsPerPage: Int,
    sessionSeenIds: Set<String>,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float,
    horizontalPadding: Dp = 12.dp,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
) {
    val requestedRowsPerPage = rowsPerPage.coerceAtLeast(ReaderViewModel.FEED_ITEMS_PER_PAGE)
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val adaptiveRowsPerPage = computeAdaptiveFeedRowsPerPage(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            requestedRowsPerPage = requestedRowsPerPage,
        )
        val rowLayout = computeFeedRowLayout(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            rowsPerPage = adaptiveRowsPerPage,
        )
        val titleMaxLines = rowLayout.titleMaxLines
        val snippetMaxLines = rowLayout.snippetMaxLines
        val verticalPadding = rowLayout.verticalPaddingDp.dp
        val rowGap = rowLayout.rowGapDp.dp

        if (items.size > adaptiveRowsPerPage) {
            val minSlotDp = (54f * density.fontScale.coerceAtLeast(0.85f) + 8f).dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                items.forEachIndexed { index, doc ->
                    if (index > 0) EInkDivider(thickness = 1.dp)
                    FeedArticleRow(
                        doc = doc,
                        isSeenDisplay = doc.isSeen || doc.id in sessionSeenIds,
                        isDownloading = doc.id in activeDownloads,
                        readingCharsPerMinute = readingCharsPerMinute,
                        titleMaxLines = titleMaxLines,
                        snippetMaxLines = snippetMaxLines,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        horizontalPadding = horizontalPadding,
                        onOpenDocument = { onOpenDocument(doc) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = minSlotDp),
                    )
                }
            }
        } else {
            FixedSlotRowPage(
                items = items,
                rowsPerPage = adaptiveRowsPerPage,
            ) { doc, rowModifier ->
                FeedArticleRow(
                    doc = doc,
                    isSeenDisplay = doc.isSeen || doc.id in sessionSeenIds,
                    isDownloading = doc.id in activeDownloads,
                    readingCharsPerMinute = readingCharsPerMinute,
                    titleMaxLines = titleMaxLines,
                    snippetMaxLines = snippetMaxLines,
                    verticalPadding = verticalPadding,
                    rowGap = rowGap,
                    horizontalPadding = horizontalPadding,
                    onOpenDocument = { onOpenDocument(doc) },
                    modifier = rowModifier,
                )
            }
        }
    }
}

@Composable
internal fun FeedArticleRow(
    doc: ReaderDocumentEntity,
    isSeenDisplay: Boolean,
    isDownloading: Boolean,
    readingCharsPerMinute: Float,
    titleMaxLines: Int,
    snippetMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
) {
    val colors = EInkTheme.colors
    HomeClickableRowShell(
        verticalPadding = verticalPadding,
        rowGap = rowGap,
        onClick = onOpenDocument,
        modifier = modifier,
        horizontalPadding = horizontalPadding,
    ) {
        BasicText(
            text = doc.title.ifBlank { "Untitled Article" },
            style = EInkTypography.rowTitle.copy(
                color = if (isSeenDisplay) colors.inkSecondary else colors.ink,
                fontWeight = if (isSeenDisplay) FontWeight.Normal else FontWeight.Bold,
            ),
            maxLines = titleMaxLines.coerceIn(1, 2),
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (doc.isFavorite) {
                HeartGlyph(
                    filled = true,
                    color = colors.accent,
                    modifier = Modifier.size(11.dp),
                    contentDescription = "Favorite",
                )
            }
            if (isSeenDisplay) {
                EyeGlyph(
                    color = colors.inkSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
            BasicText(
                text = EInkFormatters.formatFeedMeta(doc, isDownloading, readingCharsPerMinute),
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (doc.summary.isNotBlank()) {
            BasicText(
                text = doc.summary,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontWeight = FontWeight.Normal,
                ),
                maxLines = snippetMaxLines.coerceIn(1, 2),
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun SavedArticlesSixRowPage(
    items: List<ReaderDocumentEntity>,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float,
    horizontalPadding: Dp = 12.dp,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val adaptiveRowsPerPage = computeAdaptiveSavedArticleRowsPerPage(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
        )
        val rowLayout = computeSavedArticleRowLayout(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            rowsPerPage = adaptiveRowsPerPage,
        )
        val titleMaxLines = rowLayout.titleMaxLines
        val verticalPadding = rowLayout.verticalPaddingDp.dp
        val rowGap = rowLayout.rowGapDp.dp

        if (items.size > adaptiveRowsPerPage) {
            val minSlotDp = (37f * density.fontScale.coerceAtLeast(0.85f) + 6f).dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                items.forEachIndexed { index, doc ->
                    if (index > 0) EInkDivider(thickness = 1.dp)
                    SavedArticleRow(
                        doc = doc,
                        isDownloading = doc.id in activeDownloads,
                        readingCharsPerMinute = readingCharsPerMinute,
                        titleMaxLines = titleMaxLines,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        horizontalPadding = horizontalPadding,
                        onOpenDocument = { onOpenDocument(doc) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = minSlotDp),
                    )
                }
            }
        } else {
            FixedSlotRowPage(
                items = items,
                rowsPerPage = adaptiveRowsPerPage,
            ) { doc, rowModifier ->
                SavedArticleRow(
                    doc = doc,
                    isDownloading = doc.id in activeDownloads,
                    readingCharsPerMinute = readingCharsPerMinute,
                    titleMaxLines = titleMaxLines,
                    verticalPadding = verticalPadding,
                    rowGap = rowGap,
                    horizontalPadding = horizontalPadding,
                    onOpenDocument = { onOpenDocument(doc) },
                    modifier = rowModifier,
                )
            }
        }
    }
}

@Composable
internal fun SavedArticleRow(
    doc: ReaderDocumentEntity,
    isDownloading: Boolean,
    readingCharsPerMinute: Float,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
) {
    val colors = EInkTheme.colors
    HomeClickableRowShell(
        verticalPadding = verticalPadding,
        rowGap = rowGap,
        onClick = onOpenDocument,
        modifier = modifier,
        horizontalPadding = horizontalPadding,
    ) {
        BasicText(
            text = doc.title.ifBlank { "Untitled Article" },
            style = EInkTypography.rowTitle.copy(color = colors.ink),
            maxLines = titleMaxLines.coerceIn(1, 2),
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (doc.isFavorite) {
                HeartGlyph(
                    filled = true,
                    color = colors.accent,
                    modifier = Modifier.size(11.dp),
                    contentDescription = "Favorite",
                )
            }
            BasicText(
                text = EInkFormatters.formatArticleMeta(doc, isDownloading, readingCharsPerMinute),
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
