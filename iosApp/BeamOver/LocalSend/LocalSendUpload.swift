import Foundation

/// The body of one upload. Files are streamed from disk in chunks: the share extension has little memory.
enum LocalSendUpload {
    case file(OpenedFile)
    case text(Data)

    private var size: Int64 {
        switch self {
        case .file(let file): file.size
        case .text(let bytes): Int64(bytes.count)
        }
    }

    func read(at offset: Int64) throws -> Data {
        switch self {
        case .file(let file): try file.read(at: offset, count: LocalSendStream.chunkSize)
        case .text(let bytes): bytes.dropFirst(Int(offset))
        }
    }

    /// What follows the first `offset` bytes, which went out with the request's head.
    func writeRest(to stream: LocalSendStream, from offset: Int64, progress: @Sendable (Int64) -> Void) async throws {
        var sent = offset
        var lastReport = Date.distantPast
        while sent < size {
            let chunk = try read(at: sent)
            try await stream.writeQueued(chunk)
            sent += Int64(chunk.count)
            if Date().timeIntervalSince(lastReport) > 0.08 {
                lastReport = Date()
                progress(sent)
            }
        }
        try await stream.flush()
        progress(sent)
    }

    func finished() {
        if case .file(let file) = self { file.finished() }
    }
}
