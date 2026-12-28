/*
 * Parts of the effect are derived from DustDissolve (repgem-catalog,
 * packages/android/dust-dissolve-android); the rest is BeamOver's own.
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

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.toSize
import androidx.core.graphics.get
import dev.hansholz.beamover.diagnostics.Diagnostics
import dev.hansholz.beamover.ui.Haptics
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.Signal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How the effect works: docs/TECHNICAL.md, "Dust effect". */

private const val TAG = "BeamOverDust"

/** More fall back to the fade ([DustTier.NONE]). */
private const val MAX_DUST = 6
private const val STAGGER_NANOS = 40_000_000L

/** [felt] is false for a card that leaves on its own: only what the user removes rustles. */
internal data class DustDeparture(val sourceKey: String, val targetKey: String? = null, val felt: Boolean = true)
internal data class DustArrival(val sourceKey: String, val bubbleKeys: List<String>)

@Composable
internal fun rememberDustState(): DustState {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val haptics = LocalHaptics.current
    return remember(haptics) { DustState(context, scope, haptics) }
}

/** Main thread only. */
@Stable
internal class DustState(private val context: Context, internal val scope: CoroutineScope, private val haptics: Haptics) {
    private class Placed(val node: Any, val bounds: Rect, val visible: Rect)

    private val sources = HashMap<String, Placed>()
    private val sourceLayers = HashMap<String, GraphicsLayer>()
    private val targets = HashMap<String, Placed>()
    internal val effects = mutableStateListOf<DustEffect>()
    /** The overlay has taken over the card: its list item leaves without a fade of its own. */
    private val takenOver = mutableStateMapOf<String, Boolean>()
    private val pulses = mutableStateMapOf<String, Long>()
    /** Null while the card is hidden, until its effect starts. Read in the card's draw pass. */
    private val assembling = mutableStateMapOf<String, DustEffect?>()
    /** Their layer has something to snapshot. */
    private val recorded = HashSet<String>()
    private var revealShader: Any? = null
    internal var frameNanos by mutableLongStateOf(0L)
        private set
    internal var origin = Offset.Zero
    internal var uncovered: Rect? = null

    private val Placed.inView: Rect get() = uncovered?.let { visible.intersect(it) } ?: visible

    internal fun scrolled(area: Rect, dy: Float) {
        if (dy != 0f) effects.forEach { it.scrolled(area, dy) }
    }

    private val defaultFadeOut: FiniteAnimationSpec<Float> = spring(stiffness = Spring.StiffnessMediumLow)

    fun fadeOutSpec(key: String): FiniteAnimationSpec<Float>? = if (takenOver[key] == true) null else defaultFadeOut

    private val defaultFadeIn: FiniteAnimationSpec<Float> = spring(stiffness = Spring.StiffnessMediumLow)

    fun fadeInSpec(key: String): FiniteAnimationSpec<Float>? = if (key in assembling) null else defaultFadeIn

    internal fun sourceBounds(key: String): Rect? = sources[key]?.bounds

    internal fun markRecorded(key: String) { recorded += key }

    /**
     * Null = drawn normally, else the erosion progress (1 = still hidden). Reads frame state only while the card
     * assembles.
     */
    internal fun reveal(key: String): Float? {
        if (key !in assembling) return null
        val effect = assembling[key] ?: return 1f
        return effect.revealProgress(frameNanos)
    }

    internal fun revealEffect(width: Float, height: Float, progress: Float): androidx.compose.ui.graphics.RenderEffect? {
        if (Build.VERSION.SDK_INT < 33 || !DustTiers.shaderErosion) return null
        val shader = (revealShader as? DustRevealShader) ?: DustRevealShader(context.resources.displayMetrics.density).also { revealShader = it }
        return shader.effect(width, height, progress)
    }

