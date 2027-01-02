package com.epod.reader.screenshot

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.onRoot
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.backends.auth.AccountStoreSnapshot
import com.epod.reader.backends.model.AccountId
import com.epod.reader.backends.model.AccountRecord
import com.epod.reader.backends.model.AuthCredentials
import com.epod.reader.backends.model.BackendCapabilities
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
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.screens.HomeScreen
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.ui.screens.HomeBooksActions
import com.epod.reader.ui.screens.HomeLaterActions
import com.epod.reader.ui.screens.HomeMediaLoaders
import com.epod.reader.ui.screens.HomeNavigationActions
import com.epod.reader.ui.screens.HomeScreenState

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class FeedDirectoryKompaktScreenshotTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true, fixedLocaleUtc = true)

    private val minifluxCaps = BackendCapabilities(
        supportsFeedDirectory = true,
        supportsFeedFolders = true,
        supportsMultipleFoldersPerFeed = false,
        supportsStandaloneFolderCreation = true,
        supportsFeedManagement = true,
    )

    private val account = AccountRecord(
        id = AccountId("mf_shot"),
        provider = ProviderType.MINIFLUX,
        displayLabel = "alice",
        credentials = AuthCredentials.MinifluxAuth("https://miniflux.example", "alice", "tok"),
    )

    private val accountSnapshot = AccountStoreSnapshot(
        legacyMigrationDone = true,
        accounts = listOf(account),
        tabBindings = mapOf(TabSlot.FEED to account.id),
    )

    private val folders = listOf(
        FeedFolderEntity("mf_shot", "cat_eng", "Engineering"),
        FeedFolderEntity("mf_shot", "cat_news", "News"),
    )

    private val subs = listOf(
        FeedSubscriptionEntity("mf_shot", "f1", title = "Dan Luu", siteUrl = "https://danluu.com"),
        FeedSubscriptionEntity("mf_shot", "f2", title = "Stratechery", siteUrl = "https://stratechery.com"),
        FeedSubscriptionEntity("mf_shot", "f3", title = "Daring Fireball", siteUrl = "https://daringfireball.net"),
        FeedSubscriptionEntity("mf_shot", "f4", title = "Marginal Revolution", siteUrl = "https://marginalrevolution.com"),
        FeedSubscriptionEntity("mf_shot", "f5", title = "Ars Technica", siteUrl = "https://arstechnica.com"),
        FeedSubscriptionEntity("mf_shot", "f6", title = "Bartosz Ciechanowski", siteUrl = "https://ciechanow.ski"),
        FeedSubscriptionEntity("mf_shot", "f7", title = "Hypercritical", siteUrl = "https://hypercritical.co"),
        FeedSubscriptionEntity("mf_shot", "f8", title = "Idle Words", siteUrl = "https://idlewords.com"),
    )

    private val memberships = listOf(
        FeedFolderMembershipEntity("mf_shot", "cat_eng", "f1"),
        FeedFolderMembershipEntity("mf_shot", "cat_eng", "f2"),
        FeedFolderMembershipEntity("mf_shot", "cat_news", "f4"),
    )

    private val sampleDocs = listOf(
        ReaderDocumentEntity(
            id = "d1",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = "mf_shot",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Why Local-First Software Keeps Winning on E-Ink",
            sourceName = "Dan Luu",
            summary = "Latency budgets, offline durability, and predictable paging.",
            readingMinutes = 8,
            feedPublishedAtMs = 1_796_385_000_000L,
            feedId = "f1",
            isSeen = false,
        ),
        ReaderDocumentEntity(
            id = "d2",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = "mf_shot",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Aggregators and Independent RSS Feeds",
            sourceName = "Stratechery",
            summary = "Revisiting direct distribution for long-form analysis.",
            readingMinutes = 11,
            feedPublishedAtMs = 1_796_384_000_000L,
            feedId = "f2",
            isSeen = false,
        ),
        ReaderDocumentEntity(
            id = "d3",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = "mf_shot",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Compact E-Ink Hardware Notes",
            sourceName = "Daring Fireball",
            summary = "Small displays reward tight information hierarchy.",
            readingMinutes = 4,
            feedPublishedAtMs = 1_796_383_000_000L,
            feedId = "f3",
            isSeen = false,
        ),
        ReaderDocumentEntity(
            id = "d4",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = "mf_shot",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Paperlike Displays and Daylight Readability",
            sourceName = "Ars Technica",
            summary = "Reflective panels thrive in direct sunlight without eye fatigue.",
            readingMinutes = 6,
            feedPublishedAtMs = 1_796_382_000_000L,
            feedId = "f5",
            isSeen = false,
        ),
        ReaderDocumentEntity(
            id = "d5",
            tabSlot = TabSlot.FEED.name,
            providerId = ProviderType.MINIFLUX.id,
            accountId = "mf_shot",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = "Designing Zero-Animation UI for E-Ink",
            sourceName = "Bartosz Ciechanowski",
            summary = "Crisp contrast and instant page turns beat smooth scrolling on e-paper.",
            readingMinutes = 9,
            feedPublishedAtMs = 1_796_381_000_000L,
            feedId = "f6",
            isSeen = false,
        ),
    )

    private val directoryRows = FeedDirectoryOrganizer.buildRows(
        folders = folders,
        subscriptions = subs,
        memberships = memberships,
        feedDocs = sampleDocs,
        expandedFolderIds = setOf("cat_eng"),
        hideReadFeeds = false,
    )

    private fun captureFullScreen(content: @Composable () -> Unit) {
        composeRule.setContent(content)
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage()
    }

    @Composable
    private fun SampleFeedHome(
        destination: FeedDestination = FeedDestination.Directory,
        feedFilter: FeedFilter = FeedFilter.UNSEEN,
        nonEInkMode: Boolean = false,
        showSortSheet: Boolean = false,
    ) {
        HomeScreen(
            state = HomeScreenState(
                selectedTab = HomeTab.FEED,
                feedFilter = feedFilter,
                articleFilter = ArticleFilter.LATER,
                feedUnseenArticles = sampleDocs,
                feedSeenArticles = sampleDocs.map { it.copy(isSeen = true) },
                feedCapabilities = minifluxCaps,
                feedDestination = destination,
                feedDirectoryRows = directoryRows,
                feedSortOrder = FeedSortOrder.OLDEST_FIRST,
                feedAutoMarkRead = true,
                feedHideReadFeeds = false,
                feedFolders = folders,
                activeFeedDestinationTitle = when (destination) {
                    FeedDestination.Directory -> "Feeds"
                    FeedDestination.All -> "All"
                    is FeedDestination.Folder -> "Engineering"
                    is FeedDestination.Feed -> "Daring Fireball"
                },
                showFeedSortSheet = showSortSheet,
                laterArticles = emptyList(),
                archiveArticles = emptyList(),
                books = emptyList(),
                laterPage = 0,
                archivePage = 0,
                booksPage = 0,
                nonEInkMode = nonEInkMode,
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
            ),
            mediaLoaders = HomeMediaLoaders(
                peekCachedCover = { null },
                loadCoverBitmap = { null },
            ),
            nowMsProvider = { 1_796_385_600_000L },
        )
    }

    @Test
    fun feedDirectory_einkDay() = captureFullScreen {
        EInkTheme(nightModeSetting = NightModeSetting.OFF) {
            SampleFeedHome(destination = FeedDestination.Directory)
        }
    }

    @Test
    fun feedDirectory_140Scale_einkDay() = captureFullScreen {
        EInkTheme(nightModeSetting = NightModeSetting.OFF, uiFontScalePercent = 140) {
            SampleFeedHome(destination = FeedDestination.Directory)
        }
    }

    @Test
    fun feedDirectory_nonEInkTonal() = captureFullScreen {
        EInkTheme(
            nightModeSetting = NightModeSetting.OFF,
            nonEInkMode = true,
            lightColorTheme = LightColorTheme.SEPIA,
        ) {
            SampleFeedHome(destination = FeedDestination.Directory, nonEInkMode = true)
        }
    }

    @Test
    fun feedPushedFolderList_einkDay() = captureFullScreen {
        EInkTheme(nightModeSetting = NightModeSetting.OFF) {
            SampleFeedHome(destination = FeedDestination.Folder("cat_eng"))
        }
    }

    @Test
    fun feedPushedFolderList_140Scale_einkDay() = captureFullScreen {
        EInkTheme(nightModeSetting = NightModeSetting.OFF, uiFontScalePercent = 140) {
            SampleFeedHome(destination = FeedDestination.Folder("cat_eng"))
        }
    }

    @Test
    fun feedPushedReadList_einkDay() = captureFullScreen {
        EInkTheme(nightModeSetting = NightModeSetting.OFF) {
            SampleFeedHome(
                destination = FeedDestination.All,
                feedFilter = FeedFilter.SEEN,
            )
        }
    }

    @Test
    fun feedSortAndOptionsSheet_einkDay() = captureFullScreen {
        EInkTheme(nightModeSetting = NightModeSetting.OFF) {
            SampleFeedHome(destination = FeedDestination.Folder("cat_eng"), showSortSheet = true)
        }
    }
}
