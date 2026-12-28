package dev.hansholz.beamover.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import com.mohamedrejeb.richeditor.model.RichTextState
import dev.hansholz.beamover.BeamOverEngine
import dev.hansholz.beamover.R
import dev.hansholz.beamover.SharedContent
import dev.hansholz.beamover.core.RichText as RichHtml
import dev.hansholz.beamover.diagnostics.UiPreview
import dev.hansholz.beamover.files.ClipIntake
import dev.hansholz.beamover.files.DropIntake
import dev.hansholz.beamover.files.Pasted
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.ui.drop.Drop
import dev.hansholz.beamover.ui.drop.Recipient
import dev.hansholz.beamover.ui.theme.screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class OutgoingSend(val id: Long, val totalBytes: Long)

/** What the screen remembers beside the engine's own state. */
internal class HomeState(mode: MutableIntState, settingsOpen: MutableState<Boolean>) {
    /** 0 = text, 1 = files. */
    var mode by mode
    var settingsOpen by settingsOpen
    var sheetItem by mutableStateOf<ReceivedItem?>(null)
    val sends = mutableStateMapOf<String, OutgoingSend>()
    val snackbar = SnackbarHostState()
    var undoOffer: Job? = null
}

@Composable
internal fun rememberHomeState(textFirst: Boolean): HomeState {
    val mode = rememberSaveable { mutableIntStateOf(if (textFirst) 0 else 1) }
    val settingsOpen = rememberSaveable { mutableStateOf(false) }
    return remember { HomeState(mode, settingsOpen) }
}

