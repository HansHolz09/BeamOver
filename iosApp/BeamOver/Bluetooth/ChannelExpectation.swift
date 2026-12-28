import CoreBluetooth

/// A receive's claim on the L2CAP channels its sender opens.
@MainActor
final class ChannelExpectation {
    let central: UUID
    private var channels: [CBL2CAPChannel] = []
    private let waiters = Waiters()

    init(central: UUID) { self.central = central }

    func offer(_ channel: CBL2CAPChannel) {
        channels.append(channel)
        waiters.wakeAll()
    }

    func next(until deadline: Date) async throws -> CBL2CAPChannel {
        while channels.isEmpty {
            try Task.checkCancellation()
            let left = deadline.timeIntervalSinceNow
            guard left > 0 else { throw BeamOverError(String(localized: "The other device didn't connect over Bluetooth")) }
            await waiters.wait(timeout: left)
        }
        return channels.removeFirst()
    }
}
