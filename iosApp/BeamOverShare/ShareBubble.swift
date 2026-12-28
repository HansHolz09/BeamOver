import SwiftUI
import BeamOverCore

struct ShareBubble: View {
    let name: String
    let badge: DeviceBadge?
    let state: TransferState?

    init(name: String, badge: DeviceBadge?, state: TransferState?) {
        self.name = name
        self.badge = badge
        self.state = state
    }

    init(peer: NearbyPeer, state: TransferState?) {
        self.init(name: peer.name, badge: DeviceBadge(platform: peer.platform, kind: peer.kind), state: state)
    }

    var body: some View {
        VStack(spacing: 6) {
            ZStack {
                PeerAvatar(name: name)
                ring
            }
            .frame(width: 78, height: 78)
            .overlay(alignment: .bottomTrailing) { badge }
            .overlay(alignment: .topTrailing) { resultBadge }

            BubbleLabel(name: name) {
                if let state {
                    // The code takes the second line; what went wrong needs both.
                    let check = state.phase == .failed ? nil : state.check
                    let note = check == nil && state.phase == .transferring ? state.note.map { "\n" + $0 } : nil
                    VStack(spacing: 1) {
                        Text(state.detail + (note ?? ""))
                            .monospacedDigit()
                            .lineLimit(check == nil ? 2 : 1)
                            .contentTransition(.numericText())
                        if let check { CodeText(check: check).lineLimit(1) }
                    }
                    .foregroundStyle(state.phase == .failed ? Color.red : Color.secondary)
                    .minimumScaleFactor(0.8)
                    .transition(.opacity)
                }
            }
        }
        .frame(width: 92)
        .contentShape(.rect)
        .animation(.snappy, value: state?.phase)
        .animation(.smooth, value: state?.detail)
        .onChange(of: state?.phase) { old, new in
            if old == .waiting, new == .transferring { Feedback.notify(.accepted) }
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private var ring: some View {
        if let state, !state.isFinished {
            if let progress = state.progress {
                ProgressRing(progress: progress)
                    .frame(width: 76, height: 76)
                    .transition(.opacity)
            } else {
                SpinnerRing().frame(width: 76, height: 76).transition(.opacity)
            }
        }
    }

    @ViewBuilder
    private var resultBadge: some View {
        if state?.phase == .done {
            Image(systemName: "checkmark.circle.fill")
                .font(.title3).symbolRenderingMode(.palette).foregroundStyle(.white, .green)
                .transition(.scale.combined(with: .opacity))
        } else if state?.phase == .failed {
            Image(systemName: "exclamationmark.circle.fill")
                .font(.title3).symbolRenderingMode(.palette).foregroundStyle(.white, .red)
                .transition(.scale.combined(with: .opacity))
        }
    }
}

/// Progress arrives in bursts; the ring glides between them.
private struct ProgressRing: View {
    let progress: Double

    var body: some View {
        ZStack {
            Circle().stroke(.tint.opacity(0.15), lineWidth: 3.5)
            Circle()
                .trim(from: 0, to: max(0.02, progress))
                .stroke(.tint, style: StrokeStyle(lineWidth: 3.5, lineCap: .round))
                .rotationEffect(.degrees(-90))
                .shadow(color: .accentColor.opacity(0.5), radius: 3)
        }
        .animation(.smooth(duration: 0.4), value: progress)
    }
}

private struct SpinnerRing: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var spinning = false
    var body: some View {
        if reduceMotion {
            CalmSpinnerRing(lineWidth: 3.5)
        } else {
            Circle()
                .trim(from: 0, to: 0.28)
                .stroke(.tint, style: StrokeStyle(lineWidth: 3.5, lineCap: .round))
                .rotationEffect(.degrees(spinning ? 360 : 0))
                .animation(.linear(duration: 0.9).repeatForever(autoreverses: false), value: spinning)
                .onAppear { spinning = true }
        }
    }
}
