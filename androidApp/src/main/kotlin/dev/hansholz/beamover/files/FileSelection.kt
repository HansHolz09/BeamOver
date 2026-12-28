package dev.hansholz.beamover.files

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.identity.Answer
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"

/**
 * Outlives the activity, but a content Uri from a picker or share intent is only readable while the receiving activity
 * exists. So picked files get a persisted grant where offered, and all others are copied into the cache. Grant and copy
 * go once neither the composer nor a send holds the file.
 */
class FileSelection internal constructor(
    private val access: FileAccess,
    private val scope: CoroutineScope,
    private val patience: Duration = 15.seconds,
) {
    constructor(app: Context, scope: CoroutineScope) : this(AndroidFileAccess(app), scope)

    private val _files = MutableStateFlow<List<PickedFile>>(emptyList())
    /** Identified by [PickedFile.uri], which stays the same when a shared file's copy takes over. */
    val files: StateFlow<List<PickedFile>> = _files

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices

    /** Everything that keeps access waits for the start-up sweep. */
    private val swept: Job = scope.launch(Dispatchers.IO) { sweep() }

    /** Only the latest [importShared] call may fill the list. Guarded by `this`, as every change of [_files]. */
    private var shares = 0

    /** Releasing a persisted grant ends it for every source of its Uri. */
    private val grants = HashMap<Uri, Int>()

    fun addPicked(uris: List<Uri>) {
        if (uris.isNotEmpty()) scope.launch(Dispatchers.IO) { keep(unlisted(uris)) { add(it) } }
    }

    /**
     * [ours]: received files, which BeamOver may always read. [end] gives back the access a drop came with, once
     * neither the composer nor a send needs it.
     */
    fun addDropped(uris: List<Uri>, ours: Boolean, end: () -> Unit) {
        scope.launch(Dispatchers.IO) { DropAccess(end).use { keep(unlisted(uris), ours, it) { files -> add(files) } } }
    }

    /** Like [addDropped], but for [send], which holds what it needs by the time it returns. */
    fun sendDropped(uris: List<Uri>, ours: Boolean, end: () -> Unit, send: suspend (List<PickedFile>) -> Unit) {
        scope.launch(Dispatchers.IO) {
            DropAccess(end).use { access ->
                val files = ArrayList<PickedFile>()
                keep(uris, ours, access, listed = {
                    try {
                        if (files.isNotEmpty()) send(files)
                    } finally {
                        files.forEach { it.source.release() }
                    }
                }) { files += it; true }
            }
        }
    }

    /** Several files share the access of one drop. */
    private class DropAccess(private val end: () -> Unit) : AutoCloseable {
        private val users = AtomicInteger(1)
        fun retain() { users.incrementAndGet() }
        override fun close() { if (users.decrementAndGet() == 0) end() }
    }

    private fun unlisted(uris: List<Uri>): List<Uri> {
        val listed = _files.value.mapTo(HashSet()) { it.uri }
        return uris.filter { it !in listed }
    }

    /** Keeps the files readable by a persisted grant or, without one, a copy. [listed] runs before the copying. */
    private suspend fun keep(
        uris: List<Uri>,
        ours: Boolean = false,
        access: DropAccess? = null,
        listed: suspend () -> Unit = {},
        list: (List<PickedFile>) -> Boolean,
    ) {
        swept.join()
        val unsized = ArrayList<PickedFile>()
        val copies = ArrayList<Shared>()
        val lost = describe(uris) { batch ->
            list(batch.map { about ->
                val granted = !ours && persist(about.uri)
                if (granted || ours) {
                    val source = FileSource({ this.access.open(about.uri) }, about.size) {
                        if (granted) scope.launch(Dispatchers.IO) { release(about.uri) }
                    }
                    about.toPicked(source).also { if (it.size < 0) unsized += it }
                } else {
                    access?.retain()
                    toCopy(about) { access?.close() }.also { copies += it }.file
                }
            })
        }
        if (lost > 0) _notices.tryEmit(Texts.lostFiles(emptyList(), lost))
        listed()
        coroutineScope {
            if (unsized.isNotEmpty()) launch { for (file in unsized) if (_files.value.any { it.source === file.source }) count(file) }
            copyAll(copies)
        }
    }

    /** Call while the activity that received [uris] is alive: the read grant ends with it. */
    fun importShared(uris: List<Uri>) {
        val share: Int
        // At once, so the next tap cannot send the files of the previous share.
        val old = synchronized(this) {
            share = ++shares
            _files.value.also { _files.value = emptyList() }
        }
        old.forEach { it.source.release() }
        scope.launch(Dispatchers.IO) { listAndCopy(uris, share) }
    }

    /** Copied like shared ones: the grant ends as soon as something else is copied. */
    fun addPasted(uris: List<Uri>) {
        if (uris.isNotEmpty()) scope.launch(Dispatchers.IO) { listAndCopy(uris, share = null) }
    }

    private suspend fun listAndCopy(uris: List<Uri>, share: Int?) {
        val shared = ArrayList<Shared>()
        val unreadable = describe(uris) { batch ->
            val entries = batch.map { toCopy(it) }
            shared += entries
            add(entries.map { it.file }, share) // false: another share came in
        }
        if (unreadable > 0) _notices.tryEmit(Texts.lostFiles(emptyList(), unreadable))
        copyAll(shared)
    }

    /**
     * Hands the answers to [list] in batches until it returns false. Returns how many could not be read; a provider that
     * hangs is not asked again.
     */
    private suspend fun describe(uris: List<Uri>, list: (List<PickedFiles.Description>) -> Boolean): Int = coroutineScope {
        val stuck = HashSet<String?>()
        val batch = ArrayList<PickedFiles.Description>()
        var listed = System.nanoTime()
        var lost = 0
        fun flush(): Boolean {
            listed = System.nanoTime()
            return batch.isEmpty() || list(batch.toList()).also { batch.clear() }
        }
        for (uri in uris.distinct()) {
            val asking = if (uri.authority in stuck) null else async { blockingWithin(patience) { Answer(access.describe(uri)) } }
            // Files known so far do not wait for a slow one.
            if (asking != null && batch.isNotEmpty() && withTimeoutOrNull(BATCH) { asking.join() } == null && !flush()) {
                asking.cancel()
                return@coroutineScope 0
            }
            val answer = asking?.await()
            if (answer == null && stuck.add(uri.authority)) Log.w(TAG, "${uri.authority} does not answer")
            answer?.about?.let { batch += it } ?: lost++
            if (System.nanoTime() - listed > BATCH.inWholeNanoseconds && !flush()) return@coroutineScope 0
        }
        if (flush()) lost else 0
    }

    private class Answer(val about: PickedFiles.Description?)

    private fun toCopy(about: PickedFiles.Description, onFree: () -> Unit = {}): Shared {
        val dir = File(access.copies, UUID.randomUUID().toString())
        val source = FileSource({ access.open(about.uri) }, about.size, copyExpected = true) {
            onFree()
            scope.launch(Dispatchers.IO) { dir.deleteRecursively() }
        }
        return Shared(about.toPicked(source), dir)
    }

    private suspend fun count(file: PickedFile) {
        val size = try {
            file.source.open().use { it.size } ?: return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "${file.name} cannot be read", e)
            return lose(listOf(file))
        }
        setSize(file, size)
    }

    private fun setSize(file: PickedFile, size: Long) = synchronized(this) {
        _files.value = _files.value.map { if (it.source === file.source) it.copy(size = size) else it }
    }

    private class Shared(val file: PickedFile, val dir: File) {
        val source: FileSource get() = file.source
        /** Opened ahead of its turn: an open file stays readable when the grant ends. */
        var opened: OpenedFile? = null
    }

    private suspend fun copyAll(shared: List<Shared>) {
        try {
            // A send of a file of unknown size waits for its copy: those first.
            val queue = shared.sortedBy { it.file.size >= 0 }
            for (entry in queue.take(OPEN_AHEAD)) {
                entry.opened = runCatching { access.open(entry.file.uri) }.getOrNull()?.takeUnless { opened ->
                    (opened.pipe && entry !== queue.first()).also { if (it) opened.close() } // see OpenedFile.pipe
                }
            }
            swept.join() // it deletes the folder the copies go to
            for (entry in queue) {
                try {
                    if (entry.source.inUse) copy(entry)
                } finally {
                    entry.source.notCopied()
                    entry.opened?.close()
                }
            }
        } finally {
            shared.forEach { it.source.notCopied(); it.opened?.close() }
        }
    }

    private suspend fun copy(entry: Shared) {
        val file = entry.file
        val input = entry.opened ?: try {
            access.open(file.uri)
        } catch (e: Exception) {
            Log.w(TAG, "shared file ${file.name} no longer readable", e)
            lose(listOf(file))
            return
        }
        try {
            val size = input.use { copyToCache(entry, it) }
            setSize(file, size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not needed any more, or no room in the cache: the original stays readable while the activity lives.
            if (entry.source.inUse) Log.w(TAG, "could not copy ${file.name}, keeping the shared Uri", e)
        }
    }

    private suspend fun copyToCache(entry: Shared, input: OpenedFile): Long {
        val expected = input.size ?: entry.file.size.coerceAtLeast(0)
        if (access.allocatableBytes() < expected + FREE_SPACE_RESERVE) throw IOException("not enough space to copy $expected bytes")
        var kept = false
        try {
            if (!entry.dir.mkdirs()) throw IOException("cannot create ${entry.dir}")
            val target = File(entry.dir, entry.file.name)
            val context = currentCoroutineContext()
            val size = FileCopy.copy(input.stream, target, onBytes = {
                context.ensureActive()
                if (!entry.source.inUse) throw IOException("not needed any more")
            })
            if (input.size != null && size != input.size) throw IOException("copied $size of ${input.size} bytes")
            kept = entry.source.copied(target, input.modified)
            return size
        } finally {
            if (!kept) entry.dir.deleteRecursively()
        }
    }

    /** Gives up files already listed. If a newer share than [share] came in, gives up all and returns false. */
    private fun add(added: List<PickedFile>, share: Int? = null): Boolean {
        val current: Boolean
        val rejected = synchronized(this) {
            current = share == null || share == shares
            val present = _files.value.mapTo(HashSet()) { it.uri }
            val fresh = if (current) added.filter { it.uri !in present } else emptyList()
            _files.value += fresh
            added - fresh.toSet()
        }
        rejected.forEach { it.source.release() }
        return current
    }

    fun remove(file: PickedFile) = removeAll(listOf(file))

    fun removeAll(files: Collection<PickedFile>) {
        val uris = files.map { it.uri }.toSet()
        take { it.uri in uris }
    }

    private fun take(matches: (PickedFile) -> Boolean): List<PickedFile> {
        val removed = synchronized(this) {
            val (out, rest) = _files.value.partition(matches)
            _files.value = rest
            out
        }
        removed.forEach { it.source.release() }
        return removed
    }

    private fun lose(files: List<PickedFile>) {
        val lost = take { listed -> files.any { it.source === listed.source } }
        if (lost.isNotEmpty()) _notices.tryEmit(Texts.lostFiles(lost.map { it.name }))
    }

    fun dropUnreadable() {
        scope.launch(Dispatchers.IO) { lose(_files.value.filterNot { it.source.isReadable() }) }
    }

    private fun persist(uri: Uri): Boolean = synchronized(grants) {
        if (uri !in grants && grants.size >= MAX_GRANTS) return false
        access.persist(uri).also { if (it) grants[uri] = (grants[uri] ?: 0) + 1 }
    }

    /** A send may still need the grant after the file was removed and picked again. */
    private fun release(uri: Uri) = synchronized(grants) {
        val left = (grants[uri] ?: 1) - 1
        if (left > 0) {
            grants[uri] = left
        } else {
            grants.remove(uri)
            access.revoke(uri)
        }
    }

    private suspend fun sweep() = withContext(NonCancellable) {
        runCatching { access.persisted().forEach(access::revoke) }
        runCatching { access.copies.deleteRecursively() }
    }

    internal companion object {
        /** Android keeps 512 persisted grants per app (Android 10: 128) and silently drops the oldest beyond that. */
        val MAX_GRANTS = if (Build.VERSION.SDK_INT >= 30) 450 else 110
        private val BATCH = 100.milliseconds
        private const val FREE_SPACE_RESERVE = 50L shl 20
        /** Descriptors are limited. */
        private const val OPEN_AHEAD = 64
    }
}

internal class FileLostException(val fileNames: List<String>, cause: Throwable? = null) :
    IOException(Texts.lostFiles(fileNames), cause) {
    constructor(fileName: String, cause: Throwable? = null) : this(listOf(fileName), cause)
}

internal object FileCopy {
    fun copy(input: InputStream, target: File, bufferBytes: Int = 256 * 1024, onBytes: (Long) -> Unit = {}): Long {
        val buffer = ByteArray(bufferBytes)
        var total = 0L
        target.outputStream().use { out ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                total += n
                onBytes(total)
            }
        }
        return total
    }

    fun isLostAccess(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(8).any { it is FileLostException || it is SecurityException || it is FileNotFoundException }
}
