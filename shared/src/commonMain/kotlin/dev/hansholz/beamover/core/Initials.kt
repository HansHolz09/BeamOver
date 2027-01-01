package dev.hansholz.beamover.core

/**
 * The one or two characters on the avatar of a device. Names are whatever people type or systems make up ("Ben’s iPhone",
 * "iPhone de Marie", "Pixel 9 Pro", "DESKTOP-4F7K2L1", "🔥 Anna"), so what gives an initial is decided word by word:
 *
 * - Two words give one letter each, a single word its first two, or those of its parts: "OnePlus" is "OP".
 * - An apostrophe belongs to its word: "Ben’s iPhone" is "BI", "O’Connor" is "OC".
 * - What is in brackets counts only if the rest has fewer than two words: "Anna Lee (Work)" is "AL", "iPhone (Jan)" is "IJ".
 * - Small words in between are passed over: "iPhone von Franz" is "IF", "iPad d’Émilie" is "IÉ".
 * - A number is never cut: "Pixel 9" is "P9", but "iPhone 15" is "IP", as "I1" would be another phone.
 * - Emoji and symbols count only if there is nothing else.
 * - Chinese, Japanese and Korean names keep their first two characters, Arabic letters are not joined to a word.
 */
object Initials {
    fun of(name: String): String {
        val signs = read(nfc(name).replace("<3", " "))
        val all = words(signs)
        val words = choose(all)
        val first = words.firstOrNull() ?: return fallback(all, signs)
        if (first.signs[0].isWide) return first.signs.takeWhile { it.isWide }.take(2).joinToString("") { it.text }
        val initial = first.signs[0]
        val second = words.getOrNull(1)?.signs?.get(0) ?: first.second()
        return when {
            second == null -> initial.capital()
            // Side by side they would join and read as a word. Its other letters are no initials there either.
            initial.isArabic && second.isArabic -> if (words.size == 1) initial.text else initial.text + ZWNJ + second.text
            else -> initial.capital() + second.capital()
        }
    }

    private enum class Kind { LETTER, DIGIT, SYMBOL, APOSTROPHE, OPEN, CLOSE, BREAK }

    /** One character as a person sees it, with its accents, vowel signs or emoji parts. */
    private class Sign(val text: String, val kind: Kind, val code: Int) {
        val isWide get() = kind == Kind.LETTER && WIDE.any { code in it }
        val isArabic get() = kind == Kind.LETTER && ARABIC.any { code in it }

        /** The title case, as it leaves Georgian as it is; "ß" becomes "S", not "SS". */
        fun capital(): String = text[0].titlecase()[0] + text.substring(1)
    }

    private class Word(val signs: List<Sign>, val inBrackets: Boolean, val isSmall: Boolean) {
        /** Starts with a number of several digits. */
        val isNumber = signs[0].kind == Kind.DIGIT && signs.getOrNull(1)?.kind == Kind.DIGIT

        /** The start of the second part of "OnePlus" and "iPhone", otherwise the second character. */
        fun second(): Sign? {
            val hump = (1 until signs.size).firstOrNull { signs[it].text[0].isUpperCase() && signs[it - 1].text[0].isLowerCase() }
            val next = signs.getOrNull(hump ?: 1) ?: return null
            return next.takeUnless { it.kind == Kind.DIGIT && signs.getOrNull(2)?.kind == Kind.DIGIT }
        }
    }

    /** At most two words, in the order of the name. */
    private fun choose(all: List<Word>): List<Word> {
        val named = all.filterNot { it.isNumber }
        val telling = named.filterNot { it.isSmall }.takeIf { it.size > 1 } ?: named
        val (inside, outside) = telling.partition { it.inBrackets }
        val chosen = (outside + inside).take(2)
        return telling.filter { it in chosen }
    }

    private fun fallback(all: List<Word>, signs: List<Sign>): String =
        all.firstOrNull()?.signs?.takeWhile { it.kind == Kind.DIGIT }?.take(2)?.joinToString("") { it.text }
            ?: signs.firstOrNull { it.kind == Kind.SYMBOL }?.text
            ?: "?"

    private fun words(signs: List<Sign>): List<Word> {
        val words = ArrayList<Word>()
        val word = ArrayList<Sign>()
        var depth = 0
        // Where the word goes on after its first apostrophe.
        var elided = 0

        fun end() {
            if (word.isNotEmpty()) {
                fun text(count: Int) = word.take(count).joinToString("") { it.text }
                val later = words.isNotEmpty()
                val start = elided.takeIf { later && it in 1 until word.size && text(it) in ELIDED } ?: 0
                words += Word(word.drop(start), depth > 0, isSmall = later && text(word.size) in SMALL)
            }
            word.clear()
            elided = 0
        }
        for (sign in signs) when (sign.kind) {
            Kind.LETTER, Kind.DIGIT -> word += sign
            Kind.APOSTROPHE -> if (elided == 0) elided = word.size
            Kind.OPEN -> { end(); depth++ }
            Kind.CLOSE -> { end(); if (depth > 0) depth-- }
            Kind.SYMBOL, Kind.BREAK -> end()
        }
        end()
        return words
    }

