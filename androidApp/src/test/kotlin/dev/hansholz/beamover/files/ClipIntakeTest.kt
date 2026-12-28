package dev.hansholz.beamover.files

import android.net.FakeUri
import dev.hansholz.beamover.core.OfferValidator
import dev.hansholz.beamover.core.RichText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClipIntakeTest {
    private val image = FakeUri("shot.png")
    private fun file(text: String? = null, html: String? = null) = ClipPart(text, html, image, "shot.png")
    private fun choose(vararg parts: ClipPart) = ClipIntake.choose(parts.toList())

    @Test fun anIntentIsNeverPastedAsText() {
        assertEquals(Pasted.Unsupported, choose(ClipPart(intent = true)))
        assertEquals(Pasted.Unsupported, choose(ClipPart(uri = FakeUri("x", scheme = "intent"))))
        assertEquals(Pasted.Text("hello"), choose(ClipPart(intent = true), ClipPart("hello")))
    }

    @Test fun filesGoToTheFiles() {
        for (part in listOf(file(), file(""), file("shot.png"), file("$image"), file(html = "<img src='x'>")))
            assertEquals(Pasted.Files(listOf(image)), choose(part))
        assertEquals(Pasted.Files(listOf(image)), choose(file(), file()))
        assertEquals(Pasted.Unsupported, choose(ClipPart(uri = FakeUri("x", scheme = "file"))))
    }

    @Test fun textBesideAPrivateUriWins() = assertEquals(Pasted.Text("cell"), choose(file("cell")))

    @Test fun linkIsPastedAsItsAddress() =
        assertEquals(Pasted.Text("https://test/a?b&amp;c"), choose(ClipPart(uri = FakeUri("a?b&c", scheme = "https"))))

    @Test fun severalTextsAreJoined() = assertEquals(Pasted.Text("a<br>b"), choose(ClipPart("a"), ClipPart("b")))

    @Test fun emptyClip() {
        assertEquals(Pasted.Empty, choose())
        assertEquals(Pasted.Empty, choose(ClipPart("")))
    }

    @Test fun htmlWithoutTextFallsBackToPlain() {
        assertEquals("a &lt; b", ClipIntake.html("a < b", "<img src='x'>"))
        assertEquals("<b>x</b>", ClipIntake.html("x", "<b>x</b>"))
        assertNull(ClipIntake.html(" ", "<img src='x'>"))
        assertNull(ClipIntake.html(null, null))
    }

    @Test fun editorGetsNoMoreThanCanBeSent() {
        val limit = OfferValidator.MAX_TEXT_CHARS
        val long = ClipIntake.fit(RichText.fromPlain("ab ".repeat(limit)))
        assertTrue(long.cut)
        assertTrue(RichText.toPlain(long.html).length in limit - 2..limit)
        val fits = "&lt;".repeat(limit)
        assertFalse(ClipIntake.fit(fits).cut)
        assertEquals(fits, ClipIntake.fit(fits).html)
    }

    @Test fun editorGetsNoMoreLinesThanItCanLayOut() {
        val most = ClipIntake.MAX_LINES
        val lines = ClipIntake.fit(RichText.fromPlain("x\n".repeat(2 * most)))
        assertTrue(lines.cut)
        assertEquals("x\n".repeat(most).trimEnd(), RichText.toPlain(lines.html))
        assertFalse(ClipIntake.fit(RichText.fromPlain("x\n".repeat(most))).cut)
        val formatted = ClipIntake.fit("<p><b>a</b><i>b</i></p>".repeat(most - 1))
        assertFalse(formatted.cut)
        assertEquals(List(most - 1) { "ab" }.joinToString("<br>"), formatted.html)
        val dense = "<b>a</b>b".repeat(most)
        assertEquals(dense, ClipIntake.fit(dense).html)
    }

    @Test fun editorsOwnPasteCountsTheLinesAlreadyThere() {
        val most = ClipIntake.MAX_LINES
        val text = List(most) { "x" }.joinToString("\n")
        assertEquals(text, ClipIntake.shorten(text))
        assertEquals(List(100) { "x" }.joinToString("\n"), ClipIntake.shorten(text, lines = most - 100))
        assertEquals("x", ClipIntake.shorten(text, lines = most - 1))
        assertEquals("x", ClipIntake.shorten(text, lines = 2 * most))
        val html = "<p><b>a</b><i>b</i></p>".repeat(500)
        assertTrue(ClipIntake.canLayOut(html))
        assertFalse(ClipIntake.canLayOut(html, lines = 500))
        assertTrue(ClipIntake.canLayOut("<b>x</b>", lines = most))
    }

    @Test fun editorsOwnPasteCountsTheStylesAlreadyThere() {
        val most = ClipIntake.MAX_LINES
        val text = List(most) { "x" }.joinToString("\n")
        assertEquals(text, ClipIntake.shorten(text, styles = most))
        assertEquals(List(125) { "x" }.joinToString("\n"), ClipIntake.shorten(text, lines = 100, styles = 10_000))
        assertFalse(ClipIntake.canLayOut("<b>x</b>", lines = 1_000, styles = 10_000))
    }
}