/** What the user can do on the screen, apart from the running transfers. */
internal class HomeActions(
    private val context: Context,
    private val resources: Resources,
    private val scope: CoroutineScope,
    private val haptics: Haptics,
    private val engine: BeamOverEngine,
    private val editor: RichTextState,
    private val listState: LazyListState,
    private val state: HomeState,
) {
    /**
     * The system's file picker may be missing. No detour through ACTION_GET_CONTENT then: Android 17's photo picker
     * answers it for files and starts itself over and over.
     */
    fun pick(launch: () -> Unit) {
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            scope.launch { state.snackbar.showSnackbar(resources.getString(R.string.snack_no_picker)) }
        }
    }

    private fun nothingToSend(say: suspend () -> Unit) {
        haptics.performHapticFeedback(HapticFeedbackType.Reject)
        scope.launch { say() }
    }

    fun send(to: Recipient) {
        if (state.mode == 0) {
            val plain = editor.toText().trim()
            if (plain.isEmpty()) nothingToSend { state.snackbar.showSnackbar(resources.getString(R.string.snack_write_text_first)) }
            else sendText(to, plain, editor.toHtml())
        } else {
            val chosen = engine.selection.files.value
            if (chosen.isEmpty()) nothingToSend { state.snackbar.showSnackbar(resources.getString(R.string.snack_choose_files_first)) }
            else sendFiles(to, chosen)
        }
    }

    // The engine ignores a second send to a device that is still busy; so do we.
    private fun sendText(to: Recipient, plain: String, html: String) {
        // A text has no byte count: forget the last file send so its stats don't show up.
        if (!to.isBusy()) { state.sends.remove(to.key); haptics.performHapticFeedback(HapticFeedbackType.Confirm) }
        to.sendText(plain, html)
    }

    private fun sendFiles(to: Recipient, files: List<PickedFile>) {
        if (!to.isBusy()) {
            state.sends[to.key] = OutgoingSend(System.nanoTime(), if (files.all { it.size >= 0 }) files.sumOf { it.size } else 0L)
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        }
        to.sendFiles(files)
    }

    /** [to]: the device it was dropped on; null: anywhere else, so it goes into the composer. */
    fun drop(drop: Drop, to: Recipient?) {
        scope.launch {
            val dropped = drop.item?.let(DropIntake::of) ?: DropIntake.read(context, drop.clip)
            val ours = drop.item != null
            val html = dropped.html?.let(ClipIntake::fit)
            when {
                dropped.files.isEmpty() -> {
                    drop.end()
                    if (html != null) { if (to == null) addToDraft(html.html) else DropIntake.plain(html.html)?.let { sendText(to, it, html.html) } }
                }
                to == null -> { state.mode = 1; engine.selection.addDropped(dropped.files, ours, drop::end) }
                else -> engine.selection.sendDropped(dropped.files, ours, drop::end) { files -> withContext(Dispatchers.Main) { sendFiles(to, files) } }
            }
            val notice = when {
                dropped.folders > 0 -> resources.getQuantityString(R.plurals.snack_folders_left_out, dropped.folders, dropped.folders)
                dropped.files.isEmpty() && html == null -> resources.getString(R.string.snack_drop_unsupported)
                to != null && html?.cut == true -> resources.getString(R.string.snack_text_cut)
                else -> return@launch
            }
            haptics.performHapticFeedback(HapticFeedbackType.Reject)
            state.snackbar.showSnackbar(notice)
        }
    }

    private fun addToDraft(html: String) {
        state.mode = 0
        changeDraft(null, if (editor.toText().isBlank()) html else editor.toHtml() + "<p>$html</p>")
    }

    /** A short message, such as "Copied". It replaces the one on screen instead of waiting behind it. */
    fun tell(@StringRes message: Int) {
        scope.launch {
            state.snackbar.currentSnackbarData?.dismiss()
            state.snackbar.showSnackbar(resources.getString(message))
        }
    }

    private fun offerUndo(@StringRes message: Int, undo: () -> Unit) {
        state.undoOffer?.cancel()
        state.undoOffer = scope.launch {
            snapshotFlow { state.settingsOpen }.first { !it } // text shared from another app can come while they cover it
            state.snackbar.currentSnackbarData?.dismiss()
            val result = state.snackbar.showSnackbar(resources.getString(message), resources.getString(R.string.action_undo), duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) undo()
        }
    }

    /** Offers an undo if there is a [message], or if the end of [html] had to go. */
    fun changeDraft(@StringRes message: Int?, html: String) {
        val before = editor.toHtml()
        val hadText = editor.toText().isNotBlank()
        val draft = ClipIntake.fit(html)
        if (draft.html.isEmpty()) editor.clear() else editor.setHtml(draft.html)
        val told = if (draft.cut) R.string.snack_text_cut else message
        if (told == null) return
        if (hadText && editor.toHtml() != before) offerUndo(told) { state.mode = 0; editor.setHtml(before) }
        else if (draft.cut) scope.launch { state.snackbar.showSnackbar(resources.getString(told)) }
    }

    fun open(content: SharedContent) = when (content) {
        is SharedContent.Text -> {
            state.mode = 0
            state.sheetItem = null // it can come from there
            // The editor's own menu has "Send with BeamOver" too, for a word of the draft it replaces.
            changeDraft(R.string.snack_text_replaced, content.html)
        }
        is SharedContent.Files -> state.mode = 1
    }

    fun paste() {
        scope.launch {
            when (val pasted = ClipIntake.read(context)) {
                is Pasted.Text -> changeDraft(R.string.snack_text_replaced, pasted.html)
                is Pasted.Files -> { state.mode = 1; engine.selection.addPasted(pasted.uris) }
                Pasted.Empty -> state.snackbar.showSnackbar(resources.getString(R.string.snack_clipboard_empty))
                Pasted.Unsupported -> state.snackbar.showSnackbar(resources.getString(R.string.snack_clipboard_unsupported))
            }
        }
    }

    fun editReceived(item: ReceivedItem) {
        state.mode = 0
        changeDraft(R.string.snack_text_replaced, item.html ?: RichHtml.fromPlain(item.plain.orEmpty()))
        state.sheetItem = null
        scope.launch { listState.animateScrollToItem(0) }
    }

    fun clearHistory() {
        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
        val removed = engine.history.items.value
        engine.history.clear()
        if (removed.isNotEmpty()) offerUndo(R.string.snack_history_cleared) { engine.history.restore(removed) }
    }

    fun deleteReceived(item: ReceivedItem) {
        if (!UiPreview.removeEntry(item.id)) {
            engine.history.remove(item.id)
            offerUndo(R.string.snack_entry_deleted) { engine.history.restore(listOf(item)) }
        }
    }
}
