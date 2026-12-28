package dev.hansholz.beamover.core

import kotlin.random.Random
import kotlin.test.*

class FramesTest {
    @Test fun chunksComeBackAsTheFrame() {
        val frame = ByteArray(40_000) { (it * 7).toByte() }
        for (size in listOf(6, 20, 23, 182, 512, 50_000)) {
            val assembler = FrameAssembler()
            val chunks = Frames.chunk(frame, size)
            assertTrue(chunks.all { it.size <= size })
            for (chunk in chunks.dropLast(1)) assertNull(assembler.feed(chunk, frame.size))
            assertContentEquals(frame, assembler.feed(chunks.last(), frame.size))
            assertNull(assembler.progress)
            assertFalse(assembler.refused)
        }
    }

    @Test fun framesFollowEachOther() {
        val assembler = FrameAssembler()
        for (size in listOf(0, 1, 97, 16 * 1024, 16 * 1024 + 1)) {
            val frame = ByteArray(size) { it.toByte() }
            assertContentEquals(frame, Frames.chunk(frame, 100).firstNotNullOfOrNull { assembler.feed(it, 100_000) }, "$size")
        }
    }

    @Test fun oversizedFramesAreRefused() {
        val header = byteArrayOf(Frames.MAGIC, 0x7F, 0, 0, 0)
        val negative = byteArrayOf(Frames.MAGIC, -1, -1, -1, -1)
        for (claim in listOf(header, negative)) {
            val assembler = FrameAssembler()
            assertNull(assembler.feed(claim, Frames.MAX_MESSAGE))
            assertTrue(assembler.refused)
            assertNull(assembler.feed(Frames.chunk(ByteArray(1), 100).single(), 100), "nothing is read after it")
            assembler.reset()
            assertNotNull(assembler.feed(Frames.chunk(ByteArray(1), 100).single(), 100))
        }
        val assembler = FrameAssembler()
        assertNull(assembler.feed(Frames.chunk(ByteArray(4097), 5000).single(), 4096))
        assertTrue(assembler.refused)
        assertNotNull(FrameAssembler().feed(Frames.chunk(ByteArray(4096), 5000).single(), 4096))
    }

    @Test fun strayChunksAreDropped() {
        val assembler = FrameAssembler()
        for (stray in listOf(ByteArray(0), byteArrayOf(1, 2, 3), ByteArray(20))) assertNull(assembler.feed(stray, 100))
        assertFalse(assembler.refused)
        assertNull(assembler.progress)
    }

    @Test fun payloadsAreCompressedWhereItHelps() {
        val text = "abc ".repeat(2000).encodeToByteArray()
        val packed = Frames.encodePayload(text)
        assertEquals(1, packed[0])
        assertTrue(packed.size < 1000, "was ${packed.size}")
        assertContentEquals(text, Frames.decodePayload(packed))
        val short = "abc".encodeToByteArray()
        assertEquals(0, Frames.encodePayload(short)[0])
        assertContentEquals(short, Frames.decodePayload(Frames.encodePayload(short)))
        for (bad in listOf(ByteArray(0), byteArrayOf(9, 9), byteArrayOf(1, 9, 9))) assertFails { Frames.decodePayload(bad) }
    }

    @Test fun nothingUnpacksToMoreThanAMessage() {
        val random = Random(1)
        val zeros = ByteArray(Frames.MAX_MESSAGE + 1)
        val digits = ByteArray(zeros.size) { ('0' + random.nextInt(10)).code.toByte() }
        for (data in listOf(zeros, digits)) {
            assertFails { Frames.decodePayload(byteArrayOf(1) + Compression.deflate(data)!!) }
            assertEquals(Frames.MAX_MESSAGE, Frames.decodePayload(byteArrayOf(1) + Compression.deflate(data.copyOf(Frames.MAX_MESSAGE))!!).size)
        }
    }
}
