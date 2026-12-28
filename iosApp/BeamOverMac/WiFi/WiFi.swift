import CoreWLAN

/// Everything works with the Wi-Fi interface fetched inside the call, so nothing non-Sendable crosses actors.
enum WiFi {
    struct State: Sendable {
        /// BeamOver never switches the Wi-Fi on, so one that was off stays off.
        var poweredOn = true
        var associated: Bool
        var ssid: String?
        var bssid: String?
        var channel: Int?
        var addresses: [String]
        var description: String {
            guard poweredOn else { return "Wi-Fi off" }
            return associated ? "\(ssid ?? "(SSID hidden)") (\(bssid ?? "BSSID hidden")) on channel \(channel.map(String.init) ?? "?"), \(addresses.joined(separator: ", "))" : "not associated"
        }
    }

    struct Peer: Sendable {
        var ssid: String
        var channel: Int?
        /// The subnets BeamOver got on it.
        var joined: [String]
    }

    enum Result: Sendable {
        /// How it was found, and its channel.
        case joined(String, Int?)
        case notPermitted
        case notFound(String)
        /// Code, detail, and whether `associate` was called (the Wi-Fi may have left its network).
        case failed(Int, String, Bool)
    }

    /// kCWOperationNotPermittedErr: e.g. "Require administrator authorization to change networks".
    static let operationNotPermitted = -3930

    nonisolated static var interfaceName: String? { CWWiFiClient.shared().interface()?.interfaceName }

    nonisolated static func currentSSID() async -> String? {
        await blockingWLAN { CWWiFiClient.shared().interface()?.ssid() }
    }

    /// `wlanChannel()` is no help here: it stays set (channel 1) while the Wi-Fi is on but not associated.
    nonisolated static func isAssociated(_ interface: CWInterface) -> Bool {
        interface.interfaceMode() == .station && interface.rssiValue() != 0
    }

    nonisolated static func state() async -> State {
        await blockingWLAN { currentState() }
    }

    nonisolated private static func currentState() -> State {
        guard let interface = CWWiFiClient.shared().interface() else { return State(poweredOn: false, associated: false, addresses: []) }
        let associated = isAssociated(interface)
        let name = interface.interfaceName ?? "en0"
        return State(poweredOn: interface.powerOn(), associated: associated, ssid: interface.ssid(),
                     bssid: associated ? interface.bssid() : nil,
                     channel: associated ? interface.wlanChannel()?.channelNumber : nil, addresses: addresses(on: name))
    }

