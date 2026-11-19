package com.epod.eink.security

import android.content.SharedPreferences
import java.security.GeneralSecurityException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EncryptedSharedPreferencesFactoryTest {

    @Test
    fun `openOrFallbackWithOps deletes legacy plaintext prefs and returns encrypted prefs on first try`() {
        val deletedFiles = mutableListOf<String>()
        val expectedPrefs = EphemeralMemorySharedPreferences()
        var createCalls = 0

        val result = EncryptedSharedPreferencesFactory.openOrFallbackWithOps(
            prefsFileName = "epod_auth_encrypted",
            legacyPlaintextPrefsFileName = "epod_auth_private",
            createEncrypted = { name ->
                createCalls++
                assertEquals("epod_auth_encrypted", name)
                expectedPrefs
            },
            deletePrefs = { deletedFiles += it },
        )

        assertSame(expectedPrefs, result)
        assertEquals(1, createCalls)
        assertEquals(listOf("epod_auth_private"), deletedFiles)
    }

    @Test
    fun `openOrFallbackWithOps recovers from Keystore corruption by deleting encrypted file and retrying once`() {
        val deletedFiles = mutableListOf<String>()
        val recoveredPrefs = EphemeralMemorySharedPreferences()
        var createCalls = 0

        val result = EncryptedSharedPreferencesFactory.openOrFallbackWithOps(
            prefsFileName = "epod_auth_encrypted",
            legacyPlaintextPrefsFileName = "epod_auth_private",
            createEncrypted = {
                createCalls++
                if (createCalls == 1) {
                    throw GeneralSecurityException("Keystore key invalidated")
                }
                recoveredPrefs
            },
            deletePrefs = { deletedFiles += it },
        )

        assertSame(recoveredPrefs, result)
        assertEquals(2, createCalls)
        assertEquals(listOf("epod_auth_private", "epod_auth_encrypted"), deletedFiles)
    }

    @Test
    fun `openOrFallbackWithOps falls back to EphemeralMemorySharedPreferences when Keystore permanently fails`() {
        var createCalls = 0

        val result: SharedPreferences = EncryptedSharedPreferencesFactory.openOrFallbackWithOps(
            prefsFileName = "epod_auth_encrypted",
            createEncrypted = {
                createCalls++
                throw GeneralSecurityException("Hardware keystore unavailable")
            },
            deletePrefs = {
                throw SecurityException("Delete failed")
            },
        )

        assertEquals(2, createCalls)
        assertTrue(result is EphemeralMemorySharedPreferences)
    }

    @Test
    fun `EphemeralMemorySharedPreferences supports full CRUD, defensive string sets, and clear plus put`() {
        val prefs = EphemeralMemorySharedPreferences()

        val sourceSet = mutableSetOf("a", "b")
        assertTrue(
            prefs.edit()
                .putString("token", "secret")
                .putStringSet("tags", sourceSet)
                .putInt("count", 7)
                .putLong("ts", 123456789L)
                .putFloat("ratio", 1.5f)
                .putBoolean("flag", true)
                .commit(),
        )
        sourceSet.add("mutated-outside")

        assertEquals("secret", prefs.getString("token", null))
        assertEquals(setOf("a", "b"), prefs.getStringSet("tags", null))
        val readSet = prefs.getStringSet("tags", null)!!
        assertNotSame(sourceSet, readSet)
        readSet.add("mutated-read")
        assertEquals(setOf("a", "b"), prefs.getStringSet("tags", null))

        assertEquals(7, prefs.getInt("count", 0))
        assertEquals(123456789L, prefs.getLong("ts", 0L))
        assertEquals(1.5f, prefs.getFloat("ratio", 0f), 0.0001f)
        assertTrue(prefs.getBoolean("flag", false))
        assertTrue(prefs.contains("token"))

        // Null string value and explicit remove delete keys
        prefs.edit()
            .putString("token", null)
            .remove("count")
            .apply()
        assertFalse(prefs.contains("token"))
        assertNull(prefs.getString("token", null))
        assertEquals(99, prefs.getInt("count", 99))

        // clear() + putString() in same batch clears prior keys then applies staged writes
        prefs.edit()
            .clear()
            .putString("fresh", "value")
            .apply()
        assertEquals(mapOf("fresh" to "value"), prefs.all)
    }
}
