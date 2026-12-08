package org.homeassistant.voicebridge.assistant

/** Safety instructions for smart-home requests that are handled by the HA conversation agent. */
object AssistCommandScope {
    fun stripWakeWord(transcript: String): String = transcript
        .replaceFirst(Regex("(?i)^\\s*(?:hey\\s+)?jarvis\\b[,:;.!?\\s-]*"), "")
        .trim()

    fun constrain(utterance: String): String {
        if (!Regex("\\b(turn|switch|set|open|close|lock|unlock|dim|brighten|increase|decrease|start|stop|pause|resume|play|arm|disarm|activate|deactivate)\\b", RegexOption.IGNORE_CASE).containsMatchIn(utterance)) {
            return utterance
        }
        val text = utterance.lowercase()
        val domains = linkedSetOf<String>()
        if (Regex("\\b(lights?|lamps?)\\b").containsMatchIn(text)) domains += "light"
        if (Regex("\\b(fans?)\\b").containsMatchIn(text) && !Regex("\\b(?:ceiling )?fan light\\b").containsMatchIn(text)) domains += "fan"
        if (Regex("\\b(switch(?:es)?|outlets?|plugs?)\\b").containsMatchIn(text)) domains += "switch"
        if (Regex("\\b(tv|tvs|television|televisions|media players?|speakers?)\\b").containsMatchIn(text)) domains += "media_player"
        if (Regex("\\b(vacuum|roomba)\\b").containsMatchIn(text)) domains += "vacuum"
        if (Regex("\\b(locks?|deadbolts?)\\b").containsMatchIn(text)) domains += "lock"
        if (Regex("\\b(garage door|blinds?|curtains?|covers?)\\b").containsMatchIn(text)) domains += "cover"
        if (Regex("\\b(thermostat|climate|hvac)\\b").containsMatchIn(text)) domains += "climate"
        if (Regex("\\b(humidifiers?|water heaters?|sirens?|valves?)\\b").containsMatchIn(text)) {
            if (Regex("\\bhumidifiers?\\b").containsMatchIn(text)) domains += "humidifier"
            if (Regex("\\bwater heaters?\\b").containsMatchIn(text)) domains += "water_heater"
            if (Regex("\\bsirens?\\b").containsMatchIn(text)) domains += "siren"
            if (Regex("\\bvalves?\\b").containsMatchIn(text)) domains += "valve"
        }
        if (domains.isEmpty() || Regex("\\b(everything|everything else|all devices|the whole room)\\b").containsMatchIn(text)) return utterance
        val names = domains.joinToString(", ") { "`$it`" }
        return "$utterance\n[Home control safety: perform only the requested action on $names entities. If the user names a room, target that room even when it differs from the device area. For an unqualified control command, use the area assigned to the device that started this Assist run; if there is no matching entity there, ask for clarification without changing anything. For unqualified questions about home state or counts, use the whole home unless the user names a room. After a successful action, respond exactly: Done.]"
    }

    fun withConversationalVoice(utterance: String): String = "$utterance\n[Voice response style: Sound like a familiar, thoughtful home assistant: warm, relaxed, and natural, without being overly familiar or formal. Answer directly and keep ordinary answers to one or two short sentences. Skip generic greetings, sign-offs, and follow-up questions unless clarification is needed. Use current Home Assistant state for factual home questions. Say temperatures with the unit spelled out, and read numeric ranges as “from X to Y”.]"
}
