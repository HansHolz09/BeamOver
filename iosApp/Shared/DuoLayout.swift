#if os(iOS)
import SwiftUI

// What an iPhone Duo adds to the layout (docs/TECHNICAL.md › iPhone Duo): the fold and the bar at the side.

extension EnvironmentValues {
    var sideBarEdge: HorizontalEdge? {
        if #available(iOS 27.1, *) { toolbarVerticalEdge } else { nil }
    }
}

extension GeometryProxy {
    /// Also there with the display flat, unless only a `bent` one counts. A fold at the view's edge (half
    /// of a Split View) divides nothing.
    func fold(_ axis: Axis, bent: Bool = false) -> CGRect? {
        guard #available(iOS 27.1, *) else { return nil }
        return reservedRegions(kind: .division, options: bent ? [] : .includeInactive).first { region in
            guard region.isActive || !bent else { return false }
            let frame = region.frame
            return axis == .vertical ? frame.height > frame.width && frame.minX > 0 && frame.maxX < size.width
                : frame.width > frame.height && frame.minY > 0 && frame.maxY < size.height
        }?.frame
    }

    /// Where the camera takes the bottom corner at the side. Only for a view that fills the screen: the
    /// system leaves out what lies outside the view.
    var cameraBelow: CGFloat? {
        guard #available(iOS 27.1, *), size.width > size.height else { return nil }
        let corner = reservedRegions(kind: .occlusion).map(\.frame).filter { $0.maxY >= size.height && $0.minY > size.height / 2 }
        return corner.map(\.minY).min()?.rounded()
    }
}

/// Points taken at the top of the bar at the side: clock, signal and battery; lying down only the camera.
func sideBarHeight(_ verticalSizeClass: UserInterfaceSizeClass?) -> CGFloat { verticalSizeClass == .compact ? 84 : 156 }

/// The system keeps the side bar's column free from top to bottom, but only the clock and signal sit in it:
/// beside them the sections are narrower, below them they get the full width.
struct SideBarStack: Layout {
    var spacing: CGFloat
    var edge: HorizontalEdge = .trailing
    var inset: CGFloat = 0
    var clearance: CGFloat = 0
    var below: CGFloat = .infinity

    struct Below: LayoutValueKey { static let defaultValue = false }
    /// For a section that picks its layout by its width, which must not depend on where that very layout
    /// puts it.
    struct Narrow: LayoutValueKey { static let defaultValue = false }
    struct Gap: LayoutValueKey { static let defaultValue: CGFloat? = nil }

    private func frames(_ width: CGFloat, _ subviews: Subviews) -> [CGRect] {
        var y: CGFloat = 0
        return subviews.map { view in
            if y > 0 { y += view[Gap.self] ?? spacing }
            if view[Below.self] { y = max(y, clearance) }
            var beside = y < clearance || (clearance > 0 && view[Narrow.self]) ? inset : 0
            var height = view.sizeThatFits(ProposedViewSize(width: width - beside, height: nil)).height
            if beside == 0, height > 0, y + height > below {
                beside = inset
                height = view.sizeThatFits(ProposedViewSize(width: width - beside, height: nil)).height
            }
            defer { y += height }
            return CGRect(x: edge == .leading ? beside : 0, y: y, width: width - beside, height: height)
        }
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) -> CGSize {
        let width = proposal.replacingUnspecifiedDimensions().width
        return CGSize(width: width, height: frames(width, subviews).last { $0.height > 0 }?.maxY ?? 0)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) {
        for (view, frame) in zip(subviews, frames(bounds.width, subviews)) {
            view.place(at: CGPoint(x: bounds.minX + frame.minX, y: bounds.minY + frame.minY), proposal: ProposedViewSize(width: frame.width, height: nil))
        }
    }
}

extension View {
    func belowSideBar(gap: CGFloat) -> some View {
        layoutValue(key: SideBarStack.Below.self, value: true).layoutValue(key: SideBarStack.Gap.self, value: gap)
    }

    func besideSideBar() -> some View { layoutValue(key: SideBarStack.Narrow.self, value: true) }

    func underSideBar(_ edge: HorizontalEdge?) -> some View {
        ignoresSafeArea(.container, edges: edge.map { $0 == .leading ? .leading : .trailing } ?? [])
    }

    /// In a column at the side, a sheet's one or two buttons would take its width from everything below
    /// them.
    @ViewBuilder
    func barOnTop() -> some View {
        if #available(iOS 27.1, *) { toolbarVerticalBehavior(.disabled) } else { self }
    }

    /// On the history's half: the system would take the other one, with the devices and the composer, once
    /// the phone is bent.
    @ViewBuilder
    func overHistory(_ active: Bool) -> some View {
        if #available(iOS 27.0, *) { presentationPlacement(active ? .trailing : .automatic) } else { self }
    }
}
#else
import SwiftUI

extension View {
    /// For the share sheet's shared code.
    func belowSideBar(gap: CGFloat) -> some View { self }
}
#endif
