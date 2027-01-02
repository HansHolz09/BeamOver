import SwiftUI
import BeamOverCore

struct ReceiveRulesSection: View {
    @Environment(BeamOverEngine.self) private var engine
    #if os(macOS)
    @State private var showsDevices = KnownDevicesView.shownAtLaunch
    #endif

    var body: some View {
        let identity = engine.identity
        let rules = identity.receiveRules
        Section {
            SettingPicker("Accept Automatically", selection: Binding(
                get: { rules.autoAccept },
                set: { identity.receiveRules = identity.receiveRules.withAutoAccept(choice: $0) })) {
                Text("No One", comment: "Accept automatically: nobody").tag(AutoAccept.nobody)
                Text("Trusted Devices", comment: "Accept automatically: devices the user trusts").tag(AutoAccept.trusted)
                Text("Everyone", comment: "Accept automatically: every device").tag(AutoAccept.everyone)
            }
            if rules.autoAccept != .everyone {
                EveryoneForNowRow()
                SettingPicker("Unknown Devices", selection: Binding(
                    get: { rules.unknownDevices },
                    set: { identity.receiveRules = identity.receiveRules.doCopy(autoAccept: rules.autoAccept, unknownDevices: $0, askAboveBytes: rules.askAboveBytes, everyoneUntilMillis: rules.everyoneUntilMillis) })) {
                    Text("Ask", comment: "Unknown devices: ask the user").tag(UnknownDevices.ask)
                    Text("Decline", comment: "Unknown devices: turn them away").tag(UnknownDevices.decline)
                }
            }
            if rules.autoAccept != .nobody || rules.everyoneUntilMillis != 0 {
                SettingPicker("Ask Before Large Files", selection: Binding(
                    get: { rules.askAboveBytes },
                    set: { identity.receiveRules = identity.receiveRules.doCopy(autoAccept: rules.autoAccept, unknownDevices: rules.unknownDevices, askAboveBytes: $0, everyoneUntilMillis: rules.everyoneUntilMillis) })) {
                    Text("Off", comment: "A setting that is off: notifications, or asking before large files").tag(Int64(0))
                    ForEach(ReceiveRules.companion.SIZE_LIMITS.map(\.int64Value), id: \.self) { limit in
                        Text(verbatim: L10n.bytes(limit)).tag(limit)
                    }
                }
            }
            devicesRow
        } header: {
            Text("Receiving")
        } footer: {
            let summary = ReceiveSummary.text(rules, localSend: engine.localSend.enabled)
            // Cross-fading, a longer text would reach over the rows above.
            Text(summary).transaction(value: summary) { $0.animation = nil }.sectionFooter()
        }
    }

    @ViewBuilder
    private var devicesRow: some View {
        let count = engine.identity.knownDevices.all.count
        #if os(iOS)
        NavigationLink {
            KnownDevicesView()
        } label: {
            LabeledContent("Devices") {
                if count > 0 { Text(verbatim: "\(count)") }
            }
        }
        #else
        LabeledContent("Devices") {
            HStack {
                if count > 0 { Text(verbatim: "\(count)").foregroundStyle(.secondary) }
                Button("Manage…") { showsDevices = true }
            }
        }
        .sheet(isPresented: $showsDevices) { KnownDevicesSheet() }
        #endif
    }
}

private struct EveryoneForNowRow: View {
    @Environment(BeamOverEngine.self) private var engine

