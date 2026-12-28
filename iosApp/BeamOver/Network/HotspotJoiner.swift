import NetworkExtension
import BeamOverCore

/// Joins an Android local-only hotspot, one at a time; a `HotspotLease` holds that slot.
@MainActor
enum HotspotJoiner {
    fileprivate static var holder: HotspotLease?
    /// The user's answer: callers do not look for another route then.
    static var declined: String { String(localized: "Wi-Fi connection declined", comment: "The user dismissed the system dialog for joining the other device's Wi-Fi") }
    static var isBusy: Bool { holder != nil }

    /// Networks still configured because the app was killed while joined: iOS may even rejoin them.
    static func removeLeftovers() {
        guard holder == nil else { return }
        NEHotspotConfigurationManager.shared.getConfiguredSSIDs { ssids in
            Task { @MainActor in
                guard holder == nil, !ssids.isEmpty else { return }
                beamOverLog.info("Hotspot join: removing \(ssids.count) leftover network(s)")
                for ssid in ssids { NEHotspotConfigurationManager.shared.removeConfiguration(forSSID: ssid) }
            }
        }
    }

    /// `waiting` runs again and again while another session has the slot; what it throws ends the wait. A superseded run of the same
    /// session gets a moment to let go.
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

    fileprivate static func apply(ssid: String, passphrase: String) async throws {
        let configuration = NEHotspotConfiguration(ssid: ssid, passphrase: passphrase, isWEP: false)
        // joinOnce configurations fail to associate on recent iOS versions; `HotspotLease` removes the network instead.
        configuration.joinOnce = false
        // Probes for the SSID actively: a network started seconds ago is often missing from the passive scan results.
        configuration.hidden = true
        beamOverLog.info("Hotspot join: applying \(ssid, privacy: .public)")
        do {
            try await NEHotspotConfigurationManager.shared.apply(configuration)
            beamOverLog.info("Hotspot join: apply returned")
        } catch let error as NSError where error.domain == NEHotspotConfigurationErrorDomain {
            beamOverLog.error("Hotspot join: apply failed with code \(error.code)")
            switch NEHotspotConfigurationError(rawValue: error.code) {
            case .alreadyAssociated: return
            case .userDenied: throw BeamOverError(declined)
            case .invalidWPAPassphrase, .invalidSSID: throw BeamOverError(String(localized: "Invalid hotspot details"))
            default: throw JoinFailure(String(localized: "Couldn't join the Wi-Fi network (code \(error.code))", comment: "%lld is an error code"))
            }
        }
    }

    /// apply() may return before the Wi-Fi is usable, or even when iOS failed to join.
    fileprivate static func awaitNetwork(ssid: String, before: Set<String>, timeout: Double = 10) async throws -> [String] {
        let deadline = Date().addingTimeInterval(timeout)
        var onSsid = false
        var networks: [String] = []
        while true {
            // Only the Wi-Fi client: the bridge of a Personal Hotspot winding down is no sign that the peer's network gave us an address.
            networks = Interfaces.wifiNetworks(on: "en0")
            let current = await NEHotspotNetwork.fetchCurrent()?.ssid
            onSsid = current == ssid
            let fresh = networks.contains { !before.contains($0) }
            if fresh || (onSsid && !networks.isEmpty && Date().addingTimeInterval(6) > deadline) {
                beamOverLog.info("Hotspot join: ready on \(current ?? "?", privacy: .public) with \(networks.joined(separator: ", "), privacy: .public)")
                return networks
            }
            guard Date() < deadline else { break }
            try await Task.sleep(for: .milliseconds(250))
        }
        beamOverLog.error("Hotspot join: no address (SSID match \(onSsid), networks \(networks.joined(separator: ", "), privacy: .public))")
        if onSsid && !networks.isEmpty { return networks } // same subnet by chance; let the connect decide
        throw JoinFailure(onSsid ? String(localized: "Connected to Wi-Fi, but didn't get an IP address")
                                 : String(localized: "Couldn't connect to the Wi-Fi network “\(ssid)”", comment: "%@ is the network name (SSID)"))
    }
}

/// `release()` may be called mid-join: the slot stays taken until the join has returned and its network is removed, so a late cleanup
/// never undoes a following join of the same SSID.
@MainActor
final class HotspotLease {
    let owner: String
    private var ssid: String?
    private var joining = false
    private var released = false

    fileprivate init(owner: String) { self.owner = owner }

    /// Returns extra connect candidates (the hotspot's gateway), since the advertised addresses may be stale. A failed association, often
    /// because a fresh hotspot is not beaconing yet, is retried.
    func join(ssid: String, passphrase: String, attempts: Int = 3, onRetry: (Int, Int) -> Void = { _, _ in }) async throws -> [String] {
        guard !released, !joining, self.ssid == nil else { throw CancellationError() }
        joining = true
        self.ssid = ssid // removed on release even if the join fails half-way
        defer {
            joining = false
            if released { finish() }
        }
        let before = Set(Interfaces.wifiNetworks(on: "en0"))
        beamOverLog.info("Hotspot join: networks before \(before.sorted().joined(separator: ", "), privacy: .public)")
        var budget: Date? // starts once the user confirmed the first prompt
        var attempt = 1
        var networks: [String]
        while true {
            do {
                try await HotspotJoiner.apply(ssid: ssid, passphrase: passphrase)
                if released { throw CancellationError() }
                let deadline = budget ?? Date().addingTimeInterval(60)
                budget = deadline
                networks = try await HotspotJoiner.awaitNetwork(ssid: ssid, before: before, timeout: max(6, min(10, deadline.timeIntervalSinceNow)))
                break
            } catch let failure as JoinFailure {
                if released { throw CancellationError() }
                let left = budget?.timeIntervalSinceNow ?? 60
                guard attempt < attempts, left > 4 else { throw BeamOverError(failure.message) }
                attempt += 1
                beamOverLog.error("Hotspot join: \(failure.message, privacy: .public), retrying (\(attempt)/\(attempts))")
                NEHotspotConfigurationManager.shared.removeConfiguration(forSSID: ssid)
                onRetry(attempt, attempts)
                try await Task.sleep(for: .seconds(2))
                if released { throw CancellationError() }
            }
        }
        if released { throw CancellationError() }
        let fresh = networks.filter { !before.contains($0) }
        let gateways = Interfaces.gatewayCandidates(of: fresh.isEmpty ? networks : fresh, on: "en0")
        beamOverLog.info("Hotspot join: gateway candidates \(gateways.joined(separator: ", "), privacy: .public)")
        return gateways
    }

    func release() {
        guard !released else { return }
        released = true
        if !joining { finish() }
    }

    private func finish() {
        if let ssid { NEHotspotConfigurationManager.shared.removeConfiguration(forSSID: ssid) }
        ssid = nil
        if HotspotJoiner.holder === self { HotspotJoiner.holder = nil }
    }
}

/// A join that may work on another try.
private struct JoinFailure: Error {
    let message: String
    init(_ message: String) { self.message = message }
}
