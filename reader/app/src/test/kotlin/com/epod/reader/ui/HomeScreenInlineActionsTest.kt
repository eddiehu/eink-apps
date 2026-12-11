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
import androidx.compose.ui.test.junit4.createComposeRule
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
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.BookLibraryItem
import com.epod.reader.data.DocumentKinds
import com.epod.reader.data.DocumentLocations
import com.epod.reader.data.ReaderDocumentEntity
import com.epod.reader.ui.screens.HomeScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class HomeScreenInlineActionsTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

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
                    onSelectTab = {},
                    onSelectFeedFilter = { feedFilter = it },
                    onSelectArticleFilter = {},
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    onToggleFeedSeen = { toggledSeen += it.id },
                    onSaveFeedToLater = { savedToLater += it.id },
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
                )
            }
        }

        // Unseen item shows "Mark Seen" + "Save"
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mark Seen").assertIsDisplayed()
        composeRule.onNodeWithText("Save").assertIsDisplayed()
        composeRule.onNodeWithText("Mark Seen").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_1"), toggledSeen)
        composeRule.onNodeWithText("Mark Seen").assertDoesNotExist()

        // Session-seen item on Unseen tab shows "Mark Unseen" + "Save"
        composeRule.onNodeWithText("Unseen Feed Story 2").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mark Unseen").assertIsDisplayed()
        composeRule.onNodeWithText("Save").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_2"), savedToLater)
        composeRule.onNodeWithText("Mark Unseen").assertDoesNotExist()

        // Seen filter item shows "Mark Unseen" + "Save"
        feedFilter = FeedFilter.SEEN
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Seen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Mark Unseen").assertIsDisplayed()
        composeRule.onNodeWithText("Save").assertIsDisplayed()
        composeRule.onNodeWithText("Mark Unseen").performClick()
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
                    onSelectTab = {},
                    onSelectArticleFilter = { articleFilter = it },
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    onToggleLaterArchive = { archivedIds += it.id },
                    onToggleLaterFavorite = { favoritedIds += it.id },
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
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
    fun inlineStripDismisses_onTabFilterFlipTapAnotherRowEmptySlotScrollAndRemoval() {
        var selectedTab by mutableStateOf(HomeTab.FEED)
        var feedFilter by mutableStateOf(FeedFilter.UNSEEN)
        var feedUnseenPage by mutableStateOf(0)
        var nonEInkMode by mutableStateOf(false)
        var homeToastMessage by mutableStateOf<String?>(null)
        var feedDocs by mutableStateOf(sampleFeed(count = 15, seen = false))
        val feedSeen = sampleFeed(count = 3, seen = true)
        val laterDocs = sampleArticles(count = 3, archived = false)
        val openedDocIds = mutableListOf<String>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = nonEInkMode) {
                HomeScreen(
                    selectedTab = selectedTab,
                    feedFilter = feedFilter,
                    articleFilter = ArticleFilter.LATER,
                    feedUnseenArticles = feedDocs,
                    feedSeenArticles = feedSeen,
                    laterArticles = laterDocs,
                    archiveArticles = emptyList(),
                    books = emptyList(),
                    feedUnseenPage = feedUnseenPage,
                    laterPage = 0,
                    archivePage = 0,
                    booksPage = 0,
                    nonEInkMode = nonEInkMode,
                    homeToastMessage = homeToastMessage,
                    activeDownloads = emptySet(),
                    accountSnapshot = accountSnapshot,
                    onSelectTab = { selectedTab = it },
                    onSelectFeedFilter = { feedFilter = it },
                    onSelectArticleFilter = {},
                    onFeedUnseenPageChange = { feedUnseenPage = it },
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = { openedDocIds += it.id },
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
                )
            }
        }

        // 1. Tapping another row dismisses without opening it
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertIsDisplayed()
        composeRule.onNodeWithText("Unseen Feed Story 2").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertDoesNotExist()
        assertTrue(openedDocIds.isEmpty())

        // 2. E-Ink page flip dismisses open strip
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unseen Feed Story 2").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertDoesNotExist()
        assertEquals(1, feedUnseenPage)

        // 3. Filter switch dismisses open strip
        feedUnseenPage = 0
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Seen").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertDoesNotExist()
        assertEquals(FeedFilter.SEEN, feedFilter)

        // 4. Tab switch dismisses open strip
        composeRule.onNodeWithText("Seen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Saved").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertDoesNotExist()
        assertEquals(HomeTab.LATER, selectedTab)

        // 5. E-Ink homeToastMessage renders above tab bar, and removing active item dismisses strip
        selectedTab = HomeTab.FEED
        feedFilter = FeedFilter.UNSEEN
        feedDocs = sampleFeed(count = 1, seen = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        // Tap empty slot area below slot 0 (on a 1-item 4-row page, y ~ 70% is empty slot space)
        composeRule.onRoot().performTouchInput {
            click(Offset(x = width * 0.5f, y = height * 0.65f))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertDoesNotExist()

        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertIsDisplayed()
        feedDocs = sampleFeed(count = 15, seen = false).filterNot { it.id == "feed_u_1" }
        homeToastMessage = "Saved"
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertDoesNotExist()
        composeRule.onNode(
            hasText("Saved") and !SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        ).assertIsDisplayed()

        // 6. Non-E-Ink mode omits long-press inline strip, keeps toast above bottom tab bar, and scrolls cleanly
        nonEInkMode = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unseen Feed Story 2").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertDoesNotExist()
        composeRule.onNodeWithText("Unseen Feed Story 3").performTouchInput { swipeUp() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Save").assertDoesNotExist()
        composeRule.onNode(
            hasText("Saved") and !SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        ).assertIsDisplayed()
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
                    onSelectTab = {},
                    onSelectFeedFilter = { feedFilter = it },
                    onSelectArticleFilter = {},
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    onToggleFeedSeen = { toggledSeen += it.id },
                    onSaveFeedToLater = { savedToLater += it.id },
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        // Swipe right on Unseen Feed Story 1 -> Mark Seen
        composeRule.onNodeWithText("Unseen Feed Story 1").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_1"), toggledSeen)

        // Swipe left on Unseen Feed Story 2 -> Save to Later
        composeRule.onNodeWithText("Unseen Feed Story 2").performTouchInput {
            down(Offset(440f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_2"), savedToLater)

        // Switch to Seen filter: swipe right toggles Unseen; TalkBack customActions lists Mark unseen + Save to Later
        feedFilter = FeedFilter.SEEN
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Seen Feed Story 1").performTouchInput {
            down(Offset(20f, centerY))
            moveTo(Offset(220f, centerY))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf("feed_u_1", "feed_s_1"), toggledSeen)

        val seenCustomActions = composeRule.onNodeWithText("Seen Feed Story 2")
            .fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Mark unseen", "Save"), seenCustomActions.map { it.label })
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
                    onSelectTab = {},
                    onSelectArticleFilter = { articleFilter = it },
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    onToggleLaterArchive = { archivedIds += it.id },
                    onToggleLaterFavorite = { favoritedIds += it.id },
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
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
                    selectedTab = HomeTab.BOOKS,
                    articleFilter = ArticleFilter.LATER,
                    laterArticles = emptyList(),
                    archiveArticles = emptyList(),
                    books = listOf(sampleBook),
                    bookViewMode = com.epod.reader.data.BookViewMode.LIST,
                    laterPage = 0,
                    archivePage = 0,
                    booksPage = 0,
                    nonEInkMode = true,
                    activeDownloads = emptySet(),
                    accountSnapshot = accountSnapshot,
                    onSelectTab = {},
                    onSelectArticleFilter = {},
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onOpenBookDetails = { openedDetails += it },
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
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
                    onSelectTab = {},
                    onSelectArticleFilter = {},
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onOpenBookDetails = { openedDetails += it },
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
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
                    onSelectTab = {},
                    onSelectFeedFilter = {},
                    onSelectArticleFilter = {},
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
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
    fun nonEInkBooksTab_seriesStackSwipeBackRetainsBooksAndSheetsDismissOnSwipeDown() {
        val seriesBook1 = ReaderDocumentEntity(
            id = "series_book_1",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "The Way of Kings",
            author = "Brandon Sanderson",
            seriesName = "Stormlight Archive",
            seriesIndex = 1f,
            readingProgress = 0.25f,
        )
        val seriesBook2 = ReaderDocumentEntity(
            id = "series_book_2",
            tabSlot = TabSlot.BOOKS.name,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            shelf = "currently_reading",
            title = "Words of Radiance",
            author = "Brandon Sanderson",
            seriesName = "Stormlight Archive",
            seriesIndex = 2f,
            readingProgress = 0f,
        )
        val seriesBooks = listOf(seriesBook1, seriesBook2)
        val shelfItems = listOf<BookLibraryItem>(
            BookLibraryItem.SeriesStack(
                seriesKey = "stormlight",
                seriesName = "Stormlight Archive",
                books = seriesBooks,
                representativeBook = seriesBook1,
                totalCount = 2,
                doneCount = 0,
                readingCount = 1,
                hasReadingBook = true,
                activityTimestampMs = 1_000L,
                addedAtMs = 1_000L,
            ),
        )
        var openedSeriesKey by mutableStateOf<String?>("stormlight")
        var selectedBookForDetails by mutableStateOf<ReaderDocumentEntity?>(null)
        var showBooksSortSheet by mutableStateOf(false)
        var closeSeriesCount = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    selectedTab = HomeTab.BOOKS,
                    articleFilter = ArticleFilter.LATER,
                    laterArticles = emptyList(),
                    archiveArticles = emptyList(),
                    books = seriesBooks,
                    organizedBooks = shelfItems,
                    openedSeriesBooks = if (openedSeriesKey != null) seriesBooks else emptyList(),
                    openedSeriesKey = openedSeriesKey,
                    selectedBookForDetails = selectedBookForDetails,
                    showBooksSortSheet = showBooksSortSheet,
                    laterPage = 0,
                    archivePage = 0,
                    booksPage = 0,
                    nonEInkMode = true,
                    activeDownloads = emptySet(),
                    accountSnapshot = accountSnapshot,
                    onSelectTab = {},
                    onSelectArticleFilter = {},
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onCloseSeriesStack = {
                        closeSeriesCount++
                        openedSeriesKey = null
                    },
                    onCloseBookDetails = { selectedBookForDetails = null },
                    onSetBooksSortSheetVisible = { showBooksSortSheet = it },
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The Way of Kings").assertIsDisplayed()

        // Swipe-back from inside SeriesStack pops cleanly to shelf and retains series books during exit (#5)
        composeRule.mainClock.autoAdvance = false
        composeRule.onRoot().performTouchInput {
            down(Offset(20f, height * 0.4f))
            moveTo(Offset(140f, height * 0.4f))
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().performTouchInput {
            moveTo(Offset(320f, height * 0.4f))
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().performTouchInput { up() }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(60L)
        assertEquals(1, closeSeriesCount)
        assertEquals(null, openedSeriesKey)
        composeRule.onNodeWithText("The Way of Kings").assertExists()

        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The Way of Kings").assertDoesNotExist()
        composeRule.onNodeWithText("Stormlight Archive").assertIsDisplayed()

        // BookDetailsSheet opens and dismisses on swipe-down
        selectedBookForDetails = seriesBook1
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The Way of Kings").assertIsDisplayed()
        composeRule.onNodeWithText("The Way of Kings").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 320f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertEquals(null, selectedBookForDetails)

        // BooksSortAndViewSheet opens and dismisses on swipe-down
        showBooksSortSheet = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("SORT BY").assertIsDisplayed()
        composeRule.onNodeWithText("SORT BY").performTouchInput {
            swipeDown(startY = centerY, endY = centerY + 320f, durationMillis = 120)
        }
        composeRule.waitForIdle()
        assertFalse(showBooksSortSheet)
    }

    @Test
    fun nonEInkMobileHomeScreen_rendersDockedBottomTabBarAndSwitchesTabs() {
        var selectedTab by mutableStateOf(HomeTab.FEED)
        val isTabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    selectedTab = selectedTab,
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
                    nonEInkMode = true,
                    onSelectTab = { selectedTab = it },
                    onSelectFeedFilter = {},
                    onSelectArticleFilter = {},
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        val feedTabBounds = composeRule.onNodeWithText("Feed").getUnclippedBoundsInRoot()
        assertTrue("Expected docked mobile bottom tab near left edge, got ${feedTabBounds.left}", feedTabBounds.left < 80.dp)
        composeRule.onNodeWithText("Feed").assert(isTabRole).assertIsSelected()
        composeRule.onNodeWithText("Books").assert(isTabRole).performClick()
        composeRule.waitForIdle()
        assertEquals(HomeTab.BOOKS, selectedTab)
    }

    @Test
    @Config(qualifiers = "w640dp-h800dp-hdpi")
    fun nonEInkWideHomeScreen_rendersCenteredFloatingBottomNavPillAndSwitchesTabs() {
        var selectedTab by mutableStateOf(HomeTab.FEED)
        val isTabRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = true) {
                HomeScreen(
                    selectedTab = selectedTab,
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
                    nonEInkMode = true,
                    onSelectTab = { selectedTab = it },
                    onSelectFeedFilter = {},
                    onSelectArticleFilter = {},
                    onLaterPageChange = {},
                    onArchivePageChange = {},
                    onBooksPageChange = {},
                    onResetPageToZero = {},
                    onSyncNow = {},
                    onOpenSettings = {},
                    onOpenDocument = {},
                    peekCachedCover = { null },
                    loadCoverBitmap = { null },
                )
            }
        }
        composeRule.waitForIdle()

        val feedBounds = composeRule.onNodeWithText("Feed").getUnclippedBoundsInRoot()
        val booksBounds = composeRule.onNodeWithText("Books").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected centered floating pill tabs inside 640dp viewport, feed.left=${feedBounds.left}, books.right=${booksBounds.right}",
            feedBounds.left > 100.dp && booksBounds.right < 540.dp,
        )
        composeRule.onNodeWithText("Feed").assert(isTabRole).assertIsSelected()
        composeRule.onNodeWithText("Books").assert(isTabRole).performClick()
        composeRule.waitForIdle()
        assertEquals(HomeTab.BOOKS, selectedTab)
    }
}
