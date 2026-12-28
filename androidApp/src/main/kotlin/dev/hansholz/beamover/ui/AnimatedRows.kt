@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

private val Height = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntSize.VisibilityThreshold)
private val Unfold = expandVertically(Height) + fadeIn(tween(200, delayMillis = 60))
private val FoldAway = shrinkVertically(Height) + fadeOut(tween(120))

/** Content that comes and goes in a column, without a jump of what is below. */
@Composable
internal fun Folding(visible: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    AnimatedVisibility(visible, modifier, enter = Unfold, exit = FoldAway) { content() }

/** The latest [value] from a time when it was [valid], for content that is on its way out. */
@Composable
internal fun <T> rememberWhile(valid: Boolean, value: T): T {
    val last = remember { mutableListOf(value) }
    if (valid) last[0] = value
    return last[0]
}

/** One segment of a list. Its corners and the gap above glide along as its place among the others changes. */
@Composable
internal fun SegmentRow(visibility: MutableTransitionState<Boolean>, index: Int, count: Int, content: @Composable (ListItemShapes) -> Unit) {
    // A segment that leaves has no place any more and keeps its looks.
    val (place, all) = rememberWhile(visibility.targetState, index to count)
    AnimatedVisibility(visibility, enter = Unfold, exit = FoldAway) {
        val gap by animateDpAsState(if (place == 0) 0.dp else ListItemDefaults.SegmentedGap, label = "gap")
        Box(Modifier.padding(top = gap)) { content(glidingShapes(ListItemDefaults.segmentedShapes(place, all))) }
    }
}

@Composable
internal fun SegmentRow(visible: Boolean, index: Int, count: Int, content: @Composable (ListItemShapes) -> Unit) =
    SegmentRow(remember { MutableTransitionState(visible) }.apply { targetState = visible }, index, count, content)

@Composable
private fun glidingShapes(shapes: ListItemShapes): ListItemShapes {
    val shape = shapes.shape as? CornerBasedShape ?: return shapes
    val density = LocalDensity.current
    val topGoal = shape.topStart.toPx(Size.Zero, density)
    val bottomGoal = shape.bottomStart.toPx(Size.Zero, density)
    val top by animateFloatAsState(topGoal, spring(stiffness = Spring.StiffnessMediumLow), label = "top corners")
    val bottom by animateFloatAsState(bottomGoal, spring(stiffness = Spring.StiffnessMediumLow), label = "bottom corners")
    if (top == topGoal && bottom == bottomGoal) return shapes
    val (upper, lower) = CornerSize(top) to CornerSize(bottom)
    return shapes.copy(shape = shape.copy(topStart = upper, topEnd = upper, bottomEnd = lower, bottomStart = lower))
}

internal class AnimatedRow<T>(val key: Any, item: T, shown: Boolean) {
    var item by mutableStateOf(item)
    val visibility = MutableTransitionState(shown).apply { targetState = true }
    val stays get() = visibility.targetState
    val gone get() = visibility.isIdle && !visibility.currentState
}

/** The rows of a list, including those that are still folding away. */
@Stable
internal class AnimatedRows<T>(items: List<T>, private val key: (T) -> Any) {
    var rows by mutableStateOf(items.map { AnimatedRow(key(it), it, shown = true) })
        private set
    /** Takes turns with the rows in the same frame, which the list itself would not. */
    val isEmpty get() = rows.none { it.stays }

    /** Adds up to [atOnce] new rows. Returns whether there are more to add. */
    fun follow(items: List<T>, atOnce: Int): Boolean {
        val known = rows.associateBy { it.key }
        val (old, new) = items.partition { key(it) in known }
        val added = new.take(atOnce).mapTo(HashSet(), key)
        val next = items.mapNotNullTo(ArrayList()) { item ->
            val id = key(item)
            known[id]?.also { it.item = item; it.visibility.targetState = true }
                ?: if (id in added) AnimatedRow(id, item, shown = false) else null
        }
        val stay = old.mapTo(HashSet(), key)
        var before: AnimatedRow<T>? = null
        for (row in rows) {
            if (row.key !in stay) {
                row.visibility.targetState = false
                next.add(next.indexOf(before) + 1, row) // right behind the row it was behind
            }
            before = row
        }
        rows = next
        return new.size > added.size
    }

    fun dropGone() { rows = rows.filterNot { it.gone } }

    suspend fun settled() { snapshotFlow { rows.all { it.visibility.isIdle } }.first { it } }
}

/** With many new rows, only [atOnce] unfold at a time: they fill the screen, and each costs time in every frame. */
@Composable
internal fun <T> rememberAnimatedRows(items: List<T>, atOnce: Int = Int.MAX_VALUE, key: (T) -> Any): AnimatedRows<T> {
    val rows = remember { AnimatedRows(items, key) }
    LaunchedEffect(items) { while (rows.follow(items, atOnce)) rows.settled() }
    LaunchedEffect(rows) { snapshotFlow { rows.rows.any { it.gone } }.collect { if (it) rows.dropGone() } }
    return rows
}

/** [after]: how many other segments follow in the same list. */
@Composable
internal fun <T> AnimatedRows<T>.Segments(after: Int = 0, content: @Composable (T, ListItemShapes) -> Unit) {
    val staying = rows.filter { it.stays }
    rows.forEach { row ->
        key(row.key) {
            SegmentRow(row.visibility, staying.indexOf(row), staying.size + after) { shapes -> content(row.item, shapes) }
        }
    }
}
