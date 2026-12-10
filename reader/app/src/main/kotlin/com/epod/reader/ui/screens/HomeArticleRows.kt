package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionRow
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkSwipeActionRow
import com.epod.eink.ui.components.EInkSwipeActionSpec
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.FaviconBitmap
import com.epod.reader.data.FaviconKeyResolver
import com.epod.reader.data.FaviconMonogram
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.SyncProgress
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.components.ArticleCardMeta
import com.epod.reader.ui.components.BookmarkGlyph
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EyeGlyph
import com.epod.reader.ui.components.EyeOffGlyph
import com.epod.reader.ui.components.HeartGlyph
import com.epod.reader.ui.components.HomeFaviconBadge
import java.time.Instant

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

internal const val ROUTINE_SYNC_BANNER_DELAY_MS = 2_000L
internal const val ROUTINE_SYNC_BANNER_MIN_REMAINING_MS = 3_000L
internal const val ROUTINE_SYNC_BANNER_ZERO_COMPLETED_DELAY_MS = 3_500L
internal const val ROUTINE_SYNC_BANNER_ZERO_COMPLETED_MIN_ITEMS = 4
internal const val ROUTINE_SYNC_BANNER_MAX_START_FRACTION = 0.50f

internal fun shouldShowHomeSyncBanner(
    isListEmpty: Boolean,
    progress: SyncProgress,
    elapsedMs: Long,
    routineBannerLatched: Boolean,
): Boolean {
    if (isListEmpty || !progress.active) return false
    if (progress.isInitialSync) return true
    if (progress.total <= 0) return false
    if (routineBannerLatched) return true
    if (elapsedMs < ROUTINE_SYNC_BANNER_DELAY_MS) return false
    val completed = progress.completed.coerceIn(0, progress.total)
    val remainingItems = progress.total - completed
    if (remainingItems <= 0) return false
    val fraction = completed.toFloat() / progress.total.toFloat()
    if (fraction >= ROUTINE_SYNC_BANNER_MAX_START_FRACTION) return false
    if (completed == 0) {
        return progress.total >= ROUTINE_SYNC_BANNER_ZERO_COMPLETED_MIN_ITEMS ||
            elapsedMs >= ROUTINE_SYNC_BANNER_ZERO_COMPLETED_DELAY_MS
    }
    val estimatedRemainingMs = (elapsedMs.toDouble() / completed.toDouble()) * remainingItems.toDouble()
    return estimatedRemainingMs >= ROUTINE_SYNC_BANNER_MIN_REMAINING_MS
}

@Composable
internal fun HomeSyncProgressBanner(
    progress: SyncProgress,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val label = progress.message.ifBlank { "Syncing…" }
    val countText = formatSyncCountLabel(progress)
    val shadowTint = colors.shadowTint()
    val shadowMod = if (style.overlayShadowElevation > 0.dp) {
        Modifier.shadow(
            elevation = style.overlayShadowElevation,
            shape = EInkButtonShape,
            clip = false,
            ambientColor = shadowTint,
            spotColor = shadowTint,
        )
    } else {
        Modifier
    }

    val bannerBg = if (style.isTonal) colors.surfaceElevated else colors.surface

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 8.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .then(shadowMod)
                .clip(EInkButtonShape)
                .background(bannerBg, EInkButtonShape)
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
    inlineActionState: EInkInlineActionState? = null,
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
                val emptyModifier = if (inlineActionState != null && inlineActionState.isAnyActive) {
                    val interactionSource = remember { MutableInteractionSource() }
                    rowModifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = { inlineActionState.dismiss() },
                    )
                } else {
                    rowModifier
                }
                Spacer(modifier = emptyModifier)
            }
        }
    }
}

private fun feedSeenAction(
    isEffectivelySeen: Boolean,
    onToggleSeen: () -> Unit,
): EInkInlineAction = EInkInlineAction(
    id = if (isEffectivelySeen) "mark_unseen" else "mark_seen",
    label = if (isEffectivelySeen) "Mark Unseen" else "Mark Seen",
    contentDescription = if (isEffectivelySeen) "Mark unseen" else "Mark seen",
    tone = EInkButtonTone.NEUTRAL,
    icon = { color, mod ->
        if (isEffectivelySeen) {
            EyeOffGlyph(color = color, modifier = mod)
        } else {
            EyeGlyph(color = color, modifier = mod)
        }
    },
    onClick = onToggleSeen,
)

private fun feedSaveToLaterAction(
    onSaveToLater: () -> Unit,
): EInkInlineAction = EInkInlineAction(
    id = "save_to_later",
    label = "Save to Later",
    contentDescription = "Save to Later",
    tone = EInkButtonTone.PRIMARY,
    icon = { color, mod -> BookmarkGlyph(color = color, modifier = mod) },
    onClick = onSaveToLater,
)

