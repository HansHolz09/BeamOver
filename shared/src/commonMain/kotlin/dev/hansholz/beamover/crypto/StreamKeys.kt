package dev.hansholz.beamover.crypto

import kotlin.native.HiddenFromObjC

/** The keys of one connection, from the view of one side. See [RecordFormat]. */
@HiddenFromObjC
class RecordKeys(val send: ByteArray, val receive: ByteArray)

/**
 * The data channel's handshake for one session: both sides prove that they know [key]
 * ([dev.hansholz.beamover.core.BeamOverMessage.Offer.key]) and get fresh keys for this connection.
 * ```
 * client → server  "BOV1" | id (16) | cr (32)                       52 bytes
 * server → client  0x01 | sr (32) | HMAC(ks, "server" | cr | sr)    65 bytes
 * client → server  HMAC(kc, "client" | cr | sr)                     32 bytes
 * ```
 * Then records both ways ([RecordFormat]). Immutable and thread-safe; [client] and [server] give one
 * object per connection.
 */
@HiddenFromObjC
class StreamKeys(key: String, private val crypto: CryptoProvider = Crypto.provider) {
    private val secret = requireNotNull(Hex.decode(key)?.takeIf { it.size == Crypto.KEY_SIZE }) { "bad stream key" }
    private val id = Hkdf.derive(ByteArray(0), secret, "beamover stream id", ID_SIZE)

    fun client(): Client = Client(crypto.random(RANDOM_SIZE))
    fun server(): Server = Server(crypto.random(RANDOM_SIZE))

    /** The side that connected. */
    inner class Client internal constructor(private val random: ByteArray) {
        /** What the client sends first. */
        val hello: ByteArray = MAGIC + id + random

        /**
         * Checks the server's answer; null if it does not know the key, then close the connection.
         * Of several connections only one may get the [Finish.confirmation]: the server commits to it.
         */
        fun finish(reply: ByteArray): Finish? {
            if (reply.size != REPLY_SIZE || reply[0] != ACCEPT) return null
            val serverRandom = reply.copyOfRange(1, 1 + RANDOM_SIZE)
            val schedule = Schedule(random, serverRandom)
            if (!ConstantTime.equal(reply.copyOfRange(1 + RANDOM_SIZE, REPLY_SIZE), schedule.serverTag)) return null
            return Finish(schedule.clientTag, RecordKeys(send = schedule.clientData, receive = schedule.serverData))
        }
    }

    /** What the client sends last, and the keys for the records that follow. */
    class Finish(val confirmation: ByteArray, val keys: RecordKeys)

    /** The side that listens. */
    inner class Server internal constructor(private val random: ByteArray) {
        private var schedule: Schedule? = null

        /** The answer to a client's hello; null if it is for another session, then close the connection. */
        fun reply(hello: ByteArray): ByteArray? {
            if (hello.size != HELLO_SIZE || !ConstantTime.equal(hello.copyOf(HELLO_SIZE - RANDOM_SIZE), MAGIC + id)) return null
            val next = Schedule(hello.copyOfRange(HELLO_SIZE - RANDOM_SIZE, HELLO_SIZE), random)
            schedule = next
            return byteArrayOf(ACCEPT) + random + next.serverTag
        }

        /** Checks what the client sent last; null if it does not know the key. Only now this is the peer's connection. */
        fun finish(confirmation: ByteArray): RecordKeys? {
            val schedule = schedule ?: return null
            if (!ConstantTime.equal(confirmation, schedule.clientTag)) return null
            return RecordKeys(send = schedule.serverData, receive = schedule.clientData)
        }
    }

    private inner class Schedule(clientRandom: ByteArray, serverRandom: ByteArray) {
        private val randoms = clientRandom + serverRandom
        private val prk = Hkdf.extract(salt = randoms, ikm = secret)
        val serverTag = Hmac.sha256(expand("server confirm"), "server".encodeToByteArray() + randoms)
        val clientTag = Hmac.sha256(expand("client confirm"), "client".encodeToByteArray() + randoms)
        val clientData = expand("client data")
        val serverData = expand("server data")

        private fun expand(info: String) = Hkdf.expand(prk, info.encodeToByteArray(), Crypto.KEY_SIZE)
    }

    companion object {
        const val HELLO_SIZE = 52
        const val REPLY_SIZE = 65
        const val CONFIRMATION_SIZE = 32
        private const val ID_SIZE = 16
        private const val RANDOM_SIZE = 32
        private const val ACCEPT: Byte = 0x01
        private val MAGIC = "BOV1".encodeToByteArray()
    }
}
