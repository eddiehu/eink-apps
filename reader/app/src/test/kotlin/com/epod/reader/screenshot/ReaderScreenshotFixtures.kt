package com.epod.reader.screenshot

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.test.core.app.ApplicationProvider
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.xray.XRayCacheStats
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.data.xray.XRayThinkingLevel
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayEntityTimelineEntry
import com.epod.reader.engine.xray.XRayMentionExcerpt
import com.epod.reader.ui.state.WordLookupSheetState
import com.epod.reader.ui.state.XRayConfigTestStatus
import com.epod.reader.ui.state.XRayTab
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import com.epod.reader.testutil.testMinifluxDescriptor
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.layout.AndroidStaticLayoutMeasurer
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.PaginatedDocument
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TocEntry
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ConnectSourceUiState
import com.epod.reader.ui.screens.ConnectSourceScreen
import com.epod.reader.ui.screens.FormattingSheet
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import com.epod.reader.ui.screens.SettingsScreen
import com.epod.reader.ui.screens.TocScreen
import com.epod.reader.ui.screens.WordLookupSheet
import com.epod.reader.ui.screens.XRayConfigScreen
import com.epod.reader.ui.screens.XRayEntityCardSheet
import com.epod.reader.ui.screens.XRayScreen
import com.epod.reader.ui.screens.previewSampleXRayState
import com.epod.reader.ui.screens.ReaderActionCallbacks
import com.epod.reader.ui.screens.ReaderDocumentInputs
import com.epod.reader.ui.screens.ReaderFormattingInputs
import com.epod.reader.ui.screens.ReaderMediaAndChromeInputs
import com.epod.reader.ui.screens.ReaderOverlayInputs

@Composable
internal fun RenderBookTopBarSample(
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
) {
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        darkColorTheme = DarkColorTheme.NAVY,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        EInkPickerHost {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(EInkTheme.colors.background),
            ) {
                ReaderTopOverlayBar(
                    doc = ReaderDocumentEntity(
                        id = "preview_book_xray",
                        kind = DocumentKinds.BOOK,
                        location = DocumentLocations.ARCHIVE,
                        shelf = "finished",
                        title = "The Way of Kings",
                        isFavorite = true,
                    ),
                    hasToc = true,
                    showFormattingSheet = false,
                    confirmAction = ConfirmAction.NONE,
                    onBack = {},
                    onOpenXRay = {},
                )
            }
        }
    }
}

@Composable
internal fun RenderXRayConfigSample(
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
    modelId: String = XRayModelCatalog.FLASH_MODEL_ID,
    thinkingLevel: XRayThinkingLevel = XRayThinkingLevel.AUTO,
) {
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        darkColorTheme = DarkColorTheme.NAVY,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        XRayConfigScreen(
            hasApiKey = true,
            apiKeyInput = "",
            modelId = modelId,
            autoIndexOnWifi = true,
            testStatus = XRayConfigTestStatus.Success(
                if (modelId == XRayModelCatalog.FLASH_MODEL_ID) {
                    "Verified \u00B7 gemini-3-flash-preview"
                } else {
                    "Verified \u00B7 $modelId"
                },
            ),
            cacheStats = XRayCacheStats(
                indexedBookCount = 3,
                readyBookCount = 2,
                totalBlockCount = 42,
                totalEntityCount = 118,
                estimatedBytes = 94_208L,
            ),
            isClearingAllData = false,
            thinkingLevel = thinkingLevel,
            onApiKeyInputChanged = {},
            onSaveApiKey = {},
            onClearApiKey = {},
            onTestApiKey = {},
            onSelectModelPreset = {},
            onSelectModelId = {},
            onSetAutoIndexOnWifi = {},
            onClearAllData = {},
            onBack = {},
        )
    }
}

