import SwiftUI

/// The dust effect (docs/TECHNICAL.md › Dust effect). Rows report their frames in window (`.global`)
/// coordinates: anchor preferences don't reach across into the inspector column, which holds the history in the
/// wide layouts.
@MainActor
@Observable
final class DustStage {
    private(set) var runs: [DustRun] = []
    private(set) var hidden: Set<DustKey> = []
    private(set) var pulses: [String: Int] = [:]

    /// Written as rows move: not observed, read when the effect fires and per frame by the overlay.
    @ObservationIgnored var frames: [DustKey: DustFrame] = [:]
    @ObservationIgnored var overlayOrigin: CGPoint = .zero
    @ObservationIgnored weak var host: DustHostView?
    /// For senders known only by name.
    @ObservationIgnored var bubbleNames: [String: String] = [:]
    @ObservationIgnored var environment = EnvironmentValues()
    #if DEBUG
    @ObservationIgnored private var frameLog: DustFrameLog?
    #endif

    static let maxConcurrent = 3
    /// Share of the erosion after which the gap closes.
    static let closeAt = 0.68
    static let closing = Animation.smooth(duration: 0.5)
    static let maxBatch = 6
    nonisolated static let cornerRadius: CGFloat = 22

    private static let live = NSHashTable<DustStage>.weakObjects()

    init() { Self.live.add(self) }

    func isHidden(_ key: DustKey) -> Bool { hidden.contains(key) }
    func pulse(_ id: String) -> Int { pulses[id] ?? 0 }

    /// The dust flies to the history entry if that is in view and the transfer succeeded.
    static func removeCard(_ sessionId: String, done: Bool, _ remove: @escaping @MainActor () -> Void) {
        let started = live.allObjects.contains { $0.start([.card(sessionId)], target: done ? .entry(sessionId) : nil, then: remove) }
        if !started { withAnimation(.snappy) { remove() } }
    }

    func leave(_ keys: [DustKey], stagger: Double = 0, then change: @escaping @MainActor () -> Void) {
        if start(keys, stagger: stagger, felt: true, then: change) { return }
        Feedback.notify(.removed)
        withAnimation(.snappy) { change() }
    }

    func leaveVisibleEntries(then change: @escaping @MainActor () -> Void) {
        let keys = frames.filter { if case .entry = $0.key { $0.value.visible } else { false } }
            .sorted { $0.value.rect.minY < $1.value.rect.minY }
            .map(\.key)
        leave(keys, stagger: 0.04, then: change)
    }

