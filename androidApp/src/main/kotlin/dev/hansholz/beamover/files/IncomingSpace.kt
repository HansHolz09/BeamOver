package dev.hansholz.beamover.files

/** What the accepted receives still have to write: a further offer has to fit next to them. */
internal class IncomingSpace(private val hasRoom: (Long) -> Boolean = Downloads::hasRoom) {
    private val missing = HashMap<String, Long>()

    @Synchronized fun fits(bytes: Long): Boolean = hasRoom(bytes + missing.values.sum())

    /** False if they do not fit (any more). Ends with [release]. */
    @Synchronized fun reserve(key: String, bytes: Long): Boolean = fits(bytes).also { if (it) missing[key] = bytes }

    @Synchronized fun missing(key: String, bytes: Long) {
        if (key in missing) missing[key] = bytes
    }

    @Synchronized fun release(key: String) { missing.remove(key) }
}
