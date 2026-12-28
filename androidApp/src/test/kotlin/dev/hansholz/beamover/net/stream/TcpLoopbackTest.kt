package dev.hansholz.beamover.net.stream

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.Ids
import dev.hansholz.beamover.core.StreamWire
import dev.hansholz.beamover.crypto.AbortedStreamException
import dev.hansholz.beamover.crypto.RecordFormat
import dev.hansholz.beamover.crypto.StreamKeys
import dev.hansholz.beamover.files.FileChangedException
import dev.hansholz.beamover.files.FileLostException
import dev.hansholz.beamover.net.monotonicMillis
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class TcpLoopbackTest {
    private class MemorySink(private val commitMs: Long = 0) : FileSink {
        val files = ConcurrentHashMap<String, ByteArrayOutputStream>()
        val discarded = AtomicInteger()
        private val open = AtomicInteger()
        val mostOpen = AtomicInteger()
        override fun begin(meta: FileMeta, index: Int): FileSink.Target {
            mostOpen.accumulateAndGet(open.incrementAndGet(), ::maxOf)
            return object : FileSink.Target {
                override val output = ByteArrayOutputStream()
                override fun commit(): String {
                    Thread.sleep(commitMs)
                    files[meta.name] = output
                    open.decrementAndGet()
                    return "mem:${meta.name}"
                }
                override fun discard() { open.decrementAndGet(); discarded.incrementAndGet() }
            }
        }
        fun assertNothingLeft() = assertEquals(0, open.get())
    }

    private val keys = StreamKeys(Ids.streamKey())

    /** Ignores interrupts, like a cloud provider without network. */
    private class Hung : InputStream() {
        val closed = CountDownLatch(1)
        override fun read(): Int { while (true) try { closed.await(); throw IOException("closed") } catch (_: InterruptedException) {} }
        override fun read(b: ByteArray, off: Int, len: Int): Int = read()
        override fun close() = closed.countDown()
    }

    @Test fun filesArriveIntactThroughTheReaderWriterPipe() = runBlocking {
        val contents = listOf(
            FileMeta("empty.txt", 0) to ByteArray(0),
            FileMeta("small.bin", 1000) to Random.nextBytes(1000),
            // Several pipe buffers, not a multiple of the chunk size.
            FileMeta("large.bin", 5_300_001) to Random.nextBytes(5_300_001),
        )
        val server = Tcp.listen()
        val sink = MemorySink()
        withTimeout(30_000.milliseconds) {
            val receiver = async {
                Tcp.connect(listOf("127.0.0.1"), server.localPort, keys, 10_000).use { pull(it, sink) }
            }
            accept(server).use { conduit ->
                pushFiles(conduit, contents.map { (meta, bytes) -> OutgoingFile(meta) { bytes.inputStream() } }) { _, _ -> }
            }
            val saved = receiver.await()
            assertEquals(contents.map { "mem:${it.first.name}" }, saved.map { it.second })
        }
        server.close()
        for ((meta, bytes) in contents) assertContentEquals(bytes, sink.files.getValue(meta.name).toByteArray(), meta.name)
        assertEquals(0, sink.discarded.get())
    }

    private suspend fun accept(server: ServerSocket, timeoutMs: Long = 10_000): Conduit {
        val deadline = monotonicMillis() + timeoutMs
        return Tcp.accept(server, keys) { deadline }
    }

    /** [wire] gets to see and change what the sender's socket sends after the handshake. */
    private suspend fun connected(wire: ((OutputStream, Socket) -> OutputStream)? = null, block: suspend (sender: Conduit, receiver: Conduit) -> Unit) {
        Tcp.listen().use { server ->
            withTimeout(20_000.milliseconds) {
                coroutineScope {
                    val receiver = async { Tcp.connect(listOf("127.0.0.1"), server.localPort, keys, 10_000) }
                    val sending = if (wire == null) accept(server) else withContext(Dispatchers.IO) {
                        val socket = server.accept()
                        val records = StreamHandshake.accepting(keys, socket.getInputStream(), socket.getOutputStream())
                        Conduit(
                            socket.getInputStream(), wire(socket.getOutputStream(), socket), records,
                            StreamWire.BUFFER_SIZE, RecordFormat.MAX_PLAIN, socket,
                        ) { socket.soTimeout = it }
                    }
                    sending.use { sender -> receiver.await().use { block(sender, it) } }
                }
            }
        }
    }

    /** As MediaStore does: "Failed to build unique file". */
    @Test fun senderLearnsThatTheReceiverCouldNotSave() = runBlocking {
        val discarded = AtomicInteger()
        val sink = object : FileSink {
            override fun begin(meta: FileMeta, index: Int) = object : FileSink.Target {
                override val output = ByteArrayOutputStream()
                override fun commit(): String = throw IllegalStateException("Failed to build unique file")
                override fun discard() { discarded.incrementAndGet() }
            }
        }
        connected { sender, receiver ->
            coroutineScope {
                val pulling = async { runCatching { pull(receiver, sink) } }
                val sent = runCatching {
                    pushFiles(sender, listOf(OutgoingFile(FileMeta("a.apk", 3)) { byteArrayOf(1, 2, 3).inputStream() })) { _, _ -> }
                }
                assertEquals(FailureCode.NOT_SAVED, assertIs<CodedException>(sent.exceptionOrNull()).code)
                assertEquals(FailureCode.NOT_SAVED, assertIs<CodedException>(pulling.await().exceptionOrNull()).code)
            }
        }
        assertEquals(1, discarded.get())
    }

    @Test fun theSenderHearsInTheMiddleOfAFileThatTheStorageIsFull() = runBlocking {
        val full = BottomlessSink(space = 8_000_000)
        connected { sender, receiver ->
            coroutineScope {
                val pulling = async { runCatching { receiver.use { pull(it, full) } } }
                val sent = runCatching { pushFiles(sender, listOf(OutgoingFile(FileMeta("film.mov", 1L shl 40)) { Endless() })) { _, _ -> } }
                assertEquals(FailureCode.NO_SPACE, assertIs<CodedException>(sent.exceptionOrNull()).code)
                assertEquals(FailureCode.NO_SPACE, assertIs<CodedException>(pulling.await().exceptionOrNull()).code)
                assertTrue(sender.isPeerTold)
            }
        }
    }

    @Test fun aCancelEndsAWriteNobodyReads() = runBlocking {
        connected { sender, _ ->
            coroutineScope {
                val pushing = launch { pushFiles(sender, listOf(OutgoingFile(FileMeta("film.mov", 1L shl 40)) { Endless() })) { _, _ -> } }
                delay(500.milliseconds)
                val took = measureTimeMillis { pushing.cancelAndJoin() }
                assertTrue(took < 5_000, "$took ms")
                // So the receiver has to be told over a control link.
                assertFalse(sender.isPeerTold)
            }
        }
    }

    private fun random(name: String, size: Int) = FileMeta(name, size.toLong()) to Random.nextBytes(size)

    private fun outgoing(contents: List<Pair<FileMeta, ByteArray>>) = contents.map { (meta, bytes) -> OutgoingFile(meta) { bytes.inputStream() } }

    @Test fun manySmallFilesAreSavedSideBySideAndKeepTheirOrder() = runBlocking {
        val contents = List(200) { i -> if (i % 70 == 5) random("$i.mov", 3_000_000 + i) else random("$i.jpg", Random.nextInt(20_000)) }
        val sink = MemorySink(commitMs = 5)
        connected { sender, receiver ->
            coroutineScope {
                val saved = async { pull(receiver, sink) }
                var last = 0L
                pushFiles(sender, outgoing(contents)) { done, _ -> assertTrue(done >= last); last = done }
                sender.close()
                assertEquals(contents.sumOf { it.first.size }, last, "the manifest does not count")
                assertEquals(contents.map { it.first to "mem:${it.first.name}" }, saved.await())
            }
        }
        for ((meta, bytes) in contents) assertContentEquals(bytes, sink.files.getValue(meta.name).toByteArray(), meta.name)
        assertTrue(sink.mostOpen.get() in 2..5, "${sink.mostOpen}")
        sink.assertNothingLeft()
    }

    @Test fun connectionThatDiesInALargeFileDeletesIt() = runBlocking {
        val sink = MemorySink(commitMs = 20)
        val contents = List(20) { random("$it.jpg", 1000) } + random("film.mov", 6_000_000) + random("after.jpg", 10)
        connected { sender, receiver ->
            coroutineScope {
                val pulling = async { runCatching { pull(receiver, sink) } }
                val cut = outgoing(contents).mapIndexed { i, file -> if (i == 20) OutgoingFile(file.meta) { ByteArray(4_000_000).inputStream() } else file }
                assertFailsWith<FileChangedException> { pushFiles(sender, cut) { _, _ -> } }
                sender.close()
                assertIs<IOException>(pulling.await().exceptionOrNull())
            }
        }
        assertEquals(contents.take(20).map { it.first.name }.toSet(), sink.files.keys.toSet(), "what had arrived is kept")
        assertEquals(1, sink.discarded.get())
        sink.assertNothingLeft()
    }

    @Test fun cancelledReceiveLeavesNothingUnfinished() = runBlocking {
        val sink = MemorySink(commitMs = 30)
        val contents = List(30) { random("$it.jpg", 1000) } + random("film.mov", 6_000_000)
        connected { sender, receiver ->
            coroutineScope {
                val pulling = launch { pull(receiver, sink) }
                val hung = OutgoingFile(contents.last().first) { SequenceInputStream(contents.last().second.copyOf(4_000_000).inputStream(), Hung()) }
                val pushing = launch { runCatching { pushFiles(sender, outgoing(contents.dropLast(1)) + hung) { _, _ -> } } }
                delay(100.milliseconds) // the film is under way, and small files are still being saved
                pulling.cancelAndJoin()
                pushing.cancelAndJoin()
            }
        }
        assertFalse(sink.files.containsKey("film.mov"))
        sink.assertNothingLeft()
    }

    @Test fun cancelDoesNotWaitForASourceThatHangs() = runBlocking {
        val hung = Hung()
        connected { sender, receiver ->
            coroutineScope {
                val pulling = async { runCatching { receiver.use { pull(it, MemorySink()) } } }
                val pushing = launch { pushFiles(sender, listOf(OutgoingFile(FileMeta("a.txt", 3)) { byteArrayOf(1, 2, 3).inputStream() }, OutgoingFile(FileMeta("cloud.bin", 50)) { hung })) { _, _ -> } }
                delay(300.milliseconds)
                val took = measureTimeMillis { pushing.cancelAndJoin() }
                assertTrue(took < 1_000, "$took ms")
                assertIs<IOException>(pulling.await().exceptionOrNull())
            }
        }
        assertTrue(hung.closed.await(5, TimeUnit.SECONDS), "the blocked read gets its file closed")
    }

    @Test fun silentSourceIsTheFilesFault() = runBlocking {
        val files = listOf(ReadAhead.Source("ok.txt", 2) { byteArrayOf(8, 9).inputStream() }, ReadAhead.Source("cloud.bin", 5) { Hung() })
        ReadAhead(byteArrayOf(7), files, 1024).use { bytes ->
            val got = ByteArrayOutputStream()
            val error = assertFailsWith<FileLostException> { bytes.forEach(700, {}) { b, n -> got.write(b, 0, n) } }
            assertEquals(listOf("cloud.bin"), error.fileNames)
            assertContentEquals(byteArrayOf(7, 8, 9), got.toByteArray())
        }
    }

    @Test fun strangerWhoSaysNothingDoesNotKeepThePeerOut() = runBlocking {
        Tcp.listen().use { server ->
            Socket("127.0.0.1", server.localPort).use {
                withTimeout(10_000.milliseconds) {
                    val peer = async { Tcp.connect(listOf("127.0.0.1"), server.localPort, keys, 6_000) }
                    accept(server).close()
                    peer.await().close()
                }
            }
        }
    }

    @Test fun strangersAndReplaysDoNotKeepThePeerOut() = runBlocking {
        Tcp.listen().use { server ->
            val strangers = CopyOnWriteArrayList<Socket>()
            fun stranger(vararg says: ByteArray) = Socket("127.0.0.1", server.localPort).also { socket ->
                strangers += socket
                says.forEach(socket.getOutputStream()::write)
            }
            try {
                withTimeout(10_000.milliseconds) {
                    // As if picked up from an earlier connection of the same session.
                    val replayed = keys.client().hello
                    stranger()
                    stranger(StreamKeys(Ids.streamKey()).client().hello)
                    stranger("GET / HTTP/1.1\r\n".encodeToByteArray().copyOf(StreamKeys.HELLO_SIZE))
                    val replay = stranger(replayed)
                    val accepting = async { accept(server) }
                    withContext(Dispatchers.IO) {
                        val reply = ByteArray(StreamKeys.REPLY_SIZE).also { DataInputStream(replay.getInputStream()).readFully(it) }
                        assertNull(StreamKeys(Ids.streamKey()).client().finish(reply))
                        replay.getOutputStream().write(ByteArray(StreamKeys.CONFIRMATION_SIZE))
                    }
                    val took = measureTimeMillis {
                        val peer = async { Tcp.connect(listOf("127.0.0.1"), server.localPort, keys, 6_000) }
                        val (receiver, sender) = accepting.await() to peer.await()
                        sender.output.apply { write(byteArrayOf(42)); flush() }
                        assertEquals(42, receiver.input.read(), "the peer itself was accepted")
                        receiver.close(); sender.close()
                    }
                    assertTrue(took < 1_500, "nobody waits for the strangers: $took ms")
                }
            } finally {
                strangers.forEach(Socket::close)
            }
        }
    }

    @Test fun whoDoesNotKnowTheKeyNeverGetsThrough() = runBlocking<Unit> {
        Tcp.listen().use { server ->
            withTimeout(15_000.milliseconds) {
                val accepting = async { runCatching { accept(server, timeoutMs = 1_500) } }
                assertFailsWith<IOException> { Tcp.connect(listOf("127.0.0.1"), server.localPort, StreamKeys(Ids.streamKey()), 1_000) }
                assertIs<IOException>(accepting.await().exceptionOrNull())
            }
        }
    }

    @Test fun aPeerInTheMiddleOfItsHandshakeAtTheDeadlineIsStillTaken() = runBlocking {
        Tcp.listen().use { server ->
            withTimeout(10_000.milliseconds) {
                val accepting = async { accept(server, timeoutMs = 400) }
                withContext(Dispatchers.IO) {
                    Socket("127.0.0.1", server.localPort).use { socket ->
                        val client = keys.client()
                        socket.getOutputStream().write(client.hello)
                        val reply = ByteArray(StreamKeys.REPLY_SIZE).also { DataInputStream(socket.getInputStream()).readFully(it) }
                        delay(1_000.milliseconds)
                        socket.getOutputStream().write(checkNotNull(client.finish(reply)).confirmation)
                        accepting.await().close()
                    }
                }
            }
        }
    }

    /** Both sides must take the same of several connections that come up at once. */
    @Test fun ofSeveralConnectionsBothSidesTakeTheSame() = runBlocking {
        repeat(30) { round ->
            Tcp.listen().use { server ->
                withTimeout(10_000.milliseconds) {
                    val connecting = async { Tcp.connect(listOf("127.0.0.1", "localhost", "0.0.0.0"), server.localPort, keys, 6_000) }
                    accept(server).use { sender ->
                        connecting.await().use { receiver ->
                            sender.output.apply { write(round); flush() }
                            assertEquals(round, receiver.input.read())
                        }
                    }
                }
            }
        }
    }

    @Test fun aTamperedRecordEndsTheConnectionAndNothingOfItIsKept() = runBlocking {
        val sink = MemorySink()
        val contents = listOf(random("whole.bin", 500_000), random("film.mov", 6_000_000))
        val flipping = { out: OutputStream, _: Socket ->
            var at = 0L
            object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))
                override fun write(b: ByteArray, off: Int, len: Int) {
                    val bytes = b.copyOfRange(off, off + len)
                    val target = 3_000_000 - at
                    if (target in 0 until len) bytes[target.toInt()] = (bytes[target.toInt()].toInt() xor 1).toByte()
                    at += len
                    out.write(bytes)
                }
            }
        }
        val partial = PartialReceive(sink)
        connected(flipping) { sender, receiver ->
            coroutineScope {
                val pulling = async { runCatching { receiver.use { pullFiles(it, partial, resumed = false, onManifest = {}, onProgress = { _, _ -> }) } } }
                assertFailsWith<IOException> { pushFiles(sender, outgoing(contents)) { _, _ -> } }
                assertEquals(FailureCode.CONNECTION_LOST, assertIs<CodedException>(pulling.await().exceptionOrNull()).code)
            }
        }
        assertEquals(setOf("whole.bin"), sink.files.keys.toSet())
        // Going on is safe: only verified records count.
        val (index, offset) = partial.point()
        assertEquals(1, index)
        assertTrue(offset in 1..2_500_000, "$offset")
        assertTrue(attempt(contents, partial, resumed = true, breakAfter = null))
        assertContentEquals(contents[1].second, sink.files.getValue("film.mov").toByteArray())
    }

    @Test fun aSenderThatGivesUpIsNotTakenForABrokenConnection() = runBlocking {
        val sink = MemorySink()
        connected { sender, receiver ->
            coroutineScope {
                val pulling = async { runCatching { receiver.use { pull(it, sink) } } }
                val hung = OutgoingFile(FileMeta("film.mov", 6_000_000)) { SequenceInputStream(ByteArray(4_000_000).inputStream(), Hung()) }
                val pushing = launch { pushFiles(sender, listOf(hung)) { _, _ -> } }
                delay(200.milliseconds)
                pushing.cancelAndJoin()
                assertTrue(sender.isPeerTold)
                assertIs<SenderGaveUpException>(pulling.await().exceptionOrNull())
            }
        }
        assertTrue(sink.files.isEmpty())
        sink.assertNothingLeft()
    }

    @Test fun theSenderHearsThatTheReceiverCancelled() = runBlocking {
        connected { sender, receiver ->
            coroutineScope {
                val pulling = launch { pull(receiver, BottomlessSink()) }
                val pushing = async { runCatching { pushFiles(sender, listOf(OutgoingFile(FileMeta("film.mov", 1L shl 40)) { Endless() })) { _, _ -> } } }
                delay(200.milliseconds)
                pulling.cancelAndJoin()
                assertEquals(FailureCode.CANCELLED_BY_RECEIVER, assertIs<CodedException>(pushing.await().exceptionOrNull()).code)
            }
        }
    }

    /** Keeps nothing, and is full after [space] bytes. */
    private class BottomlessSink(private val space: Long = Long.MAX_VALUE) : FileSink {
        override fun begin(meta: FileMeta, index: Int) = object : FileSink.Target {
            private var left = space
            override val output = object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))
                override fun write(b: ByteArray, off: Int, len: Int) {
                    left -= len
                    if (left < 0) throw CodedException(FailureCode.NO_SPACE)
                }
            }
            override fun commit(): String = error("incomplete")
            override fun discard() = Unit
        }
    }

    private class Endless : InputStream() {
        override fun read() = 0
        override fun read(b: ByteArray, off: Int, len: Int) = len
    }

    @Test fun unreadableFileAnnouncesNothing() = runBlocking {
        connected { sender, receiver ->
            assertFailsWith<FileLostException> {
                pushFiles(sender, listOf(OutgoingFile(FileMeta("a.bin", 5)) { throw FileLostException("a.bin") })) { _, _ -> }
            }
            receiver.setReadTimeout(5_000)
            assertFailsWith<AbortedStreamException>("not even the manifest") { receiver.input.read() }
        }
    }

    @Test fun connectionThatDiesInAFileKeepsOnlyCompleteOnes() = runBlocking {
        val sink = MemorySink()
        connected { sender, receiver ->
            coroutineScope {
                val pulling = async { runCatching { pull(receiver, sink) } }
                assertFailsWith<FileChangedException> {
                    pushFiles(sender, listOf(
                        OutgoingFile(FileMeta("whole.bin", 3)) { byteArrayOf(1, 2, 3).inputStream() },
                        OutgoingFile(FileMeta("cut.bin", 5)) { ByteArray(0).inputStream() },
                    )) { _, _ -> }
                }
                sender.close()
                assertIs<IOException>(pulling.await().exceptionOrNull())
            }
        }
        assertEquals(listOf("whole.bin"), sink.files.keys.toList())
        sink.assertNothingLeft()
    }

    private fun breakingAfter(bytes: Int) = { out: OutputStream, socket: Socket ->
        var left = bytes
        object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) {
                val n = minOf(len, left)
                out.write(b, off, n)
                left -= n
                if (left == 0) { out.flush(); socket.close(); throw SocketException("broken pipe") }
            }
        }
    }

    private suspend fun attempt(contents: List<Pair<FileMeta, ByteArray>>, partial: PartialReceive, resumed: Boolean, breakAfter: Int?): Boolean {
        var ok = false
        connected(breakAfter?.let(::breakingAfter)) { sender, receiver ->
            coroutineScope {
                val pulling = async { runCatching { pullFiles(receiver, partial, resumed, onManifest = {}, onProgress = { _, _ -> }) } }
                val pushed = runCatching { pushFiles(sender, outgoing(contents), resumed) { _, _ -> } }
                ok = pushed.isSuccess
                val error = pulling.await().exceptionOrNull()
                if (ok) assertEquals(null, error)
                else for (e in listOf(pushed.exceptionOrNull(), error)) assertEquals(FailureCode.CONNECTION_LOST, assertIs<CodedException>(e).code)
            }
        }
        return ok
    }

    @Test fun aBrokenTransferGoesOnWhereItStopped() = runBlocking {
        val contents = List(12) { i -> if (i % 4 == 1) random("$i.mov", 6_000_000 + i) else random("$i.jpg", 40_000 + i) } + random("empty", 0)
        val total = contents.sumOf { it.second.size }
        val sink = MemorySink()
        val partial = PartialReceive(sink)
        assertFalse(attempt(contents, partial, resumed = false, breakAfter = 3_500_000))
        val (index, offset) = partial.point()
        assertEquals(1, index)
        assertTrue(offset > 1_000_000, "kept $offset bytes of the large file")
        assertEquals(0, sink.discarded.get())
        assertFalse(attempt(contents, partial, resumed = true, breakAfter = 6_000_000))
        assertTrue(partial.point().first > 1)
        // Less than everything goes out: what is there does not come again.
        assertTrue(total > 18_000_000)
        assertTrue(attempt(contents, partial, resumed = true, breakAfter = total - 6_000_000))
        assertTrue(partial.complete)
        for ((meta, bytes) in contents) assertContentEquals(bytes, sink.files.getValue(meta.name).toByteArray(), meta.name)
        assertEquals(contents.size, sink.files.size)
        assertEquals(0, sink.discarded.get())
        sink.assertNothingLeft()
        // The DONE got lost: asked again, the receiver confirms without a file byte.
        assertTrue(attempt(contents, partial, resumed = true, breakAfter = 50_000))
        partial.close()
        assertEquals(0, sink.discarded.get())
    }

    @Test fun anAbandonedTransferLeavesNoPartOfAFile() = runBlocking {
        val sink = MemorySink()
        val partial = PartialReceive(sink)
        val contents = listOf(random("a.txt", 10), random("b.mov", 5_000_000))
        assertFalse(attempt(contents, partial, resumed = false, breakAfter = 2_000_000))
        assertEquals(setOf("a.txt"), sink.files.keys.toSet())
        assertEquals(0, sink.discarded.get())
        partial.close()
        assertEquals(1, sink.discarded.get())
        sink.assertNothingLeft()
    }

    @Test fun aReceiverWithNothingLeftStartsOver() = runBlocking {
        val sink = MemorySink()
        val contents = listOf(random("b.mov", 2_000_000))
        assertTrue(attempt(contents, PartialReceive(sink), resumed = true, breakAfter = null))
        assertContentEquals(contents[0].second, sink.files.getValue("b.mov").toByteArray())
    }

    @Test fun aSourceThatHasToBeReadUpToTheBreakIsNotGivenUp() = runBlocking {
        val bytes = Random.nextBytes(60_000)
        // Like a cloud provider's pipe: nothing to jump to, every piece takes its time.
        val slow = object : java.io.ByteArrayInputStream(bytes) {
            override fun skip(n: Long): Long { Thread.sleep(200); return super.skip(minOf(n, 4_000)) }
        }
        val got = java.io.ByteArrayOutputStream()
        ReadAhead(byteArrayOf(7), listOf(ReadAhead.Source("cloud.bin", 20_000, from = 40_000) { slow }), 8_192).use { ahead ->
            ahead.forEach(limitMs = 700, onWait = {}) { buffer, n -> got.write(buffer, 0, n) } // 2 s until the first byte
        }
        assertContentEquals(byteArrayOf(7) + bytes.copyOfRange(40_000, 60_000), got.toByteArray())
    }
}

private suspend fun pull(conduit: Conduit, sink: FileSink) =
    PartialReceive(sink).use { pullFiles(conduit, it, resumed = false, onManifest = {}, onProgress = { _, _ -> }) }
