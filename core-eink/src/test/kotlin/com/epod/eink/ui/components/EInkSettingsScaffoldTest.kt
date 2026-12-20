package com.epod.eink.ui.components

import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.theme.NightModeSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EInkSettingsScaffoldTest {

    @Test
    fun `computeSettingsVerticalRhythm clamps spacing on tall phones and tight viewports`() {
        val tallPhone = computeSettingsVerticalRhythm(availableHeightDp = 820f)
        assertEquals(12f, tallPhone.verticalPaddingDp, 0.001f)
        assertEquals(SETTINGS_MAX_SECTION_SPACING_DP, tallPhone.sectionSpacingDp, 0.001f)

        val kompaktDefault = computeSettingsVerticalRhythm(availableHeightDp = 413f)
        assertEquals(8f, kompaktDefault.verticalPaddingDp, 0.001f)
        assertTrue(
            kompaktDefault.sectionSpacingDp in SETTINGS_MIN_SECTION_SPACING_DP..SETTINGS_MAX_SECTION_SPACING_DP,
        )

        val largeFont = computeSettingsVerticalRhythm(availableHeightDp = 413f, fontScale = 1.8f)
        assertEquals(SETTINGS_MIN_SECTION_SPACING_DP, largeFont.sectionSpacingDp, 0.001f)

        val nonFiniteFallback = computeSettingsVerticalRhythm(availableHeightDp = Float.NaN, fontScale = Float.NaN)
        assertEquals(12f, nonFiniteFallback.verticalPaddingDp, 0.001f)
        assertEquals(SETTINGS_MAX_SECTION_SPACING_DP, nonFiniteFallback.sectionSpacingDp, 0.001f)
    }

    @Test
    fun `computeSettingsVerticalRhythm supports custom content height and gap counts`() {
        val readerTight = computeSettingsVerticalRhythm(
            availableHeightDp = 385f,
            fontScale = 1f,
            estimatedContentHeightDp = 316f,
            gapCount = 5,
        )
        assertEquals(8f, readerTight.verticalPaddingDp, 0.001f)
        assertEquals(10.6f, readerTight.sectionSpacingDp, 0.01f)
    }

    @Test
    fun `formatPerformanceSummary formats cold start, RAM, and CPU cleanly`() {
        assertEquals(
            "Startup: 142 ms · RAM: 38.4 MB PSS · CPU: 0.84s",
            formatPerformanceSummary(coldStartMs = 142L, totalPssMb = 38.42f, cpuTimeMs = 840L),
        )
        assertEquals(
            "Startup: — · RAM: 24.0 MB PSS · CPU: 0.12s",
            formatPerformanceSummary(coldStartMs = null, totalPssMb = 24.0f, cpuTimeMs = 120L),
        )
        assertEquals(
            "Startup: — · RAM: 0.0 MB PSS · CPU: 0.00s",
            formatPerformanceSummary(coldStartMs = -5L, totalPssMb = -1f, cpuTimeMs = -10L),
        )
    }

    @Test
    fun `computePagerBarReserveDp scales with large fontScale`() {
        assertEquals(EINK_PAGER_BAR_RESERVE_DP, computePagerBarReserveDp(1.0f), 0.001f)
        assertEquals(EINK_PAGER_BAR_RESERVE_DP, computePagerBarReserveDp(Float.NaN), 0.001f)
        assertEquals(60f, computePagerBarReserveDp(2.0f), 0.001f)
    }

    @Test
    fun `computeVisibleNonEInkThemeRows counts visible theme dropdowns across modes`() {
        assertEquals(32f, SETTINGS_NON_EINK_THEME_ROW_HEIGHT_DP, 0.001f)
        assertEquals(0, computeVisibleNonEInkThemeRows(nonEInkMode = null, nightModeSetting = NightModeSetting.AUTO))
        assertEquals(0, computeVisibleNonEInkThemeRows(nonEInkMode = false, nightModeSetting = NightModeSetting.AUTO))
        assertEquals(2, computeVisibleNonEInkThemeRows(nonEInkMode = true, nightModeSetting = NightModeSetting.AUTO))
        assertEquals(1, computeVisibleNonEInkThemeRows(nonEInkMode = true, nightModeSetting = NightModeSetting.OFF))
        assertEquals(1, computeVisibleNonEInkThemeRows(nonEInkMode = true, nightModeSetting = NightModeSetting.ON))

        assertEquals(
            1,
            computeVisibleNonEInkThemeRows(
                nonEInkMode = true,
                nightModeSetting = NightModeSetting.AUTO,
                hasLightThemeCallback = false,
                hasDarkThemeCallback = true,
            ),
        )
        assertEquals(
            1,
            computeVisibleNonEInkThemeRows(
                nonEInkMode = true,
                nightModeSetting = NightModeSetting.AUTO,
                hasLightThemeCallback = true,
                hasDarkThemeCallback = false,
            ),
        )
        assertEquals(
            0,
            computeVisibleNonEInkThemeRows(
                nonEInkMode = true,
                nightModeSetting = NightModeSetting.AUTO,
                hasLightThemeCallback = false,
                hasDarkThemeCallback = false,
            ),
        )
    }

    @Test
    fun `shouldShowLightThemeSetting and shouldShowDarkThemeSetting follow adaptive rules`() {
        for (mode in listOf(null, false)) {
            for (night in NightModeSetting.entries) {
                assertFalse(shouldShowLightThemeSetting(mode, night))
                assertFalse(shouldShowDarkThemeSetting(mode, night))
            }
        }

        assertTrue(shouldShowLightThemeSetting(true, NightModeSetting.AUTO))
        assertTrue(shouldShowDarkThemeSetting(true, NightModeSetting.AUTO))

        assertTrue(shouldShowLightThemeSetting(true, NightModeSetting.OFF))
        assertFalse(shouldShowDarkThemeSetting(true, NightModeSetting.OFF))

        assertFalse(shouldShowLightThemeSetting(true, NightModeSetting.ON))
        assertTrue(shouldShowDarkThemeSetting(true, NightModeSetting.ON))
    }

    @Test
    fun `shouldShowExpandedAppIconPicker requires nonEInkMode true and style callback`() {
        assertFalse(shouldShowExpandedAppIconPicker(nonEInkMode = null, hasStyleCallback = true))
        assertFalse(shouldShowExpandedAppIconPicker(nonEInkMode = false, hasStyleCallback = true))
        assertFalse(shouldShowExpandedAppIconPicker(nonEInkMode = true, hasStyleCallback = false))
        assertTrue(shouldShowExpandedAppIconPicker(nonEInkMode = true, hasStyleCallback = true))
    }

    @Test
    fun `shouldShowMuditaDisplayModeSetting requires nonEInkMode not true, non-null mode, and callback`() {
        assertTrue(
            shouldShowMuditaDisplayModeSetting(
                nonEInkMode = false,
                muditaDisplayMode = MuditaDisplayMode.CLEAR,
                hasCallback = true,
            ),
        )
        assertTrue(
            shouldShowMuditaDisplayModeSetting(
                nonEInkMode = null,
                muditaDisplayMode = MuditaDisplayMode.CLEAR,
                hasCallback = true,
            ),
        )
        assertFalse(
            shouldShowMuditaDisplayModeSetting(
                nonEInkMode = true,
                muditaDisplayMode = MuditaDisplayMode.CLEAR,
                hasCallback = true,
            ),
        )
        assertFalse(
            shouldShowMuditaDisplayModeSetting(
                nonEInkMode = false,
                muditaDisplayMode = null,
                hasCallback = true,
            ),
        )
        assertFalse(
            shouldShowMuditaDisplayModeSetting(
                nonEInkMode = false,
                muditaDisplayMode = MuditaDisplayMode.CLEAR,
                hasCallback = false,
            ),
        )
    }

    @Test
    fun `default back button content description is Back`() {
        assertEquals("Back", DEFAULT_BACK_BUTTON_CONTENT_DESCRIPTION)
    }

    @Test
    fun `formatAutoDownloadOptionLabel formats compact Wi-Fi and Any labels`() {
        assertEquals("Wi-Fi", formatAutoDownloadOptionLabel(wifiOnly = true))
        assertEquals("Any", formatAutoDownloadOptionLabel(wifiOnly = false))
    }

    @Test
    fun `formatLauncherIconOptionLabel relabels LIGHT and DARK in Non E-Ink mode and preserves E-Ink labels`() {
        assertEquals("White", formatLauncherIconOptionLabel(LauncherIconStyle.LIGHT, nonEInkMode = true))
        assertEquals("Black", formatLauncherIconOptionLabel(LauncherIconStyle.DARK, nonEInkMode = true))
        assertEquals("White", formatLauncherIconOptionLabel(LauncherIconStyle.WHITE, nonEInkMode = true))
        assertEquals("Black", formatLauncherIconOptionLabel(LauncherIconStyle.BLACK, nonEInkMode = true))
        assertEquals("Navy", formatLauncherIconOptionLabel(LauncherIconStyle.NAVY, nonEInkMode = true))
        assertEquals("Red", formatLauncherIconOptionLabel(LauncherIconStyle.RED, nonEInkMode = true))
        assertEquals("Green", formatLauncherIconOptionLabel(LauncherIconStyle.GREEN, nonEInkMode = true))
        assertEquals("Blue", formatLauncherIconOptionLabel(LauncherIconStyle.BLUE, nonEInkMode = true))

        assertEquals("Light", formatLauncherIconOptionLabel(LauncherIconStyle.LIGHT, nonEInkMode = false))
        assertEquals("Dark", formatLauncherIconOptionLabel(LauncherIconStyle.DARK, nonEInkMode = false))
        assertEquals("White", formatLauncherIconOptionLabel(LauncherIconStyle.WHITE, nonEInkMode = false))
        assertEquals("Black", formatLauncherIconOptionLabel(LauncherIconStyle.BLACK, nonEInkMode = false))
    }

    @Test
    fun `non E-Ink icon picker options exclude pure B&W and fit on one 10-slot page`() {
        assertEquals(
            listOf(
                LauncherIconStyle.LIGHT,
                LauncherIconStyle.DARK,
                LauncherIconStyle.BLUE,
                LauncherIconStyle.NAVY,
                LauncherIconStyle.RED,
                LauncherIconStyle.GREEN,
            ),
            NON_EINK_LAUNCHER_ICON_STYLES,
        )
        assertFalse(LauncherIconStyle.WHITE in NON_EINK_LAUNCHER_ICON_STYLES)
        assertFalse(LauncherIconStyle.BLACK in NON_EINK_LAUNCHER_ICON_STYLES)
        assertEquals(1, computePickerPageCount(NON_EINK_LAUNCHER_ICON_STYLES.size, pageSize = 10))
    }

    @Test
    fun `resolveSettingsAccountSectionSpec preserves inline sign out when onOpenAccounts is null`() {
        val inline = resolveSettingsAccountSectionSpec(
            onOpenAccounts = null,
            accountsButtonLabel = "Accounts (2)",
            accountSubtitle = "user@example.com",
        )
        assertEquals(SettingsAccountSectionMode.INLINE_SIGN_OUT, inline.mode)
        assertEquals("ACCOUNT", inline.sectionTitle)
        assertEquals("Sign Out", inline.buttonLabel)
        assertEquals("user@example.com", inline.subtitle)

        val inlineBlankSubtitle = resolveSettingsAccountSectionSpec(
            onOpenAccounts = null,
            accountsButtonLabel = "Accounts",
            accountSubtitle = "   ",
        )
        assertEquals(null, inlineBlankSubtitle.subtitle)
    }

    @Test
    fun `resolveSettingsAccountSectionSpec switches to ACCOUNTS navigation when onOpenAccounts is set`() {
        val nav = resolveSettingsAccountSectionSpec(
            onOpenAccounts = {},
            accountsButtonLabel = "Accounts (3)",
            accountSubtitle = null,
        )
        assertEquals(SettingsAccountSectionMode.ACCOUNTS_NAV, nav.mode)
        assertEquals("ACCOUNTS", nav.sectionTitle)
        assertEquals("Accounts (3)", nav.buttonLabel)
        assertEquals(null, nav.subtitle)

        val navBlankLabelWithSubtitle = resolveSettingsAccountSectionSpec(
            onOpenAccounts = {},
            accountsButtonLabel = " ",
            accountSubtitle = "user@example.com",
        )
        assertEquals("Accounts", navBlankLabelWithSubtitle.buttonLabel)
        assertEquals("user@example.com", navBlankLabelWithSubtitle.subtitle)
    }

    @Test
    fun `resolveAccountsNavigationValue extracts count or defaults to None`() {
        assertEquals("2", resolveAccountsNavigationValue(accountsSummary = null, accountsButtonLabel = "Accounts (2)"))
        assertEquals("12", resolveAccountsNavigationValue(accountsSummary = null, accountsButtonLabel = "Accounts (12)"))
        assertEquals("None", resolveAccountsNavigationValue(accountsSummary = null, accountsButtonLabel = "Accounts"))
        assertEquals("None", resolveAccountsNavigationValue(accountsSummary = null, accountsButtonLabel = "   "))
        assertEquals("Connected", resolveAccountsNavigationValue(accountsSummary = "Connected", accountsButtonLabel = "Accounts (2)"))
    }

    @Test
    fun `formatAppearanceSummary reflects E-Ink and Non-E-Ink modes accurately`() {
        assertEquals("Auto", formatAppearanceSummary(NightModeSetting.AUTO, nonEInkMode = false))
        assertEquals("Off", formatAppearanceSummary(NightModeSetting.OFF, nonEInkMode = false))
        assertEquals("On", formatAppearanceSummary(NightModeSetting.ON, nonEInkMode = false))

        assertEquals(
            "Auto \u00B7 Sepia",
            formatAppearanceSummary(
                nightModeSetting = NightModeSetting.AUTO,
                nonEInkMode = true,
                lightColorTheme = com.epod.eink.ui.theme.LightColorTheme.SEPIA,
                darkColorTheme = com.epod.eink.ui.theme.DarkColorTheme.NAVY,
                isSystemInDarkTheme = false,
            ),
        )
        assertEquals(
            "Auto \u00B7 Dark",
            formatAppearanceSummary(
                nightModeSetting = NightModeSetting.AUTO,
                nonEInkMode = true,
                lightColorTheme = com.epod.eink.ui.theme.LightColorTheme.WHITE,
                darkColorTheme = com.epod.eink.ui.theme.DarkColorTheme.DARK_GRAY,
                isSystemInDarkTheme = true,
            ),
        )
        assertEquals(
            "Sepia",
            formatAppearanceSummary(
                nightModeSetting = NightModeSetting.OFF,
                nonEInkMode = true,
                lightColorTheme = com.epod.eink.ui.theme.LightColorTheme.SEPIA,
            ),
        )
        assertEquals(
            "Navy",
            formatAppearanceSummary(
                nightModeSetting = NightModeSetting.ON,
                nonEInkMode = true,
                darkColorTheme = com.epod.eink.ui.theme.DarkColorTheme.NAVY,
            ),
        )
    }
}
