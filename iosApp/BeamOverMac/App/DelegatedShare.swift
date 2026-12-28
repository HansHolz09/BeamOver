import Foundation
import BeamOverCore

/// Sends that the share extension hands to the app (see `ShareDelegation`, and `ShareHandOff` on the
/// extension's side).
@MainActor
final class DelegatedShare {
    private let engine: BeamOverEngine
    @MainActor
    private final class Running {
        let key: String
        /// Requests of the same device send one after the other, in this order.
        let number: Int
        var peer: NearbyPeer?
        var task: Task<Void, Never>?

        init(key: String, number: Int) {
            self.key = key
            self.number = number
        }
    }

    private var running: [String: Running] = [:]
    private var count = 0
    private var cancelToken: Int32 = -1
    /// For `MacApp` to quit a BeamOver that was started only for it.
    var onFinish: () -> Void = {}

    /// The device was in Bluetooth range seconds ago.
    private static let searchTime: Double = 20

    init(engine: BeamOverEngine) {
        self.engine = engine
    }

    var isRunning: Bool { !running.isEmpty }

    /// The extension is starting BeamOver for a hand-over: it then starts without its window.
    static var isPending: Bool {
        ShareInbox.delegations().contains { $0.age < ShareDelegation.maxRequestAge && !ShareDelegation.isCancelled($0.id) }
    }

    func handle(id: String) {
        guard running[id] == nil else { return }
        guard let pending = ShareInbox.delegations().first(where: { $0.id == id }) else {
            beamOverLog.error("Share hand-over \(id, privacy: .public): nothing waiting in the inbox")
            return onFinish()
        }
        guard pending.age < ShareDelegation.maxRequestAge, !ShareDelegation.isCancelled(id) else {
            beamOverLog.info("Share hand-over \(id, privacy: .public): withdrawn by the share sheet")
            ShareDelegation.removeCancel(id)
            return onFinish()
        }
        guard let (payload, folder) = ShareInbox.take(delegation: id), let key = payload.target else { return onFinish() }
        let files = BeamOverEngine.adopt(payload.files, from: folder)
        guard !files.isEmpty || !(payload.text ?? "").isEmpty else {
            beamOverLog.error("Share hand-over \(id, privacy: .public): no content")
            report(id, .failed, String(localized: "BeamOver can't do anything with this content."))
            return onFinish()
        }
        beamOverLog.info("Share hand-over \(id, privacy: .public): sending \(files.count) file(s) to \(key, privacy: .public) for the share sheet")
        report(id, .connecting, L10n.connecting)  // tells the sheet that the app took over
        if running.isEmpty {
            cancelToken = ShareDelegation.observe(ShareDelegation.cancelRequested) { [weak self] in self?.cancelIfRequested() }
        }
        count += 1
        let entry = Running(key: key, number: count)
        running[id] = entry
        entry.task = Task { await send(id: id, entry, files: files, plain: payload.text, html: payload.html) }
    }

    private func send(id: String, _ entry: Running, files: [OutgoingFile], plain: String?, html: String?) async {
        let key = entry.key
        defer {
            running[id] = nil
            ShareDelegation.removeCancel(id)
            if running.isEmpty {
                ShareDelegation.cancel(cancelToken)
                cancelToken = -1
            }
            onFinish()
        }
        // BeamOver may have started for this hand-over alone, with no device list on screen.
        engine.beginSearching()
        defer { engine.endSearching() }
        // The engine runs one send per device and ignores a second one: wait for this one's turn.
        while engine.sendTasks[key] != nil || running.values.contains(where: { $0.key == key && $0.number < entry.number }) {
            if Task.isCancelled || ShareDelegation.isCancelled(id) { return report(id, .failed, L10n.cancelled) }
            try? await Task.sleep(for: .milliseconds(250))
        }
        let deadline = Date().addingTimeInterval(Self.searchTime)
        var found: NearbyPeer?
        while !Task.isCancelled, Date() < deadline {
            if ShareDelegation.isCancelled(id) { return report(id, .failed, L10n.cancelled) }
            if let peer = engine.peers.first(where: { $0.id == key }) {
                found = peer
                break
            }
            try? await Task.sleep(for: .milliseconds(250))
        }
        guard let peer = found else {
            return report(id, .failed, Task.isCancelled ? L10n.cancelled : String(localized: "Not found", comment: "A suggested device did not show up"))
        }
        entry.peer = peer
        if !files.isEmpty {
            engine.sendFiles(to: peer, files: files)
        } else if let plain {
            engine.sendText(to: peer, plain: plain, html: html)
        }
        let sentAt = Date()
        var last: ShareDelegation.Status?
        var started = false
        while true {
            let state = engine.outgoing[key]
            if let state {
                started = true
                let status = Self.status(id, state)
                if status != last {
                    ShareDelegation.write(status)
                    last = status
                }
                if state.isFinished { break }
            } else if started || Date().timeIntervalSince(sentAt) > 5 {
                // The state is gone without an end (should not happen): say so instead of
                // hanging.
                report(id, .failed, L10n.cancelled)
                break
            }
            try? await Task.sleep(for: .milliseconds(100))
        }
        beamOverLog.info("Share hand-over \(id, privacy: .public): \(last?.phase.rawValue ?? "-", privacy: .public)")
    }

    private func cancelIfRequested() {
        for (id, entry) in running where ShareDelegation.isCancelled(id) {
            beamOverLog.info("Share hand-over \(id, privacy: .public): cancelled in the share sheet")
            // The engine's state then ends the hand-over too.
            if let peer = entry.peer { engine.cancel(peer) } else { entry.task?.cancel() }
        }
    }

    private func report(_ id: String, _ phase: ShareDelegation.Status.Phase, _ detail: String) {
        ShareDelegation.write(ShareDelegation.Status(id: id, phase: phase, detail: detail, progress: nil))
    }

    private static func status(_ id: String, _ state: TransferState) -> ShareDelegation.Status {
        let phase: ShareDelegation.Status.Phase = switch state.phase {
        case .ask, .connecting, .joining: .connecting
        case .waiting: .waiting
        case .transferring: .transferring
        case .done: .done
        case .failed: .failed
        }
        var detail = state.detail
        if state.phase == .transferring, let note = state.note, !note.isEmpty { detail += "\n" + note }
        return ShareDelegation.Status(id: id, phase: phase, detail: detail, progress: state.progress, check: state.check)
    }
}
