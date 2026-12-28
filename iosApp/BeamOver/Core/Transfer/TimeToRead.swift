import Foundation

/// On iOS only time with BeamOver in front counts.
@MainActor
func timeToRead(_ seconds: Double) async {
    #if os(iOS)
    repeat {
        while !Feedback.inFront, !Task.isCancelled { try? await Task.sleep(for: .seconds(0.5)) }
        try? await Task.sleep(for: .seconds(seconds))
    } while !Feedback.inFront && !Task.isCancelled
    #else
    try? await Task.sleep(for: .seconds(seconds))
    #endif
}
