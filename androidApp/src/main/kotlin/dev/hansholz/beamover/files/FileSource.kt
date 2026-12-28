package dev.hansholz.beamover.files

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [pipe]: a provider writes the bytes while we read them. Each unread one blocks one of the provider's few threads.
 * [dated]: [modified] is reliable; a provider that writes a fresh file for every open gives each the time of the open.
 */
class OpenedFile(
    val stream: InputStream,
    val size: Long?,
    val pipe: Boolean = size == null,
    val modified: Long? = null,
    val dated: Boolean = false,
    val onWrongSize: () -> Unit = {},
) : Closeable {
    override fun close() {
        runCatching { stream.close() }
    }
}

/** A provider may hang (a cloud file while offline), and nothing interrupts that. Null after [limit]. */
@OptIn(DelicateCoroutinesApi::class)
internal suspend fun <T : Any> blockingWithin(limit: Duration, block: () -> T): T? {
    val asked = GlobalScope.async(Dispatchers.IO) { block() }
    return try {
        withTimeoutOrNull(limit) { asked.await() }
    } finally {
        asked.cancel() // leaves it behind if it still runs
    }
}

/**
 * Read from its [original], or from a copy once [copied] says so. [onFree] gives up the copy or the grant only once
 * neither the composer nor a send holds the source ([retain], [release]).
 */
class FileSource(
    private val original: () -> OpenedFile,
    /** Only used where the opened file does not know its own size. */
    private val statedSize: Long? = null,
    copyExpected: Boolean = false,
    private val onFree: () -> Unit = {},
) {
    private var users = 1
    private var copy: Copy? = null
    private val copying = if (copyExpected) CompletableDeferred<Copy?>() else null
    @Volatile private var measured: Long? = null
    /** The provider's claim turned out wrong once: from then on the file is counted. */
    @Volatile private var misstated = false

    private class Copy(val file: File, val modified: Long?) {
        fun open() = openFile(file, modified)
    }

    val inUse: Boolean get() = synchronized(this) { users > 0 }

    fun retain(): Boolean = synchronized(this) { (users > 0).also { if (it) users++ } }

    fun release() {
        val last = synchronized(this) { (--users == 0).also { if (it) copy = null } }
        if (last) onFree()
    }

    /** False if nobody wants the copy any more: delete it. */
    fun copied(file: File, modified: Long? = null): Boolean {
        val complete = Copy(file, modified)
        val wanted = synchronized(this) { (users > 0).also { if (it) copy = complete } }
        copying?.complete(complete.takeIf { wanted })
        return wanted
    }

    fun notCopied() {
        copying?.complete(null)
    }

    /** With the size of the open file, not what the provider's columns claim. Blocks: call it on an IO thread. */
    suspend fun open(): OpenedFile {
        val opened = openAny()
        if (opened.size != null) return opened
        // Only the provider's claim, which may be wrong for what it generates or downloads on the fly. The copy knows
        // better; without one the claim has to do, and the send notices if it is wrong.
        if (copying != null) {
            opened.close()
            copying.await()?.let { copy -> runCatching { copy.open() }.getOrNull() }?.let { return it }
        }
        (measured ?: statedSize?.takeIf { it > 0 && !misstated })?.let { size ->
            val file = if (copying == null) opened else original()
            return OpenedFile(file.stream, size, file.pipe, file.modified, file.dated) { misstated = true; measured = null }
        }
        opened.close()
        val counted = original().use { count(it.stream) }
        measured = counted
        return original().let { OpenedFile(it.stream, counted, it.pipe, it.modified, it.dated) }
    }

    suspend fun isReadable(): Boolean = try {
        // Some providers only fail on the first read.
        openAny().use { if (it.size != 0L) it.stream.read() }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    private suspend fun openAny(): OpenedFile {
        // The system may have cleared the cache: then the original has to do.
        synchronized(this) { copy }?.let { copy -> runCatching { copy.open() }.getOrNull()?.let { return it } }
        return try {
            original()
        } catch (e: Exception) {
            // The grant or file is gone, but the copy may still be under way: it reads from an open file.
            (copying?.await() ?: throw e).open()
        }
    }

    private suspend fun count(stream: InputStream): Long {
        val context = currentCoroutineContext()
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        while (true) {
            context.ensureActive()
            if (!inUse) throw IOException("not needed any more")
            val n = stream.read(buffer)
            if (n < 0) return total
            total += n
        }
    }

    companion object {
        fun of(file: File) = FileSource({ openFile(file, file.lastModified()) })

        private fun openFile(file: File, modified: Long?): OpenedFile =
            FileInputStream(file).let { OpenedFile(it, it.channel.size(), modified = modified) }
    }
}
