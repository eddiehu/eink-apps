package com.epod.reader.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.BookLibraryItem
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.screens.HomeScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.screens.HomeBooksActions
import com.epod.reader.ui.screens.HomeFeedActions
import com.epod.reader.ui.screens.HomeLaterActions
import com.epod.reader.ui.screens.HomeMediaLoaders
import com.epod.reader.ui.screens.HomeNavigationActions
import com.epod.reader.ui.screens.HomeScreenState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class HomeScreenInlineActionsTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

    private val rwAccount = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token ••••4f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )

    private val accountSnapshot = AccountStoreSnapshot(
        legacyMigrationDone = true,
        accounts = listOf(rwAccount),
        tabBindings = mapOf(
            TabSlot.FEED to rwAccount.id,
            TabSlot.LATER to rwAccount.id,
            TabSlot.BOOKS to rwAccount.id,
        ),
    )

    private fun sampleFeed(count: Int = 5, seen: Boolean = false): List<ReaderDocumentEntity> =
        (1..count).map { idx ->
            ReaderDocumentEntity(
                id = if (seen) "feed_s_$idx" else "feed_u_$idx",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = if (seen) "Seen Feed Story $idx" else "Unseen Feed Story $idx",
                sourceName = "Source $idx",
                summary = "Summary $idx",
                readingMinutes = 4,
                feedPublishedAtMs = 1_796_385_600_000L - idx * 60_000L,
                isSeen = seen,
            )
        }

    private fun sampleArticles(count: Int = 5, archived: Boolean = false): List<ReaderDocumentEntity> =
        (1..count).map { idx ->
            ReaderDocumentEntity(
                id = if (archived) "arch_$idx" else "later_$idx",
                tabSlot = TabSlot.LATER.name,
                kind = DocumentKinds.ARTICLE,
                location = if (archived) DocumentLocations.ARCHIVE else DocumentLocations.LATER,
                title = if (archived) "Archived Essay $idx" else "Later Essay $idx",
                sourceName = "Pub $idx",
                summary = "Essay summary $idx",
                readingMinutes = 6,
                addedAtMs = 1_796_385_600_000L - idx * 60_000L,
                sortTimestampMs = 1_796_385_600_000L - idx * 60_000L,
                isFavorite = idx == 2,
            )
        }

    @Test
    fun feedUnseenSessionSeenAndSeenLongPress_showCorrectLabelsAndExecuteCallbacks() {
        var feedFilter by mutableStateOf(FeedFilter.UNSEEN)
        var sessionSeenIds by mutableStateOf(setOf("feed_u_2"))
        val toggledSeen = mutableListOf<String>()
        val savedToLater = mutableListOf<String>()
        val unseenDocs = sampleFeed(count = 3, seen = false)
        val seenDocs = sampleFeed(count = 2, seen = true)

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        feedFilter = feedFilter,
                        articleFilter = ArticleFilter.LATER,
                        feedUnseenArticles = unseenDocs,
                        feedSeenArticles = seenDocs,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
                        sessionSeenIds = sessionSeenIds,
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    feedActions = HomeFeedActions(
                        onSelectFeedFilter = { feedFilter = it },
                        onToggleFeedSeen = { toggledSeen += it.id },
                        onSaveFeedToLater = { savedToLater += it.id },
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

        // Unread item shows "Mark Read" + "Save"
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mark Read").assertIsDisplayed()
        composeRule.onNodeWithText("Save").assertIsDisplayed()
        composeRule.onNodeWithText("Mark Read").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_1"), toggledSeen)
        composeRule.onNodeWithText("Mark Read").assertDoesNotExist()

        // Session-read item on Unread tab shows "Mark Unread" + "Save"
        composeRule.onNodeWithText("Unseen Feed Story 2").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mark Unread").assertIsDisplayed()
        composeRule.onNodeWithText("Save").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_2"), savedToLater)
        composeRule.onNodeWithText("Mark Unread").assertDoesNotExist()

        // Read filter item shows "Mark Unread" + "Save"
        feedFilter = FeedFilter.SEEN
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Seen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mark Unread").assertIsDisplayed()
        composeRule.onNodeWithText("Save").assertIsDisplayed()
        composeRule.onNodeWithText("Mark Unread").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_1", "feed_s_1"), toggledSeen)
    }

    @Test
    fun laterAndArchiveLongPress_respectContinueReadingAndCapabilities() {
        var articleFilter by mutableStateOf(ArticleFilter.LATER)
        var capabilities by mutableStateOf(BackendCapabilities(supportsArchive = true, supportsFavorites = true))
        val laterDocs = sampleArticles(count = 3, archived = false)
        val archiveDocs = sampleArticles(count = 2, archived = true)
        val archivedIds = mutableListOf<String>()
        val favoritedIds = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.LATER,
                        articleFilter = articleFilter,
                        laterArticles = laterDocs,
                        archiveArticles = archiveDocs,
                        books = emptyList(),
                        continueReadingLaterArticle = laterDocs[0],
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                        laterCapabilities = capabilities,
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    laterActions = HomeLaterActions(
                        onSelectArticleFilter = { articleFilter = it },
                        onLaterPageChange = {},
                        onArchivePageChange = {},
                        onToggleLaterArchive = { archivedIds += it.id },
                        onToggleLaterFavorite = { favoritedIds += it.id },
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

        // Continue Reading row on Later opens inline strip cleanly
        composeRule.onNodeWithText("Later Essay 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Archive article").assertIsDisplayed()
        composeRule.onNodeWithText("Favorite").assertIsDisplayed()
        composeRule.onNodeWithText("Favorite").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("later_1"), favoritedIds)

        // Already-favorited row shows "Remove Favorite"
        composeRule.onNodeWithText("Later Essay 2").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove Favorite").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Archive article").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("later_2"), archivedIds)

        // Archive tab shows "Move to Saved" + "Remove Favorite"/"Favorite"
        articleFilter = ArticleFilter.ARCHIVE
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Archived Essay 2").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Move to Saved").assertIsDisplayed()
        composeRule.onNodeWithText("Remove Favorite").assertIsDisplayed()

        // Disabled capabilities stay open and do not invoke callbacks on tap
        capabilities = BackendCapabilities(supportsArchive = false, supportsFavorites = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Move to Saved").performClick()
        composeRule.onNodeWithText("Remove Favorite").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("later_2"), archivedIds)
        assertEquals(listOf("later_1"), favoritedIds)
        composeRule.onNodeWithText("Move to Saved").assertIsDisplayed()
    }

    @Test
    fun nonEInkFeedSwipeActions_toggleSeenAndSaveToLater() {
        var feedFilter by mutableStateOf(FeedFilter.UNSEEN)
        val toggledSeen = mutableListOf<String>()
        val savedToLater = mutableListOf<String>()
        val unseenDocs = sampleFeed(count = 3, seen = false)
        val seenDocs = sampleFeed(count = 2, seen = true)

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        feedFilter = feedFilter,
                        articleFilter = ArticleFilter.LATER,
                        feedUnseenArticles = unseenDocs,
                        feedSeenArticles = seenDocs,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
                        sessionSeenIds = setOf("feed_u_2"),
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        nonEInkMode = true,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    feedActions = HomeFeedActions(
                        onSelectFeedFilter = { feedFilter = it },
                        onToggleFeedSeen = { toggledSeen += it.id },
                        onSaveFeedToLater = { savedToLater += it.id },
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
        composeRule.waitForIdle()

        // Short right-to-left swipe on Unseen Feed Story 1 -> Mark Read
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(280f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_1"), toggledSeen)
        assertTrue(savedToLater.isEmpty())

        // Long right-to-left swipe on Unseen Feed Story 2 -> Save to Later
        composeRule.onNodeWithText("Unseen Feed Story 2").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(100f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_2"), savedToLater)
        assertEquals(listOf("feed_u_1"), toggledSeen)

        // Left-to-right swipe on Feed row is unclaimed (reserved for swipe-back)
        composeRule.onNodeWithText("Unseen Feed Story 3").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_1"), toggledSeen)
        assertEquals(listOf("feed_u_2"), savedToLater)

        // Switch to Seen filter: short right-to-left swipe toggles Unread; TalkBack customActions lists Mark unread + Save
        feedFilter = FeedFilter.SEEN
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Seen Feed Story 1").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(280f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_1", "feed_s_1"), toggledSeen)

        val seenCustomActions = composeRule.onNodeWithText("Seen Feed Story 2")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Mark unread", "Save"), seenCustomActions.map { it.label })
    }

    @Test
    fun nonEInkPushedFeedList_leftToRightSwipeNavigatesBackWithoutTriggeringRowActions() {
        val unseenDocs = sampleFeed(count = 3, seen = false)
        var destination by mutableStateOf<FeedDestination>(FeedDestination.All)
        var backCount = 0
        val toggledSeen = mutableListOf<String>()
        val savedToLater = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        feedFilter = FeedFilter.UNSEEN,
                        articleFilter = ArticleFilter.LATER,
                        feedUnseenArticles = unseenDocs,
                        feedSeenArticles = emptyList(),
                        feedCapabilities = BackendCapabilities(supportsFeedDirectory = true),
                        feedDestination = destination,
                        activeFeedDestinationTitle = if (destination == FeedDestination.Directory) "Feeds" else "All",
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        nonEInkMode = true,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    feedActions = HomeFeedActions(
                        onNavigateBackToFeedDirectory = {
                            backCount++
                            destination = FeedDestination.Directory
                        },
                        onToggleFeedSeen = { toggledSeen += it.id },
                        onSaveFeedToLater = { savedToLater += it.id },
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
        composeRule.waitForIdle()

        // Swiping left-to-right directly on a Feed article row triggers push-nav swipe-back to Feeds directory
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput {
            swipeRight(startX = 40f, endX = 360f, durationMillis = 150)
        }
        composeRule.waitForIdle()

        assertEquals(1, backCount)
        assertEquals(FeedDestination.Directory, destination)
        assertTrue(toggledSeen.isEmpty())
        assertTrue(savedToLater.isEmpty())
    }

    @Test
    fun nonEInkLaterAndArchiveSwipeActions_respectCapabilitiesAndBlockDisabledSides() {
        var articleFilter by mutableStateOf(ArticleFilter.LATER)
        var capabilities by mutableStateOf(BackendCapabilities(supportsArchive = true, supportsFavorites = true))
        val laterDocs = sampleArticles(count = 3, archived = false)
        val archiveDocs = sampleArticles(count = 2, archived = true)
        val archivedIds = mutableListOf<String>()
        val favoritedIds = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.LATER,
                        articleFilter = articleFilter,
                        laterArticles = laterDocs,
                        archiveArticles = archiveDocs,
                        books = emptyList(),
                        continueReadingLaterArticle = laterDocs[0],
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        nonEInkMode = true,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                        laterCapabilities = capabilities,
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    laterActions = HomeLaterActions(
                        onSelectArticleFilter = { articleFilter = it },
                        onLaterPageChange = {},
                        onArchivePageChange = {},
                        onToggleLaterArchive = { archivedIds += it.id },
                        onToggleLaterFavorite = { favoritedIds += it.id },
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
        composeRule.waitForIdle()

        // Later: Swipe right -> Favorite, Swipe left -> Archive
        composeRule.onNodeWithText("Later Essay 1").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("later_1"), favoritedIds)

        composeRule.onNodeWithText("Later Essay 2").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("later_2"), archivedIds)

        // Archive: Swipe right -> Remove Favorite, Swipe left -> Move to Later
        articleFilter = ArticleFilter.ARCHIVE
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Archived Essay 2").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("later_1", "arch_2"), favoritedIds)

        composeRule.onNodeWithText("Archived Essay 1").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("later_2", "arch_1"), archivedIds)

        // When supportsArchive = false, left swipe is blocked and Move to Later is omitted from customActions
        capabilities = BackendCapabilities(supportsArchive = false, supportsFavorites = true)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Archived Essay 1").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(140f, centerY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Move to Saved").assertDoesNotExist()
        composeRule.onNodeWithText("Archived Essay 1").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(listOf("later_2", "arch_1"), archivedIds)
        val archiveNoArchActions = composeRule.onNodeWithText("Archived Essay 1")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Add to favorites"), archiveNoArchActions.map { it.label })

        // When supportsFavorites = false, right swipe is blocked and favorites action is omitted
        capabilities = BackendCapabilities(supportsArchive = true, supportsFavorites = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Archived Essay 2").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(260f, centerY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Remove Favorite").assertDoesNotExist()
        composeRule.onNodeWithText("Archived Essay 2").performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(listOf("later_1", "arch_2"), favoritedIds)
        val archiveNoFavActions = composeRule.onNodeWithText("Archived Essay 2")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move article to Saved"), archiveNoFavActions.map { it.label })
    }

    @Test
    fun nonEInkBooksTab_hasNoSwipeActionsAndOpensBookDetailsOnLongPress() {
        val openedDetails = mutableListOf<String>()
        val sampleBook = ReaderDocumentEntity(
            id = "book_1",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            readingProgress = 0.4f,
        )

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.BOOKS,
                        articleFilter = ArticleFilter.LATER,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = listOf(sampleBook),
                        bookViewMode = com.epod.reader.data.db.BookViewMode.LIST,
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        nonEInkMode = true,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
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
                        onOpenBookDetails = { openedDetails += it },
                    ),
                    mediaLoaders = HomeMediaLoaders(
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    ),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Leviathan Wakes").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(260f, centerY))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Favorite").assertDoesNotExist()
        composeRule.onNodeWithText("Archive").assertDoesNotExist()
        composeRule.onNodeWithText("Leviathan Wakes").performTouchInput { up() }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Leviathan Wakes").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(listOf("book_1"), openedDetails)
    }

    @Test
    fun booksTabLongPress_remainsUntouchedAndOpensBookDetails() {
        val openedDetails = mutableListOf<String>()
        val sampleBook = ReaderDocumentEntity(
            id = "book_1",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Leviathan Wakes",
            author = "James S. A. Corey",
            readingProgress = 0.4f,
        )

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.BOOKS,
                        articleFilter = ArticleFilter.LATER,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = listOf(sampleBook),
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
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
                        onOpenBookDetails = { openedDetails += it },
                    ),
                    mediaLoaders = HomeMediaLoaders(
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    ),
                )
            }
        }

        composeRule.onNodeWithContentDescription("Leviathan Wakes").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(listOf("book_1"), openedDetails)
        composeRule.onNodeWithText("Archive").assertDoesNotExist()
        composeRule.onNodeWithText("Save").assertDoesNotExist()
    }

    @Test
    fun eInkHomeToastClearsHomeBottomTabBar() {
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        feedFilter = FeedFilter.UNSEEN,
                        articleFilter = ArticleFilter.LATER,
                        feedUnseenArticles = sampleFeed(count = 2),
                        feedSeenArticles = emptyList(),
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                        nonEInkMode = false,
                        homeToastMessage = "Saved",
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    feedActions = HomeFeedActions(
                        onSelectFeedFilter = {},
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
        composeRule.waitForIdle()

        val toastBounds = composeRule.onNode(
            hasText("Saved") and !SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        ).getUnclippedBoundsInRoot()
        val tabBarBounds = composeRule.onNodeWithText("Books").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected toast bottom (${toastBounds.bottom}) to clear HomeBottomTabBar top (${tabBarBounds.top})",
            toastBounds.bottom <= tabBarBounds.top,
        )
    }

    @Test
    fun homeScreen_wiresTabSwitchingAndSeriesStackCloseCallback() {
        var selectedTab by mutableStateOf(HomeTab.BOOKS)
        var openedSeriesKey by mutableStateOf<String?>("stormlight")
        var closeSeriesCount = 0
        val seriesBook1 = ReaderDocumentEntity(
            id = "series_book_1", tabSlot = TabSlot.BOOKS.name, kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER, shelf = "currently_reading",
            title = "The Way of Kings", author = "Brandon Sanderson", seriesName = "Stormlight Archive", seriesIndex = 1f,
        )
        val seriesBooks = listOf(seriesBook1)
        val shelfItems = listOf<BookLibraryItem>(
            BookLibraryItem.SeriesStack(
                seriesKey = "stormlight", seriesName = "Stormlight Archive", books = seriesBooks,
                representativeBook = seriesBook1, totalCount = 1, doneCount = 0, readingCount = 1,
                hasReadingBook = true, activityTimestampMs = 1_000L, addedAtMs = 1_000L,
            ),
        )

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = selectedTab,
                        articleFilter = ArticleFilter.LATER,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = seriesBooks,
                        organizedBooks = shelfItems,
                        openedSeriesBooks = if (openedSeriesKey != null) seriesBooks else emptyList(),
                        openedSeriesKey = openedSeriesKey,
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        nonEInkMode = true,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = { selectedTab = it },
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
                        onCloseSeriesStack = { closeSeriesCount++; openedSeriesKey = null },
                    ),
                    mediaLoaders = HomeMediaLoaders(
                        peekCachedCover = { null },
                        loadCoverBitmap = { null },
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The Way of Kings").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back to Books").performClick()
        composeRule.waitForIdle()
        assertEquals(1, closeSeriesCount)
        assertEquals(null, openedSeriesKey)

        composeRule.onNodeWithText("Feed").performClick()
        composeRule.waitForIdle()
        assertEquals(HomeTab.FEED, selectedTab)
    }

    @Test
    fun nonEInkFeedUnseen_allowsScrollingAllItemsOffScreenToMarkAllSeen() {
        var feedFilter by mutableStateOf(FeedFilter.UNSEEN)
        var sessionSeenIds by mutableStateOf(emptySet<String>())
        val markedOnScroll = mutableListOf<String>()
        var markAllTapped = 0
        val unseenDocs = (0 until 2).map { idx ->
            ReaderDocumentEntity(
                id = "feed_$idx",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Scrollable Feed Story $idx",
                sourceName = "Source $idx",
                summary = "Summary $idx",
                readingMinutes = 4,
                feedPublishedAtMs = 1_796_385_600_000L - idx * 60_000L,
                isSeen = false,
            )
        }
        val seenDocs = sampleFeed(count = 2, seen = true)

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        feedFilter = feedFilter,
                        articleFilter = ArticleFilter.LATER,
                        feedUnseenArticles = unseenDocs,
                        feedSeenArticles = seenDocs,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
                        sessionSeenIds = sessionSeenIds,
                        nonEInkMode = true,
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = {},
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    feedActions = HomeFeedActions(
                        onSelectFeedFilter = { feedFilter = it },
                        onMarkFeedArticlesSeenOnScroll = { ids ->
                            markedOnScroll += ids
                            sessionSeenIds = sessionSeenIds + ids
                        },
                        onMarkAllFeedUnseenSeen = { markAllTapped++ },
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
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Mark All Read").assertIsDisplayed()
        composeRule.onNodeWithText("All caught up").assertDoesNotExist()
        assertTrue(markedOnScroll.isEmpty())

        // Scroll upward repeatedly on the feed list to push all 2 articles past the top edge
        repeat(4) {
            composeRule.onRoot().performTouchInput {
                swipeUp(startY = bottom * 0.75f, endY = top + 40f, durationMillis = 150L)
            }
            composeRule.waitForIdle()
        }

        assertEquals(0, markAllTapped)
        assertEquals(setOf("feed_0", "feed_1"), markedOnScroll.toSet())
        assertEquals(setOf("feed_0", "feed_1"), sessionSeenIds)
        composeRule.onNodeWithText("Mark All Read").assertDoesNotExist()
        composeRule.onNodeWithText("All caught up").assertIsDisplayed()

        // FeedFilter.SEEN must not render "Mark All Read" or "All caught up"
        feedFilter = FeedFilter.SEEN
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mark All Read").assertDoesNotExist()
        composeRule.onNodeWithText("All caught up").assertDoesNotExist()
    }
}