    /// The rows keep their place, hidden, until most of the erosion has passed: a gap that closed at once
    /// let what follows slide in under the eroding snapshot. False if nothing was started; the caller then
    /// makes the change itself. `felt`: with the haptic texture of the dust.
    func start(_ keys: [DustKey], target: DustKey? = nil, stagger: Double = 0, felt: Bool = false,
               then change: @escaping @MainActor () -> Void) -> Bool {
        let tier = DustTier.current
        #if DEBUG
        if tier == .none { logPlainFrames("Dust: none (plain removal)") }
        #endif
        guard tier != .none, let host, host.isShowing else { return false }
        let room = (keys.count > 1 ? Self.maxBatch : Self.maxConcurrent) - runs.count
        guard room > 0 else { return false }
        #if DEBUG
        let began = Date()
        #endif
        let bounds = CGRect(origin: overlayOrigin, size: host.bounds.size)
        let rows = keys.compactMap { key -> (DustKey, CGRect)? in
            guard !hidden.contains(key), let frame = frames[key], frame.visible,
                  frame.rect.width > 1, frame.rect.height > 1, bounds.intersects(frame.rect) else { return nil }
            return (key, frame.rect.offsetBy(dx: -overlayOrigin.x, dy: -overlayOrigin.y))
        }.prefix(room)
        guard !rows.isEmpty, let shots = host.snapshot(rows.map(\.1)) else { return false }

        // Decided once, here: dust that flies keeps flying to the entry's latest frame.
        let flyTo = target.flatMap { key in frames[key].flatMap { $0.visible ? key : nil } }
        let share = rows.count > 1 ? 2 : 1
        let timing = flyTo == nil ? DustTiming.drift : DustTiming.flow
        let cap = tier.particleCap / share
        var jobs: [(run: DustRun, shot: CGImage)] = []
        for (index, row) in rows.enumerated() {
            let (key, rect) = row
            guard let shot = shots[index] else { continue }
            let run = DustRun(key: key, rect: rect, cornerRadius: Self.cornerRadius,
                              snapshot: Image(decorative: shot, scale: CGFloat(shot.width) / max(rect.width, 1)),
                              timing: timing, motion: flyTo == nil ? .drift(angle: -1.15, distance: 70) : .flow,
                              target: flyTo, sparkles: tier == .full)
            run.lastTarget = flyTo.flatMap { frames[$0]?.rect }
            runs.append(run)
            hidden.insert(key)
            jobs.append((run, shot))
        }
        guard !jobs.isEmpty else { return false }
        if felt { Feedback.prepare() }
        #if DEBUG
        let captured = Date().timeIntervalSince(began)
        if DustFrameLog.enabled, frameLog == nil { frameLog = DustFrameLog(host: host) }
        #endif

        // Off the main thread: a few ms per card, much more in debug builds.
        let inputs = jobs.map { (key: $0.run.key, size: $0.run.rect.size, shot: $0.shot) }
        let radius = Self.cornerRadius
        Task { @MainActor [weak self] in
            let prepared = await Task.detached(priority: .userInitiated) {
                inputs.map { input -> (CGImage?, [DustParticle]) in
                    let count = min(max(Int(input.size.width * input.size.height / 40), 60), cap)
                    var seed = Hasher()
                    seed.combine(input.key)
                    let particles = DustParticle.make(count: count, seed: UInt64(bitPattern: Int64(seed.finalize())), timing: timing,
                                                      cornerRadius: Double(radius), size: input.size, colors: DustColors(input.shot))
                    return (DustErosion.mask(size: input.size, cornerRadius: radius), particles)
                }
            }.value
            let now = Date()
            if felt { Feedback.dissolve(erosion: timing.dissolveEnd + Double(jobs.count - 1) * stagger) }
            for (index, job) in jobs.enumerated() {
                let run = job.run
                let (mask, particles) = prepared[index]
                run.mask = mask.map { Image(decorative: $0, scale: 1 / DustErosion.cell).interpolation(.none) }
                run.particles = particles
                run.start = now.addingTimeInterval(Double(index) * stagger)
                let end = Double(index) * stagger + timing.end
                Task { @MainActor in
                    if let flyTo = run.target, case .entry(let id) = flyTo {
                        try? await Task.sleep(for: .seconds(timing.arrival))
                        self?.pulses[id, default: 0] += 1
                        try? await Task.sleep(for: .seconds(end - timing.arrival))
                    } else {
                        try? await Task.sleep(for: .seconds(end))
                    }
                    self?.ended(run)
                }
            }
            let close = timing.dissolveStart + Self.closeAt * (timing.dissolveEnd - timing.dissolveStart)
                + Double(max(jobs.count - 1, 0)) * stagger
            Task { @MainActor in
                try? await Task.sleep(for: .seconds(close))
                withAnimation(Self.closing) { change() }
            }
            #if DEBUG
            if DustFrameLog.enabled {
                DustFrameLog.write("Dust: \(jobs.count) run(s), tier \(tier.rawValue), \(prepared.first?.1.count ?? 0) dots each, \(flyTo == nil ? "in place" : "to the entry"), capture \(Int(captured * 1000)) ms on main, ready after \(Int(now.timeIntervalSince(began) * 1000)) ms")
            }
            #endif
        }
        return true
    }

    /// Called right before the card is added. It is kept hidden while the list makes room, then revealed
    /// cell by cell as the dust from its sender's bubble lands. Without a bubble in view, nothing happens
    /// here.
    static func cardArrives(_ sessionId: String, sender: String?, name: String) {
        for stage in live.allObjects where stage.arrive(.card(sessionId), sender: sender, name: name) { return }
        #if DEBUG
        live.allObjects.first?.logPlainFrames("Dust: arriving without dust")
        #endif
    }

    #if DEBUG
    static var anyLive: DustStage? { live.allObjects.first }

