package com.epod.reader.ui.reader

import com.epod.reader.backends.model.BackendException
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.ui.home.FavoriteMutationQueue
import com.epod.reader.ui.home.FeedSeenController
import com.epod.reader.ui.home.HomePaginationHelper
import com.epod.reader.ui.home.withOrganizedBooks
import com.epod.reader.ui.state.AppRoute
import com.epod.reader.ui.state.LibrarySnapshot
import com.epod.reader.ui.state.ReaderUiState
import com.epod.reader.ui.state.footerItemType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns active reader document loading, retry, inline image reload, close-to-home state reset,
 * and cancellation of active document jobs and caches.
 */
internal class ReaderDocumentSessionLoader(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val documentDao: ReaderDocumentDao,
    private val syncCoordinator: SyncCoordinator,
    private val downloadManager: ContentDownloadManager,
    private val pageLayoutEngine: PageLayoutEngine,
    private val sessionTracker: ReadingSessionTracker,
    private val sessionController: ReaderSessionController,
    private val feedSeenController: FeedSeenController,
    private val favoriteMutationQueue: FavoriteMutationQueue,
    private val ioDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val isNetworkOnline: () -> Boolean,
    private val consumeDeferredLibrarySnapshot: () -> LibrarySnapshot?,
    private val applyLibrarySnapshot: (ReaderUiState, LibrarySnapshot, ReaderDocumentEntity?) -> ReaderUiState,
    private val resolveReaderModes: (ReaderUiState) -> ReaderUiState,
    private val evictDeletedBookFromUiState: (String) -> Unit,
    private val evictDeletedLaterArticleFromUiState: (String) -> Unit,
    private val cancelActiveBookXRayJobs: () -> Unit,
    private val withFeedAutoFullTextFlags: (ReaderUiState, ReaderDocumentEntity?, Boolean) -> ReaderUiState,
    private val cancelDocumentActionJobs: () -> Unit,
    private val cancelAndResetPaginationForNewDocument: () -> Unit,
    private val getAnchoredCharOffset: () -> Int?,
    private val repaginateLastViewportIfOpen: () -> Unit,
    private val resetRemoteProgressForNewDocument: (String) -> Unit,
    private val cancelAndClearRemoteProgress: () -> Unit,
    private val checkActiveBookRemoteProgress: (Boolean) -> Unit,
) {
    private var loadDocumentJob: Job? = null
    private var reloadImagesJob: Job? = null
    private var activeImageDownloadDocId: String? = null
    private val activeImageDownloadTokens = LinkedHashSet<Long>()
    private var nextImageDownloadToken: Long = 0L

    private fun beginImageDownload(docId: String): Long {
        if (activeImageDownloadDocId != docId) {
            activeImageDownloadTokens.clear()
            activeImageDownloadDocId = docId
        }
        val token = ++nextImageDownloadToken
        activeImageDownloadTokens.add(token)
        uiState.update { cur ->
            if (cur.activeDoc?.id != docId || cur.isDownloadingImages) {
                cur
            } else {
                cur.copy(isDownloadingImages = true)
            }
        }
        return token
    }

    private fun tryConsumeLastImageDownloadToken(docId: String, token: Long): Boolean {
        if (activeImageDownloadDocId != docId) return false
        activeImageDownloadTokens.remove(token)
        if (activeImageDownloadTokens.isEmpty()) {
            activeImageDownloadDocId = null
            return true
        }
        return false
    }

    private fun endImageDownload(docId: String, token: Long) {
        if (tryConsumeLastImageDownloadToken(docId, token)) {
            uiState.update { cur ->
                if (cur.activeDoc?.id != docId || !cur.isDownloadingImages) {
                    cur
                } else {
                    cur.copy(isDownloadingImages = false)
                }
            }
        }
    }

    private fun clearImageDownloadTokens() {
        activeImageDownloadDocId = null
        activeImageDownloadTokens.clear()
    }

    fun openDocument(doc: ReaderDocumentEntity) {
        loadDocumentJob?.cancel()
        reloadImagesJob?.cancel()
        cancelAndResetPaginationForNewDocument()
        cancelDocumentActionJobs()
        resetRemoteProgressForNewDocument(doc.id)
        cancelActiveBookXRayJobs()
        clearImageDownloadTokens()

        val prevState = uiState.value
        sessionController.onDocumentOpened(
            doc = doc,
            previousDoc = prevState.activeDoc,
            wasInDocumentSession = prevState.route.isDocumentSessionRoute(),
            previousAnchoredProgress = prevState.anchoredProgress,
        )
        pageLayoutEngine.evictExcept(doc.id)

        val sessionSeen = if (doc.isFeed && !doc.isSeen) {
            feedSeenController.markSingleArticleSeenOnOpen(doc.id)
        } else {
            feedSeenController.sessionSeenIdsFlow.value
        }

        val isActiveBook = doc.isBook && !doc.isDoneBook
        val isActiveLater = doc.isActiveLaterArticle
        if (isActiveBook) {
            preferences.setLastReadBookId(doc.id)
        } else if (isActiveLater) {
            preferences.setLastReadLaterArticleId(doc.id)
        }

        val initialActiveDoc = mergeLoadedActiveDoc(null, doc)
        uiState.update {
            val nextContinueLater = if (isActiveLater) {
                HomePaginationHelper.resolveContinueReadingLaterArticle(it.laterArticles, doc.id)
            } else {
                it.continueReadingLaterArticle
            }
            val nextLaterArticles = if (isActiveLater) {
                HomePaginationHelper.orderLaterArticles(it.laterArticles, nextContinueLater)
            } else {
                it.laterArticles
            }
            val updated = withFeedAutoFullTextFlags(
                it.clearReaderOverlays(clearFootnoteReturnAnchor = true).copy(
                    route = AppRoute.Reader(doc.id),
                    activeDoc = initialActiveDoc,
                    homeToastMessage = null,
                    lastReadBookId = if (isActiveBook) doc.id else it.lastReadBookId,
                    lastReadLaterArticleId = if (isActiveLater) doc.id else it.lastReadLaterArticleId,
                    laterArticles = nextLaterArticles,
                    continueReadingLaterArticle = nextContinueLater,
                    isDownloadingDocument = !initialActiveDoc.isDownloaded,
                    isDownloadingImages = false,
                    isLoadingDocument = true,
                    documentLoadError = null,
                    parsedDocument = null,
                    paginatedDocument = null,
                    currentReaderPage = 0,
                    anchoredProgress = initialActiveDoc.readingProgress.coerceIn(0f, 1f),
                    tocPage = 0,
                    sessionSeenIds = sessionSeen,
                    xrayState = it.xrayState.withoutActiveBookTransientState(),
                ),
                initialActiveDoc,
                true,
            )
            val organized = if (isActiveBook) updated.withOrganizedBooks() else updated
            resolveReaderModes(organized)
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)

        if (doc.isBook && !doc.isDoneBook) {
            checkActiveBookRemoteProgress(true)
        }

        loadDocumentJob = scope.launch {
            try {
                val (freshDoc, hasLocal) = withContext(ioDispatcher) {
                    val loaded = documentDao.getById(doc.id) ?: doc
                    loaded to downloadManager.hasValidLocalContent(loaded)
                }
                val readyDoc = if (hasLocal) {
                    uiState.update { cur ->
                        if (cur.activeDoc?.id != doc.id) {
                            cur
                        } else {
                            val merged = mergeLoadedActiveDoc(cur.activeDoc, freshDoc)
                            withFeedAutoFullTextFlags(
                                cur.copy(
                                    activeDoc = merged,
                                    isDownloadingDocument = false,
                                ),
                                merged,
                                false,
                            )
                        }
                    }
                    freshDoc
                } else {
                    uiState.update { cur ->
                        if (cur.activeDoc?.id != doc.id) {
                            cur
                        } else {
                            val merged = mergeLoadedActiveDoc(cur.activeDoc, freshDoc)
                            withFeedAutoFullTextFlags(
                                cur.copy(
                                    activeDoc = merged,
                                    isDownloadingDocument = true,
                                ),
                                merged,
                                false,
                            )
                        }
                    }
                    val downloaded = syncCoordinator.downloadDocumentNow(
                        docId = doc.id,
                        downloadInlineImages = false,
                    )
                        ?: throw IllegalStateException("Download failed for ${freshDoc.title}")
                    uiState.update { cur ->
                        if (cur.activeDoc?.id != doc.id) {
                            cur
                        } else {
                            val merged = mergeLoadedActiveDoc(cur.activeDoc, downloaded)
                            withFeedAutoFullTextFlags(
                                cur.copy(
                                    activeDoc = merged,
                                    isDownloadingDocument = false,
                                ),
                                merged,
                                false,
                            )
                        }
                    }
                    downloaded
                }

                val parsed = downloadManager.loadParsedDocument(
                    doc = readyDoc,
                    readingCharsPerMinute = preferences.readingCharsPerMinute(readyDoc.footerItemType()),
                )
                val latestEntity = withContext(ioDispatcher) { documentDao.getById(doc.id) ?: readyDoc }
                uiState.update { cur ->
                    if (cur.activeDoc?.id != doc.id) {
                        cur
                    } else {
                        val merged = mergeLoadedActiveDoc(cur.activeDoc, latestEntity)
                        withFeedAutoFullTextFlags(
                            cur.copy(
                                activeDoc = merged,
                                parsedDocument = parsed,
                                isDownloadingDocument = false,
                                isLoadingDocument = false,
                                documentLoadError = null,
                            ),
                            merged,
                            false,
                        )
                    }
                }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                repaginateLastViewportIfOpen()

                if (!latestEntity.isBook) {
                    val backfilledSourceUrl = if (latestEntity.sourceUrl.isNullOrBlank()) {
                        try {
                            downloadManager.backfillMissingSourceUrl(latestEntity)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                    } else {
                        null
                    }
                    val entityForImageBackfill = if (latestEntity.sourceUrl.isNullOrBlank() && backfilledSourceUrl != null) {
                        latestEntity.copy(sourceUrl = backfilledSourceUrl)
                    } else {
                        latestEntity
                    }
                    val hasUncachedRetryableImages = parsed.blocks.any {
                        it is DocBlock.ImageBlock &&
                            it.localPath == null &&
                            it.unavailableReason == ImageUnavailableReason.NOT_CACHED
                    }
                    val attemptedImageDownload = hasUncachedRetryableImages &&
                        isNetworkOnline() &&
                        (!hasLocal || downloadManager.canAutoBackfillNow())
                    val imageDownloadToken = if (attemptedImageDownload) beginImageDownload(doc.id) else null
                    try {
                        val backfilledImages = try {
                            downloadManager.backfillMissingInlineImages(
                                doc = entityForImageBackfill,
                                forceAllowMissingDownload = !hasLocal,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            false
                        }
                        val hasFreshFailureMarkersAfterAttempt = attemptedImageDownload &&
                            withContext(ioDispatcher) { downloadManager.hasFreshInlineFailureMarkers(doc.id) }
                        if ((backfilledSourceUrl != null || backfilledImages || hasFreshFailureMarkersAfterAttempt) &&
                            uiState.value.activeDoc?.id == doc.id
                        ) {
                            val refreshedEntity = withContext(ioDispatcher) {
                                documentDao.getById(doc.id) ?: latestEntity
                            }.let { entity ->
                                if (entity.sourceUrl.isNullOrBlank() && backfilledSourceUrl != null) {
                                    entity.copy(sourceUrl = backfilledSourceUrl)
                                } else {
                                    entity
                                }
                            }
                            val refreshedParsed = try {
                                downloadManager.loadParsedDocument(
                                    doc = refreshedEntity,
                                    readingCharsPerMinute = preferences.readingCharsPerMinute(refreshedEntity.footerItemType()),
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }
                            if (refreshedParsed != null && uiState.value.activeDoc?.id == doc.id) {
                                val clearDownloadingAtomically = imageDownloadToken != null &&
                                    tryConsumeLastImageDownloadToken(doc.id, imageDownloadToken)
                                uiState.update { cur ->
                                    if (cur.activeDoc?.id != doc.id) {
                                        cur
                                    } else {
                                        val merged = mergeLoadedActiveDoc(cur.activeDoc, refreshedEntity)
                                        withFeedAutoFullTextFlags(
                                            cur.copy(
                                                activeDoc = merged,
                                                parsedDocument = refreshedParsed,
                                                isDownloadingImages = if (clearDownloadingAtomically) false else cur.isDownloadingImages,
                                            ),
                                            merged,
                                            false,
                                        )
                                    }
                                }
                                repaginateLastViewportIfOpen()
                            }
                        }
                    } finally {
                        if (imageDownloadToken != null) {
                            endImageDownload(doc.id, imageDownloadToken)
                        }
                    }
                }
            } catch (_: BackendException.Deleted) {
                if (doc.isBook) {
                    evictDeletedBookFromUiState(doc.id)
                } else {
                    evictDeletedLaterArticleFromUiState(doc.id)
                }
                if (uiState.value.activeDoc?.id == doc.id) {
                    if (sessionTracker.activeDocId == doc.id) {
                        sessionTracker.clearAndDiscard()
                    }
                    cancelReaderJobsAndCaches()
                    resetReaderToHomeState()
                }
            } catch (err: Exception) {
                if (err is CancellationException) throw err
                clearImageDownloadTokens()
                uiState.update { cur ->
                    if (cur.activeDoc?.id != doc.id) {
                        cur
                    } else {
                        cur.copy(
                            isDownloadingDocument = false,
                            isDownloadingImages = false,
                            isLoadingDocument = false,
                            documentLoadError = err.message ?: "Unable to load document.",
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
                        )
                    }
                }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
            }
        }
    }

    fun retryOpenActiveDocument() {
        val doc = uiState.value.activeDoc ?: return
        openDocument(doc)
    }

    fun closeReaderToHome() {
        cancelReaderJobsAndCaches()

        val state = uiState.value
        val doc = state.activeDoc
        val progress = state.anchoredProgress

        if (doc != null && doc.isBook && !doc.isDoneBook) {
            val now = nowMs()
            val clampedProgress = progress.coerceIn(0f, 1f)
            val resolvedLastReadId = preferences.lastReadBookIdFlow.value
            val preserveReadingShelf = doc.resolvedBookStatus == BookStatus.READING
            resetReaderToHomeState { homeState ->
                val updatedBooks = homeState.books.map { existing ->
                    if (existing.id == doc.id) {
                        existing.copy(
                            location = doc.location,
                            readingProgress = clampedProgress,
                            lastReadAtMs = maxOf(existing.lastReadAtMs, doc.lastReadAtMs, now),
                            sortTimestampMs = maxOf(existing.sortTimestampMs, doc.sortTimestampMs, now),
                            shelf = if (preserveReadingShelf) BookStatus.READING.mcpShelf else doc.shelf,
                        )
                    } else {
                        existing
                    }
                }
                homeState.copy(lastReadBookId = resolvedLastReadId).withOrganizedBooks(updatedBooks)
            }
        } else if (doc != null && doc.isActiveLaterArticle) {
            val now = nowMs()
            val clampedProgress = progress.coerceIn(0f, 1f)
            val resolvedLastReadLaterId = preferences.lastReadLaterArticleIdFlow.value
            resetReaderToHomeState { homeState ->
                val updatedLater = homeState.laterArticles.map { existing ->
                    if (existing.id == doc.id) {
                        existing.copy(
                            readingProgress = clampedProgress,
                            lastReadAtMs = maxOf(existing.lastReadAtMs, doc.lastReadAtMs, now),
                            sortTimestampMs = maxOf(existing.sortTimestampMs, doc.sortTimestampMs, now),
                        )
                    } else {
                        existing
                    }
                }
                val nextContinueLater = HomePaginationHelper.resolveContinueReadingLaterArticle(
                    laterArticles = updatedLater,
                    lastReadLaterArticleId = resolvedLastReadLaterId,
                )
                homeState.copy(
                    laterArticles = HomePaginationHelper.orderLaterArticles(updatedLater, nextContinueLater),
                    lastReadLaterArticleId = resolvedLastReadLaterId,
                    continueReadingLaterArticle = nextContinueLater,
                )
            }
        } else {
            resetReaderToHomeState()
        }
        val closingCharOffset = state.paginatedDocument?.pages
            ?.getOrNull(state.currentReaderPage.coerceIn(0, (state.paginatedDocument.pageCount - 1).coerceAtLeast(0)))
            ?.startCharOffset
            ?: getAnchoredCharOffset()
        sessionController.closeDocumentSessionAndFlush(doc, progress, charOffset = closingCharOffset)
    }

    fun resetReaderToHomeState(
        transform: (ReaderUiState) -> ReaderUiState = { it },
    ) {
        cancelActiveBookXRayJobs()
        clearImageDownloadTokens()
        val pendingSnap = consumeDeferredLibrarySnapshot()
        uiState.update { cur ->
            val reset = resolveReaderModes(
                cur.clearReaderOverlays(clearFootnoteReturnAnchor = true)
                    .clearFeedAutoFullTextFlags()
                    .copy(
                        route = AppRoute.Home,
                        activeDoc = null,
                        parsedDocument = null,
                        paginatedDocument = null,
                        isLoadingDocument = false,
                        isDownloadingDocument = false,
                        isDownloadingImages = false,
                        documentLoadError = null,
                        pendingExternalShare = null,
                        xrayState = cur.xrayState.withoutActiveBookTransientState(),
                    ),
            )
            val withShelves = if (pendingSnap != null) {
                applyLibrarySnapshot(reset, pendingSnap, null)
            } else {
                reset
            }
            transform(withShelves)
        }
    }

    fun cancelReaderJobsAndCaches() {
        sessionController.cancelTimersAndPace()
        loadDocumentJob?.cancel()
        reloadImagesJob?.cancel()
        cancelAndResetPaginationForNewDocument()
        cancelDocumentActionJobs()
        cancelAndClearRemoteProgress()
        clearImageDownloadTokens()
        pageLayoutEngine.clearCache()
    }

    fun reloadActiveDocumentImagesIfOpen() {
        val state = uiState.value
        val doc = state.activeDoc ?: return
        val parsed = state.parsedDocument ?: return
        reloadImagesJob?.cancel()
        reloadImagesJob = scope.launch {
            var imageDownloadToken: Long? = null
            try {
                if (!doc.isBook) {
                    val hasUncachedRetryableImages = parsed.blocks.any {
                        it is DocBlock.ImageBlock &&
                            it.localPath == null &&
                            it.unavailableReason == ImageUnavailableReason.NOT_CACHED
                    }
                    if (hasUncachedRetryableImages &&
                        isNetworkOnline() &&
                        downloadManager.canAutoBackfillNow()
                    ) {
                        imageDownloadToken = beginImageDownload(doc.id)
                    }
                    runCatching { downloadManager.backfillMissingInlineImages(doc) }
                        .onFailure { if (it is CancellationException) throw it }
                }
                val refreshed = runCatching {
                    downloadManager.loadParsedDocument(
                        doc = doc,
                        readingCharsPerMinute = preferences.readingCharsPerMinute(doc.footerItemType()),
                    )
                }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull() ?: return@launch
                if (uiState.value.activeDoc?.id == doc.id) {
                    val clearDownloadingAtomically = imageDownloadToken != null &&
                        tryConsumeLastImageDownloadToken(doc.id, imageDownloadToken)
                    uiState.update { cur ->
                        if (cur.activeDoc?.id != doc.id) {
                            cur
                        } else {
                            cur.copy(
                                parsedDocument = refreshed,
                                isDownloadingImages = if (clearDownloadingAtomically) false else cur.isDownloadingImages,
                            )
                        }
                    }
                    repaginateLastViewportIfOpen()
                }
            } finally {
                val token = imageDownloadToken
                if (token != null) {
                    endImageDownload(doc.id, token)
                }
            }
        }
    }

    fun mergeLoadedActiveDoc(
        currentActive: ReaderDocumentEntity?,
        loaded: ReaderDocumentEntity,
    ): ReaderDocumentEntity {
        val resolved = when {
            currentActive != null &&
                currentActive.id == loaded.id &&
                currentActive.location == DocumentLocations.LATER &&
                loaded.isFeed -> {
                loaded.copy(
                    location = DocumentLocations.LATER,
                    isSeen = true,
                    isSavedToLater = currentActive.isSavedToLater || loaded.isSavedToLater,
                )
            }
            currentActive != null &&
                currentActive.id == loaded.id &&
                !currentActive.isDoneBook &&
                loaded.isDoneBook -> {
                loaded.copy(
                    location = DocumentLocations.LATER,
                    shelf = currentActive.shelf ?: "currently_reading",
                    readingProgress = currentActive.readingProgress,
                )
            }
            currentActive != null &&
                currentActive.id == loaded.id &&
                currentActive.isSavedToLater &&
                !loaded.isSavedToLater -> {
                loaded.copy(isSavedToLater = true)
            }
            else -> loaded
        }
        return favoriteMutationQueue.applyOverrideIfActive(resolved)
    }
}
