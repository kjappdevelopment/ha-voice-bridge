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
    fun deviceId(): String {
        val existing = prefs.getString("mobile_app_device_id", null)
        if (!existing.isNullOrBlank()) return existing
        val created = java.util.UUID.randomUUID().toString()
        prefs.edit().putString("mobile_app_device_id", created).commit()
        return prefs.getString("mobile_app_device_id", created).orEmpty()
    }
    fun deviceName(): String = prefs.getString("mobile_app_device_name", "").orEmpty()
    fun saveDeviceName(name: String) { prefs.edit().putString("mobile_app_device_name", name.trim()).apply() }
    fun registeredDeviceId(server: String): String =
        if (prefs.getString("mobile_app_server", "") == server) prefs.getString("mobile_app_hass_device_id", "").orEmpty() else ""
    fun saveMobileAppRegistration(server: String, webhookId: String, hassDeviceId: String, name: String) {
        prefs.edit()
            .putString("mobile_app_server", server)
            .putString("mobile_app_webhook_id", webhookId)
            .putString("mobile_app_hass_device_id", hassDeviceId)
            .putString("mobile_app_device_name", name)
            .apply()
    }
    fun registeredDeviceName(server: String): String =
        if (prefs.getString("mobile_app_server", "") == server) prefs.getString("mobile_app_device_name", "").orEmpty() else ""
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
    fun invalidateAccessToken() { prefs.edit().putLong("expires_at", 0L).apply() }
    fun clear() { prefs.edit().clear().apply() }
    fun isSignedIn(): Boolean = hasRefreshToken()
}
