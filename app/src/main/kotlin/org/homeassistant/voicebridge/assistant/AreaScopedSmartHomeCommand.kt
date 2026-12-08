package org.homeassistant.voicebridge.assistant

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.homeassistant.voicebridge.network.requireSafeHomeAssistantUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Handles short, unqualified controls against only the originating HA device's area. */
class AreaScopedSmartHomeCommand {
    private val http = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()

    fun executeIfSimpleCommand(
        baseUrl: String,
        accessToken: String,
        deviceId: String?,
        utterance: String,
    ): String? {
        answerIfSimpleLightCount(baseUrl, accessToken, utterance)?.let { return it }
        val command = parseCommand(utterance) ?: return clarifyUnsupportedTypedCommand(utterance)
        val safeBaseUrl = requireSafeHomeAssistantUrl(baseUrl).trimEnd('/')
        val area = when {
            isWholeHomeRequest(utterance) -> resolveDomainEntities(safeBaseUrl, accessToken, command.target)
            else -> {
                val requestedArea = findNamedArea(safeBaseUrl, accessToken, utterance)
                when {
                    requestedArea != null -> resolveArea(safeBaseUrl, accessToken, requestedArea.id)
                        ?: return "I couldn't load the Home Assistant area ${requestedArea.name}. Which room did you mean?"
                    mentionsUnresolvedLocation(utterance) || hasUnresolvedAreaPrefix(command) -> return "I couldn't match that room to a Home Assistant area. Which room did you mean?"
                    deviceId.isNullOrBlank() -> return "I couldn't determine this device's Home Assistant room. Which room or device did you mean?"
                    else -> resolveArea(safeBaseUrl, accessToken, deviceId)
                        ?: return "This device has no Home Assistant room assigned. Which room or device did you mean?"
                }
            }
        }
        val matches = area.entities.filter(command.target::matches)
        if (matches.isEmpty()) {
            val location = if (area.name == WHOLE_HOME) "the home" else area.name
            return "I couldn't find a ${command.target.label} in $location. Which device did you mean?"
        }

        val service = command.service ?: return when (command.target) {
            TargetType.LOCK -> "For a lock, should I lock it or unlock it?"
            TargetType.COVER, TargetType.VALVE -> "Should I open it or close it?"
            TargetType.CLIMATE -> "For the thermostat, what temperature or mode should I set?"
            else -> "What action should I take on the ${command.target.label}?"
        }

        val serviceData = if (service == "set_hvac_mode") JSONObject().put("hvac_mode", "off") else JSONObject()
        callService(safeBaseUrl, accessToken, command.target.domain, service, matches.map { it.entityId }, serviceData)
        return "Done."
    }

    private fun answerIfSimpleLightCount(baseUrl: String, token: String, utterance: String): String? {
        val match = LIGHT_COUNT_QUERY.matchEntire(utterance.trim().replace(Regex("[.!?]+$"), "").trim()) ?: return null
        val desiredState = when (match.groupValues[1].lowercase()) {
            "off", "turned off" -> "off"
            else -> "on"
        }
        val snapshot = readLightSnapshot(requireSafeHomeAssistantUrl(baseUrl).trimEnd('/'), token)
        val areaName = snapshot.areas
            .filter { normalize(utterance).contains(normalize(it.name)) }
            .maxByOrNull { it.name.length }
            ?.name
        val lights = snapshot.lights.filter { areaName == null || it.areaName.equals(areaName, ignoreCase = true) }
        val count = lights.count { it.state == desiredState }
        val location = areaName?.let { " in $it" } ?: " in the home"
        return if (count == 1) "One light is $desiredState$location." else "$count lights are $desiredState$location."
    }

    private fun readLightSnapshot(baseUrl: String, token: String): LightSnapshot {
        val template = """{% set ns = namespace(areas=[], lights=[]) %}{% for area in areas() %}{% set ns.areas = ns.areas + [{"id": area, "name": area_name(area)}] %}{% endfor %}{% for light in states.light %}{% set ns.lights = ns.lights + [{"entity_id": light.entity_id, "state": light.state, "area_name": area_name(light.entity_id) or ""}] %}{% endfor %}{{ {"areas": ns.areas, "lights": ns.lights} | to_json }}"""
        val json = JSONObject(post(baseUrl, token, "/api/template", JSONObject().put("template", template)))
        val areas = json.optJSONArray("areas") ?: JSONArray()
        val lights = json.optJSONArray("lights") ?: JSONArray()
        return LightSnapshot(
            areas = (0 until areas.length()).mapNotNull { index ->
                val row = areas.optJSONObject(index) ?: return@mapNotNull null
                val id = row.nullableString("id") ?: return@mapNotNull null
                AreaRef(id, row.nullableString("name") ?: id)
            },
            lights = (0 until lights.length()).mapNotNull { index ->
                val row = lights.optJSONObject(index) ?: return@mapNotNull null
                val entityId = row.nullableString("entity_id") ?: return@mapNotNull null
                LightState(entityId, row.nullableString("state").orEmpty(), row.nullableString("area_name").orEmpty())
            },
        )
    }

