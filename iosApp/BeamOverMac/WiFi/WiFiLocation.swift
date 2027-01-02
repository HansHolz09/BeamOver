import CoreLocation
import Observation
import os

/// CoreWLAN names networks only for apps with Location access.
@MainActor
@Observable
final class WiFiLocation: NSObject, CLLocationManagerDelegate {
    static let shared = WiFiLocation()
    @ObservationIgnored private let manager = CLLocationManager()

    override init() {
        status = manager.authorizationStatus
        super.init()
        manager.delegate = self
        let granted = granted
        Self.allowedState.withLock { $0 = granted }
    }

    /// Readable from any thread (`HotspotJoiner.canJoin`).
    nonisolated private static let allowedState = OSAllocatedUnfairLock(initialState: false)
    nonisolated static var allowed: Bool { allowedState.withLock { $0 } }

    private(set) var status: CLAuthorizationStatus
    var granted: Bool { status == .authorizedAlways }  // macOS reports "when in use" as always
    var denied: Bool { status == .denied || status == .restricted }

    /// Without waiting for the answer; macOS shows its dialog only while it is open.
    func requestOnce() {
        guard status == .notDetermined else { return }
        beamOverLog.info("Mac join: asking for Location access to see Wi-Fi names")
        manager.requestWhenInUseAuthorization()
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        Task { @MainActor in
            self.status = self.manager.authorizationStatus
            let granted = self.granted
            Self.allowedState.withLock { $0 = granted }
            guard self.status != .notDetermined else { return }
            beamOverLog.info("Mac join: Location access \(granted ? "granted" : "not granted", privacy: .public)")
        }
    }
}
