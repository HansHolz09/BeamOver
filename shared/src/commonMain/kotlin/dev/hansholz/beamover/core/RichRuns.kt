package dev.hansholz.beamover.core

/** One piece of text with uniform formatting. */
data class StyledRun(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val link: String? = null,
)

/**
 * Turns BeamOver's HTML subset into styled runs. iOS uses it instead of NSAttributedString's HTML
 * importer, which spins a nested run loop (WebKit) and can wedge SwiftUI during a view update.
 */
object RichRuns {
    private val tagRegex = Regex("<(/?)([a-zA-Z][a-zA-Z0-9]*)([^>]*)>")
    private val hrefRegex = Regex("""href\s*=\s*("([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val styleRegex = Regex("""style\s*=\s*("([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val spaces = Regex("[ \\t\\r\\n]+")
    private val blockTags = setOf("p", "div", "h1", "h2", "h3", "h4", "ul", "ol", "blockquote", "pre", "li")

    private data class Style(val bold: Boolean = false, val italic: Boolean = false, val underline: Boolean = false, val strike: Boolean = false, val link: String? = null)

    /** An open tag, with what its content needs to know about the tags around it: [list] is the innermost list. */
    private class Frame(val tag: String, val style: Style, parent: Frame?) {
        val pre: Boolean = tag == "pre" || parent?.pre == true
        val list: Frame? = if (tag == "ul" || tag == "ol") this else parent?.list
        var counter = 0
    }

    /** Linear in the length of [html], whatever it looks like: it runs in the UI, and anyone in range may send a text. */
    fun parse(html: String): List<StyledRun> {
        val source = RichText.sanitize(html)
        val runs = ArrayList<StyledRun>()
        val stack = ArrayList<Frame>()
        val open = HashMap<String, Int>() // how often each tag is on the stack
        // The run being built: equal styles in a row become one, and text is only copied once.
        val run = StringBuilder()
        var runStyle = Style()
        var end: Char? = null // the last character emitted
        fun flush() {
            if (run.isNotEmpty()) runs += StyledRun(run.toString(), runStyle.bold, runStyle.italic, runStyle.underline, runStyle.strike, runStyle.link)
            run.clear()
        }
        fun current() = stack.lastOrNull()?.style ?: Style()
        fun emit(text: String, style: Style = current()) {
            if (text.isEmpty()) return
            if (style != runStyle) { flush(); runStyle = style }
            run.append(text)
            end = text.last()
        }
        fun newline() { if (end != null && end != '\n') emit("\n", Style()) }
        fun text(raw: String) {
            // Inside <pre> (code blocks, e.g. from ChatGPT) line breaks and indentation are content.
            if (stack.lastOrNull()?.pre == true) {
                emit(RichText.decodeEntities(raw.replace("\r\n", "\n")))
                return
            }
            var t = RichText.decodeEntities(raw.replace(spaces, " "))
            if (end == null || end == '\n') t = t.trimStart(' ')
            emit(t)
        }

        var last = 0
        for (m in tagRegex.findAll(source)) {
            text(source.substring(last, m.range.first))
            last = m.range.last + 1
            val closing = m.groupValues[1] == "/"
            val tag = m.groupValues[2].lowercase()
            if (tag == "br") { emit("\n", Style()); continue }
            if (closing) {
                if ((open[tag] ?: 0) > 0) do {
                    val left = stack.removeAt(stack.lastIndex).tag
                    open[left] = open.getValue(left) - 1
                } while (left != tag)
                if (tag in blockTags) newline()
                continue
            }
            if (tag in blockTags) newline()
            val base = current()
            var style = when (tag) {
                "b", "strong", "h1", "h2", "h3", "h4" -> base.copy(bold = true)
                "i", "em" -> base.copy(italic = true)
                "u" -> base.copy(underline = true)
                "s", "strike", "del" -> base.copy(strike = true)
                "a" -> base.copy(link = hrefRegex.find(m.groupValues[3])?.let { RichText.decodeEntities(it.groupValues[2].ifEmpty { it.groupValues[3] }) })
                else -> base
            }
            styleRegex.find(m.groupValues[3])?.let { st ->
                val css = st.groupValues[2].ifEmpty { st.groupValues[3] }.lowercase()
                if ("font-weight: bold" in css) style = style.copy(bold = true)
                if ("font-style: italic" in css) style = style.copy(italic = true)
                if ("underline" in css) style = style.copy(underline = true)
                if ("line-through" in css) style = style.copy(strike = true)
            }
            if (tag == "li") {
                val list = stack.lastOrNull()?.list
                val bullet = if (list?.tag == "ol") "${++list.counter}. " else "• "
                emit(bullet, Style())
            }
            stack += Frame(tag, style, stack.lastOrNull())
            open[tag] = (open[tag] ?: 0) + 1
        }
        text(source.substring(last))
        flush()
        while (runs.isNotEmpty()) {
            val tail = runs.last()
            val trimmed = tail.text.trimEnd('\n', ' ')
            if (trimmed.isEmpty()) runs.removeAt(runs.lastIndex) else { runs[runs.lastIndex] = tail.copy(text = trimmed); break }
        }
        return runs
    }
}
