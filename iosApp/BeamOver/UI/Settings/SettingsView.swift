import SwiftUI

/// BeamOver's settings as a sheet: the name others see, receiving (rules and known devices), LocalSend,
/// appearance & feedback, and how to reach BeamOver quickly. Opened from the "Visible as …" chip.
struct SettingsView: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                DeviceNameSection()
                ReceiveRulesSection()
                CopyReceivedSection()
                LocalSendSettingsSection()
                FirstTabSection()
                EffectsSection()
                quickAccessSection
                Section {
                    Label { Text(L10n.encrypted) } icon: { Image(systemName: "lock").foregroundStyle(.tint) }
                    NavigationLink { LicensesView() } label: { Text(L10n.licenses) }
                } header: {
                    Text("About")
                } footer: {
                    Text(verbatim: "BeamOver \(AppVersion.text)")
                        .frame(maxWidth: .infinity)
                }
            }
            .navigationTitle(Text("Settings", comment: "Title of BeamOver's settings sheet"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(role: .confirm) { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
        .presentationSizing(.form)
    }

    // MARK: Sections

    private var quickAccessSection: some View {
        Section {
            QuickAccessRow(symbol: "switch.2", title: "Control Center",
                           text: "Open Control Center, tap + at the top left, then “Add a Control”, and choose “BeamOver”. Tapping it opens BeamOver, ready to receive.")
            QuickAccessRow(symbol: "square.and.arrow.up", title: "Share Menu",
                           text: "In any app, tap “Share” and choose “BeamOver”. If BeamOver isn’t in the row, you’ll find it at the far right under “More”.")
        } header: {
            Text("Quick Access")
        }
    }

}

/// One way to open BeamOver quickly: symbol, name and how to set it up.
private struct QuickAccessRow: View {
    let symbol: String
    let title: LocalizedStringKey
    let text: LocalizedStringKey

    var body: some View {
        Label {
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.body.weight(.medium))
                Text(text).font(.subheadline).foregroundStyle(.secondary)
            }
        } icon: {
            Image(systemName: symbol).foregroundStyle(.tint)
        }
        .padding(.vertical, 2)
    }
}
