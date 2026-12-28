package dev.hansholz.beamover.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.Format
import java.io.FileDescriptor
import java.io.FileNotFoundException

/** [uri] identifies the file, also after a copy took over; its bytes come from [source]. [size] is -1 while unknown. */
data class PickedFile(val uri: Uri, val name: String, val size: Long, val mime: String?, val source: FileSource)

object PickedFiles {
    /** file:// or our own provider would let others exfiltrate our private files. "0@authority" names the same provider. */
    fun isShareable(context: Context, uri: Uri) =
        uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority?.substringAfterLast('@')?.startsWith(context.packageName) != true

    /** [size] is -1 if the provider does not tell. */
    class Description(val uri: Uri, val name: String, val size: Long, val mime: String?) {
        fun toPicked(source: FileSource) = PickedFile(uri, name, size, mime, source)
    }

    fun describe(context: Context, uri: Uri): Description? = runCatching {
        if (!isShareable(context, uri)) return null
        val resolver = context.contentResolver
        var name: String? = null
        var size = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                name = c.getString(0)
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        if (size < 0) size = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        val mime = resolver.getType(uri)
        Description(uri, Format.safeFileName(name ?: uri.lastPathSegment ?: "", Texts.get(R.string.file_fallback_name)), size, mime)
    }.getOrNull()

    /**
     * The size is that of the open file: the provider's columns may be out of date or name another version (a converted
     * photo).
     */
    fun openOriginal(context: Context, uri: Uri): OpenedFile {
        val opened = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw FileNotFoundException("$uri")
        try {
            val pipe = opened.parcelFileDescriptor.statSize < 0
            val stated = if (pipe) null else statedModified(context, uri)
            val modified = if (pipe) null else stated ?: fileModified(opened.fileDescriptor)
            val dated = modified != null && (stated != null || uri.authority == MediaStore.AUTHORITY)
            return OpenedFile(opened.createInputStream(), opened.length.takeIf { it >= 0 }, pipe, modified, dated)
        } catch (e: Exception) {
            runCatching { opened.close() }
            throw e
        }
    }

    /**
     * Document providers have a column for it: what they open may be a fresh download. For the others the open file
     * tells.
     */
    private fun statedModified(context: Context, uri: Uri): Long? = runCatching {
        if (!DocumentsContract.isDocumentUri(context, uri)) return@runCatching null
        context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
    }.getOrNull()?.takeIf { it > 0 }

    private fun fileModified(file: FileDescriptor): Long? = runCatching { Os.fstat(file).st_mtime * 1000 }.getOrNull()?.takeIf { it > 0 }

    internal fun outgoing(picked: List<PickedFile>) = OutgoingFiles(picked.map { OutgoingFiles.Entry(it.name, it.mime, it.source::open) })
}
