#if DEBUG
import Foundation
import Accelerate
import CryptoKit

/// Sends without anybody at this device, for hardware tests (docs/TECHNICAL.md › Diagnostics). `-testSendTo <name>` names the
/// device; what goes there is `-testSendFile <path>`, `-testSendBytes <n>` pattern bytes or `-testSendText <text>`.
/// `-testSendRepeat <n>` and `-testSendGap <seconds>` repeat it, `-testCancelAfter <seconds>` cancels it once bytes flow, and
/// `-testCancelIncomingAfter <seconds>` does that to every incoming transfer.
@MainActor
enum TestSend {
    private static var started = false

    static func runIfRequested(engine: BeamOverEngine) {
        guard !started else { return }
        started = true
        if let seconds = number("-testCancelIncomingAfter") { cancelIncoming(engine: engine, after: seconds) }
        guard let target = TestSwitches.value("-testSendTo") else { return }
        let text = TestSwitches.value("-testSendText")
        let bytes = TestSwitches.value("-testSendBytes").flatMap(Int.init) ?? 0
        let given = TestSwitches.value("-testSendFile").map { OutgoingFile(url: URL(fileURLWithPath: $0)) } ?? text.flatMap(textStandIn)
        let cancelAfter = number("-testCancelAfter")
        let repeats = max(1, TestSwitches.value("-testSendRepeat").flatMap(Int.init) ?? 1)
        let gap = max(0, number("-testSendGap") ?? 3)
        Task {
            // Not on the main thread: iOS ends an app whose launch is held up for 20 s.
            guard let file = await Task.detached(operation: { makeFile(size: bytes) }).value ?? given else { return }
            #if os(macOS)
            // The Mac looks for devices only while something needs them, and no window may be open.
            engine.beginSearching()
            defer { engine.endSearching() }
            #endif
            var failures = 0
            for run in 1...repeats {
                switch await find(target, engine: engine) {
                case .localSend(let device):
                    await send(file, to: device, engine: engine, run: run)
                case .beamOver(let peer):
                    if await !send(file, text: text, to: peer, engine: engine, run: run, cancelAfter: cancelAfter) { failures += 1 }
                    guard run < repeats else { break }
                    // Let the ring clear and the last run's Bluetooth link go away.
                    while engine.sendTasks[peer.id] != nil { try? await Task.sleep(for: .milliseconds(100)) }
                    try? await Task.sleep(for: .seconds(gap))
                case nil:
                    beamOverLog.error("Test send: \(target, privacy: .public) not found")
                    return
                }
            }
            beamOverLog.info("Test send: \(repeats - failures)/\(repeats) ok")
        }
    }

    private static func number(_ name: String) -> Double? { TestSwitches.value(name).flatMap(Double.init) }

    private enum Target {
        case beamOver(NearbyPeer)
        case localSend(LocalSendDevice)
    }

    /// Waits up to a minute for a device of that name.
    private static func find(_ name: String, engine: BeamOverEngine) async -> Target? {
        let started = Date()
        while Date().timeIntervalSince(started) < 60 {
            if let peer = engine.peers.first(where: { $0.name == name }) ?? engine.peers.first(where: { $0.name.contains(name) }) { return .beamOver(peer) }
            // A BeamOver device answers both ways: give its Bluetooth sighting a few seconds to win.
            if Date().timeIntervalSince(started) > 8, let device = engine.localSend.devices.first(where: { $0.name == name }) { return .localSend(device) }
            try? await Task.sleep(for: .milliseconds(200))
        }
        return nil
    }

    private static func send(_ file: OutgoingFile, to device: LocalSendDevice, engine: BeamOverEngine, run: Int) async {
        beamOverLog.info("Test send #\(run): \(file.name, privacy: .public) (\(file.size) bytes) to LocalSend device \(device.name, privacy: .public)")
        var timing = Timing(bytes: file.size)
        engine.localSend.sendFiles(to: device, files: [file])
        while true {
            try? await Task.sleep(for: .milliseconds(20))
            let state = engine.localSend.outgoing[device.id]
            timing.follow(state)
            guard let state, state.isFinished else { continue }
            beamOverLog.info("Test send #\(run): \(state.phase == .done ? "ok" : "FAILED", privacy: .public) (LocalSend) \(timing.summary, privacy: .public), \(state.detail, privacy: .public)")
            return
        }
    }

