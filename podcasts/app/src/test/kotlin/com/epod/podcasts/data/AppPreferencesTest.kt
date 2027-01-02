package com.epod.podcasts.data

import com.epod.eink.security.EphemeralMemorySharedPreferences
import com.epod.eink.system.LauncherIconStyle
import com.epod.eink.ui.theme.NightModeSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.podcasts.data.db.PodcastsLayoutMode
import com.epod.podcasts.data.db.PodcastsSortOrder
import com.epod.podcasts.data.db.SharedPrefsAppPreferences

class AppPreferencesTest {

    @Test
    fun `clamps playbackSpeed, normalizes sessionOwnerUserUuid, delegates appearance, and resets sync state`() {
        val raw = EphemeralMemorySharedPreferences()
        raw.edit()
            .putFloat("playback_speed", 9.5f)
            .putString("session_owner_user_uuid", "   ")
            .apply()

        val iconChanges = mutableListOf<LauncherIconStyle>()
        val prefs = SharedPrefsAppPreferences(raw) { style -> iconChanges.add(style) }

        assertEquals(3.0f, prefs.playbackSpeedFlow.value, 0.0001f)
        assertNull(prefs.getSessionOwnerUserUuid())

        // Thin wiring smoke check for EInkAppearancePreferences delegation
        prefs.setNightModeSetting(NightModeSetting.ON)
        prefs.setLauncherIconStyle(LauncherIconStyle.LIGHT)
        assertEquals(NightModeSetting.ON, prefs.nightModeSettingFlow.value)
        assertEquals(listOf(LauncherIconStyle.LIGHT), iconChanges)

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

        prefs.upNextServerModified = 987654L
        prefs.lastLocalInteractionEpochMs = 555666L
        prefs.setLastSyncEpochMs(123456L)

        val reloaded = SharedPrefsAppPreferences(raw)
        assertEquals(987654L, reloaded.upNextServerModified)
        assertEquals(555666L, reloaded.lastLocalInteractionEpochMs)
        assertEquals(123456L, reloaded.lastSyncEpochMsFlow.value)
        assertEquals(NightModeSetting.ON, reloaded.nightModeSettingFlow.value)
        assertEquals(LauncherIconStyle.LIGHT, reloaded.launcherIconStyleFlow.value)

        reloaded.resetSyncState()
        assertEquals(0L, reloaded.upNextServerModified)
        assertEquals(0L, reloaded.lastLocalInteractionEpochMs)
        assertNull(reloaded.lastSyncEpochMsFlow.value)
        assertEquals(LauncherIconStyle.LIGHT, reloaded.launcherIconStyleFlow.value)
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
}
