package dev.hansholz.beamover.core

import kotlinx.cinterop.BetaInteropApi
import platform.Foundation.NSString
import platform.Foundation.create
import platform.Foundation.precomposedStringWithCanonicalMapping

internal actual object Nfc {
    @OptIn(BetaInteropApi::class)
    actual fun normalize(text: String): String = NSString.create(string = text).precomposedStringWithCanonicalMapping
}
