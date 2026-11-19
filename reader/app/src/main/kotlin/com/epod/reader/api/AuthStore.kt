package com.epod.reader.api

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.security.EncryptedSharedPreferencesFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface TokenStorage {
    val tokenFlow: StateFlow<String?>
    val currentToken: String?
    val isLoggedIn: Boolean
        get() = !currentToken.isNullOrBlank()
    val hasToken: Boolean
        get() = isLoggedIn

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

class EncryptedPrefsAuthStore(context: Context) : TokenStorage {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = EncryptedSharedPreferencesFactory.openOrFallback(
        context = appContext,
        prefsFileName = PREFS_FILE,
        legacyPlaintextPrefsFileName = LEGACY_FALLBACK_PREFS_FILE,
    )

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
    }
}
