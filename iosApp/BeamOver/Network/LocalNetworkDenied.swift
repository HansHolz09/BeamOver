import Foundation

struct LocalNetworkDenied: LocalizedError {
    var errorDescription: String? {
        #if os(macOS)
        String(localized: "BeamOver has no access to the local network. Allow it in System Settings › Privacy & Security › Local Network.",
               comment: "Use the wording of macOS System Settings for the path to the Local Network switch")
        #else
        String(localized: "BeamOver has no access to the local network. Allow it in Settings › Privacy & Security › Local Network.",
               comment: "Use the iOS Settings app's wording for the path to the Local Network switch")
        #endif
    }
}
