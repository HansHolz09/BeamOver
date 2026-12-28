import SwiftUI

struct RadarView: View {
    private static let period = 2.7
    private static let waves = 3

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        TimelineView(.animation(paused: reduceMotion)) { timeline in
            let time = reduceMotion ? Self.period / 3 : timeline.date.timeIntervalSinceReferenceDate
            Canvas { context, size in
                let center = CGPoint(x: size.width / 2, y: size.height / 2)
                let maxRadius = min(size.width, size.height) / 2
                for wave in 0..<Self.waves {
                    let p = (time / Self.period + Double(wave) / Double(Self.waves)).truncatingRemainder(dividingBy: 1)
                    let r = maxRadius * (1 - pow(1 - p, 2.2))
                    let alpha = min(1, p / 0.2) * pow(1 - p, 1.4)
                    let circle = Path(ellipseIn: CGRect(x: center.x - r, y: center.y - r, width: r * 2, height: r * 2))
                    context.fill(circle, with: .color(.accentColor.opacity(alpha * 0.22)))
                    context.stroke(circle, with: .color(.accentColor.opacity(alpha * 0.45)), lineWidth: 1.2)
                }
            }
            .overlay {
                let beat = (time / Self.period * Double(Self.waves)).truncatingRemainder(dividingBy: 1)
                Image(systemName: "dot.radiowaves.left.and.right")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.tint)
                    .scaleEffect(1 + 0.07 * sin(.pi * min(1, beat / 0.5)))
            }
        }
        .accessibilityHidden(true)
    }
}
