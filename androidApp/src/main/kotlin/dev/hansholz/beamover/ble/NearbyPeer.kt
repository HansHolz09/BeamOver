package dev.hansholz.beamover.ble

import android.bluetooth.BluetoothDevice
import dev.hansholz.beamover.core.DeviceKind
import dev.hansholz.beamover.core.LanAdvert
import dev.hansholz.beamover.core.Platform

/**
 * [key]: first 8 hex chars of the BeamOver id, or the address while no id is known. [device] and [address] are null for a
 * device only the LAN sees.
 */
data class NearbyPeer(
    val key: String,
    val name: String,
    val platform: Platform?,
    val device: BluetoothDevice?,
    val address: String? = device?.address,
    val kind: DeviceKind? = null,
    val lan: LanAdvert? = null,
    val addresses: List<String> = emptyList(),
)
