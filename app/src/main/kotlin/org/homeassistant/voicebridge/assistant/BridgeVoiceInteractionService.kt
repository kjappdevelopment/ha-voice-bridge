package org.homeassistant.voicebridge.assistant

import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.util.Log

/** Android's selected-assistant entry point; local wake-word monitoring is attached here. */
class BridgeVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        Log.i(TAG, "Voice Bridge is ready as the selected Android assistant")
        // Wake-word monitoring starts here once a saved server and microphone permission exist.
    }

    fun openAssistantSession() {
        showSession(Bundle(), 0)
    }

    private companion object {
        const val TAG = "VoiceBridge"
    }
}
