import SwiftUI
import BeamOverCore

struct PeerBubble: View {
    let name: String
    let badge: DeviceBadge?
    let state: TransferState?

    init(peer: NearbyPeer, state: TransferState?) {
        name = peer.name
        badge = DeviceBadge(platform: peer.platform, kind: peer.kind)
        self.state = state
    }

    init(localSend device: LocalSendDevice, state: TransferState?) {
        name = device.name
        badge = .localSend
        self.state = state
    }

    @State private var meter = TransferMeter()

    var body: some View {
        VStack(spacing: 6) {
            ZStack {
                PeerAvatar(name: name)
                    .scaleEffect(state.map { !$0.isFinished } == true ? 0.94 : 1)
                if let state {
                    TransferRing(state: state, meter: meter)
                        .frame(width: 76, height: 76)
                        .transition(.opacity.combined(with: .scale(scale: 1.08)))
                }
            }
            .frame(width: 78, height: 78)
            .overlay(alignment: .bottomTrailing) { badge }
            .overlay(alignment: .topTrailing) { resultBadge }

            BubbleLabel(name: name, statusShown: state != nil) {
                if let state {
                    TransferFigures(state: state, meter: meter, compact: true)
                        .foregroundStyle(state.phase == .failed ? Color.red : Color.secondary)
                        .minimumScaleFactor(0.8)
                        .transition(.opacity)
                }
            }
        }
        .frame(width: 92)
        .contentShape(.rect)
        .meter(meter, follows: state)
        .onChange(of: state?.phase) { old, new in
            if new == .transferring, old == .waiting || old == .joining { Feedback.notify(.accepted) }
        }
        .animation(.snappy, value: state?.phase)
        .animation(.snappy, value: state == nil)
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private var resultBadge: some View {
        Group {
            if state?.phase == .done {
                Image(systemName: "checkmark.circle.fill")
                    .foregroundStyle(.white, .green)
            } else if state?.phase == .failed {
                Image(systemName: "exclamationmark.circle.fill")
                    .foregroundStyle(.white, .red)
            }
        }
        .font(.title3)
        .symbolRenderingMode(.palette)
        .transition(.scale(scale: 0.2).combined(with: .opacity))
        .animation(.bouncy(duration: 0.45, extraBounce: 0.2), value: state?.phase)
    }
}
