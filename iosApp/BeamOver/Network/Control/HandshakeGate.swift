import Foundation
import BeamOverCore

/// Slows down strangers who start handshakes and leave (`HandshakeLimiter` in shared/, which says when to call what): one for Bluetooth
/// and the LAN together.
@MainActor
enum HandshakeGate {
    private static let limiter = HandshakeLimiter()

    /// `source`: the address the connection comes from. Nil: close the connection.
    static func begin(source: String) -> HandshakeLimiter.Attempt? { limiter.begin(nowMillis: monotonicMillis(), source: source) }

    /// False: another source took the place. Close the connection without an answer.
    static func startAnswer(_ attempt: HandshakeLimiter.Attempt) -> Bool { limiter.startAnswer(attempt: attempt) }

    static func explained(_ attempt: HandshakeLimiter.Attempt) { limiter.explained(attempt: attempt) }

    static func refused(_ attempt: HandshakeLimiter.Attempt) { limiter.refused(attempt: attempt) }
}
