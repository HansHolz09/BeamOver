package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.core.nfc

/** Rules about offered files that do not depend on a session. */
object LocalSendFiles {
    const val DEFAULT_MIME = "application/octet-stream"
    const val TEXT_MIME = "text/plain"

    /**
     * The text of a text message, or null if the offer is a normal file transfer.
     *
     * LocalSend has no message type: it offers a single `text/…` file whose content is already in
     * `preview`, and the receiver answers 204, so no upload follows. Up to 1.18 a text of any length
     * travels that way, 1.19 stops at [MAX_INLINE_TEXT_BYTES]. BeamOver takes one above
     * [LocalSendReceiver.MAX_TEXT_BYTES] for a file, which then has to be uploaded, instead of cutting it.
     */
    fun messageOf(files: Collection<FileDto>): String? {
        val only = files.singleOrNull()?.takeIf { it.isText && it.size <= LocalSendReceiver.MAX_TEXT_BYTES } ?: return null
        return only.preview?.takeIf { Format.utf8Length(it) <= LocalSendReceiver.MAX_TEXT_BYTES }
    }

    /** The longest text LocalSend 1.19 shows as a message, in UTF-8 bytes (`message_preview.dart`). */
    const val MAX_INLINE_TEXT_BYTES = 16 * 1024

    /** True if [text] travels in the offer itself (see [LocalSendSender.textOffer]) and needs no upload. */
    fun isInlineText(text: String): Boolean = Format.utf8Length(text) <= MAX_INLINE_TEXT_BYTES

    /** Deepest folder nesting kept from a sender's path (the innermost folders stay). */
    const val MAX_PATH_DEPTH = 16

    /**
     * Turns a sender-supplied file name into a relative path that cannot leave the destination
     * folder. Folders sent by LocalSend arrive as "folder/sub/file.txt"; "..", absolute paths,
     * drive letters, backslashes, control characters and invisible ones ([Format.isNameChar]) must not survive.
     */
    fun safeRelativePath(fileName: String): String {
        val segments = nfc(fileName).split('/', '\\')
            .map { segment -> segment.filter(Format::isNameChar).trim().trimEnd('.') }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { Format.capName(it) } // file systems allow 255 bytes per name
            .takeLast(MAX_PATH_DEPTH) // the file name itself always stays
        return segments.joinToString("/").ifEmpty { "file" }
    }
}
