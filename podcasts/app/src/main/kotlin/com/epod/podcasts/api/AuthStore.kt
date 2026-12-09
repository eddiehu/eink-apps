package com.epod.podcasts.api

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.security.EncryptedSharedPreferencesFactory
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
    val sessionEpoch: Long
    val isLoggedIn: Boolean
        get() = currentSession != null

    fun currentSessionWithEpoch(): Pair<AuthSession?, Long> = currentSession to sessionEpoch
    fun saveSession(session: AuthSession)
    fun updateRefreshedSession(expectedEpoch: Long, session: AuthSession): Boolean
    fun clearIfEpochMatches(expectedEpoch: Long): Boolean
    fun clear()
}

class EncryptedPrefsAuthStore(context: Context) : AuthStore {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = EncryptedSharedPreferencesFactory.openOrFallback(
        context = appContext,
        prefsFileName = PREFS_FILE,
        legacyPlaintextPrefsFileName = LEGACY_FALLBACK_PREFS_FILE,
    )

    private val _sessionFlow = MutableStateFlow(readFromPrefs())
    @Volatile
    private var _sessionEpoch: Long = if (_sessionFlow.value != null) 1L else 0L

    override val sessionFlow: StateFlow<AuthSession?> = _sessionFlow.asStateFlow()

    override val currentSession: AuthSession?
        get() = _sessionFlow.value

    override val sessionEpoch: Long
        get() = _sessionEpoch

    @Synchronized
    override fun currentSessionWithEpoch(): Pair<AuthSession?, Long> =
        _sessionFlow.value to _sessionEpoch

    @Synchronized
    override fun saveSession(session: AuthSession) {
        _sessionEpoch++
        persistSessionLocked(session)
    }

    @Synchronized
    override fun updateRefreshedSession(expectedEpoch: Long, session: AuthSession): Boolean {
        if (_sessionEpoch != expectedEpoch || _sessionFlow.value == null) {
            return false
        }
        persistSessionLocked(session)
        return true
    }

    @Synchronized
    override fun clearIfEpochMatches(expectedEpoch: Long): Boolean {
        if (_sessionEpoch != expectedEpoch) {
            return false
        }
        clear()
        return true
    }

    @Synchronized
    override fun clear() {
        _sessionEpoch++
        prefs.edit().clear().commit()
        runCatching { appContext.deleteSharedPreferences(LEGACY_FALLBACK_PREFS_FILE) }
        _sessionFlow.value = null
    }

    private fun persistSessionLocked(session: AuthSession) {
        prefs.edit()
            .putString(KEY_ACCESS_TOKEN, session.accessToken)
            .putString(KEY_REFRESH_TOKEN, session.refreshToken)
            .putString(KEY_EMAIL, session.email)
            .putString(KEY_UUID, session.uuid)
            .commit()
        _sessionFlow.value = session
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
    }
}
