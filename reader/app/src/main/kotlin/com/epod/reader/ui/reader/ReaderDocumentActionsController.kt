package com.epod.reader.ui.reader

import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.sync.PublicShareActionResult
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.home.FavoriteMutationQueue
import com.epod.reader.ui.home.FeedSeenController
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.withOrganizedBooks
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.FeedToLaterPlan
import com.epod.reader.ui.state.PendingExternalShareEvent
import com.epod.reader.ui.state.ReaderShareSheetState
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.footerItemType
import com.epod.reader.ui.state.resolveFeedToLaterPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns active reader document actions: link action sheet, public/original share & revoke,
 * confirm actions, favorite toggles, save-to-later, full-text & auto-full-text, mark unseen,
 * and restarting finished books.
 */
internal class ReaderDocumentActionsController(
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope?,
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val preferences: AppPreferences,
    private val documentDao: ReaderDocumentDao,
    private val syncCoordinator: SyncCoordinator,
    private val downloadManager: ContentDownloadManager,
    private val pageLayoutEngine: PageLayoutEngine,
    private val sessionController: ReaderSessionController,
    private val feedSeenController: FeedSeenController,
    private val favoriteMutationQueue: FavoriteMutationQueue,
    private val paginationNavigator: ReaderPaginationNavigator,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val isNetworkOnline: () -> Boolean,
    private val resolveReaderModes: (ReaderUiState) -> ReaderUiState,
    private val showReaderToast: (String) -> Unit,
    private val refreshStorageStatsIfSettingsOpen: () -> Unit,
    private val mergeLoadedActiveDoc: (ReaderDocumentEntity?, ReaderDocumentEntity) -> ReaderDocumentEntity,
    private val cancelReaderJobsAndCaches: () -> Unit,
    private val resetReaderToHomeState: ((ReaderUiState) -> ReaderUiState) -> Unit,
    private val onOverlayDismissed: () -> Unit,
) {
    private var fetchFullArticleJob: Job? = null
    private var feedAutoFullTextJob: Job? = null
    private var publicShareJob: Job? = null
    private var externalShareSeq: Long = 0L

    fun cancelActionJobs(cancelFetchFullArticle: Boolean) {
        if (cancelFetchFullArticle) {
            fetchFullArticleJob?.cancel()
            fetchFullArticleJob = null
        }
        feedAutoFullTextJob?.cancel()
        feedAutoFullTextJob = null
        publicShareJob?.cancel()
        publicShareJob = null
    }

    fun openLinkActionSheet(rawUrl: String) {
        val normalized = resolveExternalHttpUrl(rawUrl) ?: return
        uiState.update {
            it.clearReaderOverlays(clearTableViewer = false).copy(
                selectedLinkUrl = normalized,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissLinkActionSheet() {
        uiState.update { it.copy(selectedLinkUrl = null) }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun openShareSheet() {
        val state = uiState.value
        val doc = state.activeDoc ?: return
        if (doc.isBook || !doc.isFeed || !state.capabilitiesFor(doc.resolvedTabSlot).supportsPublicShareLink) {
            return
        }
        publicShareJob?.cancel()
        publicShareJob = null
        val originalUrl = resolveExternalHttpUrl(doc.sourceUrl)
        val publicShareUrl = syncCoordinator.cachedPublicShareLink(doc)
        uiState.update { cur ->
            if (cur.activeDoc?.id != doc.id) {
                cur
            } else {
                cur.clearReaderOverlays().copy(
                    shareSheetState = ReaderShareSheetState(
                        docId = doc.id,
                        title = doc.title,
                        originalUrl = originalUrl,
                        publicShareUrl = publicShareUrl,
                    ),
                )
            }
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissShareSheet() {
        publicShareJob?.cancel()
        publicShareJob = null
        val curSnapshot = uiState.value
        if (curSnapshot.shareSheetState == null && curSnapshot.pendingExternalShare == null) return
        uiState.update { cur ->
            if (cur.shareSheetState == null && cur.pendingExternalShare == null) {
                cur
            } else {
                cur.copy(
                    shareSheetState = null,
                    pendingExternalShare = null,
                )
            }
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        onOverlayDismissed()
    }

    fun shareActiveOriginalLink() {
        val sheet = uiState.value.shareSheetState ?: return
        if (sheet.isBusy) return
        val originalUrl = sheet.originalUrl ?: return
        uiState.update { cur ->
            val activeSheet = cur.shareSheetState
            if (activeSheet == null || activeSheet.docId != sheet.docId || activeSheet.isBusy) {
                cur
            } else {
                cur.copy(
                    pendingExternalShare = PendingExternalShareEvent(
                        seq = ++externalShareSeq,
                        title = activeSheet.title,
                        url = originalUrl,
                    ),
                )
            }
        }
    }

    fun shareActivePublicLink() {
        val sheet = uiState.value.shareSheetState ?: return
        if (sheet.isBusy) return
        val existingPublicUrl = sheet.publicShareUrl
        if (existingPublicUrl != null) {
            uiState.update { cur ->
                val activeSheet = cur.shareSheetState
                if (activeSheet == null || activeSheet.docId != sheet.docId || activeSheet.isBusy) {
                    cur
                } else {
                    cur.copy(
                        pendingExternalShare = PendingExternalShareEvent(
                            seq = ++externalShareSeq,
                            title = activeSheet.title,
                            url = existingPublicUrl,
                        ),
                    )
                }
            }
            return
        }
        val docId = sheet.docId
        if (uiState.value.activeDoc?.id != docId) return
        publicShareJob?.cancel()
        uiState.update { cur ->
            val activeSheet = cur.shareSheetState
            if (activeSheet == null || activeSheet.docId != docId || cur.activeDoc?.id != docId) {
                cur
            } else {
                cur.copy(
                    shareSheetState = activeSheet.copy(
                        isCreatingLink = true,
                        errorMessage = null,
                    ),
                )
            }
        }
        if (uiState.value.shareSheetState?.isCreatingLink != true) return
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = try {
                    syncCoordinator.createPublicShareLink(docId)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Throwable) {
                    PublicShareActionResult.Failed(err.message ?: "Couldn't create Miniflux link.")
                }
                uiState.update { cur ->
                    val activeSheet = cur.shareSheetState
                    if (publicShareJob !== job ||
                        cur.activeDoc?.id != docId ||
                        activeSheet == null ||
                        activeSheet.docId != docId
                    ) {
                        cur
                    } else {
                        when (result) {
                            is PublicShareActionResult.Shared -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    publicShareUrl = result.url,
                                    isCreatingLink = false,
                                    errorMessage = null,
                                ),
                                pendingExternalShare = PendingExternalShareEvent(
                                    seq = ++externalShareSeq,
                                    title = activeSheet.title,
                                    url = result.url,
                                ),
                            )
                            PublicShareActionResult.Offline -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    isCreatingLink = false,
                                    errorMessage = "Connect to the internet to create a Miniflux link.",
                                ),
                            )
                            PublicShareActionResult.Unsupported -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    isCreatingLink = false,
                                    errorMessage = "Miniflux server requires v2.3.6+ for public share links.",
                                ),
                            )
                            PublicShareActionResult.Unauthorized -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    isCreatingLink = false,
                                    errorMessage = "Miniflux sign-in expired. Re-authenticate in Accounts.",
                                ),
                            )
                            is PublicShareActionResult.Failed -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    isCreatingLink = false,
                                    errorMessage = result.message.ifBlank { "Couldn't create Miniflux link." },
                                ),
                            )
                            PublicShareActionResult.Revoked -> cur.copy(
                                shareSheetState = activeSheet.copy(isCreatingLink = false),
                            )
                        }
                    }
                }
            } finally {
                if (publicShareJob === job) {
                    publicShareJob = null
                    uiState.update { cur ->
                        val activeSheet = cur.shareSheetState
                        if (activeSheet != null && activeSheet.isCreatingLink) {
                            cur.copy(shareSheetState = activeSheet.copy(isCreatingLink = false))
                        } else {
                            cur
                        }
                    }
                }
            }
        }
        publicShareJob = job
        job.start()
    }

    fun revokeActivePublicLink() {
        val sheet = uiState.value.shareSheetState ?: return
        if (sheet.isBusy || sheet.publicShareUrl == null) return
        val docId = sheet.docId
        if (uiState.value.activeDoc?.id != docId) return
        publicShareJob?.cancel()
        uiState.update { cur ->
            val activeSheet = cur.shareSheetState
            if (activeSheet == null || activeSheet.docId != docId || cur.activeDoc?.id != docId) {
                cur
            } else {
                cur.copy(
                    shareSheetState = activeSheet.copy(
                        isRevokingLink = true,
                        errorMessage = null,
                    ),
                )
            }
        }
        if (uiState.value.shareSheetState?.isRevokingLink != true) return
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = try {
                    syncCoordinator.revokePublicShareLink(docId)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Throwable) {
                    PublicShareActionResult.Failed(err.message ?: "Couldn't revoke Miniflux link.")
                }
                var revokedSucceeded = false
                uiState.update { cur ->
                    val activeSheet = cur.shareSheetState
                    if (publicShareJob !== job ||
                        cur.activeDoc?.id != docId ||
                        activeSheet == null ||
                        activeSheet.docId != docId
                    ) {
                        cur
                    } else {
                        when (result) {
                            PublicShareActionResult.Revoked -> {
                                revokedSucceeded = true
                                cur.copy(
                                    shareSheetState = activeSheet.copy(
                                        publicShareUrl = null,
                                        isRevokingLink = false,
                                        errorMessage = null,
                                    ),
                                )
                            }
                            PublicShareActionResult.Offline -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    isRevokingLink = false,
                                    errorMessage = "Connect to the internet to revoke this Miniflux link.",
                                ),
                            )
                            PublicShareActionResult.Unsupported -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    isRevokingLink = false,
                                    errorMessage = "Miniflux server requires v2.3.6+ for public share links.",
                                ),
                            )
                            PublicShareActionResult.Unauthorized -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    isRevokingLink = false,
                                    errorMessage = "Miniflux sign-in expired. Re-authenticate in Accounts.",
                                ),
                            )
                            is PublicShareActionResult.Failed -> cur.copy(
                                shareSheetState = activeSheet.copy(
                                    isRevokingLink = false,
                                    errorMessage = result.message.ifBlank { "Couldn't revoke Miniflux link." },
                                ),
                            )
                            is PublicShareActionResult.Shared -> cur.copy(
                                shareSheetState = activeSheet.copy(isRevokingLink = false),
                            )
                        }
                    }
                }
                if (revokedSucceeded) {
                    showReaderToast("Miniflux link revoked")
                }
            } finally {
                if (publicShareJob === job) {
                    publicShareJob = null
                    uiState.update { cur ->
                        val activeSheet = cur.shareSheetState
                        if (activeSheet != null && activeSheet.isRevokingLink) {
                            cur.copy(shareSheetState = activeSheet.copy(isRevokingLink = false))
                        } else {
                            cur
                        }
                    }
                }
            }
        }
        publicShareJob = job
        job.start()
    }

    fun consumePendingExternalShare(seq: Long, launched: Boolean) {
        var dismissedSheet = false
        uiState.update { cur ->
            if (cur.pendingExternalShare?.seq != seq) {
                cur
            } else {
                val sheet = cur.shareSheetState
                when {
                    launched && sheet != null -> {
                        dismissedSheet = true
                        cur.copy(
                            pendingExternalShare = null,
                            shareSheetState = null,
                        )
                    }
                    !launched && sheet != null -> cur.copy(
                        pendingExternalShare = null,
                        shareSheetState = sheet.copy(
                            errorMessage = if (sheet.publicShareUrl != null) {
                                "No share app found. Use Copy Miniflux Link."
                            } else {
                                "No share app found on this device."
                            },
                        ),
                    )
                    else -> cur.copy(pendingExternalShare = null)
                }
            }
        }
        if (dismissedSheet) {
            sessionController.notifyReaderVisibilityChanged(uiState.value)
        }
    }

    fun onPublicShareLinkCopied() {
        publicShareJob?.cancel()
        publicShareJob = null
        uiState.update { cur ->
            if (cur.shareSheetState == null && cur.pendingExternalShare == null) {
                cur
            } else {
                cur.copy(
                    shareSheetState = null,
                    pendingExternalShare = null,
                )
            }
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        showReaderToast("Miniflux link copied")
    }

    fun saveLinkUrlToLater(rawUrl: String) {
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER)
        val laterAccount = laterAccountId?.let(accountStore::accountFor)
        if (laterAccount == null) {
            uiState.update { it.copy(selectedLinkUrl = null) }
            sessionController.notifyReaderVisibilityChanged(uiState.value)
            showReaderToast(ReaderViewModel.UNCONFIGURED_LATER_TOAST)
            return
        }
        val laterCaps = backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER)
        if (!laterCaps.supportsSaveUrl) {
            uiState.update { it.copy(selectedLinkUrl = null) }
            sessionController.notifyReaderVisibilityChanged(uiState.value)
            showReaderToast("${laterAccount.provider.displayName} does not support saving URLs.")
            return
        }
        val normalized = resolveExternalHttpUrl(rawUrl)
        if (normalized == null) {
            uiState.update { it.copy(selectedLinkUrl = null) }
            sessionController.notifyReaderVisibilityChanged(uiState.value)
            return
        }
        uiState.update { it.copy(selectedLinkUrl = null) }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        showReaderToast("Saved")
        (appScope ?: scope).launch {
            syncCoordinator.saveExternalUrlToLater(normalized)
        }
    }

    fun requestConfirmAction(action: ConfirmAction? = null) {
        val doc = uiState.value.activeDoc ?: return
        if ((doc.isDoneBook && action == ConfirmAction.FINISH_BOOK) ||
            (!doc.isDoneBook && action == ConfirmAction.READ_BOOK_AGAIN)
        ) {
            return
        }
        val resolved = action ?: defaultConfirmActionFor(doc)
        if (resolved == ConfirmAction.NONE) return
        uiState.update {
            it.clearReaderOverlays(
                showOverlay = it.showOverlay,
                confirmAction = resolved,
            )
        }
    }

    fun cancelConfirmAction() {
        uiState.update { it.copy(confirmAction = ConfirmAction.NONE) }
        onOverlayDismissed()
    }

    fun confirmPendingAction() {
        val state = uiState.value
        val doc = state.activeDoc ?: return
        val action = state.confirmAction.takeIf { it != ConfirmAction.NONE } ?: defaultConfirmActionFor(doc)
        if (action == ConfirmAction.NONE ||
            (action == ConfirmAction.FINISH_BOOK && doc.isDoneBook) ||
            (action == ConfirmAction.READ_BOOK_AGAIN && !doc.isDoneBook)
        ) {
            return
        }
        if (action == ConfirmAction.READ_BOOK_AGAIN) {
            restartActiveFinishedBook(doc)
            return
        }
        if (action == ConfirmAction.FINISH_BOOK && preferences.lastReadBookIdFlow.value == doc.id) {
            preferences.setLastReadBookId(null)
        } else if (action == ConfirmAction.ARCHIVE_ARTICLE &&
            preferences.lastReadLaterArticleIdFlow.value == doc.id
        ) {
            preferences.setLastReadLaterArticleId(null)
        }
        cancelReaderJobsAndCaches()
        resetReaderToHomeState { homeState ->
            when (action) {
                ConfirmAction.FINISH_BOOK -> {
                    val updatedBooks = homeState.books.map { existing ->
                        if (existing.id == doc.id) {
                            existing.copy(
                                location = DocumentLocations.ARCHIVE,
                                shelf = BookStatus.FINISHED.mcpShelf,
                                readingProgress = 1f,
                            )
                        } else {
                            existing
                        }
                    }
                    homeState.copy(lastReadBookId = preferences.lastReadBookIdFlow.value)
                        .withOrganizedBooks(updatedBooks)
                }

                ConfirmAction.ARCHIVE_ARTICLE -> {
                    val updatedLater = homeState.laterArticles.filterNot { it.id == doc.id }
                    val nextLastReadLaterId = preferences.lastReadLaterArticleIdFlow.value
                    val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
                        laterArticles = updatedLater,
                        lastReadLaterArticleId = nextLastReadLaterId,
                    )
                    val orderedLater = HomePaginationHelper.orderLaterArticles(updatedLater, nextContinueLater)
                    val articlePageSize = homeState.laterArticlesPerPage.coerceAtLeast(HomePaginationHelper.MIN_ARTICLES_PER_PAGE)
                    homeState.copy(
                        laterArticles = orderedLater,
                        lastReadLaterArticleId = nextLastReadLaterId,
                        continueReadingLaterArticle = nextContinueLater,
                        laterPage = HomePaginationHelper.clampPage(
                            page = homeState.laterPage,
                            itemCount = orderedLater.size,
                            pageSize = articlePageSize,
                        ),
                    )
                }

                else -> homeState
            }
        }

        scope.launch {
            when (action) {
                ConfirmAction.ARCHIVE_ARTICLE -> syncCoordinator.archiveArticle(doc.id)
                ConfirmAction.MOVE_TO_LATER -> syncCoordinator.moveArticleToLater(doc.id)
                ConfirmAction.FINISH_BOOK -> syncCoordinator.markBookFinished(doc.id)
                ConfirmAction.READ_BOOK_AGAIN,
                ConfirmAction.NONE,
                -> Unit
            }
            refreshStorageStatsIfSettingsOpen()
        }
    }

    fun restartActiveFinishedBook(doc: ReaderDocumentEntity) {
        val wasPaginating = paginationNavigator.cancelPaginateJobAndClearKey()
        sessionController.cancelTimersAndPace()
        sessionController.clearDirtyProgress(doc.id)
        paginationNavigator.anchoredCharOffset = 0
        preferences.setLastReadBookId(doc.id)
        val now = nowMs()
        val restartedDoc = doc.copy(
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            readingProgress = 0f,
            lastReadAtMs = now,
            sortTimestampMs = maxOf(now, doc.addedAtMs),
        )
        uiState.update { cur ->
            if (cur.activeDoc?.id != doc.id) {
                cur
            } else {
                resolveReaderModes(
                    cur.clearReaderOverlays(clearFootnoteReturnAnchor = true).copy(
                        activeDoc = restartedDoc,
                        lastReadBookId = doc.id,
                        currentReaderPage = 0,
                        anchoredProgress = 0f,
                    ).withOrganizedBooks(),
                )
            }
        }
        val updatedState = uiState.value
        if (wasPaginating || updatedState.paginatedDocument == null) {
            paginationNavigator.repaginateLastViewportIfOpen()
        }
        sessionController.ensureBookSessionActive(updatedState)
        val paginated = updatedState.paginatedDocument
        if (paginated != null && updatedState.activeDoc?.id == doc.id) {
            sessionController.onPaginationDisplayed(
                parsedDocId = doc.id,
                activeDoc = updatedState.activeDoc,
                resolvedPage = 0,
                spreadChars = paginationNavigator.spreadCharCount(paginated, 0, updatedState.isEffectiveDualPane),
                state = updatedState,
            )
        } else {
            sessionController.notifyReaderVisibilityChanged(updatedState)
        }
        scope.launch {
            syncCoordinator.restartFinishedBook(doc.id)
        }
    }

    fun toggleActiveDocumentFavorite() {
        val doc = uiState.value.activeDoc ?: return
        val nextFavorite = favoriteMutationQueue.enqueueToggle(doc) { docId, latestDoc ->
            uiState.update { cur ->
                val active = cur.activeDoc
                if (active == null || active.id != docId) {
                    cur
                } else {
                    cur.copy(activeDoc = mergeLoadedActiveDoc(active, latestDoc))
                }
            }
        }
        uiState.update { cur ->
            val active = cur.activeDoc
            if (active == null || active.id != doc.id) {
                cur
            } else {
                cur.copy(
                    activeDoc = active.copy(isFavorite = nextFavorite),
                )
            }
        }
    }

    fun saveActiveFeedArticleToLater() {
        val doc = uiState.value.activeDoc ?: return
        if (!doc.isFeed) return
        when (val plan = resolveFeedToLaterPlan(doc, accountStore, backendRegistry)) {
            FeedToLaterPlan.UnconfiguredLater -> {
                uiState.update { it.clearReaderOverlays() }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                showReaderToast(ReaderViewModel.UNCONFIGURED_LATER_TOAST)
            }
            is FeedToLaterPlan.SameAccountInPlace -> {
                feedAutoFullTextJob?.cancel()
                feedAutoFullTextJob = null
                preferences.setLastReadLaterArticleId(doc.id)
                val sessionSeen = feedSeenController.removeFromSessionSeen(doc.id, alsoUnsuppress = false)
                uiState.update { cur ->
                    if (cur.activeDoc?.id != doc.id) {
                        cur.copy(
                            sessionSeenIds = sessionSeen,
                            lastReadLaterArticleId = doc.id,
                        )
                    } else {
                        val updatedDoc = doc.copy(
                            tabSlot = TabSlot.LATER.name,
                            providerId = plan.laterAccount.provider.id,
                            accountId = plan.laterAccount.id.value,
                            location = DocumentLocations.LATER,
                            isSeen = true,
                        )
                        resolveReaderModes(
                            withFeedAutoFullTextFlags(
                                state = cur.clearReaderOverlays().copy(
                                    activeDoc = updatedDoc,
                                    lastReadLaterArticleId = doc.id,
                                    sessionSeenIds = sessionSeen,
                                ),
                                doc = updatedDoc,
                                clearUpdating = true,
                            ),
                        )
                    }
                }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                showReaderToast("Saved")
                (appScope ?: scope).launch {
                    syncCoordinator.moveArticleToLater(doc.id)
                }
            }
            is FeedToLaterPlan.UnsupportedSaveUrl -> {
                uiState.update { it.clearReaderOverlays() }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                showReaderToast("${plan.providerDisplayName} does not support saving URLs.")
            }
            FeedToLaterPlan.MissingSourceUrl -> {
                uiState.update { it.clearReaderOverlays() }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                showReaderToast("No article URL available to save.")
            }
            is FeedToLaterPlan.SaveExternalUrl -> {
                val sessionSeen = if (!doc.isSeen) {
                    feedSeenController.markSingleArticleSeenOnOpen(doc.id)
                } else {
                    feedSeenController.sessionSeenIdsFlow.value
                }
                uiState.update { cur ->
                    if (cur.activeDoc?.id != doc.id) {
                        cur.copy(sessionSeenIds = sessionSeen)
                    } else {
                        val updatedDoc = cur.activeDoc.copy(
                            isSeen = true,
                            isSavedToLater = true,
                        )
                        cur.clearReaderOverlays().copy(
                            activeDoc = updatedDoc,
                            sessionSeenIds = sessionSeen,
                        )
                    }
                }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                showReaderToast("Saved")
                (appScope ?: scope).launch {
                    withContext(ioDispatcher) {
                        documentDao.updateSavedToLater(doc.id, true)
                    }
                    syncCoordinator.saveExternalUrlToLater(plan.targetUrl, sourceDoc = doc)
                }
            }
        }
    }

    fun fetchFullArticleForActiveDoc() {
        val doc = uiState.value.activeDoc ?: return
        if (doc.isBook || uiState.value.isFetchingFullArticle) return
        val isExcerpt = doc.isFeed && !doc.isFullTextFetched
        if (!isNetworkOnline()) {
            showReaderToast(
                if (isExcerpt) {
                    "Offline — showing saved feed excerpt"
                } else {
                    "Offline — showing saved article"
                },
            )
            return
        }
        fetchFullArticleJob?.cancel()
        fetchFullArticleJob = scope.launch {
            uiState.update { it.copy(isFetchingFullArticle = true) }
            showReaderToast("Fetching full article…")
            try {
                val updatedEntity = try {
                    syncCoordinator.fetchAndStoreFullArticle(doc.id)
                } catch (err: CancellationException) {
                    throw err
                } catch (_: Throwable) {
                    null
                }
                if (updatedEntity != null && uiState.value.activeDoc?.id == doc.id) {
                    val parsed = try {
                        downloadManager.loadParsedDocument(
                            doc = updatedEntity,
                            readingCharsPerMinute = preferences.readingCharsPerMinute(updatedEntity.footerItemType()),
                        )
                    } catch (err: CancellationException) {
                        throw err
                    } catch (_: Throwable) {
                        null
                    }
                    if (parsed != null && uiState.value.activeDoc?.id == doc.id) {
                        pageLayoutEngine.evictDocument(doc.id)
                        paginationNavigator.invalidatePaginationKey()
                        paginationNavigator.anchoredCharOffset = 0
                        uiState.update { cur ->
                            if (cur.activeDoc?.id != doc.id) {
                                cur
                            } else {
                                val merged = mergeLoadedActiveDoc(cur.activeDoc, updatedEntity)
                                withFeedAutoFullTextFlags(
                                    state = cur.copy(
                                        activeDoc = merged,
                                        parsedDocument = parsed,
                                        anchoredProgress = 0f,
                                        currentReaderPage = 0,
                                        isFetchingFullArticle = false,
                                        activeFootnoteId = null,
                                        activeFootnotePage = 0,
                                        activeFootnoteTotalPages = 1,
                                        activeTableBlockIndex = null,
                                        activeTableColPage = 0,
                                        activeTableTotalColPages = 1,
                                        activeTableRowPage = 0,
                                        activeTableTotalRowPages = 1,
                                        activeTableTitle = null,
                                        activeImageBlockIndex = null,
                                        activeImageColPage = 0,
                                        activeImageTotalColPages = 1,
                                        activeImageRowPage = 0,
                                        activeImageTotalRowPages = 1,
                                        activeImageTitle = null,
                                        activeImageAlt = null,
                                        footnoteReturnAnchor = null,
                                    ),
                                    doc = merged,
                                )
                            }
                        }
                        paginationNavigator.repaginateLastViewportIfOpen()
                        showReaderToast("Full article loaded")
                    } else if (uiState.value.activeDoc?.id == doc.id) {
                        showReaderToast(
                            if (isExcerpt) {
                                "Full article unavailable — keeping feed copy"
                            } else {
                                "Full article unavailable — keeping saved copy"
                            },
                        )
                    }
                } else if (uiState.value.activeDoc?.id == doc.id) {
                    showReaderToast(
                        if (isExcerpt) {
                            "Full article unavailable — keeping feed copy"
                        } else {
                            "Full article unavailable — keeping saved copy"
                        },
                    )
                }
            } finally {
                uiState.update { it.copy(isFetchingFullArticle = false) }
            }
        }
    }

    fun setActiveFeedAutoFullText(enabled: Boolean) {
        val state = uiState.value
        val doc = state.activeDoc ?: return
        if (doc.isBook ||
            !doc.isFeed ||
            doc.feedId.isNullOrBlank() ||
            !state.canToggleFeedAutoFullText ||
            state.isUpdatingFeedAutoFullText ||
            feedAutoFullTextJob?.isActive == true
        ) {
            return
        }
        if (!isNetworkOnline()) {
            showReaderToast("Offline — connect to update source setting")
            return
        }
        uiState.update { cur ->
            if (cur.activeDoc?.id != doc.id || !cur.canToggleFeedAutoFullText) {
                cur
            } else {
                cur.copy(isUpdatingFeedAutoFullText = true)
            }
        }
        if (!uiState.value.isUpdatingFeedAutoFullText) return
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val confirmed = try {
                    syncCoordinator.setFeedAutoFullText(doc.id, enabled)
                } catch (err: CancellationException) {
                    throw err
                } catch (_: Throwable) {
                    null
                }
                val currentStateNow = uiState.value
                val activeDocNow = currentStateNow.activeDoc
                if (feedAutoFullTextJob !== job ||
                    activeDocNow?.id != doc.id ||
                    !activeDocNow.isFeed ||
                    !currentStateNow.canToggleFeedAutoFullText
                ) {
                    return@launch
                }
                if (confirmed != null) {
                    uiState.update { cur ->
                        if (feedAutoFullTextJob !== job || cur.activeDoc?.id != doc.id) {
                            cur
                        } else {
                            cur.copy(
                                isActiveFeedAutoFullText = confirmed,
                                isUpdatingFeedAutoFullText = false,
                            )
                        }
                    }
                    val sourceLabel = activeDocNow.sourceName.ifBlank { "this source" }
                    if (confirmed && !activeDocNow.isFullTextFetched) {
                        if (!uiState.value.isFetchingFullArticle) {
                            fetchFullArticleForActiveDoc()
                        } else {
                            showReaderToast("Auto full text on for $sourceLabel")
                        }
                    } else if (confirmed) {
                        showReaderToast("Auto full text on for $sourceLabel")
                    } else {
                        showReaderToast("Auto full text off for $sourceLabel")
                    }
                } else {
                    showReaderToast("Couldn't update source setting")
                }
            } finally {
                if (feedAutoFullTextJob === job) {
                    feedAutoFullTextJob = null
                    uiState.update { cur ->
                        if (cur.isUpdatingFeedAutoFullText) {
                            cur.copy(isUpdatingFeedAutoFullText = false)
                        } else {
                            cur
                        }
                    }
                }
            }
        }
        feedAutoFullTextJob = job
        job.start()
    }

    fun withFeedAutoFullTextFlags(
        state: ReaderUiState,
        doc: ReaderDocumentEntity? = state.activeDoc,
        clearUpdating: Boolean = false,
    ): ReaderUiState {
        val (canToggle, isEnabled) = if (
            doc != null &&
            !doc.isBook &&
            doc.isFeed &&
            !doc.feedId.isNullOrBlank() &&
            state.capabilitiesFor(doc.resolvedTabSlot).supportsPerFeedAutoFullText
        ) {
            true to (syncCoordinator.isFeedAutoFullTextEnabled(doc) == true)
        } else {
            false to false
        }
        return state.copy(
            canToggleFeedAutoFullText = canToggle,
            isActiveFeedAutoFullText = isEnabled,
            isUpdatingFeedAutoFullText = if (clearUpdating || !canToggle) false else state.isUpdatingFeedAutoFullText,
        )
    }

    fun markActiveFeedArticleUnseen() {
        val doc = uiState.value.activeDoc ?: return
        if (!doc.isFeed) return
        cancelReaderJobsAndCaches()
        sessionController.onFeedArticleMarkedUnseen()
        val sessionSeen = feedSeenController.markSingleArticleUnseen(
            docId = doc.id,
            flushImmediately = true,
        )
        resetReaderToHomeState { it.copy(sessionSeenIds = sessionSeen) }
    }

    private fun defaultConfirmActionFor(doc: ReaderDocumentEntity): ConfirmAction = when {
        doc.isDoneBook -> ConfirmAction.READ_BOOK_AGAIN
        doc.isBook -> ConfirmAction.FINISH_BOOK
        doc.isArchived -> ConfirmAction.MOVE_TO_LATER
        else -> ConfirmAction.ARCHIVE_ARTICLE
    }
}
