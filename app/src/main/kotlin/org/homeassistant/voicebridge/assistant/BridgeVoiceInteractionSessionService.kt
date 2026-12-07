package org.homeassistant.voicebridge.assistant

import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/** Creates a minimal voice-first session when Android invokes the selected assistant. */
class BridgeVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: android.os.Bundle?): VoiceInteractionSession = BridgeVoiceInteractionSession(this).also {
        activeSession = it
        (it as BridgeVoiceInteractionSession).setState(pendingState)
    }

    companion object {
        @Volatile private var activeSession: BridgeVoiceInteractionSession? = null
        @Volatile private var pendingState: String = BridgeVoiceInteractionSession.STATE_LISTENING

        fun updateIndicator(state: String) {
            pendingState = state
            activeSession?.setState(state)
        }

        fun hideIndicator() {
            activeSession?.hide()
            activeSession = null
        }
    }
}
