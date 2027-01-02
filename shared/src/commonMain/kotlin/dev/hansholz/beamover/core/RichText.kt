package dev.hansholz.beamover.core

/** Rich text travels as a small, sanitized HTML subset, which both platforms' editors and clipboards understand. */
object RichText {
    private val allowedTags = setOf(
        "b", "strong", "i", "em", "u", "s", "strike", "del", "a", "br", "p", "div", "span",
        "ul", "ol", "li", "h1", "h2", "h3", "h4", "blockquote", "code", "pre", "mark", "sup", "sub",
    )
    /** Elements whose content is not text: how each one starts, and what ends it. */
    private val invisible = listOf("script", "style", "head", "title", "iframe", "object", "svg", "noscript")
        .map { "<$it" to Regex("</$it\\s*>", RegexOption.IGNORE_CASE) }
    private val tagRegex = Regex("<(/?)([a-zA-Z][a-zA-Z0-9]*)([^>]*)>")
    private val hrefRegex = Regex("""href\s*=\s*("([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val styleRegex = Regex("""style\s*=\s*("([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val entity = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")
    private val formattingTag = Regex("<(b|strong|i|em|u|s|strike|del|a|ul|ol|h[1-4]|blockquote|code|pre|mark)[\\s>]", RegexOption.IGNORE_CASE)
    private val spaces = Regex("[ \\t\u00A0]+")
    private val styleValue = Regex("style\\s*=\\s*[\"']([^\"']*)", RegexOption.IGNORE_CASE)

    /** True if [html] carries any formatting worth keeping (not just "font-weight: 400"-style noise). */
    fun hasFormatting(html: String?): Boolean =
        html != null && (formattingTag.containsMatchIn(html) ||
            styleValue.findAll(html).any { m -> m.groupValues[1].split(';').any { formattingDeclaration(it) != null } })

    /**
     * A [text] from a peer as it is kept: bounded, and its plain version is that of what its HTML shows. A sender
     * could otherwise let the user read one thing and copy another. Cleaning HTML takes time: not [formatted] skips it.
     */
    fun received(text: BeamOverMessage.Text, formatted: Boolean): BeamOverMessage.Text {
        val bounded = OfferValidator.clamp(text)
        val html = bounded.html?.takeIf { formatted }?.let(::sanitize)?.takeIf(::hasFormatting) ?: return bounded.copy(html = null)
        val shown = RichRuns.parse(html).joinToString("") { it.text }
        return when {
            shown.isBlank() -> bounded.copy(html = null)
            // HTML collapses indentation, which the sender's plain version still has.
            unspaced(shown) == unspaced(bounded.plain) -> bounded.copy(html = html)
            else -> bounded.copy(plain = shown, html = html)
        }
    }

    private fun unspaced(text: String): String =
        text.replace("\r\n", "\n").split('\n').joinToString("\n") { it.replace(spaces, " ").trim() }.trim()

    fun escape(text: String): String = buildString(text.length + 16) {
        for (c in text) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;")
            '"' -> append("&quot;"); else -> append(c)
        }
    }

    fun fromPlain(text: String): String = escape(text).replace("\r\n", "\n").split("\n").joinToString("<br>")

    /**
     * Keeps only the tags above and only formatting styles (bold / italic / underline /
     * strikethrough). Everything else — images, scripts, event handlers, colors, stray
     * `<` without a closing `>` — is removed or escaped. Idempotent.
     */
    fun sanitize(html: String): String {
        val source = body(dropInvisible(html))
        val out = StringBuilder(source.length)
        var last = 0
        // Up to the last ">": behind it there is no tag, only text that would be searched for one again and again.
        for (m in tagRegex.findAll(source.substring(0, source.lastIndexOf('>') + 1))) {
            out.append(escapeText(source.substring(last, m.range.first)))
            out.append(cleanTag(m))
            last = m.range.last + 1
        }
        out.append(escapeText(source.substring(last)))
        return out.toString().trim()
    }

    /**
     * [html] without comments and [invisible] elements. Searched by hand: a regex like "<!--.*?-->"
     * scans the whole rest for every start without an end, and texts come from anyone in range (a
     * few hundred KB of "<!--" would keep it busy for minutes).
     */
    private fun dropInvisible(html: String): String {
        var s = cut(html, "<!--") { text, from -> text.indexOf("-->", from).let { if (it < 0) it else it + 3 } }
        for ((start, end) in invisible) s = cut(s, start) { text, from ->
            val content = text.indexOf('>', from)
            if (content < 0) -1 else end.find(text, content + 1)?.let { it.range.last + 1 } ?: -1
        }
        return s
    }

    /** Removes what lies between each [start] and the index [endAfter] gives for it. Where one has no end (-1), later ones have none either. */
    private fun cut(text: String, start: String, endAfter: (text: String, from: Int) -> Int): String {
        var at = text.indexOf(start, ignoreCase = true)
        if (at < 0) return text
        val out = StringBuilder(text.length)
        var kept = 0
        while (at >= 0) {
            val end = endAfter(text, at + start.length)
            if (end < 0) break
            out.append(text, kept, at)
            kept = end
            at = text.indexOf(start, end, ignoreCase = true)
        }
        return out.append(text, kept, text.length).toString()
    }

