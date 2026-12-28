import Foundation

/// Hand-over between the share extension and the app via the App Group container. Every share has a folder of
/// its own: in a common one, a new sheet deleted the files another send was about to read.
enum ShareInbox {
    static let appGroup = Bundle.main.object(forInfoDictionaryKey: "BeamOverAppGroup") as? String ?? "group.dev.hansholz.beamover"
    static let openURL = URL(string: "beamover://share")!

    struct Payload: Codable {
        var text: String?
        var html: String?
        var files: [String] = []
        /// `NearbyPeer.id` of the device picked in the share sheet.
        var target: String?
        /// Mac: the running app sends in the background and reports back (`ShareDelegation`).
        var delegation: String?
        var created = Date()
    }

    struct Folder: Sendable {
        let url: URL
        /// Apart from the payload, so a shared file may have any name.
        var files: URL { url.appendingPathComponent("files", isDirectory: true) }
        private var manifest: URL { url.appendingPathComponent("payload.json") }

        func write(_ payload: Payload) throws {
            try JSONEncoder().encode(payload).write(to: manifest, options: .atomic)
        }

        fileprivate var payload: Payload? {
            guard let data = try? Data(contentsOf: manifest) else { return nil }
            return try? JSONDecoder().decode(Payload.self, from: data)
        }

        /// False if it was taken or withdrawn already.
        fileprivate func claim() -> Bool { (try? FileManager.default.removeItem(at: manifest)) != nil }

        func remove() { try? FileManager.default.removeItem(at: url) }
    }

    private static var directory: URL? {
        FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroup)?.appendingPathComponent("Inbox", isDirectory: true)
    }

    /// For folders of an extension the system ended, or that AirDrop still read from. Long enough for every
    /// open sheet.
    private static let maxAge: Double = 3 * 3600

    static func removeLeftovers() {
        guard let directory else { return }
        let manager = FileManager.default
        for entry in (try? manager.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
            let modified = (try? entry.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? .now
            if modified.timeIntervalSinceNow < -maxAge { try? manager.removeItem(at: entry) }
        }
    }

    static func makeFolder() throws -> Folder {
        guard let directory else { throw CocoaError(.fileNoSuchFile) }
        removeLeftovers()
        let folder = Folder(url: directory.appendingPathComponent(UUID().uuidString, isDirectory: true))
        try FileManager.default.createDirectory(at: folder.files, withIntermediateDirectories: true)
        return folder
    }

    private static func waiting() -> [(payload: Payload, folder: Folder)] {
        guard let directory, let entries = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) else { return [] }
        return entries.map(Folder.init(url:)).compactMap { folder in folder.payload.map { ($0, folder) } }
            .sorted { $0.payload.created > $1.payload.created }
    }

    static func delegations() -> [(id: String, age: Double)] {
        waiting().compactMap { item in item.payload.delegation.map { ($0, Date().timeIntervalSince(item.payload.created)) } }
    }

    /// The folder is the caller's then, to take the files from and to remove.
    static func take(delegation: String? = nil) -> (payload: Payload, folder: Folder)? {
        let matching = waiting().filter { $0.payload.delegation == delegation }
        guard let first = matching.first, first.folder.claim() else { return nil }
        if delegation == nil { matching.dropFirst().forEach { $0.folder.remove() } }
        return first
    }
}
