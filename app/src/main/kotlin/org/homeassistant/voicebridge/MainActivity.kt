package org.homeassistant.voicebridge

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.homeassistant.voicebridge.network.ConnectionProfile
import org.homeassistant.voicebridge.network.ConnectionProfileStore
import org.homeassistant.voicebridge.network.HomeAssistantDiscovery
import org.homeassistant.voicebridge.network.normalizeBaseUrl
import org.homeassistant.voicebridge.auth.CredentialStore
import org.homeassistant.voicebridge.assistant.AssistAudioClient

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
    private var tokenInput by mutableStateOf("")
    private var conversation by mutableStateOf("")
    private var talking by mutableStateOf(false)
    private var discoveryJob: Job? = null
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = if (granted) "Microphone is ready" else "Microphone permission is needed for voice input"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConnectionProfileStore(applicationContext)
        credentials = CredentialStore(applicationContext)
        profile = store.load()
        tokenInput = credentials.getAccessToken()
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
                        modifier = Modifier.fillMaxSize().padding(28.dp),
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
                                    value = tokenInput,
                                    onValueChange = { tokenInput = it },
                                    label = { Text("Home Assistant access token") },
                                    placeholder = { Text("Paste a long-lived access token") },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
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
                            OutlinedButton(onClick = ::requestAssistantRole) { Text("Set as tablet assistant") }
                        }
                        Button(onClick = ::startConversation, enabled = profile != null && !talking) {
                            Text(if (talking) "Listening…" else "Talk to Home Assistant")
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
        credentials.setAccessToken(tokenInput)
        status = "Saved. Your access token stays on this device."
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(Context.ROLE_SERVICE) as RoleManager
            if (roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                startActivity(roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
            } else {
                status = "Voice Bridge is already selected as the tablet assistant"
            }
        } else {
            startActivity(Intent("android.settings.VOICE_INPUT_SETTINGS"))
        }
    }

    private fun startConversation() {
        val saved = profile ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (tokenInput.isBlank()) { status = "Add a Home Assistant access token, then save the server"; return }
        credentials.setAccessToken(tokenInput)
        talking = true
        conversation = ""
        lifecycleScope.launch {
            try {
                val candidates = saved.candidates(store.currentWifiSsid()).ifEmpty { listOf(saved.primaryUrl) }
                val reachable = org.homeassistant.voicebridge.network.UrlReachability().firstReachable(candidates) ?: saved.primaryUrl
                val reply = AssistAudioClient(this@MainActivity).run(reachable, tokenInput) { message -> runOnUiThread { status = message } }
                conversation = reply
                status = "Ready"
            } catch (e: Exception) {
                status = e.message ?: "Voice request failed"
            } finally { talking = false }
        }
    }
}
