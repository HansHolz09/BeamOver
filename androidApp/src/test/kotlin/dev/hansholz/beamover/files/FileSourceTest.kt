package dev.hansholz.beamover.files

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files as NioFiles
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class FileSourceTest {
    private val dir = NioFiles.createTempDirectory("beamover-source").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private class Provider(var content: ByteArray, val tellsSize: Boolean = true) {
        var granted = true
        var opens = 0
        var open = 0
        var mostOpen = 0

        @Synchronized fun open(): OpenedFile {
            if (!granted) throw SecurityException("Permission Denial: opening provider")
            opens++
            open++
            mostOpen = maxOf(mostOpen, open)
            val stream = object : ByteArrayInputStream(content) {
                var closed = false
                override fun close() {
                    if (!closed) synchronized(this@Provider) { open-- }
                    closed = true
                }
            }
            return OpenedFile(stream, if (tellsSize) content.size.toLong() else null)
        }
    }

    private fun copyOf(bytes: ByteArray) = File(dir, "copy.bin").apply { writeBytes(bytes) }

    private suspend fun FileSource.read(): ByteArray = open().use { it.stream.readBytes() }

    @Test
    fun sharedFileIsReadFromTheOriginalUntilTheCopyIsReady() = runBlocking {
        val provider = Provider(byteArrayOf(1, 2, 3))
        val source = FileSource(provider::open, copyExpected = true)
        assertContentEquals(byteArrayOf(1, 2, 3), source.read(), "at once, without waiting for the copy")
        assertTrue(source.copied(copyOf(byteArrayOf(1, 2, 3))))
        val opens = provider.opens
        assertContentEquals(byteArrayOf(1, 2, 3), source.read())
        assertEquals(opens, provider.opens, "the copy is read once it is complete")
    }

    @Test
    fun lostGrantWaitsForTheCopyUnderWay() = runBlocking<Unit> {
        val provider = Provider(byteArrayOf(1, 2, 3))
        val source = FileSource(provider::open, copyExpected = true)
        provider.granted = false
        val reading = async(start = CoroutineStart.UNDISPATCHED) { source.read() }
        assertFalse(reading.isCompleted)
        source.copied(copyOf(byteArrayOf(1, 2, 3)))
        assertContentEquals(byteArrayOf(1, 2, 3), withTimeout(5_000.milliseconds) { reading.await() })
    }

    @Test
    fun lostGrantWithoutACopyIsLost() = runBlocking<Unit> {
        val provider = Provider(byteArrayOf(1)).apply { granted = false }
        val source = FileSource(provider::open, copyExpected = true)
        source.notCopied()
        assertFailsWith<SecurityException> { source.open() }
        assertFalse(source.isReadable())
    }

    @Test
    fun clearedCacheFallsBackToTheOriginal() = runBlocking {
        val source = FileSource(Provider(byteArrayOf(4, 5))::open, copyExpected = true)
        val copy = copyOf(byteArrayOf(4, 5))
        source.copied(copy)
        copy.delete()
        assertContentEquals(byteArrayOf(4, 5), source.read())
    }

    @Test
    fun unknownSizeComesFromTheCopyOrIsCounted() = runBlocking {
        val shared = FileSource(Provider(ByteArray(10), tellsSize = false)::open, copyExpected = true)
        val opening = async(start = CoroutineStart.UNDISPATCHED) { shared.open() }
        assertFalse(opening.isCompleted, "the size is not known before the copy is")
        shared.copied(copyOf(ByteArray(10)))
        assertEquals(10L, opening.await().use { it.size })

        val provider = Provider(ByteArray(700_000), tellsSize = false)
        val picked = FileSource(provider::open)
        assertEquals(700_000L, picked.open().use { it.size })
        assertEquals(0, provider.open)
        // A stated size is taken as is: the file need not be read twice.
        val stated = Provider(ByteArray(10), tellsSize = false)
        assertEquals(10L, FileSource(stated::open, statedSize = 10).open().use { it.size })
        assertEquals(1, stated.opens)
    }

    @Test
    fun sizeOfTheOpenFileBeatsTheStatedOne() = runBlocking {
        assertEquals(3L, FileSource(Provider(byteArrayOf(1, 2, 3))::open, statedSize = 0).open().use { it.size })
    }

    @Test
    fun copyBeatsAWronglyStatedSize() = runBlocking {
        val shared = FileSource(Provider(ByteArray(12), tellsSize = false)::open, statedSize = 10, copyExpected = true)
        val opening = async(start = CoroutineStart.UNDISPATCHED) { shared.open() }
        assertFalse(opening.isCompleted, "the claim is not trusted while the copy can tell")
        shared.copied(copyOf(ByteArray(12)))
        assertEquals(12L, opening.await().use { it.size })
    }

    @Test
    fun pipeOfAnotherSizeThanStatedIsNeverCutOffSilently() = runBlocking {
        for (stated in listOf(1L, 10L, 14L)) {
            val picked = FileSource(Provider(ByteArray(12), tellsSize = false)::open, statedSize = stated)
            val entries = listOf(OutgoingFiles.Entry("a", null, picked::open))
            assertFailsWith<IOException> { OutgoingFiles(entries).use { it.check().single().open().readBytes() } }
            assertEquals(12, OutgoingFiles(entries).use { it.check().single().open().readBytes().size })
        }
    }

    @Test
    fun cancellingDoesNotWaitForAProviderThatBlocks() = runBlocking {
        val unblock = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val begun = java.util.concurrent.CountDownLatch(1)
        val entry = OutgoingFiles.Entry("cloud", null) {
            begun.countDown()
            unblock.await()
            OpenedFile(object : ByteArrayInputStream(ByteArray(3)) { override fun close() = closed.countDown() }, 3)
        }
        val check = async(kotlinx.coroutines.Dispatchers.IO) { OutgoingFiles(listOf(entry)).check() }
        begun.await()
        withTimeout(2_000.milliseconds) { check.cancel(); check.join() }
        unblock.countDown()
        assertTrue(closed.await(2, java.util.concurrent.TimeUnit.SECONDS), "a file that opens too late is closed")
    }

    @Test
    fun dateOfTheOriginalSurvivesTheCopy() = runBlocking {
        val source = FileSource({ OpenedFile(byteArrayOf(1).inputStream(), 1, modified = 1_000) }, copyExpected = true)
        assertEquals(1_000L, source.open().use { it.modified })
        source.copied(copyOf(byteArrayOf(1)), 1_000)
        assertEquals(1_000L, source.open().use { it.modified }, "not the time of the copy")
        OutgoingFiles(listOf(OutgoingFiles.Entry("a", null, source::open))).use { assertEquals(1_000L, it.check().single().modified) }
        val undated = FileSource(Provider(byteArrayOf(1))::open, copyExpected = true)
        undated.copied(copyOf(byteArrayOf(1)))
        assertEquals(null, undated.open().use { it.modified }, "unknown stays unknown")
    }

    @Test
    fun copyOutlivesTheComposerWhileASendReadsIt() = runBlocking {
        var freed = 0
        val source = FileSource(Provider(byteArrayOf(1))::open, copyExpected = true) { freed++ }
        assertTrue(source.retain())
        assertTrue(source.retain())
        source.release()
        assertTrue(source.inUse)
        assertTrue(source.copied(copyOf(byteArrayOf(1))), "still wanted: the send may need it")
        source.release()
        assertEquals(0, freed)
        assertContentEquals(byteArrayOf(1), source.read())
        source.release()
        assertEquals(1, freed)
        assertFalse(source.retain(), "given up for good")
    }

    @Test
    fun copyOfARemovedFileIsNotKept() {
        var freed = 0
        val source = FileSource(Provider(byteArrayOf(1))::open, copyExpected = true) { freed++ }
        source.release()
        assertFalse(source.inUse)
        assertFalse(source.copied(copyOf(byteArrayOf(1))), "the caller deletes it")
        assertEquals(1, freed)
    }

    private fun entry(name: String, provider: Provider) = OutgoingFiles.Entry(name, null, FileSource(provider::open)::open)

    @Test
    fun checkNamesEveryUnreadableFileAndLeavesNothingOpen() = runBlocking {
        val good = Provider(byteArrayOf(1))
        val failing = OutgoingFiles.Entry("broken.bin", null) {
            OpenedFile(object : InputStream() { override fun read(): Int = throw IOException("EIO") }, 5)
        }
        val gone = OutgoingFiles.Entry("gone.bin", null) { throw FileNotFoundException("ENOENT") }
        val error = assertFailsWith<FileLostException> {
            OutgoingFiles(listOf(entry("good.bin", good), failing, gone)).use { it.check() }
        }
        assertEquals(listOf("broken.bin", "gone.bin"), error.fileNames)
        assertEquals(0, good.open)
    }

    @Test
    fun checkedFilesStayOpenSoALostGrantDoesNoHarm() = runBlocking {
        val provider = Provider(byteArrayOf(1, 2, 3))
        OutgoingFiles(listOf(entry("a.bin", provider))).use { files ->
            val checked = files.check().single()
            assertEquals(3L, checked.size)
            provider.granted = false
            assertContentEquals(byteArrayOf(1, 2, 3), checked.open().use { it.readBytes() })
        }
        assertEquals(0, provider.open)
    }

    @Test
    fun aFileIsReadFromTheMiddle() = runBlocking {
        val bytes = ByteArray(200_000) { (it * 7).toByte() }
        for (pipe in listOf(false, true)) {
            val entry = OutgoingFiles.Entry("a.bin", null) { OpenedFile(ByteArrayInputStream(bytes), bytes.size.toLong(), pipe) }
            OutgoingFiles(listOf(entry)).use { files ->
                files.check().single().open().use { stream ->
                    var left = 150_001L
                    while (left > 0) left -= stream.skip(left)
                    assertContentEquals(bytes.copyOfRange(150_001, 200_000), stream.readBytes(), "pipe=$pipe")
                }
            }
        }
    }

    @Test
    fun anotherAttemptLeavesNothingOfTheFirstOpen() = runBlocking {
        val provider = Provider(byteArrayOf(1, 2, 3))
        OutgoingFiles(List(10) { entry("$it.bin", provider) }).use { files ->
            files.check()[0].open().use { it.read() }
            assertEquals(9, provider.open)
            val again = files.check()
            assertEquals(10, provider.open)
            assertContentEquals(byteArrayOf(1, 2, 3), again[0].open().use { it.readBytes() })
        }
        assertEquals(0, provider.open)
    }

    @Test
    fun manyFilesAreClosedAgainAndComparedBeforeTheirTurn() = runBlocking {
        val provider = Provider(byteArrayOf(1, 2, 3))
        OutgoingFiles(List(50) { entry("$it.bin", provider) }, maxOpen = 4).use { files ->
            val checked = files.check()
            assertTrue(provider.mostOpen in 5..10, "the limit, and the six being checked: ${provider.mostOpen}")
            assertEquals(4, provider.open)
            assertContentEquals(byteArrayOf(1, 2, 3), checked[40].open().use { it.readBytes() })
            provider.content = byteArrayOf(1, 2)
            assertFailsWith<FileChangedException> { checked[41].open() }
            provider.granted = false
            assertEquals(listOf("42.bin"), assertFailsWith<FileLostException> { checked[42].open() }.fileNames)
            provider.granted = true
            provider.content = byteArrayOf(1, 2, 3)
            repeat(2) { assertContentEquals(byteArrayOf(1, 2, 3), checked[0].open().use { it.readBytes() }) }
        }
        assertEquals(0, provider.open)
    }

    @Test
    fun onlyOnePipeStaysOpen() = runBlocking {
        val pipes = Provider(ByteArray(8), tellsSize = false)
        val entries = List(30) { i -> OutgoingFiles.Entry("$i", null, FileSource(pipes::open, statedSize = 8)::open) }
        OutgoingFiles(entries).use { files ->
            val checked = files.check()
            assertEquals(1, pipes.open)
            checked.forEach { file -> assertEquals(8, file.open().use { it.readBytes() }.size) }
        }
        assertEquals(0, pipes.open)
    }

    @Test
    fun earlyEndIsTheFilesFault() = runBlocking<Unit> {
        val source = OutgoingFiles.Entry("short.bin", null) { OpenedFile(byteArrayOf(1, 2).inputStream(), 10) }
        OutgoingFiles(listOf(source)).use { files ->
            val stream = files.check().single().open()
            assertFailsWith<FileChangedException> { stream.readBytes() }
        }
    }
}
