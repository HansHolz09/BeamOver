import Foundation

#if DEBUG

/// `-quarantineProbe <folder>`: creates a file there the way the receivers do, logs whether it carries
/// `com.apple.quarantine` (`LSFileQuarantineEnabled` in Info.plist) and quits.
enum QuarantineProbe {
    static func runIfRequested() {
        let arguments = ProcessInfo.processInfo.arguments
        guard let index = arguments.firstIndex(of: "-quarantineProbe"), index + 1 < arguments.count else { return }
        let url = URL(fileURLWithPath: arguments[index + 1]).appendingPathComponent("beamover-quarantine-probe.command")
        FileManager.default.createFile(atPath: url.path, contents: nil)
        if let handle = try? FileHandle(forWritingTo: url) {
            try? handle.write(contentsOf: Data("#!/bin/sh\necho probe\n".utf8))
            try? handle.close()
        }
        let size = getxattr(url.path, "com.apple.quarantine", nil, 0, 0, 0)
        var value = [CChar](repeating: 0, count: max(size, 0) + 1)
        if size > 0 { _ = getxattr(url.path, "com.apple.quarantine", &value, size, 0, 0) }
        let text = size > 0 ? String(decoding: value.prefix(size).map { UInt8(bitPattern: $0) }, as: UTF8.self) : "none"
        beamOverLog.info("Quarantine probe: \(url.path, privacy: .public) quarantine=\(text, privacy: .public)")
        exit(0)
    }
}
#endif
