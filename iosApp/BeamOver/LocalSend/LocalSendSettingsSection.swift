import SwiftUI

/// A single-colour template image, tinted like the SF Symbols next to it.
let localSendLogo = ImageResource.localSendLogo

struct LocalSendSettingsSection: View {
    @Environment(BeamOverEngine.self) private var engine

    private var sendsOnly: Bool {
        #if os(macOS)
        engine.localSend.enabled && engine.localSend.role == .sendOnly
        #else
        false
        #endif
    }

    var body: some View {
        @Bindable var model = engine.localSend
        Section {
            Toggle("Compatible with LocalSend", isOn: $model.enabled.animation(Motion.reduced(.snappy)))
            if model.enabled {
                LabeledContent("PIN for Receiving") {
                    // The placeholder as a prompt, not a title: a Mac would show a title as a label to the left of the field.
                    TextField("PIN for Receiving", text: $model.pin, prompt: Text("none", comment: "Placeholder of the PIN field: no PIN is set"))
                        .labelsHidden()
                        .multilineTextAlignment(.trailing)
                        #if os(iOS)
                        .textInputAutocapitalization(.never)
                        #endif
                        .autocorrectionDisabled()
                }
            }
        } header: {
            Text(verbatim: "LocalSend")
        } footer: {
            VStack(alignment: .leading, spacing: 6) {
                if sendsOnly {
                    Text("BeamOver shows LocalSend devices on the same network under “Nearby”. The PIN applies whenever BeamOver itself receives.", comment: "While the official LocalSend app receives for this Mac. “Nearby” is the section title on BeamOver's main screen")
                } else {
                    Text("BeamOver shows LocalSend devices on the same Wi-Fi under “Nearby” and receives from them while BeamOver is open. With a PIN, senders have to enter it first.", comment: "“Nearby” is the section title on BeamOver's main screen")
                }
                if model.enabled && model.multicastBlocked {
                    Text("Devices are found by scanning the network.")
                }
            }
            .sectionFooter()
        }
    }
}
