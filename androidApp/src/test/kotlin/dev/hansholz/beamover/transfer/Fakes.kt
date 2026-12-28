package dev.hansholz.beamover.transfer

import android.content.Context
import android.content.ContextWrapper
import dev.hansholz.beamover.ble.SharedScan
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.identity.MemoryPrefs
import dev.hansholz.beamover.net.control.InboundLink
import java.io.File
import kotlinx.coroutines.channels.Channel

/** Has preferences and a folder, and none of the system's services. */
internal class FakeApp : ContextWrapper(null) {
    private val prefs = HashMap<String, MemoryPrefs>()
    private val folder by lazy { kotlin.io.path.createTempDirectory("beamover").toFile().apply { deleteOnExit() } }
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int) = synchronized(prefs) { prefs.getOrPut(name) { MemoryPrefs() } }
    override fun getFilesDir(): File = folder
}

internal object NoScan : SharedScan {
    override fun holdScan() = Unit
    override fun releaseScan() = Unit
}

/** Keeps what this device answers in [sent]. */
internal class Inbound(override val peer: PeerInfo, override val code: String = "111111") : InboundLink {
    val sent = Channel<BeamOverMessage>(Channel.UNLIMITED)
    @Volatile override var isClosed = false
    override suspend fun send(message: BeamOverMessage) { sent.send(message) }
    override fun shown() = Unit
}
