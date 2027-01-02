package com.epod.reader.ui.home

import com.epod.reader.backends.common.validateFeedSubscribeUrl
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.sync.FeedFolderCreateResult
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.sync.FeedManagementActionResult
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.sync.FeedSubscribeActionResult
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.FeedManageSheetState
import com.epod.reader.ui.state.FeedMarkReadConfirmTarget
import com.epod.reader.ui.state.ReaderUiState

/**
 * Coordinates RSS Feeds Directory state, destination navigation & persistence, sort/auto-mark-read
 * options, scoped directory Mark All Read confirmations, and online-only Feed/Folder management.
 */
internal class HomeFeedDirectoryHelper(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val syncCoordinator: SyncCoordinator,
    private val feedSeenController: FeedSeenController,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val resetHomeScrollPosition: (HomeSlice) -> Int,
    private val clearFeedSessionSeenAndFlush: (Boolean) -> Unit,
    private val showHomeToast: (String, Long) -> Unit,
    private val isNetworkOnline: () -> Boolean,
) {
    fun recomputeFeedProjection(
        state: ReaderUiState,
        allFeedDocs: List<ReaderDocumentEntity> = state.allFeedArticles,
        sessionSeenIds: Set<String> = state.sessionSeenIds,
    ): ReaderUiState {
        val validDestination = if (state.feedCapabilities.supportsFeedDirectory && state.feedDirectoryLoaded) {
            if (FeedDirectoryOrganizer.isDestinationValid(
                    destination = state.feedDestination,
                    folders = state.feedFolders,
                    subscriptions = state.feedSubscriptions,
                )
            ) {
                state.feedDestination
            } else {
                preferences.setFeedDestination(FeedDestination.Directory)
                FeedDestination.Directory
            }
        } else {
            state.feedDestination
        }
        val effectiveDest = if (state.feedCapabilities.supportsFeedDirectory) {
            validDestination
        } else {
            FeedDestination.All
        }
        val scopedDocs = FeedDirectoryOrganizer.filterDocsForDestination(
            feedDocs = allFeedDocs,
            destination = effectiveDest,
            memberships = state.feedFolderMemberships,
        )
        val pendingUnseen = feedSeenController.pendingUnseenIdsFlow.value
        val effectiveScopedDocs = if (pendingUnseen.isEmpty()) {
            scopedDocs
        } else {
            scopedDocs.map { doc ->
                if (doc.id in pendingUnseen && doc.isSeen) doc.copy(isSeen = false) else doc
            }
        }
        val (rawUnseen, rawSeen) = HomePaginationHelper.partitionFeedArticles(
            feedDocs = effectiveScopedDocs,
            sessionSeenIds = sessionSeenIds,
            sortOrder = state.feedSortOrder,
        )
        val resolvedFeed = feedSeenController.resolveFeedSlices(
            feedDocs = scopedDocs,
            rawUnseen = rawUnseen,
            rawSeen = rawSeen,
            sessionSeen = sessionSeenIds,
            sortOrder = state.feedSortOrder,
            allFeedDocs = allFeedDocs,
        )
        val suppressedIds = feedSeenController.suppressedFeedUnseenIds
        val effectiveAllDocsForCounts = if (pendingUnseen.isEmpty() && suppressedIds.isEmpty()) {
            allFeedDocs
        } else {
            allFeedDocs.map { doc ->
                when {
                    doc.id in pendingUnseen && doc.isSeen -> doc.copy(isSeen = false)
                    doc.id in suppressedIds && !doc.isSeen -> doc.copy(isSeen = true)
                    else -> doc
                }
            }
        }
        val directoryRows = if (state.feedCapabilities.supportsFeedDirectory) {
            FeedDirectoryOrganizer.buildRows(
                folders = state.feedFolders,
                subscriptions = state.feedSubscriptions,
                memberships = state.feedFolderMemberships,
                feedDocs = effectiveAllDocsForCounts,
                sessionSeenIds = resolvedFeed.effectiveSessionSeen,
                expandedFolderIds = state.feedExpandedFolderIds,
                hideReadFeeds = state.feedHideReadFeeds,
            )
        } else {
            emptyList()
        }
        val next = state.copy(
            feedDestination = validDestination,
            allFeedArticles = allFeedDocs,
            feedDirectoryRows = directoryRows,
            feedUnseenArticles = resolvedFeed.feedUnseen,
            feedSeenArticles = resolvedFeed.feedSeen,
            sessionSeenIds = resolvedFeed.effectiveSessionSeen,
        )
        return HomePaginationHelper.clampAllPages(
            state = next,
            feedUnseenCount = resolvedFeed.feedUnseen.size,
            feedSeenCount = resolvedFeed.feedSeen.size,
            laterCount = next.laterArticles.size,
            archiveCount = next.archiveArticles.size,
            booksCount = next.organizedBooks.size,
            feedDirectoryCount = directoryRows.size,
        )
    }

    fun openFeedDestination(
        destination: FeedDestination,
        defaultToUnread: Boolean = true,
    ) {
        val current = uiState.value
        if (!current.feedCapabilities.supportsFeedDirectory && destination !is FeedDestination.All) return
        if (current.feedDestination != destination) {
            clearFeedSessionSeenAndFlush(true)
        }
        val nextFilter = if (defaultToUnread && destination !is FeedDestination.Directory) {
            FeedFilter.UNSEEN
        } else {
            current.feedFilter
        }
        preferences.setFeedDestination(destination)
        if (defaultToUnread && destination !is FeedDestination.Directory) {
            preferences.setFeedShowRead(false)
        }
        val nextUnseenGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
        resetHomeScrollPosition(HomeSlice.FEED_SEEN)
        uiState.update { cur ->
            recomputeFeedProjection(
                cur.copy(
                    feedDestination = destination,
                    feedFilter = nextFilter,
                    feedUnseenPage = 0,
                    feedSeenPage = 0,
                    feedUnseenScrollResetGeneration = nextUnseenGen,
                    showFeedSortSheet = false,
                    feedMarkReadConfirm = null,
                    feedManageSheet = null,
                ),
            )
        }
    }

    fun navigateBackToFeedDirectory() {
        val cur = uiState.value
        if (!cur.feedCapabilities.supportsFeedDirectory) return
        if (cur.feedDestination is FeedDestination.Directory) return
        openFeedDestination(FeedDestination.Directory, defaultToUnread = false)
    }

    fun toggleFolderExpanded(folderId: String) {
        val cleanId = folderId.trim()
        if (cleanId.isEmpty()) return
        uiState.update { cur ->
            val nextExpanded = if (cleanId in cur.feedExpandedFolderIds) {
                cur.feedExpandedFolderIds - cleanId
            } else {
                cur.feedExpandedFolderIds + cleanId
            }
            preferences.setFeedExpandedFolderIds(nextExpanded)
            recomputeFeedProjection(cur.copy(feedExpandedFolderIds = nextExpanded))
        }
    }

    fun toggleFeedHideReadFeeds() {
        val nextGen = resetHomeScrollPosition(HomeSlice.FEED_DIRECTORY)
        uiState.update { cur ->
            val nextHide = !cur.feedHideReadFeeds
            preferences.setFeedHideReadFeeds(nextHide)
            recomputeFeedProjection(
                cur.copy(
                    feedHideReadFeeds = nextHide,
                    feedDirectoryPage = 0,
                    feedDirectoryScrollResetGeneration = nextGen,
                ),
            )
        }
    }

    fun selectFeedSortOrder(sortOrder: FeedSortOrder) {
        if (uiState.value.feedSortOrder == sortOrder) {
            preferences.setFeedSortOrder(sortOrder)
            return
        }
        val nextUnseenGen = resetHomeScrollPosition(HomeSlice.FEED_UNSEEN)
        resetHomeScrollPosition(HomeSlice.FEED_SEEN)
        preferences.setFeedSortOrder(sortOrder)
        uiState.update { cur ->
            recomputeFeedProjection(
                cur.copy(
                    feedSortOrder = sortOrder,
                    feedUnseenPage = 0,
                    feedSeenPage = 0,
                    feedUnseenScrollResetGeneration = nextUnseenGen,
                ),
            )
        }
    }

    fun setFeedAutoMarkRead(enabled: Boolean) {
        preferences.setFeedAutoMarkRead(enabled)
        uiState.update { it.copy(feedAutoMarkRead = enabled) }
    }

    fun setShowFeedSortSheet(visible: Boolean) {
        uiState.update { it.copy(showFeedSortSheet = visible) }
    }

    fun setFeedDirectoryRowsPerPage(rowsPerPage: Int) {
        val clampedSize = rowsPerPage.coerceAtLeast(HomePaginationHelper.MIN_FEED_DIRECTORY_ROWS_PER_PAGE)
        uiState.update { cur ->
            val oldSize = cur.feedDirectoryRowsPerPage.coerceAtLeast(HomePaginationHelper.MIN_FEED_DIRECTORY_ROWS_PER_PAGE)
            if (oldSize == clampedSize) return@update cur
            val reanchored = HomePaginationHelper.clampPage(
                page = (cur.feedDirectoryPage * oldSize) / clampedSize,
                itemCount = cur.feedDirectoryRows.size,
                pageSize = clampedSize,
            )
            cur.copy(
                feedDirectoryRowsPerPage = clampedSize,
                feedDirectoryPage = reanchored,
            )
        }
    }

    fun requestMarkDirectoryScopeRead(target: FeedMarkReadConfirmTarget) {
        if (target.unreadCount <= 0) {
            showHomeToast("Already caught up", ReaderViewModel.HOME_TOAST_DURATION_MS)
            return
        }
        uiState.update { it.copy(feedMarkReadConfirm = target) }
    }

    fun dismissMarkDirectoryScopeRead() {
        uiState.update { it.copy(feedMarkReadConfirm = null) }
    }

    fun confirmMarkDirectoryScopeRead() {
        val state = uiState.value
        val target = state.feedMarkReadConfirm ?: return
        uiState.update { it.copy(feedMarkReadConfirm = null) }
        val destination = when (target) {
            is FeedMarkReadConfirmTarget.Folder -> FeedDestination.Folder(target.folderId)
            is FeedMarkReadConfirmTarget.Feed -> FeedDestination.Feed(target.feedId)
        }
        val scopedDocs = FeedDirectoryOrganizer.filterDocsForDestination(
            feedDocs = state.allFeedArticles,
            destination = destination,
            memberships = state.feedFolderMemberships,
        )
        val pendingUnseen = feedSeenController.pendingUnseenIdsFlow.value
        val suppressedIds = feedSeenController.suppressedFeedUnseenIds
        val idsToMark = scopedDocs
            .filter { (!it.isSeen && it.id !in suppressedIds) || it.id in pendingUnseen }
            .map { it.id }
        if (idsToMark.isEmpty()) return
        feedSeenController.suppressAndMarkDirectoryScopeRead(
            idsToMark = idsToMark,
            onOptimisticSuppress = {
                uiState.update { cur ->
                    recomputeFeedProjection(
                        state = cur,
                        sessionSeenIds = feedSeenController.sessionSeenIdsFlow.value,
                    )
                }
            },
            onRollback = {
                uiState.update { cur ->
                    recomputeFeedProjection(
                        state = cur,
                        sessionSeenIds = feedSeenController.sessionSeenIdsFlow.value,
                    )
                }
            },
        )
        showHomeToast("Marked read", ReaderViewModel.HOME_TOAST_DURATION_MS)
    }

    fun openAddFeedOrFolderEntry() {
        val state = uiState.value
        if (!state.feedCapabilities.supportsFeedManagement) return
        if (!isNetworkOnline()) {
            showHomeToast("Connect to the internet to manage feeds.", ReaderViewModel.READER_TOAST_DURATION_MS)
            return
        }
        val sheet: FeedManageSheetState = if (state.feedCapabilities.supportsStandaloneFolderCreation) {
            FeedManageSheetState.AddMenu
        } else {
            FeedManageSheetState.AddFeed()
        }
        uiState.update { it.copy(feedManageSheet = sheet, showFeedSortSheet = false) }
    }

    fun openAddFeedSheet() {
        val state = uiState.value
        if (!state.feedCapabilities.supportsFeedManagement) return
        val defaultFolders = if (!state.feedCapabilities.supportsMultipleFoldersPerFeed) {
            state.feedFolders.firstOrNull()?.folderId?.let { setOf(it) }.orEmpty()
        } else {
            emptySet()
        }
        uiState.update {
            it.copy(
                feedManageSheet = FeedManageSheetState.AddFeed(selectedFolderIds = defaultFolders),
                showFeedSortSheet = false,
            )
        }
    }

    fun openCreateFolderSheet() {
        val state = uiState.value
        if (!state.feedCapabilities.supportsStandaloneFolderCreation) return
        uiState.update {
            it.copy(
                feedManageSheet = FeedManageSheetState.CreateFolder(),
                showFeedSortSheet = false,
            )
        }
    }

    fun openEditFeedSheet(feed: FeedSubscriptionEntity) {
        val state = uiState.value
        if (!state.feedCapabilities.supportsFeedManagement) return
        if (!isNetworkOnline()) {
            showHomeToast("Connect to the internet to manage feeds.", ReaderViewModel.READER_TOAST_DURATION_MS)
            return
        }
        val currentFolderIds = state.feedFolderMemberships
            .filter { it.feedId == feed.feedId }
            .mapTo(LinkedHashSet()) { it.folderId }
        uiState.update {
            it.copy(
                feedManageSheet = FeedManageSheetState.EditFeed(
                    feed = feed,
                    titleDraft = feed.title,
                    selectedFolderIds = currentFolderIds,
                ),
                showFeedSortSheet = false,
            )
        }
    }

    fun openEditFolderSheet(folder: FeedFolderEntity, feedCount: Int) {
        val state = uiState.value
        if (!state.feedCapabilities.supportsFeedManagement) return
        if (!isNetworkOnline()) {
            showHomeToast("Connect to the internet to manage feeds.", ReaderViewModel.READER_TOAST_DURATION_MS)
            return
        }
        val fallbackMoveTarget = state.feedFolders
            .firstOrNull { it.folderId != folder.folderId }
            ?.folderId
        uiState.update {
            it.copy(
                feedManageSheet = FeedManageSheetState.EditFolder(
                    folder = folder,
                    titleDraft = folder.title,
                    feedCount = feedCount,
                    moveTargetFolderId = fallbackMoveTarget,
                ),
                showFeedSortSheet = false,
            )
        }
    }

    fun dismissManageSheet() {
        val cur = uiState.value.feedManageSheet ?: return
        if (cur.isSubmitting) return
        uiState.update { it.copy(feedManageSheet = null) }
    }

    fun updateManageSheet(transform: (FeedManageSheetState) -> FeedManageSheetState) {
        uiState.update { cur ->
            val sheet = cur.feedManageSheet ?: return@update cur
            cur.copy(feedManageSheet = transform(sheet))
        }
    }

    fun submitAddFeed(overrideUrl: String? = null) {
        val sheet = uiState.value.feedManageSheet as? FeedManageSheetState.AddFeed ?: return
        if (sheet.isSubmitting) return
        val rawUrl = (overrideUrl ?: sheet.urlDraft).trim()
        if (rawUrl.isEmpty()) {
            updateManageSheet {
                (it as? FeedManageSheetState.AddFeed)?.copy(errorMessage = "Enter a feed or website URL.") ?: it
            }
            return
        }
        val normalizedUrl = normalizeAddFeedUrl(rawUrl)
        if (normalizedUrl == null) {
            updateManageSheet {
                (it as? FeedManageSheetState.AddFeed)?.copy(errorMessage = "Enter a valid http(s) feed URL.") ?: it
            }
            return
        }
        val newFolderTitles = sheet.newFolderDraft.trim().takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty()
        val folderIds = sheet.selectedFolderIds.toList()
        updateManageSheet {
            (it as? FeedManageSheetState.AddFeed)?.copy(isSubmitting = true, errorMessage = null) ?: it
        }
        scope.launch {
            try {
                when (
                    val res = syncCoordinator.subscribeFeed(
                        feedUrl = normalizedUrl,
                        folderIds = folderIds,
                        newFolderTitles = newFolderTitles,
                    )
                ) {
                    is FeedSubscribeActionResult.Subscribed -> {
                        uiState.update { it.copy(feedManageSheet = null) }
                        showHomeToast("Subscribed to ${res.feed.title}", ReaderViewModel.HOME_TOAST_DURATION_MS)
                    }
                    is FeedSubscribeActionResult.MultipleChoices -> {
                        updateManageSheet {
                            (it as? FeedManageSheetState.AddFeed)?.copy(
                                discoveredChoices = res.candidates,
                                isSubmitting = false,
                                errorMessage = if (res.candidates.isEmpty()) "No feeds found at that URL." else null,
                            ) ?: it
                        }
                    }
                    FeedSubscribeActionResult.Offline -> {
                        updateManageSheet {
                            (it as? FeedManageSheetState.AddFeed)?.copy(
                                isSubmitting = false,
                                errorMessage = "Offline. Connect to the internet to subscribe.",
                            ) ?: it
                        }
                    }
                    FeedSubscribeActionResult.Unauthorized -> {
                        uiState.update { it.copy(feedManageSheet = null) }
                        showHomeToast("Sign in again to manage feeds.", ReaderViewModel.READER_TOAST_DURATION_MS)
                    }
                    FeedSubscribeActionResult.Unsupported -> {
                        updateManageSheet {
                            (it as? FeedManageSheetState.AddFeed)?.copy(
                                isSubmitting = false,
                                errorMessage = "Not supported by this feed service.",
                            ) ?: it
                        }
                    }
                    is FeedSubscribeActionResult.Failed -> {
                        updateManageSheet {
                            (it as? FeedManageSheetState.AddFeed)?.copy(
                                isSubmitting = false,
                                errorMessage = res.message,
                            ) ?: it
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun submitCreateFolder() {
        val sheet = uiState.value.feedManageSheet as? FeedManageSheetState.CreateFolder ?: return
        if (sheet.isSubmitting) return
        val title = sheet.titleDraft.trim()
        if (title.isEmpty()) {
            updateManageSheet {
                (it as? FeedManageSheetState.CreateFolder)?.copy(errorMessage = "Enter a folder name.") ?: it
            }
            return
        }
        updateManageSheet {
            (it as? FeedManageSheetState.CreateFolder)?.copy(isSubmitting = true, errorMessage = null) ?: it
        }
        scope.launch {
            try {
                when (val res = syncCoordinator.createFolder(title)) {
                    is FeedFolderCreateResult.Created -> {
                        uiState.update { it.copy(feedManageSheet = null) }
                        showHomeToast("Created folder ${res.folder.title}", ReaderViewModel.HOME_TOAST_DURATION_MS)
                    }
                    FeedFolderCreateResult.Offline -> setManageError("Offline. Connect to the internet.")
                    FeedFolderCreateResult.Unauthorized -> {
                        uiState.update { it.copy(feedManageSheet = null) }
                        showHomeToast("Sign in again to manage folders.", ReaderViewModel.READER_TOAST_DURATION_MS)
                    }
                    FeedFolderCreateResult.Unsupported -> setManageError("Not supported by this service.")
                    is FeedFolderCreateResult.Failed -> setManageError(res.message)
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun submitEditFeed() {
        val sheet = uiState.value.feedManageSheet as? FeedManageSheetState.EditFeed ?: return
        if (sheet.isSubmitting) return
        val cleanTitle = sheet.titleDraft.trim()
        if (cleanTitle.isEmpty()) {
            setManageError("Feed title cannot be empty.")
            return
        }
        val newFolderTitles = sheet.newFolderDraft.trim().takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty()
        updateManageSheet {
            (it as? FeedManageSheetState.EditFeed)?.copy(isSubmitting = true, errorMessage = null) ?: it
        }
        scope.launch {
            try {
                val res = syncCoordinator.updateFeed(
                    feedId = sheet.feed.feedId,
                    subscriptionId = sheet.feed.subscriptionId,
                    newTitle = cleanTitle.takeIf { it != sheet.feed.title },
                    targetFolderIds = sheet.selectedFolderIds.toList(),
                    newFolderTitles = newFolderTitles,
                )
                handleManagementResult(res, successToast = "Updated feed")
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun submitUnsubscribeFeed() {
        val sheet = uiState.value.feedManageSheet as? FeedManageSheetState.EditFeed ?: return
        if (sheet.isSubmitting) return
        updateManageSheet {
            (it as? FeedManageSheetState.EditFeed)?.copy(isSubmitting = true, errorMessage = null) ?: it
        }
        scope.launch {
            try {
                val res = syncCoordinator.unsubscribeFeed(
                    feedId = sheet.feed.feedId,
                    subscriptionId = sheet.feed.subscriptionId,
                )
                if (res is FeedManagementActionResult.Success) {
                    val activeDest = uiState.value.feedDestination
                    if (activeDest is FeedDestination.Feed && activeDest.feedId == sheet.feed.feedId) {
                        preferences.setFeedDestination(FeedDestination.Directory)
                        uiState.update { it.copy(feedDestination = FeedDestination.Directory) }
                    }
                }
                handleManagementResult(res, successToast = "Unsubscribed from ${sheet.feed.title}")
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun submitRenameFolder() {
        val sheet = uiState.value.feedManageSheet as? FeedManageSheetState.EditFolder ?: return
        if (sheet.isSubmitting) return
        val cleanTitle = sheet.titleDraft.trim()
        if (cleanTitle.isEmpty()) {
            setManageError("Folder name cannot be empty.")
            return
        }
        updateManageSheet {
            (it as? FeedManageSheetState.EditFolder)?.copy(isSubmitting = true, errorMessage = null) ?: it
        }
        scope.launch {
            try {
                val res = syncCoordinator.renameFolder(
                    folderId = sheet.folder.folderId,
                    newTitle = cleanTitle,
                )
                handleManagementResult(res, successToast = "Renamed folder")
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun submitDeleteFolder() {
        val sheet = uiState.value.feedManageSheet as? FeedManageSheetState.EditFolder ?: return
        if (sheet.isSubmitting) return
        val requiresMove = uiState.value.feedCapabilities.supportsStandaloneFolderCreation && sheet.feedCount > 0
        if (requiresMove && sheet.moveTargetFolderId.isNullOrBlank()) {
            setManageError("Create another folder first to move existing feeds.")
            return
        }
        updateManageSheet {
            (it as? FeedManageSheetState.EditFolder)?.copy(isSubmitting = true, errorMessage = null) ?: it
        }
        scope.launch {
            try {
                val res = syncCoordinator.deleteFolder(
                    folderId = sheet.folder.folderId,
                    moveFeedsToFolderId = if (requiresMove) sheet.moveTargetFolderId else null,
                )
                if (res is FeedManagementActionResult.Success) {
                    val activeDest = uiState.value.feedDestination
                    if (activeDest is FeedDestination.Folder && activeDest.folderId == sheet.folder.folderId) {
                        preferences.setFeedDestination(FeedDestination.Directory)
                        uiState.update { it.copy(feedDestination = FeedDestination.Directory) }
                    }
                    if (sheet.folder.folderId in uiState.value.feedExpandedFolderIds) {
                        val nextExp = uiState.value.feedExpandedFolderIds - sheet.folder.folderId
                        preferences.setFeedExpandedFolderIds(nextExp)
                        uiState.update { it.copy(feedExpandedFolderIds = nextExp) }
                    }
                }
                handleManagementResult(res, successToast = "Deleted folder ${sheet.folder.title}")
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    private fun handleManagementResult(
        result: FeedManagementActionResult,
        successToast: String,
    ) {
        when (result) {
            FeedManagementActionResult.Success -> {
                uiState.update { it.copy(feedManageSheet = null) }
                showHomeToast(successToast, ReaderViewModel.HOME_TOAST_DURATION_MS)
            }
            FeedManagementActionResult.Offline -> setManageError("Offline. Connect to the internet.")
            FeedManagementActionResult.Unauthorized -> {
                uiState.update { it.copy(feedManageSheet = null) }
                showHomeToast("Sign in again to manage feeds.", ReaderViewModel.READER_TOAST_DURATION_MS)
            }
            FeedManagementActionResult.Unsupported -> setManageError("Not supported by this service.")
            is FeedManagementActionResult.Failed -> setManageError(result.message)
        }
    }

    private fun normalizeAddFeedUrl(rawUrl: String): String? {
        if (rawUrl.isBlank() || rawUrl.any { it.isWhitespace() }) return null
        val candidate = when {
            rawUrl.startsWith("http://", ignoreCase = true) ||
                rawUrl.startsWith("https://", ignoreCase = true) -> rawUrl
            rawUrl.contains("://") -> return null
            rawUrl.startsWith("//") -> "https:$rawUrl"
            rawUrl.startsWith("/") -> return null
            else -> {
                val colonIdx = rawUrl.indexOf(':')
                val slashIdx = rawUrl.indexOf('/')
                if (colonIdx > 0 && (slashIdx < 0 || colonIdx < slashIdx)) {
                    val afterColon = rawUrl.substring(colonIdx + 1, if (slashIdx < 0) rawUrl.length else slashIdx)
                    if (afterColon.isEmpty() || !afterColon.all { it.isDigit() }) {
                        return null
                    }
                }
                "https://$rawUrl"
            }
        }
        return validateFeedSubscribeUrl(candidate)
    }

    private fun setManageError(message: String) {
        updateManageSheet { sheet ->
            when (sheet) {
                is FeedManageSheetState.AddFeed -> sheet.copy(isSubmitting = false, errorMessage = message)
                is FeedManageSheetState.CreateFolder -> sheet.copy(isSubmitting = false, errorMessage = message)
                is FeedManageSheetState.EditFeed -> sheet.copy(isSubmitting = false, errorMessage = message)
                is FeedManageSheetState.EditFolder -> sheet.copy(isSubmitting = false, errorMessage = message)
                FeedManageSheetState.AddMenu -> sheet
            }
        }
    }
}
