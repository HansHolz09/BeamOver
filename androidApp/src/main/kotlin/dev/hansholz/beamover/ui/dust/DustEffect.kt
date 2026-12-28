/*
 * The particle motion in DustEffect.drawParticles is derived from DustDissolve
 * (repgem-catalog, packages/android/dust-dissolve-android), reimplemented for BeamOver.
 *
 * MIT License
 *
 * Copyright (c) 2026 ismnoiet
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package dev.hansholz.beamover.ui.dust

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * [bounds] and [visible] in window coordinates. Everything it draws with is made when it fires; a frame only writes
 * numbers into the preallocated arrays.
 */
internal class DustEffect(
    val key: String,
    snapshot: ImageBitmap,
    bounds: Rect,
    visible: Rect,
    val tier: DustTier,
    private val motion: DustMotion,
    val target: String?,
    val timing: DustTiming,
    private val particles: DustParticles?,
    private val density: Float,
    val delayNanos: Long,
    /**
     * Played backwards, from the sender's bubble into the live card [key], which reveals itself; the overlay draws only
     * the particles.
     */
    val reverse: Boolean = false,
) {
    private var bounds = bounds
    private var visible = visible

    fun scrolled(area: Rect, dy: Float) {
        if (reverse || !area.contains(start)) return // an assembling card is followed where it is, see [draw]
        bounds = bounds.translate(0f, dy)
        visible = visible.translate(0f, dy)
    }

    private val start = visible.center
    private val bitmap: Bitmap = snapshot.asAndroidBitmap()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var erosion: DustErosion? = null
    private var erosionPaint: Paint? = null

    /** Its stagger included; negative until the first frame. */
    var startNanos = -1L
    var arrived = reverse
    private var lastBounds = bounds

    val particleCount: Int get() = particles?.count ?: 0

    val duration: Double get() = if (tier == DustTier.NONE) DustTiming.FADE_SECONDS else timing.total

    fun time(now: Long): Double = if (startNanos < 0 || now < startNanos) -1.0 else (now - startNanos) / 1e9

    private fun forward(now: Long): Double {
        val t = time(now)
        return if (!reverse || t < 0) t else max(0.0, timing.total - t)
    }

    /** 1 = not there yet, 0 = whole. */
    fun revealProgress(now: Long): Float {
        val t = time(now)
        if (t < 0) return 1f
        return ramp(forward(now).toFloat(), timing.dissolveStart.toFloat(), timing.dissolveEnd.toFloat())
    }

    @RequiresApi(33)
    fun useShaderErosion() {
        val content = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val e = DustErosion(content, bitmap.width.toFloat(), bitmap.height.toFloat(), density)
        erosion = e
        erosionPaint = Paint().apply { shader = e.shader }
    }

    // One quad (4 vertices, 2 triangles) per dot, plus one per sparkle.
    private val sparkles = if (particles != null && tier == DustTier.FULL) particles.count / SPARKLE_EVERY else 0
    private val quads = (particles?.count ?: 0) + sparkles
    private val verts = FloatArray(quads * 8)
    private val colors = IntArray(quads * 4)
    private val texs = FloatArray(quads * 8).also { t ->
        for (q in 0 until quads) {
            val left = if (q < (particles?.count ?: 0)) 2f else 34f // dot or star in the atlas
            t[q * 8] = left; t[q * 8 + 1] = 2f
            t[q * 8 + 2] = left + 28f; t[q * 8 + 3] = 2f
            t[q * 8 + 4] = left + 28f; t[q * 8 + 5] = 30f
            t[q * 8 + 6] = left; t[q * 8 + 7] = 30f
        }
    }
    private val indices = ShortArray(quads * 6).also { ix ->
        for (q in 0 until quads) {
            val b = (q * 4).toShort()
            ix[q * 6] = b; ix[q * 6 + 1] = (b + 1).toShort(); ix[q * 6 + 2] = (b + 2).toShort()
            ix[q * 6 + 3] = b; ix[q * 6 + 4] = (b + 2).toShort(); ix[q * 6 + 5] = (b + 3).toShort()
        }
    }
    private val controls = FloatArray(4)
    private val clipPath = Path()
    private var lastTarget: Rect? = null

    fun draw(canvas: Canvas, now: Long, origin: Offset, dust: DustState) {
        if (reverse) {
            val live = dust.sourceBounds(key)?.also { lastBounds = it } ?: lastBounds
            val t = forward(now)
            if (particles != null && t >= 0) {
                drawParticles(t.toFloat(), live.left - origin.x, live.top - origin.y, live.width, live.height, origin, dust)
                canvas.drawVertices(Canvas.VertexMode.TRIANGLES, verts.size, verts, 0, texs, 0, colors, 0, indices, 0, indices.size, DustAtlas.paint)
            }
            return
        }
        val t = time(now)
        val ox = bounds.left - origin.x
        val oy = bounds.top - origin.y
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()

        canvas.withClip(visible.left - origin.x, visible.top - origin.y, visible.right - origin.x, visible.bottom - origin.y) {
            if (tier == DustTier.NONE) {
                val f = smooth(ramp(t.toFloat(), 0f, DustTiming.FADE_SECONDS.toFloat()))
                val s = 1f - 0.06f * f
                translate(ox + w / 2, oy + h / 2)
                scale(s, s)
                bitmapPaint.alpha = ((1f - f) * 255).toInt()
                drawBitmap(bitmap, -w / 2, -h / 2, bitmapPaint)
            } else {
                val progress = ramp(t.toFloat(), timing.dissolveStart.toFloat(), timing.dissolveEnd.toFloat())
                val e = erosion
                val paint = erosionPaint
                if (progress < 1f) {
                    if (e != null && paint != null && Build.VERSION.SDK_INT >= 33) {
                        e.progress(progress)
                        translate(ox, oy)
                        drawRect(0f, 0f, w, h, paint)
                    } else {
                        clipPath(centreClip(clipPath, ox, oy, w, h, clipScale(progress.toDouble()).toFloat()))
                        drawBitmap(bitmap, ox, oy, bitmapPaint)
                    }
                }
            }
        }

        if (particles != null && t >= 0) {
            drawParticles(t.toFloat(), ox, oy, w, h, origin, dust)
            canvas.drawVertices(Canvas.VertexMode.TRIANGLES, verts.size, verts, 0, texs, 0, colors, 0, indices, 0, indices.size, DustAtlas.paint)
        }
    }

    private fun drawParticles(t: Float, ox: Float, oy: Float, w: Float, h: Float, origin: Offset, dust: DustState) {
        val p = particles ?: return
        val d = density
        val p0x = ox + w / 2
        val p0y = oy + h / 2
        var p3x = p0x
        var p3y = p0y
        val fly = motion == DustMotion.FLY && target != null
        if (fly) {
            // The entry moves while the list closes the gap: aim at where it is.
            val g = dust.targetBounds(target)?.also { lastTarget = it } ?: lastTarget
            if (g != null) { p3x = g.center.x - origin.x; p3y = g.center.y - origin.y }
            arcControls(p0x, p0y, p3x, p3y, controls)
        }
        val flightStart = timing.flightStart.toFloat()
        val driftAngle = (-62.0 * PI / 180).toFloat()
        for (i in 0 until p.count) {
            val age = t - p.spawn[i]
            if (age < 0f) { hide(i); continue }
            val ownX = ox + p.nx[i] * w
            val ownY = oy + p.ny[i] * h
            val drift = easeOut(min(age / 0.55f, 1f))
            val baseX = ownX + p.dx[i] * d * drift
            val baseY = ownY + p.dy[i] * d * drift
            val fs = max(p.spawn[i] + 0.05f, flightStart + p.flightDelay[i])
            val u = ramp(t, fs, fs + p.duration[i])
            val e = smooth(u)
            val x: Float
            val y: Float
            val fadeStart: Float
            var shrink = 1f
            if (fly) {
                val k = sin(PI.toFloat() * e)
                x = bezier(p0x, controls[0], controls[2], p3x, e) + (baseX - p0x) * (1 - e) + p.jx[i] * 20 * d * k
                y = bezier(p0y, controls[1], controls[3], p3y, e) + (baseY - p0y) * (1 - e) + p.jy[i] * 20 * d * k
                fadeStart = 0.85f
                shrink = 1f - 0.35f * e
            } else {
                val a = driftAngle + p.angleJitter[i] * 0.7f
                val dist = 90f * d * p.k[i]
                val wob = (p.jy[i] * 14 * sin(PI.toFloat() * e) + sin(e * 7 + p.twinkle[i]) * 4 * e) * d
                x = baseX + cos(a) * dist * e - sin(a) * wob
                y = baseY + sin(a) * dist * e + cos(a) * wob
                fadeStart = 0.45f
            }
            val twinkle = 0.8f + 0.2f * sin(t * 16 + p.twinkle[i])
            val alpha = ramp(age, 0f, 0.06f) * (1 - ramp(u, fadeStart, 1f)) * twinkle
            if (alpha <= 0.01f) { hide(i); continue }
            quad(i, x, y, p.size[i] * shrink * d / 2, alpha, p.color[i])
            if (sparkles > 0 && i % SPARKLE_EVERY == 0 && i / SPARKLE_EVERY < sparkles) {
                val env = max(0f, sin(t * 11 + p.twinkle[i]))
                quad(p.count + i / SPARKLE_EVERY, x, y, (3 + 7 * env * env) * d, alpha * (0.4f + 0.6f * env), -1)
            }
        }
    }

    private fun hide(i: Int) {
        val v = i * 8
        verts.fill(0f, v, v + 8)
        colors.fill(0, i * 4, i * 4 + 4)
        if (sparkles > 0 && i % SPARKLE_EVERY == 0 && i / SPARKLE_EVERY < sparkles) {
            val s = particles!!.count + i / SPARKLE_EVERY
            verts.fill(0f, s * 8, s * 8 + 8)
            colors.fill(0, s * 4, s * 4 + 4)
        }
    }

    private fun quad(q: Int, x: Float, y: Float, r: Float, alpha: Float, rgb: Int) {
        val v = q * 8
        verts[v] = x - r; verts[v + 1] = y - r
        verts[v + 2] = x + r; verts[v + 3] = y - r
        verts[v + 4] = x + r; verts[v + 5] = y + r
        verts[v + 6] = x - r; verts[v + 7] = y + r
        val c = ((alpha.coerceIn(0f, 1f) * 255).toInt() shl 24) or (rgb and 0xFFFFFF)
        colors.fill(c, q * 4, q * 4 + 4)
    }

    private companion object {
        const val SPARKLE_EVERY = 60
    }
}

