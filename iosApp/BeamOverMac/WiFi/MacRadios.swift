import Foundation
import CoreBluetooth
import CoreWLAN

/// BeamOver isn't sandboxed, so it can switch the radios on itself.
@MainActor
enum MacRadios {
    /// `IOBluetoothPreferenceSetControllerPowerState(1)`: the call behind the Bluetooth switch in Control
    /// Center, not public API. A missing symbol only means the fallback to System Settings.
    private typealias SetControllerPower = @convention(c) (Int32) -> Void

    private static let setControllerPower: SetControllerPower? = {
        guard let handle = dlopen("/System/Library/Frameworks/IOBluetooth.framework/IOBluetooth", RTLD_LAZY),
              let symbol = dlsym(handle, "IOBluetoothPreferenceSetControllerPowerState") else { return nil }
        return unsafeBitCast(symbol, to: SetControllerPower.self)
    }()

    static func turnOnBluetooth(watching ble: BleHub) async {
        if let setControllerPower {
            setControllerPower(1)
            for _ in 0..<20 where ble.state != .poweredOn {
                try? await Task.sleep(for: .milliseconds(200))
            }
            if ble.state == .poweredOn { return }
            beamOverLog.error("Bluetooth stayed off after switching it on")
        }
        SystemSettings.open(SystemSettings.bluetooth)
    }

    /// macOS may refuse, for example when an administrator must approve it.
    static func turnOnWiFi() {
        do {
            try CWWiFiClient.shared().interface()?.setPower(true)
        } catch {
            beamOverLog.error("turning Wi-Fi on failed: \(error.localizedDescription, privacy: .public)")
            SystemSettings.open(SystemSettings.wifi)
        }
    }
}
