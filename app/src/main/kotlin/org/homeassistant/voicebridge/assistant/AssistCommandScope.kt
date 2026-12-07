package org.homeassistant.voicebridge.assistant

/** Small safety shim: keep a named entity type from expanding into unrelated HA domains. */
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
        if (Regex("\\b(tv|television|media player|speaker)s?\\b").containsMatchIn(text)) domains += "media_player"
        if (Regex("\\b(vacuum|roomba)\\b").containsMatchIn(text)) domains += "vacuum"
        if (Regex("\\b(locks?|deadbolts?)\\b").containsMatchIn(text)) domains += "lock"
        if (Regex("\\b(garage door|blinds?|curtains?|covers?)\\b").containsMatchIn(text)) domains += "cover"
        if (Regex("\\b(thermostat|climate|hvac)\\b").containsMatchIn(text)) domains += "climate"
        if (domains.isEmpty() || Regex("\\b(everything|everything else|all devices|the whole room)\\b").containsMatchIn(text)) return utterance
        val names = domains.joinToString(", ") { "`$it`" }
        return "$utterance\n[Scope this request to $names entities only. Do not operate any other entity or device type unless the user explicitly named it.]"
    }
}
