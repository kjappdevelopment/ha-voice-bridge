package org.homeassistant.voicebridge.assistant

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.homeassistant.voicebridge.auth.CredentialStore
import org.homeassistant.voicebridge.network.requireSafeHomeAssistantUrl
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Streams mono PCM into Home Assistant's Assist WebSocket pipeline. */
class AssistAudioClient(private val context: Context) {
    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()

    /** Open a run before collecting speech. [sendAudio] safely queues pre-roll while HA starts the run. */
    fun open(
        baseUrl: String,
        accessToken: String,
        onStatus: (String) -> Unit = {},
        wakeWordPhrase: String? = null,
        conversationId: String? = null,
        deviceId: String? = null,
    ): StreamingRun {
        return openPipeline(baseUrl, accessToken, onStatus, "stt", "tts", wakeWordPhrase, null, conversationId, deviceId)
    }

    fun openTranscription(
        baseUrl: String,
        accessToken: String,
        conversationId: String?,
        deviceId: String?,
        onStatus: (String) -> Unit = {},
        wakeWordPhrase: String? = null,
    ): StreamingRun = openPipeline(baseUrl, accessToken, onStatus, "stt", "stt", wakeWordPhrase, null, conversationId, deviceId)

    fun openText(
        baseUrl: String,
        accessToken: String,
        text: String,
        conversationId: String?,
        deviceId: String?,
        onStatus: (String) -> Unit = {},
    ): StreamingRun = openPipeline(baseUrl, accessToken, onStatus, "intent", "intent", null, text, conversationId, deviceId)

    fun runTts(
        baseUrl: String,
        accessToken: String,
        text: String,
        conversationId: String?,
        deviceId: String?,
        onStatus: (String) -> Unit = {},
    ): StreamingRun {
        val run = openPipeline(baseUrl, accessToken, onStatus, "tts", "tts", null, text, conversationId, deviceId)
        try {
            run.awaitRunStart()
            return run
        } catch (e: Exception) {
            run.close()
            throw e
        }
    }

    private fun openPipeline(
        baseUrl: String,
        accessToken: String,
        onStatus: (String) -> Unit,
        startStage: String,
        endStage: String,
        wakeWordPhrase: String?,
        inputText: String?,
        conversationId: String?,
        deviceId: String?,
    ): StreamingRun {
        require(accessToken.isNotBlank()) { "Sign in to Home Assistant first" }
        val safeBaseUrl = requireSafeHomeAssistantUrl(baseUrl)
        val wsUrl = safeBaseUrl.replaceFirst("^http".toRegex(), "ws") + "/api/websocket"
        val run = StreamingRun(safeBaseUrl, accessToken, onStatus, startStage, endStage, wakeWordPhrase, inputText, conversationId, deviceId)
        run.socket = http.newWebSocket(Request.Builder().url(wsUrl).build(), run.listener)
        return run
    }

    fun runText(
        baseUrl: String,
        accessToken: String,
        text: String,
        conversationId: String?,
        deviceId: String?,
        onStatus: (String) -> Unit = {},
    ): StreamingRun {
        val intentRun = openText(
            baseUrl,
            accessToken,
            AssistCommandScope.withConversationalVoice(text),
            conversationId,
            deviceId,
            onStatus,
        )
        val (responseText, responseConversationId) = try {
            intentRun.awaitRunStart()
            intentRun.awaitCompletion()
            (intentRun.responseText().ifBlank { "I'm not sure yet. Could you ask me another way?" }) to
                (intentRun.conversationId() ?: conversationId)
        } finally { intentRun.close() }
        val spokenText = SpokenTextNormalizer.normalize(responseText)
        Log.i(TAG, "Preparing spoken response; chars=${spokenText.length}")
        return runTts(
            baseUrl,
            accessToken,
            spokenText,
            responseConversationId,
            deviceId,
            onStatus,
        )
    }