    private fun read(name: String): List<Sign> {
        val signs = ArrayList<Sign>()
        var i = 0

        fun codeAt(at: Int): Int = when {
            at >= name.length -> 0
            name[at].isHighSurrogate() && at + 1 < name.length && name[at + 1].isLowSurrogate() ->
                0x10000 + ((name[at].code - 0xD800) shl 10) + (name[at + 1].code - 0xDC00)
            else -> name[at].code
        }
        fun length(code: Int) = if (code > 0xFFFF) 2 else 1

        while (i < name.length) {
            val start = i
            val code = codeAt(i)
            i += length(code)
            var kind = kindOf(code)
            if (kind == null) continue
            if (code in FLAG_LETTERS && codeAt(i) in FLAG_LETTERS) i += 2
            val text = StringBuilder(name.substring(start, i))
            while (i < name.length) {
                val next = codeAt(i)
                val joins = next == ZWJ.code && kind == Kind.SYMBOL && kindOf(codeAt(i + 1)) == Kind.SYMBOL
                // "प्रि" is one character: the sign in its middle ties two consonants together.
                val tied = kind == Kind.LETTER && text.last() in VIRAMAS && kindOf(next) == Kind.LETTER
                val end = when {
                    joins -> i + 1 + length(codeAt(i + 1))
                    tied || isAttached(next) -> i + length(next)
                    else -> break
                }
                if (next == KEYCAP) kind = Kind.SYMBOL
                // Heaps of accents ("Z̷̢͛a̶l̴g̵o̸") would run over the avatar.
                if (kind == Kind.SYMBOL || text.length < MAX_LETTER) text.append(name, i, end)
                i = end
            }
            signs += Sign(text.toString(), kind!!, code)
        }
        return signs
    }

    private fun isAttached(code: Int): Boolean = code in SKIN_TONES || code in FLAG_TAGS ||
        code in 1..0xFFFF && when (code.toChar().category) {
            CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK -> true
            else -> false
        }

    /** Null for what is invisible and doesn't end a word. */
    private fun kindOf(code: Int): Kind? {
        // Beyond the first 65,536 characters are emoji, rare Chinese characters and letters in fancy styles.
        if (code > 0xFFFF) return if (code in 0x1F000..0x1FFFF) Kind.SYMBOL else if (code >= 0xE0000) null else Kind.LETTER
        val c = code.toChar()
        if (c in APOSTROPHES) return Kind.APOSTROPHE
        return when (c.category) {
            CharCategory.UPPERCASE_LETTER, CharCategory.LOWERCASE_LETTER, CharCategory.TITLECASE_LETTER,
            CharCategory.MODIFIER_LETTER, CharCategory.OTHER_LETTER, CharCategory.LETTER_NUMBER -> Kind.LETTER
            CharCategory.DECIMAL_DIGIT_NUMBER -> Kind.DIGIT
            CharCategory.OTHER_SYMBOL, CharCategory.CURRENCY_SYMBOL -> Kind.SYMBOL
            CharCategory.START_PUNCTUATION -> if (c in LOW_QUOTES) Kind.BREAK else Kind.OPEN
            CharCategory.END_PUNCTUATION -> Kind.CLOSE
            CharCategory.FORMAT, CharCategory.NON_SPACING_MARK, CharCategory.ENCLOSING_MARK, CharCategory.COMBINING_SPACING_MARK -> null
            else -> Kind.BREAK
        }
    }

    private const val ZWNJ = '\u200C'
    private const val ZWJ = '\u200D'
    private const val KEYCAP = 0x20E3
    private const val MAX_LETTER = 6

    private const val APOSTROPHES = "'\u2019\u2018\u201B\u02BC\u02BB`\u00B4\u2032\uFF07"
    private const val LOW_QUOTES = "\u201A\u201E"

    /** The Indic signs that tie two consonants together. */
    private const val VIRAMAS = "\u094D\u09CD\u0A4D\u0ACD\u0B4D\u0C4D\u0CCD\u0D4D"

    private val FLAG_LETTERS = 0x1F1E6..0x1F1FF
    private val SKIN_TONES = 0x1F3FB..0x1F3FF
    private val FLAG_TAGS = 0xE0020..0xE007F

    private val WIDE = listOf(0x1100..0x11FF, 0x3005..0x3007, 0x3040..0x30FF, 0x3130..0x318F, 0x3400..0x9FFF, 0xAC00..0xD7AF, 0xF900..0xFAFF, 0xFF66..0xFF9F, 0x20000..0x3FFFF)
    private val ARABIC = listOf(0x0600..0x077F, 0x08A0..0x08FF, 0xFB50..0xFDFF, 0xFE70..0xFEFE)

    /** Between the device and its owner ("iPhone de Marie"), or between two names. Only in lower case: "Van" may be a name. */
    private val SMALL = setOf(
        "von", "vom", "der", "die", "das", "dem", "den", "des", "und", "im", "of", "the", "and", "de", "du", "la", "le", "les", "et",
        "del", "el", "los", "las", "y", "di", "da", "do", "dos", "della", "dello", "dei", "degli", "delle", "e", "van", "het", "en", "n",
    )

    /** The same with an apostrophe: "iPhone d’Anna", "Mac dell’ufficio". */
    private val ELIDED = setOf("d", "l", "dell", "all", "un")
}
