package dev.hansholz.beamover.ui.composer

import android.annotation.SuppressLint
import android.content.ClipData
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.AndroidClipboard
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import com.mohamedrejeb.richeditor.model.RichTextState
import dev.hansholz.beamover.core.RichText
import dev.hansholz.beamover.files.ClipIntake
import dev.hansholz.beamover.ui.received.copy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberEditorClipboard(editor: RichTextState): Clipboard {
    val system = LocalClipboard.current
    val selected = remember(editor) { SelectedText(editor) }
    LaunchedEffect(selected) { snapshotFlow { editor.selection to editor.annotatedString }.collect { selected.note() } }
    return remember(system, selected) { EditorClipboard(system, editor, selected) }
}

@SuppressLint("VisibleForTests") // AndroidClipboard: the only way to wrap the clipboard, and what the editor does as well
private class EditorClipboard(
    private val system: Clipboard,
    private val editor: RichTextState,
    private val selected: SelectedText,
) : AndroidClipboard, Clipboard by system {
    // Compose asks this one whether there is something to paste, and fails without it, once text is selected.
    override val clipboardManager get() = (system as AndroidClipboard).clipboardManager

    /** Thousands of lines at once crash the editor. */
    override suspend fun getClipEntry(): ClipEntry? {
        val entry = system.getClipEntry() ?: return null
        val (lines, styles) = editor.besideSelection()
        return withContext(Dispatchers.Default) { ClipIntake.forEditor(entry.clipData, lines, styles) }.toClipEntry()
    }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val cut = selected.ifCut()
        system.setClipEntry(if (cut == null) clipEntry else ClipData.newHtmlText("rich text", cut.text, cut.html).toClipEntry())
    }
}

internal fun RichTextState.besideSelection(): Pair<Int, Int> {
    val (from, to) = selection.min to selection.max
    // The editor makes each line a paragraph, and gives each some styles that say nothing.
    return annotatedString.paragraphStyles.count { it.start > 0 && it.start !in from + 1..to } to
        annotatedString.spanStyles.count { it.start < it.end && it.item != SpanStyle() && (it.start < from || it.end > to) }
}

/**
 * With Cut, Compose takes the text away before it fills the clipboard, and the editor (1.2.1; fixed in 1.3.0) then looks
 * up the old selection in the new text: the cut words were lost.
 */
internal class SelectedText(private val editor: RichTextState) {
    class Cut(val text: String, val html: String)

    private var before = AnnotatedString("")
    private var range = TextRange.Zero

    /** Call when text or selection have changed. Only keeps what is there: a copy of a long draft takes seconds. */
    fun note() {
        if (editor.selection.collapsed) return
        range = editor.selection
        before = editor.annotatedString
    }

    fun ifCut(): Cut? {
        if (!editor.selection.collapsed || editor.annotatedString.length >= before.length) return null
        // The editor's history has the text from before the cut, with its formatting: one step back, and forth again.
        if (editor.history.undo()) try {
            if (editor.annotatedString.text == before.text) return Cut(editor.toText(range), editor.toHtml(range))
        } finally {
            editor.history.redo()
        }
        val words = before.text.substring(range.min, range.max)
        return Cut(words, RichText.fromPlain(words))
    }
}
