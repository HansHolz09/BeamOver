package dev.hansholz.beamover.net

import android.util.Log
import java.io.IOException
import java.net.Socket
import javax.net.SocketFactory

/**
 * A network-bound factory throws EPERM when the app may not use that network directly, e.g. under an always-on VPN, or
 * while the Wi-Fi is going away. A plain socket then takes the default route.
 */
internal fun SocketFactory.socketOrPlain(): Socket = try {
    createSocket()
} catch (e: IOException) {
    Log.w("BeamOverNet", "binding a socket to the network failed, using the default route", e)
    Socket()
}
