package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.crypto.Hex
import dev.hansholz.beamover.crypto.Sha256
import kotlin.test.*

/** A minimal DER reader, independent of the encoder under test. */
internal class DerNode(val tag: Int, val content: ByteArray) {
    val children: List<DerNode> by lazy { if (tag and 0x20 != 0) parseAll(content) else emptyList() }
    val text: String get() = content.decodeToString()

    companion object {
        fun parse(bytes: ByteArray): DerNode = parseAll(bytes).single()

        fun parseAll(bytes: ByteArray): List<DerNode> {
            val nodes = ArrayList<DerNode>()
            var position = 0
            while (position < bytes.size) {
                val tag = bytes[position++].toInt() and 0xFF
                var length = bytes[position++].toInt() and 0xFF
                if (length >= 0x80) {
                    val count = length and 0x7F
                    assertTrue(count in 1..4, "definite length expected")
                    length = 0
                    repeat(count) { length = (length shl 8) or (bytes[position++].toInt() and 0xFF) }
                    assertTrue(length >= 0x80, "length must use the short form when it fits")
                }
                assertTrue(position + length <= bytes.size, "content exceeds input")
                nodes += DerNode(tag, bytes.copyOfRange(position, position + length))
                position += length
            }
            return nodes
        }
    }
}

