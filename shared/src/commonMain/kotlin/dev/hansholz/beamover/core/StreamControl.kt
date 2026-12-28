package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What the two ends of a file transfer say to each other to move it to a second connection while it runs, in
 * records of their own ([dev.hansholz.beamover.crypto.RecordKind.CONTROL]) between those of the files. Only
 * between devices that both announce [Caps.moves].
 *
 * Offsets count the bytes the sender's stream has carried so far ([StreamWire]), the manifest included.
 */
@Serializable
sealed class StreamControl {
    /**
     * Sender to receiver: set up a second connection. [Route.PEER_WIFI]: listen as the Bonjour service
     * [service]; [Route.LAN]: connect to [endpoint]. It replaces one that was set up before.
     */
    @Serializable
    @SerialName("try")
    data class Try(
        @SerialName("r") val route: Route,
        @SerialName("svc") val service: String? = null,
        @SerialName("ep") val endpoint: TcpEndpoint? = null,
    ) : StreamControl() { @HiddenFromObjC companion object }

    /** Sender to receiver: nothing more comes here, go on reading on the other connection. */
    @Serializable
    @SerialName("move")
    data object Move : StreamControl()

    /** Sender to receiver: the other connection is not needed (any more), close it. */
    @Serializable
    @SerialName("drop")
    data object Drop : StreamControl()

    /**
     * Receiver to sender: the other connection broke and [offset] bytes got through; go on from there on this
     * one. The receiver skips what still comes here until the [Resume] that answers it.
     */
    @Serializable
    @SerialName("rewind")
    data class Rewind(@SerialName("at") val offset: Long) : StreamControl() { @HiddenFromObjC companion object }

    /** Sender to receiver: the bytes from [offset] on follow. */
    @Serializable
    @SerialName("resume")
    data class Resume(@SerialName("at") val offset: Long) : StreamControl() { @HiddenFromObjC companion object }

    @HiddenFromObjC
    fun encode(): ByteArray = BeamOverProtocol.json.encodeToString(serializer(), this).encodeToByteArray()

    @HiddenFromObjC
    companion object {
        /** Null if it is unknown or not well-formed: then the connection counts as lost. */
        fun parse(content: ByteArray): StreamControl? {
            val control = runCatching { BeamOverProtocol.json.decodeFromString(serializer(), content.decodeToString()) }.getOrNull()
            return control?.takeIf {
                when (it) {
                    is Try -> OfferValidator.check(it) == null
                    is Rewind -> it.offset >= 0
                    is Resume -> it.offset >= 0
                    Move, Drop -> true
                }
            }
        }
    }
}