@Composable
internal fun RenderXRayScreenSample(
    tab: XRayTab,
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
) {
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        darkColorTheme = DarkColorTheme.NAVY,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        XRayScreen(
            bookId = "book_1",
            bookTitle = "The Way of Kings",
            xrayState = previewSampleXRayState(tab),
            isOnline = true,
            canRefineOnline = true,
            onBack = {},
            onOpenConfig = {},
            onSelectTab = {},
            onStepRecentBlock = {},
            onRecapPageChange = {},
            onRecapTotalPagesChange = {},
            onSearchQueryChanged = {},
            onIndexPageChange = {},
            onIndexTotalPagesChange = {},
            onOpenEntityCard = {},
            onDismissEntityCard = {},
            onPrepareOrResume = {},
            onPauseIndexing = {},
            onClearBookXRay = {},
            onConfirmCellular = {},
            onDismissCellularConfirm = {},
            onRefineCurrentChapter = {},
            nonEInkMode = nonEInkMode,
        )
    }
}

@Composable
internal fun RenderXRayEntityCardSample(
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
) {
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        darkColorTheme = DarkColorTheme.NAVY,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            XRayEntityCardSheet(
                card = XRayEntityCard(
                    entityId = "kaladin",
                    category = XRayEntityCategory.CHARACTER,
                    canonicalName = "Kaladin Stormblessed",
                    aliases = listOf("Bridgeboy", "Kal"),
                    firstBlockIndex = 1,
                    latestBio = "Former army surgeon turned spearman enslaved in Bridge Four on the Shattered Plains.",
                    timeline = listOf(
                        XRayEntityTimelineEntry(
                            blockIndex = 4,
                            blockTitle = "Chapter 4: The Chasm",
                            bioSnapshot = "",
                            eventInBlock = "Led Bridge Four through the chasm run.",
                        ),
                        XRayEntityTimelineEntry(
                            blockIndex = 1,
                            blockTitle = "Chapter 1: Honor Is Dead",
                            bioSnapshot = "",
                            eventInBlock = "Arrived at the Shattered Plains in a slave wagon.",
                        ),
                    ),
                    lastSeenBlockIndex = 4,
                ),
                onDismiss = {},
            )
        }
    }
}

@Composable
internal fun RenderXRayEntityCardMultiMatchSample(
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
) {
    val matches = listOf(
        XRayEntityCard(
            entityId = "dalinar",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Dalinar Kholin",
            aliases = listOf("Blackthorn"),
            firstBlockIndex = 1,
            latestBio = "Highprince of Alethkar leading the Alethi warcamp coalition on the Shattered Plains.",
            timeline = listOf(
                XRayEntityTimelineEntry(
                    blockIndex = 3,
                    blockTitle = "Chapter 3: Highprince of War",
                    bioSnapshot = "",
                    eventInBlock = "Proposed a unified assault on the chasmfiend plateau.",
                ),
            ),
            lastSeenBlockIndex = 3,
        ),
        XRayEntityCard(
            entityId = "adolin",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Adolin Kholin",
            aliases = emptyList(),
            firstBlockIndex = 2,
            latestBio = "Eldest son of Dalinar and renowned Shardbearer.",
            timeline = emptyList(),
            lastSeenBlockIndex = 3,
        ),
        XRayEntityCard(
            entityId = "jasnah",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Jasnah Kholin",
            aliases = emptyList(),
            firstBlockIndex = 1,
            latestBio = "Royal scholar researching the Voidbringers.",
            timeline = emptyList(),
            lastSeenBlockIndex = 2,
        ),
        XRayEntityCard(
            entityId = "navani",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Navani Kholin",
            aliases = emptyList(),
            firstBlockIndex = 2,
            latestBio = "Royal artifabrian overseeing fabrial engineering.",
            timeline = emptyList(),
            lastSeenBlockIndex = 3,
        ),
    )
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        darkColorTheme = DarkColorTheme.NAVY,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            XRayEntityCardSheet(
                card = matches.first(),
                matchedEntities = matches,
                selectedMatchIndex = 0,
                onDismiss = {},
            )
        }
    }
}

