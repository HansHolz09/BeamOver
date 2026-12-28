import CoreWLAN

extension WiFi {
    enum Restore: Sendable { case notNeeded, restored, failed }

    /// Takes at most about 35 s; each step only if the previous one did not bring the network back. Losing
    /// a network that went away is no "user disconnect", so airportd keeps every network eligible for
    /// auto-join: BeamOver first waits for the host to end its network and only then leaves it itself.
    nonisolated static func restore(leaving peer: Peer, previous: State?) async -> Restore {
        await blockingWLAN { () -> Restore in
            guard let interface = CWWiFiClient.shared().interface() else { return .notNeeded }
            let name = interface.interfaceName ?? "en0"
            let started = Date()
            /// Anything uncertain counts as "not on the peer": disassociating from the user's own
            /// network would keep it out of auto-join until they join it by hand.
            func onPeer() -> Bool {
                guard isAssociated(interface) else { return false }
                if let current = interface.ssid() { return current == peer.ssid }
                return addresses(on: name).contains { peer.joined.contains($0) }
            }
            let hostDeadline = Date().addingTimeInterval(hostGrace)
            while onPeer(), Date() < hostDeadline { Thread.sleep(forTimeInterval: 0.1) }
            if onPeer() {
                // Only the peer's network is now "disabled by user", as it should be.
                interface.disassociate()
                beamOverLog.info("Mac join: \(peer.ssid, privacy: .public) still there after \(elapsedSince(started), privacy: .public), left it")
            } else {
                beamOverLog.info("Mac join: \(peer.ssid, privacy: .public) gone after \(elapsedSince(started), privacy: .public)")
            }
            guard let previous, previous.poweredOn else {
                beamOverLog.info("Mac join: the Wi-Fi was off before, leaving it as it is")
                return .notNeeded
            }
            guard previous.associated else {
                beamOverLog.info("Mac join: the Mac was on no Wi-Fi network before, nothing to restore")
                return .notNeeded
            }
            func back() -> Bool {
                guard isAssociated(interface), !onPeer() else { return false }
                let now = addresses(on: name)
                guard !now.isEmpty, !now.contains(where: { peer.joined.contains($0) }) else { return false }
                beamOverLog.info("Mac join: back on \(interface.ssid() ?? "(SSID hidden)", privacy: .public) with \(now.joined(separator: ", "), privacy: .public) after \(elapsedSince(started), privacy: .public)")
                return true
            }
            func autoJoin(for seconds: Double) -> Bool {
                let deadline = Date().addingTimeInterval(seconds)
                var kicked = Date.distantPast
                while Date() < deadline {
                    if back() { return true }
                    if Date().timeIntervalSince(kicked) > 4, !isAssociated(interface) {
                        kicked = Date()
                        if !WLANPrivate.startAutoJoin(name) { kicked = .distantFuture }  // unavailable: just wait
                    }
                    Thread.sleep(forTimeInterval: 0.1)
                }
                return back()
            }
            if autoJoin(for: 10) { return .restored }
            // Auto-join skips a network "disabled by user" from an earlier disconnect; a join of
            // the known network, as the Wi-Fi menu does it, lifts that.
            if let ssid = previous.ssid, !isAssociated(interface) {
                let result = KnownNetworkJoin.join(ssid: ssid, bssid: previous.bssid, channel: previous.channel, interface: interface)
                beamOverLog.info("Mac join: joining \(ssid, privacy: .public) as a known network: \(result.description, privacy: .public)")
                if case .joined = result, waitUntil(seconds: 10, back) { return .restored }
            }
            if autoJoin(for: 8) { return .restored }
            beamOverLog.error("Mac join: the previous network is not back after \(elapsedSince(started), privacy: .public); macOS keeps trying on its own")
            return .failed
        }
    }

    /// How long the host gets to end its network before BeamOver leaves it itself.
    nonisolated static let hostGrace: Double = 4

    nonisolated private static func waitUntil(seconds: Double, _ condition: () -> Bool) -> Bool {
        let deadline = Date().addingTimeInterval(seconds)
        while Date() < deadline {
            if condition() { return true }
            Thread.sleep(forTimeInterval: 0.1)
        }
        return condition()
    }

    nonisolated static func isBack(excluding joined: [String]) -> Bool {
        guard let name = interfaceName else { return true }
        let now = addresses(on: name)
        return !now.isEmpty && !now.contains { joined.contains($0) }
    }

    nonisolated static func kickAutoJoin() async {
        await blockingWLAN {
            guard let interface = CWWiFiClient.shared().interface(), interface.powerOn(), !isAssociated(interface) else { return }
            _ = WLANPrivate.startAutoJoin(interface.interfaceName ?? "en0")
        }
    }
}