    /** Push-to-talk wrapper; the always-on monitor uses [open] and sends audio live from its existing recorder. */
    suspend fun run(baseUrl: String, accessToken: String, onStatus: (String) -> Unit, deviceId: String? = null): String = withContext(Dispatchers.IO) {
        val stream = openTranscription(baseUrl, accessToken, conversationId = null, deviceId = deviceId, onStatus = onStatus)
        val (transcript, conversationId) = try {
            stream.awaitRunStart()
            captureToStream(stream, onStatus)
            stream.finishAudio()
            stream.awaitCompletion()
            stream.transcript().trim() to stream.conversationId()
        } finally { stream.close() }
        check(transcript.isNotBlank()) { "No speech was recognized" }
        val safeScopedResponse = runCatching {
            AreaScopedSmartHomeCommand().executeIfSimpleCommand(baseUrl, accessToken, deviceId, transcript)
        }.onFailure { Log.e(TAG, "Could not safely resolve the requested room device", it) }
            .getOrElse { "I couldn't safely verify this device's room, so I didn't change anything." }
        val responseRun = if (safeScopedResponse != null) {
            runTts(baseUrl, accessToken, safeScopedResponse, conversationId, deviceId, onStatus)
        } else runText(baseUrl, accessToken, AssistCommandScope.constrain(transcript), conversationId, deviceId, onStatus)
        try { responseRun.awaitCompletion() } finally { responseRun.close() }
    }

