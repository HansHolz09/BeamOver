package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.FailureCode
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The peer sent something that is no valid record. Counts as a lost connection. */
class BrokenRecordException(cause: Throwable? = null) : IOException("broken record", cause)

/** The sender gave up and said why. */
class AbortedStreamException(val code: FailureCode?) : IOException("given up: $code")

/** One direction of [RecordFormat]: a cipher that is used again, with the next nonce for every record. */
private class RecordCipher(private val mode: Int, key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val nonce = ByteArray(Crypto.NONCE_SIZE)
    private var counter = 0L

    fun next(header: ByteArray, input: ByteArray, offset: Int, length: Int, output: ByteArray, outputOffset: Int): Int {
        counter++.toBigEndian(nonce, 4)
        cipher.init(mode, key, GCMParameterSpec(8 * RecordFormat.TAG_SIZE, nonce))
        cipher.updateAAD(header, 0, RecordFormat.HEADER_SIZE)
        return cipher.doFinal(input, offset, length, output, outputOffset)
    }
}

/**
 * Writes records to [output]. Nothing is held back: every write goes out as one or more records of up
 * to [maxPlain] bytes, so write large pieces. Not thread-safe.
 */
class RecordOutputStream(private val output: OutputStream, key: ByteArray, private val maxPlain: Int = RecordFormat.MAX_PLAIN) : OutputStream() {
    init { require(maxPlain in 1..RecordFormat.MAX_PLAIN) { "bad record size" } }

    private val cipher = RecordCipher(Cipher.ENCRYPT_MODE, key)
    private val record = ByteArray(RecordFormat.HEADER_SIZE + maxPlain + RecordFormat.TAG_SIZE)
    private val single = ByteArray(1)

    override fun write(b: Int) {
        single[0] = b.toByte()
        write(single, 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
        var at = off
        val end = off + len
        while (at < end) {
            val size = minOf(maxPlain, end - at)
            (size + RecordFormat.TAG_SIZE).toBigEndian(record, 0)
            val sealed = cipher.next(record, b, at, size, record, RecordFormat.HEADER_SIZE)
            output.write(record, 0, RecordFormat.HEADER_SIZE + sealed)
            at += size
        }
    }

    /** The last record: tells the reader that nothing more comes, and why. */
    fun abort(code: FailureCode) {
        val reason = code.wire.encodeToByteArray()
        RecordFormat.header(reason.size, RecordKind.ABORT).copyInto(record)
        output.write(record, 0, RecordFormat.HEADER_SIZE + cipher.next(record, reason, 0, reason.size, record, RecordFormat.HEADER_SIZE))
        output.flush()
    }

    override fun flush() = output.flush()
    override fun close() = output.close()
}

/**
 * Reads the records of [input] and gives out only bytes whose record was verified. Reports the end of
 * the stream where [input] ends between two records: whether that was the true end is for the content
 * to tell. Not thread-safe.
 */
class RecordInputStream(private val input: InputStream, key: ByteArray) : InputStream() {
    private val cipher = RecordCipher(Cipher.DECRYPT_MODE, key)
    private val header = ByteArray(RecordFormat.HEADER_SIZE)
    private val sealed = ByteArray(RecordFormat.MAX_PLAIN + RecordFormat.TAG_SIZE)
    // Android's cipher wants room for the tag in the output, too.
    private val plain = ByteArray(sealed.size)
    private var position = 0
    private var limit = 0
    private var broken = false

    override fun read(): Int = if (fill()) plain[position++].toInt() and 0xFF else -1

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
        if (len == 0) return 0
        if (!fill()) return -1
        val size = minOf(len, limit - position)
        plain.copyInto(b, off, position, position + size)
        position += size
        return size
    }

    override fun available(): Int = limit - position
    override fun close() = input.close()

    /** Makes sure there are verified bytes; false at the end of the stream. */
    private fun fill(): Boolean {
        if (position < limit) return true
        if (broken) throw BrokenRecordException()
        val first = readFully(header, header.size)
        if (first == 0) return false
        if (first < header.size) throw cutOff()
        val length = RecordFormat.length(header)
        val kind = RecordFormat.kind(header)
        // Moving to a second connection is only for devices that announce Caps.moves; these never do.
        if (length < 0 || kind == RecordKind.CONTROL) throw broken()
        if (readFully(sealed, length) < length) throw cutOff()
        val size = try {
            cipher.next(header, sealed, 0, length, plain, 0)
        } catch (e: GeneralSecurityException) {
            throw broken(e)
        }
        if (kind == RecordKind.ABORT) {
            broken = true
            throw AbortedStreamException(FailureCode.fromWire(plain.decodeToString(0, size)))
        }
        limit = size
        position = 0
        return true
    }

    /** How many of [length] bytes there were before [input] ended. */
    private fun readFully(into: ByteArray, length: Int): Int {
        var filled = 0
        while (filled < length) {
            val n = input.read(into, filled, length - filled)
            if (n < 0) break
            filled += n
        }
        return filled
    }

    private fun cutOff(): IOException {
        broken = true
        return EOFException("connection ended inside a record")
    }

    private fun broken(cause: Throwable? = null): IOException {
        broken = true
        return BrokenRecordException(cause)
    }
}
