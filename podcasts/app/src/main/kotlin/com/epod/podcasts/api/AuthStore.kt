package com.epod.podcasts.api

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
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
    private val prefs: SharedPreferences = openEncryptedOrFallbackPrefs(appContext)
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
        private const val FALLBACK_PREFS_FILE = "epod_podcasts_auth_private"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EMAIL = "email"
        private const val KEY_UUID = "uuid"

        private fun openEncryptedOrFallbackPrefs(context: Context): SharedPreferences {
            return try {
                createEncryptedPrefs(context)
            } catch (_: Exception) {
                // Recover if Android Keystore key was invalidated across OS update/restore
                try {
                    context.deleteSharedPreferences(PREFS_FILE)
                    createEncryptedPrefs(context)
                } catch (_: Exception) {
                    context.getSharedPreferences(FALLBACK_PREFS_FILE, Context.MODE_PRIVATE)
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