private fun laterArchiveAction(
    doc: ReaderDocumentEntity,
    supportsArchive: Boolean,
    onToggleArchive: () -> Unit,
): EInkInlineAction = EInkInlineAction(
    id = if (doc.isArchived) "move_to_later" else "archive",
    label = if (doc.isArchived) "Move to Later" else "Archive",
    contentDescription = if (doc.isArchived) "Move article to Later" else "Archive article",
    tone = EInkButtonTone.PRIMARY,
    enabled = supportsArchive,
    icon = { color, mod ->
        if (doc.isArchived) {
            BookmarkGlyph(color = color, modifier = mod)
        } else {
            CheckmarkGlyph(color = color, modifier = mod)
        }
    },
    onClick = onToggleArchive,
)

private fun laterFavoriteAction(
    doc: ReaderDocumentEntity,
    supportsFavorites: Boolean,
    onToggleFavorite: () -> Unit,
): EInkInlineAction = EInkInlineAction(
    id = if (doc.isFavorite) "remove_favorite" else "favorite",
    label = if (doc.isFavorite) "Remove Favorite" else "Favorite",
    contentDescription = if (doc.isFavorite) "Remove from favorites" else "Add to favorites",
    tone = EInkButtonTone.NEUTRAL,
    enabled = supportsFavorites,
    icon = { color, mod -> HeartGlyph(filled = doc.isFavorite, color = color, modifier = mod) },
    onClick = onToggleFavorite,
)

internal fun buildFeedInlineActions(
    doc: ReaderDocumentEntity,
    isEffectivelySeen: Boolean,
    onToggleSeen: () -> Unit,
    onSaveToLater: () -> Unit,
): List<EInkInlineAction> = listOf(
    feedSeenAction(isEffectivelySeen = isEffectivelySeen, onToggleSeen = onToggleSeen),
    feedSaveToLaterAction(onSaveToLater = onSaveToLater),
)

internal fun buildFeedSwipeActions(
    isEffectivelySeen: Boolean,
    onToggleSeen: () -> Unit,
    onSaveToLater: () -> Unit,
): EInkSwipeActionSpec = EInkSwipeActionSpec(
    startPrimary = feedSeenAction(isEffectivelySeen = isEffectivelySeen, onToggleSeen = onToggleSeen),
    endPrimary = feedSaveToLaterAction(onSaveToLater = onSaveToLater),
)

internal fun buildLaterInlineActions(
    doc: ReaderDocumentEntity,
    supportsArchive: Boolean,
    supportsFavorites: Boolean,
    onToggleArchive: () -> Unit,
    onToggleFavorite: () -> Unit,
): List<EInkInlineAction> = listOf(
    laterArchiveAction(doc = doc, supportsArchive = supportsArchive, onToggleArchive = onToggleArchive),
    laterFavoriteAction(doc = doc, supportsFavorites = supportsFavorites, onToggleFavorite = onToggleFavorite),
)

internal fun buildLaterSwipeActions(
    doc: ReaderDocumentEntity,
    supportsArchive: Boolean,
    supportsFavorites: Boolean,
    onToggleArchive: () -> Unit,
    onToggleFavorite: () -> Unit,
): EInkSwipeActionSpec = EInkSwipeActionSpec(
    startPrimary = laterFavoriteAction(
        doc = doc,
        supportsFavorites = supportsFavorites,
        onToggleFavorite = onToggleFavorite,
    ),
    endPrimary = laterArchiveAction(
        doc = doc,
        supportsArchive = supportsArchive,
        onToggleArchive = onToggleArchive,
    ),
)

