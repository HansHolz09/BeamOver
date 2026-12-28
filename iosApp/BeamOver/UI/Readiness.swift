import SwiftUI
import CoreBluetooth
import Network
#if os(macOS)
import CoreWLAN
#endif

@MainActor
@Observable
final class Readiness {
    /// Wi-Fi has been gone for a while, for no reason of BeamOver's own.
    private(set) var lacksWifi = false
    private(set) var localNetworkDenied = false
    /// Always false on iOS.
    private(set) var wifiOff = false

    /// A joined hotspot counts, as do the own Personal Hotspot with guests and Ethernet.
    private(set) var hasNetwork = true
    @ObservationIgnored var onLocalNetworkAllowed: () -> Void = {}
    @ObservationIgnored private var busy = false
    @ObservationIgnored private var busyEnded: Date?
    @ObservationIgnored private let monitor = NWPathMonitor()
    @ObservationIgnored private var probe: Task<Void, Never>?
    @ObservationIgnored private var pending: Task<Void, Never>?

    /// Short gaps (roaming, a system reconnect) never reach the screen.
    private static let debounce: Double = 3.5
    /// After a transfer, iOS leaves the peer's hotspot and rejoins the home Wi-Fi; on iPads that can take
    /// close to ten seconds.
    private static let grace: Double = 12

    init() {
        monitor.pathUpdateHandler = { [weak self] _ in
            Task { @MainActor in self?.refresh() }
        }
    }

    deinit { monitor.cancel() }

    func refresh() {
        // Started on first use: SwiftUI may create and drop instances of a view's @State initial value.
        if monitor.queue == nil { monitor.start(queue: .main) }
        readNetwork()
        #if os(macOS)
        wifiOff = CWWiFiClient.shared().interface().map { !$0.powerOn() } ?? false
        #endif
        updateBanner()
        probe?.cancel()
        guard hasNetwork else { localNetworkDenied = false; return }
        probe = Task {
            // Asked again for a minute: the answer to the system's question may take effect a
            // moment after the app is active again, and on a Mac the app need not become active at
            // all.
            for _ in 0..<20 {
                let denied = await LocalNetworkPermission.isDenied()
                guard !Task.isCancelled else { return }
                if let denied, denied != localNetworkDenied {
                    localNetworkDenied = denied
                    if !denied { onLocalNetworkAllowed() }
                }
                guard localNetworkDenied else { return }
                try? await Task.sleep(for: .seconds(3))
                guard !Task.isCancelled else { return }
            }
        }
    }

    /// Assigned only on a change: every assignment makes the views look again.
    private func readNetwork() {
        let now = !Interfaces.wifiNetworks().isEmpty
        if now != hasNetwork { hasNetwork = now }
    }

    /// A transfer with an Android device may leave the home Wi-Fi for the peer's hotspot; that gap is no
    /// reason for the banner.
    func transferring(_ active: Bool) {
        guard active != busy else { return }
        busy = active
        if !active { busyEnded = .now }
        updateBanner()
    }

    private func updateBanner() {
        guard !hasNetwork, !busy else {
            pending?.cancel()
            pending = nil
            lacksWifi = false
            return
        }
        guard !lacksWifi, pending == nil else { return }
        let sinceBusy = busyEnded.map { Date.now.timeIntervalSince($0) } ?? .infinity
        let delay = max(Self.debounce, Self.grace - sinceBusy)
        pending = Task {
            try? await Task.sleep(for: .seconds(delay))
            guard !Task.isCancelled else { return }
            pending = nil
            readNetwork()
            lacksWifi = !hasNetwork && !busy
        }
    }

    func findsNothing(bluetooth state: CBManagerState) -> Bool {
        switch state {
        case .poweredOff, .unauthorized, .unsupported: !hasNetwork || localNetworkDenied
        default: false
        }
    }

    func issues(bluetooth state: CBManagerState) -> [ReadinessIssue] {
        var result: [ReadinessIssue] = []
        switch state {
        case .poweredOff: result.append(.bluetoothOff)
        case .unauthorized: result.append(CBManager.authorization == .restricted ? .bluetoothRestricted : .bluetoothDenied)
        case .unsupported: result.append(.bluetoothUnsupported)
        default: break
        }
        // On a network by cable, files of any size go there.
        if wifiOff && !hasNetwork { result.append(findsNothing(bluetooth: state) ? .wifiOffToo : .wifiOff) }
        if localNetworkDenied { result.append(.localNetworkDenied) }
        return result
    }
}

enum ReadinessIssue: String, Identifiable {
    case bluetoothOff, bluetoothDenied, bluetoothRestricted, bluetoothUnsupported, wifiOff, localNetworkDenied
    /// Wi-Fi is off and there is no Bluetooth either.
    case wifiOffToo
    var id: String { rawValue }

    var symbol: String {
        switch self {
        case .bluetoothOff: "bolt.horizontal.circle"
        case .bluetoothDenied, .bluetoothRestricted: "hand.raised"
        case .bluetoothUnsupported: "antenna.radiowaves.left.and.right.slash"
        case .wifiOff, .wifiOffToo: "wifi.slash"
        case .localNetworkDenied: "wifi.exclamationmark"
        }
    }

    var text: String {
        switch self {
        #if os(macOS)
        case .bluetoothOff: String(localized: "Bluetooth is turned off, so BeamOver only finds devices on the same network.", comment: "Mac notice; its button turns Bluetooth on")
        #else
        case .bluetoothOff: String(localized: "Bluetooth is turned off, so BeamOver only finds devices on the same network. Turn it on in Control Center.")
        #endif
        case .bluetoothDenied: String(localized: "Without access to Bluetooth, BeamOver only finds devices on the same network.")
        case .bluetoothRestricted: String(localized: "Bluetooth is restricted on this device, for example by Screen Time or a profile.")
        case .bluetoothUnsupported: String(localized: "This device doesn't support Bluetooth LE.")
        case .wifiOff: String(localized: "Wi-Fi is turned off. Texts and small files still go over Bluetooth, larger files need Wi-Fi.", comment: "Mac notice; its button turns Wi-Fi on")
        case .wifiOffToo: String(localized: "Wi-Fi is turned off. Without it and Bluetooth, BeamOver can't find any devices.", comment: "Mac notice while Bluetooth is missing as well; its button turns Wi-Fi on")
        case .localNetworkDenied: String(localized: "BeamOver isn't allowed on the local network, so it can't find devices or send files there.")
        }
    }

    var action: String? {
        switch self {
        case .bluetoothOff, .wifiOff, .wifiOffToo: String(localized: "Turn On", comment: "Button: turns Bluetooth on")
        case .bluetoothDenied, .localNetworkDenied: String(localized: "Settings", comment: "Button: opens the iOS Settings app")
        case .bluetoothRestricted, .bluetoothUnsupported: nil
        }
    }
}
