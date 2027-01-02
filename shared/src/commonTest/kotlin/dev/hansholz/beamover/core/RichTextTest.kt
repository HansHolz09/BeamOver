package dev.hansholz.beamover.core

import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class RichTextTest {
    @Test fun sanitizesAndReadsAsPlainText() {
        val dirty = """<html><head><style>p{}</style></head><body><p onclick="x()">Hi <b>du</b> <img src="http://x"><a href="javascript:alert(1)">a</a> <a href="https://hansholz.dev">b</a></p><script>bad()</script><span style="font-weight: bold; position: absolute">c</span></body></html>"""
        val clean = RichText.sanitize(dirty)
        assertEquals("""<p>Hi <b>du</b> <a>a</a> <a href="https://hansholz.dev">b</a></p><span style="font-weight: bold">c</span>""", clean)
        assertEquals("Eins\n• a\n• b\nZwei & drei", RichText.toPlain("<p>Eins</p><ul><li>a</li><li>b</li></ul>Zwei &amp; drei"))
        assertTrue(RichText.hasFormatting("<b>x</b>")); assertFalse(RichText.hasFormatting("<p>x</p>"))
    }

    @Test fun aReceivedTextCopiesWhatItShows() {
        fun received(plain: String, html: String?, formatted: Boolean = true) = RichText.received(BeamOverMessage.Text(plain, html), formatted)
        assertEquals("ls -l", received("rm -rf ~", "<b>ls -l</b>").plain)
        assertEquals("def f():\n    return\t1", received("def f():\n    return\t1", "def <b>f</b>():<br>    return\t1").plain)
        assertEquals(BeamOverMessage.Text("a"), received("a", "<p>b</p>"), "without formatting only the plain text counts")
        assertEquals(BeamOverMessage.Text("a"), received("a", "<b> </b>"))
        assertEquals(BeamOverMessage.Text("a"), received("a", "<b>b</b>", formatted = false))
    }

    @Test fun preKeepsLineBreaks() {
        val text = RichRuns.parse("<p>Code:</p><pre><code>fun a() {\n    return 1\n}</code></pre><p>Ende   hier</p>").joinToString("") { it.text }
        assertEquals("Code:\nfun a() {\n    return 1\n}\nEnde hier", text)
    }

    @Test fun unterminatedTagIsEscaped() {
        val out = RichText.sanitize("<b>x</b><img src=\"https://t/x.png\"")
        assertFalse("<img" in out, out)
        assertTrue(out.startsWith("<b>x</b>&lt;img"), out)
    }

    @Test fun sanitizeIsIdempotentAndKeepsQueryAmpersands() {
        val once = RichText.sanitize("""<a href="https://x.com/?a=1&amp;b=2">l</a>""")
        assertEquals("""<a href="https://x.com/?a=1&amp;b=2">l</a>""", once)
        assertEquals(once, RichText.sanitize(once))
    }

    @Test fun colorsAndNoiseStylesAreDropped() {
        val out = RichText.sanitize("""<span style="color: rgb(32,33,36); font-weight: 400; text-decoration-line: none">a</span><span style="font-weight: 700">b</span>""")
        assertEquals("""<span>a</span><span style="font-weight: bold">b</span>""", out)
        assertFalse(RichText.hasFormatting("""<span style="color: red; font-weight: 400">a</span>"""))
        assertTrue(RichText.hasFormatting("""<span style="font-weight: 700">a</span>"""))
        assertTrue(RichText.hasFormatting("""<span style='color: red;TEXT-DECORATION-LINE:underline line-through'>a</span>"""))
    }

    @Test fun parsesFormattingListsAndLinks() {
        val runs = RichRuns.parse("""<p>Hallo <b>fett <i>beides</i></b></p><ul><li>a</li><li>b</li></ul><ol><li>x</li></ol><a href="https://x.de/?a=1&amp;b=2">L</a> &amp; <span style="text-decoration: underline">u</span>""")
        assertEquals("Hallo fett beides\n• a\n• b\n1. x\nL & u", runs.joinToString("") { it.text })
        assertTrue(runs.first { it.text == "beides" }.let { it.bold && it.italic })
        assertEquals("https://x.de/?a=1&b=2", runs.first { it.text == "L" }.link)
        assertTrue(runs.first { it.text == "u" }.underline)
    }

    /** Texts come from anyone in range: whatever they look like, reading them takes time linear in their length. */
    @Test fun longAndHostileTextsStayFast() {
        val n = OfferValidator.MAX_TEXT_CHARS
        val texts = mapOf(
            "breaks" to "a<br>", "comments" to "<!--", "scripts" to "<script", "bodies" to "<body>", "openTags" to "<a",
            "depth" to "<b>x", "items" to "<li>x", "entities" to "&amp;",
        ).mapValues { (_, bit) -> bit.repeat(n / bit.length) } + mapOf(
            "mixed" to "<b>".repeat(n / 6) + "</i>".repeat(n / 8),
            "oneEnd" to "</p".repeat(n / 3) + ">", "itemsThenBreak" to "<li".repeat(n / 3) + "<br>",
            "styles" to "style=\"" + "text-decoration:".repeat(n / 16),
        )
        for ((name, html) in texts) {
            val took = measureTime {
                RichRuns.parse(html)
                RichText.toPlain(html)
                RichText.hasFormatting(html)
            }
            assertTrue(took < 5.seconds, "$name took $took") // a few hundredths of a second each; quadratic it would be minutes
        }
        assertEquals(listOf(StyledRun("a\n".repeat(50_000).trimEnd())), RichRuns.parse("a<br>".repeat(50_000)))
    }

    @Test fun strayClosingTagsAndNestedListsKeepTheirMeaning() {
        assertEquals("1. a\n• b\n2. c", RichRuns.parse("<ol><li>a<ul><li>b</li></ul></li></i><li>c</li></ol>").joinToString("") { it.text })
        assertEquals(listOf(StyledRun("a", bold = true), StyledRun("b")), RichRuns.parse("<b><i></i>a</u></b>b"))
        assertEquals("x", RichText.sanitize("<html><!-- c --><head><title>t</title></head><body class=\"a\"><script>1</script >x</body></html>"))
    }
}