@Composable
private fun HomeArticleRowContent(
    verticalPadding: Dp,
    rowGap: Dp,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
    showStartAccentStripe: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val accentColor = EInkTheme.colors.accent
    Box(
        modifier = modifier
            .then(
                if (showStartAccentStripe) {
                    Modifier.drawBehind {
                        drawRect(
                            color = accentColor,
                            topLeft = Offset.Zero,
                            size = Size(4.dp.toPx(), size.height),
                        )
                    }
                } else {
                    Modifier
                },
            )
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
internal fun ArticleRowPage(
    items: List<ReaderDocumentEntity>,
    rowsPerPage: Int,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float,
    nowEpochMs: Long = System.currentTimeMillis(),
    metaFormatter: (ReaderDocumentEntity, Boolean, Float, Long) -> ArticleCardMeta,
    continueReadingDocId: String? = null,
    sessionSeenIds: Set<String> = emptySet(),
    showSeenState: Boolean = false,
    horizontalPadding: Dp = 12.dp,
    nonEInkMode: Boolean = false,
    isScreenInteractive: Boolean = true,
    faviconCacheVersion: Int = 0,
    peekCachedFavicon: (ReaderDocumentEntity) -> FaviconBitmap? = { null },
    loadFaviconsForPage: suspend (List<ReaderDocumentEntity>) -> Map<String, FaviconBitmap?> = { emptyMap() },
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    inlineActionState: EInkInlineActionState? = null,
    inlineActionsFor: @Composable (ReaderDocumentEntity) -> List<EInkInlineAction> = { emptyList() },
) {
    val requestedRowsPerPage = rowsPerPage.coerceAtLeast(ReaderViewModel.MIN_ARTICLES_PER_PAGE)
    val density = LocalDensity.current
    val faviconSpecs = remember(items) {
        items.associate { it.id to FaviconKeyResolver.resolve(it) }
    }
    val pageRequestKey = remember(items, faviconSpecs) {
        items.map { it.id to faviconSpecs.getValue(it.id).stableBatchKey }
    }
    var faviconsByDocId by remember(pageRequestKey, nonEInkMode) {
        mutableStateOf(items.associate { it.id to peekCachedFavicon(it) })
    }
    val currentFavicons by rememberUpdatedState(faviconsByDocId)
    val currentItems by rememberUpdatedState(items)
    val currentPageRequestKey by rememberUpdatedState(pageRequestKey)
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(pageRequestKey, nonEInkMode, isScreenInteractive, faviconCacheVersion, lifecycleOwner) {
        if (!isScreenInteractive) return@LaunchedEffect
        val requestKeyAtStart = pageRequestKey
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val snapshotItems = currentItems
            val existing = currentFavicons
            val missingDocs = snapshotItems.filter { it.isArticle && existing[it.id] == null }
            if (missingDocs.isEmpty()) return@repeatOnLifecycle
            val peekedHits = buildMap<String, FaviconBitmap> {
                for (doc in missingDocs) {
                    peekCachedFavicon(doc)?.let { put(doc.id, it) }
                }
            }
            val stillMissing = missingDocs.filter { it.id !in peekedHits }
            val loaded = if (stillMissing.isNotEmpty()) {
                loadFaviconsForPage(stillMissing)
            } else {
                emptyMap()
            }
            if (currentPageRequestKey != requestKeyAtStart) return@repeatOnLifecycle
            val mergedNew = buildMap<String, FaviconBitmap> {
                putAll(peekedHits)
                for ((id, fav) in loaded) {
                    if (fav != null) put(id, fav)
                }
            }
            val latest = currentFavicons
            if (mergedNew.any { (id, _) -> latest[id] == null }) {
                faviconsByDocId = latest + mergedNew
            }
        }
    }

    val textMeasurer = rememberTextMeasurer(cacheSize = 32)

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val adaptiveRowsPerPage = computeAdaptiveArticleRowsPerPage(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            requestedRowsPerPage = requestedRowsPerPage,
        )
        val rowLayout = computeArticleRowLayout(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
            rowsPerPage = adaptiveRowsPerPage,
        )
        val titleMaxLines = rowLayout.titleMaxLines
        val snippetMaxLines = rowLayout.snippetMaxLines
        val singleLineTitleSnippetMaxLines = rowLayout.singleLineTitleSnippetMaxLines
        val verticalPadding = rowLayout.verticalPaddingDp.dp
        val rowGap = rowLayout.rowGapDp.dp
        val titleMaxWidthPx = with(density) {
            val horizPadPx = horizontalPadding.roundToPx() * 2
            val maxContentWidthPx = 680.dp.roundToPx()
            (constraints.maxWidth - horizPadPx).coerceAtLeast(0).coerceAtMost(maxContentWidthPx)
        }

        if (items.size > adaptiveRowsPerPage) {
            val minSlotDp = computeArticleMinSlotDp(density.fontScale).dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                items.forEachIndexed { index, doc ->
                    if (index > 0) EInkDivider(thickness = 1.dp)
                    val rowInlineActions = if (inlineActionState != null) {
                        inlineActionsFor(doc)
                    } else {
                        emptyList()
                    }
                    val rowOnOpen = remember(doc, onOpenDocument) { { onOpenDocument(doc) } }
                    ArticleRow(
                        doc = doc,
                        meta = metaFormatter(doc, doc.id in activeDownloads, readingCharsPerMinute, nowEpochMs),
                        isSeenDisplay = showSeenState && (doc.isSeen || doc.id in sessionSeenIds),
                        isContinueReading = doc.id == continueReadingDocId,
                        isDownloading = doc.id in activeDownloads,
                        titleMaxLines = titleMaxLines,
                        snippetMaxLines = snippetMaxLines,
                        singleLineTitleSnippetMaxLines = singleLineTitleSnippetMaxLines,
                        titleMaxWidthPx = titleMaxWidthPx,
                        textMeasurer = textMeasurer,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        horizontalPadding = horizontalPadding,
                        favicon = faviconsByDocId[doc.id],
                        faviconMonogram = faviconSpecs[doc.id]?.monogram,
                        nonEInkMode = nonEInkMode,
                        onOpenDocument = rowOnOpen,
                        inlineActionState = inlineActionState,
                        inlineActions = rowInlineActions,
                        fillBoundedHeight = false,
                        minRowHeight = minSlotDp,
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
                inlineActionState = inlineActionState,
            ) { doc, rowModifier ->
                val rowInlineActions = if (inlineActionState != null) {
                    inlineActionsFor(doc)
                } else {
                    emptyList()
                }
                val rowOnOpen = remember(doc, onOpenDocument) { { onOpenDocument(doc) } }
                ArticleRow(
                    doc = doc,
                    meta = metaFormatter(doc, doc.id in activeDownloads, readingCharsPerMinute, nowEpochMs),
                    isSeenDisplay = showSeenState && (doc.isSeen || doc.id in sessionSeenIds),
                    isContinueReading = doc.id == continueReadingDocId,
                    isDownloading = doc.id in activeDownloads,
                    titleMaxLines = titleMaxLines,
                    snippetMaxLines = snippetMaxLines,
                    singleLineTitleSnippetMaxLines = singleLineTitleSnippetMaxLines,
                    titleMaxWidthPx = titleMaxWidthPx,
                    textMeasurer = textMeasurer,
                    verticalPadding = verticalPadding,
                    rowGap = rowGap,
                    horizontalPadding = horizontalPadding,
                    favicon = faviconsByDocId[doc.id],
                    faviconMonogram = faviconSpecs[doc.id]?.monogram,
                    nonEInkMode = nonEInkMode,
                    onOpenDocument = rowOnOpen,
                    inlineActionState = inlineActionState,
                    inlineActions = rowInlineActions,
                    fillBoundedHeight = true,
                    modifier = rowModifier,
                )
            }
        }
    }
}

@Composable
internal fun ScrollableArticleRow(
    doc: ReaderDocumentEntity,
    meta: ArticleCardMeta,
    isSeenDisplay: Boolean,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    isScreenInteractive: Boolean,
    faviconCacheVersion: Int,
    peekCachedFavicon: (ReaderDocumentEntity) -> FaviconBitmap?,
    loadFaviconBitmap: suspend (ReaderDocumentEntity) -> FaviconBitmap?,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
    isContinueReading: Boolean = false,
    isDownloading: Boolean = false,
    swipeActions: EInkSwipeActionSpec? = null,
) {
    val spec = remember(doc.id, doc.sourceIconUrl, doc.feedHomeUrl, doc.sourceUrl, doc.sourceName, doc.kind) {
        FaviconKeyResolver.resolve(doc)
    }
    var favicon by remember(spec.stableBatchKey, nonEInkMode) {
        mutableStateOf(peekCachedFavicon(doc))
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(spec.stableBatchKey, nonEInkMode, isScreenInteractive, lifecycleOwner) {
        if (!isScreenInteractive || favicon != null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (favicon != null) return@repeatOnLifecycle
            val loaded = peekCachedFavicon(doc) ?: loadFaviconBitmap(doc)
            if (loaded != null) {
                favicon = loaded
            }
        }
    }
    LaunchedEffect(spec.stableBatchKey, nonEInkMode, faviconCacheVersion) {
        if (favicon == null) {
            peekCachedFavicon(doc)?.let { favicon = it }
        }
    }
    ArticleRow(
        doc = doc,
        meta = meta,
        isSeenDisplay = isSeenDisplay,
        isContinueReading = isContinueReading,
        isDownloading = isDownloading,
        titleMaxLines = 2,
        snippetMaxLines = 2,
        verticalPadding = 10.dp,
        rowGap = 3.dp,
        horizontalPadding = horizontalPadding,
        favicon = favicon,
        faviconMonogram = spec.monogram,
        nonEInkMode = nonEInkMode,
        onOpenDocument = onOpenDocument,
        inlineActionState = null,
        inlineActions = emptyList(),
        swipeActions = swipeActions,
        fillBoundedHeight = false,
        modifier = modifier,
    )
}

@Composable
internal fun ArticleRow(
    doc: ReaderDocumentEntity,
    meta: ArticleCardMeta,
    isSeenDisplay: Boolean = false,
    titleMaxLines: Int,
    snippetMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
    favicon: FaviconBitmap? = null,
    faviconMonogram: FaviconMonogram? = null,
    nonEInkMode: Boolean = false,
    singleLineTitleSnippetMaxLines: Int = snippetMaxLines,
    titleMaxWidthPx: Int = 0,
    textMeasurer: TextMeasurer? = null,
    isContinueReading: Boolean = false,
    isDownloading: Boolean = false,
    inlineActionState: EInkInlineActionState? = null,
    inlineActions: List<EInkInlineAction> = emptyList(),
    swipeActions: EInkSwipeActionSpec? = null,
    fillBoundedHeight: Boolean = true,
    minRowHeight: Dp = Dp.Unspecified,
) {
    val colors = EInkTheme.colors
    val metaTextStyle = EInkTypography.caption.copy(
        color = colors.inkSecondary,
        fontWeight = if (isSeenDisplay) FontWeight.Normal else EInkTypography.caption.fontWeight,
        fontFeatureSettings = "tnum",
    )
    val titleText = doc.title.ifBlank { "Untitled Article" }
    val titleStyle = EInkTypography.rowTitle.copy(
        color = if (isSeenDisplay) colors.inkSecondary else colors.ink,
        fontWeight = if (isSeenDisplay) FontWeight.Normal else FontWeight.Bold,
    )
    val clampedTitleMaxLines = titleMaxLines.coerceIn(1, 2)
    val baseSnippetMaxLines = snippetMaxLines.coerceIn(0, 2)
    val effectiveSnippetMaxLines = if (
        baseSnippetMaxLines == 0 ||
        doc.summary.isBlank() ||
        singleLineTitleSnippetMaxLines <= baseSnippetMaxLines
    ) {
        baseSnippetMaxLines
    } else if (clampedTitleMaxLines <= 1) {
        singleLineTitleSnippetMaxLines.coerceIn(baseSnippetMaxLines, 2)
    } else if (textMeasurer != null && titleMaxWidthPx > 0) {
        val measuredTitleLines = remember(
            textMeasurer,
            titleText,
            titleStyle,
            clampedTitleMaxLines,
            titleMaxWidthPx,
        ) {
            textMeasurer.measure(
                text = titleText,
                style = titleStyle,
                overflow = TextOverflow.Ellipsis,
                maxLines = clampedTitleMaxLines,
                constraints = Constraints(maxWidth = titleMaxWidthPx),
            ).lineCount
        }
        resolveArticleSnippetMaxLines(
            titleLineCount = measuredTitleLines,
            snippetMaxLines = baseSnippetMaxLines,
            singleLineTitleSnippetMaxLines = singleLineTitleSnippetMaxLines,
        )
    } else {
        baseSnippetMaxLines
    }
    val rowContentDescription = if (isContinueReading) {
        EInkFormatters.formatContinueReadingContentDescription(doc, isDownloading)
    } else {
        null
    }
    val innerContent: @Composable ColumnScope.() -> Unit = {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (doc.isArticle) {
                    HomeFaviconBadge(
                        favicon = favicon,
                        monogram = faviconMonogram ?: FaviconKeyResolver.resolveMonogram(doc),
                        nonEInkMode = nonEInkMode,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                if (doc.isFavorite) {
                    HeartGlyph(
                        filled = true,
                        color = colors.accent,
                        modifier = Modifier.size(11.dp),
                        contentDescription = "Favorite",
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                }
                SourceAndDetailText(
                    source = meta.source,
                    detailSuffix = meta.detailSuffix,
                    style = metaTextStyle,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (isContinueReading) {
                Spacer(modifier = Modifier.width(8.dp))
                ContinueReadingBadge(
                    horizontalPadding = 5.dp,
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                )
            } else {
                val dateLabel = meta.dateLabel
                if (!dateLabel.isNullOrEmpty()) {
                    Spacer(modifier = Modifier.width(8.dp))
                    BasicText(
                        text = dateLabel,
                        style = metaTextStyle,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        BasicText(
            text = titleText,
            style = titleStyle,
            maxLines = clampedTitleMaxLines,
            overflow = TextOverflow.Ellipsis,
        )
        if (effectiveSnippetMaxLines > 0 && doc.summary.isNotBlank()) {
            BasicText(
                text = doc.summary,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontWeight = FontWeight.Normal,
                ),
                maxLines = effectiveSnippetMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (swipeActions != null) {
        val innerModifier = when {
            fillBoundedHeight -> Modifier.fillMaxSize()
            minRowHeight != Dp.Unspecified -> Modifier.fillMaxWidth().defaultMinSize(minHeight = minRowHeight)
            else -> Modifier.fillMaxWidth()
        }
        EInkSwipeActionRow(
            actions = swipeActions,
            onClick = onOpenDocument,
            contentDescription = rowContentDescription,
            modifier = modifier,
        ) {
            HomeArticleRowContent(
                verticalPadding = verticalPadding,
                rowGap = rowGap,
                modifier = innerModifier,
                horizontalPadding = horizontalPadding,
                showStartAccentStripe = isContinueReading,
                content = innerContent,
            )
        }
    } else if (inlineActionState != null) {
        val innerModifier = when {
            fillBoundedHeight -> Modifier.fillMaxSize()
            minRowHeight != Dp.Unspecified -> Modifier.fillMaxWidth().defaultMinSize(minHeight = minRowHeight)
            else -> Modifier.fillMaxWidth()
        }
        EInkInlineActionRow(
            itemKey = doc.id,
            state = inlineActionState,
            actions = inlineActions,
            onClick = onOpenDocument,
            normalContentDescription = rowContentDescription,
            modifier = modifier,
        ) {
            HomeArticleRowContent(
                verticalPadding = verticalPadding,
                rowGap = rowGap,
                modifier = innerModifier,
                horizontalPadding = horizontalPadding,
                showStartAccentStripe = isContinueReading,
                content = innerContent,
            )
        }
    } else {
        HomeArticleRowContent(
            verticalPadding = verticalPadding,
            rowGap = rowGap,
            modifier = modifier.eInkClickable(
                contentDescription = rowContentDescription,
                onClick = onOpenDocument,
            ),
            horizontalPadding = horizontalPadding,
            showStartAccentStripe = isContinueReading,
            content = innerContent,
        )
    }
}

@Composable
private fun SourceAndDetailText(
    source: String,
    detailSuffix: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    if (detailSuffix.isBlank()) {
        BasicText(
            text = source,
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
        return
    }
    Layout(
        modifier = modifier,
        content = {
            BasicText(
                text = source,
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = " · $detailSuffix",
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    ) { measurables, constraints ->
        val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        val sourceMeasurable = measurables[0]
        val detailMeasurable = measurables[1]
        val detailMaxWidth = if (maxWidth == Int.MAX_VALUE) {
            Int.MAX_VALUE
        } else {
            val desiredSource = sourceMeasurable.maxIntrinsicWidth(constraints.maxHeight)
            val desiredDetail = detailMeasurable.maxIntrinsicWidth(constraints.maxHeight)
            if (desiredSource.toLong() + desiredDetail.toLong() <= maxWidth.toLong()) {
                maxWidth
            } else {
                val minSourceShare = minOf(desiredSource, (maxWidth * 0.42f).toInt())
                (maxWidth - minSourceShare).coerceAtLeast(0)
            }
        }
        val detailPlaceable = detailMeasurable.measure(
            constraints.copy(minWidth = 0, maxWidth = detailMaxWidth),
        )
        val sourceMaxWidth = if (maxWidth == Int.MAX_VALUE) {
            Int.MAX_VALUE
        } else {
            (maxWidth - detailPlaceable.width).coerceAtLeast(0)
        }
        val sourcePlaceable = sourceMeasurable.measure(
            constraints.copy(minWidth = 0, maxWidth = sourceMaxWidth),
        )
        val width = (sourcePlaceable.width + detailPlaceable.width).coerceIn(constraints.minWidth, maxWidth)
        val height = maxOf(sourcePlaceable.height, detailPlaceable.height).coerceIn(
            constraints.minHeight,
            constraints.maxHeight,
        )
        layout(width, height) {
            sourcePlaceable.placeRelative(0, (height - sourcePlaceable.height) / 2)
            detailPlaceable.placeRelative(sourcePlaceable.width, (height - detailPlaceable.height) / 2)
        }
    }
}

@Composable
private fun ArticleRowPagePreviewContent(
    nonEInkMode: Boolean,
    includeFourthDoc: Boolean = false,
) {
    val sampleBitmap = remember {
        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(34, 116, 165))
        }
    }
    val previewNowMs = remember { Instant.parse("2026-11-30T22:00:00Z").toEpochMilli() }
    val docs = remember(previewNowMs, includeFourthDoc) {
        buildList {
            add(
                ReaderDocumentEntity(
                    id = "p1",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Understanding E-Ink Refresh Cycles on Mudita Kompakt",
                    sourceName = "Stratechery",
                    sourceUrl = "https://stratechery.com/2026/eink",
                    summary = "A look at waveform tables, partial updates, and why single-batch rendering eliminates flash.",
                    readingMinutes = 6,
                    feedPublishedAtMs = previewNowMs - 3 * 3_600_000L,
                    isFavorite = true,
                ),
            )
            add(
                ReaderDocumentEntity(
                    id = "p2",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.READWISE.id,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "A Very Long Metadata Line Test With Seen And Favorite Badges",
                    sourceName = "The Pragmatic Engineer",
                    sourceUrl = "https://newsletter.pragmaticengineer.com/p/test",
                    summary = "Testing 320dp metadata eyebrow truncation with 18dp badge, heart, and right-aligned date.",
                    readingMinutes = 12,
                    feedPublishedAtMs = Instant.parse("2026-11-25T00:00:00Z").toEpochMilli(),
                    isSeen = true,
                    isFavorite = true,
                ),
            )
            add(
                ReaderDocumentEntity(
                    id = "p3",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.GREADER.id,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "日本語ニュースフィードのテスト記事",
                    sourceName = "日本語",
                    sourceUrl = "https://example.jp/article",
                    summary = "Fallback Canvas document glyph when source name and host yield no ASCII alphanumeric.",
                    readingMinutes = 4,
                    feedPublishedAtMs = Instant.parse("2025-11-18T12:00:00Z").toEpochMilli(),
                ),
            )
            if (includeFourthDoc) {
                add(
                    ReaderDocumentEntity(
                        id = "p4",
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.READWISE.id,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Designing Calm Typography for Small E-Ink Displays",
                        sourceName = "Readwise Blog",
                        sourceUrl = "https://blog.readwise.io/typography",
                        summary = "Balancing line height, contrast, and margins for long-form mobile reading.",
                        readingMinutes = 8,
                        feedPublishedAtMs = Instant.parse("2025-11-10T09:00:00Z").toEpochMilli(),
                    ),
                )
            }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(EInkTheme.colors.background),
    ) {
        ArticleRowPage(
            items = docs,
            rowsPerPage = 4,
            activeDownloads = emptySet(),
            readingCharsPerMinute = 1100f,
            nowEpochMs = previewNowMs,
            metaFormatter = { d, isDl, cpm, nowMs -> EInkFormatters.formatFeedCardMeta(d, isDl, cpm, nowMs) },
            showSeenState = true,
            nonEInkMode = nonEInkMode,
            peekCachedFavicon = { if (it.id == "p1") FaviconBitmap(sampleBitmap) else null },
            onOpenDocument = {},
        )
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun ArticleRowPageEInkDayKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
        ArticleRowPagePreviewContent(nonEInkMode = false)
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun ArticleRowPageEInkNightKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.ON, nonEInkMode = false) {
        ArticleRowPagePreviewContent(nonEInkMode = false)
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun ArticleRowPageSepiaLargeFontKompaktPreview() {
    val baseDensity = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 1.35f)) {
        EInkTheme(
            nightModeSetting = NightModeSetting.OFF,
            nonEInkMode = true,
            lightColorTheme = LightColorTheme.SEPIA,
        ) {
            ArticleRowPagePreviewContent(nonEInkMode = true)
        }
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun ArticleRowPageNavyDarkKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.ON,
        nonEInkMode = true,
        darkColorTheme = DarkColorTheme.NAVY,
    ) {
        ArticleRowPagePreviewContent(nonEInkMode = true)
    }
}

@Preview(widthDp = 320, heightDp = 413, showBackground = true)
@Composable
internal fun ArticleRowPageEInkLargeUiFontKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        nonEInkMode = false,
        uiFontScalePercent = 140,
    ) {
        ArticleRowPagePreviewContent(nonEInkMode = false, includeFourthDoc = true)
    }
}

@Composable
private fun HomeInlineActionsPreviewHost(
    selectedTab: HomeTab,
    feedFilter: FeedFilter = FeedFilter.UNSEEN,
    articleFilter: ArticleFilter = ArticleFilter.LATER,
    openDocId: String,
    nightModeSetting: NightModeSetting = NightModeSetting.OFF,
    nonEInkMode: Boolean = false,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    uiFontScalePercent: Int = 100,
) {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    val previewNowMs = remember { Instant.parse("2026-11-30T22:00:00Z").toEpochMilli() }
    val feedUnseen = remember(previewNowMs) {
        listOf(
            ReaderDocumentEntity(
                id = "fu1",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Understanding E-Ink Refresh Cycles on Mudita Kompakt",
                sourceName = "Stratechery",
                summary = "Waveform tables, partial updates, and crisp 2-token UI.",
                readingMinutes = 6,
                feedPublishedAtMs = previewNowMs - 3 * 3_600_000L,
            ),
            ReaderDocumentEntity(
                id = "fu2",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "StaticLayout Pagination Without Layout Jitter",
                sourceName = "Pragmatic Engineer",
                summary = "Measuring line breaks off the main thread for instant page flips.",
                readingMinutes = 9,
                feedPublishedAtMs = previewNowMs - 5 * 3_600_000L,
            ),
            ReaderDocumentEntity(
                id = "fu3",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Why Reverse-Chronological Feeds Work Best",
                sourceName = "Ribbonfarm",
                summary = "Predictable chronological streams without ranking noise.",
                readingMinutes = 5,
                feedPublishedAtMs = previewNowMs - 9 * 3_600_000L,
            ),
            ReaderDocumentEntity(
                id = "fu4",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Designing Calm Typography for Small Displays",
                sourceName = "Readwise Blog",
                summary = "Balancing line height, contrast, and page density.",
                readingMinutes = 8,
                feedPublishedAtMs = previewNowMs - 14 * 3_600_000L,
            ),
        )
    }
    val feedSeen = remember(previewNowMs) {
        listOf(
            ReaderDocumentEntity(
                id = "fs1",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen Feed Article With Inline Triage Strip",
                sourceName = "Stratechery",
                summary = "Toggle back to Unseen or save to Later right from the Feed list.",
                readingMinutes = 7,
                feedPublishedAtMs = previewNowMs - 2 * 3_600_000L,
                isSeen = true,
            ),
            ReaderDocumentEntity(
                id = "fs2",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Notes on Calibre Series Metadata Over HTTP Range",
                sourceName = "EPUB Journal",
                summary = "Sniffing OPF package attributes cleanly.",
                readingMinutes = 4,
                feedPublishedAtMs = previewNowMs - 18 * 3_600_000L,
                isSeen = true,
            ),
        )
    }
    val laterArticles = remember(previewNowMs) {
        listOf(
            ReaderDocumentEntity(
                id = "l1",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Designing Crisp E-Ink Interfaces for Pocket Readers",
                sourceName = "Stratechery",
                summary = "Fixed-slot paging and 2-token palettes keep Carta 1300 crisp.",
                readingMinutes = 8,
                readingProgress = 0.42f,
                addedAtMs = previewNowMs - 2 * 3_600_000L,
                isDownloaded = true,
            ),
            ReaderDocumentEntity(
                id = "l2",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "A Field Guide to StaticLayout Pagination",
                sourceName = "Pragmatic Engineer",
                summary = "Measuring line heights off the main thread.",
                readingMinutes = 12,
                addedAtMs = previewNowMs - 6 * 3_600_000L,
                isDownloaded = true,
                isFavorite = true,
            ),
            ReaderDocumentEntity(
                id = "l3",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Why Reverse-Chronological Saved Order Matters",
                sourceName = "Ribbonfarm",
                summary = "Keeping newly saved essays pinned at the top.",
                readingMinutes = 5,
                addedAtMs = previewNowMs - 24 * 3_600_000L,
                isDownloaded = true,
            ),
        )
    }
    val archiveArticles = remember(previewNowMs) {
        listOf(
            ReaderDocumentEntity(
                id = "a1",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archived Deep Dive With Long Press Triage Actions",
                sourceName = "Stratechery",
                summary = "Restore to Later or remove favorite in place.",
                readingMinutes = 10,
                readingProgress = 1f,
                addedAtMs = previewNowMs - 48 * 3_600_000L,
                sortTimestampMs = previewNowMs - 3_600_000L,
                isFavorite = true,
            ),
            ReaderDocumentEntity(
                id = "a2",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Offline Caching and Incremental Deltas",
                sourceName = "Pragmatic Engineer",
                summary = "Syncing incremental article state reliably.",
                readingMinutes = 6,
                readingProgress = 1f,
                addedAtMs = previewNowMs - 72 * 3_600_000L,
                sortTimestampMs = previewNowMs - 7_200_000L,
            ),
        )
    }
    val inlineActionState = remember(openDocId) {
        EInkInlineActionState().apply { open(openDocId) }
    }
    EInkTheme(
        nightModeSetting = nightModeSetting,
        nonEInkMode = nonEInkMode,
        lightColorTheme = lightColorTheme,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        HomeScreen(
            selectedTab = selectedTab,
            feedFilter = feedFilter,
            articleFilter = articleFilter,
            feedUnseenArticles = feedUnseen,
            feedSeenArticles = feedSeen,
            laterArticles = laterArticles,
            archiveArticles = archiveArticles,
            books = emptyList(),
            continueReadingLaterArticle = laterArticles[0],
            laterPage = 0,
            archivePage = 0,
            booksPage = 0,
            nonEInkMode = nonEInkMode,
            activeDownloads = emptySet(),
            accountSnapshot = AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(rwAcc),
                tabBindings = mapOf(
                    TabSlot.FEED to rwAcc.id,
                    TabSlot.LATER to rwAcc.id,
                ),
            ),
            laterCapabilities = BackendCapabilities(
                supportsArchive = true,
                supportsFavorites = true,
            ),
            onSelectTab = {},
            onSelectArticleFilter = {},
            onLaterPageChange = {},
            onArchivePageChange = {},
            onBooksPageChange = {},
            onResetPageToZero = {},
            onSyncNow = {},
            onOpenSettings = {},
            onOpenDocument = {},
            peekCachedCover = { null },
            loadCoverBitmap = { null },
            inlineActionState = inlineActionState,
            nowMsProvider = { previewNowMs },
        )
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun HomeFeedInlineActionsEInkDayKompaktPreview() {
    HomeInlineActionsPreviewHost(
        selectedTab = HomeTab.FEED,
        feedFilter = FeedFilter.UNSEEN,
        openDocId = "fu2",
    )
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun HomeFeedInlineActionsEInkNightKompaktPreview() {
    HomeInlineActionsPreviewHost(
        selectedTab = HomeTab.FEED,
        feedFilter = FeedFilter.SEEN,
        openDocId = "fs1",
        nightModeSetting = NightModeSetting.ON,
    )
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun HomeLaterSwipeActionsSepiaKompaktPreview() {
    HomeInlineActionsPreviewHost(
        selectedTab = HomeTab.LATER,
        articleFilter = ArticleFilter.LATER,
        openDocId = "",
        nonEInkMode = true,
        lightColorTheme = LightColorTheme.SEPIA,
    )
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun HomeArchiveInlineActionsLargeUiFontKompaktPreview() {
    HomeInlineActionsPreviewHost(
        selectedTab = HomeTab.LATER,
        articleFilter = ArticleFilter.ARCHIVE,
        openDocId = "a1",
        uiFontScalePercent = 140,
    )
}
