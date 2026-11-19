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
import com.epod.reader.ui.ArticleFilter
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
import com.epod.reader.ui.components.InstantPageFlipContainer
import com.epod.reader.ui.components.SettingsGearGlyph
import com.epod.reader.ui.components.eInkClickable
import com.epod.reader.ui.components.eInkVerticalSwipe
import com.epod.reader.ui.theme.DayEInkColors
import com.epod.reader.ui.theme.EInkTheme
import com.epod.reader.ui.theme.EInkTypography
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    selectedTab: HomeTab,
    articleFilter: ArticleFilter,
    laterArticles: List<ReaderDocumentEntity>,
    archiveArticles: List<ReaderDocumentEntity>,
    activeBooks: List<ReaderDocumentEntity>,
    laterPage: Int,
    archivePage: Int,
    booksPage: Int,
    activeDownloads: Set<String>,
    isSyncing: Boolean,
    syncError: String?,
    onSelectTab: (HomeTab) -> Unit,
    onSelectArticleFilter: (ArticleFilter) -> Unit,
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

    LaunchedEffect(refreshToastTrigger) {
        if (refreshToastTrigger == 0) return@LaunchedEffect
        showRefreshingToast = true
        delay(1_400L)
        showRefreshingToast = false
    }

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
        HomeTab.ARTICLES -> currentArticlePage.coerceIn(0, articlesTotalPages - 1) to articlesTotalPages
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
                    HomeTab.ARTICLES -> {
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
                HomeTab.ARTICLES -> {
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
                            HomeEmptyState(
                                message = when {
                                    isSyncing -> "Syncing Readwise articles…"
                                    !syncError.isNullOrBlank() -> "Sync failed: $syncError\nPull down to retry."
                                    articleFilter == ArticleFilter.LATER -> "No articles in Later.\nPull down to refresh."
                                    else -> "Archive is empty.\nPull down to refresh."
                                },
                            )
                        } else {
                            val startIdx = activePage * ReaderViewModel.ARTICLES_PER_PAGE
                            val pageItems = activeArticles.subList(
                                startIdx,
                                minOf(startIdx + ReaderViewModel.ARTICLES_PER_PAGE, activeArticles.size),
                            )
                            ArticlesFixedSixRowPage(
                                items = pageItems,
                                activeDownloads = activeDownloads,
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
                            HomeEmptyState(
                                message = when {
                                    isSyncing -> "Syncing Readwise books…"
                                    !syncError.isNullOrBlank() -> "Sync failed: $syncError\nPull down to retry."
                                    else -> "No active EPUB books.\nPull down to refresh."
                                },
                            )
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

@Composable
private fun ArticlesFixedSixRowPage(
    items: List<ReaderDocumentEntity>,
    activeDownloads: Set<String>,
    onOpenDocument: (ReaderDocumentEntity) -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val slotHeight = (maxHeight - 5.dp) / ReaderViewModel.ARTICLES_PER_PAGE
        val twoLineRequiredHeight = with(density) { 57.sp.toDp() } + 11.dp
        val tightLayout = slotHeight < twoLineRequiredHeight
        val titleMaxLines = if (tightLayout) 1 else 2
        val verticalPadding = if (tightLayout) 4.dp else 6.dp
        val rowGap = if (tightLayout) 2.dp else 3.dp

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
            verticalArrangement = Arrangement.spacedBy(rowGap),
        ) {
            BasicText(
                text = EInkFormatters.formatArticleMeta(doc, isDownloading),
                style = EInkTypography.caption.copy(
                    color = colors.ink,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                text = doc.title.ifBlank { "Untitled Article" },
                style = EInkTypography.rowTitle.copy(color = colors.ink),
                maxLines = titleMaxLines,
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
            HomeTab.ARTICLES to "Articles",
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
