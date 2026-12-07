package org.homeassistant.voicebridge.assistant

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.service.voice.VoiceInteractionService
import android.util.Log
import androidx.core.content.ContextCompat
import io.homeassistant.companion.android.microwakeword.MicroWakeWord
import kotlinx.coroutines.runBlocking
import org.homeassistant.voicebridge.auth.CredentialStore
import org.homeassistant.voicebridge.auth.HomeAssistantOAuth
import org.homeassistant.voicebridge.network.ConnectionProfileStore
import org.homeassistant.voicebridge.network.UrlReachability
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Android's selected-assistant entry point and local-only microWakeWord monitor. */
class BridgeVoiceInteractionService : VoiceInteractionService() {
    private val running = AtomicBoolean(false)
    private var monitorThread: Thread? = null
    private lateinit var profileStore: ConnectionProfileStore
    private lateinit var credentials: CredentialStore

    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = startMonitorIfReady()
    }

    override fun onCreate() {
        super.onCreate()
        profileStore = ConnectionProfileStore(applicationContext)
        credentials = CredentialStore(applicationContext)
        val filter = IntentFilter(ACTION_CONFIGURATION_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(configReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(configReceiver, filter)
    }

    override fun onReady() {
        super.onReady()
        Log.i(TAG, "Voice Bridge is ready as the selected Android assistant")
        startMonitorIfReady()
    }

    override fun onDestroy() {
        running.set(false)
        monitorThread?.interrupt()
        runCatching { unregisterReceiver(configReceiver) }
        super.onDestroy()
    }

    private fun startMonitorIfReady() {
        if (running.get() || !this::profileStore.isInitialized) return
        val ready = profileStore.load() != null && credentials.getAccessToken().isNotBlank()
        val microphoneGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!ready || !microphoneGranted) {
            Log.i(TAG, "Wake-word monitor is waiting for server setup and microphone permission")
            return
        }
        running.set(true)
        monitorThread = Thread(::monitorWakeWord, "VoiceBridge-WakeWord").apply { isDaemon = true; start() }
    }

    private fun monitorWakeWord() {
        try {
            val metadata = assets.open("wakeword/hey_jarvis.json").bufferedReader().use { JSONObject(it.readText()) }.getJSONObject("micro")
            val rawModel = assets.open("wakeword/hey_jarvis.tflite").use { it.readBytes() }
            val model = ByteBuffer.allocateDirect(rawModel.size).apply { put(rawModel); flip() }
            MicroWakeWord(
                modelBuffer = model,
                featureStepSizeMs = metadata.optInt("feature_step_size", 10),
                probabilityCutoff = metadata.optDouble("probability_cutoff", 0.97).toFloat(),
                slidingWindowSize = metadata.optInt("sliding_window_size", 5),
            ).use { detector ->
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    if (minBuffer <= 0) error("This device cannot record 16 kHz mono audio")
                    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, 6400))
                    try {
                        recorder.startRecording()
                        val utterance = listenUntilWakeWord(recorder, detector)
                        if (utterance != null && running.get()) {
                            recorder.stop()
                            Log.i(TAG, "Local wake word detected; sending buffered command to Home Assistant")
                            runAssist(utterance)
                            detector.reset()
                        }
                    } catch (e: Exception) {
                        if (running.get()) Log.e(TAG, "Wake-word capture failed", e)
                        Thread.sleep(1200)
                    } finally {
                        runCatching { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
                        recorder.release()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Wake-word monitor stopped", e)
        } finally {
            running.set(false)
        }
    }

    private fun listenUntilWakeWord(recorder: AudioRecord, detector: MicroWakeWord): ShortArray? {
        val chunk = ShortArray(CHUNK_SAMPLES)
        val ring = ArrayDeque<ShortArray>()
        var ringSamples = 0
        while (running.get()) {
            val count = recorder.read(chunk, 0, chunk.size)
            if (count <= 0) continue
            val frame = chunk.copyOf(count)
            if (detector.processAudio(frame)) {
                val captured = ArrayList<Short>(ringSamples + SAMPLE_RATE * 8)
                ring.forEach { samples -> samples.forEach(captured::add) }
                frame.forEach(captured::add)
                return captureCommand(recorder, captured)
            }
            ring.addLast(frame)
            ringSamples += frame.size
            while (ringSamples > PREROLL_SAMPLES && ring.isNotEmpty()) ringSamples -= ring.removeFirst().size
        }
        return null
    }

    /** Keep a short local pre-roll, then end the utterance after 420 ms of silence. */
    private fun captureCommand(recorder: AudioRecord, captured: ArrayList<Short>): ShortArray {
        val chunk = ShortArray(CHUNK_SAMPLES)
        var speech = false
        var quietMs = 0
        var elapsedMs = 0
        while (running.get() && elapsedMs < 12_000) {
            val count = recorder.read(chunk, 0, chunk.size)
            if (count <= 0) continue
            var peak = 0
            for (i in 0 until count) peak = maxOf(peak, kotlin.math.abs(chunk[i].toInt()))
            if (peak > SPEECH_PEAK_THRESHOLD) { speech = true; quietMs = 0 }
            else if (speech) quietMs += count * 1000 / SAMPLE_RATE
            for (i in 0 until count) captured.add(chunk[i])
            val duration = count * 1000 / SAMPLE_RATE
            elapsedMs += duration
            if (speech && elapsedMs >= MIN_AFTER_WAKE_MS && quietMs >= END_SILENCE_MS) break
        }
        return captured.toShortArray()
    }

    private fun runAssist(audio: ShortArray) {
        val profile = profileStore.load() ?: return
        runCatching {
            runBlocking {
                val candidates = profile.candidates(profileStore.currentWifiSsid()).ifEmpty { listOf(profile.primaryUrl) }
                val url = UrlReachability().firstReachable(candidates) ?: profile.primaryUrl
                val token = HomeAssistantOAuth(applicationContext).validAccessToken(url)
                AssistAudioClient(applicationContext).run(url, token, { Log.i(TAG, it) }, audio)
            }
        }.onFailure { Log.e(TAG, "Assist pipeline request failed", it) }
    }

    companion object {
        const val ACTION_CONFIGURATION_CHANGED = "org.homeassistant.voicebridge.CONFIGURATION_CHANGED"
        private const val TAG = "VoiceBridge"
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SAMPLES = 1600
        private const val PREROLL_SAMPLES = SAMPLE_RATE * 8 / 10
        private const val SPEECH_PEAK_THRESHOLD = 650
        private const val END_SILENCE_MS = 420
        private const val MIN_AFTER_WAKE_MS = 900
    }
}
