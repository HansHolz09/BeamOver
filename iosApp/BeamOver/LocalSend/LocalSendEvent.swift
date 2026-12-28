import Foundation
import BeamOverCore

enum LocalSendEvent: @unchecked Sendable {
    case peers([LocalSendPeer])
    case offer(IncomingOffer)
    /// Already refused for its number of files.
    case oversized(OversizedOffer)
    case text(ReceivedText)
    case progress(sessionId: String, done: Int64, total: Int64)
    /// `files` are those saved to disk.
    case ended(SessionEnd, files: [ReceivedFile])
    /// A receiver cancelled a transfer BeamOver is sending to `address`.
    case outgoingCancelled(sessionId: String, address: String)
    case multicastBlocked
    /// The layer stopped on its own.
    case halted
}
