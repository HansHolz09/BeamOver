#if os(iOS)
import UIKit
@preconcurrency import BackgroundTasks
#else
import Foundation
#endif

/// What a running transfer holds: the screen stays on, and the app gets time in the background (a `BackgroundTask`, for large
/// transfers on iOS 26 also a `ContinuedTask`). `onExpire` runs once neither lasts any longer and must end the transfer synchronously.
@MainActor
final class TransferHold {
    /// Shown in the background as done, not as failed. Set before `end()`.
    var succeeded = false

    private let name: String
    private let onExpire: @MainActor () -> Void
    private var background: BackgroundTask?
    private var ended = false

    init(_ name: String, onExpire: @escaping @MainActor () -> Void) {
        self.name = name
        self.onExpire = onExpire
        beginBackground()
        #if os(iOS)
        Self.running += 1
        #endif
    }

    func end() {
        guard !ended else { return }
        ended = true
        background?.end()
        background = nil
        #if os(iOS)
        continued?.end(success: succeeded)
        continued = nil
        Self.running -= 1
        #endif
    }

    private func beginBackground() {
        background = BackgroundTask(name) { [weak self] in self?.backgroundExpired() }
    }

    #if os(iOS)
    private static var running = 0 {
        didSet { UIApplication.shared.isIdleTimerDisabled = running > 0 }
    }

    /// Below this the normal background time is enough, and iOS would show a Live Activity for nothing.
    private static func continuedSize(bluetooth: Bool) -> Int64 { bluetooth ? 1 << 20 : 20 << 20 }

    private var continued: ContinuedTask?

    /// Apple allows this only for work the user started, while the app is in front. Harmless to call again.
    func continueInBackground(title: String, subtitle: String, bytes: Int64, bluetooth: Bool = false) {
        guard #available(iOS 26.0, *) else { return }
        guard !ended, continued == nil, bytes >= Self.continuedSize(bluetooth: bluetooth), UIApplication.shared.applicationState == .active else { return }
        continued = ContinuedTask(title: title, subtitle: subtitle, bytes: bytes, onRefused: { [weak self] in self?.continued = nil },
                                  onExpired: { [weak self] in self?.continuedExpired() })
    }

    func progress(_ done: Int64, _ total: Int64) { continued?.progress(done, total) }

    private func backgroundExpired() {
        background = nil // ends itself after this
        if continued?.isRunning != true { onExpire() }
    }

    private func continuedExpired() {
        continued = nil
        guard !ended else { return }
        if UIApplication.shared.applicationState == .active {
            // iOS wants its resources back, but BeamOver is in front: no reason to stop.
            if background == nil { beginBackground() }
        } else {
            // Stopped by the user in the Live Activity, or by iOS.
            onExpire()
        }
    }
    #else
    func continueInBackground(title: String, subtitle: String, bytes: Int64, bluetooth: Bool = false) {}
    func progress(_ done: Int64, _ total: Int64) {}
    private func backgroundExpired() { onExpire() }
    #endif
}

#if os(iOS)
/// A `BGContinuedProcessingTask`, which only keeps the app from being suspended; the transfer doesn't run in it. The identifier has
/// to match the Info.plist and may be registered only once (iOS kills the app otherwise), so each task gets a new one.
@MainActor
private final class ContinuedTask {
    private(set) var isRunning = false
    private let identifier = "\(Bundle.main.bundleIdentifier ?? "").transfer.\(UUID().uuidString)"
    /// A `BGContinuedProcessingTask`, which a stored property can't name before iOS 26.
    private var task: BGTask?
    private var ended = false
    private var done: Int64 = 0
    private var total: Int64
    private let onRefused: @MainActor () -> Void
    private let onExpired: @MainActor () -> Void

    @available(iOS 26.0, *)
    init(title: String, subtitle: String, bytes: Int64, onRefused: @escaping @MainActor () -> Void, onExpired: @escaping @MainActor () -> Void) {
        total = bytes
        self.onRefused = onRefused
        self.onExpired = onExpired
        let registered = BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier, using: .main) { [weak self] task in
            MainActor.assumeIsolated {
                guard let self, let task = task as? BGContinuedProcessingTask else { return task.setTaskCompleted(success: true) }
                self.started(task)
            }
        }
        guard registered else { refused("identifier not permitted"); return }
        let request = BGContinuedProcessingTaskRequest(identifier: identifier, title: title, subtitle: subtitle)
        request.strategy = .fail // now or not at all: the transfer already runs
        let answer: @Sendable (Error?) -> Void = { [weak self] error in
            guard let error else { return }
            Task { @MainActor in self?.refused(String(describing: error)) }
        }
        // Asks a system service, which may take a moment.
        DispatchQueue.global(qos: .userInitiated).async {
            if #available(iOS 27.0, *) {
                BGTaskScheduler.shared.submitTaskRequest(request, completionHandler: answer)
            } else {
                do { try BGTaskScheduler.shared.submit(request) } catch { answer(error) }
            }
        }
    }

    func progress(_ done: Int64, _ total: Int64) {
        self.done = done
        self.total = total
        report()
    }

    /// iOS ends tasks that seem stuck first, so this has to be the real progress.
    private func report() {
        guard #available(iOS 26.0, *), let task = task as? BGContinuedProcessingTask else { return }
        task.progress.totalUnitCount = max(1, total)
        task.progress.completedUnitCount = done
    }

    func end(success: Bool) {
        guard !ended else { return }
        ended = true
        isRunning = false
        if let task {
            task.setTaskCompleted(success: success)
        } else {
            BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: identifier)
        }
        task = nil
    }

    private func started(_ task: BGTask) {
        guard !ended else { return task.setTaskCompleted(success: true) }
        beamOverLog.info("Background: iOS lets the transfer continue")
        self.task = task
        isRunning = true
        report()
        task.expirationHandler = { [weak self] in
            DispatchQueue.main.async { MainActor.assumeIsolated { self?.expired() } }
        }
    }

    private func refused(_ reason: String) {
        guard !ended, task == nil else { return }
        beamOverLog.info("Background: iOS doesn't let the transfer continue: \(reason, privacy: .public)")
        ended = true
        onRefused()
    }

    private func expired() {
        guard !ended else { return }
        beamOverLog.notice("Background: iOS or the user ended the continued transfer")
        isRunning = false
        onExpired()
        end(success: false)
    }
}
#endif
