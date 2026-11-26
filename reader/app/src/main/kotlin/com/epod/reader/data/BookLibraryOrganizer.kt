package com.epod.reader.data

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

    /**
     * Returns the visible library item count per shelf (respecting [stackSeries] grouping when
     * `openedSeriesKey == null`, matching the displayed `Shelf (N)` count).
     */
    fun computeShelfCounts(
        books: List<ReaderDocumentEntity>,
        stackSeries: Boolean,
    ): Map<BookShelfFilter, Int> {
        if (books.isEmpty()) {
            return BookShelfFilter.entries.associateWith { 0 }
        }
        val grouped = buildLibraryGroups(books, stackSeries)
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

    fun organize(
        books: List<ReaderDocumentEntity>,
        shelf: BookShelfFilter,
        sortOption: BookSortOption,
        pinReadingFirst: Boolean,
        stackSeries: Boolean,
    ): List<BookLibraryItem> {
        if (books.isEmpty()) return emptyList()
        val grouped = buildLibraryGroups(books, stackSeries)
        val items = ArrayList<BookLibraryItem>(grouped.standaloneBooks.size + grouped.seriesGroups.size)

        for (book in grouped.standaloneBooks) {
            if (matchesShelf(book, shelf)) {
                items.add(
                    BookLibraryItem.SingleBook(
                        book = book,
                        seriesKey = normalizeSeriesKey(book.seriesName),
                    ),
                )
            }
        }

        for (seriesBooks in grouped.seriesGroups) {
            if (seriesBooks.none { matchesShelf(it, shelf) }) continue
            val sortedSeries = seriesBooks.sortedWith(SERIES_BOOK_COMPARATOR)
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

        val comparator = buildItemComparator(
            shelf = shelf,
            sortOption = sortOption,
            pinReadingFirst = pinReadingFirst,
        )
        return items.sortedWith(comparator)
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
        return books
            .filter { normalizeSeriesKey(it.seriesName) == cleanKey }
            .sortedWith(SERIES_BOOK_COMPARATOR)
    }

    fun resolveContinueReadingBook(
        books: List<ReaderDocumentEntity>,
        lastReadBookId: String?,
    ): ReaderDocumentEntity? {
        if (books.isEmpty()) return null
        val cleanId = lastReadBookId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanId != null) {
            val matched = books.firstOrNull { it.id == cleanId }
            if (matched != null && matched.isBook && !matched.isDoneBook) {
                return matched
            }
        }
        return books
            .asSequence()
            .filter {
                it.isBook &&
                    !it.isDoneBook &&
                    (it.resolvedBookStatus == BookStatus.READING || it.lastReadAtMs > 0L || it.readingProgress > 0f)
            }
            .minWithOrNull(CONTINUE_READING_FALLBACK_COMPARATOR)
    }

    private data class GroupedBooks(
        val standaloneBooks: List<ReaderDocumentEntity>,
        val seriesGroups: List<List<ReaderDocumentEntity>>,
    )

    private fun buildLibraryGroups(
        books: List<ReaderDocumentEntity>,
        stackSeries: Boolean,
    ): GroupedBooks {
        if (!stackSeries) {
            return GroupedBooks(standaloneBooks = books, seriesGroups = emptyList())
        }
        val standalone = ArrayList<ReaderDocumentEntity>()
        val bySeriesKey = LinkedHashMap<String, MutableList<ReaderDocumentEntity>>()
        for (book in books) {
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

    private fun buildItemComparator(
        shelf: BookShelfFilter,
        sortOption: BookSortOption,
        pinReadingFirst: Boolean,
    ): Comparator<BookLibraryItem> {
        val secondary = Comparator<BookLibraryItem> { a, b ->
            when (sortOption) {
                BookSortOption.RECENT_ACTIVITY -> {
                    val tsCmp = b.activityTimestampMs.compareTo(a.activityTimestampMs)
                    if (tsCmp != 0) tsCmp else compareTitleAndKey(a, b)
                }

                BookSortOption.TITLE -> {
                    val titleCmp = itemTitleKey(a).compareTo(itemTitleKey(b))
                    if (titleCmp != 0) {
                        titleCmp
                    } else {
                        val authorCmp = compareStringsEmptyLast(itemAuthorKey(a), itemAuthorKey(b))
                        if (authorCmp != 0) authorCmp else a.stableKey.compareTo(b.stableKey)
                    }
                }

                BookSortOption.AUTHOR -> {
                    val authorCmp = compareStringsEmptyLast(itemAuthorKey(a), itemAuthorKey(b))
                    if (authorCmp != 0) {
                        authorCmp
                    } else {
                        val seriesCmp = itemSeriesKey(a).compareTo(itemSeriesKey(b))
                        if (seriesCmp != 0) {
                            seriesCmp
                        } else {
                            val idxCmp = compareSeriesIndexNullsLast(itemSeriesIndex(a), itemSeriesIndex(b))
                            if (idxCmp != 0) idxCmp else compareTitleAndKey(a, b)
                        }
                    }
                }

                BookSortOption.SERIES -> {
                    val sa = itemSeriesKey(a)
                    val sb = itemSeriesKey(b)
                    val aHasSeries = sa.isNotEmpty()
                    val bHasSeries = sb.isNotEmpty()
                    when {
                        aHasSeries != bHasSeries -> if (aHasSeries) -1 else 1
                        aHasSeries -> {
                            val seriesCmp = sa.compareTo(sb)
                            if (seriesCmp != 0) {
                                seriesCmp
                            } else {
                                val idxCmp = compareSeriesIndexNullsLast(itemSeriesIndex(a), itemSeriesIndex(b))
                                if (idxCmp != 0) idxCmp else compareTitleAndKey(a, b)
                            }
                        }
                        else -> compareTitleAndKey(a, b)
                    }
                }

                BookSortOption.DATE_ADDED -> {
                    val addedCmp = b.addedAtMs.compareTo(a.addedAtMs)
                    if (addedCmp != 0) addedCmp else compareTitleAndKey(a, b)
                }

                BookSortOption.STATUS -> {
                    val statusCmp = itemStatusRank(a).compareTo(itemStatusRank(b))
                    if (statusCmp != 0) {
                        statusCmp
                    } else {
                        val tsCmp = b.activityTimestampMs.compareTo(a.activityTimestampMs)
                        if (tsCmp != 0) tsCmp else compareTitleAndKey(a, b)
                    }
                }
            }
        }

        if (!pinReadingFirst || shelf == BookShelfFilter.DONE) {
            return secondary
        }
        return Comparator { a, b ->
            val aPin = isReadingPinned(a)
            val bPin = isReadingPinned(b)
            if (aPin != bPin) {
                if (aPin) -1 else 1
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

    private fun compareTitleAndKey(a: BookLibraryItem, b: BookLibraryItem): Int {
        val titleCmp = itemTitleKey(a).compareTo(itemTitleKey(b))
        return if (titleCmp != 0) titleCmp else a.stableKey.compareTo(b.stableKey)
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

    private val CONTINUE_READING_FALLBACK_COMPARATOR: Comparator<ReaderDocumentEntity> = Comparator { a, b ->
        val aReading = a.resolvedBookStatus == BookStatus.READING
        val bReading = b.resolvedBookStatus == BookStatus.READING
        if (aReading != bReading) {
            return@Comparator if (aReading) -1 else 1
        }
        val readCmp = b.lastReadAtMs.compareTo(a.lastReadAtMs)
        if (readCmp != 0) return@Comparator readCmp
        val aProgress = a.readingProgress.takeIf { it.isFinite() } ?: 0f
        val bProgress = b.readingProgress.takeIf { it.isFinite() } ?: 0f
        val progressCmp = bProgress.compareTo(aProgress)
        if (progressCmp != 0) return@Comparator progressCmp
        val activityCmp = maxOf(b.sortTimestampMs, b.addedAtMs).compareTo(maxOf(a.sortTimestampMs, a.addedAtMs))
        if (activityCmp != 0) return@Comparator activityCmp
        a.id.compareTo(b.id)
    }
}
