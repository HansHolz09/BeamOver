import CoreWLAN
import BeamOverCore

/// Joins an Android device's Wi-Fi from the Mac with CoreWLAN and brings the Wi-Fi back afterwards. Same
/// contract as the iOS `HotspotJoiner`, so the engine runs the same code. What macOS does, measured:
/// docs/TECHNICAL.md › macOS › Joining a network.
@MainActor
enum HotspotJoiner {
    fileprivate static var holder: HotspotLease?
    /// macOS shows no join dialog, but the engine compares against it.
    static var declined: String { String(localized: "Wi-Fi connection declined", comment: "The user dismissed the system dialog for joining the other device's Wi-Fi") }
    /// Also while the previous network is being restored.
    static var isBusy: Bool { holder != nil }

    static func reserve(owner: String, until deadline: Date, waiting: () async throws -> Void) async throws -> HotspotLease {
        let started = Date()
        while let current = holder {
            if current.owner != owner {
                guard Date() < deadline else { throw BeamOverError(.busy) }
                try await waiting()
            } else if Date().timeIntervalSince(started) >= 30 {
                throw BeamOverError(String(localized: "Wi-Fi still in use", comment: "Another transfer still holds the Wi-Fi connection to another device"))
            }
            try await Task.sleep(for: .milliseconds(100))
        }
        let lease = HotspotLease(owner: owner)
        holder = lease
        return lease
    }

    nonisolated private static let blockedKey = "macJoinBlockedAt"
    /// `defaults write dev.hansholz.beamover macHotspotJoin -bool NO` keeps the Mac off peers' networks.
    nonisolated private static let enabledKey = "macHotspotJoin"
    /// `-macHotspotJoinDryRun YES` (debug builds): scans for the peer's network and logs what was found,
    /// but never associates.
    nonisolated static var dryRun: Bool {
        #if DEBUG
        UserDefaults.standard.bool(forKey: "macHotspotJoinDryRun")
        #else
        false
        #endif
    }
    /// The setting that made macOS refuse (-3930) may change.
    nonisolated private static let blockedFor: TimeInterval = 7 * 24 * 3600

    nonisolated static var canJoin: Bool {
        guard canJoinWithoutLocation else { return false }
        // Without Location access airportd hides the networks' names and BSSIDs, and associating with
        // such a redacted scan result fails (-3900).
        return WiFiLocation.allowed
    }

    nonisolated static var canJoinWithoutLocation: Bool {
        let defaults = UserDefaults.standard
        if defaults.object(forKey: enabledKey) != nil, !defaults.bool(forKey: enabledKey) { return false }
        if let blocked = defaults.object(forKey: blockedKey) as? Date, Date().timeIntervalSince(blocked) < blockedFor { return false }
        guard let interface = CWWiFiClient.shared().interface() else { return false }
        return interface.powerOn()
    }

    nonisolated static var needsLocation: Bool { canJoinWithoutLocation && !WiFiLocation.allowed }

    nonisolated fileprivate static func markBlocked() {
        UserDefaults.standard.set(Date(), forKey: blockedKey)
    }

    nonisolated fileprivate static func clearBlocked() {
        UserDefaults.standard.removeObject(forKey: blockedKey)
    }

    static var notPermitted: String {
        String(localized: "This Mac only lets administrators switch Wi-Fi networks", comment: "Joining the other device's Wi-Fi failed: System Settings › Wi-Fi › Advanced requires an administrator to change networks")
    }
}

/// `release()` is idempotent and may be called mid-join; the slot stays taken until the join returned, the Mac
/// left the peer's network and asked for its own again.
@MainActor
final class HotspotLease {
    let owner: String
    private var ssid: String?
    private var joining = false
    private var released = false
    private var restoring = false
    private var previous: WiFi.State?
    private var peer: WiFi.Peer?
    /// Only after `associate`, which may have taken the Wi-Fi off its network, is there anything to
    /// restore.
    private var associated = false

    fileprivate init(owner: String) { self.owner = owner }

