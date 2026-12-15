package com.epod.podcasts.data

import com.epod.eink.preview.KompaktPreviewMode
import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.system.MuditaDisplayMode
import com.epod.eink.ui.font.EInkFontSelection
import com.epod.eink.ui.font.EInkFontWeight
import com.epod.eink.ui.font.EInkUiFontScale
import com.epod.eink.ui.theme.DarkColorTheme
import com.epod.eink.ui.theme.LightColorTheme
import com.epod.eink.ui.theme.NightModeSetting
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class AppPreferencesTest {

    @Test
    fun `migrates legacy night_mode boolean, clamps playbackSpeed, and normalizes blank owner uuid`() {
        val raw = EphemeralMemorySharedPreferences()
        raw.edit()
            .putBoolean(NightModeSetting.LEGACY_PREF_KEY, true)
            .putFloat("playback_speed", 9.5f)
            .putString("session_owner_user_uuid", "   ")
            .apply()

        val iconChanges = mutableListOf<LauncherIconStyle>()
        val prefs = SharedPrefsAppPreferences(raw) { style -> iconChanges.add(style) }

        assertEquals(NightModeSetting.ON, prefs.nightModeSettingFlow.value)
        assertEquals(3.0f, prefs.playbackSpeedFlow.value, 0.0001f)
        assertNull(prefs.getSessionOwnerUserUuid())
        assertEquals(LauncherIconStyle.WHITE, prefs.launcherIconStyleFlow.value)

        // Writing new nightModeSetting removes legacy boolean key
        prefs.setNightModeSetting(NightModeSetting.AUTO)
        assertFalse(raw.contains(NightModeSetting.LEGACY_PREF_KEY))
        assertEquals(NightModeSetting.AUTO, SharedPrefsAppPreferences(raw).nightModeSettingFlow.value)

        // Speed clamps both low and high bounds
        prefs.setPlaybackSpeed(0.1f)
        assertEquals(0.5f, prefs.playbackSpeedFlow.value, 0.0001f)
        prefs.setPlaybackSpeed(4.2f)
        assertEquals(3.0f, prefs.playbackSpeedFlow.value, 0.0001f)

        // Blank sessionOwnerUserUuid clears key, non-blank persists
        prefs.setSessionOwnerUserUuid("user-42")
        assertEquals("user-42", prefs.getSessionOwnerUserUuid())
        prefs.setSessionOwnerUserUuid("   ")
        assertNull(prefs.getSessionOwnerUserUuid())
        assertFalse(raw.contains("session_owner_user_uuid"))

        // Dark icon compat + multi-style app icon + other flags + resetSyncState
        prefs.setDarkAppIcon(true)
        assertEquals(listOf(LauncherIconStyle.BLACK), iconChanges)
        assertTrue(prefs.darkAppIconFlow.value)
        assertEquals(LauncherIconStyle.BLACK, prefs.launcherIconStyleFlow.value)

        prefs.setLauncherIconStyle(LauncherIconStyle.LIGHT)
        assertEquals(listOf(LauncherIconStyle.BLACK, LauncherIconStyle.LIGHT), iconChanges)
        assertEquals(LauncherIconStyle.LIGHT, prefs.launcherIconStyleFlow.value)
        assertFalse(prefs.darkAppIconFlow.value)

        prefs.setNonEInkMode(true)
        prefs.setLightColorTheme(LightColorTheme.SEPIA)
        prefs.setDarkColorTheme(DarkColorTheme.NAVY)
        prefs.setWifiOnlyDownloads(false)
        prefs.setKompaktPreviewMode(KompaktPreviewMode.FIT_SCREEN)
        prefs.upNextServerModified = 987654L
        prefs.lastLocalInteractionEpochMs = 555666L
        prefs.setLastSyncEpochMs(123456L)

        val reloaded = SharedPrefsAppPreferences(raw)
        assertEquals(LauncherIconStyle.LIGHT, reloaded.launcherIconStyleFlow.value)
        assertTrue(reloaded.nonEInkModeFlow.value)
        assertEquals(LightColorTheme.SEPIA, reloaded.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, reloaded.darkColorThemeFlow.value)
        assertFalse(reloaded.wifiOnlyDownloadsFlow.value)
        assertEquals(KompaktPreviewMode.FIT_SCREEN, reloaded.kompaktPreviewModeFlow.value)
        assertEquals(987654L, reloaded.upNextServerModified)
        assertEquals(555666L, reloaded.lastLocalInteractionEpochMs)
        assertEquals(123456L, reloaded.lastSyncEpochMsFlow.value)

        reloaded.resetSyncState()
        assertEquals(0L, reloaded.upNextServerModified)
        assertEquals(0L, reloaded.lastLocalInteractionEpochMs)
        assertNull(reloaded.lastSyncEpochMsFlow.value)
        assertEquals(LauncherIconStyle.LIGHT, reloaded.launcherIconStyleFlow.value)
        assertEquals(LightColorTheme.SEPIA, reloaded.lightColorThemeFlow.value)
        assertEquals(DarkColorTheme.NAVY, reloaded.darkColorThemeFlow.value)

        // Legacy dark_app_icon boolean migration
        val legacyDarkPrefs = EphemeralMemorySharedPreferences().apply {
            edit().putBoolean(LauncherIconStyle.LEGACY_BOOL_PREF_KEY, true).apply()
        }
        val migratedDark = SharedPrefsAppPreferences(legacyDarkPrefs)
        assertEquals(LauncherIconStyle.BLACK, migratedDark.launcherIconStyleFlow.value)
        assertTrue(migratedDark.darkAppIconFlow.value)
        migratedDark.setLauncherIconStyle(LauncherIconStyle.BLUE)
        assertFalse(legacyDarkPrefs.contains(LauncherIconStyle.LEGACY_BOOL_PREF_KEY))
        assertEquals(LauncherIconStyle.BLUE, SharedPrefsAppPreferences(legacyDarkPrefs).launcherIconStyleFlow.value)

        for (accentStyle in listOf(
            LauncherIconStyle.NAVY,
            LauncherIconStyle.RED,
            LauncherIconStyle.GREEN,
            LauncherIconStyle.BLUE,
        )) {
            migratedDark.setLauncherIconStyle(accentStyle)
            assertEquals(accentStyle, SharedPrefsAppPreferences(legacyDarkPrefs).launcherIconStyleFlow.value)
        }
    }

    @Test
    fun `muditaDisplayMode defaults to Clear, persists all modes, and survives resetSyncState`() {
        val raw = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(raw)

        assertEquals(MuditaDisplayMode.CLEAR, prefs.muditaDisplayModeFlow.value)

        for (mode in MuditaDisplayMode.entries) {
            prefs.setMuditaDisplayMode(mode)
            assertEquals(mode, prefs.muditaDisplayModeFlow.value)
            assertEquals(mode, SharedPrefsAppPreferences(raw).muditaDisplayModeFlow.value)
        }

        prefs.setMuditaDisplayMode(MuditaDisplayMode.QUALITY)
        prefs.setMuditaKompaktMode(true)
        prefs.resetSyncState()
        assertEquals(MuditaDisplayMode.QUALITY, prefs.muditaDisplayModeFlow.value)
        assertEquals(MuditaDisplayMode.QUALITY, SharedPrefsAppPreferences(raw).muditaDisplayModeFlow.value)
        assertTrue(prefs.muditaKompaktModeFlow.value)
        assertTrue(SharedPrefsAppPreferences(raw).muditaKompaktModeFlow.value)
        prefs.setMuditaKompaktMode(false)
        assertFalse(prefs.muditaKompaktModeFlow.value)
        assertFalse(SharedPrefsAppPreferences(raw).muditaKompaktModeFlow.value)
    }

    @Test
    fun `uiFontSelection defaults to lato regular, persists across reload, and survives resetSyncState`() {
        val raw = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(raw)

        assertEquals(EInkFontSelection("lato", EInkFontWeight.REGULAR), prefs.uiFontSelectionFlow.value)

        prefs.setUiFontSelection(EInkFontSelection("literata", EInkFontWeight.MEDIUM))
        assertEquals(EInkFontSelection("literata", EInkFontWeight.MEDIUM), prefs.uiFontSelectionFlow.value)

        val reloaded = SharedPrefsAppPreferences(raw)
        assertEquals(EInkFontSelection("literata", EInkFontWeight.MEDIUM), reloaded.uiFontSelectionFlow.value)

        reloaded.resetSyncState()
        assertEquals(EInkFontSelection("literata", EInkFontWeight.MEDIUM), reloaded.uiFontSelectionFlow.value)

        // Blank fontId normalizes to default lato while preserving weight
        reloaded.setUiFontSelection(EInkFontSelection("   ", EInkFontWeight.MEDIUM))
        assertEquals(EInkFontSelection("lato", EInkFontWeight.MEDIUM), reloaded.uiFontSelectionFlow.value)
    }

    @Test
    fun `uiFontScalePercent defaults to 100, normalizes, persists across reload, and survives resetSyncState`() {
        val raw = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(raw)

        assertEquals(EInkUiFontScale.DEFAULT_PERCENT, prefs.uiFontScalePercentFlow.value)

        prefs.setUiFontScalePercent(118)
        assertEquals(120, prefs.uiFontScalePercentFlow.value)

        val reloaded = SharedPrefsAppPreferences(raw)
        assertEquals(120, reloaded.uiFontScalePercentFlow.value)

        reloaded.resetSyncState()
        assertEquals(120, reloaded.uiFontScalePercentFlow.value)

        reloaded.setUiFontScalePercent(50)
        assertEquals(EInkUiFontScale.MIN_PERCENT, reloaded.uiFontScalePercentFlow.value)

        reloaded.setUiFontScalePercent(200)
        assertEquals(EInkUiFontScale.MAX_PERCENT, reloaded.uiFontScalePercentFlow.value)
    }

    @Test
    fun `podcasts library layout, sort order, and showTitles default cleanly, persist across reload, and survive resetSyncState`() {
        val raw = EphemeralMemorySharedPreferences()
        val prefs = SharedPrefsAppPreferences(raw)

        assertEquals(PodcastsLayoutMode.GRID_3, prefs.podcastsLayoutModeFlow.value)
        assertEquals(PodcastsSortOrder.ALPHABETICAL, prefs.podcastsSortOrderFlow.value)
        assertTrue(prefs.podcastsShowTitlesFlow.value)

        prefs.setPodcastsLayoutMode(PodcastsLayoutMode.GRID_2)
        prefs.setPodcastsSortOrder(PodcastsSortOrder.RECENTLY_UPDATED)
        prefs.setPodcastsShowTitles(false)

        val reloaded = SharedPrefsAppPreferences(raw)
        assertEquals(PodcastsLayoutMode.GRID_2, reloaded.podcastsLayoutModeFlow.value)
        assertEquals(PodcastsSortOrder.RECENTLY_UPDATED, reloaded.podcastsSortOrderFlow.value)
        assertFalse(reloaded.podcastsShowTitlesFlow.value)

        reloaded.setPodcastsLayoutMode(PodcastsLayoutMode.LIST)
        reloaded.resetSyncState()
        assertEquals(PodcastsLayoutMode.LIST, reloaded.podcastsLayoutModeFlow.value)
        assertEquals(PodcastsSortOrder.RECENTLY_UPDATED, reloaded.podcastsSortOrderFlow.value)
        assertFalse(reloaded.podcastsShowTitlesFlow.value)

        // Unknown persisted values fall back safely to defaults
        raw.edit()
            .putString("podcasts_layout_mode", "bogus")
            .putString("podcasts_sort_order", "bogus")
            .apply()
        val fallback = SharedPrefsAppPreferences(raw)
        assertEquals(PodcastsLayoutMode.GRID_3, fallback.podcastsLayoutModeFlow.value)
        assertEquals(PodcastsSortOrder.ALPHABETICAL, fallback.podcastsSortOrderFlow.value)
    }

    @Test
    fun `manifest aliases and 5-density mipmap fallbacks cover all LauncherIconStyle entries`() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
            File("podcasts/app/src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
        assertNotNull("Could not locate podcasts AndroidManifest.xml from ${File(".").absolutePath}", manifestFile)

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
}
