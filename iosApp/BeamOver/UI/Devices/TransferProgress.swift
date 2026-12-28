import SwiftUI
import BeamOverCore

/// Turns the engine's byte reports (every 80 ms, or once per 1 MB chunk on slow links) into continuous motion.
/// Between reports it extrapolates at the measured rate for about one report interval, and it never goes back.
@MainActor
final class TransferMeter {
    /// Bytes per second, smoothed; 0 until there are two reports.
    private(set) var rate: Double = 0
    private(set) var latest: Int64 = 0
    private(set) var total: Int64 = 0

    private var latestAt: Date?
    private var anchor: (bytes: Int64, at: Date)?
    private var started: Date?
    /// Typical time between reports; caps how far the fill runs ahead of the last one.
    private var interval: Double = 0.2
    private var shown: Double = 0
    private var shownAt: Date?

    func report(done: Int64, total: Int64, at now: Date = .now) {
        if total != self.total { reset() }
        // Reports go to the main actor one by one; a late one must not pull the figures back.
        guard done >= latest else { return }
        self.total = total
        if let latestAt { interval += (min(2, now.timeIntervalSince(latestAt)) - interval) * 0.3 }
        latest = done
        latestAt = now
        started = started ?? now
        guard let anchor else { anchor = (done, now); return }
        // Rates from very short gaps are noise; let them add up first.
        let gap = now.timeIntervalSince(anchor.at)
        guard gap >= 0.25 else { return }
        let instant = Double(done - anchor.bytes) / gap
        rate = rate == 0 ? instant : rate + (instant - rate) * (1 - exp(-gap / 1.5))
        self.anchor = (done, now)
    }

    func finish() {
        if total > 0 { latest = total }
    }

    func reset() {
        rate = 0; latest = 0; total = 0; latestAt = nil; anchor = nil; started = nil
        interval = 0.2; shown = 0; shownAt = nil
    }

    /// Call once per frame: it eases towards the projected position.
    func fraction(at now: Date) -> Double {
        guard total > 0 else { return latest > 0 ? 1 : 0 }
        var target = Double(latest)
        if let latestAt, latest < total {
            target += rate * min(now.timeIntervalSince(latestAt), max(0.15, interval * 1.1))
        }
        target = min(Double(total), target)
        let step = shownAt.map { now.timeIntervalSince($0) } ?? 1
        shownAt = now
        shown = max(shown, shown + (target - shown) * (1 - exp(-max(0, step) / 0.12)))
        return shown / Double(total)
    }

    /// A stalled link shows no speed rather than an old one.
    private var liveRate: Double {
        guard let latestAt, Date.now.timeIntervalSince(latestAt) < 3 else { return 0 }
        return rate
    }

    var remaining: Double? {
        let rate = liveRate
        guard rate > 0, let started, Date.now.timeIntervalSince(started) >= 1, latest < total else { return nil }
        return Double(total - latest) / rate
    }

    var speedText: String? { liveRate > 0 ? L10n.speed(Int64(liveRate)) : nil }

    var remainingText: String? {
        remaining.map(L10n.remaining(seconds:))
    }
}

extension View {
    func meter(_ meter: TransferMeter, follows state: TransferState?) -> some View {
        onChange(of: state, initial: true) { _, new in
            guard let new else { return meter.reset() }
            switch new.phase {
            case .transferring: if new.total > 0 { meter.report(done: new.done, total: new.total) }
            case .done: meter.finish()
            case .failed: break
            case .ask, .connecting, .waiting, .joining: meter.reset()
            }
        }
    }
}

struct TransferRing: View {
    let state: TransferState
    let meter: TransferMeter
    var lineWidth: CGFloat = 3.5

    private var determinate: Bool { state.phase == .done || (state.phase == .transferring && state.progress != nil) }

    var body: some View {
        ZStack {
            if determinate {
                Circle().stroke(.tint.opacity(0.18), lineWidth: lineWidth)
                TimelineView(.animation(paused: state.phase != .transferring)) { timeline in
                    let fraction = state.phase == .done ? 1 : meter.fraction(at: timeline.date)
                    Circle()
                        .trim(from: 0, to: fraction)
                        .stroke(state.phase == .done ? AnyShapeStyle(Color.green) : AnyShapeStyle(.tint),
                                style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
                        .rotationEffect(.degrees(-90))
                }
                .transition(.opacity)
            } else if !state.isFinished {
                SpinnerRing(lineWidth: lineWidth).transition(.opacity)
            }
        }
        .animation(.smooth(duration: 0.35), value: determinate)
        .animation(.smooth, value: state.phase)
    }
}

struct SpinnerRing: View {
    var lineWidth: CGFloat = 3.5

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        if reduceMotion {
            CalmSpinnerRing(lineWidth: lineWidth)
        } else {
            turning
        }
    }

