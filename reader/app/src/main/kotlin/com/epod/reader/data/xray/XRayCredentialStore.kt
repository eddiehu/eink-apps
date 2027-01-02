package com.epod.reader.data.xray

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.security.EncryptedSharedPreferencesFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface XRayApiKeyStore {
    fun getGeminiApiKey(): String?
    fun setGeminiApiKey(apiKey: String?)
    fun hasGeminiApiKey(): Boolean = !getGeminiApiKey().isNullOrBlank()
    fun clearGeminiApiKey() = setGeminiApiKey(null)
}

/**
 * Encrypted BYOK credential store for Gemini API keys, strictly isolated from backend account
 * credentials (`epod_reader_accounts_encrypted`) so signing out of Readwise/Feedbin/GReader
 * preserves the user's Gemini API key. Never falls back to plaintext on-disk SharedPreferences.
 */
class AndroidXRayCredentialStore internal constructor(
    private val prefsProvider: () -> SharedPreferences,
) : XRayApiKeyStore {

    constructor(context: Context) : this(
        prefsProvider = {
            EncryptedSharedPreferencesFactory.openOrFallback(
                context = context.applicationContext,
                prefsFileName = XRAY_ENCRYPTED_PREFS_FILE,
                legacyPlaintextPrefsFileName = null,
            )
        },
    )

    private val prefs: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        prefsProvider()
    }

    private val _hasApiKeyFlow by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MutableStateFlow(getGeminiApiKey() != null)
    }
    val hasApiKeyFlow: StateFlow<Boolean>
        get() = _hasApiKeyFlow.asStateFlow()

    override fun getGeminiApiKey(): String? =
        prefs.getString(KEY_GEMINI_API_KEY, null)?.trim(' ')?.takeIf { it.isNotEmpty() }

    override fun setGeminiApiKey(apiKey: String?) {
        val trimmed = apiKey?.trim(' ')
        val cleaned = if (trimmed.isNullOrEmpty()) {
            null
        } else {
            validateGeminiApiKey(trimmed)
                ?: throw IllegalArgumentException("Gemini API key contains invalid characters")
        }
        val editor = prefs.edit()
        if (cleaned == null) {
            editor.remove(KEY_GEMINI_API_KEY)
        } else {
            editor.putString(KEY_GEMINI_API_KEY, cleaned)
        }
        editor.apply()
        _hasApiKeyFlow.value = cleaned != null
    }

    override fun hasGeminiApiKey(): Boolean = _hasApiKeyFlow.value

    companion object {
        const val XRAY_ENCRYPTED_PREFS_FILE = "epod_reader_xray_encrypted"
        const val KEY_GEMINI_API_KEY = "gemini_api_key"
    }
}
