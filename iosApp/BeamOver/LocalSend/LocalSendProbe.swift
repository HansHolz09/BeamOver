import Foundation
import BeamOverCore
import os

/// Stateless discovery requests, shared by the app and the share extension.
enum LocalSendProbe {
    /// Within LocalSend's 500 ms discovery budget. `noPath` runs if this device could not even ask.
    static func register(_ call: RegisterCall, local: DeviceInfo, identity: LocalSendIdentity, noPath: @Sendable () -> Void = {}) async -> LocalSendPeer? {
        let timeout = Double(call.timeoutMillis) / 1000
        do {
            let response = try await withTimeout(timeout) {
                try await LocalSendClient.exchange(address: call.address, port: call.port, https: call.https, identity: identity,
                                                   pinned: call.expectedFingerprint, request: LocalSendBridge.shared.data(bytes: call.request),
                                                   connectTimeout: timeout, responseTimeout: timeout)
            }
            return LocalSendDiscovery.shared.onRegisterResponse(local: local, call: call, status: Int32(response.status),
                                                                body: LocalSendBridge.shared.bytes(data: response.body),
                                                                certificateFingerprint: response.fingerprint, nowMillis: localSendNow())
        } catch {
            if Tcp.hasNoPath(error) { noPath() }
            return nil
        }
    }

    /// Each adds 253 connections to every round.
    private static let maxNetworks = 3

    /// Every address of the own /24 (LocalSend's scan window) in each network this device is in.
    static func subnetCandidates() -> [String] {
        let networks = Interfaces.wifiNetworks().map { $0.split(separator: "/") }.filter { $0.count == 2 }
        // Never the own addresses, and each only once: two interfaces are often in the same network.
        var seen = Set(networks.map { String($0[0]) })
        let windows = networks.map { network in
            LocalSendDiscovery.shared.scanCandidates(address: String(network[0]), prefixLength: Int32(network[1]) ?? 24)
                .filter { seen.insert($0).inserted }
        }
        return Array(windows.filter { !$0.isEmpty }.prefix(maxNetworks).joined())
    }

    /// `quiet` probes only ask (`GET info`), so the devices do not add BeamOver to their lists.
    static func scan(_ addresses: [String], local: DeviceInfo, identity: LocalSendIdentity, quiet: Bool = false,
                     found: @escaping @Sendable (LocalSendPeer) async -> Void) async {
        let discovery = LocalSendDiscovery.shared
        let port = LocalSend.shared.DEFAULT_PORT
        let started = localSendNow()
        var count = 0
        let unasked = OSAllocatedUnfairLock(initialState: 0)
        await withTaskGroup(of: LocalSendPeer?.self) { group in
            var pending = addresses.makeIterator()
            func next() -> Bool {
                guard let address = pending.next() else { return false }
                let call = quiet ? discovery.infoProbe(local: local, address: address, port: port, https: true)
                                 : discovery.probe(local: local, address: address, port: port, https: true)
                group.addTask { await register(call, local: local, identity: identity) { unasked.withLock { $0 += 1 } } }
                return true
            }
            for _ in 0..<Int(discovery.SCAN_CONCURRENCY) where !next() { break }
            while let result = await group.next() {
                if Task.isCancelled { group.cancelAll(); return }
                if let result {
                    count += 1
                    await found(result)
                }
                _ = next()
            }
        }
        let failed = unasked.withLock { $0 }
        if failed > 0, failed == addresses.count {
            localSendLog.error("Scan: no network path to any of \(failed) addresses")
        }
        localSendLog.debug("Scan of \(addresses.count) addresses: \(count) device(s) in \(localSendNow() - started) ms")
    }

    /// A few datagrams over two seconds, as LocalSend does: one may get lost.
    static func announce(_ local: DeviceInfo, on multicast: LocalSendMulticast) async {
        let discovery = LocalSendDiscovery.shared
        let announcement = LocalSendBridge.shared.data(bytes: discovery.announcement(local: local))
        for index in 0..<Int(discovery.ANNOUNCE_COUNT) {
            try? await Task.sleep(for: .milliseconds(discovery.announceDelayMillis(index: Int32(index))))
            guard !Task.isCancelled else { return }
            multicast.send(announcement)
        }
    }
}
