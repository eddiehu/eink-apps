package com.epod.reader.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity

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
    fun resolveContinueReadingBook_resolvesOnlyActiveLastReadBookWithNoFallback() {
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(emptyList(), null))

        val untouchedWtr = book("wtr_0", "Untouched WTR", shelf = "want_to_read", progress = 0f, lastReadAtMs = 0L, addedAtMs = 99_000L)
        val readingLow = book("read_low", "Reading Low", shelf = "currently_reading", progress = 0.1f, lastReadAtMs = 10_000L)
        val readingHigh = book("read_high", "Reading High", shelf = "currently_reading", progress = 0.7f, lastReadAtMs = 90_000L)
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

        val poolWithActiveReading = listOf(untouchedWtr, readingLow, readingHigh, finished, dnf, article)

        // Null, blank, missing, non-book, and DONE lastReadBookId return null even when active READING books exist
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(poolWithActiveReading, null))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(poolWithActiveReading, "   "))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(poolWithActiveReading, "missing"))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(poolWithActiveReading, "art_1"))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(poolWithActiveReading, "fin_1"))
        assertEquals(null, BookLibraryOrganizer.resolveContinueReadingBook(poolWithActiveReading, "dnf_1"))

        // Matching active WANT_TO_READ or READING lastReadBookId wins directly (even at 0% / 0ms) and trims whitespace
        assertEquals(
            "wtr_0",
            BookLibraryOrganizer.resolveContinueReadingBook(poolWithActiveReading, "  wtr_0 ")?.id,
        )
        assertEquals(
            "read_low",
            BookLibraryOrganizer.resolveContinueReadingBook(poolWithActiveReading, "  read_low ")?.id,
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
                        assertEquals(
                            combined.shelfCounts.getValue(shelf),
                            combined.items.size,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun continueReadingBookId_pinsFirstAcrossAllSortsAndShelvesSurfacesSeriesRemainderAndKeepsCountInvariant() {
        // 3-book series ("The Expanse": #1 Reading [pinned], #2 WTR, #3 WTR)
        val exp1 = book("exp_1", "Leviathan Wakes", author = "Corey", shelf = "currently_reading", progress = 0.35f, lastReadAtMs = 9_000L, addedAtMs = 100L, seriesName = "The Expanse", seriesIndex = 1f)
        val exp2 = book("exp_2", "Caliban's War", author = "Corey", shelf = "want_to_read", addedAtMs = 200L, seriesName = "The Expanse", seriesIndex = 2f)
        val exp3 = book("exp_3", "Abaddon's Gate", author = "Corey", shelf = "want_to_read", addedAtMs = 300L, seriesName = "The Expanse", seriesIndex = 3f)

        // 2-book series ("Duology": #1 Reading, #2 WTR) -> pinning #1 unstacks #2 to SingleBook
        val duo1 = book("duo_1", "Duology One", author = "Ada", shelf = "currently_reading", progress = 0.5f, lastReadAtMs = 4_000L, addedAtMs = 400L, seriesName = "Duology", seriesIndex = 1f)
        val duo2 = book("duo_2", "Duology Two", author = "Ada", shelf = "want_to_read", addedAtMs = 500L, seriesName = "Duology", seriesIndex = 2f)

        // 3-book series where remaining 2 books are ALL DONE ("Trilogy": #1 Reading, #2 Finished, #3 DNF)
        val tri1 = book("tri_1", "Trilogy One", author = "Ben", shelf = "currently_reading", progress = 0.2f, lastReadAtMs = 6_000L, addedAtMs = 600L, seriesName = "Trilogy", seriesIndex = 1f)
        val tri2 = book("tri_2", "Trilogy Two", author = "Ben", shelf = "finished", location = DocumentLocations.ARCHIVE, progress = 1f, lastReadAtMs = 7_000L, addedAtMs = 700L, seriesName = "Trilogy", seriesIndex = 2f)
        val tri3 = book("tri_3", "Trilogy Three", author = "Ben", shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, progress = 0.4f, lastReadAtMs = 8_000L, addedAtMs = 800L, seriesName = "Trilogy", seriesIndex = 3f)

        // Standalone WTR ("Aardvark" sorts ahead of "Leviathan" under TITLE) and standalone Finished
        val wtrA = book("wtr_a", "Aardvark Alpha", author = "Alice", shelf = "want_to_read", addedAtMs = 99_000L)
        val finSolo = book("fin_solo", "Done Solo", author = "Zed", shelf = "finished", location = DocumentLocations.ARCHIVE, progress = 1f, lastReadAtMs = 50_000L)
        val articleNonBook = ReaderDocumentEntity(
            id = "art_non_book",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Not A Book",
        )

        val books = listOf(exp3, exp1, exp2, duo2, duo1, tri3, tri1, tri2, wtrA, finSolo, articleNonBook)

        // 1. Blank, missing, non-book, or DONE continueReadingBookId behaves identically to null
        for (ignoredId in listOf(null, "", "   ", "missing", "art_non_book", "fin_solo", "tri_3")) {
            for (shelf in BookShelfFilter.entries) {
                assertEquals(
                    BookLibraryOrganizer.organize(books, shelf, BookSortOption.TITLE, pinReadingFirst = false, stackSeries = true, continueReadingBookId = null).map { it.stableKey },
                    BookLibraryOrganizer.organize(books, shelf, BookSortOption.TITLE, pinReadingFirst = false, stackSeries = true, continueReadingBookId = ignoredId).map { it.stableKey },
                )
                assertEquals(
                    BookLibraryOrganizer.computeShelfCounts(books, stackSeries = true, continueReadingBookId = null),
                    BookLibraryOrganizer.computeShelfCounts(books, stackSeries = true, continueReadingBookId = ignoredId),
                )
            }
        }

        // 2. Pinning exp_1 (with whitespace) across ALL sort options & pinReadingFirst=false surfaces #2 on remaining SeriesStack
        for (sortOption in BookSortOption.entries) {
            for (pin in listOf(true, false)) {
                val activeItems = BookLibraryOrganizer.organize(
                    books = books,
                    shelf = BookShelfFilter.ACTIVE,
                    sortOption = sortOption,
                    pinReadingFirst = pin,
                    stackSeries = true,
                    continueReadingBookId = "  exp_1  ",
                )
                val first = activeItems[0] as BookLibraryItem.SingleBook
                assertEquals("exp_1", first.book.id)
                assertEquals("the expanse", first.seriesKey)
                assertEquals(3, first.seriesTotalCount)

                val expanseRemainder = activeItems.filterIsInstance<BookLibraryItem.SeriesStack>()
                    .single { it.seriesKey == "the expanse" }
                assertEquals("exp_2", expanseRemainder.representativeBook.id)
                assertEquals(listOf("exp_2", "exp_3"), expanseRemainder.books.map { it.id })
                assertEquals(2, expanseRemainder.totalCount)
                assertEquals(0, expanseRemainder.doneCount)
                assertEquals(0, expanseRemainder.readingCount)
                assertFalse(expanseRemainder.hasReadingBook)
            }
        }

        // Untouched WTR book ("wtr_a") pinned at index 0 even when pinReadingFirst=false under STATUS/TITLE
        val pinnedWtr = BookLibraryOrganizer.organize(
            books = books,
            shelf = BookShelfFilter.ACTIVE,
            sortOption = BookSortOption.STATUS,
            pinReadingFirst = false,
            stackSeries = true,
            continueReadingBookId = "wtr_a",
        )
        val pinnedWtrItem = pinnedWtr.first() as BookLibraryItem.SingleBook
        assertEquals("wtr_a", pinnedWtrItem.book.id)
        assertEquals(0, pinnedWtrItem.seriesTotalCount)

        // 3. Pinning duo_1 in 2-book series unstacks duo_2 into SingleBook (never a 1-book SeriesStack)
        val duoPinnedActive = BookLibraryOrganizer.organize(
            books = books,
            shelf = BookShelfFilter.ACTIVE,
            sortOption = BookSortOption.TITLE,
            pinReadingFirst = false,
            stackSeries = true,
            continueReadingBookId = "duo_1",
        )
        val duoPinnedFirst = duoPinnedActive[0] as BookLibraryItem.SingleBook
        assertEquals("duo_1", duoPinnedFirst.book.id)
        assertEquals(2, duoPinnedFirst.seriesTotalCount)
        assertTrue(duoPinnedActive.none { it is BookLibraryItem.SeriesStack && it.seriesKey == "duology" })
        val duoRemainder = duoPinnedActive.filterIsInstance<BookLibraryItem.SingleBook>().single { it.book.id == "duo_2" }
        assertEquals(2, duoRemainder.seriesTotalCount)

        // 4. Pinning tri_1 when remaining volumes (#2, #3) are ALL DONE:
        //    - ACTIVE omits the all-done remaining stack
        //    - ALL keeps the remaining stack
        //    - DONE uses full groups (includes #1..#3 in Trilogy stack, excludes pinned tri_1 standalone)
        val triActive = BookLibraryOrganizer.organize(books, BookShelfFilter.ACTIVE, BookSortOption.TITLE, false, true, "tri_1")
        val triActiveFirst = triActive[0] as BookLibraryItem.SingleBook
        assertEquals("tri_1", triActiveFirst.book.id)
        assertEquals(3, triActiveFirst.seriesTotalCount)
        assertTrue(triActive.none { it is BookLibraryItem.SeriesStack && it.seriesKey == "trilogy" })

        val triAll = BookLibraryOrganizer.organize(books, BookShelfFilter.ALL, BookSortOption.TITLE, false, true, "tri_1")
        val triAllFirst = triAll[0] as BookLibraryItem.SingleBook
        assertEquals("tri_1", triAllFirst.book.id)
        assertEquals(3, triAllFirst.seriesTotalCount)
        val triAllRemainder = triAll.filterIsInstance<BookLibraryItem.SeriesStack>().single { it.seriesKey == "trilogy" }
        assertEquals(listOf("tri_2", "tri_3"), triAllRemainder.books.map { it.id })
        assertEquals(2, triAllRemainder.totalCount)
        assertEquals(2, triAllRemainder.doneCount)

        val triDone = BookLibraryOrganizer.organize(books, BookShelfFilter.DONE, BookSortOption.TITLE, false, true, "tri_1")
        assertTrue(triDone.none { it is BookLibraryItem.SingleBook && it.book.id == "tri_1" })
        val triDoneStack = triDone.filterIsInstance<BookLibraryItem.SeriesStack>().single { it.seriesKey == "trilogy" }
        assertEquals(listOf("tri_1", "tri_2", "tri_3"), triDoneStack.books.map { it.id })
        assertEquals(3, triDoneStack.totalCount)
        assertEquals(2, triDoneStack.doneCount)

        // expandSeries stays untouched across all volumes (#1..#N)
        assertEquals(
            listOf("exp_1", "exp_2", "exp_3"),
            BookLibraryOrganizer.expandSeries(books, "the expanse").map { it.id },
        )

        // 5. Shelf count & organizeWithShelfCounts invariant across all combinations
        val onlyBooks = books.filter { it.isBook }
        val expectedSeriesCounts = BookLibraryOrganizer.computeSeriesCounts(onlyBooks)
        val testIds = listOf(null, "exp_1", "duo_1", "tri_1", "wtr_a", "fin_solo", "missing")
        for (id in testIds) {
            for (shelf in BookShelfFilter.entries) {
                for (sortOption in BookSortOption.entries) {
                    for (pin in listOf(true, false)) {
                        for (stack in listOf(true, false)) {
                            val result = BookLibraryOrganizer.organizeWithShelfCounts(
                                books = onlyBooks,
                                shelf = shelf,
                                sortOption = sortOption,
                                pinReadingFirst = pin,
                                stackSeries = stack,
                                continueReadingBookId = id,
                            )
                            val expectedCounts = BookLibraryOrganizer.computeShelfCounts(onlyBooks, stack, id)
                            val expectedItems = BookLibraryOrganizer.organize(onlyBooks, shelf, sortOption, pin, stack, id)
                            assertEquals(expectedCounts, result.shelfCounts)
                            assertEquals(expectedItems.map { it.stableKey }, result.items.map { it.stableKey })
                            assertEquals(result.shelfCounts.getValue(shelf), result.items.size)
                            for (single in result.items.filterIsInstance<BookLibraryItem.SingleBook>()) {
                                val expectedCount = if (single.seriesKey.isNotEmpty()) {
                                    expectedSeriesCounts[single.seriesKey] ?: 0
                                } else {
                                    0
                                }
                                assertEquals(expectedCount, single.seriesTotalCount)
                            }
                            assertEquals(
                                expectedItems.filterIsInstance<BookLibraryItem.SingleBook>()
                                    .map { it.book.id to it.seriesTotalCount },
                                result.items.filterIsInstance<BookLibraryItem.SingleBook>()
                                    .map { it.book.id to it.seriesTotalCount },
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun computeSeriesCounts_ignoresArticlesAndBlankSeriesAndCountsActivePlusDone() {
        val docs = listOf(
            book("exp_1", "Leviathan Wakes", shelf = "finished", location = DocumentLocations.ARCHIVE, seriesName = "The  Expanse ", seriesIndex = 1f),
            book("exp_2", "Caliban's War", shelf = "currently_reading", seriesName = "the expanse", seriesIndex = 2f),
            book("exp_3", "Abaddon's Gate", shelf = "did_not_finish", location = DocumentLocations.ARCHIVE, seriesName = "THE EXPANSE", seriesIndex = 3f),
            book("solo_1", "Solo Entry", shelf = "want_to_read", seriesName = "One Book Series", seriesIndex = 1f),
            book("blank_ser", "Standalone", shelf = "want_to_read", seriesName = "   "),
            ReaderDocumentEntity(
                id = "art_with_series",
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Article Should Be Ignored",
                seriesName = "The Expanse",
                seriesIndex = 99f,
            ),
        )

        val counts = BookLibraryOrganizer.computeSeriesCounts(docs)
        assertEquals(mapOf("the expanse" to 3, "one book series" to 1), counts)
        assertEquals(
            listOf("exp_1", "exp_2", "exp_3"),
            BookLibraryOrganizer.expandSeries(docs, "the expanse").map { it.id },
        )

        val organized = BookLibraryOrganizer.organizeWithShelfCounts(
            books = docs,
            shelf = BookShelfFilter.ACTIVE,
            sortOption = BookSortOption.TITLE,
            pinReadingFirst = false,
            stackSeries = true,
            continueReadingBookId = "exp_2",
        ).items
        assertTrue(organized.none { it is BookLibraryItem.SingleBook && !it.book.isBook })
        val pinned = organized.first() as BookLibraryItem.SingleBook
        assertEquals("exp_2", pinned.book.id)
        assertEquals(3, pinned.seriesTotalCount)
        val solo = organized.filterIsInstance<BookLibraryItem.SingleBook>().single { it.book.id == "solo_1" }
        assertEquals(1, solo.seriesTotalCount)
        val standalone = organized.filterIsInstance<BookLibraryItem.SingleBook>().single { it.book.id == "blank_ser" }
        assertEquals(0, standalone.seriesTotalCount)
    }
}
