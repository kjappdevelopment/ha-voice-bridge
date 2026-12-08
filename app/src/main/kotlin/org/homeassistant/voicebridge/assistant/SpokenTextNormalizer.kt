package org.homeassistant.voicebridge.assistant

/** Rewrites common written measurement forms into text that the configured TTS voice reads naturally. */
internal object SpokenTextNormalizer {
    private val numericRange = Regex("(?<![\\p{L}\\d])(-?\\d{1,3}(?:\\.\\d+)?)\\s*[-–—]\\s*(-?\\d{1,3}(?:\\.\\d+)?)(?![\\p{L}\\d])")
    private val fahrenheit = Regex("(?i)(?<![\\p{L}\\d])(-?\\d+(?:\\.\\d+)?)\\s*(?:°|['′])?\\s*(?:degrees?\\s*)?(?:F|fahrenheit)\\b")
    private val celsius = Regex("(?i)(?<![\\p{L}\\d])(-?\\d+(?:\\.\\d+)?)\\s*(?:°|['′])?\\s*(?:degrees?\\s*)?(?:C|celsius)\\b")

    fun normalize(text: String): String {
        val withSpokenRanges = numericRange.replace(text) { match ->
            "from ${match.groupValues[1]} to ${match.groupValues[2]}"
        }
        val withFahrenheit = fahrenheit.replace(withSpokenRanges) { "${it.groupValues[1]} degrees Fahrenheit" }
        return celsius.replace(withFahrenheit) { "${it.groupValues[1]} degrees Celsius" }
    }
}
