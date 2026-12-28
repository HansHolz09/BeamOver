package dev.hansholz.beamover.files

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HistoryTest {
    private val dir: File = Files.createTempDirectory("beamover-history").toFile()
    private val context: Context = object : ContextWrapper(null) {
        override fun getFilesDir() = dir
    }

    @AfterTest fun cleanUp() { dir.deleteRecursively() }

    private fun item(id: String, time: Long = 1) = ReceivedItem(id = id, time = time, from = "Test", plain = "text $id")

    @Test fun savesAndReloads() {
        val history = History(context)
        history.add(item("a"))
        history.add(item("b"))
        history.remove("a")
        history.flush()
        assertEquals(listOf("b"), History(context).items.value.map { it.id })
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".new") || it.name.endsWith(".bak") })
    }

    @Test fun restoreUndoesClearAndRemove() {
        val history = History(context)
        listOf(item("a", 1), item("b", 2), item("c", 3)).forEach(history::add)
        val all = history.items.value
        history.clear()
        history.add(item("d", 4))
        history.restore(all)
        assertEquals(listOf("d", "c", "b", "a"), history.items.value.map { it.id })
        val b = history.items.value.single { it.id == "b" }
        history.remove("b")
        history.restore(listOf(b))
        history.restore(listOf(b))
        history.flush()
        assertEquals(listOf("d", "c", "b", "a"), History(context).items.value.map { it.id })
    }

    @Test fun preloadIsUsedOnce() {
        History(context).apply { add(item("a")); flush() }
        History.preload(context)
        assertEquals(listOf("a"), History(context).items.value.map { it.id })
        History(context).apply { add(item("b")); flush() }
        assertEquals(listOf("b", "a"), History(context).items.value.map { it.id })
    }

    @Test fun interruptedSaveKeepsPreviousHistory() {
        History(context).apply { add(item("a")); flush() }
        // A process killed during a save leaves a partial new file next to the complete one.
        File(dir, "history.json.new").writeText("[{\"id\":\"b\",\"ti")
        assertEquals(listOf("a"), History(context).items.value.map { it.id })
    }

    @Test fun undecodableFileIsKept() {
        File(dir, "history.json").writeText("[{\"id\":\"a\",\"ti")
        val history = History(context)
        assertEquals(emptyList(), history.items.value)
        assertEquals("[{\"id\":\"a\",\"ti", File(dir, "history.json.bad").readText())
    }

    @Test fun oldestEntriesGoWhenTheHistoryIsTooLarge() {
        val history = History(context)
        val long = "x".repeat(History.MAX_CHARS / 4)
        repeat(6) { history.add(item("$it", it.toLong()).copy(plain = long)) }
        assertEquals(listOf("5", "4", "3", "2"), history.items.value.map { it.id })
        history.add(item("huge", 9).copy(plain = "x".repeat(History.MAX_CHARS + 1)))
        history.flush(5_000)
        assertEquals(listOf("huge"), History(context).items.value.map { it.id })
    }

    @Test fun unreadableFileIsKeptOnceSomethingIsSaved() {
        // A folder in its place: there, but it cannot be opened.
        val file = File(dir, "history.json").apply { mkdir() }
        val history = History(context)
        assertEquals(emptyList(), history.items.value)
        assertTrue(file.exists())
        history.add(item("a"))
        history.flush()
        assertTrue(File(dir, "history.json.bad").isDirectory)
        assertEquals(listOf("a"), History(context).items.value.map { it.id })
    }

    @Test fun oneEntryPerId() {
        File(dir, "history.json").writeText("""[{"id":"a","time":2,"from":"x","plain":"1"},{"id":"a","time":1,"from":"x","plain":"2"}]""")
        assertEquals(listOf("1"), History(context).items.value.map { it.plain })
    }

    @Test fun aStrangerKeepsTwentyTexts() {
        val history = History(context)
        history.add(item("own"))
        repeat(22) { history.add(item("a$it").copy(stranger = "a")) }
        history.add(item("b").copy(stranger = "b"))
        assertEquals(listOf("b") + (21 downTo 2).map { "a$it" } + "own", history.items.value.map { it.id })
    }

    @Test fun strangersDoNotPushOutWhatOthersSent() {
        val history = History(context)
        repeat(History.MAX_ITEMS - 1) { history.add(item("own$it")) }
        val own = history.items.value
        // A new id each time.
        repeat(20) { history.add(item("s$it").copy(stranger = "$it")) }
        assertEquals("s19", history.items.value.first().id)
        assertEquals(own, history.items.value.drop(1))
        repeat(20) { history.add(item("long$it").copy(stranger = "$it", plain = "x".repeat(History.MAX_CHARS / 2))) }
        assertEquals(own, history.items.value.drop(1))
    }
}
