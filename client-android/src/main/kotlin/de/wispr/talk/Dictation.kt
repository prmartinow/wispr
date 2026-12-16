package de.wispr.talk

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val NO_TRANSCRIPT = "No transcript came back. Retry this recording."

// Activity-owned. Recording and WAV processing run off the main thread.
internal class Dictation(
    private val scope: CoroutineScope,
    private val transcribe: suspend (ByteArray) -> String,
) {
    var recording by mutableStateOf(false)
        private set
    var processing by mutableStateOf(false)
        private set
    var text by mutableStateOf("")
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var started by mutableLongStateOf(0L)
        private set
    var canRetry by mutableStateOf(false)
        private set
    var quiet by mutableStateOf(false)
        private set

    private val mic = Mutex()
    private var take: Take? = null
    private var task: Job? = null
    private var pending: ByteArray? = null

    fun start() = begin(null)

    fun finish() {
        if (!recording) return
        take?.finished = true
        recording = false
        processing = true
    }

    fun cancel() {
        task?.cancel()
        task = null
        take = null
        recording = false
        processing = false
        pending = null
        canRetry = false
        quiet = false
        error = null
        started = 0L
    }

    fun clear() {
        cancel()
        text = ""
    }

    fun retry() {
        pending?.let { begin(it) }
    }

    fun level(): Float = if (recording) take?.level() ?: 0f else 0f

    private fun begin(retry: ByteArray?) {
        if (task != null) return
        clear()
        val capture = if (retry == null) Take() else null
        take = capture
        started = capture?.startTime ?: 0L
        recording = capture != null
        processing = retry != null
        val attempt = scope.launch(start = CoroutineStart.LAZY) {
            var wav = retry
            try {
                if (capture != null) {
                    // A rapid restart waits for the cancelled take to release the microphone.
                    wav = withContext(Dispatchers.IO) { mic.withLock { capture.record() } }
                    ensureActive()
                    recording = false
                    processing = true
                }
                if (wav == null) {
                    error = "No audio captured. Record again."
                    return@launch
                }
                val result = requestTranscript(wav, retry != null, transcribe)
                ensureActive()
                if (result == null) {
                    quiet = true
                    throw TalkFailure("No sound detected.")
                }
                text = result
            } catch (e: Exception) {
                ensureActive() // Never restore a cancelled take, even if a request failed late.
                pending = wav
                canRetry = wav != null
                error = when {
                    e is TalkFailure -> e.hint
                    wav != null -> "Couldn’t transcribe. Check your connection and retry."
                    e is SecurityException -> "Allow microphone access in Android settings."
                    else -> "Couldn’t record audio. Check your microphone and try again."
                }
            } finally {
                if (task === coroutineContext[Job]) {
                    task = null
                    take = null
                    recording = false
                    processing = false
                }
            }
        }
        task = attempt
        attempt.start()
    }
}

// A null result means the recording stayed on this device. A manual retry
// always sends the same unmodified recording, even when it was very quiet.
internal suspend fun requestTranscript(
    original: ByteArray,
    retry: Boolean,
    transcribe: suspend (ByteArray) -> String,
): String? {
    if (!retry && withContext(Dispatchers.Default) { DictationWav.isQuiet(original) }) return null
    return transcribe(original).trim().ifEmpty { throw TalkFailure(NO_TRANSCRIPT) }
}

private class Take {
    val startTime = SystemClock.elapsedRealtime()
    @Volatile var finished = false
    @Volatile private var energy = 0f
    @Volatile private var lastFrame = 0L

    fun level() = if (SystemClock.elapsedRealtime() - lastFrame > 150) 0f else energy

    @SuppressLint("MissingPermission") // The activity requests RECORD_AUDIO before start().
    suspend fun record(): ByteArray? {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(DictationWav.RATE, channel, encoding)
        check(minimum > 0)
        val pcm = ByteArray(DictationWav.MAX_BYTES)
        val frame = ByteBuffer.allocateDirect(DictationWav.RATE * 2 / 50) // 20 ms
        var size = 0
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, DictationWav.RATE, channel, encoding,
            maxOf(minimum, frame.capacity() * 4),
        )
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            currentCoroutineContext().ensureActive()
            if (finished) return null
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            while (!finished && size < pcm.size && SystemClock.elapsedRealtime() - startTime < DictationWav.MAX_MS) {
                currentCoroutineContext().ensureActive()
                // A blocking read can delay microphone release when the audio device stalls.
                frame.clear()
                val count = recorder.read(frame, minOf(frame.capacity(), pcm.size - size), AudioRecord.READ_NON_BLOCKING)
                check(count >= 0)
                if (count == 0) {
                    delay(10)
                    continue
                }
                energy = pcmLevel(frame, count / 2)
                lastFrame = SystemClock.elapsedRealtime()
                frame.get(pcm, size, count)
                size += count
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
            }
        }
        currentCoroutineContext().ensureActive()
        return if (size == 0) null else DictationWav.encode(pcm, size)
    }
}

internal object DictationWav {
    const val RATE = 48_000
    private const val SECONDS = 90
    private const val HEADER_BYTES = 44
    const val MAX_MS = SECONDS * 1000L
    const val MAX_BYTES = SECONDS * RATE * 2

    // Compare 20 ms RMS against ~-60 dBFS using squared samples. A single
    // louder frame, even a partial final one, preserves the entire recording.
    fun isQuiet(wav: ByteArray): Boolean {
        if (wav.size <= HEADER_BYTES || wav.size % 2 != 0) return false
        val pcm = ByteBuffer.wrap(wav, HEADER_BYTES, wav.size - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        while (pcm.hasRemaining()) {
            val count = minOf(RATE / 50, pcm.remaining() / 2)
            var power = 0L
            repeat(count) {
                val sample = pcm.short.toInt()
                power += sample * sample
            }
            if (power > count * 32L * 32) return false
        }
        return true
    }

    fun encode(pcm: ByteArray, bytes: Int): ByteArray {
        require(bytes in 2..minOf(MAX_BYTES, pcm.size) && bytes % 2 == 0)
        return ByteBuffer.allocate(HEADER_BYTES + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
            putInt(16).putShort(1).putShort(1) // PCM, mono
            putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(bytes).put(pcm, 0, bytes)
        }.array()
    }
}
