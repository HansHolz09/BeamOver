import CoreBluetooth
import BeamOverCore

/// A remote central connected to our GATT server; what goes to it goes out as notifications. App, share extension and a quick reconnect of
/// one device share the connection, so a new first frame starts a new `InboundLink` on it.
@MainActor
final class PeripheralLink: FrameTransport {
    /// As long as no client is known, as `SecureChannel` in shared/ allows for a handshake.
    private static let maxFirstFrame: Int32 = 4096
    let central: CBCentral
    private weak var hub: BleHub?
    private let assembler = AppleFrameAssembler()
    private var link: InboundLink?
    var infoSnapshot: Data?
    var lastActivity = Date()
    private(set) var subscribed = false
    private(set) var closed = false
    private let subscriptionWaiters = Waiters()
    /// Chunks of two frames must never interleave, not even those of a link and its successor.
    private let writeLock = SendLock()

    init(central: CBCentral, hub: BleHub) {
        self.central = central
        self.hub = hub
    }

    /// `start` makes the link of a new client.
    func received(_ chunk: Data, start: () -> InboundLink?) {
        let frame = assembler.feed(chunk: chunk, maxFrame: closed ? Self.maxFirstFrame : link?.maxFrame ?? Self.maxFirstFrame)
        if assembler.refused {
            close()
            return assembler.reset()
        }
        guard let frame else { return }
        if AppleSecureChannel.companion.startsHandshake(frame: frame) {
            link?.replaced()
            closed = false
            link = start()
        }
        guard let link, !closed else { return close() }
        link.received(frame)
    }

    func didSubscribe() {
        subscribed = true
        subscriptionWaiters.wakeAll()
    }

    /// A peripheral can't disconnect the central: the closed link stays registered and ignores what is written to it, until a new client
    /// starts or the central unsubscribes.
    func close() {
        guard !closed else { return }
        closed = true
        subscriptionWaiters.wakeAll()
        hub?.wakeSenders()
        link?.close()
    }

    /// The central subscribes right after connecting; this gives it a moment.
    func ready(cancellable: Bool, until deadline: Date) async throws {
        while !subscribed && !closed {
            if cancellable { try Task.checkCancellation() }
            let left = deadline.timeIntervalSinceNow
            guard left > 0 else { throw BeamOverError(String(localized: "The other device isn't listening")) }
            await subscriptionWaiters.wait(timeout: left, cancellable: cancellable)
        }
        if closed { throw BeamOverError(String(localized: "Disconnected")) }
    }

    func write(_ frame: Data, until deadline: Date) async throws {
        try await writeLock.acquire(cancellable: false)
        defer { writeLock.release() }
        do {
            guard let hub else { throw BeamOverError(String(localized: "Disconnected")) }
            for chunk in try BeamOverBridge.shared.chunks(frame: frame, maxChunk: Int32(max(20, central.maximumUpdateValueLength))) {
                try await hub.notify(chunk, via: self, until: min(deadline, Date().addingTimeInterval(5)))
            }
        } catch {
            close()
            throw error
        }
    }
}
