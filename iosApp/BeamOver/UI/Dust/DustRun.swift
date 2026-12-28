import SwiftUI

/// By session id or item id; the entry of a received transfer has the transfer's session id as its id.
enum DustKey: Hashable {
    case card(String)
    case entry(String)
    /// By `SendTarget.id`.
    case bubble(String)
}

struct DustFrame: Equatable {
    var rect: CGRect
    var visible: Bool
}

extension DustFrame {
    /// At least half of it inside its scroll view's visible bounds, both ways: the bubbles scroll sideways.
    init(proxy: GeometryProxy) {
        var visible = true
        if let port = proxy.bounds(of: .scrollView) {
            let shown = CGRect(origin: .zero, size: proxy.size).intersection(port)
            visible = !shown.isNull && shown.height >= proxy.size.height * 0.5 && shown.width >= proxy.size.width * 0.5
        }
        self.init(rect: proxy.frame(in: .global), visible: visible)
    }
}

/// The snapshot is shown at once; mask and dust are prepared off the main thread, and the run's clock starts
/// when they are there.
final class DustRun: Identifiable {
    let id = UUID()
    let key: DustKey
    /// Played backwards: the arriving card itself is live, under a cover in the screen's background colour
    /// that hides the cells not yet revealed.
    let assembling: Bool
    var source: CGRect = .zero
    var start: Date = .distantFuture
    /// In the overlay's coordinates.
    let rect: CGRect
    let cornerRadius: CGFloat
    let snapshot: Image?
    var mask: Image?
    var particles: [DustParticle] = []
    let timing: DustTiming
    let motion: DustMotion
    let target: DustKey?
    let sparkles: Bool
    /// Should its row go away while the dust is on its way.
    var lastTarget: CGRect?

    init(key: DustKey, rect: CGRect, cornerRadius: CGFloat, snapshot: Image?, assembling: Bool = false,
         timing: DustTiming, motion: DustMotion, target: DustKey?, sparkles: Bool) {
        self.key = key
        self.assembling = assembling
        self.rect = rect
        self.cornerRadius = cornerRadius
        self.snapshot = snapshot
        self.timing = timing
        self.motion = motion
        self.target = target
        self.sparkles = sparkles
    }

    func time(at date: Date) -> Double { date.timeIntervalSince(start) }
}
