package com.epod.reader.data

import android.content.SharedPreferences
import com.epod.reader.engine.DisplayConfigBucket
import com.epod.reader.engine.MarginPreset
import com.epod.reader.engine.ReaderFontFamily
import com.epod.reader.engine.ReaderFormatting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPreferencesFormattingTest {

    @Test
    fun freshInstall_usesBucketDefaultsAndGlobalFontFamily() {
        val rawPrefs = MapSharedPreferences()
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
        val rawPrefs = MapSharedPreferences()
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
        val rawPrefs = MapSharedPreferences(
            mutableMapOf(
                "font_family" to ReaderFontFamily.SANS.name,
                "font_size_sp" to 20,
                "line_height_multiplier" to 1.5f,
                "margin_preset" to MarginPreset.LARGE.name,
                "justified" to true,
            ),
        )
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
        val rawPrefs = MapSharedPreferences(
            mutableMapOf(
                "font_family" to ReaderFontFamily.MONO.name,
            ),
        )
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
        val highRawPrefs = MapSharedPreferences(
            mutableMapOf(
                "font_size_sp" to 99,
                "line_height_multiplier" to Float.NaN,
                "margin_preset" to "UNKNOWN",
            ),
        )
        val highPrefs = SharedPrefsAppPreferences(highRawPrefs)
        val highCompact = highPrefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT)
        assertEquals(ReaderFormatting.MAX_FONT_SIZE_SP, highCompact.fontSizeSp)
        assertEquals(ReaderFormatting.DEFAULT_LINE_HEIGHT, highCompact.lineHeightMultiplier, 0.0001f)
        assertEquals(MarginPreset.SMALL.horizontalDp, highCompact.horizontalMarginDp)
        assertEquals(MarginPreset.SMALL.verticalDp, highCompact.verticalMarginDp)

        val lowRawPrefs = MapSharedPreferences(
            mutableMapOf(
                "font_size_sp" to 2,
                "line_height_multiplier" to 5.0f,
            ),
        )
        val lowPrefs = SharedPrefsAppPreferences(lowRawPrefs)
        val lowCompact = lowPrefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT)
        assertEquals(ReaderFormatting.MIN_FONT_SIZE_SP, lowCompact.fontSizeSp)
        assertEquals(ReaderFormatting.MAX_LINE_HEIGHT, lowCompact.lineHeightMultiplier, 0.0001f)
    }

    @Test
    fun persistedDualPaneTrueOnNonExpandedLandscapeBuckets_isForcedFalse() {
        val rawPrefs = MapSharedPreferences(
            mutableMapOf(
                "fmt_compact_portrait_dual_pane" to true,
                "fmt_compact_landscape_dual_pane" to true,
                "fmt_expanded_portrait_dual_pane" to true,
                "fmt_expanded_landscape_dual_pane" to true,
            ),
        )
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertFalse(prefs.formattingFor(DisplayConfigBucket.COMPACT_PORTRAIT).dualPane)
        assertFalse(prefs.formattingFor(DisplayConfigBucket.COMPACT_LANDSCAPE).dualPane)
        assertFalse(prefs.formattingFor(DisplayConfigBucket.EXPANDED_PORTRAIT).dualPane)
        assertTrue(prefs.formattingFor(DisplayConfigBucket.EXPANDED_LANDSCAPE).dualPane)
    }

    @Test
    fun readingCharsPerMinute_defaultsPerTabAndPersistsIndependently() {
        val rawPrefs = MapSharedPreferences()
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        for (tab in HomeTabKey.entries) {
            assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(tab), 0.001f)
            assertEquals(
                ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE,
                prefs.readingCharsPerMinuteByTabFlow.value[tab] ?: -1f,
                0.001f,
            )
        }

        prefs.setReadingCharsPerMinute(HomeTabKey.FEED, 2_250f)
        assertEquals(2_250f, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)
        assertFalse(rawPrefs.contains("reading_chars_per_minute"))

        prefs.setReadingCharsPerMinute(HomeTabKey.LATER, 980f)
        prefs.setReadingCharsPerMinute(HomeTabKey.BOOKS, 1_540f)

        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(2_250f, reloaded.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(980f, reloaded.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(1_540f, reloaded.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)
    }

    @Test
    fun readingCharsPerMinute_fallsBackToLegacyKeyAndAllowsPerTabOverrides() {
        val rawPrefs = MapSharedPreferences(
            mutableMapOf(
                "reading_chars_per_minute" to 1_650f,
            ),
        )
        val prefs = SharedPrefsAppPreferences(rawPrefs)

        assertEquals(1_650f, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(1_650f, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(1_650f, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)

        // Updating only FEED preserves legacy fallback for LATER and BOOKS across reload
        prefs.setReadingCharsPerMinute(HomeTabKey.FEED, 2_400f)
        val reloaded = SharedPrefsAppPreferences(rawPrefs)
        assertEquals(2_400f, reloaded.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(1_650f, reloaded.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(1_650f, reloaded.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)
        assertEquals(1_650f, rawPrefs.getFloat("reading_chars_per_minute", -1f), 0.001f)
    }

    @Test
    fun readingCharsPerMinute_sanitizesNonFiniteAndClampsOutOfRangeValues() {
        val nonFiniteLegacy = MapSharedPreferences(
            mutableMapOf(
                "reading_chars_per_minute" to Float.NaN,
                "reading_chars_per_minute_feed" to Float.POSITIVE_INFINITY,
                "reading_chars_per_minute_later" to 50f,
                "reading_chars_per_minute_books" to 99_999f,
            ),
        )
        val prefs = SharedPrefsAppPreferences(nonFiniteLegacy)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)
        assertEquals(ReadingPaceTracker.MAX_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)

        val outOfRangeLegacy = SharedPrefsAppPreferences(
            MapSharedPreferences(mutableMapOf("reading_chars_per_minute" to 10_000f)),
        )
        assertEquals(ReadingPaceTracker.MAX_CHARS_PER_MINUTE, outOfRangeLegacy.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        assertEquals(ReadingPaceTracker.MAX_CHARS_PER_MINUTE, outOfRangeLegacy.readingCharsPerMinute(HomeTabKey.LATER), 0.001f)

        prefs.setReadingCharsPerMinute(HomeTabKey.FEED, Float.NEGATIVE_INFINITY)
        assertEquals(ReadingPaceTracker.DEFAULT_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        prefs.setReadingCharsPerMinute(HomeTabKey.FEED, 100f)
        assertEquals(ReadingPaceTracker.MIN_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.FEED), 0.001f)
        prefs.setReadingCharsPerMinute(HomeTabKey.BOOKS, 10_000f)
        assertEquals(ReadingPaceTracker.MAX_CHARS_PER_MINUTE, prefs.readingCharsPerMinute(HomeTabKey.BOOKS), 0.001f)
    }

    private class MapSharedPreferences(
        private val data: MutableMap<String, Any?> = LinkedHashMap(),
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
                pending[key] = value
                removed.remove(key)
            }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                pending[key] = values?.toSet()
                removed.remove(key)
            }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply {
                pending[key] = value
                removed.remove(key)
            }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply {
                pending[key] = value
                removed.remove(key)
            }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply {
                pending[key] = value
                removed.remove(key)
            }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply {
                pending[key] = value
                removed.remove(key)
            }
            override fun remove(key: String): SharedPreferences.Editor = apply {
                pending.remove(key)
                removed.add(key)
            }
            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
                pending.clear()
                removed.clear()
            }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for (key in removed) data.remove(key)
                data.putAll(pending)
            }
        }
    }
}
