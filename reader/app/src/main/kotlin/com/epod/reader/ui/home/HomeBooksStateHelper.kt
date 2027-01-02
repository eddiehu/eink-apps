package com.epod.reader.ui.home

import com.epod.reader.backends.model.BackendException
import com.epod.reader.data.prefs.AppPreferences
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.sync.SyncCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.epod.reader.ui.ReaderViewModel
import com.epod.reader.ui.reader.isDocumentSessionRoute
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderUiState

/**
 * Coordinates Books tab shelf/sort/view/series organization, book detail sheets,
 * status transitions, download/favorite toggles, and deleted-book eviction for [ReaderViewModel].
 */
internal class HomeBooksStateHelper(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val syncCoordinator: SyncCoordinator,
    private val favoriteMutationQueue: FavoriteMutationQueue,
    private val nowMs: () -> Long,
    private val uiState: MutableStateFlow<ReaderUiState>,
    private val mergeLoadedActiveDoc: (ReaderDocumentEntity, ReaderDocumentEntity) -> ReaderDocumentEntity,
    private val resetHomeScrollPosition: (HomeSlice) -> Int,
    private val resetSeriesScrollIfOpen: (String?, Int) -> Int,
    private val zeroScrollOffsetKeepingIndex: (HomeSlice) -> Int?,
    private val cancelReaderJobsAndCaches: () -> Unit,
    private val resetReaderToHomeState: (((ReaderUiState) -> ReaderUiState) -> Unit),
    private val restartActiveFinishedBook: (ReaderDocumentEntity) -> Unit,
    private val ensureBookSessionActive: (ReaderUiState) -> Unit,
    private val resolveReaderModes: (ReaderUiState) -> ReaderUiState,
    private val clearBookAutoPromote: () -> Unit,
    private val resetAnchoredCharOffsetToZero: () -> Unit,
    private val refreshStorageStatsIfSettingsOpen: () -> Unit,
    private val removeBookFromDeferredSnapshot: (String) -> Unit,
    private val clearDirtyProgress: (String) -> Unit = {},
) {
    fun selectBookShelfFilter(filter: BookShelfFilter) {
        val current = uiState.value
        if (current.bookShelfFilter == filter) {
            preferences.setBookShelfFilter(filter)
            return
        }
        val nextBooksGen = resetHomeScrollPosition(HomeSlice.BOOKS)
        val nextSeriesGen = resetSeriesScrollIfOpen(
            current.openedSeriesKey,
            current.seriesBooksScrollResetGeneration,
        )
        uiState.update { cur ->
            cur.copy(
                bookShelfFilter = filter,
                booksPage = 0,
                booksScrollResetGeneration = nextBooksGen,
                openedSeriesKey = null,
                openedSeriesBooks = emptyList(),
                seriesBooksPage = 0,
                seriesBooksScrollResetGeneration = nextSeriesGen,
                selectedBookForDetails = null,
            ).withOrganizedBooks()
        }
        preferences.setBookShelfFilter(filter)
    }

    fun selectBookSortOption(option: BookSortOption) {
        val current = uiState.value
        if (current.bookSortOption == option) {
            preferences.setBookSortOption(option)
            return
        }
        val nextBooksGen = resetHomeScrollPosition(HomeSlice.BOOKS)
        uiState.update { cur ->
            cur.copy(
                bookSortOption = option,
                booksPage = 0,
                booksScrollResetGeneration = nextBooksGen,
            ).withOrganizedBooks()
        }
        preferences.setBookSortOption(option)
    }

    fun selectBookViewMode(mode: BookViewMode) {
        val current = uiState.value
        if (current.bookViewMode == mode) {
            preferences.setBookViewMode(mode)
            return
        }
        val nextBooksGen = zeroScrollOffsetKeepingIndex(HomeSlice.BOOKS)
        val nextSeriesGen = zeroScrollOffsetKeepingIndex(HomeSlice.BOOKS_SERIES)
        uiState.update { cur ->
            if (cur.bookViewMode == mode) {
                cur
            } else {
                val oldSize = HomePaginationHelper.booksPageSize(cur.bookViewMode)
                val newSize = HomePaginationHelper.booksPageSize(mode)
                cur.copy(
                    bookViewMode = mode,
                    booksPage = (cur.booksPage * oldSize) / newSize,
                    booksScrollResetGeneration = nextBooksGen ?: cur.booksScrollResetGeneration,
                    seriesBooksPage = (cur.seriesBooksPage * oldSize) / newSize,
                    seriesBooksScrollResetGeneration = nextSeriesGen ?: cur.seriesBooksScrollResetGeneration,
                ).withOrganizedBooks()
            }
        }
        preferences.setBookViewMode(mode)
    }

    fun setBookPinReadingFirst(enabled: Boolean) {
        val current = uiState.value
        if (current.bookPinReadingFirst == enabled) {
            preferences.setBookPinReadingFirst(enabled)
            return
        }
        val nextBooksGen = resetHomeScrollPosition(HomeSlice.BOOKS)
        uiState.update { cur ->
            cur.copy(
                bookPinReadingFirst = enabled,
                booksPage = 0,
                booksScrollResetGeneration = nextBooksGen,
            ).withOrganizedBooks()
        }
        preferences.setBookPinReadingFirst(enabled)
    }

    fun setBookStackSeries(enabled: Boolean) {
        val current = uiState.value
        if (current.bookStackSeries == enabled) {
            preferences.setBookStackSeries(enabled)
            return
        }
        val nextBooksGen = resetHomeScrollPosition(HomeSlice.BOOKS)
        val nextSeriesGen = if (!enabled) {
            resetSeriesScrollIfOpen(current.openedSeriesKey, current.seriesBooksScrollResetGeneration)
        } else {
            current.seriesBooksScrollResetGeneration
        }
        uiState.update { cur ->
            cur.copy(
                bookStackSeries = enabled,
                booksPage = 0,
                booksScrollResetGeneration = nextBooksGen,
                openedSeriesKey = if (enabled) cur.openedSeriesKey else null,
                openedSeriesBooks = if (enabled) cur.openedSeriesBooks else emptyList(),
                seriesBooksPage = if (enabled) cur.seriesBooksPage else 0,
                seriesBooksScrollResetGeneration = if (enabled) cur.seriesBooksScrollResetGeneration else nextSeriesGen,
            ).withOrganizedBooks()
        }
        preferences.setBookStackSeries(enabled)
    }

    fun setBooksSortSheetVisible(visible: Boolean) {
        uiState.update { cur ->
            cur.copy(
                showBooksSortSheet = visible,
                selectedBookForDetails = if (visible) null else cur.selectedBookForDetails,
            )
        }
    }

    fun openSeriesStack(seriesKey: String) {
        val cleanKey = BookLibraryOrganizer.normalizeSeriesKey(seriesKey)
        if (cleanKey.isEmpty()) return
        val seriesBooks = BookLibraryOrganizer.expandSeries(uiState.value.books, cleanKey)
        if (seriesBooks.isEmpty()) return
        val seriesGen = resetHomeScrollPosition(HomeSlice.BOOKS_SERIES)
        uiState.update { cur ->
            cur.copy(
                openedSeriesKey = cleanKey,
                openedSeriesBooks = seriesBooks,
                seriesBooksPage = 0,
                seriesBooksScrollResetGeneration = seriesGen,
                showBooksSortSheet = false,
                selectedBookForDetails = null,
            )
        }
    }

    fun closeSeriesStack() {
        if (uiState.value.openedSeriesKey == null) return
        val seriesGen = resetHomeScrollPosition(HomeSlice.BOOKS_SERIES)
        uiState.update { cur ->
            if (cur.openedSeriesKey == null) {
                cur
            } else {
                cur.copy(
                    openedSeriesKey = null,
                    openedSeriesBooks = emptyList(),
                    seriesBooksPage = 0,
                    seriesBooksScrollResetGeneration = seriesGen,
                ).withOrganizedBooks()
            }
        }
    }

    fun openBookDetails(docId: String) {
        val book = uiState.value.books.firstOrNull { it.id == docId } ?: return
        uiState.update { cur ->
            cur.copy(
                selectedBookForDetails = book,
                showBooksSortSheet = false,
            )
        }
    }

    fun closeBookDetails() {
        uiState.update { cur ->
            if (cur.selectedBookForDetails == null) cur else cur.copy(selectedBookForDetails = null)
        }
    }

    fun setBookStatus(docId: String, status: BookStatus) {
        val state = uiState.value
        val activeDoc = state.activeDoc
        if (state.route.isDocumentSessionRoute() && activeDoc?.id == docId) {
            when {
                status == BookStatus.FINISHED || status == BookStatus.DID_NOT_FINISH -> {
                    val progressToSave = if (!activeDoc.isDoneBook) state.anchoredProgress else null
                    if (preferences.lastReadBookIdFlow.value == docId) {
                        preferences.setLastReadBookId(null)
                    }
                    cancelReaderJobsAndCaches()
                    clearDirtyProgress(docId)
                    resetReaderToHomeState { homeState ->
                        val updatedBooks = homeState.books.map { existing ->
                            if (existing.id == docId) {
                                existing.copy(
                                    location = status.targetLocation,
                                    shelf = status.mcpShelf,
                                    readingProgress = if (status == BookStatus.FINISHED) {
                                        1f
                                    } else {
                                        progressToSave ?: existing.readingProgress
                                    },
                                )
                            } else {
                                existing
                            }
                        }
                        homeState.copy(lastReadBookId = preferences.lastReadBookIdFlow.value)
                            .withOrganizedBooks(updatedBooks)
                    }
                    scope.launch {
                        if (progressToSave != null && status == BookStatus.DID_NOT_FINISH) {
                            syncCoordinator.recordReadingProgress(docId, progressToSave, enqueueSync = false)
                        }
                        syncCoordinator.setBookStatus(docId, status)
                        refreshStorageStatsIfSettingsOpen()
                    }
                    return
                }

                status == BookStatus.READING && activeDoc.isDoneBook -> {
                    restartActiveFinishedBook(activeDoc)
                    return
                }

                else -> {
                    clearDirtyProgress(docId)
                    if (status == BookStatus.WANT_TO_READ) {
                        clearBookAutoPromote()
                    }
                    if (status == BookStatus.READING) {
                        preferences.setLastReadBookId(docId)
                    } else if (preferences.lastReadBookIdFlow.value == docId) {
                        preferences.setLastReadBookId(null)
                    }
                    val preservedProgress = when {
                        status == BookStatus.WANT_TO_READ && activeDoc.isFinishedBook -> 0f
                        activeDoc.isDnfBook -> activeDoc.readingProgress.coerceIn(0f, 1f)
                        else -> state.anchoredProgress.coerceIn(0f, 1f)
                    }
                    val resetPageForFinishedWtr = status == BookStatus.WANT_TO_READ && activeDoc.isFinishedBook
                    if (resetPageForFinishedWtr) {
                        resetAnchoredCharOffsetToZero()
                    }
                    val now = nowMs()
                    val nextLastReadAt = if (status == BookStatus.READING) now else activeDoc.lastReadAtMs
                    val nextLastReadBookId = preferences.lastReadBookIdFlow.value
                    uiState.update { cur ->
                        if (cur.activeDoc?.id != docId) {
                            cur
                        } else {
                            resolveReaderModes(
                                cur.copy(
                                    activeDoc = cur.activeDoc.copy(
                                        location = status.targetLocation,
                                        shelf = status.mcpShelf,
                                        readingProgress = preservedProgress,
                                        lastReadAtMs = nextLastReadAt,
                                        sortTimestampMs = maxOf(nextLastReadAt, cur.activeDoc.addedAtMs),
                                    ),
                                    lastReadBookId = nextLastReadBookId,
                                    currentReaderPage = if (resetPageForFinishedWtr) 0 else cur.currentReaderPage,
                                    anchoredProgress = if (resetPageForFinishedWtr) 0f else cur.anchoredProgress,
                                    showFormattingSheet = false,
                                    confirmAction = ConfirmAction.NONE,
                                ).withOrganizedBooks(),
                            )
                        }
                    }
                    if (status == BookStatus.READING) {
                        ensureBookSessionActive(uiState.value)
                    }
                    scope.launch {
                        if (!activeDoc.isDoneBook) {
                            syncCoordinator.recordReadingProgress(docId, preservedProgress, enqueueSync = false)
                        }
                        syncCoordinator.setBookStatus(docId, status)
                    }
                    return
                }
            }
        }

        if (status == BookStatus.READING) {
            preferences.setLastReadBookId(docId)
        } else if (preferences.lastReadBookIdFlow.value == docId) {
            preferences.setLastReadBookId(null)
        }
        scope.launch {
            val updated = syncCoordinator.setBookStatus(docId, status)
            if (updated != null) {
                uiState.update { cur ->
                    if (cur.selectedBookForDetails?.id == docId) {
                        cur.copy(selectedBookForDetails = updated)
                    } else {
                        cur
                    }
                }
            }
            refreshStorageStatsIfSettingsOpen()
        }
    }

    fun downloadBookNow(docId: String) {
        scope.launch {
            try {
                syncCoordinator.downloadDocumentNow(docId)
            } catch (err: CancellationException) {
                throw err
            } catch (_: BackendException.Deleted) {
                evictDeletedBookFromUiState(docId)
            } catch (_: Exception) {
                // Keep existing book entry cleanly without crashing scope
            }
        }
    }

    fun removeBookDownload(docId: String) {
        scope.launch {
            syncCoordinator.removeBookDownload(docId)
        }
    }

    fun toggleBookFavorite(docId: String) {
        val book = uiState.value.selectedBookForDetails?.takeIf { it.id == docId }
            ?: uiState.value.books.firstOrNull { it.id == docId }
            ?: return
        val nextFavorite = favoriteMutationQueue.enqueueToggle(book) { targetDocId, latestDoc ->
            uiState.update { cur ->
                val updatedActive = cur.activeDoc?.let { active ->
                    if (active.id == targetDocId) mergeLoadedActiveDoc(active, latestDoc) else active
                }
                val updatedBooks = cur.books.map { existing ->
                    if (existing.id == targetDocId) {
                        existing.copy(isFavorite = latestDoc.isFavorite, tagsJson = latestDoc.tagsJson)
                    } else {
                        existing
                    }
                }
                cur.copy(activeDoc = updatedActive).withOrganizedBooks(updatedBooks)
            }
        }
        uiState.update { cur ->
            val updatedBooks = cur.books.map {
                if (it.id == docId) it.copy(isFavorite = nextFavorite) else it
            }
            cur.copy(
                selectedBookForDetails = cur.selectedBookForDetails?.let {
                    if (it.id == docId) it.copy(isFavorite = nextFavorite) else it
                },
            ).withOrganizedBooks(updatedBooks)
        }
    }

    fun evictDeletedBookFromUiState(docId: String) {
        if (preferences.lastReadBookIdFlow.value == docId) {
            preferences.setLastReadBookId(null)
        }
        removeBookFromDeferredSnapshot(docId)
        uiState.update { cur ->
            val updatedBooks = cur.books.filterNot { it.id == docId }
            val clearedDetails = if (cur.selectedBookForDetails?.id == docId) null else cur.selectedBookForDetails
            val nextLastReadId = if (cur.lastReadBookId == docId) null else cur.lastReadBookId
            cur.copy(
                selectedBookForDetails = clearedDetails,
                activeDownloads = cur.activeDownloads - docId,
                lastReadBookId = nextLastReadId,
            ).withOrganizedBooks(updatedBooks)
        }
    }
}

