package dev.hansholz.beamover.core

/** The platform's Unicode normalization to NFC. Use [nfc]. */
internal expect object Nfc {
    fun normalize(text: String): String
}

/**
 * [text] with composed characters ("ä" as one code point, a Hangul syllable instead of its letters).
 * Names from a Mac's file system often arrive decomposed. Other systems then show the parts side by
 * side, and take the same name in the two spellings for two names.
 */
internal fun nfc(text: String): String = if (text.all { it.code < 0x80 }) text else Nfc.normalize(text)
