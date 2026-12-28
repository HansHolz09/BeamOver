import Foundation
import BeamOverCore

/// The receiver's end of an encrypted control connection. Messages arrive through its hub, once the peer is known; replies go out here.
@MainActor
final class InboundLink {
    /// What the hub that accepted the connection does with it.
    struct Handler {
        /// Whether the user has decided about a device before; not if it is blocked.
        let isKnown: (String) -> Bool
        /// Whether a question or a transfer is open on the link.
        let isInUse: (InboundLink) -> Bool
        let onMessage: (InboundLink, BeamOverMessage) -> Void
        /// Called once, and only for a link that had a peer. The link is already closed.
        let onClosed: (InboundLink) -> Void
    }

    private let transport: any FrameTransport
    private let source: String
    private let handler: Handler
    private let sender: FrameSender
    private let opener: FrameOpener
    private var attempt: HandshakeLimiter.Attempt?
    /// The first frame waits for its turn (`HandshakeGate`).
    private var delayed: Task<Void, Never>?
    private var deadline: Task<Void, Never>?
    private var isEstablished = false
    /// When the last message came or something was still open on it.
    private var lastUsed = ContinuousClock.now

    /// Who is at the other end, proven; set before the first message.
    private(set) var peer: PeerInfo!
    /// What both users can compare.
    private(set) var code = ""
    private(set) var closed = false
    /// Over Bluetooth.
    var bluetooth: PeripheralLink? { transport as? PeripheralLink }
    /// The next frame may have at most this many bytes.
    var maxFrame: Int32 { opener.maxFrame }

    /// `source`: the address of the peer, for `HandshakeGate`.
    init(_ transport: any FrameTransport, source: String, me: LocalDevice, handler: Handler) {
        self.transport = transport
        self.source = source
        self.handler = handler
        let channel = AppleSecureChannel.companion.responder(identity: me.key.pair, me: me.info)
        sender = FrameSender(channel, over: transport)
        opener = FrameOpener(channel)
        deadline = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(AppleSecureChannel.companion.HANDSHAKE_MILLIS))
            guard !Task.isCancelled, let self, !self.isEstablished else { return }
            beamOverLog.info("Control: a handshake took too long")
            self.close()
        }
    }

    func received(_ frame: Data) {
        guard !closed else { return }
        if attempt != nil {
            // Before the answer to its first frame a peer has nothing to say.
            return delayed == nil ? opener.open(frame) { [weak self] event in self?.handle(event) } : close()
        }
        guard let attempt = HandshakeGate.begin(source: source) else {
            beamOverLog.error("Control: too many unfinished handshakes, refusing another")
            return close()
        }
        self.attempt = attempt
        guard attempt.delayMillis > 0 else { return answer(frame, attempt) }
        delayed = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(attempt.delayMillis))
            guard let self, !self.closed else { return }
            self.delayed = nil
            self.answer(frame, attempt)
        }
    }

    private func answer(_ frame: Data, _ attempt: HandshakeLimiter.Attempt) {
        guard HandshakeGate.startAnswer(attempt) else {
            beamOverLog.error("Control: a handshake from another address goes first")
            return close()
        }
        opener.open(frame) { [weak self] event in
            // Then it got no answer and learned no code.
            if event.kind == .failed { HandshakeGate.refused(attempt) }
            self?.handle(event)
        }
    }

    /// Until every frame received so far was handled.
    func settled() async { await opener.settled() }

    private func handle(_ event: SecureEvent) {
        guard !closed else { return }
        switch event.kind {
        case .reply:
            guard let reply = event.reply else { return }
            Task {
                do { try await sender.write(reply) } catch { close() }
            }
        case .established:
            guard let peer = event.peer?.withSafeName else { return close() }
            self.peer = peer
            code = event.code ?? ""
            isEstablished = true
            lastUsed = .now
            deadline?.cancel()
            if handler.isKnown(peer.id) { explained() }
            beamOverLog.info("Control: connection from \(peer.name, privacy: .public) (\(self.bluetooth == nil ? "LAN" : "Bluetooth", privacy: .public))")
        case .message:
            lastUsed = .now
            if let message = event.message { handler.onMessage(self, message) }
        case .unknown: break // from a newer version
        default:
            beamOverLog.error("Control: the channel broke")
            close()
        }
    }

    /// The peer is no stranger who tries codes: known, or its offer or text was shown to the user.
    func explained() {
        if let attempt { HandshakeGate.explained(attempt) }
    }

    /// Nothing is open on it, and the user hasn't decided about its peer: a new connection may take its place.
    var isExpendable: Bool { !handler.isInUse(self) && !(peer.map { handler.isKnown($0.id) } ?? false) }

    /// Closes it once nothing was open on it for `limit`.
    func closeWhenIdle(after limit: Duration) async {
        while !closed, !Task.isCancelled {
            if handler.isInUse(self) { lastUsed = .now }
            let left = limit - lastUsed.duration(to: .now)
            guard left > .zero else {
                beamOverLog.info("Control: nothing open, closing the connection")
                return close()
            }
            try? await Task.sleep(for: min(left, .seconds(5)))
        }
    }

    func send(_ message: BeamOverMessage) async throws {
        guard !closed else { throw BeamOverError(String(localized: "Disconnected")) }
        try await sender.send(message)
    }

    /// Another client of the same device took over the connection, which stays.
    func replaced() { end() }

    func close() {
        guard !closed else { return }
        end()
        transport.close()
    }

    private func end() {
        guard !closed else { return }
        closed = true
        sender.end()
        if let delayed, let attempt {
            delayed.cancel()
            // It got no answer and learned no code.
            HandshakeGate.refused(attempt)
        }
        deadline?.cancel()
        if isEstablished { handler.onClosed(self) }
    }
}
