import SwiftUI
import BeamOverCore

struct KnownDevicesView: View {
    @Environment(BeamOverEngine.self) private var engine
    @State private var confirmsForget = false

    /// `-settingsPage devices` (debug builds) opens this list at launch, for screenshots.
    static var shownAtLaunch: Bool {
        #if DEBUG
        UserDefaults.standard.string(forKey: "settingsPage") == "devices"
        #else
        false
        #endif
    }

    var body: some View {
        let identity = engine.identity
        let devices = identity.knownDevices.all.sorted { $0.lastMillis > $1.lastMillis }
        Form {
            if devices.isEmpty {
                Section {
                    Text("Devices you accept files from or block appear here.")
                        .foregroundStyle(.secondary)
                } header: {
                    Text("No Devices Yet")
                }
            } else {
                Section {
                    ForEach(devices, id: \.key) { device in
                        KnownDeviceRow(device: device)
                    }
                } footer: {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("A removed device counts as new again.")
                        // Says why such a device has no "Accept Automatically"; with
                        // "Everyone", its files do arrive.
                        if !LocalSendTLS.verifiesSenders, devices.contains(where: \.isLocalSend),
                           identity.receiveRules.effective(nowMillis: Identity.now) != .everyone {
                            Text(ReceiveSummary.localSendIsAsked)
                        }
                    }
                    .sectionFooter()
                }
            }
            Section {
                Button("Forget All Devices", role: .destructive) { confirmsForget = true }
                    .disabled(!identity.hasKnownDevices && !ShareSuggestions.hasBeamOverDevices)
                    .confirmationDialog("Forget all devices?", isPresented: $confirmsForget, titleVisibility: .visible) {
                        Button("Forget All", role: .destructive) { withMotion { identity.forgetAllDevices() } }
                    } message: {
                        Text("BeamOver forgets every device. They count as new again and also disappear from the suggestions when sharing.")
                    }
            }
        }
        .formStyle(.grouped)
        .navigationTitle(Text("Devices"))
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
    }
}

private struct KnownDeviceRow: View {
    @Environment(BeamOverEngine.self) private var engine
    let device: KnownDevice

    var body: some View {
        let identity = engine.identity
        let name = device.name.isEmpty ? String(localized: "Unnamed Device") : device.name
        // Not LabeledContent: a long name would push the picker onto a line of its own.
        HStack(spacing: 8) {
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: name)
                    .lineLimit(1)
                    .truncationMode(.tail)
                Text(verbatim: device.isLocalSend ? "LocalSend" : "BeamOver")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
            Picker(selection: Binding(get: { device.rule }, set: { identity.setRule($0, for: device.key) })) {
                // Unverified LocalSend senders are always asked: offering the rule would
                // promise what never happens. Still shown if it is set, so the picker has its
                // value.
                if !device.isLocalSend || LocalSendTLS.verifiesSenders || device.rule == .accept {
                    Text("Accept Automatically", comment: "Rule for one device").tag(DeviceRule.accept)
                }
                Text("Ask Every Time", comment: "Rule for one device").tag(DeviceRule.ask)
                Text("Block", comment: "Rule for one device").tag(DeviceRule.block)
            } label: {
                Text(verbatim: name)
            }
            .labelsHidden()
            .fixedSize()
            #if os(macOS)
            Button("Remove", systemImage: "minus.circle") { withMotion { identity.forget(device.key) } }
                .labelStyle(.iconOnly)
                .buttonStyle(.borderless)
                .help(Text("Remove"))
            #endif
        }
        #if os(iOS)
        .swipeActions {
            Button("Remove", role: .destructive) { withMotion { identity.forget(device.key) } }
        }
        #endif
        .contextMenu {
            Button("Remove", role: .destructive) { withMotion { identity.forget(device.key) } }
        }
    }
}

#if os(macOS)
struct KnownDevicesSheet: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 0) {
            Text("Devices")
                .font(.headline)
                .padding(.top, 16)
            KnownDevicesView()
                .frame(minHeight: 200, idealHeight: 360, maxHeight: 440)
            Divider()
            HStack {
                Spacer()
                DoneButton { dismiss() }
                    .keyboardShortcut(.defaultAction)
            }
            .padding(12)
        }
        .frame(width: 460)
    }
}
#endif