    nonisolated static func associate(ssid: String, passphrase: String, frequency: Int?, named: Bool) async -> Result {
        await blockingWLAN { () -> Result in
            guard let interface = CWWiFiClient.shared().interface() else { return .notFound("no Wi-Fi interface") }
            if !interface.powerOn() { return .notFound("Wi-Fi is off") }
            let started = Date()
            let channelNumber = frequency.flatMap(channelNumber)
            let channels = frequency.map { channelsFor(frequency: $0, on: interface) } ?? []
            func pick(_ results: Set<CWNetwork>) -> [CWNetwork] {
                let byName = results.filter { $0.ssid == ssid }
                if !byName.isEmpty { return byName.sorted { $0.rssiValue > $1.rssiValue } }
                // airportd decides whether names are hidden, and may see it differently from
                // CLLocationManager. The host is right next to us: the strongest WPA2 networks
                // on the offered channel, at most two.
                let namesHidden = !named || results.allSatisfy { $0.ssid == nil }
                guard namesHidden, let channelNumber else { return [] }
                return results.filter { network in
                    network.ssid == nil && network.wlanChannel?.channelNumber == channelNumber
                        && network.supportsSecurity(.wpa2Personal) && !network.ibss
                }.sorted { $0.rssiValue > $1.rssiValue }.prefix(2).map { $0 }
            }
            // A group started seconds ago is often missing from the first scan. A channel scan
            // takes about 0.15 s and is simply repeated; a full one takes about 4.7 s.
            var candidates: [CWNetwork] = []
            var how = ""
            var lastError: NSError?
            var busy = false
            for scan in 0..<10 {
                let full = channels.isEmpty || scan >= 5 && scan % 2 == 0 || !WLANPrivate.canScanChannels
                // EBUSY (another scan, e.g. airportd's auto-join, is running) clears quickly.
                if scan > 0 { Thread.sleep(forTimeInterval: busy ? 0.15 : full ? 1.0 : 0.4) }
                busy = false
                do {
                    let results: Set<CWNetwork>
                    if full {
                        results = named ? try interface.scanForNetworks(withName: ssid, includeHidden: true)
                                        : try interface.scanForNetworks(withSSID: nil, includeHidden: true)
                    } else {
                        results = try WLANPrivate.scan(interface, channels: channels) ?? []
                    }
                    candidates = pick(results)
                    if !candidates.isEmpty {
                        let byName = candidates.allSatisfy { $0.ssid == ssid }
                        how = "\(full ? "full scan" : "channel \(channelNumber ?? 0) scan") \(scan + 1), \(byName ? "by name" : "by channel, \(candidates.count) candidate(s)"), \(elapsedSince(started))"
                        break
                    }
                } catch {
                    let ns = error as NSError
                    if ns.code == operationNotPermitted { return .notPermitted }
                    lastError = ns
                    busy = ns.domain == NSPOSIXErrorDomain && ns.code == Int(EBUSY)
                    beamOverLog.info("Mac join: scan \(scan + 1) failed (\(ns.domain, privacy: .public) \(ns.code)), trying again")
                }
            }
            guard !candidates.isEmpty else {
                return lastError.map { .failed($0.code, "scan: \($0.domain) \($0.code)", false) } ?? .notFound("not in scan results")
            }
            if HotspotJoiner.dryRun {
                let found = candidates.map { "channel \($0.wlanChannel?.channelNumber ?? 0) rssi \($0.rssiValue) wpa2 \($0.supportsSecurity(.wpa2Personal))" }
                beamOverLog.info("Mac join: dry run, found \(how, privacy: .public): \(found.joined(separator: "; "), privacy: .public); not associating")
                return .notFound("dry run")
            }
            beamOverLog.info("Mac join: found \(ssid, privacy: .public) (\(how, privacy: .public))")
            var last: (Int, String) = (0, "")
            for network in candidates {
                let associateStarted = Date()
                do {
                    try WLANPrivate.associate(interface, to: network, password: passphrase)
                    return .joined("\(how), associate \(elapsedSince(associateStarted))", network.wlanChannel?.channelNumber)
                } catch {
                    let ns = error as NSError
                    if ns.code == operationNotPermitted { return .notPermitted }
                    last = (ns.code, "\(ns.domain) \(ns.code): \(ns.localizedDescription)")
                }
            }
            return .failed(last.0, last.1, true)
        }
    }

    /// A number alone is ambiguous: channel 1 exists at 2.4 and 6 GHz.
    nonisolated private static func channelsFor(frequency: Int, on interface: CWInterface) -> Set<CWChannel> {
        guard let number = channelNumber(frequency) else { return [] }
        let band: CWChannelBand = switch frequency {
        case ..<3000: .band2GHz
        case 5925...: .band6GHz
        default: .band5GHz
        }
        let matching = (interface.supportedWLANChannels() ?? []).filter { $0.channelNumber == number && $0.channelBand == band }
        // One entry per width; scanning one of them covers the channel.
        return matching.first { $0.channelWidth == .width20MHz }.map { [$0] } ?? matching.first.map { [$0] } ?? []
    }

    nonisolated static func addresses(on name: String) -> [String] {
        Interfaces.wifiNetworks(on: name)
    }

    nonisolated static func elapsedSince(_ start: Date) -> String {
        HotspotLease.elapsed(since: start)
    }

    nonisolated static func channelNumber(_ frequency: Int) -> Int? {
        switch frequency {
        case 2484: return 14
        case 2412...2472: return (frequency - 2407) / 5
        case 5000...5900: return (frequency - 5000) / 5
        case 5955...7115: return (frequency - 5950) / 5
        default: return nil
        }
    }
}

/// CoreWLAN calls block, so they run on their own serial queue rather than on Swift's cooperative thread pool.
private let wlanQueue = DispatchQueue(label: "dev.hansholz.beamover.wlan")

func blockingWLAN<T: Sendable>(_ work: @escaping @Sendable () -> T) async -> T {
    await withCheckedContinuation { continuation in
        wlanQueue.async { continuation.resume(returning: work()) }
    }
}
