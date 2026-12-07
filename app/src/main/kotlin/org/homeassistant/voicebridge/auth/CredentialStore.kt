package org.homeassistant.voicebridge.auth

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Stores the HA bearer token encrypted with a key held by Android Keystore. */
class CredentialStore(context: Context) {
    private val prefs by lazy {
        val key = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context.applicationContext, "voice_bridge_credentials", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
    fun getAccessToken(): String = prefs.getString("access_token", "").orEmpty()
    fun setAccessToken(token: String) { prefs.edit().putString("access_token", token).apply() }
}
