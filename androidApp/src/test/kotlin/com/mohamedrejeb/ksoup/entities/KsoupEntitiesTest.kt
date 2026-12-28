package com.mohamedrejeb.ksoup.entities

import kotlin.test.Test
import kotlin.test.assertEquals

class KsoupEntitiesTest {
    private val platform = mapOf("copy" to "©", "ouml" to "ö", "not" to "¬", "rarr" to "→")
    private fun check(html: String, text: String) = assertEquals(text, KsoupEntities.decode(html, platform::get), html)

    @Test fun named() {
        check("a &amp; b &lt;c&gt; &quot;d&quot;&nbsp;", "a & b <c> \"d\"\u00A0")
        check("&ouml;&rarr;&copy;", "ö→©")
        check("&amp;lt; &ampamp;", "&lt; &amp;")
    }

    @Test fun missingInAndroid() {
        check("&COPY;&phi;&lang;&NewLine;&fjlig;&notindot;&vsupnE;&acE;", "©φ⟨\nfj\u22F5\u0338\u2ACC\uFE00\u223E\u0333")
        check("&Copy;", "&Copy;")
    }

    @Test fun withoutSemicolon() {
        check("&copy 2026 &ouml&notit; &rarr", "© 2026 ö¬it; &rarr")
        check("?a=1&b=2", "?a=1&b=2")
    }

    @Test fun numbers() {
        check("&#65;&#x42;&#X43;&#128512;&#x1F600;", "ABC😀😀")
        for (left in listOf("&#99999999;", "&#x110000;", "&#99999999999;", "&#12ab;", "&#;", "&#x;", "&#65", "&#-5;")) check(left, left)
    }

    @Test fun noReference() {
        for (left in listOf("", "text", "&", "&;", "a & b", "&&", "&foo;", "&" + "a".repeat(100_000) + ";")) check(left, left)
    }
}
