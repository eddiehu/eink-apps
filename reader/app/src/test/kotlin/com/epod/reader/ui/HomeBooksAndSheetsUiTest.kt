package com.epod.reader.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookStatus
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.components.EInkFormatters
import com.epod.reader.ui.screens.BookDetailsSheet
import com.epod.reader.ui.screens.BooksSixRowListPage
import com.epod.reader.ui.screens.BooksSortAndViewSheet
import com.epod.reader.ui.screens.BooksThreeByTwoGridPage
import com.epod.reader.ui.screens.BooksTwoByTwoGridPage
import com.epod.reader.ui.screens.HomeScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.screens.HomeBooksActions
import com.epod.reader.ui.screens.HomeLaterActions
import com.epod.reader.ui.screens.HomeMediaLoaders
import com.epod.reader.ui.screens.HomeNavigationActions
import com.epod.reader.ui.screens.HomeScreenState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class HomeBooksAndSheetsUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `BookDetailsSheet stacks status and download buttons vertically on Kompakt at 140pct font scale`() {
        var selectedStatus by mutableStateOf(BookStatus.READING)
        var removedCount = 0

        val book = ReaderDocumentEntity(
            id = "b1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            isDownloaded = true,
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                BookDetailsSheet(
                    book = book,
                    isDownloading = false,
                    onSetStatus = { _, s -> selectedStatus = s },
                    onToggleFavorite = {},
                    onOpenBook = {},
                    onDownloadBook = {},
                    onRemoveDownload = { removedCount++ },
                    onDismiss = {},
                )
            }
        }

        val dnfNode = composeRule.onNodeWithText("Did Not Finish")
        val finishedNode = composeRule.onNodeWithText("Finished")
        val openNode = composeRule.onNodeWithText("Open Book")
        val removeNode = composeRule.onNodeWithText("Remove Download")

        dnfNode.assertIsDisplayed()
        removeNode.assertIsDisplayed()

        // Stacked buttons span full sheet inner width (~296dp on 320dp Kompakt) and stack vertically
        val finishedBounds = finishedNode.getUnclippedBoundsInRoot()
        val dnfBounds = dnfNode.getUnclippedBoundsInRoot()
        val openBounds = openNode.getUnclippedBoundsInRoot()
        val removeBounds = removeNode.getUnclippedBoundsInRoot()

        assertTrue("Expected Finished button to span full width", (finishedBounds.right - finishedBounds.left) >= 240.dp)
        assertTrue("Expected DNF button below Finished", dnfBounds.top >= finishedBounds.bottom)
        assertTrue("Expected Remove Download below Open Book", removeBounds.top >= openBounds.bottom)

        dnfNode.performClick()
        removeNode.performClick()
        assertEquals(BookStatus.DID_NOT_FINISH, selectedStatus)
        assertEquals(1, removedCount)
    }


    @Test
    fun `HomeBooksGrid footer retains progress bar width and single-line status at 140pct and 200pct scales`() {
        var uiFontScalePercent by mutableIntStateOf(140)
        var systemFontScale by mutableFloatStateOf(1.0f)

        val book = ReaderDocumentEntity(
            id = "grid_b1",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "did_not_finish",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            readingProgress = 0.42f,
            isDownloaded = true,
            isFavorite = true,
        )
        val nextBook = book.copy(
            id = "grid_b2",
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            seriesIndex = 11f,
        )
        val stack = BookLibraryItem.SeriesStack(
            seriesKey = "the_expanse",
            seriesName = "The Expanse",
            books = listOf(book, nextBook),
            representativeBook = nextBook,
            totalCount = 12,
            doneCount = 10,
            readingCount = 1,
            hasReadingBook = true,
            activityTimestampMs = 1_000L,
            addedAtMs = 1_000L,
        )

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, fontScale = systemFontScale),
            ) {
                EInkTheme(nightMode = false, uiFontScalePercent = uiFontScalePercent) {
                    Box(modifier = Modifier.width(320.dp).height(437.dp)) {
                        BooksTwoByTwoGridPage(
                            items = listOf(BookLibraryItem.SingleBook(book), stack),
                            nonEInkMode = false,
                            activeDownloads = emptySet(),
                            onOpenDocument = {},
                            onOpenSeriesStack = {},
                            onOpenBookDetails = {},
                            peekCachedCover = { null },
                            loadCoverBitmap = { null },
                        )
                    }
                }
            }
        }

        fun assertFooterInvariants(scaleLabel: String) {
            val bars = composeRule.onAllNodesWithTag("book_grid_progress_bar", useUnmergedTree = true)
            assertEquals(2, bars.fetchSemanticsNodes().size)
            for (idx in 0 until 2) {
                val barBounds = bars[idx].getUnclippedBoundsInRoot()
                assertTrue(
                    "Expected progress bar #$idx >= 24.dp at $scaleLabel, got ${barBounds.right - barBounds.left}",
                    (barBounds.right - barBounds.left) >= 23.5.dp,
                )
            }
            val bookLabelNode = composeRule.onNodeWithText("DNF · 42%", useUnmergedTree = true)
            bookLabelNode.assertIsDisplayed()
            val bookLabelBounds = bookLabelNode.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected single-line DNF · 42% height <= 36.dp at $scaleLabel, got ${bookLabelBounds.bottom - bookLabelBounds.top}",
                (bookLabelBounds.bottom - bookLabelBounds.top) <= 36.dp,
            )
            val stackMetaNode = composeRule.onNodeWithText("10/12 · #11", useUnmergedTree = true)
            stackMetaNode.assertIsDisplayed()
            val stackBounds = stackMetaNode.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected single-line stack meta height <= 36.dp at $scaleLabel, got ${stackBounds.bottom - stackBounds.top}",
                (stackBounds.bottom - stackBounds.top) <= 36.dp,
            )
            assertTrue("Expected stack meta within 320dp at $scaleLabel", stackBounds.right <= 320.5.dp)
        }

        assertFooterInvariants("140%")

        uiFontScalePercent = 100
        systemFontScale = 2.0f
        composeRule.waitForIdle()
        assertFooterInvariants("200%")
    }


    @Test
    fun `BooksTwoByTwoGridPage Continue Reading series badge isolates tap from openBook and hides for single-book series`() {
        val multiSeriesBook = ReaderDocumentEntity(
            id = "cr_multi",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        val singleSeriesBook = ReaderDocumentEntity(
            id = "cr_solo",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Solo Volume",
            author = "Ada",
            seriesName = "One Book Saga",
            seriesIndex = 1f,
            readingProgress = 0.25f,
            isDownloaded = true,
        )
        var useSolo by mutableStateOf(false)
        val openedDocs = mutableListOf<String>()
        val openedSeries = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                Box(modifier = Modifier.width(320.dp).height(437.dp)) {
                    val activeItem = if (useSolo) {
                        BookLibraryItem.SingleBook(
                            book = singleSeriesBook,
                            seriesKey = "one book saga",
                            seriesTotalCount = 1,
                        )
                    } else {
                        BookLibraryItem.SingleBook(
                            book = multiSeriesBook,
                            seriesKey = "the expanse",
                            seriesTotalCount = 3,
                        )
                    }
                    BooksTwoByTwoGridPage(
                        items = listOf(activeItem),
                        nonEInkMode = false,
                        activeDownloads = emptySet(),
                        continueReadingBookId = activeItem.book.id,
                        onOpenDocument = { openedDocs += it.id },
                        onOpenSeriesStack = { openedSeries += it },
                        onOpenBookDetails = {},
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    )
                }
            }
        }

        val seriesBadge = composeRule.onNodeWithContentDescription("View series The Expanse, 3 books")
        seriesBadge.assertIsDisplayed()
        composeRule.onNodeWithText("#2 / 3", useUnmergedTree = true).assertIsDisplayed()

        val badgeBounds = seriesBadge.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected >=36dp grid series badge width, got ${badgeBounds.right - badgeBounds.left}",
            (badgeBounds.right - badgeBounds.left) >= 35.5.dp,
        )
        assertTrue(
            "Expected >=36dp grid series badge height, got ${badgeBounds.bottom - badgeBounds.top}",
            (badgeBounds.bottom - badgeBounds.top) >= 35.5.dp,
        )
        val continueStripBounds = composeRule.onNodeWithText("CONTINUE", useUnmergedTree = true).getBoundsInRoot()
        assertTrue(
            "Expected series badge above CONTINUE strip without overlap",
            badgeBounds.bottom <= continueStripBounds.top,
        )

        seriesBadge.performClick()
        assertEquals(listOf("the expanse"), openedSeries)
        assertTrue("Tapping series badge must not open the book", openedDocs.isEmpty())

        composeRule.onNodeWithContentDescription(
            EInkFormatters.formatContinueReadingContentDescription(multiSeriesBook, isDownloading = false),
        ).performClick()
        assertEquals(listOf("cr_multi"), openedDocs)
        assertEquals(listOf("the expanse"), openedSeries)

        useSolo = true
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("View series One Book Saga, 1 books").assertDoesNotExist()
        composeRule.onNodeWithText("#1", useUnmergedTree = true).assertIsDisplayed()
    }


    @Test
    fun `BooksSortAndViewSheet exposes Compact grid, Large grid, and List icon view toggles`() {
        val selectedModes = mutableListOf<BookViewMode>()
        var currentMode by mutableStateOf(BookViewMode.GRID)

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkPickerHost {
                    BooksSortAndViewSheet(
                        sortOption = BookSortOption.RECENT_ACTIVITY,
                        viewMode = currentMode,
                        pinReadingFirst = true,
                        stackSeries = true,
                        onSelectSortOption = {},
                        onSelectViewMode = { mode ->
                            selectedModes += mode
                            currentMode = mode
                        },
                        onSetPinReadingFirst = {},
                        onSetStackSeries = {},
                        onDismiss = {},
                    )
                }
            }
        }

        val compactGridNode = composeRule.onNodeWithContentDescription("Compact grid")
        val largeGridNode = composeRule.onNodeWithContentDescription("Large grid")
        val listNode = composeRule.onNodeWithContentDescription("List")
        compactGridNode.assertIsDisplayed()
        largeGridNode.assertIsDisplayed()
        listNode.assertIsDisplayed()

        assertTrue(compactGridNode.getBoundsInRoot().right <= largeGridNode.getBoundsInRoot().left + 2.dp)
        assertTrue(largeGridNode.getBoundsInRoot().right <= listNode.getBoundsInRoot().left + 2.dp)

        compactGridNode.performClick()
        listNode.performClick()
        largeGridNode.performClick()
        assertEquals(listOf(BookViewMode.GRID_3, BookViewMode.LIST, BookViewMode.GRID), selectedModes)
    }


    @Test
    fun `BooksThreeByTwoGridPage renders 6 items cleanly at 140pct scale and isolates Continue Reading series badge tap`() {
        val continueBook = ReaderDocumentEntity(
            id = "cr_3grid",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        val extraBooks = (1..5).map { idx ->
            BookLibraryItem.SingleBook(
                book = ReaderDocumentEntity(
                    id = "b_3grid_$idx",
                    kind = DocumentKinds.BOOK,
                    location = DocumentLocations.LATER,
                    shelf = "want_to_read",
                    title = "Book Title $idx",
                    author = "Author $idx",
                    readingProgress = idx * 0.15f,
                    isDownloaded = true,
                ),
            )
        }
        val openedDocs = mutableListOf<String>()
        val openedSeries = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                Box(modifier = Modifier.width(320.dp).height(437.dp)) {
                    BooksThreeByTwoGridPage(
                        items = listOf(
                            BookLibraryItem.SingleBook(
                                book = continueBook,
                                seriesKey = "the expanse",
                                seriesTotalCount = 3,
                            ),
                        ) + extraBooks,
                        nonEInkMode = false,
                        activeDownloads = emptySet(),
                        continueReadingBookId = continueBook.id,
                        onOpenDocument = { openedDocs += it.id },
                        onOpenSeriesStack = { openedSeries += it },
                        onOpenBookDetails = {},
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    )
                }
            }
        }

        val bars = composeRule.onAllNodesWithTag("book_grid_progress_bar", useUnmergedTree = true)
        assertEquals(6, bars.fetchSemanticsNodes().size)
        val seriesBadge = composeRule.onNodeWithContentDescription("View series The Expanse, 3 books")
        seriesBadge.assertIsDisplayed()
        val badgeBounds = seriesBadge.getUnclippedBoundsInRoot()
        val continueStripBounds = composeRule.onNodeWithText("CONTINUE", useUnmergedTree = true).getBoundsInRoot()
        assertTrue(
            "Expected series badge above CONTINUE strip in 3-grid",
            badgeBounds.bottom <= continueStripBounds.top,
        )

        seriesBadge.performClick()
        assertEquals(listOf("the expanse"), openedSeries)
        assertTrue(openedDocs.isEmpty())

        composeRule.onNodeWithContentDescription("Book Title 5").performClick()
        assertEquals(listOf("b_3grid_5"), openedDocs)
    }


    @Test
    fun `BooksSixRowListPage Continue Reading series button isolates tap and fits without clipping at 140pct scale`() {
        val multiSeriesBook = ReaderDocumentEntity(
            id = "cr_list_multi",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War: A Very Long Subtitle That Must Ellipsize Cleanly",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        val openedDocs = mutableListOf<String>()
        val openedSeries = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                Box(modifier = Modifier.width(320.dp).height(437.dp)) {
                    BooksSixRowListPage(
                        items = listOf(
                            BookLibraryItem.SingleBook(
                                book = multiSeriesBook,
                                seriesKey = "the expanse",
                                seriesTotalCount = 9,
                            ),
                        ),
                        activeDownloads = emptySet(),
                        isInsideSeriesStack = false,
                        continueReadingBookId = multiSeriesBook.id,
                        onOpenDocument = { openedDocs += it.id },
                        onOpenSeriesStack = { openedSeries += it },
                        onOpenBookDetails = {},
                    )
                }
            }
        }

        val seriesButton = composeRule.onNodeWithContentDescription("View series The Expanse, 9 books")
        val detailsButton = composeRule.onNodeWithContentDescription("Book details for ${multiSeriesBook.title}")
        val continueBadge = composeRule.onNodeWithText("CONTINUE", useUnmergedTree = true)
        seriesButton.assertIsDisplayed()
        detailsButton.assertIsDisplayed()
        continueBadge.assertIsDisplayed()

        val seriesBounds = seriesButton.getUnclippedBoundsInRoot()
        val detailsBounds = detailsButton.getUnclippedBoundsInRoot()
        val continueBounds = continueBadge.getUnclippedBoundsInRoot()
        assertTrue("Expected series button to the left of details button", seriesBounds.right <= detailsBounds.left)
        assertTrue("Expected details button within 320dp viewport", detailsBounds.right <= 320.5.dp)
        assertTrue("Expected CONTINUE badge left of series button", continueBounds.right <= seriesBounds.left)

        seriesButton.performClick()
        assertEquals(listOf("the expanse"), openedSeries)
        assertTrue("Tapping list series button must not open book", openedDocs.isEmpty())

        composeRule.onNodeWithText(multiSeriesBook.title, useUnmergedTree = true).performClick()
        assertEquals(listOf("cr_list_multi"), openedDocs)
    }


    @Test
    fun `BookDetailsSheet renders View Series button only for multi-book series with non-null callback`() {
        val book = ReaderDocumentEntity(
            id = "b_det",
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            isDownloaded = true,
        )
        var seriesBookCount by mutableIntStateOf(3)
        var enableSeriesAction by mutableStateOf(true)
        var openSeriesClicks = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, uiFontScalePercent = 140) {
                BookDetailsSheet(
                    book = book,
                    isDownloading = false,
                    onSetStatus = { _, _ -> },
                    onToggleFavorite = {},
                    onOpenBook = {},
                    onDownloadBook = {},
                    onRemoveDownload = {},
                    onDismiss = {},
                    seriesBookCount = seriesBookCount,
                    onOpenSeries = if (enableSeriesAction) ({ openSeriesClicks++ }) else null,
                )
            }
        }

        val viewSeriesBtn = composeRule.onNodeWithText("View Series (3)")
        viewSeriesBtn.assertIsDisplayed()
        val btnBounds = viewSeriesBtn.getUnclippedBoundsInRoot()
        assertTrue("Expected full-width View Series button", (btnBounds.right - btnBounds.left) >= 240.dp)
        viewSeriesBtn.performClick()
        assertEquals(1, openSeriesClicks)

        seriesBookCount = 1
        composeRule.waitForIdle()
        composeRule.onNodeWithText("View Series (1)").assertDoesNotExist()

        seriesBookCount = 3
        enableSeriesAction = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText("View Series (3)").assertDoesNotExist()
    }


    @Test
    fun `HomeScreen BookDetailsSheet View Series stays stable during Non-E-Ink exit without double-firing and hides inside opened series`() {
        val acc = AccountRecord(
            id = AccountId("readwise_books"),
            provider = ProviderType.READWISE,
            displayLabel = "Token",
            credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
        )
        val expanse1 = ReaderDocumentEntity(
            id = "exp_1",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.ARCHIVE,
            shelf = "finished",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 1f,
            readingProgress = 1f,
        )
        val expanse2 = ReaderDocumentEntity(
            id = "exp_2",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Caliban's War",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 2f,
            readingProgress = 0.42f,
            isDownloaded = true,
        )
        val expanse3 = ReaderDocumentEntity(
            id = "exp_3",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "want_to_read",
            title = "Abaddon's Gate",
            author = "James S. A. Corey",
            seriesName = "The Expanse",
            seriesIndex = 3f,
        )
        val books = listOf(expanse1, expanse2, expanse3)
        val organized = BookLibraryOrganizer.organizeWithShelfCounts(
            books = books,
            shelf = BookShelfFilter.ACTIVE,
            sortOption = BookSortOption.RECENT_ACTIVITY,
            pinReadingFirst = true,
            stackSeries = true,
            continueReadingBookId = expanse2.id,
        )
        var openedSeriesKey by mutableStateOf<String?>(null)
        var selectedBookForDetails by mutableStateOf<ReaderDocumentEntity?>(expanse2)
        var closeDetailsCount = 0
        val openSeriesCalls = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.BOOKS,
                        articleFilter = ArticleFilter.LATER,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = books,
                        organizedBooks = organized.items,
                        continueReadingBook = expanse2,
                        openedSeriesBooks = if (openedSeriesKey != null) books else emptyList(),
                        openedSeriesKey = openedSeriesKey,
                        bookShelfCounts = organized.shelfCounts,
                        selectedBookForDetails = selectedBookForDetails,
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        nonEInkMode = true,
                        activeDownloads = emptySet(),
                        accountSnapshot = AccountStoreSnapshot(
                            legacyMigrationDone = true,
                            accounts = listOf(acc),
                            tabBindings = mapOf(TabSlot.BOOKS to acc.id),
                        ),
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    laterActions = HomeLaterActions(
                        onSelectArticleFilter = {},
                        onLaterPageChange = {},
                        onArchivePageChange = {},
                    ),
                    booksActions = HomeBooksActions(
                        onBooksPageChange = {},
                        onOpenSeriesStack = { key ->
                            openSeriesCalls += key
                            openedSeriesKey = key
                        },
                        onCloseSeriesStack = { openedSeriesKey = null },
                        onCloseBookDetails = {
                            closeDetailsCount++
                            selectedBookForDetails = null
                        },
                    ),
                    mediaLoaders = HomeMediaLoaders(
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    ),
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("View Series (3)").assertIsDisplayed()

        // Pause clock during 180ms Non-E-Ink exit animation to verify stability and no double-fire
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText("View Series (3)").performClick()
        composeRule.mainClock.advanceTimeBy(50L)
        assertEquals(1, closeDetailsCount)
        assertEquals(listOf("the expanse"), openSeriesCalls)
        assertEquals("the expanse", openedSeriesKey)
        composeRule.onNodeWithText("View Series (3)").assertExists()

        // Second tap mid-exit must not double-fire
        composeRule.onNodeWithText("View Series (3)").performClick()
        composeRule.mainClock.advanceTimeBy(50L)
        assertEquals(1, closeDetailsCount)
        assertEquals(listOf("the expanse"), openSeriesCalls)

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("View Series (3)").assertDoesNotExist()

        // Reopening BookDetailsSheet inside the opened series stack omits View Series (3)
        selectedBookForDetails = expanse2
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Open Book").assertIsDisplayed()
        composeRule.onNodeWithText("View Series (3)").assertDoesNotExist()
    }

}