    private var turning: some View {
        TimelineView(.animation) { timeline in
            let t = timeline.date.timeIntervalSinceReferenceDate
            let turn = t.truncatingRemainder(dividingBy: 1.1) / 1.1
            let length = 0.18 + 0.14 * (0.5 - 0.5 * cos(t * 2 * .pi / 1.6))
            Circle()
                .trim(from: 0, to: length)
                .stroke(.tint, style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
                .rotationEffect(.degrees(turn * 360))
        }
    }
}

struct TransferBar: View {
    let state: TransferState
    let meter: TransferMeter

    var body: some View {
        // One timeline, never paused: a paused TimelineView stopped redrawing and froze the bar short
        // of the end, and swapping to another view made the bar jump instead of animating to full.
        TimelineView(.animation) { timeline in bar(at: timeline.date) }
        .frame(height: 6)
        .animation(.smooth(duration: 0.35), value: state.progress == nil)
        .animation(.smooth(duration: 0.35), value: state.phase == .done)
    }

    private func bar(at date: Date) -> some View {
        GeometryReader { geometry in
            let width = geometry.size.width
            ZStack(alignment: .leading) {
                Capsule().fill(.tint.opacity(0.18))
                if state.progress != nil || state.isFinished {
                    Capsule().fill(.tint)
                        .frame(width: max(6, width * (state.phase == .done ? 1 : meter.fraction(at: date))))
                        .transition(.opacity)
                } else {
                    let p = date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.4) / 1.4
                    let eased = p < 0.5 ? 2 * p * p : 1 - pow(-2 * p + 2, 2) / 2
                    Capsule().fill(.tint)
                        .frame(width: width * 0.3)
                        .offset(x: (width * 1.3) * eased - width * 0.3)
                        .transition(.opacity)
                }
            }
            .clipShape(.capsule)
        }
    }
}

/// Drawn at the pace of the byte reports, the digits roll faster than anyone can read, so the figures are
/// sampled only every `interval`.
struct TransferFigures: View {
    let state: TransferState
    let meter: TransferMeter
    var compact = false

    private static let interval: Duration = .milliseconds(900)

    @State private var sampled: [String]?

    var body: some View {
        // Once all bytes are out the engine's text ("confirming") takes over at once, not at the next
        // sample.
        let flowing = state.phase == .transferring && state.done < state.total
        let note = state.phase == .transferring ? state.note : nil
        // On a bubble the code takes the second line; what went wrong needs both.
        let check = compact && state.phase != .failed ? state.check : nil
        let all: [String] = if compact {
            // At most two lines, to fit the bubble's fixed status block.
            flowing ? sampled.map { [note ?? $0[0]] + $0.dropFirst() } ?? [note ?? state.detail] : [state.detail]
        } else {
            (flowing ? sampled ?? [state.detail] : [state.detail]) + (note.map { [$0] } ?? [])
        }
        let lines = check == nil ? all : Array(all.prefix(1))
        VStack(spacing: 1) {
            ForEach(lines.indices, id: \.self) { index in
                Text(lines[index])
                    .monospacedDigit()
                    .contentTransition(.numericText())
                    // A figure line never wraps, so new figures never change the height.
                    .lineLimit(compact && lines.count == 1 && check == nil ? 2 : 1)
            }
            if let check { CodeText(check: check).lineLimit(1) }
        }
        .animation(.snappy, value: lines)
        .task(id: state.phase == .transferring) { [meter, compact] in
            sampled = nil
            guard state.phase == .transferring else { return }
            while !Task.isCancelled {
                sampled = Self.figures(of: meter, compact: compact)
                try? await Task.sleep(for: sampled == nil ? .milliseconds(100) : Self.interval)
            }
        }
    }

    /// Read from the meter: the task would only see `state` as it was at its start.
    private static func figures(of meter: TransferMeter, compact: Bool) -> [String]? {
        guard meter.total > 0, meter.latest < meter.total else { return nil }
        let percent = L10n.percent(done: meter.latest, total: meter.total)
        let pace = [meter.speedText, meter.remainingText].compactMap { $0 }.joined(separator: " · ")
        if compact { return pace.isEmpty ? [percent] : [percent, pace] }
        let amount = String(localized: "\(L10n.bytes(meter.latest)) of \(L10n.bytes(meter.total))", comment: "Transfer progress, e.g. “12 MB of 40 MB”")
        return [([amount] + (pace.isEmpty ? [] : [pace])).joined(separator: " · ")]
    }
}
