package org.homeassistant.voicebridge.assistant

import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.os.Handler
import android.os.Looper
import android.util.Log

/** Creates a minimal voice-first session when Android invokes the selected assistant. */
class BridgeVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: android.os.Bundle?): VoiceInteractionSession = BridgeVoiceInteractionSession(this).also {
        activeSession = it
        (it as BridgeVoiceInteractionSession).setState(pendingState)
    }

    companion object {
        @Volatile private var activeSession: BridgeVoiceInteractionSession? = null
        @Volatile private var pendingState: String = BridgeVoiceInteractionSession.STATE_LISTENING
        private val mainHandler = Handler(Looper.getMainLooper())

        fun updateIndicator(state: String) {
            pendingState = state
            activeSession?.setState(state)
        }

        fun hideIndicator() {
            mainHandler.post {
                Log.i(TAG, "Finishing assistant chrome session")
                activeSession?.finish()
                activeSession = null
                pendingState = BridgeVoiceInteractionSession.STATE_LISTENING
            }
        }

        private const val TAG = "VoiceBridgeSession"
    }
}
