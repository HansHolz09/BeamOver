package dev.hansholz.beamover.files

import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files as NioFiles
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileAccessTest {
    @Test
    fun copyStreamsEverythingInChunksWithProgress() {
        val data = Random(7).nextBytes(1_000_003)
        val dir = NioFiles.createTempDirectory("beamover-copy").toFile()
        try {
            val target = File(dir, "big.bin")
            val seen = ArrayList<Long>()
            val n = FileCopy.copy(ByteArrayInputStream(data), target, bufferBytes = 64 * 1024) { seen += it }
            assertEquals(data.size.toLong(), n)
            assertContentEquals(data, target.readBytes())
            assertTrue(seen.size >= data.size / (64 * 1024), "progress per chunk")
            assertEquals(data.size.toLong(), seen.last())
            assertEquals(seen.sorted(), seen)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun lostAccessIsRecognizedThroughCauses() {
        assertTrue(FileCopy.isLostAccess(SecurityException("Permission denial: opening provider")))
        assertTrue(FileCopy.isLostAccess(FileNotFoundException("open failed: ENOENT")))
        assertTrue(FileCopy.isLostAccess(IOException("wrapped", SecurityException("Permission denial"))))
        assertTrue(FileCopy.isLostAccess(FileLostException("a.bin")))
        assertFalse(FileCopy.isLostAccess(IOException("Broken pipe")))
    }

    @Test
    fun rawPermissionDenialNeverReachesTheUser() {
        val raw = SecurityException("Permission denial: opening provider com.android.externalstorage.ExternalStorageProvider")
        val text = Texts.error(raw, raw.message!!)
        assertFalse(text.contains("Permission denial"))
        assertEquals("#${R.string.error_file_lost_generic}", text)

        val missing = IOException("send failed", FileNotFoundException("/storage/emulated/0/Download/x.bin: open failed: ENOENT"))
        assertEquals("#${R.string.error_file_lost_generic}", Texts.error(missing, missing.message!!))

        assertEquals("#${R.string.error_file_lost}", Texts.error(IOException("x", FileLostException("a.bin")), "fallback"))

        assertEquals("fallback", Texts.error(IOException("Broken pipe"), "fallback"))
    }

    @Test
    fun lostFilesWording() {
        assertEquals(expected = "#${R.string.error_file_lost}", actual = Texts.lostFiles(listOf("a.bin")))
        assertEquals("#${R.string.error_file_lost_generic}", Texts.lostFiles(emptyList(), 1))
        assertEquals(expected = "#${R.plurals.error_files_lost}", actual = Texts.lostFiles(listOf("a.bin", "b.bin")))
        assertEquals(expected = "#${R.plurals.error_files_lost}", actual = Texts.lostFiles(listOf("a.bin"), 2))
    }

    @Test
    fun receivesOnlyWhatFitsWithTheMargin() {
        val free = 10L * 1024 * 1024 * 1024
        assertTrue(Downloads.fits(free - Downloads.SPACE_MARGIN, free))
        assertFalse(Downloads.fits(free - Downloads.SPACE_MARGIN + 1, free))
        assertFalse(Downloads.fits(1, Downloads.SPACE_MARGIN - 1), "a nearly full storage takes nothing")
        assertTrue(Downloads.fits(0, Downloads.SPACE_MARGIN))
        assertTrue(Downloads.fits(Long.MAX_VALUE, null), "unknown free space: the write finds out")
    }
}
