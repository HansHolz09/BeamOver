import SwiftUI

enum SendTarget: Identifiable {
    case beamOver(NearbyPeer)
    case localSend(LocalSendDevice)

    var id: String {
        switch self {
        case .beamOver(let peer): peer.id
        case .localSend(let device): device.id
        }
    }

    var name: String {
        switch self {
        case .beamOver(let peer): peer.name
        case .localSend(let device): device.name
        }
    }
}

enum OutgoingContent {
    case text(AttributedString, Font.Context)
    case files([OutgoingFile])
}

extension BeamOverEngine {
    /// Returns what the user has to do first if there is nothing to send.
    func send(_ content: OutgoingContent, to target: SendTarget) -> String? {
        switch content {
        case .text(let text, let context):
            let plain = RichTextBridge.plain(text).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !plain.isEmpty else { return String(localized: "Write or paste some text first") }
            switch target {
            case .beamOver(let peer): sendText(to: peer, plain: plain, html: RichTextBridge.html(text, context: context))
            case .localSend(let device): localSend.sendText(to: device, text: plain)
            }
        case .files(let files):
            guard !files.isEmpty else { return String(localized: "Choose some files first") }
            switch target {
            case .beamOver(let peer): sendFiles(to: peer, files: files)
            case .localSend(let device): localSend.sendFiles(to: device, files: files)
            }
        }
        return nil
    }

    func state(of target: SendTarget) -> TransferState? {
        switch target {
        case .beamOver(let peer): sends[peer.id]?.value
        case .localSend(let device): localSend.liveSends[device.id]?.value
        }
    }

    func isSending(to target: SendTarget) -> Bool {
        switch target {
        case .beamOver(let peer): sendTasks[peer.id] != nil && sends[peer.id]?.value.isFinished == false
        case .localSend(let device): localSend.isSending(to: device)
        }
    }

    func cancel(_ target: SendTarget) {
        if isSending(to: target) { Feedback.notify(.cancelled) }
        switch target {
        case .beamOver(let peer): cancel(peer)
        case .localSend(let device): localSend.cancel(device)
        }
    }
}
