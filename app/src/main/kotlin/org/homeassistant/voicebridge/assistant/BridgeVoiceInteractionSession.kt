package org.homeassistant.voicebridge.assistant

import android.service.voice.VoiceInteractionSession
import android.view.View

/** Keeps Android's default assistant sheet out of the way; the app owns any visible UI. */
class BridgeVoiceInteractionSession(context: android.content.Context) : VoiceInteractionSession(context) {
    override fun onCreateContentView(): View? = null

    override fun onPrepareShow(args: android.os.Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        setUiEnabled(false)
    }

    override fun onShow(args: android.os.Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        setUiEnabled(false)
    }
}
