import SwiftUI

struct PeerCell: View {
    @Environment(BeamOverEngine.self) private var engine
    let target: SendTarget
    let onSend: () -> Void

    var body: some View {
        let sending = engine.isSending(to: target)
        Button(action: onSend) {
            switch target {
            case .beamOver(let peer): PeerBubble(peer: peer, state: engine.state(of: target))
            case .localSend(let device): PeerBubble(localSend: device, state: engine.state(of: target))
            }
        }
        .buttonStyle(PressableStyle())
        // While a send runs, a tap does nothing: no hint then.
        .accessibilityHint(sending ? Text(verbatim: "") : Text("Sends to this device", comment: "VoiceOver hint on a device"))
        .contextMenu {
            if sending {
                Button("Cancel", systemImage: "xmark", role: .destructive) { engine.cancel(target) }
            } else {
                Button("Send", systemImage: "paperplane", action: onSend)
            }
        }
        // On the avatar's corner (the bubble is 92 wide, the avatar's frame 78), so it comes and goes
        // without changing the cell's size.
        .overlay(alignment: .topLeading) {
            if sending {
                BubbleCancelButton(device: target.name) { engine.cancel(target) }
                    .padding(.leading, 7)
                    .transition(.scale(scale: 0.4).combined(with: .opacity))
            }
        }
        .animation(.snappy, value: sending)
        .transition(.asymmetric(insertion: .scale(scale: 0.5).combined(with: .opacity),
                                removal: .scale(scale: 0.8).combined(with: .opacity)))
    }
}

struct DropPeerCell: View {
    let target: SendTarget
    let onSend: () -> Void
    let onDrop: (DropContent) -> Void

    @State private var targeted = false

    var body: some View {
        PeerCell(target: target, onSend: onSend)
            .scaleEffect(targeted ? 1.08 : 1)
            .background(alignment: .top) {
                Circle()
                    .strokeBorder(Color.accentColor, lineWidth: 3)
                    .frame(width: 86, height: 86)
                    .offset(y: -4)
                    .opacity(targeted ? 1 : 0)
            }
            .animation(.bouncy(duration: 0.3), value: targeted)
            .onDrop(of: DropContent.types, isTargeted: $targeted) { providers in
                DropContent.load(providers, then: onDrop)
                return true
            }
    }
}
