import SwiftUI

struct DeviceNameField: View {
    /// As on Android. A bubble shows two short lines.
    static let limit = 40

    @Environment(BeamOverEngine.self) private var engine
    @Binding var name: String

    var body: some View {
        // The system name as a prompt: a Mac would show a title as a label left of an empty,
        // right-aligned field.
        TextField("Device Name", text: $name, prompt: Text(verbatim: engine.identity.systemName))
            .labelsHidden()
            #if os(iOS)
            .textInputAutocapitalization(.words)
            #endif
            .autocorrectionDisabled()
            .onChange(of: name) { if name.count > Self.limit { name = String(name.prefix(Self.limit)) } }
    }
}

/// Saved on Return and when the settings close: swiping the iOS sheet away keeps the name.
struct DeviceNameSection: View {
    @Environment(BeamOverEngine.self) private var engine

    @State private var name = ""
    @State private var offersSystemName = false
    @FocusState private var nameFocused: Bool

    var body: some View {
        Section {
            DeviceNameField(name: $name)
                #if os(iOS)
                .submitLabel(.done)
                #endif
                .focused($nameFocused)
                .onSubmit(save)
            if offersSystemName {
                Button("Use System Name") {
                    name = ""
                    nameFocused = false
                    engine.rename(nil)
                }
            }
        } header: {
            Text("Device Name")
        } footer: {
            Text("This is how other devices see you.").sectionFooter()
        }
        .onAppear {
            name = engine.identity.customName ?? ""
            offersSystemName = !name.isEmpty
        }
        .onChange(of: name.isEmpty && engine.identity.customName == nil) { _, isSystemName in withMotion { offersSystemName = !isSystemName } }
        .onDisappear(perform: save)
    }

    private func save() {
        engine.rename(name)
    }
}

enum AppVersion {
    static var text: String {
        let info = Bundle.main.infoDictionary
        let short = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String ?? "?"
        return "\(short) (\(build))"
    }
}

struct FirstTabSection: View {
    @AppStorage(ComposeMode.textFirstKey) private var textFirst = false

    var body: some View {
        Section {
            Toggle("Text Tab First", isOn: $textFirst)
        } footer: {
            Text("The Text tab comes before Files and is open when BeamOver starts.").sectionFooter()
        }
    }
}

/// With Reduce Motion it never plays (`DustTier.current`); Low Power Mode and heat only make it lighter.
struct DustAnimationToggle: View {
    @AppStorage(DustTier.settingKey) private var dust = true
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    static let footerText: LocalizedStringResource = "Received cards turn to dust and fly into the history."
    static var footer: Text { Text(footerText) }

    var body: some View {
        if !reduceMotion {
            Toggle("Dust Animation", isOn: $dust)
        }
    }
}

#if os(iOS)
struct EffectsSection: View {
    private static let hapticsText: LocalizedStringResource = "BeamOver vibrates gently as you tap, send and receive."

    @AppStorage(Feedback.settingKey, store: Feedback.defaults) private var haptics = true
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        if !reduceMotion || Feedback.isSupported {
            Section {
                DustAnimationToggle()
                if Feedback.isSupported {
                    Toggle("Haptic Feedback", isOn: $haptics)
                }
            } header: {
                Text("Appearance & Feedback", comment: "Settings section: dust animation and haptic feedback")
            } footer: {
                if Feedback.isSupported && !reduceMotion {
                    Text(verbatim: String(localized: DustAnimationToggle.footerText) + " " + String(localized: Self.hapticsText))
                } else if Feedback.isSupported {
                    Text(Self.hapticsText)
                } else {
                    DustAnimationToggle.footer
                }
            }
        }
    }
}
#endif

struct CopyReceivedSection: View {
    @AppStorage(AutoCopy.key) private var autoCopy = false

    var body: some View {
        Section {
            Toggle("Copy Received Items", isOn: $autoCopy)
        } footer: {
            Text("Everything you receive goes to the clipboard right away, also in the background.").sectionFooter()
        }
    }
}
