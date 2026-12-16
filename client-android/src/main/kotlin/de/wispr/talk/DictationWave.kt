package de.wispr.talk

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

@Composable
internal fun DictationWave(dictation: Dictation, modifier: Modifier) {
    var image by remember { mutableStateOf<WaveField?>(null, neverEqualPolicy()) }
    LaunchedEffect(dictation) {
        val duration = coroutineContext[MotionDurationScale]
        val wave = withContext(Dispatchers.Default) { WaveField() }
        var time = 0f
        var energy = 0f
        snapshotFlow {
            Triple(dictation.recording, dictation.processing, duration?.scaleFactor ?: 1f)
        }.collectLatest { (recording, processing, scale) ->
            val moving = (recording || processing) && scale > 0f
            var previous = 0L
            while (true) {
                if (moving) {
                    val now = withFrameNanos { it }
                    if (previous != 0L && now - previous < 31_000_000L) continue
                    val dt = if (previous == 0L) 0f else (now - previous).coerceAtMost(80_000_000L) * 1e-9f
                    previous = now
                    val input = if (recording) dictation.level() else 0f
                    val tau = if (input > energy) .04f else .17f
                    energy += (input - energy) * (1f - exp(-dt / tau))
                    time += dt / scale * (if (processing) 1.8f else .78f + 2.4f * energy)
                } else {
                    time = 0f
                    energy = 0f
                }
                withContext(Dispatchers.Default) { wave.plot(time, energy) }
                wave.publish()
                image = wave
                if (!moving) break
            }
        }
    }

    ComposeCanvas(modifier) {
        drawIntoCanvas { image?.draw(it.nativeCanvas, size.width, size.height) }
    }
}

private const val STEPS = 224
private const val DIAGONAL = .70710678f

private class WaveField {
    private val light = LightField().apply {
        palette(intArrayOf(0xFF63FFD8.toInt(), 0xFF16E1F7.toInt(), 0xFF3A85FF.toInt(), 0xFFBF9BFF.toInt()))
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    private val mint = RadialGradient(-.52f, -.16f, .97f, 0xFF19DFCA.toInt(), 0x0019DFCA, Shader.TileMode.CLAMP)
    private val violet = RadialGradient(.48f, .12f, 1f, 0xFF626AFF.toInt(), 0x00626AFF, Shader.TileMode.CLAMP)

    // Two counter-travelling ribbons. Compute the harmonics once per column, then
    // vary their phase across strands without calling trig functions per vertex.
    private val front = Ribbon(8.7f, 15.3f)
    private val back = Ribbon(10.3f, 5.5f)

    fun plot(time: Float, energy: Float) {
        light.clear()
        val amplitude = .85f + .28f * energy
        for (row in 0..48) {
            val p = row / 24f - 1f
            front.plot(light, p, .24f + time - 1.22f * p, -.64f - time * .4f + 1.72f * p,
                .76f * amplitude, .13f * amplitude, .13f * p, if (row % 8 == 0) 37f else 19f)
        }
        for (row in 0..28) {
            val p = row / 14f - 1f
            back.plot(light, p, 2.35f - time * .63f + 1.54f * p, -.48f + time - .82f * p,
                .48f * amplitude, .20f * amplitude, -.17f * p, if (row % 7 == 0) 24f else 11f)
        }
        light.shade()
    }

    fun publish() = light.publish()

    fun draw(canvas: Canvas, width: Float, height: Float) {
        canvas.save()
        canvas.translate(width / 2, height / 2)
        canvas.scale(width * .325f, min(height * .445f, width * .35f))
        paint.shader = mint
        paint.alpha = 42
        canvas.drawCircle(-.52f, -.16f, .97f, paint)
        paint.shader = violet
        paint.alpha = 58
        canvas.drawCircle(.48f, .12f, 1f, paint)
        // Align the shared LightField's diagonal color ramp with the horizontal axis.
        canvas.rotate(-45f)
        light.draw(canvas, paint)
        canvas.restore()
    }
}

private class Ribbon(a: Float, b: Float) {
    private val u = FloatArray(STEPS + 1) { 2f * it / STEPS - 1f }
    private val sinA = FloatArray(u.size) { sin(a * u[it]) }
    private val cosA = FloatArray(u.size) { cos(a * u[it]) }
    private val sinB = FloatArray(u.size) { sin(b * u[it]) }
    private val cosB = FloatArray(u.size) { cos(b * u[it]) }

    fun plot(light: LightField, depth: Float, a: Float, b: Float,
             first: Float, second: Float, lift: Float, brightness: Float) {
        val ca = first * cos(a)
        val sa = first * sin(a)
        val cb = second * cos(b)
        val sb = second * sin(b)
        val taper = 1f - .21f * depth * depth
        for (i in u.indices) {
            val x = u[i] * 1.48f
            val h = 1f - u[i] * u[i]
            val y = h * h * taper * (sinA[i] * ca + cosA[i] * sa + sinB[i] * cb + cosB[i] * sb + lift)
            light.vertex((x - y) * DIAGONAL, (x + y) * DIAGONAL, brightness * h * h, i == 0)
        }
    }
}
