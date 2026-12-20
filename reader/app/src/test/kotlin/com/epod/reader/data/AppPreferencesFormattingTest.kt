package com.epod.reader.data

import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.CutoutOverlayMode
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontCategory
import com.epod.eink.ui.font.EInkFontFamily
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontSource
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.MarginPreset
import com.epod.reader.engine.PublisherStyleOptions
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFooterMetricMode
import com.epod.reader.engine.ReaderFormatting
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class AppPreferencesFormattingTest {

    @Test
    fun freshInstall_usesBucketDefaultsAndGlobalFontFamily() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(ReaderFontFamily.SERIF, prefs.fontFamilyFlow.value)
        for (bucket in DisplayConfigBucket.entries) {
            assertEquals(
                ReaderFormatting.defaultsFor(bucket, ReaderFontFamily.SERIF),
                prefs.formattingFor(bucket),
            )
        }
        assertFalse(prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).dualPane)
        assertFalse(prefs.formattingFor(DisplayConfigBucket.COMPACT_LANDSCAPE).dualPane)
        assertFalse(prefs.formattingFor(DisplayConfigBucket.EXPANDED_PORTRAIT).dualPane)
        assertTrue(prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).dualPane)
    }

    @Test
    fun perBucketSettingsPersistIndependently_andFontFamilyIsGlobal() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        prefs.setFontFamily(ReaderFontFamily.MONO)
        prefs.setFontSizeSp(DisplayConfigBucket.COMPACT_PORTRAIT, 22)
        prefs.setLineHeightMultiplier(DisplayConfigBucket.COMPACT_PORTRAIT, 1.55f) // normalizes to 1.6f
        prefs.setHorizontalMarginDp(DisplayConfigBucket.COMPACT_PORTRAIT, 24)
        prefs.setVerticalMarginDp(DisplayConfigBucket.COMPACT_PORTRAIT, 16)
        prefs.setJustified(DisplayConfigBucket.COMPACT_PORTRAIT, true)
        prefs.setDualPane(DisplayConfigBucket.COMPACT_PORTRAIT, true) // forced false on non-expanded-landscape

        prefs.setFontSizeSp(DisplayConfigBucket.EXPANDED_LANDSCAPE, 19)
        prefs.setHorizontalMarginDp(DisplayConfigBucket.EXPANDED_LANDSCAPE, 64)
        prefs.setVerticalMarginDp(DisplayConfigBucket.EXPANDED_LANDSCAPE, 32)
        prefs.setDualPane(DisplayConfigBucket.EXPANDED_LANDSCAPE, false)

        // Reload from same SharedPreferences backing store
        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(ReaderFontFamily.MONO, reloaded.fontFamilyFlow.value)

        val compact = reloaded.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT)
        assertEquals(ReaderFontFamily.MONO, compact.fontFamily)
        assertEquals(22, compact.fontSizeSp)
        assertEquals(1.6f, compact.lineHeightMultiplier, 0.0001f)
        assertEquals(24, compact.horizontalMarginDp)
        assertEquals(16, compact.verticalMarginDp)
        assertTrue(compact.justified)
        assertFalse(compact.dualPane)

        val expandedLand = reloaded.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE)
        assertEquals(ReaderFontFamily.MONO, expandedLand.fontFamily)
        assertEquals(19, expandedLand.fontSizeSp)
        assertEquals(64, expandedLand.horizontalMarginDp)
        assertEquals(32, expandedLand.verticalMarginDp)
        assertFalse(expandedLand.dualPane)

        // Untouched bucket keeps its defaults with global fontFamily
        val expandedPort = reloaded.formattingFor(DisplayConfigBucket.EXPANDED_PORTRAIT)
        assertEquals(
            ReaderFormatting.defaultsFor(DisplayConfigBucket.EXPANDED_PORTRAIT, ReaderFontFamily.MONO),
            expandedPort,
        )
    }

    @Test
    fun legacyFormattingKeys_migrateIntoCompactPortraitOnly() {
        val rawPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putString("font_family", ReaderFontFamily.SANS.name)
                .putInt("font_size_sp", 20)
                .putFloat("line_height_multiplier", 1.5f)
                .putString("margin_preset", MarginPreset.LARGE.name)
                .putBoolean("justified", true)
                .apply()
        }
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        val compact = prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT)
        assertEquals(ReaderFontFamily.SANS, compact.fontFamily)
        assertEquals(20, compact.fontSizeSp)
        assertEquals(1.5f, compact.lineHeightMultiplier, 0.0001f)
        assertEquals(MarginPreset.LARGE.horizontalDp, compact.horizontalMarginDp)
        assertEquals(MarginPreset.LARGE.verticalDp, compact.verticalMarginDp)
        assertTrue(compact.justified)
        assertFalse(compact.dualPane)

        // Other buckets start from defaultsFor(bucket, globalFontFamily)
        assertEquals(
            ReaderFormatting.defaultsFor(DisplayConfigBucket.COMPACT_LANDSCAPE, ReaderFontFamily.SANS),
            prefs.formattingFor(DisplayConfigBucket.COMPACT_LANDSCAPE),
        )
        assertEquals(
            ReaderFormatting.defaultsFor(DisplayConfigBucket.EXPANDED_PORTRAIT, ReaderFontFamily.SANS),
            prefs.formattingFor(DisplayConfigBucket.EXPANDED_PORTRAIT),
        )
        assertEquals(
            ReaderFormatting.defaultsFor(DisplayConfigBucket.EXPANDED_LANDSCAPE, ReaderFontFamily.SANS),
            prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE),
        )

        // Subsequent edits to COMPACT_PORTRAIT persist and are not overwritten by legacy keys on reload
        prefs.setHorizontalMarginDp(DisplayConfigBucket.COMPACT_PORTRAIT, 12)
        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(12, reloaded.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).horizontalMarginDp)
    }

    @Test
    fun legacyFontFamilyOnly_appliesGlobalFontFamilyWithoutTriggeringCompactPortraitMigration() {
        val rawPrefs = EphemeralMemorySharedPreferences().apply {
            edit().putString("font_family", ReaderFontFamily.MONO.name).apply()
        }
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(ReaderFontFamily.MONO, prefs.fontFamilyFlow.value)
        for (bucket in DisplayConfigBucket.entries) {
            assertEquals(
                ReaderFormatting.defaultsFor(bucket, ReaderFontFamily.MONO),
                prefs.formattingFor(bucket),
            )
        }
        assertFalse(rawPrefs.contains("fmt_compact_portrait_font_size_sp"))
    }

    @Test
    fun legacyNaNAndOutOfRangeValues_clampAndNormalizeSafely() {
        val highRawPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putInt("font_size_sp", 99)
                .putFloat("line_height_multiplier", Float.NaN)
                .putString("margin_preset", "UNKNOWN")
                .apply()
        }
        val highPrefs = SharedPrefsAppPreferences(highRawPrefs)
        val highCompact = highPrefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT)
        assertEquals(ReaderFormatting.MAX_FONT_SIZE_SP, highCompact.fontSizeSp)
        assertEquals(ReaderFormatting.DEFAULT_LINE_HEIGHT, highCompact.lineHeightMultiplier, 0.0001f)
        assertEquals(MarginPreset.SMALL.horizontalDp, highCompact.horizontalMarginDp)
        assertEquals(MarginPreset.SMALL.verticalDp, highCompact.verticalMarginDp)

        val lowRawPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putInt("font_size_sp", 2)
                .putFloat("line_height_multiplier", 5.0f)
                .apply()
        }
        val lowPrefs = SharedPrefsAppPreferences(lowRawPrefs)
        val lowCompact = lowPrefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT)
        assertEquals(ReaderFormatting.MIN_FONT_SIZE_SP, lowCompact.fontSizeSp)
        assertEquals(ReaderFormatting.MAX_LINE_HEIGHT, lowCompact.lineHeightMultiplier, 0.0001f)

        val subMinRawPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putFloat("line_height_multiplier", 0.4f)
                .apply()
        }
        val subMinPrefs = SharedPrefsAppPreferences(subMinRawPrefs)
        val subMinCompact = subMinPrefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT)
        assertEquals(ReaderFormatting.MIN_LINE_HEIGHT, subMinCompact.lineHeightMultiplier, 0.0001f)
        assertEquals(0.7f, subMinCompact.lineHeightMultiplier, 0.0001f)

        for (target in listOf(0.7f, 0.8f, 0.9f)) {
            subMinPrefs.setLineHeightMultiplier(DisplayConfigBucket.COMPACT_PORTRAIT, target)
            assertEquals(
                target,
                subMinPrefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).lineHeightMultiplier,
                0.0001f,
            )
        }
    }

    @Test
    fun persistedDualPaneTrueOnNonExpandedLandscapeBuckets_isForcedFalse() {
        val rawPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putBoolean("fmt_compact_portrait_dual_pane", true)
                .putBoolean("fmt_compact_landscape_dual_pane", true)
                .putBoolean("fmt_expanded_portrait_dual_pane", true)
                .putBoolean("fmt_expanded_landscape_dual_pane", true)
                .apply()
        }
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertFalse(prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).dualPane)
        assertFalse(prefs.formattingFor(DisplayConfigBucket.COMPACT_LANDSCAPE).dualPane)
        assertFalse(prefs.formattingFor(DisplayConfigBucket.EXPANDED_PORTRAIT).dualPane)
        assertTrue(prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).dualPane)
    }

    @Test
    fun readingCharsPerMinute_sharesLaterPaceWithFeedAndKeepsBooksSeparate() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        for (tab in HomeTabKey.entries) {
            assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(tab), 0.001f)
            assertEquals(
                ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
                prefs.readingCharsPerMinuteByTabFlow.value[tab] ?: -1f,
                0.001f,
            )
        }

        // Feed writes are ignored and never mutate Later or Books
        prefs.setReadingCharsPerMinute(HomeTabKey.FEED, 2_250f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)
        assertFalse(rawPrefs.contains("reading_chars_per_minute"))
        assertFalse(rawPrefs.contains("reading_chars_per_minute_feed"))

        // Later updates propagate to Feed while keeping Books independent
        prefs.setReadingCharsPerMinute(HomeTabKey.LATER, 980f)
        assertEquals(980f, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(980f, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(980f, prefs.readingCharsPerMinuteByTabFlow.value[HomeTabKey.FEED] ?: -1f, 0.001f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)

        prefs.setReadingCharsPerMinute(HomeTabKey.BOOKS, 1_540f)

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(980f, reloaded.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(980f, reloaded.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(1_540f, reloaded.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)
    }

    @Test
    fun readingCharsPerMinute_fallsBackToLegacyKeyIgnoresStaleFeedKeyAndAllowsLaterOrBooksOverrides() {
        val staleOnlyFeedPrefs = SharedPrefsAppPreferences(
            EphemeralMemorySharedPreferences().apply {
                edit().putFloat("reading_chars_per_minute_feed", 3_100f).apply()
            },
        )
        assertEquals(
            ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
            staleOnlyFeedPrefs.readingCharsPerMinute(HomeTabKey.FEED),
            0.001f,
        )
        assertEquals(
            ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
            staleOnlyFeedPrefs.readingCharsPerMinute(HomeTabKey.LATER),
            0.001f,
        )

        val rawPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putFloat("reading_chars_per_minute", 1_650f)
                .putFloat("reading_chars_per_minute_feed", 3_100f)
                .apply()
        }
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(1_650f, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(1_650f, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(1_650f, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)

        // Updating FEED is a no-op; updating LATER propagates to FEED while preserving BOOKS legacy fallback
        prefs.setReadingCharsPerMinute(HomeTabKey.FEED, 2_900f)
        prefs.setReadingCharsPerMinute(HomeTabKey.LATER, 2_400f)
        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(2_400f, reloaded.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(2_400f, reloaded.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(1_650f, reloaded.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)
        assertEquals(1_650f, rawPrefs.getFloat("reading_chars_per_minute", -1f), 0.001f)
    }

    @Test
    fun readingCharsPerMinute_sanitizesNonFiniteAndClampsOutOfRangeValues() {
        val nonFiniteLegacy = EphemeralMemorySharedPreferences().apply {
            edit()
                .putFloat("reading_chars_per_minute", Float.NaN)
                .putFloat("reading_chars_per_minute_feed", Float.POSITIVE_INFINITY)
                .putFloat("reading_chars_per_minute_later", 50f)
                .putFloat("reading_chars_per_minute_books", 99_999f)
                .apply()
        }
        val prefs = SharedPrefsAppPreferences(nonFiniteLegacy)
        assertEquals(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(ReadingPaceTracker.MAX_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)

        val outOfRangeLegacy = SharedPrefsAppPreferences(
            EphemeralMemorySharedPreferences().apply {
                edit().putFloat("reading_chars_per_minute", 10_000f).apply()
            },
        )
        assertEquals(ReadingPaceTracker.MAX_CHARS_PER_MINUTE, outOfRangeLegacy.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(ReadingPaceTracker.MAX_CHARS_PER_MINUTE, outOfRangeLegacy.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)

        prefs.setReadingCharsPerMinute(HomeTabKey.LATER, Float.NEGATIVE_INFINITY)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        prefs.setReadingCharsPerMinute(HomeTabKey.LATER, 100f)
        assertEquals(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        prefs.setReadingCharsPerMinute(HomeTabKey.BOOKS, 10_000f)
        assertEquals(ReadingPaceTracker.MAX_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)
    }

    @Test
    fun colorThemes_defaultPersistReloadAndSurviveResetSyncState() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(LightColorTheme.WHITE, prefs.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.BLACK, prefs.darkColorThemeFlow.value)

        prefs.setLightColorTheme(LightColorTheme.SEPIA)
        prefs.setDarkColorTheme(DarkColorTheme.NAVY)
        assertEquals(LightColorTheme.SEPIA, prefs.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, prefs.darkColorThemeFlow.value)

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(LightColorTheme.SEPIA, reloaded.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, reloaded.darkColorThemeFlow.value)

        reloaded.resetSyncState()
        assertEquals(LightColorTheme.SEPIA, reloaded.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, reloaded.darkColorThemeFlow.value)
        assertEquals(LightColorTheme.SEPIA, SharedPrefsAppPreferences(rawPrefs).lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, SharedPrefsAppPreferences(rawPrefs).darkColorThemeFlow.value)
    }

    @Test
    fun launcherIconStyle_migratesLegacyDarkBoolPersistsAndSurvivesResetSyncState() {
        val legacyTruePrefs = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(LauncherIconStyle.LEGACY_BOOL_PREF_KEY, true).commit()
        }
        val migrated = SharedPrefsAppPreferences(legacyTruePrefs)
        assertEquals(LauncherIconStyle.BLACK, migrated.launcherIconStyleFlow.value)
        assertTrue(migrated.darkAppIconFlow.value)

        val callbackStyles = mutableListOf<LauncherIconStyle>()
        val prefs = SharedPrefsAppPreferences(legacyTruePrefs) { style -> callbackStyles += style }
        prefs.setLauncherIconStyle(LauncherIconStyle.NAVY)
        assertEquals(listOf(LauncherIconStyle.NAVY), callbackStyles)
        assertEquals(LauncherIconStyle.NAVY, prefs.launcherIconStyleFlow.value)
        assertFalse(prefs.darkAppIconFlow.value)
        assertFalse(legacyTruePrefs.contains(LauncherIconStyle.LEGACY_BOOL_PREF_KEY))

        val reloaded = SharedPrefsAppPreferences(legacyTruePrefs)
        assertEquals(LauncherIconStyle.NAVY, reloaded.launcherIconStyleFlow.value)

        reloaded.resetSyncState()
        assertEquals(LauncherIconStyle.NAVY, reloaded.launcherIconStyleFlow.value)
        assertEquals(LauncherIconStyle.NAVY, SharedPrefsAppPreferences(legacyTruePrefs).launcherIconStyleFlow.value)

        for (accentStyle in listOf(
            LauncherIconStyle.RED,
            LauncherIconStyle.GREEN,
            LauncherIconStyle.BLUE,
            LauncherIconStyle.DARK,
        )) {
            reloaded.setLauncherIconStyle(accentStyle)
            assertEquals(accentStyle, SharedPrefsAppPreferences(legacyTruePrefs).launcherIconStyleFlow.value)
        }
    }

    @Test
    fun uiFontAndPerTabReadingFonts_persistIndependentlyMigrateLegacyAndResolveFallback() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(EInkFontSelection("lato", EInkFontWeight.REGULAR), prefs.uiFontSelectionFlow.value)
        for (tab in HomeTabKey.entries) {
            assertEquals(EInkFontSelection("literata", EInkFontWeight.REGULAR), prefs.readingFontSelectionFor(tab))
        }

        prefs.setUiFontSelection(EInkFontSelection("jost", EInkFontWeight.MEDIUM))
        prefs.setReadingFontSelection(HomeTabKey.FEED, EInkFontSelection("jost", EInkFontWeight.MEDIUM))
        prefs.setReadingFontSelection(HomeTabKey.LATER, EInkFontSelection("literata", EInkFontWeight.MEDIUM))
        prefs.setReadingFontSelection(HomeTabKey.BOOKS, EInkFontSelection("hack", EInkFontWeight.REGULAR))

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(EInkFontSelection("jost", EInkFontWeight.MEDIUM), reloaded.uiFontSelectionFlow.value)
        assertEquals(
            EInkFontSelection("jost", EInkFontWeight.MEDIUM),
            reloaded.readingFontSelectionFor(HomeTabKey.FEED),
        )
        assertEquals(
            EInkFontSelection("literata", EInkFontWeight.MEDIUM),
            reloaded.readingFontSelectionFor(HomeTabKey.LATER),
        )
        assertEquals(
            EInkFontSelection("hack", EInkFontWeight.REGULAR),
            reloaded.readingFontSelectionFor(HomeTabKey.BOOKS),
        )

        // Non-supportsMedium font ("pt_serif") clamps MEDIUM to REGULAR; missing user font falls back to literata
        reloaded.setReadingFontSelection(HomeTabKey.LATER, EInkFontSelection("pt_serif", EInkFontWeight.MEDIUM))
        val clampedLater = reloaded.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT, HomeTabKey.LATER)
        assertEquals("pt_serif", clampedLater.fontId)
        assertEquals(EInkFontWeight.REGULAR, clampedLater.fontWeight)

        val userFont = EInkFontFamily(
            id = "user_custom_book",
            displayName = "Custom Book",
            category = EInkFontCategory.SERIF,
            isUserFont = true,
            supportsMedium = true,
            source = EInkFontSource.CustomFiles(File("cb.ttf"), supportsMedium = true),
        )
        reloaded.setReadingFontSelection(HomeTabKey.BOOKS, EInkFontSelection("user_custom_book", EInkFontWeight.MEDIUM))
        val resolvedUserBook = reloaded.formattingFor(
            bucket = DisplayConfigBucket.COMPACT_PORTRAIT,
            tabKey = HomeTabKey.BOOKS,
            customFontGeneration = 3L,
            userFonts = listOf(userFont),
        )
        assertEquals("user_custom_book", resolvedUserBook.fontId)
        assertEquals(EInkFontWeight.MEDIUM, resolvedUserBook.fontWeight)
        assertEquals(3L, resolvedUserBook.customFontGeneration)

        val fallbackBook = reloaded.formattingFor(
            bucket = DisplayConfigBucket.COMPACT_PORTRAIT,
            tabKey = HomeTabKey.BOOKS,
            customFontGeneration = 4L,
            userFonts = emptyList(),
        )
        assertEquals("literata", fallbackBook.fontId)
        assertEquals(EInkFontWeight.MEDIUM, fallbackBook.fontWeight)

        // Removed bundled font ID falls back cleanly to Literata
        reloaded.setReadingFontSelection(HomeTabKey.FEED, EInkFontSelection("alegreya", EInkFontWeight.MEDIUM))
        val removedFallbackFeed = reloaded.formattingFor(
            bucket = DisplayConfigBucket.COMPACT_PORTRAIT,
            tabKey = HomeTabKey.FEED,
        )
        assertEquals("literata", removedFallbackFeed.fontId)
        assertEquals(EInkFontWeight.MEDIUM, removedFallbackFeed.fontWeight)

        // SEMIBOLD persists across reload, clamps for unsupported fonts, and renders in formatting summary
        reloaded.setReadingFontSelection(HomeTabKey.FEED, EInkFontSelection("bitter", EInkFontWeight.SEMIBOLD))
        reloaded.setReadingFontSelection(HomeTabKey.BOOKS, EInkFontSelection("system_sans", EInkFontWeight.SEMIBOLD))
        val semiReloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(EInkFontSelection("bitter", EInkFontWeight.SEMIBOLD), semiReloaded.readingFontSelectionFor(HomeTabKey.FEED))
        assertEquals(
            EInkFontWeight.SEMIBOLD,
            semiReloaded.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT, HomeTabKey.FEED).fontWeight,
        )
        assertEquals(
            "Bitter · Semi",
            com.epod.eink.ui.font.formatFontSelectionSummary(
                selection = semiReloaded.readingFontSelectionFor(HomeTabKey.FEED),
                fallbackId = com.epod.eink.ui.font.EInkFontCatalog.DEFAULT_READING_FONT_ID,
            ),
        )
        assertEquals(
            EInkFontWeight.MEDIUM,
            semiReloaded.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT, HomeTabKey.BOOKS).fontWeight,
        )
        semiReloaded.setReadingFontSelection(HomeTabKey.LATER, EInkFontSelection("pt_serif", EInkFontWeight.SEMIBOLD))
        assertEquals(
            EInkFontWeight.REGULAR,
            semiReloaded.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT, HomeTabKey.LATER).fontWeight,
        )

        // Legacy font_family migrates into reading tabs without affecting UI font
        val legacyPrefs = EphemeralMemorySharedPreferences().apply {
            edit().putString("font_family", ReaderFontFamily.SANS.name).apply()
        }
        val migrated = SharedPrefsAppPreferences(legacyPrefs)
        assertEquals(EInkFontSelection("lato", EInkFontWeight.REGULAR), migrated.uiFontSelectionFlow.value)
        assertEquals(EInkFontSelection("lato", EInkFontWeight.REGULAR), migrated.readingFontSelectionFor(HomeTabKey.FEED))
        assertEquals(EInkFontSelection("lato", EInkFontWeight.REGULAR), migrated.readingFontSelectionFor(HomeTabKey.LATER))
        assertEquals(EInkFontSelection("lato", EInkFontWeight.REGULAR), migrated.readingFontSelectionFor(HomeTabKey.BOOKS))
    }

    @Test
    fun uiFontScalePercent_defaultsNormalizesPersistsAndSurvivesResetSyncState() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(EInkUiFontScale.DEFAULT_PERCENT, prefs.uiFontScalePercentFlow.value)

        prefs.setUiFontScalePercent(122)
        assertEquals(120, prefs.uiFontScalePercentFlow.value)

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(120, reloaded.uiFontScalePercentFlow.value)

        reloaded.resetSyncState()
        assertEquals(120, reloaded.uiFontScalePercentFlow.value)

        reloaded.setUiFontScalePercent(40)
        assertEquals(EInkUiFontScale.MIN_PERCENT, reloaded.uiFontScalePercentFlow.value)

        reloaded.setUiFontScalePercent(250)
        assertEquals(EInkUiFontScale.MAX_PERCENT, reloaded.uiFontScalePercentFlow.value)
    }

    @Test
    fun booksOrganizationPreferences_defaultPersistReloadAndSurviveResetSyncState() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(BookShelfFilter.ACTIVE, prefs.bookShelfFilterFlow.value)
        assertEquals(BookSortOption.RECENT_ACTIVITY, prefs.bookSortOptionFlow.value)
        assertEquals(BookViewMode.GRID, prefs.bookViewModeFlow.value)
        assertTrue(prefs.bookPinReadingFirstFlow.value)
        assertTrue(prefs.bookStackSeriesFlow.value)

        // Legacy storage keys map cleanly to the 3-shelf model
        assertEquals(BookShelfFilter.ALL, BookShelfFilter.fromStorageKey("ALL"))
        assertEquals(BookShelfFilter.ACTIVE, BookShelfFilter.fromStorageKey("READING"))
        assertEquals(BookShelfFilter.ACTIVE, BookShelfFilter.fromStorageKey("WANT_TO_READ"))
        assertEquals(BookShelfFilter.DONE, BookShelfFilter.fromStorageKey("DONE"))
        assertEquals(BookShelfFilter.ACTIVE, BookShelfFilter.fromStorageKey("unknown"))

        prefs.setBookShelfFilter(BookShelfFilter.ALL)
        prefs.setBookSortOption(BookSortOption.SERIES)
        prefs.setBookViewMode(BookViewMode.LIST)
        prefs.setBookPinReadingFirst(false)
        prefs.setBookStackSeries(false)

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(BookShelfFilter.ALL, reloaded.bookShelfFilterFlow.value)
        assertEquals(BookSortOption.SERIES, reloaded.bookSortOptionFlow.value)
        assertEquals(BookViewMode.LIST, reloaded.bookViewModeFlow.value)
        assertFalse(reloaded.bookPinReadingFirstFlow.value)
        assertFalse(reloaded.bookStackSeriesFlow.value)

        reloaded.resetSyncState()
        assertEquals(BookShelfFilter.ALL, reloaded.bookShelfFilterFlow.value)
        assertEquals(BookSortOption.SERIES, reloaded.bookSortOptionFlow.value)
        assertEquals(BookViewMode.LIST, reloaded.bookViewModeFlow.value)
        assertFalse(reloaded.bookPinReadingFirstFlow.value)
        assertFalse(reloaded.bookStackSeriesFlow.value)
    }

    @Test
    fun manifestAliasesAnd5DensityMipmaps_coverAllLauncherIconStyles() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
            File("reader/app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
        assertNotNull("Could not locate reader AndroidManifest.xml from ${File(".").absolutePath}", manifestFile)

        val resDir = manifestFile!!.parentFile!!.resolve("res")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val aliases = doc.getElementsByTagName("activity-alias")
        val aliasByName = mutableMapOf<String, Element>()
        for (i in 0 until aliases.length) {
            val el = aliases.item(i) as Element
            aliasByName[el.getAttributeNS(androidNs, "name")] = el
        }

        val densities = listOf("mdpi" to 48, "hdpi" to 72, "xhdpi" to 96, "xxhdpi" to 144, "xxxhdpi" to 192)
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        for (style in LauncherIconStyle.entries) {
            val alias = aliasByName[style.aliasClassSuffix]
            assertNotNull("Missing <activity-alias> for ${style.aliasClassSuffix}", alias)
            alias!!
            assertEquals(".MainActivity", alias.getAttributeNS(androidNs, "targetActivity"))
            assertEquals("true", alias.getAttributeNS(androidNs, "exported"))
            assertEquals(style.isDefaultEnabled.toString(), alias.getAttributeNS(androidNs, "enabled"))

            val actions = alias.getElementsByTagName("action")
            val categories = alias.getElementsByTagName("category")
            val hasMain = (0 until actions.length).any {
                (actions.item(it) as Element).getAttributeNS(androidNs, "name") == "android.intent.action.MAIN"
            }
            val hasLauncher = (0 until categories.length).any {
                (categories.item(it) as Element).getAttributeNS(androidNs, "name") == "android.intent.category.LAUNCHER"
            }
            assertTrue("Missing MAIN action on ${style.aliasClassSuffix}", hasMain)
            assertTrue("Missing LAUNCHER category on ${style.aliasClassSuffix}", hasLauncher)

            for (attr in listOf("icon", "roundIcon")) {
                val ref = alias.getAttributeNS(androidNs, attr)
                assertTrue("Expected @mipmap/ $attr on ${style.aliasClassSuffix}, got $ref", ref.startsWith("@mipmap/"))
                val resName = ref.removePrefix("@mipmap/")
                assertTrue(
                    "Missing mipmap-anydpi-v26/$resName.xml for ${style.aliasClassSuffix}",
                    resDir.resolve("mipmap-anydpi-v26/$resName.xml").isFile,
                )
                for ((density, expectedSize) in densities) {
                    val png = resDir.resolve("mipmap-$density/$resName.png")
                    assertTrue("Missing mipmap-$density/$resName.png for ${style.aliasClassSuffix}", png.isFile)
                    val headerBytes = png.inputStream().use { it.readNBytes(24) }
                    assertTrue("Missing PNG IHDR in $png", headerBytes.size == 24)
                    assertTrue("Invalid PNG header in $png", headerBytes.copyOfRange(0, 4).contentEquals(pngMagic))
                    val width = ((headerBytes[16].toInt() and 0xFF) shl 24) or
                        ((headerBytes[17].toInt() and 0xFF) shl 16) or
                        ((headerBytes[18].toInt() and 0xFF) shl 8) or
                        (headerBytes[19].toInt() and 0xFF)
                    val height = ((headerBytes[20].toInt() and 0xFF) shl 24) or
                        ((headerBytes[21].toInt() and 0xFF) shl 16) or
                        ((headerBytes[22].toInt() and 0xFF) shl 8) or
                        (headerBytes[23].toInt() and 0xFF)
                    assertEquals("Unexpected width for $png", expectedSize, width)
                    assertEquals("Unexpected height for $png", expectedSize, height)
                }
            }
        }
    }

    @Test
    fun cutoutOverlayMode_defaultsToOffPersistsAndSurvivesResetSyncState() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(CutoutOverlayMode.OFF, prefs.cutoutOverlayModeFlow.value)

        prefs.setCutoutOverlayMode(CutoutOverlayMode.DEBUG)
        assertEquals(CutoutOverlayMode.DEBUG, prefs.cutoutOverlayModeFlow.value)

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(CutoutOverlayMode.DEBUG, reloaded.cutoutOverlayModeFlow.value)

        reloaded.setCutoutOverlayMode(CutoutOverlayMode.CUTOUT)
        reloaded.resetSyncState()
        assertEquals(CutoutOverlayMode.CUTOUT, reloaded.cutoutOverlayModeFlow.value)
        assertEquals(CutoutOverlayMode.CUTOUT, SharedPrefsAppPreferences(rawPrefs).cutoutOverlayModeFlow.value)
    }

    @Test
    fun muditaDisplayModes_defaultPerTabMigrateLegacyPrefPersistIndependentlyAndSurviveResetSyncState() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(MuditaDisplayMode.CLEAR, prefs.muditaDisplayModeFlow.value)
        prefs.setMuditaKompaktMode(true)
        assertTrue(prefs.muditaKompaktModeFlow.value)
        assertTrue(SharedPrefsAppPreferences(rawPrefs).muditaKompaktModeFlow.value)
        prefs.resetSyncState()
        assertTrue(prefs.muditaKompaktModeFlow.value)
        prefs.setMuditaKompaktMode(false)
        assertFalse(prefs.muditaKompaktModeFlow.value)
        assertFalse(SharedPrefsAppPreferences(rawPrefs).muditaKompaktModeFlow.value)
        for (tab in HomeTabKey.entries) {
            assertEquals(MuditaDisplayMode.READER_DEFAULT, prefs.readerMuditaDisplayModeFor(tab))
            assertEquals(MuditaDisplayMode.QUALITY, prefs.readerMuditaDisplayModesFlow.value[tab])
        }

        for (mode in MuditaDisplayMode.entries) {
            prefs.setMuditaDisplayMode(mode)
            assertEquals(mode, prefs.muditaDisplayModeFlow.value)
            for (tab in HomeTabKey.entries) {
                assertEquals(MuditaDisplayMode.QUALITY, prefs.readerMuditaDisplayModeFor(tab))
            }
            assertEquals(mode, SharedPrefsAppPreferences(rawPrefs).muditaDisplayModeFlow.value)
        }

        prefs.setMuditaDisplayMode(MuditaDisplayMode.SPEED)
        prefs.setReaderMuditaDisplayMode(HomeTabKey.FEED, MuditaDisplayMode.AUTO)
        prefs.setReaderMuditaDisplayMode(HomeTabKey.LATER, MuditaDisplayMode.CONTRAST)
        prefs.setReaderMuditaDisplayMode(HomeTabKey.BOOKS, MuditaDisplayMode.CLEAR)

        assertEquals(MuditaDisplayMode.AUTO, prefs.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CONTRAST, prefs.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.CLEAR, prefs.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))
        assertEquals(MuditaDisplayMode.SPEED, prefs.muditaDisplayModeFlow.value)

        prefs.resetSyncState()
        assertEquals(MuditaDisplayMode.SPEED, prefs.muditaDisplayModeFlow.value)
        assertEquals(MuditaDisplayMode.AUTO, prefs.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CONTRAST, prefs.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.CLEAR, prefs.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(MuditaDisplayMode.SPEED, reloaded.muditaDisplayModeFlow.value)
        assertEquals(MuditaDisplayMode.AUTO, reloaded.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CONTRAST, reloaded.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.CLEAR, reloaded.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))

        // Legacy READER_PREF_KEY migration fallback applies only to tabs without explicit per-tab keys
        val legacyRawPrefs = EphemeralMemorySharedPreferences().apply {
            edit()
                .putString(MuditaDisplayMode.READER_PREF_KEY, MuditaDisplayMode.CONTRAST.storageKey)
                .putString("reader_mudita_display_mode_books", MuditaDisplayMode.SPEED.storageKey)
                .apply()
        }
        val migratedPrefs = SharedPrefsAppPreferences(legacyRawPrefs)
        assertEquals(MuditaDisplayMode.CONTRAST, migratedPrefs.readerMuditaDisplayModeFor(HomeTabKey.FEED))
        assertEquals(MuditaDisplayMode.CONTRAST, migratedPrefs.readerMuditaDisplayModeFor(HomeTabKey.LATER))
        assertEquals(MuditaDisplayMode.SPEED, migratedPrefs.readerMuditaDisplayModeFor(HomeTabKey.BOOKS))
    }

    @Test
    fun lastReadBookId_normalizesPersistsClearsAndResetsOnSyncReset() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertNull(prefs.lastReadBookIdFlow.value)

        prefs.setLastReadBookId("   ")
        assertNull(prefs.lastReadBookIdFlow.value)
        assertFalse(rawPrefs.contains("last_read_book_id"))

        prefs.setLastReadBookId("  book_42 ")
        assertEquals("book_42", prefs.lastReadBookIdFlow.value)
        assertEquals("book_42", rawPrefs.getString("last_read_book_id", null))

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals("book_42", reloaded.lastReadBookIdFlow.value)

        reloaded.setLastReadBookId(null)
        assertNull(reloaded.lastReadBookIdFlow.value)
        assertFalse(rawPrefs.contains("last_read_book_id"))

        reloaded.setLastReadBookId("book_99")
        assertEquals("book_99", reloaded.lastReadBookIdFlow.value)

        reloaded.resetSyncState()
        assertNull(reloaded.lastReadBookIdFlow.value)
        assertFalse(rawPrefs.contains("last_read_book_id"))
        assertNull(SharedPrefsAppPreferences(rawPrefs).lastReadBookIdFlow.value)
    }

    @Test
    fun lastReadLaterArticleId_normalizesPersistsClearsAndResetsOnSyncReset() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertNull(prefs.lastReadLaterArticleIdFlow.value)

        prefs.setLastReadLaterArticleId("   ")
        assertNull(prefs.lastReadLaterArticleIdFlow.value)
        assertFalse(rawPrefs.contains("last_read_later_article_id"))

        prefs.setLastReadLaterArticleId("  later_42 ")
        assertEquals("later_42", prefs.lastReadLaterArticleIdFlow.value)
        assertEquals("later_42", rawPrefs.getString("last_read_later_article_id", null))

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals("later_42", reloaded.lastReadLaterArticleIdFlow.value)

        reloaded.setLastReadLaterArticleId(null)
        assertNull(reloaded.lastReadLaterArticleIdFlow.value)
        assertFalse(rawPrefs.contains("last_read_later_article_id"))

        reloaded.setLastReadLaterArticleId("later_99")
        assertEquals("later_99", reloaded.lastReadLaterArticleIdFlow.value)

        reloaded.resetSyncState()
        assertNull(reloaded.lastReadLaterArticleIdFlow.value)
        assertFalse(rawPrefs.contains("last_read_later_article_id"))
        assertNull(SharedPrefsAppPreferences(rawPrefs).lastReadLaterArticleIdFlow.value)
    }

    @Test
    fun saveAndClearTabSyncState_updateTargetPaginationFlowWithoutReadingSiblingTab() {
        val backing = EphemeralMemorySharedPreferences()
        var feedReads = 0
        var laterReads = 0
        val countingPrefs = object : android.content.SharedPreferences by backing {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == "tab_sync_state_FEED") feedReads++
                if (key == "tab_sync_state_LATER") laterReads++
                return backing.getString(key, defValue)
            }
        }
        val prefs = SharedPrefsAppPreferences(countingPrefs)
        feedReads = 0
        laterReads = 0

        prefs.save(
            com.epod.reader.backends.model.TabSlot.LATER,
            com.epod.reader.backends.model.TabSyncState(
                accountId = "acc_1",
                historyPaginationInitialized = true,
                historyExhausted = false,
            ),
        )
        assertTrue(prefs.canLoadMoreArchiveFlow.value)
        assertEquals(0, feedReads)
        assertEquals(0, laterReads)

        prefs.save(
            com.epod.reader.backends.model.TabSlot.FEED,
            com.epod.reader.backends.model.TabSyncState(
                accountId = "acc_1",
                historyExhausted = true,
            ),
        )
        assertFalse(prefs.canLoadMoreFeedFlow.value)
        assertEquals(0, feedReads)
        assertEquals(0, laterReads)

        prefs.clear(com.epod.reader.backends.model.TabSlot.LATER)
        assertFalse(prefs.canLoadMoreArchiveFlow.value)
        prefs.clear(com.epod.reader.backends.model.TabSlot.FEED)
        assertTrue(prefs.canLoadMoreFeedFlow.value)
        assertEquals(0, feedReads)
        assertEquals(0, laterReads)
    }

    @Test
    fun constructor_defersHeavyMapsAndPaginationReadsUntilAccessedOrWarmed() {
        val backing = EphemeralMemorySharedPreferences()
        var deferredReads = 0
        fun isDeferredKey(key: String?): Boolean {
            if (key == null) return false
            return key.startsWith("formatting_") ||
                key.startsWith("footer_metric_mode") ||
                key.startsWith("reader_pagination_enabled") ||
                key.startsWith("reading_cpm_") ||
                key.startsWith("reading_chars_per_minute") ||
                key.startsWith("reading_font_") ||
                key.startsWith("tab_sync_state_") ||
                key == "font_size_sp" ||
                key == "line_height_multiplier" ||
                key == "horizontal_margin_dp" ||
                key == "vertical_margin_dp" ||
                key == "justified" ||
                key == "dual_pane"
        }
        val countingPrefs = object : android.content.SharedPreferences by backing {
            override fun contains(key: String?): Boolean {
                if (isDeferredKey(key)) deferredReads++
                return backing.contains(key)
            }

            override fun getString(key: String?, defValue: String?): String? {
                if (isDeferredKey(key)) deferredReads++
                return backing.getString(key, defValue)
            }

            override fun getInt(key: String?, defValue: Int): Int {
                if (isDeferredKey(key)) deferredReads++
                return backing.getInt(key, defValue)
            }

            override fun getFloat(key: String?, defValue: Float): Float {
                if (isDeferredKey(key)) deferredReads++
                return backing.getFloat(key, defValue)
            }

            override fun getBoolean(key: String?, defValue: Boolean): Boolean {
                if (isDeferredKey(key)) deferredReads++
                return backing.getBoolean(key, defValue)
            }
        }

        val prefs = SharedPrefsAppPreferences(countingPrefs)
        assertEquals(0, deferredReads)

        // Splash-only flows can still be read with zero heavy map reads
        prefs.nightModeSettingFlow.value
        prefs.nonEInkModeFlow.value
        prefs.lightColorThemeFlow.value
        prefs.darkColorThemeFlow.value
        assertEquals(0, deferredReads)

        prefs.warmForStartup()
        assertTrue(deferredReads > 0)
    }

    @Test
    fun sharedPrefsAppPreferences_migratesLegacyFooterMetricModeAndPersistsPerTypeAcrossInstances() {
        val backingPrefs = EphemeralMemorySharedPreferences()
        backingPrefs.edit()
            .putString("footer_metric_mode", ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER.name)
            .apply()

        val first = SharedPrefsAppPreferences(backingPrefs)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, first.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, first.footerMetricMode(HomeTabKey.LATER))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_CHAPTER, first.footerMetricMode(HomeTabKey.BOOKS))

        // Updating Feed and Books writes only their respective keys without overwriting Later
        first.setFooterMetricMode(HomeTabKey.FEED, ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK)
        first.setFooterMetricMode(HomeTabKey.BOOKS, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER)

        val second = SharedPrefsAppPreferences(backingPrefs)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.LATER))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, second.footerMetricMode(HomeTabKey.BOOKS))

        // Setting a chapter mode for Later normalizes before persisting
        second.setFooterMetricMode(HomeTabKey.LATER, ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER)
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.LATER))

        // resetSyncState preserves user footer metric preferences
        second.setFooterMetricMode(HomeTabKey.FEED, ReaderFooterMetricMode.TIME_LEFT_IN_BOOK)
        second.resetSyncState()
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, second.footerMetricMode(HomeTabKey.LATER))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, second.footerMetricMode(HomeTabKey.BOOKS))

        val third = SharedPrefsAppPreferences(backingPrefs)
        assertEquals(ReaderFooterMetricMode.TIME_LEFT_IN_BOOK, third.footerMetricMode(HomeTabKey.FEED))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_BOOK, third.footerMetricMode(HomeTabKey.LATER))
        assertEquals(ReaderFooterMetricMode.PAGES_LEFT_IN_CHAPTER, third.footerMetricMode(HomeTabKey.BOOKS))
    }

    @Test
    fun googleDefaultFaviconCache_persistsReloadsClearsAndSurvivesResetSyncState() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertNull(prefs.getGoogleDefaultFaviconSha256())
        assertEquals(0L, prefs.getGoogleDefaultFaviconCheckedAtMs())

        prefs.setGoogleDefaultFaviconCache("  abc123def456  ", 1_700_000_000_000L)
        assertEquals("abc123def456", prefs.getGoogleDefaultFaviconSha256())
        assertEquals(1_700_000_000_000L, prefs.getGoogleDefaultFaviconCheckedAtMs())
        assertEquals("abc123def456", rawPrefs.getString("google_default_favicon_sha256", null))
        assertEquals(1_700_000_000_000L, rawPrefs.getLong("google_default_favicon_checked_at_ms", -1L))

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals("abc123def456", reloaded.getGoogleDefaultFaviconSha256())
        assertEquals(1_700_000_000_000L, reloaded.getGoogleDefaultFaviconCheckedAtMs())

        reloaded.resetSyncState()
        assertEquals("abc123def456", reloaded.getGoogleDefaultFaviconSha256())
        assertEquals(1_700_000_000_000L, reloaded.getGoogleDefaultFaviconCheckedAtMs())

        reloaded.setGoogleDefaultFaviconCache(null, 0L)
        assertNull(reloaded.getGoogleDefaultFaviconSha256())
        assertEquals(0L, reloaded.getGoogleDefaultFaviconCheckedAtMs())
        assertFalse(rawPrefs.contains("google_default_favicon_sha256"))
        assertFalse(rawPrefs.contains("google_default_favicon_checked_at_ms"))
    }

    @Test
    fun bookPublisherStyles_defaultAllOnPerBookOverridesPersistCapAndArticlesStayOff() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(PublisherStyleOptions.DEFAULT, prefs.defaultBookPublisherStylesFlow.value)
        assertFalse(PublisherStyleOptions.DEFAULT.paragraphSpacing)
        assertTrue(PublisherStyleOptions.ALL_ON.allEnabled)
        assertEquals(PublisherStyleOptions.DEFAULT, prefs.resolvedPublisherStylesFor("book_1", isBook = true))
        assertEquals(PublisherStyleOptions.ALL_OFF, prefs.resolvedPublisherStylesFor("art_1", isBook = false))

        val custom = PublisherStyleOptions(firstLineIndent = false, alignment = false)
        prefs.setBookPublisherStyles("book_1", custom)
        assertTrue(prefs.hasBookPublisherStyleOverride("book_1"))
        assertEquals(custom, prefs.resolvedPublisherStylesFor("book_1", isBook = true))
        assertEquals(PublisherStyleOptions.DEFAULT, prefs.resolvedPublisherStylesFor("book_2", isBook = true))

        // Reload from same SharedPreferences backing store & verify survives resetSyncState()
        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertTrue(reloaded.hasBookPublisherStyleOverride("book_1"))
        assertEquals(custom, reloaded.resolvedPublisherStylesFor("book_1", isBook = true))
        reloaded.resetSyncState()
        assertEquals(custom, reloaded.resolvedPublisherStylesFor("book_1", isBook = true))

        // Setting back to default auto-removes the per-book override
        reloaded.setBookPublisherStyles("book_1", PublisherStyleOptions.DEFAULT)
        assertFalse(reloaded.hasBookPublisherStyleOverride("book_1"))

        // clearBookPublisherStyles removes override
        reloaded.setBookPublisherStyles("book_1", custom)
        assertTrue(reloaded.hasBookPublisherStyleOverride("book_1"))
        reloaded.clearBookPublisherStyles("book_1")
        assertFalse(reloaded.hasBookPublisherStyleOverride("book_1"))

        // Bounded LRU eviction at MAX_BOOK_PUBLISHER_STYLE_OVERRIDES (500)
        for (i in 0..(AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES + 10)) {
            reloaded.setBookPublisherStyles("cap_$i", custom)
        }
        assertEquals(
            AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES,
            reloaded.bookPublisherStyleOverridesFlow.value.size,
        )
        assertFalse(reloaded.hasBookPublisherStyleOverride("cap_0"))
        assertTrue(reloaded.hasBookPublisherStyleOverride("cap_${AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES + 10}"))
    }

    @Test
    fun bookPublisherStyles_persistsGlobalDefaultRecoversCorruptJsonAndRefreshesLruOnTouch() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        // 1. setDefaultBookPublisherStyles persists and reloads cleanly
        val customDefault = PublisherStyleOptions(textSizing = false, paragraphSpacing = true)
        prefs.setDefaultBookPublisherStyles(customDefault)
        assertEquals(customDefault, prefs.defaultBookPublisherStylesFlow.value)
        assertEquals(customDefault, prefs.resolvedPublisherStylesFor("unmodified_book", isBook = true))
        val reloadedDefault = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(customDefault, reloadedDefault.defaultBookPublisherStylesFlow.value)
        assertEquals(customDefault, reloadedDefault.resolvedPublisherStylesFor("unmodified_book", isBook = true))

        // 2. Corrupt JSON falls back safely for both default styles and per-book overrides map
        val corruptPrefs = EphemeralMemorySharedPreferences()
        corruptPrefs.edit()
            .putString("default_book_publisher_styles", "{not-valid-json")
            .putString("book_publisher_style_overrides", "[corrupt")
            .apply()
        val recovered = SharedPrefsAppPreferences(corruptPrefs)
        assertEquals(PublisherStyleOptions.DEFAULT, recovered.defaultBookPublisherStylesFlow.value)
        assertTrue(recovered.bookPublisherStyleOverridesFlow.value.isEmpty())
        assertEquals(PublisherStyleOptions.DEFAULT, recovered.resolvedPublisherStylesFor("any_book", isBook = true))

        // 3. LRU recency refresh: write cap_0..cap_499, re-write cap_0, then add cap_500 -> cap_0 survives, cap_1 evicts
        val lruPrefs = SharedPrefsAppPreferences(EphemeralMemorySharedPreferences())
        val overrideOpts = PublisherStyleOptions(firstLineIndent = false)
        val refreshedOpts = PublisherStyleOptions(alignment = false)
        val maxEntries = AppPreferences.MAX_BOOK_PUBLISHER_STYLE_OVERRIDES
        for (i in 0 until maxEntries) {
            lruPrefs.setBookPublisherStyles("cap_$i", overrideOpts)
        }
        assertEquals(maxEntries, lruPrefs.bookPublisherStyleOverridesFlow.value.size)

        // Touch cap_0 to refresh its recency in the LinkedHashMap
        lruPrefs.setBookPublisherStyles("cap_0", refreshedOpts)
        lruPrefs.setBookPublisherStyles("cap_$maxEntries", overrideOpts)

        assertEquals(maxEntries, lruPrefs.bookPublisherStyleOverridesFlow.value.size)
        assertTrue(lruPrefs.hasBookPublisherStyleOverride("cap_0"))
        assertEquals(refreshedOpts, lruPrefs.resolvedPublisherStylesFor("cap_0", isBook = true))
        assertFalse(lruPrefs.hasBookPublisherStyleOverride("cap_1"))
        assertTrue(lruPrefs.hasBookPublisherStyleOverride("cap_$maxEntries"))
    }

    @Test
    fun externalTabSyncStateFiles_storeLargeExtrasOutOfSharedPrefsMigrateLegacyAndKeepWarmStartupScalarOnly() {
        val tempDir = java.nio.file.Files.createTempDirectory("tab_sync_state_prefs").toFile()
        try {
            val stateDir = File(tempDir, "tab_sync_state")
            val rawPrefs = EphemeralMemorySharedPreferences()

            // 1. Legacy keys in SharedPreferences migrate to <TAB>.json on first read and delete legacy keys
            val legacyFeedState = com.epod.reader.backends.model.TabSyncState(
                accountId = "fb_1",
                lastSyncWatermark = "2025-01-01T00:00:00Z",
                backfillCompleted = true,
                historyExhausted = false,
                providerExtrasJson = """{"initialized":true,"lastUnreadIds":[1,2,3]}""",
            )
            val legacyLaterState = com.epod.reader.backends.model.TabSyncState(
                accountId = "rw_1",
                historyPaginationInitialized = true,
                historyExhausted = false,
            )
            rawPrefs.edit()
                .putString(
                    "tab_sync_state_FEED",
                    com.epod.reader.backends.common.SharedJson.json.encodeToString(
                        com.epod.reader.backends.model.TabSyncState.serializer(),
                        legacyFeedState,
                    ),
                )
                .putString(
                    "tab_sync_state_LATER",
                    com.epod.reader.backends.common.SharedJson.json.encodeToString(
                        com.epod.reader.backends.model.TabSyncState.serializer(),
                        legacyLaterState,
                    ),
                )
                .apply()

            val prefs = SharedPrefsAppPreferences(rawPrefs, tabSyncStateDir = stateDir)
            assertEquals(legacyFeedState, prefs.get(com.epod.reader.backends.model.TabSlot.FEED))
            assertFalse(rawPrefs.contains("tab_sync_state_FEED"))
            assertTrue(File(stateDir, "FEED.json").isFile)

            prefs.warmForStartup()
            assertFalse(rawPrefs.contains("tab_sync_state_LATER"))
            assertTrue(File(stateDir, "LATER.json").isFile)
            assertTrue(prefs.canLoadMoreArchiveFlow.value)
            assertTrue(prefs.canLoadMoreFeedFlow.value)

            // 2. Saving a large TabSyncState writes ONLY scalar flag to SharedPreferences, never full JSON
            val largeExtras = (1..2_000).joinToString(",")
            val updatedFeedState = legacyFeedState.copy(
                historyExhausted = true,
                providerExtrasJson = """{"initialized":true,"lastUnreadIds":[$largeExtras]}""",
            )
            prefs.save(com.epod.reader.backends.model.TabSlot.FEED, updatedFeedState)
            assertFalse(rawPrefs.contains("tab_sync_state_FEED"))
            assertFalse(rawPrefs.getBoolean("can_load_more_FEED", true))
            assertEquals(updatedFeedState, prefs.get(com.epod.reader.backends.model.TabSlot.FEED))

            // 3. warmForStartup reads scalar flags ONLY and never deserializes TabSyncState JSON files
            File(stateDir, "FEED.json").writeText("{corrupt-json-that-warm-must-not-parse")
            File(stateDir, "LATER.json").writeText("{corrupt-json-that-warm-must-not-parse")
            val coldStartPrefs = SharedPrefsAppPreferences(rawPrefs, tabSyncStateDir = stateDir)
            coldStartPrefs.warmForStartup()
            assertFalse(coldStartPrefs.canLoadMoreFeedFlow.value)
            assertTrue(coldStartPrefs.canLoadMoreArchiveFlow.value)

            // 4. clear / clearAll delete external JSON files and scalar flags
            coldStartPrefs.clear(com.epod.reader.backends.model.TabSlot.FEED)
            assertFalse(File(stateDir, "FEED.json").exists())
            assertFalse(rawPrefs.contains("can_load_more_FEED"))
            assertTrue(File(stateDir, "LATER.json").exists())

            coldStartPrefs.clearAll()
            assertFalse(File(stateDir, "LATER.json").exists())
            assertFalse(rawPrefs.contains("can_load_more_LATER"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun compactBookFooterShowClock_defaultsFalsePersistsAcrossInstancesAndSurvivesResetSyncState() {
        val rawPrefs = EphemeralMemorySharedPreferences()
        val first = SharedPrefsAppPreferences(rawPrefs)

        assertFalse(first.compactBookFooterShowClockFlow.value)

        first.setCompactBookFooterShowClock(true)
        assertTrue(first.compactBookFooterShowClockFlow.value)
        assertTrue(rawPrefs.getBoolean("compact_book_footer_show_clock", false))

        val second = SharedPrefsAppPreferences(rawPrefs)
        assertTrue(second.compactBookFooterShowClockFlow.value)

        second.resetSyncState()
        assertTrue(second.compactBookFooterShowClockFlow.value)

        second.setCompactBookFooterShowClock(false)
        assertFalse(second.compactBookFooterShowClockFlow.value)
        assertFalse(SharedPrefsAppPreferences(rawPrefs).compactBookFooterShowClockFlow.value)
    }

    @Test
    fun concurrentSaveClearAndPaginationFlowInit_neverDeadlocks() {
        val tempDir = java.nio.file.Files.createTempDirectory("prefs_lock_order").toFile()
        try {
            repeat(50) { round ->
                val rawPrefs = EphemeralMemorySharedPreferences()
                val stateDir = File(tempDir, "round_$round").apply { mkdirs() }
                // Seed persisted tab state WITHOUT can_load_more_* scalar keys so pagination init calls get(tab)
                val seedPrefs = SharedPrefsAppPreferences(rawPrefs, tabSyncStateDir = stateDir)
                seedPrefs.save(
                    com.epod.reader.backends.model.TabSlot.LATER,
                    com.epod.reader.backends.model.TabSyncState(
                        accountId = "acc_1",
                        historyPaginationInitialized = true,
                        historyExhausted = false,
                    ),
                )
                seedPrefs.save(
                    com.epod.reader.backends.model.TabSlot.FEED,
                    com.epod.reader.backends.model.TabSyncState(
                        accountId = "acc_1",
                        historyExhausted = false,
                    ),
                )
                rawPrefs.edit()
                    .remove("can_load_more_LATER")
                    .remove("can_load_more_FEED")
                    .apply()

                val underTest = SharedPrefsAppPreferences(rawPrefs, tabSyncStateDir = stateDir)
                val ready = java.util.concurrent.CountDownLatch(2)
                val go = java.util.concurrent.CountDownLatch(1)
                val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

                val t1 = Thread {
                    ready.countDown()
                    go.await()
                    runCatching {
                        repeat(10) {
                            underTest.save(
                                com.epod.reader.backends.model.TabSlot.LATER,
                                com.epod.reader.backends.model.TabSyncState(
                                    accountId = "acc_1",
                                    historyPaginationInitialized = true,
                                    historyExhausted = it % 2 == 0,
                                ),
                            )
                            underTest.clear(com.epod.reader.backends.model.TabSlot.FEED)
                        }
                    }.onFailure { failure.compareAndSet(null, it) }
                }
                val t2 = Thread {
                    ready.countDown()
                    go.await()
                    runCatching {
                        underTest.canLoadMoreArchiveFlow.value
                        underTest.canLoadMoreFeedFlow.value
                    }.onFailure { failure.compareAndSet(null, it) }
                }
                t1.start()
                t2.start()
                assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
                go.countDown()
                t1.join(5_000L)
                t2.join(5_000L)
                assertFalse("Deadlock detected on thread 1 in round $round", t1.isAlive)
                assertFalse("Deadlock detected on thread 2 in round $round", t2.isAlive)
                assertNull("Unexpected worker exception: ${failure.get()}", failure.get())
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun xrayModelPreferences_defaultToGemini4MigrateLegacyPresetsOnceAndPersistThinkingLevel() {
        // 1. Fresh install defaults to gemini-4-helium & AUTO thinking
        val freshRaw = EphemeralMemorySharedPreferences()
        val freshPrefs = SharedPrefsAppPreferences(freshRaw)
        assertEquals(XRayModelCatalog.FLASH_MODEL_ID, freshPrefs.xrayModelIdFlow.value)
        assertEquals("gemini-4-helium", XRayModelCatalog.FLASH_MODEL_ID)
        assertEquals("gemini-4-neon", XRayModelCatalog.PRO_MODEL_ID)
        assertEquals("Flash", XRayModelCatalog.formatModelSummary(XRayModelCatalog.FLASH_MODEL_ID))
        assertEquals("Pro", XRayModelCatalog.formatModelSummary(XRayModelCatalog.PRO_MODEL_ID))
        assertEquals("gemini-3.1-pro-preview", XRayModelCatalog.formatModelSummary("gemini-3.1-pro-preview"))
        assertEquals(XRayThinkingLevel.AUTO, freshPrefs.xrayThinkingLevelFlow.value)

        // 2. Legacy gemini-2.5-flash migrates to gemini-4-helium on load
        val legacy25FlashRaw = EphemeralMemorySharedPreferences().apply {
            edit().putString("xray_model_id", "gemini-2.5-flash").apply()
        }
        val migrated25Flash = SharedPrefsAppPreferences(legacy25FlashRaw)
        assertEquals(XRayModelCatalog.FLASH_MODEL_ID, migrated25Flash.xrayModelIdFlow.value)
        assertEquals(XRayModelCatalog.FLASH_MODEL_ID, legacy25FlashRaw.getString("xray_model_id", null))

        // 3. Legacy gemini-2.5-pro migrates to gemini-4-neon on load
        val legacy25ProRaw = EphemeralMemorySharedPreferences().apply {
            edit().putString("xray_model_id", "gemini-2.5-pro").apply()
        }
        val migrated25Pro = SharedPrefsAppPreferences(legacy25ProRaw)
        assertEquals(XRayModelCatalog.PRO_MODEL_ID, migrated25Pro.xrayModelIdFlow.value)
        assertEquals(XRayModelCatalog.PRO_MODEL_ID, legacy25ProRaw.getString("xray_model_id", null))

        // 4. Installs previously migrated from 2.5 -> -latest cleanly migrate once to gemini-4 presets
        val legacyLatestFlashRaw = EphemeralMemorySharedPreferences().apply {
            edit()
                .putString("xray_model_id", "gemini-flash-latest")
                .putBoolean("xray_model_migrated_latest_v1", true)
                .apply()
        }
        val migratedLatestFlash = SharedPrefsAppPreferences(legacyLatestFlashRaw)
        assertEquals(XRayModelCatalog.FLASH_MODEL_ID, migratedLatestFlash.xrayModelIdFlow.value)
        assertEquals(XRayModelCatalog.FLASH_MODEL_ID, legacyLatestFlashRaw.getString("xray_model_id", null))

        val legacyLatestProRaw = EphemeralMemorySharedPreferences().apply {
            edit()
                .putString("xray_model_id", "gemini-pro-latest")
                .putBoolean("xray_model_migrated_latest_v1", true)
                .apply()
        }
        val migratedLatestPro = SharedPrefsAppPreferences(legacyLatestProRaw)
        assertEquals(XRayModelCatalog.PRO_MODEL_ID, migratedLatestPro.xrayModelIdFlow.value)
        assertEquals(XRayModelCatalog.PRO_MODEL_ID, legacyLatestProRaw.getString("xray_model_id", null))

        // 5. Subsequent explicit selection (e.g. picking gemini-flash-latest or gemini-2.5-pro from Select) is preserved
        migratedLatestFlash.setXRayModelId("gemini-flash-latest")
        assertEquals("gemini-flash-latest", migratedLatestFlash.xrayModelIdFlow.value)
        val reloadedLatest = SharedPrefsAppPreferences(legacyLatestFlashRaw)
        assertEquals("gemini-flash-latest", reloadedLatest.xrayModelIdFlow.value)
        assertEquals(XRayModelPresetKind.SELECTED, XRayModelCatalog.presetKindFor("gemini-flash-latest"))

        migrated25Pro.setXRayModelId("gemini-2.5-pro")
        assertEquals("gemini-2.5-pro", migrated25Pro.xrayModelIdFlow.value)
        val reloadedExplicit = SharedPrefsAppPreferences(legacy25ProRaw)
        assertEquals("gemini-2.5-pro", reloadedExplicit.xrayModelIdFlow.value)

        // 6. Legacy custom model (non-preset) is preserved as-is
        val legacyCustomRaw = EphemeralMemorySharedPreferences().apply {
            edit().putString("xray_model_id", "gemini-3.0-flash-preview").apply()
        }
        val reloadedCustom = SharedPrefsAppPreferences(legacyCustomRaw)
        assertEquals("gemini-3.0-flash-preview", reloadedCustom.xrayModelIdFlow.value)

        // 7. Thinking level persistence & preset guard (Flash/Pro always resolve to AUTO)
        freshPrefs.setXRayThinkingLevel(XRayThinkingLevel.HIGH)
        assertEquals(XRayThinkingLevel.HIGH, freshPrefs.xrayThinkingLevelFlow.value)
        assertEquals(XRayThinkingLevel.HIGH, SharedPrefsAppPreferences(freshRaw).xrayThinkingLevelFlow.value)
        assertEquals(
            XRayThinkingLevel.AUTO,
            XRayModelCatalog.effectiveThinkingLevel(XRayModelCatalog.FLASH_MODEL_ID, XRayThinkingLevel.HIGH),
        )
        assertEquals(
            XRayThinkingLevel.AUTO,
            XRayModelCatalog.effectiveThinkingLevel(XRayModelCatalog.PRO_MODEL_ID, XRayThinkingLevel.LOW),
        )
        assertEquals(
            XRayThinkingLevel.HIGH,
            XRayModelCatalog.effectiveThinkingLevel("gemini-3.8-flash", XRayThinkingLevel.HIGH),
        )
        assertEquals(XRayThinkingLevel.AUTO, XRayThinkingLevel.fromStorage("unknown"))
        assertEquals(XRayThinkingLevel.MEDIUM, XRayThinkingLevel.fromStorage("medium"))
    }
}
