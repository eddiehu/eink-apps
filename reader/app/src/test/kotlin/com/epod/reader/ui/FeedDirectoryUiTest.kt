package com.epod.reader.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelectable
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsToggleable
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
import com.epod.reader.backends.model.DiscoveredFeed
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedDestination
import com.epod.reader.data.db.FeedDirectoryOrganizer
import com.epod.reader.data.db.FeedFolderEntity
import com.epod.reader.data.db.FeedFolderMembershipEntity
import com.epod.reader.data.db.FeedSortOrder
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.ui.screens.HomeScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.FeedManageSheetState
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.screens.HomeBooksActions
import com.epod.reader.ui.screens.HomeFeedActions
import com.epod.reader.ui.screens.HomeLaterActions
import com.epod.reader.ui.screens.HomeMediaLoaders
import com.epod.reader.ui.screens.HomeNavigationActions
import com.epod.reader.ui.screens.HomeScreenState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class FeedDirectoryUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

    private val minifluxCaps = BackendCapabilities(
        supportsFeedDirectory = true,
        supportsFeedFolders = true,
        supportsMultipleFoldersPerFeed = false,
        supportsStandaloneFolderCreation = true,
        supportsFeedManagement = true,
    )

    private val account = AccountRecord(
        id = AccountId("mf_ui"),
        provider = ProviderType.MINIFLUX,
        displayLabel = "alice",
        credentials = AuthCredentials.MinifluxAuth("https://miniflux.example", "alice", "tok"),
    )

    private val accountSnapshot = AccountStoreSnapshot(
        legacyMigrationDone = true,
        accounts = listOf(account),
        tabBindings = mapOf(TabSlot.FEED to account.id),
    )

    @Test
    fun directory_splitTargetFolderToggleAndOpen_andPushedArticleListOmitsSettingsGear() {
        val folder = FeedFolderEntity("mf_ui", "cat_1", "Tech")
        val feedInFolder = FeedSubscriptionEntity("mf_ui", "f1", title = "Stratechery")
        val rootFeed = FeedSubscriptionEntity("mf_ui", "f2", title = "Daring Fireball")
        val docs = listOf(
            ReaderDocumentEntity(
                id = "a1",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Tech Analysis",
                sourceName = "Stratechery",
                feedId = "f1",
                isSeen = false,
            ),
            ReaderDocumentEntity(
                id = "a2",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Apple Notes",
                sourceName = "Daring Fireball",
                feedId = "f2",
                isSeen = false,
            ),
        )

        var destination by mutableStateOf<FeedDestination>(FeedDestination.Directory)
        var expandedIds by mutableStateOf<Set<String>>(emptySet())
        var hideRead by mutableStateOf(false)
        var showSortSheet by mutableStateOf(false)
        var sortOrder by mutableStateOf(FeedSortOrder.OLDEST_FIRST)
        var autoMarkRead by mutableStateOf(true)
        var addTapped = 0
        var backTapped = 0

        composeRule.setContent {
            val rows = FeedDirectoryOrganizer.buildRows(
                folders = listOf(folder),
                subscriptions = listOf(feedInFolder, rootFeed),
                memberships = listOf(FeedFolderMembershipEntity("mf_ui", "cat_1", "f1")),
                feedDocs = docs,
                expandedFolderIds = expandedIds,
                hideReadFeeds = hideRead,
            )
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        feedFilter = FeedFilter.UNSEEN,
                        articleFilter = ArticleFilter.LATER,
                        feedUnseenArticles = docs,
                        feedSeenArticles = emptyList(),
                        feedCapabilities = minifluxCaps,
                        feedDestination = destination,
                        feedDirectoryRows = rows,
                        feedSortOrder = sortOrder,
                        feedAutoMarkRead = autoMarkRead,
                        feedHideReadFeeds = hideRead,
                        feedFolders = listOf(folder),
                        activeFeedDestinationTitle = when (val d = destination) {
                            FeedDestination.All -> "All"
                            is FeedDestination.Folder -> "Tech"
                            is FeedDestination.Feed -> "Daring Fireball"
                            FeedDestination.Directory -> "Feeds"
                        },
                        showFeedSortSheet = showSortSheet,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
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
                        onOpenFeedDestination = { destination = it },
                        onNavigateBackToFeedDirectory = {
                            backTapped++
                            destination = FeedDestination.Directory
                        },
                        onToggleFeedFolderExpanded = { id ->
                            expandedIds = if (id in expandedIds) expandedIds - id else expandedIds + id
                        },
                        onToggleFeedHideReadFeeds = { hideRead = !hideRead },
                        onOpenAddFeedOrFolder = { addTapped++ },
                        onSetFeedSortSheetVisible = { showSortSheet = it },
                        onSelectFeedSortOrder = { sortOrder = it },
                        onSetFeedAutoMarkRead = { autoMarkRead = it },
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

        // Root directory shows "Feeds", "All", collapsed "Tech", root "Daring Fireball", and Settings gear
        composeRule.onNodeWithText("Feeds").assertIsDisplayed()
        composeRule.onNodeWithText("All").assertIsDisplayed()
        composeRule.onNodeWithText("Tech").assertIsDisplayed()
        composeRule.onNodeWithText("Daring Fireball").assertIsDisplayed()
        composeRule.onNodeWithText("Stratechery").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Settings").assertIsDisplayed()

        // Tapping folder chevron expands inline without opening folder
        composeRule.onNodeWithContentDescription("Expand Tech").performClick()
        composeRule.waitForIdle()
        assertEquals(FeedDestination.Directory, destination)
        composeRule.onNodeWithText("Stratechery").assertIsDisplayed()

        // Tapping + button fires callback
        composeRule.onNodeWithContentDescription("Add feed or folder").performClick()
        assertEquals(1, addTapped)

        // Tapping folder title opens Folder destination
        composeRule.onNodeWithText("Tech").performClick()
        composeRule.waitForIdle()
        assertEquals(FeedDestination.Folder("cat_1"), destination)

        // Pushed article list omits Settings gear, shows Back + Sort & options
        composeRule.onNodeWithContentDescription("Settings").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Back to Feeds").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Feed sort and reading options").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("UNREAD SORT").assertIsDisplayed()
        composeRule.onNodeWithText("Newest").performClick()
        assertEquals(FeedSortOrder.NEWEST_FIRST, sortOrder)
        composeRule.onNodeWithContentDescription("Auto-mark read").performClick()
        assertEquals(false, autoMarkRead)

        // Dismiss sheet and tap Back -> returns to Directory
        showSortSheet = false
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Back to Feeds").performClick()
        composeRule.waitForIdle()
        assertEquals(1, backTapped)
        assertEquals(FeedDestination.Directory, destination)
    }

    @Test
    fun feedManageSheet_rendersDiscoveryChoicesAndCallbacks() {
        val pickedUrls = mutableListOf<String?>()
        val sheet = FeedManageSheetState.AddFeed(
            urlDraft = "https://site.example",
            discoveredChoices = listOf(
                DiscoveredFeed("https://site.example/rss.xml", "Main RSS"),
                DiscoveredFeed("https://site.example/atom.xml", "Atom Feed"),
            ),
        )

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        articleFilter = ArticleFilter.LATER,
                        feedCapabilities = minifluxCaps,
                        feedDestination = FeedDestination.Directory,
                        feedManageSheet = sheet,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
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
                        onSubmitAddFeed = { pickedUrls += it },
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

        composeRule.onNodeWithText("Main RSS").assertIsDisplayed().performClick()
        assertEquals(listOf("https://site.example/rss.xml"), pickedUrls)
        assertTrue(pickedUrls.size == 1)
    }

    @Test
    fun folderSelectorSection_exposesCheckboxAndRadioAccessibilitySemantics() {
        val folders = listOf(
            FeedFolderEntity("mf_ui", "cat_1", "Tech"),
            FeedFolderEntity("mf_ui", "cat_2", "Design"),
            FeedFolderEntity("mf_ui", "cat_3", "News"),
        )
        val feed = FeedSubscriptionEntity("mf_ui", "f1", title = "Stratechery")
        val multiFolderCaps = minifluxCaps.copy(supportsMultipleFoldersPerFeed = true)
        var currentCaps by mutableStateOf(multiFolderCaps)
        var currentSheet by mutableStateOf<FeedManageSheetState>(
            FeedManageSheetState.EditFeed(
                feed = feed,
                titleDraft = feed.title,
                selectedFolderIds = setOf("cat_1"),
            ),
        )

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        articleFilter = ArticleFilter.LATER,
                        feedCapabilities = currentCaps,
                        feedDestination = FeedDestination.Directory,
                        feedFolders = folders,
                        feedManageSheet = currentSheet,
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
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
                        onUpdateFeedManageSheet = { transform -> currentSheet = transform(currentSheet) },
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

        // 1. Multi-select EditFeed exposes Role.Checkbox + ToggleableState
        composeRule.onNodeWithText("Tech")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            .assertIsToggleable()
            .assertIsOn()
        composeRule.onNodeWithText("Design")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            .assertIsToggleable()
            .assertIsOff()

        // 2. Single-select EditFolder (confirmDelete move target) exposes Role.RadioButton + selected
        currentCaps = minifluxCaps
        currentSheet = FeedManageSheetState.EditFolder(
            folder = folders[0],
            titleDraft = folders[0].title,
            feedCount = 2,
            confirmDelete = true,
            moveTargetFolderId = "cat_2",
        )
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Design")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelectable()
            .assertIsSelected()
        composeRule.onNodeWithText("News")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelectable()
            .assertIsNotSelected()
    }

    @Test
    fun feedDirectoryAndPushedList_placePageCounterRightOfTitleAndToggleUnreadRead() {
        val subs = (1..12).map { i ->
            FeedSubscriptionEntity("mf_ui", "f$i", title = "Feed $i")
        }
        val docs = (1..6).map { i ->
            ReaderDocumentEntity(
                id = "a$i",
                tabSlot = TabSlot.FEED.name,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Article $i",
                sourceName = "Feed 1",
                feedId = "f1",
                isSeen = false,
            )
        }
        val rows = FeedDirectoryOrganizer.buildRows(
            folders = emptyList(),
            subscriptions = subs,
            memberships = emptyList(),
            feedDocs = docs,
            expandedFolderIds = emptySet(),
            hideReadFeeds = false,
        )

        var destination by mutableStateOf<FeedDestination>(FeedDestination.Directory)
        var filter by mutableStateOf(FeedFilter.UNSEEN)
        var resetClicks = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                HomeScreen(
                    state = HomeScreenState(
                        selectedTab = HomeTab.FEED,
                        feedFilter = filter,
                        articleFilter = ArticleFilter.LATER,
                        feedUnseenArticles = docs,
                        feedSeenArticles = docs,
                        feedCapabilities = minifluxCaps,
                        feedDestination = destination,
                        feedDirectoryRows = rows,
                        feedDirectoryRowsPerPage = 8,
                        feedArticlesPerPage = 4,
                        activeFeedDestinationTitle = if (destination == FeedDestination.Directory) "Feeds" else "All",
                        laterArticles = emptyList(),
                        archiveArticles = emptyList(),
                        books = emptyList(),
                        laterPage = 0,
                        archivePage = 0,
                        booksPage = 0,
                        activeDownloads = emptySet(),
                        accountSnapshot = accountSnapshot,
                    ),
                    navigationActions = HomeNavigationActions(
                        onSelectTab = {},
                        onResetPageToZero = { resetClicks++ },
                        onSyncNow = {},
                        onOpenSettings = {},
                        onOpenDocument = {},
                    ),
                    feedActions = HomeFeedActions(
                        onSelectFeedFilter = { filter = it },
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

        // 1. Directory: page counter sits to the right of "Feeds" and left of "Hide read feeds"
        val feedsBounds = composeRule.onNodeWithText("Feeds").getUnclippedBoundsInRoot()
        val dirPageNode = composeRule.onNodeWithContentDescription("Page 1 of 2, tap to jump to page 1")
        dirPageNode.assertIsDisplayed()
        val dirPageBounds = dirPageNode.getUnclippedBoundsInRoot()
        val hideReadBounds = composeRule.onNodeWithContentDescription("Hide read feeds").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected page counter right of Feeds title: title=$feedsBounds, page=$dirPageBounds",
            dirPageBounds.left >= feedsBounds.right,
        )
        assertTrue(
            "Expected page counter left of right-side icons: page=$dirPageBounds, hideRead=$hideReadBounds",
            dirPageBounds.right <= hideReadBounds.left,
        )
        dirPageNode.performClick()
        assertEquals(1, resetClicks)

        // 2. Pushed Feed list: page counter sits to the right of "All" and left of Unread/Read toggle
        destination = FeedDestination.All
        composeRule.waitForIdle()
        val allTitleBounds = composeRule.onNodeWithText("All").getUnclippedBoundsInRoot()
        val listPageNode = composeRule.onNodeWithContentDescription("Page 1 of 2, tap to jump to page 1")
        listPageNode.assertIsDisplayed()
        val listPageBounds = listPageNode.getUnclippedBoundsInRoot()
        val unreadToggleNode = composeRule.onNodeWithContentDescription("Showing Unread, tap for Read")
        unreadToggleNode.assertIsDisplayed()
        val toggleBounds = unreadToggleNode.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected page counter right of All title: title=$allTitleBounds, page=$listPageBounds",
            listPageBounds.left >= allTitleBounds.right,
        )
        assertTrue(
            "Expected page counter left of Unread/Read toggle: page=$listPageBounds, toggle=$toggleBounds",
            listPageBounds.right <= toggleBounds.left,
        )

        // Tapping Unread/Read toggle switches to Read state cleanly
        unreadToggleNode.performClick()
        composeRule.waitForIdle()
        assertEquals(FeedFilter.SEEN, filter)
        composeRule.onNodeWithContentDescription("Showing Read, tap for Unread").assertIsDisplayed()
    }
}
