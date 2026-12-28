package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.KeyStore

class AuthStorage(context: Context) {
    private val appContext = context.applicationContext
    private val sharedPreferences: SharedPreferences = createEncryptedPreferences(appContext)

    private companion object {
        const val PREFS_NAME = "auth_prefs"
        const val TAG = "AuthStorage"
        val lock = Any()

        fun createEncryptedPreferences(context: Context): SharedPreferences = synchronized(lock) {
            try {
                buildEncryptedPreferences(context)
            } catch (e: Exception) {
                Log.w(TAG, "EncryptedSharedPreferences corrupted; resetting auth_prefs", e)
                runCatching { context.deleteSharedPreferences(PREFS_NAME) }
                runCatching {
                    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    if (keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                        keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                    }
                }
                buildEncryptedPreferences(context)
            }
        }

        private fun buildEncryptedPreferences(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            return EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
    }

    fun saveTokens(accessToken: String, refreshToken: String?) {
        val editor = sharedPreferences.edit()
        editor.putString("access_token", accessToken)
        if (refreshToken != null) {
            editor.putString("refresh_token", refreshToken)
        }
        editor.apply()
    }

    fun getAccessToken(): String? = sharedPreferences.getString("access_token", null)

    fun getRefreshToken(): String? = sharedPreferences.getString("refresh_token", null)

    fun clear() {
        sharedPreferences.edit().clear().apply()
    }
}
