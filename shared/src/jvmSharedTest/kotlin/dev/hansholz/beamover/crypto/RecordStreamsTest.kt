package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.FailureCode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import kotlin.random.Random
import kotlin.test.*

class RecordStreamsTest {
    private val key = hex(CryptoVectors.Records.KEY)
    private fun reader(bytes: ByteArray) = RecordInputStream(ByteArrayInputStream(bytes), key)
    private fun write(maxPlain: Int = RecordFormat.MAX_PLAIN, vararg pieces: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        RecordOutputStream(out, key, maxPlain).use { records -> pieces.forEach { records.write(it) } }
        return out.toByteArray()
    }

    @Test fun matchesTheFixedVector() {
        val written = write(pieces = CryptoVectors.Records.PLAIN.map(::hex).toTypedArray())
        assertEquals(CryptoVectors.Records.FIRST + CryptoVectors.Records.SECOND, Hex.lower(written))
        assertEquals(CryptoVectors.Records.PLAIN.joinToString(""), Hex.lower(reader(written).readBytes()))
    }

    @Test fun longStreamsComeBack() {
        val data = Random(1).nextBytes(1_000_003)
        for (size in listOf(1_000, RecordFormat.BLUETOOTH_PLAIN, RecordFormat.MAX_PLAIN)) {
            val written = write(size, data)
            val records = (data.size + size - 1) / size
            assertEquals(data.size + records * (RecordFormat.HEADER_SIZE + RecordFormat.TAG_SIZE), written.size)
            assertContentEquals(data, reader(written).readBytes())
        }
        // A socket gives out what it has, and callers read as they like.
        val dribble = object : InputStream() {
            val inner = ByteArrayInputStream(write(pieces = arrayOf(data)))
            override fun read() = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int) = inner.read(b, off, minOf(len, 1 + len / 3))
        }
        val records = RecordInputStream(dribble, key)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(777)
        while (true) {
            if (out.size() % 5 == 0) records.read().let { if (it >= 0) out.write(it) }
            val n = records.read(buffer, 3, 700)
            if (n < 0) break
            out.write(buffer, 3, n)
        }
        assertContentEquals(data, out.toByteArray())
    }

    @Test fun nothingOfATamperedRecordComesOut() {
        val written = write(pieces = arrayOf("first".encodeToByteArray(), "second".encodeToByteArray()))
        val secondAt = RecordFormat.HEADER_SIZE + 5 + RecordFormat.TAG_SIZE
        for (i in written.indices) for (bit in listOf(0, 7)) {
            val records = reader(written.flipped(i, bit))
            val got = ByteArrayOutputStream()
            assertFailsWith<IOException>("byte $i") { while (true) got.write(records.read().also { check(it >= 0) { "a regular end" } }) }
            assertEquals(if (i < secondAt) "" else "first", got.toString(), "byte $i")
        }
    }

    @Test fun recordsKeepTheirOrderAndNumber() {
        val pieces = listOf("one", "two", "six").map { it.encodeToByteArray() }
        val written = write(pieces = pieces.toTypedArray())
        val size = written.size / 3
        val (one, two, six) = (0..2).map { written.copyOfRange(it * size, (it + 1) * size) }
        for ((what, bytes) in mapOf("swapped" to two + one + six, "missing" to two + six, "first lost" to two)) {
            assertFailsWith<BrokenRecordException>(what) { reader(bytes).read() }
        }
        val replayed = reader(one + one)
        assertEquals("one", String(ByteArray(3).also { replayed.read(it) }))
        assertFailsWith<BrokenRecordException> { replayed.read() }
        assertFailsWith<BrokenRecordException>("stays broken") { replayed.read() }
        val otherDirection = RecordInputStream(ByteArrayInputStream(one), hex(CryptoVectors.Stream.SERVER_DATA))
        assertFailsWith<BrokenRecordException> { otherDirection.read() }
    }

    @Test fun aCutOffRecordIsNoEnd() {
        val written = write(pieces = arrayOf("Hallo".encodeToByteArray()))
        assertEquals(-1, reader(ByteArray(0)).read())
        for (size in 1 until written.size) assertFailsWith<EOFException>("$size") { reader(written.copyOf(size)).read() }
        assertEquals("Hallo", String(reader(written).readBytes()))
    }

    @Test fun aSenderThatGivesUpSaysWhy() {
        val out = ByteArrayOutputStream()
        RecordOutputStream(out, key).run { write("part".encodeToByteArray()); abort(FailureCode.CANCELLED_BY_SENDER) }
        val written = out.toByteArray()
        fun read(bytes: ByteArray): IOException {
            val records = reader(bytes)
            assertEquals("part", String(ByteArray(4).also { records.read(it) }))
            return assertFailsWith<IOException> { records.read() }
        }
        assertEquals(FailureCode.CANCELLED_BY_SENDER, assertIs<AbortedStreamException>(read(written)).code)
        val abortAt = RecordFormat.HEADER_SIZE + 4 + RecordFormat.TAG_SIZE
        assertIs<BrokenRecordException>(read(written.flipped(abortAt, 7)), "an abort is no content")
        assertIs<BrokenRecordException>(assertFailsWith<IOException> { reader(written.flipped(0, 7)).read() }, "content is no abort")
    }

    @Test fun aControlRecordEndsTheStream() {
        val header = RecordFormat.header(16, RecordKind.CONTROL)
        assertFailsWith<BrokenRecordException> { reader(header + ByteArray(32)).read() }
    }

    @Test fun badLengthsAreRefusedBeforeReading() {
        for (length in listOf(0, 16, RecordFormat.MAX_PLAIN + RecordFormat.TAG_SIZE + 1, -1, Int.MAX_VALUE)) {
            val header = ByteArray(4).also { length.toBigEndian(it, 0) }
            assertFailsWith<BrokenRecordException>("$length") { reader(header + ByteArray(100)).read() }
        }
    }
}
