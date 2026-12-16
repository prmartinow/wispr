package de.wispr.talk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.core.graphics.ColorUtils
import kotlin.math.*

// Accumulate light instead of shading a separate full-size translucent surface for
// each filament. The work per frame is bounded even on very high density screens.
internal class LightField {
    private companion object {
        const val SIDE = 576
        const val SMALL = SIDE / 8
    }

    private val light = IntArray(SIDE * SIDE)
    private val pixels = IntArray(SIDE * SIDE)
    private val bloom = IntArray(SMALL * SMALL)
    private val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
    private val soft = Bitmap.createBitmap(SMALL, SMALL, Bitmap.Config.ARGB_8888)
    private val ramp = IntArray(256 * 256)
    private val bounds = RectF(-1.22f, -1.22f, 1.22f, 1.22f)
    private var x = 0f
    private var y = 0f

    fun palette(colors: IntArray) {
        for (i in 0..255) {
            val t = (i / 255f - .23f) / .54f
            val c = when {
                t < .27f -> ColorUtils.blendARGB(colors[0], colors[1], max(t, 0f) / .27f)
                t < .68f -> ColorUtils.blendARGB(colors[1], colors[2], (t - .27f) / .41f)
                else -> ColorUtils.blendARGB(colors[2], colors[3], (min(t, 1f) - .68f) / .32f)
            }
            for (j in 0..255) {
                ramp[(i shl 8) + j] = Color.rgb(min(255, Color.red(c) * j / 64),
                    min(255, Color.green(c) * j / 64), min(255, Color.blue(c) * j / 64))
            }
        }
    }

    fun clear() {
        light.fill(0)
        bloom.fill(0)
    }

    // Sample along a segment and share each sample between its four nearest pixels.
    fun vertex(px: Float, py: Float, strength: Float, first: Boolean) {
        val endX = (px * SIDE / bounds.width() + SIDE / 2).coerceIn(0f, SIDE - 2f)
        val endY = (py * SIDE / bounds.height() + SIDE / 2).coerceIn(0f, SIDE - 2f)
        if (!first) {
            val dx = endX - x
            val dy = endY - y
            val length = sqrt(dx * dx + dy * dy)
            val steps = length.toInt() + 1
            val amount = strength * length / steps
            val sx = dx / steps
            val sy = dy / steps
            repeat(steps) {
                val ix = x.toInt()
                val iy = y.toInt()
                val f = x - ix
                val g = y - iy
                val i = iy * SIDE + ix
                light[i] += (amount * (1 - f) * (1 - g) + .5f).toInt()
                light[i + 1] += (amount * f * (1 - g) + .5f).toInt()
                light[i + SIDE] += (amount * (1 - f) * g + .5f).toInt()
                light[i + SIDE + 1] += (amount * f * g + .5f).toInt()
                bloom[(iy shr 3) * SMALL + (ix shr 3)] += amount.toInt()
                x += sx
                y += sy
            }
        }
        x = endX
        y = endY
    }

    fun shade() {
        for (y in 0 until SIDE) {
            var i = y * SIDE
            for (x in 0 until SIDE) {
                val a = light[i]
                pixels[i] = if (a == 0) Color.BLACK else ramp[(((x + y) * 128 / SIDE) shl 8) + min(a, 255)]
                i++
            }
        }
        for (i in bloom.indices) {
            val at = ((i / SMALL + i % SMALL) * 128 / SMALL) shl 8
            bloom[i] = ramp[at + min(bloom[i] / 64, 255)]
        }
    }

    fun publish() {
        bitmap.setPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
        soft.setPixels(bloom, 0, SMALL, 0, 0, SMALL, SMALL)
    }

    fun draw(canvas: Canvas, paint: Paint) {
        paint.shader = null
        paint.isFilterBitmap = true
        paint.alpha = 230
        canvas.drawBitmap(bitmap, null, bounds, paint)
        paint.alpha = 158
        canvas.drawBitmap(soft, null, bounds, paint)
    }
}
