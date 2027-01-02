package com.epod.reader.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import com.epod.eink.ui.components.EInkInlineActionState
import com.epod.eink.ui.theme.DarkColorTheme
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
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconBitmap
import com.epod.reader.ui.state.ArticleFilter
import com.epod.reader.ui.state.FeedFilter
import com.epod.reader.ui.state.HomeTab
import com.epod.reader.ui.components.EInkFormatters
import java.time.Instant

@Composable
private fun ArticleRowPagePreviewContent(
    nonEInkMode: Boolean,
    includeFourthDoc: Boolean = false,
) {
    val sampleBitmap = remember {
        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(34, 116, 165))
        }
    }
    val previewNowMs = remember { Instant.parse("2026-11-30T22:00:00Z").toEpochMilli() }
    val docs = remember(previewNowMs, includeFourthDoc) {
        buildList {
            add(
                ReaderDocumentEntity(
                    id = "p1",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.FEEDBIN.id,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "Understanding E-Ink Refresh Cycles on Mudita Kompakt",
                    sourceName = "Stratechery",
                    sourceUrl = "https://stratechery.com/2026/eink",
                    summary = "A look at waveform tables, partial updates, and why single-batch rendering eliminates flash.",
                    readingMinutes = 6,
                    feedPublishedAtMs = previewNowMs - 3 * 3_600_000L,
                    isFavorite = true,
                ),
            )
            add(
                ReaderDocumentEntity(
                    id = "p2",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.READWISE.id,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "A Very Long Metadata Line Test With Seen And Favorite Badges",
                    sourceName = "The Pragmatic Engineer",
                    sourceUrl = "https://newsletter.pragmaticengineer.com/p/test",
                    summary = "Testing 320dp metadata eyebrow truncation with 18dp badge, heart, and right-aligned date.",
                    readingMinutes = 12,
                    feedPublishedAtMs = Instant.parse("2026-11-25T00:00:00Z").toEpochMilli(),
                    isSeen = true,
                    isFavorite = true,
                ),
            )
            add(
                ReaderDocumentEntity(
                    id = "p3",
                    tabSlot = TabSlot.FEED.name,
                    providerId = ProviderType.GREADER.id,
                    kind = DocumentKinds.ARTICLE,
                    location = DocumentLocations.FEED,
                    title = "日本語ニュースフィードのテスト記事",
                    sourceName = "日本語",
                    sourceUrl = "https://example.jp/article",
                    summary = "Fallback Canvas document glyph when source name and host yield no ASCII alphanumeric.",
                    readingMinutes = 4,
                    feedPublishedAtMs = Instant.parse("2025-11-18T12:00:00Z").toEpochMilli(),
                ),
            )
            if (includeFourthDoc) {
                add(
                    ReaderDocumentEntity(
                        id = "p4",
                        tabSlot = TabSlot.FEED.name,
                        providerId = ProviderType.READWISE.id,
                        kind = DocumentKinds.ARTICLE,
                        location = DocumentLocations.FEED,
                        title = "Designing Calm Typography for Small E-Ink Displays",
                        sourceName = "Readwise Blog",
                        sourceUrl = "https://blog.readwise.io/typography",
                        summary = "Balancing line height, contrast, and margins for long-form mobile reading.",
                        readingMinutes = 8,
                        feedPublishedAtMs = Instant.parse("2025-11-10T09:00:00Z").toEpochMilli(),
                    ),
                )
            }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(EInkTheme.colors.background),
    ) {
        ArticleRowPage(
            items = docs,
            rowsPerPage = 4,
            activeDownloads = emptySet(),
            readingCharsPerMinute = 1100f,
            nowEpochMs = previewNowMs,
            metaFormatter = { d, isDl, cpm, nowMs -> EInkFormatters.formatFeedCardMeta(d, isDl, cpm, nowMs) },
            showSeenState = true,
            nonEInkMode = nonEInkMode,
            peekCachedFavicon = { if (it.id == "p1") FaviconBitmap(sampleBitmap) else null },
            onOpenDocument = {},
        )
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun ArticleRowPageEInkDayKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF, nonEInkMode = false) {
        ArticleRowPagePreviewContent(nonEInkMode = false)
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun ArticleRowPageEInkNightKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.ON, nonEInkMode = false) {
        ArticleRowPagePreviewContent(nonEInkMode = false)
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun ArticleRowPageSepiaLargeFontKompaktPreview() {
    val baseDensity = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = 1.35f)) {
        EInkTheme(
            nightModeSetting = NightModeSetting.OFF,
            nonEInkMode = true,
            lightColorTheme = LightColorTheme.SEPIA,
        ) {
            ArticleRowPagePreviewContent(nonEInkMode = true)
        }
    }
}

