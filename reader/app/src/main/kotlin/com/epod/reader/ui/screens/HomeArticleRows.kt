package com.epod.reader.ui.screens

import android.graphics.Bitmap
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.InstantPageFlipContainer
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.FaviconKeyResolver
import com.epod.reader.data.FaviconMonogram
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.SyncProgress
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EyeGlyph
import com.epod.reader.ui.components.HeartGlyph
import com.epod.reader.ui.components.HomeFaviconBadge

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
    val label = progress.message.ifBlank { "Syncing…" }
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
internal fun ArticleRowPage(
    items: List<ReaderDocumentEntity>,
    rowsPerPage: Int,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float,
    metaFormatter: (ReaderDocumentEntity, Boolean, Float) -> String,
    sessionSeenIds: Set<String> = emptySet(),
    showSeenState: Boolean = false,
    horizontalPadding: Dp = 12.dp,
    nonEInkMode: Boolean = false,
    isScreenInteractive: Boolean = true,
    faviconCacheVersion: Int = 0,
    peekCachedFavicon: (ReaderDocumentEntity) -> Bitmap? = { null },
    loadFaviconsForPage: suspend (List<ReaderDocumentEntity>) -> Map<String, Bitmap?> = { emptyMap() },
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
) {
    val requestedRowsPerPage = rowsPerPage.coerceAtLeast(ReaderViewModel.ARTICLES_PER_PAGE)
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
            val peekedHits = buildMap<String, Bitmap> {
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
            val mergedNew = buildMap<String, Bitmap> {
                putAll(peekedHits)
                for ((id, bmp) in loaded) {
                    if (bmp != null) put(id, bmp)
                }
            }
            val latest = currentFavicons
            if (mergedNew.any { (id, _) -> latest[id] == null }) {
                faviconsByDocId = latest + mergedNew
            }
        }
    }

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
                    ArticleRow(
                        doc = doc,
                        metaText = metaFormatter(doc, doc.id in activeDownloads, readingCharsPerMinute),
                        isSeenDisplay = showSeenState && (doc.isSeen || doc.id in sessionSeenIds),
                        titleMaxLines = titleMaxLines,
                        snippetMaxLines = snippetMaxLines,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        horizontalPadding = horizontalPadding,
                        faviconBitmap = faviconsByDocId[doc.id],
                        faviconMonogram = faviconSpecs[doc.id]?.monogram,
                        nonEInkMode = nonEInkMode,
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
                ArticleRow(
                    doc = doc,
                    metaText = metaFormatter(doc, doc.id in activeDownloads, readingCharsPerMinute),
                    isSeenDisplay = showSeenState && (doc.isSeen || doc.id in sessionSeenIds),
                    titleMaxLines = titleMaxLines,
                    snippetMaxLines = snippetMaxLines,
                    verticalPadding = verticalPadding,
                    rowGap = rowGap,
                    horizontalPadding = horizontalPadding,
                    faviconBitmap = faviconsByDocId[doc.id],
                    faviconMonogram = faviconSpecs[doc.id]?.monogram,
                    nonEInkMode = nonEInkMode,
                    onOpenDocument = { onOpenDocument(doc) },
                    modifier = rowModifier,
                )
            }
        }
    }
}

@Composable
internal fun ScrollableArticleRow(
    doc: ReaderDocumentEntity,
    metaText: String,
    isSeenDisplay: Boolean,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    isScreenInteractive: Boolean,
    faviconCacheVersion: Int,
    peekCachedFavicon: (ReaderDocumentEntity) -> Bitmap?,
    loadFaviconBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spec = remember(doc.id, doc.sourceIconUrl, doc.feedHomeUrl, doc.sourceUrl, doc.sourceName, doc.kind) {
        FaviconKeyResolver.resolve(doc)
    }
    var faviconBitmap by remember(spec.stableBatchKey, nonEInkMode) {
        mutableStateOf(peekCachedFavicon(doc))
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(spec.stableBatchKey, nonEInkMode, isScreenInteractive, lifecycleOwner) {
        if (!isScreenInteractive || faviconBitmap != null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (faviconBitmap != null) return@repeatOnLifecycle
            val loaded = peekCachedFavicon(doc) ?: loadFaviconBitmap(doc)
            if (loaded != null) {
                faviconBitmap = loaded
            }
        }
    }
    LaunchedEffect(spec.stableBatchKey, nonEInkMode, faviconCacheVersion) {
        if (faviconBitmap == null) {
            peekCachedFavicon(doc)?.let { faviconBitmap = it }
        }
    }
    ArticleRow(
        doc = doc,
        metaText = metaText,
        isSeenDisplay = isSeenDisplay,
        titleMaxLines = 2,
        snippetMaxLines = 2,
        verticalPadding = 10.dp,
        rowGap = 3.dp,
        horizontalPadding = horizontalPadding,
        faviconBitmap = faviconBitmap,
        faviconMonogram = spec.monogram,
        nonEInkMode = nonEInkMode,
        onOpenDocument = onOpenDocument,
        modifier = modifier,
    )
}

@Composable
internal fun ArticleRow(
    doc: ReaderDocumentEntity,
    metaText: String,
    isSeenDisplay: Boolean = false,
    titleMaxLines: Int,
    snippetMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 12.dp,
    faviconBitmap: Bitmap? = null,
    faviconMonogram: FaviconMonogram? = null,
    nonEInkMode: Boolean = false,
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
            if (doc.isArticle) {
                HomeFaviconBadge(
                    bitmap = faviconBitmap,
                    monogram = faviconMonogram ?: FaviconKeyResolver.resolveMonogram(doc),
                    nonEInkMode = nonEInkMode,
                )
            }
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
                text = metaText,
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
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
private fun ArticleRowPagePreviewContent(nonEInkMode: Boolean) {
    val sampleBitmap = remember {
        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(34, 116, 165))
        }
    }
    val docs = remember {
        listOf(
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
                isFavorite = true,
            ),
            ReaderDocumentEntity(
                id = "p2",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "A Very Long Metadata Line Test With Seen And Favorite Badges",
                sourceName = "The Pragmatic Engineer",
                sourceUrl = "https://newsletter.pragmaticengineer.com/p/test",
                summary = "Testing 320dp metadata row truncation with badge, heart, and eye glyphs.",
                readingMinutes = 12,
                isSeen = true,
                isFavorite = true,
            ),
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
            ),
        )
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
            metaFormatter = { d, isDl, cpm -> EInkFormatters.formatFeedMeta(d, isDl, cpm) },
            showSeenState = true,
            nonEInkMode = nonEInkMode,
            peekCachedFavicon = { if (it.id == "p1") sampleBitmap else null },
            onOpenDocument = {},
        )
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
private fun ArticleRowPageEInkDayKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
        ArticleRowPagePreviewContent(nonEInkMode = false)
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
private fun ArticleRowPageEInkNightKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.ON, nonEInkMode = false) {
        ArticleRowPagePreviewContent(nonEInkMode = false)
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
private fun ArticleRowPageSepiaLargeFontKompaktPreview() {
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
private fun ArticleRowPageNavyDarkKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.ON,
        nonEInkMode = true,
        darkColorTheme = DarkColorTheme.NAVY,
    ) {
        ArticleRowPagePreviewContent(nonEInkMode = true)
    }
}
