#if os(macOS)
import Foundation
import notify

/// How the Mac share extension hands a send to the app when the route joins the receiver's Wi-Fi: airportd asks
/// the user before a sandboxed process switches networks. Files in the App Group container carry the state,
/// Darwin notifications (which a sandboxed extension may post and observe) announce it. Protocol:
/// docs/TECHNICAL.md › macOS › Share extension.
enum ShareDelegation {
    struct Status: Codable, Equatable, Sendable {
        enum Phase: String, Codable, Sendable { case connecting, waiting, transferring, done, failed }
        var id: String
        var phase: Phase
        var detail: String
        var progress: Double?
        var check: PeerCheck?
        var isFinished: Bool { phase == .done || phase == .failed }
    }

    /// The extension waits this long for the app's first status before it falls back.
    static let answerTime: Double = 6
    /// The extension has given up on an older request.
    static let maxRequestAge: Double = 20

    static var statusChanged: String { ShareInbox.appGroup + ".share.status" }
    static var cancelRequested: String { ShareInbox.appGroup + ".share.cancel" }

    static func url(for id: String) -> URL {
        var components = URLComponents()
        components.scheme = ShareInbox.openURL.scheme
        components.host = ShareInbox.openURL.host
        components.queryItems = [URLQueryItem(name: "delegate", value: id)]
        return components.url ?? ShareInbox.openURL
    }

    static func id(in url: URL) -> String? {
        URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "delegate" }?.value
    }

    private static var directory: URL? {
        FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: ShareInbox.appGroup)?
            .appendingPathComponent("Delegation", isDirectory: true)
    }

    /// The id comes with a URL any app could open: only a UUID becomes part of a file name.
    private static func file(_ kind: String, _ id: String) -> URL? {
        guard let directory, let id = UUID(uuidString: id) else { return nil }
        return directory.appendingPathComponent("\(kind)-\(id.uuidString)")
    }

    private static func write(_ data: Data, to url: URL) {
        try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: url, options: .atomic)
    }

    private static func removeLeftovers() {
        guard let directory else { return }
        let manager = FileManager.default
        for entry in (try? manager.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
            let modified = (try? entry.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? .now
            if modified.timeIntervalSinceNow < -3600 { try? manager.removeItem(at: entry) }
        }
    }

    static func write(_ status: Status) {
        guard let url = file("status", status.id), let data = try? JSONEncoder().encode(status) else { return }
        write(data, to: url)
        notify_post(statusChanged)
    }

    static func status(for id: String) -> Status? {
        guard let url = file("status", id), let data = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(Status.self, from: data)
    }

    static func removeStatus(_ id: String) {
        if let url = file("status", id) { try? FileManager.default.removeItem(at: url) }
        removeLeftovers()
    }

    static func requestCancel(_ id: String) {
        guard let url = file("cancel", id) else { return }
        write(Data(), to: url)
        notify_post(cancelRequested)
    }

    static func isCancelled(_ id: String) -> Bool {
        file("cancel", id).map { FileManager.default.fileExists(atPath: $0.path) } ?? false
    }

    static func removeCancel(_ id: String) {
        if let url = file("cancel", id) { try? FileManager.default.removeItem(at: url) }
    }

    /// The extension's route plan needs it, but the extension cannot find out by itself.
    private static let canJoinKey = "macAppCanJoin"

    static var appCanJoin: Bool {
        UserDefaults(suiteName: ShareInbox.appGroup)?.bool(forKey: canJoinKey) ?? false
    }

    private static let needsLocationKey = "macAppNeedsLocation"

    static var appNeedsLocation: Bool {
        UserDefaults(suiteName: ShareInbox.appGroup)?.bool(forKey: needsLocationKey) ?? false
    }

    static func publish(canJoin: Bool, needsLocation: Bool) {
        guard let defaults = UserDefaults(suiteName: ShareInbox.appGroup) else { return }
        for (key, value) in [canJoinKey: canJoin, needsLocationKey: needsLocation] where defaults.object(forKey: key) as? Bool != value {
            defaults.set(value, forKey: key)
        }
    }

    static func observe(_ name: String, handler: @escaping @MainActor () -> Void) -> Int32 {
        var token: Int32 = NOTIFY_TOKEN_INVALID
        notify_register_dispatch(name, &token, .main) { _ in
            MainActor.assumeIsolated { handler() }
        }
        return token
    }

    static func cancel(_ token: Int32) {
        if token != NOTIFY_TOKEN_INVALID { notify_cancel(token) }
    }
}
#endif
