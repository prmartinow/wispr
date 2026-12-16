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
import androidx.core.graphics.ColorUtils
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

// Palette, resting radius and motion are independent of the measured voice level.
private enum class Look(val colors: IntArray, val radius: Float, val speed: Float, val veil: Float,
                        val ribbon: Float = 0f) {
    Ready(rgb(0x67FFE2, 0x37DED9, 0x299BFF, 0x886AFF), .96f, 0f, .82f),
    Recording(rgb(0x61FFCF, 0x22FADA, 0x26C3FF, 0x9990FF), 1.01f, .84f, .94f, 1f),
    Transcribing(rgb(0xC0FFF9, 0x8ABFFF, 0x9775FF, 0xD4A8FF), .82f, 1.28f, .35f, .32f),
    Joining(rgb(0x8EEAE4, 0x83CFFF, 0x687DF5, 0x6874CB), .76f, 1.05f, .30f),
    Listening(rgb(0x62FFD5, 0x15F4DE, 0x109FFF, 0x766BFF), .96f, .53f, 1f),
    Thinking(rgb(0xFFAADC, 0xCA8AFF, 0x715DFF, 0x448DFF), .86f, 1.45f, .12f),
    Speaking(rgb(0xFFE7AA, 0xFF9952, 0xFF607D, 0xB34CFF), .94f, .86f, .68f),
    Quiet(rgb(0x97AEC7, 0x6893AA, 0x495C75, 0x677090), .75f, 0f, .18f)
}

private fun rgb(vararg colors: Int) = colors.apply {
    for (i in indices) this[i] = this[i] or (0xff shl 24)
}

@Composable
internal fun VoiceOrb(session: TalkSession, dictation: Dictation, modifier: Modifier) {
    val look = if (dictation.recording) Look.Recording
    else if (dictation.processing) Look.Transcribing
    else if (dictation.error != null) Look.Quiet
    else when (session.phase) {
        Phase.Idle -> if (session.error == null) Look.Ready else Look.Quiet
        Phase.Connecting, Phase.Waiting -> Look.Joining
        Phase.Listening -> if (session.muted) Look.Quiet else Look.Listening
        Phase.Thinking -> Look.Thinking
        Phase.Speaking -> Look.Speaking
    }
    val currentLook by rememberUpdatedState(look)
    var image by remember { mutableStateOf<Orb?>(null, neverEqualPolicy()) }
    LaunchedEffect(session, dictation) {
        val orb = Orb(currentLook)
        val duration = coroutineContext[MotionDurationScale]
        // Compose initializes its scale observer on first read. Do this before
        // entering snapshotFlow, whose read-only snapshot forbids that write.
        duration?.scaleFactor
        // Cancel and join the previous renderer on a turn change. Never queue stale frames.
        snapshotFlow { currentLook to (duration?.scaleFactor ?: 1f) }.collectLatest { (target, scale) ->
            val transition = orb.transitionTo(target)
            val seconds = if (target.ribbon > 0f || orb.ribbon > 0f) .56f else .38f
            val moving = scale > 0f && target.speed > 0f
            var previous = 0L
            var elapsed = 0f
            while (true) {
                val now = withFrameNanos { it }
                if (previous != 0L && now - previous < 31_000_000L) continue
                val dt = if (previous == 0L) 0f else (now - previous).coerceAtMost(80_000_000L) * 1e-9f
                previous = now
                elapsed += dt
                val mix = if (scale == 0f || image == null) 1f else min(1f, elapsed / (seconds * scale))
                transition(mix)
                // Ease out the previous voice during a handoff, even when settling into mute.
                val level = if (target == Look.Recording) dictation.level() else session.level()
                orb.advance(if (scale > 0f) dt / scale else 0f, if (moving) level else 0f,
                    settled = !moving && mix == 1f)
                withContext(Dispatchers.Default) { orb.plot() }
                orb.publish()
                image = orb
                if (mix == 1f && !moving) break
            }
        }
    }

    ComposeCanvas(modifier) {
        // Only the drawing observes new images, leaving controls and text alone.
        drawIntoCanvas { image?.draw(it.nativeCanvas, center.x, center.y, size.minDimension) }
    }
}

private const val SEGMENTS = 120
private val xs = FloatArray(SEGMENTS) { sin(2 * PI * it / SEGMENTS).toFloat() }
private val ys = FloatArray(SEGMENTS) { cos(2 * PI * it / SEGMENTS).toFloat() }

// A rippling sphere drawn as lines of latitude and a second ribbon folding around it.
// The meshes use the same phase, so the strands stay continuous across interruptions.
private class Orb(initial: Look) {
    private var time = 0f
    private var energy = 0f
    private var speed = initial.speed
    private var radius = initial.radius
    private var veil = initial.veil
    var ribbon = initial.ribbon
        private set
    private val colors = initial.colors.copyOf()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    private val light = LightField()
    private var recolor = true
    private lateinit var topGlow: Shader
    private lateinit var bottomGlow: Shader

