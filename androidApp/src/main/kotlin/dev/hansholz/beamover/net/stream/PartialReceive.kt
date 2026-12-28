package dev.hansholz.beamover.net.stream

import android.system.ErrnoException
import android.system.OsConstants
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import java.io.Closeable
import java.io.OutputStream
import kotlin.coroutines.cancellation.CancellationException

/** Several files are written at the same time, from different threads. */
interface FileSink {
    fun begin(meta: FileMeta, index: Int): Target

    /** Ends with either [commit] or [discard]. */
    interface Target {
        val output: OutputStream
        /** Called with [output] closed. Returns a handle for the UI (e.g. a content Uri). */
        fun commit(): String
        fun discard()
    }
}

/**
 * Outlives a broken connection: the next [pullFiles] of the same files goes on where that one stopped. The owner closes
 * it once no further one will come.
 */
class PartialReceive(private val sink: FileSink) : Closeable {
    internal var handles: Array<String?> = emptyArray()
        private set
    private var saving: SavingFile? = null
    private var savingIndex = -1
    private var written = 0L
    private var inUse = false
    private var closed = false

    val complete: Boolean get() = handles.isNotEmpty() && handles.all { it != null }

    /** Index of the first file that is not saved, and how much of it is. */
    internal fun point(): Pair<Int, Long> {
        val index = handles.indexOfFirst { it == null }.let { if (it < 0) handles.size else it }
        return index to if (index == savingIndex) written else 0L
    }

    internal fun begin(files: Int) {
        if (handles.isEmpty()) handles = arrayOfNulls(files)
        // Files before it are missing: they come first, and it from its start.
        if (point().first != savingIndex) drop()
    }

    internal fun open(meta: FileMeta, index: Int): SavingFile = saving?.takeIf { savingIndex == index }
        ?: SavingFile(sink, meta, index).also { drop(); saving = it; savingIndex = index }

    internal fun small(meta: FileMeta, index: Int) = SavingFile(sink, meta, index)

    internal fun wrote(bytes: Int) { written += bytes }

    internal fun drop() {
        saving?.close() // deletes it, unless it is complete
        saving = null
        savingIndex = -1
        written = 0
    }

    /** A [close] meanwhile takes effect at the end of [block]. */
    internal suspend fun <T> using(block: suspend () -> T): T {
        synchronized(this) {
            check(!inUse && !closed) { "partial receive in use" }
            inUse = true
        }
        try {
            return block()
        } finally {
            synchronized(this) {
                inUse = false
                if (closed) drop()
            }
        }
    }

    override fun close() = synchronized(this) {
        closed = true
        if (!inUse) drop()
    }
}

/** Deleted unless [finish] went through. */
internal class SavingFile(sink: FileSink, meta: FileMeta, index: Int) : Closeable {
    private val target = saving { sink.begin(meta, index) }
    private var saved = false

    fun write(bytes: ByteArray, length: Int) = saving { target.output.write(bytes, 0, length) }

    fun finish(): String = saving {
        target.output.close()
        target.commit().also { saved = true }
    }

    override fun close() {
        if (saved) return
        runCatching { target.output.close() }
        runCatching { target.discard() }
    }
}

/** The files arrived but could not be kept: both sides learn that, instead of a network error. */
private inline fun <T> saving(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: CodedException) {
    throw e
} catch (e: Exception) {
    val full = generateSequence<Throwable>(e) { it.cause }.take(10)
        .any { it is ErrnoException && (it.errno == OsConstants.ENOSPC || it.errno == OsConstants.EDQUOT) }
    throw CodedException(if (full) FailureCode.NO_SPACE else FailureCode.NOT_SAVED, e)
}
