package com.epod.reader.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktViewportSpec
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.components.LocalKompaktViewportSpec
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.ReaderFormatting
import com.epod.reader.engine.model.RichText
import com.epod.reader.engine.model.TableCell
import com.epod.reader.engine.model.TableColumnAlign
import com.epod.reader.engine.model.TableRow
import com.epod.reader.ui.screens.FormattingSheet
import com.epod.reader.ui.screens.ReaderTableViewerSheet
import com.epod.reader.ui.screens.ReaderTopOverlayBar
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.epod.reader.ui.state.ConfirmAction

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w632dp-h840dp-xhdpi", application = Application::class)
class ReaderResponsiveLargeScreenUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

    private val sampleBook = ReaderDocumentEntity(
        id = "book_boox",
        kind = DocumentKinds.BOOK,
        location = DocumentLocations.LATER,
        shelf = "currently_reading",
        title = "The Tainted Cup",
        author = "Robert Jackson Bennett",
        isFavorite = false,
    )

    @Test
    fun booxPageViewport_addsResponsiveEdgePaddingAndButtonSpacingToTopBarAndFormattingSheet() {
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkPickerHost {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        ReaderTopOverlayBar(
                            doc = sampleBook,
                            hasToc = true,
                            showFormattingSheet = true,
                            confirmAction = ConfirmAction.NONE,
                            onBack = {},
                        )
                        FormattingSheet(
                            formatting = ReaderFormatting(),
                            nightModeSetting = NightModeSetting.OFF,
                            isBook = true,
                            onSetFontSizeSp = {},
                            onSetLineHeightMultiplier = {},
                            onSetHorizontalMarginDp = {},
                            onSetVerticalMarginDp = {},
                            onSetJustified = {},
                            onSetNightModeSetting = {},
                        )
                    }
                }
            }
        }

        val backBounds = composeRule.onNodeWithContentDescription("Back").getBoundsInRoot()
        val tocBounds = composeRule.onNodeWithContentDescription("Table of contents").getBoundsInRoot()
        val xrayBounds = composeRule.onNodeWithContentDescription("AI X-Ray").getBoundsInRoot()
        val aaBounds = composeRule.onNodeWithContentDescription("Formatting options").getBoundsInRoot()
        val statusBounds = composeRule.onNodeWithContentDescription("Book status: Reading").getBoundsInRoot()

        assertTrue("Expected Back left edge >= 27.dp, was ${backBounds.left}", backBounds.left >= 27.dp)
        assertTrue(
            "Expected Reading right edge inset >= 27.dp, right=${statusBounds.right}",
            632.dp - statusBounds.right >= 27.dp,
        )
        assertTrue(
            "Expected TOC->XRay spacing >= 11.dp, was ${xrayBounds.left - tocBounds.right}",
            xrayBounds.left - tocBounds.right >= 11.dp,
        )
        assertTrue(
            "Expected XRay->Aa spacing >= 11.dp, was ${aaBounds.left - xrayBounds.right}",
            aaBounds.left - xrayBounds.right >= 11.dp,
        )

        val fontLabelBounds = composeRule.onNodeWithText("FONT").getBoundsInRoot()
        val spacingLabelBounds = composeRule.onNodeWithText("SPACING").getBoundsInRoot()
        val sizeLabelBounds = composeRule.onNodeWithText("SIZE").getBoundsInRoot()
        val fontButtonBounds = composeRule.onNodeWithContentDescription("Font: Literata").getBoundsInRoot()
        val incSizeBounds = composeRule.onNodeWithContentDescription("Increase font size").getBoundsInRoot()

        assertTrue("Expected FONT left edge >= 27.dp, was ${fontLabelBounds.left}", fontLabelBounds.left >= 27.dp)
        assertTrue(
            "Expected right column right edge inset >= 27.dp, right=${incSizeBounds.right}",
            632.dp - incSizeBounds.right >= 27.dp,
        )
        assertTrue(
            "Expected 2-column gutter >= 27.dp, was ${sizeLabelBounds.left - fontButtonBounds.right}",
            sizeLabelBounds.left - fontButtonBounds.right >= 27.dp,
        )
        val fontRowBottom = fontButtonBounds.bottom
        val spacingRowTop = composeRule.onNodeWithContentDescription("Decrease line spacing").getBoundsInRoot().top
        assertTrue(
            "Expected vertical row gap >= 11.dp, was ${spacingRowTop - fontRowBottom}",
            spacingRowTop - fontRowBottom >= 11.dp,
        )
        assertTrue("Expected SPACING below FONT", spacingLabelBounds.top > fontLabelBounds.bottom)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w600dp-h800dp-xhdpi", application = Application::class)
    fun expanded600dpAt140ScaleNonEInk_keepsStepperValuesUnclippedAndTopBarNonOverlapping() {
        composeRule.setContent {
            EInkTheme(
                nightModeSetting = NightModeSetting.OFF,
                nonEInkMode = true,
                uiFontScalePercent = 140,
            ) {
                EInkPickerHost {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        ReaderTopOverlayBar(
                            doc = sampleBook,
                            hasToc = true,
                            showFormattingSheet = true,
                            confirmAction = ConfirmAction.NONE,
                            onBack = {},
                        )
                        FormattingSheet(
                            formatting = ReaderFormatting(
                                fontSizeSp = 24,
                                lineHeightMultiplier = 1.4f,
                                horizontalMarginDp = 48,
                            ),
                            nightModeSetting = NightModeSetting.OFF,
                            nonEInkMode = true,
                            isBook = true,
                            onSetFontSizeSp = {},
                            onSetLineHeightMultiplier = {},
                            onSetHorizontalMarginDp = {},
                            onSetVerticalMarginDp = {},
                            onSetJustified = {},
                            onSetNightModeSetting = {},
                        )
                    }
                }
            }
        }

        val backBounds = composeRule.onNodeWithContentDescription("Back").getBoundsInRoot()
        val tocBounds = composeRule.onNodeWithContentDescription("Table of contents").getBoundsInRoot()
        val statusBounds = composeRule.onNodeWithContentDescription("Book status: Reading").getBoundsInRoot()
        assertTrue("Expected Back and TOC not to overlap", backBounds.right < tocBounds.left)
        assertTrue("Expected Reading inside 600dp", statusBounds.right <= 600.dp)

        // With PAGINATION visible at 140% scale on 600dp, stepper values keep >= 60dp without clipping
        val decSpacing = composeRule.onNodeWithContentDescription("Decrease line spacing").getBoundsInRoot()
        val incSpacing = composeRule.onNodeWithContentDescription("Increase line spacing").getBoundsInRoot()
        val spacingVal = composeRule.onNodeWithText("1.4x").getBoundsInRoot()
        val spacingSlotWidth = incSpacing.left - decSpacing.right
        assertTrue("Expected stepper value slot >= 60.dp, was $spacingSlotWidth", spacingSlotWidth >= 60.dp)
        assertTrue("Expected 1.4x between - and +", spacingVal.left >= decSpacing.right && spacingVal.right <= incSpacing.left)

        val decSize = composeRule.onNodeWithContentDescription("Decrease font size").getBoundsInRoot()
        val incSize = composeRule.onNodeWithContentDescription("Increase font size").getBoundsInRoot()
        val sizeVal = composeRule.onNodeWithText("24sp").getBoundsInRoot()
        assertTrue("Expected 24sp between - and +", sizeVal.left >= decSize.right && sizeVal.right <= incSize.left)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h390dp-xhdpi", application = Application::class)
    fun phoneLandscapeViewport_preservesCompactSpacing() {
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkPickerHost {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        ReaderTopOverlayBar(
                            doc = sampleBook,
                            hasToc = true,
                            showFormattingSheet = true,
                            confirmAction = ConfirmAction.NONE,
                            onBack = {},
                        )
                        FormattingSheet(
                            formatting = ReaderFormatting(),
                            nightModeSetting = NightModeSetting.OFF,
                            isBook = true,
                            onSetFontSizeSp = {},
                            onSetLineHeightMultiplier = {},
                            onSetHorizontalMarginDp = {},
                            onSetVerticalMarginDp = {},
                            onSetJustified = {},
                            onSetNightModeSetting = {},
                        )
                    }
                }
            }
        }

        val backBounds = composeRule.onNodeWithContentDescription("Back").getBoundsInRoot()
        val tocBounds = composeRule.onNodeWithContentDescription("Table of contents").getBoundsInRoot()
        val xrayBounds = composeRule.onNodeWithContentDescription("AI X-Ray").getBoundsInRoot()
        assertTrue("Expected compact Back edge <= 7.dp on phone landscape, was ${backBounds.left}", backBounds.left <= 7.dp)
        assertTrue(
            "Expected compact TOC->XRay gap <= 5.dp on phone landscape, was ${xrayBounds.left - tocBounds.right}",
            xrayBounds.left - tocBounds.right <= 5.dp,
        )

        val fontButtonBounds = composeRule.onNodeWithContentDescription("Font: Literata").getBoundsInRoot()
        val sizeLabelBounds = composeRule.onNodeWithText("SIZE").getBoundsInRoot()
        val colGap = sizeLabelBounds.left - fontButtonBounds.right
        assertTrue("Expected compact 2-col gutter <= 16.dp on phone landscape, was $colGap", colGap <= 16.dp)
    }

    @Test
    fun kompaktPreviewOnLargeHost_keepsCompactTopBarPaddingAndButtonSpacing() {
        val activePreview = KompaktViewportSpec(
            isActive = true,
            frameWidthPx = 480,
            frameHeightPx = 800,
            simulatedDensity = 1.5f,
            resolvedHostPpi = 300f,
            physicalScaleRatio = 1f,
            isNativeKompaktScreen = false,
        )
        composeRule.setContent {
            CompositionLocalProvider(LocalKompaktViewportSpec provides activePreview) {
                EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                    EInkPickerHost {
                        ReaderTopOverlayBar(
                            doc = sampleBook,
                            hasToc = true,
                            showFormattingSheet = false,
                            confirmAction = ConfirmAction.NONE,
                            onBack = {},
                        )
                    }
                }
            }
        }

        val backBounds = composeRule.onNodeWithContentDescription("Back").getBoundsInRoot()
        val tocBounds = composeRule.onNodeWithContentDescription("Table of contents").getBoundsInRoot()
        val xrayBounds = composeRule.onNodeWithContentDescription("AI X-Ray").getBoundsInRoot()

        assertTrue("Expected compact Back left edge <= 7.dp, was ${backBounds.left}", backBounds.left <= 7.dp)
        assertTrue(
            "Expected compact TOC->XRay spacing <= 5.dp, was ${xrayBounds.left - tocBounds.right}",
            xrayBounds.left - tocBounds.right <= 5.dp,
        )
    }

    @Test
    fun tableViewerWithHorizontalCutoutBelow600dp_usesCompactHeaderPadding() {
        val sampleTable = DocBlock.TableBlock(
            rows = listOf(
                TableRow(
                    cells = listOf(
                        TableCell(RichText("Metric"), isHeader = true),
                        TableCell(RichText("Value"), isHeader = true),
                    ),
                ),
                TableRow(
                    cells = listOf(
                        TableCell(RichText("Pages")),
                        TableCell(RichText("412")),
                    ),
                ),
            ),
            columnCount = 2,
            columnAlignments = listOf(TableColumnAlign.START, TableColumnAlign.END),
            hasExplicitHeader = true,
        )
        // 632dp - 2 * 24dp = 584dp (< 600dp) -> header should agree with body and use compact 8dp inner padding
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                ReaderTableViewerSheet(
                    table = sampleTable,
                    titleLabel = "Stats",
                    colPage = 0,
                    rowPage = 0,
                    pinFirstColumn = false,
                    nonEInkMode = false,
                    formatting = ReaderFormatting(),
                    userFonts = emptyList(),
                    horizontalCutoutInset = 24.dp,
                    canOpenExternalUrls = false,
                    allowLinkActionSheetWithoutBrowser = true,
                    onColPageChange = {},
                    onRowPageChange = {},
                    onTogglePinFirstColumn = {},
                    onReportPageBounds = { _, _ -> },
                    onOpenFootnote = {},
                    onJumpToBacklink = { _, _ -> },
                    onOpenLink = {},
                    onDismiss = {},
                    computeLayoutAsync = false,
                )
            }
        }

        val closeBounds = composeRule.onNodeWithContentDescription("Close table viewer").getBoundsInRoot()
        val rightEdgeInset = 632.dp - closeBounds.right
        // 24dp cutout + 8dp compact header pad = 32dp (not 24 + 24 = 48dp expanded)
        assertTrue("Expected compact post-cutout header inset <= 34.dp, was $rightEdgeInset", rightEdgeInset <= 34.dp)
    }
}
