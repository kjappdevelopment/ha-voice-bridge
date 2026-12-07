package org.homeassistant.voicebridge.assistant

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.homeassistant.voicebridge.network.requireSafeHomeAssistantUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Executes short, room-ambiguous light commands against the area of this HA device. */
class AreaScopedLightControl {
    private val http = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()

    fun executeIfSimpleRoomLightCommand(
        baseUrl: String,
        accessToken: String,
        deviceId: String?,
        utterance: String,
    ): String? {
        val action = parseSimpleAction(utterance) ?: return null
        val safeBaseUrl = requireSafeHomeAssistantUrl(baseUrl).trimEnd('/')
        val device = deviceId?.takeIf { it.isNotBlank() }
            ?: return "I couldn't determine this device's Home Assistant room, so I didn't change any lights."

        val template = """{% set device = ${JSONObject.quote(device)} %}{{ {"area_id": area_id(device), "area_name": area_name(device), "lights": area_entities(area_id(device)) | select("match", "^light\\.") | list} | to_json }}"""
        val area = postJson("$safeBaseUrl/api/template", accessToken, JSONObject().put("template", template))
        val areaId = area.optString("area_id").takeIf { it.isNotBlank() && it != "None" }
            ?: return "This device doesn't have a Home Assistant room assigned, so I didn't change any lights."
        val areaName = area.optString("area_name").takeIf { it.isNotBlank() && it != "None" } ?: areaId
        val lights = area.optJSONArray("lights") ?: JSONArray()
        val entities = (0 until lights.length())
            .mapNotNull { lights.optString(it).takeIf { entity -> entity.startsWith("light.") } }
        if (entities.isEmpty()) return "I couldn't find any lights in $areaName, so I didn't change anything."

        val service = if (action == LightAction.TURN_ON) "turn_on" else "turn_off"
        postJson(
            "$safeBaseUrl/api/services/light/$service",
            accessToken,
            JSONObject().put("entity_id", JSONArray(entities)),
        )
        return "${if (action == LightAction.TURN_ON) "Turned on" else "Turned off"} the lights in $areaName."
    }

    private fun postJson(url: String, token: String, payload: JSONObject): JSONObject {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", JSON_MEDIA_TYPE.toString())
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "Home Assistant request failed (${response.code})" }
            if (url.endsWith("/api/template")) JSONObject(body)
            else JSONObject().put("ok", true)
        }
    }

    private fun parseSimpleAction(utterance: String): LightAction? {
        val text = utterance.trim().replace(Regex("[.!?]+$"), "").trim()
        val match = Regex(
            "^(?:please\\s+)?(?:turn|switch)\\s+(on|off)\\s+(?:the\\s+)?(?:light|lights|lamp|lamps)(?:\\s+please)?$",
            RegexOption.IGNORE_CASE,
        ).matchEntire(text) ?: Regex(
            "^(?:please\\s+)?(?:turn|switch)\\s+(?:the\\s+)?(?:light|lights|lamp|lamps)\\s+(on|off)(?:\\s+please)?$",
            RegexOption.IGNORE_CASE,
        ).matchEntire(text) ?: return null
        return if (match.groupValues[1].equals("on", ignoreCase = true)) LightAction.TURN_ON else LightAction.TURN_OFF
    }

    private enum class LightAction { TURN_ON, TURN_OFF }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
