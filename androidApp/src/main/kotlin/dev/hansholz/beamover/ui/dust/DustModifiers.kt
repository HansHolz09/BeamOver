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

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.core.graphics.withClip

/**
 * Put it last in the Scaffold's content: bars and snackbars are drawn above that, so the dust disappears behind them as
 * the cards do.
 */
@Composable
internal fun DustOverlay(dust: DustState, covered: PaddingValues, modifier: Modifier = Modifier) {
    LaunchedEffect(dust) { dust.runClock() }
    val density = LocalDensity.current
    Spacer(
        modifier
            .onGloballyPositioned {
                dust.origin = it.positionInWindow()
                val top = with(density) { covered.calculateTopPadding().toPx() }
                dust.uncovered = Rect(dust.origin, it.size.toSize()).let { all -> all.copy(top = all.top + top) }
            }
            .drawBehind { dust.draw(this) },
    )
}

@Composable
internal fun Modifier.dustScroll(dust: DustState): Modifier {
    val scroll = remember(dust) { DustScroll(dust) }
    return onGloballyPositioned { scroll.area = it.boundsInWindow() }.nestedScroll(scroll)
}

private class DustScroll(private val dust: DustState) : NestedScrollConnection {
    var area = Rect.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        dust.scrolled(area, consumed.y)
        return Offset.Zero
    }
}

internal fun Modifier.dustSource(dust: DustState, key: String): Modifier = this then DustSourceElement(dust, key)

internal fun Modifier.dustTarget(dust: DustState, key: String, glow: Color, corner: Dp = 0.dp): Modifier =
    this then DustTargetElement(dust, key, glow, corner)

private data class DustSourceElement(val dust: DustState, val key: String) : ModifierNodeElement<DustSourceNode>() {
    override fun create() = DustSourceNode(dust, key)
    override fun update(node: DustSourceNode) {
        if (node.key != key || node.dust !== dust) { node.dust.removeSource(node.key, node); node.dust = dust; node.key = key }
    }
    override fun InspectorInfo.inspectableProperties() { name = "dustSource"; properties["key"] = key }
}

private class DustSourceNode(var dust: DustState, var key: String) : Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {
    private var layer: GraphicsLayer? = null
    private val clipPath = android.graphics.Path()

    override fun onAttach() { layer = requireGraphicsContext().createGraphicsLayer() }

    override fun onDetach() {
        dust.removeSource(key, this)
        layer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        layer = null
    }

    override fun ContentDrawScope.draw() {
        val layer = layer ?: return drawContent()
        layer.record { this@draw.drawContent() }
        dust.markRecorded(key)
        val progress = dust.reveal(key)
        if (progress == null) {
            if (layer.renderEffect != null) layer.renderEffect = null
            drawLayer(layer)
            return
        }
        if (progress >= 1f) return
        if (progress <= 0f) { layer.renderEffect = null; drawLayer(layer); return }
        val effect = dust.revealEffect(size.width, size.height, progress)
        if (effect != null) {
            layer.renderEffect = effect
            // Android 13 and early 14 run the shader over the whole canvas clip and repeat the card's edge pixels there:
            // without this clip the card smears over the list.
            clipRect { drawLayer(layer) }
        } else {
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.withClip(centreClip(clipPath, 0f, 0f, size.width, size.height, clipScale(progress.toDouble()).toFloat())) {
                    drawLayer(layer)
                }
            }
        }
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        layer?.let { dust.placeSource(key, this, it, coordinates) }
    }
}

private data class DustTargetElement(val dust: DustState, val key: String, val glow: Color, val corner: Dp) : ModifierNodeElement<DustTargetNode>() {
    override fun create() = DustTargetNode(dust, key, glow, corner)
    override fun update(node: DustTargetNode) {
        if (node.key != key || node.dust !== dust) { node.dust.removeTarget(node.key, node); node.dust = dust; node.key = key }
        node.glow = glow
        node.corner = corner
        node.invalidateDraw()
    }
    override fun InspectorInfo.inspectableProperties() { name = "dustTarget"; properties["key"] = key }
}

private class DustTargetNode(var dust: DustState, var key: String, var glow: Color, var corner: Dp) : Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {
    override fun onDetach() = dust.removeTarget(key, this)

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) = dust.placeTarget(key, this, coordinates)

    override fun ContentDrawScope.draw() {
        val p = dust.pulse(key)
        if (p <= 0f) return drawContent()
        scale(1f + 0.02f * p) {
            this@draw.drawContent()
            val radius = CornerRadius(corner.toPx())
            drawRoundRect(glow.copy(alpha = 0.16f * p), cornerRadius = radius)
            drawRoundRect(glow.copy(alpha = 0.55f * p), cornerRadius = radius, style = Stroke(width = 2.dp.toPx()))
        }
    }
}
