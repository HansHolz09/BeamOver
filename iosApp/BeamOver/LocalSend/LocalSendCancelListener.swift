import Foundation
import Network
import BeamOverCore

/// Hears the receiver's cancel during a send without a server (`LocalSendServer`) of our own: a receiver sends it to the port that the
/// offer names, and else an upload would go on to the end. To everything else it answers 404, so this device shows up nowhere as a
/// receiver.
final class LocalSendCancelListener: @unchecked Sendable {
    private static let startTime: Double = 2
    private static let requestTime: Double = 5

    let port: Int32
    private let listener: NWListener

    private init(listener: NWListener, port: Int32) {
        self.listener = listener
        self.port = port
    }

    /// Only connections from `address` are taken. Nil if it can't listen; then the send goes on without.
    static func start(identity: LocalSendIdentity, from address: String,
                      onCancel: @escaping @Sendable (_ sessionId: String) -> Void) async -> LocalSendCancelListener? {
        do {
            let listener = try NWListener(using: LocalSendNet.parameters(tls: LocalSendTLS.server(identity)))
            listener.newConnectionHandler = { connection in
                guard LocalSendNet.host(of: connection.endpoint) == address else { return connection.cancel() }
                Task { await serve(connection, onCancel: onCancel) }
            }
            let ready = Pending<Void>()
            listener.stateUpdateHandler = { state in
                switch state {
                case .ready: ready.finish(.success(()))
                case .failed(let error), .waiting(let error): ready.finish(.failure(error))
                case .cancelled: ready.finish(.failure(CancellationError()))
                default: break
                }
            }
            listener.start(queue: localSendQueue)
            do { try await withTimeout(startTime) { try await ready.value() } } catch {
                listener.cancel()
                throw error
            }
            return LocalSendCancelListener(listener: listener, port: Int32(listener.port?.rawValue ?? 0))
        } catch {
            localSendLog.error("No listener for a cancel: \(String(describing: error), privacy: .public)")
            return nil
        }
    }

    func close() { listener.cancel() }

    private static func serve(_ connection: NWConnection, onCancel: @escaping @Sendable (String) -> Void) async {
        let stream = LocalSendStream(connection)
        defer { stream.close() }
        try? await withTimeout(requestTime) {
            try await stream.open(timeout: requestTime)
            guard let request = try await stream.readHead(idle: requestTime)?.request() else { return }
            let isCancel = LocalSendReceiver.companion.route(method: request.method, path: request.path) == .cancel
            let reply = isCancel ? HttpReply.companion.empty(status: 200) : LocalSendReceiver.companion.notFound()
            try await stream.write(LocalSendBridge.shared.response(reply: reply, keepAlive: false))
            if isCancel, let sessionId = request.query["sessionId"] { onCancel(sessionId) }
            await stream.drain(for: 1)
        }
    }
}

extension DeviceInfo {
    func listening(on port: Int32) -> DeviceInfo {
        doCopy(alias: alias, version: version, deviceModel: deviceModel, deviceType: deviceType, fingerprint: fingerprint, port: KotlinInt(int: port),
               scheme: scheme, download: download, announce: announce, announcement: announcement, beamOverId: beamOverId)
    }
}
