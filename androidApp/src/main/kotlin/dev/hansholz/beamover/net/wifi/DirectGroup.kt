package dev.hansholz.beamover.net.wifi

import dev.hansholz.beamover.core.WifiCredentials
import java.io.Closeable
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal class DirectGroup(val credentials: WifiCredentials, private val iface: String?, private val closer: () -> Unit) : Closeable {
    override fun close() = closer()

    fun ownerAddress(): String? = addresses().filterIsInstance<Inet4Address>().firstOrNull { !it.isLinkLocalAddress }?.hostAddress

    /** There from the start: joiners need no DHCP to reach it. */
    fun linkLocal(): String? = addresses().filterIsInstance<Inet6Address>().firstOrNull { it.isLinkLocalAddress }?.hostAddress?.substringBefore('%')

    suspend fun awaitOwnerAddress(timeoutMs: Long): String? = withTimeoutOrNull(timeoutMs.milliseconds) {
        while (ownerAddress() == null) delay(50.milliseconds)
        ownerAddress()
    }

    // Of the group's own interface: an earlier group that is just going down had the same address.
    private fun addresses() = runCatching { NetworkInterface.getByName(iface)?.inetAddresses?.toList() }.getOrNull().orEmpty()
}
