package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.BeamOverProtocol
import dev.hansholz.beamover.core.Frames
import dev.hansholz.beamover.core.PeerInfo
import kotlin.concurrent.Volatile
import kotlin.native.HiddenFromObjC

/** What became of a frame given to [SecureChannel.receive]. */
@HiddenFromObjC
sealed interface SecureResult {
    /** Responder: send [frame], then wait for the initiator's last handshake message. */
    class Reply(val frame: ByteArray) : SecureResult

    /**
     * The handshake is complete and [peer] is who it says it is. The initiator still has to send [reply],
     * before anything it [seals][SecureChannel.seal]. [code] is what both users can compare.
     */
    class Established(val peer: PeerInfo, val code: String, val reply: ByteArray?) : SecureResult

    /** Initiator: somebody else answered. Nothing about us was sent to it; close the link. */
    class WrongDevice(val peer: PeerInfo) : SecureResult

    class Message(val message: BeamOverMessage) : SecureResult

    /** Authentic, but not a message this version knows. */
    data object Unknown : SecureResult

    /** Close the link without telling the peer why. */
    data object Failed : SecureResult
}

/**
 * The encrypted control channel between two devices: Noise_XX_P256_AESGCM_SHA256 with a committed
 * verification code, then [BeamOverMessage]s. A pure state machine; the platform carries the frames.
 *
 * Not thread-safe, with one exception: once established, one thread may [seal] while another one
 * [receive]s. Frames must be sent in the order they were sealed and received in the order they arrived:
 * a lost or swapped frame ends the channel.
 */
