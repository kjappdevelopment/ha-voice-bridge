package org.homeassistant.voicebridge.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.homeassistant.voicebridge.BuildConfig
import org.homeassistant.voicebridge.assistant.BridgeVoiceInteractionService
import org.homeassistant.voicebridge.network.normalizeBaseUrl
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/** OAuth authorization-code and refresh-token flow for Home Assistant. */
class HomeAssistantOAuth(private val context: Context) {
    private val credentials = CredentialStore(context)
    private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()

    fun begin(baseUrl: String) {
        val normalized = normalizeBaseUrl(baseUrl) ?: error("Enter a valid Home Assistant URL first")
        val clientId = BuildConfig.OAUTH_CLIENT_ID_URL.takeIf { it.startsWith("https://") }
            ?: error("This build has no HTTPS OAuth client ID URL configured")
        val stateBytes = ByteArray(32).also(SecureRandom()::nextBytes)
        val state = Base64.getUrlEncoder().withoutPadding().encodeToString(stateBytes)
        context.getSharedPreferences(OAUTH_PREFS, Context.MODE_PRIVATE).edit()
            .putString(PENDING_STATE, state).putString(PENDING_SERVER, normalized).apply()
        val uri = Uri.parse("$normalized/auth/authorize").buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("state", state)
            .build()
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun complete(callback: Uri) {
        val prefs = context.getSharedPreferences(OAUTH_PREFS, Context.MODE_PRIVATE)
        val expected = prefs.getString(PENDING_STATE, null) ?: error("There is no sign-in request waiting")
        val state = callback.getQueryParameter("state") ?: error("The sign-in response has no state")
        if (!java.security.MessageDigest.isEqual(expected.toByteArray(), state.toByteArray())) error("The sign-in response state did not match")
        callback.getQueryParameter("error_description")?.let { error(it) }
        callback.getQueryParameter("error")?.let { error("Home Assistant sign-in failed: $it") }
        val code = callback.getQueryParameter("code") ?: error("Home Assistant did not return an authorization code")
        val server = prefs.getString(PENDING_SERVER, null) ?: error("The Home Assistant server is missing")
        prefs.edit().remove(PENDING_STATE).remove(PENDING_SERVER).apply()
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("client_id", BuildConfig.OAUTH_CLIENT_ID_URL)
            .add("redirect_uri", REDIRECT_URI)
            .build()
        val request = Request.Builder().url("$server/auth/token").post(form).build()
        val payload = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Token exchange failed (${response.code})")
            JSONObject(response.body?.string() ?: error("Home Assistant returned an empty token response"))
        }
        val access = payload.optString("access_token")
        val refresh = payload.optString("refresh_token")
        if (access.isBlank() || refresh.isBlank()) error("Home Assistant did not return both access and refresh tokens")
        credentials.saveTokens(access, refresh, payload.optLong("expires_in", 1800))
        context.sendBroadcast(Intent(BridgeVoiceInteractionService.ACTION_CONFIGURATION_CHANGED).setPackage(context.packageName))
    }

    fun validAccessToken(baseUrl: String): String {
        if (!credentials.hasRefreshToken()) error("Sign in to Home Assistant first")
        val token = credentials.getAccessToken()
        if (token.isNotBlank() && credentials.getExpiresAt() > System.currentTimeMillis() / 1000 + 60) return token
        return refreshAccessToken(baseUrl)
    }

    private fun refreshAccessToken(baseUrl: String): String {
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", credentials.getRefreshToken())
            .add("client_id", BuildConfig.OAUTH_CLIENT_ID_URL)
            .build()
        val request = Request.Builder().url("${normalizeBaseUrl(baseUrl) ?: error("Invalid Home Assistant URL")}/auth/token").post(form).build()
        val payload = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Home Assistant session expired. Sign in again.")
            JSONObject(response.body?.string() ?: error("Home Assistant returned an empty token response"))
        }
        val access = payload.optString("access_token")
        if (access.isBlank()) error("Home Assistant did not return an access token")
        credentials.saveRefreshedAccessToken(access, payload.optLong("expires_in", 1800))
        return access
    }

    companion object {
        const val REDIRECT_URI = "voicebridge://auth-callback"
        private const val OAUTH_PREFS = "oauth_pending"
        private const val PENDING_STATE = "state"
        private const val PENDING_SERVER = "server"
    }
}
