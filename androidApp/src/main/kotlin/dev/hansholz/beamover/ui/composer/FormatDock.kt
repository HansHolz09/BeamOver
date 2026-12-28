@file:OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class, ExperimentalCoroutinesApi::class)

package dev.hansholz.beamover.ui.composer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.mohamedrejeb.richeditor.model.RichTextState
import dev.hansholz.beamover.ui.ListInset
import dev.hansholz.beamover.ui.lowWindow
import dev.hansholz.beamover.ui.received.open
import dev.hansholz.beamover.ui.theme.card
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch

internal const val COMPOSER_ITEM = "composer"

/** Scrolling into view stops short by fractions. */
private val Slack = 2.dp
/** One scroll often follows another. */
private const val AT_REST_MILLIS = 100L

/**
 * Once docked the buttons stay until the keyboard closes or the editor loses the focus: decided anew each time, the row
 * would come back into view for having folded up. What changes with every frame is only read while laying out.
 */
@Stable
internal class FormatDock(
    editor: RichTextState,
    private val list: LazyListState,
    private val density: Density,
    private val window: WindowInfo,
    private val ime: WindowInsets,
    private val imeSource: WindowInsets,
    private val imeTarget: WindowInsets,
    val platformScroll: BringIntoViewSpec,
) {
    var barHeight by mutableStateOf(FormatButtonHeight)

    private val docking = Animatable(0f)
    val progress get() = docking.value
    val rowShown by derivedStateOf { progress < 1f }
    val barShown by derivedStateOf { progress > 0f }

    private var focused by mutableStateOf(false)
    private var rowTop by mutableFloatStateOf(0f)
    private val rowHeight = with(density) { FormatRowHeight.roundToPx() }
    private val listInset = with(density) { ListInset.roundToPx() }
    private val slack = with(density) { Slack.toPx() }

    private var field: LayoutCoordinates? = null
    private val caret = Caret(editor)

    val insets = object : WindowInsets {
        override fun getLeft(density: Density, layoutDirection: LayoutDirection) = 0
        override fun getTop(density: Density) = 0
        override fun getRight(density: Density, layoutDirection: LayoutDirection) = 0
        override fun getBottom(density: Density) = ime.getBottom(density) + shownBar()
    }

    private fun shownBar(): Int {
        val source = imeSource.getBottom(density)
        val target = imeTarget.getBottom(density)
        val open = if (min(source, target) > 0) 1f else ime.getBottom(density).toFloat() / max(1, max(source, target))
        return (with(density) { barHeight.toPx() } * min(progress, open)).roundToInt()
    }

    private fun foldedRow() = (rowHeight * (1f - progress)).roundToInt()
    /** The editor stays focused while a dialog or sheet above has the keyboard. */
    private val typing get() = focused && window.isWindowFocused && imeTarget.getBottom(density) > 0

    private val visibleTop get() = list.layoutInfo.beforeContentPadding - listInset
    private val viewportHeight get() = list.layoutInfo.viewportSize.height
    private val rowInView get() = rowTop >= visibleTop - slack && rowTop + rowHeight <= viewportHeight + slack
    private val atRest get() = ime.getBottom(density) == imeTarget.getBottom(density) && !list.isScrollInProgress

    val rowModifier = Modifier
        .onGloballyPositioned { rowTop = it.positionInRoot().y }
        .graphicsLayer {
            alpha = 1f - progress
            clip = progress > 0f
        }
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val height = min(placeable.height, foldedRow())
            layout(placeable.width, height) { placeable.place(0, height - placeable.height) }
        }

    val editorModifier = Modifier
        .onFocusChanged { focused = it.hasFocus }
        .onGloballyPositioned { field = it }
        .then(CaretElement(caret))

    fun onTextLayout(layout: TextLayoutResult) { caret.layout = layout }

    val barModifier = Modifier.offset {
        IntOffset(0, with(density) { barHeight.roundToPx() } - insets.getBottom(this))
    }

    suspend fun follow(textPage: () -> Boolean) {
        snapshotFlow { typing && textPage() }.collectLatest { needed ->
            if (needed) {
                // With the bar still on its way out, it comes back at once: nothing else would end it half way.
                if (progress == 0f && !leavesView()) snapshotFlow { atRest && !rowInView }.mapLatest { if (it) delay(AT_REST_MILLIS); it }.first { it }
                move(true)
            } else move(false)
        }
    }

    private fun leavesView(): Boolean {
        val field = field?.takeIf { it.isAttached } ?: return false
        val editorTop = field.positionInRoot().y
        return rowLeavesView(
            rowTop = rowTop,
            rowBottom = rowTop + rowHeight,
            editorTop = editorTop,
            editorBottom = editorTop + field.size.height,
            caretBottom = caret.node?.inRoot()?.bottom ?: editorTop,
            visibleTop = visibleTop - slack,
            visibleBottom = viewportHeight + ime.getBottom(density) + shownBar() - imeTarget.getBottom(density) + slack,
        )
    }

    private suspend fun move(dock: Boolean) {
        // What is above the text makes way for the row, not the text itself. Only a row that comes back in view pushes
        // the text down.
        val holdText = dock || rowTop < visibleTop
        var height = foldedRow()
        docking.animateTo(if (dock) 1f else 0f, spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMedium)) {
            val now = foldedRow()
            // Scrolled out of the list, the card's height moves nothing.
            if (holdText && list.layoutInfo.visibleItemsInfo.any { it.key == COMPOSER_ITEM }) scrollAlong(now - height)
            height = now
        }
    }

    private fun scrollAlong(px: Int) {
        // As a new position rather than a scroll, the items below don't animate to where they already are. It would stop
        // a scroll that is under way, though.
        if (list.isScrollInProgress) list.dispatchRawDelta(px.toFloat())
        else list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + px)
    }

    /** Compose itself only sees to the editor as a whole. */
    suspend fun keepCaret() {
        var before = viewportHeight
        // The list gets lower many times in a row, faster than it scrolls.
        var keeping = false
        snapshotFlow { viewportHeight }.collectLatest { height ->
            if (height < before && typing) {
                keeping = keeping || caret.node?.inRoot()?.let { it.bottom > visibleTop && it.top < before } == true
                before = height
                if (keeping) {
                    try {
                        caret.node?.intoView()
                    } catch (_: CancellationException) {
                        currentCoroutineContext().ensureActive() // else it was the user who scrolled on
                    }
                    delay(AT_REST_MILLIS)
                }
            }
            before = height
            keeping = false
        }
    }

    /**
     * What is too high for the space that is left stays where it is, as long as some of it shows: in the editor, the
     * caret counts then.
     */
    val listScroll = object : BringIntoViewSpec {
        override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
            val top = visibleTop
            val space = containerSize - top
            return if (size > space && offset < containerSize && offset + size > top) 0f
            else platformScroll.calculateScrollDistance(offset - top, size, space)
        }
    }
}