    private fun captureToStream(stream: StreamingRun, onStatus: (String) -> Unit) {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuffer > 0) { "This device cannot record 16 kHz mono audio" }
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, 6400))
        val chunk = ShortArray(1600)
        var spoken = false
        var quietMs = 0
        try {
            recorder.startRecording()
            val started = System.nanoTime()
            var totalSamples = 0
            while (totalSamples < SAMPLE_RATE * 15 && (System.nanoTime() - started) < TimeUnit.SECONDS.toNanos(16)) {
                val count = recorder.read(chunk, 0, chunk.size)
                if (count < 0) error("AudioRecord read failed ($count)")
                if (count == 0) continue
                var peak = 0
                for (i in 0 until count) peak = maxOf(peak, kotlin.math.abs(chunk[i].toInt()))
                if (peak > SPEECH_PEAK_THRESHOLD) { spoken = true; quietMs = 0; onStatus("Hearing you…") }
                else if (spoken) quietMs += count * 1000 / SAMPLE_RATE
                stream.sendAudio(chunk.copyOf(count))
                totalSamples += count
                if (spoken && quietMs >= END_SILENCE_MS) break
            }
        } finally {
            runCatching { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
            recorder.release()
        }
    }

    inner class StreamingRun internal constructor(
        private val baseUrl: String,
        private val accessToken: String,
        private val onStatus: (String) -> Unit,
        private val startStage: String,
        private val endStage: String,
        private val wakeWordPhrase: String?,
        private val inputText: String?,
        private val requestedConversationId: String?,
        private val deviceId: String?,
    ) : AutoCloseable {
        private val lock = Any()
        private val pendingAudio = ArrayDeque<ShortArray>()
        private val runStarted = CountDownLatch(1)
        private val runFinished = CountDownLatch(1)
        private val playbackFinished = CountDownLatch(1)
        private val ids = AtomicInteger(1)
        @Volatile private var handlerId = -1
        @Volatile private var sttStarted = false
        @Volatile private var audioEnded = false
        @Volatile private var authenticationRejected = false
        @Volatile private var errorMessage: String? = null
        @Volatile private var transcriptionText = ""
        @Volatile private var responseText = if (startStage == "tts") inputText.orEmpty() else ""
        @Volatile private var conversationId = requestedConversationId
        @Volatile private var ttsPlaybackRequested = false
        @Volatile private var audioPacketLogged = false
        @Volatile private var player: MediaPlayer? = null
        private val openedAtMs = SystemClock.elapsedRealtime()
        internal var socket: WebSocket? = null

        internal val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (msg.optString("type")) {
                    "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", accessToken).toString())
                    "auth_ok" -> {
                        val input = if (startStage == "intent" || startStage == "tts") JSONObject().put("text", inputText.orEmpty())
                        else JSONObject().put("sample_rate", SAMPLE_RATE).also { input -> wakeWordPhrase?.let { input.put("wake_word_phrase", it) } }
                        val command = JSONObject().put("id", ids.getAndIncrement()).put("type", "assist_pipeline/run")
                            .put("start_stage", startStage).put("end_stage", endStage).put("input", input)
                        conversationId?.let { command.put("conversation_id", it) }
                        deviceId?.let { command.put("device_id", it) }
                        webSocket.send(command.toString())
                    }
                    "auth_invalid" -> {
                        authenticationRejected = true
                        CredentialStore(context).invalidateAccessToken()
                        fail("Home Assistant rejected this sign-in; the access token will refresh before retry")
                    }
                    "result" -> if (!msg.optBoolean("success", true)) {
                        val error = msg.optJSONObject("error")
                        fail(error?.optString("message") ?: "Home Assistant rejected the Assist request")
                    }
                    "event" -> handleEvent(webSocket, msg)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                fail(t.message ?: "Home Assistant connection failed")
            }
        }

        private fun handleEvent(webSocket: WebSocket, msg: JSONObject) {
            val event = msg.optJSONObject("event") ?: return
            val data = event.optJSONObject("data") ?: JSONObject()
            val eventType = event.optString("type")
            when (eventType) {
                "run-start" -> {
                    val id = data.optJSONObject("runner_data")?.optInt("stt_binary_handler_id", -1) ?: -1
                    data.optString("conversation_id").takeIf { it.isNotBlank() }?.let { conversationId = it }
                    Log.i(TAG, "Assist run-start stage=$startStage handler=$id conversation=${conversationId != null}")
                    if (startStage == "stt" && id < 0) {
                        fail("Home Assistant did not provide an audio stream handler")
                        return
                    }
                    synchronized(lock) {
                        handlerId = id
                    }
                    runStarted.countDown()
                }
                "stt-start" -> {
                    Log.i(TAG, "Assist STT started; handler=$handlerId")
                    synchronized(lock) {
                        sttStarted = true
                        while (pendingAudio.isNotEmpty() && handlerId >= 0) sendSamplesLocked(pendingAudio.removeFirst())
                        if (audioEnded && handlerId >= 0) sendAudioEndLocked()
                    }
                    onStatus("Listening…")
                }
                "stt-vad-start" -> onStatus("Hearing you…")
                "intent-start" -> onStatus("Thinking…")
                "stt-end" -> data.optJSONObject("stt_output")?.optString("text")?.let {
                    transcriptionText = it
                    Log.i(TAG, "Assist STT ended; transcriptChars=${it.length}")
                }
                "intent-end" -> {
                    val speech = data.optJSONObject("intent_output")?.optJSONObject("response")
                        ?.optJSONObject("speech")?.optJSONObject("plain")?.optString("speech")
                    if (!speech.isNullOrBlank()) {
                        responseText = speech
                        Log.i(TAG, "Assist response text ready; chars=${speech.length} elapsedMs=${SystemClock.elapsedRealtime() - openedAtMs}")
                    }
                }
                "tts-end" -> playResponse(data.optJSONObject("tts_output"))
                "tts-start" -> onStatus("Speaking…")
                "error" -> {
                    errorMessage = data.optString("message", "Assist pipeline error")
                    Log.w(TAG, "Assist pipeline error: $errorMessage")
                }
                "run-end" -> {
                    Log.i(TAG, "Assist run-end stage=$startStage transcriptChars=${transcriptionText.length} elapsedMs=${SystemClock.elapsedRealtime() - openedAtMs}")
                    runFinished.countDown()
                }
            }
        }

        /** Sends immediately once run-start provides the binary handler; otherwise preserves ordered pre-roll. */
        fun sendAudio(samples: ShortArray) {
            synchronized(lock) {
                if (runFinished.count == 0L) return
                if (!sttStarted || handlerId < 0) pendingAudio.addLast(samples.copyOf()) else sendSamplesLocked(samples)
            }
        }

        /** Successful STT can finish from Home Assistant's VAD before local peak-based capture ends. */
        fun shouldStopCommandCapture(): Boolean = runFinished.count == 0L && !authenticationRejected

        fun finishAudio() {
            synchronized(lock) {
                audioEnded = true
                if (runFinished.count > 0L && sttStarted && handlerId >= 0) sendAudioEndLocked()
            }
        }

        fun awaitRunStart(timeoutSeconds: Long = 15) {
            if (!runStarted.await(timeoutSeconds, TimeUnit.SECONDS)) {
                errorMessage?.let { throw IllegalStateException(it) }
                throw IllegalStateException("Home Assistant Assist did not start")
            }
            errorMessage?.let { throw IllegalStateException(it) }
        }

        fun awaitCompletion(timeoutSeconds: Long = 180): String {
            if (!runFinished.await(timeoutSeconds, TimeUnit.SECONDS)) {
                socket?.cancel()
                throw IllegalStateException(errorMessage ?: "Assist timed out")
            }
            // Home Assistant may send its timeout error immediately after run-end.
            Thread.sleep(250)
            errorMessage?.let { throw IllegalStateException(it) }
            if (ttsPlaybackRequested) playbackFinished.await(45, TimeUnit.SECONDS)
            return responseText.ifBlank { transcriptionText }.ifBlank { "Done" }
        }

        fun transcript(): String = transcriptionText
        fun responseText(): String = responseText
        fun conversationId(): String? = conversationId
        fun wasAuthenticationRejected(): Boolean = authenticationRejected

        private fun sendSamplesLocked(samples: ShortArray) {
            val handler = handlerId
            val ws = socket
            if (!sttStarted || handler < 0 || ws == null || samples.isEmpty()) return
            var offset = 0
            while (offset < samples.size) {
                val count = minOf(MAX_PACKET_SAMPLES, samples.size - offset)
                val payload = ByteArray(count * 2 + 1)
                payload[0] = handler.toByte()
                for (i in 0 until count) {
                    val value = samples[offset + i].toInt()
                    payload[i * 2 + 1] = value.toByte()
                    payload[i * 2 + 2] = (value shr 8).toByte()
                }
                if (!audioPacketLogged) {
                    audioPacketLogged = true
                    Log.i(TAG, "Sending first Assist audio packet; handler=$handler bytes=${payload.size}")
                }
                if (!ws.send(ByteString.of(*payload))) errorMessage = "Could not queue audio for Home Assistant"
                offset += count
            }
        }

        private fun sendAudioEndLocked() {
            socket?.send(ByteString.of(handlerId.toByte()))
        }

        private fun playResponse(tts: JSONObject?) {
            val path = tts?.optString("url").orEmpty()
            if (path.isBlank()) return
            ttsPlaybackRequested = true
            runCatching {
                val audioUrl = requireSafeHomeAssistantUrl(if (path.startsWith("http")) path else baseUrl.trimEnd('/') + "/" + path.trimStart('/'))
                val audioUri = android.net.Uri.parse(audioUrl)
                val serverUri = android.net.Uri.parse(baseUrl)
                val audioPort = audioUri.port.takeIf { it >= 0 } ?: if (audioUri.scheme == "https") 443 else 80
                val serverPort = serverUri.port.takeIf { it >= 0 } ?: if (serverUri.scheme == "https") 443 else 80
                check(audioUri.scheme == serverUri.scheme && audioUri.host.equals(serverUri.host, ignoreCase = true) && audioPort == serverPort) {
                    "Refusing TTS audio from a different server"
                }
                val request = Request.Builder().url(audioUrl).header("Authorization", "Bearer $accessToken").build()
                val downloadStartedAt = SystemClock.elapsedRealtime()
                http.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "TTS audio request failed (${response.code})" }
                    val file = File.createTempFile("voice-bridge-", ".audio", context.cacheDir)
                    val audioBytes = response.body?.bytes() ?: error("TTS audio was empty")
                    file.writeBytes(audioBytes)
                    Log.i(TAG, "TTS audio downloaded; bytes=${audioBytes.size} elapsedMs=${SystemClock.elapsedRealtime() - downloadStartedAt}")
                    var playbackStartedAt = 0L
                    player = MediaPlayer().apply {
                        setDataSource(file.absolutePath)
                        setOnPreparedListener {
                            playbackStartedAt = SystemClock.elapsedRealtime()
                            it.start()
                            Log.i(TAG, "TTS playback started")
                        }
                        setOnCompletionListener {
                            Log.i(TAG, "TTS playback completed; elapsedMs=${SystemClock.elapsedRealtime() - playbackStartedAt}")
                            it.release(); file.delete(); playbackFinished.countDown()
                        }
                        setOnErrorListener { mp, _, _ ->
                            Log.w(TAG, "TTS playback failed")
                            mp.release(); file.delete(); playbackFinished.countDown(); true
                        }
                        prepareAsync()
                    }
                }
            }.onFailure { playbackFinished.countDown(); onStatus("Response ready (audio playback failed)") }
        }

        private fun fail(message: String) {
            errorMessage = message
            runStarted.countDown()
            runFinished.countDown()
            playbackFinished.countDown()
        }

        override fun close() {
            if (playbackFinished.count > 0L) runCatching { player?.release() }
            socket?.close(1000, "client closed")
        }
    }

    companion object {
        private const val TAG = "VoiceBridge"
        const val SAMPLE_RATE = 16000
        private const val MAX_PACKET_SAMPLES = 3200
        private const val END_SILENCE_MS = 420
        private const val SPEECH_PEAK_THRESHOLD = 300
    }
}