    fun transitionTo(look: Look): (Float) -> Unit {
        val start = colors.copyOf()
        val r = radius
        val s = speed
        val v = veil
        val fromRibbon = ribbon
        var complete = false
        return { fraction ->
            if (!complete) {
                val t = fraction * fraction * (3 - 2 * fraction)
                radius = r + (look.radius - r) * t
                speed = s + (look.speed - s) * t
                veil = v + (look.veil - v) * t
                ribbon = fromRibbon + (look.ribbon - fromRibbon) * t
                for (i in colors.indices) colors[i] = ColorUtils.blendARGB(start[i], look.colors[i], t)
                recolor = true
                complete = fraction == 1f
            }
        }
    }

    fun advance(dt: Float, level: Float, settled: Boolean) {
        // Let consonants register quickly and let the shape relax between syllables.
        val tau = if (level > energy) .045f else .19f
        energy = if (settled) 0f else energy + (level - energy) * (1f - exp(-dt / tau))
        time += dt * (speed + energy * .93f)
    }

    // Geometry and the intensity field are worker-only. Publish finished pixels on
    // the UI thread, so drawing never reads arrays the next frame is changing.
    fun plot() {
        if (recolor) light.palette(colors)
        light.clear()
        mesh(true, 84)
        mesh(false, 56)
        light.shade()
    }

    private var size = 0f

    fun publish() {
        light.publish()
        size = .39f * (radius + .115f * energy)
        if (recolor) {
            recolor = false
            topGlow = RadialGradient(-.26f, -.33f, 1.06f, colors[0], colors[0] and 0xffffff, Shader.TileMode.CLAMP)
            bottomGlow = RadialGradient(.1f, .3f, .97f, colors[2], colors[2] and 0xffffff, Shader.TileMode.CLAMP)
        }
    }

    fun draw(canvas: Canvas, cx: Float, cy: Float, diameter: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        val unit = diameter * size
        canvas.scale(unit, unit)
        paint.style = Paint.Style.FILL
        paint.shader = topGlow
        paint.alpha = 60
        canvas.drawCircle(-.26f, -.33f, 1.06f, paint)
        paint.shader = bottomGlow
        paint.alpha = 80
        canvas.drawCircle(.1f, .3f, .97f, paint)
        light.draw(canvas, paint)
        canvas.restore()
    }

    private fun mesh(sphere: Boolean, rows: Int) {
        val azimuth = .45f + time * .19f
        val tilt = .76f + .25f * sin(time * .71f)
        val ca = cos(azimuth)
        val sa = sin(azimuth)
        val ct = cos(tilt)
        val st = sin(tilt)
        val gain = if (sphere) veil else .88f
        for (row in 0..rows) {
            val q = 2f * row / rows - 1f
            val h = 1f - q * q
            val phase = q * 2.7f + time
            val a = phase + if (sphere) 0f else .7f
            val b = q * -1.35f - time * .66f
            val c1 = cos(phase)
            val s1 = sin(phase)
            val c2 = cos(a)
            val s2 = sin(a)
            val c3 = cos(b)
            val s3 = sin(b)
            val gainPerLine = (if (row % 11 == 0) 48 else 22) * (.35f + .65f * h) * gain
            // Each strand has a corresponding wave. Keep the same vertices and phase
            // as it unfolds, even when the user stops midway through a transition.
            val march = if (sphere) time * .93f - q * 1.6f else -time * .72f + q * 1.32f
            val waveHeight = (.32f + .27f * energy) * (if (sphere) 1f else .75f)
            for (step in 0..SEGMENTS) {
                val j = step % SEGMENTS
                val x = xs[j]
                val y = ys[j]
                val twice = (2 * j) % SEGMENTS
                val triple = (3 * j) % SEGMENTS
                val wave = xs[twice] * c2 + ys[twice] * s2
                val fold = ys[triple] * c3 - xs[triple] * s3
                val px: Float
                val py: Float
                if (sphere) {
                    val latitude = q * 1.49f + h * ((.62f + .20f * energy) * wave + .1f * fold)
                    val r = .945f + (.024f + .062f * energy) * (xs[triple] * c1 + ys[triple] * s1) * h
                    val ring = cos(latitude) * r
                    px = x * ring
                    py = y * ring * st + sin(latitude) * r * ct
                } else {
                    val r = .69f + (.14f + .083f * energy) * wave + .112f * fold + .066f * q
                    px = x * r + .104f * (y * c1 - x * s1)
                    py = y * r + .1f * (xs[twice] * c3 + ys[twice] * s3)
                }
                val dx = px * ca - py * sa
                val dy = px * sa + py * ca
                if (ribbon == 0f) {
                    light.vertex(dx, dy, gainPerLine, step == 0)
                } else {
                    val taper = 1f - x * x
                    val crest = sin(x * (if (sphere) 8.6f else 6.1f) + march)
                    val ripple = sin(x * 13.5f + .6f * time + q * 2.4f)
                    val wy = taper * (waveHeight * crest + .09f * ripple + .085f * y + .14f * q)
                    val gain = gainPerLine * (1f - ribbon + ribbon * taper * taper * .47f)
                    light.vertex(dx + ribbon * (x * 1.17f - dx), dy + ribbon * (wy - dy), gain, step == 0)
                }
            }
        }
    }
}
