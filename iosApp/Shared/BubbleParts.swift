import SwiftUI

/// Two lines of name and two of status are always reserved, so a changing status never moves anything.
struct BubbleLabel<Status: View>: View {
    static var nameFont: Font { .footnote.weight(.medium) }
    static var statusFont: Font { .caption2 }

    let name: String
    /// Set: room for the status only while there is one, opened at once and closed a few seconds late, so a
    /// quick next send doesn't make the row go up and down. Nil: always reserved.
    var statusShown: Bool? = nil
    @ViewBuilder var status: Status

    @State private var holdsStatusRoom = false

    var body: some View {
        ZStack(alignment: .top) {
            reserved(statusLines: statusShown == nil || holdsStatusRoom ? 2 : 0)
            VStack(spacing: 2) {
                nameLines
                statusView
            }
        }
        .task(id: statusShown) {
            guard let shown = statusShown else { return }
            if shown {
                if !holdsStatusRoom { withAnimation(.smooth(duration: 0.35)) { holdsStatusRoom = true } }
            } else if holdsStatusRoom {
                try? await Task.sleep(for: .seconds(3))
                guard !Task.isCancelled else { return }
                withAnimation(.smooth(duration: 0.45)) { holdsStatusRoom = false }
            }
        }
    }

    private func reserved(statusLines: Int) -> some View {
        VStack(spacing: 2) {
            Text(verbatim: "X\nX").font(Self.nameFont)
            if statusLines > 0 { Text(verbatim: Array(repeating: "X", count: statusLines).joined(separator: "\n")).font(Self.statusFont) }
        }
        .hidden()
        .accessibilityHidden(true)
    }

    private var nameLines: some View {
        Text(name)
            .font(Self.nameFont)
            .lineLimit(2)
            .multilineTextAlignment(.center)
    }

    private var statusView: some View {
        status
            .font(Self.statusFont)
            .multilineTextAlignment(.center)
    }
}

/// A 44 pt target although it is drawn at 26; it ends well before the avatar's center.
struct BubbleCancelButton: View {
    let device: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: "xmark")
                .font(.system(size: 11, weight: .bold))
                .foregroundStyle(.red)
                .frame(width: 26, height: 26)
                .background(.thickMaterial, in: .circle)
                .shadow(color: .black.opacity(0.15), radius: 1.5, y: 0.5)
                #if os(iOS)
                .contentShape(.circle.inset(by: -9))
                #else
                .contentShape(.circle)
                #endif
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text("Cancel sending to \(device)", comment: "VoiceOver label of the cancel button on a device; %@ is the device's name"))
        #if os(macOS)
        .help(Text("Cancel"))
        #endif
    }
}

/// For Reduce Motion.
struct CalmSpinnerRing: View {
    var lineWidth: CGFloat

    var body: some View {
        Circle()
            .trim(from: 0, to: 0.3)
            .stroke(.tint, style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
            .rotationEffect(.degrees(-90))
            .phaseAnimator([1, 0.35]) { arc, opacity in arc.opacity(opacity) } animation: { _ in .easeInOut(duration: 1.1) }
    }
}
