import AppKit

/// A send the extension handed to the app (see `ShareDelegation`): mirrors its progress and cancels it on
/// request. If the app does not answer in time, the sheet falls back to "Send in BeamOver".
@MainActor
@Observable
final class ShareHandOff {
    enum Outcome { case sent, failed, unreachable }

    private(set) var target: String?
    private(set) var state: TransferState?

    /// Set once the app has been asked.
    @ObservationIgnored private var id: String?
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var token: Int32 = -1
    @ObservationIgnored private var finished: (Outcome) -> Void = { _ in }

    var isActive: Bool { task != nil }

    func start(to key: String, folder: @escaping (String) async throws -> ShareInbox.Folder, finished: @escaping (Outcome) -> Void) {
        guard task == nil else { return }
        let id = UUID().uuidString
        self.finished = finished
        target = key
        state = TransferState(phase: .connecting, detail: String(localized: "Continuing in BeamOver …", comment: "Mac share sheet: the BeamOver app takes over the send because it joins the other device's Wi-Fi"))
        task = Task { [self] in
            let ready: ShareInbox.Folder
            do {
                ready = try await folder(id)
            } catch {
                beamOverLog.error("Share: hand-over to the app failed: \(String(describing: error), privacy: .public)")
                if state?.isFinished == false { state = TransferState(phase: .failed, detail: error is CancellationError ? L10n.cancelled : error.localizedDescription) }
                return end(.failed)
            }
            guard !Task.isCancelled else {
                ready.remove()
                return end(.failed)
            }
            self.id = id
            token = ShareDelegation.observe(ShareDelegation.statusChanged) { [weak self] in self?.refresh() }
            shareLog.info("Handing the send to \(key, privacy: .public) to the app (\(id, privacy: .public))")
            openApp(id: id)
            await watch(id: id, folder: ready)
        }
    }

    private func end(_ outcome: Outcome) {
        id = nil
        task = nil
        finished(outcome)
    }

    /// Waits briefly for the app to confirm.
    func cancel() async {
        guard let task else { return }
        if state?.isFinished == false { state = TransferState(phase: .failed, detail: L10n.cancelled) }
        guard let id else {  // the files are still being copied for the app
            task.cancel()
            return await task.value
        }
        ShareDelegation.requestCancel(id)
        let deadline = Date().addingTimeInterval(3)
        // `watch` may see the end first; it then forgets the id and removes the status.
        while self.id == id, ShareDelegation.status(for: id)?.isFinished != true, Date() < deadline {
            try? await Task.sleep(for: .milliseconds(100))
        }
        task.cancel()
        await task.value
    }

    private func openApp(id: String) {
        let configuration = NSWorkspace.OpenConfiguration()
        configuration.activates = false
        configuration.addsToRecentItems = false
        configuration.promptsUserIfNeeded = false
        NSWorkspace.shared.open([ShareDelegation.url(for: id)], withApplicationAt: Bundle.containingApp, configuration: configuration) { _, error in
            if let error { beamOverLog.error("Share: starting BeamOver failed: \(error.localizedDescription, privacy: .public)") }
        }
    }

    private static let statusTime: Double = 10

    private func watch(id: String, folder: ShareInbox.Folder) async {
        let answerBy = Date().addingTimeInterval(ShareDelegation.answerTime)
        var answered = false
        /// The app writes its status before it starts, so it never stays away for long.
        var seenAt = Date()
        var outcome = Outcome.failed
        while !Task.isCancelled {
            if let status = ShareDelegation.status(for: id) {
                answered = true
                seenAt = Date()
                apply(status)
                if status.isFinished {
                    outcome = status.phase == .done ? .sent : .failed
                    break
                }
            }
            if answered {
                if !appIsRunning || Date().timeIntervalSince(seenAt) > Self.statusTime {
                    state = TransferState(phase: .failed, detail: String(localized: "BeamOver quit before the transfer finished.", comment: "Mac share sheet: the BeamOver app that took over the send is no longer running"))
                    break
                }
            } else if Date() >= answerBy {
                shareLog.info("The app did not answer, withdrawing \(id, privacy: .public)")
                ShareDelegation.requestCancel(id)
                outcome = .unreachable
                state = nil
                target = nil
                break
            }
            try? await Task.sleep(for: .milliseconds(500))
        }
        if Task.isCancelled { outcome = .failed }
        ShareDelegation.cancel(token)
        token = -1
        folder.remove()  // what the app did not take
        ShareDelegation.removeStatus(id)
        end(outcome)
    }

    private func refresh() {
        guard let id, task != nil, let status = ShareDelegation.status(for: id) else { return }
        apply(status)
    }

    private func apply(_ status: ShareDelegation.Status) {
        // A cancel shown here already must not be overwritten by a late progress update.
        guard state?.isFinished != true || status.isFinished else { return }
        let phase: Phase = switch status.phase {
        case .connecting: .connecting
        case .waiting: .waiting
        case .transferring: .transferring
        case .done: .done
        case .failed: .failed
        }
        state = TransferState(phase: phase, detail: status.detail, progress: status.progress, check: status.check)
    }

    private var appIsRunning: Bool {
        let app = Bundle.containingApp.standardizedFileURL
        return NSWorkspace.shared.runningApplications.contains { $0.bundleURL?.standardizedFileURL == app }
    }
}
