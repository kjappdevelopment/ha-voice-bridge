package org.homeassistant.voicebridge.auth

import android.content.Context
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.homeassistant.voicebridge.BuildConfig
import org.homeassistant.voicebridge.network.requireSafeHomeAssistantUrl
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Registers this Voice Bridge install as an area-assignable Home Assistant mobile_app device. */
class MobileAppRegistration(context: Context) {
    private val credentials = CredentialStore(context.applicationContext)
    private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()

    fun ensureRegistered(baseUrl: String, accessToken: String, requestedName: String): String {
        val server = requireSafeHomeAssistantUrl(baseUrl)
        val name = requestedName.trim().ifBlank { Build.MODEL.ifBlank { "Android device" } }
        val existingDeviceId = credentials.registeredDeviceId(server)
        if (existingDeviceId.isNotBlank() && credentials.registeredDeviceName(server) == name) {
            return existingDeviceId
        }

        val registration = JSONObject()
            .put("app_id", APP_ID)
            .put("app_name", APP_NAME)
            .put("app_version", BuildConfig.VERSION_NAME)
            .put("device_id", credentials.deviceId())
            .put("device_name", name)
            .put("manufacturer", Build.MANUFACTURER.ifBlank { "Unknown" })
            .put("model", Build.MODEL.ifBlank { "Android device" })
            .put("os_name", "Android")
            .put("os_version", Build.VERSION.RELEASE.orEmpty())
            .put("supports_encryption", false)
        val registered = postJson("$server/api/mobile_app/registrations", registration, accessToken)
        val webhookId = registered.optString("webhook_id")
        check(webhookId.isNotBlank()) { "Home Assistant did not return a Voice Bridge webhook" }

        // The webhook response includes the Home Assistant device registry ID used by Assist.
        val config = postJson("$server/api/webhook/$webhookId", JSONObject().put("type", "get_config"), null)
        val hassDeviceId = config.optString("hass_device_id")
        check(hassDeviceId.isNotBlank()) { "Home Assistant did not return the Voice Bridge device ID" }
        credentials.saveMobileAppRegistration(server, webhookId, hassDeviceId, name)
        return hassDeviceId
    }

    private fun postJson(url: String, payload: JSONObject, accessToken: String?): JSONObject {
        val body = payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val builder = Request.Builder().url(url).post(body).header("Content-Type", "application/json")
        accessToken?.let { builder.header("Authorization", "Bearer $it") }
        return http.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful) { "Home Assistant device registration failed (${response.code})" }
            JSONObject(response.body?.string() ?: error("Home Assistant returned an empty registration response"))
        }
    }

    companion object {
        private const val APP_ID = "org.homeassistant.voicebridge"
        private const val APP_NAME = "Voice Bridge"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
