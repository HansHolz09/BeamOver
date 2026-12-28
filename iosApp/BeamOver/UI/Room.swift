#if os(iOS)
import SwiftUI

/// What the main screen lays its columns out by.
struct Room: Equatable {
    /// The same as the Mac's window.
    private static let twoColumns: CGFloat = 860

    var isWide = false
    /// From the middle of an upright fold to the trailing edge (iPhone Duo open in landscape); nil without
    /// such a fold.
    var besideFold: CGFloat?
    var isBook: Bool { besideFold != nil }
    var sideInset: CGFloat = 0

    init() {}

    init(_ proxy: GeometryProxy) {
        // With the side insets: the status column of an iPhone Duo would else take the width below the
        // limit.
        isWide = proxy.size.width + proxy.safeAreaInsets.leading + proxy.safeAreaInsets.trailing >= Self.twoColumns
        sideInset = max(proxy.safeAreaInsets.leading, proxy.safeAreaInsets.trailing)
        besideFold = proxy.fold(.vertical).map { (proxy.size.width - $0.midX).rounded() }
    }
}
#endif
