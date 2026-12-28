package dev.hansholz.beamover.core

import java.text.Normalizer

internal actual object Nfc {
    actual fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
}
