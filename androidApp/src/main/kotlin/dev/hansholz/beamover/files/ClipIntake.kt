package dev.hansholz.beamover.files

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import dev.hansholz.beamover.core.OfferValidator
import dev.hansholz.beamover.core.RichText
import kotlin.time.Duration.Companion.seconds

internal sealed interface Pasted {
    data class Text(val html: String) : Pasted
    data class Files(val uris: List<Uri>) : Pasted
    data object Empty : Pasted
    /** E.g. an app's intent or a file:// path. */
    data object Unsupported : Pasted
}

internal class ClipPart(
    val text: String? = null,
    val html: String? = null,
    val uri: Uri? = null,
    val name: String? = null,
    val intent: Boolean = false,
)

/** Not `ClipData.Item.coerceToText`: it turns an intent into "intent:#Intent;...;end" and reads files on the main thread. */
internal object ClipIntake {
    private val opaque = setOf("content", "file", "android.resource", "intent", "android-app")
    private const val MAX_HTML_CHARS = 4 * OfferValidator.MAX_TEXT_CHARS
    /**
     * The editor makes every line a paragraph, and Compose reserves room for the styles of all in each of them: 1,000
     * lines take 20 MB, 2,000 take 70, and 4,000 are out of memory with a heap of 192 MB.
     */
    internal const val MAX_LINES = 1_500
    private val lineEnd = Regex("<br>|</(p|div|li|h[1-4]|blockquote|pre)>")
    internal val PATIENCE = 15.seconds

    fun html(plain: String?, html: String?): String? {
        val clean = html?.let(RichText::sanitize)
        if (clean != null && RichText.toPlain(clean).isNotBlank()) return clean
        return plain?.takeIf { it.isNotBlank() }?.let(RichText::fromPlain)
    }

    class Draft(val html: String, val cut: Boolean)

    /** Drops the formatting first, then the end of the text. */
    fun fit(html: String): Draft {
        val plain = RichText.toPlain(html)
        if (plain.length <= OfferValidator.MAX_TEXT_CHARS && html.length <= MAX_HTML_CHARS && canLayOut(html))
            return Draft(html, cut = false)
        val kept = shorten(plain)
        return Draft(RichText.fromPlain(kept), cut = kept.length < oneBreak(plain).length)
    }

    /** Lines times styles, as in Compose's layout. [lines] and [styles]: those already in the editor. */
    internal fun canLayOut(html: String, lines: Int = 0, styles: Int = 0): Boolean =
        (lineEnd.findAll(html).count().toLong() + lines) * (html.count { it == '<' } + styles) <= MAX_LINES.toLong() * MAX_LINES

    fun forEditor(clip: ClipData, lines: Int, styles: Int): ClipData {
        val items = (0 until clip.itemCount).map(clip::getItemAt)
        val text = oneBreak(items.mapNotNull { it.text }.joinToString("\n"))
        val kept = shorten(text, lines, styles)
        return if (kept.length == text.length && items.all { it.htmlText == null || canLayOut(it.htmlText, lines, styles) }) clip
        else ClipData.newPlainText(null, kept)
    }

    internal fun shorten(text: String, lines: Int = 0, styles: Int = 0): String {
        val most = minOf(MAX_LINES, MAX_LINES * MAX_LINES / styles.coerceAtLeast(1))
        return OfferValidator.clamp(text).lineSequence().take((most - lines).coerceAtLeast(1)).joinToString("\n")
    }

    private fun oneBreak(text: String) = text.replace("\r\n", "\n")

    /** Files count only if there is no text: Office apps add private Uris beside theirs. */
    fun choose(parts: List<ClipPart>): Pasted {
        val texts = parts.mapNotNull(::words)
        if (texts.isNotEmpty()) return Pasted.Text(texts.joinToString("<br>"))
        val files = parts.mapNotNull { it.uri }.filter { it.scheme == ContentResolver.SCHEME_CONTENT }.distinct()
        if (files.isNotEmpty()) return Pasted.Files(files)
        return if (parts.all { it.uri == null && !it.intent }) Pasted.Empty else Pasted.Unsupported
    }

    internal fun words(part: ClipPart): String? {
        val address = part.uri?.toString()
        // Many apps put a file's name or Uri beside it as its text.
        val label = part.uri != null && part.text?.trim().let { it == address || it == part.name }
        html(part.text.takeUnless { label }, part.html)?.let { return it }
        return address?.takeIf { part.uri.scheme.let { it != null && it.lowercase() !in opaque } }?.let(RichText::fromPlain)
    }

    /** Main thread, while BeamOver has the focus. */
    suspend fun read(context: Context): Pasted {
        val clip = runCatching { context.getSystemService(ClipboardManager::class.java)?.primaryClip }
            .onFailure { Log.w("BeamOver", "clipboard not readable: $it") }.getOrNull() ?: return Pasted.Empty
        return blockingWithin(PATIENCE) {
            val items = (0 until clip.itemCount).map(clip::getItemAt)
            // Its shape only, never the contents.
            Log.i("BeamOver", "paste: " + (0 until clip.description.mimeTypeCount).joinToString { clip.description.getMimeType(it) } + " → " +
                items.joinToString { "text=${it.text?.length} html=${it.htmlText?.length} uri=${it.uri?.scheme} intent=${it.intent != null}" })
            choose(items.map { part(context, it) })
        } ?: Pasted.Unsupported
    }

    /** Asks the provider: not on the main thread. */
    internal fun part(context: Context, item: ClipData.Item): ClipPart {
        val resolver = context.contentResolver
        val uri = item.uri
        var text = item.text?.toString()
        var html = item.htmlText
        var name: String? = null
        if (uri != null && PickedFiles.isShareable(context, uri)) {
            name = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull()
            // A provider that names no file offers a text, not a document.
            if (text.isNullOrBlank() && html.isNullOrBlank() && name.isNullOrBlank()) {
                when (runCatching { resolver.getType(uri) }.getOrNull()?.substringBefore(';')?.trim()) {
                    "text/plain" -> text = readText(resolver, uri)
                    "text/html" -> html = readText(resolver, uri)
                }
            }
        }
        return ClipPart(text, html, uri, name, item.intent != null)
    }

    /** Null if unreadable or too long for the editor: then it goes as a file. */
    private fun readText(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.openInputStream(uri)?.reader()?.use { reader ->
            val out = StringBuilder()
            val buffer = CharArray(8 * 1024)
            var n = reader.read(buffer)
            while (n >= 0 && out.length <= MAX_HTML_CHARS) {
                out.appendRange(buffer, 0, n)
                n = reader.read(buffer)
            }
            out.toString().takeIf { it.length <= MAX_HTML_CHARS }
        }
    }.getOrNull()
}
