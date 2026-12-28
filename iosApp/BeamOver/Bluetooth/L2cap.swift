import Foundation
import BeamOverCore

/// Route.bluetooth: file bytes over a Bluetooth LE L2CAP channel. The receiver publishes the channel and tells its PSM in ChannelReady;
/// the sender, the GATT central anyway, opens it. The channel itself has no Bluetooth encryption (no pairing).
@MainActor
enum L2cap {
    /// Shorter than `acceptTimeout`, so the sender can offer the next route while the receiver still listens.
    static let connectTimeout: Double = 15
    static let acceptTimeout: Double = 30

    static func connect(via link: CentralLink, psm: Int32, key: String) async throws -> SecureStream {
        let channel = try await link.openChannel(psm: psm, timeout: connectTimeout)
        let stream = try await StreamHandshake.connect(L2capConnection(channel), key: key)
        beamOverLog.info("L2CAP connected to psm \(psm)")
        return stream
    }

    /// The handshakes run side by side, so a stranger's channel that stalls does not hold up the sender's.
    static func accept(_ expectation: ChannelExpectation, key: String) async throws -> SecureStream {
        let deadline = Date().addingTimeInterval(acceptTimeout)
        let accepted = Pending<SecureStream>()
        var handshakes: [Task<Void, Never>] = []
        let listener = Task {
            do {
                while true {
                    let connection = L2capConnection(try await expectation.next(until: deadline))
                    handshakes.append(Task {
                        do {
                            let stream = try await StreamHandshake.accept(connection, key: key)
                            if !accepted.finish(.success(stream)) { stream.close() }
                        } catch {
                            beamOverLog.error("L2CAP: handshake failed: \(error.localizedDescription, privacy: .public)")
                        }
                    })
                }
            } catch {
                accepted.finish(.failure(error))
            }
        }
        defer {
            listener.cancel()
            handshakes.forEach { $0.cancel() }
        }
        let stream = try await accepted.value()
        beamOverLog.info("L2CAP accepted")
        return stream
    }
}
