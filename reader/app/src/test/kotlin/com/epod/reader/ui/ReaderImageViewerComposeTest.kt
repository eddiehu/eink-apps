package com.epod.reader.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.LocalEInkAnimationsEnabled
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.content.ViewerHighResImage
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ImageUnavailableReason
import com.epod.reader.engine.layout.PageLayoutEngine
import com.epod.reader.engine.model.ParsedDocument
import com.epod.reader.engine.model.ReaderFooterMetricMode
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.testutil.DeterministicTestMeasurer
import com.epod.reader.ui.screens.ReaderImageViewerSheet
import com.epod.reader.ui.screens.ReaderScreen
import com.epod.reader.ui.screens.createPreviewComicStripBitmap
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.epod.reader.ui.state.ConfirmAction
import com.epod.reader.ui.state.ReaderImageLoadContext
import com.epod.reader.ui.screens.ReaderActionCallbacks
import com.epod.reader.ui.screens.ReaderDocumentInputs
import com.epod.reader.ui.screens.ReaderFormattingInputs
import com.epod.reader.ui.screens.ReaderMediaAndChromeInputs
import com.epod.reader.ui.screens.ReaderOverlayInputs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderImageViewerComposeTest {

    @get:Rule
    val composeRule = createKompaktComposeRule(prewarmFonts = true, fixedLocaleUtc = true)

    @Test
    fun eInkImageViewerSheet_handlesPermanentAltZoomCyclePagingAndDismiss() {
        val sampleBmp = createPreviewComicStripBitmap(width = 360, height = 1080)
        var rowPage by mutableIntStateOf(0)
        var colPage by mutableIntStateOf(0)
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/comic.png",
                        alt = "Orbital mechanics alt description.",
                        title = "Tall Comic Strip",
                        localPath = "/preview/comic.png",
                        intrinsicWidth = sampleBmp.width,
                        intrinsicHeight = sampleBmp.height,
                    ),
                    titleLabel = "Tall Comic Strip",
                    colPage = colPage,
                    rowPage = rowPage,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = { colPage = it },
                    onRowPageChange = { rowPage = it },
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                        Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                    },
                    onDismiss = { dismissed++ },
                    computeLayoutAsync = false,
                )
            }
        }

        composeRule.onNodeWithTag("image_viewer_header_title")
            .assertIsDisplayed()
            .assertTextEquals("Tall Comic Strip")
        composeRule.onNodeWithText("Width").assertIsDisplayed()
        // Removed header buttons must not exist
        composeRule.onNodeWithContentDescription("Rotate 90 degrees").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Show alt text").assertDoesNotExist()
        // Alt text is permanently displayed at the bottom without duplicating the header title
        composeRule.onNodeWithTag("image_viewer_alt_card").assertIsDisplayed()
        composeRule.onNodeWithText("Orbital mechanics alt description.").assertIsDisplayed()

        // Next page increments rowPage
        composeRule.onNodeWithContentDescription("Next image page").performClick()
        composeRule.waitForIdle()
        assertEquals(1, rowPage)

        // Cycle zoom mode while tall (Width -> 2× -> Fit -> Width)
        composeRule.onNodeWithContentDescription("Zoom mode: Width").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Zoom mode: 2\u00D7").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Zoom mode: 2\u00D7").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Zoom mode: Fit").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Zoom mode: Fit").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Zoom mode: Width").assertIsDisplayed()

        // Dismiss
        composeRule.onNodeWithContentDescription("Close image viewer").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun nonEInkImageViewerSheet_rendersScrollStripsAndControls() {
        val sampleBmp = createPreviewComicStripBitmap(width = 360, height = 1080)
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/comic.png",
                        alt = "Tonal scroll alt text.",
                        title = "Tall Strip",
                        localPath = "/preview/comic.png",
                        intrinsicWidth = sampleBmp.width,
                        intrinsicHeight = sampleBmp.height,
                    ),
                    titleLabel = "Tall Strip",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = true,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                        Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                    },
                    onDismiss = { dismissed++ },
                    computeLayoutAsync = false,
                )
            }
        }

        composeRule.onNodeWithTag("image_viewer_header_title")
            .assertIsDisplayed()
            .assertTextEquals("Tall Strip")
        composeRule.onNodeWithContentDescription("Rotate 90 degrees").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Show alt text").assertDoesNotExist()
        composeRule.onNodeWithTag("image_viewer_alt_card").assertIsDisplayed()
        composeRule.onNodeWithText("Tonal scroll alt text.").assertIsDisplayed()

        // Double-tap zooms to 250% and displays zoom bar with Reset button
        composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput { doubleClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Zoom 250%").assertIsDisplayed()
        composeRule.onNodeWithText("Reset").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Zoom 250%").assertDoesNotExist()

        composeRule.onNodeWithContentDescription("Close image viewer").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun imageViewerSheet_permanentAltTextTruncatesAndTogglesExpandCollapse() {
        val sampleBmp = createPreviewComicStripBitmap(width = 400, height = 300)
        val longPrimary = "Line one of a detailed scientific figure description explaining orbital transfer " +
            "trajectories, delta-v budgets, atmospheric aerobraking corridors, and multi-stage capture maneuvers."
        val secondaryAlt = "Secondary figure caption"

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/diagram.png",
                        alt = secondaryAlt,
                        title = longPrimary,
                        localPath = "/preview/diagram.png",
                        intrinsicWidth = sampleBmp.width,
                        intrinsicHeight = sampleBmp.height,
                    ),
                    titleLabel = "Diagram",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = true,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> sampleBmp },
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()

        // Collapsed by default: primary text visible (truncated to 2 lines), secondary hidden
        composeRule.onNodeWithTag("image_viewer_alt_card").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Expand alt text").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Collapse alt text").assertDoesNotExist()
        composeRule.onNodeWithText(secondaryAlt).assertDoesNotExist()
        val collapsedHeight = composeRule.onNodeWithTag("image_viewer_alt_card")
            .fetchSemanticsNode()
            .boundsInRoot
            .height

        // Click to expand: secondary alt appears and card expands taller
        composeRule.onNodeWithContentDescription("Expand alt text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Collapse alt text").assertIsDisplayed()
        composeRule.onNodeWithText(longPrimary).assertIsDisplayed()
        composeRule.onNodeWithText(secondaryAlt).assertIsDisplayed()
        val expandedHeight = composeRule.onNodeWithTag("image_viewer_alt_card")
            .fetchSemanticsNode()
            .boundsInRoot
            .height
        assertTrue("Expected expanded alt card ($expandedHeight) > collapsed ($collapsedHeight)", expandedHeight > collapsedHeight)

        // Click again to collapse
        composeRule.onNodeWithContentDescription("Collapse alt text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Expand alt text").assertIsDisplayed()
        composeRule.onNodeWithText(secondaryAlt).assertDoesNotExist()
    }

    @Test
    fun imageViewerSheet_deduplicatesHeaderTitleFromBottomAltAndFallsBackHeaderToImage() {
        val sampleBmp = createPreviewComicStripBitmap(width = 400, height = 300)
        val longAlt = "Line one of a detailed scientific figure description explaining orbital transfer " +
            "trajectories, delta-v budgets, atmospheric aerobraking corridors, and multi-stage capture maneuvers."
        var currentImage by mutableStateOf(
            DocBlock.ImageBlock(
                src = "https://example.com/titled_alt.png",
                alt = longAlt,
                title = "Orbital Transfer",
                localPath = "/preview/titled_alt.png",
                intrinsicWidth = sampleBmp.width,
                intrinsicHeight = sampleBmp.height,
            ),
        )
        var currentTitleLabel by mutableStateOf<String?>("Orbital Transfer")

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = currentImage,
                    titleLabel = currentTitleLabel,
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> sampleBmp },
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()

        // Header shows title; bottom alt card immediately shows truncated alt text (not duplicated title) and expands on click
        composeRule.onNodeWithTag("image_viewer_header_title")
            .assertIsDisplayed()
            .assertTextEquals("Orbital Transfer")
        composeRule.onNodeWithTag("image_viewer_alt_card").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Expand alt text").assertIsDisplayed()
        composeRule.onNodeWithText(longAlt).assertIsDisplayed()
        val collapsedHeight = composeRule.onNodeWithTag("image_viewer_alt_card")
            .fetchSemanticsNode()
            .boundsInRoot
            .height

        composeRule.onNodeWithContentDescription("Expand alt text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Collapse alt text").assertIsDisplayed()
        val expandedHeight = composeRule.onNodeWithTag("image_viewer_alt_card")
            .fetchSemanticsNode()
            .boundsInRoot
            .height
        assertTrue("Expected expanded alt card ($expandedHeight) > collapsed ($collapsedHeight)", expandedHeight > collapsedHeight)

        // Alt-only image (title = null, titleLabel = null): header falls back to "Image" and bottom shows alt text
        composeRule.runOnUiThread {
            currentTitleLabel = null
            currentImage = DocBlock.ImageBlock(
                src = "https://example.com/alt_only.png",
                alt = "Alt only description",
                title = null,
                localPath = "/preview/alt_only.png",
                intrinsicWidth = sampleBmp.width,
                intrinsicHeight = sampleBmp.height,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("image_viewer_header_title")
            .assertIsDisplayed()
            .assertTextEquals("Image")
        composeRule.onNodeWithTag("image_viewer_alt_card").assertIsDisplayed()
        composeRule.onNodeWithText("Alt only description").assertIsDisplayed()
    }

    @Test
    fun imageViewerSheet_omitsAltCardWhenAltAndTitleAreNull() {
        val sampleBmp = createPreviewComicStripBitmap(width = 400, height = 300)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/no_alt.png",
                        alt = null,
                        title = null,
                        localPath = "/preview/no_alt.png",
                        intrinsicWidth = sampleBmp.width,
                        intrinsicHeight = sampleBmp.height,
                    ),
                    titleLabel = null,
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> sampleBmp },
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("image_viewer_alt_card").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Expand alt text").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Collapse alt text").assertDoesNotExist()
    }

    @Test
    fun nonEInkImageViewerSheet_doubleTapAndResetAnimateZoomSmoothly() {
        val sampleBmp = createPreviewComicStripBitmap(width = 400, height = 300)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                CompositionLocalProvider(LocalEInkAnimationsEnabled provides true) {
                    ReaderImageViewerSheet(
                        image = DocBlock.ImageBlock(
                            src = "https://example.com/anim_zoom.png",
                            alt = null,
                            title = "Animated Zoom",
                            localPath = "/preview/anim_zoom.png",
                            intrinsicWidth = sampleBmp.width,
                            intrinsicHeight = sampleBmp.height,
                        ),
                        titleLabel = "Animated Zoom",
                        colPage = 0,
                        rowPage = 0,
                        nonEInkMode = true,
                        horizontalCutoutInset = 0.dp,
                        onColPageChange = {},
                        onRowPageChange = {},
                        onReportPageBounds = { _, _ -> },
                        peekInlineImageBitmap = { sampleBmp },
                        peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> sampleBmp },
                        onDismiss = {},
                        computeLayoutAsync = false,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        try {
            composeRule.mainClock.autoAdvance = false
            composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput {
                doubleClick(center)
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.mainClock.advanceTimeBy(110L)

            // Mid-animation zoom should be strictly between 100% and 250%
            val midZoomNodes = composeRule.onAllNodes(hasText("Zoom ", substring = true))
                .fetchSemanticsNodes()
            assertTrue("Expected zoom pill visible mid-animation", midZoomNodes.isNotEmpty())
            val midText = midZoomNodes.first().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                .joinToString("") { it.text }
            val midPercent = midText.removePrefix("Zoom ").removeSuffix("%").toInt()
            assertTrue("Expected intermediate zoom between 101 and 249, got $midPercent", midPercent in 101..249)

            // Finish animation to 250%
            composeRule.mainClock.advanceTimeBy(250L)
            composeRule.mainClock.autoAdvance = true
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Zoom 250%").assertIsDisplayed()

            // Double-tap again smoothly animates back to 100%
            composeRule.mainClock.autoAdvance = false
            composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput {
                doubleClick(center)
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.mainClock.advanceTimeBy(110L)

            val midZoomOutNodes = composeRule.onAllNodes(hasText("Zoom ", substring = true))
                .fetchSemanticsNodes()
            assertTrue("Expected zoom pill still visible mid-zoom-out", midZoomOutNodes.isNotEmpty())
            val midOutText = midZoomOutNodes.first().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                .joinToString("") { it.text }
            val midOutPercent = midOutText.removePrefix("Zoom ").removeSuffix("%").toInt()
            assertTrue("Expected intermediate zoom-out between 101 and 249, got $midOutPercent", midOutPercent in 101..249)

            composeRule.mainClock.advanceTimeBy(250L)
            composeRule.mainClock.autoAdvance = true
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Reset").assertDoesNotExist()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun imageViewerSheet_showsUnavailableFallbackForMissingImageAndGifAndStandaloneBackHandler() {
        var dismissed = 0
        var backDispatcher: OnBackPressedDispatcher? = null

        // 1. Non-E-Ink tall strip with null decode shows "Unable to render image" instead of blank tiles
        composeRule.setContent {
            backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/missing_tall.png",
                        alt = null,
                        title = null,
                        localPath = "/nonexistent/missing_tall.png",
                        intrinsicWidth = 360,
                        intrinsicHeight = 1440,
                    ),
                    titleLabel = "Missing Strip",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = true,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { null },
                    peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> null },
                    loadInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> null },
                    onDismiss = { dismissed++ },
                    hostedInModal = false,
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unable to render image").assertIsDisplayed()

        // Standalone BackHandler (hostedInModal = false) invokes onDismiss
        composeRule.runOnUiThread {
            checkNotNull(backDispatcher).onBackPressed()
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun imageViewerSheet_downloadingPrecedenceTerminalAltTextAndBlankLocalDecode() {
        // 1. Downloading takes precedence over alt/title text
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/loading.png",
                        alt = "Chart alt text",
                        title = null,
                        localPath = null,
                        intrinsicWidth = 320,
                        intrinsicHeight = 240,
                    ),
                    titleLabel = "Pending Image",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    onDismiss = {},
                    computeLayoutAsync = false,
                    imageLoadContext = ReaderImageLoadContext(
                        isDownloadingImages = true,
                        isOnline = true,
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Downloading image\u2026").assertIsDisplayed()
        composeRule.onNodeWithText("Downloading image\u2026\nChart alt text").assertDoesNotExist()
        // Only the permanent bottom alt card displays the alt text, not the body placeholder
        assertEquals(1, composeRule.onAllNodesWithText("Chart alt text", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun imageViewerSheet_rendersTerminalStateWithAltTextAndSkipsTextDuringLocalDecode() {
        // 1. Terminal offline state renders WITH alt text
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/offline.png",
                        alt = "Offline diagram alt",
                        title = null,
                        localPath = null,
                        intrinsicWidth = 320,
                        intrinsicHeight = 240,
                        unavailableReason = ImageUnavailableReason.NOT_CACHED,
                    ),
                    titleLabel = "Offline Image",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    onDismiss = {},
                    computeLayoutAsync = false,
                    imageLoadContext = ReaderImageLoadContext(isOnline = false),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Image unavailable offline\nOffline diagram alt").assertIsDisplayed()
    }

    @Test
    fun imageViewerSheet_skipsPlaceholderTextWhileLocalDecodeIsInFlight() {
        val decodeGate = CompletableDeferred<Bitmap?>()
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/cached.png",
                        alt = "Cached diagram alt",
                        title = null,
                        localPath = "/cache/cached.png",
                        intrinsicWidth = 320,
                        intrinsicHeight = 240,
                    ),
                    titleLabel = "Cached Image",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { decodeGate.await() },
                    peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> null },
                    loadInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> decodeGate.await() },
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()
        // While decode is suspended, no placeholder status or alt text should be rendered in the body
        composeRule.onNodeWithText("Unable to render image", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Image unavailable", substring = true).assertDoesNotExist()
        assertEquals(1, composeRule.onAllNodesWithText("Cached diagram alt", substring = true).fetchSemanticsNodes().size)

        // Once decode finishes with null, terminal render-failed state appears with alt text
        decodeGate.complete(null)
        composeRule.waitUntil(timeoutMillis = 2_000L) {
            composeRule.onAllNodesWithText("Unable to render image\nCached diagram alt")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithText("Unable to render image\nCached diagram alt").assertIsDisplayed()
    }

    @Test
    fun imageViewerSheet_showsGifUnavailableOfflineFallback() {
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/missing.gif",
                        alt = null,
                        title = null,
                        localPath = null,
                        intrinsicWidth = 320,
                        intrinsicHeight = 240,
                        isAnimated = true,
                    ),
                    titleLabel = "Missing GIF",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("GIF unavailable offline").assertIsDisplayed()
    }

    @Test
    fun readerScreen_mountsImageViewerSheetWhenActiveImageBlockIndexSet() {
        val sampleBmp = createPreviewComicStripBitmap(width = 360, height = 1080)
        val parsed = ParsedDocument.create(
            docId = "screen_img_doc",
            title = "Screen Image Test",
            author = "Tester",
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Intro line.")),
                DocBlock.ImageBlock(
                    src = "https://example.com/comic.png",
                    alt = "Comic alt",
                    title = "Mounted Comic Title",
                    localPath = "/preview/comic.png",
                    intrinsicWidth = sampleBmp.width,
                    intrinsicHeight = sampleBmp.height,
                ),
            ),
        )
        val formatting = ReaderFormatting()
        val paginated = PageLayoutEngine(DeterministicTestMeasurer()).paginate(
            doc = parsed,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = formatting,
            density = 1.5f,
            scaledDensity = 1.5f,
        )
        val doc = ReaderDocumentEntity(
            id = "screen_img_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Screen Image Test",
            author = "Tester",
            isDownloaded = true,
        )
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderScreen(
                    docInputs = ReaderDocumentInputs(
                        doc = doc,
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
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = false,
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
                        activeImageBlockIndex = 1,
                        activeImageTitle = "Mounted Comic Title",
                        activeImageColPage = 0,
                        activeImageRowPage = 0,
                    ),
                    mediaInputs = ReaderMediaAndChromeInputs(
                        peekInlineImageBitmap = { sampleBmp },
                        loadInlineImageBitmap = { sampleBmp },
                        peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                            Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                        },
                        loadInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                            Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                        },
                    ),
                    callbacks = ReaderActionCallbacks(
                        onViewportMeasured = { _, _, _, _, _, _ -> },
                        onPrevPage = {},
                        onNextPage = {},
                        onToggleOverlay = {},
                        onBack = {},
                        onOpenToc = {},
                        onToggleFormattingSheet = {},
                        onDismissImageViewer = { dismissed++ },
                        onRequestConfirmAction = {},
                        onConfirmPendingAction = {},
                        onCancelConfirmAction = {},
                        onRetryLoad = {},
                        onCycleFooterMetricMode = {},
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("image_viewer_header_title")
            .assertIsDisplayed()
            .assertTextEquals("Mounted Comic Title")
        composeRule.onNodeWithContentDescription("Close image viewer").performClick()
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun readerScreen_forwardsNonDefaultImageLoadContextToImageViewerSheet() {
        val parsed = ParsedDocument.create(
            docId = "screen_ctx_doc",
            title = "Screen Context Test",
            author = "Tester",
            blocks = listOf(
                DocBlock.Paragraph(RichText.plain("Intro line.")),
                DocBlock.ImageBlock(
                    src = "https://example.com/downloading.png",
                    alt = "Should be hidden while downloading",
                    title = null,
                    localPath = null,
                    intrinsicWidth = 320,
                    intrinsicHeight = 240,
                ),
            ),
        )
        val formatting = ReaderFormatting()
        val paginated = PageLayoutEngine(DeterministicTestMeasurer()).paginate(
            doc = parsed,
            viewportWidthPx = 480,
            viewportHeightPx = 800,
            formatting = formatting,
            density = 1.5f,
            scaledDensity = 1.5f,
        )
        val doc = ReaderDocumentEntity(
            id = "screen_ctx_doc",
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.LATER,
            title = "Screen Context Test",
            author = "Tester",
            isDownloaded = true,
        )

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderScreen(
                    docInputs = ReaderDocumentInputs(
                        doc = doc,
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
                        nightModeSetting = NightModeSetting.OFF,
                        nonEInkMode = false,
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
                        activeImageBlockIndex = 1,
                        activeImageTitle = "Downloading Image",
                        activeImageColPage = 0,
                        activeImageRowPage = 0,
                    ),
                    mediaInputs = ReaderMediaAndChromeInputs(
                        imageLoadContext = ReaderImageLoadContext(
                            isDownloadingImages = true,
                            isOnline = true,
                        ),
                        peekInlineImageBitmap = { null },
                        loadInlineImageBitmap = { null },
                    ),
                    callbacks = ReaderActionCallbacks(
                        onViewportMeasured = { _, _, _, _, _, _ -> },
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
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Downloading image\u2026").assertIsDisplayed()
        composeRule.onNodeWithText("Image unavailable", substring = true).assertDoesNotExist()
        assertEquals(1, composeRule.onAllNodesWithText("Should be hidden while downloading", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun nonEInkSingleImageViewer_transitionsLoadingToFailedAndResetsSynchronouslyOnSwitch() {
        val singleGate = CompletableDeferred<Bitmap?>()
        val secondGate = CompletableDeferred<Bitmap?>()
        var activePath by mutableStateOf("/cache/first_single.png")
        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/single.png",
                        alt = "Single image alt",
                        title = null,
                        localPath = activePath,
                        intrinsicWidth = 320,
                        intrinsicHeight = 240,
                    ),
                    titleLabel = "Single Image",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = true,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { null },
                    loadInlineImageBitmap = { path ->
                        if (path == "/cache/first_single.png") singleGate.await() else secondGate.await()
                    },
                    peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> null },
                    loadInlineImageRegionBitmap = { path, _, _, _, _, _, _, _, _ ->
                        if (path == "/cache/first_single.png") singleGate.await() else secondGate.await()
                    },
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unable to render image", substring = true).assertDoesNotExist()
        assertEquals(1, composeRule.onAllNodesWithText("Single image alt", substring = true).fetchSemanticsNodes().size)

        singleGate.complete(null)
        composeRule.waitUntil(timeoutMillis = 2_000L) {
            composeRule.onAllNodesWithText("Unable to render image\nSingle image alt")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithText("Unable to render image\nSingle image alt").assertIsDisplayed()

        // Switching to a new Loading localPath must immediately clear the previous Failed state with zero 1-frame flash
        composeRule.runOnUiThread {
            activePath = "/cache/second_loading.png"
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unable to render image", substring = true).assertDoesNotExist()
        secondGate.complete(null)
        composeRule.waitUntil(timeoutMillis = 2_000L) {
            composeRule.onAllNodesWithText("Unable to render image\nSingle image alt")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    @Test
    fun nonEInkImageViewerSheet_continuousPinchAcrossThresholdZoomsSmoothlyWithoutViewportResize() {
        val sampleBmp = createPreviewComicStripBitmap(width = 400, height = 300)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                CompositionLocalProvider(LocalEInkAnimationsEnabled provides true) {
                    ReaderImageViewerSheet(
                        image = DocBlock.ImageBlock(
                            src = "https://example.com/chart.png",
                            alt = "Chart alt text",
                            title = "Chart",
                            localPath = "/preview/chart.png",
                            intrinsicWidth = sampleBmp.width,
                            intrinsicHeight = sampleBmp.height,
                        ),
                        titleLabel = "Chart",
                        colPage = 0,
                        rowPage = 0,
                        nonEInkMode = true,
                        horizontalCutoutInset = 0.dp,
                        onColPageChange = {},
                        onRowPageChange = {},
                        onReportPageBounds = { _, _ -> },
                        peekInlineImageBitmap = { sampleBmp },
                        peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> sampleBmp },
                        onDismiss = {},
                        computeLayoutAsync = false,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val boundsBefore = composeRule.onNodeWithTag("image_viewer_viewport")
            .fetchSemanticsNode()
            .boundsInRoot

        composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput {
            down(0, center - Offset(0f, 15f))
            down(1, center + Offset(0f, 15f))
            advanceEventTime(16L)
            moveTo(0, center - Offset(0f, 18f))
            moveTo(1, center + Offset(0f, 18f))
            advanceEventTime(16L)
            moveTo(0, center - Offset(0f, 36f))
            moveTo(1, center + Offset(0f, 36f))
            advanceEventTime(16L)
            up(0)
            up(1)
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Zoom 240%").assertIsDisplayed()
        val boundsAfter = composeRule.onNodeWithTag("image_viewer_viewport")
            .fetchSemanticsNode()
            .boundsInRoot
        assertEquals(boundsBefore, boundsAfter)
    }

    @Test
    fun nonEInkImageViewerSheet_swipeDownDismissesPastThresholdAndSnapsBackBelowThreshold() {
        val sampleBmp = createPreviewComicStripBitmap(width = 400, height = 300)
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                CompositionLocalProvider(LocalEInkAnimationsEnabled provides true) {
                    ReaderImageViewerSheet(
                        image = DocBlock.ImageBlock(
                            src = "https://example.com/photo.png",
                            alt = "Photo alt text",
                            title = "Photo",
                            localPath = "/preview/photo.png",
                            intrinsicWidth = sampleBmp.width,
                            intrinsicHeight = sampleBmp.height,
                        ),
                        titleLabel = "Photo",
                        colPage = 0,
                        rowPage = 0,
                        nonEInkMode = true,
                        horizontalCutoutInset = 0.dp,
                        onColPageChange = {},
                        onRowPageChange = {},
                        onReportPageBounds = { _, _ -> },
                        peekInlineImageBitmap = { sampleBmp },
                        peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> sampleBmp },
                        onDismiss = { dismissed++ },
                        computeLayoutAsync = false,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Slow, short downward drag below threshold snaps back and does not dismiss.
        composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput {
            down(center)
            moveBy(Offset(0f, 40f), delayMillis = 600L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(0, dismissed)
        composeRule.onNodeWithTag("image_viewer_header_title").assertIsDisplayed()

        // Swipe down past threshold animates out and invokes onDismiss.
        composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput {
            swipeDown(startY = 80f, endY = 480f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun nonEInkImageViewerSheet_dragDownWhileZoomedPansInsteadOfDismissing() {
        val sampleBmp = createPreviewComicStripBitmap(width = 400, height = 300)
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                CompositionLocalProvider(LocalEInkAnimationsEnabled provides true) {
                    ReaderImageViewerSheet(
                        image = DocBlock.ImageBlock(
                            src = "https://example.com/zoom.png",
                            alt = null,
                            title = "Zoomable Photo",
                            localPath = "/preview/zoom.png",
                            intrinsicWidth = sampleBmp.width,
                            intrinsicHeight = sampleBmp.height,
                        ),
                        titleLabel = "Zoomable Photo",
                        colPage = 0,
                        rowPage = 0,
                        nonEInkMode = true,
                        horizontalCutoutInset = 0.dp,
                        onColPageChange = {},
                        onRowPageChange = {},
                        onReportPageBounds = { _, _ -> },
                        peekInlineImageBitmap = { sampleBmp },
                        peekInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> sampleBmp },
                        onDismiss = { dismissed++ },
                        computeLayoutAsync = false,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput { doubleClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Zoom 250%").assertIsDisplayed()

        composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput {
            swipeDown(startY = 80f, endY = 480f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(0, dismissed)
        composeRule.onNodeWithText("Zoom 250%").assertIsDisplayed()

        // Dragging down on the header bar dismisses even while zoomed.
        composeRule.onNodeWithTag("image_viewer_header_title").performTouchInput {
            swipeDown(startY = 10f, endY = 460f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun eInkImageViewerSheet_swipeDownDecrementsPageOrDismissesAtFirstPage() {
        val sampleBmp = createPreviewComicStripBitmap(width = 360, height = 1080)
        var rowPage by mutableIntStateOf(1)
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/comic.png",
                        alt = null,
                        title = "E-Ink Comic",
                        localPath = "/preview/comic.png",
                        intrinsicWidth = sampleBmp.width,
                        intrinsicHeight = sampleBmp.height,
                    ),
                    titleLabel = "E-Ink Comic",
                    colPage = 0,
                    rowPage = rowPage,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = { rowPage = it },
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { sampleBmp },
                    peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                        Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                    },
                    onDismiss = { dismissed++ },
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()

        // Swipe down at rowPage == 1 decrements to 0 without dismissing.
        composeRule.onNodeWithContentDescription("Image view Width, tile 2 of", substring = true)
            .performTouchInput {
                swipeDown(startY = 100f, endY = 380f, durationMillis = 120)
            }
        composeRule.waitForIdle()
        assertEquals(0, rowPage)
        assertEquals(0, dismissed)

        // Swipe down at rowPage == 0 dismisses immediately.
        composeRule.onNodeWithContentDescription("Image view Width, tile 1 of", substring = true)
            .performTouchInput {
                swipeDown(startY = 100f, endY = 380f, durationMillis = 120)
            }
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun nonEInkTallStripImageViewer_swipeDownAtTopDismissesAndRespectsCutoutInsets() {
        val sampleBmp = createPreviewComicStripBitmap(width = 360, height = 1080)
        var dismissed = 0

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                CompositionLocalProvider(LocalEInkAnimationsEnabled provides true) {
                    ReaderImageViewerSheet(
                        image = DocBlock.ImageBlock(
                            src = "https://example.com/tall_comic.png",
                            alt = "Tall strip alt text",
                            title = "Inset Strip",
                            localPath = "/preview/tall_comic.png",
                            intrinsicWidth = sampleBmp.width,
                            intrinsicHeight = sampleBmp.height,
                        ),
                        titleLabel = "Inset Strip",
                        colPage = 0,
                        rowPage = 0,
                        nonEInkMode = true,
                        horizontalCutoutInset = 12.dp,
                        topCutoutInset = 24.dp,
                        bottomCutoutInset = 16.dp,
                        onColPageChange = {},
                        onRowPageChange = {},
                        onReportPageBounds = { _, _ -> },
                        peekInlineImageBitmap = { sampleBmp },
                        peekInlineImageRegionBitmap = { _, srcL, srcT, srcW, srcH, _, _, _, _ ->
                            Bitmap.createBitmap(sampleBmp, srcL, srcT, srcW, srcH)
                        },
                        onDismiss = { dismissed++ },
                        computeLayoutAsync = false,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val titleBounds = composeRule.onNodeWithTag("image_viewer_header_title").fetchSemanticsNode().boundsInRoot
        val viewportBounds = composeRule.onNodeWithTag("image_viewer_viewport").fetchSemanticsNode().boundsInRoot
        val density = composeRule.density.density
        // Title is pushed below topCutoutInset (24.dp) and inset horizontally by horizontalCutoutInset (12.dp)
        assertEquals(true, titleBounds.top >= 24f * density)
        assertEquals(true, titleBounds.left >= 12f * density)
        // Viewport respects horizontalCutoutInset on both sides and sits directly below header
        assertEquals(12f * density, viewportBounds.left, 1.5f)

        // Swiping down on tall strip at scroll top dismisses via NestedScrollConnection.
        composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput {
            swipeDown(startY = 80f, endY = 480f, durationMillis = 150)
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun nonEInkImageViewerSheet_upgradesToHighResWithoutResettingZoomOrFlashingBlank() {
        val inlineBmp = createPreviewComicStripBitmap(width = 800, height = 533)
        val highResBmp = createPreviewComicStripBitmap(width = 2048, height = 1365)
        val upgradeGate = CompletableDeferred<ViewerHighResImage?>()
        val loadedViewerPaths = java.util.Collections.synchronizedList(mutableListOf<String>())

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = true) {
                ReaderImageViewerSheet(
                    image = DocBlock.ImageBlock(
                        src = "https://example.com/chart_hi.png",
                        alt = "Detailed chart alt",
                        title = "Chart Upgrade",
                        localPath = "/cache/inline_chart.png",
                        intrinsicWidth = 800,
                        intrinsicHeight = 533,
                    ),
                    titleLabel = "Chart Upgrade",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = true,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { path -> if (path == "/cache/inline_chart.png") inlineBmp else null },
                    loadInlineImageBitmap = { path -> if (path == "/cache/inline_chart.png") inlineBmp else null },
                    peekViewerImageBitmap = { path -> if (path == "/cache/inline_chart.png") inlineBmp else null },
                    loadViewerImageBitmap = { path ->
                        loadedViewerPaths.add(path)
                        if (path == "/cache/viewer_chart_hi.png") highResBmp else inlineBmp
                    },
                    loadInlineImageRegionBitmap = { _, _, _, _, _, _, _, _, _ -> highResBmp },
                    loadViewerHighResImage = { upgradeGate.await() },
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()

        // Double-tap to zoom to 250% before the high-res upgrade finishes
        composeRule.onNodeWithTag("image_viewer_viewport").performTouchInput { doubleClick(center) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Zoom 250%").assertIsDisplayed()

        // Complete the high-res upgrade with larger intrinsic dimensions
        upgradeGate.complete(
            ViewerHighResImage(
                localPath = "/cache/viewer_chart_hi.png",
                widthPx = 2400,
                heightPx = 1600,
            ),
        )
        composeRule.waitUntil(timeoutMillis = 2_000L) {
            loadedViewerPaths.contains("/cache/viewer_chart_hi.png")
        }
        composeRule.waitForIdle()

        // Zoom remains at 250% and no error/blank fallback appears
        composeRule.onNodeWithText("Zoom 250%").assertIsDisplayed()
        composeRule.onNodeWithText("Unable to render image", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Image unavailable", substring = true).assertDoesNotExist()
    }

    @Test
    fun eInkImageViewerSheet_upgradesToHighResAndFallsBackCleanlyWhenOffline() {
        val inlineBmp = createPreviewComicStripBitmap(width = 600, height = 450)
        val highResBmp = createPreviewComicStripBitmap(width = 1200, height = 900)
        val upgradeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val loadedViewerPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
        var activeImage by mutableStateOf(
            DocBlock.ImageBlock(
                src = "https://example.com/eink_hi.png",
                alt = "E-Ink upgrade alt",
                title = "E-Ink Upgrade",
                localPath = "/cache/eink_inline.png",
                intrinsicWidth = 600,
                intrinsicHeight = 450,
            ),
        )
        val returnUpgrade = java.util.concurrent.atomic.AtomicBoolean(true)

        composeRule.setContent {
            EInkTheme(nightMode = false, nonEInkMode = false) {
                ReaderImageViewerSheet(
                    image = activeImage,
                    titleLabel = "E-Ink Upgrade",
                    colPage = 0,
                    rowPage = 0,
                    nonEInkMode = false,
                    horizontalCutoutInset = 0.dp,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onReportPageBounds = { _, _ -> },
                    peekInlineImageBitmap = { path -> if (path == "/cache/eink_inline.png") inlineBmp else null },
                    loadInlineImageBitmap = { path -> if (path == "/cache/eink_inline.png") inlineBmp else null },
                    peekViewerImageBitmap = { path -> if (path == "/cache/eink_inline.png") inlineBmp else null },
                    loadViewerImageBitmap = { path ->
                        loadedViewerPaths.add(path)
                        if (path == "/cache/eink_viewer_hi.png") highResBmp else inlineBmp
                    },
                    loadViewerHighResImage = {
                        upgradeCalls.incrementAndGet()
                        if (returnUpgrade.get()) {
                            ViewerHighResImage(
                                localPath = "/cache/eink_viewer_hi.png",
                                widthPx = 1200,
                                heightPx = 900,
                            )
                        } else {
                            null
                        }
                    },
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 2_000L) {
            loadedViewerPaths.contains("/cache/eink_viewer_hi.png")
        }
        composeRule.waitForIdle()
        assertEquals(1, upgradeCalls.get())
        composeRule.onNodeWithText("Unable to render image", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Image unavailable", substring = true).assertDoesNotExist()

        // Switch to another cached image where high-res upgrade returns null (offline)
        composeRule.runOnUiThread {
            returnUpgrade.set(false)
            activeImage = DocBlock.ImageBlock(
                src = "https://example.com/eink_offline.png",
                alt = "E-Ink offline alt",
                title = "E-Ink Upgrade",
                localPath = "/cache/eink_inline.png",
                intrinsicWidth = 600,
                intrinsicHeight = 450,
            )
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 2_000L) {
            upgradeCalls.get() >= 2
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unable to render image", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Image unavailable", substring = true).assertDoesNotExist()
    }
}
