package de.wispr.talk

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

private const val RATE = 24_000
private const val FRAME = RATE * 2 / 50 // 20 ms of mono PCM16
private const val LOST = "The call ended unexpectedly. Check your connection and retry."
private const val AUDIO_ERROR = "Couldn’t open call audio. Check the microphone and speaker."
private val silence = ByteArray(FRAME).toByteString()

internal class RelayCall(
    private val app: Context,
    private val client: OkHttpClient,
    private val url: String,
    private val notice: (JSONObject) -> Unit,
) {
    private val events = Channel<Any>(64)
    private val audio = CallAudio()
    private var socket: WebSocket? = null
    private var status = ""
    private var closed = false

    // Keep callbacks non-blocking and preserve the order of control messages and audio.
    private val listener = object : WebSocketListener() {
        private fun offer(event: Any) {
            if (!events.trySend(event).isSuccess) events.close(TalkFailure(LOST))
        }

        override fun onOpen(webSocket: WebSocket, response: Response) = offer(Unit)

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text.length <= 4096) offer(text) else events.close(TalkFailure(LOST))
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size in 2..FRAME && bytes.size % 2 == 0) offer(bytes)
            else events.close(TalkFailure(LOST))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            events.close(TalkFailure(LOST))
            webSocket.close(1000, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val hint = when {
                t is SSLException -> "Couldn’t verify this device or the service."
                response?.code == 401 || response?.code == 403 -> "This device hasn’t been approved for WISPR."
                response?.code == 409 || response?.code == 429 -> "WISPR is busy. Try again in a moment."
                else -> LOST
            }
            events.close(TalkFailure(hint))
        }
    }

    suspend fun run() {
        try {
            coroutineScope {
                check(!closed && socket == null)
                val endpoint = if (url.startsWith("http")) "ws" + url.removePrefix("http") else url
                check(validEndpoint(endpoint, socket = true))
                val ws = client.newBuilder().followRedirects(false).followSslRedirects(false)
                    .retryOnConnectionFailure(false).callTimeout(0, TimeUnit.SECONDS)
                    .pingInterval(15, TimeUnit.SECONDS).build()
                    .newWebSocket(Request.Builder().url(endpoint).build(), listener)
                socket = ws
                val timeout = launch {
                    delay(25_000)
                    events.close(TalkFailure("Voice took too long to connect. Try again."))
                }
                check(events.receive() === Unit)
                notice(JSONObject().put("status", "waiting"))
                val pump = launch(Dispatchers.IO) {
                    try {
                        audio.start()
                        while (isActive && audio.tick(ws)) delay(5)
                        events.close(TalkFailure(LOST))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        events.close(TalkFailure(AUDIO_ERROR))
                    }
                }
                try {
                    while (true) {
                        when (val event = events.receive()) {
                            is ByteString -> audio.enqueue(event.toByteArray())
                            is String -> {
                                val message = JSONObject(event)
                                val next = message.optString("status")
                                when (next) {
                                    "voice_ready" -> {
                                        timeout.cancel()
                                        status = "listening"
                                    }
                                    "interrupt" -> {
                                        audio.interrupt()
                                        status = "listening"
                                    }
                                    "speaking", "thinking", "listening" -> status = next
                                }
                                notice(message)
                                when (next) {
                                    "voice_unavailable" -> throw TalkFailure("Voice is unavailable. Try again.")
                                    "call_ended" -> break
                                }
                            }
                        }
                    }
                } finally {
                    timeout.cancel()
                    pump.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw (e as? TalkFailure ?: TalkFailure(LOST))
        } finally {
            close()
        }
    }

    suspend fun setMuted(muted: Boolean) = withContext(Dispatchers.IO) {
        audio.mute(muted)
    }

    fun level(): Float = if (status == "listening" || status == "speaking") audio.level(status) else 0f

    fun close() {
        if (closed) return
        closed = true
        events.cancel()
        socket?.cancel()
        socket = null
        audio.release()
    }

    // Only the IO pump moves PCM. Non-blocking device reads and writes let mute, barge-in
    // and close take ownership between ticks without waiting for a full buffer to drain.
    private inner class CallAudio {
        private val manager = app.getSystemService(AudioManager::class.java)
        private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { change ->
                if (change < 0) events.close(TalkFailure("Another app needs audio. Start a new call."))
            }.build()
        private var previousMode: Int? = null
        private var speaker = false
        private val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshRoute()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshRoute()
        }
        private var stopped = false
        private var recorder: AudioRecord? = null
        private var echo: AcousticEchoCanceler? = null
        private var player: AudioTrack? = null
        private val readBuffer = ByteBuffer.allocateDirect(FRAME)
        private val mic = ByteArray(FRAME)
        private val samples = ByteBuffer.wrap(mic)
        private var offset = 0
        private var muted = false
        private var nextSilence = 0L
        private val playback = ArrayDeque<ByteArray>()
        private var written = 0
        private var input = 0f
        private var output = 0f
        private var inputTime = 0L
        private var outputTime = 0L

        @SuppressLint("MissingPermission") // The activity requests RECORD_AUDIO before calling.
        @Synchronized fun start() {
            if (stopped) return
            val system = checkNotNull(manager)
            check(system.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            previousMode = system.mode
            system.mode = AudioManager.MODE_IN_COMMUNICATION
            route(system)
            val pcm = AudioFormat.ENCODING_PCM_16BIT
            val mono = AudioFormat.CHANNEL_IN_MONO
            val out = AudioFormat.CHANNEL_OUT_MONO
            val micSize = AudioRecord.getMinBufferSize(RATE, mono, pcm)
            val speakerSize = AudioTrack.getMinBufferSize(RATE, out, pcm)
            check(micSize > 0 && speakerSize > 0)
            val record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                RATE, mono, pcm, maxOf(4 * FRAME, micSize))
            recorder = record
            check(record.state == AudioRecord.STATE_INITIALIZED)
            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    echo = AcousticEchoCanceler.create(record.audioSessionId)
                    echo?.setEnabled(true)
                }
            }
            val track = AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(pcm).setChannelMask(out).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(3 * FRAME, speakerSize)).build()
            player = track
            track.play()
            if (!muted) startMic(record)
            system.registerAudioDeviceCallback(devices, null)
        }

        private fun startMic(record: AudioRecord) {
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        }

        @Synchronized fun mute(value: Boolean) {
            if (stopped || muted == value) return
            recorder?.let { if (value) it.stop() else startMic(it) }
            muted = value
            nextSilence = 0L
            clearInput()
        }

        private fun clearInput() {
            input = 0f
            offset = 0
            mic.fill(0)
            readBuffer.clear()
            readBuffer.put(mic)
        }

        @Synchronized fun enqueue(bytes: ByteArray) {
            if (stopped) return
            if (playback.size >= 50) throw TalkFailure("Audio fell behind. Check the connection and retry.")
            playback.addLast(bytes)
        }

        @Synchronized fun interrupt() {
            playback.clear()
            written = 0
            output = 0f
            player?.run { pause(); flush(); play() }
        }

        @Synchronized fun tick(ws: WebSocket): Boolean {
            if (stopped || ws.queueSize() > 25L * FRAME) return false
            val now = SystemClock.elapsedRealtime()
            if (muted) {
                if (now >= nextSilence) {
                    if (!ws.send(silence)) return false
                    nextSilence = if (now - nextSilence > 20) now + 20 else nextSilence + 20
                }
            } else {
                readBuffer.clear()
                val n = recorder!!.read(readBuffer, FRAME - offset, AudioRecord.READ_NON_BLOCKING)
                check(n >= 0)
                readBuffer.get(mic, offset, n)
                offset += n
                if (offset == FRAME) {
                    input = pcmLevel(samples, FRAME / 2)
                    inputTime = now
                    if (!ws.send(mic.toByteString())) return false
                    offset = 0
                }
            }
            val head = playback.firstOrNull() ?: return true
            val n = player!!.write(head, written, head.size - written, AudioTrack.WRITE_NON_BLOCKING)
            check(n >= 0)
            if (n > 0 && written == 0) {
                output = pcmLevel(ByteBuffer.wrap(head), head.size / 2)
                outputTime = now
            }
            written += n
            if (written == head.size) {
                playback.removeFirst()
                written = 0
            }
            return true
        }

        @Synchronized fun level(phase: String): Float {
            val now = SystemClock.elapsedRealtime()
            return when {
                phase == "listening" && !muted && now - inputTime < 150 -> input
                phase == "speaking" && now - outputTime < 150 -> output
                else -> 0f
            }
        }

        @Synchronized private fun refreshRoute() {
            if (stopped) return
            try {
                route(manager ?: return)
            } catch (_: Exception) {
                events.close(TalkFailure(AUDIO_ERROR))
            }
        }

        @Suppress("DEPRECATION")
        private fun route(system: AudioManager) {
            if (Build.VERSION.SDK_INT >= 31) {
                val routes = system.availableCommunicationDevices
                val external = routes.any { it.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
                    it.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
                if (speaker && external) {
                    system.clearCommunicationDevice()
                    speaker = false
                } else if (!external && system.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                    routes.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let {
                        speaker = system.setCommunicationDevice(it)
                    }
                }
            } else if (system.isBluetoothScoOn || system.isBluetoothA2dpOn || system.isWiredHeadsetOn) {
                if (speaker) system.isSpeakerphoneOn = false
                speaker = false
            } else if (!system.isSpeakerphoneOn) {
                system.isSpeakerphoneOn = true
                speaker = true
            }
        }

        @Suppress("DEPRECATION")
        @Synchronized fun release() {
            if (stopped) return
            stopped = true
            clearInput()
            playback.clear()
            output = 0f
            runCatching { recorder?.stop() }
            runCatching { echo?.release() }
            runCatching { recorder?.release() }
            runCatching { player?.pause(); player?.flush() }
            runCatching { player?.release() }
            val system = manager ?: return
            runCatching { system.unregisterAudioDeviceCallback(devices) }
            if (speaker) runCatching {
                if (Build.VERSION.SDK_INT >= 31) system.clearCommunicationDevice()
                else system.isSpeakerphoneOn = false
            }
            previousMode?.let { mode -> runCatching { system.mode = mode } }
            runCatching { system.abandonAudioFocusRequest(focus) }
        }
    }
}
