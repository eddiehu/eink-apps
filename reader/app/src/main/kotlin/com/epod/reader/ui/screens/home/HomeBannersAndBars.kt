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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.BackArrowGlyph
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
import com.epod.eink.ui.components.rememberResponsiveUiSpacing
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.home.HomeScrollPosition
import com.epod.reader.ui.home.HomeSlice
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.components.PlusGlyph
import com.epod.reader.ui.components.SortArrowsGlyph
import com.epod.reader.ui.components.UnreadDotGlyph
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
    isShowingFeedDirectory: Boolean = false,
    isInsidePushedFeedList: Boolean = false,
    activeFeedDestinationTitle: String = "All",
    feedHideReadFeeds: Boolean = false,
    showFeedSortSheet: Boolean = false,
    feedCapabilities: BackendCapabilities = BackendCapabilities(),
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
    onNavigateBackToFeedDirectory: () -> Unit = {},
    onToggleFeedHideReadFeeds: () -> Unit = {},
    onOpenAddFeedOrFolder: () -> Unit = {},
    onSetFeedSortSheetVisible: (Boolean) -> Unit = {},
    onSelectArticleFilter: (ArticleFilter) -> Unit,
    onCloseSeriesStack: () -> Unit,
    onSelectBookShelfFilter: (BookShelfFilter) -> Unit,
    onSetBooksSortSheetVisible: (Boolean) -> Unit,
    onResetPageToZero: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = EInkTheme.colors
    val style = EInkTheme.style
    val uiSpacing = rememberResponsiveUiSpacing()
    val headerButtonSize = if (uiSpacing.isExpanded) 36.dp else 32.dp
    val headerItemGap = uiSpacing.buttonSpacingDp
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
                        when {
                            isShowingFeedDirectory -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(headerItemGap),
                                ) {
                                    BasicText(
                                        text = "Feeds",
                                        style = EInkTypography.headerTitle.copy(color = colors.ink),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (!nonEInkMode && activeTotalPages > 1) {
                                        HomeTopBarPageCounterButton(
                                            activePage = activePage,
                                            activeTotalPages = activeTotalPages,
                                            onResetPageToZero = onResetPageToZero,
                                            minHeight = headerButtonSize,
                                        )
                                    }
                                }
                            }

                            isInsidePushedFeedList -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(headerItemGap),
                                ) {
                                    EInkIconButton(
                                        contentDescription = "Back to Feeds",
                                        onClick = onNavigateBackToFeedDirectory,
                                        buttonSize = headerButtonSize,
                                        modifier = Modifier.size(headerButtonSize),
                                    ) { fgColor ->
                                        BackArrowGlyph(
                                            color = fgColor,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                    BasicText(
                                        text = activeFeedDestinationTitle,
                                        style = EInkTypography.headerTitle.copy(color = colors.ink),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (!nonEInkMode && activeTotalPages > 1) {
                                        HomeTopBarPageCounterButton(
                                            activePage = activePage,
                                            activeTotalPages = activeTotalPages,
                                            onResetPageToZero = onResetPageToZero,
                                            minHeight = headerButtonSize,
                                        )
                                    }
                                }
                            }

                            else -> {
                                HomeTopSegmentedToggle(
                                    options = listOf("Unread", "Read"),
                                    selectedIndex = if (feedFilter == FeedFilter.UNSEEN) 0 else 1,
                                    useEqualWeights = useEqualToggleWeights,
                                    minHeight = headerButtonSize,
                                    onSelect = { idx ->
                                        onSelectFeedFilter(
                                            if (idx == 0) FeedFilter.UNSEEN else FeedFilter.SEEN,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    HomeTab.LATER -> {
                        HomeTopSegmentedToggle(
                            options = listOf("Saved", "Archive"),
                            selectedIndex = if (articleFilter == ArticleFilter.LATER) 0 else 1,
                            useEqualWeights = useEqualToggleWeights,
                            minHeight = headerButtonSize,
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
                                horizontalArrangement = Arrangement.spacedBy(headerItemGap),
                            ) {
                                EInkIconButton(
                                    contentDescription = "Back to Books",
                                    onClick = onCloseSeriesStack,
                                    buttonSize = headerButtonSize,
                                    modifier = Modifier.size(headerButtonSize),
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
                                minHeight = headerButtonSize,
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
                if (selectedTab == HomeTab.FEED) {
                    when {
                        isShowingFeedDirectory -> {
                            EInkIconButton(
                                contentDescription = if (feedHideReadFeeds) {
                                    "Showing unread feeds only, tap to show all feeds"
                                } else {
                                    "Hide read feeds"
                                },
                                onClick = onToggleFeedHideReadFeeds,
                                filled = feedHideReadFeeds,
                                buttonSize = headerButtonSize,
                                modifier = Modifier.size(headerButtonSize),
                            ) { fgColor ->
                                UnreadDotGlyph(
                                    filled = feedHideReadFeeds,
                                    color = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            if (feedCapabilities.supportsFeedManagement) {
                                EInkIconButton(
                                    contentDescription = "Add feed or folder",
                                    onClick = onOpenAddFeedOrFolder,
                                    buttonSize = headerButtonSize,
                                    modifier = Modifier.size(headerButtonSize),
                                ) { fgColor ->
                                    PlusGlyph(
                                        color = fgColor,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }

                        isInsidePushedFeedList -> {
                            val showingRead = feedFilter == FeedFilter.SEEN
                            EInkIconButton(
                                contentDescription = if (showingRead) {
                                    "Showing Read, tap for Unread"
                                } else {
                                    "Showing Unread, tap for Read"
                                },
                                onClick = {
                                    onSelectFeedFilter(
                                        if (showingRead) FeedFilter.UNSEEN else FeedFilter.SEEN,
                                    )
                                },
                                filled = false,
                                buttonSize = headerButtonSize,
                                modifier = Modifier.size(headerButtonSize),
                            ) { fgColor ->
                                UnreadDotGlyph(
                                    filled = !showingRead,
                                    showInnerDot = false,
                                    color = fgColor,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                            EInkIconButton(
                                contentDescription = "Feed sort and reading options",
                                onClick = { onSetFeedSortSheetVisible(!showFeedSortSheet) },
                                filled = showFeedSortSheet,
                                buttonSize = headerButtonSize,
                                modifier = Modifier.size(headerButtonSize),
                            ) { fgColor ->
                                SortArrowsGlyph(
                                    color = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }

                        else -> {
                            EInkIconButton(
                                contentDescription = "Feed sort and reading options",
                                onClick = { onSetFeedSortSheetVisible(!showFeedSortSheet) },
                                filled = showFeedSortSheet,
                                buttonSize = headerButtonSize,
                                modifier = Modifier.size(headerButtonSize),
                            ) { fgColor ->
                                SortArrowsGlyph(
                                    color = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
                if (selectedTab == HomeTab.BOOKS && !isInsideSeriesStack) {
                    EInkIconButton(
                        contentDescription = "Sort and view options",
                        onClick = { onSetBooksSortSheetVisible(!showBooksSortSheet) },
                        filled = showBooksSortSheet,
                        buttonSize = headerButtonSize,
                        modifier = Modifier.size(headerButtonSize),
                    ) { fgColor ->
                        SortArrowsGlyph(
                            color = fgColor,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                val showLeftFeedPageCounter =
                    selectedTab == HomeTab.FEED && (isShowingFeedDirectory || isInsidePushedFeedList)
                if (!nonEInkMode && activeTotalPages > 1 && !showLeftFeedPageCounter) {
                    HomeTopBarPageCounterButton(
                        activePage = activePage,
                        activeTotalPages = activeTotalPages,
                        onResetPageToZero = onResetPageToZero,
                        minHeight = headerButtonSize,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                } else if (nonEInkMode && selectedTab == HomeTab.FEED && !isShowingFeedDirectory) {
                    val (counterLabel, counterDescription) = EInkFormatters.formatFeedItemCounter(
                        feedFilter = feedFilter,
                        feedUnseenArticles = feedUnseenArticles,
                        feedSeenArticles = feedSeenArticles,
                        sessionSeenIds = sessionSeenIds,
                    )
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = headerButtonSize)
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
            if (!(isTabConfigured && isInsidePushedFeedList)) {
                EInkIconButton(
                    contentDescription = "Settings",
                    onClick = onOpenSettings,
                    buttonSize = headerButtonSize,
                    modifier = Modifier.size(headerButtonSize),
                ) { fgColor ->
                    SettingsGearGlyph(
                        color = fgColor,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        },
    )
}

@Composable
private fun HomeTopBarPageCounterButton(
    activePage: Int,
    activeTotalPages: Int,
    onResetPageToZero: () -> Unit,
    modifier: Modifier = Modifier,
    minHeight: Dp = 32.dp,
) {
    EInkButton(
        text = "${activePage + 1} / $activeTotalPages",
        onClick = onResetPageToZero,
        modifier = modifier,
        minHeight = minHeight,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        contentDescription = "Page ${activePage + 1} of $activeTotalPages, tap to jump to page 1",
        textStyle = EInkTypography.caption.copy(
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
        ),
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
    minHeight: Dp = 32.dp,
) {
    EInkSegmentedToggle(
        options = options,
        selectedIndex = selectedIndex,
        onSelect = onSelect,
        minHeight = minHeight,
        horizontalPadding = if (useEqualWeights) 6.dp else 12.dp,
        useEqualWeights = useEqualWeights,
        maxLines = 1,
        textStyle = EInkTypography.caption.copy(fontWeight = FontWeight.Bold),
    )
}

@Composable
internal fun ContinueReadingBadge(
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 5.dp,
    fontSize: TextUnit = 10.sp,
    lineHeight: TextUnit = 13.sp,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = modifier
            .background(colors.accent)
            .padding(horizontal = horizontalPadding, vertical = 1.dp),
    ) {
        BasicText(
            text = "CONTINUE",
            style = EInkTypography.caption.copy(
                color = colors.onAccent,
                fontWeight = FontWeight.Bold,
                fontSize = fontSize,
                lineHeight = lineHeight,
            ),
            maxLines = 1,
            softWrap = false,
        )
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
