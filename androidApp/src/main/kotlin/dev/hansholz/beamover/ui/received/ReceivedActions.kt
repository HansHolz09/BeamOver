@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package dev.hansholz.beamover.ui.received

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.ui.draw.clip
import androidx.core.net.toUri
import dev.hansholz.beamover.R
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.files.Downloads
import dev.hansholz.beamover.files.ReceivedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.files.blockingWithin
import kotlin.time.Duration.Companion.seconds

/** Shows the user a short message. Not Android's own toast: some versions draw it light in dark mode. */
internal typealias Tell = (Int) -> Unit

internal fun copy(context: Context, item: ReceivedItem, formatted: Boolean, tell: Tell) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val plain = item.plain.orEmpty()
    val clips = listOfNotNull(
        if (formatted && item.html != null) ClipData.newHtmlText("BeamOver", plain, item.html) else null,
        ClipData.newPlainText("BeamOver", plain),
    )
    // A very long text may not fit through to the clipboard service: then without its formatting. Not `primaryClip =
    // clip`: Kotlin only sees a val.
    @Suppress("UsePropertyAccessSyntax")
    if (clips.none { clip -> runCatching { clipboard.setPrimaryClip(clip) }.isSuccess }) {
        tell(R.string.toast_text_too_long)
        return
    }
    // Android 13+ shows its own confirmation.
    if (Build.VERSION.SDK_INT < 33) tell(R.string.toast_copied)
}

private suspend fun available(context: Context, file: ReceivedFile, tell: Tell): Boolean {
    val gone = blockingWithin(3.seconds) {
        runCatching { context.contentResolver.openFileDescriptor(file.uri.toUri(), "r")!!.close() }.isFailure
    } == true // no answer: the app that opens it may have more patience
    if (gone) tell(R.string.toast_file_gone)
    return !gone
}

internal suspend fun open(context: Context, file: ReceivedFile, tell: Tell) {
    if (!available(context, file, tell)) return
    // The sender's type may lie ("photo.jpg" as an APK): open by the file's extension.
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(file.uri.toUri(), Downloads.safeMime(file.name, file.mime) ?: "*/*")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure {
        tell(R.string.toast_no_app)
    }
}

internal suspend fun shareFile(context: Context, file: ReceivedFile, tell: Tell) {
    if (!available(context, file, tell)) return
    val send = Intent(Intent.ACTION_SEND).setType(Downloads.safeMime(file.name, file.mime) ?: "*/*")
        .putExtra(Intent.EXTRA_STREAM, file.uri.toUri())
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val chooser = Intent.createChooser(send, Format.safeFileName(file.name, file.name)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    // Android refuses with a SecurityException to pass on a file BeamOver may not read itself.
    runCatching { context.startActivity(chooser) }.onFailure {
        tell(R.string.toast_file_gone)
    }
}