    /** Only the body if [html] is a full document. */
    private fun body(html: String): String {
        val tag = html.indexOf("<body", ignoreCase = true)
        val start = if (tag < 0) -1 else html.indexOf('>', tag)
        val end = html.lastIndexOf("</body>", ignoreCase = true)
        return if (start in 0..<end) html.substring(start + 1, end) else html
    }

    /** Text between tags: neutralize any stray angle bracket, keep entities as they are. */
    private fun escapeText(text: String) = text.replace("<", "&lt;").replace(">", "&gt;")

    private fun cleanTag(m: MatchResult): String {
        val closing = m.groupValues[1] == "/"
        val tag = m.groupValues[2].lowercase()
        if (tag !in allowedTags) return ""
        if (closing) return if (tag == "br") "" else "</$tag>"
        val attrs = m.groupValues[3]
        val kept = buildString {
            if (tag == "a") hrefRegex.find(attrs)?.let { h ->
                val url = decodeEntities(h.groupValues[2].ifEmpty { h.groupValues[3] }).trim()
                if (url.startsWith("https://", true) || url.startsWith("http://", true) || url.startsWith("mailto:", true) || url.startsWith("tel:", true)) {
                    append(" href=\"").append(escape(url)).append('"')
                }
            }
            styleRegex.find(attrs)?.let { st ->
                val css = decodeEntities(st.groupValues[2].ifEmpty { st.groupValues[3] })
                val safe = css.split(';').mapNotNull { decl -> formattingDeclaration(decl) }
                if (safe.isNotEmpty()) append(" style=\"").append(safe.joinToString("; ")).append('"')
            }
        }
        return if (tag == "br") "<br>" else "<$tag$kept>"
    }

    /** Normalizes one CSS declaration to bold / italic / underline / line-through, or drops it. */
    private fun formattingDeclaration(declaration: String): String? {
        val key = declaration.substringBefore(':').trim().lowercase()
        val value = declaration.substringAfter(':', "").trim().lowercase()
        return when (key) {
            "font-weight" -> if (value == "bold" || value == "bolder" || value.toIntOrNull()?.let { it >= 600 } == true) "font-weight: bold" else null
            "font-style" -> if (value == "italic" || value == "oblique") "font-style: italic" else null
            "text-decoration", "text-decoration-line" -> {
                val parts = listOfNotNull("underline".takeIf { it in value }, "line-through".takeIf { it in value })
                if (parts.isEmpty()) null else "text-decoration: ${parts.joinToString(" ")}"
            }
            else -> null
        }
    }

    /** Readable plain text from HTML: line breaks for blocks, bullets for list items. */
    fun toPlain(html: String): String {
        var s = dropInvisible(html).replace(Regex("[\\r\\n\\t]+"), " ")
        s = replaceTags(s, Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        s = replaceTags(s, Regex("<li[^>]*>", RegexOption.IGNORE_CASE), "\u0000• ")
        s = replaceTags(s, Regex("</(p|div|h[1-6]|ul|ol|blockquote|pre|tr)\\s*>", RegexOption.IGNORE_CASE), "\n")
        s = replaceTags(s, Regex("<[^>]+>"), "")
        s = s.replace("\n\u0000", "\n").replace("\u0000", "\n")
        s = decodeEntities(s)
        s = s.lines().joinToString("\n") { it.trim(' ', ' ') }
        return s.replace(Regex("\n{3,}"), "\n\n").trim()
    }

    /** Every time only up to the last ">" still there, see [sanitize]: the tag before may have been the one that ended the search. */
    private fun replaceTags(text: String, tag: Regex, with: String): String {
        val end = text.lastIndexOf('>') + 1
        return text.substring(0, end).replace(tag, with) + text.substring(end)
    }

    fun decodeEntities(text: String): String = entity.replace(text) { m ->
        val e = m.groupValues[1]
        when {
            e.startsWith("#x") || e.startsWith("#X") -> e.substring(2).toIntOrNull(16)?.let(::codePoint) ?: m.value
            e.startsWith("#") -> e.substring(1).toIntOrNull()?.let(::codePoint) ?: m.value
            else -> when (e.lowercase()) {
                "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> " "
                "ndash" -> "–"; "mdash" -> "—"; "hellip" -> "…"; "laquo" -> "«"; "raquo" -> "»"
                "bdquo" -> "„"; "ldquo" -> "“"; "rdquo" -> "”"; "lsquo" -> "‘"; "rsquo" -> "’"
                "euro" -> "€"; "copy" -> "©"; "reg" -> "®"; "trade" -> "™"; "bull" -> "•"; "middot" -> "·"
                else -> m.value
            }
        }
    }

    private fun codePoint(cp: Int): String = when (cp) {
        in 0..0xFFFF -> cp.toChar().toString()
        in 0x10000..0x10FFFF -> {
            val v = cp - 0x10000
            charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
        }
        else -> ""
    }
}
