package dev.hansholz.beamover.files

import android.content.Context
import android.util.Log
import androidx.core.util.AtomicFile
import dev.hansholz.beamover.BeamOverSettings
import dev.hansholz.beamover.core.BeamOverProtocol
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.encodeToStream

@Serializable
data class ReceivedItem(
    val id: String,
    val time: Long,
    val from: String,
    val plain: String? = null,
    val html: String? = null,
    val files: List<ReceivedFile> = emptyList(),
    /** For a text: the device it came from, if the user did not know it. */
    val stranger: String? = null,
) {
    val isText: Boolean get() = plain != null
}

@Serializable
data class ReceivedFile(
    @SerialName("n") val name: String,
    @SerialName("s") val size: Long,
    @SerialName("m") val mime: String?,
    @SerialName("u") val uri: String,
)

/**
 * Written with an [AtomicFile], so a process killed in the middle of a write leaves the previous history. A file that
 * does not decode is kept as `history.json.bad`. Reads and writes run on one background thread, in order.
 */
class History(
    private val context: Context,
    private val autoCopy: (ReceivedItem) -> Unit = { if (BeamOverSettings.autoCopyEnabled(context)) AutoCopy.copy(context, it) },
) {
    private val file = atomicFile(context)
    private val _items = MutableStateFlow(initial(context))
    val items: StateFlow<List<ReceivedItem>> = _items
    /** Several changes in a row are one write. */
    private val unsaved = AtomicReference<List<ReceivedItem>?>()

    /** @param copy whether "Copy received items" applies to it */
    @Synchronized fun add(item: ReceivedItem, copy: Boolean = true) {
        save(listOf(item) + _items.value.filter { it.id != item.id })
        if (copy) autoCopy(item)
    }
    @Synchronized fun remove(id: String) = save(_items.value.filter { it.id != id })
    @Synchronized fun clear() {
        save(emptyList())
        io.execute { aside(context).delete() }
    }

    /** Undo of [remove] or [clear]. Not copied again, even with "Copy received items" on. */
    @Synchronized fun restore(removed: List<ReceivedItem>) {
        val current = _items.value
        val ids = current.mapTo(HashSet()) { it.id }
        save((current + removed.filter { it.id !in ids }).sortedByDescending { it.time })
    }

    private fun save(items: List<ReceivedItem>) {
        val capped = capped(items)
        _items.value = capped
        if (unsaved.getAndSet(capped) == null) io.execute { unsaved.getAndSet(null)?.let { write(context, file, it) } }
    }

    /** Called when the app leaves the screen, after which the process may be killed. */
    fun flush(timeoutMs: Long = 500) {
        runCatching { io.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    companion object {
        private const val NAME = "history.json"
        internal const val MAX_ITEMS = 60
        internal const val MAX_TEXTS_PER_STRANGER = 20
        /** Every change writes the whole history, and it lives in memory. */
        internal const val MAX_CHARS = 4_000_000
        private val serializer = ListSerializer(ReceivedItem.serializer())

        /** A receive finishing must not stall the frames of the animations it starts. */
        private val io = Executors.newSingleThreadExecutor { Thread(it, "beamover-history").apply { isDaemon = true } }
        @Volatile private var preloaded: Future<List<ReceivedItem>>? = null

        @Synchronized fun preload(context: Context) {
            if (preloaded == null) preloaded = io.submit<List<ReceivedItem>> { read(context) }
        }

        /**
         * Newest first. What strangers sent goes before anything else does, however many ids they use; only the newest
         * entry always stays.
         */
        private fun capped(items: List<ReceivedItem>): List<ReceivedItem> {
            val texts = HashMap<String, Int>()
            val kept = items.filterTo(ArrayList()) { it.stranger == null || texts.merge(it.stranger, 1, Int::plus)!! <= MAX_TEXTS_PER_STRANGER }
            var chars = kept.sumOf(::chars)
            while (kept.size > 1 && (kept.size > MAX_ITEMS || chars > MAX_CHARS)) {
                val next = kept.indexOfLast { it.stranger != null }.takeIf { it > 0 } ?: kept.lastIndex
                chars -= chars(kept.removeAt(next))
            }
            return kept
        }

        private fun chars(item: ReceivedItem) =
            (item.plain?.length ?: 0) + (item.html?.length ?: 0) + item.files.sumOf { it.name.length + it.uri.length + 60 }

        /** The preloaded read (used once), or a new one; queued before any save of this instance. */
        private fun initial(context: Context): List<ReceivedItem> {
            val read = synchronized(this) { (preloaded ?: io.submit<List<ReceivedItem>> { read(context) }).also { preloaded = null } }
            return runCatching { read.get() }.getOrDefault(emptyList())
        }

        private fun atomicFile(context: Context) = AtomicFile(File(context.filesDir, NAME))

        private fun read(context: Context): List<ReceivedItem> {
            val atomic = atomicFile(context)
            val bytes = try {
                atomic.readFully()
            } catch (e: Throwable) {
                // "Too many open files" and the like also come as a FileNotFoundException.
                if (e is FileNotFoundException && !atomic.baseFile.exists()) return emptyList()
                // It may work next time, so it stays where it is until something has to be saved.
                Log.w("BeamOver", "history: cannot read", e)
                unread = true
                return emptyList()
            }
            return try {
                // One id, one entry: they are the keys of the list on screen.
                BeamOverProtocol.json.decodeFromString(serializer, bytes.decodeToString()).distinctBy { it.id }
            } catch (e: OutOfMemoryError) {
                Log.w("BeamOver", "history: no memory for ${bytes.size} bytes", e)
                unread = true
                emptyList()
            } catch (e: Exception) {
                Log.w("BeamOver", "history: cannot decode ${bytes.size} bytes, kept as $NAME.bad", e)
                setAside(context)
                emptyList()
            }
        }

        private var unread = false

        private fun aside(context: Context) = File(context.filesDir, "$NAME.bad")

        private fun setAside(context: Context) {
            if (!File(context.filesDir, NAME).renameTo(aside(context))) Log.w("BeamOver", "history: cannot set aside")
        }

        @OptIn(ExperimentalSerializationApi::class) // encodeToStream: without a String and a ByteArray of everything
        private fun write(context: Context, file: AtomicFile, items: List<ReceivedItem>) {
            if (unread) {
                setAside(context)
                unread = false
            }
            var stream: FileOutputStream? = null
            try {
                stream = file.startWrite()
                BeamOverProtocol.json.encodeToStream(serializer, items, stream)
                file.finishWrite(stream)
            } catch (e: Throwable) { // Also out of memory: the previous history stays, and BeamOver runs on.
                Log.w("BeamOver", "history: cannot save", e)
                stream?.let { file.failWrite(it) }
            }
        }
    }
}