@Composable
internal fun RenderWordLookupSample(
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
) {
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        darkColorTheme = DarkColorTheme.NAVY,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(EInkTheme.colors.background),
        ) {
            WordLookupSheet(
                state = WordLookupSheetState(
                    docId = "book_1",
                    tappedWord = "Highstorm",
                    expandedPhrase = "Highstorm",
                    globalCharOffset = 1800,
                    priorExcerpts = listOf(
                        XRayMentionExcerpt(
                            blockIndex = 0,
                            globalCharOffset = 420,
                            chapterTitle = "Prologue",
                            snippet = "…sheltered beneath the leeward stone before the Highstorm wall of wind struck the ridge…",
                            matchStartInSnippet = 48,
                            matchEndInSnippet = 57,
                        ),
                    ),
                    hasApiKey = true,
                    isOnline = true,
                ),
                onExplainOnline = {},
                onDismiss = {},
            )
        }
    }
}

@Composable
internal fun RenderConnectMinifluxSample(uiFontScalePercent: Int) {
    EInkTheme(
        nightMode = false,
        nonEInkMode = false,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        ConnectSourceScreen(
            state = ConnectSourceUiState(
                provider = ProviderType.MINIFLUX,
                targetTab = TabSlot.FEED,
                serverUrl = "https://reader.miniflux.app",
            ),
            descriptor = testMinifluxDescriptor(capabilities = null),
            onTokenChanged = {},
            onEmailChanged = {},
            onUsernameChanged = {},
            onPasswordChanged = {},
            onSelectGReaderPreset = {},
            onServerUrlChanged = {},
            onSubmit = {},
            onConfirmReadwiseRotatedToken = {},
            onConfirmReadwiseDifferentAccount = {},
            onBack = {},
        )
    }
}

@Composable
internal fun RenderFormattingSheetSample(
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
    showFeedAutoFullText: Boolean = false,
    feedAutoFullTextEnabled: Boolean = false,
    feedAutoFullTextSourceName: String = "",
) {
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        FormattingSheet(
            formatting = ReaderFormatting(),
            nightModeSetting = if (nightMode) NightModeSetting.ON else NightModeSetting.OFF,
            nonEInkMode = nonEInkMode,
            showFeedAutoFullText = showFeedAutoFullText,
            feedAutoFullTextEnabled = feedAutoFullTextEnabled,
            feedAutoFullTextSourceName = feedAutoFullTextSourceName,
            onSetFontSizeSp = {},
            onSetLineHeightMultiplier = {},
            onSetHorizontalMarginDp = {},
            onSetVerticalMarginDp = {},
            onSetJustified = {},
            onSetNightModeSetting = {},
        )
    }
}

@Composable
internal fun RenderTocScreenSample(
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
) {
    val toc = listOf(
        TocEntry(title = "Prologue: The Expanse", blockIndex = 0, charOffset = 0, depth = 0),
        TocEntry(title = "Chapter 1: Ceres Station", blockIndex = 1, charOffset = 400, depth = 0),
        TocEntry(title = "Section 1.1: Ice Haulers", blockIndex = 2, charOffset = 900, depth = 1),
        TocEntry(title = "Chapter 2: The Canterbury", blockIndex = 3, charOffset = 1500, depth = 0),
    )
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        TocScreen(
            toc = toc,
            parsedDocument = null,
            currentCharOffset = 450,
            tocPage = 0,
            tocTotalPages = 1,
            onBack = {},
            onTocPageChange = {},
            onTocTotalPagesChange = {},
            onSelectEntry = {},
        )
    }
}

@Composable
internal fun RenderReaderSettingsSample(
    nightMode: Boolean,
    nonEInkMode: Boolean,
    uiFontScalePercent: Int,
) {
    EInkTheme(
        nightMode = nightMode,
        nonEInkMode = nonEInkMode,
        lightColorTheme = LightColorTheme.SEPIA,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        SettingsScreen(
            nightModeSetting = if (nightMode) NightModeSetting.ON else NightModeSetting.OFF,
            wifiOnlyDownloads = true,
            postSessionsToFeed = false,
            nonEInkMode = nonEInkMode,
            lightColorTheme = LightColorTheme.SEPIA,
            onBack = {},
            onSetWifiOnlyDownloads = {},
            onSetPostSessionsToFeed = {},
            onSetNonEInkMode = {},
            onOpenAppearance = {},
            uiFontSummary = if (uiFontScalePercent == 100) "Lato" else "Lato \u00B7 $uiFontScalePercent%",
            onOpenUiFontPicker = {},
            onOpenDevSettings = {},
            accountsButtonLabel = "Accounts (2)",
            xRaySummary = "Not Set",
            showPostToFeed = true,
        )
    }
}

