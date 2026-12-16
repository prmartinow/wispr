package de.wispr.talk

import android.os.SystemClock
import io.livekit.android.room.track.AudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import livekit.org.webrtc.AudioTrackSink

// Each attachment owns its own sink. A late callback cannot update the next speaker's meter.
internal class VoiceMeter {
    private var track: AudioTrack? = null
    private var sink: LevelSink? = null

    fun follow(next: AudioTrack?) {
        if (next === track) return
        sink?.let { track?.removeSink(it) }
        track = next
        sink = next?.let { LevelSink().also(it::addSink) }
    }

    fun level(): Float = sink?.level(SystemClock.elapsedRealtime()) ?: 0f
}

private class LevelSink : AudioTrackSink {
    @Volatile private var lastFrame = 0L
    @Volatile private var energy = 0f

    fun level(now: Long): Float = if (now - lastFrame > 150) 0f else energy

    override fun onData(
        audioData: ByteBuffer,
        bitsPerSample: Int,
        sampleRate: Int,
        numberOfChannels: Int,
        numberOfFrames: Int,
        absoluteCaptureTimestampMs: Long,
    ) {
        if (bitsPerSample != 16) return
        val now = SystemClock.elapsedRealtime()
        val raw = pcmLevel(audioData, numberOfChannels * numberOfFrames)
        // Fast attack and a short decay bridge adjacent 10 ms WebRTC callbacks.
        val value = maxOf(raw, level(now) * .8f)
        energy = if (value < .01f) 0f else value
        lastFrame = now
    }
}

// Read little-endian PCM16 in place without retaining the shared buffer or moving its cursor.
internal fun pcmLevel(data: ByteBuffer, samples: Int): Float {
    val count = minOf(samples, data.remaining() / 2)
    if (count <= 0) return 0f
    val start = data.position()
    val swap = data.order() != ByteOrder.LITTLE_ENDIAN
    var power = 0L
    for (i in 0 until count) {
        val word = data.getShort(start + i * 2)
        val sample = if (swap) java.lang.Short.reverseBytes(word) else word
        power += sample * sample
    }
    if (power == 0L) return 0f
    // Map -54 to -12 dBFS onto the display range. Quiet rooms stay still.
    val db = 10 * log10(power.toDouble() / count / (32768.0 * 32768.0))
    return ((db + 54) / 42).toFloat().coerceIn(0f, 1f)
}
