package com.epod.reader.api

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface TokenStorage {
    val tokenFlow: StateFlow<String?>
    val currentToken: String?
    val isLoggedIn: Boolean
        get() = !currentToken.isNullOrBlank()

    fun saveToken(token: String)
    fun clear()

    companion object {
        fun sanitizeToken(raw: String): String {
            var trimmed = raw.trim()
            if (trimmed.startsWith("Token ", ignoreCase = true)) {
                trimmed = trimmed.substring(6).trim()
            } else if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
                trimmed = trimmed.substring(7).trim()
            }
            return trimmed
        }

        fun formatAuthHeader(token: String): String = "Token ${sanitizeToken(token)}"
    }
}

typealias AuthStore = TokenStorage

class InMemoryAuthStore(initialToken: String? = null) : TokenStorage {
    private val _tokenFlow = MutableStateFlow(
        initialToken?.let(TokenStorage::sanitizeToken)?.takeIf { it.isNotBlank() },
    )
    override val tokenFlow: StateFlow<String?> = _tokenFlow.asStateFlow()

    override val currentToken: String?
        get() = _tokenFlow.value

    @Synchronized
    override fun saveToken(token: String) {
        val cleaned = TokenStorage.sanitizeToken(token)
        _tokenFlow.value = cleaned.takeIf { it.isNotBlank() }
    }

    @Synchronized
    override fun clear() {
        _tokenFlow.value = null
    }
}

class EncryptedPrefsAuthStore(context: Context) : TokenStorage {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences

    init {
        runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS_FILE) }
        prefs = openEncryptedOrInMemoryPrefs(appContext)
    }

    private val _tokenFlow = MutableStateFlow(readFromPrefs())
    override val tokenFlow: StateFlow<String?> = _tokenFlow.asStateFlow()

    override val currentToken: String?
        get() = _tokenFlow.value

    @Synchronized
    override fun saveToken(token: String) {
        val cleaned = TokenStorage.sanitizeToken(token)
        if (cleaned.isBlank()) {
            clear()
            return
        }
        prefs.edit().putString(KEY_ACCESS_TOKEN, cleaned).apply()
        _tokenFlow.value = cleaned
    }

    @Synchronized
    override fun clear() {
        prefs.edit().clear().apply()
        runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS_FILE) }
        _tokenFlow.value = null
    }

    private fun readFromPrefs(): String? =
        prefs.getString(KEY_ACCESS_TOKEN, null)
            ?.let(TokenStorage::sanitizeToken)
            ?.takeIf { it.isNotBlank() }

    companion object {
        private const val PREFS_FILE = "epod_reader_auth_encrypted"
        private const val LEGACY_FALLBACK_PREFS_FILE = "epod_reader_auth_private"
        private const val KEY_ACCESS_TOKEN = "readwise_access_token"

        private fun openEncryptedOrInMemoryPrefs(context: Context): SharedPreferences {
            return try {
                createEncryptedPrefs(context)
            } catch (_: Exception) {
                try {
                    context.deleteSharedPreferences(PREFS_FILE)
                    createEncryptedPrefs(context)
                } catch (_: Exception) {
                    EphemeralMemorySharedPreferences()
                }
            }
        }

        private fun createEncryptedPrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                PREFS_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
    }
}

private class EphemeralMemorySharedPreferences : SharedPreferences {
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
