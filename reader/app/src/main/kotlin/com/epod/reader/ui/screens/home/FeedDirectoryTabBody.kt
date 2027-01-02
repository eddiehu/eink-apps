package com.epod.reader.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.epod.eink.ui.components.CheckmarkGlyph
import com.epod.eink.ui.components.EInkButtonTone
import com.epod.eink.ui.components.EInkDivider
import com.epod.eink.ui.components.EInkInlineAction
import com.epod.eink.ui.components.EInkInlineActionRow
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.components.EInkScrollableList
import com.epod.eink.ui.components.EInkSwipeActionRow
import com.epod.eink.ui.components.EInkSwipeActionSpec
import com.epod.eink.ui.components.FeedGlyph
import com.epod.eink.ui.components.eInkClickable
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.EInkTypography
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.favicon.FaviconBitmap
import com.epod.reader.data.favicon.FaviconKeyResolver
import com.epod.reader.data.favicon.FaviconMonogram
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryRow
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.sync.SyncProgress
import com.epod.reader.ui.FeedMarkReadConfirmTarget
import com.epod.reader.ui.HomePaginationHelper
import com.epod.reader.ui.HomeTab
import com.epod.reader.ui.components.ChevronGlyph
import com.epod.reader.ui.components.EditPencilGlyph
import com.epod.reader.ui.components.FolderGlyph
import com.epod.reader.ui.components.HomeFaviconBadge

internal fun computeFeedDirectoryRowsPerPage(
    availableHeightDp: Float,
    fontScale: Float,
): Int {
    if (availableHeightDp <= 0f) return HomePaginationHelper.FEED_DIRECTORY_ROWS_PER_PAGE
    val safeScale = fontScale.coerceIn(0.85f, 1.6f)
    val minRowHeightDp = (46f * (0.65f + 0.35f * safeScale)).coerceAtLeast(46f)
    return (availableHeightDp / minRowHeightDp)
        .toInt()
        .coerceIn(HomePaginationHelper.MIN_FEED_DIRECTORY_ROWS_PER_PAGE, 24)
}

