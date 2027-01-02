import SwiftUI

struct MacSettingsView: View {
    enum Page: String { case general, receiving, connections, about }

    @Environment(MacApp.self) private var app

    /// `-settingsPage <page>` (debug builds) opens that page, `devices` the Receiving page with the list of
    /// devices.
    @State fileprivate var page = Self.launchPage ?? .general
    private static var launchPage: Page? {
        #if DEBUG
        switch UserDefaults.standard.string(forKey: "settingsPage") {
        case "devices": .receiving
        case "localSend": .connections
        case let name?: Page(rawValue: name)
        case nil: nil
        }
        #else
        nil
        #endif
    }
    var body: some View {
        // Nothing of its own about the window: SwiftUI titles it after the tab and lets it take the
        // page's height, content and title bar moving together.
        tabs
        .frame(width: 520)
        #if DEBUG
        // A distributed notification switches the page from outside, for screenshots of the resize
        // animation.
        .onReceive(DistributedNotificationCenter.default().publisher(for: Notification.Name("dev.hansholz.beamover.settingsPage"))) { note in
            if let name = note.object as? String, let new = Page(rawValue: name) { page = new }
        }
        #endif
        .onChange(of: app.requestedSettingsPage, initial: true) { _, requested in
            guard let requested else { return }
            page = requested
            app.requestedSettingsPage = nil
        }
    }
}

private extension MacSettingsView {
    @ViewBuilder
    var tabs: some View {
        if #available(macOS 15.0, *) {
            TabView(selection: $page) {
                Tab(value: Page.general) { GeneralSettings() } label: { generalLabel }
                Tab(value: Page.receiving) { ReceivingSettings() } label: { receivingLabel }
                Tab(value: Page.connections) { ConnectionsSettings() } label: { connectionsLabel }
                Tab(value: Page.about) { AboutSettings() } label: { aboutLabel }
            }
        } else {
            TabView(selection: $page) {
                GeneralSettings().tabItem { generalLabel }.tag(Page.general)
                ReceivingSettings().tabItem { receivingLabel }.tag(Page.receiving)
                ConnectionsSettings().tabItem { connectionsLabel }.tag(Page.connections)
                AboutSettings().tabItem { aboutLabel }.tag(Page.about)
            }
        }
    }

    var generalLabel: some View { Label("General", systemImage: "gearshape") }
    var receivingLabel: some View { Label("Receiving", systemImage: "tray.and.arrow.down") }
    var connectionsLabel: some View { Label("Connections", systemImage: "network") }
    var aboutLabel: some View { Label("About", systemImage: "info.circle") }
}

/// Exactly as tall as its content, so the settings window takes each page's height instead of scrolling.
private struct SettingsPage<Content: View>: View {
    @ViewBuilder var content: Content

    var body: some View {
        Form { content }
            .formStyle(.grouped)
            .scrollDisabled(true)
            .fixedSize(horizontal: false, vertical: true)
    }
}

private struct GeneralSettings: View {
    var body: some View {
        SettingsPage {
            DeviceNameSection()
            RunningSection()
            NotificationsSection()
            FirstTabSection()
            DustSection()
        }
    }
}

private struct RunningSection: View {
    @Environment(MacApp.self) private var app

    var body: some View {
        @Bindable var app = app
        let login = app.loginItem
        Section {
            Toggle("Open at Login", isOn: Binding(get: { login.isOn }, set: { login.set($0) }))
            if login.needsApproval {
                LabeledContent {
                    Button("Open System Settings") { login.openSystemSettings() }
                } label: {
                    Text("BeamOver needs your approval in System Settings › General › Login Items.")
                }
            }
            Toggle("Show in Menu Bar", isOn: $app.showsInMenuBar)
        } footer: {
            Text("In the menu bar, BeamOver keeps running after you close its window, so other devices can still send to this Mac, and it opens at login without a window.").sectionFooter()
        }
    }
}

private struct NotificationsSection: View {
    @Environment(MacApp.self) private var app

