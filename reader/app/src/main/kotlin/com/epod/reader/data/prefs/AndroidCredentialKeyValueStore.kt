package com.epod.reader.data.prefs

import android.content.Context
import android.content.SharedPreferences
import com.epod.eink.security.EncryptedSharedPreferencesFactory
import com.epod.reader.backends.auth.CredentialKeyValueStore

class AndroidCredentialKeyValueStore(
    context: Context,
) : CredentialKeyValueStore {
    private val appContext = context.applicationContext

    private val prefs: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        EncryptedSharedPreferencesFactory.openOrFallback(
            context = appContext,
            prefsFileName = ACCOUNTS_ENCRYPTED_PREFS_FILE,
            legacyPlaintextPrefsFileName = ACCOUNTS_LEGACY_FALLBACK_PREFS_FILE,
        )
    }

    override fun getString(key: String): String? =
        prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) {
            editor.remove(key)
        } else {
            editor.putString(key, value)
        }
        editor.commit()
    }

    companion object {
        const val ACCOUNTS_ENCRYPTED_PREFS_FILE = "epod_reader_accounts_encrypted"
        const val ACCOUNTS_LEGACY_FALLBACK_PREFS_FILE = "epod_reader_accounts_private"
    }
}