@Composable
internal fun RenderReaderTextPageSample(
    nightMode: Boolean,
    uiFontScalePercent: Int,
) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = PageLayoutEngine(AndroidStaticLayoutMeasurer(context))
    val docEntity = ReaderDocumentEntity(
        id = "sample-text-page",
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        title = "Designing Calm Pocket Readers",
        author = "E-Pod Press",
    )
    val parsed = ParsedDocument.create(
        docId = docEntity.id,
        title = docEntity.title,
        author = docEntity.author,
        blocks = listOf(
            DocBlock.Heading(level = 1, text = RichText.plain("Chapter 1: Static Typesetting")),
            DocBlock.Paragraph(
                RichText.plain(
                    "Carta 1300 displays reward deliberate contrast, generous line spacing, and clean margins. Each paginated spread renders deterministically without scroll inertia or subpixel shimmer.",
                ),
            ),
            DocBlock.Paragraph(
                RichText.plain(
                    "When text stays still between page flips, reading feels like ink pressed onto matte paper rather than glowing glass.",
                ),
            ),
        ),
    )
    val formatting = ReaderFormatting(fontSizeSp = 18)
    var paginated by androidx.compose.runtime.remember { mutableStateOf<PaginatedDocument?>(null) }

    EInkTheme(
        nightMode = nightMode,
        uiFontScalePercent = uiFontScalePercent,
    ) {
        ReaderScreen(
            docInputs = ReaderDocumentInputs(
                doc = docEntity,
                parsedDocument = parsed,
                paginatedDocument = paginated,
                currentPage = 0,
                isDownloading = false,
                isLoading = false,
                loadError = null,
            ),
            formattingInputs = ReaderFormattingInputs(
                formatting = formatting,
                footerMetricMode = ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK,
                nightModeSetting = if (nightMode) NightModeSetting.ON else NightModeSetting.OFF,
                nonEInkMode = false,
                paginationEnabled = true,
                onSetFontSizeSp = {},
                onSetLineHeightMultiplier = {},
                onSetHorizontalMarginDp = {},
                onSetVerticalMarginDp = {},
                onSetJustified = {},
                onSetNightModeSetting = {},
            ),
            overlayInputs = ReaderOverlayInputs(
                showOverlay = false,
                showFormattingSheet = false,
                confirmAction = ConfirmAction.NONE,
            ),
            mediaInputs = ReaderMediaAndChromeInputs(
                peekInlineImageBitmap = { null },
                loadInlineImageBitmap = { null },
                statusClockBatteryLabelOverride = "9:42 AM \u00B7 87%",
            ),
            callbacks = ReaderActionCallbacks(
                onViewportMeasured = { w, h, d, sd, footerReserve, cutouts ->
                    paginated = engine.paginate(
                        doc = parsed,
                        viewportWidthPx = w,
                        viewportHeightPx = h,
                        formatting = formatting,
                        density = d,
                        scaledDensity = sd,
                        finalPageFooterReservePx = footerReserve,
                        cutoutInsets = cutouts,
                        dualPane = false,
                    )
                },
                onPrevPage = {},
                onNextPage = {},
                onToggleOverlay = {},
                onBack = {},
                onOpenToc = {},
                onToggleFormattingSheet = {},
                onRequestConfirmAction = {},
                onConfirmPendingAction = {},
                onCancelConfirmAction = {},
                onRetryLoad = {},
                onCycleFooterMetricMode = {},
            ),
        )
    }
}

