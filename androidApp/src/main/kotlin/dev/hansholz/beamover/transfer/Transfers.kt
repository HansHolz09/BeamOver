package dev.hansholz.beamover.transfer

import dev.hansholz.beamover.core.FileMeta

enum class Phase { ASK, CONNECTING, WAITING, JOINING, TRANSFERRING, DONE, FAILED }

/** What the users of both devices can compare: [code] is the same on both unless somebody is in between. */
data class CodeCheck(
    val code: String,
    /** The other device is new, but has the name of a known one. */
    val isNamesake: Boolean = false,
) {
    /** "123 456" */
    val spaced: String get() = code.chunked(3).joinToString(" ")

    /** "1 2 3 4 5 6": read aloud digit by digit, not as one large number. */
    val spelled: String get() = code.toList().joinToString(" ")
}

/** [note] replaces the live statistics while bytes move, e.g. "via Bluetooth". On a question it is a warning. */
data class TransferState(
    val phase: Phase,
    val detail: String,
    val progress: Float? = null,
    val note: String? = null,
    val check: CodeCheck? = null,
) {
    val isFinished get() = phase == Phase.DONE || phase == Phase.FAILED
}

/** [senderKeys]: the keys the sender's bubble may have in the device list, so the card can assemble out of it. */
data class IncomingTransfer(
    /** Unique among all senders, unlike the id a sender gives its session. */
    val sessionId: String,
    val from: String,
    val files: List<FileMeta>,
    val state: TransferState,
    val senderKeys: List<String> = emptyList(),
    /** The sender can prove who it is next time, so accepting may trust it. */
    val trustable: Boolean = false,
    /** The sender can be recognized again. */
    val blockable: Boolean = false,
    /** Strangers have asked too often: shown without a sound. */
    val isQuiet: Boolean = false,
)
