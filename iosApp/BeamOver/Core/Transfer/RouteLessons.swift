import Foundation
import BeamOverCore

/// What a running send learns about the routes to its receiver: `known` has it at once, `publish` keeps it for the next sends.
/// Belongs to the task that sends.
final class RouteLessons {
    typealias Change = (PeerRoutes, _ now: Int64) -> PeerRoutes

    private(set) var known: PeerRoutes
    private let tag: String
    private let publish: (@escaping Change) -> Void

    init(_ known: PeerRoutes, tag: String, publish: @escaping (@escaping Change) -> Void) {
        self.known = known
        self.tag = tag
        self.publish = publish
    }

    func connected(_ route: Route, millis: Int64) {
        beamOverLog.info("\(self.tag, privacy: .public): \(route.name, privacy: .public) connected after \(millis) ms")
        learn { $0.connected(route: route, now: $1, setupMs: millis) }
    }

    func transferred(_ route: Route, bytes: Int64, millis: Int64) {
        beamOverLog.info("\(self.tag, privacy: .public): \(bytes) bytes over \(route.name, privacy: .public) in \(millis) ms")
        learn { $0.transferred(route: route, now: $1, bytes: bytes, millis: millis) }
    }

    func reached(_ route: Route, bytesPerSecond: Int64) {
        learn { $0.transferred(route: route, now: $1, bytes: bytesPerSecond, millis: 1000) }
    }

    func failed(_ route: Route) { learn { $0.failed(route: route, now: $1) } }

    private func learn(_ change: @escaping Change) {
        known = change(known, Identity.now)
        publish(change)
    }
}
