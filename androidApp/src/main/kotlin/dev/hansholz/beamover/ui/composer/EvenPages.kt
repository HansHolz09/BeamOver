package dev.hansholz.beamover.ui.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.max

private val EditorMinHeight = 140.dp
private val EditorMaxHeight = 340.dp
private val NoFilesPadding = 16.dp
internal val PageGap = 12.dp

/**
 * The part of an empty page that makes room: the editor, or the note that there are no files. It gets the height with
 * which both pages are as high as the first tab's, so nothing below moves when the tab changes. Only a second tab that
 * needs more, with very large text, makes both higher.
 *
 * What the other page has is measured here as well, but never placed: it is neither drawn nor touched nor read out.
 */
@Composable
internal fun EvenPart(ofText: Boolean, textFirst: Boolean, content: @Composable () -> Unit) = Layout(
    contents = listOf(
        content,
        { Unseen { EditorPlaceholder(Modifier.padding(EditorPadding)) } },
        { Unseen { NoFilesNote() } },
        { Unseen { PickButtons({}, {}) } },
    ),
) { (part, placeholder, note, buttons), constraints ->
    val width = constraints.maxWidth
    fun height(of: List<Measurable>) = of.maxOf { it.measure(Constraints(minWidth = width, maxWidth = width)).height }
    val aboveEditor = FormatRowHeight.roundToPx()
    val belowNote = PageGap.roundToPx() + height(buttons)
    val textNeeds = aboveEditor + height(placeholder)
    val filesNeed = height(note) + belowNote
    val page = if (textFirst) maxOf(aboveEditor + EditorMinHeight.roundToPx(), textNeeds, filesNeed)
    else max(filesNeed + 2 * NoFilesPadding.roundToPx(), textNeeds)

    val own = if (ofText) page - aboveEditor else page - belowNote
    val most = if (ofText) max(own, EditorMaxHeight.roundToPx()) else own
    val placeables = part.map { it.measure(Constraints(width, width, own, most)) }
    layout(width, placeables.maxOf { it.height }) { placeables.forEach { it.place(0, 0) } }
}

@Composable
private fun Unseen(content: @Composable () -> Unit) = Box(Modifier.clearAndSetSemantics {}, propagateMinConstraints = true) { content() }
