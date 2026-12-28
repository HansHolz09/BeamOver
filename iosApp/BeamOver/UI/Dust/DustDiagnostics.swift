import SwiftUI

#if DEBUG
/// `-dustFrameLog YES` (debug builds): logs how each effect was set up and the frame times while it played. A
/// hitch is a frame that took more than 1.5 times the display's interval.
@MainActor
final class DustFrameLog: NSObject {
    static let enabled = UserDefaults.standard.bool(forKey: "dustFrameLog")

    /// `devicectl … launch --console` shows stdout.
    static func write(_ line: String) {
        beamOverLog.info("\(line, privacy: .public)")
        print(line)
    }

    private var intervals: [Double] = []
    private var expected: Double = 1.0 / 60
    private var last: CFTimeInterval?
    private var first: CFTimeInterval?
    private var hitchTimes: [Int] = []
    private var link: CADisplayLink?

    init(host: DustHostView) {
        super.init()
        #if os(iOS)
        let link = CADisplayLink(target: self, selector: #selector(tick(_:)))
        link.preferredFrameRateRange = CAFrameRateRange(minimum: 30, maximum: 120, preferred: 120)
        #else
        let link = host.displayLink(target: self, selector: #selector(tick(_:)))
        #endif
        link.add(to: .main, forMode: .common)
        self.link = link
    }

    @objc private func tick(_ link: CADisplayLink) {
        expected = link.targetTimestamp - link.timestamp
        if let last {
            intervals.append(link.timestamp - last)
            if link.timestamp - last > expected * 1.5 { hitchTimes.append(Int((link.timestamp - (first ?? last)) * 1000)) }
        }
        if first == nil { first = link.timestamp }
        last = link.timestamp
    }

    func finish() {
        link?.invalidate()
        link = nil
        guard !intervals.isEmpty else { return }
        let sorted = intervals.sorted()
        let mean = intervals.reduce(0, +) / Double(intervals.count)
        let p95 = sorted[min(Int(Double(sorted.count) * 0.95), sorted.count - 1)]
        let hitches = intervals.filter { $0 > expected * 1.5 }.count
        Self.write("Dust frames: \(intervals.count) frames, mean \(String(format: "%.1f", mean * 1000)) ms, p95 \(String(format: "%.1f", p95 * 1000)) ms, max \(String(format: "%.1f", (sorted.last ?? 0) * 1000)) ms, hitches \(hitches) at \(hitchTimes.map(String.init).joined(separator: ",")) ms (display \(String(format: "%.1f", expected * 1000)) ms)")
    }
}

/// `-previewDustAtLaunch YES` (debug builds) plays the effect without a transfer, `-previewDustRepeat <n>` n
/// times: sample entries, a card that arrives and leaves, then its entry and the samples are deleted.
@MainActor
enum DustPreview {
    static func runIfRequested(engine: BeamOverEngine) {
        let defaults = UserDefaults.standard
        if let name = defaults.string(forKey: "previewDustDeleteMatching"), !name.isEmpty {
            Task { @MainActor in
                try? await Task.sleep(for: .seconds(3))
                deleteMatching(name, engine)
            }
        }
        guard defaults.bool(forKey: "previewDustAtLaunch") else { return }
        let rounds = max(defaults.integer(forKey: "previewDustRepeat"), 1)
        Task { @MainActor in
            for round in 0..<rounds {
                try? await Task.sleep(for: .seconds(round == 0 ? 2.5 : 1))
                await play(engine, round: round)
            }
        }
    }

    /// `-previewDustDeleteMatching <text>`: at 3 s, deletes matching history entries with dust, and their
    /// files: the effect on real entries, and a way to clean up after test transfers.
    private static func deleteMatching(_ name: String, _ engine: BeamOverEngine) {
        let items = engine.history.items.filter { item in
            item.files.contains { $0.name.contains(name) } || (item.plain?.contains(name) ?? false)
        }
        guard !items.isEmpty else { return }
        let remove = {
            for item in items {
                engine.history.remove(item)
                for file in item.files { try? FileManager.default.removeItem(at: file.url) }
            }
        }
        if let stage = DustStage.anyLive {
            stage.leave(items.map { .entry($0.id) }, stagger: 0.04, then: remove)
        } else {
            withAnimation { remove() }
        }
    }

    private static func play(_ engine: BeamOverEngine, round: Int) async {
        let samples = (1...6).map { ReceivedItem(id: "dust-preview-\(round)-\($0)", time: .now, from: "Preview",
                                                  plain: "Sample entry \($0): the history below the card that turns to dust.") }
        let card = "dust-preview-\(round)-card"
        withAnimation(.smooth) {
            for item in samples.reversed() { engine.history.add(item) }
            engine.history.add(ReceivedItem(id: card, time: .now, from: "Preview", plain: "The sample card's entry: the dust lands here."))
        }
        try? await Task.sleep(for: .seconds(0.8))
        let sender = engine.peers.first.map { ($0.id, $0.name) } ?? engine.localSendDevices.first.map { ($0.id, $0.name) }
        if let sender { DustStage.cardArrives(card, sender: sender.0, name: sender.1) }
        withAnimation(.smooth) {
            engine.incoming.append(IncomingTransfer(sessionId: card, from: sender?.1 ?? "Preview", title: "preview.bin", totalSize: 20_000_000,
                                                    state: TransferState(phase: .done, detail: "Preview")))
        }
        try? await Task.sleep(for: .seconds(2.5))
        DustStage.removeCard(card, done: round % 2 == 0) { engine.incoming.removeAll { $0.sessionId == card } }
        try? await Task.sleep(for: .seconds(3.5))
        let stage = DustStage.anyLive
        let remove = { (ids: Set<String>) in
            for item in engine.history.items where ids.contains(item.id) { engine.history.remove(item) }
        }
        if let stage { stage.leave([.entry(card)]) { remove([card]) } } else { withAnimation { remove([card]) } }
        try? await Task.sleep(for: .seconds(3))
        let ids = Set(samples.map(\.id))
        if let stage {
            let keys = ids.map { DustKey.entry($0) }.filter { stage.frames[$0]?.visible == true }
                .sorted { (stage.frames[$0]?.rect.minY ?? 0) < (stage.frames[$1]?.rect.minY ?? 0) }
            stage.leave(keys, stagger: 0.04) { remove(ids) }
        } else {
            withAnimation { remove(ids) }
        }
        try? await Task.sleep(for: .seconds(2.5))
    }
}
#endif