    /** Call in the composition that adds the card, before it draws. */
    internal fun arrive(arrival: DustArrival) {
        if (Diagnostics.dustTier == "off") return
        val bubble = arrival.bubbleKeys.firstOrNull { key ->
            val t = targets[key] ?: return@firstOrNull false
            t.inView.height >= t.bounds.height * 0.5f && t.inView.width >= t.bounds.width * 0.5f
        } ?: return
        val tier = DustTiers.detect(context)
        if (tier == DustTier.NONE || effects.count { it.tier != DustTier.NONE } >= MAX_DUST) return
        val key = arrival.sourceKey
        assembling[key] = null
        scope.launch {
            try {
                // Wait for the card's first frame (placed and recorded, still invisible).
                var frames = 0
                while (sources[key] == null || key !in recorded) {
                    withFrameNanos { }
                    if (++frames > 20 || key !in assembling) { assembling.remove(key); return@launch }
                }
                val placed = sources.getValue(key)
                val snapshot = sourceLayers.getValue(key).toImageBitmap()
                val density = context.resources.displayMetrics.density
                val shader = DustTiers.shaderErosion
                val effect = withContext(Dispatchers.Default) {
                    val cap = if (tier == DustTier.FULL) DustTier.FULL_CAP else DustTier.REDUCED_CAP
                    val count = DustParticles.countFor(placed.bounds.width / density, placed.bounds.height / density, cap)
                    val particles = DustParticles.build(count, DustTiming.Fly, shader, key.hashCode().toLong()).also { p -> sample(snapshot, p) }
                    DustEffect(key, snapshot, placed.bounds, placed.visible, tier, DustMotion.FLY, bubble, DustTiming.Fly, particles, density, 0L, reverse = true)
                }
                if (key !in assembling) return@launch // left again meanwhile
                assembling[key] = effect
                effects += effect
                Log.i(TAG, "$key: $tier ASSEMBLE ← $bubble, ${effect.particleCount} particles${if (shader) ", shader" else ""}")
            } catch (e: Throwable) {
                Log.w(TAG, "assemble of $key failed", e)
                assembling.remove(key)
            }
        }
    }

    internal fun placeSource(key: String, node: Any, layer: GraphicsLayer, coordinates: LayoutCoordinates) {
        val position = coordinates.positionInWindow()
        sources[key] = Placed(node, Rect(position, coordinates.size.toSize()), coordinates.boundsInWindow())
        sourceLayers[key] = layer
    }

    internal fun removeSource(key: String, node: Any) {
        if (sources[key]?.node === node) { sources.remove(key); sourceLayers.remove(key); recorded.remove(key) }
    }

    internal fun placeTarget(key: String, node: Any, coordinates: LayoutCoordinates) {
        targets[key] = Placed(node, Rect(coordinates.positionInWindow(), coordinates.size.toSize()), coordinates.boundsInWindow())
    }

    internal fun removeTarget(key: String, node: Any) {
        if (targets[key]?.node === node) targets.remove(key)
    }

    internal fun targetBounds(key: String): Rect? = targets[key]?.bounds

    /** Reads frame state only while the entry pulses. */
    internal fun pulse(key: String): Float {
        val start = pulses[key] ?: return 0f
        val t = ((frameNanos - start) / 1e9).toFloat()
        return if (t < 0f) 0f else if (t < 0.12f) smooth(t / 0.12f) else 1f - smooth(ramp(t, 0.12f, 0.6f))
    }

    /** Returns once the overlay shows the snapshots, so the caller can drop the cards from the list. */
    suspend fun capture(departures: List<DustDeparture>) {
        if (Diagnostics.dustTier == "off") return
        // A card that leaves while it still assembles is shown whole for its snapshot.
        for (d in departures) if (d.sourceKey in assembling) {
            assembling.remove(d.sourceKey)
            effects.removeAll { it.key == d.sourceKey && it.reverse }
            withFrameNanos { }
        }
        val visible = departures.mapNotNull { d ->
            val placed = sources[d.sourceKey] ?: return@mapNotNull null
            val layer = sourceLayers[d.sourceKey] ?: return@mapNotNull null
            if (placed.inView.height < 1f || placed.inView.width < 1f) return@mapNotNull null
            Triple(d, placed, layer)
        }.sortedBy { it.second.bounds.top }
        if (visible.isEmpty()) return
        val tier = DustTiers.detect(context)
        val running = effects.count { it.tier != DustTier.NONE }
        // Effects that start together share the particle budget of about two.
        val share = if (visible.size <= 2) 1f else 2f / visible.size
        val started = coroutineScope {
            visible.mapIndexed { i, (d, placed, layer) ->
                val own = if (tier == DustTier.NONE || running + i >= MAX_DUST) DustTier.NONE else tier
                async { prepare(d, placed, layer, own, share, i) }
            }.awaitAll()
        }.filterNotNull()
        if (started.isEmpty()) return
        for (effect in started) { takenOver[effect.key] = true; effects += effect }
        if (visible.any { it.first.felt } && started.any { it.tier != DustTier.NONE }) haptics.play(Signal.DUST)
        // One frame for the items to pick up their missing fade-out, one for the overlay to draw.
        repeat(2) { withFrameNanos { } }
    }