    private func logPlainFrames(_ title: String) {
        guard DustFrameLog.enabled, let host, frameLog == nil else { return }
        let log = DustFrameLog(host: host)
        frameLog = log
        DustFrameLog.write(title)
        Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(1.3))
            log.finish()
            if self?.frameLog === log { self?.frameLog = nil }
        }
    }
    #endif

    private func arrive(_ key: DustKey, sender: String?, name: String) -> Bool {
        let tier = DustTier.current
        guard tier != .none, let host, host.isShowing, runs.count < Self.maxConcurrent, !hidden.contains(key) else { return false }
        let bounds = CGRect(origin: overlayOrigin, size: host.bounds.size)
        let bubble = sender.map { DustKey.bubble($0) }.flatMap { frames[$0] != nil ? $0 : nil }
            ?? bubbleNames.first { $0.value == name }.map { DustKey.bubble($0.key) }
        guard let bubble, let frame = frames[bubble], frame.visible,
              bounds.intersection(frame.rect).height >= frame.rect.height * 0.5 else { return false }
        #if DEBUG
        let began = Date()
        #endif
        hidden.insert(key)
        let source = frame.rect.offsetBy(dx: -overlayOrigin.x, dy: -overlayOrigin.y)
        let palette = arrivalPalette()
        let cap = tier.particleCap
        let sparkles = tier == .full
        let radius = Self.cornerRadius
        Task { @MainActor [weak self] in
            // The card's frame comes with its first layout (a frame or two).
            var rect: CGRect?
            for _ in 0..<25 {
                if let frame = self?.frames[key] { rect = frame.visible ? frame.rect : nil; break }
                try? await Task.sleep(for: .milliseconds(16))
            }
            guard let self else { return }
            guard let rect, rect.width > 1, rect.height > 1, bounds.intersects(rect) else {
                withAnimation(.smooth) { _ = self.hidden.remove(key) }
                return
            }
            let size = rect.size
            let timing = DustTiming.assemble
            let (mask, particles) = await Task.detached(priority: .userInitiated) { () -> (CGImage?, [DustParticle]) in
                let count = min(max(Int(size.width * size.height / 40), 60), cap)
                var seed = Hasher()
                seed.combine(key)
                let particles = DustParticle.makeAssembling(count: count, seed: UInt64(bitPattern: Int64(seed.finalize())), timing: timing,
                                                            cornerRadius: Double(radius), size: size, palette: palette)
                return (DustErosion.mask(size: size, cornerRadius: radius), particles)
            }.value
            guard let mask else {
                withAnimation(.smooth) { _ = self.hidden.remove(key) }
                return
            }
            let run = DustRun(key: key, rect: rect.offsetBy(dx: -self.overlayOrigin.x, dy: -self.overlayOrigin.y),
                              cornerRadius: radius, snapshot: nil, assembling: true,
                              timing: timing, motion: .flow, target: nil, sparkles: sparkles)
            run.source = source
            run.mask = Image(decorative: mask, scale: 1 / DustErosion.cell).interpolation(.none)
            run.particles = particles
            run.start = Date()
            self.runs.append(run)
            #if DEBUG
            if DustFrameLog.enabled {
                if self.frameLog == nil, let host = self.host { self.frameLog = DustFrameLog(host: host) }
                DustFrameLog.write("Dust: arriving, tier \(tier.rawValue), \(particles.count) dots, ready after \(Int(Date().timeIntervalSince(began) * 1000)) ms")
            }
            #endif
            // The card shows (under its cover) once the dust starts to land.
            try? await Task.sleep(for: .seconds(timing.dissolveStart))
            self.hidden.remove(key)
            try? await Task.sleep(for: .seconds(timing.end - timing.dissolveStart))
            self.runs.removeAll { $0 === run }
            self.endedLog()
        }
        return true
    }

    private func arrivalPalette() -> [(r: Double, g: Double, b: Double)] {
        let accent = Color.accentColor.resolve(in: environment)
        let text = Color.primary.resolve(in: environment)
        let a = (r: Double(accent.red), g: Double(accent.green), b: Double(accent.blue))
        let l = (r: Double(text.red), g: Double(text.green), b: Double(text.blue))
        let light = (r: (a.r + 1) / 2, g: (a.g + 1) / 2, b: (a.b + 1) / 2)
        return [a, a, light, l]
    }

    /// The card may still move as the list settles.
    func liveRect(of run: DustRun) -> CGRect {
        frames[run.key].map { $0.rect.offsetBy(dx: -overlayOrigin.x, dy: -overlayOrigin.y) } ?? run.rect
    }

    private func endedLog() {
        #if DEBUG
        if runs.isEmpty, let log = frameLog {
            log.finish()
            frameLog = nil
        }
        #endif
    }

    private func ended(_ run: DustRun) {
        runs.removeAll { $0 === run }
        hidden.remove(run.key)
        endedLog()
    }

    func target(of run: DustRun) -> CGRect? {
        guard let key = run.target else { return nil }
        if let frame = frames[key] { run.lastTarget = frame.rect }
        return run.lastTarget?.offsetBy(dx: -overlayOrigin.x, dy: -overlayOrigin.y)
    }
}
