#if os(iOS)
import SwiftUI

/// The room the keyboard leaves the composer while it is up for the editor.
struct KeyboardRoom: Equatable {
    /// In view above the keyboard and the bar on it.
    var height: CGFloat
    var bottom: CGFloat
    /// By the clock beside the content (iPhone Duo): text may run up behind it, the buttons must not.
    var covered: CGFloat

    /// The row of format buttons, with the gap below it.
    static let row: CGFloat = 60
    private static let margin: CGFloat = 12
    /// A keyboard on screen keeps more than this free at the bottom, the bar iPadOS shows for a connected
    /// one less. Asked of the layout: the keyboard notifications may leave out the last frame when an
    /// iPhone turns or folds.
    static let keyboard: CGFloat = 120
    /// The editor at its usual smallest.
    private static let editor: CGFloat = 180

    /// The bar on the keyboard makes `height` smaller, so near the limit the buttons can't go back and
    /// forth.
    var formatsFit: Bool { height - covered >= Self.row + Self.editor + Self.margin }

    func editorHeight(beside other: CGFloat) -> CGFloat { max(60, height - Self.margin - other) }

    /// The system leaves the bar less room than its height; how much less depends on the device. Capped, as
    /// the bar's place is one on the screen, not in a window that is smaller.
    func overlap(barTop top: CGFloat) -> CGFloat { min(max(0, bottom - top), 30) }
}

extension View {
    func reportsKeyboardRoom(_ room: Binding<KeyboardRoom?>, typing: Bool, covered: CGFloat) -> some View {
        modifier(ReportsKeyboardRoom(room: room, typing: typing, covered: covered))
    }
}

private struct ReportsKeyboardRoom: ViewModifier {
    @Binding var room: KeyboardRoom?
    let typing: Bool
    let covered: CGFloat

    @State private var height: CGFloat = 0
    @State private var bottom: CGFloat = 0

    func body(content: Content) -> some View {
        content
            .onGeometryChange(for: CGFloat.self) { $0.bounds(of: .scrollView)?.height.rounded() ?? 0 } action: { height = $0 }
            // The same wherever the column is scrolled to.
            .onGeometryChange(for: CGFloat.self) { view in
                view.bounds(of: .scrollView).map { (view.frame(in: .global).minY + $0.maxY).rounded() } ?? 0
            } action: { bottom = $0 }
            .onChange(of: typing ? KeyboardRoom(height: height, bottom: bottom, covered: covered) : nil) { _, new in
                withAnimation(.smooth(duration: 0.3)) { room = new }
            }
    }
}
#endif
