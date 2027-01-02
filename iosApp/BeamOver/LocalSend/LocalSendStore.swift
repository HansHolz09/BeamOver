import Foundation
import BeamOverCore

/// LocalSend state that the app and the share extension both read, in the App Group defaults.
enum LocalSendStore {
    private static let defaults = UserDefaults(suiteName: ShareInbox.appGroup) ?? .standard
    private static let enabledKey = "localSendEnabled"
    private static let pinKey = "localSendPin"
    private static let recentKey = "localSendRecent"

    private static let recentLifetime: TimeInterval = 7 * 24 * 3600
    private static let recentLimit = 32

    static var enabled: Bool {
        get { defaults.object(forKey: enabledKey) as? Bool ?? true }
        set { defaults.set(newValue, forKey: enabledKey) }
    }

    /// Empty for none.
    static var pin: String {
        get { defaults.string(forKey: pinKey) ?? "" }
        set { defaults.set(newValue, forKey: pinKey) }
    }

    /// A device as last seen, enough to list it and probe its address before it answers again.
    struct Recent: Codable, Equatable {
        let fingerprint: String
        var name: String
        var address: String
        var seen: Date
        var port: Int32
        var https: Bool
    }

    /// HTTPS first, then most recent first.
    static var recent: [Recent] {
        guard let data = defaults.data(forKey: recentKey),
              let stored = try? JSONDecoder().decode([Recent].self, from: data) else { return [] }
        let cutoff = Date().addingTimeInterval(-recentLifetime)
        return stored.filter { $0.seen > cutoff }
    }

    /// Peers without a fingerprint are skipped: a send could not pin them. Without HTTPS nobody proves a fingerprint: such a peer neither
    /// takes the place of one that did, nor crowds it out.
    static func remember(_ peers: [LocalSendPeer]) {
        let stored = recent
        let fresh = peers.filter { peer in
            !peer.fingerprint.isEmpty && (peer.https ? peer.verified : !stored.contains { $0.https && $0.fingerprint == peer.fingerprint })
        }
        guard !fresh.isEmpty else { return }
        let now = Date()
        var list = stored.filter { known in !fresh.contains { $0.fingerprint == known.fingerprint } }
        list.insert(contentsOf: fresh.map { Recent(fingerprint: $0.fingerprint, name: $0.displayName, address: $0.address, seen: now, port: $0.port, https: $0.https) }, at: 0)
        store(Array((list.filter(\.https) + list.filter { !$0.https }).prefix(recentLimit)))
    }

    static func forgetRecent() {
        defaults.removeObject(forKey: recentKey)
    }

    private static func store(_ list: [Recent]) {
        guard let data = try? JSONEncoder().encode(list) else { return }
        defaults.set(data, forKey: recentKey)
    }
}
