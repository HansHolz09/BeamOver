import AppKit

enum SystemSettings {
    static let wifi = "com.apple.wifi-settings-extension"
    static let bluetooth = "com.apple.BluetoothSettings"
    static let filesAndFolders = "com.apple.preference.security?Privacy_FilesAndFolders"
    static let bluetoothAccess = "com.apple.preference.security?Privacy_Bluetooth"
    static let localNetworkAccess = "com.apple.preference.security?Privacy_LocalNetwork"
    static let locationAccess = "com.apple.preference.security?Privacy_LocationServices"

    static var notifications: String {
        "com.apple.Notifications-Settings.extension?id=" + (Bundle.main.bundleIdentifier ?? "")
    }

    @MainActor
    static func open(_ pane: String) {
        guard let url = URL(string: "x-apple.systempreferences:" + pane) else { return }
        NSWorkspace.shared.open(url)
    }
}
