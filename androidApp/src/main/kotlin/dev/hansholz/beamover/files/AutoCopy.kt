package dev.hansholz.beamover.files

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.net.toUri
import dev.hansholz.beamover.R

/**
 * Works in the background too: Android only limits reading the clipboard there. The clipboard service lets the app that
 * pastes read the content URIs.
 */
object AutoCopy {
    private val main = Handler(Looper.getMainLooper())

    fun copy(context: Context, item: ReceivedItem) {
        val app = context.applicationContext
        main.post {
            runCatching {
                val clipboard = app.getSystemService(ClipboardManager::class.java) ?: return@post
                val clip = clipFor(app, item) ?: return@post
                // Not `primaryClip = clip`: its getter is nullable and its setter is not, so Kotlin only sees a val.
                @Suppress("UsePropertyAccessSyntax")
                clipboard.setPrimaryClip(clip)
            }.onFailure { Log.w("BeamOver", "Auto copy failed: $it") }
        }
    }

    private fun clipFor(context: Context, item: ReceivedItem): ClipData? {
        val label = context.getString(R.string.app_name)
        item.plain?.let { plain ->
            return if (item.html != null) ClipData.newHtmlText(label, plain, item.html)
            else ClipData.newPlainText(label, plain)
        }
        val uris = item.files.map { it.uri.toUri() }
        if (uris.isEmpty()) return null
        val clip = ClipData.newUri(context.contentResolver, label, uris.first())
        uris.drop(1).forEach { clip.addItem(context.contentResolver, ClipData.Item(it)) }
        return clip
    }
}
