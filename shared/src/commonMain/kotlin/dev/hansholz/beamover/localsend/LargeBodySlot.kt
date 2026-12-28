package dev.hansholz.beamover.localsend

/**
 * Lets one connection at a time buffer an offer larger than [LocalSendReceiver.LARGE_BODY_BYTES]: anyone on the
 * network can send one, and several at once would exhaust the memory of a phone.
 *
 * Not thread-safe: guard it with the lock of the [LocalSendReceiver].
 */
class LargeBodySlot {
    /** Compared with ==: every pass from Swift wraps the same object anew. */
    private var owner: Any? = null

    /**
     * To be asked before a body grows beyond the limit, or when its Content-Length says it will. False: answer
     * [LocalSendReceiver.bodySlotTaken]. [connection] may ask again.
     */
    fun acquire(connection: Any): Boolean {
        if (owner == null) owner = connection
        return owner == connection
    }

    /** Once the body was parsed ([LocalSendReceiver.prepareUpload] returned) or the connection is gone. */
    fun release(connection: Any) {
        if (owner == connection) owner = null
    }
}
