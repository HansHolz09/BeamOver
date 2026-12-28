package dev.hansholz.beamover.ui.composer

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import com.mohamedrejeb.richeditor.model.RichTextState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SelectedTextTest {
    private val editor = RichTextState().apply { setHtml("<p>alpha <b>bravo</b> charlie</p><p>delta</p>") }
    private val selected = SelectedText(editor)

    private fun select(text: String) {
        val start = editor.annotatedString.text.indexOf(text)
        editor.selection = TextRange(start, start + text.length)
        selected.note()
    }

    @Test
    fun cutTextIsWhatWasSelected() {
        select("bravo")
        editor.removeSelectedText()
        selected.note()
        val cut = selected.ifCut()!!
        assertEquals("bravo", cut.text)
        assertEquals("<p><b>bravo</b></p>", cut.html)
        assertEquals("alpha  charlie", editor.annotatedString.text.substringBefore("delta").trim())
    }

    @Test
    fun cutAtTheEndAndOfEverything() {
        select("delta")
        editor.removeSelectedText()
        assertEquals("delta", selected.ifCut()!!.text)
        editor.selection = TextRange(0, editor.annotatedString.length)
        selected.note()
        editor.removeSelectedText()
        assertEquals("alpha bravo charlie", selected.ifCut()!!.text.trim())
    }

    @Test
    fun formattedOrDeletedJustBefore() {
        select("charlie")
        editor.toggleSpanStyle(SpanStyle(fontWeight = FontWeight.Bold))
        selected.note()
        editor.removeSelectedText()
        assertEquals("<p><b>charlie</b></p>", selected.ifCut()!!.html)
        editor.selection = TextRange(5)
        editor.removeTextRange(TextRange(4, 5))
        select("bravo")
        editor.removeSelectedText()
        assertEquals("bravo", selected.ifCut()!!.text)
    }

    @Test
    fun cutCanStillBeUndone() {
        select("bravo")
        val before = editor.toHtml()
        editor.removeSelectedText()
        val after = editor.toHtml()
        val caret = editor.selection
        selected.ifCut()
        assertEquals(after, editor.toHtml())
        assertEquals(caret, editor.selection)
        editor.history.undo()
        assertEquals(before, editor.toHtml())
        editor.history.redo()
        assertEquals(after, editor.toHtml())
    }

    @Test
    fun pasteCountsLinesAndFormattingBesideTheSelection() {
        editor.setHtml(List(1_000) { "x" }.joinToString("<br>"))
        assertEquals(999 to 0, editor.besideSelection())
        editor.setHtml(List(100) { "<p>x <b>y</b> <i>z</i></p>" }.joinToString(""))
        assertEquals(99 to 200, editor.besideSelection())
        editor.selection = TextRange(0, editor.annotatedString.length)
        assertEquals(0 to 0, editor.besideSelection())
    }

    @Test
    fun cutFromAList() {
        editor.setHtml("<ul><li>one</li><li>two <i>three</i></li></ul>")
        select("three")
        editor.removeSelectedText()
        val cut = selected.ifCut()!!
        assertEquals("<i>three</i>", Regex("<i>.*</i>").find(cut.html)?.value)
        assertEquals(2, Regex("<li>").findAll(editor.toHtml()).count())
    }

    @Test
    fun copiedTextIsLeftToTheEditor() {
        select("bravo")
        assertNull(selected.ifCut())
        editor.selection = TextRange(0) // Compose may drop the selection first
        selected.note()
        assertNull(selected.ifCut())
    }
}
