import SwiftUI
import BeamOverCore

struct EveryoneForNowChip: View {
    @Environment(BeamOverEngine.self) private var engine
    var openSettings: () -> Void

    var body: some View {
        let identity = engine.identity
        let rules = identity.receiveRules
        if rules.everyoneForNow(nowMillis: Identity.now) {
            let end = Date(timeIntervalSince1970: Double(rules.everyoneUntilMillis) / 1000)
            let countdown = Text(timerInterval: Date.now...max(end, .now), countsDown: true)
            Menu {
                Button("Stop Now", systemImage: "stop.circle") {
                    identity.receiveRules = identity.receiveRules.withAutoAccept(choice: identity.receiveRules.autoAccept)
                }
                Button("Receiving Settings…", systemImage: "gearshape") { openSettings() }
            } label: {
                Label {
                    Text("Everyone can send · \(countdown)", comment: "Chip while everyone may send files for 10 minutes; %@ is a countdown like 9:41")
                        .monospacedDigit()
                } icon: {
                    Image(systemName: "person.2.wave.2")
                }
                .labelStyle(.titleAndIcon)
                .font(.subheadline)
                #if os(macOS)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                #endif
            }
            .glassMenu(in: .capsule)
            .fixedSize()
            .accessibilityHint(Text("Stops it early or opens the settings."))
        }
    }
}

extension View {
    /// iOS has the glass button style for this; a Mac draws menus with its own bezel, so there the label
    /// gets the glass itself.
    @ViewBuilder
    func glassMenu(in shape: some InsettableShape) -> some View {
        #if os(iOS)
        menuStyle(.button)
            .menuIndicator(.hidden)
            .glassButton()
            .buttonBorderShape(shape is Circle ? .circle : .capsule)
        #else
        let menu = menuStyle(.button).menuIndicator(.hidden).buttonStyle(.plain)
        if #available(macOS 26.0, *) {
            menu.contentShape(shape).glassBackground(in: shape, interactive: true)
        } else {
            // Flat and with the corners of the buttons beside it.
            let button = RoundedRectangle(cornerRadius: Corner.field)
            menu.contentShape(button).background(.primary.opacity(0.08), in: button)
        }
        #endif
    }
}
