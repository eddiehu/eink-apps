package com.epod.reader.data.db

object BookLibraryOrganizer {

    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val LEADING_ARTICLE_REGEX = Regex("^(?:the|a|an)\\s+")
    private val NON_LETTER_DIGIT_REGEX = Regex("[^\\p{L}\\p{N}\\s]")

    fun normalizeSeriesKey(seriesName: String): String =
        seriesName.trim().lowercase().replace(MULTI_SPACE_REGEX, " ")

    fun normalizeTitleSortKey(title: String): String {
        val trimmed = title.trim().lowercase()
        if (trimmed.isEmpty()) return ""
        val withoutLeadingPunct = trimmed.dropWhile { !it.isLetterOrDigit() }
        val withoutArticle = LEADING_ARTICLE_REGEX.replaceFirst(withoutLeadingPunct, "")
        val cleaned = withoutArticle
            .replace("'", "")
            .replace("\u2019", "")
            .replace(NON_LETTER_DIGIT_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        return cleaned.ifEmpty { trimmed }
    }

    fun matchesShelf(book: ReaderDocumentEntity, shelf: BookShelfFilter): Boolean = when (shelf) {
        BookShelfFilter.ALL -> true
        BookShelfFilter.ACTIVE -> !book.isDoneBook
        BookShelfFilter.DONE -> book.isDoneBook
    }

    data class OrganizedLibraryResult(
        val items: List<BookLibraryItem>,
        val shelfCounts: Map<BookShelfFilter, Int>,
    )

    /**
     * Returns the visible library item count per shelf (respecting [stackSeries] grouping when
     * `openedSeriesKey == null`, matching the displayed `Shelf (N)` count).
     */
    fun computeShelfCounts(
        books: List<ReaderDocumentEntity>,
        stackSeries: Boolean,
        continueReadingBookId: String? = null,
    ): Map<BookShelfFilter, Int> {
        if (books.isEmpty()) {
            return BookShelfFilter.entries.associateWith { 0 }
        }
        val pinnedBook = resolvePinnedBook(books, continueReadingBookId)
            ?: return computeShelfCountsFromGroups(buildLibraryGroups(books, stackSeries))
        val remainingBooks = books.filterNot { it.id == pinnedBook.id }
        val remainingCounts = computeShelfCountsFromGroups(buildLibraryGroups(remainingBooks, stackSeries))
        return buildPinnedShelfCounts(remainingCounts)
    }

    fun computeSeriesCounts(books: List<ReaderDocumentEntity>): Map<String, Int> {
        if (books.isEmpty()) return emptyMap()
        val counts = LinkedHashMap<String, Int>()
        for (book in books) {
            if (!book.isBook) continue
            val key = normalizeSeriesKey(book.seriesName)
            if (key.isEmpty()) continue
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts
    }

    fun organize(
        books: List<ReaderDocumentEntity>,
        shelf: BookShelfFilter,
        sortOption: BookSortOption,
        pinReadingFirst: Boolean,
        stackSeries: Boolean,
        continueReadingBookId: String? = null,
    ): List<BookLibraryItem> {
        if (books.isEmpty()) return emptyList()
        val seriesCounts = computeSeriesCounts(books)
        val pinnedBook = resolvePinnedBook(books, continueReadingBookId)
        if (pinnedBook == null || shelf == BookShelfFilter.DONE) {
            return organizeFromGroups(
                grouped = buildLibraryGroups(books, stackSeries),
                shelf = shelf,
                sortOption = sortOption,
                pinReadingFirst = pinReadingFirst,
                seriesCounts = seriesCounts,
            )
        }
        val remainingBooks = books.filterNot { it.id == pinnedBook.id }
        val remainingItems = organizeFromGroups(
            grouped = buildLibraryGroups(remainingBooks, stackSeries),
            shelf = shelf,
            sortOption = sortOption,
            pinReadingFirst = pinReadingFirst,
            seriesCounts = seriesCounts,
        )
        val pinnedSeriesKey = normalizeSeriesKey(pinnedBook.seriesName)
        val pinnedItem = BookLibraryItem.SingleBook(
            book = pinnedBook,
            seriesKey = pinnedSeriesKey,
            seriesTotalCount = if (pinnedBook.isBook && pinnedSeriesKey.isNotEmpty()) {
                seriesCounts[pinnedSeriesKey] ?: 0
            } else {
                0
            },
        )
        return buildList(remainingItems.size + 1) {
            add(pinnedItem)
            addAll(remainingItems)
        }
    }

    fun organizeWithShelfCounts(
        books: List<ReaderDocumentEntity>,
        shelf: BookShelfFilter,
        sortOption: BookSortOption,
        pinReadingFirst: Boolean,
        stackSeries: Boolean,
        continueReadingBookId: String? = null,
    ): OrganizedLibraryResult {
        if (books.isEmpty()) {
            return OrganizedLibraryResult(
                items = emptyList(),
                shelfCounts = BookShelfFilter.entries.associateWith { 0 },
            )
        }
        val seriesCounts = computeSeriesCounts(books)
        val pinnedBook = resolvePinnedBook(books, continueReadingBookId)
        if (pinnedBook == null) {
            val grouped = buildLibraryGroups(books, stackSeries)
            return OrganizedLibraryResult(
                items = organizeFromGroups(
                    grouped = grouped,
                    shelf = shelf,
                    sortOption = sortOption,
                    pinReadingFirst = pinReadingFirst,
                    seriesCounts = seriesCounts,
                ),
                shelfCounts = computeShelfCountsFromGroups(grouped),
            )
        }
        val remainingBooks = books.filterNot { it.id == pinnedBook.id }
        val remainingGrouped = buildLibraryGroups(remainingBooks, stackSeries)
        val shelfCounts = buildPinnedShelfCounts(computeShelfCountsFromGroups(remainingGrouped))
        val items = if (shelf == BookShelfFilter.DONE) {
            organizeFromGroups(
                grouped = buildLibraryGroups(books, stackSeries),
                shelf = shelf,
                sortOption = sortOption,
                pinReadingFirst = pinReadingFirst,
                seriesCounts = seriesCounts,
            )
        } else {
            val remainingItems = organizeFromGroups(
                grouped = remainingGrouped,
                shelf = shelf,
                sortOption = sortOption,
                pinReadingFirst = pinReadingFirst,
                seriesCounts = seriesCounts,
            )
            val pinnedSeriesKey = normalizeSeriesKey(pinnedBook.seriesName)
            val pinnedItem = BookLibraryItem.SingleBook(
                book = pinnedBook,
                seriesKey = pinnedSeriesKey,
                seriesTotalCount = if (pinnedBook.isBook && pinnedSeriesKey.isNotEmpty()) {
                    seriesCounts[pinnedSeriesKey] ?: 0
                } else {
                    0
                },
            )
            buildList(remainingItems.size + 1) {
                add(pinnedItem)
                addAll(remainingItems)
            }
        }
        return OrganizedLibraryResult(
            items = items,
            shelfCounts = shelfCounts,
        )
    }

    private fun resolvePinnedBook(
        books: List<ReaderDocumentEntity>,
        continueReadingBookId: String?,
    ): ReaderDocumentEntity? {
        val cleanId = continueReadingBookId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return books.firstOrNull { it.id == cleanId && it.isBook && !it.isDoneBook }
    }

    private fun buildPinnedShelfCounts(
        remainingCounts: Map<BookShelfFilter, Int>,
    ): Map<BookShelfFilter, Int> {
        val counts = LinkedHashMap<BookShelfFilter, Int>(BookShelfFilter.entries.size)
        counts[BookShelfFilter.ALL] = remainingCounts.getValue(BookShelfFilter.ALL) + 1
        counts[BookShelfFilter.ACTIVE] = remainingCounts.getValue(BookShelfFilter.ACTIVE) + 1
        counts[BookShelfFilter.DONE] = remainingCounts.getValue(BookShelfFilter.DONE)
        return counts
    }

    private fun computeShelfCountsFromGroups(grouped: GroupedBooks): Map<BookShelfFilter, Int> {
        val counts = LinkedHashMap<BookShelfFilter, Int>(BookShelfFilter.entries.size)
        for (shelf in BookShelfFilter.entries) {
            var count = grouped.standaloneBooks.count { matchesShelf(it, shelf) }
            for (stack in grouped.seriesGroups) {
                if (stack.any { matchesShelf(it, shelf) }) {
                    count++
                }
            }
            counts[shelf] = count
        }
        return counts
    }

    private fun organizeFromGroups(
        grouped: GroupedBooks,
        shelf: BookShelfFilter,
        sortOption: BookSortOption,
        pinReadingFirst: Boolean,
        seriesCounts: Map<String, Int>,
    ): List<BookLibraryItem> {
        val items = ArrayList<BookLibraryItem>(grouped.standaloneBooks.size + grouped.seriesGroups.size)

        for (book in grouped.standaloneBooks) {
            if (matchesShelf(book, shelf)) {
                val seriesKey = normalizeSeriesKey(book.seriesName)
                items.add(
                    BookLibraryItem.SingleBook(
                        book = book,
                        seriesKey = seriesKey,
                        seriesTotalCount = if (book.isBook && seriesKey.isNotEmpty()) {
                            seriesCounts[seriesKey] ?: 0
                        } else {
                            0
                        },
                    ),
                )
            }
        }

        for (seriesBooks in grouped.seriesGroups) {
            if (seriesBooks.none { matchesShelf(it, shelf) }) continue
            val sortedSeries = sortSeriesBooks(seriesBooks)
            val representative = selectRepresentativeBook(sortedSeries, shelf)
            val displaySeriesName = sortedSeries.firstOrNull { it.seriesName.isNotBlank() }?.seriesName?.trim().orEmpty()
            val seriesKey = normalizeSeriesKey(displaySeriesName)
            val readingCount = sortedSeries.count { it.resolvedBookStatus == BookStatus.READING }
            items.add(
                BookLibraryItem.SeriesStack(
                    seriesKey = seriesKey,
                    seriesName = displaySeriesName,
                    books = sortedSeries,
                    representativeBook = representative,
                    totalCount = sortedSeries.size,
                    doneCount = sortedSeries.count { it.isDoneBook },
                    readingCount = readingCount,
                    hasReadingBook = readingCount > 0,
                    activityTimestampMs = sortedSeries.maxOf { maxOf(it.lastReadAtMs, it.addedAtMs) },
                    addedAtMs = sortedSeries.maxOf { it.addedAtMs },
                ),
            )
        }

        if (items.size <= 1) return items

        val sortable = items.map { item ->
            SortableLibraryItem(
                item = item,
                titleKey = itemTitleKey(item),
                authorKey = itemAuthorKey(item),
                seriesKey = itemSeriesKey(item),
                seriesIndex = itemSeriesIndex(item),
                statusRank = itemStatusRank(item),
                isReadingPinned = isReadingPinned(item),
            )
        }
        val comparator = buildSortableItemComparator(
            shelf = shelf,
            sortOption = sortOption,
            pinReadingFirst = pinReadingFirst,
        )
        return sortable.sortedWith(comparator).map { it.item }
    }

    /**
     * Returns ALL books belonging to [seriesKey] across the full library in `#1..#N` order
     * (including Finished and DNF volumes).
     */
    fun expandSeries(
        books: List<ReaderDocumentEntity>,
        seriesKey: String,
    ): List<ReaderDocumentEntity> {
        val cleanKey = normalizeSeriesKey(seriesKey)
        if (cleanKey.isEmpty() || books.isEmpty()) return emptyList()
        return sortSeriesBooks(books.filter { it.isBook && normalizeSeriesKey(it.seriesName) == cleanKey })
    }

    fun resolveContinueReadingBook(
        books: List<ReaderDocumentEntity>,
        lastReadBookId: String?,
    ): ReaderDocumentEntity? {
        if (books.isEmpty()) return null
        val cleanId = lastReadBookId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val matched = books.firstOrNull { it.id == cleanId } ?: return null
        return matched.takeIf { it.isBook && !it.isDoneBook }
    }

    private data class GroupedBooks(
        val standaloneBooks: List<ReaderDocumentEntity>,
        val seriesGroups: List<List<ReaderDocumentEntity>>,
    )

    private fun buildLibraryGroups(
        books: List<ReaderDocumentEntity>,
        stackSeries: Boolean,
    ): GroupedBooks {
        val bookOnly = books.filter { it.isBook }
        if (!stackSeries) {
            return GroupedBooks(standaloneBooks = bookOnly, seriesGroups = emptyList())
        }
        val standalone = ArrayList<ReaderDocumentEntity>()
        val bySeriesKey = LinkedHashMap<String, MutableList<ReaderDocumentEntity>>()
        for (book in bookOnly) {
            val key = normalizeSeriesKey(book.seriesName)
            if (key.isEmpty()) {
                standalone.add(book)
            } else {
                bySeriesKey.getOrPut(key) { ArrayList() }.add(book)
            }
        }
        val multiBookSeries = ArrayList<List<ReaderDocumentEntity>>()
        for (group in bySeriesKey.values) {
            if (group.size >= 2) {
                multiBookSeries.add(group)
            } else {
                standalone.addAll(group)
            }
        }
        return GroupedBooks(standaloneBooks = standalone, seriesGroups = multiBookSeries)
    }

    private fun selectRepresentativeBook(
        sortedSeries: List<ReaderDocumentEntity>,
        shelf: BookShelfFilter,
    ): ReaderDocumentEntity {
        if (shelf == BookShelfFilter.DONE) {
            return sortedSeries
                .filter { it.isDoneBook }
                .maxWithOrNull(
                    compareBy<ReaderDocumentEntity> { maxOf(it.lastReadAtMs, it.addedAtMs) }
                        .thenBy { finiteSeriesIndexOrNull(it.seriesIndex) ?: Float.MAX_VALUE }
                        .thenBy { normalizeTitleSortKey(it.title) }
                        .thenBy { it.id },
                ) ?: sortedSeries.last()
        }
        return sortedSeries.firstOrNull { it.resolvedBookStatus == BookStatus.READING }
            ?: sortedSeries.firstOrNull { it.resolvedBookStatus == BookStatus.WANT_TO_READ }
            ?: sortedSeries.first()
    }

    private class SortableLibraryItem(
        val item: BookLibraryItem,
        val titleKey: String,
        val authorKey: String,
        val seriesKey: String,
        val seriesIndex: Float?,
        val statusRank: Int,
        val isReadingPinned: Boolean,
    )

    private class SortableSeriesBook(
        val book: ReaderDocumentEntity,
        val seriesIndex: Float?,
        val titleKey: String,
    )

    private fun sortSeriesBooks(books: List<ReaderDocumentEntity>): List<ReaderDocumentEntity> {
        if (books.size <= 1) return books
        return books
            .map { book ->
                SortableSeriesBook(
                    book = book,
                    seriesIndex = finiteSeriesIndexOrNull(book.seriesIndex),
                    titleKey = normalizeTitleSortKey(book.title),
                )
            }
            .sortedWith(SORTABLE_SERIES_BOOK_COMPARATOR)
            .map { it.book }
    }

    private fun buildSortableItemComparator(
        shelf: BookShelfFilter,
        sortOption: BookSortOption,
        pinReadingFirst: Boolean,
    ): Comparator<SortableLibraryItem> {
        val secondary = Comparator<SortableLibraryItem> { a, b ->
            when (sortOption) {
                BookSortOption.RECENT_ACTIVITY -> {
                    val tsCmp = b.item.activityTimestampMs.compareTo(a.item.activityTimestampMs)
                    if (tsCmp != 0) tsCmp else compareTitleAndKey(a, b)
                }

                BookSortOption.TITLE -> {
                    val titleCmp = a.titleKey.compareTo(b.titleKey)
                    if (titleCmp != 0) {
                        titleCmp
                    } else {
                        val authorCmp = compareStringsEmptyLast(a.authorKey, b.authorKey)
                        if (authorCmp != 0) authorCmp else a.item.stableKey.compareTo(b.item.stableKey)
                    }
                }

                BookSortOption.AUTHOR -> {
                    val authorCmp = compareStringsEmptyLast(a.authorKey, b.authorKey)
                    if (authorCmp != 0) {
                        authorCmp
                    } else {
                        val seriesCmp = a.seriesKey.compareTo(b.seriesKey)
                        if (seriesCmp != 0) {
                            seriesCmp
                        } else {
                            val idxCmp = compareSeriesIndexNullsLast(a.seriesIndex, b.seriesIndex)
                            if (idxCmp != 0) idxCmp else compareTitleAndKey(a, b)
                        }
                    }
                }

                BookSortOption.SERIES -> {
                    val sa = a.seriesKey
                    val sb = b.seriesKey
                    val aHasSeries = sa.isNotEmpty()
                    val bHasSeries = sb.isNotEmpty()
                    when {
                        aHasSeries != bHasSeries -> if (aHasSeries) -1 else 1
                        aHasSeries -> {
                            val seriesCmp = sa.compareTo(sb)
                            if (seriesCmp != 0) {
                                seriesCmp
                            } else {
                                val idxCmp = compareSeriesIndexNullsLast(a.seriesIndex, b.seriesIndex)
                                if (idxCmp != 0) idxCmp else compareTitleAndKey(a, b)
                            }
                        }
                        else -> compareTitleAndKey(a, b)
                    }
                }

                BookSortOption.DATE_ADDED -> {
                    val addedCmp = b.item.addedAtMs.compareTo(a.item.addedAtMs)
                    if (addedCmp != 0) addedCmp else compareTitleAndKey(a, b)
                }

                BookSortOption.STATUS -> {
                    val statusCmp = a.statusRank.compareTo(b.statusRank)
                    if (statusCmp != 0) {
                        statusCmp
                    } else {
                        val tsCmp = b.item.activityTimestampMs.compareTo(a.item.activityTimestampMs)
                        if (tsCmp != 0) tsCmp else compareTitleAndKey(a, b)
                    }
                }
            }
        }

        if (!pinReadingFirst || shelf == BookShelfFilter.DONE) {
            return secondary
        }
        return Comparator { a, b ->
            if (a.isReadingPinned != b.isReadingPinned) {
                if (a.isReadingPinned) -1 else 1
            } else {
                secondary.compare(a, b)
            }
        }
    }

    private fun isReadingPinned(item: BookLibraryItem): Boolean = when (item) {
        is BookLibraryItem.SingleBook -> item.book.resolvedBookStatus == BookStatus.READING
        is BookLibraryItem.SeriesStack -> item.hasReadingBook
    }

    private fun itemTitleKey(item: BookLibraryItem): String = when (item) {
        is BookLibraryItem.SingleBook -> normalizeTitleSortKey(item.book.title)
        is BookLibraryItem.SeriesStack -> normalizeTitleSortKey(item.seriesName)
    }

    private fun itemAuthorKey(item: BookLibraryItem): String = when (item) {
        is BookLibraryItem.SingleBook -> normalizeAuthorKey(item.book.author)
        is BookLibraryItem.SeriesStack -> normalizeAuthorKey(item.primaryAuthor)
    }

    private fun itemSeriesKey(item: BookLibraryItem): String = when (item) {
        is BookLibraryItem.SingleBook -> item.seriesKey
        is BookLibraryItem.SeriesStack -> item.seriesKey
    }

    private fun itemSeriesIndex(item: BookLibraryItem): Float? = when (item) {
        is BookLibraryItem.SingleBook -> finiteSeriesIndexOrNull(item.book.seriesIndex)
        is BookLibraryItem.SeriesStack -> finiteSeriesIndexOrNull(item.books.firstOrNull()?.seriesIndex)
    }

    private fun itemStatusRank(item: BookLibraryItem): Int = when (item) {
        is BookLibraryItem.SingleBook -> item.book.resolvedBookStatus.sortRank
        is BookLibraryItem.SeriesStack -> when {
            item.hasReadingBook -> BookStatus.READING.sortRank
            item.books.any { it.resolvedBookStatus == BookStatus.WANT_TO_READ } -> BookStatus.WANT_TO_READ.sortRank
            item.books.any { it.resolvedBookStatus == BookStatus.FINISHED } -> BookStatus.FINISHED.sortRank
            else -> BookStatus.DID_NOT_FINISH.sortRank
        }
    }

    private fun compareTitleAndKey(a: SortableLibraryItem, b: SortableLibraryItem): Int {
        val titleCmp = a.titleKey.compareTo(b.titleKey)
        return if (titleCmp != 0) titleCmp else a.item.stableKey.compareTo(b.item.stableKey)
    }

    private fun normalizeAuthorKey(raw: String): String =
        raw.trim().lowercase().replace(MULTI_SPACE_REGEX, " ")

    private fun compareStringsEmptyLast(a: String, b: String): Int = when {
        a.isEmpty() && b.isEmpty() -> 0
        a.isEmpty() -> 1
        b.isEmpty() -> -1
        else -> a.compareTo(b)
    }

    private fun finiteSeriesIndexOrNull(value: Float?): Float? =
        value?.takeIf { it.isFinite() && it >= 0f }

    private fun compareSeriesIndexNullsLast(a: Float?, b: Float?): Int = when {
        a != null && b != null -> a.compareTo(b)
        a != null -> -1
        b != null -> 1
        else -> 0
    }

    private val SORTABLE_SERIES_BOOK_COMPARATOR: Comparator<SortableSeriesBook> = Comparator { a, b ->
        val idxCmp = compareSeriesIndexNullsLast(a.seriesIndex, b.seriesIndex)
        if (idxCmp != 0) {
            idxCmp
        } else {
            val titleCmp = a.titleKey.compareTo(b.titleKey)
            if (titleCmp != 0) titleCmp else a.book.id.compareTo(b.book.id)
        }
    }

    internal val SERIES_BOOK_COMPARATOR: Comparator<ReaderDocumentEntity> = Comparator { a, b ->
        val idxCmp = compareSeriesIndexNullsLast(
            finiteSeriesIndexOrNull(a.seriesIndex),
            finiteSeriesIndexOrNull(b.seriesIndex),
        )
        if (idxCmp != 0) {
            idxCmp
        } else {
            val titleCmp = normalizeTitleSortKey(a.title).compareTo(normalizeTitleSortKey(b.title))
            if (titleCmp != 0) titleCmp else a.id.compareTo(b.id)
        }
    }
}
