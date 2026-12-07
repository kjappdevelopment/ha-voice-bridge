package org.homeassistant.voicebridge.network

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject

/** Home Assistant addresses and the local network that should use the internal address. */
data class ConnectionProfile(
    val name: String,
    val primaryUrl: String,
    val internalUrl: String = "",
    val externalUrl: String = "",
    val homeWifiSsids: Set<String> = emptySet(),
    val alternateUrls: List<String> = emptyList(),
) {
    fun candidates(currentSsid: String?): List<String> {
        val localFirst = currentSsid != null && homeWifiSsids.any { it.equals(currentSsid, ignoreCase = true) }
        val preferred = if (localFirst) listOf(internalUrl, primaryUrl, externalUrl) else listOf(externalUrl, primaryUrl, internalUrl)
        return (preferred + alternateUrls).mapNotNull(::normalizeBaseUrl).distinct()
    }
}

/** Persists non-secret connection routing information for one Home Assistant instance. */
class ConnectionProfileStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun load(): ConnectionProfile? {
        val raw = preferences.getString(PROFILE, null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            ConnectionProfile(
                name = json.optString("name", "Home Assistant"),
                primaryUrl = json.optString("primaryUrl"),
                internalUrl = json.optString("internalUrl"),
                externalUrl = json.optString("externalUrl"),
                homeWifiSsids = json.optJSONArray("homeWifiSsids").toStringSet(),
                alternateUrls = json.optJSONArray("alternateUrls").toStringList(),
            )
        }.getOrNull()?.takeIf { it.primaryUrl.isNotBlank() }
    }

    fun save(profile: ConnectionProfile) {
        val json = JSONObject()
            .put("name", profile.name)
            .put("primaryUrl", profile.primaryUrl)
            .put("internalUrl", profile.internalUrl)
            .put("externalUrl", profile.externalUrl)
            .put("homeWifiSsids", JSONArray(profile.homeWifiSsids.toList()))
            .put("alternateUrls", JSONArray(profile.alternateUrls))
        preferences.edit().putString(PROFILE, json.toString()).apply()
    }

    fun currentWifiSsid(): String? = runCatching {
        @Suppress("DEPRECATION")
        val ssid = (preferencesContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo.ssid
        ssid?.removePrefix("\"")?.removeSuffix("\"")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    }.getOrNull()

    private val preferencesContext = context.applicationContext

    private companion object {
        const val PREFERENCES = "connection_profile"
        const val PROFILE = "profile"
    }
}

/** Normalizes a Home Assistant base URL and rejects non-HTTP schemes. */
fun normalizeBaseUrl(value: String): String? {
    val trimmed = value.trim().trimEnd('/')
    if (trimmed.isBlank()) return null
    val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
    val uri = runCatching { android.net.Uri.parse(withScheme) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
    return uri.buildUpon().encodedPath(uri.encodedPath?.trimEnd('/').orEmpty()).clearQuery().fragment(null).build().toString().trimEnd('/')
}

private fun JSONArray?.toStringSet(): Set<String> = buildList {
    if (this@toStringSet == null) return@buildList
    for (index in 0 until this@toStringSet.length()) this@toStringSet.optString(index).takeIf { it.isNotBlank() }?.let(::add)
}.toSet()

private fun JSONArray?.toStringList(): List<String> = buildList {
    if (this@toStringList == null) return@buildList
    for (index in 0 until this@toStringList.length()) this@toStringList.optString(index).takeIf { it.isNotBlank() }?.let(::add)
}
