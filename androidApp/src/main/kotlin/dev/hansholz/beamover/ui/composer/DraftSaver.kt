package dev.hansholz.beamover.ui.composer

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import com.mohamedrejeb.richeditor.model.RichTextState
import java.io.File

/**
 * The rich editor's own saver puts all of the text into the activity's state, which goes through a 1 MB binder buffer: a
 * long draft crashes (TransactionTooLargeException).
 */
@Composable
internal fun rememberDraftState(): RichTextState {
    val context = LocalContext.current
    val store = remember { DraftStore(context) }
    val saver = remember {
        Saver<RichTextState, List<Any>>(
            save = { listOf(store.save(it.toHtml()), it.selection.start, it.selection.end) },
            restore = { (html, start, end) ->
                RichTextState().apply {
                    setHtml(store.restore(html as String))
                    selection = TextRange(start as Int, end as Int) // ignored if the text is shorter
                }
            },
        )
    }
    return rememberSaveable(saver = saver) { RichTextState() }
}

internal class DraftStore(private val file: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "draft.html"))

    /** On the main thread: the state is taken there, and the file is small. */
    fun save(html: String): String {
        if (html.length <= MAX_INLINE_CHARS) {
            file.delete()
            return html
        }
        return try {
            file.writeText(html)
            IN_FILE
        } catch (e: Exception) {
            Log.w("BeamOver", "draft not saved", e)
            ""
        }
    }

    fun restore(saved: String): String =
        if (saved != IN_FILE) saved else runCatching { file.readText() }.getOrDefault("")

    companion object {
        /** All saved state together should stay below 50 KB; a character takes two bytes. */
        const val MAX_INLINE_CHARS = 16 * 1024
        /** Never an editor's HTML, where a "<" only begins a tag. */
        const val IN_FILE = "<file>"
    }
}
