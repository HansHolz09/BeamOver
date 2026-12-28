package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.crypto.Sha256
import java.io.ByteArrayInputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Date
import kotlin.test.*

/** Proves the DER is a real certificate by handing it to the JDK's own X.509 implementation. */
class CertificateJvmTest {
    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun sign(tbs: ByteArray): ByteArray = Signature.getInstance("SHA256withRSA").run {
        initSign(keys.private)
        update(tbs)
        sign()
    }

    private fun parse(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    private fun build(publicKey: ByteArray, notAfter: Long = LocalSendCertificate.RECOMMENDED_NOT_AFTER): ByteArray =
        LocalSendCertificate.selfSigned(publicKey, "BeamOver Test", ByteArray(16) { (it * 17 + 200).toByte() }, LocalSendCertificate.RECOMMENDED_NOT_BEFORE, notAfter, ::sign)

    /** PKCS#1 RSAPublicKey, the form iOS exports: the content of the SubjectPublicKeyInfo's BIT STRING. */
    private fun pkcs1(): ByteArray {
        val bitString = DerNode.parse(keys.public.encoded).children[1]
        return bitString.content.copyOfRange(1, bitString.content.size)
    }

    @Test fun jdkAcceptsTheCertificate() {
        val der = build(keys.public.encoded)
        val certificate = parse(der)

        assertEquals(3, certificate.version)
        assertEquals("CN=BeamOver Test", certificate.subjectX500Principal.name)
        assertEquals(certificate.subjectX500Principal, certificate.issuerX500Principal)
        assertEquals("SHA256withRSA", certificate.sigAlgName.replace("WITH", "with"))
        assertEquals(1, certificate.serialNumber.signum())
        assertTrue(certificate.serialNumber.bitLength() <= 159)
        assertEquals(-1, certificate.basicConstraints, "no extensions, so not a CA")
        assertNull(certificate.criticalExtensionOIDs)
        assertEquals((keys.public as RSAPublicKey).modulus, (certificate.publicKey as RSAPublicKey).modulus)

        certificate.checkValidity()
        certificate.checkValidity(Date(10L * 365 * 86_400_000))
        assertEquals(LocalSendCertificate.RECOMMENDED_NOT_BEFORE * 1000, certificate.notBefore.time)
        assertEquals(LocalSendCertificate.RECOMMENDED_NOT_AFTER * 1000, certificate.notAfter.time)

        // Self-signed: the signature verifies with the certificate's own key.
        certificate.verify(certificate.publicKey)

        assertContentEquals(der, certificate.encoded, "the JDK re-encodes to the very same bytes")
        val expected = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02X".format(it) }
        assertEquals(expected, LocalSendCertificate.fingerprint(der))
    }

    @Test fun pkcs1KeyGivesTheSameCertificate() {
        val fromPkcs1 = build(pkcs1())
        assertContentEquals(build(keys.public.encoded), fromPkcs1)
        parse(fromPkcs1).run { verify(publicKey) }
        assertContentEquals(keys.public.encoded, LocalSendCertificate.subjectPublicKeyInfo(pkcs1()))
    }

    @Test fun twoStepSigningMatchesTheCallback() {
        val serial = ByteArray(16) { (it * 17 + 200).toByte() }
        val tbs = LocalSendCertificate.tbsCertificate(keys.public.encoded, "BeamOver Test", serial, LocalSendCertificate.RECOMMENDED_NOT_BEFORE, LocalSendCertificate.RECOMMENDED_NOT_AFTER)
        val der = LocalSendCertificate.assemble(tbs, sign(tbs))
        assertContentEquals(parse(der).tbsCertificate, tbs)
        assertContentEquals(build(keys.public.encoded), der)
    }

    @Test fun farFutureValidityUsesGeneralizedTime() {
        // 4096-01-01T00:00:00Z, the end of validity LocalSend 1.18 uses.
        val certificate = parse(build(keys.public.encoded, notAfter = 67_090_118_400))
        certificate.checkValidity()
        certificate.verify(certificate.publicKey)
        assertEquals(67_090_118_400_000, certificate.notAfter.time)
    }

    @Test fun tamperedCertificateFailsVerification() {
        val der = build(keys.public.encoded)
        der[der.size - 1] = (der[der.size - 1].toInt() xor 1).toByte()
        val certificate = parse(der)
        assertFails { certificate.verify(certificate.publicKey) }
    }

    @Test fun pureKotlinSha256MatchesTheJdk() {
        val random = java.util.Random(42)
        for (size in listOf(0, 1, 55, 56, 64, 1000, 100_000)) {
            val data = ByteArray(size).also(random::nextBytes)
            assertContentEquals(MessageDigest.getInstance("SHA-256").digest(data), Sha256.hash(data), "size $size")
        }
    }
}