@Composable
internal fun HomeFeedDirectoryBody(
    rows: List<FeedDirectoryRow>,
    activePage: Int,
    rowsPerPage: Int,
    supportsFeedManagement: Boolean,
    providerId: String,
    tabNeedsReauth: Boolean,
    activeProviderLabel: String?,
    activeTabSlot: TabSlot,
    isTabSyncing: Boolean,
    displayedSyncProgress: SyncProgress,
    activeSyncingMessage: String,
    nonEInkMode: Boolean,
    activeListState: LazyListState?,
    scrollResetKey: Int,
    chromePadding: PaddingValues,
    isRefreshingIndicator: Boolean,
    visibleTopBarBottomPx: () -> Int,
    rowHorizPadDp: Dp,
    isScreenInteractive: Boolean,
    faviconCacheVersion: Int,
    inlineActionState: EInkInlineActionState,
    peekCachedSubscriptionFavicon: (FeedSubscriptionEntity) -> FaviconBitmap?,
    loadSubscriptionFaviconBitmap: suspend (FeedSubscriptionEntity) -> FaviconBitmap?,
    loadSubscriptionFaviconsForPage: suspend (List<FeedSubscriptionEntity>) -> Map<String, FaviconBitmap?>,
    onPageChange: (Int) -> Unit,
    onSyncNow: () -> Unit,
    onOpenDestination: (FeedDestination) -> Unit,
    onToggleFolderExpanded: (String) -> Unit,
    onRequestMarkScopeRead: (FeedMarkReadConfirmTarget) -> Unit,
    onEditFeed: (FeedSubscriptionEntity) -> Unit,
    onEditFolder: (FeedFolderEntity, Int) -> Unit,
) {
    val latestOnOpen by rememberUpdatedState(onOpenDestination)
    val latestOnToggleFolder by rememberUpdatedState(onToggleFolderExpanded)
    val latestOnMarkRead by rememberUpdatedState(onRequestMarkScopeRead)
    val latestOnEditFeed by rememberUpdatedState(onEditFeed)
    val latestOnEditFolder by rememberUpdatedState(onEditFolder)

    val emptyMessage = if (tabNeedsReauth) {
        "${activeProviderLabel ?: activeTabSlot.label} sign-in required."
    } else {
        "No feeds yet.\nPull down to refresh or tap + to add one."
    }

    if (nonEInkMode) {
        if (rows.isEmpty()) {
            HomeTabEmptyBody(
                isSyncing = isTabSyncing,
                syncProgress = displayedSyncProgress,
                syncingMessage = activeSyncingMessage,
                emptyMessage = emptyMessage,
            )
        } else if (activeListState != null) {
            key(HomeTab.FEED, "directory", scrollResetKey) {
                EInkScrollableList(
                    items = rows,
                    state = activeListState,
                    contentPadding = chromePadding,
                    animateItems = true,
                    key = { _, row -> row.stableKey },
                    onPullToRefresh = {
                        inlineActionState.dismiss()
                        onSyncNow()
                    },
                    isRefreshing = isRefreshingIndicator,
                    refreshBarTopOffsetPx = visibleTopBarBottomPx,
                    modifier = Modifier.fillMaxSize(),
                ) { _, row ->
                    ScrollableDirectoryRow(
                        row = row,
                        supportsFeedManagement = supportsFeedManagement,
                        providerId = providerId,
                        horizontalPadding = rowHorizPadDp,
                        nonEInkMode = nonEInkMode,
                        isScreenInteractive = isScreenInteractive,
                        faviconCacheVersion = faviconCacheVersion,
                        peekCachedSubscriptionFavicon = peekCachedSubscriptionFavicon,
                        loadSubscriptionFaviconBitmap = loadSubscriptionFaviconBitmap,
                        onOpenDestination = latestOnOpen,
                        onToggleFolderExpanded = latestOnToggleFolder,
                        onRequestMarkScopeRead = latestOnMarkRead,
                        onEditFeed = latestOnEditFeed,
                        onEditFolder = latestOnEditFolder,
                    )
                }
            }
        }
    } else {
        HomePagedTabBody(
            items = rows,
            currentPage = activePage,
            pageSize = rowsPerPage.coerceAtLeast(HomePaginationHelper.MIN_FEED_DIRECTORY_ROWS_PER_PAGE),
            isSyncing = isTabSyncing,
            syncProgress = displayedSyncProgress,
            syncingMessage = activeSyncingMessage,
            emptyMessage = emptyMessage,
            onPageChange = onPageChange,
        ) { pageItems ->
            FeedDirectoryPagedSlice(
                items = pageItems,
                rowsPerPage = rowsPerPage.coerceAtLeast(HomePaginationHelper.MIN_FEED_DIRECTORY_ROWS_PER_PAGE),
                supportsFeedManagement = supportsFeedManagement,
                providerId = providerId,
                horizontalPadding = rowHorizPadDp,
                nonEInkMode = nonEInkMode,
                isScreenInteractive = isScreenInteractive,
                faviconCacheVersion = faviconCacheVersion,
                inlineActionState = inlineActionState,
                peekCachedSubscriptionFavicon = peekCachedSubscriptionFavicon,
                loadSubscriptionFaviconsForPage = loadSubscriptionFaviconsForPage,
                onOpenDestination = latestOnOpen,
                onToggleFolderExpanded = latestOnToggleFolder,
                onRequestMarkScopeRead = latestOnMarkRead,
                onEditFeed = latestOnEditFeed,
                onEditFolder = latestOnEditFolder,
            )
        }
    }
}