    var body: some View {
        let notifier = app.notifier
        Section {
            LabeledContent("Notifications") {
                switch notifier.permission {
                case .unknown:
                    EmptyView()
                case .notAsked:
                    Button("Turn On") { Task { await notifier.ask() } }
                case .allowed:
                    Text("On", comment: "State of notifications in the settings")
                case .off:
                    HStack {
                        Text("Off", comment: "A setting that is off: notifications, or asking before large files")
                        Button("Open System Settings") { SystemSettings.open(SystemSettings.notifications) }
                    }
                }
            }
        } footer: {
            Text("Notifications show offers, texts and saved files while BeamOver's window isn't in front.").sectionFooter()
        }
    }
}

private struct DustSection: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        if !reduceMotion {
            Section {
                DustAnimationToggle()
            } footer: {
                DustAnimationToggle.footer.sectionFooter()
            }
        }
    }
}

private struct ReceivingSettings: View {
    var body: some View {
        SettingsPage {
            ReceiveRulesSection()
            CopyReceivedSection()
        }
    }
}

/// macOS names networks only for apps with Location access.
private struct OtherWiFiSection: View {
    private let location = WiFiLocation.shared

    var body: some View {
        Section {
            LabeledContent("Location Access") {
                if location.granted {
                    Text("Allowed", comment: "State of Location access in the settings")
                } else if location.denied {
                    HStack {
                        Text("Not Allowed", comment: "State of Location access in the settings")
                        Button("Open System Settings") { SystemSettings.open(SystemSettings.locationAccess) }
                    }
                } else if location.status == .notDetermined {
                    Button { location.requestOnce() } label: {
                        Text("Allow", comment: "Button: asks macOS for Location access")
                    }
                }
            }
        } header: {
            Text("Wi-Fi of Other Devices", comment: "Settings section: joining an Android device's Wi-Fi for files")
        } footer: {
            Text("With Location access, this Mac sees the names of Wi-Fi networks and can join an Android device's Wi-Fi for files. Afterwards, it goes back to the network it was on before.", comment: "Footer of the settings section about other devices' Wi-Fi").sectionFooter()
        }
    }
}

private struct ConnectionsSettings: View {
    @Environment(BeamOverEngine.self) private var engine
    @Environment(MacApp.self) private var app

    var body: some View {
        SettingsPage {
            LocalSendSettingsSection()
            if engine.localSend.enabled {
                Section {
                    Label { Text(modeText) } icon: { Image(systemName: modeSymbol).foregroundStyle(.tint) }
                } header: {
                    Text("On This Mac", comment: "Settings section: how BeamOver and the official LocalSend app share this Mac")
                }
            }
            OtherWiFiSection()
        }
    }

    private var modeText: String {
        let official = app.officialLocalSend
        if official.running {
            return String(localized: "The LocalSend app is running and receives for this Mac. BeamOver finds LocalSend devices and sends to them, but doesn't show up a second time in their lists.")
        } else if official.installed {
            return String(localized: "The LocalSend app is installed but not running, so BeamOver receives for this Mac. BeamOver steps aside as soon as LocalSend starts.")
        } else {
            return String(localized: "BeamOver is this Mac's LocalSend receiver: LocalSend devices on the same network can send to it.")
        }
    }

    private var modeSymbol: String {
        app.officialLocalSend.running ? "arrow.up.circle" : "arrow.up.arrow.down.circle"
    }
}

private struct AboutSettings: View {
    @State private var showsLicenses = false

    var body: some View {
        VStack(spacing: 12) {
            Image(nsImage: NSApp.applicationIconImage)
                .resizable()
                .frame(width: 96, height: 96)
            Text(verbatim: "BeamOver").font(.title.bold())
            Text(verbatim: AppVersion.text).foregroundStyle(.secondary)
            Label(L10n.encrypted, systemImage: "lock")
            Button(L10n.licenses) { showsLicenses = true }
                .buttonStyle(.link)
                .font(.footnote)
                .padding(.top, 8)
        }
        .padding(.horizontal, 24)
        .padding(.vertical, 28)
        .frame(maxWidth: .infinity)
        .sheet(isPresented: $showsLicenses) { LicensesSheet() }
    }
}
