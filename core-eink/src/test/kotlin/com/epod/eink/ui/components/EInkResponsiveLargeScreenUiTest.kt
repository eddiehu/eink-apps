package com.epod.eink.ui.components

import android.app.Application
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.test.createKompaktComposeRule
import com.epod.eink.ui.font.EInkFontCatalog
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w632dp-h840dp-xhdpi", application = Application::class)
class EInkResponsiveLargeScreenUiTest {

    @get:Rule
    val composeRule = createKompaktComposeRule()

    @Test
    fun `EInkDevSettingsScreen subtracts appliedHorizontalCutoutDp instead of double-padding expanded edges`() {
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkDevSettingsScreen(
                    kompaktPreviewMode = KompaktPreviewMode.OFF,
                    storageSummary = "12 MB",
                    coldStartMs = 120L,
                    onBack = {},
                    onSetKompaktPreviewMode = {},
                    onRefreshStorageStats = {},
                    appliedHorizontalCutoutDp = 24.dp,
                )
            }
        }

        // Expected top bar horizontal padding = 12dp + (36dp - 24dp) = 24dp (not 48dp!)
        val backBounds = composeRule.onNodeWithContentDescription("Back to Settings").getBoundsInRoot()
        assertTrue(
            "Expected Dev Settings back left near 24.dp (subtracting 24dp cutout), was ${backBounds.left}",
            backBounds.left in 22.dp..28.dp,
        )
    }

    @Test
    fun `EInkUiFontPickerScreen subtracts appliedHorizontalCutoutDp on expanded screens`() {
        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.OFF) {
                EInkUiFontPickerScreen(
                    selection = EInkFontSelection(fontId = EInkFontCatalog.DEFAULT_UI_FONT_ID),
                    userFonts = emptyList(),
                    onSelect = {},
                    onBack = {},
                    appliedHorizontalCutoutDp = 24.dp,
                )
            }
        }

        // Expected header horizontal padding = 12dp + (36dp - 24dp) = 24dp (not 48dp!)
        val backBounds = composeRule.onNodeWithContentDescription("Back").getBoundsInRoot()
        assertTrue(
            "Expected UI Font back left near 24.dp (subtracting 24dp cutout), was ${backBounds.left}",
            backBounds.left in 22.dp..28.dp,
        )
    }
}
