package dev.hansholz.beamover.crypto

import kotlin.test.*

/** Only gives out [values] as random bytes. */
internal class ScriptedRandom(vararg values: ByteArray) : CryptoProvider {
    private val left = ArrayDeque(values.toList())
    override fun random(size: Int): ByteArray = left.removeFirst().also { check(it.size == size) }
    override fun generateKeyPair() = throw UnsupportedOperationException()
    override fun dh(privateKey: ByteArray, peerPublicKey: ByteArray) = throw UnsupportedOperationException()
    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray) = throw UnsupportedOperationException()
    override fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray) = throw UnsupportedOperationException()
}

class StreamKeysTest {
    private val vector = CryptoVectors.Stream
    private fun hex(text: String) = Hex.decode(text)!!
    private fun keys(key: String = vector.KEY, random: String) = StreamKeys(key, ScriptedRandom(hex(random)))
    private fun client(key: String = vector.KEY) = keys(key, vector.CLIENT_RANDOM).client()
    private fun server(key: String = vector.KEY) = keys(key, vector.SERVER_RANDOM).server()

    @Test fun matchesTheFixedVector() {
        val client = client()
        val server = server()
        assertEquals(vector.HELLO, Hex.lower(client.hello))
        assertEquals(StreamKeys.HELLO_SIZE, client.hello.size)
        val reply = assertNotNull(server.reply(client.hello))
        assertEquals(vector.REPLY, Hex.lower(reply))
        assertEquals(StreamKeys.REPLY_SIZE, reply.size)
        val finish = assertNotNull(client.finish(reply))
        assertEquals(vector.CONFIRMATION, Hex.lower(finish.confirmation))
        assertEquals(StreamKeys.CONFIRMATION_SIZE, finish.confirmation.size)
        val atServer = assertNotNull(server.finish(finish.confirmation))
        assertEquals(vector.CLIENT_DATA, Hex.lower(finish.keys.send))
        assertEquals(vector.SERVER_DATA, Hex.lower(finish.keys.receive))
        assertEquals(vector.CLIENT_DATA, Hex.lower(atServer.receive))
        assertEquals(vector.SERVER_DATA, Hex.lower(atServer.send))
    }

    @Test fun everyBitOfTheHandshakeCounts() {
        val hello = client().hello
        val reply = server().reply(hello)!!
        val confirmation = client().finish(reply)!!.confirmation
        for (i in hello.indices) {
            val server = server()
            val answer = server.reply(hello.flipped(i))
            // The magic and the id are checked at once; a changed random shows in the tags.
            if (i < 20) assertNull(answer, "hello $i") else {
                assertNull(client().finish(answer!!), "hello $i")
                assertNull(server.finish(confirmation), "hello $i")
            }
        }
        for (i in reply.indices) assertNull(client().finish(reply.flipped(i)), "reply $i")
        for (i in confirmation.indices) assertNull(server().also { it.reply(hello) }.finish(confirmation.flipped(i)), "confirmation $i")
        for (size in listOf(0, 1, hello.size - 1, hello.size + 1)) assertNull(server().reply(hello.copyOf(size)))
        for (size in listOf(0, 1, reply.size - 1, reply.size + 1)) assertNull(client().finish(reply.copyOf(size)))
        for (size in listOf(0, 1, 31, 33)) assertNull(server().also { it.reply(hello) }.finish(confirmation.copyOf(size)))
    }

    @Test fun onlyTheSameKeyGetsIn() {
        val other = "1f".repeat(32)
        assertNull(server(other).reply(client().hello), "another session")
        // Somebody who saw the id, but not the key.
        val client = client()
        val forged = byteArrayOf(1) + hex(vector.SERVER_RANDOM) + ByteArray(32)
        assertNull(client.finish(forged))
        assertNull(server().finish(ByteArray(32)), "no hello before")
    }

    @Test fun aRecordedClientDoesNotGetInAgain() {
        val hello = client().hello
        val confirmation = client().finish(server().reply(hello)!!)!!.confirmation
        val next = keys(random = "77".repeat(32)).server()
        assertNotNull(next.reply(hello))
        assertNull(next.finish(confirmation))
    }

    @Test fun badKeysAreRefused() {
        for (key in listOf("", "0f", "0g".repeat(32), "0f".repeat(33))) assertFailsWith<IllegalArgumentException> { StreamKeys(key, ScriptedRandom()) }
    }

    @Test fun recordLengthsAreBounded() {
        fun length(value: Int) = RecordFormat.length(ByteArray(4).also { value.toBigEndian(it, 0) })
        for (good in listOf(17, 65_552)) assertEquals(good, length(good))
        for (bad in listOf(-1, 0, 16, 65_553, Int.MAX_VALUE, Int.MIN_VALUE)) assertEquals(-1, length(bad), "$bad")
        for (kind in RecordKind.entries) {
            val header = RecordFormat.header(kind.maxPlain, kind)
            assertEquals(kind, RecordFormat.kind(header))
            assertEquals(kind.maxPlain + RecordFormat.TAG_SIZE, RecordFormat.length(header))
            assertEquals(-1, RecordFormat.length(RecordFormat.header(kind.maxPlain + 1, kind)))
        }
        assertEquals(-1, length((3 shl 30) or 17), "no such kind")
        assertEquals("000000000000000000000102", Hex.lower(Crypto.nonce(258)))
    }
}

internal fun ByteArray.flipped(index: Int, bit: Int = 0): ByteArray = copyOf().also { it[index] = (it[index].toInt() xor (1 shl bit)).toByte() }
