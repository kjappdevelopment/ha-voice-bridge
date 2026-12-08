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
import android.os.SystemClock
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.util.Log
import androidx.core.content.ContextCompat
import io.homeassistant.companion.android.microwakeword.MicroWakeWord
import kotlinx.coroutines.runBlocking
import org.homeassistant.voicebridge.auth.CredentialStore
import org.homeassistant.voicebridge.auth.HomeAssistantOAuth
import org.homeassistant.voicebridge.auth.MobileAppRegistration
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
    private val areaScopedCommand = AreaScopedSmartHomeCommand()
    private var monitorThread: Thread? = null
    private lateinit var profileStore: ConnectionProfileStore
    private lateinit var credentials: CredentialStore

    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (this@BridgeVoiceInteractionService::credentials.isInitialized && !credentials.hasRefreshToken()) {
                running.set(false)
                monitorThread?.interrupt()
                BridgeVoiceInteractionSessionService.hideIndicator()
            } else startMonitorIfReady()
        }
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
        BridgeVoiceInteractionSessionService.hideIndicator()
        runCatching { unregisterReceiver(configReceiver) }
        super.onDestroy()
    }

    private fun startMonitorIfReady() {
        if (!this::profileStore.isInitialized) return
        if (monitorThread?.isAlive == true) {
            if (running.get()) return
            monitorThread?.interrupt()
            runCatching { monitorThread?.join(500) }
            if (monitorThread?.isAlive == true) return
        }
        val ready = profileStore.load() != null && credentials.hasRefreshToken()
        val microphoneGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!ready || !microphoneGranted) {
            Log.i(TAG, "Wake-word monitor is waiting for server setup and microphone permission")
            return
        }
        running.set(true)
        monitorThread = Thread(::superviseWakeWord, "VoiceBridge-WakeWord").apply { isDaemon = true; start() }
    }

    private fun superviseWakeWord() {
        while (running.get()) {
            try {
                runWakeWordMonitorCycle()
            } catch (e: InterruptedException) {
                if (!running.get()) break
                Log.w(TAG, "Wake-word monitor was interrupted; restarting it")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Wake-word native library failed; retrying in five seconds", e)
                if (running.get()) runCatching { Thread.sleep(5000) }
            } catch (e: Exception) {
                Log.e(TAG, "Wake-word monitor failed; retrying in 2.5 seconds", e)
                if (running.get()) runCatching { Thread.sleep(2500) }
            }
        }
        running.set(false)
        BridgeVoiceInteractionSessionService.hideIndicator()
    }

    private fun runWakeWordMonitorCycle() {
        val metadata = assets.open("wakeword/hey_jarvis.json").bufferedReader().use { JSONObject(it.readText()) }.getJSONObject("micro")
        val rawModel = assets.open("wakeword/hey_jarvis.tflite").use { it.readBytes() }
        val model = ByteBuffer.allocateDirect(rawModel.size).apply { put(rawModel); flip() }
        val probabilityCutoff = metadata.optDouble("probability_cutoff", 0.97).toFloat()
        val slidingWindowSize = metadata.optInt("sliding_window_size", 5)
        MicroWakeWord(
            modelBuffer = model,
            featureStepSizeMs = metadata.optInt("feature_step_size", 10),
            probabilityCutoff = probabilityCutoff,
            slidingWindowSize = slidingWindowSize,
        ).use { detector ->
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val profile = profileStore.load()
                if (profile == null) {
                    Thread.sleep(2500)
                    continue
                }
                val connectionResult = runCatching {
                    runBlocking {
                        val candidates = profile.candidates(profileStore.currentWifiSsid()).ifEmpty { listOf(profile.primaryUrl) }
                        val url = UrlReachability().firstReachable(candidates) ?: candidates.first()
                        val token = HomeAssistantOAuth(applicationContext).validAccessToken(url)
                        url to token
                    }
                }
                if (connectionResult.isFailure) {
                    Log.w(TAG, "Home Assistant connection is unavailable; local wake-word listening will retry", connectionResult.exceptionOrNull())
                    Thread.sleep(2500)
                    continue
                }
                val (baseUrl, initialToken) = connectionResult.getOrThrow()
                var token = initialToken
                val hassDeviceId = runCatching {
                    MobileAppRegistration(applicationContext).ensureRegistered(
                        baseUrl,
                        token,
                        credentials.deviceName().ifBlank { tabletDeviceName() },
                    )
                }.onFailure { Log.w(TAG, "Could not register this tablet as a Home Assistant device", it) }.getOrNull()
                val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuffer <= 0) error("This device cannot record 16 kHz mono audio")
                val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, 6400))
                try {
                    recorder.startRecording()
                    val preRoll = listenUntilWakeWord(recorder, detector, probabilityCutoff, slidingWindowSize) {
                        runCatching {
                            token = runBlocking { HomeAssistantOAuth(applicationContext).validAccessToken(baseUrl) }
                        }.onFailure { Log.w(TAG, "Could not refresh the Home Assistant session while listening; will retry", it) }
                    }
                    if (preRoll != null && running.get()) {
                        Log.i(TAG, "Local wake word detected; showing assistant indicator and opening Assist STT")
                        showIndicator(BridgeVoiceInteractionSession.STATE_LISTENING)
                        token = runBlocking { HomeAssistantOAuth(applicationContext).validAccessToken(baseUrl) }
                        val client = AssistAudioClient(applicationContext)
                        var transcriptRun = client.openTranscription(
                            baseUrl,
                            token,
                            conversationId = null,
                            deviceId = hassDeviceId,
                            onStatus = ::onAssistStatus,
                            wakeWordPhrase = WAKE_WORD_PHRASE,
                        )
                        try {
                            preRoll.forEach(transcriptRun::sendAudio)
                            val commandAudio = captureCommand(recorder, transcriptRun)
                            transcriptRun.finishAudio()
                            runCatching { recorder.stop() }
                            try {
                                transcriptRun.awaitCompletion()
                            } catch (authError: Exception) {
                                if (!transcriptRun.wasAuthenticationRejected()) throw authError
                                transcriptRun.close()
                                Log.i(TAG, "Refreshing rejected Home Assistant access token and retrying captured speech")
                                token = runBlocking { HomeAssistantOAuth(applicationContext).validAccessToken(baseUrl) }
                                transcriptRun = client.openTranscription(
                                    baseUrl,
                                    token,
                                    conversationId = null,
                                    deviceId = hassDeviceId,
                                    onStatus = ::onAssistStatus,
                                    wakeWordPhrase = WAKE_WORD_PHRASE,
                                )
                                transcriptRun.awaitRunStart()
                                preRoll.forEach(transcriptRun::sendAudio)
                                commandAudio.forEach(transcriptRun::sendAudio)
                                transcriptRun.finishAudio()
                                transcriptRun.awaitCompletion()
                            }
                            val transcript = AssistCommandScope.stripWakeWord(transcriptRun.transcript())
                            val conversationId = transcriptRun.conversationId()
                            Log.i(TAG, "Initial STT completed; transcriptChars=${transcript.length}, conversation=${conversationId != null}")
                            if (transcript.isNotBlank()) {
                                updateIndicator(BridgeVoiceInteractionSession.STATE_THINKING)
                                val responseRun = openResponseRun(client, baseUrl, token, transcript, conversationId, hassDeviceId, ::onAssistStatus)
                                val response = try { responseRun.awaitCompletion() } finally { responseRun.close() }
                                val responseConversation = responseRun.conversationId() ?: conversationId
                                Log.i(TAG, "Initial response completed; conversation=${responseConversation != null}")
                                if (!responseConversation.isNullOrBlank()) {
                                    continueConversation(recorder, baseUrl, token, hassDeviceId, responseConversation, transcript, response)
                                }
                            } else {
                                Log.i(TAG, "No command remained after removing the wake word; skipping intent")
                            }
                        } finally {
                            transcriptRun.close()
                            hideIndicator()
                        }
                        detector.reset()
                    }
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    if (running.get()) Log.e(TAG, "Wake-word capture failed", e)
                    Thread.sleep(1200)
                } finally {
                    runCatching { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
                    recorder.release()
                }
            }
        }
    }

    private fun listenUntilWakeWord(
        recorder: AudioRecord,
        detector: MicroWakeWord,
        probabilityCutoff: Float,
        slidingWindowSize: Int,
        refreshSession: () -> Unit,
    ): List<ShortArray>? {
        val chunk = ShortArray(CHUNK_SAMPLES)
        val ring = ArrayDeque<ShortArray>()
        var ringSamples = 0
        var nextSessionCheck = SystemClock.elapsedRealtime() + TOKEN_REFRESH_CHECK_MS
        var nextDiagnosticLog = SystemClock.elapsedRealtime() + WAKEWORD_DIAGNOSTIC_INTERVAL_MS
        var maxWindowAverage = 0
        var latestDiagnostics = detector.diagnostics()
        while (running.get()) {
            if (SystemClock.elapsedRealtime() >= nextSessionCheck) {
                refreshSession()
                nextSessionCheck = SystemClock.elapsedRealtime() + TOKEN_REFRESH_CHECK_MS
            }
            val count = recorder.read(chunk, 0, chunk.size)
            if (count < 0) error("AudioRecord read failed ($count)")
            if (count == 0) continue
            val frame = chunk.copyOf(count)
            val detected = detector.processAudio(frame)
            latestDiagnostics = detector.diagnostics()
            maxWindowAverage = maxOf(maxWindowAverage, latestDiagnostics.windowAverage)
            if (detected) {
                Log.i(TAG, "Wake word accepted; windowPeak=$maxWindowAverage/${latestDiagnostics.cutoff} threshold=${probabilityCutoff} window=${slidingWindowSize} inferences=${latestDiagnostics.inferenceCount}")
                return ring.toList() + frame
            }
            val now = SystemClock.elapsedRealtime()
            if (now >= nextDiagnosticLog) {
                Log.i(
                    TAG,
                    "Wake comparison: windowAvgPeak=$maxWindowAverage/${latestDiagnostics.cutoff} " +
                        "last=${latestDiagnostics.lastProbability}/255 armed=${latestDiagnostics.detectionArmed} " +
                        "threshold=${probabilityCutoff} window=${slidingWindowSize} inferences=${latestDiagnostics.inferenceCount}",
                )
                maxWindowAverage = latestDiagnostics.windowAverage
                nextDiagnosticLog = now + WAKEWORD_DIAGNOSTIC_INTERVAL_MS
            }
            ring.addLast(frame)
            ringSamples += frame.size
            while (ringSamples > PREROLL_SAMPLES && ring.isNotEmpty()) ringSamples -= ring.removeFirst().size
        }
        return null
    }

    /** Wait for command speech after the wake phrase, then end after 420 ms of silence. */
    private fun captureCommand(recorder: AudioRecord, stream: AssistAudioClient.StreamingRun): List<ShortArray> {
        val chunk = ShortArray(CHUNK_SAMPLES)
        val captured = ArrayList<ShortArray>()
        var speechDetected = false
        var quietMs = 0
        var elapsedMs = 0
        var maxPeak = 0
        while (running.get() && elapsedMs < 12_000 && !stream.shouldStopCommandCapture()) {
            val count = recorder.read(chunk, 0, chunk.size)
            if (count < 0) error("AudioRecord read failed ($count)")
            if (count == 0) continue
            var peak = 0
            for (i in 0 until count) peak = maxOf(peak, kotlin.math.abs(chunk[i].toInt()))
            maxPeak = maxOf(maxPeak, peak)
            if (peak > SPEECH_PEAK_THRESHOLD) { speechDetected = true; quietMs = 0 }
            else if (speechDetected) quietMs += count * 1000 / SAMPLE_RATE
            val frame = chunk.copyOf(count)
            captured += frame
            stream.sendAudio(frame)
            val duration = count * 1000 / SAMPLE_RATE
            elapsedMs += duration
            if (speechDetected && quietMs >= END_SILENCE_MS) break
            if (!speechDetected && elapsedMs >= COMMAND_START_TIMEOUT_MS) {
                Log.i(TAG, "No command speech detected after wake word")
                break
            }
        }
        Log.i(TAG, "Command capture ended after ${elapsedMs} ms; commandSpeechDetected=$speechDetected maxPeak=$maxPeak")
        return captured
    }

    private fun showIndicator(state: String) {
        BridgeVoiceInteractionSessionService.updateIndicator(state)
        showSession(
            android.os.Bundle().apply { putString(BridgeVoiceInteractionSession.STATE_KEY, state) },
            0,
        )
    }

    private fun updateIndicator(state: String) {
        BridgeVoiceInteractionSessionService.updateIndicator(state)
    }

    private fun hideIndicator() {
        BridgeVoiceInteractionSessionService.hideIndicator()
    }

    private fun onAssistStatus(message: String) {
        Log.i(TAG, message)
        val state = when {
            message.contains("Speaking", ignoreCase = true) -> BridgeVoiceInteractionSession.STATE_SPEAKING
            message.contains("thinking", ignoreCase = true) -> BridgeVoiceInteractionSession.STATE_THINKING
            else -> BridgeVoiceInteractionSession.STATE_LISTENING
        }
        updateIndicator(state)
    }

    /** Keeps the microphone open for a short follow-up window after each spoken response. */
    private fun continueConversation(
        recorder: AudioRecord,
        baseUrl: String,
        token: String,
        deviceId: String?,
        initialConversationId: String,
        initialTranscript: String,
        initialResponse: String,
    ) {
        var conversationId = initialConversationId
        var context = "$initialTranscript $initialResponse"
        var deadline = SystemClock.elapsedRealtime() + FOLLOW_UP_WINDOW_MS
        val client = AssistAudioClient(applicationContext)

        while (running.get() && SystemClock.elapsedRealtime() < deadline) {
            val utterance = try {
                recorder.startRecording()
                captureFollowUp(recorder, deadline)
            } finally {
                runCatching { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
            } ?: break
            // Keep the promised follow-up window available after STT finishes. Recognition latency
            // must not consume the user's chance to continue the conversation.
            deadline = SystemClock.elapsedRealtime() + FOLLOW_UP_WINDOW_MS

            val transcriptRun = client.openTranscription(
                baseUrl, token, conversationId, deviceId,
                onStatus = { Log.i(TAG, it) },
            )
            val transcript = try {
                transcriptRun.awaitRunStart()
                utterance.forEach(transcriptRun::sendAudio)
                transcriptRun.finishAudio()
                runCatching {
                    transcriptRun.awaitCompletion(timeoutSeconds = 40)
                    transcriptRun.transcript().trim()
                }.onFailure { Log.w(TAG, "Follow-up STT returned no transcript; keeping the listening window open", it) }
                    .getOrDefault("")
            } finally { transcriptRun.close() }

            if (transcript.isBlank()) continue
            val direction = followUpDirection(transcript, context)
            Log.i(TAG, "Follow-up transcribed; chars=${transcript.length}, route=${direction ?: "ignored-as-unrelated"}")
            if (isStopListeningRequest(transcript)) {
                Log.i(TAG, "User asked to stop listening; ending the assistant session")
                break
            }
            if (direction == null) continue

            val responseRun = openResponseRun(client, baseUrl, token, transcript, conversationId, deviceId) { Log.i(TAG, it) }
            val response = try {
                responseRun.awaitCompletion()
            } finally { responseRun.close() }
            conversationId = responseRun.conversationId() ?: conversationId
            context = "$transcript $response"
            deadline = SystemClock.elapsedRealtime() + FOLLOW_UP_WINDOW_MS
            Log.i(TAG, "Follow-up response completed; conversation window reopened")
        }
        Log.i(TAG, "Conversation follow-up window ended")
    }

    private fun openResponseRun(
        client: AssistAudioClient,
        baseUrl: String,
        token: String,
        transcript: String,
        conversationId: String?,
        deviceId: String?,
        onStatus: (String) -> Unit,
    ): AssistAudioClient.StreamingRun {
        val roomLightResponse = runCatching {
            areaScopedCommand.executeIfSimpleCommand(baseUrl, token, deviceId, transcript)
        }.onFailure { Log.e(TAG, "Could not safely resolve the requested device in this area; refusing the broad Assist action", it) }
            .getOrElse { "I couldn't safely verify this device's room, so I didn't change anything." }

        return if (roomLightResponse != null) {
            Log.i(TAG, "Handled simple smart-home command using only the current Home Assistant device area")
            client.runTts(baseUrl, token, roomLightResponse, conversationId, deviceId, onStatus)
        } else {
            client.runText(baseUrl, token, AssistCommandScope.constrain(transcript), conversationId, deviceId, onStatus)
        }
    }

    /** Records one utterance locally; ambient audio is not sent to HA unless it crosses this VAD. */
    private fun captureFollowUp(recorder: AudioRecord, deadline: Long): List<ShortArray>? {
        val chunk = ShortArray(CHUNK_SAMPLES)
        val utterance = ArrayList<ShortArray>()
        val preRoll = ArrayDeque<ShortArray>()
        var preRollSamples = 0
        var speechDetected = false
        var quietMs = 0
        var elapsedMs = 0
        var maxPeak = 0
        while (running.get() && SystemClock.elapsedRealtime() < deadline) {
            val count = recorder.read(chunk, 0, chunk.size)
            if (count < 0) error("AudioRecord read failed ($count)")
            if (count == 0) continue
            val frame = chunk.copyOf(count)
            var peak = 0
            for (i in 0 until count) peak = maxOf(peak, kotlin.math.abs(chunk[i].toInt()))
            maxPeak = maxOf(maxPeak, peak)
            val durationMs = count * 1000 / SAMPLE_RATE
            elapsedMs += durationMs
            var capturedPreRollSamples = 0
            if (peak > SPEECH_PEAK_THRESHOLD) {
                if (!speechDetected) {
                    capturedPreRollSamples = preRollSamples
                    utterance.addAll(preRoll)
                    preRoll.clear()
                    preRollSamples = 0
                }
                speechDetected = true
                quietMs = 0
                utterance += frame
            } else if (speechDetected) {
                quietMs += durationMs
                utterance += frame
            } else {
                preRoll.addLast(frame)
                preRollSamples += frame.size
                while (preRollSamples > FOLLOW_UP_PREROLL_SAMPLES && preRoll.isNotEmpty()) {
                    preRollSamples -= preRoll.removeFirst().size
                }
            }
            if (speechDetected && quietMs >= END_SILENCE_MS) {
                Log.i(TAG, "Follow-up audio captured; elapsedMs=$elapsedMs peak=$maxPeak prerollSamples=$capturedPreRollSamples utteranceSamples=${utterance.sumOf { it.size }}")
                return utterance
            }
        }
        Log.i(TAG, "Follow-up capture window ended; elapsedMs=$elapsedMs speechDetected=$speechDetected peak=$maxPeak")
        return utterance.takeIf { speechDetected }
    }

    /** Routes clear requests about the home and follow-ups related to the active exchange. */
    private fun followUpDirection(utterance: String, previousContext: String): String? {
        val text = utterance.lowercase().replace(Regex("[^a-z0-9' ]"), " ").trim().replace(Regex("\\s+"), " ")
        if (text.isBlank()) return null
        if (Regex("^(hey )?jarvis\\b").containsMatchIn(text)) return "wake-word"
        if (Regex("^(please )?(turn|switch|set|change|open|close|lock|unlock|dim|brighten|increase|decrease|start|stop|pause|resume|play|activate|deactivate|arm|disarm)\\b").containsMatchIn(text)) return "home-command"
        val stopWords = setOf("what", "when", "where", "which", "about", "that", "this", "with", "from", "have", "does", "your", "please", "could", "would", "should", "there", "they", "them", "then", "into", "just", "want", "like")
        val contextWords = previousContext.lowercase().split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 4 && it !in stopWords }.toSet()
        val words = text.split(' ').toSet()
        val contextMatch = words.intersect(contextWords).isNotEmpty()
        val questionOrRequest = Regex("^(?:and |also |what |what's |what is |who |where |when |why |how |how's |how is |how many |is |are |do |does |did |can |could |would |will |should |which |any |tell me |give me |check |find |list |count )").containsMatchIn(text)
        val homeTopic = Regex("\\b(light|lights|lamp|lamps|fan|fans|switch|switches|outlet|plug|tv|television|lock|door|garage|blind|curtain|cover|thermostat|climate|vacuum|music|speaker|weather|forecast|temperature|degrees|time|date|sunrise|sunset|home|house|room|upstairs|downstairs)\\b").containsMatchIn(text)
        if (questionOrRequest && contextMatch) return "context-linked-question"
        // During an active exchange a complete question is a natural follow-up even when it is
        // informational (for example, a sports question) and shares no words with the prior turn.
        if (questionOrRequest) return if (homeTopic) "home-question" else "direct-question"
        return null
    }

    private fun isStopListeningRequest(utterance: String): Boolean = Regex(
        "^(?:(?:you can|please|jarvis)\\s+)?(?:stop listening|end (?:the )?(?:session|conversation)|cancel(?: listening)?|that's all|thats all)(?: now)?$",
        RegexOption.IGNORE_CASE,
    ).matches(utterance.trim().replace(Regex("[.!?]+$"), "").trim())

    private fun tabletDeviceName(): String = runCatching {
        Settings.Global.getString(contentResolver, "device_name")
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL.ifBlank { "Android device" }

    companion object {
        const val ACTION_CONFIGURATION_CHANGED = "org.homeassistant.voicebridge.CONFIGURATION_CHANGED"
        private const val TAG = "VoiceBridge"
        private const val SAMPLE_RATE = 16000
        private const val WAKE_WORD_PHRASE = "Hey Jarvis"
        private const val CHUNK_SAMPLES = 1600
        private const val PREROLL_SAMPLES = SAMPLE_RATE * 8 / 10
        private const val SPEECH_PEAK_THRESHOLD = 300
        private const val END_SILENCE_MS = 420
        private const val COMMAND_START_TIMEOUT_MS = 5000
        private const val FOLLOW_UP_WINDOW_MS = 10_000L
        private const val FOLLOW_UP_PREROLL_SAMPLES = SAMPLE_RATE / 5
        private const val TOKEN_REFRESH_CHECK_MS = 30_000L
        private const val WAKEWORD_DIAGNOSTIC_INTERVAL_MS = 1_000L
    }
}
