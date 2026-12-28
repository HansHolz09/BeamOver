package dev.hansholz.beamover.ui

import com.mohamedrejeb.richeditor.model.RichTextState
import kotlin.test.Test
import kotlin.test.assertEquals

class RichHtmlTest {
    private fun check(html: String, back: String = html) {
        val editor = RichTextState().apply { setHtml(html) }
        assertEquals(back, editor.toHtml(), html)
        assertEquals(back, RichTextState().apply { setHtml(back) }.toHtml(), "again: $html")
    }

    @Test fun formats() {
        check("<p><b>bold</b> <i>it</i> <u>un</u> <s>st</s></p>")
        check("<span style=\"font-weight: bold; text-decoration: underline\">s</span>", "<p><b><u>s</u></b></p>")
        check("<h1>Head</h1><p>text</p>")
        check("<a href=\"https://e.org/?a=1&amp;b=2\">l</a>", "<p><a href=\"https://e.org/?a=1&amp;b=2\" target=\"_blank\">l</a></p>")
    }

    @Test fun lists() {
        check("<ul><li>one</li><li>two <b>x</b></li></ul>")
        check("<ol><li>one</li><li>two<ul><li>deep</li></ul></li></ol>")
        check("<ol start=\"3\"><li>three</li></ol>")
    }

    @Test fun lines() {
        check("a<br>b", "<p>a<br>b</p>")
        check("<div>a<div>b</div>c</div>", "<p>a</p><p>b</p><p>c</p>")
        check("<p>a<p>b", "<p>a</p><p>b</p>")
        check("<p>unclosed <b>x", "<p>unclosed <b>x</b></p>")
    }

    @Test fun characters() {
        check("x &lt;tag&gt; &amp;amp; y", "<p>x &lt;tag&gt; &amp;amp; y</p>")
        check("&#228; &#x1F600; 😀", "<p>ä 😀 😀</p>")
        check("&#99999999;", "<p>&amp;#99999999;</p>") // not a character: it stays as text
    }
}
