package com.epod.reader.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.XRayBookStateEntity
import com.epod.reader.data.xray.XRayModelCatalog
import com.epod.reader.engine.xray.XRayBlockSummary
import com.epod.reader.engine.xray.XRayBookIndexStatus
import com.epod.reader.engine.xray.XRayEntityCard
import com.epod.reader.engine.xray.XRayEntityCategory
import com.epod.reader.engine.xray.XRayEntityTimelineEntry
import com.epod.reader.engine.xray.XRayIndexingEstimate
import com.epod.reader.engine.xray.XRayRecapSnapshot
import com.epod.reader.ui.state.XRayTab
import com.epod.reader.ui.state.XRayUiState

@Preview(name = "XRay Recap · Kompakt", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun XRayScreenRecapKompaktPreview() {
    EInkTheme(nightModeSetting = NightModeSetting.OFF) {
        XRayScreen(
            bookId = "book_1",
            bookTitle = "The Way of Kings",
            xrayState = previewSampleXRayState(XRayTab.RECAP),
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
        )
    }
}

@Preview(name = "XRay Index · Tonal Light", widthDp = 320, heightDp = 533, showBackground = true)
@Composable
internal fun XRayScreenIndexTonalKompaktPreview() {
    EInkTheme(
        nightModeSetting = NightModeSetting.OFF,
        nonEInkMode = true,
        lightColorTheme = LightColorTheme.SEPIA,
    ) {
        XRayScreen(
            bookId = "book_1",
            bookTitle = "The Way of Kings",
            xrayState = previewSampleXRayState(XRayTab.INDEX),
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
            nonEInkMode = true,
        )
    }
}

internal fun previewSampleXRayState(tab: XRayTab = XRayTab.CHAPTERS): XRayUiState {
    val entities = listOf(
        XRayEntityCard(
            entityId = "kaladin",
            category = XRayEntityCategory.CHARACTER,
            canonicalName = "Kaladin",
            aliases = listOf("Bridgeboy"),
            firstBlockIndex = 0,
            latestBio = "Slave assigned to Bridge Four on the Shattered Plains; fiercely protective of his squad.",
            timeline = listOf(
                XRayEntityTimelineEntry(
                    blockIndex = 1,
                    blockTitle = "Chapter 2: Honor Is Dead",
                    bioSnapshot = "",
                    eventInBlock = "Survived the chasm run and rallied Bridge Four.",
                ),
            ),
            lastSeenBlockIndex = 1,
        ),
        XRayEntityCard(
            entityId = "shattered_plains",
            category = XRayEntityCategory.PLACE,
            canonicalName = "Shattered Plains",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "Vast fractured plateau network where Alethi highprinces wage war against the Parshendi.",
            timeline = emptyList(),
            lastSeenBlockIndex = 1,
        ),
        XRayEntityCard(
            entityId = "stormlight",
            category = XRayEntityCategory.CONCEPT,
            canonicalName = "Stormlight",
            aliases = emptyList(),
            firstBlockIndex = 0,
            latestBio = "Luminous energy infused into spheres during highstorms; powers fabrials and Surgebinding.",
            timeline = emptyList(),
            lastSeenBlockIndex = 1,
        ),
    )
    val recentBlocks = listOf(
        XRayBlockSummary(
            blockIndex = 0,
            title = "Chapter 1: Stormblessed",
            startCharOffset = 0,
            endCharOffset = 12_000,
            blockSummary = "Kaladin is transported in a slave wagon across Roshar toward the Shattered Plains while reflecting on his squad.",
            storySoFar = "Kaladin has arrived at the Alethi warcamps.",
        ),
        XRayBlockSummary(
            blockIndex = 1,
            title = "Chapter 2: Honor Is Dead",
            startCharOffset = 12_000,
            endCharOffset = 25_000,
            blockSummary = "Assigned to Bridge Four under Gaz, Kaladin endures a deadly bridge run and begins rallying the demoralized bridgemen.",
            storySoFar = "Kaladin survived his first bridge run and took command of Bridge Four's morale.",
        ),
    )
    return XRayUiState(
        hasApiKey = true,
        activeTab = tab,
        selectedRecentBlockIndex = 1,
        bookStatesByDocId = mapOf(
            "book_1" to XRayBookStateEntity(
                docId = "book_1",
                contentHash = "abc",
                modelId = XRayModelCatalog.FLASH_MODEL_ID,
                status = XRayBookIndexStatus.READY.name,
                totalBlocks = 12,
                completedBlocks = 12,
                estimatedTokens = 90_000,
                updatedAtMs = 1_000L,
            ),
        ),
        recapSnapshot = XRayRecapSnapshot(
            docId = "book_1",
            status = XRayBookIndexStatus.READY,
            totalBlocks = 12,
            completedBlocks = 12,
            cutoffBlockExclusive = 2,
            effectiveCutoff = 2,
            currentChapterTitle = "Chapter 3: City of Bells",
            lastCompletedBlockTitle = "Chapter 2: Honor Is Dead",
            isStale = false,
            recentBlocks = recentBlocks,
            storySoFar = "Kaladin arrived at the Shattered Plains, survived his first bridge run, and began rallying Bridge Four.",
        ),
        visibleEntities = entities,
        onThisPageEntities = listOf(entities[0], entities[2]),
        indexingEstimate = XRayIndexingEstimate(12, 60_000, 75_000, 12_000, 87_000, 12),
    )
}
