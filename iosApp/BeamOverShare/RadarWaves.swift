import SwiftUI

struct RadarWaves: View {
    private static let period = 3.6
    private static let waves = 4

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        TimelineView(.animation(paused: reduceMotion)) { timeline in
            Canvas { context, size in
                let t = reduceMotion ? 0.125 : timeline.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: Self.period) / Self.period
                let center = CGPoint(x: size.width / 2, y: size.height / 2)
                let maxRadius = min(size.width, size.height) / 2
                for i in 0..<Self.waves {
                    let p = (t + Double(i) / Double(Self.waves)).truncatingRemainder(dividingBy: 1)
                    let r = maxRadius * (1 - pow(1 - p, 2))
                    let opacity = pow(sin(.pi * p), 1.5) * 0.22
                    let rect = CGRect(x: center.x - r, y: center.y - r, width: r * 2, height: r * 2)
                    context.fill(Path(ellipseIn: rect), with: .color(.accentColor.opacity(opacity * 0.6)))
                    context.stroke(Path(ellipseIn: rect), with: .color(.accentColor.opacity(opacity)), lineWidth: 1)
                }
            }
        }
        .accessibilityHidden(true)
    }
}
