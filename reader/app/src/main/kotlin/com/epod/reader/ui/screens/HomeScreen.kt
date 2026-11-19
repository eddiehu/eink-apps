package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.data.ReadingPaceTracker
import com.epod.reader.data.SyncProgress
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.components.BookCoverFallback
import com.epod.reader.ui.components.CloudDownloadGlyph
import com.epod.reader.ui.components.EInkButton
import com.epod.reader.ui.components.EInkButtonShape
import com.epod.reader.ui.components.EInkDivider
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.EInkIconButton
import com.epod.reader.ui.components.EInkSegmentedToggle
import com.epod.reader.ui.components.EInkTopBar
import com.epod.reader.ui.components.EyeGlyph
import com.epod.reader.ui.components.InstantPageFlipContainer
import com.epod.reader.ui.components.SettingsGearGlyph
import com.epod.reader.ui.components.eInkClickable
import com.epod.reader.ui.components.eInkVerticalSwipe
import com.epod.reader.ui.theme.DayEInkColors
import com.epod.reader.ui.theme.EInkTheme
import com.epod.reader.ui.theme.EInkTypography
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val SYNC_PROGRESS_POLL_INTERVAL_MS = 5_000L

@Composable
fun HomeScreen(
    selectedTab: HomeTab,
    feedFilter: FeedFilter = FeedFilter.UNSEEN,
    articleFilter: ArticleFilter,
    feedUnseenArticles: List<ReaderDocumentEntity> = emptyList(),
    feedSeenArticles: List<ReaderDocumentEntity> = emptyList(),
    laterArticles: List<ReaderDocumentEntity>,
    archiveArticles: List<ReaderDocumentEntity>,
    activeBooks: List<ReaderDocumentEntity>,
    feedUnseenPage: Int = 0,
    feedSeenPage: Int = 0,
    laterPage: Int,
    archivePage: Int,
    booksPage: Int,
    sessionSeenIds: Set<String> = emptySet(),
    feedMarkSeenOnFlip: Boolean = true,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float = ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
    isSyncing: Boolean,
    syncProgress: SyncProgress = SyncProgress(),
    syncError: String?,
    onSelectTab: (HomeTab) -> Unit,
    onSelectFeedFilter: (FeedFilter) -> Unit = {},
    onSelectArticleFilter: (ArticleFilter) -> Unit,
    onFeedUnseenPageChange: (Int) -> Unit = {},
    onFeedSeenPageChange: (Int) -> Unit = {},
    onAdvancePastFinalFeedUnseenPage: () -> Unit = {},
    onLaterPageChange: (Int) -> Unit,
    onArchivePageChange: (Int) -> Unit,
    onBooksPageChange: (Int) -> Unit,
    onResetPageToZero: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    var refreshToastTrigger by remember { mutableIntStateOf(0) }
    var showRefreshingToast by remember { mutableStateOf(false) }

    // 5-second E-Ink cadence for sync/download progress updates (instant on start & finish, 0 Hz when idle)
    val latestSyncProgress by rememberUpdatedState(syncProgress)
    var displayedSyncProgress by remember { mutableStateOf(syncProgress) }
    LaunchedEffect(syncProgress.active) {
        displayedSyncProgress = latestSyncProgress
        if (!syncProgress.active) return@LaunchedEffect
        while (isActive && latestSyncProgress.active) {
            delay(SYNC_PROGRESS_POLL_INTERVAL_MS)
            displayedSyncProgress = latestSyncProgress
        }
    }

    LaunchedEffect(refreshToastTrigger) {
        if (refreshToastTrigger == 0) return@LaunchedEffect
        showRefreshingToast = true
        delay(1_400L)
        showRefreshingToast = false
    }

    val activeFeedItems = when (feedFilter) {
        FeedFilter.UNSEEN -> feedUnseenArticles
        FeedFilter.SEEN -> feedSeenArticles
    }
    val currentFeedPage = when (feedFilter) {
        FeedFilter.UNSEEN -> feedUnseenPage
        FeedFilter.SEEN -> feedSeenPage
    }
    val feedTotalPages = ReaderViewModel.homePageCount(
        activeFeedItems.size,
        ReaderViewModel.FEED_ITEMS_PER_PAGE,
    )

    val activeArticles = when (articleFilter) {
        ArticleFilter.LATER -> laterArticles
        ArticleFilter.ARCHIVE -> archiveArticles
    }
    val currentArticlePage = when (articleFilter) {
        ArticleFilter.LATER -> laterPage
        ArticleFilter.ARCHIVE -> archivePage
    }
    val articlesTotalPages = ReaderViewModel.homePageCount(
        activeArticles.size,
        ReaderViewModel.ARTICLES_PER_PAGE,
    )
    val booksTotalPages = ReaderViewModel.homePageCount(
        activeBooks.size,
        ReaderViewModel.BOOKS_PER_PAGE,
    )

    val (activePage, activeTotalPages) = when (selectedTab) {
        HomeTab.FEED -> currentFeedPage.coerceIn(0, feedTotalPages - 1) to feedTotalPages
        HomeTab.LATER -> currentArticlePage.coerceIn(0, articlesTotalPages - 1) to articlesTotalPages
        HomeTab.BOOKS -> booksPage.coerceIn(0, booksTotalPages - 1) to booksTotalPages
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        EInkTopBar(
            leftContent = {
                when (selectedTab) {
                    HomeTab.FEED -> {
                        EInkSegmentedToggle(
                            options = listOf("Unseen", "Seen"),
                            selectedIndex = if (feedFilter == FeedFilter.UNSEEN) 0 else 1,
                            onSelect = { idx ->
                                onSelectFeedFilter(
                                    if (idx == 0) FeedFilter.UNSEEN else FeedFilter.SEEN,
                                )
                            },
                            minHeight = 32.dp,
                            horizontalPadding = 12.dp,
                            useEqualWeights = false,
                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        )
                    }

                    HomeTab.LATER -> {
                        EInkSegmentedToggle(
                            options = listOf("Later", "Archive"),
                            selectedIndex = if (articleFilter == ArticleFilter.LATER) 0 else 1,
                            onSelect = { idx ->
                                onSelectArticleFilter(
                                    if (idx == 0) ArticleFilter.LATER else ArticleFilter.ARCHIVE,
                                )
                            },
                            minHeight = 32.dp,
                            horizontalPadding = 12.dp,
                            useEqualWeights = false,
                            textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                        )
                    }

                    HomeTab.BOOKS -> {
                        BasicText(
                            text = "Books (${activeBooks.size})",
                            style = EInkTypography.headerTitle.copy(color = colors.ink),
                            maxLines = 1,
                            modifier = Modifier.padding(start = 2.dp),
                        )
                    }
                }
            },
            rightContent = {
                if (activeTotalPages > 1) {
                    EInkButton(
                        text = "${activePage + 1} / $activeTotalPages",
                        onClick = onResetPageToZero,
                        minHeight = 32.dp,
                        borderWidth = 2.dp,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        contentDescription = "Page ${activePage + 1} of $activeTotalPages, tap to jump to page 1",
                        textStyle = EInkTypography.caption.copy(
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                }
                EInkIconButton(
                    contentDescription = "Settings",
                    onClick = onOpenSettings,
                    buttonSize = 32.dp,
                    modifier = Modifier.size(32.dp),
                ) { fgColor ->
                    SettingsGearGlyph(
                        color = fgColor,
                        modifier = Modifier.size(17.dp),
                    )
                }
            },
        )

        val currentListIsEmpty = when (selectedTab) {
            HomeTab.FEED -> activeFeedItems.isEmpty()
            HomeTab.LATER -> activeArticles.isEmpty()
            HomeTab.BOOKS -> activeBooks.isEmpty()
        }
        val showTopSyncBanner = !currentListIsEmpty &&
            displayedSyncProgress.active &&
            (displayedSyncProgress.isInitialSync || displayedSyncProgress.total > 0)

        if (showTopSyncBanner) {
            HomeSyncProgressBanner(progress = displayedSyncProgress)
            EInkDivider(thickness = 1.dp)
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .eInkVerticalSwipe(
                    threshold = 56.dp,
                    onSwipeDown = {
                        refreshToastTrigger++
                        onSyncNow()
                    },
                ),
        ) {
            when (selectedTab) {
                HomeTab.FEED -> {
                    val onPageChange = when (feedFilter) {
                        FeedFilter.UNSEEN -> onFeedUnseenPageChange
                        FeedFilter.SEEN -> onFeedSeenPageChange
                    }
                    val swipePastEndHandler = if (
                        feedFilter == FeedFilter.UNSEEN &&
                        feedMarkSeenOnFlip &&
                        activeFeedItems.isNotEmpty()
                    ) {
                        onAdvancePastFinalFeedUnseenPage
                    } else {
                        null
                    }
                    InstantPageFlipContainer(
                        currentPage = activePage,
                        totalPages = feedTotalPages,
                        onPageChange = onPageChange,
                        onSwipePastEnd = swipePastEndHandler,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (activeFeedItems.isEmpty()) {
                            if (isSyncing || displayedSyncProgress.active) {
                                HomeSyncEmptyState(
                                    progress = displayedSyncProgress,
                                    fallbackMessage = "Syncing Readwise feed…",
                                )
                            } else {
                                HomeEmptyState(
                                    message = when {
                                        !syncError.isNullOrBlank() -> "Sync failed: $syncError\nPull down to retry."
                                        feedFilter == FeedFilter.UNSEEN -> "All caught up.\nPull down to refresh."
                                        else -> "No seen feed items.\nPull down to refresh."
                                    },
                                )
                            }
                        } else {
                            val startIdx = activePage * ReaderViewModel.FEED_ITEMS_PER_PAGE
                            val pageItems = activeFeedItems.subList(
                                startIdx,
                                minOf(startIdx + ReaderViewModel.FEED_ITEMS_PER_PAGE, activeFeedItems.size),
                            )
                            FeedFixedFourRowPage(
                                items = pageItems,
                                sessionSeenIds = sessionSeenIds,
                                activeDownloads = activeDownloads,
                                readingCharsPerMinute = readingCharsPerMinute,
                                onOpenDocument = onOpenDocument,
                            )
                        }
                    }
                }

                HomeTab.LATER -> {
                    val onPageChange = when (articleFilter) {
                        ArticleFilter.LATER -> onLaterPageChange
                        ArticleFilter.ARCHIVE -> onArchivePageChange
                    }
                    InstantPageFlipContainer(
                        currentPage = activePage,
                        totalPages = articlesTotalPages,
                        onPageChange = onPageChange,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (activeArticles.isEmpty()) {
                            if (isSyncing || displayedSyncProgress.active) {
                                HomeSyncEmptyState(
                                    progress = displayedSyncProgress,
                                    fallbackMessage = "Syncing Readwise articles…",
                                )
                            } else {
                                HomeEmptyState(
                                    message = when {
                                        !syncError.isNullOrBlank() -> "Sync failed: $syncError\nPull down to retry."
                                        articleFilter == ArticleFilter.LATER -> "No articles in Later.\nPull down to refresh."
                                        else -> "Archive is empty.\nPull down to refresh."
                                    },
                                )
                            }
                        } else {
                            val startIdx = activePage * ReaderViewModel.ARTICLES_PER_PAGE
                            val pageItems = activeArticles.subList(
                                startIdx,
                                minOf(startIdx + ReaderViewModel.ARTICLES_PER_PAGE, activeArticles.size),
                            )
                            ArticlesFixedSixRowPage(
                                items = pageItems,
                                activeDownloads = activeDownloads,
                                readingCharsPerMinute = readingCharsPerMinute,
                                onOpenDocument = onOpenDocument,
                            )
                        }
                    }
                }

                HomeTab.BOOKS -> {
                    InstantPageFlipContainer(
                        currentPage = activePage,
                        totalPages = booksTotalPages,
                        onPageChange = onBooksPageChange,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (activeBooks.isEmpty()) {
                            if (isSyncing || displayedSyncProgress.active) {
                                HomeSyncEmptyState(
                                    progress = displayedSyncProgress,
                                    fallbackMessage = "Syncing Readwise books…",
                                )
                            } else {
                                HomeEmptyState(
                                    message = when {
                                        !syncError.isNullOrBlank() -> "Sync failed: $syncError\nPull down to retry."
                                        else -> "No active EPUB books.\nPull down to refresh."
                                    },
                                )
                            }
                        } else {
                            val startIdx = activePage * ReaderViewModel.BOOKS_PER_PAGE
                            val pageItems = activeBooks.subList(
                                startIdx,
                                minOf(startIdx + ReaderViewModel.BOOKS_PER_PAGE, activeBooks.size),
                            )
                            BooksTwoByTwoGridPage(
                                books = pageItems,
                                activeDownloads = activeDownloads,
                                onOpenDocument = onOpenDocument,
                                peekCachedCover = peekCachedCover,
                                loadCoverBitmap = loadCoverBitmap,
                            )
                        }
                    }
                }
            }

            if (showRefreshingToast) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp)
                        .clip(EInkButtonShape)
                        .background(colors.ink, EInkButtonShape)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "Refreshing…",
                        style = EInkTypography.caption.copy(
                            color = colors.background,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }

        EInkDivider(thickness = 2.dp)
        HomeBottomTabBar(
            selectedTab = selectedTab,
            onSelectTab = onSelectTab,
        )
    }
}

@Composable
private fun HomeSyncProgressBanner(progress: SyncProgress) {
    val colors = EInkTheme.colors
    val label = progress.message.ifBlank { "Syncing with Readwise…" }
    val countText = formatSyncCountLabel(progress)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.background)
            .padding(horizontal = 12.dp, vertical = 6.dp),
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
                        color = colors.ink,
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
                    color = colors.ink,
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
    val fillFraction = fraction?.coerceIn(0f, 1f) ?: 0.22f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(barHeight)
            .border(width = 1.5.dp, color = colors.ink),
    ) {
        if (fillFraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fillFraction)
                    .background(colors.ink),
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
                color = colors.ink,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

internal data class ArticleRowLayoutSpec(
    val slotHeightDp: Float,
    val titleMaxLines: Int,
    val verticalPaddingDp: Float,
    val rowGapDp: Float,
)

internal fun computeArticleRowLayout(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    rowsPerPage: Int = ReaderViewModel.ARTICLES_PER_PAGE,
): ArticleRowLayoutSpec {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val dividerTotalDp = (safeRows - 1).toFloat()
    val slotHeightDp = ((availableHeightDp - dividerTotalDp) / safeRows.toFloat()).coerceAtLeast(0f)
    // 2 lines of EInkTypography.rowTitle (2 * 20sp = 40sp) + 1 line of caption (17sp) = 57sp
    val twoLineTextDp = 57f * safeScale
    return when {
        slotHeightDp >= twoLineTextDp + 15f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 6f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineTextDp + 10f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 4f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTextDp + 6f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= twoLineTextDp + 3f -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 2,
            verticalPaddingDp = 1f,
            rowGapDp = 1f,
        )
        else -> ArticleRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            titleMaxLines = 1,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
    }
}

internal data class FeedRowLayoutSpec(
    val slotHeightDp: Float,
    val snippetMaxLines: Int,
    val verticalPaddingDp: Float,
    val rowGapDp: Float,
)

internal fun computeFeedRowLayout(
    availableHeightDp: Float,
    fontScale: Float = 1f,
    rowsPerPage: Int = ReaderViewModel.FEED_ITEMS_PER_PAGE,
): FeedRowLayoutSpec {
    val safeRows = rowsPerPage.coerceAtLeast(1)
    val safeScale = fontScale.coerceAtLeast(0.85f)
    val dividerTotalDp = (safeRows - 1).toFloat()
    val slotHeightDp = ((availableHeightDp - dividerTotalDp) / safeRows.toFloat()).coerceAtLeast(0f)
    // 1 line title (20sp) + 1 line meta (17sp) + 2 lines snippet (34sp) = 71sp
    val twoLineSnippetTextDp = 71f * safeScale
    // 1 line title (20sp) + 1 line meta (17sp) + 1 line snippet (17sp) = 54sp
    val oneLineSnippetTextDp = 54f * safeScale
    return when {
        slotHeightDp >= twoLineSnippetTextDp + 18f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            snippetMaxLines = 2,
            verticalPaddingDp = 6f,
            rowGapDp = 3f,
        )
        slotHeightDp >= twoLineSnippetTextDp + 8f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            snippetMaxLines = 2,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        slotHeightDp >= oneLineSnippetTextDp + 8f -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            snippetMaxLines = 1,
            verticalPaddingDp = 2f,
            rowGapDp = 2f,
        )
        else -> FeedRowLayoutSpec(
            slotHeightDp = slotHeightDp,
            snippetMaxLines = 1,
            verticalPaddingDp = 1f,
            rowGapDp = 1f,
        )
    }
}

