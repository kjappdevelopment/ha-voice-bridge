package org.homeassistant.voicebridge.assistant

import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/** Creates a minimal voice-first session when Android invokes the selected assistant. */
class BridgeVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: android.os.Bundle?): VoiceInteractionSession = BridgeVoiceInteractionSession(this)
}
