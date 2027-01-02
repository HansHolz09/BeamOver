import Foundation
import BeamOverCore

enum Phase { case ask, connecting, waiting, joining, transferring, done, failed }

struct TransferState: Equatable {
    var phase: Phase
    var detail: String
    var progress: Double? = nil
    /// 0 when unknown.
    var done: Int64 = 0
    var total: Int64 = 0
    var note: String? = nil
    var check: PeerCheck? = nil
    var isFinished: Bool { phase == .done || phase == .failed }

    /// All bytes out but not yet confirmed shows `confirming`.
    static func moving(_ done: Int64, _ total: Int64, confirming: String? = nil, note: String? = nil) -> TransferState {
        let percent = L10n.percent(done: done, total: total)
        let detail = done >= total ? confirming ?? percent : percent
        return TransferState(phase: .transferring, detail: detail, progress: Format.shared.fraction(done: done, total: total), done: done, total: total, note: note)
    }
}

/// Lets the users of both devices see whether another device is between them.
struct PeerCheck: Codable, Equatable, Sendable {
    /// Six digits, the same on both devices.
    var code: String
    /// A device we don't know calls itself like one we do.
    var isNamesake = false
    /// To the end of a send, not only while the other user is asked.
    var stays = false
}

/// Files that no BeamOver route can carry: two Apple devices without a common Wi-Fi.
struct AirDropHint: Identifiable {
    let id = UUID()
    var peerName: String
    /// One localized sentence.
    var reason: String
    var triedDirect: Bool
    var files: [OutgoingFile]
}

struct IncomingTransfer: Equatable, Identifiable {
    /// Only unique together with the sender for BeamOver, so it holds both there (`IncomingSession.key`).
    var sessionId: String
    var from: String
    var title: String
    var totalSize: Int64
    var state: TransferState
    /// The question may offer "Accept Only This Time": plain Accept would trust the sender.
    var offersOnce = false
    /// The sender can be told apart from others by an id or fingerprint.
    var canBlock = false
    /// Strangers have asked too often: shown without a sound.
    var isQuiet = false
    var id: String { sessionId }
}

enum IncomingAnswer {
    /// Accept, and remember the device as the settings say.
    case accept
    /// Accept without trusting the device for its next files.
    case acceptOnce
    case decline
    /// Decline everything from this device from now on.
    case block

    var removesCard: Bool { self == .decline || self == .block }
}

enum SharedContent {
    case text(AttributedString)
    case files([OutgoingFile])
}
