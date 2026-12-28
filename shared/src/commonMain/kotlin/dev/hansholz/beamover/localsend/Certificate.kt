package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.crypto.Hex
import dev.hansholz.beamover.crypto.Sha256
import kotlin.native.HiddenFromObjC

/** Signs the DER of a tbsCertificate with the device's RSA private key (PKCS#1 v1.5 padding, SHA-256). */
@HiddenFromObjC
fun interface CertificateSigner {
    fun sign(tbsCertificate: ByteArray): ByteArray
}

/**
 * Builds the self-signed X.509 certificate that is BeamOver's LocalSend identity.
 *
 * LocalSend never chains to an authority: a peer is identified by the SHA-256 of its certificate
 * ([fingerprint]), which only has to parse, be within its validity and verify against its own key.
 * The shape is that of LocalSend 1.9–1.17: version 3, RSA key, sha256WithRSAEncryption, subject equal
 * to issuer, no extensions.
 *
 * The private key stays with the platform. Either pass a [CertificateSigner] to [selfSigned], or
 * do it in two steps: [tbsCertificate], sign those bytes, [assemble].
 */
object LocalSendCertificate {
    /** 1975-01-01T00:00:00Z, as LocalSend 1.18: far in the past, for peers whose clock is wrong. */
    const val RECOMMENDED_NOT_BEFORE = 157_766_400L

    /** 2049-12-31T23:59:59Z, the last moment that still encodes as UTCTime, the date form every TLS stack reads. */
    const val RECOMMENDED_NOT_AFTER = 2_524_607_999L

    private const val OID_RSA_ENCRYPTION = "1.2.840.113549.1.1.1"
    private const val OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11"
    private const val OID_COMMON_NAME = "2.5.4.3"

    /** X.509 limits serial numbers to 20 octets; rustls-webpki (LocalSend 1.18) rejects longer ones. */
    private const val MAX_SERIAL_BYTES = 20

    /**
     * The to-be-signed part of the certificate.
     *
     * @param publicKey the RSA public key, either as SubjectPublicKeyInfo DER (Java's
     *   `PublicKey.getEncoded()`) or as PKCS#1 RSAPublicKey DER (iOS `SecKeyCopyExternalRepresentation`).
     * @param commonName used for both subject and issuer.
     * @param serial big-endian magnitude of the serial number, 1 to 20 bytes. It is encoded as a
     *   positive integer; use random bytes.
     * @param notBeforeEpochSeconds start of validity in Unix seconds, see [RECOMMENDED_NOT_BEFORE].
     * @param notAfterEpochSeconds end of validity in Unix seconds, see [RECOMMENDED_NOT_AFTER].
     * @throws IllegalArgumentException if the key is in neither format, or if an argument is out of range.
     */
    @Throws(IllegalArgumentException::class)
    fun tbsCertificate(
        publicKey: ByteArray,
        commonName: String,
        serial: ByteArray,
        notBeforeEpochSeconds: Long,
        notAfterEpochSeconds: Long,
    ): ByteArray {
        require(commonName.isNotEmpty()) { "common name is empty" }
        require(notBeforeEpochSeconds < notAfterEpochSeconds) { "validity ends before it starts" }
        val name = Der.sequence(Der.set(Der.sequence(Der.oid(OID_COMMON_NAME), Der.utf8String(commonName))))
        return Der.sequence(
            Der.explicit(0, Der.unsignedInteger(byteArrayOf(2))), // version 3
            Der.unsignedInteger(positiveSerial(serial)),
            signatureAlgorithm(),
            name,
            Der.sequence(Der.time(notBeforeEpochSeconds), Der.time(notAfterEpochSeconds)),
            name,
            subjectPublicKeyInfo(publicKey),
        )
    }

