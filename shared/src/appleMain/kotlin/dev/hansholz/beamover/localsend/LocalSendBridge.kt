// Called from the Swift apps through the Kotlin framework, which the IDE cannot see.
@file:Suppress("unused")

package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.toByteArray
import dev.hansholz.beamover.core.toNSData
import platform.Foundation.NSData

/**
 * Swift-friendly entry points to the LocalSend core. Swift sees a Kotlin ByteArray as
 * `KotlinByteArray`, so everything that crosses the boundary often is offered with NSData here.
 * For the rest, [data] and [bytes] convert in either direction.
 */
object LocalSendBridge {
    fun data(bytes: ByteArray): NSData = bytes.toNSData()
    fun bytes(data: NSData): ByteArray = data.toByteArray()

    /** See [DeviceInfo.local] (its companion is hidden from Swift). */
    fun local(alias: String, deviceModel: String?, deviceType: DeviceType, fingerprint: String, port: Int, https: Boolean, beamOverId: String?): DeviceInfo =
        DeviceInfo.local(alias, deviceModel, deviceType, fingerprint, port, https, beamOverId)

    /** See [LocalSendCertificate.tbsCertificate]. Null if the key or an argument is unusable. */
    fun tbsCertificate(publicKey: NSData, commonName: String, serial: NSData, notBeforeEpochSeconds: Long, notAfterEpochSeconds: Long): NSData? =
        runCatching {
            LocalSendCertificate.tbsCertificate(publicKey.toByteArray(), commonName, serial.toByteArray(), notBeforeEpochSeconds, notAfterEpochSeconds)
        }.getOrNull()?.toNSData()

    /** See [LocalSendCertificate.assemble]. [signature] is what `SecKeyCreateSignature` returns for [tbsCertificate]. */
    fun assembleCertificate(tbsCertificate: NSData, signature: NSData): NSData? =
        runCatching { LocalSendCertificate.assemble(tbsCertificate.toByteArray(), signature.toByteArray()) }.getOrNull()?.toNSData()

    /** See [LocalSendCertificate.fingerprint]. */
    fun fingerprint(certificate: NSData): String = LocalSendCertificate.fingerprint(certificate.toByteArray())

    /** See [HttpCodec.response]. */
    fun response(reply: HttpReply, keepAlive: Boolean): NSData = HttpCodec.response(reply, keepAlive).toNSData()

    /** See [LocalSendDiscovery.onDatagram]. */
    fun onDatagram(local: DeviceInfo, datagram: NSData, sourceAddress: String, networks: List<String>, serverRunning: Boolean, nowMillis: Long): DatagramAction {
        val bytes = datagram.toByteArray()
        return LocalSendDiscovery.onDatagram(local, bytes, bytes.size, sourceAddress, networks, serverRunning, nowMillis)
    }
}

/** [HttpHeadReader] fed with NSData. */
class AppleHttpHeadReader {
    private val inner = HttpHeadReader()
    val state: HttpHeadState get() = inner.state
    val headLength: Int get() = inner.headLength
    fun feed(chunk: NSData): HttpHeadState = inner.feed(chunk.toByteArray())
    fun request(): HttpRequestHead? = inner.request()
    fun response(): HttpResponseHead? = inner.response()
    fun remainder(): NSData = inner.remainder().toNSData()
}

/** [HttpBodyDecoder] fed with NSData. */
class AppleHttpBodyDecoder(body: HttpBody) {
    private val inner = HttpBodyDecoder(body)
    val finished: Boolean get() = inner.finished
    val failed: Boolean get() = inner.failed
    val surplus: Int get() = inner.surplus
    val received: Long get() = inner.received
    fun feed(input: NSData): NSData = inner.feed(input.toByteArray()).toNSData()
    fun completeAtEnd(): Boolean = inner.completeAtEnd()
}