    private static func send(_ file: OutgoingFile, text: String?, to peer: NearbyPeer, engine: BeamOverEngine, run: Int, cancelAfter: Double?) async -> Bool {
        beamOverLog.info("Test send #\(run): \(file.name, privacy: .public) (\(file.size) bytes) to \(peer.name, privacy: .public)")
        var timing = Timing(bytes: file.size)
        if let text { engine.sendText(to: peer, plain: text, html: nil) } else { engine.sendFiles(to: peer, files: [file]) }
        var final: TransferState?
        var cancelled = false
        while final == nil {
            try? await Task.sleep(for: .milliseconds(20))
            let state = engine.outgoing[peer.id]
            timing.follow(state)
            if let cancelAfter, let flowing = timing.flowing, !cancelled, timing.elapsed - flowing >= cancelAfter {
                cancelled = true
                beamOverLog.info("Test send #\(run): cancelling")
                engine.cancel(peer)
            }
            if let state, state.isFinished { final = state }
            if state == nil && engine.sendTasks[peer.id] == nil && timing.elapsed > 1 { break }
        }
        let ok = final?.phase == .done
        beamOverLog.info("Test send #\(run): \(ok ? "ok" : "FAILED", privacy: .public) \(timing.summary, privacy: .public), \(final?.detail ?? "-", privacy: .public)")
        return ok
    }

    private struct Timing {
        let bytes: Int64
        private let started = Date()
        /// Seconds until the bytes flowed.
        private(set) var flowing: Double?

        init(bytes: Int64) { self.bytes = bytes }

        var elapsed: Double { Date().timeIntervalSince(started) }

        mutating func follow(_ state: TransferState?) {
            if flowing == nil, state?.phase == .transferring { flowing = elapsed }
        }

        var summary: String {
            let total = elapsed
            let start = flowing.map { String(format: "%.2f", $0) } ?? "-"
            let seconds = flowing.map { total - $0 } ?? 0
            let rate = seconds > 0 ? String(format: "%.1f", Double(bytes) / seconds / 1_000_000) : "-"
            return "start \(start) s, total \(String(format: "%.2f", total)) s, \(rate) MB/s"
        }
    }

    /// A text send needs no file; this one stands in for the log lines.
    private static func textStandIn(_ text: String) -> OutgoingFile? {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("beamover-test-text.txt")
        guard (try? Data(text.utf8).write(to: url)) != nil else { return nil }
        return OutgoingFile(url: url)
    }

    /// `beamover-test-<size>.bin` with a fixed pattern, so the receiver's copy can be checked without the original:
    /// byte i = top byte of (i × 2654435761) mod 2³².
    private nonisolated static func makeFile(size: Int) -> OutgoingFile? {
        guard size > 0 else { return nil }
        let folder = FileManager.default.temporaryDirectory
        for old in (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)) ?? []
        where old.lastPathComponent.hasPrefix("beamover-test-") { try? FileManager.default.removeItem(at: old) }
        let url = folder.appendingPathComponent("beamover-test-\(size).bin")
        // In blocks of 2²⁴ bytes: the next block is the last one with the factor's low byte (0xB1) added.
        let block = 1 << 24
        var bytes = (0..<min(size, block)).map { UInt8(truncatingIfNeeded: (UInt32(truncatingIfNeeded: $0) &* 2_654_435_761) >> 24) }
        let next = (0...255).map { UInt8(truncatingIfNeeded: $0 + 0xB1) }
        guard FileManager.default.createFile(atPath: url.path, contents: nil), let file = try? FileHandle(forWritingTo: url) else { return nil }
        defer { try? file.close() }
        var hash = SHA256()
        for start in stride(from: 0, to: size, by: block) {
            if start > 0 {
                bytes.withUnsafeMutableBufferPointer { pointer in
                    var buffer = vImage_Buffer(data: pointer.baseAddress, height: 1, width: vImagePixelCount(pointer.count), rowBytes: pointer.count)
                    vImageTableLookUp_Planar8(&buffer, &buffer, next, vImage_Flags(kvImageNoFlags))
                }
            }
            let part = Data(bytes.prefix(size - start))
            guard (try? file.write(contentsOf: part)) != nil else { return nil }
            hash.update(data: part)
        }
        let digest = hash.finalize().map { String(format: "%02x", $0) }.joined()
        beamOverLog.info("Test send: file \(url.lastPathComponent, privacy: .public) sha256 \(digest, privacy: .public)")
        return OutgoingFile(url: url)
    }

    private static func cancelIncoming(engine: BeamOverEngine, after seconds: Double) {
        Task {
            var flowingSince: [String: Date] = [:]
            var cancelled: Set<String> = []
            while true {
                try? await Task.sleep(for: .milliseconds(50))
                for transfer in engine.incoming where transfer.state.phase == .transferring && !cancelled.contains(transfer.sessionId) {
                    let since = flowingSince[transfer.sessionId] ?? Date()
                    flowingSince[transfer.sessionId] = since
                    guard Date().timeIntervalSince(since) >= seconds else { continue }
                    beamOverLog.info("Test receive \(transfer.sessionId, privacy: .public): cancelling")
                    cancelled.insert(transfer.sessionId)
                    engine.cancelReceive(sessionId: transfer.sessionId)
                }
            }
        }
    }
}
#endif
