package dev.hansholz.beamover.files

import android.net.FakeUri
import android.net.Uri
import dev.hansholz.beamover.R
import java.io.File
import java.io.InputStream
import java.nio.file.Files as NioFiles
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class FileSelectionTest {
    private val access = FakeAccess()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val selection = FileSelection(access, scope, patience = 300.milliseconds)

    @AfterTest
    fun clean() {
        access.gates.values.forEach { it.countDown() }
        access.hanging.values.forEach { it.countDown() }
        scope.cancel()
        access.copies.deleteRecursively()
    }

    private class FakeAccess : FileAccess {
        override val copies: File = NioFiles.createTempDirectory("beamover-selection").toFile()
        val contents = ConcurrentHashMap<Uri, ByteArray>()
        val sizeless = ConcurrentHashMap.newKeySet<Uri>()
        val denied = ConcurrentHashMap.newKeySet<Uri>()
        /** Reading past the first byte waits for these. */
        val gates = ConcurrentHashMap<Uri, CountDownLatch>()
        val persisted = CopyOnWriteArrayList<Uri>()
        val temporary = ConcurrentHashMap.newKeySet<Uri>()
        /** Providers that do not answer until this opens. */
        val hanging = ConcurrentHashMap<String, CountDownLatch>()
        val asked = AtomicInteger()
        @Volatile var free = Long.MAX_VALUE

        fun file(name: String, vararg bytes: Byte): Uri = FakeUri(name).also { contents[it] = bytes }

        override fun describe(uri: Uri): PickedFiles.Description? {
            hanging[uri.authority]?.let { asked.incrementAndGet(); it.await() }
            return contents[uri]?.let { PickedFiles.Description(uri, "$uri".substringAfterLast('/'), if (uri in sizeless) -1 else it.size.toLong(), null) }
        }

        override fun open(uri: Uri): OpenedFile {
            if (uri in denied) throw SecurityException("Permission Denial")
            val content = contents.getValue(uri)
            val gate = gates[uri]
            val stream = object : InputStream() {
                private var at = 0
                override fun read(): Int {
                    if (at > 0) gate?.await()
                    return if (at < content.size) content[at++].toInt() else -1
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int = read().let { if (it < 0) -1 else { b[off] = it.toByte(); 1 } }
            }
            return OpenedFile(stream, if (uri in sizeless) null else content.size.toLong())
        }

        override fun persist(uri: Uri) = uri !in temporary && persisted.add(uri)
        override fun revoke(uri: Uri) { persisted.removeAll { it == uri } }
        override fun persisted(): List<Uri> = persisted
        override fun allocatableBytes() = free
    }

    private suspend fun listed(count: Int) = withTimeout(5_000.milliseconds) { selection.files.first { it.size == count } }
    private suspend fun eventually(what: String, check: () -> Boolean) {
        repeat(500) { if (check()) return else delay(10.milliseconds) }
        throw AssertionError(what)
    }
    /** Not walk(): it fails when a folder is deleted meanwhile. */
    private fun copied() = access.copies.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().asList() }
    private suspend fun PickedFile.read() = source.open().use { it.stream.readBytes() }

    @Test
    fun sharedFileIsListedAndReadableBeforeItsCopyAndStaysTheSame() = runBlocking {
        val uri = access.file("a.bin", 1, 2, 3)
        val gate = CountDownLatch(1).also { access.gates[uri] = it }
        selection.importShared(listOf(uri))
        val before = listed(1).single()
        access.gates.remove(uri) // only the copy is slow; a send reads the original right now
        assertContentEquals(byteArrayOf(1, 2, 3), before.read())
        gate.countDown()
        eventually("copied") { copied().singleOrNull()?.length() == 3L }
        access.denied += uri // the activity is gone
        eventually("copy in use") { runBlocking { before.source.isReadable() } }
        val after = selection.files.value.single()
        assertEquals(uri, after.uri)
        assertSame(before.source, after.source)
        assertContentEquals(byteArrayOf(1, 2, 3), before.read(), "also through what a send took before")
    }

    @Test
    fun grantLostDuringTheCopyDoesNotLoseTheFile() = runBlocking {
        val uris = listOf(access.file("a.bin", 1, 2), access.file("b.bin", 3, 4))
        val gate = CountDownLatch(1).also { access.gates[uris[0]] = it }
        selection.importShared(uris)
        val files = listed(2)
        delay(200.milliseconds) // the second one waits for its turn, already open
        access.denied += uris
        gate.countDown()
        assertContentEquals(byteArrayOf(1, 2), withTimeout(5_000.milliseconds) { files[0].read() })
        assertContentEquals(byteArrayOf(3, 4), withTimeout(5_000.milliseconds) { files[1].read() })
        assertEquals(2, selection.files.value.size)
    }

    @Test
    fun unknownSizeIsFilledInByTheCopy() = runBlocking {
        val uri = access.file("a.bin", 1, 2, 3).also { access.sizeless += it }
        val gate = CountDownLatch(1).also { access.gates[uri] = it }
        selection.importShared(listOf(uri))
        assertEquals(-1L, listed(1).single().size)
        gate.countDown()
        eventually("size known") { selection.files.value.single().size == 3L }
    }

    @Test
    fun runningSendKeepsItsFilesThroughRemovalAndANewShare() = runBlocking {
        val uri = access.file("a.bin", 1, 2, 3)
        val gate = CountDownLatch(1).also { access.gates[uri] = it }
        selection.importShared(listOf(uri))
        val sent = listed(1)
        val lease = FileLease(sent)
        selection.remove(sent.single())
        assertTrue(selection.files.value.isEmpty())
        val next = access.file("b.bin", 9)
        selection.importShared(listOf(next, uri))
        listed(2)
        gate.countDown()
        eventually("all copied") { copied().size == 3 }
        access.denied += uri
        assertContentEquals(byteArrayOf(1, 2, 3), sent.single().read())
        lease.close()
        lease.close()
        eventually("copy deleted after the send") { copied().size == 2 }
        assertContentEquals(byteArrayOf(1, 2, 3), selection.files.value.first { it.uri == uri }.read())
    }

    @Test
    fun copyOfARemovedFileStops() = runBlocking {
        val uri = access.file("a.bin", 1, 2, 3)
        val gate = CountDownLatch(1).also { access.gates[uri] = it }
        selection.importShared(listOf(uri))
        selection.remove(listed(1).single())
        gate.countDown()
        eventually("nothing left") { access.copies.listFiles().orEmpty().isEmpty() }
        delay(100.milliseconds)
        assertTrue(access.copies.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun latestShareWins() = runBlocking {
        val uris = List(20) { access.file("$it.bin", it.toByte()) }
        uris.forEach { selection.importShared(listOf(it)) }
        eventually("last one listed") { selection.files.value.map { it.uri } == listOf(uris.last()) }
        eventually("only its copy stays") { copied().map { it.name } == listOf("19.bin") }
        assertEquals(listOf(uris.last()), selection.files.value.map { it.uri })
    }

    @Test
    fun withoutRoomForACopyTheOriginalIsUsed() = runBlocking {
        access.free = 10
        val uri = access.file("a.bin", 1, 2, 3)
        selection.importShared(listOf(uri))
        val file = listed(1).single()
        delay(100.milliseconds)
        assertTrue(copied().isEmpty())
        assertContentEquals(byteArrayOf(1, 2, 3), file.read())
        assertEquals(1, selection.files.value.size)
    }

    @Test
    fun unreadableSharedFileLeavesWithANotice() = runBlocking {
        val uri = access.file("a.bin", 1).also { access.denied += it }
        val notices = CopyOnWriteArrayList<String>()
        val collecting = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { selection.notices.collect { notices += it } }
        selection.importShared(listOf(uri))
        eventually("told") { notices.isNotEmpty() }
        assertEquals(listOf("#${R.string.error_file_lost}"), notices.toList())
        assertTrue(selection.files.value.isEmpty())
        collecting.cancel()
    }

    @Test
    fun persistedGrantLastsAsLongAsASendNeedsIt() = runBlocking {
        val uri = access.file("a.bin", 1)
        selection.addPicked(listOf(uri))
        val picked = listed(1)
        val lease = FileLease(picked)
        selection.removeAll(picked)
        delay(100.milliseconds)
        assertTrue(uri in access.persisted, "still being sent")
        selection.addPicked(listOf(uri))
        listed(1)
        lease.close()
        delay(100.milliseconds)
        assertTrue(uri in access.persisted, "the new pick lives on it")
        selection.removeAll(selection.files.value)
        eventually("released") { uri !in access.persisted }
        assertFalse(picked.single().source.inUse)
    }

    @Test
    fun onlyUnreadableFilesLeaveAfterAFailedSend() = runBlocking {
        val good = access.file("good.bin", 1)
        val gone = access.file("gone.bin", 2)
        selection.addPicked(listOf(good, gone))
        listed(2)
        access.denied += gone
        selection.dropUnreadable()
        assertEquals(listOf(good), listed(1).map { it.uri })
    }

    @Test
    fun pastedFilesJoinTheListAndOutliveTheClip() = runBlocking {
        val (a, b) = listOf(access.file("a.bin", 1), access.file("b.bin", 2, 3))
        selection.addPicked(listOf(a))
        listed(1)
        selection.addPasted(listOf(b, b))
        listed(2)
        eventually("copied") { copied().singleOrNull()?.length() == 2L }
        selection.addPasted(listOf(b))
        delay(200.milliseconds)
        assertEquals(listOf(a, b), selection.files.value.map { it.uri })
        assertEquals(1, copied().size)
        access.denied += b
        assertContentEquals(byteArrayOf(2, 3), selection.files.value.last().read())
    }

    @Test
    fun pickWithoutAPersistedGrantIsCopied() = runBlocking {
        val uri = access.file("a.bin", 1, 2).also { access.temporary += it }
        selection.addPicked(listOf(uri))
        val file = listed(1).single()
        eventually("copied") { copied().singleOrNull()?.length() == 2L }
        access.denied += uri // the activity is gone
        assertContentEquals(byteArrayOf(1, 2), file.read())
    }

    @Test
    fun largePickIsListedInOrderAndStaysReadable() = runBlocking {
        val uris = List(FileSelection.MAX_GRANTS + 5) { access.file("$it.bin", 1) }
        selection.addPicked(uris)
        assertEquals(uris, listed(uris.size).map { it.uri })
        assertEquals(FileSelection.MAX_GRANTS, access.persisted.size)
        eventually("the rest copied") { copied().size == 5 }
        selection.removeAll(selection.files.value)
        eventually("all given up") { access.persisted.isEmpty() && copied().isEmpty() }
    }

    @Test
    fun hangingProviderHoldsUpNeitherTheOthersNorTheNextPick() = runBlocking {
        val gate = CountDownLatch(1).also { access.hanging["cloud"] = it }
        val notices = CopyOnWriteArrayList<String>()
        val collecting = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { selection.notices.collect { notices += it } }
        val good = access.file("good.bin", 1)
        selection.addPicked(List(50) { FakeUri("$it.bin", authority = "cloud") } + good)
        val next = access.file("next.bin", 2)
        selection.addPicked(listOf(next))
        assertEquals(setOf(good, next), listed(2).map { it.uri }.toSet())
        eventually("told") { notices.toList() == listOf("#${R.plurals.error_files_lost}") }
        assertEquals(1, access.asked.get())
        gate.countDown()
        collecting.cancel()
    }

    @Test
    fun filesBeforeAHangingOneAreListedAtOnce() = runBlocking {
        val patient = FileSelection(access, scope, patience = 60.seconds)
        access.hanging["cloud"] = CountDownLatch(1)
        val good = access.file("good.bin", 1)
        patient.addPicked(listOf(good, FakeUri("x.bin", authority = "cloud")))
        eventually("listed") { patient.files.value.map { it.uri } == listOf(good) }
    }

    @Test
    fun unknownSizeOfAPickIsCountedAfterItIsListed() = runBlocking {
        val uri = access.file("a.bin", 1, 2, 3).also { access.sizeless += it }
        val gate = CountDownLatch(1).also { access.gates[uri] = it }
        selection.addPicked(listOf(uri))
        assertEquals(-1L, listed(1).single().size)
        gate.countDown()
        eventually("counted") { selection.files.value.single().size == 3L }
    }

    @Test
    fun aDropsAccessEndsWithTheLastFileThatNeedsIt() = runBlocking {
        val (a, b) = listOf(access.file("a.bin", 1), access.file("b.bin", 2)).onEach { access.temporary += it }
        val ended = AtomicInteger()
        selection.addDropped(listOf(a, b), ours = false) { ended.incrementAndGet() }
        val files = listed(2)
        eventually("copied") { copied().size == 2 }
        selection.remove(files[0])
        delay(50.milliseconds)
        assertEquals(0, ended.get())
        files[1].source.retain() // a send
        selection.remove(files[1])
        delay(50.milliseconds)
        assertEquals(0, ended.get())
        files[1].source.release()
        eventually("ended") { ended.get() == 1 && copied().isEmpty() }
    }

    @Test
    fun aDropWithNothingReadableEndsItsAccessAtOnce() = runBlocking {
        val ended = AtomicInteger()
        selection.addDropped(listOf(FakeUri("gone.bin")), ours = false) { ended.incrementAndGet() }
        eventually("ended") { ended.get() == 1 }
        assertTrue(selection.files.value.isEmpty())
    }

    @Test
    fun aDropOnADeviceIsSentWithoutBeingChosen() = runBlocking {
        val uri = access.file("a.bin", 1, 2, 3).also { access.temporary += it }
        val ended = AtomicInteger()
        val sending = MutableStateFlow<PickedFile?>(null)
        selection.sendDropped(listOf(uri), ours = false, { ended.incrementAndGet() }) { files -> sending.value = files.single().also { it.source.retain() } }
        val file = withTimeout(5_000.milliseconds) { sending.first { it != null }!! }
        eventually("copied") { copied().size == 1 }
        access.denied += uri // the activity is gone
        assertContentEquals(byteArrayOf(1, 2, 3), file.read())
        assertTrue(selection.files.value.isEmpty())
        assertEquals(0, ended.get())
        file.source.release()
        eventually("ended") { ended.get() == 1 && copied().isEmpty() }
    }

    @Test
    fun aBusyDeviceLeavesNothingBehind() = runBlocking {
        val uri = access.file("a.bin", 1).also { access.temporary += it }
        val ended = AtomicInteger()
        selection.sendDropped(listOf(uri), ours = false, { ended.incrementAndGet() }) { }
        eventually("ended") { ended.get() == 1 }
        assertTrue(copied().isEmpty())
    }

    @Test
    fun aReceivedFileIsNeitherCopiedNorPersisted() = runBlocking {
        val uri = access.file("a.bin", 1)
        selection.addDropped(listOf(uri), ours = true) { }
        assertContentEquals(byteArrayOf(1), listed(1).single().read())
        assertTrue(copied().isEmpty() && access.persisted.isEmpty())
    }
}
