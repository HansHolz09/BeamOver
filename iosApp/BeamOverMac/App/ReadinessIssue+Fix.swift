import Foundation

extension ReadinessIssue {
    /// `done` runs once a switch was tried, to read the state again.
    @MainActor
    func fix(ble: BleHub, done: @escaping @MainActor () -> Void) {
        switch self {
        case .bluetoothOff:
            Task { await MacRadios.turnOnBluetooth(watching: ble); done() }
        case .wifiOff, .wifiOffToo:
            MacRadios.turnOnWiFi()
            done()
        case .bluetoothDenied, .bluetoothRestricted:
            SystemSettings.open(SystemSettings.bluetoothAccess)
        case .localNetworkDenied:
            SystemSettings.open(SystemSettings.localNetworkAccess)
        case .bluetoothUnsupported:
            break
        }
    }
}
