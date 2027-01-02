package com.epod.reader.ui

import com.epod.reader.backends.api.BackendRegistry
import com.epod.reader.backends.api.capabilitiesFor
import com.epod.reader.backends.auth.AccountStore
import com.epod.reader.backends.common.resolveExternalHttpUrl
import com.epod.reader.backends.model.BackendException
import com.epod.reader.backends.model.RemoteProgressState
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.content.ContentDownloadManager
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.sync.PublicShareActionResult
import com.epod.reader.data.db.ReaderDocumentDao
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.prefs.ReadingSessionTracker
import com.epod.reader.data.sync.SyncCoordinator
import com.epod.reader.engine.model.DisplayConfigBucket
import com.epod.reader.engine.model.DisplayCutoutInsets
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageAltText
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.engine.model.resolveImageAltDisplay
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns active reader document loading, viewport pagination, page turning, overlay/confirm
 * actions, TOC navigation, inline image reload, full-article fetches, and close-to-home state
 * for [ReaderViewModel].
 */
internal class ReaderDocumentOpenHelper(
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope?,
    private val accountStore: AccountStore,
    private val backendRegistry: BackendRegistry,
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
    private val defaultDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val isNetworkOnline: () -> Boolean,
    private val consumeDeferredLibrarySnapshot: () -> LibrarySnapshot?,
    private val applyLibrarySnapshot: (ReaderUiState, LibrarySnapshot, ReaderDocumentEntity?) -> ReaderUiState,
    private val resolveReaderModes: (ReaderUiState) -> ReaderUiState,
    private val showReaderToast: (String) -> Unit,
    private val evictDeletedBookFromUiState: (String) -> Unit,
    private val evictDeletedLaterArticleFromUiState: (String) -> Unit,
    private val refreshStorageStatsIfSettingsOpen: () -> Unit,
    private val cancelActiveBookXRayJobs: () -> Unit = {},
) {
    private var loadDocumentJob: Job? = null
    private var reloadImagesJob: Job? = null
    private var paginateJob: Job? = null
    private var fetchFullArticleJob: Job? = null
    private var feedAutoFullTextJob: Job? = null
    private var publicShareJob: Job? = null
    private var remoteProgressCheckJob: Job? = null
    private var pendingRemoteBookProgress: PendingRemoteBookProgress? = null
    private val dismissedRemoteProgressByDocId = HashMap<String, DismissedRemoteProgress>()
    private var lastRemoteCheckDocId: String? = null
    private var lastRemoteCheckStartedMs: Long = 0L
    private var pendingOfflineRemoteCheckDocId: String? = null
    private var externalShareSeq: Long = 0L
    private var lastViewportSpec: ViewportSpec? = null
    private var lastPaginationRequestKey: PaginationRequestKey? = null
    private var anchoredCharOffset: Int? = null
    private var autoPromotedDocId: String? = null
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

    private data class ViewportSpec(
        val widthPx: Int,
        val heightPx: Int,
        val density: Float,
        val scaledDensity: Float,
        val footerReservePx: Int,
        val cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    )

    private data class PendingRemoteBookProgress(
        val docId: String,
        val remoteProgress: Float,
        val remoteUpdatedAtMs: Long,
    )

    private data class DismissedRemoteProgress(
        val remoteProgress: Float,
        val remoteUpdatedAtMs: Long,
    )

    private class PaginationRequestKey(
        val parsedDocument: ParsedDocument,
        val viewportSpec: ViewportSpec,
        val formatting: ReaderFormatting,
        val effectiveDualPane: Boolean,
        val effectiveReaderPaginated: Boolean,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PaginationRequestKey) return false
            return parsedDocument === other.parsedDocument &&
                viewportSpec == other.viewportSpec &&
                formatting == other.formatting &&
                effectiveDualPane == other.effectiveDualPane &&
                effectiveReaderPaginated == other.effectiveReaderPaginated
        }

        override fun hashCode(): Int {
            var result = System.identityHashCode(parsedDocument)
            result = 31 * result + viewportSpec.hashCode()
            result = 31 * result + formatting.hashCode()
            result = 31 * result + effectiveDualPane.hashCode()
            result = 31 * result + effectiveReaderPaginated.hashCode()
            return result
        }
    }

    fun clearAutoPromoteDocId() {
        autoPromotedDocId = null
    }

    fun resetAnchoredCharOffsetToZero() {
        anchoredCharOffset = 0
    }

    fun openDocument(doc: ReaderDocumentEntity) {
        loadDocumentJob?.cancel()
        reloadImagesJob?.cancel()
        paginateJob?.cancel()
        feedAutoFullTextJob?.cancel()
        feedAutoFullTextJob = null
        publicShareJob?.cancel()
        publicShareJob = null
        remoteProgressCheckJob?.cancel()
        remoteProgressCheckJob = null
        pendingRemoteBookProgress = null
        pendingOfflineRemoteCheckDocId = null
        lastRemoteCheckDocId = null
        lastRemoteCheckStartedMs = 0L
        dismissedRemoteProgressByDocId.remove(doc.id)
        cancelActiveBookXRayJobs()
        lastViewportSpec = null
        lastPaginationRequestKey = null
        anchoredCharOffset = null
        autoPromotedDocId = null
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
                state = it.clearReaderOverlays(clearFootnoteReturnAnchor = true).copy(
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
                doc = initialActiveDoc,
                clearUpdating = true,
            )
            val organized = if (isActiveBook) updated.withOrganizedBooks() else updated
            resolveReaderModes(organized)
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)

        if (doc.isBook && !doc.isDoneBook) {
            checkActiveBookRemoteProgress(force = true)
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
                                state = cur.copy(
                                    activeDoc = merged,
                                    isDownloadingDocument = false,
                                ),
                                doc = merged,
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
                                state = cur.copy(
                                    activeDoc = merged,
                                    isDownloadingDocument = true,
                                ),
                                doc = merged,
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
                                state = cur.copy(
                                    activeDoc = merged,
                                    isDownloadingDocument = false,
                                ),
                                doc = merged,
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
                            state = cur.copy(
                                activeDoc = merged,
                                parsedDocument = parsed,
                                isDownloadingDocument = false,
                                isLoadingDocument = false,
                                documentLoadError = null,
                            ),
                            doc = merged,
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
                                            state = cur.copy(
                                                activeDoc = merged,
                                                parsedDocument = refreshedParsed,
                                                isDownloadingImages = if (clearDownloadingAtomically) false else cur.isDownloadingImages,
                                            ),
                                            doc = merged,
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

    fun paginateReaderViewport(
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        density: Float,
        scaledDensity: Float,
        footerReservePx: Int,
        cutoutInsets: DisplayCutoutInsets = DisplayCutoutInsets.ZERO,
    ) {
        if (viewportWidthPx <= 0 || viewportHeightPx <= 0) return
        val safeDensity = density.coerceAtLeast(0.5f)
        val bucket = DisplayConfigBucket.fromDp(
            widthDp = viewportWidthPx / safeDensity,
            heightDp = viewportHeightPx / safeDensity,
        )
        val curBeforeViewport = uiState.value
        val activeTabKey = curBeforeViewport.activeDoc?.footerItemType()
            ?: curBeforeViewport.selectedTab.toPreferenceKey()
        val activeDoc = curBeforeViewport.activeDoc
        val isBook = activeDoc?.isBook == true
        val bucketFormatting = preferences.formattingFor(
            bucket = bucket,
            tabKey = activeTabKey,
            customFontGeneration = curBeforeViewport.customFontGeneration,
            userFonts = curBeforeViewport.userFonts,
            docId = activeDoc?.id,
            isBook = isBook,
        )
        val hasBookOverride = activeDoc != null &&
            isBook &&
            preferences.hasBookPublisherStyleOverride(activeDoc.id)
        val viewportSpec = ViewportSpec(
            widthPx = viewportWidthPx,
            heightPx = viewportHeightPx,
            density = density,
            scaledDensity = scaledDensity,
            footerReservePx = footerReservePx,
            cutoutInsets = cutoutInsets,
        )
        lastViewportSpec = viewportSpec
        uiState.update { cur ->
            if (cur.activeConfigBucket == bucket &&
                cur.formatting == bucketFormatting &&
                cur.hasActiveBookStyleOverride == hasBookOverride
            ) {
                cur
            } else {
                cur.copy(
                    activeConfigBucket = bucket,
                    formatting = bucketFormatting,
                    hasActiveBookStyleOverride = hasBookOverride,
                )
            }
        }
        val state = uiState.value
        val parsed = state.parsedDocument ?: return

        val formatting = state.formatting
        val effectiveDualPane = state.isEffectiveDualPane
        val effectiveReaderPaginated = state.isEffectiveReaderPaginated
        val requestKey = PaginationRequestKey(
            parsedDocument = parsed,
            viewportSpec = viewportSpec,
            formatting = formatting,
            effectiveDualPane = effectiveDualPane,
            effectiveReaderPaginated = effectiveReaderPaginated,
        )
        if (lastPaginationRequestKey == requestKey &&
            (paginateJob?.isActive == true || state.paginatedDocument != null)
        ) {
            return
        }
        lastPaginationRequestKey = requestKey
        val targetCharOffset = anchoredCharOffset
        val targetProgress = state.anchoredProgress
        val initialTargetCharOffset = targetCharOffset ?: when {
            !targetProgress.isFinite() || targetProgress <= 0f -> 0
            targetProgress >= 1f -> parsed.totalChars
            else -> (targetProgress.coerceIn(0f, 1f) * parsed.totalChars.coerceAtLeast(1))
                .roundToInt()
                .coerceIn(0, parsed.totalChars.coerceAtLeast(0))
        }

        paginateJob?.cancel()
        paginateJob = scope.launch {
            val callerContext = coroutineContext
            var partialDisplayed = false
            val paginated = withContext(defaultDispatcher) {
                pageLayoutEngine.paginateProgressive(
                    doc = parsed,
                    viewportWidthPx = viewportWidthPx,
                    viewportHeightPx = viewportHeightPx,
                    formatting = formatting,
                    targetCharOffset = initialTargetCharOffset,
                    density = density,
                    scaledDensity = scaledDensity,
                    finalPageFooterReservePx = footerReservePx,
                    cutoutInsets = cutoutInsets,
                    dualPane = effectiveDualPane,
                    enableWideTableHorizontalScroll = !effectiveReaderPaginated,
                    enableContinuousTallImageStrips = !effectiveReaderPaginated,
                    layoutDispatcher = defaultDispatcher,
                    onPartial = { partial ->
                        withContext(callerContext) {
                            ensureActive()
                            if (
                                applyPaginatedResult(
                                    parsed = parsed,
                                    paginated = partial,
                                    charOffset = targetCharOffset,
                                    targetProgress = targetProgress,
                                    effectiveDualPane = effectiveDualPane,
                                    reindexOnly = false,
                                )
                            ) {
                                partialDisplayed = true
                            }
                        }
                    },
                )
            }
            ensureActive()
            applyPaginatedResult(
                parsed = parsed,
                paginated = paginated,
                charOffset = anchoredCharOffset,
                targetProgress = targetProgress,
                effectiveDualPane = effectiveDualPane,
                reindexOnly = partialDisplayed,
            )
        }
    }

    private fun applyPaginatedResult(
        parsed: ParsedDocument,
        paginated: PaginatedDocument,
        charOffset: Int?,
        targetProgress: Float,
        effectiveDualPane: Boolean,
        reindexOnly: Boolean,
    ): Boolean {
        if (uiState.value.parsedDocument !== parsed) return false
        val rawResolvedPage = charOffset?.let { paginated.pageIndexForCharOffset(it) }
            ?: paginated.pageIndexForProgress(targetProgress)
        val resolvedPage = if (effectiveDualPane) {
            rawResolvedPage - (rawResolvedPage % 2)
        } else {
            rawResolvedPage
        }
        var updatedStateSnapshot: ReaderUiState? = null
        uiState.update { cur ->
            if (cur.parsedDocument !== parsed) {
                cur
            } else {
                cur.copy(
                    paginatedDocument = paginated,
                    currentReaderPage = resolvedPage,
                ).also { updatedStateSnapshot = it }
            }
        }
        val updatedState = updatedStateSnapshot ?: return false
        val doc = updatedState.activeDoc
        if (reindexOnly) {
            sessionController.onPaginationReindexed(
                parsedDocId = parsed.docId,
                resolvedPage = resolvedPage,
            )
        } else {
            sessionController.onPaginationDisplayed(
                parsedDocId = parsed.docId,
                activeDoc = doc,
                resolvedPage = resolvedPage,
                spreadChars = spreadCharCount(paginated, resolvedPage, effectiveDualPane),
                state = updatedState,
            )
            if (doc != null && doc.id == parsed.docId && doc.charCount != paginated.totalChars && paginated.totalChars > 0) {
                scope.launch(ioDispatcher) {
                    documentDao.updateCharCount(doc.id, paginated.totalChars)
                }
            }
        }
        consumePendingRemoteBookProgressIfReady()
        return true
    }

    fun goToReaderPage(pageIndex: Int) {
        goToReaderPageInternal(pageIndex, recordPaceSample = true, dismissOverlay = true)
    }

    fun onScrollReaderPageVisible(pageIndex: Int) {
        val cur = uiState.value
        val total = cur.paginatedDocument?.pageCount ?: return
        val clamped = pageIndex.coerceIn(0, (total - 1).coerceAtLeast(0))
        if (clamped == cur.currentReaderPage) return
        goToReaderPageInternal(clamped, recordPaceSample = clamped > cur.currentReaderPage)
    }

    private fun goToReaderPageInternal(
        pageIndex: Int,
        recordPaceSample: Boolean,
        explicitCharOffset: Int? = null,
        suppressProgressSync: Boolean = false,
        suppressAutoPromote: Boolean = false,
        dismissOverlay: Boolean = false,
    ) {
        val state = uiState.value
        val paginated = state.paginatedDocument
        val doc = state.activeDoc
        if (paginated == null || doc == null) {
            if (dismissOverlay) {
                dismissReaderOverlayChromeIfVisible()
            }
            return
        }
        val total = paginated.pageCount.coerceAtLeast(1)
        val rawClamped = pageIndex.coerceIn(0, total - 1)
        val dualPane = state.isEffectiveDualPane
        val clamped = if (dualPane) rawClamped - (rawClamped % 2) else rawClamped
        val previousPage = state.currentReaderPage
        val keepReturnProgress = suppressProgressSync || state.footnoteReturnAnchor != null
        val newProgress = if (keepReturnProgress) {
            state.anchoredProgress
        } else {
            paginated.progressForPage(clamped, dualPane = dualPane)
        }
        val shouldAutoPromoteWtr = !suppressAutoPromote &&
            state.footnoteReturnAnchor == null &&
            doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            clamped >= 1 &&
            clamped > previousPage &&
            autoPromotedDocId != doc.id
        anchoredCharOffset = explicitCharOffset ?: paginated.pages.getOrNull(clamped)?.startCharOffset

        applyPageTransitionEffects(
            doc = doc,
            previousPage = previousPage,
            targetReaderPage = clamped,
            sessionPage = clamped,
            newProgress = newProgress,
            spreadChars = spreadCharCount(paginated, clamped, dualPane),
            dualPane = dualPane,
            recordPaceSample = recordPaceSample,
            forceJump = false,
            keepReturnProgress = keepReturnProgress,
            shouldAutoPromoteWtr = shouldAutoPromoteWtr,
            dismissOverlay = dismissOverlay,
            explicitCharOffset = explicitCharOffset,
        )
    }

    private fun applyPageTransitionEffects(
        doc: ReaderDocumentEntity?,
        previousPage: Int,
        targetReaderPage: Int?,
        sessionPage: Int,
        newProgress: Float,
        spreadChars: Int,
        dualPane: Boolean,
        recordPaceSample: Boolean,
        forceJump: Boolean,
        keepReturnProgress: Boolean,
        shouldAutoPromoteWtr: Boolean,
        dismissOverlay: Boolean,
        alwaysNotifyVisibility: Boolean = false,
        explicitCharOffset: Int? = null,
    ) {
        var dismissedOverlay = false
        uiState.update { cur ->
            val promotedDoc = if (shouldAutoPromoteWtr && doc != null && cur.activeDoc?.id == doc.id) {
                val now = nowMs()
                cur.activeDoc.copy(
                    location = DocumentLocations.LATER,
                    shelf = BookStatus.READING.mcpShelf,
                    lastReadAtMs = now,
                    sortTimestampMs = maxOf(now, cur.activeDoc.addedAtMs),
                )
            } else {
                cur.activeDoc
            }
            val dismissChrome = dismissOverlay && (
                cur.showOverlay ||
                    cur.showFormattingSheet ||
                    cur.confirmAction != ConfirmAction.NONE
                )
            dismissedOverlay = dismissChrome
            val resolvedPage = targetReaderPage ?: cur.currentReaderPage
            cur.copy(
                activeDoc = promotedDoc,
                currentReaderPage = resolvedPage,
                anchoredProgress = newProgress,
                showOverlay = if (dismissChrome) false else cur.showOverlay,
                showFormattingSheet = if (dismissChrome) false else cur.showFormattingSheet,
                confirmAction = if (dismissChrome || (targetReaderPage != null && !cur.showOverlay && resolvedPage != cur.currentReaderPage)) {
                    ConfirmAction.NONE
                } else {
                    cur.confirmAction
                },
                activeImageAlt = null,
            )
        }

        if (shouldAutoPromoteWtr && doc != null) {
            autoPromotedDocId = doc.id
            preferences.setLastReadBookId(doc.id)
            uiState.update { cur ->
                if (cur.lastReadBookId == doc.id) cur else cur.copy(lastReadBookId = doc.id)
            }
            sessionController.ensureBookSessionActive(uiState.value)
            scope.launch {
                syncCoordinator.setBookStatus(
                    docId = doc.id,
                    status = BookStatus.READING,
                    preserveProgressOverride = true,
                )
            }
        }

        if (!keepReturnProgress && doc != null) {
            if (dismissedOverlay || alwaysNotifyVisibility) {
                sessionController.notifyReaderVisibilityChanged(uiState.value)
            }
            val paceUpdated = sessionController.onPageChanged(
                doc = uiState.value.activeDoc ?: doc,
                previousPage = previousPage,
                clampedPage = sessionPage,
                newProgress = newProgress,
                spreadChars = spreadChars,
                dualPane = dualPane,
                recordPaceSample = recordPaceSample,
                isActivelyVisible = sessionController.isReaderPageActivelyVisible(uiState.value),
                forceJump = forceJump,
                currentCharOffset = explicitCharOffset
                    ?: uiState.value.paginatedDocument?.pages?.getOrNull(sessionPage)?.startCharOffset
                    ?: anchoredCharOffset,
            )
            if (paceUpdated) {
                uiState.update { resolveReaderModes(it) }
            }
        } else {
            sessionController.notifyReaderVisibilityChanged(uiState.value)
        }
    }

    private fun dismissReaderOverlayChromeIfVisible() {
        val cur = uiState.value
        if (!cur.showOverlay && !cur.showFormattingSheet && cur.confirmAction == ConfirmAction.NONE) {
            return
        }
        uiState.update {
            it.copy(
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun nextChapter() {
        val cur = uiState.value
        val paginated = cur.paginatedDocument ?: return
        val lastPage = paginated.pages.lastOrNull()
        if (!paginated.isComplete &&
            lastPage != null &&
            !lastPage.isFinalPage &&
            lastPage.endCharOffset < paginated.totalChars
        ) {
            retargetAcrossChapterBoundary(
                cur = cur,
                paginated = paginated,
                targetOffset = lastPage.endCharOffset,
                forward = true,
            )
        }
    }

    fun prevChapter() {
        val cur = uiState.value
        val paginated = cur.paginatedDocument ?: return
        val firstPage = paginated.pages.firstOrNull()
        if (!paginated.isComplete && firstPage != null && firstPage.startCharOffset > 0) {
            retargetAcrossChapterBoundary(
                cur = cur,
                paginated = paginated,
                targetOffset = (firstPage.startCharOffset - 1).coerceAtLeast(0),
                forward = false,
            )
        }
    }

    fun nextReaderPage() {
        val cur = uiState.value
        val paginated = cur.paginatedDocument
        val total = paginated?.pageCount ?: 0
        if (paginated == null || total <= 0) {
            dismissReaderOverlayChromeIfVisible()
            return
        }
        if (cur.isEffectiveDualPane) {
            val lastSpreadStart = ((total - 1).coerceAtLeast(0) / 2) * 2
            val currentSpreadStart = cur.currentReaderPage - (cur.currentReaderPage % 2)
            if (currentSpreadStart < lastSpreadStart) {
                goToReaderPage(minOf(currentSpreadStart + 2, lastSpreadStart))
                return
            }
        } else if (cur.currentReaderPage < total - 1) {
            goToReaderPage(cur.currentReaderPage + 1)
            return
        }
        val lastPage = paginated.pages.lastOrNull()
        if (!paginated.isComplete &&
            lastPage != null &&
            !lastPage.isFinalPage &&
            lastPage.endCharOffset < paginated.totalChars
        ) {
            retargetAcrossChapterBoundary(
                cur = cur,
                paginated = paginated,
                targetOffset = lastPage.endCharOffset,
                forward = true,
            )
        } else {
            dismissReaderOverlayChromeIfVisible()
        }
    }

    fun prevReaderPage() {
        val cur = uiState.value
        val paginated = cur.paginatedDocument
        val total = paginated?.pageCount ?: 0
        if (paginated == null || total <= 0) {
            dismissReaderOverlayChromeIfVisible()
            return
        }
        if (cur.isEffectiveDualPane) {
            val currentSpreadStart = cur.currentReaderPage - (cur.currentReaderPage % 2)
            if (currentSpreadStart > 0) {
                goToReaderPage((currentSpreadStart - 2).coerceAtLeast(0))
                return
            }
        } else if (cur.currentReaderPage > 0) {
            goToReaderPage(cur.currentReaderPage - 1)
            return
        }
        val firstPage = paginated.pages.firstOrNull()
        if (!paginated.isComplete && firstPage != null && firstPage.startCharOffset > 0) {
            retargetAcrossChapterBoundary(
                cur = cur,
                paginated = paginated,
                targetOffset = (firstPage.startCharOffset - 1).coerceAtLeast(0),
                forward = false,
            )
        } else {
            dismissReaderOverlayChromeIfVisible()
        }
    }

    private fun retargetAcrossChapterBoundary(
        cur: ReaderUiState,
        paginated: PaginatedDocument,
        targetOffset: Int,
        forward: Boolean,
    ) {
        val doc = cur.activeDoc
        val keepReturnProgress = cur.footnoteReturnAnchor != null
        val newProgress = if (keepReturnProgress) {
            cur.anchoredProgress
        } else {
            progressForOutOfWindowOffset(paginated, targetOffset)
        }
        val shouldAutoPromoteWtr = forward &&
            !keepReturnProgress &&
            doc != null &&
            doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            autoPromotedDocId != doc.id
        anchoredCharOffset = targetOffset

        val step = if (cur.isEffectiveDualPane) 2 else 1
        val syntheticNextPage = cur.currentReaderPage + if (forward) step else -step
        applyPageTransitionEffects(
            doc = doc,
            previousPage = cur.currentReaderPage,
            targetReaderPage = null,
            sessionPage = syntheticNextPage,
            newProgress = newProgress,
            spreadChars = 0,
            dualPane = cur.isEffectiveDualPane,
            recordPaceSample = true,
            forceJump = false,
            keepReturnProgress = keepReturnProgress,
            shouldAutoPromoteWtr = shouldAutoPromoteWtr,
            dismissOverlay = true,
            explicitCharOffset = targetOffset,
        )

        lastPaginationRequestKey = null
        repaginateLastViewportIfOpen()
    }

    private fun isCharOffsetInPaginatedRange(
        paginated: PaginatedDocument,
        targetOffset: Int,
    ): Boolean {
        if (paginated.isComplete) return true
        val first = paginated.pages.firstOrNull() ?: return false
        val last = paginated.pages.lastOrNull() ?: return false
        if (targetOffset < first.startCharOffset) return false
        if (targetOffset < last.endCharOffset) return true
        return last.isFinalPage && targetOffset <= paginated.totalChars
    }

    private fun progressForOutOfWindowOffset(
        paginated: PaginatedDocument,
        targetOffset: Int,
    ): Float {
        val denom = paginated.totalChars.coerceAtLeast(1)
        val clamped = targetOffset.coerceIn(0, denom)
        val maxBeforeFinal = ((denom - 1).coerceAtLeast(0).toFloat() / denom.toFloat())
            .coerceAtMost(0.999f)
        val upperBound = if (clamped >= paginated.totalChars && paginated.totalChars > 0) 1f else maxBeforeFinal
        return (clamped.toFloat() / denom.toFloat()).coerceIn(0f, upperBound)
    }

    private fun retargetJumpOutOfWindow(
        previousPage: Int,
        currentStartCharOffset: Int,
        targetOffset: Int,
        newProgress: Float,
        dualPane: Boolean,
        suppressAutoPromote: Boolean = false,
    ) {
        val state = uiState.value
        val doc = state.activeDoc
        val keepReturnProgress = state.footnoteReturnAnchor != null
        val shouldAutoPromoteWtr = !suppressAutoPromote &&
            !keepReturnProgress &&
            doc != null &&
            doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            targetOffset > currentStartCharOffset &&
            targetOffset > 0 &&
            autoPromotedDocId != doc.id
        applyPageTransitionEffects(
            doc = doc,
            previousPage = previousPage,
            targetReaderPage = null,
            sessionPage = previousPage,
            newProgress = newProgress,
            spreadChars = 0,
            dualPane = dualPane,
            recordPaceSample = false,
            forceJump = true,
            keepReturnProgress = keepReturnProgress,
            shouldAutoPromoteWtr = shouldAutoPromoteWtr,
            dismissOverlay = true,
            alwaysNotifyVisibility = true,
            explicitCharOffset = targetOffset,
        )
        lastPaginationRequestKey = null
        repaginateLastViewportIfOpen()
    }

    fun toggleReaderOverlay() {
        uiState.update { cur ->
            val next = !cur.showOverlay
            cur.clearReaderOverlays(
                showOverlay = next,
                showFormattingSheet = if (next) cur.showFormattingSheet else false,
                confirmAction = if (next) cur.confirmAction else ConfirmAction.NONE,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        consumePendingRemoteBookProgressIfReady()
    }

    fun hideReaderOverlay() {
        uiState.update { it.clearReaderOverlays() }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        consumePendingRemoteBookProgressIfReady()
    }

    fun setReaderOverlayVisible(visible: Boolean) {
        val cur = uiState.value
        if (cur.showOverlay == visible) return
        if (visible) {
            uiState.update { state ->
                if (state.showOverlay) state else state.clearReaderOverlays(
                    showOverlay = true,
                    showFormattingSheet = state.showFormattingSheet,
                    confirmAction = state.confirmAction,
                )
            }
            sessionController.notifyReaderVisibilityChanged(uiState.value)
        } else {
            hideReaderOverlay()
        }
    }

    fun toggleFormattingSheet() {
        uiState.update { cur ->
            cur.clearReaderOverlays(
                showOverlay = true,
                showFormattingSheet = !cur.showFormattingSheet,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        consumePendingRemoteBookProgressIfReady()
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
        consumePendingRemoteBookProgressIfReady()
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
        consumePendingRemoteBookProgressIfReady()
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

    fun openFootnote(footnoteId: String) {
        val parsed = uiState.value.parsedDocument ?: return
        if (!parsed.footnotes.containsKey(footnoteId)) return
        uiState.update {
            it.clearReaderOverlays().copy(
                activeFootnoteId = footnoteId,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissFootnote() {
        if (uiState.value.activeFootnoteId == null) return
        uiState.update {
            it.copy(
                activeFootnoteId = null,
                activeFootnotePage = 0,
                activeFootnoteTotalPages = 1,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        consumePendingRemoteBookProgressIfReady()
    }

    fun openTableViewer(blockIndex: Int) {
        val parsed = uiState.value.parsedDocument ?: return
        val table = parsed.blocks.getOrNull(blockIndex) as? DocBlock.TableBlock ?: return
        val captionTitle = table.caption?.plainText?.trim()?.takeIf { it.isNotEmpty() }
        val firstHeaderTitle = table.rows.firstOrNull()
            ?.takeIf { it.isHeaderRow }
            ?.cells?.firstOrNull()
            ?.takeIf { !it.isRowSpanPlaceholder }
            ?.text?.plainText?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedTitle = captionTitle ?: firstHeaderTitle ?: "Table"
        uiState.update {
            it.clearReaderOverlays().copy(
                activeTableBlockIndex = blockIndex,
                activeTablePinFirstColumn = true,
                activeTableTitle = resolvedTitle,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissTableViewer() {
        if (uiState.value.activeTableBlockIndex == null) return
        uiState.update {
            it.copy(
                activeTableBlockIndex = null,
                activeTableColPage = 0,
                activeTableTotalColPages = 1,
                activeTableRowPage = 0,
                activeTableTotalRowPages = 1,
                activeTableTitle = null,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        consumePendingRemoteBookProgressIfReady()
    }

    fun openImageAlt(alt: ImageAltText) {
        uiState.update {
            it.clearReaderOverlays().copy(
                activeImageAlt = alt,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissImageAlt() {
        if (uiState.value.activeImageAlt == null) return
        uiState.update { it.copy(activeImageAlt = null) }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        consumePendingRemoteBookProgressIfReady()
    }

    fun setActiveTableColPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeTableTotalColPages - 1).coerceAtLeast(0)
            cur.copy(activeTableColPage = page.coerceIn(0, maxPage))
        }
    }

    fun setActiveTableRowPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeTableTotalRowPages - 1).coerceAtLeast(0)
            cur.copy(activeTableRowPage = page.coerceIn(0, maxPage))
        }
    }

    fun setTableViewerPageBounds(totalColPages: Int, totalRowPages: Int) {
        val safeCols = totalColPages.coerceAtLeast(1)
        val safeRows = totalRowPages.coerceAtLeast(1)
        uiState.update { cur ->
            val nextCol = cur.activeTableColPage.coerceIn(0, safeCols - 1)
            val nextRow = cur.activeTableRowPage.coerceIn(0, safeRows - 1)
            if (cur.activeTableTotalColPages == safeCols &&
                cur.activeTableTotalRowPages == safeRows &&
                cur.activeTableColPage == nextCol &&
                cur.activeTableRowPage == nextRow
            ) {
                cur
            } else {
                cur.copy(
                    activeTableTotalColPages = safeCols,
                    activeTableColPage = nextCol,
                    activeTableTotalRowPages = safeRows,
                    activeTableRowPage = nextRow,
                )
            }
        }
    }

    fun toggleTablePinFirstColumn() {
        uiState.update { cur ->
            cur.copy(
                activeTablePinFirstColumn = !cur.activeTablePinFirstColumn,
                activeTableColPage = 0,
            )
        }
    }

    fun openImageViewer(blockIndex: Int) {
        val parsed = uiState.value.parsedDocument ?: return
        val image = parsed.blocks.getOrNull(blockIndex) as? DocBlock.ImageBlock ?: return
        val altDisplay = resolveImageAltDisplay(image.alt, image.title)
        val resolvedTitle = altDisplay?.primary ?: altDisplay?.secondary ?: "Image"
        uiState.update {
            it.clearReaderOverlays().copy(
                activeImageBlockIndex = blockIndex,
                activeImageTitle = resolvedTitle,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissImageViewer() {
        if (uiState.value.activeImageBlockIndex == null) return
        uiState.update {
            it.copy(
                activeImageBlockIndex = null,
                activeImageColPage = 0,
                activeImageTotalColPages = 1,
                activeImageRowPage = 0,
                activeImageTotalRowPages = 1,
                activeImageTitle = null,
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        consumePendingRemoteBookProgressIfReady()
    }

    fun setActiveImageColPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeImageTotalColPages - 1).coerceAtLeast(0)
            cur.copy(activeImageColPage = page.coerceIn(0, maxPage))
        }
    }

    fun setActiveImageRowPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeImageTotalRowPages - 1).coerceAtLeast(0)
            cur.copy(activeImageRowPage = page.coerceIn(0, maxPage))
        }
    }

    fun setImageViewerPageBounds(totalColPages: Int, totalRowPages: Int) {
        val safeCols = totalColPages.coerceAtLeast(1)
        val safeRows = totalRowPages.coerceAtLeast(1)
        uiState.update { cur ->
            val nextCol = cur.activeImageColPage.coerceIn(0, safeCols - 1)
            val nextRow = cur.activeImageRowPage.coerceIn(0, safeRows - 1)
            if (cur.activeImageTotalColPages == safeCols &&
                cur.activeImageTotalRowPages == safeRows &&
                cur.activeImageColPage == nextCol &&
                cur.activeImageRowPage == nextRow
            ) {
                cur
            } else {
                cur.copy(
                    activeImageTotalColPages = safeCols,
                    activeImageColPage = nextCol,
                    activeImageTotalRowPages = safeRows,
                    activeImageRowPage = nextRow,
                )
            }
        }
    }

    fun setActiveFootnotePage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.activeFootnoteTotalPages - 1).coerceAtLeast(0)
            cur.copy(activeFootnotePage = page.coerceIn(0, maxPage))
        }
    }

    fun setActiveFootnoteTotalPages(totalPages: Int) {
        val safe = totalPages.coerceAtLeast(1)
        uiState.update { cur ->
            if (cur.activeFootnoteTotalPages == safe && cur.activeFootnotePage in 0 until safe) {
                cur
            } else {
                cur.copy(
                    activeFootnoteTotalPages = safe,
                    activeFootnotePage = cur.activeFootnotePage.coerceIn(0, safe - 1),
                )
            }
        }
    }

    fun jumpToActiveFootnote() {
        val state = uiState.value
        val def = state.activeFootnote ?: return
        val targetBlockIndex = def.targetBlockIndex ?: return
        val parsed = state.parsedDocument ?: return
        val paginated = state.paginatedDocument ?: return

        val currentPageObj = paginated.pages.getOrNull(state.currentReaderPage)
        val originCharOffset = currentPageObj?.startCharOffset ?: anchoredCharOffset ?: 0
        val originPageNumber = if (state.isEffectiveReaderPaginated) {
            (paginated.provisionalBookPageEstimate?.pageOffset ?: 0) + state.currentReaderPage + 1
        } else {
            null
        }
        val anchor = state.footnoteReturnAnchor ?: ReaderReturnAnchor(
            charOffset = originCharOffset,
            sourcePageNumber = originPageNumber,
            sourceProgress = state.anchoredProgress,
        )

        val targetGlobalOffset = parsed.globalCharOffset(targetBlockIndex, def.targetCharOffset)
        val inCurrentWindow = isCharOffsetInPaginatedRange(paginated, targetGlobalOffset)
        val targetPage = if (inCurrentWindow) paginated.pageIndexForCharOffset(targetGlobalOffset) else 0

        uiState.update {
            it.copy(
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
                footnoteReturnAnchor = anchor,
                readerJumpSeq = it.readerJumpSeq + 1L,
            )
        }
        if (inCurrentWindow) {
            goToReaderPageInternal(
                pageIndex = targetPage,
                recordPaceSample = false,
                explicitCharOffset = targetGlobalOffset,
                suppressProgressSync = true,
                suppressAutoPromote = true,
            )
        } else {
            anchoredCharOffset = targetGlobalOffset
            sessionController.notifyReaderVisibilityChanged(uiState.value)
            lastPaginationRequestKey = null
            repaginateLastViewportIfOpen()
        }
    }

    fun returnFromFootnoteJump() {
        val state = uiState.value
        val anchor = state.footnoteReturnAnchor ?: return
        val paginated = state.paginatedDocument
        val inCurrentWindow = paginated != null && isCharOffsetInPaginatedRange(paginated, anchor.charOffset)
        val targetPage = if (inCurrentWindow) paginated!!.pageIndexForCharOffset(anchor.charOffset) else state.currentReaderPage
        uiState.update {
            it.copy(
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
                wordLookupSheet = null,
                footnoteReturnAnchor = null,
                readerJumpSeq = it.readerJumpSeq + 1L,
            )
        }
        if (paginated != null) {
            if (inCurrentWindow) {
                goToReaderPageInternal(
                    pageIndex = targetPage,
                    recordPaceSample = false,
                    explicitCharOffset = anchor.charOffset,
                    suppressAutoPromote = true,
                )
            } else {
                anchoredCharOffset = anchor.charOffset
                sessionController.notifyReaderVisibilityChanged(uiState.value)
                lastPaginationRequestKey = null
                repaginateLastViewportIfOpen()
            }
        } else {
            anchoredCharOffset = anchor.charOffset
            sessionController.notifyReaderVisibilityChanged(uiState.value)
        }
    }

    fun dismissFootnoteReturnAnchor() {
        val state = uiState.value
        if (state.footnoteReturnAnchor == null) return
        val paginated = state.paginatedDocument
        val dualPane = state.isEffectiveDualPane
        val resolvedProgress = paginated?.progressForPage(state.currentReaderPage, dualPane = dualPane)
            ?: state.anchoredProgress
        uiState.update {
            it.copy(
                footnoteReturnAnchor = null,
                anchoredProgress = resolvedProgress,
            )
        }
    }

    fun jumpToBacklink(targetBlockIndex: Int, targetCharOffset: Int) {
        val state = uiState.value
        val parsed = state.parsedDocument ?: return
        val paginated = state.paginatedDocument ?: return
        val currentStartCharOffset = paginated.pages.getOrNull(state.currentReaderPage)?.startCharOffset ?: 0
        val targetGlobalOffset = parsed.globalCharOffset(targetBlockIndex, targetCharOffset)
        val inCurrentWindow = isCharOffsetInPaginatedRange(paginated, targetGlobalOffset)
        val targetPage = if (inCurrentWindow) paginated.pageIndexForCharOffset(targetGlobalOffset) else 0
        val newProgress = if (!inCurrentWindow) progressForOutOfWindowOffset(paginated, targetGlobalOffset) else null
        uiState.update {
            it.copy(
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
                wordLookupSheet = null,
                footnoteReturnAnchor = null,
                readerJumpSeq = it.readerJumpSeq + 1L,
                anchoredProgress = newProgress ?: it.anchoredProgress,
            )
        }
        if (inCurrentWindow) {
            goToReaderPageInternal(
                pageIndex = targetPage,
                recordPaceSample = false,
                explicitCharOffset = targetGlobalOffset,
            )
        } else {
            anchoredCharOffset = targetGlobalOffset
            retargetJumpOutOfWindow(
                previousPage = state.currentReaderPage,
                currentStartCharOffset = currentStartCharOffset,
                targetOffset = targetGlobalOffset,
                newProgress = newProgress!!,
                dualPane = state.isEffectiveDualPane,
            )
        }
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
        consumePendingRemoteBookProgressIfReady()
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
        val wasPaginating = paginateJob?.isActive == true
        paginateJob?.cancel()
        paginateJob = null
        lastPaginationRequestKey = null
        sessionController.cancelTimersAndPace()
        sessionController.clearDirtyProgress(doc.id)
        anchoredCharOffset = 0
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
            repaginateLastViewportIfOpen()
        }
        sessionController.ensureBookSessionActive(updatedState)
        val paginated = updatedState.paginatedDocument
        if (paginated != null && updatedState.activeDoc?.id == doc.id) {
            sessionController.onPaginationDisplayed(
                parsedDocId = doc.id,
                activeDoc = updatedState.activeDoc,
                resolvedPage = 0,
                spreadChars = spreadCharCount(paginated, 0, updatedState.isEffectiveDualPane),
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
                        lastPaginationRequestKey = null
                        anchoredCharOffset = 0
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
                        repaginateLastViewportIfOpen()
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
            ?: anchoredCharOffset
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
        paginateJob?.cancel()
        fetchFullArticleJob?.cancel()
        fetchFullArticleJob = null
        feedAutoFullTextJob?.cancel()
        feedAutoFullTextJob = null
        publicShareJob?.cancel()
        publicShareJob = null
        remoteProgressCheckJob?.cancel()
        remoteProgressCheckJob = null
        pendingRemoteBookProgress = null
        pendingOfflineRemoteCheckDocId = null
        lastRemoteCheckDocId = null
        lastRemoteCheckStartedMs = 0L
        dismissedRemoteProgressByDocId.clear()
        lastViewportSpec = null
        lastPaginationRequestKey = null
        anchoredCharOffset = null
        autoPromotedDocId = null
        clearImageDownloadTokens()
        pageLayoutEngine.clearCache()
    }

    fun openToc() {
        val doc = uiState.value.activeDoc ?: return
        if (!doc.isBook) return
        uiState.update {
            it.clearReaderOverlays(showOverlay = it.showOverlay).copy(
                route = AppRoute.Toc(doc.id),
            )
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun setTocPage(page: Int) {
        uiState.update { cur ->
            val maxPage = (cur.tocTotalPages - 1).coerceAtLeast(0)
            cur.copy(tocPage = page.coerceIn(0, maxPage))
        }
    }

    fun setTocTotalPages(totalPages: Int) {
        val safe = totalPages.coerceAtLeast(1)
        uiState.update { cur ->
            cur.copy(
                tocTotalPages = safe,
                tocPage = cur.tocPage.coerceIn(0, safe - 1),
            )
        }
    }

    fun jumpToTocEntry(entry: TocEntry) {
        val state = uiState.value
        val docId = state.activeDoc?.id ?: return
        val paginated = state.paginatedDocument
        val currentStartCharOffset = paginated?.pages?.getOrNull(state.currentReaderPage)?.startCharOffset ?: 0
        val globalOffset = state.parsedDocument?.globalCharOffset(entry.blockIndex, entry.charOffset)
            ?: entry.charOffset
        anchoredCharOffset = globalOffset
        val inCurrentWindow = paginated != null && isCharOffsetInPaginatedRange(paginated, globalOffset)
        val targetPage = if (inCurrentWindow) paginated!!.pageIndexForCharOffset(globalOffset) else 0
        val newProgress = if (paginated != null && !inCurrentWindow) {
            progressForOutOfWindowOffset(paginated, globalOffset)
        } else {
            null
        }
        uiState.update {
            it.clearReaderOverlays(clearSelectedLink = false, clearFootnoteReturnAnchor = true).copy(
                route = AppRoute.Reader(docId),
                readerJumpSeq = it.readerJumpSeq + 1L,
                anchoredProgress = newProgress ?: it.anchoredProgress,
            )
        }
        sessionController.ensureBookSessionActive(uiState.value)
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        if (paginated != null) {
            if (inCurrentWindow) {
                goToReaderPageInternal(
                    pageIndex = targetPage,
                    recordPaceSample = false,
                    explicitCharOffset = globalOffset,
                )
            } else {
                retargetJumpOutOfWindow(
                    previousPage = state.currentReaderPage,
                    currentStartCharOffset = currentStartCharOffset,
                    targetOffset = globalOffset,
                    newProgress = newProgress!!,
                    dualPane = state.isEffectiveDualPane,
                )
            }
        } else if (paginateJob?.isActive == true) {
            lastPaginationRequestKey = null
            repaginateLastViewportIfOpen()
        }
    }

    fun repaginateLastViewportIfOpen() {
        if (uiState.value.parsedDocument == null) return
        val spec = lastViewportSpec ?: return
        paginateReaderViewport(
            viewportWidthPx = spec.widthPx,
            viewportHeightPx = spec.heightPx,
            density = spec.density,
            scaledDensity = spec.scaledDensity,
            footerReservePx = spec.footerReservePx,
            cutoutInsets = spec.cutoutInsets,
        )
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

    private fun pageCharCount(
        paginated: PaginatedDocument,
        pageIndex: Int,
    ): Int {
        val page = paginated.pages.getOrNull(pageIndex) ?: return 0
        return (page.endCharOffset - page.startCharOffset).coerceAtLeast(0)
    }

    private fun spreadCharCount(
        paginated: PaginatedDocument,
        pageIndex: Int,
        dualPane: Boolean,
    ): Int {
        val leftChars = pageCharCount(paginated, pageIndex)
        if (!dualPane) return leftChars
        return leftChars + pageCharCount(paginated, pageIndex + 1)
    }

    private fun defaultConfirmActionFor(doc: ReaderDocumentEntity): ConfirmAction = when {
        doc.isDoneBook -> ConfirmAction.READ_BOOK_AGAIN
        doc.isBook -> ConfirmAction.FINISH_BOOK
        doc.isArchived -> ConfirmAction.MOVE_TO_LATER
        else -> ConfirmAction.ARCHIVE_ARTICLE
    }

    fun checkActiveBookRemoteProgress(force: Boolean = false) {
        val state = uiState.value
        val doc = state.activeDoc ?: return
        if (state.route !is AppRoute.Reader || !doc.isBook || doc.isDoneBook) return
        if (accountStore.bindingFor(TabSlot.BOOKS) == null ||
            !state.capabilitiesFor(TabSlot.BOOKS).supportsRemoteProgressSync
        ) {
            return
        }
        if (!isNetworkOnline()) {
            pendingOfflineRemoteCheckDocId = doc.id
            return
        }
        if (remoteProgressCheckJob?.isActive == true && lastRemoteCheckDocId == doc.id) {
            return
        }
        val now = nowMs()
        if (!force &&
            lastRemoteCheckDocId == doc.id &&
            (now - lastRemoteCheckStartedMs) in 0L until REMOTE_PROGRESS_CHECK_DEDUP_MS
        ) {
            return
        }
        pendingOfflineRemoteCheckDocId = null
        lastRemoteCheckDocId = doc.id
        lastRemoteCheckStartedMs = now
        remoteProgressCheckJob?.cancel()
        val targetDocId = doc.id
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val remote = syncCoordinator.fetchRemoteBookProgress(targetDocId)
                if (remoteProgressCheckJob === job && remote != null) {
                    onRemoteBookProgressObserved(targetDocId, remote)
                }
            } finally {
                if (remoteProgressCheckJob === job) {
                    remoteProgressCheckJob = null
                }
            }
        }
        remoteProgressCheckJob = job
        job.start()
    }

    fun onNetworkReconnected() {
        val state = uiState.value
        val doc = state.activeDoc ?: return
        if (state.route !is AppRoute.Reader || !doc.isBook || doc.isDoneBook) return
        val wasPendingOffline = pendingOfflineRemoteCheckDocId == doc.id
        checkActiveBookRemoteProgress(force = wasPendingOffline)
    }

    fun onRemoteBookProgressObserved(
        docId: String,
        remoteState: RemoteProgressState,
    ) {
        val remoteProgress = remoteState.readingProgress
            .takeIf { it.isFinite() }
            ?.coerceIn(0f, 1f)
            ?: return
        val remoteUpdatedAtMs = remoteState.remoteUpdatedAtMs.coerceAtLeast(0L)
        evaluateRemoteBookProgress(
            docId = docId,
            remoteProgress = remoteProgress,
            remoteUpdatedAtMs = remoteUpdatedAtMs,
        )
    }

    private fun hasBlockingOverlayForRemoteSync(state: ReaderUiState): Boolean =
        state.showFormattingSheet ||
            state.confirmAction != ConfirmAction.NONE ||
            state.selectedLinkUrl != null ||
            state.shareSheetState != null ||
            state.activeFootnoteId != null ||
            state.activeTableBlockIndex != null ||
            state.activeImageBlockIndex != null ||
            state.activeImageAlt != null ||
            state.wordLookupSheet != null

    private fun stashPendingRemoteBookProgress(
        docId: String,
        remoteProgress: Float,
        remoteUpdatedAtMs: Long,
    ) {
        val prev = pendingRemoteBookProgress
        if (prev == null ||
            prev.docId != docId ||
            remoteProgress > prev.remoteProgress ||
            remoteUpdatedAtMs > prev.remoteUpdatedAtMs
        ) {
            pendingRemoteBookProgress = PendingRemoteBookProgress(
                docId = docId,
                remoteProgress = remoteProgress,
                remoteUpdatedAtMs = remoteUpdatedAtMs,
            )
        }
    }

    fun consumePendingRemoteBookProgressIfReady() {
        val pending = pendingRemoteBookProgress ?: return
        val state = uiState.value
        if (!state.route.isDocumentSessionRoute() || state.activeDoc?.id != pending.docId) {
            pendingRemoteBookProgress = null
            return
        }
        if (state.route !is AppRoute.Reader ||
            state.parsedDocument == null ||
            state.paginatedDocument == null ||
            hasBlockingOverlayForRemoteSync(state)
        ) {
            return
        }
        pendingRemoteBookProgress = null
        evaluateRemoteBookProgress(
            docId = pending.docId,
            remoteProgress = pending.remoteProgress,
            remoteUpdatedAtMs = pending.remoteUpdatedAtMs,
        )
    }

    private fun evaluateRemoteBookProgress(
        docId: String,
        remoteProgress: Float,
        remoteUpdatedAtMs: Long,
    ) {
        val state = uiState.value
        val doc = state.activeDoc
        if (!state.route.isDocumentSessionRoute() ||
            doc == null ||
            doc.id != docId ||
            !doc.isBook ||
            doc.isDoneBook ||
            state.documentLoadError != null
        ) {
            return
        }
        val parsed = state.parsedDocument
        val paginated = state.paginatedDocument
        if (state.route !is AppRoute.Reader ||
            parsed == null ||
            paginated == null ||
            paginated.pages.isEmpty()
        ) {
            stashPendingRemoteBookProgress(docId, remoteProgress, remoteUpdatedAtMs)
            return
        }

        // If this device has unsynced local navigation/scrub (e.g. TOC jump backward while online),
        // ignore stale server positions whose server timestamp has not advanced past what we knew.
        if (sessionController.hasDirtyProgressFor(docId) && remoteUpdatedAtMs <= doc.remoteUpdatedAtMs) {
            return
        }

        val dismissed = dismissedRemoteProgressByDocId[docId]
        if (dismissed != null &&
            remoteProgress <= dismissed.remoteProgress + REMOTE_PROGRESS_EPSILON &&
            (remoteUpdatedAtMs <= 0L || remoteUpdatedAtMs <= dismissed.remoteUpdatedAtMs)
        ) {
            return
        }

        val totalChars = parsed.totalChars.coerceAtLeast(1)
        val targetCharOffset = (remoteProgress * totalChars).roundToInt().coerceIn(0, totalChars)
        val currentPageIdx = state.currentReaderPage.coerceIn(0, paginated.pages.lastIndex)
        val visibleEndPageIdx = if (state.isEffectiveDualPane) {
            minOf(currentPageIdx + 1, paginated.pages.lastIndex)
        } else {
            currentPageIdx
        }
        val currentStartPage = paginated.pages[currentPageIdx]
        val currentEndPage = paginated.pages[visibleEndPageIdx]
        val currentProgress = state.anchoredProgress.coerceIn(0f, 1f)

        val isLaterRemotePosition = !currentEndPage.isFinalPage &&
            remoteProgress >= currentProgress + MIN_REMOTE_PROGRESS_DELTA &&
            targetCharOffset >= currentEndPage.endCharOffset &&
            targetCharOffset > currentStartPage.startCharOffset
        if (!isLaterRemotePosition) {
            if (state.remoteProgressSyncSheet?.docId == docId) {
                uiState.update { cur ->
                    if (cur.remoteProgressSyncSheet?.docId == docId) {
                        cur.copy(remoteProgressSyncSheet = null)
                    } else {
                        cur
                    }
                }
                sessionController.notifyReaderVisibilityChanged(uiState.value)
            }
            return
        }

        if (hasBlockingOverlayForRemoteSync(state)) {
            stashPendingRemoteBookProgress(docId, remoteProgress, remoteUpdatedAtMs)
            return
        }

        val existingSheet = state.remoteProgressSyncSheet
        if (existingSheet != null &&
            existingSheet.docId == docId &&
            existingSheet.remoteProgress >= remoteProgress - REMOTE_PROGRESS_EPSILON
        ) {
            return
        }

        val currentChapter = resolveChapterTitleForCharOffset(parsed, currentStartPage.startCharOffset)
        val targetChapter = resolveChapterTitleForCharOffset(parsed, targetCharOffset)

        uiState.update { cur ->
            if (cur.route !is AppRoute.Reader || cur.activeDoc?.id != docId) {
                cur
            } else {
                cur.copy(
                    showOverlay = false,
                    remoteProgressSyncSheet = RemoteProgressSyncSheetState(
                        docId = docId,
                        currentProgress = currentProgress,
                        remoteProgress = remoteProgress,
                        remoteUpdatedAtMs = remoteUpdatedAtMs,
                        currentChapterTitle = currentChapter,
                        targetChapterTitle = targetChapter,
                    ),
                )
            }
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
    }

    fun dismissRemoteProgressSyncSheet() {
        val state = uiState.value
        val sheet = state.remoteProgressSyncSheet ?: return
        val localProgress = state.anchoredProgress.coerceIn(0f, 1f)
        dismissedRemoteProgressByDocId[sheet.docId] = DismissedRemoteProgress(
            remoteProgress = sheet.remoteProgress,
            remoteUpdatedAtMs = sheet.remoteUpdatedAtMs,
        )
        if (pendingRemoteBookProgress?.docId == sheet.docId) {
            pendingRemoteBookProgress = null
        }
        uiState.update { cur ->
            val updatedActive = cur.activeDoc?.let { active ->
                if (active.id == sheet.docId &&
                    kotlin.math.abs(active.readingProgress - localProgress) >= 1e-4f
                ) {
                    active.copy(readingProgress = localProgress)
                } else {
                    active
                }
            }
            if (cur.remoteProgressSyncSheet == null && updatedActive === cur.activeDoc) {
                cur
            } else {
                cur.copy(
                    activeDoc = updatedActive,
                    remoteProgressSyncSheet = null,
                )
            }
        }
        sessionController.notifyReaderVisibilityChanged(uiState.value)
        // Preserve the user's chosen local position in Room if a background catalog sync had
        // already written the remote progress, without overwriting the server.
        scope.launch {
            val stored = withContext(ioDispatcher) { documentDao.getById(sheet.docId) }
            if (stored != null &&
                stored.isBook &&
                !stored.isDoneBook &&
                kotlin.math.abs(stored.readingProgress - localProgress) >= 1e-4f
            ) {
                syncCoordinator.recordReadingProgress(
                    docId = sheet.docId,
                    progress = localProgress,
                    enqueueSync = false,
                )
            }
        }
    }

    fun jumpToRemoteSyncedProgress() {
        val state = uiState.value
        val sheet = state.remoteProgressSyncSheet ?: return
        val doc = state.activeDoc
        if (doc == null || doc.id != sheet.docId) {
            dismissRemoteProgressSyncSheet()
            return
        }
        if (pendingRemoteBookProgress?.docId == doc.id) {
            pendingRemoteBookProgress = null
        }
        dismissedRemoteProgressByDocId.remove(doc.id)

        val parsed = state.parsedDocument
        val paginated = state.paginatedDocument
        val remoteProgress = sheet.remoteProgress.coerceIn(0f, 1f)
        val targetCharOffset = parsed?.let {
            (remoteProgress * it.totalChars.coerceAtLeast(1)).roundToInt().coerceIn(0, it.totalChars)
        }
        anchoredCharOffset = targetCharOffset
        val dualPane = state.isEffectiveDualPane
        val inWindow = paginated != null &&
            targetCharOffset != null &&
            isCharOffsetInPaginatedRange(paginated, targetCharOffset)
        val resolvedInWindowPage = if (inWindow) {
            val raw = paginated!!.pageIndexForCharOffset(targetCharOffset!!)
            if (dualPane) raw - (raw % 2) else raw
        } else {
            null
        }
        val promoteFromWtr = doc.isBook &&
            doc.resolvedBookStatus == BookStatus.WANT_TO_READ &&
            remoteProgress > 0f &&
            autoPromotedDocId != doc.id
        val now = nowMs()
        val effectiveReadMs = maxOf(doc.lastReadAtMs, sheet.remoteUpdatedAtMs, now)

        uiState.update { cur ->
            if (cur.activeDoc?.id != doc.id) {
                cur.copy(remoteProgressSyncSheet = null)
            } else {
                val updatedDoc = cur.activeDoc.copy(
                    location = if (promoteFromWtr) DocumentLocations.LATER else cur.activeDoc.location,
                    shelf = if (promoteFromWtr) BookStatus.READING.mcpShelf else cur.activeDoc.shelf,
                    readingProgress = remoteProgress,
                    remoteUpdatedAtMs = maxOf(cur.activeDoc.remoteUpdatedAtMs, sheet.remoteUpdatedAtMs),
                    lastReadAtMs = effectiveReadMs,
                    sortTimestampMs = maxOf(cur.activeDoc.sortTimestampMs, effectiveReadMs, cur.activeDoc.addedAtMs),
                )
                cur.clearReaderOverlays(clearFootnoteReturnAnchor = true).copy(
                    activeDoc = updatedDoc,
                    lastReadBookId = if (promoteFromWtr) doc.id else cur.lastReadBookId,
                    currentReaderPage = resolvedInWindowPage ?: cur.currentReaderPage,
                    anchoredProgress = remoteProgress,
                    readerJumpSeq = cur.readerJumpSeq + 1L,
                )
            }
        }
        if (promoteFromWtr) {
            autoPromotedDocId = doc.id
            preferences.setLastReadBookId(doc.id)
            sessionController.ensureBookSessionActive(uiState.value)
        }
        val latestState = uiState.value
        val activeDocNow = latestState.activeDoc ?: doc
        val spreadChars = if (resolvedInWindowPage != null && paginated != null) {
            spreadCharCount(paginated, resolvedInWindowPage, dualPane)
        } else {
            0
        }
        sessionController.onRemoteProgressSynced(
            doc = activeDocNow,
            newProgress = remoteProgress,
            targetPage = resolvedInWindowPage,
            spreadChars = spreadChars,
            newCharOffset = targetCharOffset,
            state = latestState,
        )
        if (!inWindow) {
            lastPaginationRequestKey = null
            repaginateLastViewportIfOpen()
        }
        scope.launch {
            syncCoordinator.adoptRemoteReadingProgress(
                docId = doc.id,
                progress = remoteProgress,
                remoteUpdatedAtMs = sheet.remoteUpdatedAtMs,
            )
            if (promoteFromWtr) {
                syncCoordinator.setBookStatus(
                    docId = doc.id,
                    status = BookStatus.READING,
                    preserveProgressOverride = true,
                )
            }
        }
    }

    companion object {
        internal const val MIN_REMOTE_PROGRESS_DELTA = 0.001f
        private const val REMOTE_PROGRESS_EPSILON = 0.0005f
        private const val REMOTE_PROGRESS_CHECK_DEDUP_MS = 2_000L

        internal fun resolveChapterTitleForCharOffset(
            parsed: ParsedDocument,
            charOffset: Int,
        ): String? {
            if (parsed.toc.isEmpty()) return null
            val clamped = charOffset.coerceIn(0, parsed.totalChars.coerceAtLeast(0))
            var bestTitle: String? = null
            var bestOffset = -1
            for (entry in parsed.toc) {
                val entryOffset = parsed.globalCharOffset(entry.blockIndex, entry.charOffset)
                if (entryOffset <= clamped && entryOffset >= bestOffset) {
                    val clean = entry.title.trim()
                    if (clean.isNotEmpty()) {
                        bestTitle = clean
                        bestOffset = entryOffset
                    }
                }
            }
            return bestTitle
        }
    }
}
