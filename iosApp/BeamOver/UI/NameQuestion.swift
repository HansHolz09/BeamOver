import SwiftUI

/// Asked once, before anything else: iOS only tells BeamOver "iPhone" or "iPad", so in a room full of iPhones
/// nobody would know which one is this. In place of the main screen, not over it: that would already bring up
/// the system's own questions.
struct NameQuestion: View {
    @Environment(BeamOverEngine.self) private var engine
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private static let controlsWidth: CGFloat = 440

    @State private var name = ""
    @FocusState private var focused: Bool

    private var trimmed: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    /// Lying down, the keyboard leaves an iPhone room for little more than the field.
    private var low: Bool { verticalSizeClass == .compact }

    @State private var height: CGFloat = 0

    var body: some View {
        ScrollView {
            let layout = low ? AnyLayout(HStackLayout(alignment: .top, spacing: 24)) : AnyLayout(VStackLayout(spacing: 14))
            // One tree for both, so turning the device keeps the keyboard.
            layout {
                preview
                VStack(alignment: low ? .leading : .center, spacing: low ? 12 : 14) {
                    question
                    VStack(alignment: low ? .leading : .center, spacing: low ? 12 : 14) {
                        field
                        hint
                    }
                    .frame(maxWidth: low ? .infinity : Self.controlsWidth)
                }
            }
            .multilineTextAlignment(low ? .leading : .center)
            .frame(maxWidth: low ? 640 : .infinity)
            .padding(.horizontal, 24)
            .padding(.top, low ? 8 : 12)
            .padding(.bottom, 8)
            .frame(maxWidth: .infinity, minHeight: centeringHeight)
        }
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
        .scrollBounceBehavior(.basedOnSize)
        .centeredWhileItFits()
        .safeAreaInset(edge: .bottom) { buttons }
        .background(Color.screenBackground.ignoresSafeArea())
        .onAppear { focused = true }
    }

    /// Before iOS 18, whose scroll views center by themselves (`centeredWhileItFits`).
    private var centeringHeight: CGFloat? {
        if #available(iOS 18.0, *) { nil } else { height }
    }

    /// As others see it, with the colours and initials of the name.
    private var preview: some View {
        let peer = NearbyPeer(id: "me", name: trimmed.isEmpty ? engine.identity.systemName : trimmed, platform: .ios, kind: Identity.kind, lastSeen: .now)
        return PeerBubble(peer: peer, state: nil)
            .animation(reduceMotion ? nil : .smooth(duration: 0.25), value: peer.name)
            .accessibilityHidden(true)
    }

    private var question: some View {
        VStack(alignment: low ? .leading : .center, spacing: 8) {
            BalancedText(text: String(localized: "How should others see this device?", comment: "Title of the question for the device's name at the first launch"))
                .font(low ? .title3.bold() : .title2.bold())
                .accessibilityAddTraits(.isHeader)
            BalancedText(text: String(localized: "Without a name, others only see “\(engine.identity.systemName)”.", comment: "Why BeamOver asks for a name at the first launch; %@ is “iPhone” or “iPad”"))
                .font(.subheadline)
                .foregroundStyle(.secondary)
        }
        .fixedSize(horizontal: false, vertical: true)
    }

    private var field: some View {
        DeviceNameField(name: $name)
            .submitLabel(.continue)
            .focused($focused)
            .onSubmit { if trimmed.isEmpty { focused = true } else { answer() } }
            .font(.title3)
            .padding(.horizontal, 16)
            .frame(minHeight: 52)
            .background(Color.cardBackground, in: .rect(cornerRadius: Corner.field))
            .contentShape(.rect)
            .onTapGesture { focused = true }
    }

    private var hint: some View {
        Text("You can change it in the settings at any time.", comment: "Below the field for the device's name at the first launch")
            .font(.footnote)
            .foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
    }

    private var buttons: some View {
        HStack(spacing: 10) {
            Button { skip() } label: {
                Text("Later", comment: "Button: goes on without a name for this device").frame(maxWidth: .infinity).lineLimit(1).minimumScaleFactor(0.7)
            }
            .glassButton()
            Button { answer() } label: {
                Text("Continue", comment: "Button: takes the name for this device").frame(maxWidth: .infinity).lineLimit(1).minimumScaleFactor(0.7)
            }
            .buttonStyle(.prominent)
            .disabled(trimmed.isEmpty)
        }
        .controlSize(.large)
        .frame(maxWidth: Self.controlsWidth)
        .padding(.horizontal, 24)
        .padding(.vertical, 8)
    }

    private func answer() {
        engine.rename(name)
        skip()
    }

    private func skip() {
        focused = false
        withAnimation(.smooth) { engine.identity.nameAsked() }
    }
}

private extension View {
    @ViewBuilder
    func centeredWhileItFits() -> some View {
        if #available(iOS 18.0, *) { defaultScrollAnchor(.center, for: .alignment) } else { self }
    }
}
