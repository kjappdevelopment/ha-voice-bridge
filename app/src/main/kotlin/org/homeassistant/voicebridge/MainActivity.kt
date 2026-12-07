package org.homeassistant.voicebridge

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.homeassistant.voicebridge.network.ConnectionProfile
import org.homeassistant.voicebridge.network.ConnectionProfileStore
import org.homeassistant.voicebridge.network.HomeAssistantDiscovery
import org.homeassistant.voicebridge.network.normalizeBaseUrl
import org.homeassistant.voicebridge.auth.CredentialStore
import org.homeassistant.voicebridge.auth.HomeAssistantOAuth
import org.homeassistant.voicebridge.assistant.AssistAudioClient
import org.homeassistant.voicebridge.assistant.BridgeVoiceInteractionService

/** Configuration screen and explicit push-to-talk entry point. */
class MainActivity : ComponentActivity() {
    private lateinit var store: ConnectionProfileStore
    private lateinit var credentials: CredentialStore
    private var profile by mutableStateOf<ConnectionProfile?>(null)
    private var discovered by mutableStateOf<List<ConnectionProfile>>(emptyList())
    private var status by mutableStateOf("Set up a Home Assistant connection")
    private var urlInput by mutableStateOf("")
    private var internalInput by mutableStateOf("")
    private var externalInput by mutableStateOf("")
    private var wifiInput by mutableStateOf("")
    private var deviceNameInput by mutableStateOf("")
    private var conversation by mutableStateOf("")
    private var talking by mutableStateOf(false)
    private var assistantSelected by mutableStateOf(false)
    private var wifiRoutingAllowed by mutableStateOf(false)
    private var discoveryJob: Job? = null
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = if (granted) "Microphone is ready" else "Microphone permission is needed for voice input"
        if (granted) sendBroadcast(Intent(BridgeVoiceInteractionService.ACTION_CONFIGURATION_CHANGED).setPackage(packageName))
    }
    private val wifiPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        wifiRoutingAllowed = granted
        status = if (granted) "Wi-Fi based server routing is enabled" else "Wi-Fi routing will use URL reachability instead"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConnectionProfileStore(applicationContext)
        credentials = CredentialStore(applicationContext)
        deviceNameInput = credentials.deviceName().ifBlank {
            Settings.Global.getString(contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL
        }
        profile = store.load()
        profile?.let {
            urlInput = it.primaryUrl
            internalInput = it.internalUrl
            externalInput = it.externalUrl
            wifiInput = it.homeWifiSsids.joinToString(", ")
        }
        startDiscovery()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFF62D7BE),
                background = Color(0xFF0B1116),
                surface = Color(0xFF141D24),
                onPrimary = Color(0xFF07110F),
                onBackground = Color(0xFFEAF2F5),
                onSurface = Color(0xFFEAF2F5),
            )) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        Text("VOICE BRIDGE", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Text("Your voice, your Home Assistant", style = MaterialTheme.typography.headlineMedium)
                        Text(status, style = MaterialTheme.typography.bodyLarge, color = Color(0xFFB8C7CE))
                        if (conversation.isNotBlank()) Text(conversation, style = MaterialTheme.typography.titleMedium)
                        Card(shape = RoundedCornerShape(20.dp)) {
                            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedTextField(
                                    value = urlInput,
                                    onValueChange = { urlInput = it },
                                    label = { Text("Home Assistant URL") },
                                    placeholder = { Text("http://homeassistant.local:8123") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = internalInput,
                                    onValueChange = { internalInput = it },
                                    label = { Text("Internal URL (optional)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = externalInput,
                                    onValueChange = { externalInput = it },
                                    label = { Text("External URL (optional)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = wifiInput,
                                    onValueChange = { wifiInput = it },
                                    label = { Text("Home Wi-Fi names (comma-separated)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = deviceNameInput,
                                    onValueChange = { deviceNameInput = it },
                                    label = { Text("Device name in Home Assistant") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (wifiInput.split(',').any { it.isNotBlank() } && !wifiRoutingAllowed) {
                                    OutlinedButton(onClick = { wifiPermission.launch(wifiPermissionName()) }) {
                                        Text("Allow nearby Wi-Fi access for routing")
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(onClick = ::saveProfile) { Text("Save server") }
                                    OutlinedButton(onClick = ::startDiscovery) { Text("Discover") }
                                }
                            }
                        }
                        if (discovered.isNotEmpty()) {
                            Text("Found on this network", style = MaterialTheme.typography.titleMedium)
                            discovered.take(4).forEach { found ->
                                OutlinedButton(onClick = { urlInput = found.primaryUrl; status = "Selected ${found.name}" }) {
                                    Text("${found.name}  ·  ${found.primaryUrl}")
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = ::requestMicrophone) { Text("Enable microphone") }
                            OutlinedButton(onClick = ::requestAssistantRole) { Text("Choose tablet assistant") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = ::beginOAuth, enabled = profile != null) { Text(if (credentials.isSignedIn()) "Sign in again" else "Sign in to Home Assistant") }
                            if (credentials.isSignedIn()) OutlinedButton(onClick = {
                                credentials.clear()
                                sendBroadcast(Intent(BridgeVoiceInteractionService.ACTION_CONFIGURATION_CHANGED).setPackage(packageName))
                                status = "Signed out"
                            }) { Text("Sign out") }
                        }
                        Button(onClick = ::startConversation, enabled = profile != null && !talking && !assistantSelected) {
                            Text(when { talking -> "Listening…"; assistantSelected -> "Say Hey Jarvis"; else -> "Talk to Home Assistant" })
                        }
                    }
                }
            }
        }
    }

    private fun saveProfile() {
        val primary = normalizeBaseUrl(urlInput)
        if (primary == null) {
            status = "Enter a valid Home Assistant URL"
            return
        }
        val current = ConnectionProfile(
            name = "Home Assistant",
            primaryUrl = primary,
            internalUrl = normalizeBaseUrl(internalInput).orEmpty(),
            externalUrl = normalizeBaseUrl(externalInput).orEmpty(),
            homeWifiSsids = wifiInput.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet(),
        )
        profile = current
        store.save(current)
        credentials.saveDeviceName(deviceNameInput)
        sendBroadcast(Intent(BridgeVoiceInteractionService.ACTION_CONFIGURATION_CHANGED).setPackage(packageName))
        status = "Saved Home Assistant connection"
    }

    private fun startDiscovery() {
        discoveryJob?.cancel()
        status = "Looking for Home Assistant on this network…"
        discoveryJob = lifecycleScope.launch {
            HomeAssistantDiscovery(this@MainActivity).discover()
                .catch { status = "Discovery is unavailable; enter a URL to continue" }
                .collect { candidate ->
                    if (discovered.none { it.primaryUrl == candidate.primaryUrl }) discovered = discovered + candidate
                    if (urlInput.isBlank()) urlInput = candidate.primaryUrl
                }
        }
    }

    private fun requestMicrophone() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            status = "Microphone is ready"
        } else {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun requestAssistantRole() {
        if (assistantSelected) {
            status = "Voice Bridge is already selected as the tablet assistant"
            return
        }
        startActivity(Intent("android.settings.MANAGE_DEFAULT_APPS_SETTINGS"))
    }

    private fun startConversation() {
        val saved = profile ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!credentials.isSignedIn()) { status = "Sign in to Home Assistant first"; return }
        talking = true
        conversation = ""
        lifecycleScope.launch {
            try {
                val candidates = saved.candidates(store.currentWifiSsid()).ifEmpty { listOf(saved.primaryUrl) }
                val reachable = org.homeassistant.voicebridge.network.UrlReachability().firstReachable(candidates) ?: candidates.first()
                val accessToken = withContext(Dispatchers.IO) { HomeAssistantOAuth(applicationContext).validAccessToken(reachable) }
                val hassDeviceId = withContext(Dispatchers.IO) {
                    runCatching {
                        org.homeassistant.voicebridge.auth.MobileAppRegistration(applicationContext).ensureRegistered(
                            reachable,
                            accessToken,
                            credentials.deviceName().ifBlank { Build.MODEL },
                        )
                    }.getOrNull()
                }
                val reply = AssistAudioClient(this@MainActivity).run(
                    reachable,
                    accessToken,
                    onStatus = { message -> runOnUiThread { status = message } },
                    deviceId = hassDeviceId,
                )
                conversation = reply
                status = "Ready"
            } catch (e: Exception) {
                status = e.message ?: "Voice request failed"
            } finally { talking = false }
        }
    }

    private fun beginOAuth() {
        val current = profile ?: return
        runCatching { HomeAssistantOAuth(this).begin(current.primaryUrl) }
            .onFailure { status = it.message ?: "Could not start Home Assistant sign-in" }
    }

    override fun onResume() {
        super.onResume()
        wifiRoutingAllowed = ContextCompat.checkSelfPermission(this, wifiPermissionName()) == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = getSystemService(Context.ROLE_SERVICE) as RoleManager
            assistantSelected = roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && roles.isRoleHeld(RoleManager.ROLE_ASSISTANT)
        }
        if (::credentials.isInitialized && credentials.isSignedIn()) status = "Signed in to Home Assistant"
    }

    private fun wifiPermissionName(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.NEARBY_WIFI_DEVICES
    } else {
        Manifest.permission.ACCESS_FINE_LOCATION
    }
}
