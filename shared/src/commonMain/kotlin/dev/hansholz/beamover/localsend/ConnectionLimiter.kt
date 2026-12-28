package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.core.Ipv4

/**
 * How many connections the LocalSend server serves at once: [maxTotal], which protects the app's
 * file descriptors, and [maxPerAddress], so that one device cannot take every slot with idle
 * connections. The limits are those of LocalSend 1.19 (`http/server/connection_limit.rs`); its
 * senders use two or three connections. One that exceeds a limit is closed before the TLS handshake.
 *
 * Connections from this device itself only count towards the total.
 *
 * Not thread-safe: guard it with a lock.
 */
class ConnectionLimiter(private val maxTotal: Int, private val maxPerAddress: Int) {
    constructor() : this(MAX_CONNECTIONS, MAX_CONNECTIONS_PER_ADDRESS)

    private var total = 0
    private val perAddress = HashMap<String, Int>()

    /** Takes a slot for a connection from [address]. If true, call [release] once it is closed. */
    fun acquire(address: String): Boolean {
        if (total >= maxTotal) return false
        val key = key(address)
        if (key != null) {
            val open = perAddress[key] ?: 0
            if (open >= maxPerAddress) return false
            perAddress[key] = open + 1
        }
        total++
        return true
    }

    fun release(address: String) {
        total--
        val key = key(address) ?: return
        val left = (perAddress[key] ?: return) - 1
        if (left > 0) perAddress[key] = left else perAddress.remove(key)
    }

    /** Null for loopback addresses. */
    private fun key(address: String): String? =
        LocalSendAddress.normalize(address).takeUnless { it == "::1" || (it.startsWith("127.") && Ipv4.isAddress(it)) }

    companion object {
        const val MAX_CONNECTIONS = 64
        const val MAX_CONNECTIONS_PER_ADDRESS = 8
    }
}
