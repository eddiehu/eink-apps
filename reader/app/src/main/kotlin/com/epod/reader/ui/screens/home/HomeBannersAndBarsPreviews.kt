package com.epod.reader.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.ui.components.KompaktPreviewContainer
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.AuthSpec
import com.epod.reader.backends.model.BackendDescriptor
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryOrganizer
import com.epod.reader.data.db.BookShelfFilter
import com.epod.reader.data.db.BookSortOption
import com.epod.reader.data.db.BookViewMode
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.HomeTab

@Composable
private fun BooksContinueReadingPreviewContent(bookViewMode: BookViewMode) {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    val expanseBook1 = ReaderDocumentEntity(
        id = "b1",
        tabSlot = TabSlot.BOOKS.name,
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.ARCHIVE,
        shelf = "finished",
        title = "Leviathan Wakes",
        author = "James S. A. Corey",
        seriesName = "The Expanse",
        seriesIndex = 1f,
        readingProgress = 1f,
        isDownloaded = false,
    )
    val expanseBook2 = ReaderDocumentEntity(
        id = "b2",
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
    val expanseBook3 = ReaderDocumentEntity(
        id = "b3",
        tabSlot = TabSlot.BOOKS.name,
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "want_to_read",
        title = "Abaddon's Gate",
        author = "James S. A. Corey",
        seriesName = "The Expanse",
        seriesIndex = 3f,
        readingProgress = 0f,
        isDownloaded = false,
    )
    val singleBook = ReaderDocumentEntity(
        id = "b4",
        tabSlot = TabSlot.BOOKS.name,
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "want_to_read",
        title = "The Name of the Wind",
        author = "Patrick Rothfuss",
        seriesName = "Kingkiller",
        seriesIndex = 1f,
        readingProgress = 0f,
        isDownloaded = true,
    )
    val books = listOf(expanseBook1, expanseBook2, expanseBook3, singleBook)
    val organized = BookLibraryOrganizer.organizeWithShelfCounts(
        books = books,
        shelf = BookShelfFilter.ACTIVE,
        sortOption = BookSortOption.RECENT_ACTIVITY,
        pinReadingFirst = true,
        stackSeries = true,
        continueReadingBookId = expanseBook2.id,
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        HomeScreen(
            state = HomeScreenState(
                selectedTab = HomeTab.BOOKS,
                articleFilter = ArticleFilter.LATER,
                laterArticles = emptyList(),
                archiveArticles = emptyList(),
                books = books,
                organizedBooks = organized.items,
                continueReadingBook = expanseBook2,
                bookViewMode = bookViewMode,
                bookShelfCounts = organized.shelfCounts,
                laterPage = 0,
                archivePage = 0,
                booksPage = 0,
                activeDownloads = emptySet(),
                accountSnapshot = AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(rwAcc),
                    tabBindings = mapOf(TabSlot.BOOKS to rwAcc.id),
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
            ),
            mediaLoaders = HomeMediaLoaders(
                peekCachedCover = { null },
                loadCoverBitmap = { null },
            ),
        )
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun BooksContinueReadingHomeKompaktPreview() {
    BooksContinueReadingPreviewContent(bookViewMode = BookViewMode.GRID)
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun BooksListContinueReadingKompaktPreview() {
    BooksContinueReadingPreviewContent(bookViewMode = BookViewMode.LIST)
}

@Composable
private fun LaterContinueReadingPreviewContent(uiFontScalePercent: Int = 100) {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    // Fixed historical baseline (Nov 2023) so HomeScreen's relativeTimeNowMs always formats deterministic "MMM d 'yy" labels
    val previewNowMs = 1_700_000_000_000L
    val articles = listOf(
        ReaderDocumentEntity(
            id = "l1",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Designing Crisp E-Ink Interfaces for Pocket Readers",
            sourceName = "Stratechery",
            summary = "How fixed-slot paging and two-token palettes keep Carta 1300 screens fast.",
            readingMinutes = 8,
            readingProgress = 0.42f,
            addedAtMs = previewNowMs - 2 * 3_600_000L,
            lastReadAtMs = previewNowMs - 1_800_000L,
            isDownloaded = true,
        ),
        ReaderDocumentEntity(
            id = "l2",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "A Field Guide to StaticLayout Pagination",
            sourceName = "Pragmatic Engineer",
            summary = "Measuring line heights off the main thread without layout jitter.",
            readingMinutes = 12,
            readingProgress = 0f,
            addedAtMs = previewNowMs - 6 * 3_600_000L,
            isDownloaded = true,
        ),
        ReaderDocumentEntity(
            id = "l3",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Why Reverse-Chronological Saved Order Matters",
            sourceName = "Ribbonfarm",
            summary = "Keeping newly saved essays pinned at the top while resuming mid-read drafts.",
            readingMinutes = 5,
            readingProgress = 0.15f,
            addedAtMs = previewNowMs - 24 * 3_600_000L,
            isDownloaded = true,
        ),
        ReaderDocumentEntity(
            id = "l4",
            tabSlot = TabSlot.LATER.name,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Notes on Calibre Series Metadata",
            sourceName = "EPUB Journal",
            summary = "Sniffing OPF package attributes over bounded HTTP Range requests.",
            readingMinutes = 4,
            readingProgress = 0f,
            addedAtMs = previewNowMs - 48 * 3_600_000L,
            isDownloaded = false,
        ),
    )
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        HomeScreen(
            state = HomeScreenState(
                selectedTab = HomeTab.LATER,
                articleFilter = ArticleFilter.LATER,
                laterArticles = articles,
                archiveArticles = emptyList(),
                books = emptyList(),
                continueReadingLaterArticle = articles[0],
                laterPage = 0,
                archivePage = 0,
                booksPage = 0,
                activeDownloads = emptySet(),
                accountSnapshot = AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(rwAcc),
                    tabBindings = mapOf(TabSlot.LATER to rwAcc.id),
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
            ),
            mediaLoaders = HomeMediaLoaders(
                peekCachedCover = { null },
                loadCoverBitmap = { null },
            ),
        )
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun LaterContinueReadingHomeKompaktPreview() {
    LaterContinueReadingPreviewContent(uiFontScalePercent = 100)
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun LaterContinueReadingLargeUiFontKompaktPreview() {
    LaterContinueReadingPreviewContent(uiFontScalePercent = 140)
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun UnconfiguredFeedHomeKompaktPreview() {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_1"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        KompaktPreviewContainer(
            mode = KompaktPreviewMode.OFF,
            onExitPreview = {},
        ) {
            HomeScreen(
                state = HomeScreenState(
                    selectedTab = HomeTab.FEED,
                    articleFilter = ArticleFilter.LATER,
                    laterArticles = emptyList(),
                    archiveArticles = emptyList(),
                    books = emptyList(),
                    laterPage = 0,
                    archivePage = 0,
                    booksPage = 0,
                    activeDownloads = emptySet(),
                    accountSnapshot = AccountStoreSnapshot(
                        legacyMigrationDone = true,
                        accounts = listOf(rwAcc),
                        tabBindings = mapOf(TabSlot.LATER to rwAcc.id),
                    ),
                    allDescriptors = listOf(
                        BackendDescriptor(
                            provider = ProviderType.READWISE,
                            displayName = "Readwise",
                            supportedTabs = ProviderType.READWISE.supportedTabs,
                            authSpec = AuthSpec.TokenAuth(
                                helperText = "readwise.io/access_token",
                            ),
                            capabilitiesByTab = emptyMap(),
                        ),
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
                ),
                mediaLoaders = HomeMediaLoaders(
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
                ),
            )
        }
    }
}
