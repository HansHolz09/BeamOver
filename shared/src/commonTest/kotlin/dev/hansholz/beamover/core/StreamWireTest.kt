package dev.hansholz.beamover.core

import kotlin.test.*

class StreamWireTest {
    @Test fun resumePointSurvivesTheWireAndStaysInsideTheFiles() {
        val sizes = listOf(10L, 0L, 5_000_000_000L)
        for (point in listOf(0 to 0L, 0 to 9L, 1 to 0L, 2 to 4_999_999_999L, 3 to 0L))
            assertEquals(point, StreamWire.parseResumeAt(StreamWire.resumeAt(point.first, point.second), sizes))
        for ((index, offset) in listOf(0 to 10L, 1 to 1L, 3 to 1L, 4 to 0L, -1 to 0L, 0 to -1L))
            assertEquals(null, StreamWire.parseResumeAt(StreamWire.resumeAt(index, offset), sizes))
    }

    @Test fun anOffsetIsFoundInItsFile() {
        val files = listOf(10L, 0L, 5_000_000_000L).map { FileMeta("a", it) }
        val end = 5_000_000_010L
        for ((offset, position) in listOf(0L to FilePosition(0, 0), 9L to FilePosition(0, 9), 10L to FilePosition(2, 0), end - 1 to FilePosition(2, 4_999_999_999), end to FilePosition(3, 0)))
            assertEquals(position, StreamWire.positionOf(offset, files))
        for (bad in listOf(-1L, end + 1, Long.MAX_VALUE)) assertNull(StreamWire.positionOf(bad, files))
    }

    @Test fun failuresCarryTheirCode() {
        val bytes = StreamWire.failed(FailureCode.NOT_SAVED)
        assertEquals(StreamWire.FAILED, bytes[0])
        assertEquals(bytes.size - 2, bytes[1].toInt())
        assertEquals(FailureCode.NOT_SAVED, StreamWire.parseFailed(bytes.copyOfRange(2, bytes.size)))
        assertNull(StreamWire.parseFailed("from_the_future".encodeToByteArray()))
    }

    @Test fun manifestRoundTrip() {
        val files = listOf(FileMeta("ä.pdf", 123456789012))
        val manifest = StreamWire.manifest(files)
        val length = StreamWire.manifestLength(manifest.copyOfRange(0, 4))
        assertEquals(manifest.size - 4, length)
        assertEquals(files, StreamWire.parseManifest(manifest.copyOfRange(4, manifest.size)))
        for (bad in listOf(byteArrayOf(0, 0, 0, 0), byteArrayOf(0x7F, 0, 0, 0), byteArrayOf(-1, -1, -1, -1), byteArrayOf(1)))
            assertFailsWith<IllegalArgumentException> { StreamWire.manifestLength(bad) }
    }
}
