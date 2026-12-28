package dev.hansholz.beamover.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.storage.StorageManager
import java.io.File
import java.io.IOException

/** What [FileSelection] needs from Android. */
internal interface FileAccess {
    val copies: File

    fun describe(uri: Uri): PickedFiles.Description?
    fun open(uri: Uri): OpenedFile

    fun persist(uri: Uri): Boolean
    fun revoke(uri: Uri)
    fun persisted(): List<Uri>
    fun allocatableBytes(): Long
}

internal class AndroidFileAccess(private val app: Context) : FileAccess {
    override val copies get() = File(app.cacheDir, "shared")

    override fun describe(uri: Uri) = PickedFiles.describe(app, uri)
    override fun open(uri: Uri) = PickedFiles.openOriginal(app, uri)

    override fun persist(uri: Uri): Boolean = try {
        app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (e: SecurityException) {
        false
    }

    override fun revoke(uri: Uri) {
        runCatching { app.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    override fun persisted(): List<Uri> = app.contentResolver.persistedUriPermissions.map { it.uri }

    /** Counts cached data the system may clear for us. */
    override fun allocatableBytes(): Long = try {
        val storage = app.getSystemService(StorageManager::class.java)
        storage.getAllocatableBytes(storage.getUuidForPath(app.cacheDir))
    } catch (e: IOException) {
        Long.MAX_VALUE // unknown: try the copy, it cleans up after itself if it fails
    }
}