    /**
     * Joins a [tbsCertificate] and the signature over exactly those bytes into the certificate DER.
     * @param signature the raw RSA signature (as long as the modulus), not wrapped in any structure.
     */
    @Throws(IllegalArgumentException::class)
    fun assemble(tbsCertificate: ByteArray, signature: ByteArray): ByteArray {
        require(signature.isNotEmpty()) { "signature is empty" }
        val header = Der.header(tbsCertificate, 0)
        require(header != null && header.tag == Der.TAG_SEQUENCE && header.end == tbsCertificate.size) { "not a tbsCertificate" }
        return Der.sequence(tbsCertificate, signatureAlgorithm(), Der.bitString(signature))
    }

    /** [tbsCertificate], [signer], [assemble] in one call. */
    @Throws(IllegalArgumentException::class)
    fun selfSigned(
        publicKey: ByteArray,
        commonName: String,
        serial: ByteArray,
        notBeforeEpochSeconds: Long,
        notAfterEpochSeconds: Long,
        signer: CertificateSigner,
    ): ByteArray {
        val tbs = tbsCertificate(publicKey, commonName, serial, notBeforeEpochSeconds, notAfterEpochSeconds)
        return assemble(tbs, signer.sign(tbs))
    }

    /**
     * The LocalSend fingerprint of a certificate: SHA-256 over its DER bytes as uppercase hex.
     * Uppercase is what both generations produce (1.17: `calculateHashOfCertificate`, 1.18:
     * `fingerprint_from_cert_der`); 1.17 compares fingerprints case-sensitively.
     */
    fun fingerprint(certificateDer: ByteArray): String = Hex.upper(Sha256.hash(certificateDer))

    /** True if both name the same certificate. Compares without regard to case, as 1.18 does. */
    fun sameFingerprint(a: String?, b: String?): Boolean =
        a != null && b != null && a.isNotEmpty() && a.equals(b, ignoreCase = true)

    /**
     * Returns [publicKey] as SubjectPublicKeyInfo DER. A key that already is one is returned
     * unchanged, a bare PKCS#1 RSAPublicKey is wrapped with the rsaEncryption algorithm identifier.
     */
    @Throws(IllegalArgumentException::class)
    fun subjectPublicKeyInfo(publicKey: ByteArray): ByteArray {
        val outer = Der.header(publicKey, 0)
        require(outer != null && outer.tag == Der.TAG_SEQUENCE && outer.end == publicKey.size) { "public key is not DER" }
        val first = Der.header(publicKey, outer.contentStart)
        require(first != null && first.end <= outer.end) { "public key is not DER" }
        return when (first.tag) {
            // SubjectPublicKeyInfo ::= SEQUENCE { algorithm SEQUENCE, subjectPublicKey BIT STRING }
            Der.TAG_SEQUENCE -> {
                val key = Der.header(publicKey, first.end)
                require(key != null && key.tag == Der.TAG_BIT_STRING && key.end == outer.end) { "malformed SubjectPublicKeyInfo" }
                publicKey
            }
            // RSAPublicKey ::= SEQUENCE { modulus INTEGER, publicExponent INTEGER }
            Der.TAG_INTEGER -> {
                val exponent = Der.header(publicKey, first.end)
                require(exponent != null && exponent.tag == Der.TAG_INTEGER && exponent.end == outer.end) { "malformed RSAPublicKey" }
                Der.sequence(Der.sequence(Der.oid(OID_RSA_ENCRYPTION), Der.nullValue()), Der.bitString(publicKey))
            }
            else -> throw IllegalArgumentException("unsupported public key format")
        }
    }

    private fun signatureAlgorithm(): ByteArray = Der.sequence(Der.oid(OID_SHA256_WITH_RSA), Der.nullValue())

    private fun positiveSerial(serial: ByteArray): ByteArray {
        require(serial.isNotEmpty() && serial.size <= MAX_SERIAL_BYTES) { "serial must have 1 to $MAX_SERIAL_BYTES bytes" }
        val out = serial.copyOf()
        // Clearing the top bit keeps the DER encoding within 20 octets, as no sign octet is needed.
        out[0] = (out[0].toInt() and 0x7F).toByte()
        if (out.all { it.toInt() == 0 }) out[out.size - 1] = 1
        return out
    }
}
