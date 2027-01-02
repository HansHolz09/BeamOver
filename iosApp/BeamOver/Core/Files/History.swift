import Foundation
import os

/// Where received files go: Files › On My iPhone › BeamOver on iOS, ~/Downloads on a Mac.
enum ReceivedFolder {
    #if os(iOS)
    static var url: URL { URL.documentsDirectory }
    #else
    /// Resolved, so Finder shows the real folder where Downloads is a link.
    static var url: URL { URL.downloadsDirectory.resolvingSymlinksInPath() }
    #endif
}

struct ReceivedFile: Codable, Hashable {
    var name: String
    var size: Int64
    var mime: String?
    /// Relative to `ReceivedFolder`, with the folders it came in.
    var path: String

    var url: URL { ReceivedFolder.url.appendingPathComponent(path) }
}

struct ReceivedItem: Codable, Identifiable, Hashable {
    var id: String
    var time: Date
    var from: String
    var plain: String?
    var html: String?
    var files: [ReceivedFile] = []
    /// Who sent a text if it was nobody the user knew: a device id, or for LocalSend its key or unproven address.
    var stranger: String? = nil

    var isText: Bool { plain != nil }
}

/// Newest first.
@MainActor
@Observable
final class History {
    private(set) var items: [ReceivedItem] = []
    private let file = History.file
    private var aside: URL { file.appendingPathExtension("bad") }

    /// A subfolder on a Mac, where Application Support is shared by all apps outside the sandbox.
    nonisolated static var file: URL {
        #if os(macOS)
        URL.applicationSupportDirectory
            .appendingPathComponent(Bundle.main.bundleIdentifier ?? "dev.hansholz.beamover", isDirectory: true)
            .appendingPathComponent("history.json")
        #else
        URL.applicationSupportDirectory.appendingPathComponent("history.json")
        #endif
    }

    /// Read synchronously, because an empty history drawn first would flash.
    init() { load() }

    /// Until the file was read, nothing is saved: before the first unlock it is there but unreadable.
    @ObservationIgnored private var loaded = false

    /// What arrived before the file could be read stays on top.
    func load() {
        guard !loaded else { return }
        let data: Data
        do {
            data = try Data(contentsOf: file)
        } catch {
            let code = (error as? CocoaError)?.code
            loaded = code == .fileReadNoSuchFile || code == .fileNoSuchFile
            if !loaded { beamOverLog.error("History: can't be read yet: \(error, privacy: .public)") }
            return
        }
        loaded = true
        let arrived = items
        do {
            let stored = try JSONDecoder().decode([ReceivedItem].self, from: data)
            items = arrived + stored.filter { old in !arrived.contains { $0.id == old.id } }
            if !arrived.isEmpty { save(items) }
        } catch {
            beamOverLog.error("History: cannot decode \(data.count) bytes, kept as history.json.bad: \(error, privacy: .public)")
            try? data.write(to: aside, options: .atomic)
        }
    }

    /// `silently`: a stranger who sends too much must not take the clipboard either.
    func add(_ item: ReceivedItem, silently: Bool = false) {
        load()
        save([item] + items.filter { $0.id != item.id })
        if AutoCopy.isOn && !silently { AutoCopy.copy(item) }
    }
    func remove(_ item: ReceivedItem) { load(); save(items.filter { $0.id != item.id }) }
    func clear() {
        load()
        save([])
        let aside = aside
        Self.writer.async { try? FileManager.default.removeItem(at: aside) }
    }

    /// Off the main thread: a receive finishing must not stall the animations it starts.
    private static let writer = DispatchQueue(label: "dev.hansholz.beamover.history", qos: .utility)

    private let unsaved = OSAllocatedUnfairLock<[ReceivedItem]?>(initialState: nil)

    private static let limit = 60
    private static let textsPerStranger = 20
    /// Every change writes the whole history, and it lives in memory.
    private static let maxCharacters = 4_000_000

    /// Texts arrive without a question, and ids cost nothing. So a full list first loses the oldest texts of strangers: together they take
    /// at most the place of one other entry.
    static func trimmed(_ items: [ReceivedItem]) -> [ReceivedItem] {
        var texts: [String: Int] = [:]
        var kept = items.filter { item in
            guard let stranger = item.stranger else { return true }
            texts[stranger, default: 0] += 1
            return texts[stranger, default: 0] <= textsPerStranger
        }
        var characters = kept.reduce(0) { $0 + size(of: $1) }
        while kept.count > limit || (kept.count > 1 && characters > maxCharacters) {
            characters -= size(of: kept.remove(at: kept.dropFirst().lastIndex { $0.stranger != nil } ?? kept.count - 1))
        }
        return kept
    }

    private static func size(of item: ReceivedItem) -> Int { (item.plain?.utf16.count ?? 0) + (item.html?.utf16.count ?? 0) }

    private func save(_ new: [ReceivedItem]) {
        items = Self.trimmed(new)
        guard loaded else { return }
        // One write at a time waits, with the newest state: texts of strangers may arrive faster than the disk takes them.
        let isWaiting = unsaved.withLock { [items] waiting in
            defer { waiting = items }
            return waiting != nil
        }
        if isWaiting { return }
        Self.writer.async { [file, unsaved] in
            let snapshot = unsaved.withLock { waiting in
                defer { waiting = nil }
                return waiting
            }
            try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try? JSONEncoder().encode(snapshot).write(to: file, options: .atomic)
        }
    }
}
