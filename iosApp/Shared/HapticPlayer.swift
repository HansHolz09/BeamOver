import Foundation
import CoreHaptics
#if os(iOS)
import UIKit
#endif

enum HapticScore {
    static func landing() throws -> CHHapticPattern {
        try CHHapticPattern(events: [
            tap(0, 0.35, 0.25),
            tap(0.09, 0.6, 0.4),
            hum(0.09, for: 0.11, 0.25, 0.2),
            tap(0.2, 0.95, 0.55),
        ], parameters: [])
    }

    static func text() throws -> CHHapticPattern {
        try CHHapticPattern(events: [tap(0, 0.45, 0.65), tap(0.1, 0.6, 0.75)], parameters: [])
    }

    static func knock() throws -> CHHapticPattern {
        try CHHapticPattern(events: [tap(0, 0.85, 0.35), tap(0.15, 0.85, 0.35)], parameters: [])
    }

    static func dust(erosion: Double) throws -> CHHapticPattern {
        let tail = 0.3, length = erosion + tail
        let grains = 12
        let events = [hum(0, for: length, 0.25, 0.1)] + (0..<grains).map { i in
            // The small offset keeps the grains from ticking like a clock.
            let place = pow(Double(i) / Double(grains), 1.3) + (i % 2 == 0 ? 0 : 0.015)
            return tap(place * length, 0.35, 0.3)
        }
        let fade = CHHapticParameterCurve(parameterID: .hapticIntensityControl, controlPoints: [
            .init(relativeTime: 0, value: 0.4),
            .init(relativeTime: 0.06, value: 1),
            .init(relativeTime: erosion, value: 0.35),
            .init(relativeTime: length, value: 0),
        ], relativeTime: 0)
        return try CHHapticPattern(events: events, parameterCurves: [fade])
    }

    private static func tap(_ time: Double, _ intensity: Float, _ sharpness: Float) -> CHHapticEvent {
        CHHapticEvent(eventType: .hapticTransient, parameters: shape(intensity, sharpness), relativeTime: time)
    }

    private static func hum(_ time: Double, for duration: Double, _ intensity: Float, _ sharpness: Float) -> CHHapticEvent {
        CHHapticEvent(eventType: .hapticContinuous, parameters: shape(intensity, sharpness), relativeTime: time, duration: duration)
    }

    private static func shape(_ intensity: Float, _ sharpness: Float) -> [CHHapticEventParameter] {
        [CHHapticEventParameter(parameterID: .hapticIntensity, value: intensity),
         CHHapticEventParameter(parameterID: .hapticSharpness, value: sharpness)]
    }
}

#if os(iOS)
@MainActor
final class HapticPlayer {
    private var engine: CHHapticEngine?
    private let light = UIImpactFeedbackGenerator(style: .light)
    private let medium = UIImpactFeedbackGenerator(style: .medium)
    private let soft = UIImpactFeedbackGenerator(style: .soft)
    private let selection = UISelectionFeedbackGenerator()
    private let notification = UINotificationFeedbackGenerator()

    private static let dustDelay = 0.15

    func prepare() {
        light.prepare()
        Task { _ = try? await running() }
    }

    func stop() {
        engine?.stop()
        engine = nil
    }

    func play(_ kind: Feedback.Kind) {
        switch kind {
        case .start:
            light.impactOccurred()
            // The answer may come within a second.
            prepare()
        case .refused: notification.notificationOccurred(.warning)
        case .cancelled, .removed: soft.impactOccurred(intensity: 0.8)
        case .tick: selection.selectionChanged()
        case .accepted: medium.impactOccurred(intensity: 0.7)
        case .text: play(HapticScore.text) { self.light.impactOccurred() }
        case .success: play(HapticScore.landing) { self.notification.notificationOccurred(.success) }
        case .error: notification.notificationOccurred(.error)
        case .warning: play(HapticScore.knock) { self.notification.notificationOccurred(.warning) }
        }
    }

    func dissolve(erosion: Double) {
        let due = Date()
        play({ try HapticScore.dust(erosion: erosion) }, unless: { Date().timeIntervalSince(due) > Self.dustDelay }) {
            self.soft.impactOccurred(intensity: 0.8)
        }
    }

    private func play(_ score: @escaping () throws -> CHHapticPattern, unless late: @escaping () -> Bool = { false },
                      else fallback: @escaping () -> Void) {
        Task {
            do {
                let engine = try await running()
                guard Feedback.inFront else { return }
                guard !late() else { return fallback() }
                try engine.makePlayer(with: score()).start(atTime: CHHapticTimeImmediate)
            } catch {
                beamOverLog.error("Haptics: \(error.localizedDescription, privacy: .public)")
                stop()
                if Feedback.inFront { fallback() }
            }
        }
    }

    /// Starting a running engine does nothing, so there is no state to keep in step with the system, which
    /// stops it when idle, interrupted or suspended.
    private func running() async throws -> CHHapticEngine {
        let engine = try self.engine ?? make()
        self.engine = engine
        try await engine.start()
        return engine
    }

    private func make() throws -> CHHapticEngine {
        let engine = try CHHapticEngine()
        // Without audio it never touches what is playing, and starts faster.
        engine.playsHapticsOnly = true
        engine.isAutoShutdownEnabled = true
        // Both handlers come on a queue of the engine.
        let drop: @Sendable () -> Void = { [weak self, weak engine] in
            Task { @MainActor in
                if let self, let engine, self.engine === engine { self.engine = nil }
            }
        }
        engine.resetHandler = drop
        engine.stoppedHandler = { reason in if reason != .idleTimeout { drop() } }
        return engine
    }
}
#else
@MainActor
final class HapticPlayer {
    func prepare() {}
    func stop() {}
    func play(_ kind: Feedback.Kind) {}
    func dissolve(erosion: Double) {}
}
#endif
