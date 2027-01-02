import AppKit
import SwiftUI
import WidgetKit

@main
struct BeamOverMacApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate

    private var app: MacApp { delegate.app }

    init() {
        // Control Center keeps its own render of the control: refresh it so an updated icon shows.
        if #available(macOS 26.0, *) { ControlCenter.shared.reloadAllControls() }
    }

    var body: some Scene {
        Window(Text(verbatim: "BeamOver"), id: MainWindow.id) {
            MainWindow()
                .environment(app.engine)
                .environment(app.composer)
                .environment(app)
                .providesOpenWindow(to: app)
        }
        .defaultSize(MainWindow.defaultSize)
        // Started by the share extension to send in the background: no window.
        .opens(unless: app.startedForShare)
        .commands { BeamOverCommands(composer: app.composer, engine: app.engine) }

        Settings {
            MacSettingsView()
                .environment(app.engine)
                .environment(app)
                .providesOpenWindow(to: app)
        }

    }
}

private extension Scene {
    /// Before macOS 15, `AppDelegate` only closes the window again.
    func opens(unless suppressed: Bool) -> some Scene {
        if #available(macOS 15.0, *) { return defaultLaunchBehavior(suppressed ? .suppressed : .automatic) } else { return self }
    }
}

private struct BeamOverCommands: Commands {
    let composer: Composer
    let engine: BeamOverEngine
    @Environment(\.openWindow) private var openWindow

    var body: some Commands {
        CommandGroup(replacing: .appInfo) {
            Button("About BeamOver") {
                NSApp.orderFrontStandardAboutPanel()
                NSApp.activate()
            }
        }
        CommandGroup(replacing: .help) {
            if let url = ProjectPage.url {
                Button("BeamOver Help") { NSWorkspace.shared.open(url) }
            }
        }
        CommandGroup(replacing: .newItem) {
            Button("Choose Files…") {
                openWindow(id: MainWindow.id)
                composer.chooseFiles()
            }
            .keyboardShortcut("o")
            Button("Search for Devices") {
                // Devices are only looked for while a device list is on screen.
                openWindow(id: MainWindow.id)
                Task { await engine.refreshDevices() }
            }
            .keyboardShortcut("r")
        }
        CommandGroup(replacing: .pasteboard) {
            Button("Cut") { NSApp.sendAction(#selector(NSText.cut(_:)), to: nil, from: nil) }
                .keyboardShortcut("x")
            Button("Copy") { NSApp.sendAction(#selector(NSText.copy(_:)), to: nil, from: nil) }
                .keyboardShortcut("c")
            Button("Paste") {
                // The focused text field or editor first; otherwise the clipboard goes into the
                // composer.
                if !NSApp.sendAction(#selector(NSText.paste(_:)), to: nil, from: nil) {
                    openWindow(id: MainWindow.id)
                    composer.pasteFromPasteboard()
                }
            }
            .keyboardShortcut("v")
            Button("Select All") { NSApp.sendAction(#selector(NSText.selectAll(_:)), to: nil, from: nil) }
                .keyboardShortcut("a")
        }
    }
}

/// From Config/BeamOverMac-Info.plist; empty there, BeamOver has no Help menu entry.
enum ProjectPage {
    static let url: URL? = (Bundle.main.object(forInfoDictionaryKey: "BeamOverProjectURL") as? String)
        .flatMap { $0.isEmpty ? nil : URL(string: $0) }
}
