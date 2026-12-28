package dev.hansholz.beamover.ui.drop

import android.content.ClipData
import android.content.ClipDescription
import android.view.View
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropSourceModifierNode
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.files.Downloads
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.ui.Haptics
import dev.hansholz.beamover.ui.LocalHaptics
import dev.hansholz.beamover.ui.composer.iconFor

/** Drags a received text or received files into another app or onto a device: with a long press, or the mouse. */
@Composable
internal fun Modifier.receivedDragSource(item: ReceivedItem): Modifier {
    val label = when {
        item.isText -> item.plain.orEmpty().trim().take(80).replace('\n', ' ')
        item.files.size == 1 -> Format.safeFileName(item.files[0].name, item.files[0].name)
        else -> pluralStringResource(R.plurals.files_count, item.files.size, item.files.size)
    }
    val icon = painterResource(if (item.isText) R.drawable.ic_sym_text_snippet else iconFor(item.files.singleOrNull()?.mime))
    val measurer = rememberTextMeasurer(cacheSize = 1)
    val style = MaterialTheme.typography.labelLarge
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val shadow = remember(label, icon, measurer, style, colors) {
        DragShadow(icon, colors.primaryContainer, colors.onPrimaryContainer) { width ->
            measurer.measure(label, style, TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = width))
        }
    }
    return this then ReceivedDragElement(item, shadow, haptics)
}

/** Binder carries about 1 MB, for all that is under way at once. */
private const val MOST_CHARS = 200_000

private fun clipOf(item: ReceivedItem): ClipData? {
    val plain = item.plain
    if (plain != null) return when {
        plain.length > MOST_CHARS -> null
        item.html == null || plain.length + item.html.length > MOST_CHARS -> ClipData.newPlainText(null, plain)
        else -> ClipData(null, arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN, ClipDescription.MIMETYPE_TEXT_HTML), ClipData.Item(plain, item.html))
    }
    if (item.files.isEmpty()) return null
    // The sender's type may lie, as in ReceivedActions.open.
    val types = item.files.map { Downloads.safeMime(it.name, it.mime) ?: "application/octet-stream" } + ClipDescription.MIMETYPE_TEXT_URILIST
    val parts = item.files.map { ClipData.Item(it.uri.toUri()) }
    return ClipData(null, types.distinct().toTypedArray(), parts.first()).apply { parts.drop(1).forEach(::addItem) }
}

/** Small, so that the devices under it stay in sight. */
private class DragShadow(private val icon: Painter, private val container: Color, private val ink: Color, private val text: (maxWidth: Int) -> TextLayoutResult) {
    fun start(density: Density, begin: (Size, DrawScope.() -> Unit) -> Unit) = with(density) {
        val laid = text(200.dp.roundToPx())
        val height = 48.dp.toPx()
        val iconSize = 24.dp.toPx()
        val margin = 16.dp.toPx()
        val gap = 8.dp.toPx()
        begin(Size(margin + iconSize + gap + laid.size.width + margin, height)) {
            drawRoundRect(container, cornerRadius = CornerRadius(16.dp.toPx()))
            translate(margin, (height - iconSize) / 2) { with(icon) { draw(Size(iconSize, iconSize), colorFilter = ColorFilter.tint(ink)) } }
            drawText(laid, ink, Offset(margin + iconSize + gap, (height - laid.size.height) / 2))
        }
    }
}

private data class ReceivedDragElement(val item: ReceivedItem, val shadow: DragShadow, val haptics: Haptics) : ModifierNodeElement<ReceivedDragNode>() {
    override fun create() = ReceivedDragNode(item, shadow, haptics)
    override fun update(node: ReceivedDragNode) { node.item = item; node.shadow = shadow; node.haptics = haptics }
    override fun InspectorInfo.inspectableProperties() { name = "receivedDragSource" }
}

/** For a button on the card: it can be held for as long as one likes and still answers when let go. */
internal fun Modifier.neverDragged(): Modifier = this then NeverDraggedElement

private data object NeverDraggedElement : ModifierNodeElement<NeverDraggedNode>() {
    override fun create() = NeverDraggedNode()
    override fun update(node: NeverDraggedNode) {}
    override fun InspectorInfo.inspectableProperties() { name = "neverDragged" }
}

private class NeverDraggedNode : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass == PointerEventPass.Initial && pointerEvent.type == PointerEventType.Press)
            (findNearestAncestor(ReceivedDragNode) as? ReceivedDragNode)?.onButton = true
    }
    override fun onCancelPointerInput() {}
}

/** Not `Modifier.dragAndDropSource`: its shadow is always as large as the card. */
private class ReceivedDragNode(var item: ReceivedItem, var shadow: DragShadow, var haptics: Haptics) : DelegatingNode(), CompositionLocalConsumerModifierNode, TraversableNode {
    override val traverseKey get() = ReceivedDragNode
    /** The finger went down on a button. The card hears of every touch first. */
    var onButton = false

    private val source = delegate(DragAndDropSourceModifierNode {
        val clip = clipOf(item) ?: return@DragAndDropSourceModifierNode
        val flags = if (item.isText) View.DRAG_FLAG_GLOBAL else View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
        shadow.start(currentValueOf(LocalDensity)) { size, draw -> startDragAndDropTransfer(DragAndDropTransferData(clip, localState = item, flags = flags), size, draw) }
    })

    init {
        delegate(SuspendingPointerInputModifierNode {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                onButton = false
                val isMouse = down.type == PointerType.Mouse
                if (isMouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                val starts = if (isMouse) leaves(down) else try {
                    withTimeout(viewConfiguration.longPressTimeoutMillis) { leaves(down) }
                    false
                } catch (_: PointerEventTimeoutCancellationException) {
                    true
                }
                if (!starts || onButton) return@awaitEachGesture
                if (!isMouse) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                source.requestDragAndDropTransfer(down.position)
            }
        })
    }

    /** Waits until the finger moves away (true) or is lifted (false). */
    private suspend fun AwaitPointerEventScope.leaves(down: PointerInputChange): Boolean {
        while (true) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: return false
            if (!change.pressed) return false
            if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) return true
        }
    }

    companion object
}
