package dev.hansholz.beamover.files

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.net.toUri
import dev.hansholz.beamover.core.RichText

/** Something dropped on the window. [html] only if there are no [files]. */
internal data class Dropped(val files: List<Uri> = emptyList(), val html: String? = null, val folders: Int = 0)

/** [type]: what the provider of [part]'s Uri says it is. */
internal class DropPart(val part: ClipPart, val type: String? = null)

/** Unlike with the clipboard ([ClipIntake.choose]), files win: apps put a caption or a link beside a dragged picture. */
internal object DropIntake {
    fun choose(parts: List<DropPart>): Dropped {
        val (folders, rest) = parts.partition { it.type == DocumentsContract.Document.MIME_TYPE_DIR }
        val files = rest.filter { it.part.uri?.scheme == "content" && (isMedia(it.type) || ClipIntake.words(it.part) == null) }
            .mapNotNull { it.part.uri }.distinct()
        val texts = if (files.isEmpty()) rest.mapNotNull { ClipIntake.words(it.part) } else emptyList()
        return Dropped(files, texts.takeIf { it.isNotEmpty() }?.joinToString("<br>"), folders.size)
    }

    private fun isMedia(type: String?) = type?.substringBefore('/') in setOf("image", "video", "audio")

    fun of(item: ReceivedItem) =
        if (item.isText) Dropped(html = ClipIntake.html(item.plain, item.html)) else Dropped(item.files.map { it.uri.toUri() })

    suspend fun read(context: Context, clip: ClipData): Dropped {
        val resolver = context.contentResolver
        val items = (0 until clip.itemCount).map { at ->
            val item = clip.getItemAt(at)
            val closed = item.uri?.scheme in setOf("content", "file") && !PickedFiles.isShareable(context, item.uri)
            if (!closed) item else ClipData.Item(item.text, item.htmlText, null, null)
        }
        // Its shape only, never the contents.
        Log.i("BeamOver", "drop: " + items.take(20).joinToString { "text=${it.text?.length} html=${it.htmlText?.length} uri=${it.uri?.scheme} intent=${it.intent != null}" })
        return blockingWithin(ClipIntake.PATIENCE) {
            choose(items.map { item ->
                val type = item.uri?.takeIf { it.scheme == "content" }?.let { uri -> runCatching { resolver.getType(uri) }.getOrNull() }
                DropPart(if (type == DocumentsContract.Document.MIME_TYPE_DIR) ClipPart(uri = item.uri) else ClipIntake.part(resolver, item), type)
            })
        } ?: Dropped(items.mapNotNull { it.uri }.filter { it.scheme == "content" }) // FileSelection sorts out who doesn't answer
    }

    /** Null for an empty text. */
    fun plain(html: String): String? = RichText.toPlain(html).trim().ifEmpty { null }
}
