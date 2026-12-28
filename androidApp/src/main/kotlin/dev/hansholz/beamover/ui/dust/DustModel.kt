/*
 * The erosion field and the particle model below are derived from DustDissolve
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

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** No Android types in here: unit-tested on the JVM. */

internal enum class DustTier {
    FULL,
    REDUCED,
    NONE;

    companion object {
        const val FULL_CAP = 500
        const val REDUCED_CAP = 200
    }
}

internal enum class DustMotion {
    FLY,
    DRIFT,
}

/** In seconds. Short on purpose: it accompanies a removal, the list closes the gap underneath at once. */
internal class DustTiming(
    val dissolveStart: Double,
    val dissolveEnd: Double,
    val flightStart: Double,
    val flightStagger: Double,
    val flightMin: Double,
    val flightMax: Double,
) {
    val total: Double get() = flightStart + flightStagger + flightMax + 0.05

    val arrival: Double get() = flightStart + flightMin * 0.85

    companion object {
        val Fly = DustTiming(dissolveStart = 0.0, dissolveEnd = 0.50, flightStart = 0.22, flightStagger = 0.25, flightMin = 0.60, flightMax = 0.80)
        val Drift = DustTiming(dissolveStart = 0.0, dissolveEnd = 0.55, flightStart = 0.18, flightStagger = 0.35, flightMin = 0.55, flightMax = 0.85)

        const val FADE_SECONDS = 0.24
    }
}

/** A superellipse (|dx|^4 + |dy|^4)^(1/4), normalized per axis: 0 in the centre, 1 on the edge. */
internal fun centreDistance(x: Double, y: Double): Double {
    val dx = (x - 0.5) * 2
    val dy = (y - 0.5) * 2
    val d2x = dx * dx
    val d2y = dy * dy
    return min(sqrt(sqrt(d2x * d2x + d2y * d2y)), 1.0)
}

/** A pixel disappears when `-0.06 + 1.2 * progress` passes its value. Keep in sync with `dissolveField()` in [DUST_AGSL]. */
internal fun dissolveField(x: Double, y: Double): Double {
    val a = sin(x * 17 + y * 6) * 0.5 + sin(x * 7 - y * 13 + 1.7) * 0.35 + sin(y * 21 + x * 3 + 0.6) * 0.25
    return (1 - centreDistance(x, y)) * 0.82 + (a * 0.5 + 0.5) * 0.22
}

internal fun linearField(x: Double, y: Double): Double = (1 - centreDistance(x, y)) * 0.82 + 0.11
internal fun clipScale(progress: Double): Double = (1 - (-0.06 + 1.2 * progress - 0.11) / 0.82).coerceIn(0.0, 1.0)

/**
 * Parallel arrays: nothing is allocated per frame. Positions are fractions of the snapshot, drift and sizes in dp, times
 * in seconds.
 */
internal class DustParticles(val count: Int) {
    val nx = FloatArray(count)
    val ny = FloatArray(count)
    val spawn = FloatArray(count)
    val dx = FloatArray(count)
    val dy = FloatArray(count)
    val flightDelay = FloatArray(count)
    val duration = FloatArray(count)
    val jx = FloatArray(count)
    val jy = FloatArray(count)
    val k = FloatArray(count)
    val angleJitter = FloatArray(count)
    val size = FloatArray(count)
    val twinkle = FloatArray(count)
    val color = IntArray(count)

