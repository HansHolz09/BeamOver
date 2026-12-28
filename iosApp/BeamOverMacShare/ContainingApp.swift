import Foundation

extension Bundle {
    /// The app this extension came with: LaunchServices may pick another copy for `beamover://`.
    static let containingApp = main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
}
