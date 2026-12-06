package com.epod.podcasts.api

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EncryptedPrefsAuthStoreRobolectricTest {

    @Test
    fun `EncryptedPrefsAuthStore wipes legacy plaintext prefs and enforces session epoch lifecycle`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacyFile = "epod_podcasts_auth_private"
        context.getSharedPreferences(legacyFile, Context.MODE_PRIVATE)
            .edit()
            .putString("access_token", "plaintext-leak")
            .commit()

        val authStore = EncryptedPrefsAuthStore(context)
        assertFalse(context.getSharedPreferences(legacyFile, Context.MODE_PRIVATE).contains("access_token"))
        assertNull(authStore.currentSession)
        assertFalse(authStore.isLoggedIn)
        assertEquals(0L, authStore.sessionEpoch)

        val session1 = AuthSession(
            accessToken = "acc-1",
            refreshToken = "ref-1",
            email = "a@epod.dev",
            uuid = "user-a",
        )
        authStore.saveSession(session1)
        assertTrue(authStore.isLoggedIn)
        assertEquals(session1, authStore.currentSession)
        assertEquals(1L, authStore.sessionEpoch)

        // Matching epoch refresh preserves epoch and updates tokens
        val refreshed = session1.copy(accessToken = "acc-2", refreshToken = "ref-2")
        assertTrue(authStore.updateRefreshedSession(expectedEpoch = 1L, session = refreshed))
        assertEquals(refreshed, authStore.currentSession)
        assertEquals(1L, authStore.sessionEpoch)

        // Stale epoch refresh or clear is rejected
        assertFalse(authStore.updateRefreshedSession(expectedEpoch = 99L, session = session1))
        assertFalse(authStore.clearIfEpochMatches(expectedEpoch = 99L))
        assertEquals(refreshed, authStore.currentSession)

        // Matching epoch clear wipes session and increments epoch
        assertTrue(authStore.clearIfEpochMatches(expectedEpoch = 1L))
        assertNull(authStore.currentSession)
        assertFalse(authStore.isLoggedIn)
        assertEquals(2L, authStore.sessionEpoch)
    }
}
