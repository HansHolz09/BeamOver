// Called from the Swift apps through the Kotlin framework, which the IDE cannot see.
@file:Suppress("unused")

package dev.hansholz.beamover.core

import platform.Foundation.NSData

/**
 * What Swift needs of [Frames], [LanControl], [StreamWire] and [BeamOverProtocol], with NSData instead of ByteArray
 * (in Swift the awkward `KotlinByteArray`).
 */
object BeamOverBridge {
    /** What an Apple device can do: it hosts no network, and Wi-Fi Aware and Wi-Fi Direct are Android's. */
    fun caps(join: Boolean, peerWifi: Boolean, moves: Boolean): Caps =
        Caps(band5 = true, hotspot = false, l2cap = true, join = join, peerWifi = peerWifi, moves = moves)

    /** Content of the INFO characteristic: the public part of [info]. */
    fun infoData(info: PeerInfo): NSData = BeamOverProtocol.encodeInfo(info.publicInfo()).encodeToByteArray().toNSData()
    fun parseInfo(data: NSData): PublicInfo? = BeamOverProtocol.decodeInfo(data.toByteArray().decodeToString())

    /** See [Frames.chunk]. */
    @Throws(IllegalArgumentException::class)
    fun chunks(frame: NSData, maxChunk: Int): List<NSData> = Frames.chunk(frame.toByteArray(), maxChunk).map { it.toNSData() }

    fun lanPreamble(): NSData = LanControl.PREAMBLE.toNSData()
    fun isLanPreamble(data: NSData): Boolean = LanControl.isPreamble(data.toByteArray())
    /** See [LanControl.frame]. */
    fun lanFrame(frame: NSData): NSData = LanControl.frame(frame.toByteArray()).toNSData()
    /** See [LanControl.frameLength]. */
    fun lanFrameLength(header: NSData, maxFrame: Int): Int = LanControl.frameLength(header.toByteArray(), maxFrame)

    fun manifest(files: List<FileMeta>): NSData = StreamWire.manifest(files).toNSData()
    @Throws(IllegalArgumentException::class)
    fun manifestLength(header: NSData): Int = StreamWire.manifestLength(header.toByteArray())
    @Throws(IllegalArgumentException::class)
    fun parseManifest(body: NSData): List<FileMeta> = StreamWire.parseManifest(body.toByteArray())
    fun streamFailure(code: FailureCode): NSData = StreamWire.failed(code).toNSData()
    fun parseStreamFailure(wire: NSData): FailureCode? = StreamWire.parseFailed(wire.toByteArray())
    fun streamControl(control: StreamControl): NSData = control.encode().toNSData()
    /** See [StreamControl.parse]. */
    fun parseStreamControl(content: NSData): StreamControl? = StreamControl.parse(content.toByteArray())
}

/** [FrameAssembler] with NSData. */
class AppleFrameAssembler {
    private val inner = FrameAssembler()
    val refused: Boolean get() = inner.refused
    fun feed(chunk: NSData, maxFrame: Int): NSData? = inner.feed(chunk.toByteArray(), maxFrame)?.toNSData()
    fun reset() = inner.reset()
}
