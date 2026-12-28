import AppIntents

/// Compiled into the apps as well, so the system runs it in the app's process.
struct OpenBeamOverIntent: AppIntent {
    static let title: LocalizedStringResource = "Open BeamOver"
    static let description = IntentDescription("Opens BeamOver so your device is ready to receive right away.")
    static let supportedModes: IntentModes = .foreground

    /// Set by the Mac app, which may be running without a window. iOS shows the app's scene by itself.
    @MainActor static var show: () -> Void = {}

    @MainActor
    func perform() async throws -> some IntentResult {
        Self.show()
        return .result()
    }
}
