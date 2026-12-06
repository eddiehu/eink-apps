package com.epod.eink.ui.components

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.testutil.ComponentActivityTestWatcher
import com.epod.eink.ui.theme.EInkTheme
import com.epod.eink.ui.theme.NightModeSetting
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
class CoreEInkComposeUiTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: RuleChain = RuleChain
        .outerRule(ComponentActivityTestWatcher())
        .around(composeRule)

    @Test
    fun `EInkSettingsScaffold toggles E-Ink mode, confirms sign out, and opens Dev Settings`() {
        var nonEInkMode by mutableStateOf(false)
        var signOutCount = 0
        var devSettingsCount = 0

        composeRule.setContent {
            EInkTheme(nightModeSetting = NightModeSetting.AUTO, nonEInkMode = nonEInkMode) {
                EInkSettingsScaffold(
                    nightModeSetting = NightModeSetting.AUTO,
                    darkAppIcon = false,
                    onBack = {},
                    onSetNightModeSetting = {},
                    onSetDarkAppIcon = {},
                    launcherIconStyle = LauncherIconStyle.WHITE,
                    onSetLauncherIconStyle = {},
                    nonEInkMode = nonEInkMode,
                    onSetNonEInkMode = { nonEInkMode = it },
                    onSetLightColorTheme = {},
                    onSetDarkColorTheme = {},
                    onOpenDevSettings = { devSettingsCount++ },
                    onSignOut = { signOutCount++ },
                    accountSubtitle = "user@epod.dev",
                )
            }
        }

        // In strict E-Ink mode, LIGHT THEME / DARK THEME rows are hidden
        assertTrue(composeRule.onAllNodesWithText("LIGHT THEME").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("DARK THEME").fetchSemanticsNodes().isEmpty())

        // Toggling E-Ink Mode off enables Non-E-Ink mode and reveals Light/Dark theme pickers
        composeRule.onNodeWithContentDescription("E-Ink Mode").performClick()
        composeRule.waitForIdle()
        assertTrue(nonEInkMode)
        composeRule.onNodeWithText("LIGHT THEME").assertIsDisplayed()
        composeRule.onNodeWithText("DARK THEME").assertIsDisplayed()

        // Two-step Sign Out confirmation: No cancels, Yes invokes onSignOut
        composeRule.onNodeWithText("Sign Out").performClick()
        composeRule.onNodeWithText("Sign Out?").assertIsDisplayed()
        composeRule.onNodeWithText("No").performClick()
        assertEquals(0, signOutCount)

        composeRule.onNodeWithText("Sign Out").performClick()
        composeRule.onNodeWithText("Yes").performClick()
        assertEquals(1, signOutCount)

        composeRule.onNodeWithText("Dev Settings").performClick()
        assertEquals(1, devSettingsCount)
    }

    @Test
    fun `EInkDevSettingsScreen refreshes stats, clears cache, and changes preview mode`() {
        var previewMode by mutableStateOf(KompaktPreviewMode.OFF)
        var refreshCount = 0
        var clearCacheCount = 0
        var backCount = 0

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkDevSettingsScreen(
                    kompaktPreviewMode = previewMode,
                    storageSummary = "12.4 MB cached",
                    coldStartMs = 140L,
                    onBack = { backCount++ },
                    onSetKompaktPreviewMode = { previewMode = it },
                    onRefreshStorageStats = { refreshCount++ },
                    onClearUnpinnedCache = { clearCacheCount++ },
                )
            }
        }

        composeRule.waitForIdle()
        assertTrue(refreshCount >= 1)
        composeRule.onNodeWithText("12.4 MB cached").assertIsDisplayed()

        composeRule.onNodeWithText("Clear Unpinned Cache").performClick()
        assertEquals(1, clearCacheCount)

        composeRule.onNodeWithText("Refresh").performClick()
        composeRule.waitForIdle()
        assertTrue(refreshCount >= 2)

        // Open SMALL SCREEN PREVIEW picker and select Fit 3:5
        composeRule.onNodeWithContentDescription("SMALL SCREEN PREVIEW (480\u00D7800): Off").performClick()
        composeRule.onNodeWithText("Fit 3:5").performClick()
        assertEquals(KompaktPreviewMode.FIT_SCREEN, previewMode)

        composeRule.onNodeWithContentDescription("Back to Settings").performClick()
        assertEquals(1, backCount)
    }

    @Test
    fun `EInkDropdown opens modal picker, pages through options, and updates selection`() {
        val options = listOf("Alpha", "Beta", "Gamma", "Delta", "Epsilon", "Zeta", "Eta")
        var selected by mutableStateOf("Alpha")

        composeRule.setContent {
            EInkTheme(nightMode = false) {
                EInkPickerHost {
                    Column(modifier = Modifier.fillMaxSize()) {
                        EInkDropdownSettingRow(
                            pickerId = "sample_picker",
                            title = "SAMPLE PICKER",
                            pickerTitle = "SAMPLE PICKER",
                            options = options,
                            selectedOption = selected,
                            optionLabel = { it },
                            onSelectOption = { selected = it },
                            pageSize = 5,
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithContentDescription("SAMPLE PICKER: Alpha").performClick()
        composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
        composeRule.onNodeWithText("Next").performClick()
        composeRule.onNodeWithText("2 / 2").assertIsDisplayed()

        composeRule.onNodeWithText("Zeta").performClick()
        assertEquals("Zeta", selected)
        assertTrue(composeRule.onAllNodesWithText("2 / 2").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `EInkTextField accepts input and EInkPasswordFieldRow toggles password masking`() {
        lateinit var emailText: () -> String
        lateinit var passwordText: () -> String
        var submitted = 0

        composeRule.setContent {
            val emailState = rememberTextFieldState()
            val passwordState = rememberTextFieldState()
            emailText = { emailState.text.toString() }
            passwordText = { passwordState.text.toString() }

            EInkTheme(nightMode = false) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    EInkTextField(
                        state = emailState,
                        contentDescription = "Email input",
                    )
                    EInkPasswordFieldRow(
                        state = passwordState,
                        contentDescription = "Password input",
                        onSubmit = { submitted++ },
                    )
                }
            }
        }

        composeRule.onNodeWithContentDescription("Email input").performTextInput("reader@epod.dev")
        assertEquals("reader@epod.dev", emailText())

        val passwordNode = composeRule.onNodeWithContentDescription("Password input")
        assertTrue(SemanticsProperties.Password in passwordNode.fetchSemanticsNode().config)
        passwordNode.performTextInput("s3cret")
        assertEquals("s3cret", passwordText())

        // Toggling Show password removes Password semantics and switches button to Hide password
        composeRule.onNodeWithContentDescription("Show password").performClick()
        assertFalse(
            SemanticsProperties.Password in
                composeRule.onNodeWithContentDescription("Password input").fetchSemanticsNode().config,
        )
        composeRule.onNodeWithContentDescription("Hide password").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Password input").performImeAction()
        assertEquals(1, submitted)
    }
}
