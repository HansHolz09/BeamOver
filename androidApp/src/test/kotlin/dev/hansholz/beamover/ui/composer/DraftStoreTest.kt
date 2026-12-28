package dev.hansholz.beamover.ui.composer

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DraftStoreTest {
    private val dir: File = Files.createTempDirectory("beamover-draft").toFile()
    private val file = File(dir, "draft.html")

    @AfterTest fun clean() { dir.deleteRecursively() }

    @Test fun longDraftGoesThroughTheFile() {
        val long = "<p>ä</p>".repeat(DraftStore.MAX_INLINE_CHARS)
        val saved = DraftStore(file).save(long)
        assertTrue(saved.length < 100)
        assertEquals(long, DraftStore(file).restore(saved)) // another process
        assertEquals("<p>x</p>", DraftStore(file).save("<p>x</p>"))
        assertFalse(file.exists(), "nothing is left of a draft that is gone")
        assertEquals("", DraftStore(file).restore(saved))
    }

    @Test fun draftThatCannotBeWrittenIsNotSaved() =
        assertEquals("", DraftStore(File(dir, "missing/draft.html")).save("x".repeat(DraftStore.MAX_INLINE_CHARS + 1)))
}