/**
 * The list moves up until the editor is clear of the keyboard or, if it is too high for that, at least the line with the
 * caret.
 */
internal fun rowLeavesView(
    rowTop: Float, rowBottom: Float, editorTop: Float, editorBottom: Float, caretBottom: Float, visibleTop: Float, visibleBottom: Float,
): Boolean {
    val needed = if (editorBottom - editorTop <= visibleBottom - visibleTop) editorBottom else caretBottom
    val shift = (needed - visibleBottom).coerceAtLeast(0f)
    return rowTop - shift < visibleTop || rowBottom - shift > visibleBottom
}

@Composable
internal fun rememberFormatDock(editor: RichTextState, list: LazyListState, textPage: () -> Boolean): FormatDock {
    val density = LocalDensity.current
    val window = LocalWindowInfo.current
    val ime = WindowInsets.ime
    val source = WindowInsets.imeAnimationSource
    val target = WindowInsets.imeAnimationTarget
    val scroll = LocalBringIntoViewSpec.current
    val dock = remember(editor, list, density, window, ime, source, target, scroll) { FormatDock(editor, list, density, window, ime, source, target, scroll) }
    val barHeight = FormatButtonHeight + if (lowWindow()) 4.dp else 16.dp
    SideEffect { dock.barHeight = barHeight }
    LaunchedEffect(dock) {
        launch { dock.keepCaret() }
        dock.follow(textPage)
    }
    return dock
}
