import SwiftUI

struct PageLayout: Layout {
    var selection: Int
    /// The last page leads. The pages keep their order in the view: an editor that moved would be made
    /// anew.
    var reversed = false
    /// No page is lower than the smallest height of any, so switching moves nothing below.
    var level = false
    var spacing: CGFloat = 32

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard subviews.indices.contains(selection) else { return .zero }
        let size = subviews[selection].sizeThatFits(ProposedViewSize(width: proposal.width, height: nil))
        return CGSize(width: proposal.width ?? size.width, height: height(of: selection, width: proposal.width, subviews))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for (index, subview) in subviews.enumerated() {
            let x = bounds.minX + CGFloat(reversed ? selection - index : index - selection) * (bounds.width + spacing)
            subview.place(at: CGPoint(x: x, y: bounds.minY), anchor: .topLeading,
                          proposal: ProposedViewSize(width: bounds.width, height: height(of: index, width: bounds.width, subviews)))
        }
    }

    private func height(of index: Int, width: CGFloat?, _ subviews: Subviews) -> CGFloat {
        let height = subviews[index].sizeThatFits(ProposedViewSize(width: width, height: nil)).height
        guard level else { return height }
        return subviews.reduce(height) { max($0, $1.sizeThatFits(ProposedViewSize(width: width, height: 0)).height) }
    }
}

extension View {
    func page(active: Bool) -> some View {
        opacity(active ? 1 : 0)
            .allowsHitTesting(active)
            .accessibilityHidden(!active)
    }
}