    private fun findNamedArea(baseUrl: String, token: String, utterance: String): AreaRef? {
        val template = """{% set ns = namespace(areas=[]) %}{% for area in areas() %}{% set ns.areas = ns.areas + [{"id": area, "name": area_name(area)}] %}{% endfor %}{{ ns.areas | to_json }}"""
        val rows = JSONArray(post(baseUrl, token, "/api/template", JSONObject().put("template", template)))
        val text = normalize(utterance)
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val id = row.nullableString("id") ?: return@mapNotNull null
            val name = row.nullableString("name") ?: return@mapNotNull null
            AreaRef(id, name).takeIf { normalize(name).isNotBlank() && text.contains(normalize(name)) }
        }.maxByOrNull { it.name.length }
    }

    private fun resolveDomainEntities(baseUrl: String, token: String, target: TargetType): ResolvedArea {
        val template = """{% set ns = namespace(entities=[]) %}{% for entity in states.${target.domain} %}{% set ns.entities = ns.entities + [{"entity_id": entity.entity_id, "name": state_attr(entity.entity_id, "friendly_name") or entity.entity_id, "device_class": state_attr(entity.entity_id, "device_class") or "", "device_id": device_id(entity.entity_id) or ""}] %}{% endfor %}{{ ns.entities | to_json }}"""
        val rows = JSONArray(post(baseUrl, token, "/api/template", JSONObject().put("template", template)))
        val entities = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val entityId = row.nullableString("entity_id") ?: return@mapNotNull null
            Entity(entityId, row.nullableString("name") ?: entityId, row.nullableString("device_class").orEmpty(), row.nullableString("device_id") ?: entityId)
        }
        return ResolvedArea(WHOLE_HOME, WHOLE_HOME, entities)
    }

    private fun isWholeHomeRequest(utterance: String): Boolean = WHOLE_HOME_PATTERN.containsMatchIn(utterance)

    private fun mentionsUnresolvedLocation(utterance: String): Boolean =
        LOCATION_PATTERN.containsMatchIn(utterance) && !isWholeHomeRequest(utterance)

    private fun hasUnresolvedAreaPrefix(command: ParsedCommand): Boolean {
        val subject = normalize(command.subject)
        val targetPhrase = command.target.phrases.sortedByDescending { it.length }
            .firstOrNull { subject == it || subject.endsWith(" $it") }
            ?: return false
        val prefix = subject.removeSuffix(targetPhrase).trim().split(' ')
            .filterNot { it in setOf("the", "all", "every", "of") }
            .joinToString(" ")
        return prefix.isNotBlank()
    }

    private fun normalize(text: String): String = text.lowercase().replace(Regex("[^a-z0-9 ]"), " ").trim().replace(Regex("\\s+"), " ")

    private fun resolveArea(baseUrl: String, token: String, areaLookup: String): ResolvedArea? {
        val template = """{% set lookup = ${JSONObject.quote(areaLookup)} %}{% set area = area_id(lookup) %}{% set ns = namespace(entities=[]) %}{% for entity in area_entities(area) %}{% set ns.entities = ns.entities + [{"entity_id": entity, "name": state_attr(entity, "friendly_name") or entity, "device_class": state_attr(entity, "device_class") or "", "device_id": device_id(entity) or ""}] %}{% endfor %}{{ {"area_id": area, "area_name": area_name(lookup), "entities": ns.entities} | to_json }}"""
        val rendered = post(baseUrl, token, "/api/template", JSONObject().put("template", template))
        val json = runCatching { JSONObject(rendered) }.getOrNull() ?: return null
        val areaId = json.nullableString("area_id") ?: return null
        val areaName = json.nullableString("area_name") ?: areaId
        val entitiesJson = json.optJSONArray("entities") ?: JSONArray()
        val entities = (0 until entitiesJson.length()).mapNotNull { index ->
            val entity = entitiesJson.optJSONObject(index) ?: return@mapNotNull null
            val entityId = entity.nullableString("entity_id") ?: return@mapNotNull null
            Entity(
                entityId = entityId,
                name = entity.nullableString("name") ?: entityId,
                deviceClass = entity.nullableString("device_class").orEmpty(),
                deviceId = entity.nullableString("device_id") ?: entityId,
            )
        }
        return ResolvedArea(areaId, areaName, entities)
    }

    private fun callService(
        baseUrl: String,
        token: String,
        domain: String,
        service: String,
        entityIds: List<String>,
        serviceData: JSONObject = JSONObject(),
    ) {
        check(entityIds.isNotEmpty()) { "Refusing a Home Assistant service call with no explicit entities" }
        post(
            baseUrl,
            token,
            "/api/services/$domain/$service",
            JSONObject(serviceData.toString()).put("entity_id", JSONArray(entityIds)),
        )
    }

    private fun post(baseUrl: String, token: String, path: String, payload: JSONObject): String {
        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", JSON_MEDIA_TYPE.toString())
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "Home Assistant request failed (${response.code})" }
            body
        }
    }

    private fun parseCommand(utterance: String): ParsedCommand? {
        val text = utterance.trim().replace(Regex("[.!?]+$"), "").trim()
        val forms = listOf(
            Regex("^(?:(?:please|can you|could you|would you)\\s+)?(?:turn|switch|power)\\s+(on|off)\\s+(?:the\\s+)?(.+?)(?:\\s+please)?$", RegexOption.IGNORE_CASE) to true,
            Regex("^(?:(?:please|can you|could you|would you)\\s+)?(?:turn|switch|power)\\s+(?:the\\s+)?(.+?)\\s+(on|off)(?:\\s+please)?$", RegexOption.IGNORE_CASE) to false,
        )
        for ((regex, verbFirst) in forms) {
            val match = regex.matchEntire(text) ?: continue
            val action = if (verbFirst) match.groupValues[1].lowercase() else match.groupValues[2].lowercase()
            val noun = if (verbFirst) match.groupValues[2] else match.groupValues[1]
            val target = TargetType.fromPhrase(noun) ?: continue
            val service = target.toggleService(action)
            return ParsedCommand(target, service, noun)
        }

        val special = Regex("^(?:(?:please|can you|could you|would you)\\s+)?(lock|unlock|open|close|start|stop|pause)\\s+(?:the\\s+)?(.+?)(?:\\s+please)?$", RegexOption.IGNORE_CASE)
            .matchEntire(text) ?: return null
        val action = special.groupValues[1].lowercase()
        val noun = special.groupValues[2]
        val target = when {
            noun.trim().equals("door", true) && action in setOf("lock", "unlock") -> TargetType.LOCK
            noun.trim().equals("door", true) && action in setOf("open", "close") -> TargetType.COVER
            else -> TargetType.fromPhrase(noun)
        } ?: return null
        val service = when (action) {
            "lock" -> if (target == TargetType.LOCK) "lock" else return null
            "unlock" -> if (target == TargetType.LOCK) "unlock" else return null
            "open" -> when (target) {
                TargetType.COVER -> "open_cover"
                TargetType.VALVE -> "open_valve"
                else -> return null
            }
            "close" -> when (target) {
                TargetType.COVER -> "close_cover"
                TargetType.VALVE -> "close_valve"
                else -> return null
            }
            "start" -> if (target == TargetType.VACUUM) "start" else return null
            "stop" -> if (target == TargetType.VACUUM) "stop" else return null
            "pause" -> if (target == TargetType.VACUUM) "pause" else return null
            else -> return null
        }
        return ParsedCommand(target, service, noun)
    }

    private fun clarifyUnsupportedTypedCommand(utterance: String): String? {
        val text = utterance.trim()
        val hasAction = Regex(
            "^(?:(?:please|can you|could you|would you)\\s+)?(?:turn|switch|power|dim|brighten|increase|decrease|open|close|lock|unlock|start|stop|pause|resume|set|activate|deactivate|arm|disarm)\\b",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(text)
        if (!hasAction) return null
        val target = TargetType.findMentioned(text) ?: return null
        return "I found the ${target.label} type in this room, but I couldn't safely interpret that action. Please be more specific; I didn't change anything."
    }

    private data class ResolvedArea(val id: String, val name: String, val entities: List<Entity>)
    private data class AreaRef(val id: String, val name: String)
    private data class LightState(val entityId: String, val state: String, val areaName: String)
    private data class LightSnapshot(val areas: List<AreaRef>, val lights: List<LightState>)
    private data class Entity(val entityId: String, val name: String, val deviceClass: String, val deviceId: String) {
        val domain: String get() = entityId.substringBefore('.')
    }
    private data class ParsedCommand(val target: TargetType, val service: String?, val subject: String)

    private enum class TargetType(
        val label: String,
        val domain: String,
        val phrases: Set<String>,
        val matcher: (Entity) -> Boolean,
    ) {
        LIGHT("light", "light", setOf("light", "lights", "lamp", "lamps"), { it.domain == "light" }),
        FAN("fan", "fan", setOf("fan", "fans"), { it.domain == "fan" }),
        SWITCH("switch", "switch", setOf("switch", "switches", "outlet", "outlets", "plug", "plugs"), { it.domain == "switch" }),
        TV("TV", "media_player", setOf("tv", "tvs", "television", "televisions"), {
            it.domain == "media_player" && (it.deviceClass.equals("tv", true) || Regex("\\b(tv|television)\\b", RegexOption.IGNORE_CASE).containsMatchIn(it.name))
        }),
        SPEAKER("speaker", "media_player", setOf("speaker", "speakers"), {
            it.domain == "media_player" && (it.deviceClass.equals("speaker", true) || Regex("\\b(speaker|soundbar)\\b", RegexOption.IGNORE_CASE).containsMatchIn(it.name))
        }),
        MEDIA_PLAYER("media player", "media_player", setOf("media player", "media players"), { it.domain == "media_player" }),
        LOCK("lock", "lock", setOf("lock", "locks", "door", "doors", "front door", "front doors", "door lock", "door locks"), { it.domain == "lock" }),
        COVER("cover", "cover", setOf("cover", "covers", "blind", "blinds", "curtain", "curtains", "garage door", "garage doors"), { it.domain == "cover" }),
        VALVE("valve", "valve", setOf("valve", "valves"), { it.domain == "valve" }),
        VACUUM("vacuum", "vacuum", setOf("vacuum", "roomba"), { it.domain == "vacuum" }),
        CLIMATE("thermostat", "climate", setOf("thermostat", "thermostats", "climate", "hvac", "heater", "heaters"), { it.domain == "climate" }),
        HUMIDIFIER("humidifier", "humidifier", setOf("humidifier", "humidifiers"), { it.domain == "humidifier" }),
        WATER_HEATER("water heater", "water_heater", setOf("water heater", "water heaters"), { it.domain == "water_heater" }),
        SIREN("siren", "siren", setOf("siren", "sirens", "alarm siren", "alarm sirens"), { it.domain == "siren" }),

        ;

        fun matches(entity: Entity): Boolean = matcher(entity)

        fun toggleService(action: String): String? = when (this) {
            LIGHT, FAN, SWITCH, TV, SPEAKER, MEDIA_PLAYER, HUMIDIFIER, WATER_HEATER, SIREN -> if (action == "on") "turn_on" else "turn_off"
            VACUUM -> if (action == "on") "start" else "stop"
            CLIMATE -> if (action == "off") "set_hvac_mode" else null
            LOCK, COVER, VALVE -> null
        }

        companion object {
            fun fromPhrase(value: String): TargetType? {
                val phrase = value.trim().lowercase().replace(Regex("\\s+"), " ")
                return entries.firstOrNull { phrase in it.phrases }
                    ?: entries.firstOrNull { target -> target.phrases.any { phrase.endsWith(" $it") } }
            }

            fun findMentioned(value: String): TargetType? {
                val text = value.lowercase()
                return entries.firstOrNull { target ->
                    target.phrases.any { phrase ->
                        Regex("\\b${Regex.escape(phrase)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
                    }
                }
            }
        }
    }

    private fun JSONObject.nullableString(key: String): String? = when (val value = opt(key)) {
        null, JSONObject.NULL -> null
        else -> value.toString().takeIf { it.isNotBlank() && it != "None" && it != "null" }
    }

    companion object {
        private const val WHOLE_HOME = "Entire home"
        private val LIGHT_COUNT_QUERY = Regex("(?i)^(?:how many|count)(?: of)?(?: the)? lights? (?:are )?(on|off|turned on|turned off)(?: in (?:the )?(.+))?$")
        private val WHOLE_HOME_PATTERN = Regex("(?i)\\b(?:whole (?:house|home)|entire (?:house|home)|everywhere|all (?:of )?(?:the )?(?:lights?|rooms|house|home)|in the whole (?:house|home)|throughout the house|(?:house|home)wide|(?:the )?(?:house|home) lights?)\\b")
        private val LOCATION_PATTERN = Regex("(?i)\\b(?:in|to)\\s+(?:the\\s+)?[a-z0-9 -]+$")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
