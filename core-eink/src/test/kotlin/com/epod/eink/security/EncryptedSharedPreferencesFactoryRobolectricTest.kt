package com.epod.eink.security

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
class EncryptedSharedPreferencesFactoryRobolectricTest {

    @Test
    fun `openOrFallback deletes legacy plaintext prefs and never falls back to plaintext disk storage`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val legacyFile = "legacy_plain_auth_prefs"
        val encryptedFile = "test_encrypted_auth_prefs"

        context.getSharedPreferences(legacyFile, Context.MODE_PRIVATE)
            .edit()
            .putString("token", "plaintext-secret")
            .commit()
        assertTrue(context.getSharedPreferences(legacyFile, Context.MODE_PRIVATE).contains("token"))

        val prefs = EncryptedSharedPreferencesFactory.openOrFallback(
            context = context,
            prefsFileName = encryptedFile,
            legacyPlaintextPrefsFileName = legacyFile,
        )

        // Legacy plaintext preferences are always wiped
        assertFalse(context.getSharedPreferences(legacyFile, Context.MODE_PRIVATE).contains("token"))

        // Returned prefs support credential CRUD cleanly (EncryptedSharedPreferences or EphemeralMemorySharedPreferences)
        assertTrue(prefs.edit().putString("api_key", "secret-123").commit())
        assertEquals("secret-123", prefs.getString("api_key", null))
        assertTrue(prefs.edit().remove("api_key").commit())
        assertNull(prefs.getString("api_key", null))

        // In Robolectric (without hardware AndroidKeyStore), fallback must be EphemeralMemorySharedPreferences,
        // or if Keystore is shadowed, EncryptedSharedPreferences — never raw unencrypted disk SharedPreferences.
        val isExpectedSecureOrEphemeral = prefs is EphemeralMemorySharedPreferences ||
            prefs.javaClass.name.contains("EncryptedSharedPreferences")
        assertTrue(
            "Expected EncryptedSharedPreferences or EphemeralMemorySharedPreferences, got ${prefs.javaClass.name}",
            isExpectedSecureOrEphemeral,
        )
    }
}
