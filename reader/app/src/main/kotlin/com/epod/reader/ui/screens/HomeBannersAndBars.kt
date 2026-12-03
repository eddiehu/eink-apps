package com.epod.reader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.BackArrowGlyph
import com.epod.eink.ui.components.ChevronGlyph
import com.epod.eink.ui.components.EInkActivePicker
import com.epod.eink.ui.components.EInkButton
import com.epod.eink.ui.components.EInkButtonShape
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkIconButton
import com.epod.eink.ui.components.EInkPickerItem
import com.epod.eink.ui.components.EInkPickerState
import com.epod.eink.ui.components.EInkSegmentedToggle
import com.epod.eink.ui.components.EInkSelectButton
import com.epod.eink.ui.components.EInkTopBar
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.components.SettingsGearGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.components.eInkCombinedClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.BookShelfFilter
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.ui.ArticleFilter
import com.epod.reader.ui.FeedFilter
import com.epod.reader.ui.HomeScrollPosition
import com.epod.reader.ui.HomeSlice
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.OpenBookGlyph
import com.epod.reader.ui.components.SortArrowsGlyph
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun HomeTopHeaderBar(
    isTabConfigured: Boolean,
    activeTabSlot: TabSlot,
    selectedTab: HomeTab,
    feedFilter: FeedFilter,
    articleFilter: ArticleFilter,
    feedUnseenArticles: List<ReaderDocumentEntity>,
    feedSeenArticles: List<ReaderDocumentEntity>,
    sessionSeenIds: Set<String>,
    isInsideSeriesStack: Boolean,
    openedSeriesBooks: List<ReaderDocumentEntity>,
    bookShelfFilter: BookShelfFilter,
    bookShelfCounts: Map<BookShelfFilter, Int>,
    showBooksSortSheet: Boolean,
    nonEInkMode: Boolean,
    activePage: Int,
    activeTotalPages: Int,
    useEqualToggleWeights: Boolean,
    topBarHorizPadDp: Dp,
    pickerState: EInkPickerState,
    onSelectFeedFilter: (FeedFilter) -> Unit,
    onSelectArticleFilter: (ArticleFilter) -> Unit,
    onCloseSeriesStack: () -> Unit,
    onSelectBookShelfFilter: (BookShelfFilter) -> Unit,
    onSetBooksSortSheetVisible: (Boolean) -> Unit,
    onResetPageToZero: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    EInkTopBar(
        horizontalPadding = topBarHorizPadDp,
        leftContent = {
            if (!isTabConfigured) {
                BasicText(
                    text = activeTabSlot.label,
                    style = EInkTypography.headerTitle.copy(color = colors.ink),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                when (selectedTab) {
                    HomeTab.FEED -> {
                        HomeTopSegmentedToggle(
                            options = listOf("Unseen", "Seen"),
                            selectedIndex = if (feedFilter == FeedFilter.UNSEEN) 0 else 1,
                            useEqualWeights = useEqualToggleWeights,
                            onSelect = { idx ->
                                onSelectFeedFilter(
                                    if (idx == 0) FeedFilter.UNSEEN else FeedFilter.SEEN,
                                )
                            },
                        )
                    }

                    HomeTab.LATER -> {
                        HomeTopSegmentedToggle(
                            options = listOf("Later", "Archive"),
                            selectedIndex = if (articleFilter == ArticleFilter.LATER) 0 else 1,
                            useEqualWeights = useEqualToggleWeights,
                            onSelect = { idx ->
                                onSelectArticleFilter(
                                    if (idx == 0) ArticleFilter.LATER else ArticleFilter.ARCHIVE,
                                )
                            },
                        )
                    }

                    HomeTab.BOOKS -> {
                        if (isInsideSeriesStack) {
                            val seriesTitle = openedSeriesBooks
                                .firstOrNull { it.seriesName.isNotBlank() }
                                ?.seriesName
                                ?.trim()
                                .orEmpty()
                                .ifBlank { "Series" }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                EInkIconButton(
                                    contentDescription = "Back to Books",
                                    onClick = onCloseSeriesStack,
                                    buttonSize = 32.dp,
                                    modifier = Modifier.size(32.dp),
                                ) { fgColor ->
                                    BackArrowGlyph(
                                        color = fgColor,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                BasicText(
                                    text = "$seriesTitle (${openedSeriesBooks.size})",
                                    style = EInkTypography.headerTitle.copy(
                                        color = colors.ink,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            val shelfPickerId = "books_shelf_filter"
                            val shelfCount = bookShelfCounts[bookShelfFilter] ?: 0
                            val shelfPickerItemStyle = EInkTypography.button.copy(
                                fontFeatureSettings = "tnum",
                            )
                            EInkSelectButton(
                                selectedLabel = "${bookShelfFilter.label} ($shelfCount)",
                                isOpen = pickerState.activePicker?.id == shelfPickerId,
                                minHeight = 32.dp,
                                textStyle = EInkTypography.caption.copy(
                                    fontWeight = FontWeight.Bold,
                                    fontFeatureSettings = "tnum",
                                ),
                                pickerId = shelfPickerId,
                                contentDescription = "Shelf: ${bookShelfFilter.label} ($shelfCount)",
                                onClick = {
                                    val shelves = BookShelfFilter.entries
                                    pickerState.toggle(
                                        EInkActivePicker(
                                            id = shelfPickerId,
                                            title = "Books Shelf",
                                            items = shelves.map { shelf ->
                                                val count = bookShelfCounts[shelf] ?: 0
                                                EInkPickerItem(
                                                    key = shelf.name,
                                                    label = "${shelf.label} ($count)",
                                                    textStyleOverride = shelfPickerItemStyle,
                                                    trailingSampleText = "",
                                                )
                                            },
                                            selectedIndex = shelves.indexOf(bookShelfFilter).coerceAtLeast(0),
                                            columns = 1,
                                            pageSize = shelves.size,
                                            onSelectIndex = { idx ->
                                                shelves.getOrNull(idx)?.let(onSelectBookShelfFilter)
                                            },
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
            }
        },
        rightContent = {
            if (isTabConfigured) {
                if (selectedTab == HomeTab.BOOKS && !isInsideSeriesStack) {
                    EInkIconButton(
                        contentDescription = "Sort and view options",
                        onClick = { onSetBooksSortSheetVisible(!showBooksSortSheet) },
                        filled = showBooksSortSheet,
                        buttonSize = 32.dp,
                        modifier = Modifier.size(32.dp),
                    ) { fgColor ->
                        SortArrowsGlyph(
                            color = fgColor,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                if (!nonEInkMode && activeTotalPages > 1) {
                    EInkButton(
                        text = "${activePage + 1} / $activeTotalPages",
                        onClick = onResetPageToZero,
                        modifier = Modifier.weight(1f, fill = false),
                        minHeight = 32.dp,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        contentDescription = "Page ${activePage + 1} of $activeTotalPages, tap to jump to page 1",
                        textStyle = EInkTypography.caption.copy(
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                } else if (nonEInkMode && selectedTab == HomeTab.FEED) {
                    val (counterLabel, counterDescription) = EInkFormatters.formatFeedItemCounter(
                        feedFilter = feedFilter,
                        feedUnseenArticles = feedUnseenArticles,
                        feedSeenArticles = feedSeenArticles,
                        sessionSeenIds = sessionSeenIds,
                    )
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = 32.dp)
                            .background(colors.background, EInkButtonShape)
                            .border(style.controlBorderWidth, colors.border, EInkButtonShape)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .semantics(mergeDescendants = true) {
                                contentDescription = counterDescription
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = counterLabel,
                            style = EInkTypography.caption.copy(
                                color = colors.inkSecondary,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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
}

@Composable
internal fun rememberPersistedHomeListState(
    slice: HomeSlice,
    itemCount: Int,
    resetKey: Int,
    getScrollPosition: (HomeSlice) -> HomeScrollPosition,
    getScrollGeneration: (HomeSlice) -> Int,
    onSaveScrollPosition: (HomeSlice, Int, Int, Int) -> Unit,
): LazyListState {
    val scrollGeneration = remember(slice, resetKey) { getScrollGeneration(slice) }
    val initialScroll = remember(slice, resetKey) {
        getScrollPosition(slice).clampForItemCount(itemCount)
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialScroll.firstVisibleItemIndex,
        initialFirstVisibleItemScrollOffset = initialScroll.firstVisibleItemScrollOffset,
    )
    PersistHomeScrollEffect(
        stateKey = listState,
        slice = slice,
        scrollGeneration = scrollGeneration,
        isScrollInProgress = { listState.isScrollInProgress },
        firstVisibleItemIndex = { listState.firstVisibleItemIndex },
        firstVisibleItemScrollOffset = { listState.firstVisibleItemScrollOffset },
        onSaveScrollPosition = onSaveScrollPosition,
    )
    return listState
}

@Composable
internal fun rememberPersistedHomeGridState(
    slice: HomeSlice,
    itemCount: Int,
    resetKey: Int = 0,
    getScrollPosition: (HomeSlice) -> HomeScrollPosition,
    getScrollGeneration: (HomeSlice) -> Int,
    onSaveScrollPosition: (HomeSlice, Int, Int, Int) -> Unit,
): LazyGridState {
    val scrollGeneration = remember(slice, resetKey) { getScrollGeneration(slice) }
    val initialScroll = remember(slice, resetKey) {
        getScrollPosition(slice).clampForItemCount(itemCount)
    }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = initialScroll.firstVisibleItemIndex,
        initialFirstVisibleItemScrollOffset = initialScroll.firstVisibleItemScrollOffset,
    )
    PersistHomeScrollEffect(
        stateKey = gridState,
        slice = slice,
        scrollGeneration = scrollGeneration,
        isScrollInProgress = { gridState.isScrollInProgress },
        firstVisibleItemIndex = { gridState.firstVisibleItemIndex },
        firstVisibleItemScrollOffset = { gridState.firstVisibleItemScrollOffset },
        onSaveScrollPosition = onSaveScrollPosition,
    )
    return gridState
}

@Composable
private fun PersistHomeScrollEffect(
    stateKey: Any,
    slice: HomeSlice,
    scrollGeneration: Int,
    isScrollInProgress: () -> Boolean,
    firstVisibleItemIndex: () -> Int,
    firstVisibleItemScrollOffset: () -> Int,
    onSaveScrollPosition: (HomeSlice, Int, Int, Int) -> Unit,
) {
    val latestOnSaveScrollPosition by rememberUpdatedState(onSaveScrollPosition)
    LaunchedEffect(stateKey, slice, scrollGeneration) {
        snapshotFlow { isScrollInProgress() }
            .distinctUntilChanged()
            .collect { inProgress ->
                if (!inProgress) {
                    latestOnSaveScrollPosition(
                        slice,
                        firstVisibleItemIndex(),
                        firstVisibleItemScrollOffset(),
                        scrollGeneration,
                    )
                }
            }
    }
    DisposableEffect(stateKey, slice, scrollGeneration) {
        onDispose {
            latestOnSaveScrollPosition(
                slice,
                firstVisibleItemIndex(),
                firstVisibleItemScrollOffset(),
                scrollGeneration,
            )
        }
    }
}

@Composable
internal fun HomeTopSegmentedToggle(
    options: List<String>,
    selectedIndex: Int,
    useEqualWeights: Boolean,
    onSelect: (Int) -> Unit,
) {
    EInkSegmentedToggle(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        minHeight = 32.dp,
        horizontalPadding = if (useEqualWeights) 6.dp else 12.dp,
        useEqualWeights = useEqualWeights,
        maxLines = 1,
        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
    )
}

@Composable
internal fun HomeBottomTabBar(
    selectedTab: HomeTab,
    onSelectTab: (HomeTab) -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val innerRuleWidth = style.subtleBorderWidth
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
                        .width(innerRuleWidth)
                        .fillMaxHeight()
                        .background(colors.divider),
                )
            }
            val isSelected = selectedTab == tab
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(if (isSelected) colors.accent else colors.background)
                    .semantics { selected = isSelected }
                    .eInkClickable(role = Role.Tab) { onSelectTab(tab) },
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    text = label,
                    style = EInkTypography.button.copy(
                        color = if (isSelected) colors.onAccent else colors.inkSecondary,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun HomeContinueReadingBar(
    doc: ReaderDocumentEntity,
    isDownloading: Boolean,
    horizontalPadding: Dp = 12.dp,
    onOpenDocument: () -> Unit,
    onOpenDetails: (() -> Unit)? = null,
) {
    val colors = EInkTheme.colors
    val contentDescription = EInkFormatters.formatContinueReadingContentDescription(doc, isDownloading)
    val clickModifier = if (onOpenDetails != null) {
        Modifier.eInkCombinedClickable(
            contentDescription = contentDescription,
            onLongClick = onOpenDetails,
            onClick = onOpenDocument,
        )
    } else {
        Modifier.eInkClickable(
            contentDescription = contentDescription,
            onClick = onOpenDocument,
        )
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 42.dp)
            .background(colors.surface)
            .then(clickModifier)
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .defaultMinSize(minHeight = 30.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OpenBookGlyph(
                color = colors.ink,
                modifier = Modifier.size(16.dp),
            )
            BasicText(
                text = EInkFormatters.formatContinueReadingTitle(doc),
                style = EInkTypography.button.copy(color = colors.ink),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            BasicText(
                text = EInkFormatters.formatContinueReadingStatusLabel(doc, isDownloading),
                style = EInkTypography.caption.copy(
                    color = colors.inkSecondary,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
            ChevronGlyph(
                color = colors.inkSecondary,
                directionLeft = false,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
internal fun HomeTabErrorBanner(
    message: String,
    needsReauth: Boolean,
    horizontalPadding: Dp,
    onReauth: (() -> Unit)?,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .background(colors.surface, EInkButtonShape)
                .border(width = style.controlBorderWidth, color = colors.danger, shape = EInkButtonShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicText(
                text = message,
                style = EInkTypography.caption.copy(color = colors.danger),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (needsReauth && onReauth != null) {
                EInkButton(
                    text = "Re-sign in",
                    onClick = onReauth,
                    filled = true,
                    minHeight = 32.dp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
                )
            }
        }
    }
}

@Composable
internal fun UnconfiguredTabOnboarding(
    tab: TabSlot,
    descriptors: List<BackendDescriptor>,
    accounts: List<AccountRecord>,
    horizontalPadding: Dp,
    onUseAccountForTab: (TabSlot, AccountId) -> Unit,
    onConnectProvider: (ProviderType, TabSlot) -> Unit,
    onReauthAccount: (ProviderType, TabSlot, AccountId) -> Unit,
) {
    val colors = EInkTheme.colors
    val options = remember(tab, descriptors, accounts) {
        buildTabConnectOptions(
            tab = tab,
            descriptorsForTab = descriptors,
            accounts = accounts,
            includeLoginAnother = false,
        )
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalPadding, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BasicText(
                text = "Connect a ${tab.label} Source",
                style = EInkTypography.headerTitle.copy(
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                ),
            )
            BasicText(
                text = "Choose a service for your ${tab.label} tab.",
                style = EInkTypography.body.copy(
                    color = colors.inkSecondary,
                    textAlign = TextAlign.Center,
                ),
            )
            Spacer(modifier = Modifier.height(4.dp))
            for (option in options) {
                when (option) {
                    is TabConnectOption.UseAccount -> {
                        EInkButton(
                            text = option.label,
                            onClick = { onUseAccountForTab(tab, option.account.id) },
                            filled = option.isPrimary,
                            minHeight = 44.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is TabConnectOption.ReauthAccount -> {
                        EInkButton(
                            text = option.label,
                            onClick = { onReauthAccount(option.account.provider, tab, option.account.id) },
                            filled = true,
                            minHeight = 44.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is TabConnectOption.LoginNew -> {
                        EInkButton(
                            text = option.label,
                            onClick = { onConnectProvider(option.provider, tab) },
                            filled = false,
                            minHeight = 44.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun BooksContinueReadingHomeKompaktPreview() {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    val expanseBook = ReaderDocumentEntity(
        id = "b1",
        tabSlot = TabSlot.BOOKS.name,
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "currently_reading",
        title = "Caliban's War",
        author = "James S. A. Corey",
        seriesName = "The Expanse",
        seriesIndex = 2f,
        readingProgress = 0.42f,
        isDownloaded = true,
    )
    val stack = BookLibraryItem.SeriesStack(
        seriesKey = "the expanse",
        seriesName = "The Expanse",
        books = listOf(expanseBook),
        representativeBook = expanseBook,
        totalCount = 9,
        doneCount = 1,
        readingCount = 1,
        hasReadingBook = true,
        activityTimestampMs = 100L,
        addedAtMs = 100L,
    )
    val singleBook = ReaderDocumentEntity(
        id = "b2",
        tabSlot = TabSlot.BOOKS.name,
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "want_to_read",
        title = "The Name of the Wind",
        author = "Patrick Rothfuss",
        seriesName = "Kingkiller",
        seriesIndex = 1f,
        readingProgress = 0f,
        isDownloaded = true,
    )
    val single = BookLibraryItem.SingleBook(
        book = singleBook,
        seriesKey = "kingkiller",
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        HomeScreen(
            selectedTab = HomeTab.BOOKS,
            articleFilter = ArticleFilter.LATER,
            laterArticles = emptyList(),
            archiveArticles = emptyList(),
            books = listOf(expanseBook, singleBook),
            organizedBooks = listOf(stack, single),
            continueReadingBook = expanseBook,
            bookShelfCounts = mapOf(
                BookShelfFilter.ALL to 2,
                BookShelfFilter.ACTIVE to 2,
                BookShelfFilter.DONE to 0,
            ),
            laterPage = 0,
            archivePage = 0,
            booksPage = 0,
            activeDownloads = emptySet(),
            accountSnapshot = AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(rwAcc),
                tabBindings = mapOf(TabSlot.BOOKS to rwAcc.id),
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
        )
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun LaterContinueReadingHomeKompaktPreview() {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    // Fixed historical baseline (Nov 2023) so HomeScreen's relativeTimeNowMs always formats deterministic "MMM d 'yy" labels
    val previewNowMs = 1_700_000_000_000L
    val articles = listOf(
        ReaderDocumentEntity(
            id = "l1",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Designing Crisp E-Ink Interfaces for Pocket Readers",
            sourceName = "Stratechery",
            summary = "How fixed-slot paging and two-token palettes keep Carta 1300 screens fast.",
            readingMinutes = 8,
            readingProgress = 0.42f,
            addedAtMs = previewNowMs - 2 * 3_600_000L,
            lastReadAtMs = previewNowMs - 1_800_000L,
            isDownloaded = true,
        ),
        ReaderDocumentEntity(
            id = "l2",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "A Field Guide to StaticLayout Pagination",
            sourceName = "Pragmatic Engineer",
            summary = "Measuring line heights off the main thread without layout jitter.",
            readingMinutes = 12,
            readingProgress = 0f,
            addedAtMs = previewNowMs - 6 * 3_600_000L,
            isDownloaded = true,
        ),
        ReaderDocumentEntity(
            id = "l3",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Why Reverse-Chronological Saved Order Matters",
            sourceName = "Ribbonfarm",
            summary = "Keeping newly saved essays pinned at the top while resuming mid-read drafts.",
            readingMinutes = 5,
            readingProgress = 0.15f,
            addedAtMs = previewNowMs - 24 * 3_600_000L,
            isDownloaded = true,
        ),
        ReaderDocumentEntity(
            id = "l4",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Notes on Calibre Series Metadata",
            sourceName = "EPUB Journal",
            summary = "Sniffing OPF package attributes over bounded HTTP Range requests.",
            readingMinutes = 4,
            readingProgress = 0f,
            addedAtMs = previewNowMs - 48 * 3_600_000L,
            isDownloaded = false,
        ),
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        HomeScreen(
            selectedTab = HomeTab.LATER,
            articleFilter = ArticleFilter.LATER,
            laterArticles = articles,
            archiveArticles = emptyList(),
            books = emptyList(),
            continueReadingLaterArticle = articles[0],
            laterPage = 0,
            archivePage = 0,
            booksPage = 0,
            activeDownloads = emptySet(),
            accountSnapshot = AccountStoreSnapshot(
                legacyMigrationDone = true,
                accounts = listOf(rwAcc),
                tabBindings = mapOf(TabSlot.LATER to rwAcc.id),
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
        )
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun UnconfiguredFeedHomeKompaktPreview() {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_1"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.OFF,
            onExitPreview = {},
        ) {
            HomeScreen(
                selectedTab = HomeTab.FEED,
                articleFilter = ArticleFilter.LATER,
                laterArticles = emptyList(),
                archiveArticles = emptyList(),
                books = emptyList(),
                laterPage = 0,
                archivePage = 0,
                booksPage = 0,
                activeDownloads = emptySet(),
                accountSnapshot = AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(rwAcc),
                    tabBindings = mapOf(TabSlot.LATER to rwAcc.id),
                ),
                allDescriptors = listOf(
                    BackendDescriptor(
                        provider = ProviderType.READWISE,
                        displayName = "Readwise",
                        supportedTabs = ProviderType.READWISE.supportedTabs,
                        authSpec = AuthSpec.TokenAuth(
                            helperText = "readwise.io/access_token",
                        ),
                        capabilitiesByTab = emptyMap(),
                    ),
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
            )
        }
    }
}
