package dev.hansholz.beamover.files

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.Format
import java.io.File
import java.io.IOException
import java.io.OutputStream

object Downloads {
    const val SPACE_MARGIN = 100L * 1024 * 1024

    /** True if the volume does not tell: then the write itself finds out. */
    fun hasRoom(bytes: Long): Boolean = fits(bytes, freeBytes())

    internal fun fits(bytes: Long, free: Long?): Boolean = free == null || bytes <= free - SPACE_MARGIN

    private fun freeBytes(): Long? = runCatching {
        // Deprecated for file access only; the path is still where Downloads lives.
        @Suppress("DEPRECATION")
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    }.getOrNull()

    class NewDownload internal constructor(val uri: Uri, val name: String, internal val claim: NameClaims.Claim)

    fun create(context: Context, fileName: String, mime: String?, subfolder: String = "", taken: ((String) -> Boolean)? = null): NewDownload {
        val name = Format.safeFileName(fileName, Texts.get(R.string.file_fallback_name))
        // From the extension, never from the sender: "photo.jpg" announced as an APK must not open the package installer.
        val type = safeMime(name, mime) ?: "application/octet-stream"
        val path = BEAMOVER_FOLDER + if (subfolder.isEmpty()) "" else "/$subfolder"
        val claim = claims.claim("$path/", name, taken ?: { isTaken(context, "$path/", it) })
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, claim.name)
                put(MediaStore.Downloads.MIME_TYPE, type)
                put(MediaStore.Downloads.RELATIVE_PATH, path)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException(Texts.get(R.string.error_cannot_save))
            return NewDownload(uri, claim.name, claim)
        } catch (e: Throwable) {
            claim.release()
            throw e
        }
    }

    private val BEAMOVER_FOLDER = Environment.DIRECTORY_DOWNLOADS + "/BeamOver"

    private val claims = NameClaims()

    internal fun isTaken(context: Context, name: String): Boolean = isTaken(context, "$BEAMOVER_FOLDER/", name)

    private fun isTaken(context: Context, folder: String, name: String): Boolean = runCatching {
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Downloads.RELATIVE_PATH}=? AND ${MediaStore.Downloads.DISPLAY_NAME}=?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(folder, name))
            if (Build.VERSION.SDK_INT >= 30) putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID), args, null)
            ?.use { it.count > 0 } ?: false
    }.getOrDefault(false)

    internal fun namesInBeamOverFolder(context: Context): Set<String>? = runCatching {
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Downloads.RELATIVE_PATH}=?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$BEAMOVER_FOLDER/"))
            if (Build.VERSION.SDK_INT >= 30) putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads.DISPLAY_NAME), args, null)?.use { c ->
            buildSet { while (c.moveToNext()) c.getString(0)?.let { add(it.lowercase()) } }
        }
    }.getOrNull()

    fun mimeOf(name: String): String? =
        name.substringAfterLast('.', "").lowercase().takeIf { it.isNotEmpty() }?.let(MimeTypeMap.getSingleton()::getMimeTypeFromExtension)

    /**
     * From the extension; the sender's [announced] type only counts for names without a known one, and only media or text
     * (nothing that installs or runs).
     */
    fun safeMime(name: String, announced: String?): String? = mimeOf(name)
        ?: announced?.takeIf { it.length <= 100 && it.substringBefore('/') in setOf("image", "audio", "video", "text") }

    /** A small file needs no large buffer, and there may be hundreds of them. */
    fun open(context: Context, uri: Uri, size: Long): OutputStream =
        context.contentResolver.openOutputStream(uri, "w")?.buffered(size.coerceIn(8L * 1024, 1024L * 1024).toInt()) ?: throw IOException(Texts.get(R.string.error_cannot_save))

    fun delete(context: Context, download: NewDownload) {
        runCatching { context.contentResolver.delete(download.uri, null, null) }
        download.claim.release()
    }

    /**
     * Files of another app or an earlier install are hidden from BeamOver, but MediaStore sees them when publishing,
     * numbers up to "name (31)" and then fails with "Failed to build unique file". So the name gets a number past that
     * range.
     */
    fun publish(context: Context, download: NewDownload): String {
        val uri = download.uri
        val name = download.name
        val resolver = context.contentResolver
        val published = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        try {
            resolver.update(uri, published, null, null)
        } catch (e: IllegalStateException) {
            if (e.message?.contains("unique file") != true) throw e
            var renamed = false
            val folder = runCatching {
                resolver.query(uri, arrayOf(MediaStore.Downloads.RELATIVE_PATH), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
            for (start in UNSEEN_NUMBERS) {
                // Past the numbers BeamOver's own files already use, where it can tell.
                val n = (start until start + 32).firstOrNull { folder == null || !isTaken(context, folder, Format.numbered(name, it)) } ?: continue
                val candidate = Format.numbered(name, n)
                val ok = runCatching {
                    resolver.update(uri, ContentValues(published).apply { put(MediaStore.Downloads.DISPLAY_NAME, candidate) }, null, null)
                }.isSuccess
                if (ok) { renamed = true; break }
            }
            if (!renamed) throw IOException(Texts.get(R.string.error_cannot_save), e)
            Log.i("BeamOver", "names taken by files BeamOver cannot see; saved under another number")
        }
        download.claim.release() // MediaStore knows it now
        return runCatching {
            resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: name
    }

    /** MediaStore tries 31 more after each. */
    private val UNSEEN_NUMBERS = listOf(32, 64, 96, 128, 256, 512, 1024)

    /**
     * Files left pending by a killed process: MediaStore would hide them for a week, and their names would push the next
     * receive to "name (2)". Only those created before [beforeMillis]: a running receive keeps its file.
     */
    fun removeAbandoned(context: Context, beforeMillis: Long) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val args = Bundle().apply {
                putString(
                    ContentResolver.QUERY_ARG_SQL_SELECTION,
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.OWNER_PACKAGE_NAME}=? AND ${MediaStore.Downloads.DATE_ADDED}<?",
                )
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("${Environment.DIRECTORY_DOWNLOADS}/BeamOver/%", context.packageName, "${beforeMillis / 1000}"))
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            }
            val resolver = context.contentResolver
            val abandoned = resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID), args, null)?.use { c ->
                buildList { while (c.moveToNext()) add(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0))) }
            }.orEmpty()
            for (uri in abandoned) runCatching { resolver.delete(uri, null, null) }
            if (abandoned.isNotEmpty()) Log.i("BeamOver", "removed ${abandoned.size} unfinished downloads")
        }.onFailure { Log.w("BeamOver", "cannot look for unfinished downloads", it) }
    }

    /**
     * An app cannot set MediaStore's own column; MediaStore takes the date from the file when that is published. Android
     * 10 gives apps no path to their files.
     */
    fun setModified(context: Context, uri: Uri, millis: Long): Boolean = runCatching {
        @Suppress("DEPRECATION") // for reading it is the only way from a Uri to the file
        val path = context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        path != null && File(path).setLastModified(millis)
    }.getOrDefault(false)
}
