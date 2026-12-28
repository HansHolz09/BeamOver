package dev.hansholz.beamover.core

/**
 * Why a transfer was given up. Each platform words these in its own language. [wire] is what travels in
 * [BeamOverMessage.Failure.code] and [StreamWire.failed].
 */
enum class FailureCode(val wire: String) {
    DECLINED("declined"),
    CANCELLED_BY_RECEIVER("rx_cancel"),
    CANCELLED_BY_SENDER("tx_cancel"),
    TIMED_OUT("timeout"),
    CONNECTION_LOST("link_lost"),
    /** The device is busy with another transfer that needs the Wi-Fi radio. */
    BUSY("busy"),
    NO_DIRECT_CONNECTION("no_route"),
    /** Only on the sender itself: who answered is not the device the user chose ([dev.hansholz.beamover.crypto.WantedPeer]). */
    WRONG_DEVICE("wrong_device"),
    /** The iOS share extension handed the transfer over to the app, which offers it again. */
    CONTINUED_IN_APP("in_app"),
    /** The files in the stream are not those that were offered. */
    FILES_MISMATCH("mismatch"),
    INVALID_OFFER("bad_offer"),
    INVALID_FILE_LIST("bad_files"),
    INVALID_CHANNEL("bad_channel"),
    MISSING_ADDRESS("no_address"),
    INVALID_PORT("bad_port"),
    INVALID_ADDRESS("bad_address"),
    MISSING_WIFI("no_wifi"),
    INVALID_WIFI("bad_wifi"),
    INVALID_WIFI_PASSWORD("bad_wifi_pw"),
    /** The receiver has too little free storage for the files. */
    NO_SPACE("no_space"),
    /** The receiver got the files but could not save them. */
    NOT_SAVED("not_saved"),
    ;

    companion object {
        fun fromWire(wire: String?): FailureCode? = wire?.let { w -> entries.firstOrNull { it.wire == w } }
    }
}

/** What is wrong with a message from a peer; [failure] is what the peer and the user are told. */
enum class ValidationError(val failure: FailureCode) {
    INVALID_OFFER(FailureCode.INVALID_OFFER),
    INVALID_FILE_LIST(FailureCode.INVALID_FILE_LIST),
    INVALID_CHANNEL(FailureCode.INVALID_CHANNEL),
    MISSING_ADDRESS(FailureCode.MISSING_ADDRESS),
    INVALID_PORT(FailureCode.INVALID_PORT),
    INVALID_ADDRESS(FailureCode.INVALID_ADDRESS),
    MISSING_WIFI(FailureCode.MISSING_WIFI),
    INVALID_WIFI(FailureCode.INVALID_WIFI),
    INVALID_WIFI_PASSWORD(FailureCode.INVALID_WIFI_PASSWORD),
}