/** One texture for dots and stars: all dots of an effect are one draw call. */
internal fun centreClip(path: Path, x: Float, y: Float, w: Float, h: Float, scale: Float): Path {
    val hw = w * scale / 2
    val hh = h * scale / 2
    val r = min(hw, hh) * 0.6f
    path.rewind()
    path.addRoundRect(x + w / 2 - hw, y + h / 2 - hh, x + w / 2 + hw, y + h / 2 + hh, r, r, Path.Direction.CW)
    return path
}

private object DustAtlas {
    val paint: Paint by lazy {
        val bitmap = createBitmap(64, 32)
        val canvas = Canvas(bitmap)
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = -1 }
        canvas.drawCircle(16f, 16f, 13.5f, white)
        val star = Path()
        val points = floatArrayOf(0f, -1f, 0.16f, -0.16f, 1f, 0f, 0.16f, 0.16f, 0f, 1f, -0.16f, 0.16f, -1f, 0f, -0.16f, -0.16f)
        for (j in 0 until 8) {
            val px = 48f + points[j * 2] * 14f
            val py = 16f + points[j * 2 + 1] * 14f
            if (j == 0) star.moveTo(px, py) else star.lineTo(px, py)
        }
        star.close()
        canvas.drawPath(star, white)
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
    }
}
