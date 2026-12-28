package dev.hansholz.beamover.net.lan

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import dev.hansholz.beamover.core.LanControl
import dev.hansholz.beamover.core.PeerInfo

private const val TAG = "BeamOverLan"

/** This device's own record on the local network. */
internal class LanAnnouncement(
    private val nsd: NsdManager?,
    private val info: () -> PeerInfo,
    private val onRegistered: () -> Unit,
    private val onFailed: () -> Unit,
) {
    private var registration: NsdManager.RegistrationListener? = null
    private var registeredTxt: Map<String, String>? = null
    /** Set from NsdManager's callback. A rejected registration would otherwise count as running until the LAN changes. */
    @Volatile private var failedRegistration: Any? = null

    fun register(lan: Lan, port: Int) {
        val me = info()
        val txt = LanControl.txt(me, listOf(lan.hostAddress), port)
        if (txt == registeredTxt && registration != null && registration !== failedRegistration) return
        unregister()
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = LanControl.instanceName(me.id)
            serviceType = LanControl.TYPE
            this.port = port
            txt.forEach { (k, v) -> setAttribute(k, v) }
            if (Build.VERSION.SDK_INT >= 33) network = lan.network
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "registered '${info.serviceName}' port $port")
                onRegistered()
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "registration failed: $errorCode")
                failedRegistration = this
                onFailed()
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        runCatching { nsd?.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { registration = listener; registeredTxt = txt }
            .onFailure { Log.w(TAG, "register", it); onFailed() }
    }

    fun unregister() {
        registration?.let { l -> runCatching { nsd?.unregisterService(l) } }
        registration = null
        registeredTxt = null
    }
}
