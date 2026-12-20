package com.epod.eink.security

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Opens an AES256-SIV/AES256-GCM [EncryptedSharedPreferences] instance with Android Keystore
 * corruption recovery (`deleteSharedPreferences` + single recreate) and an in-memory
 * [EphemeralMemorySharedPreferences] fallback.
 *
 * Security invariant: NEVER falls back to plaintext on-disk [SharedPreferences] for credentials.
 */
object EncryptedSharedPreferencesFactory {

    fun openOrFallback(
        context: Context,
        prefsFileName: String,
        legacyPlaintextPrefsFileName: String? = null,
    ): SharedPreferences {
        val appContext = context.applicationContext ?: context
        return openOrFallbackWithOps(
            prefsFileName = prefsFileName,
            legacyPlaintextPrefsFileName = legacyPlaintextPrefsFileName,
            createEncrypted = { fileName -> createEncryptedPrefs(appContext, fileName) },
            deletePrefs = { fileName -> appContext.deleteSharedPreferences(fileName) },
        )
    }

    @VisibleForTesting
    fun openOrFallbackWithOps(
        prefsFileName: String,
        legacyPlaintextPrefsFileName: String? = null,
        createEncrypted: (String) -> SharedPreferences,
        deletePrefs: (String) -> Unit,
    ): SharedPreferences {
        if (!legacyPlaintextPrefsFileName.isNullOrBlank()) {
            runCatching { deletePrefs(legacyPlaintextPrefsFileName) }
        }
        return try {
            createEncrypted(prefsFileName)
        } catch (_: Exception) {
            // Recover if Android Keystore key was invalidated across OS update or backup restore;
            // never fall back to plaintext on-disk SharedPreferences for auth tokens.
            try {
                runCatching { deletePrefs(prefsFileName) }
                createEncrypted(prefsFileName)
            } catch (_: Exception) {
                EphemeralMemorySharedPreferences()
            }
        }
    }

    private fun createEncryptedPrefs(context: Context, prefsFileName: String): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            prefsFileName,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
}

class EphemeralMemorySharedPreferences : SharedPreferences {
    private val map = ConcurrentHashMap<String, Any>()

    override fun getAll(): MutableMap<String, *> = HashMap(map)

    override fun getString(key: String?, defValue: String?): String? =
        if (key != null) map[key] as? String ?: defValue else defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        if (key != null) (map[key] as? Set<String>)?.toMutableSet() ?: defValues else defValues

    override fun getInt(key: String?, defValue: Int): Int =
        if (key != null) map[key] as? Int ?: defValue else defValue

    override fun getLong(key: String?, defValue: Long): Long =
        if (key != null) map[key] as? Long ?: defValue else defValue

    override fun getFloat(key: String?, defValue: Float): Float =
        if (key != null) map[key] as? Float ?: defValue else defValue

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        if (key != null) map[key] as? Boolean ?: defValue else defValue

    override fun contains(key: String?): Boolean = key != null && map.containsKey(key)

    override fun edit(): SharedPreferences.Editor = EditorImpl()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class EditorImpl : SharedPreferences.Editor {
        private val staged = LinkedHashMap<String, Any?>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = values?.toSet()
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) staged[key] = null
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearAll = true
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            synchronized(this@EphemeralMemorySharedPreferences) {
                if (clearAll) {
                    map.clear()
                }
                for ((k, v) in staged) {
                    if (v == null) {
                        map.remove(k)
                    } else {
                        map[k] = v
                    }
                }
            }
        }
    }
}
