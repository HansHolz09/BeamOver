import Foundation
import BeamOverCore

/// A send's way over the Wi-Fi that its receiver opens. Only the app has one (`HotspotJoin`): an extension may not change the Wi-Fi.
@MainActor
protocol HotspotRoute: AnyObject {
    /// Another transfer needs the Wi-Fi as it is.
    var isBlocked: Bool { get }
    /// `waiting` runs again and again while another transfer uses the Wi-Fi, and ends the wait by throwing. `hasOther`: there is another
    /// route to try, so the wait is short.
    func reserve(hasOther: Bool, waiting: () async throws -> Void) async throws
    func connect(to ready: BeamOverMessage.HotspotReady, key: String, retrying: (Int, Int) -> Void, joined: () -> Void,
                 giveUp: @escaping @Sendable () async -> String?) async throws -> SecureStream
    /// The user dismissed the system's question.
    func isRefusal(_ error: Error) -> Bool
    func release()
}