    private suspend fun prepare(d: DustDeparture, placed: Placed, layer: GraphicsLayer, tier: DustTier, share: Float, index: Int): DustEffect? {
        val snapshot: ImageBitmap = try {
            layer.toImageBitmap()
        } catch (e: Throwable) { // also out of memory: the picture is as tall as the card
            Log.w(TAG, "snapshot of ${d.sourceKey} failed", e)
            return null
        }
        val density = context.resources.displayMetrics.density
        val bounds = placed.bounds
        // Decided once, never mid-flight.
        val target = d.targetKey?.takeIf { key ->
            val t = targets[key] ?: return@takeIf false
            t.inView.height >= t.bounds.height * 0.5f && t.inView.width > 0f
        }
        val motion = if (target != null && tier != DustTier.NONE) DustMotion.FLY else DustMotion.DRIFT
        val timing = if (motion == DustMotion.FLY) DustTiming.Fly else DustTiming.Drift
        val shader = tier != DustTier.NONE && DustTiers.shaderErosion
        // Reading the snapshot back, the particles and compiling the shader take a few milliseconds each, which the
        // list's own animation needs.
        val effect = withContext(Dispatchers.Default) {
            val particles = if (tier == DustTier.NONE) null else {
                val cap = ((if (tier == DustTier.FULL) DustTier.FULL_CAP else DustTier.REDUCED_CAP) * share).toInt().coerceAtLeast(60)
                val count = DustParticles.countFor(bounds.width / density, bounds.height / density, cap)
                DustParticles.build(count, timing, shader, d.sourceKey.hashCode().toLong()).also { p -> sample(snapshot, p) }
            }
            DustEffect(d.sourceKey, snapshot, bounds, placed.visible, tier, motion, target, timing, particles, density, index * STAGGER_NANOS).also {
                if (shader) it.useShaderErosion()
            }
        }
        val particles = effect.particleCount
        Log.i(TAG, "${d.sourceKey}: $tier $motion${if (motion == DustMotion.FLY) " → $target" else ""}, $particles particles${if (shader) ", shader" else ""}")
        return effect
    }

    /** A hardware bitmap can't be read. */
    private fun sample(snapshot: ImageBitmap, particles: DustParticles) {
        val source = snapshot.asAndroidBitmap()
        val readable = if (source.config == Bitmap.Config.HARDWARE) source.copy(Bitmap.Config.ARGB_8888, false) ?: return else source
        val w = readable.width - 1
        val h = readable.height - 1
        particles.sampleColors { x, y -> readable[(x * w).toInt().coerceIn(0, w), (y * h).toInt().coerceIn(0, h)] }
        if (readable !== source) readable.recycle()
    }

    internal suspend fun runClock() {
        snapshotFlow { effects.size + pulses.size }.collectLatest { n ->
            if (n == 0) return@collectLatest
            while (true) withFrameNanos { now -> step(now) }
        }
    }

    private fun step(now: Long) {
        frameNanos = now
        var i = 0
        while (i < effects.size) {
            val e = effects[i]
            if (e.startNanos < 0) e.startNanos = now + e.delayNanos
            val t = e.time(now)
            if (e.target != null && !e.arrived && t >= e.timing.arrival) {
                e.arrived = true
                pulses[e.target] = now
            }
            if (t >= e.duration) {
                effects.removeAt(i)
                if (e.reverse) assembling.remove(e.key) else takenOver.remove(e.key)
                continue
            }
            i++
        }
        if (pulses.isNotEmpty()) pulses.entries.removeAll { (now - it.value) / 1e9 > 0.65 }
    }

    internal fun draw(scope: DrawScope) {
        frameNanos // redraw every frame while the clock runs
        if (effects.isEmpty()) return
        scope.drawIntoCanvas { canvas ->
            for (e in effects) e.draw(canvas.nativeCanvas, frameNanos, origin, this)
        }
    }
}
