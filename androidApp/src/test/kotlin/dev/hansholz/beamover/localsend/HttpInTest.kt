package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.net.monotonicMillis
import java.io.InputStream
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HttpInTest {
    /** One byte per read, the way a client keeps a connection from timing out. */
    private class Trickle(private val bytes: ByteArray) : InputStream() {
        var given = 0
        override fun read(): Int = if (given < bytes.size) bytes[given++].toInt() else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            Thread.sleep(5)
            b[off] = read().also { if (it < 0) return -1 }.toByte()
            return 1
        }
    }

    private fun decoder(length: Int) = HttpBodyDecoder(HttpBody.ofRequest(HttpHeadReader().run {
        feed("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: $length\r\n\r\n".encodeToByteArray())
        checkNotNull(request())
    }))

    @Test fun aBodyByteByByteEndsAtItsDeadline() {
        val body = Trickle(ByteArray(10_000))
        assertFailsWith<SocketTimeoutException> { HttpIn(body).collect(decoder(10_000), 20_000, until = monotonicMillis() + 100) }
        assertTrue(body.given < 1_000)
        assertEquals("slow", HttpIn(Trickle("slow".encodeToByteArray())).collect(decoder(4), 20_000, until = monotonicMillis() + 5_000).decodeToString())
    }
}
