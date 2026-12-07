package org.homeassistant.voicebridge.assistant

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.io.File

/** Streams one spoken command to Home Assistant's native Assist websocket pipeline. */
class AssistAudioClient(private val context: Context) {
    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()

    suspend fun run(baseUrl: String, accessToken: String, onStatus: (String) -> Unit, capturedAudio: ShortArray? = null): String = withContext(Dispatchers.IO) {
        require(accessToken.isNotBlank()) { "Sign in to Home Assistant first" }
        val wsUrl = baseUrl.replaceFirst("^http".toRegex(), "ws") + "/api/websocket"
        val finished = CountDownLatch(1)
        val playbackFinished = CountDownLatch(1)
        val ids = AtomicInteger(1)
        var ws: WebSocket? = null
        var handlerId = -1
        var result = ""
        var errorMessage: String? = null
        var player: MediaPlayer? = null
        var ttsPlaybackRequested = false
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (msg.optString("type")) {
                    "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", accessToken).toString())
                    "auth_ok" -> webSocket.send(JSONObject().put("id", ids.getAndIncrement()).put("type", "assist_pipeline/run")
                        .put("start_stage", "stt").put("end_stage", "tts")
                        .put("input", JSONObject().put("sample_rate", SAMPLE_RATE)).toString())
                    "auth_invalid" -> { errorMessage = "Home Assistant rejected this sign-in"; finished.countDown() }
                    "result" -> {
                        val event = msg.optJSONObject("event") ?: return
                        val data = event.optJSONObject("data") ?: JSONObject()
                        when (event.optString("type")) {
                            "run-start" -> {
                                handlerId = data.optJSONObject("runner_data")?.optInt("stt_binary_handler_id", -1) ?: -1
                                onStatus("Listening…")
                                if (handlerId >= 0) {
                                    val audio = capturedAudio ?: recordUntilSilence(onStatus)
                                    val packets = audio.asList().chunked(3200)
                                    packets.forEach { packet ->
                                        val bytes = ByteArray(packet.size * 2)
                                        packet.forEachIndexed { i, sample -> bytes[i * 2] = sample.toByte(); bytes[i * 2 + 1] = (sample.toInt() shr 8).toByte() }
                                        webSocket.send(ByteString.of(*(byteArrayOf(handlerId.toByte()) + bytes)))
                                    }
                                    webSocket.send(ByteString.of(handlerId.toByte()))
                                }
                            }
                            "stt-end" -> result = data.optJSONObject("stt_output")?.optString("text").orEmpty()
                            "intent-end" -> {
                                val response = data.optJSONObject("intent_output")?.optJSONObject("response")
                                result = response?.optJSONObject("speech")?.optJSONObject("plain")?.optString("speech")
                                    ?.ifBlank { result }.orEmpty()
                            }
                            "tts-end" -> {
                                val tts = data.optJSONObject("tts_output") ?: return
                                val path = tts.optString("url")
                                if (path.isNotBlank()) {
                                    ttsPlaybackRequested = true
                                    val audioUrl = if (path.startsWith("http")) path else baseUrl.trimEnd('/') + "/" + path.trimStart('/')
                                    runCatching {
                                        val request = Request.Builder().url(audioUrl).header("Authorization", "Bearer $accessToken").build()
                                        val response = http.newCall(request).execute()
                                        val file = File.createTempFile("voice-bridge-", ".audio", context.cacheDir)
                                        response.use { res ->
                                            if (!res.isSuccessful) kotlin.error("TTS audio request failed (${res.code})")
                                            file.writeBytes(res.body?.bytes() ?: kotlin.error("TTS audio was empty"))
                                        }
                                        player = MediaPlayer().apply {
                                            setDataSource(file.absolutePath)
                                            setOnPreparedListener { it.start() }
                                            setOnCompletionListener { it.release(); file.delete(); playbackFinished.countDown() }
                                            setOnErrorListener { mp, _, _ -> mp.release(); file.delete(); playbackFinished.countDown(); true }
                                            prepareAsync()
                                        }
                                    }.onFailure { playbackFinished.countDown(); onStatus("Response ready (audio playback failed)") }
                                }
                            }
                            "error" -> errorMessage = data.optString("message", "Assist pipeline error")
                            "run-end" -> { finished.countDown(); webSocket.close(1000, "complete") }
                        }
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                errorMessage = t.message ?: "Home Assistant connection failed"; finished.countDown()
            }
        }
        val request = Request.Builder().url(wsUrl).build()
        ws = http.newWebSocket(request, listener)
        if (!finished.await(90, TimeUnit.SECONDS)) { ws?.cancel(); errorMessage = "Assist timed out" }
        if (errorMessage == null && ttsPlaybackRequested) playbackFinished.await(45, TimeUnit.SECONDS)
        if (errorMessage != null) player?.release()
        errorMessage?.let { throw IllegalStateException(it) }
        result.ifBlank { "Done" }
    }

    private fun recordUntilSilence(onStatus: (String) -> Unit): ShortArray {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, 6400))
        val output = ArrayList<Short>(SAMPLE_RATE * 10)
        val chunk = ShortArray(1600)
        var spoken = false
        var quietMs = 0
        try {
            recorder.startRecording()
            val started = System.nanoTime()
            while (output.size < SAMPLE_RATE * 15 && (System.nanoTime() - started) < TimeUnit.SECONDS.toNanos(16)) {
                val count = recorder.read(chunk, 0, chunk.size)
                if (count <= 0) continue
                var peak = 0
                for (i in 0 until count) peak = maxOf(peak, kotlin.math.abs(chunk[i].toInt()))
                if (peak > 650) { spoken = true; quietMs = 0; onStatus("Hearing you…") } else if (spoken) quietMs += count * 1000 / SAMPLE_RATE
                for (i in 0 until count) output.add(chunk[i])
                if (spoken && quietMs >= 420) break
            }
        } finally { recorder.stop(); recorder.release() }
        return output.toShortArray()
    }

    companion object { private const val SAMPLE_RATE = 16000 }
}
