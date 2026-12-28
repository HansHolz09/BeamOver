import Foundation
import BeamOverCore

/// How a send reaches the control server of its device.
@MainActor
protocol ClientTransport: FrameTransport {
    /// Connects. From then on `link` gets the frames that arrive (`received`) and hears of a lost connection (`lost`).
    func connect(for link: ControlLink) async throws
}

/// The sender's end of an encrypted control connection, over Bluetooth or the LAN.
@MainActor
final class ControlLink {
    private let transport: any ClientTransport
    private let sender: FrameSender
    private let opener: FrameOpener
    private let hello: Data?
    private let established = Pending<Established>()
    private let inbox = MessageQueue()

    private struct Established: @unchecked Sendable { let reply: Data?; let peer: PeerInfo; let code: String }

    /// What both users can compare; set by `open`.
    private(set) var code = ""
    private(set) var isDisconnected = false

    /// Files over Bluetooth run on this very connection; nil on the LAN.
    var bluetooth: CentralLink? { transport as? CentralLink }
    /// Only `Route.lan` and `Route.peerWifi` may be offered over the LAN: joining a hotspot would take the connection down.
    var viaLan: Bool { bluetooth == nil }
    /// The next frame may have at most this many bytes.
    var maxFrame: Int32 { opener.maxFrame }

    init(_ transport: any ClientTransport, me: LocalDevice, wanted: WantedPeer) {
        self.transport = transport
        let channel = AppleSecureChannel.companion.initiator(identity: me.key.pair, me: me.info, wanted: wanted)
        sender = FrameSender(channel, over: transport)
        opener = FrameOpener(channel)
        hello = channel.start()
    }

    /// Returns the device it is connected to, which proved to be the wanted one. Throws `FailureCode.wrongDevice` if another one answered.
    func open() async throws -> PeerInfo {
        do {
            try await transport.connect(for: self)
            let deadline = Task { [established] in
                try? await Task.sleep(for: .milliseconds(AppleSecureChannel.companion.HANDSHAKE_MILLIS))
                established.finish(.failure(BeamOverError(noHandshakeReply)))
            }
            defer { deadline.cancel() }
            guard let hello else { throw BeamOverError(handshakeRefused) }
            try await sender.write(hello)
            let peer = try await established.value()
            if let reply = peer.reply { try await sender.write(reply) }
            code = peer.code
            return peer.peer
        } catch {
            close()
            throw error
        }
    }

    func received(_ frame: Data) {
        guard !isDisconnected else { return }
        opener.open(frame) { [weak self] event in self?.handle(event) }
    }

    /// Until every frame received so far was handled.
    func settled() async { await opener.settled() }

    func lost(_ error: Error) {
        guard !isDisconnected else { return }
        isDisconnected = true
        established.finish(.failure(error))
        inbox.fail(error)
    }

    private func handle(_ event: SecureEvent) {
        switch event.kind {
        case .established:
            guard let peer = event.peer?.withSafeName, let code = event.code else { return }
            established.finish(.success(Established(reply: event.reply, peer: peer, code: code)))
        case .message:
            if let message = event.message { inbox.deliver(message) }
        case .wrongDevice:
            beamOverLog.error("Control: another device answered (\(event.peer?.id ?? "?", privacy: .public))")
            established.finish(.failure(BeamOverError(.wrongDevice)))
            close()
        case .failed:
            beamOverLog.error("Control: the channel broke")
            close()
        default: break // a message of a newer version
        }
    }

    func send(_ message: BeamOverMessage) async throws {
        guard !isDisconnected else { throw inbox.failure ?? BeamOverError(connectionLost) }
        try await sender.send(message)
    }

    func next(timeout: Double) async throws -> BeamOverMessage { try await inbox.next(timeout: timeout) }

    func close() {
        transport.close()
        lost(BeamOverError(connectionLost))
    }

    /// A `Failure` throws.
    func expect<T: BeamOverMessage>(_ type: T.Type, timeout: Double) async throws -> T {
        let deadline = Date().addingTimeInterval(timeout)
        while true {
            let message = try await next(timeout: max(0.1, deadline.timeIntervalSinceNow))
            if let match = message as? T { return match }
            if let failure = message as? BeamOverMessage.Failure { throw BeamOverError(L10n.reason(of: failure), code: failure.failureCode) }
        }
    }

    /// Whether the receiver gave up on the session; `throwFailureReceived` says why.
    func hasFailure(sessionId: String) -> Bool {
        inbox.contains { ($0 as? BeamOverMessage.Failure)?.sessionId == sessionId }
    }

    /// Reads what arrived while a route was being set up. Throws if the receiver gave up on the session: another offer would ask its
    /// user again. Everything else was about the route that failed.
    func throwFailureReceived(sessionId: String) async throws {
        while let message = try? await next(timeout: 0.05) {
            if let failure = message as? BeamOverMessage.Failure, failure.sessionId == sessionId {
                throw BeamOverError(L10n.reason(of: failure), code: failure.failureCode)
            }
        }
        try Task.checkCancellation()
    }

    /// Best effort, in a task of its own: it still goes out when the calling send is already cancelled.
    func sendFailure(sessionId: String, reason: String, code: FailureCode? = nil) async {
        await Task { @MainActor in
            _ = try? await withTimeout(6) { try await self.send(BeamOverMessage.Failure(sessionId: sessionId, reason: reason, code: code?.wire)) }
        }.value
    }
}