@Composable
private fun FeedFixedFourRowPage(
    items: List<ReaderDocumentEntity>,
    sessionSeenIds: Set<String>,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val rowLayout = computeFeedRowLayout(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
        )
        val snippetMaxLines = rowLayout.snippetMaxLines
        val verticalPadding = rowLayout.verticalPaddingDp.dp
        val rowGap = rowLayout.rowGapDp.dp

        Column(modifier = Modifier.fillMaxSize()) {
            for (slot in 0 until ReaderViewModel.FEED_ITEMS_PER_PAGE) {
                if (slot > 0) {
                    EInkDivider(thickness = 1.dp)
                }
                val doc = items.getOrNull(slot)
                if (doc != null) {
                    FeedArticleRow(
                        doc = doc,
                        isSeenDisplay = doc.isSeen || doc.id in sessionSeenIds,
                        isDownloading = doc.id in activeDownloads,
                        readingCharsPerMinute = readingCharsPerMinute,
                        snippetMaxLines = snippetMaxLines,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        onOpenDocument = { onOpenDocument(doc) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                } else {
                    Spacer(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun FeedArticleRow(
    doc: ReaderDocumentEntity,
    isSeenDisplay: Boolean,
    isDownloading: Boolean,
    readingCharsPerMinute: Float,
    snippetMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .eInkClickable(onClick = onOpenDocument)
            .padding(horizontal = 12.dp, vertical = verticalPadding),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
        ) {
            BasicText(
                text = doc.title.ifBlank { "Untitled Article" },
                style = EInkTypography.rowTitle.copy(
                    color = colors.ink,
                    fontWeight = if (isSeenDisplay) FontWeight.Normal else FontWeight.Bold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (isSeenDisplay) {
                    EyeGlyph(
                        color = colors.ink,
                        modifier = Modifier.size(13.dp),
                    )
                }
                BasicText(
                    text = EInkFormatters.formatFeedMeta(doc, isDownloading, readingCharsPerMinute),
                    style = EInkTypography.caption.copy(
                        color = colors.ink,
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
                        color = colors.ink,
                        fontWeight = FontWeight.Normal,
                    ),
                    maxLines = snippetMaxLines.coerceIn(1, 2),
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ArticlesFixedSixRowPage(
    items: List<ReaderDocumentEntity>,
    activeDownloads: Set<String>,
    readingCharsPerMinute: Float,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val rowLayout = computeArticleRowLayout(
            availableHeightDp = maxHeight.value,
            fontScale = density.fontScale,
        )
        val titleMaxLines = rowLayout.titleMaxLines
        val verticalPadding = rowLayout.verticalPaddingDp.dp
        val rowGap = rowLayout.rowGapDp.dp

        Column(modifier = Modifier.fillMaxSize()) {
            for (slot in 0 until ReaderViewModel.ARTICLES_PER_PAGE) {
                if (slot > 0) {
                    EInkDivider(thickness = 1.dp)
                }
                val doc = items.getOrNull(slot)
                if (doc != null) {
                    ArticleUniformRow(
                        doc = doc,
                        isDownloading = doc.id in activeDownloads,
                        readingCharsPerMinute = readingCharsPerMinute,
                        titleMaxLines = titleMaxLines,
                        verticalPadding = verticalPadding,
                        rowGap = rowGap,
                        onOpenDocument = { onOpenDocument(doc) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                } else {
                    Spacer(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun ArticleUniformRow(
    doc: ReaderDocumentEntity,
    isDownloading: Boolean,
    readingCharsPerMinute: Float,
    titleMaxLines: Int,
    verticalPadding: Dp,
    rowGap: Dp,
    onOpenDocument: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .eInkClickable(onClick = onOpenDocument)
            .padding(horizontal = 12.dp, vertical = verticalPadding),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(rowGap, Alignment.CenterVertically),
        ) {
            BasicText(
                text = doc.title.ifBlank { "Untitled Article" },
                style = EInkTypography.rowTitle.copy(color = colors.ink),
                maxLines = titleMaxLines.coerceIn(1, 2),
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = EInkFormatters.formatArticleMeta(doc, isDownloading, readingCharsPerMinute),
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BooksTwoByTwoGridPage(
    books: List<ReaderDocumentEntity>,
    activeDownloads: Set<String>,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (rowIdx in 0 until 2) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (colIdx in 0 until 2) {
                    val book = books.getOrNull(rowIdx * 2 + colIdx)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        if (book != null) {
                            key(book.id) {
                                BookGridCell(
                                    book = book,
                                    isDownloading = book.id in activeDownloads,
                                    onClick = { onOpenDocument(book) },
                                    peekCachedCover = peekCachedCover,
                                    loadCoverBitmap = loadCoverBitmap,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookGridCell(
    book: ReaderDocumentEntity,
    isDownloading: Boolean,
    onClick: () -> Unit,
    peekCachedCover: (String) -> Bitmap?,
    loadCoverBitmap: suspend (ReaderDocumentEntity) -> Bitmap?,
) {
    val colors = EInkTheme.colors
    val coverBitmap by produceState<Bitmap?>(
        initialValue = peekCachedCover(book.id),
        key1 = book.id,
        key2 = book.localCoverPath,
        key3 = book.coverUrl,
    ) {
        value = peekCachedCover(book.id) ?: loadCoverBitmap(book)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .eInkClickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .aspectRatio(2f / 3f, matchHeightConstraintsFirst = true)
                    .border(width = 1.5.dp, color = colors.ink)
                    // Never invert covers in Night Mode; keep paper-white backing behind monochrome art
                    .background(if (coverBitmap != null) DayEInkColors.background else colors.background),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = coverBitmap
                if (bmp != null) {
                    val imageBmp = remember(bmp) { bmp.asImageBitmap() }
                    Image(
                        bitmap = imageBmp,
                        contentDescription = book.title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    BookCoverFallback(
                        title = book.title,
                        author = book.author,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        BasicText(
            text = book.title.ifBlank { "Untitled Book" },
            style = EInkTypography.caption.copy(
                color = colors.ink,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(2.dp))

        val progress = book.readingProgress.coerceIn(0f, 1f)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .border(width = 1.dp, color = colors.ink)
                    .background(colors.background),
            ) {
                if (progress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progress)
                            .background(colors.ink),
                    )
                }
            }
            if (!book.isDownloaded && !isDownloading && progress <= 0f) {
                CloudDownloadGlyph(
                    color = colors.ink,
                    modifier = Modifier.size(11.dp),
                )
            }
            BasicText(
                text = EInkFormatters.formatBookStatusLabel(book, isDownloading),
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun HomeBottomTabBar(
    selectedTab: HomeTab,
    onSelectTab: (HomeTab) -> Unit,
) {
    val colors = EInkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
            .background(colors.background),
    ) {
        val tabs = listOf(
            HomeTab.FEED to "Feed",
            HomeTab.LATER to "Later",
            HomeTab.BOOKS to "Books",
        )
        tabs.forEachIndexed { index, (tab, label) ->
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .width(1.5.dp)
                        .fillMaxHeight()
                        .background(colors.ink),
                )
            }
            val isSelected = selectedTab == tab
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (isSelected) colors.ink else colors.background)
                    .semantics { selected = isSelected }
                    .eInkClickable(role = Role.Tab) { onSelectTab(tab) },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    style = EInkTypography.button.copy(
                        color = if (isSelected) colors.background else colors.ink,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}
