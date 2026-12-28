package dev.hansholz.beamover.ble

/** The Bluetooth scan shares the radio with a Wi-Fi join and with files over Bluetooth. */
interface SharedScan {
    /** Pair with [releaseScan]. */
    fun holdScan()

    fun releaseScan()
}
