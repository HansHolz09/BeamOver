import Foundation
import BeamOverCore

/// An offer from the moment it arrives until its files are here or it is given up. Any connection of its sender may continue it.
@MainActor
final class IncomingSession {
    let peer: PeerInfo
    var offer: BeamOverMessage.Offer
    var link: InboundLink
    var accepted = false
    /// On the card, not by the receive rules.
    var acceptedByUser = false
    var task: Task<Void, Never>?
    /// The current run; a re-offer starts a new one.
    var attempt: FileReceive?
    /// By the current run, for `outstanding`.
    var received: Int64 = 0
    /// Across all routes tried: iOS grants more time only while BeamOver is in front, so what the first run got must not end with it.
    var hold: TransferHold?

    var totalBytes: Int64 { offer.files.reduce(0) { $0 + $1.size } }
    /// What an accepted offer will still take from the disk.
    var outstanding: Int64 { accepted ? max(0, totalBytes - received) : 0 }

    var key: String { Self.key(of: peer, offer.sessionId) }

    init(offer: BeamOverMessage.Offer, link: InboundLink) {
        peer = link.peer
        self.offer = offer
        self.link = link
    }

    /// Senders choose their session ids, so one alone says nothing.
    static func key(of peer: PeerInfo, _ sessionId: String) -> String { "\(peer.id)/\(sessionId)" }
}

/// How the last sessions ended, so that an offer that crossed the end on its way doesn't ask the user again.
struct EndedSessions {
    private static let limit = 50
    private var reasons: [(key: String, reason: FailureCode)] = []

    func reason(_ key: String) -> FailureCode? { reasons.last { $0.key == key }?.reason }

    mutating func add(_ key: String, _ reason: FailureCode) {
        reasons.append((key, reason))
        if reasons.count > Self.limit { reasons.removeFirst() }
    }
}
