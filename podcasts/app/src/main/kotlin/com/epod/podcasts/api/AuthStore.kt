package com.epod.podcasts.api

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AuthSession(
    val accessToken: String,
    val refreshToken: String,
    val email: String,
    val uuid: String,
)

interface AuthStore {
    val sessionFlow: StateFlow<AuthSession?>
    val currentSession: AuthSession?
    val isLoggedIn: Boolean
        get() = currentSession != null

    fun saveSession(session: AuthSession)
    fun updateTokens(accessToken: String, refreshToken: String)
    fun clear()
}

class InMemoryAuthStore(initial: AuthSession? = null) : AuthStore {
    private val _sessionFlow = MutableStateFlow(initial)
    override val sessionFlow: StateFlow<AuthSession?> = _sessionFlow.asStateFlow()

    override val currentSession: AuthSession?
        get() = _sessionFlow.value

    @Synchronized
    override fun saveSession(session: AuthSession) {
        _sessionFlow.value = session
    }

    @Synchronized
    override fun updateTokens(accessToken: String, refreshToken: String) {
        val existing = _sessionFlow.value
        _sessionFlow.value = AuthSession(
            accessToken = accessToken,
            refreshToken = refreshToken,
            email = existing?.email.orEmpty(),
            uuid = existing?.uuid.orEmpty(),
        )
    }

    @Synchronized
    override fun clear() {
        _sessionFlow.value = null
    }
}

class EncryptedPrefsAuthStore(context: Context) : AuthStore {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences

    init {
        runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS_FILE) }
        prefs = openEncryptedOrInMemoryPrefs(appContext)
    }

    private val _sessionFlow = MutableStateFlow(readFromPrefs())

    override val sessionFlow: StateFlow<AuthSession?> = _sessionFlow.asStateFlow()

    override val currentSession: AuthSession?
        get() = _sessionFlow.value

    @Synchronized
    override fun saveSession(session: AuthSession) {
        prefs.edit()
            .putString(KEY_ACCESS_TOKEN, session.accessToken)
            .putString(KEY_REFRESH_TOKEN, session.refreshToken)
            .putString(KEY_EMAIL, session.email)
            .putString(KEY_UUID, session.uuid)
            .apply()
        _sessionFlow.value = session
    }

    @Synchronized
    override fun updateTokens(accessToken: String, refreshToken: String) {
        val current = _sessionFlow.value
        val updated = AuthSession(
            accessToken = accessToken,
            refreshToken = refreshToken,
            email = current?.email.orEmpty(),
            uuid = current?.uuid.orEmpty(),
        )
        saveSession(updated)
    }

    @Synchronized
    override fun clear() {
        prefs.edit().clear().apply()
        runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS_FILE) }
        _sessionFlow.value = null
    }

    private fun readFromPrefs(): AuthSession? {
        val access = prefs.getString(KEY_ACCESS_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        val refresh = prefs.getString(KEY_REFRESH_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        val email = prefs.getString(KEY_EMAIL, "").orEmpty()
        val uuid = prefs.getString(KEY_UUID, "").orEmpty()
        return AuthSession(
            accessToken = access,
            refreshToken = refresh,
            email = email,
            uuid = uuid,
        )
    }

    companion object {
        private const val PREFS_FILE = "epod_podcasts_auth_encrypted"
        private const val LEGACY_FALLBACK_PREFS_FILE = "epod_podcasts_auth_private"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EMAIL = "email"
        private const val KEY_UUID = "uuid"

        private fun openEncryptedOrInMemoryPrefs(context: Context): SharedPreferences {
            return try {
                createEncryptedPrefs(context)
            } catch (_: Exception) {
                // Recover if Android Keystore key was invalidated across OS update/restore;
                // never fall back to plaintext on-disk SharedPreferences for bearer tokens.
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
