import SwiftUI

/// Not a `LazyVGrid`: that one only estimates the height of rows out of view, and here the content's height
/// decides how much of it is in view.
struct DeviceGrid: Layout {
    let columns: Int
    let spacing: CGFloat
    let lineSpacing: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.replacingUnspecifiedDimensions().width
        let heights = rowHeights(subviews, columnWidth: columnWidth(width))
        return CGSize(width: width, height: heights.reduce(0, +) + lineSpacing * CGFloat(max(heights.count - 1, 0)))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let column = columnWidth(bounds.width)
        var y = bounds.minY
        for (row, height) in rowHeights(subviews, columnWidth: column).enumerated() {
            for index in row * columns..<min((row + 1) * columns, subviews.count) {
                let x = bounds.minX + CGFloat(index % columns) * (column + spacing) + column / 2
                subviews[index].place(at: CGPoint(x: x, y: y), anchor: .top, proposal: ProposedViewSize(width: column, height: nil))
            }
            y += height + lineSpacing
        }
    }

    private func columnWidth(_ width: CGFloat) -> CGFloat {
        max((width - spacing * CGFloat(columns - 1)) / CGFloat(columns), 0)
    }

    private func rowHeights(_ subviews: Subviews, columnWidth: CGFloat) -> [CGFloat] {
        stride(from: 0, to: subviews.count, by: columns).map { start in
            subviews[start..<min(start + columns, subviews.count)]
                .map { $0.sizeThatFits(ProposedViewSize(width: columnWidth, height: nil)).height }.max() ?? 0
        }
    }
}