internal fun hex(text: String): ByteArray = text.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class CertificateTest {
    // A syntactically valid PKCS#1 RSAPublicKey with a tiny modulus; the builder never does maths on it.
    private val pkcs1 = hex("300b 0204 00c0ffee 0203 010001")
    private val spki = hex("301f 300d 0609 2a864886f70d010101 0500 030e 00 300b 0204 00c0ffee 0203 010001")
    private val signature = ByteArray(8) { (0xA0 + it).toByte() }

    private fun certificate(key: ByteArray = pkcs1, notBefore: Long = LocalSendCertificate.RECOMMENDED_NOT_BEFORE, notAfter: Long = LocalSendCertificate.RECOMMENDED_NOT_AFTER) =
        LocalSendCertificate.selfSigned(key, "BeamOver", byteArrayOf(0x12, 0x34), notBefore, notAfter) { signature }

    @Test fun certificateStructure() {
        var signedBytes = ByteArray(0)
        val der = LocalSendCertificate.selfSigned(pkcs1, "BeamOver Gerät", byteArrayOf(0x12, 0x34), 157_766_400, 2_524_607_999) {
            signedBytes = it
            signature
        }
        val certificate = DerNode.parse(der)
        assertEquals(0x30, certificate.tag)
        val (tbs, algorithm, signatureBits) = certificate.children
        // The signer saw exactly the tbsCertificate that ended up in the certificate.
        assertEquals(DerNode.parse(signedBytes).content.toList(), tbs.content.toList())

        val sha256WithRsa = hex("2a864886f70d01010b")
        assertContentEquals(sha256WithRsa, algorithm.children[0].content)
        assertEquals(0x05, algorithm.children[1].tag)
        assertEquals(0x03, signatureBits.tag)
        assertContentEquals(byteArrayOf(0) + signature, signatureBits.content)

        val (version, serial, innerAlgorithm, issuer, validity, subject, keyInfo) = tbs.children
        assertEquals(7, tbs.children.size, "no extensions")
        assertEquals(0xA0, version.tag)
        assertContentEquals(byteArrayOf(2), version.children.single().content)
        assertEquals(0x02, serial.tag)
        assertContentEquals(byteArrayOf(0x12, 0x34), serial.content)
        assertContentEquals(sha256WithRsa, innerAlgorithm.children[0].content)

        assertContentEquals(issuer.content, subject.content)
        val attribute = subject.children.single().children.single()
        assertEquals(0x31, subject.children.single().tag)
        assertContentEquals(hex("550403"), attribute.children[0].content)
        assertEquals(0x0C, attribute.children[1].tag)
        assertEquals("BeamOver Gerät", attribute.children[1].text)

        assertEquals(listOf(0x17, 0x17), validity.children.map { it.tag })
        assertEquals("750101000000Z", validity.children[0].text)
        assertEquals("491231235959Z", validity.children[1].text)

        assertContentEquals(DerNode.parse(spki).content, keyInfo.content)
    }

    private operator fun <T> List<T>.component6(): T = this[5]
    private operator fun <T> List<T>.component7(): T = this[6]

    @Test fun bothPublicKeyFormatsGiveTheSameCertificate() {
        assertContentEquals(certificate(pkcs1), certificate(spki))
        assertContentEquals(spki, LocalSendCertificate.subjectPublicKeyInfo(pkcs1))
        assertContentEquals(spki, LocalSendCertificate.subjectPublicKeyInfo(spki))
    }

    @Test fun realSizedKeyNeedsLongFormLengths() {
        // 2048-bit modulus: 0x00 + 256 bytes, exponent 65537.
        val modulus = ByteArray(257) { if (it == 0) 0 else (it or 0x80).toByte() }
        val key = hex("3082010a 02820101") + modulus + hex("0203010001")
        val info = DerNode.parse(LocalSendCertificate.subjectPublicKeyInfo(key))
        assertContentEquals(hex("2a864886f70d010101"), info.children[0].children[0].content)
        assertContentEquals(byteArrayOf(0) + key, info.children[1].content)
        val der = LocalSendCertificate.selfSigned(key, "BeamOver", ByteArray(16) { 0xFF.toByte() }, 0, 1) { ByteArray(256) { 1 } }
        val tbs = DerNode.parse(der).children[0]
        // The serial stays positive without growing beyond the bytes given.
        assertEquals(16, tbs.children[1].content.size)
        assertEquals(0x7F, tbs.children[1].content[0].toInt())
    }

    @Test fun datesOutsideUtcTimeRangeUseGeneralizedTime() {
        // 2050-01-01T00:00:00Z and 4096-01-01T00:00:00Z
        val validity = DerNode.parse(certificate(notBefore = -631_152_001, notAfter = 67_090_118_400)).children[0].children[4]
        assertEquals(listOf(0x18, 0x18), validity.children.map { it.tag })
        assertEquals("19491231235959Z", validity.children[0].text)
        assertEquals("40960101000000Z", validity.children[1].text)
        val edge = DerNode.parse(certificate(notBefore = -631_152_000, notAfter = 2_524_608_000)).children[0].children[4]
        assertEquals("500101000000Z", edge.children[0].text)
        assertEquals("20500101000000Z", edge.children[1].text)
    }

    @Test fun civilTimeHandlesLeapDays() {
        fun format(seconds: Long) = CivilTime.fromEpochSeconds(seconds).run { "$year-$month-$day $hour:$minute:$second" }
        assertEquals("1970-1-1 0:0:0", format(0))
        assertEquals("2000-2-29 12:34:56", format(951_827_696))
        assertEquals("2024-2-29 23:59:59", format(1_709_251_199))
        assertEquals("2024-3-1 0:0:0", format(1_709_251_200))
        assertEquals("2100-3-1 0:0:0", format(4_107_542_400))
        assertEquals("1969-12-31 23:59:59", format(-1))
    }

    @Test fun invalidInputIsRejected() {
        assertFailsWith<IllegalArgumentException> { certificate(key = byteArrayOf(1, 2, 3)) }
        assertFailsWith<IllegalArgumentException> { certificate(key = hex("3003 040100")) }
        assertFailsWith<IllegalArgumentException> { certificate(key = pkcs1 + byteArrayOf(0)) }
        assertFailsWith<IllegalArgumentException> { certificate(notBefore = 10, notAfter = 10) }
        assertFailsWith<IllegalArgumentException> { LocalSendCertificate.tbsCertificate(pkcs1, "", byteArrayOf(1), 0, 1) }
        assertFailsWith<IllegalArgumentException> { LocalSendCertificate.tbsCertificate(pkcs1, "BeamOver", ByteArray(0), 0, 1) }
        assertFailsWith<IllegalArgumentException> { LocalSendCertificate.tbsCertificate(pkcs1, "BeamOver", ByteArray(21), 0, 1) }
        assertFailsWith<IllegalArgumentException> { LocalSendCertificate.assemble(byteArrayOf(1, 2), signature) }
        assertFailsWith<IllegalArgumentException> { LocalSendCertificate.assemble(LocalSendCertificate.tbsCertificate(pkcs1, "BeamOver", byteArrayOf(1), 0, 1), ByteArray(0)) }
    }

    @Test fun zeroSerialBecomesOne() {
        val tbs = DerNode.parse(LocalSendCertificate.tbsCertificate(pkcs1, "BeamOver", ByteArray(4), 0, 1))
        assertContentEquals(byteArrayOf(1), tbs.children[1].content)
    }

    @Test fun fingerprintIsUppercaseSha256OfTheDer() {
        val der = certificate()
        val fingerprint = LocalSendCertificate.fingerprint(der)
        assertEquals(Hex.upper(Sha256.hash(der)), fingerprint)
        assertEquals(64, fingerprint.length)
        assertEquals(fingerprint.uppercase(), fingerprint)
        assertTrue(LocalSendCertificate.sameFingerprint(fingerprint, fingerprint.lowercase()))
        assertFalse(LocalSendCertificate.sameFingerprint(fingerprint, null))
        assertFalse(LocalSendCertificate.sameFingerprint("", ""))
    }
}
