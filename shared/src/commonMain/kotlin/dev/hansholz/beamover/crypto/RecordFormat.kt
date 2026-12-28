package dev.hansholz.beamover.crypto

/**
 * How file bytes travel once [StreamKeys] is through, separately in each direction:
 * `[u32 BE length of the ciphertext][AES-256-GCM ciphertext | tag]`, the nonce being the
 * [Crypto.nonce] of the record's number (from 0) and the AAD the 4 length bytes.
 * The platforms seal and open records themselves, with their fastest cipher.
 *
 * The two highest bits of the length say what a record holds ([RecordKind]).
 */
object RecordFormat {
    const val HEADER_SIZE = 4
    const val TAG_SIZE = Crypto.TAG_SIZE
    const val MAX_PLAIN = 64 * 1024

    /** Record size over Bluetooth, where a full record would take a second. */
    const val BLUETOOTH_PLAIN = 8 * 1024

    private const val KIND_SHIFT = 30
    private const val LENGTH_MASK = (1 shl KIND_SHIFT) - 1

    /** Bytes that follow [header]; -1 if no record has that length: then the connection counts as lost. */
    fun length(header: ByteArray): Int {
        val max = kind(header)?.maxPlain ?: return -1
        val length = header.bigEndianInt(0) and LENGTH_MASK
        return if (length in TAG_SIZE + 1..max + TAG_SIZE) length else -1
    }

    /** Null for a combination that does not exist. */
    fun kind(header: ByteArray): RecordKind? {
        val bits = header.bigEndianInt(0) ushr KIND_SHIFT
        return RecordKind.entries.firstOrNull { it.bits == bits }
    }

    /** The header of a record with [plainSize] bytes of content. */
    fun header(plainSize: Int, kind: RecordKind): ByteArray =
        ByteArray(HEADER_SIZE).also { (plainSize + TAG_SIZE or (kind.bits shl KIND_SHIFT)).toBigEndian(it, 0) }
}

enum class RecordKind(internal val bits: Int, internal val maxPlain: Int) {
    /** Bytes of the stream. */
    DATA(0, RecordFormat.MAX_PLAIN),
    /** A [dev.hansholz.beamover.core.StreamControl], not part of the stream. */
    CONTROL(1, 1024),
    /** The last record of a sender that gives up: the [dev.hansholz.beamover.core.FailureCode.wire] that says why. */
    ABORT(2, 64),
}
