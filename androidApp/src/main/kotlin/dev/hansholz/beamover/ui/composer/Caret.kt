@file:OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class, ExperimentalCoroutinesApi::class)

package dev.hansholz.beamover.ui.composer

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.relocation.bringIntoView as requestIntoView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntSize
import com.mohamedrejeb.richeditor.model.RichTextState
import dev.hansholz.beamover.ui.received.copy
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first

/**
 * The editor does not tell how far its text is scrolled, but there are two hints: a tap puts the caret where it was, and
 * with each change of the text Compose asks for the caret to be scrolled into view.
 */
internal class Caret(private val editor: RichTextState) {
    var layout: TextLayoutResult? = null
    var node: CaretNode? = null
    private var scrolled = 0f
    private var tapped = Float.NaN
    private var known: AnnotatedString? = null

    private fun line(layout: TextLayoutResult) = layout.getCursorRect(editor.selection.max.coerceAtMost(layout.layoutInput.text.length))

    fun tapped(y: Float) {
        tapped = y
        known = layout?.layoutInput?.text
    }

    /** False if [top] is outdated: with the focus Compose asks for the caret from before the tap. */
    fun asked(top: Float, padding: Float): Boolean {
        val layout = layout ?: return true
        if (layout.layoutInput.text == known) return tapped.isNaN()
        known = layout.layoutInput.text
        scrolled = line(layout).top + padding - top
        tapped = Float.NaN
        return true
    }

    fun rect(height: Int, padding: Float): Rect? {
        val layout = layout ?: return null
        val line = line(layout)
        if (!tapped.isNaN()) scrolled = line.center.y + padding - tapped
        tapped = Float.NaN
        scrolled = scrolled.coerceIn(0f, (layout.size.height + 2 * padding - height).coerceAtLeast(0f))
        return line.translate(padding, padding - scrolled)
    }
}

internal class CaretNode(var caret: Caret) : Modifier.Node(), BringIntoViewModifierNode, PointerInputModifierNode {
    private val padding get() = with(requireDensity()) { EditorPadding.toPx() }

    override fun onAttach() { caret.node = this }
    override fun onDetach() { if (caret.node === this) caret.node = null }

    private var down = 0f

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Initial) return
        val finger = pointerEvent.changes.first()
        if (finger.changedToDownIgnoreConsumed()) down = finger.position.y
        // Not after scrolling the text, which leaves the caret where it is.
        if (finger.changedToUpIgnoreConsumed() && abs(finger.position.y - down) < padding) caret.tapped(finger.position.y)
    }

    override fun onCancelPointerInput() {}

    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
        fun bounds() = if (childCoordinates.isAttached && isAttached) boundsProvider()?.translate(requireLayoutCoordinates().localPositionOf(childCoordinates)) else null
        val asked = bounds() ?: return
        // The editor as a whole is asked for too, when it gets the focus.
        if (asked.height >= requireLayoutCoordinates().size.height) return requestIntoView(::bounds)
        if (caret.asked(asked.top, padding)) requestIntoView { bounds()?.withMargin() }
    }

    private fun Rect.withMargin() = copy(bottom = bottom + padding / 2)

    private fun rect() = if (isAttached) caret.rect(requireLayoutCoordinates().size.height, padding) else null
    fun inRoot() = rect()?.translate(requireLayoutCoordinates().positionInRoot())
    suspend fun intoView() = requestIntoView { rect()?.withMargin() }
}

internal class CaretElement(private val caret: Caret) : ModifierNodeElement<CaretNode>() {
    override fun create() = CaretNode(caret)
    override fun update(node: CaretNode) { node.caret = caret; caret.node = node }
    override fun InspectorInfo.inspectableProperties() { name = "caret" }
    override fun equals(other: Any?) = other is CaretElement && other.caret === caret
    override fun hashCode() = caret.hashCode()
}