    var body: some View {
        let identity = engine.identity
        let rules = identity.receiveRules
        if rules.everyoneForNow(nowMillis: Identity.now) {
            let end = Date(timeIntervalSince1970: Double(rules.everyoneUntilMillis) / 1000)
            LabeledContent {
                Button("Stop") { withMotion { identity.receiveRules = rules.withAutoAccept(choice: rules.autoAccept) } }
            } label: {
                Text("Everyone Can Send", comment: "Settings row while “Everyone for 10 Minutes” runs")
                Text("Until \(end.formatted(date: .omitted, time: .shortened)) · \(Text(timerInterval: Date.now...max(end, .now), countsDown: true)) left", comment: "Below “Everyone Can Send”; the first %@ is a time like 14:32, the second a countdown like 9:41")
                    .monospacedDigit()
            }
        } else {
            #if os(iOS)
            // The whole row is the button: a Start button beside the text would wrap below it on a
            // phone.
            Button {
                withMotion { identity.receiveRules = rules.withEveryoneForNow(nowMillis: Identity.now) }
            } label: {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Everyone for 10 Minutes")
                    Text("Then your choice above applies again.", comment: "Below “Everyone for 10 Minutes” in the settings")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
            #else
            LabeledContent {
                Button("Start") { withMotion { identity.receiveRules = rules.withEveryoneForNow(nowMillis: Identity.now) } }
            } label: {
                Text("Everyone for 10 Minutes")
                Text("Then your choice above applies again.", comment: "Below “Everyone for 10 Minutes” in the settings")
            }
            #endif
        }
    }
}

@MainActor
enum ReceiveSummary {
    static func text(_ rules: ReceiveRules, localSend: Bool) -> String {
        let effective = rules.effective(nowMillis: Identity.now)
        let asks = rules.unknownDevices == .ask
        var parts: [String] = []
        switch effective {
        case .everyone:
            parts.append(String(localized: "Files and texts from every device arrive right away, unless you've blocked it."))
        case .trusted:
            parts.append(asks
                ? String(localized: "Files from trusted devices arrive right away; you're asked about all others.")
                : String(localized: "Files from trusted devices arrive right away; you're asked about other known devices."))
            if localSend, !LocalSendTLS.verifiesSenders { parts.append(localSendIsAsked) }
        default:
            parts.append(asks
                ? String(localized: "You're asked before any files arrive.")
                : String(localized: "You're asked before files from known devices arrive."))
        }
        if effective != .nobody && rules.askAboveBytes > 0 {
            parts.append(String(localized: "Above \(L10n.bytes(rules.askAboveBytes)), you're always asked.", comment: "%@ is a size like “1 GB”"))
        }
        if effective != .everyone {
            parts.append(asks
                ? String(localized: "Texts arrive from every device you haven't blocked.")
                : String(localized: "Unknown devices are turned away, texts included."))
        }
        return parts.joined(separator: " ")
    }

    /// Why a LocalSend device never becomes a trusted one in this build (`LocalSendTLS.verifiesSenders`).
    static var localSendIsAsked: String {
        String(localized: "BeamOver can't verify LocalSend devices here, so it never accepts their files without asking you.", comment: "Settings: LocalSend devices can't become trusted devices on this device")
    }
}

/// A picker that goes below its title where both don't fit beside each other. Before iOS 26 the system squeezes
/// them instead.
private struct SettingPicker<Value: Hashable, Options: View>: View {
    let title: LocalizedStringKey
    @Binding var selection: Value
    let options: Options

    init(_ title: LocalizedStringKey, selection: Binding<Value>, @ViewBuilder options: () -> Options) {
        self.title = title
        _selection = selection
        self.options = options()
    }

    var body: some View {
        let picker = Picker(title, selection: $selection) { options }
        #if os(iOS)
        if #available(iOS 26.0, *) {
            picker
        } else {
            let menu = picker.labelsHidden().pickerStyle(.menu).tint(.secondary).fixedSize()
            let label = Text(title).accessibilityHidden(true)
            ViewThatFits(in: .horizontal) {
                HStack {
                    label.lineLimit(1)
                    Spacer()
                    // Its own margin, which would indent it.
                    menu.padding(.trailing, -12)
                }
                VStack(alignment: .leading, spacing: 0) {
                    label
                    menu.padding(.leading, -12)
                }
            }
        }
        #else
        picker
        #endif
    }
}