@HiddenFromObjC
class SecureChannel private constructor(
    private val initiator: Boolean,
    private val identity: KeyPair,
    me: PeerInfo,
    private val wanted: WantedPeer?,
    private val crypto: CryptoProvider,
) {
    private enum class State { NEW, AWAIT_FIRST, AWAIT_SECOND, AWAIT_THIRD, ESTABLISHED, CLOSED }

    @Volatile private var state = if (initiator) State.NEW else State.AWAIT_FIRST
    private val description = BeamOverProtocol.encodePeer(me)
    private val nonce = crypto.random(NONCE_SIZE)
    private var noise: NoiseXX? = NoiseXX(crypto, PROTOCOL, PROLOGUE.encodeToByteArray(), initiator, identity, KeyPair.PUBLIC_SIZE)
    private var commitment = ByteArray(0)
    private var hashAfterSecond = ByteArray(0)

    // On failure these are dropped, not zeroed: the other thread may be sealing with one of them.
    @Volatile private var sending: CipherState? = null
    @Volatile private var receiving: CipherState? = null

    val established: Boolean get() = state == State.ESTABLISHED

    /** The largest frame that may arrive next. A longer one is refused before anything is allocated for it. */
    val maxFrame: Int get() = if (established) MAX_FRAME else MAX_HANDSHAKE_FRAME

    /** The initiator's first frame; null for the responder, which waits for it. */
    fun start(): ByteArray? {
        if (!initiator) return null
        check(state == State.NEW) { "already started" }
        state = State.AWAIT_SECOND
        return handshake().write(Sha256.hash(nonce))
    }

    fun receive(frame: ByteArray): SecureResult = when (state) {
        State.AWAIT_FIRST -> receiveFirst(frame)
        State.AWAIT_SECOND -> receiveSecond(frame)
        State.AWAIT_THIRD -> receiveThird(frame)
        State.ESTABLISHED -> receiveMessage(frame)
        State.NEW, State.CLOSED -> null
    } ?: SecureResult.Failed.also { close() }

    /**
     * The frame that carries [message]. Every sealed frame has to be sent, completely and in order, so
     * seal only when nothing can cancel the sending any more; if it breaks off, close the link.
     *
     * @throws IllegalArgumentException if [message] is too large; the channel stays usable
     * @throws IllegalStateException if the channel is not established (any more)
     */
    fun seal(message: BeamOverMessage): ByteArray {
        val cipher = checkNotNull(sending) { "channel not established" }
        val body = BeamOverProtocol.encodeMessage(message)
        require(body.size <= Frames.MAX_MESSAGE) { "message too large" }
        val segments = segmentsOf(body.size)
        val out = ByteArray(body.size + segments * SEGMENT_OVERHEAD)
        var read = 0
        var written = 0
        repeat(segments) { i ->
            val size = minOf(SEGMENT_DATA, body.size - read)
            val plain = ByteArray(1 + size)
            plain[0] = if (i == segments - 1) LAST else MORE
            body.copyInto(plain, 1, read, read + size)
            val sealed = cipher.seal(NO_AAD, plain)
            out[written] = (sealed.size ushr 8).toByte()
            out[written + 1] = sealed.size.toByte()
            sealed.copyInto(out, written + 2)
            read += size
            written += 2 + sealed.size
        }
        return out
    }

    /** Forgets every key. Idempotent; [receive] gives [SecureResult.Failed] from here on. */
    fun close() {
        state = State.CLOSED
        sending = null
        receiving = null
        noise?.wipe()
        noise = null
        nonce.fill(0)
    }

    private fun handshake() = checkNotNull(noise)

    private fun receiveFirst(frame: ByteArray): SecureResult? {
        if (frame.size != FIRST_FRAME) return null
        commitment = handshake().read(frame) ?: return null
        val reply = handshake().write(nonce + description) ?: return null
        hashAfterSecond = handshake().hash
        state = State.AWAIT_THIRD
        return SecureResult.Reply(reply)
    }

    private fun receiveSecond(frame: ByteArray): SecureResult? {
        val payload = readHandshake(frame) ?: return null
        hashAfterSecond = handshake().hash
        val peer = authenticated(payload) ?: return null
        if (wanted?.accepts(peer.id) != true) {
            close()
            return SecureResult.WrongDevice(peer)
        }
        val code = code(initiatorNonce = nonce, responderNonce = payload.copyOf(NONCE_SIZE))
        val reply = handshake().write(nonce + description) ?: return null
        return established(peer, code, reply)
    }

    private fun receiveThird(frame: ByteArray): SecureResult? {
        val payload = readHandshake(frame) ?: return null
        val initiatorNonce = payload.copyOf(NONCE_SIZE)
        if (!ConstantTime.equal(Sha256.hash(initiatorNonce), commitment)) return null
        val peer = authenticated(payload) ?: return null
        return established(peer, code(initiatorNonce, responderNonce = nonce), reply = null)
    }

    private fun readHandshake(frame: ByteArray): ByteArray? {
        if (frame.size > MAX_HANDSHAKE_FRAME) return null
        return handshake().read(frame)?.takeIf { it.size > NONCE_SIZE }
    }

    /** Who sent [payload], if its description fits the static key; our own key means a reflection. */
    private fun authenticated(payload: ByteArray): PeerInfo? {
        val key = handshake().remoteStatic
        val peer = BeamOverProtocol.decodePeer(payload.copyOfRange(NONCE_SIZE, payload.size)) ?: return null
        return peer.takeIf { it.id == DeviceId.of(key) && !key.contentEquals(identity.publicKey) }
    }

    /** Bound to the handshake up to message 2, when neither side can choose its nonce any more. */
    private fun code(initiatorNonce: ByteArray, responderNonce: ByteArray): String {
        val bytes = Hkdf.derive(hashAfterSecond, initiatorNonce + responderNonce, "beamover code", 8)
        return (bytes.bigEndianLong(0).toULong() % 1_000_000u).toString().padStart(CODE_DIGITS, '0')
    }

    private fun established(peer: PeerInfo, code: String, reply: ByteArray?): SecureResult {
        val (send, receive) = handshake().split()
        noise = null
        nonce.fill(0)
        sending = send
        receiving = receive
        state = State.ESTABLISHED
        return SecureResult.Established(peer, code, reply)
    }

    private fun receiveMessage(frame: ByteArray): SecureResult? {
        val cipher = receiving ?: return null
        if (frame.size > MAX_FRAME) return null
        val body = ByteArray(frame.size)
        var read = 0
        var filled = 0
        var last = false
        while (!last) {
            if (frame.size - read < 2) return null
            val size = frame.bigEndian(read, 2).toInt()
            read += 2
            if (size > frame.size - read) return null
            val plain = cipher.open(NO_AAD, frame.copyOfRange(read, read + size)) ?: return null
            read += size
            if (plain.isEmpty()) return null
            last = when (plain[0]) {
                LAST -> true
                MORE -> false
                else -> return null
            }
            plain.copyInto(body, filled, 1)
            filled += plain.size - 1
        }
        if (read != frame.size) return null
        return BeamOverProtocol.decodeMessage(body.copyOf(filled))?.let(SecureResult::Message) ?: SecureResult.Unknown
    }

    companion object {
        internal const val PROTOCOL = "Noise_XX_P256_AESGCM_SHA256"
        internal const val PROLOGUE = "BeamOver/1"
        const val CODE_DIGITS = 6

        /** Both sides give up a handshake that is not complete after this long, as one deadline from the connection on. */
        const val HANDSHAKE_MILLIS = 10_000L

        const val MAX_HANDSHAKE_FRAME = 4096
        private const val NONCE_SIZE = 32
        private const val FIRST_FRAME = KeyPair.PUBLIC_SIZE + 32

        private const val MORE: Byte = 0
        private const val LAST: Byte = 1
        private const val SEGMENT_OVERHEAD = 2 + 1 + Crypto.TAG_SIZE
        /** A Noise message has at most 65535 bytes. */
        internal const val SEGMENT_DATA = 65_535 - 1 - Crypto.TAG_SIZE
        private val NO_AAD = ByteArray(0)

        /** The largest frame of an established channel. */
        val MAX_FRAME = Frames.MAX_MESSAGE + segmentsOf(Frames.MAX_MESSAGE) * SEGMENT_OVERHEAD

        private fun segmentsOf(size: Int) = maxOf(1, (size + SEGMENT_DATA - 1) / SEGMENT_DATA)

        /** The side that connected. [identity] and [me].id belong together. */
        fun initiator(identity: KeyPair, me: PeerInfo, wanted: WantedPeer, crypto: CryptoProvider = Crypto.provider) =
            SecureChannel(true, identity, me, wanted, crypto)

        /** The side that was connected to. */
        fun responder(identity: KeyPair, me: PeerInfo, crypto: CryptoProvider = Crypto.provider) =
            SecureChannel(false, identity, me, null, crypto)

        /**
         * Whether [frame] is the first one of a new initiator. Clients on one device (app and share
         * extension, a quick reconnect) share one Bluetooth link: there such a frame replaces the
         * link's channel. No frame of an established channel looks like it, theirs of this size begin with 0.
         */
        fun startsHandshake(frame: ByteArray): Boolean = frame.size == FIRST_FRAME && frame[0] == KeyPair.POINT_PREFIX
    }
}
