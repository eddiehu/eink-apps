package com.epod.reader.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookLibraryOrganizerTest {

    private fun book(
        id: String,
        title: String,
        author: String = "Author",
        shelf: String? = "want_to_read",
        location: String = DocumentLocations.LATER,
        progress: Float = 0f,
        lastReadAtMs: Long = 0L,
        addedAtMs: Long = 1_000L,
        seriesName: String = "",
        seriesIndex: Float? = null,
    ): ReaderDocumentEntity = ReaderDocumentEntity(
        id = id,
        kind = DocumentKinds.BOOK,
        location = location,
        shelf = shelf,
        title = title,
        author = author,
        readingProgress = progress,
        lastReadAtMs = lastReadAtMs,
        addedAtMs = addedAtMs,
        sortTimestampMs = maxOf(lastReadAtMs, addedAtMs),
        seriesName = seriesName,
        seriesIndex = seriesIndex,
    )

    @Test
    fun shelfFiltersAndCounts_partitionAllActiveAndDoneIncludingDnf() {
        val books = listOf(
            book("r1", "Reading One", shelf = "currently_reading", progress = 0.25f),
            book("r2", "Started Unsorted", shelf = "unsorted", progress = 0.05f),
            book("w1", "WTR Assigned", shelf = "want_to_read", progress = 0f),
            book("w2", "WTR Null Shelf", shelf = null, progress = 0f),
            book("f1", "Finished One", shelf = "finished", location = DocumentLocations.ARCHIVE, progress = 1f),
            book("d1", "DNF One", shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, progress = 0.34f),
        )

        val counts = BookLibraryOrganizer.computeShelfCounts(books, stackSeries = true)
        assertEquals(6, counts[BookShelfFilter.ALL])
        assertEquals(4, counts[BookShelfFilter.ACTIVE])
        assertEquals(2, counts[BookShelfFilter.DONE])

        assertEquals(
            setOf("r1", "r2", "w1", "w2", "f1", "d1"),
            BookLibraryOrganizer.organize(books, BookShelfFilter.ALL, BookSortOption.TITLE, false, true)
                .map { (it as BookLibraryItem.SingleBook).book.id }
                .toSet(),
        )
        assertEquals(
            setOf("r1", "r2", "w1", "w2"),
            BookLibraryOrganizer.organize(books, BookShelfFilter.ACTIVE, BookSortOption.TITLE, false, true)
                .map { (it as BookLibraryItem.SingleBook).book.id }
                .toSet(),
        )
        assertEquals(
            setOf("f1", "d1"),
            BookLibraryOrganizer.organize(books, BookShelfFilter.DONE, BookSortOption.TITLE, false, true)
                .map { (it as BookLibraryItem.SingleBook).book.id }
                .toSet(),
        )
    }

    @Test
    fun seriesStacking_groupsTwoPlusBooksHidesAllDoneFromActivePicksRepresentativeAndExpandsAllVolumes() {
        val books = listOf(
            // Expanse: #1 Finished, #2 Reading, #3 WTR -> visible on Active (rep #2), Reading (rep #2), WTR (rep #2), Done (rep #1)
            book("exp_3", "Abaddon's Gate", author = "James S. A. Corey", shelf = "want_to_read", addedAtMs = 300L, seriesName = "The  Expanse ", seriesIndex = 3f),
            book("exp_1", "Leviathan Wakes", author = "James S. A. Corey", shelf = "finished", location = DocumentLocations.ARCHIVE, progress = 1f, lastReadAtMs = 5_000L, addedAtMs = 100L, seriesName = "the expanse", seriesIndex = 1f),
            book("exp_2", "Caliban's War", author = "James S. A. Corey", shelf = "currently_reading", progress = 0.4f, lastReadAtMs = 9_000L, addedAtMs = 200L, seriesName = "The Expanse", seriesIndex = 2f),
            // Completed duology: all Done -> hidden from Active/Reading/WTR, visible on Done
            book("done_1", "Done One", shelf = "finished", location = DocumentLocations.ARCHIVE, lastReadAtMs = 4_000L, seriesName = "Done Saga", seriesIndex = 1f),
            book("done_2", "Done Two", shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, progress = 0.45f, lastReadAtMs = 8_000L, seriesName = "Done Saga", seriesIndex = 2f),
            // Single-book series stays SingleBook
            book("solo_ser", "Solo Entry", shelf = "want_to_read", addedAtMs = 500L, seriesName = "One Book Series", seriesIndex = 1f),
        )

        val counts = BookLibraryOrganizer.computeShelfCounts(books, stackSeries = true)
        assertEquals(3, counts[BookShelfFilter.ALL]) // The Expanse stack + Done Saga stack + Solo Entry
        assertEquals(2, counts[BookShelfFilter.ACTIVE]) // The Expanse stack + Solo Entry
        assertEquals(2, counts[BookShelfFilter.DONE]) // The Expanse stack + Done Saga stack

        val activeItems = BookLibraryOrganizer.organize(
            books = books,
            shelf = BookShelfFilter.ACTIVE,
            sortOption = BookSortOption.RECENT_ACTIVITY,
            pinReadingFirst = true,
            stackSeries = true,
        )
        assertEquals(2, activeItems.size)
        val expanseStack = activeItems[0] as BookLibraryItem.SeriesStack
        assertEquals("the expanse", expanseStack.seriesKey)
        assertEquals(3, expanseStack.totalCount)
        assertEquals(1, expanseStack.doneCount)
        assertEquals(1, expanseStack.readingCount)
        assertTrue(expanseStack.hasReadingBook)
        assertEquals("exp_2", expanseStack.representativeBook.id)
        assertEquals(listOf("exp_1", "exp_2", "exp_3"), expanseStack.books.map { it.id })
        assertTrue(activeItems[1] is BookLibraryItem.SingleBook)
        assertEquals("solo_ser", (activeItems[1] as BookLibraryItem.SingleBook).book.id)

        // Done shelf uses most recently active Done book as representative
        val doneItems = BookLibraryOrganizer.organize(
            books = books,
            shelf = BookShelfFilter.DONE,
            sortOption = BookSortOption.RECENT_ACTIVITY,
            pinReadingFirst = false,
            stackSeries = true,
        )
        val doneSagaStack = doneItems.filterIsInstance<BookLibraryItem.SeriesStack>().first { it.seriesKey == "done saga" }
        assertEquals("done_2", doneSagaStack.representativeBook.id)
        val doneExpanseStack = doneItems.filterIsInstance<BookLibraryItem.SeriesStack>().first { it.seriesKey == "the expanse" }
        assertEquals("exp_1", doneExpanseStack.representativeBook.id)

        // Unstacked mode flattens series
        val unstackedActive = BookLibraryOrganizer.organize(
            books = books,
            shelf = BookShelfFilter.ACTIVE,
            sortOption = BookSortOption.TITLE,
            pinReadingFirst = false,
            stackSeries = false,
        )
        assertEquals(3, unstackedActive.size)
        assertTrue(unstackedActive.all { it is BookLibraryItem.SingleBook })

        // expandSeries returns ALL volumes in #1..#N order regardless of shelf
        val expanded = BookLibraryOrganizer.expandSeries(books, "  THE   EXPANSE ")
        assertEquals(listOf("exp_1", "exp_2", "exp_3"), expanded.map { it.id })
    }

    @Test
    fun allSixSortModesAndPinReadingFirst_sortDeterministically() {
        val aReadingOld = book("a_read", "The Zebra", author = "Zed", shelf = "currently_reading", progress = 0.3f, lastReadAtMs = 1_000L, addedAtMs = 100L)
        val bWtrArticle = book("b_the_apple", "The Apple", author = "Alice", shelf = "want_to_read", addedAtMs = 9_000L)
        val cWtrAn = book("c_an_echo", "An Echo", author = "Bob", shelf = "want_to_read", addedAtMs = 5_000L)
        val dWtrNoAuthor = book("d_no_auth", "Beta Book", author = "", shelf = "want_to_read", addedAtMs = 7_000L)
        val s2 = book("s2", "Book Two", author = "Bob", shelf = "want_to_read", addedAtMs = 6_000L, seriesName = "Alpha Saga", seriesIndex = 2f)
        val s1 = book("s1", "Book One", author = "Bob", shelf = "want_to_read", addedAtMs = 4_000L, seriesName = "Alpha Saga", seriesIndex = 1f)

        val library = listOf(aReadingOld, bWtrArticle, cWtrAn, dWtrNoAuthor, s2, s1)

        // 1. Pin Reading First on ACTIVE and ALL shelves puts Reading item first even under TITLE sort
        val pinnedTitle = BookLibraryOrganizer.organize(library, BookShelfFilter.ACTIVE, BookSortOption.TITLE, pinReadingFirst = true, stackSeries = true)
        assertEquals("book:a_read", pinnedTitle.first().stableKey)
        val withDone = library + listOf(
            book("fin", "Aardvark Fin", shelf = "finished", location = DocumentLocations.ARCHIVE, lastReadAtMs = 99_000L),
            book("dnf", "Dnf", shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, progress = 0.2f, lastReadAtMs = 100_000L),
        )
        val pinnedAllTitle = BookLibraryOrganizer.organize(withDone, BookShelfFilter.ALL, BookSortOption.TITLE, pinReadingFirst = true, stackSeries = true)
        assertEquals("book:a_read", pinnedAllTitle.first().stableKey)
        val pinnedDoneTitle = BookLibraryOrganizer.organize(withDone, BookShelfFilter.DONE, BookSortOption.TITLE, pinReadingFirst = true, stackSeries = true)
        assertEquals(listOf("book:fin", "book:dnf"), pinnedDoneTitle.map { it.stableKey })

        // 2. TITLE sort without pinning strips leading "The "/"An "
        val unpinnedTitle = BookLibraryOrganizer.organize(library, BookShelfFilter.ACTIVE, BookSortOption.TITLE, pinReadingFirst = false, stackSeries = true)
        assertEquals(
            listOf("series:alpha saga", "book:b_the_apple", "book:d_no_auth", "book:c_an_echo", "book:a_read"),
            unpinnedTitle.map { it.stableKey },
        )

        // 3. RECENT_ACTIVITY sort
        val recent = BookLibraryOrganizer.organize(library, BookShelfFilter.ACTIVE, BookSortOption.RECENT_ACTIVITY, pinReadingFirst = false, stackSeries = true)
        assertEquals(
            listOf("book:b_the_apple", "book:d_no_auth", "series:alpha saga", "book:c_an_echo", "book:a_read"),
            recent.map { it.stableKey },
        )

        // 4. AUTHOR sort (empty author last; same author orders standalone/series deterministically)
        val authorSort = BookLibraryOrganizer.organize(library, BookShelfFilter.ACTIVE, BookSortOption.AUTHOR, pinReadingFirst = false, stackSeries = false)
        assertEquals("book:b_the_apple", authorSort[0].stableKey) // Alice
        assertEquals("book:d_no_auth", authorSort.last().stableKey) // Empty author last
        val bobIds = authorSort.filterIsInstance<BookLibraryItem.SingleBook>()
            .filter { it.book.author == "Bob" }
            .map { it.book.id }
        assertEquals(listOf("c_an_echo", "s1", "s2"), bobIds) // Bob standalone then Alpha Saga #1, #2

        // 5. SERIES sort puts series items first (#1..#N) then standalone by title
        val seriesSort = BookLibraryOrganizer.organize(library, BookShelfFilter.ACTIVE, BookSortOption.SERIES, pinReadingFirst = false, stackSeries = false)
        assertEquals(
            listOf("book:s1", "book:s2", "book:b_the_apple", "book:d_no_auth", "book:c_an_echo", "book:a_read"),
            seriesSort.map { it.stableKey },
        )

        // 6. DATE_ADDED sort
        val dateAdded = BookLibraryOrganizer.organize(library, BookShelfFilter.ACTIVE, BookSortOption.DATE_ADDED, pinReadingFirst = false, stackSeries = true)
        assertEquals(
            listOf("book:b_the_apple", "book:d_no_auth", "series:alpha saga", "book:c_an_echo", "book:a_read"),
            dateAdded.map { it.stableKey },
        )

        // 7. STATUS sort (READING -> WANT_TO_READ -> FINISHED -> DID_NOT_FINISH)
        val statusSort = BookLibraryOrganizer.organize(withDone, BookShelfFilter.DONE, BookSortOption.STATUS, pinReadingFirst = true, stackSeries = true)
        assertEquals(listOf("book:fin", "book:dnf"), statusSort.map { it.stableKey })
        val activeStatusSort = BookLibraryOrganizer.organize(library, BookShelfFilter.ACTIVE, BookSortOption.STATUS, pinReadingFirst = false, stackSeries = true)
        assertEquals("book:a_read", activeStatusSort.first().stableKey)
    }

    @Test
    fun expandSeries_handlesNonFiniteOrNullIndicesAndTitleTiebreakers() {
        val books = listOf(
            book("b_null", "The Final Chapter", seriesName = "Chronicles", seriesIndex = null),
            book("b_nan", "NaN Volume", seriesName = "Chronicles", seriesIndex = Float.NaN),
            book("b_25", "Novella", seriesName = "Chronicles", seriesIndex = 2.5f),
            book("b_05", "Prequel", seriesName = "Chronicles", seriesIndex = 0.5f),
            book("b_1", "Book One", seriesName = "Chronicles", seriesIndex = 1f),
        )
        val expanded = BookLibraryOrganizer.expandSeries(books, "chronicles")
        assertEquals(listOf("b_05", "b_1", "b_25", "b_null", "b_nan"), expanded.map { it.id })
    }

    @Test
    fun resolveContinueReadingBook_prioritizesValidLastReadIdAndAppliesFallbackOrdering() {
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(emptyList(), null))

        val untouchedWtr = book("wtr_0", "Untouched WTR", shelf = "want_to_read", progress = 0f, lastReadAtMs = 0L, addedAtMs = 99_000L)
        val finished = book("fin_1", "Finished", shelf = "finished", location = DocumentLocations.ARCHIVE, progress = 1f, lastReadAtMs = 500_000L)
        val dnf = book("dnf_1", "DNF", shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, progress = 0.6f, lastReadAtMs = 400_000L)
        val article = ReaderDocumentEntity(
            id = "art_1",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Article",
            readingProgress = 0.5f,
            lastReadAtMs = 600_000L,
        )

        // Untouched WTR + Done books + non-book article yield null when lastReadBookId doesn't match active book
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(listOf(untouchedWtr, finished, dnf), null))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(listOf(untouchedWtr, finished, dnf), "fin_1"))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(listOf(untouchedWtr, finished, dnf), "dnf_1"))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(listOf(untouchedWtr, article), "art_1"))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(listOf(untouchedWtr, finished, dnf), "missing"))

        // Matching lastReadBookId wins immediately even for untouched WTR (0% progress) and trims whitespace
        val readingLow = book("read_low", "Reading Low", shelf = "currently_reading", progress = 0.1f, lastReadAtMs = 10_000L)
        assertEquals(
            "wtr_0",
            BookLibraryOrganizer.resolveContinueReadingBook(listOf(readingLow, untouchedWtr, finished), "  wtr_0 ")?.id,
        )

        // Fallback: READING beats WANT_TO_READ even if WTR has higher lastReadAtMs and progress
        val wtrStarted = book("wtr_started", "WTR Started", shelf = "want_to_read", progress = 0.8f, lastReadAtMs = 90_000L)
        assertEquals(
            "read_low",
            BookLibraryOrganizer.resolveContinueReadingBook(listOf(wtrStarted, readingLow, finished, dnf), null)?.id,
        )

        // Fallback among READING: higher lastReadAtMs wins -> then higher finite progress -> then sortTimestamp/addedAtMs -> id
        val readingRecent = book("read_recent", "Reading Recent", shelf = "currently_reading", progress = 0.05f, lastReadAtMs = 20_000L)
        assertEquals(
            "read_recent",
            BookLibraryOrganizer.resolveContinueReadingBook(listOf(readingLow, readingRecent), null)?.id,
        )

        val readTieTsLowProg = book("a_low", "Low Prog", shelf = "currently_reading", progress = 0.2f, lastReadAtMs = 30_000L)
        val readTieTsNanProg = book("a_nan", "NaN Prog", shelf = "currently_reading", progress = Float.NaN, lastReadAtMs = 30_000L)
        val readTieTsHighProg = book("z_high", "High Prog", shelf = "currently_reading", progress = 0.7f, lastReadAtMs = 30_000L)
        assertEquals(
            "z_high",
            BookLibraryOrganizer.resolveContinueReadingBook(listOf(readTieTsLowProg, readTieTsNanProg, readTieTsHighProg), null)?.id,
        )

        val tieAddedLow = book("b_older", "Older Added", shelf = "currently_reading", progress = 0.5f, lastReadAtMs = 1_000L, addedAtMs = 2_000L)
        val tieAddedHigh = book("c_newer", "Newer Added", shelf = "currently_reading", progress = 0.5f, lastReadAtMs = 1_000L, addedAtMs = 5_000L)
        assertEquals(
            "c_newer",
            BookLibraryOrganizer.resolveContinueReadingBook(listOf(tieAddedLow, tieAddedHigh), null)?.id,
        )

        val tieIdB = book("b_id", "Same", shelf = "currently_reading", progress = 0.5f, lastReadAtMs = 40_000L, addedAtMs = 5_000L)
        val tieIdA = book("a_id", "Same", shelf = "currently_reading", progress = 0.5f, lastReadAtMs = 40_000L, addedAtMs = 5_000L)
        assertEquals(
            "a_id",
            BookLibraryOrganizer.resolveContinueReadingBook(listOf(tieIdB, tieIdA), null)?.id,
        )
    }

    @Test
    fun organizeWithShelfCounts_matchesSeparateCallsAcrossAllShelvesAndSortModes() {
        val books = listOf(
            book("exp_2", "Caliban's War", author = "James S. A. Corey", shelf = "currently_reading", progress = 0.4f, lastReadAtMs = 9_000L, addedAtMs = 200L, seriesName = "The Expanse", seriesIndex = 2f),
            book("exp_1", "Leviathan Wakes", author = "James S. A. Corey", shelf = "finished", location = DocumentLocations.ARCHIVE, progress = 1f, lastReadAtMs = 5_000L, addedAtMs = 100L, seriesName = "The Expanse", seriesIndex = 1f),
            book("a_1", "The Way of Kings", author = "Brandon Sanderson", shelf = "want_to_read", addedAtMs = 3_000L, seriesName = "Stormlight", seriesIndex = 1f),
            book("a_2", "Words of Radiance", author = "Brandon Sanderson", shelf = "want_to_read", addedAtMs = 4_000L, seriesName = "Stormlight", seriesIndex = 2f),
            book("solo_1", "An Echo", author = "Alice", shelf = "want_to_read", addedAtMs = 6_000L),
            book("dnf_1", "Abandoned", author = "", shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, progress = 0.2f, lastReadAtMs = 1_500L),
        )
        for (shelf in BookShelfFilter.entries) {
            for (sortOption in BookSortOption.entries) {
                for (pin in listOf(true, false)) {
                    for (stack in listOf(true, false)) {
                        val combined = BookLibraryOrganizer.organizeWithShelfCounts(
                            books = books,
                            shelf = shelf,
                            sortOption = sortOption,
                            pinReadingFirst = pin,
                            stackSeries = stack,
                        )
                        assertEquals(
                            BookLibraryOrganizer.computeShelfCounts(books, stack),
                            combined.shelfCounts,
                        )
                        assertEquals(
                            BookLibraryOrganizer.organize(books, shelf, sortOption, pin, stack).map { it.stableKey },
                            combined.items.map { it.stableKey },
                        )
                    }
                }
            }
        }
    }
}