internal fun ReaderUiState.withOrganizedBooks(
    books: List<ReaderDocumentEntity> = this.books,
): ReaderUiState {
    val resolvedContinueReading = BookLibraryOrganizer.resolveContinueReadingBook(
        books = books,
        lastReadBookId = lastReadBookId,
    )
    val organizedResult = BookLibraryOrganizer.organizeWithShelfCounts(
        books = books,
        shelf = bookShelfFilter,
        sortOption = bookSortOption,
        pinReadingFirst = bookPinReadingFirst,
        stackSeries = bookStackSeries,
        continueReadingBookId = resolvedContinueReading?.id,
    )
    val shelfCounts = organizedResult.shelfCounts
    val organized = organizedResult.items
    val expanded = openedSeriesKey?.let { key ->
        BookLibraryOrganizer.expandSeries(books, key)
    }.orEmpty()
    val resolvedOpenedKey = if (openedSeriesKey != null && expanded.isEmpty()) null else openedSeriesKey
    val resolvedDetails = selectedBookForDetails?.let { selected ->
        books.firstOrNull { it.id == selected.id }
    }
    val pageSize = HomePaginationHelper.booksPageSize(bookViewMode)
    return copy(
        books = books,
        openedSeriesKey = resolvedOpenedKey,
        openedSeriesBooks = if (resolvedOpenedKey == null) emptyList() else expanded,
        organizedBooks = organized,
        bookShelfCounts = shelfCounts,
        continueReadingBook = resolvedContinueReading,
        selectedBookForDetails = resolvedDetails,
        booksPage = HomePaginationHelper.clampPage(booksPage, organized.size, pageSize),
        seriesBooksPage = if (resolvedOpenedKey == null) {
            0
        } else {
            HomePaginationHelper.clampPage(seriesBooksPage, expanded.size, pageSize)
        },
    )
}
