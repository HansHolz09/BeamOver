package dev.hansholz.beamover.ui.drop

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.view.DragAndDropPermissions
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.ui.Haptics

/** A device that something can be sent to. */
internal class Recipient(
    val key: String,
    val isBusy: () -> Boolean,
    val sendText: (plain: String, html: String) -> Unit,
    val sendFiles: (List<PickedFile>) -> Unit,
)

/** [item]: it was dragged out of the history. */
internal class Drop(val clip: ClipData, val item: ReceivedItem?, private val access: DragAndDropPermissions?) {
    fun end() { access?.release() }
}

/**
 * The window is one single target that looks up itself what lies under the finger: Compose offers a running drag only to
 * targets that were there when it started, and a device can turn up during it.
 */
@Stable
internal class DropState(private val list: LazyListState, private val activity: Activity?, private val haptics: Haptics) : DragAndDropTarget {
    /** The row of devices. */
    val devices = LazyListState()
    val devicesModifier = Modifier.onGloballyPositioned { devicesRow = it }
    var onDrop: (Drop, Recipient?) -> Unit = { _, _ -> }

    var isInside by mutableStateOf(false)
        private set
    private var over by mutableStateOf<String?>(null)
    val isOverComposer get() = over == COMPOSER
    fun isOver(key: String) = over == key

    internal val zones = HashMap<String, DropZoneNode>()
    private var devicesRow: LayoutCoordinates? = null
    private var item: ReceivedItem? = null
    private var at = Offset.Zero

    /** Home screen icons, tasks and the like hold nothing to send. */
    fun accepts(event: DragAndDropEvent): Boolean {
        val clip = event.toAndroidDragEvent().clipDescription ?: return false
        return (0 until clip.mimeTypeCount).any { clip.getMimeType(it) !in APPS }
    }

    override fun onStarted(event: DragAndDropEvent) {
        item = event.toAndroidDragEvent().localState as? ReceivedItem
    }

    override fun onEntered(event: DragAndDropEvent) { isInside = true }

    override fun onMoved(event: DragAndDropEvent) {
        at = event.toAndroidDragEvent().let { Offset(it.x, it.y) }
        look()
    }

    override fun onExited(event: DragAndDropEvent) = leave()

    override fun onEnded(event: DragAndDropEvent) {
        leave()
        item = null
    }

    override fun onDrop(event: DragAndDropEvent): Boolean {
        val drag = event.toAndroidDragEvent()
        at = Offset(drag.x, drag.y)
        val place = find()
        leave()
        if (place == null) return false
        val access = if (item == null) runCatching { activity?.requestDragAndDropPermissions(drag) }.getOrNull() else null
        onDrop(Drop(drag.clipData ?: return false, item, access), zones[place]?.recipient)
        return true
    }

    private fun leave() {
        isInside = false
        over = null
    }

    private fun look() {
        val place = find()
        if (place != over && place != null && place != COMPOSER) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        over = place
    }

    /** The key of a device, [COMPOSER], or null where a drop does nothing. */
    private fun find(): String? {
        val zone = zones.entries.firstOrNull { (key, zone) -> key != COMPOSER && zone.contains(at) } ?: return when {
            // An entry that is let go where it was must not end up in the composer. All else may land anywhere.
            item == null || zones[COMPOSER]?.contains(at) == true -> COMPOSER
            else -> null
        }
        return zone.key.takeUnless { zone.value.recipient?.isBusy() == true }
    }

    /** Runs while something is held over the window: shows devices and composer, and scrolls near an edge. */
    suspend fun scrollAlong() {
        if (item == null && list.canScrollBackward) list.animateScrollToItem(0)
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            if (!isInside) break
            val step = (now - last) / 1e9f
            last = now
            val view = list.layoutInfo
            // A measure that fits the screen: the app bar and the inset at the top of the list.
            val reach = view.beforeContentPadding * 0.7f
            if (at == Offset.Zero || reach <= 0f) continue
            val speed = 16 * reach * step
            val pull = edge(at.y - view.beforeContentPadding * 0.5f, view.viewportSize.height - view.beforeContentPadding * 0.5f, reach)
            var moved = if (pull != 0f) list.scrollBy(pull * speed) else 0f
            val row = devicesRow?.takeIf { it.isAttached }?.boundsInRoot()
            if (row != null && row.contains(at)) edge(at.x - row.left, row.width, reach * 0.5f).let { if (it != 0f) moved += devices.scrollBy(it * speed) }
            if (moved != 0f) look()
        }
    }

    /** From -1 at the start to 1 at the end; 0 further away than [reach]. */
    private fun edge(position: Float, length: Float, reach: Float): Float = when {
        position < reach -> -((reach - position) / reach).coerceAtMost(1f)
        position > length - reach -> ((position - length + reach) / reach).coerceAtMost(1f)
        else -> 0f
    }

    companion object {
        const val COMPOSER = "composer"
        private val APPS = setOf(
            ClipDescription.MIMETYPE_TEXT_INTENT,
            "application/vnd.android.activity", "application/vnd.android.shortcut", "application/vnd.android.task",
        )
    }
}

/** Where a drop goes to [recipient], or into the composer if there is none. */
internal fun Modifier.dropZone(drops: DropState, recipient: Recipient?): Modifier = this then DropZoneElement(drops, recipient)

private data class DropZoneElement(val drops: DropState, val recipient: Recipient?) : ModifierNodeElement<DropZoneNode>() {
    override fun create() = DropZoneNode(drops, recipient)
    override fun update(node: DropZoneNode) = node.update(drops, recipient)
    override fun InspectorInfo.inspectableProperties() { name = "dropZone" }
}

internal class DropZoneNode(private var drops: DropState, var recipient: Recipient?) : Modifier.Node(), GlobalPositionAwareModifierNode {
    private var coordinates: LayoutCoordinates? = null
    private val key get() = recipient?.key ?: DropState.COMPOSER

    fun contains(position: Offset) = coordinates?.takeIf { it.isAttached }?.boundsInRoot()?.contains(position) == true

    fun update(drops: DropState, recipient: Recipient?) {
        onDetach()
        this.drops = drops
        this.recipient = recipient
        onAttach()
    }

    override fun onAttach() { drops.zones[key] = this }
    override fun onDetach() { drops.zones.remove(key, this) }
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) { this.coordinates = coordinates }
}