@Composable
private fun FeedDirectoryPagedSlice(
    items: List<FeedDirectoryRow>,
    rowsPerPage: Int,
    supportsFeedManagement: Boolean,
    providerId: String,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    isScreenInteractive: Boolean,
    faviconCacheVersion: Int,
    inlineActionState: EInkInlineActionState,
    peekCachedSubscriptionFavicon: (FeedSubscriptionEntity) -> FaviconBitmap?,
    loadSubscriptionFaviconsForPage: suspend (List<FeedSubscriptionEntity>) -> Map<String, FaviconBitmap?>,
    onOpenDestination: (FeedDestination) -> Unit,
    onToggleFolderExpanded: (String) -> Unit,
    onRequestMarkScopeRead: (FeedMarkReadConfirmTarget) -> Unit,
    onEditFeed: (FeedSubscriptionEntity) -> Unit,
    onEditFolder: (FeedFolderEntity, Int) -> Unit,
) {
    val pageSubs = remember(items) {
        items.mapNotNull { (it as? FeedDirectoryRow.FeedRow)?.feed }.distinctBy { it.feedId }
    }
    val requestKey = remember(pageSubs, providerId) {
        pageSubs.map { it.feedId to (it.iconUrl ?: it.siteUrl ?: it.feedUrl) }
    }
    var faviconsByFeedId by remember(requestKey, nonEInkMode) {
        mutableStateOf(pageSubs.associate { it.feedId to peekCachedSubscriptionFavicon(it) })
    }
    val latestFavicons by rememberUpdatedState(faviconsByFeedId)
    val latestSubs by rememberUpdatedState(pageSubs)
    val latestKey by rememberUpdatedState(requestKey)
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(requestKey, nonEInkMode, isScreenInteractive, faviconCacheVersion, lifecycleOwner) {
        if (!isScreenInteractive || pageSubs.isEmpty()) return@LaunchedEffect
        val keyAtStart = requestKey
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val existing = latestFavicons
            val missing = latestSubs.filter { existing[it.feedId] == null }
            if (missing.isEmpty()) return@repeatOnLifecycle
            val loaded = loadSubscriptionFaviconsForPage(missing)
            if (latestKey != keyAtStart) return@repeatOnLifecycle
            val merged = buildMap {
                for ((id, bmp) in loaded) {
                    if (bmp != null) put(id, bmp)
                }
            }
            if (merged.isNotEmpty()) {
                faviconsByFeedId = latestFavicons + merged
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        for (slot in 0 until rowsPerPage) {
            if (slot > 0) {
                EInkDivider(thickness = 1.dp)
            }
            val rowModifier = Modifier
                .weight(1f)
                .fillMaxWidth()
            val row = items.getOrNull(slot)
            if (row != null) {
                val actions = remember(row, supportsFeedManagement) {
                    buildDirectoryInlineActions(
                        row = row,
                        supportsFeedManagement = supportsFeedManagement,
                        onRequestMarkScopeRead = onRequestMarkScopeRead,
                        onEditFeed = onEditFeed,
                        onEditFolder = onEditFolder,
                    )
                }
                if (actions.isNotEmpty()) {
                    EInkInlineActionRow(
                        itemKey = row.stableKey,
                        state = inlineActionState,
                        actions = actions,
                        onClick = {
                            when (row) {
                                is FeedDirectoryRow.AllRow -> onOpenDestination(FeedDestination.All)
                                is FeedDirectoryRow.FolderRow -> onOpenDestination(FeedDestination.Folder(row.folder.folderId))
                                is FeedDirectoryRow.FeedRow -> onOpenDestination(FeedDestination.Feed(row.feed.feedId))
                            }
                        },
                        modifier = rowModifier,
                    ) {
                        DirectoryRowVisualContent(
                            row = row,
                            providerId = providerId,
                            favicon = (row as? FeedDirectoryRow.FeedRow)?.let { faviconsByFeedId[it.feed.feedId] },
                            horizontalPadding = horizontalPadding,
                            nonEInkMode = nonEInkMode,
                            onToggleFolderExpanded = {
                                inlineActionState.dismiss()
                                onToggleFolderExpanded(it)
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    Box(
                        modifier = rowModifier.eInkClickable(
                            onClick = {
                                inlineActionState.dismiss()
                                when (row) {
                                    is FeedDirectoryRow.AllRow -> onOpenDestination(FeedDestination.All)
                                    is FeedDirectoryRow.FolderRow -> onOpenDestination(FeedDestination.Folder(row.folder.folderId))
                                    is FeedDirectoryRow.FeedRow -> onOpenDestination(FeedDestination.Feed(row.feed.feedId))
                                }
                            },
                        ),
                    ) {
                        DirectoryRowVisualContent(
                            row = row,
                            providerId = providerId,
                            favicon = null,
                            horizontalPadding = horizontalPadding,
                            nonEInkMode = nonEInkMode,
                            onToggleFolderExpanded = onToggleFolderExpanded,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            } else {
                val emptyModifier = if (inlineActionState.isAnyActive) {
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

@Composable
private fun ScrollableDirectoryRow(
    row: FeedDirectoryRow,
    supportsFeedManagement: Boolean,
    providerId: String,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    isScreenInteractive: Boolean,
    faviconCacheVersion: Int,
    peekCachedSubscriptionFavicon: (FeedSubscriptionEntity) -> FaviconBitmap?,
    loadSubscriptionFaviconBitmap: suspend (FeedSubscriptionEntity) -> FaviconBitmap?,
    onOpenDestination: (FeedDestination) -> Unit,
    onToggleFolderExpanded: (String) -> Unit,
    onRequestMarkScopeRead: (FeedMarkReadConfirmTarget) -> Unit,
    onEditFeed: (FeedSubscriptionEntity) -> Unit,
    onEditFolder: (FeedFolderEntity, Int) -> Unit,
) {
    val sub = (row as? FeedDirectoryRow.FeedRow)?.feed
    var favicon by remember(sub?.feedId, sub?.iconUrl, nonEInkMode) {
        mutableStateOf(sub?.let(peekCachedSubscriptionFavicon))
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(sub?.feedId, sub?.iconUrl, nonEInkMode, isScreenInteractive, faviconCacheVersion, lifecycleOwner) {
        val targetSub = sub ?: return@LaunchedEffect
        if (!isScreenInteractive || favicon != null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val loaded = loadSubscriptionFaviconBitmap(targetSub)
            if (loaded != null) favicon = loaded
        }
    }

    val swipeActions = remember(row, supportsFeedManagement) {
        buildDirectorySwipeActions(
            row = row,
            supportsFeedManagement = supportsFeedManagement,
            onRequestMarkScopeRead = onRequestMarkScopeRead,
            onEditFeed = onEditFeed,
            onEditFolder = onEditFolder,
        )
    }

    val onClick: () -> Unit = remember(row, onOpenDestination) {
        {
            when (row) {
                is FeedDirectoryRow.AllRow -> onOpenDestination(FeedDestination.All)
                is FeedDirectoryRow.FolderRow -> onOpenDestination(FeedDestination.Folder(row.folder.folderId))
                is FeedDirectoryRow.FeedRow -> onOpenDestination(FeedDestination.Feed(row.feed.feedId))
            }
        }
    }

    if (swipeActions != null) {
        EInkSwipeActionRow(
            actions = swipeActions,
            onClick = onClick,
            modifier = Modifier.fillMaxWidth(),
        ) {
            DirectoryRowVisualContent(
                row = row,
                providerId = providerId,
                favicon = favicon,
                horizontalPadding = horizontalPadding,
                nonEInkMode = nonEInkMode,
                onToggleFolderExpanded = onToggleFolderExpanded,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 50.dp),
            )
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 50.dp)
                .eInkClickable(onClick = onClick),
        ) {
            DirectoryRowVisualContent(
                row = row,
                providerId = providerId,
                favicon = favicon,
                horizontalPadding = horizontalPadding,
                nonEInkMode = nonEInkMode,
                onToggleFolderExpanded = onToggleFolderExpanded,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 50.dp),
            )
        }
    }
}

@Composable
private fun DirectoryRowVisualContent(
    row: FeedDirectoryRow,
    providerId: String,
    favicon: FaviconBitmap?,
    horizontalPadding: Dp,
    nonEInkMode: Boolean,
    onToggleFolderExpanded: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = EInkTheme.colors
    Box(
        modifier = modifier.padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (row) {
                is FeedDirectoryRow.AllRow -> {
                    FeedGlyph(
                        color = colors.ink,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    BasicText(
                        text = "All",
                        style = EInkTypography.rowTitle.copy(
                            color = colors.ink,
                            fontWeight = FontWeight.Bold,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    DirectoryUnreadCountBadge(count = row.unreadCount)
                }

                is FeedDirectoryRow.FolderRow -> {
                    // Split tap target: tapping chevron expands/collapses; tapping row opens folder articles
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 34.dp, minHeight = 40.dp)
                            .fillMaxHeight()
                            .eInkClickable(
                                role = Role.Button,
                                onClick = { onToggleFolderExpanded(row.folder.folderId) },
                            )
                            .semantics {
                                contentDescription = if (row.isExpanded) {
                                    "Collapse ${row.folder.title}"
                                } else {
                                    "Expand ${row.folder.title}"
                                }
                            },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        ChevronGlyph(
                            expanded = row.isExpanded,
                            color = colors.ink,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    FolderGlyph(
                        color = colors.ink,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    BasicText(
                        text = row.folder.title,
                        style = EInkTypography.rowTitle.copy(
                            color = colors.ink,
                            fontWeight = if (row.unreadCount > 0) FontWeight.Bold else FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    DirectoryUnreadCountBadge(count = row.unreadCount)
                }

                is FeedDirectoryRow.FeedRow -> {
                    if (row.parentFolderId != null) {
                        Spacer(modifier = Modifier.width(24.dp))
                    }
                    val monogram: FaviconMonogram = remember(row.feed, providerId) {
                        FaviconKeyResolver.resolveForSubscription(row.feed, providerId).monogram
                    }
                    HomeFaviconBadge(
                        favicon = favicon,
                        monogram = monogram,
                        nonEInkMode = nonEInkMode,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    BasicText(
                        text = row.feed.title,
                        style = EInkTypography.rowTitle.copy(
                            color = if (row.unreadCount > 0) colors.ink else colors.inkSecondary,
                            fontWeight = if (row.unreadCount > 0) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    DirectoryUnreadCountBadge(count = row.unreadCount)
                }
            }
        }
    }
}

@Composable
private fun DirectoryUnreadCountBadge(count: Int) {
    if (count <= 0) return
    val colors = EInkTheme.colors
    Spacer(modifier = Modifier.width(8.dp))
    BasicText(
        text = count.toString(),
        style = EInkTypography.caption.copy(
            color = colors.inkSecondary,
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
        ),
        maxLines = 1,
        softWrap = false,
    )
}

private fun buildDirectoryInlineActions(
    row: FeedDirectoryRow,
    supportsFeedManagement: Boolean,
    onRequestMarkScopeRead: (FeedMarkReadConfirmTarget) -> Unit,
    onEditFeed: (FeedSubscriptionEntity) -> Unit,
    onEditFolder: (FeedFolderEntity, Int) -> Unit,
): List<EInkInlineAction> = when (row) {
    is FeedDirectoryRow.AllRow -> emptyList()
    is FeedDirectoryRow.FolderRow -> buildList {
        add(
            EInkInlineAction(
                id = "mark_folder_read",
                label = "Mark Read",
                contentDescription = "Mark ${row.folder.title} read",
                tone = EInkButtonTone.NEUTRAL,
                enabled = row.unreadCount > 0,
                icon = { color, mod -> CheckmarkGlyph(color = color, modifier = mod) },
                onClick = {
                    onRequestMarkScopeRead(
                        FeedMarkReadConfirmTarget.Folder(
                            folderId = row.folder.folderId,
                            title = row.folder.title,
                            unreadCount = row.unreadCount,
                        ),
                    )
                },
            ),
        )
        if (supportsFeedManagement) {
            add(
                EInkInlineAction(
                    id = "manage_folder",
                    label = "Manage",
                    contentDescription = "Manage ${row.folder.title}",
                    tone = EInkButtonTone.PRIMARY,
                    icon = { color, mod -> EditPencilGlyph(color = color, modifier = mod) },
                    onClick = { onEditFolder(row.folder, row.feedCount) },
                ),
            )
        }
    }
    is FeedDirectoryRow.FeedRow -> buildList {
        add(
            EInkInlineAction(
                id = "mark_feed_read",
                label = "Mark Read",
                contentDescription = "Mark ${row.feed.title} read",
                tone = EInkButtonTone.NEUTRAL,
                enabled = row.unreadCount > 0,
                icon = { color, mod -> CheckmarkGlyph(color = color, modifier = mod) },
                onClick = {
                    onRequestMarkScopeRead(
                        FeedMarkReadConfirmTarget.Feed(
                            feedId = row.feed.feedId,
                            title = row.feed.title,
                            unreadCount = row.unreadCount,
                        ),
                    )
                },
            ),
        )
        if (supportsFeedManagement) {
            add(
                EInkInlineAction(
                    id = "manage_feed",
                    label = "Manage",
                    contentDescription = "Manage ${row.feed.title}",
                    tone = EInkButtonTone.PRIMARY,
                    icon = { color, mod -> EditPencilGlyph(color = color, modifier = mod) },
                    onClick = { onEditFeed(row.feed) },
                ),
            )
        }
    }
}

private fun buildDirectorySwipeActions(
    row: FeedDirectoryRow,
    supportsFeedManagement: Boolean,
    onRequestMarkScopeRead: (FeedMarkReadConfirmTarget) -> Unit,
    onEditFeed: (FeedSubscriptionEntity) -> Unit,
    onEditFolder: (FeedFolderEntity, Int) -> Unit,
): EInkSwipeActionSpec? {
    val actions = buildDirectoryInlineActions(
        row = row,
        supportsFeedManagement = supportsFeedManagement,
        onRequestMarkScopeRead = onRequestMarkScopeRead,
        onEditFeed = onEditFeed,
        onEditFolder = onEditFolder,
    )
    if (actions.isEmpty()) return null
    return EInkSwipeActionSpec(
        startPrimary = actions.getOrNull(0),
        endPrimary = actions.getOrNull(1),
    )
}
