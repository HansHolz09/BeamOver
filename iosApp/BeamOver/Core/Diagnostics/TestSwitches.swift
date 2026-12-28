import Foundation

/// The documented test switches (docs/TECHNICAL.md › Diagnostics), all off in release builds.
enum TestSwitches {
    /// Every offer is accepted as if the sender were trusted.
    static let autoAcceptOffers = isOn("-autoAcceptOffers")
    /// No listener and no browsing on the LAN.
    static let noLan = isOn("-noLan")
    /// No GATT service, advertising or scanning.
    static let noBluetooth = isOn("-noBle")
    /// Peer-to-peer Wi-Fi is offered first, over AWDL only and without a contest, also with both devices on the same Wi-Fi.
    static let forcePeerWifi = isOn("-forcePeerWifi")
    /// Peer-to-peer Wi-Fi may use any interface, also between two devices in one LAN: two processes on one Mac only meet on `lo0`.
    static let peerWifiAnyInterface = isOn("-peerWifiAnyInterface")
    /// Off: a transfer stays on the route it began on.
    static let routeContest = value("-routeContest") != "NO"

    /// The planner treats the shared Wi-Fi as unusable.
    static var forceHotspot: Bool {
        #if DEBUG
        UserDefaults.standard.bool(forKey: "forceHotspot")
        #else
        false
        #endif
    }

    /// Writes in flight on a `TcpConnection`, to compare speeds; 1 = one at a time.
    static var tcpSendDepth: Int? {
        #if DEBUG
        let depth = UserDefaults.standard.integer(forKey: "tcpSendDepth")
        return depth > 0 ? depth : nil
        #else
        nil
        #endif
    }

    /// Launched to send, receive or show something by itself: then nobody may be there to answer the question for a name.
    static let runsUnattended: Bool = {
        #if DEBUG
        ProcessInfo.processInfo.arguments.contains { argument in
            ["-test", "-preview", "-autoAcceptOffers", "-skipNameQuestion"].contains(where: argument.hasPrefix)
        }
        #else
        false
        #endif
    }()

    /// The value after `name` on the command line. Not from the defaults, so that no switch can stick.
    static func value(_ name: String) -> String? {
        #if DEBUG
        let arguments = ProcessInfo.processInfo.arguments
        return arguments.firstIndex(of: name).flatMap { $0 + 1 < arguments.count ? arguments[$0 + 1] : nil }
        #else
        nil
        #endif
    }

    private static func isOn(_ name: String) -> Bool { ["YES", "1", "true"].contains(value(name)) }
}
