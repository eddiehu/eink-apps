package com.epod.reader.ui.home

import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncCoordinator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.state.FeedToLaterPlan
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.resolveFeedToLaterPlan

/**
 * Handles optimistic Home Feed and Saved/Archive article mutations (seen toggles, save-to-later,
 * archive/unarchive sequencing, favorites, and deletion eviction).
 */
internal class HomeArticleMutationDelegate(
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope?,
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
    private val preferences: AppPreferences,
    private val documentDao: ReaderDocumentDao,
    private val syncCoordinator: SyncCoordinator,
    private val feedSeenController: FeedSeenController,
    private val favoriteMutationQueue: FavoriteMutationQueue,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val mergeLoadedActiveDoc: (ReaderDocumentEntity?, ReaderDocumentEntity) -> ReaderDocumentEntity,
    private val removeLaterArticleFromDeferredSnapshot: (String) -> Unit,
    private val showHomeToast: (String, Long) -> Unit,
    private val dismissHomeToast: () -> Unit,
    private val refreshStorageStatsIfSettingsOpen: () -> Unit,
) {
    private val laterArchiveJobLock = Any()
    private val pendingLaterArchiveJobs = mutableMapOf<String, Job>()

    fun cancelLaterArchiveJobs() {
        val jobsToCancel = synchronized(laterArchiveJobLock) {
            pendingLaterArchiveJobs.values.toList().also { pendingLaterArchiveJobs.clear() }
        }
        jobsToCancel.forEach { it.cancel() }
    }

    fun evictDeletedLaterArticleFromUiState(docId: String) {
        if (preferences.lastReadLaterArticleIdFlow.value == docId) {
            preferences.setLastReadLaterArticleId(null)
        }
        removeLaterArticleFromDeferredSnapshot(docId)
        uiState.update { cur ->
            val updatedLater = cur.laterArticles.filterNot { it.id == docId }
            val updatedArchive = cur.archiveArticles.filterNot { it.id == docId }
            val nextLastReadLaterId = if (cur.lastReadLaterArticleId == docId) null else cur.lastReadLaterArticleId
            val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
                laterArticles = updatedLater,
                lastReadLaterArticleId = nextLastReadLaterId,
            )
            val orderedLater = HomePaginationHelper.orderLaterArticles(updatedLater, nextContinueLater)
            val articlePageSize = cur.laterArticlesPerPage.coerceAtLeast(HomePaginationHelper.MIN_ARTICLES_PER_PAGE)
            cur.copy(
                laterArticles = orderedLater,
                archiveArticles = updatedArchive,
                activeDownloads = cur.activeDownloads - docId,
                lastReadLaterArticleId = nextLastReadLaterId,
                continueReadingLaterArticle = nextContinueLater,
                laterPage = HomePaginationHelper.clampPage(cur.laterPage, orderedLater.size, articlePageSize),
                archivePage = HomePaginationHelper.clampPage(cur.archivePage, updatedArchive.size, articlePageSize),
            )
        }
    }

    fun toggleFeedArticleSeen(doc: ReaderDocumentEntity) {
        if (!doc.isFeed) return
        if (accountStore.bindingFor(TabSlot.FEED) == null) return
        dismissHomeToast()
        val curState = uiState.value
        val currentDoc = curState.feedUnseenArticles.firstOrNull { it.id == doc.id }
            ?: curState.feedSeenArticles.firstOrNull { it.id == doc.id }
            ?: return
        val currentlySeen = currentDoc.isSeen || currentDoc.id in curState.sessionSeenIds
        if (!currentlySeen) {
            val sessionSeen = feedSeenController.markSingleArticleSeen(currentDoc.id)
            uiState.update { it.copy(sessionSeenIds = sessionSeen) }
            showHomeToast("Marked read", ReaderViewModel.HOME_TOAST_DURATION_MS)
        } else {
            val sessionSeen = feedSeenController.markSingleArticleUnseen(
                docId = currentDoc.id,
                flushImmediately = false,
            )
            uiState.update { cur ->
                val unseenCopy = currentDoc.copy(isSeen = false, readingProgress = 0f)
                val updatedUnseen = if (cur.feedUnseenArticles.any { it.id == currentDoc.id }) {
                    cur.feedUnseenArticles.map {
                        if (it.id == currentDoc.id) it.copy(isSeen = false, readingProgress = 0f) else it
                    }
                } else {
                    (cur.feedUnseenArticles + unseenCopy)
                        .sortedWith(FeedDirectoryOrganizer.unreadComparator(cur.feedSortOrder))
                }
                val updatedSeen = cur.feedSeenArticles.filterNot { it.id == currentDoc.id }
                val feedPageSize = cur.feedArticlesPerPage.coerceAtLeast(HomePaginationHelper.MIN_ARTICLES_PER_PAGE)
                cur.copy(
                    feedUnseenArticles = updatedUnseen,
                    feedSeenArticles = updatedSeen,
                    sessionSeenIds = sessionSeen,
                    feedUnseenPage = HomePaginationHelper.clampPage(cur.feedUnseenPage, updatedUnseen.size, feedPageSize),
                    feedSeenPage = HomePaginationHelper.clampPage(cur.feedSeenPage, updatedSeen.size, feedPageSize),
                )
            }
            showHomeToast("Marked unread", ReaderViewModel.HOME_TOAST_DURATION_MS)
        }
    }

    fun saveFeedArticleToLater(doc: ReaderDocumentEntity) {
        if (!doc.isFeed) return
        dismissHomeToast()
        val curState = uiState.value
        val currentDoc = curState.feedUnseenArticles.firstOrNull { it.id == doc.id }
            ?: curState.feedSeenArticles.firstOrNull { it.id == doc.id }
            ?: return
        when (val plan = resolveFeedToLaterPlan(currentDoc, accountStore, backendRegistry)) {
            FeedToLaterPlan.UnconfiguredLater -> {
                showHomeToast(ReaderViewModel.UNCONFIGURED_LATER_TOAST, ReaderViewModel.READER_TOAST_DURATION_MS)
            }
            is FeedToLaterPlan.SameAccountInPlace -> {
                val sessionSeen = feedSeenController.removeFromSessionSeen(currentDoc.id, alsoUnsuppress = true)
                uiState.update { cur ->
                    val updatedUnseen = cur.feedUnseenArticles.filterNot { it.id == currentDoc.id }
                    val updatedSeen = cur.feedSeenArticles.filterNot { it.id == currentDoc.id }
                    val feedPageSize = cur.feedArticlesPerPage.coerceAtLeast(HomePaginationHelper.MIN_ARTICLES_PER_PAGE)
                    cur.copy(
                        feedUnseenArticles = updatedUnseen,
                        feedSeenArticles = updatedSeen,
                        sessionSeenIds = sessionSeen,
                        feedUnseenPage = HomePaginationHelper.clampPage(cur.feedUnseenPage, updatedUnseen.size, feedPageSize),
                        feedSeenPage = HomePaginationHelper.clampPage(cur.feedSeenPage, updatedSeen.size, feedPageSize),
                    )
                }
                showHomeToast("Saved", ReaderViewModel.HOME_TOAST_DURATION_MS)
                (appScope ?: scope).launch {
                    syncCoordinator.moveArticleToLater(currentDoc.id)
                }
            }
            is FeedToLaterPlan.UnsupportedSaveUrl -> {
                showHomeToast(
                    "${plan.providerDisplayName} does not support saving URLs.",
                    ReaderViewModel.READER_TOAST_DURATION_MS,
                )
            }
            FeedToLaterPlan.MissingSourceUrl -> {
                showHomeToast("No article URL available to save.", ReaderViewModel.READER_TOAST_DURATION_MS)
            }
            is FeedToLaterPlan.SaveExternalUrl -> {
                val alreadySessionSeen = currentDoc.id in feedSeenController.sessionSeenIdsFlow.value
                val markedSessionSeen = if (!currentDoc.isSeen && !alreadySessionSeen) {
                    feedSeenController.markSingleArticleSeen(currentDoc.id)
                } else {
                    null
                }
                uiState.update { cur ->
                    cur.copy(
                        sessionSeenIds = markedSessionSeen ?: cur.sessionSeenIds,
                        feedUnseenArticles = cur.feedUnseenArticles.map { item ->
                            if (item.id == currentDoc.id) item.copy(isSavedToLater = true) else item
                        },
                        feedSeenArticles = cur.feedSeenArticles.map { item ->
                            if (item.id == currentDoc.id) item.copy(isSavedToLater = true) else item
                        },
                    )
                }
                showHomeToast("Saved", ReaderViewModel.HOME_TOAST_DURATION_MS)
                (appScope ?: scope).launch {
                    withContext(ioDispatcher) {
                        documentDao.updateSavedToLater(currentDoc.id, true)
                    }
                    syncCoordinator.saveExternalUrlToLater(plan.targetUrl, sourceDoc = currentDoc)
                }
            }
        }
    }

    fun toggleLaterArticleArchive(doc: ReaderDocumentEntity) {
        if (doc.isBook || doc.isFeed) return
        dismissHomeToast()
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return
        if (!backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER).supportsArchive) return

        val curState = uiState.value
        val currentDoc = curState.laterArticles.firstOrNull { it.id == doc.id }
            ?: curState.archiveArticles.firstOrNull { it.id == doc.id }
            ?: return
        val archive = !currentDoc.isArchived
        val now = nowMs()

        if (archive && preferences.lastReadLaterArticleIdFlow.value == currentDoc.id) {
            preferences.setLastReadLaterArticleId(null)
        }

        uiState.update { cur ->
            val nextLastReadLaterId = preferences.lastReadLaterArticleIdFlow.value
            val rawUpdatedLater = if (archive) {
                cur.laterArticles.filterNot { it.id == currentDoc.id }
            } else {
                val movedDoc = currentDoc.copy(
                    location = DocumentLocations.LATER,
                    sortTimestampMs = maxOf(now, currentDoc.addedAtMs),
                )
                cur.laterArticles.filterNot { it.id == currentDoc.id } + movedDoc
            }
            val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
                laterArticles = rawUpdatedLater,
                lastReadLaterArticleId = nextLastReadLaterId,
            )
            val orderedLater = HomePaginationHelper.orderLaterArticles(rawUpdatedLater, nextContinueLater)
            val updatedArchive = if (archive) {
                val archivedDoc = currentDoc.copy(
                    location = DocumentLocations.ARCHIVE,
                    readingProgress = 1f,
                    isSeen = true,
                    isDownloaded = false,
                    localContentPath = null,
                    lastReadAtMs = now,
                    sortTimestampMs = maxOf(now, currentDoc.addedAtMs),
                )
                (cur.archiveArticles.filterNot { it.id == currentDoc.id } + archivedDoc)
                    .sortedWith(
                        compareByDescending<ReaderDocumentEntity> { it.sortTimestampMs }
                            .thenBy { it.id },
                    )
            } else {
                cur.archiveArticles.filterNot { it.id == currentDoc.id }
            }
            val pageSize = cur.laterArticlesPerPage.coerceAtLeast(HomePaginationHelper.MIN_ARTICLES_PER_PAGE)
            cur.copy(
                laterArticles = orderedLater,
                archiveArticles = updatedArchive,
                lastReadLaterArticleId = nextLastReadLaterId,
                continueReadingLaterArticle = nextContinueLater,
                laterPage = HomePaginationHelper.clampPage(cur.laterPage, orderedLater.size, pageSize),
                archivePage = HomePaginationHelper.clampPage(cur.archivePage, updatedArchive.size, pageSize),
            )
        }
        showHomeToast(
            if (archive) "Archived" else "Moved to Saved",
            ReaderViewModel.HOME_TOAST_DURATION_MS,
        )

        val docId = currentDoc.id
        synchronized(laterArchiveJobLock) {
            val previousJob = pendingLaterArchiveJobs[docId]
            val nextJob = (appScope ?: scope).launch(start = CoroutineStart.LAZY) {
                previousJob?.join()
                if (archive) {
                    syncCoordinator.archiveArticle(docId)
                } else {
                    syncCoordinator.moveArticleToLater(docId)
                }
                refreshStorageStatsIfSettingsOpen()
            }
            pendingLaterArchiveJobs[docId] = nextJob
            nextJob.start()
            nextJob.invokeOnCompletion {
                synchronized(laterArchiveJobLock) {
                    if (pendingLaterArchiveJobs[docId] === nextJob) {
                        pendingLaterArchiveJobs.remove(docId)
                    }
                }
            }
        }
    }

    fun toggleLaterArticleFavorite(doc: ReaderDocumentEntity) {
        if (doc.isBook || doc.isFeed) return
        dismissHomeToast()
        val laterAccountId = accountStore.bindingFor(TabSlot.LATER) ?: return
        val laterAccount = accountStore.accountFor(laterAccountId) ?: return
        if (!backendRegistry.capabilitiesFor(laterAccount, TabSlot.LATER).supportsFavorites) return

        val curState = uiState.value
        val currentDoc = curState.laterArticles.firstOrNull { it.id == doc.id }
            ?: curState.archiveArticles.firstOrNull { it.id == doc.id }
            ?: return
        val nextFavorite = favoriteMutationQueue.enqueueToggle(currentDoc) { docId, latestDoc ->
            uiState.update { cur ->
                val updatedActive = cur.activeDoc?.let { active ->
                    if (active.id == docId) mergeLoadedActiveDoc(active, latestDoc) else active
                }
                val updatedLater = cur.laterArticles.map { existing ->
                    if (existing.id == docId) {
                        existing.copy(isFavorite = latestDoc.isFavorite, tagsJson = latestDoc.tagsJson)
                    } else {
                        existing
                    }
                }
                val updatedArchive = cur.archiveArticles.map { existing ->
                    if (existing.id == docId) {
                        existing.copy(isFavorite = latestDoc.isFavorite, tagsJson = latestDoc.tagsJson)
                    } else {
                        existing
                    }
                }
                val updatedContinue = if (cur.continueReadingLaterArticle?.id == docId) {
                    cur.continueReadingLaterArticle.copy(
                        isFavorite = latestDoc.isFavorite,
                        tagsJson = latestDoc.tagsJson,
                    )
                } else {
                    cur.continueReadingLaterArticle
                }
                cur.copy(
                    activeDoc = updatedActive,
                    laterArticles = updatedLater,
                    archiveArticles = updatedArchive,
                    continueReadingLaterArticle = updatedContinue,
                )
            }
        }
        uiState.update { cur ->
            cur.copy(
                laterArticles = cur.laterArticles.map { existing ->
                    if (existing.id == currentDoc.id) existing.copy(isFavorite = nextFavorite) else existing
                },
                archiveArticles = cur.archiveArticles.map { existing ->
                    if (existing.id == currentDoc.id) existing.copy(isFavorite = nextFavorite) else existing
                },
                continueReadingLaterArticle = cur.continueReadingLaterArticle?.let { cont ->
                    if (cont.id == currentDoc.id) cont.copy(isFavorite = nextFavorite) else cont
                },
            )
        }
        showHomeToast(
            if (nextFavorite) "Favorited" else "Removed from favorites",
            ReaderViewModel.HOME_TOAST_DURATION_MS,
        )
    }
}
