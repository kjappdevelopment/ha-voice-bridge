package org.homeassistant.voicebridge.auth

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.homeassistant.voicebridge.assistant.BridgeVoiceInteractionService

/** Handles the app-link return from Home Assistant's browser authorization page. */
class OAuthCallbackActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val callback = intent?.data
        if (callback == null) { finish(); return }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { HomeAssistantOAuth(applicationContext).complete(callback) }
            }
            val message = result.fold({ "Signed in to Home Assistant" }, { it.message ?: "Sign-in failed" })
            sendBroadcast(Intent(BridgeVoiceInteractionService.ACTION_CONFIGURATION_CHANGED)
                .setPackage(packageName).putExtra(EXTRA_MESSAGE, message))
            setResult(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED)
            finish()
        }
    }

    companion object { const val EXTRA_MESSAGE = "oauth_message" }
}