    /// Returns the gateways as extra connect candidates. `frequency` (MHz, from the offer) lets BeamOver
    /// scan only that channel, and find the network without its name.
    func join(ssid: String, passphrase: String, frequency: Int? = nil, attempts: Int = 3,
              onRetry: (Int, Int) -> Void = { _, _ in }) async throws -> [String] {
        guard !released, !joining, self.ssid == nil else { throw CancellationError() }
        joining = true
        self.ssid = ssid
        defer {
            joining = false
            if released { finish() }
        }
        guard WiFi.interfaceName != nil else { throw BeamOverError(String(localized: "This device isn't connected to Wi-Fi.")) }
        let started = Date()
        // Asked without waiting for the answer: the dialog would hold up the transfer. The dry run must
        // not put a system dialog in front of anybody.
        let named = WiFiLocation.shared.granted
        if !HotspotJoiner.dryRun { WiFiLocation.shared.requestOnce() }
        let before = Set(Interfaces.wifiNetworks())
        let state = await WiFi.state()
        previous = state
        // Nothing to join, and above all nothing to leave afterwards.
        if state.ssid == ssid { return Interfaces.gatewayCandidates(of: Array(before)) }
        beamOverLog.info("Mac join: before \(state.description, privacy: .public), networks \(before.sorted().joined(separator: ", "), privacy: .public), location \(named), private API \(WLANPrivate.summary, privacy: .public)")
        let deadline = Date().addingTimeInterval(60)
        var attempt = 1
        var networks: [String]
        while true {
            do {
                if released { throw CancellationError() }
                let result = await WiFi.associate(ssid: ssid, passphrase: passphrase, frequency: frequency, named: named)
                switch result {
                case .joined(let how, let channel):
                    associated = true
                    peer = WiFi.Peer(ssid: ssid, channel: channel, joined: [])
                    beamOverLog.info("Mac join: associated to \(ssid, privacy: .public) (\(how, privacy: .public)) \(Self.elapsed(since: started), privacy: .public) after start")
                    HotspotJoiner.clearBlocked()
                case .notPermitted:
                    beamOverLog.error("Mac join: macOS refused the switch (-3930, administrator required); announcing join=false from now on")
                    HotspotJoiner.markBlocked()
                    throw BeamOverError(HotspotJoiner.notPermitted)
                case .notFound(let detail):
                    throw JoinFailure(String(localized: "Couldn't connect to the Wi-Fi network “\(ssid)”", comment: "%@ is the network name (SSID)"), detail: detail)
                case .failed(let code, let detail, let touched):
                    if touched { associated = true }  // a failed associate may have left the previous network
                    throw JoinFailure(String(localized: "Couldn't join the Wi-Fi network (code \(code))", comment: "%lld is an error code"), detail: detail)
                }
                if released { throw CancellationError() }
                networks = try await awaitNetwork(ssid: ssid, before: before, timeout: max(6, min(12, deadline.timeIntervalSinceNow)))
                break
            } catch let failure as JoinFailure {
                if released { throw CancellationError() }
                beamOverLog.error("Mac join: \(failure.message, privacy: .public) (\(failure.detail, privacy: .public))")
                guard attempt < attempts, deadline.timeIntervalSinceNow > 6 else { throw BeamOverError(failure.message) }
                attempt += 1
                onRetry(attempt, attempts)
                try await Task.sleep(for: .seconds(1))
            }
        }
        if released { throw CancellationError() }
        let fresh = networks.filter { !before.contains($0) }
        peer?.joined = fresh
        let gateways = Interfaces.gatewayCandidates(of: fresh.isEmpty ? networks : fresh)
        beamOverLog.info("Mac join: ready \(Self.elapsed(since: started), privacy: .public) after start, gateway candidates \(gateways.joined(separator: ", "), privacy: .public)")
        return gateways
    }

    nonisolated static func elapsed(since start: Date) -> String {
        String(format: "%.2f s", Date().timeIntervalSince(start))
    }

    /// The SSID only counts where Location access shows it.
    private func awaitNetwork(ssid: String, before: Set<String>, timeout: Double) async throws -> [String] {
        let started = Date()
        let deadline = started.addingTimeInterval(timeout)
        var networks: [String] = []
        var current: String?
        while true {
            networks = Interfaces.wifiNetworks()
            current = await WiFi.currentSSID()
            let fresh = networks.contains { !before.contains($0) }
            if fresh && (current == nil || current == ssid) {
                beamOverLog.info("Mac join: address on \(current ?? "(SSID hidden without Location)", privacy: .public) after \(Self.elapsed(since: started), privacy: .public): \(networks.joined(separator: ", "), privacy: .public)")
                return networks
            }
            guard Date() < deadline else { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        let onSsid = current == ssid
        beamOverLog.error("Mac join: no address (SSID \(current ?? "-", privacy: .public), networks \(networks.joined(separator: ", "), privacy: .public))")
        if onSsid && !networks.isEmpty { return networks }
        throw JoinFailure(onSsid ? String(localized: "Connected to Wi-Fi, but didn't get an IP address")
                                 : String(localized: "Couldn't connect to the Wi-Fi network “\(ssid)”", comment: "%@ is the network name (SSID)"),
                          detail: "no address")
    }

    func release() {
        guard !released else { return }
        released = true
        if !joining { finish() }
    }

    private func finish() {
        guard ssid != nil, !restoring, associated else {
            if !restoring { ssid = nil }
            if HotspotJoiner.holder === self, !restoring { HotspotJoiner.holder = nil }
            return
        }
        restoring = true
        let peer = peer ?? WiFi.Peer(ssid: ssid ?? "", channel: nil, joined: [])
        let previous = previous
        let status = WiFiRestoreStatus.shared
        if previous?.associated == true { status.reconnecting(to: previous?.ssid) }
        Task { @MainActor in
            let outcome = await WiFi.restore(leaving: peer, previous: previous)
            self.ssid = nil
            if HotspotJoiner.holder === self { HotspotJoiner.holder = nil }
            switch outcome {
            case .restored, .notNeeded: status.clear()
            case .failed: status.failed(joined: peer.joined)
            }
        }
    }
}

/// A join that may work on another try.
private struct JoinFailure: Error {
    let message: String
    let detail: String
    init(_ message: String, detail: String) { self.message = message; self.detail = detail }
}
