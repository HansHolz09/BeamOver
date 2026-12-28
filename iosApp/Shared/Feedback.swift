import SwiftUI
import CoreHaptics
#if os(iOS)
import UIKit
#endif

// The haptic language: docs/TECHNICAL.md › Haptics. An answer to the user's own touch, or news the user waits
// for or has to act on; nothing for progress or devices coming and going.

@MainActor
enum Feedback {
    enum Kind: CaseIterable {
        case start
        case refused
        case cancelled
        case removed
        case tick

        case accepted
        case text
        case success
        case error
        case warning
    }

    /// In the App Group, so the share extension follows it.
    static let settingKey = "hapticFeedback"
    static let defaults = UserDefaults(suiteName: ShareInbox.appGroup) ?? .standard

    static let isSupported: Bool = {
        #if os(iOS)
        CHHapticEngine.capabilitiesForHardware().supportsHaptics
        #else
        false
        #endif
    }()

    static var isOn: Bool {
        isSupported && (defaults.object(forKey: settingKey) == nil || defaults.bool(forKey: settingKey))
    }

    static var isDecorationOn: Bool { isOn && !ProcessInfo.processInfo.isLowPowerModeEnabled }

    /// Off until the app says so: Bluetooth may launch it in the background, where nothing may vibrate.
    static var inFront = false {
        didSet {
            guard inFront != oldValue else { return }
            if inFront { gate.quiet(from: now) } else { player.stop() }
        }
    }

    private static var gate = FeedbackGate()
    private static let player = HapticPlayer()
    private static var now: Double { ProcessInfo.processInfo.systemUptime }

    static func notify(_ kind: Kind) {
        guard isOn, inFront else { return }
        let plays = gate.admits(kind, at: now, lowPower: ProcessInfo.processInfo.isLowPowerModeEnabled)
        beamOverLog.debug("Haptics: \(String(describing: kind), privacy: .public)\(plays ? "" : " held back", privacy: .public)")
        if plays { player.play(kind) }
    }

    static func prepare() {
        if isOn, inFront { player.prepare() }
    }

    static func dissolve(erosion: Double) {
        guard isDecorationOn else { return notify(.removed) }
        if inFront { player.dissolve(erosion: erosion) }
    }
}

extension View {
    func selectionFeedback(trigger: some Equatable) -> some View {
        sensoryFeedback(trigger: trigger) { _, _ in Feedback.isDecorationOn ? .selection : nil }
    }
}

/// Answers to a touch always play; news is merged and rationed, so several transfers at once don't add up to a
/// buzz.
struct FeedbackGate {
    static let burst = 1.0
    /// Right after the tap that started the send, a yes isn't worth telling.
    static let acceptedAfter = 1.5
    static let ration = 4
    static let rationTime = 10.0
    /// The same touch reported twice.
    static let bounce = 0.05

    private var last: (kind: Feedback.Kind, time: Double)?
    private var news: [(rank: Int, time: Double)] = []
    private var quietSince = -Double.infinity

    /// What happened off screen and is only noticed now counts as old.
    mutating func quiet(from time: Double) { quietSince = time }

    mutating func admits(_ kind: Feedback.Kind, at time: Double, lowPower: Bool = false) -> Bool {
        if lowPower, kind == .tick || kind == .accepted { return false }
        if let rank = Self.rank(kind) {
            news.removeAll { time - $0.time >= Self.rationTime }
            if let latest = news.last, time - latest.time < Self.burst, rank <= latest.rank { return false }
            if news.count >= Self.ration { return false }
            if kind == .accepted, time - max(last?.time ?? -.infinity, quietSince) < Self.acceptedAfter { return false }
            news.append((rank, time))
        } else if let last, last.kind == kind, time - last.time < Self.bounce {
            return false
        }
        last = (kind, time)
        return true
    }

    /// Nil for an answer to a touch.
    private static func rank(_ kind: Feedback.Kind) -> Int? {
        switch kind {
        case .start, .refused, .cancelled, .removed, .tick: nil
        case .accepted: 0
        case .text: 1
        case .success: 2
        case .error: 3
        case .warning: 4
        }
    }
}
