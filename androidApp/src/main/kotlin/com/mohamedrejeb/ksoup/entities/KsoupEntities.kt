package com.mohamedrejeb.ksoup.entities

import android.text.Html
import java.util.concurrent.ConcurrentHashMap

/**
 * Stands in for the library of the same name (see androidApp/build.gradle.kts), whose table of all 2,231 HTML entities
 * takes 80 KB and time on the main thread. Android has such a table itself; only what is missing there is here.
 */
@Suppress("unused") // called by the rich editor and its HTML parser
object KsoupEntities {
    /** The platform parses a document for each name, and a text may repeat one thousands of times. */
    private val asked = ConcurrentHashMap<String, String>()

    fun decodeHtml(input: String): String = decode(input) { name ->
        if (asked.size > MAX_ASKED) asked.clear() // someone made names up
        asked.getOrPut(name) { Html.fromHtml("&$name;", Html.FROM_HTML_MODE_LEGACY).toString() }.takeIf { it != "&$name;" }
    }

    /** [input] with its character references replaced; [platform] knows the entities by name. Unknown ones stay. */
    internal fun decode(input: String, platform: (String) -> String?): String {
        if ('&' !in input) return input
        val out = StringBuilder(input.length)
        var at = 0
        while (at < input.length) {
            val start = input.indexOf('&', at)
            if (start < 0) break
            out.append(input, at, start)
            var end = start + 1
            if (end < input.length && input[end] == '#') end++
            while (end < input.length && input[end].let { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' }) end++
            var name = input.substring(start + 1, end)
            var text: String? = null
            if (name.startsWith("#")) {
                if (end < input.length && input[end] == ';') text = number(name)?.also { end++ }
            } else if (end < input.length && input[end] == ';') {
                text = named(name, platform)?.also { end++ }
            }
            if (text == null && !name.startsWith("#")) {
                // Without a semicolon the oldest ones count, even in front of other letters.
                name = legacy.filter { name.startsWith(it) }.maxByOrNull { it.length }.orEmpty()
                if (name.isNotEmpty()) text = named(name, platform)?.also { end = start + 1 + name.length }
            }
            if (text != null) out.append(text) else out.append(input, start, end)
            at = end
        }
        return out.append(input, at, input.length).toString()
    }

    private fun number(name: String): String? {
        val hex = name.startsWith("#x", ignoreCase = true)
        val code = (if (hex) name.substring(2).toIntOrNull(16) else name.substring(1).toIntOrNull()) ?: return null
        return if (Character.isValidCodePoint(code)) String(Character.toChars(code)) else null
    }

    private fun named(name: String, platform: (String) -> String?): String? = when (name) {
        "amp", "AMP" -> "&"
        "lt", "LT" -> "<"
        "gt", "GT" -> ">"
        "quot", "QUOT" -> "\""
        "nbsp" -> "\u00A0"
        else -> {
            val at = MISSING.indexOf(" $name=")
            if (at < 0) name.takeIf { it.length in 2..LONGEST }?.let(platform)
            else MISSING.substring(at + name.length + 2).substringBefore(' ').split('+').joinToString("") { it.toInt(16).toChar().toString() }
        }
    }

    private const val MAX_ASKED = 3_000
    private const val LONGEST = "CounterClockwiseContourIntegral".length

    /** What Android lacks, reads as the look-alike of an older standard, or drops as white space: name=code points. */
    private const val MISSING = " " +
        "acE=223E+333 angst=C5 Because=2235 bne=3D+20E5 bnequiv=2261+20E5 Breve=2D8 bsolhsub=27C8 caps=2229+FE00 CenterDot=B7 " +
        "COPY=A9 cups=222A+FE00 Diamond=22C4 DotDot=20DC DownArrow=2193 DownBreve=311 epsi=3B5 epsiv=3F5 ExponentialE=2147 " +
        "fjlig=66+6A ForAll=2200 gesl=22DB+FE00 gvertneqq=2269+FE00 gvnE=2269+FE00 lang=27E8 langle=27E8 lates=2AAD+FE00 " +
        "lbbrk=2772 LeftAngleBracket=27E8 LeftArrow=2190 LeftRightArrow=2194 lesg=22DA+FE00 LongLeftArrow=27F5 " +
        "LongLeftRightArrow=27F7 LongRightArrow=27F6 Lsh=21B0 lvertneqq=2268+FE00 lvnE=2268+FE00 nang=2220+20D2 napE=2A70+338 " +
        "napid=224B+338 nbump=224E+338 nbumpe=224F+338 ncongdot=2A6D+338 nedot=2250+338 nesim=2242+338 NewLine=A ngE=2267+338 " +
        "ngeqq=2267+338 ngeqslant=2A7E+338 nges=2A7E+338 nGg=22D9+338 nGt=226B+20D2 nGtv=226B+338 nlE=2266+338 nleqq=2266+338 " +
        "nleqslant=2A7D+338 nles=2A7D+338 nLl=22D8+338 nLt=226A+20D2 nLtv=226A+338 NotEqualTilde=2242+338 " +
        "NotGreaterFullEqual=2267+338 NotGreaterGreater=226B+338 NotGreaterSlantEqual=2A7E+338 NotHumpDownHump=224E+338 " +
        "NotHumpEqual=224F+338 notindot=22F5+338 notinE=22F9+338 NotLeftTriangleBar=29CF+338 NotLessLess=226A+338 " +
        "NotLessSlantEqual=2A7D+338 NotNestedGreaterGreater=2AA2+338 NotNestedLessLess=2AA1+338 NotPrecedesEqual=2AAF+338 " +
        "NotRightTriangleBar=29D0+338 NotSquareSubset=228F+338 NotSquareSuperset=2290+338 NotSubset=2282+20D2 " +
        "NotSucceedsEqual=2AB0+338 NotSucceedsTilde=227F+338 NotSuperset=2283+20D2 nparsl=2AFD+20E5 npart=2202+338 " +
        "npre=2AAF+338 npreceq=2AAF+338 nrarrc=2933+338 nrarrw=219D+338 nsce=2AB0+338 nsubE=2AC5+338 nsubset=2282+20D2 " +
        "nsubseteqq=2AC5+338 nsucceq=2AB0+338 nsupE=2AC6+338 nsupset=2283+20D2 nsupseteqq=2AC6+338 nvap=224D+20D2 " +
        "nvge=2265+20D2 nvgt=3E+20D2 nvle=2264+20D2 nvlt=3C+20D2 nvltrie=22B4+20D2 nvrtrie=22B5+20D2 nvsim=223C+20D2 ohm=3A9 " +
        "OverBar=203E OverBrace=23DE OverParenthesis=23DC phi=3C6 phiv=3D5 race=223D+331 rang=27E9 rangle=27E9 rbbrk=2773 " +
        "REG=AE RightAngleBracket=27E9 RightArrow=2192 Rsh=21B1 smtes=2AAC+FE00 sqcaps=2293+FE00 sqcups=2294+FE00 Square=25A1 " +
        "Sum=2211 suphsol=27C9 Tab=9 tdot=20DB Therefore=2234 ThickSpace=205F+200A TRADE=2122 TripleDot=20DB UnderBar=5F " +
        "UnderBrace=23DF UnderParenthesis=23DD UpArrow=2191 UpDownArrow=2195 varepsilon=3F5 varphi=3D5 varsubsetneq=228A+FE00 " +
        "varsubsetneqq=2ACB+FE00 varsupsetneq=228B+FE00 varsupsetneqq=2ACC+FE00 vnsub=2282+20D2 vnsup=2283+20D2 " +
        "vsubne=228A+FE00 vsubnE=2ACB+FE00 vsupne=228B+FE00 vsupnE=2ACC+FE00 "

    /** These also count without a semicolon. */
    private val legacy = ("AElig AMP Aacute Acirc Agrave Aring Atilde Auml COPY Ccedil ETH Eacute Ecirc Egrave Euml GT Iacute Icirc " +
        "Igrave Iuml LT Ntilde Oacute Ocirc Ograve Oslash Otilde Ouml QUOT REG THORN Uacute Ucirc Ugrave Uuml Yacute aacute acirc " +
        "acute aelig agrave amp aring atilde auml brvbar ccedil cedil cent copy curren deg divide eacute ecirc egrave eth euml " +
        "frac12 frac14 frac34 gt iacute icirc iexcl igrave iquest iuml laquo lt macr micro middot nbsp not ntilde oacute ocirc " +
        "ograve ordf ordm oslash otilde ouml para plusmn pound quot raquo reg sect shy sup1 sup2 sup3 szlig thorn times uacute " +
        "ucirc ugrave uml uuml yacute yen yuml").split(' ')
}
