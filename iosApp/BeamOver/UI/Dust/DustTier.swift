import SwiftUI

enum DustTier: String {
    case full
    /// Low Power Mode, or the device is hot.
    case reduced
    /// The view fades and shrinks a little in place (`AnyTransition.card`).
    case none

    nonisolated static let settingKey = "dustEffect"

    @MainActor
    static var current: DustTier {
        // Unset means on; `bool(forKey:)` also reads "NO" given as a launch argument.
        let defaults = UserDefaults.standard
        if defaults.object(forKey: settingKey) != nil && !defaults.bool(forKey: settingKey) { return .none }
        #if DEBUG
        // `-dustTier full|reduced|none` (debug builds) forces a tier.
        if let forced = UserDefaults.standard.string(forKey: "dustTier").flatMap(DustTier.init(rawValue:)) { return forced }
        #endif
        #if os(iOS)
        if UIAccessibility.isReduceMotionEnabled { return .none }
        #else
        if NSWorkspace.shared.accessibilityDisplayShouldReduceMotion { return .none }
        #endif
        let info = ProcessInfo.processInfo
        if info.isLowPowerModeEnabled || info.thermalState.rawValue >= ProcessInfo.ThermalState.serious.rawValue { return .reduced }
        return .full
    }

    var particleCap: Int { self == .full ? 500 : 200 }
}