@Preview(widthDp = 320, heightDp = 437, showBackground = true)
@Composable
internal fun ArticleRowPageNavyDarkKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.ON,
        nonEInkMode = true,
        darkColorTheme = DarkColorTheme.NAVY,
    ) {
        ArticleRowPagePreviewContent(nonEInkMode = true)
    }
}

@Preview(widthDp = 320, heightDp = 413, showBackground = true)
@Composable
internal fun ArticleRowPageEInkLargeUiFontKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        nonEInkMode = false,
        uiFontScalePercent = 140,
    ) {
        ArticleRowPagePreviewContent(nonEInkMode = false, includeFourthDoc = true)
    }
}

@Composable
private fun HomeInlineActionsPreviewHost(
    selectedTab: HomeTab,
    feedFilter: FeedFilter = FeedFilter.UNSEEN,
    articleFilter: ArticleFilter = ArticleFilter.LATER,
    openDocId: String,
    nightModeSetting: NightModeSetting = NightModeSetting.OFF,
    nonEInkMode: Boolean = false,
    lightColorTheme: LightColorTheme = LightColorTheme.WHITE,
    uiFontScalePercent: Int = 100,
) {
    val rwAcc = AccountRecord(
        id = AccountId("readwise_legacy"),
        provider = ProviderType.READWISE,
        displayLabel = "Token \u2022\u2022\u2022\u20224f9a",
        credentials = AuthCredentials.ReadwiseToken("tok", "sha"),
    )
    val previewNowMs = remember { Instant.parse("2026-11-30T22:00:00Z").toEpochMilli() }
    val feedUnseen = remember(previewNowMs) {
        listOf(
            ReaderDocumentEntity(
                id = "fu1",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Understanding E-Ink Refresh Cycles on Mudita Kompakt",
                sourceName = "Stratechery",
                summary = "Waveform tables, partial updates, and crisp 2-token UI.",
                readingMinutes = 6,
                feedPublishedAtMs = previewNowMs - 3 * 3_600_000L,
            ),
            ReaderDocumentEntity(
                id = "fu2",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "StaticLayout Pagination Without Layout Jitter",
                sourceName = "Pragmatic Engineer",
                summary = "Measuring line breaks off the main thread for instant page flips.",
                readingMinutes = 9,
                feedPublishedAtMs = previewNowMs - 5 * 3_600_000L,
            ),
            ReaderDocumentEntity(
                id = "fu3",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Why Reverse-Chronological Feeds Work Best",
                sourceName = "Ribbonfarm",
                summary = "Predictable chronological streams without ranking noise.",
                readingMinutes = 5,
                feedPublishedAtMs = previewNowMs - 9 * 3_600_000L,
            ),
            ReaderDocumentEntity(
                id = "fu4",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Designing Calm Typography for Small Displays",
                sourceName = "Readwise Blog",
                summary = "Balancing line height, contrast, and page density.",
                readingMinutes = 8,
                feedPublishedAtMs = previewNowMs - 14 * 3_600_000L,
            ),
        )
    }
    val feedSeen = remember(previewNowMs) {
        listOf(
            ReaderDocumentEntity(
                id = "fs1",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Seen Feed Article With Inline Triage Strip",
                sourceName = "Stratechery",
                summary = "Toggle back to Unread or save to Saved right from the Feed list.",
                readingMinutes = 7,
                feedPublishedAtMs = previewNowMs - 2 * 3_600_000L,
                isSeen = true,
            ),
            ReaderDocumentEntity(
                id = "fs2",
                tabSlot = TabSlot.FEED.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.FEED,
                title = "Notes on Calibre Series Metadata Over HTTP Range",
                sourceName = "EPUB Journal",
                summary = "Sniffing OPF package attributes cleanly.",
                readingMinutes = 4,
                feedPublishedAtMs = previewNowMs - 18 * 3_600_000L,
                isSeen = true,
            ),
        )
    }
    val laterArticles = remember(previewNowMs) {
        listOf(
            ReaderDocumentEntity(
                id = "l1",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Designing Crisp E-Ink Interfaces for Pocket Readers",
                sourceName = "Stratechery",
                summary = "Fixed-slot paging and 2-token palettes keep Carta 1300 crisp.",
                readingMinutes = 8,
                readingProgress = 0.42f,
                addedAtMs = previewNowMs - 2 * 3_600_000L,
                isDownloaded = true,
            ),
            ReaderDocumentEntity(
                id = "l2",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "A Field Guide to StaticLayout Pagination",
                sourceName = "Pragmatic Engineer",
                summary = "Measuring line heights off the main thread.",
                readingMinutes = 12,
                addedAtMs = previewNowMs - 6 * 3_600_000L,
                isDownloaded = true,
                isFavorite = true,
            ),
            ReaderDocumentEntity(
                id = "l3",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.LATER,
                title = "Why Reverse-Chronological Saved Order Matters",
                sourceName = "Ribbonfarm",
                summary = "Keeping newly saved essays pinned at the top.",
                readingMinutes = 5,
                addedAtMs = previewNowMs - 24 * 3_600_000L,
                isDownloaded = true,
            ),
        )
    }
    val archiveArticles = remember(previewNowMs) {
        listOf(
            ReaderDocumentEntity(
                id = "a1",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Archived Deep Dive With Long Press Triage Actions",
                sourceName = "Stratechery",
                summary = "Restore to Saved or remove favorite in place.",
                readingMinutes = 10,
                readingProgress = 1f,
                addedAtMs = previewNowMs - 48 * 3_600_000L,
                sortTimestampMs = previewNowMs - 3_600_000L,
                isFavorite = true,
            ),
            ReaderDocumentEntity(
                id = "a2",
                tabSlot = TabSlot.LATER.name,
                providerId = ProviderType.READWISE.id,
                kind = DocumentKinds.ARTICLE,
                location = DocumentLocations.ARCHIVE,
                title = "Offline Caching and Incremental Deltas",
                sourceName = "Pragmatic Engineer",
                summary = "Syncing incremental article state reliably.",
                readingMinutes = 6,
                readingProgress = 1f,
                addedAtMs = previewNowMs - 72 * 3_600_000L,
                sortTimestampMs = previewNowMs - 7_200_000L,
            ),
        )
    }
    val inlineActionState = remember(openDocId) {
        EInkInlineActionState().apply { open(openDocId) }
    }
    EInkTheme(
        nightModeSetting = nightModeSetting,
        nonEInkMode = nonEInkMode,
        lightColorTheme = lightColorTheme,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        HomeScreen(
            state = HomeScreenState(
                selectedTab = selectedTab,
                feedFilter = feedFilter,
                articleFilter = articleFilter,
                feedUnseenArticles = feedUnseen,
                feedSeenArticles = feedSeen,
                laterArticles = laterArticles,
                archiveArticles = archiveArticles,
                books = emptyList(),
                continueReadingLaterArticle = laterArticles[0],
                laterPage = 0,
                archivePage = 0,
                booksPage = 0,
                nonEInkMode = nonEInkMode,
                activeDownloads = emptySet(),
                accountSnapshot = AccountStoreSnapshot(
                    legacyMigrationDone = true,
                    accounts = listOf(rwAcc),
                    tabBindings = mapOf(
                        TabSlot.FEED to rwAcc.id,
                        TabSlot.LATER to rwAcc.id,
                    ),
                ),
                laterCapabilities = BackendCapabilities(
                    supportsArchive = true,
                    supportsFavorites = true,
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
            inlineActionState = inlineActionState,
            nowMsProvider = { previewNowMs },
        )
    }
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun HomeFeedInlineActionsEInkDayKompaktPreview() {
    HomeInlineActionsPreviewHost(
        selectedTab = HomeTab.FEED,
        feedFilter = FeedFilter.UNSEEN,
        openDocId = "fu2",
    )
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun HomeFeedInlineActionsEInkNightKompaktPreview() {
    HomeInlineActionsPreviewHost(
        selectedTab = HomeTab.FEED,
        feedFilter = FeedFilter.SEEN,
        openDocId = "fs1",
        nightModeSetting = NightModeSetting.ON,
    )
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun HomeLaterSwipeActionsSepiaKompaktPreview() {
    HomeInlineActionsPreviewHost(
        selectedTab = HomeTab.LATER,
        articleFilter = ArticleFilter.LATER,
        openDocId = "",
        nonEInkMode = true,
        lightColorTheme = LightColorTheme.SEPIA,
    )
}

@Preview(widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun HomeArchiveInlineActionsLargeUiFontKompaktPreview() {
    HomeInlineActionsPreviewHost(
        selectedTab = HomeTab.LATER,
        articleFilter = ArticleFilter.ARCHIVE,
        openDocId = "a1",
        uiFontScalePercent = 140,
    )
}
