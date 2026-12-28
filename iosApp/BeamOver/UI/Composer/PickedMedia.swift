import SwiftUI

/// Copied into a temporary file so they can be streamed; it goes with its lease.
struct PickedMedia: Transferable {
    let url: URL
    let lease: FileLease

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .data) { received in
            let (lease, directory) = try FileLease.temporaryFolder()
            let target = directory.appendingPathComponent(received.file.lastPathComponent)
            try FileManager.default.copyItem(at: received.file, to: target)
            return PickedMedia(url: target, lease: lease)
        }
    }
}

/// Two at a time, in the order they were picked: many at once would only slow each other down.
actor PhotoLoads {
    static let shared = PhotoLoads()
    private var free = 2
    private var waiting: [CheckedContinuation<Void, Never>] = []

    func enter() async throws {
        if free > 0 { free -= 1 } else { await withCheckedContinuation { waiting.append($0) } }
        guard Task.isCancelled else { return }
        leave()
        throw CancellationError()
    }

    func leave() {
        if waiting.isEmpty { free += 1 } else { waiting.removeFirst().resume() }
    }
}
