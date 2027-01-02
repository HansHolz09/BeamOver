import SwiftUI

extension Color {
    static var screenBackground: Color {
        #if os(iOS)
        Color(.systemGroupedBackground)
        #else
        Color(nsColor: .windowBackgroundColor)
        #endif
    }

    /// On a Mac a faint grey: window and control background are both white in light mode, so a white card
    /// would vanish.
    static var cardBackground: Color {
        #if os(iOS)
        Color(.secondarySystemGroupedBackground)
        #else
        Color(nsColor: NSColor(name: nil) { appearance in
            appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? NSColor(white: 1, alpha: 0.07) : NSColor(white: 0, alpha: 0.04)
        })
        #endif
    }

    static var fieldBackground: Color {
        #if os(iOS)
        Color(.tertiarySystemFill)
        #else
        Color(nsColor: .tertiarySystemFill)
        #endif
    }

    /// iOS uses a darker petrol than the accent, so the label stays readable in both appearances. A Mac
    /// follows the accent colour chosen in System Settings.
    static var prominentFill: Color {
        #if os(iOS)
        .accentFill
        #else
        .accentColor
        #endif
    }

    /// WCAG's contrast ratio alone tips to black from a luminance of 0.18 on, which takes in saturated
    /// blues, reds and purples that read better with white, so the switch comes later.
    func readableLabel(in environment: EnvironmentValues) -> Color {
        let fill = resolve(in: environment)
        let luminance = 0.2126 * fill.linearRed + 0.7152 * fill.linearGreen + 0.0722 * fill.linearBlue
        return luminance > 0.3 ? .black : .white
    }
}

extension View {
    /// SwiftUI's prominent styles always take white, barely readable on light accents. Not for a
    /// `PasteButton`, whose label the system draws, nor for a Mac's `.borderedProminent`, which AppKit
    /// labels itself.
    func onProminentFill() -> some View {
        modifier(OnProminentFill())
    }
}

private struct OnProminentFill: ViewModifier {
    @Environment(\.self) private var environment

    func body(content: Content) -> some View {
        content.foregroundStyle(isPale ? .secondary : Color.prominentFill.readableLabel(in: environment))
    }

    /// A disabled button, which loses its fill before iOS 26.
    private var isPale: Bool {
        if #available(iOS 26.0, macOS 26.0, *) { false } else { !environment.isEnabled }
    }
}

/// Instead of `.glassProminent`, which always labels in white, on a Mac even over the label's
/// `foregroundStyle`.
struct ProminentButtonStyle: PrimitiveButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        #if os(iOS)
        let button = Button(role: configuration.role, action: configuration.trigger) {
            configuration.label.onProminentFill()
        }
        .tint(Color.prominentFill)
        if #available(iOS 26.0, *) { button.buttonStyle(.glassProminent) } else { button.buttonStyle(.borderedProminent) }
        #else
        Button(configuration)
            .buttonStyle(.borderedProminent)
            .tint(Color.prominentFill)
        #endif
    }
}

extension PrimitiveButtonStyle where Self == ProminentButtonStyle {
    static var prominent: ProminentButtonStyle { ProminentButtonStyle() }
}

/// For VoiceOver users: what is otherwise only seen, or seen in a place the user has already left.
enum Spoken {
    static func announce(_ message: String) {
        guard isVoiceOverRunning else { return }
        AccessibilityNotification.Announcement(message).post()
    }

    static func announce(device: String, result: String) {
        announce(String(localized: "\(device): \(result)", comment: "Spoken when a send ends: %1$@ is the device, %2$@ how it ended (“Sent”, “Declined” …)"))
    }

    private static var isVoiceOverRunning: Bool {
        #if os(iOS)
        UIAccessibility.isVoiceOverRunning
        #else
        NSWorkspace.shared.isVoiceOverEnabled
        #endif
    }
}
