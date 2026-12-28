/*
 * The AGSL erosion shader below is derived from DustDissolve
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

import android.graphics.BitmapShader
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.asComposeRenderEffect

/** A paint shader over the snapshot's bitmap, not a RenderEffect, so the overlay needs no layer per effect. */
internal const val DUST_AGSL = """
uniform shader content;      // the snapshot (bitmap shader, pixel coordinates)
uniform float2 size;         // snapshot size in px
uniform float dpr;           // pixels per dp
uniform float progress;      // 0 = intact ... 1 = fully gone

// Must match dissolveField() in DustModel.kt, so the dust is born exactly where the card is eaten away.
// Edges first, centre last: one minus a superellipse distance from the centre, normalized per axis.
float dissolveField(float2 uv) {
    float x = uv.x;
    float y = uv.y;
    float2 d = (uv - 0.5) * 2.0;
    float2 d2 = d * d;
    float r = min(sqrt(sqrt(d2.x * d2.x + d2.y * d2.y)), 1.0);
    float a = sin(x * 17.0 + y * 6.0) * 0.5
            + sin(x * 7.0 - y * 13.0 + 1.7) * 0.35
            + sin(y * 21.0 + x * 3.0 + 0.6) * 0.25;
    return (1.0 - r) * 0.82 + (a * 0.5 + 0.5) * 0.22;
}

float hash21(float2 p) {
    p = fract(p * float2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

half4 main(float2 coord) {
    // Outside the card there is nothing: older Skia clamps "content" to its edge pixels.
    if (coord.x < 0.0 || coord.y < 0.0 || coord.x > size.x || coord.y > size.y) { return half4(0.0); }
    half4 color = content.eval(coord);
    if (progress <= 0.0) { return color; }
    float f = dissolveField(coord / size);
    float th = -0.06 + 1.2 * progress;
    float n = hash21(floor(coord / (dpr * 0.67)));
    float d = f - th + 0.05;
    float vis = step(n * 0.10, d);
    float rim = vis * (1.0 - smoothstep(0.0, 0.05, d));
    half3 glow = half3(0.93, 0.88, 1.0) * color.a;
    half3 rgb = mix(color.rgb, glow, half(rim * 0.45));
    return half4(rgb, color.a) * half(vis);
}
"""

@RequiresApi(33)
internal class DustErosion(content: BitmapShader, width: Float, height: Float, density: Float) {
    val shader: Shader = RuntimeShader(DUST_AGSL).apply {
        setInputShader("content", content)
        setFloatUniform("size", width, height)
        setFloatUniform("dpr", density)
        setFloatUniform("progress", 0f)
    }

    fun progress(value: Float) = (shader as RuntimeShader).setFloatUniform("progress", value)
}

/** Applied to the card's own GraphicsLayer as a RenderEffect, so the card shows its current state while it forms. */
@RequiresApi(33)
internal class DustRevealShader(density: Float) {
    private val shader = RuntimeShader(DUST_AGSL).apply { setFloatUniform("dpr", density) }

    /** [progress]: 1 = gone, 0 = intact. */
    fun effect(width: Float, height: Float, progress: Float): androidx.compose.ui.graphics.RenderEffect {
        shader.setFloatUniform("size", width, height)
        shader.setFloatUniform("progress", progress)
        return RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
    }
}
