package dev.hansholz.beamover.localsend

import android.content.Context
import android.util.Log
import dev.hansholz.beamover.files.Downloads
import java.io.OutputStream

internal class LsDownload(private val context: Context, private val ticket: UploadTicket) : LsFileTarget {
    private val download: Downloads.NewDownload
    override var name: String
        private set
    override val output: OutputStream

    init {
        val path = ticket.relativePath
        // A generic type tells nothing; let the extension decide.
        val mime = ticket.file.fileType.takeIf { '/' in it && it != LocalSendFiles.DEFAULT_MIME }
        download = Downloads.create(context, path.substringAfterLast('/'), mime, path.substringBeforeLast('/', ""))
        name = download.name
        output = try {
            Downloads.open(context, download.uri, ticket.expectedSize)
        } catch (e: Exception) {
            discard()
            throw e
        }
    }

    override fun commit(): String {
        // Before publishing: that is when MediaStore reads the date from the file.
        ticket.modifiedMillis?.let { if (!Downloads.setModified(context, download.uri, it)) Log.i(LS_TAG, "could not keep the date of ${ticket.relativePath}") }
        name = Downloads.publish(context, download)
        return download.uri.toString()
    }

    override fun discard() {
        Downloads.delete(context, download)
    }
}