    companion object {
        /** One dot per about 45 dp^2. */
        fun countFor(widthDp: Float, heightDp: Float, cap: Int): Int =
            (widthDp * heightDp / 45f).toInt().coerceIn(min(60, cap), max(cap, 0))

        /** Seeded, so the same card always breaks up the same way. */
        fun build(count: Int, timing: DustTiming, shaderErosion: Boolean, seed: Long): DustParticles {
            val r = Random(seed)
            val p = DustParticles(count)
            fun spawnAt(f: Double): Double {
                val progress = ((f + 0.06) / 1.2).coerceIn(0.0, 1.0)
                return timing.dissolveStart + progress * (timing.dissolveEnd - timing.dissolveStart)
            }
            for (i in 0 until count) {
                val nx = r.nextDouble(0.0, 1.0)
                val ny = r.nextDouble(0.04, 0.96)
                val jitter = r.nextDouble(-0.05, 0.05)
                p.nx[i] = nx.toFloat()
                p.ny[i] = ny.toFloat()
                p.spawn[i] = spawnAt((if (shaderErosion) dissolveField(nx, ny) else linearField(nx, ny)) + jitter).toFloat()
                p.dx[i] = -r.nextDouble(8.0, 32.0).toFloat()
                p.dy[i] = r.nextDouble(-18.0, 8.0).toFloat()
                p.flightDelay[i] = r.nextDouble(0.0, max(timing.flightStagger, 0.0001)).toFloat()
                p.duration[i] = r.nextDouble(timing.flightMin, timing.flightMax + 0.0001).toFloat()
                p.jx[i] = r.nextDouble(-1.0, 1.0).toFloat()
                p.jy[i] = r.nextDouble(-1.0, 1.0).toFloat()
                p.k[i] = r.nextDouble(0.6, 1.4).toFloat()
                p.angleJitter[i] = r.nextDouble(-1.0, 1.0).toFloat()
                p.size[i] = r.nextDouble(1.8, 3.2).toFloat()
                p.twinkle[i] = r.nextDouble(0.0, 2 * PI).toFloat()
                p.color[i] = 0xFFFFFFFF.toInt()
            }
            return p
        }
    }
}

/**
 * A dot over a (nearly) transparent pixel, e.g. in a rounded corner, takes the color at the middle of its row, so no dark
 * specks appear.
 */
internal fun DustParticles.sampleColors(pixel: (Float, Float) -> Int) {
    for (i in 0 until count) {
        var c = pixel(nx[i], ny[i])
        if ((c ushr 24) < 96) c = pixel(0.5f, ny[i])
        color[i] = c or (0xFF shl 24)
    }
}

/**
 * Control points at a quarter and three quarters of the chord, pushed by a fifth of its length upward, or right for a
 * vertical chord.
 */
internal fun arcControls(x0: Float, y0: Float, x3: Float, y3: Float, out: FloatArray) {
    val dx = x3 - x0
    val dy = y3 - y0
    val length = sqrt(dx * dx + dy * dy)
    if (length < 1f) {
        out[0] = x0; out[1] = y0; out[2] = x3; out[3] = y3
        return
    }
    // The chord's normal; flipped so it points up, or right when the chord is vertical.
    var nx = dy / length
    var ny = -dx / length
    if (ny > 0f || (ny == 0f && nx < 0f)) { nx = -nx; ny = -ny }
    val bulge = length * 0.2f
    out[0] = x0 + dx * 0.25f + nx * bulge
    out[1] = y0 + dy * 0.25f + ny * bulge
    out[2] = x0 + dx * 0.75f + nx * bulge
    out[3] = y0 + dy * 0.75f + ny * bulge
}

internal fun bezier(a: Float, b: Float, c: Float, d: Float, u: Float): Float {
    val m = 1 - u
    return m * m * m * a + 3 * m * m * u * b + 3 * m * u * u * c + u * u * u * d
}

internal fun ramp(t: Float, a: Float, b: Float): Float = ((t - a) / (b - a)).coerceIn(0f, 1f)
internal fun smooth(x: Float): Float = x * x * (3 - 2 * x)
internal fun easeOut(x: Float): Float = 1 - (1 - x).pow(3)

/** Each held item goes right after the one that preceded it in [old], so nothing jumps while the snapshot is taken. */
internal fun <T> mergeHeld(old: List<T>, new: List<T>, held: Map<String, T>, key: (T) -> String): List<T> {
    if (held.isEmpty()) return new
    val result = ArrayList(new)
    val present = new.mapTo(HashSet(), key)
    old.forEachIndexed { i, item ->
        val k = key(item)
        val keep = held[k] ?: return@forEachIndexed
        if (k in present) return@forEachIndexed
        var at = 0
        for (j in i - 1 downTo 0) {
            val index = result.indexOfFirst { key(it) == key(old[j]) }
            if (index >= 0) { at = index + 1; break }
        }
        result.add(at, keep)
        present += k
    }
    return result
}
