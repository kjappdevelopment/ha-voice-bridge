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
    fun getRefreshToken(): String = prefs.getString("refresh_token", "").orEmpty()
    fun getExpiresAt(): Long = prefs.getLong("expires_at", 0L)
    fun hasRefreshToken(): Boolean = getRefreshToken().isNotBlank()
    fun saveTokens(accessToken: String, refreshToken: String, expiresInSeconds: Long) {
        prefs.edit()
            .putString("access_token", accessToken)
            .putString("refresh_token", refreshToken)
            .putLong("expires_at", System.currentTimeMillis() / 1000 + expiresInSeconds)
            .apply()
    }
    fun saveRefreshedAccessToken(accessToken: String, expiresInSeconds: Long) {
        prefs.edit().putString("access_token", accessToken)
            .putLong("expires_at", System.currentTimeMillis() / 1000 + expiresInSeconds).apply()
    }
    fun clear() { prefs.edit().clear().apply() }
    fun isSignedIn(): Boolean = hasRefreshToken()
}
