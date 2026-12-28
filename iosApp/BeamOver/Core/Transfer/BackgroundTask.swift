#if os(iOS)
import UIKit
@preconcurrency import BackgroundTasks
#else
import Foundation
#endif

/// Time to finish something in the background. iOS: about half a minute; `onExpire` must clean up synchronously, the app may be
/// suspended right after. macOS: nothing expires, but App Nap and idle sleep are held off.
@MainActor
final class BackgroundTask {
    #if os(iOS)
    /// Held by the expiry handler: iOS kills an app that doesn't end every task in time, also one whose owner has let go of it.
    @MainActor
    private final class Token {
        var id: UIBackgroundTaskIdentifier = .invalid

        func end() {
            guard id != .invalid else { return }
            UIApplication.shared.endBackgroundTask(id)
            id = .invalid
        }
    }
    private let token = Token()

    init(_ name: String, onExpire: @escaping @MainActor () -> Void) {
        token.id = UIApplication.shared.beginBackgroundTask(withName: name) { [token] in
            MainActor.assumeIsolated {
                onExpire()
                token.end()
            }
        }
    }

    func end() { token.end() }
    #else
    private var activity: NSObjectProtocol?

    init(_ name: String, onExpire: @escaping @MainActor () -> Void) {
        activity = ProcessInfo.processInfo.beginActivity(options: [.userInitiated, .idleSystemSleepDisabled], reason: name)
    }

    func end() {
        guard let activity else { return }
        ProcessInfo.processInfo.endActivity(activity)
        self.activity = nil
    }
    #endif

    /// For best-effort messages from an expiry handler, which must not wait for them.
    @discardableResult
    static func bestEffort(_ name: String, seconds: Double = 2, _ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        let background = BackgroundTask(name) {}
        let job = Task { @MainActor in
            await work()
            background.end()
        }
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(seconds))
            job.cancel()
            background.end()
        }
        return job
    }
}
