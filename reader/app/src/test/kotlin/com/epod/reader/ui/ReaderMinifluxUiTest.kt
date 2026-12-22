package com.epod.reader.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.components.EInkPickerHost
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import com.epod.reader.engine.ReaderFormatting
import com.epod.reader.ui.screens.FormattingSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h533dp-hdpi", application = Application::class)
class ReaderMinifluxUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

    @Test
    fun `FormattingSheet shows Auto Full Text toggle for Miniflux feed, disables while busy, and hides on books`() {
        var isBook by mutableStateOf(false)
        var showAutoFullText by mutableStateOf(true)
        var autoFullTextEnabled by mutableStateOf(false)
        var autoFullTextBusy by mutableStateOf(false)
        val toggles = mutableListOf<Boolean>()

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkPickerHost {
                    FormattingSheet(
                        formatting = ReaderFormatting(),
                        nightModeSetting = NightModeSetting.OFF,
                        isBook = isBook,
                        showFeedAutoFullText = showAutoFullText,
                        feedAutoFullTextEnabled = autoFullTextEnabled,
                        feedAutoFullTextBusy = autoFullTextBusy,
                        feedAutoFullTextSourceName = "Lobsters",
                        onSetFeedAutoFullText = {
                            toggles += it
                            autoFullTextEnabled = it
                        },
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
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Auto Full Text").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Lobsters").assertIsDisplayed()
        val toggleNode = composeRule.onNodeWithContentDescription("Always fetch full text for Lobsters")
        toggleNode.assertIsEnabled()
        toggleNode.performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(true), toggles)

        // Busy state disables the switch
        autoFullTextBusy = true
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Always fetch full text for Lobsters").assertIsNotEnabled()

        // Book mode hides the row even if showFeedAutoFullText was true
        autoFullTextBusy = false
        isBook = true
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Auto Full Text").fetchSemanticsNodes().isEmpty())

        // Non-book with showFeedAutoFullText = false hides the row
        isBook = false
        showAutoFullText = false
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("Auto Full Text").fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(sdk = [34], qualifiers = "w640dp-h533dp-hdpi", application = Application::class)
    fun `FormattingSheet shows Auto Full Text toggle cleanly in two-column layout`() {
        val toggles = mutableListOf<Boolean>()
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkPickerHost {
                    Box(modifier = Modifier.width(640.dp)) {
                        FormattingSheet(
                            formatting = ReaderFormatting(),
                            nightModeSetting = NightModeSetting.OFF,
                            isBook = false,
                            showFeedAutoFullText = true,
                            feedAutoFullTextEnabled = true,
                            feedAutoFullTextBusy = false,
                            feedAutoFullTextSourceName = "Example Feed",
                            onSetFeedAutoFullText = { toggles += it },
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
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Auto Full Text").assertIsDisplayed()
        composeRule.onNodeWithText("Example Feed").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Always fetch full text for Example Feed")
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(false), toggles)
    }
}
