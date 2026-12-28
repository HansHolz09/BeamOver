import CoreBluetooth
import BeamOverCore

/// Reads INFO of new iOS peers in the background, one at a time. The advertised local name is never shown: iOS merges the adverts of all
/// apps on a device, so it may belong to another app.
@MainActor
final class PeerNames {
    struct Resolved: Equatable {
        var name: String
        var platform: Platform
        var id: String
        var kind: DeviceKind?
    }

    var onResult: (() -> Void)?

    private weak var hub: BleHub?
    private var known: [UUID: Resolved] = [:]
    private var failures: [UUID: Int] = [:]
    private var notBefore: [UUID: Date] = [:]
    private var queue: [UUID] = []
    private var worker: Task<Void, Never>?
    private var current: (id: UUID, link: CentralLink)?
    private var interrupted = false

    /// A read name is checked again after this interval; it stays valid meanwhile.
    private static let interval: Double = 600
    /// After the 1st, 2nd, 3rd … failure; the last one repeats.
    private static let backoff: [Double] = [2, 5, 10, 15]
    private static let busyDelay: Double = 1

    init(hub: BleHub) { self.hub = hub }

    func cached(_ id: UUID) -> Resolved? { known[id] }

    func request(_ id: UUID) {
        guard Date() >= notBefore[id] ?? .distantPast, current?.id != id, !queue.contains(id) else { return }
        queue.append(id)
        drain()
    }

    /// Frees the radio for a send.
    func release() async {
        queue.removeAll()
        guard let current else { return }
        interrupted = true
        current.link.close()
        try? await hub?.settle(current.link.peripheral)
    }

    private func drain() {
        guard worker == nil else { return }
        worker = Task { [weak self] in
            while let self, !self.queue.isEmpty {
                await self.resolve(self.queue.removeFirst())
            }
            self?.worker = nil
        }
    }

    private func resolve(_ id: UUID) async {
        guard let hub else { return }
        guard let peripheral = hub.lookupTarget(id) else {
            notBefore[id] = Date().addingTimeInterval(Self.busyDelay)
            return
        }
        let link = CentralLink(peripheral: peripheral, hub: hub)
        current = (id, link)
        interrupted = false
        defer {
            link.close()
            current = nil
        }
        do {
            let info = try await link.readInfo()
            let name = info.name.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !name.isEmpty else { throw BeamOverError("No name") } // internal: only logged
            let resolved = Resolved(name: name, platform: info.platform, id: info.id, kind: info.kind)
            beamOverLog.info("Name lookup: \(name, privacy: .public)")
            known[id] = resolved
            failures[id] = nil
            notBefore[id] = Date().addingTimeInterval(Self.interval)
            onResult?()
        } catch {
            // Interrupted by a send or Bluetooth going off: not the peer's fault.
            guard !interrupted, hub.centralManager.state == .poweredOn else {
                notBefore[id] = Date().addingTimeInterval(Self.busyDelay)
                return
            }
            let count = (failures[id] ?? 0) + 1
            failures[id] = count
            // A known name stays; otherwise the peer stays hidden until a retry succeeds.
            let delay = known[id] != nil ? 60 : Self.backoff[min(count, Self.backoff.count) - 1]
            beamOverLog.error("Name lookup failed (\(count)), retry in \(Int(delay)) s: \(error.localizedDescription, privacy: .public)")
            notBefore[id] = Date().addingTimeInterval(delay)
        }
    }
}
